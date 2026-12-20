# tunnel-core

The tunnel under clumsy-droid's Rust engine, without clumsy in it: a user-space tunnel for an
Android `VpnService`, on one thread, with nothing locked on the packet path.

- `tunnel.rs`: the loop. `run(tun, network, stage, waker)` owns the TUN fd, the network side and
  the app's `Stage`, and sleeps in one `poll(2)`. A `Stage` decides what happens to packets
  between the TUN and the network (`submit` / `poll` / `next_deadline`, on the loop's clock),
  and applies the rest of the app's changes in `control` when the `Waker` rang.
- `net.rs`: the network side. `Stack` ends the apps' TCP, UDP and ping traffic and carries it
  over real sockets, flow controlled both ways. `FlowHooks` give an app a say per connection:
  allow, reject or drop a new flow, a read budget per TCP flow (no budget leaves the server's
  data in the socket, so TCP slows the server down), every byte, every close. `NoHooks` (the
  default) costs nothing.
- `packet.rs`: offsets into raw IPv4/IPv6 packets. `hosts.rs`: remote address → host names, from
  DNS answers and TLS SNI.

clumsy-core is one user: its stage applies clumsy's functions with `NoHooks`. The feature
`test-util` exposes made-up DNS answers and TLS ClientHellos for other crates' tests.

```sh
cargo test -p tunnel-core     # in rust/
```

GPL-3.0-only, as the rest of clumsy-droid.
