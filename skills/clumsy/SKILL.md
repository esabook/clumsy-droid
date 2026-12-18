---
name: clumsy
description: Simulate a bad network (lag, packet drop, throttle, duplicate, out of order, tamper, TCP reset, bandwidth limit) for one Android app on an emulator or device, controlled over adb. Use when testing how an Android app behaves on slow, lossy or flaky connections, reproducing network-related bugs, or checking timeouts, retries, offline handling and game netcode.
---

# Clumsy for Android

Clumsy (package `dev.clumsydroid`) is a VpnService that impairs the traffic of one app (or all
apps), without root. Everything below is driven with `adb shell`; nothing needs the screen.
Source and full manual: https://github.com/esabook/clumsy-droid

Always pass `-s <serial>` (or set `ANDROID_SERIAL`) when more than one device is attached.

## 1. Install and allow (once per device)

```sh
adb shell pm path dev.clumsydroid || {
  curl -fsSL -o /tmp/clumsy.apk https://github.com/esabook/clumsy-droid/releases/latest/download/clumsy.apk &&
  adb install -r /tmp/clumsy.apk
}
adb shell appops set dev.clumsydroid ACTIVATE_VPN allow   # skip the VPN consent dialog
```

## 2. Start, change, read, stop

```sh
C=dev.clumsydroid
# Start the VPN for one app ("all" = every app). Use plain `am start`, never `am start -W`.
adb shell am start -n $C/.ControlActivity -a start --es target com.example.app --es clear true --es lag 200
# Change functions live (broadcast: no UI, the app under test keeps running and keeps focus)
adb shell am broadcast -n $C/.ControlReceiver -a set --es drop 5 --es drop_dir in
adb shell am broadcast -n $C/.ControlReceiver -a status
adb shell am broadcast -n $C/.ControlReceiver -a pause     # everything passes untouched; resume to restore
adb shell am broadcast -n $C/.ControlReceiver -a resume
# Timed events and scenarios (VPN must be running); your config comes back afterwards
adb shell am broadcast -n $C/.ControlReceiver -a scenario --es scenario elevator
adb shell am broadcast -n $C/.ControlReceiver -a scenario --es steps "4g:10,offline:5,cut,3g:20" --es name Commute
adb shell am broadcast -n $C/.ControlReceiver -a scenario --es scenario tunnel --es loops 3 --es seed 1234
adb shell am broadcast -n $C/.ControlReceiver -a next      # end the current step early
adb shell am broadcast -n $C/.ControlReceiver -a again     # repeat the last run: same steps, loops, seed
adb shell am broadcast -n $C/.ControlReceiver -a cancel    # stop the running scenario
adb shell am broadcast -n $C/.ControlReceiver -a cut       # TCP reset on every open connection, now

# Packet capture (pcap, raw IP) to inspect what the app sent and received
adb shell am broadcast -n $C/.ControlReceiver -a capture        # status "capture": {"file",...}
adb shell am broadcast -n $C/.ControlReceiver -a capture-stop
adb shell content query --uri content://dev.clumsydroid.shell/captures                     # name=..., size=..., newest first
adb exec-out content read --uri content://dev.clumsydroid.shell/captures/<file>.pcap > app.pcap
adb shell content query --uri content://dev.clumsydroid.shell/reports                      # an HTML report per session, saved on stop
adb exec-out content read --uri content://dev.clumsydroid.shell/reports/<file>.html > report.html
adb shell am start -n $C/.ControlActivity -a stop          # always stop when done
```

The broadcast reply is on the `data=` line as JSON, with `result=-1` on success:

```json
{"ok":true,"action":"set","status":{"running":true,"paused":false,"target":"com.example.app","profile":"custom",
 "config":{"switches":{"LAG":{"on":true,"in":true,"out":true},...},"lagMs":200,"lagJitterMs":0,"dropChance":5.0,...,"filter":""},
 "hits":{"lag":120,"drop":3,...},"packets_in":410,"packets_out":388}}
```

On a bad value the reply is `{"ok":false,"error":"..."}` and **nothing** is changed. `start`/`stop`
are asynchronous: wait ~2 s, then check `"running"` with `status`.

## 3. Keys (`--es key value`)

| Key | Value | Turns on |
|---|---|---|
| `lag` | `<ms>[:<jitter ms>]` (0–15000) | Lag: hold each packet; jitter adds ± random delay, order kept |
| `drop` | `<percent>` | Drop |
| `throttle` | `<ms>:<percent>[:drop]` | Throttle: hold a time window, then release (or drop) in one burst |
| `duplicate` | `<count>:<percent>` | Duplicate |
| `ood` | `<percent>` | Out of order |
| `tamper` | `<percent>[:nochecksum]` | Tamper payload bits |
| `reset` | `<percent>` | Set TCP RST |
| `bandwidth` | `<KB/s>[:<upload KB/s>]` | Bandwidth limit: download (in), upload (out); one value sets both |
| `<fn>_dir` | `in` / `out` / `both` | Direction for that function (`lag_dir`, `drop_dir`, ...) |
| `off` | `lag,drop,...` or `all` | Turns functions off |
| `clear` | `true` | Start from defaults (all off) before applying the rest |
| `filter` | expression, or `all` to clear | Narrow to part of the app's traffic |
| `profile` | `off` `2g` `edge` `3g` `4g` `5g` `weak-wifi` `busy-wifi` `satellite` `offline` | A network preset: sets lag+jitter, drop, bandwidth, turns other functions off, keeps the filter. Applied before the other keys, so `--es profile 3g --es lag 500` works |
| `target` | package, up to 5 comma-separated (`com.a,com.b`), or `all` | Only with `start`; status also lists them in `targets` |

