# Manual

**English** · [Bahasa Indonesia](manual.id.md)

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
captures and reports) and **Profiles** (presets, saved profiles, events, scenarios and setup export/import).

1. **Target**: tap to open a full-screen app list (search by name or package; system apps are
   tagged SYSTEM). Tick up to 5 apps, or choose *All apps*; DONE or BACK keeps the choice. A sixth
   app is refused with a warning at the top of the screen. Together with Filter, this replaces
   clumsy's WinDivert filter.
2. **Filter** (optional): limit the disturbance to certain servers, ports or protocols of the
   target app. Empty means all of the app's traffic. See [Filter](#filter).
3. **Start**: the first time, Android asks for VPN permission. The **?** key next to it opens this manual.
4. Each function is one line: switch, name, direction (⇅ both, ↓ in, ↑ out) and values. Flip the
   switch to enable it; tap the line to open its settings: ⓘ explains it, **INBOUND**/**OUTBOUND**
   pick the direction, and the fields edit the values. While a field is edited its unit hides and a
   ✓ key appears; ✓, Done, Back or closing the keyboard all save, an empty field keeps the old value
   and a value out of range is clamped. Changes apply immediately, without a restart. The dot on a
   switch's knob flashes whenever packets are hit.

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

The **PRESET** row above the functions holds ready-made conditions. Picking one fills in Lag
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

The **Profiles** tab (also opened by the key at the end of the PRESET row) also has:

- **Saved**: while the PRESET row shows *Custom*, its **SAVE** key asks for a name and keeps every
  function's switches and values (without the filter). Tap a saved profile to apply it; ✕ (tapped twice) deletes it.
- **Events**, one-shot while the VPN runs: *Offline for 10 s*, *2G for 60 s*, *Cut all connections*
  (every open connection gets a TCP reset and UDP sockets are reopened, as when the phone changes
  network).
- **Scenarios** step through presets over time: *Elevator ride* (4G 20s → Offline 15s → 4G 20s),
  *Train through a tunnel* (4G → 2G → Offline → 3G), *Flaky Wi-Fi*, *Wi-Fi to mobile handover*
  (weak Wi-Fi → cut connections → 4G). Each row shows the steps and the total time.
  While one runs, the PRESET row, the floating panel and the notification show the loop, the step,
  the time left and the next step. **Pause** freezes the countdown too, and resume carries on with
  the time that was left. NEXT ends the current step early. CANCEL stops the run. Your own settings
  are never changed and apply again when it ends.
  When it ends, **Last run** offers RUN AGAIN: the same steps, loops and seed.
  Make your own with **+ New scenario** under the list:
  - give it a name and pick how long each new step lasts;
  - tap networks, saved profiles, *Custom values* (RTT, jitter, loss, down and up speed) or
    *Cut connections*, in the order they should happen;
  - ▲ ▼ reorder the steps and ✕ removes one;
  - **Repeat** runs the steps 1 to 99 times and shows the total time.

  EDIT opens a saved scenario again; COPY starts a new one from a built-in. The same name replaces
  it, and the bin key (tapped twice) deletes it. Over adb the same steps are written
  `4g:10,rtt=600/loss=3:20,cut`.
- **Random seed**: drop, jitter and the other random choices follow a seed. Each run takes a new
  one, shown on the run and in its report. Turn on **Fixed seed** to reuse one, so the same traffic
  meets the same losses and delays again. Real traffic never repeats exactly (timing,
  retransmits), so expect closely matching runs, not identical ones.
- **IP version**: *IPv4 only* behaves like a network without IPv6: IPv6 is dropped and DNS AAAA
  lookups are answered empty, to test that the app works on IPv4-only networks. The PRESET row
  shows *IPv4 only* while it is on.
- **Setup**: EXPORT writes the settings, target apps, saved profiles and scenarios to one JSON file;
  IMPORT reads one back (it replaces the settings and target, and adds the profiles and scenarios).

**Packet capture**

The **CAPTURE** row records the target app's packets to a `.pcap` file (raw IP, opens in
Wireshark): ● starts, ■ stops, and the list key opens the saved captures (the **Traffic** tab). ● also works
with the VPN off: recording then starts with the VPN. **Record every session** (Traffic tab) starts one
by itself each time. Tap a capture for SHARE or DELETE (tapped twice); DELETE ALL clears the list. Outgoing packets are recorded as the app sent them and incoming ones as it
received them, so a capture shows the network the app experienced; up to 100 MB per file.

**Reports**

Every session, from Start to Stop, is measured once per second and saved as an HTML report when the
VPN stops; it is listed under **Reports** in the **Traffic** tab. Tap one for OPEN (in the app),
SHARE (as an `.html` file that opens in any browser, offline) or DELETE (tapped twice). The last 50
are kept; DELETE ALL clears them, and the **Save a report for each session** switch turns saving off.

A report holds:

- **Summary** per direction: packets, data delivered, average throughput, packets lost, and the
  delay Clumsy added (average, median, 95th percentile, maximum).
- **Over time**: charts of added delay, throughput and loss, with the phase in force as a band on
  top (preset, saved profile, custom settings, scenario step or *Paused*) and events such as *Cut
  all connections* as dashed lines. Hover or touch a chart for the values.
- **Phases**: each stretch of the session with its settings and its own delay, loss and throughput,
  so the steps of a scenario can be compared side by side.
- **Functions**: how many packets each function acted on, and every sample as a table.

*Delay added* is the time a packet spent inside Clumsy (lag, throttle, the bandwidth queue, and the
retransmit delay of a lost incoming TCP packet), not the round trip to the server. Incoming TCP is
never discarded (see [Differences from clumsy](how-it-works.md#differences-from-clumsy)), so during
*Offline* it shows as long delay rather than loss. A session that carried no packet gives no report.

**Indicators**

- Header: a green LED means the VPN is on and the functions are working. `IN`/`OUT` count the
  target app's incoming and outgoing packets since Start. `PAUSED` shows while paused.
- Function switches: green while the function is on. The dot on the knob flashes whenever a packet
  is actually hit. No flashing means no traffic matches the target, filter or chosen direction.
- Filter field: a red border and a message below it mean the expression is invalid. The previous
  filter stays in use until the expression is fixed.

**Tips**

- Avoid a Chance of 100% (Drop, for example) unless you want the connection dead. Small
  disturbances such as 2–5% drop or 100–300 ms lag are usually enough to surface bugs.
- Quick test: target Chrome, filter `tcp 443`, enable Lag 500 ms, then open a website. Pages load
  slowly and the dot on Lag's switch flashes.
- For games and real-time apps, start from the *Game UDP* preset so DNS and HTTPS are left alone.

## Filter

Limit the disturbance to certain servers, ports or protocols of the target app, much like clumsy's
WinDivert filter. Examples: `udp port 7777`, `host api.example.com`,
`tcp 443 and not host cdn.example.com`. Packets that do not match pass untouched. The key to the
right of the field opens presets and a list of hosts the target app has just contacted. Full
syntax, how host names are recognised, and the limitations are in [docs/filter.md](filter.md).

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
- **Floating pill**: with that permission, a small pill sits at the screen edge over other apps
  while the VPN is on: ⏸/▶ pauses and resumes, ⤢ opens the panel. Drag it up or down. It hides
  while Clumsy itself or the panel is on screen.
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
