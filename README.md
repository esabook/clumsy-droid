# Clumsy for Android

**Makes an Android app's network worse, on purpose, in a controlled and interactive way.**

**English** · [Bahasa Indonesia](README.id.md)

An Android take on [clumsy](https://jagt.github.io/clumsy/) for Windows: lag, drop, throttle,
duplicate, reorder, tamper, reset and bandwidth-cap the traffic of one app, live, without root,
proxy or changes to the app under test.

<table>
  <tr>
    <td align="center" width="50%"><img src="docs/images/main-dark.png" width="280" alt="Main screen, dark theme"><br><sub>Main screen</sub></td>
    <td align="center" width="50%"><img src="docs/images/main-light.png" width="280" alt="Main screen, light theme"><br><sub>Light theme</sub></td>
  </tr>
  <tr>
    <td align="center" width="50%"><img src="docs/images/panel.png" width="280" alt="Floating control panel over ChatGPT"><br><sub>Floating panel</sub></td>
    <td align="center" width="50%"><img src="docs/images/pill.png" width="280" alt="Floating pill over ChatGPT: pause and open the panel"><br><sub>Floating pill</sub></td>
  </tr>
  <tr>
    <td align="center" width="50%"><img src="docs/images/profiles.png" width="280" alt="Network presets"><br><sub>Presets</sub></td>
    <td align="center" width="50%"><img src="docs/images/scenarios.png" width="280" alt="Events and scenarios"><br><sub>Scenarios</sub></td>
  </tr>
</table>

## The Rust engine (this branch)

On this branch the whole packet path runs in Rust ([`rust/clumsy-core`](rust/clumsy-core), on the
generic tunnel in [`rust/tunnel-core`](rust/tunnel-core)):
the impairments, the userspace TCP/UDP stack and the capture, on one native thread that owns the
TUN. Kotlin keeps the UI, settings, scenarios and reports, and talks to the engine a few times a
second; no packet crosses into it. Released APKs (`main`) still use the Kotlin path.

Measured on the same phone (MT6899, release build, 200 MB download through the tunnel):

| | Kotlin path | Rust engine |
|---|---|---|
| CPU per MB, no impairment | 201 ms | 41–44 ms |
| CPU per MB, lag 20 ms | 220 ms | 49–59 ms |
| GC per 200 MB | 1.0 s | — |
| APK (3 ABIs) | 1.3 MB | 3.5 MB |

Towards the app the Rust stack also follows the TCP window, retransmits what was not
acknowledged and supports half-close. Building needs Rust and cargo-ndk besides the Android
SDK: see [Install & build](docs/install.md). Details, method and the port's notes:
[`rust/clumsy-core/README.md`](rust/clumsy-core/README.md).

## Get it

**[Download the latest APK](https://github.com/esabook/clumsy-droid/releases/latest/download/clumsy.apk)**
(Android 8.0+) · [All releases](https://github.com/esabook/clumsy-droid/releases)

**Automatic updates:** add Clumsy to [Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/esabook/clumsy-droid) (tap the link on the phone, or paste
`https://github.com/esabook/clumsy-droid` into *Add app*). Each new release then shows up as an update.

## Docs

- [Install & build](docs/install.md)
- [Manual](docs/manual.md): terms, every function, presets, scenarios, capture, reports, notification & panel
- [Filter syntax](docs/filter.md)
- [AI agents & adb control](docs/automation.md)
- [FAQ](docs/faq.md)
- [How it works](docs/how-it-works.md): architecture, differences from clumsy, limitations
- [Privacy](docs/privacy.md): the opt-in improvement program, and what is never sent

## License

[GPL-3.0](LICENSE). See [`NOTICE`](NOTICE) and [`LICENSE-ProxyPin`](LICENSE-ProxyPin) for third-party code. Based on the idea and behaviour of
[clumsy](https://github.com/jagt/clumsy) by Chen Tao (MIT). Icons from [Lucide](https://lucide.dev) (ISC).
