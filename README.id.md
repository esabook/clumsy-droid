# Clumsy untuk Android

**Membuat jaringan sebuah aplikasi Android jadi lebih buruk, dengan sengaja, terkendali dan interaktif.**

[English](README.md) · **Bahasa Indonesia**

Versi Android dari [clumsy](https://jagt.github.io/clumsy/) untuk Windows: beri lag, drop, throttle,
duplikasi, acak urutan, tamper, reset, dan batasi bandwidth traffic satu aplikasi secara langsung,
tanpa root, proxy, atau mengubah aplikasi yang diuji.

<table>
  <tr>
    <td align="center" width="50%"><img src="docs/images/main-dark.png" width="280" alt="Layar utama, tema gelap"><br><sub>Layar utama</sub></td>
    <td align="center" width="50%"><img src="docs/images/main-light.png" width="280" alt="Layar utama, tema terang"><br><sub>Tema terang</sub></td>
  </tr>
  <tr>
    <td align="center" width="50%"><img src="docs/images/panel.png" width="280" alt="Panel kontrol melayang di atas ChatGPT"><br><sub>Panel melayang</sub></td>
    <td align="center" width="50%"><img src="docs/images/pill.png" width="280" alt="Pill melayang di atas ChatGPT: pause dan buka panel"><br><sub>Pill melayang</sub></td>
  </tr>
  <tr>
    <td align="center" width="50%"><img src="docs/images/profiles.png" width="280" alt="Preset jaringan"><br><sub>Preset</sub></td>
    <td align="center" width="50%"><img src="docs/images/scenarios.png" width="280" alt="Event dan skenario"><br><sub>Skenario</sub></td>
  </tr>
</table>

## Engine Rust (branch ini)

Di branch ini seluruh jalur paket berjalan di Rust ([`rust/clumsy-core`](rust/clumsy-core)):
impairment, stack TCP/UDP userspace dan rekam paket, di satu thread native yang memegang TUN.
Kotlin tetap memegang UI, setelan, skenario dan report, dan berbicara dengan engine beberapa kali
per detik; tidak ada paket yang lewat ke Kotlin. APK yang dirilis (`main`) masih memakai jalur Kotlin.

Diukur di ponsel yang sama (MT6899, build release, download 200 MB lewat tunnel):

| | Jalur Kotlin | Engine Rust |
|---|---|---|
| CPU per MB, tanpa impairment | 201 ms | 41–44 ms |
| CPU per MB, lag 20 ms | 220 ms | 49–59 ms |
| GC per 200 MB | 1,0 s | — |
| APK (3 ABI) | 1,3 MB | 3,5 MB |

Ke arah aplikasi, stack Rust juga mengikuti window TCP, me-retransmit yang belum di-ACK dan
mendukung half-close. Build butuh Rust dan cargo-ndk selain Android SDK: lihat
[Build & install](docs/install.id.md). Detail, metode dan catatan port:
[`rust/clumsy-core/README.md`](rust/clumsy-core/README.md).

## Unduh

**[Unduh APK terbaru](https://github.com/esabook/clumsy-droid/releases/latest/download/clumsy.apk)**
(Android 8.0+) · [Semua rilis](https://github.com/esabook/clumsy-droid/releases)

**Update otomatis:** tambahkan Clumsy ke [Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/esabook/clumsy-droid) (ketuk link-nya dari ponsel, atau tempel
`https://github.com/esabook/clumsy-droid` di *Add app*). Setiap rilis baru akan muncul sebagai update.

## Dokumentasi

- [Build & install](docs/install.id.md)
- [Manual](docs/manual.id.md): istilah, semua fungsi, preset, skenario, rekam paket, report, notifikasi & panel
- [Sintaks filter](docs/filter.id.md)
- [AI agent & kontrol adb](docs/automation.id.md)
- [FAQ](docs/faq.id.md)
- [Cara kerja](docs/how-it-works.id.md): arsitektur, perbedaan dari clumsy, batasan
- [Privasi](docs/privacy.id.md): improvement program (opt-in), dan apa yang tidak pernah dikirim

## Lisensi

[GPL-3.0](LICENSE). Lihat [`NOTICE`](NOTICE) dan [`LICENSE-ProxyPin`](LICENSE-ProxyPin) untuk kode pihak ketiga. Berdasarkan ide dan perilaku
[clumsy](https://github.com/jagt/clumsy) karya Chen Tao (MIT). Ikon dari [Lucide](https://lucide.dev) (ISC).
