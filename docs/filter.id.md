# Filter traffic

[English](filter.md) · **Bahasa Indonesia**

Filter membatasi gangguan Clumsy ke server, port, atau protokol tertentu dari aplikasi target.
Paket yang tidak cocok lewat tanpa diganggu. Kolom kosong berarti semua traffic aplikasi target kena.

Target memilih *aplikasi*; Filter memilih *traffic di dalam aplikasi itu*. Keduanya bersama-sama
menggantikan filter WinDivert di clumsy versi Windows.

Filter selalu dicocokkan dengan ujung **remote** (server): tujuan paket keluar, atau sumber paket
masuk. Karena itu satu filter berlaku sama untuk arah IN maupun OUT.

## Kapan dipakai

- **Game UDP**: hanya koneksi ke game server yang terganggu. Login, chat, dan download asset lewat
  HTTPS tetap normal.
- **Satu backend**: hanya `api.example.com` yang lag atau drop. CDN, analytics, dan crash reporter
  tidak ikut kena.
- **Uji failover**: satu host di-drop 100%, sementara host cadangannya normal.
- **Per protokol**: misalnya hanya DNS (port 53) yang dibuat lambat.

## Sintaks

Tidak peka huruf besar-kecil. Dua syarat yang ditulis berdampingan berarti `and`. Prioritasnya
`not`, lalu `and`, lalu `or`. Pakai tanda kurung untuk urutan lain.

| Sintaks | Arti |
|---|---|
| `tcp`, `udp`, `icmp` | Protokol (`icmp` termasuk ICMPv6). `tcp 443` dan `udp 7000-7100` sekaligus menyebut port |
| `port 443`, `port 7000-7100`, atau angka saja | Port remote, tunggal atau rentang |
| `ip 203.0.113.7`, `ip 10.0.0.0/8`, `ip 2001:db8::/32`, atau alamat saja | Alamat IPv4 atau IPv6, atau CIDR, di sisi remote (rentang IPv4 tidak pernah cocok dengan IPv6, dan sebaliknya) |
| `host example.com` | Host itu dan semua subdomain-nya. `*.example.com` juga boleh |
| `not`, `and`, `or`, `( )` | Logika. Bisa juga ditulis `!`, `&&`, `\|\|` |

| Contoh | Yang terganggu |
|---|---|
| `udp port 7777` | Traffic UDP ke port 7777 |
| `host api.example.com` | Koneksi ke api.example.com dan subdomain-nya |
| `tcp 443 and not host cdn.example.com` | HTTPS, kecuali yang ke CDN |
| `ip 1.1.1.0/24 or ip 8.8.8.8` | Dua blok alamat sekaligus |
| `not icmp` | Semua, kecuali ping |

Filter yang tidak valid tidak diterapkan. Alasannya ditampilkan (misalnya `port needs a number`),
dan filter sebelumnya tetap berlaku. Filter disimpan dalam bentuk ternormalisasi: huruf kecil, satu
spasi antar kata.

## Preset

Tombol di kanan kolom Filter membuka daftar preset di bawah kolom. Ketuk satu baris untuk
langsung menerapkannya; preset yang sedang aktif ditandai LED. Daftar ini mengikuti gaya preset
clumsy, tetapi disesuaikan untuk satu aplikasi di Android.

| Preset | Filter |
|---|---|
| All traffic | (kosong) |
| TCP only | `tcp` |
| UDP only | `udp` |
| Web (HTTP, HTTPS) | `tcp 80 or tcp 443` |
| HTTPS and QUIC | `port 443` |
| Game UDP (not DNS, not QUIC) | `udp and not port 53 and not port 443` |
| DNS lookups | `port 53` |
| All but DNS | `not port 53` |
| Ping (ICMP) | `icmp` |
| Local network | `ip 10.0.0.0/8 or ip 172.16.0.0/12 or ip 192.168.0.0/16` |
| Internet only | `not (ip 10.0.0.0/8 or ip 172.16.0.0/12 or ip 192.168.0.0/16)` |

