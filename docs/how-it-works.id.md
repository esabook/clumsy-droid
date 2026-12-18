# Cara kerja

[English](how-it-works.md) · **Bahasa Indonesia**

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
