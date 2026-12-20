# clumsy-core (spike)

Clumsy's packet path in Rust. **Since 2026-12-20 it is the app's engine**: `RustTunnel.kt`
hands it the TUN fd, and the Kotlin packet path (TunThread, Pipeline.kt, ConnectionHandler and
the NIO service) is gone. Started as a spike to learn Rust on real code.

The tunnel itself (the loop, the TCP/UDP/ping termination, packet parsing, host names) is in
[`../tunnel-core`](../tunnel-core), with no clumsy logic in it, so other apps can build on it.
This crate is what clumsy does in that tunnel (pipelines, filter, config, the recording, the
stats) and the interface Kotlin talks to. Both are members of the workspace in `rust/`.

| Rust | Ported from | Kotlin design → Rust design |
|---|---|---|
| `packet.rs` (tunnel-core) | `impair/Packets.kt` | offsets over `&[u8]`; `parse` returns `Option` |
| `filter.rs` | `impair/Filter.kt` | `sealed interface` → `enum`; exceptions → `Result` |
| `hosts.rs` (tunnel-core) | `object Hosts` | global + locks → a struct owned by one thread |
| `random.rs` | `java.util.Random` | bit-exact, so a seed replays the same run |
| `pipeline.rs` | `impair/Pipeline.kt` | thread + lock + wall clock → `submit`/`poll`/`next_deadline` state machine |
| `tunnel.rs` (tunnel-core), `engine.rs` | `vpn/TunThread.kt` | 3 threads → 1 thread, `poll(2)` on TUN fd + eventfd + sockets; the loop runs a `Stage`, here clumsy's |
| `net.rs` (tunnel-core) | `vpn/ConnectionHandler.kt`, `Connection*.kt`, the NIO service | selector thread + locked sessions → sessions owned by the loop, in the same `poll` |

What crosses JNI is control only (`Engine`: `start`, `update`, `set_paused`, `reseed`,
`set_ipv6_upstream`, `cut_all`, `snapshot`, `stop`, plus `filter_check`/`filter_normalize`),
never a packet: Kotlin hands over the TUN fd (`ParcelFileDescriptor.detachFd()`) and the loop
reads and writes it itself. The one call back into Kotlin is `SocketProtector.protect(fd)`
(`VpnService.protect`), once per new socket.

**Termination (`net.rs`, 2026-12-20):** TCP, UDP, ping (unprivileged ICMP sockets) and the
empty-AAAA answer, IPv4 and IPv6. Not a line-by-line port; where it differs from Kotlin, on
purpose (each explained at the top of `net.rs`):
- connects upstream on the SYN and answers SYN-ACK only once connected (refused → RST;
  server-first protocols work; Kotlin connected lazily on the first data);
- the app's FIN half-closes upstream instead of closing both ways;
- flow control both ways (client window, window scaling, our window = room in a 1 MB buffer);
  Kotlin buffered without limit, which a bandwidth limit could fill;
- data goes upstream as it arrives, not on PSH; ACKs at most one per session per loop turn;
- UDP/ping sessions expire when idle;
- retransmission towards the app (RFC 6298 timer, fast retransmit, window probe) and a
  TIME-WAIT for closed sessions. Both were found on the emulator: flow control without
  retransmission deadlocks when the app's ACK is dropped, and an RST to a late duplicate after
  the close throws away data the app has not read yet.

Also in the engine for the app: per-interval counts and a delay histogram for the report
(`take_counts`), the hosts list, and the pcap recording (`capture_start`/`capture_stop`).

## In the app

Gradle builds the library with cargo-ndk (arm64-v8a, armeabi-v7a, x86_64) and generates the
Kotlin bindings from a host build (`:app:cargoNdk`, `:app:uniffiBindings`), so building the app
needs cargo, cargo-ndk and those three Rust targets. The bindings use JNA (`libjnidispatch.so`).
`RustTunnel.kt` is the only Kotlin that talks to the engine: settings within 50 ms of a change,
counts every 200 ms.

Checked on an x86_64 emulator (API 30), target `com.android.shell`: 50 MB downloads arrive
whole (hash) with lag 40 ms + drop 5 % + duplicate 5 % + out of order 5 %; bandwidth, pause,
cut all, capture and the report work. `examples/fetch.rs … half` checks a stream byte for byte;
toybox `nc` is no good for that, as it quits on POLLHUP with data still unread.

## Run