Di bawahnya ada **Seen hosts**: sampai 12 nama host yang baru saja dihubungi aplikasi target
(nama yang ditanyakan ke DNS dan SNI HTTPS), terbaru di atas. Memilih salah satunya memasang
`host <nama>`. Daftar ini kosong sampai aplikasi target dipakai selama VPN aktif, dan dikosongkan
setiap kali VPN di-start.

## Cara nama host dikenali

Nama host dipelajari dari traffic yang lewat tunnel. Karena itu `host` tetap berlaku walaupun IP
server di belakang CDN berganti-ganti.

- **Jawaban DNS**: nama yang ditanyakan, setiap CNAME di rantainya, dan alamat dari A record dicatat
  bersama.
- **SNI di TLS ClientHello**: nama server di paket pertama koneksi HTTPS. Jalur ini tetap bekerja
  untuk aplikasi yang memakai DNS-over-HTTPS sendiri.

Batasan:

- Koneksi yang sudah terbuka sebelum VPN aktif tidak punya nama host. Begitu juga IP yang
  di-hardcode tanpa TLS. Pakai `ip` untuk kasus seperti ini.
- Bila *Private DNS* Android (DNS-over-TLS) aktif, nama hanya bisa dikenali dari SNI.
- Bila nama host hanya diketahui dari SNI, paket TCP sebelum ClientHello (SYN dan handshake) belum
  ikut terfilter.
- Catatan nama host dikosongkan setiap kali VPN di-start. Batasnya 4096 alamat.

## Pemakaian

**Layar utama**: kolom **FILTER** ada di bawah Target. Ketuk untuk mengetik, lalu tekan Done untuk
menerapkan. Kosongkan kolom untuk kembali ke semua traffic. **CHANGE** di kanan kolom membuka
filter siap pakai dan host yang baru dihubungi aplikasi target.

**Panel melayang**: kolom yang sama ada di bawah header panel, jadi filter bisa diganti tanpa
meninggalkan aplikasi yang diuji.

**Notifikasi**: bila filter aktif, filter ikut ditampilkan di notifikasi yang diperluas.

**adb**:

```sh
# set
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es filter "'udp port 7777'"
# hapus
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es filter all
```

Nilai yang mengandung spasi harus dikutip dua lapis, karena `adb shell` memecahnya lagi di sisi
perangkat. Tanpa kutip dalam, `am` hanya menerima kata pertama. Filter yang tidak valid dibalas
dengan `"ok":false` dan `"error":"filter: ..."`. Filter aktif ikut tampil di `config.filter` pada
balasan `status`.

## Hasil uji

Diuji di emulator Android 11 (API 30) dengan target semua aplikasi, lag 300 ms, dan `ping` dari
`adb shell`. Paket yang cocok menempuh sekitar 610–630 ms pulang-pergi; yang tidak cocok tetap
normal.

| Filter | Cocok (RTT) | Tidak cocok (RTT) |
|---|---|---|
| `ip 8.8.8.8` | 8.8.8.8: 628 ms | 1.1.1.1: 13 ms |
| `host dns.google` | dns.google: 629 ms | 1.1.1.1: 13 ms, one.one.one.one: 17 ms |
| `ip 1.1.1.0/24 or ip 8.8.8.8` | 1.1.1.1: 613 ms | 8.8.4.4: 31 ms |
| `not icmp` | — | 8.8.8.8: 29 ms |

Pembacaan DNS, SNI, parser, dan pipeline juga dicakup unit test (`FilterTest`). Pembacaan SNI dari
koneksi HTTPS sungguhan belum diuji end-to-end.

## Kode

- `app/src/main/java/dev/clumsydroid/impair/Filter.kt`: parser, matcher, dan pencatat nama host
  (`Hosts`).
- `Pipeline.submit`: mencatat nama host dari setiap paket, lalu meneruskan paket yang tidak cocok
  langsung ke sink, tetap lewat worker yang sama supaya urutannya terjaga.
