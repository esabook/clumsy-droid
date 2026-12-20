# Cara kerja

[English](how-it-works.md) · **Bahasa Indonesia**

```
app ──► TUN ──► pipeline Outbound ──► stack TCP/UDP userspace ──► socket asli ──► internet
app ◄── TUN ◄── pipeline Inbound  ◄──┘
```

Semuanya berjalan di Rust ([`rust/clumsy-core`](../rust/clumsy-core)), di satu thread yang
memegang TUN, kedua pipeline dan semua socket, dibangunkan oleh `poll(2)`. Kotlin hanya
menyerahkan TUN dan berbicara dengan engine beberapa kali per detik (setelan, pause, hitungan);
tidak ada paket yang lewat ke Kotlin.

- `net.rs`: stack TCP/UDP userspace, awalnya diambil dari lapisan VPN
  [ProxyPin](https://github.com/wanghongenpin/proxypin) (Apache-2.0) tanpa proxy, lalu di-port ke
  Rust dan dirombak. Penerima TCP urutannya ketat: segmen yang hilang atau tertukar ditolak dengan
  duplicate ACK, sehingga TCP aplikasi melakukan retransmit dan stream tidak pernah rusak. Ke arah
  aplikasi ia mengikuti window, me-retransmit yang belum di-ACK dan mendukung half-close. Ping
  keluar lewat socket ICMP tanpa hak root.
- `pipeline.rs`: fungsi-fungsi clumsy, ditulis ulang dari perilaku
  [source clumsy](https://github.com/jagt/clumsy) dengan urutan yang sama
  (lag → drop → throttle → duplicate → ood → tamper → reset → bandwidth).

### Perbedaan dari clumsy

- **TCP inbound tidak benar-benar dibuang.** Paket TCP inbound yang "hilang" (drop, drop throttled,
  tamper tanpa checksum) dikirim terlambat, setelah jeda retransmit sungguhan (RTO 200 ms, berlipat
  tiap kali hilang lagi). Efeknya sama bagi aplikasi, dan jedanya tidak bergantung pada retransmit
  milik stack sendiri.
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
