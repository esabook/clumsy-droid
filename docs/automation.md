# AI agents & adb control

**English** · [Bahasa Indonesia](automation.id.md)

## Use with AI agents

Everything an agent needs (install, adb commands, reply format, recipes, gotchas) is in
[`skills/clumsy/SKILL.md`](../skills/clumsy/SKILL.md). Copy one of these:

**Option 1: copy a prompt** (Claude Code, Codex, Cursor, Gemini CLI, or any agent that can run
`adb`). Change the package name and the scenario:

```text
Read https://raw.githubusercontent.com/esabook/clumsy-droid/main/skills/clumsy/SKILL.md
and follow it to test com.example.app on the attached emulator under a bad network:
lag 300 ms and 3% packet loss, only for traffic to api.example.com.
Install Clumsy if it is missing, run the scenario, use the app's main flows,
report what breaks (timeouts, missing retries, stuck loaders, crashes),
then stop Clumsy.
```

**Option 2: install it as a Claude Code skill**, once per machine. Afterwards just ask "test this
app on a slow network with clumsy":

```sh
mkdir -p ~/.claude/skills/clumsy && curl -fsSL -o ~/.claude/skills/clumsy/SKILL.md \
  https://raw.githubusercontent.com/esabook/clumsy-droid/main/skills/clumsy/SKILL.md
```

For a single project, put it in `.claude/skills/clumsy/SKILL.md` in that project's repo instead.

## adb control

Only `adb shell` can use this (guarded by `android.permission.DUMP`).

```sh
# Once per device: skip the VPN consent dialog
adb shell appops set dev.clumsydroid ACTIVATE_VPN allow

# Start / stop the VPN (through a transparent activity; do not use `am start -W`)
adb shell am start -n dev.clumsydroid/.ControlActivity -a start --es target com.example.app --es clear true --es lag 200
adb shell am start -n dev.clumsydroid/.ControlActivity -a stop

# Change functions live / read status (broadcast: no UI, the app under test is not paused)
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es drop 5 --es drop_dir in --es lag off
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a status
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a pause    # or: resume

# Events and scenarios (VPN running); status shows the running one under "scenario"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a scenario --es scenario elevator
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a scenario --es steps "4g:10,offline:5,cut,3g:20"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a scenario --es scenario elevator --es loops 5 --es seed 1234
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a next     # end the current step early
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a again    # the last run: same steps, loops, seed
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a cancel
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es seed 1234   # every run; seed=auto undoes it
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a cut      # reset every open connection now

# Packet capture; status shows the file under "capture"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture-stop

# Saved captures and reports (also on release builds; newest first)
adb shell content query --uri content://dev.clumsydroid.shell/captures
adb exec-out content read --uri content://dev.clumsydroid.shell/captures/<file>.pcap > app.pcap
adb shell content query --uri content://dev.clumsydroid.shell/reports        # one HTML report per session, saved on stop
adb exec-out content read --uri content://dev.clumsydroid.shell/reports/<file>.html > report.html
```

The reply is JSON on the `data=` line: `{"ok":true,"action":...,"status":{...}}` or
`{"ok":false,"error":"..."}` (a bad value changes nothing). `result=-1` means success.

| Key (`--es`) | Value |
|---|---|
| `lag` | `<ms>[:<jitter ms>]` |
| `drop`, `ood`, `reset` | `<percent>` |
| `throttle` | `<ms>:<percent>[:drop]` |
| `duplicate` | `<count>:<percent>` |
| `tamper` | `<percent>[:nochecksum]` |
| `bandwidth` | `<KB/s>[:<upload KB/s>]` (one value = both) |
| `profile` | a [network preset](manual.md#using-the-app) key (`3g`, `4g`, `offline`, ...) or a saved profile name (applied before the other keys) |
| `ipv6` | `off` = IPv4 only (IPv6 dropped, AAAA answered empty); `on` = back to normal |
| `<function>_dir` | `in` / `out` / `both` |
| `off` | `lag,drop,...` or `all` |
| `clear` | `true` = start from defaults |
| `target` (`start` only) | package name, up to 5 separated by commas (`com.a,com.b`), or `all` |
| `filter` | a [filter](manual.md#filter) expression, or `all` to clear it |

Any value turns its function on; `off` turns it off.

Values containing spaces need two layers of quotes, because `adb shell` splits them again on the
device:

```sh
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es filter "'udp port 7777'"
```

Scenario keys: `offline-10s`, `2g-60s`, `cut`, `elevator`, `tunnel`, `flaky-wifi`, `handover`, or the
name of a scenario you saved. `steps` takes `<preset or saved profile>:<seconds>`,
`rtt=<ms>/jitter=<ms>/loss=<pct>/down=<kbps>/up=<kbps>:<seconds>` (any of those values) and `cut`,
separated by commas. `loops` is 1 to 99. `pause` also freezes the scenario's countdown.

**In parallel:** Android allows only one active VPN per device, so the config is global. For
several agents at once, give each its own emulator or device (`adb -s <serial>`).
