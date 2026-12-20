# Privasi

[English](privacy.md)

Clumsy bekerja di ponsel Anda. Trafik yang diganggunya tidak pernah dikirim ke tempat lain.

## Improvement program (opt-in)

Saat pertama dibuka, Clumsy bertanya apakah Anda mau ikut improvement program: mengirim laporan
crash dan ringkasan sesi ke pengembang untuk membantu membuat Clumsy lebih baik. Ini mati kecuali
Anda mengetuk SHARE, dan bisa diubah kapan saja di **Profiles → Improvement program** atau di
**About & help**.
Mematikannya juga menghapus data yang belum terkirim. Build tanpa server penggunaan (misalnya
build dari source) tidak bertanya dan tidak mengirim apa pun.

**Ringkasan sesi**, dikirim saat VPN dihentikan:
- nama package aplikasi target (atau "semua aplikasi")
- per jenis trafik, jumlah paket dan byte: web (TCP 80/443/8080/8443), QUIC (UDP 443), DNS,
  email (port SMTP, POP3, IMAP), UDP lain, TCP lain, ICMP
- fungsi yang aktif, preset bawaan yang dipakai, apakah filter atau IPv4-only aktif
- per run skenario: key skenario bawaan (skenario buatan Anda hanya tercatat "saved" atau
  "steps"), jumlah langkah dan loop, apakah memakai nilai custom atau cut, fixed seed, atau RUN AGAIN
- jumlah pause, cut, next, cancel, capture, panel melayang, membuka report, dan aksi adb
- lama sesi, versi Clumsy, versi Android, merek dan model ponsel
- id instalasi acak yang dibuat saat Anda setuju, dihapus saat Anda menolak

**Laporan crash**, dikirim setelah Clumsy crash: error dan stack trace, versi Clumsy dan Android,
merek dan model ponsel, waktu aplikasi mulai dan crash, serta id instalasi.

**Tidak pernah dikirim:** isi paket, alamat IP atau nama host dari trafik, filter, nama profil
atau skenario tersimpan, capture, report, daftar aplikasi terpasang, atau id akun/perangkat apa pun.

Data hanya dikirim ke server Clumsy sendiri lewat HTTPS, dipakai untuk menentukan apa yang perlu
diperbaiki, disimpan paling lama 12 bulan, dan tidak dibagikan atau dijual. Pertanyaan atau
permintaan penghapusan: https://github.com/esabook/clumsy-droid/issues

## Izin

Lihat [manual](manual.id.md) dan deskripsi toko: VPN (hanya untuk aplikasi target, di perangkat),
query all packages (untuk pemilih aplikasi), tampil di atas aplikasi lain (panel melayang,
opsional), notifikasi.
