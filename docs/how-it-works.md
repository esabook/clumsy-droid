# How it works

**English** · [Bahasa Indonesia](how-it-works.id.md)

```
app ──► TUN ──► Outbound pipeline ──► userspace TCP/UDP stack ──► real sockets ──► internet
app ◄── TUN ◄── Inbound pipeline  ◄──┘
```

All of it runs in Rust ([`rust/clumsy-core`](../rust/clumsy-core)), on one thread that owns the
TUN, both pipelines and every socket, woken by `poll(2)`. Kotlin only hands over the TUN and
talks to the engine a few times a second (settings, pause, counts); no packet crosses into it.

- `net.rs`: the userspace TCP/UDP stack, first taken from the VPN layer of
  [ProxyPin](https://github.com/wanghongenpin/proxypin) (Apache-2.0) without the proxy, then
  ported to Rust and reworked. Its TCP receiver is strictly in order: missing or reordered
  segments are refused with a duplicate ACK, so the app's TCP retransmits and the stream is
  never corrupted. Towards the app it follows the window, retransmits what was not acknowledged
  and supports half-close. Ping goes out through unprivileged ICMP sockets.
- `pipeline.rs`: clumsy's functions, rewritten from the behaviour of
  [clumsy's source](https://github.com/jagt/clumsy) in the same order
  (lag → drop → throttle → duplicate → ood → tamper → reset → bandwidth).

### Differences from clumsy

- **Inbound TCP is not really dropped.** "Lost" inbound TCP packets (drop, drop throttled, tamper
  without checksum) are delivered late, after a real retransmit delay (RTO 200 ms, doubling on
  each further loss). The effect on the app is the same, and the delay does not depend on the
  stack's own retransmission.
  Outbound and UDP packets are really dropped.
- **Bandwidth** uses a queue (pacing), not drops.
- Outbound tamper without *Redo checksum* is a drop (the real receiver would discard it anyway).

### Limitations

- IPv4 and IPv6. When the network has no IPv6, IPv6 is routed in and dropped, and DNS AAAA
  queries get an empty answer so apps go straight to IPv4. *Private DNS* (DoT) bypasses that
  empty-AAAA answer, so on such a network turn it off while testing. IPv6 fragments and IPsec are
  dropped.
- UDP: one socket per destination. Client-server games and QUIC work; P2P/NAT hole punching and
  fragmented datagrams (larger than the 1500 MTU) are not supported yet.
- An RST injected inbound does not close the upstream socket (it stays until the server closes it).