Any value turns its function on; `<fn> off` or `off` turns it off. `in` = server → app,
`out` = app → server. Percent values accept decimals (`2.5`).

Filter expressions match the remote end: `tcp`, `udp`, `icmp`, `tcp 443`, `udp port 7777`,
`port 8000-8100`, `ip 10.0.0.0/8`, `host api.example.com` (also matches subdomains and CNAMEs),
combined with `and`, `or`, `not`, `( )`. Values with spaces need two layers of quotes because
`adb shell` splits them again on the device:

```sh
adb shell am broadcast -n $C/.ControlReceiver -a set --es filter "'udp and not port 53'"
```

## 4. Recipes

| Scenario | Args |
|---|---|
| 2G / 3G / 4G / 5G | `--es profile 2g` (or `3g`, `4g`, `5g`, `edge`) |
| Weak or congested Wi-Fi | `--es profile weak-wifi` / `--es profile busy-wifi` |
| Satellite | `--es profile satellite` |
| Offline but "connected" | `--es profile offline` (requests time out, not fail fast) |
| Custom latency with jitter | `--es lag 150:50` |
| Flaky, bursty | `--es throttle 500:20 --es ood 5` |
| Random connection resets | `--es reset 5` |
| Network change (all connections drop) | `-a cut` |
| Elevator / tunnel / flaky Wi-Fi / Wi-Fi→mobile | `-a scenario --es scenario elevator` (`tunnel`, `flaky-wifi`, `handover`) |
| Offline for N seconds, then back | `-a scenario --es steps "offline:N"` |
| Network without IPv6 (IPv4 only) | `--es ipv6 off` (back: `--es ipv6 on`) |
| Only one API host | add `--es filter "'host api.example.com'"` |
| Game UDP only | add `--es filter "'udp and not port 53 and not port 443'"` |

## 5. Verify the effect

- `status` → `hits.<fn>` grows while the app uses the network. If it stays 0, the target, filter
  or direction does not match the traffic.
- Quick latency check with the VPN on all apps: `adb shell ping -c 3 8.8.8.8` (ICMP goes through
  the VPN; `lag 300` on both directions adds ~600 ms per ping).
- Compare with `pause`/`resume` instead of stop/start: connections stay open.
- `status` has `"profile"`: the preset key (or saved profile name) the config matches, or `"custom"`;
  and `"scenario"`: `null`, or `{"name","step","of","now","remaining_s","loop","loops","next",
  "total_remaining_s","paused","seed"}` while one runs. During a scenario, `config` still shows your
  own settings; the step's preset is what is applied. `pause` freezes the scenario's countdown.
- `status` has `"seed"` (of the random choices now) and `"fixed_seed"` (`null`, or the seed every run
  uses: `set --es seed <n>`, `seed=auto` clears it). Quote the seed when reporting a failure, so the
  run can be repeated with `scenario ... --es seed <n>`.
- `status` has `"capture"`: `null`, or `{"file","uri","packets","bytes"}` while recording.
- `steps` accepts preset keys and saved profile names (`<name>:<seconds>`, decimals allowed), custom
  values (`rtt=600/jitter=100/loss=3/down=400/up=200:<seconds>`, any subset) and `cut`; `loops` 1–99.
- `scenario=` also takes the name of a scenario the user saved in the app.
- `ipv6=off` (config `"ipv4Only":true`) drops IPv6 and answers AAAA empty; presets keep it, like the filter.

## 6. Gotchas

- Lag is per packet and per direction: round trips, TCP/TLS handshakes and sequential requests add
  up to much more than the configured value.
- Only one VPN may run per device: another VPN app revokes Clumsy (traffic returns to normal).
  For parallel agents, give each its own emulator/device; the config is global per device.
- IPv4 and IPv6. On a network without IPv6, IPv6 is blocked and AAAA answered empty so apps use
  IPv4; there, turn off Android *Private DNS* while testing. UDP P2P/hole punching and fragmented UDP are not supported.
- Inbound TCP "drops" are delivered late (after a retransmit-like delay) rather than lost; the
  app sees the same effect. Outbound and UDP drops are real.
- Connections opened before `start` have no host name for `host` filters: restart the app under
  test after starting Clumsy (`adb shell am force-stop <pkg>`, then launch it).
- `start`/`stop` need `ControlActivity`; `ControlReceiver` only does `set`, `status`, `pause`,
  `resume`. Both are restricted to `adb shell` (permission DUMP).
