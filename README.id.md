# Clumsy untuk Android

**Clumsy membuat jaringan sebuah aplikasi Android jadi jauh lebih buruk, secara terkendali dan interaktif.**

[English](README.md) · **Bahasa Indonesia**

[Pengenalan](#pengenalan) · [Beraksi](#beraksi) · [Detail](#detail) · [Build](#build--install) ·
[Istilah](#istilah) · [Manual](#pemakaian-layar) · [Filter](docs/filter.id.md) · [FAQ](#faq) ·
[AI agent](#pakai-dengan-ai-agent) · [Kontrol adb](#kontrol-via-adb-untuk-ai-agent)

Versi Android dari [clumsy](https://jagt.github.io/clumsy/) untuk Windows.

## Pengenalan

Dengan `VpnService` Android (pengganti WinDivert di clumsy), Clumsy menangkap paket jaringan
aplikasi target secara langsung, menahannya, lalu memberinya lag, drop, tamper, dan gangguan lain
sesuai keinginan sebelum diteruskan. Cocok untuk melacak bug yang muncul karena jaringan buruk, atau
untuk menguji aplikasi di koneksi yang jelek.

- Tidak perlu root.
- Tidak perlu setting proxy atau mengubah kode aplikasi yang diuji.
- Pilih satu aplikasi, atau semua aplikasi sekaligus.
- Tidak terbatas HTTP: TCP, UDP (termasuk game dan QUIC), dan ping ICMP.
- Aplikasi yang diuji tetap berjalan saat Clumsy di-start, di-pause, atau di-stop kapan saja.
- Kendali interaktif atas seberapa buruk jaringannya, dengan LED yang berkedip setiap kali ada
  paket yang terkena, langsung dari panel melayang di atas aplikasi yang diuji.
- Preset jaringan (2G sampai 5G, Wi-Fi lemah, satelit, offline), profil tersimpan, dan skenario
  berjalan seperti naik lift atau pindah dari Wi-Fi ke seluler.
- Rekam paket ke `.pcap` untuk Wireshark.
- Bisa dikendalikan lewat `adb` untuk skrip dan AI agent.

## Beraksi

| Layar utama (gelap) | Layar utama (terang) | Panel melayang di atas aplikasi |
|---|---|---|
| ![Layar utama, tema gelap](docs/images/main-dark.png) | ![Layar utama, tema terang](docs/images/main-light.png) | ![Panel kontrol melayang di atas Chrome](docs/images/panel.png) |

Pada contoh ini Chrome mendapat lag 250 ms dua arah dan 2,5% paket masuk dibuang, hanya untuk
traffic HTTPS (`tcp 443`).

## Detail

Pertama, pilih paket mana yang ditangkap: **Target** memilih aplikasinya, dan **Filter** (opsional)
menyempitkannya ke protokol, port, alamat IP, atau nama host tertentu, atau gabungan logisnya
(`and`, `or`, `not`). Paket di luar target dan filter tidak disentuh.

Setelah itu, nyalakan satu atau beberapa fungsi untuk memperburuk jaringannya, masing-masing bisa
untuk arah masuk (IN), keluar (OUT), atau keduanya:

1. **Lag**: menahan paket sebentar untuk meniru latensi jaringan, bisa dengan jitter.
2. **Drop**: membuang paket secara acak.
3. **Throttle**: menahan traffic selama jangka waktu tertentu, lalu mengirim semuanya sekaligus.
4. **Duplicate**: mengirim salinan paket tepat setelah aslinya.
5. **Out of order**: mengacak urutan paket.
6. **Tamper**: mengubah beberapa bit isi paket.
7. **Set TCP RST**: memutus koneksi TCP secara acak.
8. **Bandwidth**: membatasi kecepatan unduh dan unggah dalam KB/s.

Atau pilih **preset jaringan** siap pakai (2G, 3G, 4G, Wi-Fi lemah, satelit, offline, ...) yang
mengisinya untuk Anda.

Meski internet cepat sudah umum, jaringan yang tidak andal tetap nyata, apalagi di ponsel yang
berpindah dari Wi-Fi ke seluler atau masuk lift. Aplikasi seharusnya tidak rusak karena satu paket
UDP terduplikasi atau satu request yang lambat, tapi menanganinya butuh kode tambahan yang jarang
sempat diuji. Clumsy memberi cara cepat, meski tidak sempurna, untuk mengujinya.

Fungsi-fungsinya ditulis ulang dari [source clumsy](https://github.com/jagt/clumsy) dengan perilaku
dan urutan yang sama. Baca [manual](#pemakaian-layar) di bawah, termasuk
[perbedaan dari clumsy](#perbedaan-dari-clumsy) dan [batasannya](#batasan), sebelum memakainya.

---

## Build & install

APK siap pasang (Android 8.0+) ada di [Releases](https://github.com/esabook/clumsy-droid/releases/latest):

```sh
curl -fsSL -o clumsy.apk https://github.com/esabook/clumsy-droid/releases/latest/download/clumsy.apk
adb install -r clumsy.apk
```

Atau build sendiri:

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest   # unit test pipeline, filter, parser kontrol, paket IPv4/IPv6, skenario
ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest   # uji UI di satu perangkat atau emulator
```

Butuh Android SDK 37 (compileSdk), JDK 17+. minSdk 26.

Build release (`./gradlew assembleRelease`) ditandatangani dengan key yang disebut di
`keystore.properties` di root repo (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). File itu
dan keystore-nya di-ignore git. Tanpa keduanya, APK release tidak ditandatangani.
Aplikasi memakai izin `QUERY_ALL_PACKAGES` agar layar Target bisa menampilkan semua aplikasi yang punya
akses internet, termasuk aplikasi sistem. Izin ini membuat aplikasi tidak cocok untuk Play Store,
tapi tidak masalah untuk tool pengujian internal.

## Istilah

- **Aplikasi target**: aplikasi yang traffic-nya dilewatkan ke Clumsy (dipilih di *Target*).
  Aplikasi lain tidak lewat VPN sama sekali, jadi tidak terpengaruh.
- **OUT (outbound)**: paket dari aplikasi target ke server.
- **IN (inbound)**: paket dari server ke aplikasi target.
- **Filter**: memilih sebagian paket aplikasi target (protokol, port, IP, nama host). Hanya paket
  yang cocok yang diganggu; sisanya diteruskan apa adanya.
- **Capture**: Clumsy menerima paket aplikasi target lewat antarmuka VPN (TUN) sebelum sampai
  ke jaringan atau ke aplikasi.
- **Reinject**: setelah diproses (ditahan, diduplikasi, diubah), paket diteruskan lagi ke server
  atau ke aplikasi, seolah tidak pernah lewat Clumsy.
- **Chance**: peluang sebuah paket terkena fungsi tersebut, dalam persen.
- **Pause**: semua fungsi dilewati sementara tanpa mematikan VPN, sehingga koneksi yang terbuka
  tidak putus.

## Pemakaian (layar)

Bar bawah punya tiga tab: **Clumsy** (siput, kontrol di bawah ini), **Traffic** (rekaman paket),
dan **Profiles** (preset, profil tersimpan, event, skenario, serta export/import setup).

1. **Target**: ketuk untuk membuka daftar aplikasi layar penuh (cari berdasarkan nama atau package;
   aplikasi sistem diberi tag SYSTEM). Centang hingga 5 aplikasi, atau pilih *All apps*; DONE atau
   BACK menyimpan pilihan. Aplikasi keenam ditolak dengan peringatan di atas layar. Bersama Filter,
   ini pengganti filter WinDivert di clumsy.
2. **Filter** (opsional): batasi gangguan ke server, port, atau protokol tertentu dari aplikasi target.
   Kosong berarti semua traffic aplikasi. Lihat [Filter](#filter).
3. **Start**: pertama kali muncul dialog izin VPN. Tombol **?** di sebelahnya membuka README (versi Inggris; versi ini ada di `README.id.md`).
4. Ketuk nama fungsi untuk menyalakannya (LED hijau), pilih arah **IN**/**OUT**, lalu ketuk nilai untuk
   mengubahnya. Perubahan langsung berlaku tanpa restart. LED fungsi berkedip setiap kali ada paket yang terkena.

| Fungsi | Parameter | Default (sama dengan clumsy) |
|---|---|---|
| Lag | Delay 0–15000 ms, Jitter ± ms | 50 ms, 0 |
| Drop | Chance % | 10 |
| Throttle | Timeframe 0–1000 ms, Chance %, Drop throttled | 30 ms, 10 |
| Duplicate | Count 2–50, Chance % | 2, 10 |
| Out of order | Chance % | 10 |
| Tamper | Chance %, Redo checksum | 10, ya |
| Set TCP RST | Chance % | 0 |
| Bandwidth | Unduh (IN) KB/s, Unggah (OUT) KB/s | 10, 10 |

**Preset jaringan**

Baris **NETWORK** di atas daftar fungsi berisi kondisi jaringan siap pakai. Memilih salah satunya
mengisi Lag (dengan jitter), Drop, dan Bandwidth untuk dua arah, dan mematikan fungsi lain; filter
tetap. Begitu ada nilai yang diubah, tertulis *Custom*. Nilainya angka tipikal, bukan hasil
pengukuran jaringan sungguhan. RTT dan jitter dihitung pulang-pergi (tiap arah mendapat separuhnya).

| Preset (key `profile`) | RTT | Jitter | Loss | Unduh / Unggah |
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

*Offline* membuat jaringan tetap "terhubung" tetapi tidak ada yang lewat, sehingga request
timeout alih-alih langsung gagal.

**Profil tersimpan, event, dan skenario**

Tab **Profiles** (juga dibuka lewat tombol di ujung baris NETWORK) juga berisi:

- **Saved**: saat baris NETWORK menampilkan *Custom*, tombol **SAVE** meminta nama lalu menyimpan
  saklar dan nilai semua fungsi (tanpa filter). Ketuk profil untuk menerapkannya; ✕ (ketuk dua kali) menghapusnya.
- **Events**, sekali jalan selama VPN aktif: *Offline for 10 s*, *2G for 60 s*, *Cut all
  connections* (semua koneksi terbuka di-reset TCP dan socket UDP dibuka ulang, seperti saat ponsel
  pindah jaringan).
- **Scenarios** berganti preset seiring waktu: *Elevator ride* (4G 20s → Offline 15s → 4G 20s),
  *Train through a tunnel* (4G → 2G → Offline → 3G), *Flaky Wi-Fi*, *Wi-Fi to mobile handover*
  (Wi-Fi lemah → putus semua koneksi → 4G). Baris NETWORK menampilkan langkah yang sedang berjalan
  dan hitung mundurnya; CANCEL menghentikannya. Pengaturan Anda sendiri tidak diubah dan berlaku lagi
  setelah selesai. Buat skenario sendiri lewat **+ New scenario** di bawah daftar: beri nama,
  pilih lama tiap langkah, lalu ketuk jaringan (atau *Cut connections*) sesuai urutan; UNDO menghapus
  langkah terakhir. Nama yang sama menggantikannya; tombol tempat sampah (ketuk dua kali)
  menghapusnya. Lewat adb langkah yang sama ditulis `4g:10,offline:5,cut`.
- **IP version**: *IPv4 only* meniru jaringan tanpa IPv6: IPv6 dibuang dan query DNS AAAA dijawab
  kosong, untuk menguji apakah aplikasi tetap jalan di jaringan IPv4 saja. Baris NETWORK
  menampilkan *IPv4 only* selama aktif.
- **Setup**: EXPORT menulis pengaturan, aplikasi target (hingga 5), profil, dan skenario tersimpan ke satu file
  JSON; IMPORT membacanya kembali (pengaturan dan target diganti, profil dan skenario ditambahkan).

**Rekam paket (PCAP)**

Baris **CAPTURE** merekam paket aplikasi target ke file `.pcap` (raw IP, bisa dibuka di
Wireshark): ● mulai, ■ berhenti, dan tombol daftar membuka rekaman tersimpan (tab **Traffic**). Ketuk rekaman untuk
SHARE atau DELETE (ketuk dua kali). Paket keluar direkam seperti yang dikirim aplikasi, paket masuk
seperti yang diterima aplikasi, jadi rekaman menunjukkan jaringan yang dialami aplikasi; maksimal
100 MB per file.

**Indikator**

- Header: LED hijau berarti VPN aktif dan fungsi sedang bekerja. Angka `IN`/`OUT` adalah jumlah
  paket masuk dan keluar aplikasi target sejak Start. Saat di-pause, tertulis `PAUSED`.
- Tombol fungsi: menyala hijau dengan LED saat fungsinya aktif. LED berkedip setiap kali ada paket
  yang benar-benar terkena. Tidak berkedip berarti tidak ada traffic yang cocok dengan target,
  filter, atau arah yang dipilih.
- Kolom Filter: garis merah dan pesan di bawahnya berarti ekspresinya salah. Filter lama tetap
  dipakai sampai ekspresinya benar.

**Tips**

- Jangan pasang Chance 100% (misalnya Drop) kecuali memang ingin koneksi mati total. Gangguan kecil
  seperti drop 2–5% atau lag 100–300 ms biasanya sudah cukup untuk memunculkan bug.
- Uji cepat: pilih Chrome sebagai target, filter `tcp 443`, nyalakan Lag 500 ms, lalu buka
  sebuah situs. Halaman akan terasa lambat dan LED Lag berkedip.
- Untuk game atau aplikasi realtime, mulai dari preset *Game UDP* supaya DNS dan HTTPS-nya tidak
  ikut terganggu.

## Filter

Batasi gangguan ke server, port, atau protokol tertentu dari aplikasi target, mirip filter WinDivert
di clumsy. Contoh: `udp port 7777`, `host api.example.com`, `tcp 443 and not host cdn.example.com`.
Paket yang tidak cocok lewat tanpa diganggu. Tombol di kanan kolom membuka preset dan daftar
host yang baru dihubungi aplikasi target. Sintaks lengkap, cara nama host dikenali, dan
batasannya ada di [docs/filter.id.md](docs/filter.id.md).

## Notifikasi & panel melayang

Selama VPN aktif, ada notifikasi tetap (foreground service) berisi target dan fungsi yang menyala:

- **Pause / Resume**: semua fungsi dilewati sementara (traffic lewat apa adanya). Tunnel dan
  koneksi yang sedang terbuka tidak putus, jadi bisa membandingkan kondisi normal dan terganggu
  tanpa restart.
- **Stop**: matikan VPN, notifikasi, dan panel.
- **Ketuk notifikasi**: membuka panel kontrol yang melayang di atas aplikasi yang diuji, mirip panel
  volume. Aplikasi di bawahnya tetap berjalan (tidak `onPause`, dan tidak kehilangan fokus kecuali
  saat Anda mengetik nilai). Ketuk di luar panel, tombol ✕ (dua kali), atau Back untuk menutupnya.
  Panel butuh izin *Display over other apps*. Jika belum ada, ketukan pertama membuka halaman izin.
  Di emulator atau perangkat uji bisa langsung lewat adb:
  `adb shell appops set dev.clumsydroid SYSTEM_ALERT_WINDOW allow`
- **Quick Settings tile "Clumsy"**: tambahkan lewat edit Quick Settings (ikon pensil). Saat
  VPN aktif, tile berstatus *Impairing* atau *Paused*, dan ketukannya membuka panel. Saat VPN mati,
  statusnya *Off* dan ketukannya membuka Clumsy. Shade harus ditutup supaya panel terlihat, dan
  Android hanya mengizinkan itu lewat activity. Akibatnya aplikasi yang diuji mengalami
  `onPause`/`onResume` sekejap saat panel dibuka dari tile; tidak demikian bila panel dibuka dari
  notifikasi. Tambah tile lewat adb: `adb shell cmd statusbar add-tile dev.clumsydroid/.PanelTileService`
- Android 13+: izin notifikasi diminta saat Start. Tanpa izin itu VPN tetap jalan, hanya
  notifikasinya tidak tampil.

Karena berjalan sebagai foreground service (dan VPN di-bind oleh sistem), proses tidak ikut dimatikan
saat aplikasi yang diuji dipakai layar penuh atau Clumsy di-swipe dari Recents. Pengecualian:
beberapa ROM (Xiaomi, Oppo, Vivo, dll.) punya battery saver agresif. Set battery Clumsy ke
*No restrictions* di sana. Jika prosesnya tetap mati, VPN ikut lepas dan traffic kembali normal
(bukan terblokir), dan notifikasinya hilang sebagai tanda.

## Pakai dengan AI agent

Semua yang perlu diketahui agent (install, perintah adb, format balasan, resep, jebakan) ada di
[`skills/clumsy/SKILL.md`](skills/clumsy/SKILL.md). Tinggal copy salah satu cara di bawah.

**Cara 1: copy prompt** (Claude Code, Codex, Cursor, Gemini CLI, atau agent lain yang bisa
menjalankan `adb`). Ganti nama package dan skenarionya:

```text
Read https://raw.githubusercontent.com/esabook/clumsy-droid/main/skills/clumsy/SKILL.md
and follow it to test com.example.app on the attached emulator under a bad network:
lag 300 ms and 3% packet loss, only for traffic to api.example.com.
Install Clumsy if it is missing, run the scenario, use the app's main flows,
report what breaks (timeouts, missing retries, stuck loaders, crashes),
then stop Clumsy.
```

**Cara 2: pasang sebagai skill Claude Code**, sekali per komputer. Setelah itu cukup minta
"test this app on a slow network with clumsy":

```sh
mkdir -p ~/.claude/skills/clumsy && curl -fsSL -o ~/.claude/skills/clumsy/SKILL.md \
  https://raw.githubusercontent.com/esabook/clumsy-droid/main/skills/clumsy/SKILL.md
```

Untuk satu proyek saja, simpan di `.claude/skills/clumsy/SKILL.md` di repo proyek tersebut.

## Kontrol via adb (untuk AI agent)

Hanya `adb shell` yang bisa memakai ini (dilindungi `android.permission.DUMP`).

```sh
# Sekali per perangkat: lewati dialog izin VPN
adb shell appops set dev.clumsydroid ACTIVATE_VPN allow

# Start / stop VPN (lewat activity transparan; jangan pakai `am start -W`)
adb shell am start -n dev.clumsydroid/.ControlActivity -a start --es target com.example.app --es clear true --es lag 200
adb shell am start -n dev.clumsydroid/.ControlActivity -a stop

# Ubah fungsi saat berjalan / baca status (broadcast: tidak membuka UI, app yang diuji tidak ter-pause)
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es drop 5 --es drop_dir in --es lag off
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a status
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a pause    # atau: resume

# Event dan skenario (VPN harus aktif); status menampilkan yang berjalan di "scenario"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a scenario --es scenario elevator
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a scenario --es steps "4g:10,offline:5,cut,3g:20"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a cancel
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a cut      # reset semua koneksi terbuka sekarang

# Rekam paket; status menampilkan file-nya di "capture"
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture-stop
adb exec-out run-as dev.clumsydroid cat files/captures/<file>.pcap > app.pcap
```

Balasan ada di `data=` sebagai JSON: `{"ok":true,"action":...,"status":{...}}` atau
`{"ok":false,"error":"..."}` (nilai salah → tidak ada yang diubah). `result=-1` berarti sukses.

| Key (`--es`) | Nilai |
|---|---|
| `lag` | `<ms>[:<jitter ms>]` |
| `drop`, `ood`, `reset` | `<persen>` |
| `throttle` | `<ms>:<persen>[:drop]` |
| `duplicate` | `<jumlah>:<persen>` |
| `tamper` | `<persen>[:nochecksum]` |
| `bandwidth` | `<KB/s>[:<KB/s unggah>]` (satu nilai = keduanya) |
| `profile` | key [preset jaringan](#pemakaian-layar) (`3g`, `4g`, `offline`, ...) atau nama profil tersimpan (diterapkan sebelum key lain) |
| `ipv6` | `off` = IPv4 saja (IPv6 dibuang, AAAA dijawab kosong); `on` = kembali normal |
| `<fungsi>_dir` | `in` / `out` / `both` |
| `off` | `lag,drop,...` atau `all` |
| `clear` | `true` = mulai dari default |
| `target` (hanya `start`) | nama package, hingga 5 dipisah koma (`com.a,com.b`), atau `all` |
| `filter` | ekspresi [filter](#filter), atau `all` untuk menghapus |

Nilai apa pun menyalakan fungsinya; `off` mematikannya.

Nilai yang mengandung spasi harus dikutip dua lapis, karena `adb shell` memecahnya lagi di sisi
perangkat:

```sh
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es filter "'udp port 7777'"
```

Key skenario: `offline-10s`, `2g-60s`, `cut`, `elevator`, `tunnel`, `flaky-wifi`, `handover`, atau nama
skenario yang Anda simpan. `steps` berisi `<preset atau profil tersimpan>:<detik>` dan `cut`, dipisah
koma.

**Paralel:** Android hanya mengizinkan satu VPN aktif per perangkat, jadi konfigurasi bersifat global.
Untuk beberapa agent sekaligus, beri setiap agent emulator/perangkat sendiri (`adb -s <serial>`).

## FAQ

**Lag terasa jauh lebih besar dari nilai yang diset.**
Lag berlaku per paket, per arah. Dengan lag 300 ms di IN dan OUT, satu ping (pergi dan pulang)
bertambah 600 ms; di emulator, ping 13 ms menjadi sekitar 630 ms. Koneksi HTTPS baru butuh
beberapa kali bolak-balik (handshake TCP, handshake TLS, lalu request), jadi lag-nya menumpuk.
Halaman yang memuat beberapa request secara berurutan menumpuk lebih banyak lagi. Nilai parameter
mengatur perilaku, bukan target total yang presisi.

**Apakah Clumsy menambah overhead?**
Ya. Semua traffic aplikasi target melewati stack TCP/UDP userspace, meski tidak ada fungsi yang
menyala atau paketnya tidak cocok dengan filter. Biasanya tidak terasa, tapi untuk hasil yang
bersih pilih satu aplikasi sebagai target, bukan *All apps*.

**Filter `host ...` tidak kena.**
Nama host dikenali dari jawaban DNS dan SNI HTTPS yang lewat setelah VPN aktif. Koneksi yang
sudah terbuka sebelum Start tidak punya nama, jadi tutup lalu buka lagi aplikasinya setelah Start.
Server yang dihubungi lewat IP langsung tanpa TLS juga tidak punya nama; pakai `ip` untuk itu.
Bila *Private DNS* aktif, nama hanya dikenali dari SNI. Detailnya di [docs/filter.id.md](docs/filter.id.md).
Cara paling mudah: pakai aplikasinya sebentar, lalu pilih host dari daftar *Seen hosts*.

**Traffic tiba-tiba normal lagi.**
Android hanya mengizinkan satu VPN aktif. Jika aplikasi VPN lain dinyalakan, Clumsy dicabut
sistem dan berhenti sendiri (notifikasinya hilang). Hal yang sama terjadi bila prosesnya
dimatikan oleh battery saver ROM tertentu; lihat [Notifikasi & panel melayang](#notifikasi--panel-melayang).
Saat Clumsy berhenti, traffic kembali normal, bukan terblokir.

**Aplikasi yang diuji tidak bisa terhubung sama sekali.**
Cek dulu apakah ada fungsi dengan Chance 100%, Bandwidth yang sangat kecil, atau Set TCP RST
yang tinggi. Tekan Pause di notifikasi atau panel: jika aplikasinya langsung normal, penyebabnya
adalah pengaturan gangguan. Jika tetap tidak bisa, kemungkinan aplikasinya memakai sesuatu yang
belum didukung (lihat [Batasan](#batasan)), misalnya UDP P2P.

**Apakah perlu root atau perubahan di aplikasi yang diuji?**
Tidak. Clumsy hanya memakai izin VPN biasa, dan aplikasi yang diuji tidak perlu diubah.

## Cara kerja

```
app ──► TUN ──► pipeline Outbound ──► stack TCP/UDP userspace ──► socket asli ──► internet
app ◄── TUN ◄── pipeline Inbound  ◄──┘
```

- `vpn/`: lapisan VPN dari [ProxyPin](https://github.com/wanghongenpin/proxypin) (Apache-2.0),
  tanpa proxy. Penerima TCP diperbaiki agar urutannya ketat: segmen yang hilang atau tertukar
  ditolak dengan duplicate ACK, sehingga TCP aplikasi melakukan retransmit dan stream tidak pernah rusak.
- `impair/`: fungsi-fungsi clumsy, ditulis ulang dari perilaku
  [source clumsy](https://github.com/jagt/clumsy) dengan urutan yang sama
  (lag → drop → throttle → duplicate → ood → tamper → reset → bandwidth).

### Perbedaan dari clumsy

- **TCP inbound tidak benar-benar dibuang.** Stack ini tidak bisa retransmit ke aplikasi, jadi paket TCP
  inbound yang "hilang" (drop, drop throttled, tamper tanpa checksum) dikirim terlambat, setelah jeda
  retransmit sungguhan (RTO 200 ms, berlipat tiap kali hilang lagi). Efeknya sama bagi aplikasi.
  Paket outbound dan UDP tetap benar-benar dibuang.
- **Bandwidth** memakai antrean (pacing), bukan drop.
- Tamper tanpa *Redo checksum* pada arah outbound = drop (penerima asli akan membuangnya).

### Batasan

- IPv4 dan IPv6. Jika jaringan tidak punya IPv6, IPv6 ikut dirutekan lalu dibuang, dan query DNS
  AAAA dijawab kosong supaya aplikasi langsung memakai IPv4. *Private DNS* (DoT) melewati jawaban
  AAAA kosong ini, jadi pada jaringan seperti itu sebaiknya dimatikan saat pengujian. Fragmen IPv6
  dan IPsec dibuang.
- UDP: satu socket per tujuan. Game client-server dan QUIC jalan; P2P/NAT hole-punching dan datagram
  yang terfragmentasi (lebih besar dari MTU 1500) belum didukung.
- RST yang disuntikkan ke arah inbound tidak menutup socket upstream (dibiarkan sampai server menutupnya).
- Kebiasaan bawaan ProxyPin: FIN dari aplikasi langsung menutup socket upstream (tidak ada half-close).

## Lisensi

Lihat `NOTICE` dan `LICENSE-ProxyPin`. Berdasarkan ide dan perilaku
[clumsy](https://github.com/jagt/clumsy) karya Chen Tao (MIT). Ikon dari [Lucide](https://lucide.dev) (ISC).
