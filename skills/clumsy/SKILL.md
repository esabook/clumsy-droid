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
  git clone https://github.com/esabook/clumsy-droid && cd clumsy-droid &&
  ./gradlew assembleDebug &&                      # needs Android SDK + JDK 17
  adb install -r app/build/outputs/apk/debug/app-debug.apk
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
adb shell am start -n $C/.ControlActivity -a stop          # always stop when done
```

The broadcast reply is on the `data=` line as JSON, with `result=-1` on success:

```json
{"ok":true,"action":"set","status":{"running":true,"paused":false,"target":"com.example.app",
 "config":{"switches":{"LAG":{"on":true,"in":true,"out":true},...},"lagMs":200,"dropChance":5.0,...,"filter":""},
 "hits":{"lag":120,"drop":3,...},"packets_in":410,"packets_out":388}}
```

On a bad value the reply is `{"ok":false,"error":"..."}` and **nothing** is changed. `start`/`stop`
are asynchronous: wait ~2 s, then check `"running"` with `status`.

## 3. Keys (`--es key value`)

| Key | Value | Turns on |
|---|---|---|
| `lag` | `<ms>` (0–15000) | Lag: hold each packet |
| `drop` | `<percent>` | Drop |
| `throttle` | `<ms>:<percent>[:drop]` | Throttle: hold a time window, then release (or drop) in one burst |
| `duplicate` | `<count>:<percent>` | Duplicate |
| `ood` | `<percent>` | Out of order |
| `tamper` | `<percent>[:nochecksum]` | Tamper payload bits |
| `reset` | `<percent>` | Set TCP RST |
| `bandwidth` | `<KB/s>` | Bandwidth limit |
| `<fn>_dir` | `in` / `out` / `both` | Direction for that function (`lag_dir`, `drop_dir`, ...) |
| `off` | `lag,drop,...` or `all` | Turns functions off |
| `clear` | `true` | Start from defaults (all off) before applying the rest |
| `filter` | expression, or `all` to clear | Narrow to part of the app's traffic |
| `target` | package or `all` | Only with `start` |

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
| Slow 3G-like | `--es lag 300 --es bandwidth 50` |
| Lossy Wi-Fi | `--es drop 3 --es lag 80` |
| Flaky, bursty | `--es throttle 500:20 --es ood 5` |
| Connections cut | `--es reset 5` |
| Only one API host | add `--es filter "'host api.example.com'"` |
| Game UDP only | add `--es filter "'udp and not port 53 and not port 443'"` |
| Near offline | `--es drop 100` (expect timeouts; TCP will stall, not fail fast) |

## 5. Verify the effect

- `status` → `hits.<fn>` grows while the app uses the network. If it stays 0, the target, filter
  or direction does not match the traffic.
- Quick latency check with the VPN on all apps: `adb shell ping -c 3 8.8.8.8` (ICMP goes through
  the VPN; `lag 300` on both directions adds ~600 ms per ping).
- Compare with `pause`/`resume` instead of stop/start: connections stay open.

## 6. Gotchas

- Lag is per packet and per direction: round trips, TCP/TLS handshakes and sequential requests add
  up to much more than the configured value.
- Only one VPN may run per device: another VPN app revokes Clumsy (traffic returns to normal).
  For parallel agents, give each its own emulator/device; the config is global per device.
- IPv4 only (IPv6 is blocked so apps fall back to IPv4). Turn off Android *Private DNS* while
  testing. UDP P2P/hole punching and fragmented UDP are not supported.
- Inbound TCP "drops" are delivered late (after a retransmit-like delay) rather than lost; the
  app sees the same effect. Outbound and UDP drops are real.
- Connections opened before `start` have no host name for `host` filters: restart the app under
  test after starting Clumsy (`adb shell am force-stop <pkg>`, then launch it).
- `start`/`stop` need `ControlActivity`; `ControlReceiver` only does `set`, `status`, `pause`,
  `resume`. Both are restricted to `adb shell` (permission DUMP).
