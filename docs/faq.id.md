# FAQ

[English](faq.md) · **Bahasa Indonesia**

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
Bila *Private DNS* aktif, nama hanya dikenali dari SNI. Detailnya di [docs/filter.id.md](filter.id.md).
Cara paling mudah: pakai aplikasinya sebentar, lalu pilih host dari daftar *Seen hosts*.

**Traffic tiba-tiba normal lagi.**
Android hanya mengizinkan satu VPN aktif. Jika aplikasi VPN lain dinyalakan, Clumsy dicabut
sistem dan berhenti sendiri (notifikasinya hilang). Hal yang sama terjadi bila prosesnya
dimatikan oleh battery saver ROM tertentu; lihat [Notifikasi & panel melayang](manual.id.md#notifikasi--panel-melayang).
Saat Clumsy berhenti, traffic kembali normal, bukan terblokir.

**Aplikasi yang diuji tidak bisa terhubung sama sekali.**
Cek dulu apakah ada fungsi dengan Chance 100%, Bandwidth yang sangat kecil, atau Set TCP RST
yang tinggi. Tekan Pause di notifikasi atau panel: jika aplikasinya langsung normal, penyebabnya
adalah pengaturan gangguan. Jika tetap tidak bisa, kemungkinan aplikasinya memakai sesuatu yang
belum didukung (lihat [Batasan](how-it-works.id.md#batasan)), misalnya UDP P2P.

**Apakah perlu root atau perubahan di aplikasi yang diuji?**
Tidak. Clumsy hanya memakai izin VPN biasa, dan aplikasi yang diuji tidak perlu diubah.
