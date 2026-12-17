# Clumsy for Android

**Clumsy makes an Android app's network condition significantly worse, in a managed and interactive way.**

**English** · [Bahasa Indonesia](README.id.md)

[Introduction](#introduction) · [In action](#in-action) · [Details](#details) · [Install](#install--build) ·
[Terms](#terms) · [Manual](#using-the-app) · [Filter](docs/filter.md) · [FAQ](#faq) ·
[AI agents](#use-with-ai-agents) · [adb control](#adb-control)

An Android take on [clumsy](https://jagt.github.io/clumsy/) for Windows.

## Introduction

Using Android's `VpnService` (in place of clumsy's WinDivert), Clumsy captures the live network
packets of a target app, holds them, and lags, drops, tampers with or otherwise disturbs them as you
choose before sending them on. Use it to track down bugs that only show up on a bad network, or to
test an app on a poor connection.

- No root needed.
- No proxy setup and no changes to the app under test.
- Pick one app, or all apps at once.
- Not limited to HTTP: TCP, UDP (including games and QUIC) and ICMP ping.
- The app under test keeps running while Clumsy is started, paused or stopped at any time.
- Interactive control over how bad the network gets, with LEDs that flash whenever packets are hit,
  right from a panel floating over the app under test.
- Network presets (2G to 5G, weak Wi-Fi, satellite, offline), saved profiles, and timed scenarios
  such as an elevator ride or a Wi-Fi to mobile handover.
- Packet capture to `.pcap` for Wireshark.
- Scriptable over `adb`, for test scripts and AI agents.

## In action

| Main screen (dark) | Main screen (light) | Floating panel over an app |
|---|---|---|
| ![Main screen, dark theme](docs/images/main-dark.png) | ![Main screen, light theme](docs/images/main-light.png) | ![Floating control panel over Chrome](docs/images/panel.png) |

Here Chrome gets 250 ms of lag in both directions and 2.5% of incoming packets dropped, for HTTPS
traffic only (`tcp 443`).

## Details

First choose which packets are captured: **Target** picks the app, and an optional **Filter**
narrows it to a protocol, port, IP address or host name, or a logical combination of them (`and`,
`or`, `not`). Packets outside the target and filter are left alone.

Then enable one or more functions to make the network worse, each for incoming (IN), outgoing (OUT)
or both directions:

1. **Lag**: hold packets for a while to emulate network latency, optionally with jitter.
2. **Drop**: randomly discard packets.
3. **Throttle**: block traffic for a time frame, then send it all in one burst.
4. **Duplicate**: send cloned copies right after the original packet.
5. **Out of order**: shuffle the order of packets.
6. **Tamper**: flip bits in the packet payload.
7. **Set TCP RST**: randomly cut TCP connections.
8. **Bandwidth**: cap download and upload speed in KB/s.

Or pick a ready-made **network preset** (2G, 3G, 4G, weak Wi-Fi, satellite, offline, ...) that sets
these for you.

Fast internet is everywhere, yet unreliable networks are still a fact of life, especially on a
phone that moves from Wi-Fi to cellular or into a lift. An app should not break because of one
duplicated UDP packet or one slow request, but handling that takes extra code that rarely gets
tested. Clumsy gives a quick, if imperfect, way to test it.

The functions are rewritten from [clumsy's source](https://github.com/jagt/clumsy) with the same
behaviour and order. Read the [manual](#using-the-app) below, including the
[differences from clumsy](#differences-from-clumsy) and the [limitations](#limitations), before
relying on it.

---

## Install & build

A ready-to-install APK (Android 8.0+) is on [Releases](https://github.com/esabook/clumsy-droid/releases/latest):

```sh
curl -fsSL -o clumsy.apk https://github.com/esabook/clumsy-droid/releases/latest/download/clumsy.apk
adb install -r clumsy.apk
```

Or build it yourself:

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest   # unit tests: pipeline, filter, control parser, IPv4/IPv6 packets, scenarios
ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest   # UI tests on one device or emulator
```

Needs Android SDK 37 (compileSdk) and JDK 17+; minSdk is 26.

Release builds (`./gradlew assembleRelease`) are signed with the key named in `keystore.properties`
at the repo root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). That file and the
keystore are git-ignored. Without them the release APK is left unsigned.

The app uses the `QUERY_ALL_PACKAGES` permission so the Target screen can list every app with
internet access, system apps included. That rules out the Play Store, but is fine for an internal
testing tool.

## Terms

- **Target app**: the app whose traffic goes through Clumsy (chosen under *Target*). Other apps do
  not go through the VPN at all and are unaffected.
- **OUT (outbound)**: packets from the target app to the server.
- **IN (inbound)**: packets from the server to the target app.
- **Filter**: picks part of the target app's packets (protocol, port, IP, host name). Only matching
  packets are disturbed; the rest pass through as they are.
- **Capture**: Clumsy receives the target app's packets through the VPN interface (TUN) before they
  reach the network or the app.
- **Reinject**: after processing (held, duplicated, altered), packets are passed on to the server
  or the app as if they had never gone through Clumsy.
- **Chance**: the probability, in percent, that a packet is hit by that function.
- **Pause**: all functions are bypassed without stopping the VPN, so open connections stay up.

## Using the app

The bottom bar has three tabs: **Clumsy** (snail, the controls below), **Traffic** (packet
captures) and **Profiles** (presets, saved profiles, events, scenarios and setup export/import).

1. **Target**: tap to open a full-screen app list (search by name or package; system apps are
   tagged SYSTEM). Tick up to 5 apps, or choose *All apps*; DONE or BACK keeps the choice. A sixth
   app is refused with a warning at the top of the screen. Together with Filter, this replaces
   clumsy's WinDivert filter.
2. **Filter** (optional): limit the disturbance to certain servers, ports or protocols of the
   target app. Empty means all of the app's traffic. See [Filter](#filter).
3. **Start**: the first time, Android asks for VPN permission. The **?** key next to it opens this README.
4. Tap a function's name to enable it (green LED), choose **IN**/**OUT**, and tap a value to edit it.
   Changes apply immediately, without a restart. A function's LED flashes whenever packets are hit.

| Function | Parameters | Default (same as clumsy) |
|---|---|---|
| Lag | Delay 0–15000 ms, Jitter ± ms | 50 ms, 0 |
| Drop | Chance % | 10 |
| Throttle | Time frame 0–1000 ms, Chance %, Drop throttled | 30 ms, 10 |
| Duplicate | Count 2–50, Chance % | 2, 10 |
| Out of order | Chance % | 10 |
| Tamper | Chance %, Redo checksum | 10, yes |
| Set TCP RST | Chance % | 0 |
| Bandwidth | Download (IN) KB/s, Upload (OUT) KB/s | 10, 10 |

**Network presets**

The **NETWORK** row above the functions holds ready-made conditions. Picking one fills in Lag
(with jitter), Drop and Bandwidth for both directions and turns the other functions off; the
filter is kept. Changing any value afterwards shows *Custom*. Values are typical figures, not
measurements of a real network. RTT and jitter are per round trip (each direction gets half).

| Preset (`profile` key) | RTT | Jitter | Loss | Down / Up |
|---|---|---|---|---|
| Off (`off`) | — | — | — | — |
| 2G (GPRS) (`2g`) | 600 ms | ±120 ms | 2% | 50 / 25 kbps |
| EDGE (`edge`) | 400 ms | ±80 ms | 1.5% | 200 / 100 kbps |
| 3G (`3g`) | 200 ms | ±40 ms | 1% | 750 / 250 kbps |
| 4G / LTE (`4g`) | 60 ms | ±15 ms | 0.1% | 12 / 4 Mbps |
| 5G (`5g`) | 30 ms | ±6 ms | 0% | 50 / 10 Mbps |
| Weak Wi-Fi (`weak-wifi`) | 80 ms | ±30 ms | 1% | 1 Mbps / 500 kbps |
| Congested Wi-Fi (`busy-wifi`) | 150 ms | ±80 ms | 5% | 2 / 1 Mbps |
| Satellite (GEO) (`satellite`) | 650 ms | ±30 ms | 0.5% | 5 / 1 Mbps |
| Offline (`offline`) | — | — | 100% | — |

*Offline* keeps the network "connected" but lets nothing through, so requests time out instead of
failing at once.

**Saved profiles, events and scenarios**

The **Profiles** tab (also opened by the key at the end of the NETWORK row) also has:

- **Saved**: while the NETWORK row shows *Custom*, its **SAVE** key asks for a name and keeps every
  function's switches and values (without the filter). Tap a saved profile to apply it; ✕ (tapped twice) deletes it.
- **Events**, one-shot while the VPN runs: *Offline for 10 s*, *2G for 60 s*, *Cut all connections*
  (every open connection gets a TCP reset and UDP sockets are reopened, as when the phone changes
  network).
- **Scenarios** step through presets over time: *Elevator ride* (4G 20s → Offline 15s → 4G 20s),
  *Train through a tunnel* (4G → 2G → Offline → 3G), *Flaky Wi-Fi*, *Wi-Fi to mobile handover*
  (weak Wi-Fi → cut connections → 4G). The NETWORK row shows the running step and a countdown;
  CANCEL stops it. Your own settings are never changed and apply again when it ends.
  Make your own with **+ New scenario** under the list: give it a name, pick how long each step
  holds, then tap networks (or *Cut connections*) in the order they should happen; UNDO removes the
  last step. The same name replaces it; the bin key (tapped twice) deletes it. Over adb the same
  steps are written `4g:10,offline:5,cut`.
- **IP version**: *IPv4 only* behaves like a network without IPv6: IPv6 is dropped and DNS AAAA
  lookups are answered empty, to test that the app works on IPv4-only networks. The NETWORK row
  shows *IPv4 only* while it is on.
- **Setup**: EXPORT writes the settings, target apps, saved profiles and scenarios to one JSON file;
  IMPORT reads one back (it replaces the settings and target, and adds the profiles and scenarios).

**Packet capture**

The **CAPTURE** row records the target app's packets to a `.pcap` file (raw IP, opens in
Wireshark): ● starts, ■ stops, and the list key opens the saved captures (the **Traffic** tab). Tap a capture for SHARE
or DELETE (tapped twice). Outgoing packets are recorded as the app sent them and incoming ones as it
received them, so a capture shows the network the app experienced; up to 100 MB per file.

**Indicators**

- Header: a green LED means the VPN is on and the functions are working. `IN`/`OUT` count the
  target app's incoming and outgoing packets since Start. `PAUSED` shows while paused.
- Function keys: lit green with an LED while the function is on. The LED flashes whenever a packet
  is actually hit. No flashing means no traffic matches the target, filter or chosen direction.
- Filter field: a red border and a message below it mean the expression is invalid. The previous
  filter stays in use until the expression is fixed.

**Tips**

- Avoid a Chance of 100% (Drop, for example) unless you want the connection dead. Small
  disturbances such as 2–5% drop or 100–300 ms lag are usually enough to surface bugs.
- Quick test: target Chrome, filter `tcp 443`, enable Lag 500 ms, then open a website. Pages load
  slowly and the Lag LED flashes.
- For games and real-time apps, start from the *Game UDP* preset so DNS and HTTPS are left alone.

## Filter

Limit the disturbance to certain servers, ports or protocols of the target app, much like clumsy's
WinDivert filter. Examples: `udp port 7777`, `host api.example.com`,
`tcp 443 and not host cdn.example.com`. Packets that do not match pass untouched. The key to the
right of the field opens presets and a list of hosts the target app has just contacted. Full
syntax, how host names are recognised, and the limitations are in [docs/filter.md](docs/filter.md).

## Notification & floating panel

While the VPN is on, a persistent notification (foreground service) shows the target and the
enabled functions:

- **Pause / Resume**: all functions are bypassed for now (traffic passes as it is). The tunnel and
  open connections stay up, so you can compare normal and degraded conditions without a restart.
- **Stop**: turns off the VPN, the notification and the panel.
- **Tap the notification**: opens a control panel floating over the app under test, much like the
  volume panel. The app underneath keeps running (no `onPause`, and it keeps focus except while you
  type a value). Tap outside the panel, the ✕ key (twice) or Back to close it. The panel needs the
  *Display over other apps* permission; without it, the first tap opens that permission page. On an
  emulator or test device you can grant it over adb:
  `adb shell appops set dev.clumsydroid SYSTEM_ALERT_WINDOW allow`
- **Quick Settings tile "Clumsy"**: add it by editing Quick Settings (the pencil icon). While the VPN
  is on, the tile shows *Impairing* or *Paused* and tapping it opens the panel. While the VPN is off,
  it shows *Off* and tapping it opens Clumsy. The shade has to close for the panel to be seen, and
  Android only allows that through an activity, so the app under test gets a brief
  `onPause`/`onResume` when the panel is opened from the tile (not when opened from the
  notification). Add the tile over adb: `adb shell cmd statusbar add-tile dev.clumsydroid/.PanelTileService`
- Android 13+: notification permission is requested on Start. Without it the VPN still runs; only
  the notification is hidden.

Because it runs as a foreground service (and the system binds the VPN), the process is not killed
when the app under test runs full screen or when Clumsy is swiped away from Recents. The exception
is ROMs with aggressive battery savers (Xiaomi, Oppo, Vivo, and others): set Clumsy's battery usage
to *No restrictions* there. If the process is still killed, the VPN goes with it, traffic returns
to normal (it is not blocked), and the notification disappears as a sign.

## Use with AI agents

Everything an agent needs (install, adb commands, reply format, recipes, gotchas) is in
[`skills/clumsy/SKILL.md`](skills/clumsy/SKILL.md). Copy one of these:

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
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a cancel
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a cut      # reset every open connection now

# Packet capture; status shows the file under "capture"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture-stop
adb exec-out run-as dev.clumsydroid cat files/captures/<file>.pcap > app.pcap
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
| `profile` | a [network preset](#using-the-app) key (`3g`, `4g`, `offline`, ...) or a saved profile name (applied before the other keys) |
| `ipv6` | `off` = IPv4 only (IPv6 dropped, AAAA answered empty); `on` = back to normal |
| `<function>_dir` | `in` / `out` / `both` |
| `off` | `lag,drop,...` or `all` |
| `clear` | `true` = start from defaults |
| `target` (`start` only) | package name, up to 5 separated by commas (`com.a,com.b`), or `all` |
| `filter` | a [filter](#filter) expression, or `all` to clear it |

Any value turns its function on; `off` turns it off.

Values containing spaces need two layers of quotes, because `adb shell` splits them again on the
device:

```sh
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es filter "'udp port 7777'"
```

Scenario keys: `offline-10s`, `2g-60s`, `cut`, `elevator`, `tunnel`, `flaky-wifi`, `handover`, or the
name of a scenario you saved. `steps` takes `<preset or saved profile>:<seconds>` and `cut`, separated
by commas.

**In parallel:** Android allows only one active VPN per device, so the config is global. For
several agents at once, give each its own emulator or device (`adb -s <serial>`).

## FAQ

**Lag is much higher than the value I set.**
Lag applies per packet, per direction. With 300 ms on both IN and OUT, one ping (there and back)
gains 600 ms; on an emulator, a 13 ms ping became about 630 ms. A new HTTPS connection needs
several round trips (TCP handshake, TLS handshake, then the request), so the lag adds up. A page
that makes several requests in sequence adds up even more. The parameters control behaviour; they
are not a precise total.

**Does Clumsy add overhead?**
Yes. All of the target app's traffic goes through a userspace TCP/UDP stack, even when no function
is on or packets do not match the filter. It is rarely noticeable, but for clean results target one
app rather than *All apps*.

**A `host ...` filter does not match.**
Host names are learned from DNS answers and HTTPS SNI seen after the VPN starts. Connections opened
before Start have no name, so close and reopen the app after Start. Servers contacted by IP without
TLS have no name either; use `ip` for those. With *Private DNS* on, names come from SNI only.
Details in [docs/filter.md](docs/filter.md). The easiest way: use the app for a moment, then pick
the host from the *Seen hosts* list.

**Traffic suddenly went back to normal.**
Android allows only one active VPN. If another VPN app is turned on, the system revokes Clumsy and
it stops (the notification disappears). The same happens if an aggressive battery saver kills the
process; see [Notification & floating panel](#notification--floating-panel). When Clumsy stops,
traffic returns to normal; it is not blocked.

**The app under test cannot connect at all.**
First check for a function with 100% Chance, a very small Bandwidth, or a high Set TCP RST. Press
Pause in the notification or panel: if the app recovers at once, the impairment settings are the
cause. If not, the app probably uses something not yet supported (see [Limitations](#limitations)),
such as UDP P2P.

**Does it need root, or changes to the app under test?**
No. Clumsy only uses the regular VPN permission, and the app under test needs no changes.

## How it works

```
app ──► TUN ──► Outbound pipeline ──► userspace TCP/UDP stack ──► real sockets ──► internet
app ◄── TUN ◄── Inbound pipeline  ◄──┘
```

- `vpn/`: the VPN layer from [ProxyPin](https://github.com/wanghongenpin/proxypin) (Apache-2.0),
  without the proxy. Its TCP receiver was made strictly in order: missing or reordered segments are
  refused with a duplicate ACK, so the app's TCP retransmits and the stream is never corrupted.
- `impair/`: clumsy's functions, rewritten from the behaviour of
  [clumsy's source](https://github.com/jagt/clumsy) in the same order
  (lag → drop → throttle → duplicate → ood → tamper → reset → bandwidth).

### Differences from clumsy

- **Inbound TCP is not really dropped.** This stack cannot retransmit to the app, so "lost" inbound
  TCP packets (drop, drop throttled, tamper without checksum) are delivered late, after a real
  retransmit delay (RTO 200 ms, doubling on each further loss). The effect on the app is the same.
  Outbound and UDP packets are really dropped.
- **Bandwidth** uses a queue (pacing), not drops.
- Outbound tamper without *Redo checksum* is a drop (the real receiver would discard it anyway).

### Limitations

- IPv4 and IPv6. When the network has no IPv6, IPv6 is routed in and dropped, and DNS AAAA
  queries get an empty answer so apps go straight to IPv4. *Private DNS* (DoT) bypasses that
  empty-AAAA answer, so on such a network turn it off while testing. IPv6 fragments and IPsec are
  dropped.
- UDP: one socket per destination. Client-server games and QUIC work; P2P/NAT hole punching and
  fragmented datagrams (larger than the 1500 MTU) are not supported yet.
- An RST injected inbound does not close the upstream socket (it stays until the server closes it).
- Inherited from ProxyPin: a FIN from the app closes the upstream socket at once (no half-close).

## License

See `NOTICE` and `LICENSE-ProxyPin`. Based on the idea and behaviour of
[clumsy](https://github.com/jagt/clumsy) by Chen Tao (MIT). Icons from [Lucide](https://lucide.dev) (ISC).
