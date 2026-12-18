# Manual

[English](manual.md) · **Bahasa Indonesia**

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

Bar bawah punya tiga tab: **Clumsy** (siput, kontrol di bawah ini), **Traffic** (rekaman paket dan report),
dan **Profiles** (preset, profil tersimpan, event, skenario, serta export/import setup).

1. **Target**: ketuk untuk membuka daftar aplikasi layar penuh (cari berdasarkan nama atau package;
   aplikasi sistem diberi tag SYSTEM). Centang hingga 5 aplikasi, atau pilih *All apps*; DONE atau
   BACK menyimpan pilihan. Aplikasi keenam ditolak dengan peringatan di atas layar. Bersama Filter,
   ini pengganti filter WinDivert di clumsy.
2. **Filter** (opsional): batasi gangguan ke server, port, atau protokol tertentu dari aplikasi target.
   Kosong berarti semua traffic aplikasi. Lihat [Filter](#filter).
3. **Start**: pertama kali muncul dialog izin VPN. Tombol **?** di sebelahnya membuka manual ini (versi Inggris).
4. Setiap fungsi berupa satu baris: saklar, nama, arah (⇅ keduanya, ↓ in, ↑ out) dan nilai. Geser
   saklar untuk menyalakannya; ketuk barisnya untuk membuka pengaturan: ⓘ menjelaskan fungsinya,
   **INBOUND**/**OUTBOUND** memilih arah, dan kolom isian mengubah nilai. Saat mengedit, satuan
   disembunyikan dan muncul tombol ✓; ✓, Done, Back atau menutup keyboard menyimpan nilai, kolom kosong
   mengembalikan nilai lama, dan nilai di luar batas dipotong ke batasnya. Perubahan langsung berlaku
   tanpa restart. Titik di kenop saklar berkedip setiap kali ada paket yang terkena.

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

Baris **PRESET** di atas daftar fungsi berisi kondisi jaringan siap pakai. Memilih salah satunya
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

Tab **Profiles** (juga dibuka lewat tombol di ujung baris PRESET) juga berisi:

- **Saved**: saat baris PRESET menampilkan *Custom*, tombol **SAVE** meminta nama lalu menyimpan
  saklar dan nilai semua fungsi (tanpa filter). Ketuk profil untuk menerapkannya; ✕ (ketuk dua kali) menghapusnya.
- **Events**, sekali jalan selama VPN aktif: *Offline for 10 s*, *2G for 60 s*, *Cut all
  connections* (semua koneksi terbuka di-reset TCP dan socket UDP dibuka ulang, seperti saat ponsel
  pindah jaringan).
- **Scenarios** berganti preset seiring waktu: *Elevator ride* (4G 20s → Offline 15s → 4G 20s),
  *Train through a tunnel* (4G → 2G → Offline → 3G), *Flaky Wi-Fi*, *Wi-Fi to mobile handover*
  (Wi-Fi lemah → putus semua koneksi → 4G). Tiap baris menampilkan langkah dan total waktunya.
  Saat berjalan, baris PRESET, panel melayang, dan notifikasi menampilkan loop, langkah, sisa waktu,
  dan langkah berikutnya. **Pause** ikut membekukan hitung mundur, dan resume melanjutkan sisa
  waktunya. NEXT mengakhiri langkah saat ini lebih awal. CANCEL menghentikan skenario. Pengaturan
  Anda sendiri tidak diubah dan berlaku lagi setelah selesai.
  Setelah selesai, **Last run** menyediakan RUN AGAIN: langkah, loop, dan seed yang sama.
  Buat skenario sendiri lewat **+ New scenario** di bawah daftar:
  - beri nama dan pilih lama tiap langkah baru;
  - ketuk jaringan, profil tersimpan, *Custom values* (RTT, jitter, loss, kecepatan down dan up),
    atau *Cut connections* sesuai urutan;
  - ▲ ▼ mengubah urutan dan ✕ menghapus satu langkah;
  - **Repeat** mengulang langkah 1 sampai 99 kali dan menampilkan total waktunya.

  EDIT membuka lagi skenario tersimpan; COPY memulai skenario baru dari skenario bawaan. Nama yang
  sama menggantikannya, dan tombol tempat sampah (ketuk dua kali) menghapusnya. Lewat adb langkah
  yang sama ditulis `4g:10,rtt=600/loss=3:20,cut`.
- **Random seed**: drop, jitter, dan pilihan acak lainnya mengikuti sebuah seed. Tiap run memakai
  seed baru, yang tampil di run dan report-nya. Nyalakan **Fixed seed** untuk memakai seed yang sama,
  sehingga trafik yang sama mendapat loss dan delay yang sama lagi. Trafik nyata tidak pernah
  persis sama (timing, retransmit), jadi hasilnya sangat mirip, bukan identik.
- **IP version**: *IPv4 only* meniru jaringan tanpa IPv6: IPv6 dibuang dan query DNS AAAA dijawab
  kosong, untuk menguji apakah aplikasi tetap jalan di jaringan IPv4 saja. Baris PRESET
  menampilkan *IPv4 only* selama aktif.
- **Setup**: EXPORT menulis pengaturan, aplikasi target (hingga 5), profil, dan skenario tersimpan ke satu file
  JSON; IMPORT membacanya kembali (pengaturan dan target diganti, profil dan skenario ditambahkan).

**Rekam paket (PCAP)**

Baris **CAPTURE** merekam paket aplikasi target ke file `.pcap` (raw IP, bisa dibuka di
Wireshark): ● mulai, ■ berhenti, dan tombol daftar membuka rekaman tersimpan (tab **Traffic**). ● juga
bisa ditekan saat VPN mati: perekaman dimulai bersama VPN. **Record every session** (tab Traffic)
memulai rekaman otomatis setiap sesi. Ketuk rekaman untuk SHARE atau DELETE (ketuk dua kali); DELETE ALL
menghapus semuanya. Paket keluar direkam seperti yang dikirim aplikasi, paket masuk
seperti yang diterima aplikasi, jadi rekaman menunjukkan jaringan yang dialami aplikasi; maksimal
100 MB per file.

**Report**

Setiap sesi, dari Start sampai Stop, diukur tiap detik dan disimpan sebagai report HTML saat VPN
berhenti; daftarnya ada di bagian **Reports** pada tab **Traffic**. Ketuk satu untuk OPEN (di
aplikasi), SHARE (sebagai file `.html` yang bisa dibuka di browser mana pun, offline), atau DELETE
(ketuk dua kali). 50 report terakhir disimpan; DELETE ALL menghapus semuanya, dan saklar
**Save a report for each session** mematikan penyimpanan report.

Isi report:

- **Summary** per arah: jumlah paket, data terkirim, throughput rata-rata, paket hilang, dan delay
  yang ditambahkan Clumsy (rata-rata, median, persentil ke-95, maksimum).
- **Over time**: grafik delay tambahan, throughput, dan paket hilang, dengan fase yang berlaku
  sebagai pita di atas (preset, profil tersimpan, pengaturan custom, langkah skenario, atau
  *Paused*) dan event seperti *Cut all connections* sebagai garis putus-putus. Sentuh atau arahkan
  kursor ke grafik untuk melihat nilainya.
- **Phases**: setiap bagian sesi beserta pengaturannya dan delay, loss, serta throughput-nya sendiri,
  sehingga langkah-langkah skenario bisa dibandingkan.
- **Functions**: berapa paket yang dikenai tiap fungsi, plus semua sampel dalam bentuk tabel.

*Delay added* adalah lama paket berada di dalam Clumsy (lag, throttle, antrean bandwidth, dan jeda
retransmit paket TCP masuk yang "hilang"), bukan waktu pulang-pergi ke server. TCP masuk tidak
pernah dibuang (lihat [Perbedaan dari clumsy](how-it-works.id.md#perbedaan-dari-clumsy)), jadi saat
*Offline* ia tampil sebagai delay panjang, bukan loss. Sesi tanpa paket sama sekali tidak menghasilkan report.

**Indikator**

- Header: LED hijau berarti VPN aktif dan fungsi sedang bekerja. Angka `IN`/`OUT` adalah jumlah
  paket masuk dan keluar aplikasi target sejak Start. Saat di-pause, tertulis `PAUSED`.
- Saklar fungsi: hijau saat fungsinya aktif. Titik di kenopnya berkedip setiap kali ada paket
  yang benar-benar terkena. Tidak berkedip berarti tidak ada traffic yang cocok dengan target,
  filter, atau arah yang dipilih.
- Kolom Filter: garis merah dan pesan di bawahnya berarti ekspresinya salah. Filter lama tetap
  dipakai sampai ekspresinya benar.

**Tips**

- Jangan pasang Chance 100% (misalnya Drop) kecuali memang ingin koneksi mati total. Gangguan kecil
  seperti drop 2–5% atau lag 100–300 ms biasanya sudah cukup untuk memunculkan bug.
- Uji cepat: pilih Chrome sebagai target, filter `tcp 443`, nyalakan Lag 500 ms, lalu buka
  sebuah situs. Halaman akan terasa lambat dan titik di saklar Lag berkedip.
- Untuk game atau aplikasi realtime, mulai dari preset *Game UDP* supaya DNS dan HTTPS-nya tidak
  ikut terganggu.

## Filter

Batasi gangguan ke server, port, atau protokol tertentu dari aplikasi target, mirip filter WinDivert
di clumsy. Contoh: `udp port 7777`, `host api.example.com`, `tcp 443 and not host cdn.example.com`.
Paket yang tidak cocok lewat tanpa diganggu. Tombol di kanan kolom membuka preset dan daftar
host yang baru dihubungi aplikasi target. Sintaks lengkap, cara nama host dikenali, dan
batasannya ada di [docs/filter.id.md](filter.id.md).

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
- **Pill melayang**: dengan izin itu, sebuah pill kecil muncul di tepi layar di atas aplikasi lain
  selama VPN aktif: ⏸/▶ untuk pause dan resume, ⤢ membuka panel. Bisa digeser ke atas atau bawah.
  Pill disembunyikan saat Clumsy sendiri atau panel sedang tampil.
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