```sh
# in rust/ (the workspace)
cargo test --workspace                       # unit + end-to-end loop + differential corpus
cargo run --release -p clumsy-core --example bench   # per-packet cost; compare with BenchTest.kt
cargo test --release -p clumsy-core --lib -- --ignored --nocapture loop_cpu_per_mb
                                             # host CPU/MB through the whole loop (compare only)

# Kotlin answers the corpus is checked against (regenerate after changing Filter/Packets):
CORPUS_OUT=$PWD/rust/clumsy-core/tests/corpus ./gradlew :app:testDebugUnitTest --tests '*RustCorpusTest'

# arm64 library and Kotlin bindings (in rust/clumsy-core; the build lands in rust/target)
cargo ndk -t arm64-v8a build --release
cargo build --lib && cargo run --features bindgen --bin uniffi-bindgen -- \
  generate --library ../target/debug/libclumsy_core.so --language kotlin --out-dir <dir>
```

Bindings are generated from the debug build: `strip = true` removes the UniFFI metadata.

## Findings so far (2026-12-19)

- **Parity:** 24,013 checks against the Kotlin code agree (filter parse/check/normalize/match,
  packet parse, remote end, checksums, SNI, `java.util.Random`), no cases skipped.
- **Kotlin fixed along the way** (found by porting and by the corpus):
  - `Pipeline.afterLag` made duplicates from `e.data` after copy 0 had been tampered in place,
    so copies 2..n were tampered twice. Now each copy starts from the bytes as they arrived.
  - `PacketInfo.tamper`'s pattern index was a global shared by both pipeline threads; each
    pipeline now keeps its own.
  - Filter numbers went through `toIntOrNull`, which on the JVM takes any script's digits
    (`port ٤٤٣` was port 443). ASCII only now, as in Rust.
- **Size (arm64, stripped):** 433 KB, 536 KB with `net.rs`. A Rust lib with nothing in it is
  already 333 KB (std); UniFFI adds ~3 KB, the packet path ~95 KB, the termination ~100 KB. UniFFI's Kotlin side needs JNA (its own `.so` + jar).
- **Speed, per packet** (same workload: `examples/bench.rs` and `PacketBench` in BenchTest.kt):

  | | filter (remote end + match) | checksum, 1400 B |
  |---|---|---|
  | Phone, Rust native (MT6899, core 7) | 30 ns | 153 ns |
  | Phone, Kotlin on ART (JIT, and AOT `speed`) | 105–125 ns | 1200 ns |
  | Host, Rust | 21 ns | 189 ns |
  | Host, Kotlin on HotSpot | 20 ns | 845 ns |

  HotSpot hides the Kotlin filter's allocations (`Packet`, the copied address, `ByteBuffer.wrap`)
  with escape analysis; ART allocates them. Only phone numbers count.
  `opt-level = "z"` saved 5 KB and cost 1.7× on checksums, so the profile uses 3.

Phone runs: `cargo ndk -t arm64-v8a build --release --example bench`, push, `taskset 80`;
Kotlin: d8 the `impair` classes + `PacketBench` + kotlin-stdlib, `dalvikvm -cp … PacketBench`.

## The whole Kotlin path on the phone (option C, 2026-12-19)

Release build (R8, AOT `speed-profile`), VPN targeting `com.android.shell`, which downloads
200 MB over the LAN with `examples/fetch.rs` (~170k packets). CPU of the app's threads from
`/proc/<pid>/task/*/stat`, before and after; profiles with `simpleperf` on a profileable build.

| | CPU per MB | GC thread |
|---|---|---|
| Before | 234 ms (243 with lag 20 ms) | 5.4 s |
| After fixing `Connection`'s receive buffer | 201 ms (220 with lag 20 ms) | 1.0 s |

That is ~240 µs of CPU per packet: filter and pipeline logic (~0.1 µs) do not matter.
After the fix, where it goes (simpleperf, share of the app's CPU):

- **Syscalls 52%**: `write` to the TUN 22% (the kernel runs the app's TCP receive inside it),
  `read` 10%, `futex` 11% (four threads handing packets to each other through locks).
- **ART 25%**: allocation, monitors, `invokePolymorphic` (VarHandle-backed atomics counted
  per packet), some code still in the interpreter.
- **Compiled app and framework code ~19%**.

### The Rust engine on the same phone (2026-12-20)

Same method (release build with R8, AOT; VPN for `com.android.shell`; 200 MB over the LAN;
three runs each; every body checked by hash). CPU of all the app's threads, keyed by thread id:
the engine thread is renamed `Thread-N` by JNA each time it calls `protect()`.

| | CPU per MB (app) | of which engine thread | Kotlin path |
|---|---|---|---|
| No impairment | 41–44 ms | 40–42 ms | 201 ms |
| Lag 20 ms | 49–59 ms | 47–57 ms | 220 ms |

About 4–5× less CPU per MB than the Kotlin path; the bridge thread costs ~1.3 ms/MB (polling
every 50 ms). Throughput 5–6 MB/s, which is the Wi-Fi here.

Before the port, the estimate was: a Rust engine pays the TUN and socket syscalls too. It would remove the futex hand-offs and
most of the ART share: an estimated ~2× less CPU per MB, not 10×, and only once the TCP/UDP
termination is ported.
