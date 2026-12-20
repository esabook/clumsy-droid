//! The network side of the tunnel: ends the app's TCP, UDP and ping traffic here and carries
//! it over real sockets. Port of ConnectionHandler.kt, Connection(Manager).kt and the NIO
//! service (SocketNIODataService, SocketChannelReader/Writer).
//!
//! Kotlin: a NIO thread with a selector, locks around every session, a thread pool for pings.
//! Rust: a [`Stack`] owned by the engine's loop. Its sockets join the loop's `poll(2)` and
//! everything runs on that one thread, so a session is a plain struct and nothing is locked.
//!
//! Where it does not copy Kotlin, on purpose:
//! - TCP connects upstream on the SYN and answers SYN-ACK only once that worked (Kotlin
//!   answered at once and connected on the first data). A refused port is an RST, the
//!   handshake takes the real round trip, and server-first protocols (SMTP, SSH banners) work.
//! - The client's FIN half-closes the upstream socket (`shutdown(SHUT_WR)`) and the server
//!   can go on sending; Kotlin closed both ways.
//! - Both directions are flow controlled: the upstream socket is read only as far as the
//!   client's window allows, and the window we advertise is the room left in our buffer for
//!   the upstream socket. Kotlin read and buffered without limit. Window scaling is offered
//!   when the client offers it, or the window would stop at 64 KB.
//! - Client data goes upstream as it arrives, not on PSH only.
//! - ACKs owed to the client go out once per turn of the loop, not once per segment.
//! - Ping uses the kernel's unprivileged ICMP sockets, in the same loop; Kotlin called
//!   `InetAddress.isReachable` on a thread pool and answered after it returned.
//! - UDP and ping sessions expire when idle; Kotlin kept them until the tunnel closed.
//!
//! An app that wants a say per connection (allow or refuse it, how fast to read the server)
//! gives the stack [`FlowHooks`]; without them ([`NoHooks`]) it carries everything as fast as
//! the app takes it.
//!
//! Retransmission towards the app is needed even though the inbound pipeline never loses a
//! TCP segment (a drop is delivered late, see pipeline.rs): with flow control, a lost ACK from
//! the app (outbound drop) would otherwise leave both sides waiting for each other. So data is
//! kept until acknowledged and resent on a timeout (RFC 6298) or three duplicate ACKs, and a
//! closed window is probed. Kotlin needed none of this only because it ignored the window.

use crate::tunnel::Network;
use crate::Direction;
use crate::packet::{u16_at, PacketInfo, PROTO_ICMP, PROTO_ICMPV6, PROTO_TCP, PROTO_UDP};
use std::collections::HashMap;
use std::hash::BuildHasher;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::time::Instant;

/// Marks a socket as not going through the VPN (`VpnService.protect`). False: it could not.
pub type Protect = Box<dyn FnMut(RawFd) -> bool + Send>;

/// The tunnel's MTU, as TunThread.MTU.
pub const MTU: usize = 1500;

pub const FIN: u8 = 0x01;
pub const SYN: u8 = 0x02;
const RST: u8 = 0x04;
const PSH: u8 = 0x08;
pub const ACK: u8 = 0x10;

/// Client data waiting for the upstream socket, per session; also the most we advertise.
const UP_BUF: usize = 1 << 20;
/// Our window scale: UP_BUF >> 5 fits in 16 bits.
const OUR_WS: u8 = 5;
/// Most data in flight to the client, whatever window it advertises: kept until acknowledged,
/// so also the most memory a download holds (×2 MB per session; 20 MB/s at 100 ms RTT).
const MAX_IN_FLIGHT: u32 = 2 << 20;
/// Most read from one socket per turn, so one busy download does not starve the rest.
const READ_BUDGET: usize = 256 * 1024;
const UDP_IDLE_MS: u64 = 120_000;
const DNS_IDLE_MS: u64 = 10_000;
const PING_IDLE_MS: u64 = 10_000;
/// A TCP session that is closing and hears nothing more is forgotten after this.
const CLOSING_IDLE_MS: u64 = 120_000;
/// An open TCP session with no traffic either way for this long is reset (Linux keepalive's
/// default): the app may have died with its RST really dropped on the way out.
const OPEN_IDLE_MS: u64 = 2 * 3600 * 1000;
/// Retransmission timeout bounds (RFC 6298; the floor is Linux's, not the RFC's 1 s).
const MIN_RTO_MS: u64 = 200;
const MAX_RTO_MS: u64 = 60_000;
const INITIAL_RTO_MS: u64 = 1000;
const MAINTAIN_EVERY_MS: u64 = 1000;
/// How long a closed session's late segments are ignored rather than answered with an RST
/// (TIME-WAIT). Lag and the late delivery of "dropped" segments keep them coming for a while,
/// and an RST would throw away what the app has not read yet.
const TIME_WAIT_MS: u64 = 60_000;
/// Flows held at once ([`Verdict::Hold`]); a new one beyond this is dropped (and closed).
const MAX_HELD: usize = 1024;
/// Datagrams kept per held UDP flow; later ones are lost, as UDP may.
const MAX_HELD_DATAGRAMS: usize = 16;

/// (app side, remote side) of a TCP or UDP session.
type Key = (SocketAddr, SocketAddr);
/// (app address, remote address, echo identifier) of a ping session.
type PingKey = (IpAddr, IpAddr, u16);

// ------------------------------------------------------------------ hooks

/// A TCP connection or a UDP association, as [`FlowHooks`] see it. Ping is not a flow.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct Flow {
    /// [`PROTO_TCP`] or [`PROTO_UDP`].
    pub proto: u8,
    /// The app's end, as the app sees it.
    pub app: SocketAddr,
    pub remote: SocketAddr,
}

impl Flow {
    fn tcp(key: Key) -> Self {
        Flow { proto: PROTO_TCP, app: key.0, remote: key.1 }
    }

    fn udp(key: Key) -> Self {
        Flow { proto: PROTO_UDP, app: key.0, remote: key.1 }
    }
}

/// What to do with a new flow.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    Allow,
    /// The app is told at once, as by a closed port: TCP gets an RST, UDP an ICMP port
    /// unreachable (its socket then fails with ECONNREFUSED, so QUIC gives up instead of
    /// waiting for its handshake to time out).
    Reject,
    /// Nothing happens: the app's SYN or datagram is lost and it may try again.
    Drop,
    /// Not yet: the stack keeps the SYN (the app's retransmissions are ignored) or the first
    /// datagrams, opens no socket, and waits for the verdict from
    /// [`FlowHooks::take_verdicts`].
    Hold,
}

/// An app's say in the stack's flows. Called on the loop's thread; `now` is ms on the stack's
/// clock. Every flow that [`FlowHooks::on_open`] allows or holds gets exactly one
/// [`FlowHooks::on_close`], whatever ends it: also a held flow that is then rejected, dropped,
/// or let go by the stack (the app gave up, cut all). A flow rejected or dropped by `on_open`
/// gets none.
pub trait FlowHooks: Send + 'static {
    /// A new flow: the app's SYN, or the first datagram between two addresses. Called before
    /// any socket is opened for it.
    fn on_open(&mut self, _flow: &Flow, _now: u64) -> Verdict {
        Verdict::Allow
    }
    /// A TCP flow's socket to the server connected (the app is sent its SYN-ACK).
    /// `fd` stays open until [`FlowHooks::on_close`] for this flow has returned, so the hooks
    /// may keep it until then to read the connection's state (`TCP_INFO`) or set its options
    /// (`SO_RCVBUF`, ...). They must not close it, nor read or write data on it.
    fn on_connected(&mut self, _flow: &Flow, _fd: RawFd, _now: u64) {}
    /// A TCP flow's socket to the server, protected but not yet connected: the place to set
    /// options the handshake carries (`SO_RCVBUF` sizes the window the SYN advertises). The
    /// same rules as for [`FlowHooks::on_connected`]'s `fd`; if the connection fails,
    /// `on_close` follows.
    fn before_connect(&mut self, _flow: &Flow, _fd: RawFd, _now: u64) {}
    /// How many bytes the stack may read from the server of a TCP flow now (the stack never
    /// reads more than its own per-turn budget either). 0 leaves the server's data in the
    /// socket, so TCP slows the server down; say in [`FlowHooks::wake_in_ms`] when to ask again.
    /// For a UDP flow: how many bytes of datagrams from the server the app may get now; the
    /// rest are read and dropped (a policer: QUIC slows down on loss), and reported to
    /// [`FlowHooks::on_dropped`].
    fn read_budget(&mut self, _flow: &Flow, _now: u64) -> usize {
        usize::MAX
    }
    /// How many bytes the stack may write to the server of a TCP flow now. 0 keeps the app's
    /// data in the stack's buffer, whose window to the app then closes, so the app slows down;
    /// say in [`FlowHooks::wake_in_ms`] when to ask again.
    fn write_budget(&mut self, _flow: &Flow, _now: u64) -> usize {
        usize::MAX
    }
    /// Bytes of datagrams from the server dropped for want of a read budget.
    fn on_dropped(&mut self, _flow: &Flow, _n: usize, _now: u64) {}
    /// Bytes that went through: written to the server (outbound) or read from it (inbound).
    fn on_bytes(&mut self, _flow: &Flow, _dir: Direction, _n: usize, _now: u64) {}
    fn on_close(&mut self, _flow: &Flow) {}
    /// Verdicts reached since the last call, appended to `out`; asked once per turn of the loop.
    /// For a held flow: [`Verdict::Allow`] opens it now, `Reject` and `Drop` end it as
    /// `on_open` would have. For an open flow: `Reject` or `Drop` resets it (TCP: an RST to
    /// the app; UDP: its socket closes), `Allow` changes nothing. Flows the stack does not know
    /// (any more) are ignored. Hooks that reach a verdict on another thread wake the loop
    /// ([`crate::tunnel::Waker`]) so this is asked soon.
    fn take_verdicts(&mut self, _now: u64, _out: &mut Vec<(Flow, Verdict)>) {}
    /// How soon the hooks want to be asked again (a read budget refilling), if at all.
    fn wake_in_ms(&self, _now: u64) -> Option<u64> {
        None
    }
}

/// No say: every flow allowed, read as fast as the app takes it.
#[derive(Debug, Default, Clone, Copy)]
pub struct NoHooks;

impl FlowHooks for NoHooks {}

// ------------------------------------------------------------------ building packets

/// Packets for the app, and the IPv4 identification counter they share. Public so tests (here
/// and in crates built on this one) can write the app's side of a connection.
#[derive(Default)]
pub struct Out {
    pub packets: Vec<Vec<u8>>,
    ip_id: u16,
}

fn sum16(b: &[u8]) -> u64 {
    let (words, rest) = b.as_chunks::<2>();
    let mut s: u64 = words.iter().map(|w| u16::from_be_bytes(*w) as u64).sum();
    if let [last] = rest {
        s += (*last as u64) << 8;
    }
    s
}

fn fold(mut s: u64) -> u16 {
    while s >> 16 != 0 {
        s = (s & 0xFFFF) + (s >> 16);
    }
    !(s as u16)
}

impl Out {
    /// An IP packet from `src` to `dst` around the transport bytes `write` appends, with every
    /// checksum filled in. The transport's checksum field must be zero when `write` returns.
    fn ip(&mut self, src: IpAddr, dst: IpAddr, proto: u8, len: usize, write: impl FnOnce(&mut Vec<u8>)) {
        let v6 = src.is_ipv6();
        let ihl = if v6 { 40 } else { 20 };
        let mut p = Vec::with_capacity(ihl + len);
        match (src, dst) {
            (IpAddr::V4(s), IpAddr::V4(d)) => {
                self.ip_id = self.ip_id.wrapping_add(1);
                p.extend_from_slice(&[0x45, 0]);
                p.extend_from_slice(&((ihl + len) as u16).to_be_bytes());
                p.extend_from_slice(&self.ip_id.to_be_bytes());
                p.extend_from_slice(&[0x40, 0, 64, proto, 0, 0]); // don't fragment, TTL 64
                p.extend_from_slice(&s.octets());
                p.extend_from_slice(&d.octets());
            }
            (IpAddr::V6(s), IpAddr::V6(d)) => {
                p.extend_from_slice(&[0x60, 0, 0, 0]);
                p.extend_from_slice(&(len as u16).to_be_bytes());
                p.extend_from_slice(&[proto, 64]);
                p.extend_from_slice(&s.octets());
                p.extend_from_slice(&d.octets());
            }
            _ => return,
        }
        write(&mut p);
        debug_assert_eq!(p.len(), ihl + len);
        if !v6 {
            let c = fold(sum16(&p[..20]));
            p[10..12].copy_from_slice(&c.to_be_bytes());
        }
        let at = ihl + if proto == PROTO_TCP { 16 } else if proto == PROTO_UDP { 6 } else { 2 };
        let mut s = sum16(&p[ihl..]);
        if proto != PROTO_ICMP {
            let addrs = if v6 { &p[8..40] } else { &p[12..20] };
            s += sum16(addrs) + proto as u64 + len as u64;
        }
        let mut c = fold(s);
        if c == 0 && proto == PROTO_UDP {
            c = 0xFFFF; // UDP: 0 means "no checksum"
        }
        p[at..at + 2].copy_from_slice(&c.to_be_bytes());
        self.packets.push(p);
    }

    /// A TCP segment from `from` to `to`, checksums filled in.
    #[allow(clippy::too_many_arguments)]
    pub fn tcp(&mut self, from: SocketAddr, to: SocketAddr, seq: u32, ack: u32, flags: u8, wnd: u16, opts: &[u8], data: &[u8]) {
        debug_assert_eq!(opts.len() % 4, 0);
        let hl = 20 + opts.len();
        self.ip(from.ip(), to.ip(), PROTO_TCP, hl + data.len(), |p| {
            p.extend_from_slice(&from.port().to_be_bytes());
            p.extend_from_slice(&to.port().to_be_bytes());
            p.extend_from_slice(&seq.to_be_bytes());
            p.extend_from_slice(&ack.to_be_bytes());
            p.extend_from_slice(&[(hl as u8 / 4) << 4, flags]);
            p.extend_from_slice(&wnd.to_be_bytes());
            p.extend_from_slice(&[0, 0, 0, 0]); // checksum, urgent pointer
            p.extend_from_slice(opts);
            p.extend_from_slice(data);
        });
    }

    fn udp(&mut self, from: SocketAddr, to: SocketAddr, data: &[u8]) {
        let len = 8 + data.len();
        self.ip(from.ip(), to.ip(), PROTO_UDP, len, |p| {
            p.extend_from_slice(&from.port().to_be_bytes());
            p.extend_from_slice(&to.port().to_be_bytes());
            p.extend_from_slice(&(len as u16).to_be_bytes());
            p.extend_from_slice(&[0, 0]);
            p.extend_from_slice(data);
        });
    }

    /// An RST for a segment that belongs to no session (RFC 9293 3.10.7.1).
    /// ICMP port unreachable for an app's datagram (`packet`, a whole IP packet), from the
    /// address it was sent to, quoting it as RFC 792 / RFC 4443 ask.
    fn unreachable(&mut self, packet: &[u8], info: &PacketInfo) {
        let (src, dst) = addrs(packet, info);
        let quote = &packet[..info.total_len.min(if info.is_v6 { 1232 } else { info.ip_header_len + 8 })];
        let (proto, kind, code) = if info.is_v6 { (PROTO_ICMPV6, 1, 4) } else { (PROTO_ICMP, 3, 3) };
        self.ip(dst, src, proto, 8 + quote.len(), |v| {
            v.extend_from_slice(&[kind, code, 0, 0, 0, 0, 0, 0]);
            v.extend_from_slice(quote);
        });
    }

    fn rst_for(&mut self, seg: &Seg) {
        if seg.flags & ACK != 0 {
            self.tcp(seg.dst, seg.src, seg.ack, 0, RST, 0, &[], &[]);
        } else {
            let ack = seg.seq.wrapping_add(seg.seq_len());
            self.tcp(seg.dst, seg.src, 0, ack, RST | ACK, 0, &[], &[]);
        }
    }
}

// ------------------------------------------------------------------ reading packets

fn addrs(b: &[u8], info: &PacketInfo) -> (IpAddr, IpAddr) {
    let ip = |at: usize| -> IpAddr {
        if info.is_v6 {
            let o: [u8; 16] = b[at..at + 16].try_into().unwrap();
            IpAddr::V6(Ipv6Addr::from(o))
        } else {
            let o: [u8; 4] = b[at..at + 4].try_into().unwrap();
            IpAddr::V4(Ipv4Addr::from(o))
        }
    };
    (ip(info.src_at()), ip(info.dst_at()))
}

/// A TCP segment from the app.
struct Seg<'a> {
    src: SocketAddr,
    dst: SocketAddr,
    seq: u32,
    ack: u32,
    flags: u8,
    wnd: u16,
    opts: &'a [u8],
    data: &'a [u8],
}

impl<'a> Seg<'a> {
    fn parse(b: &'a [u8], info: &PacketInfo) -> Option<Self> {
        let t = info.ip_header_len;
        let hl = info.payload_offset - t;
        if hl < 20 {
            return None;
        }
        let (s, d) = addrs(b, info);
        let u32_at = |i: usize| u32::from_be_bytes(b[i..i + 4].try_into().unwrap());
        Some(Seg {
            src: SocketAddr::new(s, u16_at(b, t)),
            dst: SocketAddr::new(d, u16_at(b, t + 2)),
            seq: u32_at(t + 4),
            ack: u32_at(t + 8),
            flags: b[t + 13],
            wnd: u16_at(b, t + 14),
            opts: &b[t + 20..info.payload_offset],
            data: &b[info.payload_offset..info.total_len],
        })
    }

    /// Sequence space the segment takes: its data, plus one each for SYN and FIN.
    fn seq_len(&self) -> u32 {
        self.data.len() as u32 + (self.flags & SYN != 0) as u32 + (self.flags & FIN != 0) as u32
    }

    /// (MSS, window scale) options of a SYN.
    fn syn_options(&self) -> (Option<u16>, Option<u8>) {
        let (mut mss, mut ws) = (None, None);
        let o = self.opts;
        let mut i = 0;
        while i < o.len() {
            match o[i] {
                0 => break,
                1 => i += 1,
                kind => {
                    let Some(&len) = o.get(i + 1) else { break };
                    let len = len as usize;
                    if len < 2 || i + len > o.len() {
                        break;
                    }
                    match (kind, len) {
                        (2, 4) => mss = Some(u16_at(o, i + 2)),
                        (3, 3) => ws = Some(o[i + 2].min(14)),
                        _ => {}
                    }
                    i += len;
                }
            }
        }
        (mss, ws)
    }
}

/// a < b in sequence space.
fn seq_lt(a: u32, b: u32) -> bool {
    (a.wrapping_sub(b) as i32) < 0
}

// ------------------------------------------------------------------ sockets

fn os_err() -> io::Error {
    io::Error::last_os_error()
}

fn sockaddr(a: &SocketAddr) -> (libc::sockaddr_storage, libc::socklen_t) {
    // SAFETY: sockaddr_storage is plain data; all zeros is a valid value.
    let mut ss: libc::sockaddr_storage = unsafe { std::mem::zeroed() };
    let len = match a {
        SocketAddr::V4(a) => {
            // SAFETY: sockaddr_storage is large enough and aligned for sockaddr_in.
            let sin = unsafe { &mut *(&mut ss as *mut _ as *mut libc::sockaddr_in) };
            sin.sin_family = libc::AF_INET as libc::sa_family_t;
            sin.sin_port = a.port().to_be();
            sin.sin_addr.s_addr = u32::from_ne_bytes(a.ip().octets());
            std::mem::size_of::<libc::sockaddr_in>()
        }
        SocketAddr::V6(a) => {
            // SAFETY: as above, for sockaddr_in6.
            let sin6 = unsafe { &mut *(&mut ss as *mut _ as *mut libc::sockaddr_in6) };
            sin6.sin6_family = libc::AF_INET6 as libc::sa_family_t;
            sin6.sin6_port = a.port().to_be();
            sin6.sin6_addr.s6_addr = a.ip().octets();
            sin6.sin6_scope_id = a.scope_id();
            std::mem::size_of::<libc::sockaddr_in6>()
        }
    };
    (ss, len as libc::socklen_t)
}

/// A non-blocking socket towards `to`, protected, with `connect` started.
/// `Ok(true)`: connected already; `Ok(false)`: connecting (TCP only).
/// A socket to `to`, protected (`protect` may also set options before it connects).
fn open_socket(to: &SocketAddr, ty: i32, proto: i32, protect: &mut dyn FnMut(RawFd) -> bool) -> io::Result<(OwnedFd, bool)> {
    let family = if to.is_ipv4() { libc::AF_INET } else { libc::AF_INET6 };
    // SAFETY: plain syscall; the result is checked before it is owned.
    let fd = unsafe { libc::socket(family, ty | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, proto) };
    if fd < 0 {
        return Err(os_err());
    }
    // SAFETY: a fresh descriptor nobody else owns.
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    if !protect(fd.as_raw_fd()) {
        return Err(io::Error::other("protect failed"));
    }
    if ty == libc::SOCK_STREAM {
        set_int(&fd, libc::IPPROTO_TCP, libc::TCP_NODELAY, 1);
        set_int(&fd, libc::SOL_SOCKET, libc::SO_KEEPALIVE, 1);
    }
    let (ss, len) = sockaddr(to);
    // SAFETY: ss is a valid sockaddr of `len` bytes.
    let r = unsafe { libc::connect(fd.as_raw_fd(), (&ss as *const libc::sockaddr_storage).cast(), len) };
    if r == 0 {
        return Ok((fd, true));
    }
    let e = os_err();
    if e.raw_os_error() == Some(libc::EINPROGRESS) {
        Ok((fd, false))
    } else {
        Err(e)
    }
}

fn set_int(fd: &OwnedFd, level: i32, name: i32, v: i32) {
    // SAFETY: setsockopt with a pointer to a live i32 and its size.
    unsafe {
        libc::setsockopt(fd.as_raw_fd(), level, name, (&v as *const i32).cast(), 4);
    }
}

/// Closes with an RST instead of a FIN: SO_LINGER on, timeout 0.
fn abort(fd: OwnedFd) {
    let l = libc::linger { l_onoff: 1, l_linger: 0 };
    // SAFETY: setsockopt with a pointer to a live linger and its size.
    unsafe {
        libc::setsockopt(
            fd.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_LINGER,
            (&l as *const libc::linger).cast(),
            std::mem::size_of::<libc::linger>() as libc::socklen_t,
        );
    }
}

fn so_error(fd: &OwnedFd) -> i32 {
    let mut v: i32 = 0;
    let mut len = 4 as libc::socklen_t;
    // SAFETY: getsockopt into a live i32 with its size.
    let r = unsafe { libc::getsockopt(fd.as_raw_fd(), libc::SOL_SOCKET, libc::SO_ERROR, (&mut v as *mut i32).cast(), &mut len) };
    if r < 0 { os_err().raw_os_error().unwrap_or(libc::EIO) } else { v }
}

/// recv(2) without blocking. `Ok(None)`: nothing to read now.
fn recv(fd: &OwnedFd, buf: &mut [u8]) -> io::Result<Option<usize>> {
    loop {
        // SAFETY: reading into a buffer we own, at most its length.
        let n = unsafe { libc::recv(fd.as_raw_fd(), buf.as_mut_ptr().cast(), buf.len(), libc::MSG_DONTWAIT) };
        if n >= 0 {
            return Ok(Some(n as usize));
        }
        let e = os_err();
        match e.kind() {
            io::ErrorKind::Interrupted => continue,
            io::ErrorKind::WouldBlock => return Ok(None),
            _ => return Err(e),
        }
    }
}

/// send(2) without blocking and without SIGPIPE. `Ok(0)`: the socket is full.
fn send(fd: &OwnedFd, data: &[u8]) -> io::Result<usize> {
    loop {
        // SAFETY: writing from a buffer we own, at most its length.
        let n = unsafe {
            libc::send(fd.as_raw_fd(), data.as_ptr().cast(), data.len(), libc::MSG_DONTWAIT | libc::MSG_NOSIGNAL)
        };
        if n >= 0 {
            return Ok(n as usize);
        }
        let e = os_err();
        match e.kind() {
            io::ErrorKind::Interrupted => continue,
            io::ErrorKind::WouldBlock => return Ok(0),
            _ => return Err(e),
        }
    }
}

// ------------------------------------------------------------------ sessions

struct Tcp {
    fd: OwnedFd,
    client: SocketAddr,
    remote: SocketAddr,
    /// SYN-ACK sent: the upstream socket connected.
    open: bool,
    client_isn: u32,
    our_isn: u32,
    /// Next sequence number expected from the client.
    rcv_nxt: u32,
    /// Oldest of ours the client has not acknowledged, and the next we send.
    snd_una: u32,
    snd_nxt: u32,
    /// The client's window in bytes (scale applied).
    client_wnd: u32,
    /// The client's window scale, when it offered one (we then offer ours).
    client_ws: Option<u8>,
    /// Largest payload per segment to the client.
    mss: usize,
    /// Client data not yet written upstream: `to_up[to_up_at..]`.
    to_up: Vec<u8>,
    to_up_at: usize,
    /// The window last advertised, in bytes.
    adv_wnd: usize,
    need_ack: bool,
    client_fin: bool,
    up_shut: bool,
    up_eof: bool,
    fin_sent: bool,
    fin_acked: bool,
    last_seen: u64,
    /// Data sent and not yet acknowledged, from `snd_una` (a FIN is not in it):
    /// `sent[sent_at..]`.
    sent: Vec<u8>,
    sent_at: usize,
    /// RFC 6298 round-trip estimate and timeout.
    srtt: Option<f64>,
    rttvar: f64,
    rto: u64,
    /// The one segment being timed (Karn): where it ends and when it left.
    timed: Option<(u32, u64)>,
    /// When to retransmit (or probe a closed window), if anything is outstanding.
    rtx_at: Option<u64>,
    dupacks: u32,
    /// The timer has backed off since the last progress: on progress, the RTO is recomputed.
    backed_off: bool,
    /// Sequence and acknowledgement numbers of the segment that last set the window
    /// (SND.WL1/WL2): an older one, reordered or duplicated on purpose, must not shrink it.
    wl1: u32,
    wl2: u32,
}

impl Tcp {
    fn syn_acked(&self) -> bool {
        self.snd_una != self.our_isn
    }

    fn unacked(&self) -> usize {
        self.sent.len() - self.sent_at
    }

    /// The client's window is shut and nothing is in flight to bring a window update back.
    fn needs_probe(&self) -> bool {
        self.open && !self.up_eof && self.room() == 0 && self.in_flight() == 0
    }

    fn sample_rtt(&mut self, r: f64) {
        match self.srtt {
            None => {
                self.srtt = Some(r);
                self.rttvar = r / 2.0;
            }
            Some(srtt) => {
                self.rttvar = 0.75 * self.rttvar + 0.25 * (srtt - r).abs();
                self.srtt = Some(0.875 * srtt + 0.125 * r);
            }
        }
        let rto = self.srtt.unwrap() + (4.0 * self.rttvar).max(1.0);
        self.rto = (rto as u64).clamp(MIN_RTO_MS, MAX_RTO_MS);
    }

    /// An ACK from the client. Returns true when three duplicates call for a fast retransmit.
    fn on_ack(&mut self, seq: u32, ack: u32, wnd: u16, has_data: bool, now: u64) -> bool {
        let wnd = (wnd as u32) << self.client_ws.unwrap_or(0);
        let mut fast = false;
        if seq_lt(self.snd_una, ack) && !seq_lt(self.snd_nxt, ack) {
            // The SYN takes a sequence number but is not in `sent`.
            let syn = !self.syn_acked() as usize;
            let acked = ack.wrapping_sub(self.snd_una) as usize - syn;
            self.sent_at += acked.min(self.unacked());
            if self.sent_at == self.sent.len() {
                self.sent.clear();
                self.sent_at = 0;
            } else if self.sent_at >= 1 << 20 {
                self.sent.drain(..self.sent_at);
                self.sent_at = 0;
            }
            self.snd_una = ack;
            if let Some((end, at)) = self.timed
                && !seq_lt(ack, end)
            {
                self.sample_rtt(now.saturating_sub(at) as f64);
                self.timed = None;
                self.backed_off = false;
            } else if self.backed_off {
                // Progress after timeouts: back to the estimate, without a made-up sample.
                self.backed_off = false;
                if let Some(srtt) = self.srtt {
                    let rto = srtt + (4.0 * self.rttvar).max(1.0);
                    self.rto = (rto as u64).clamp(MIN_RTO_MS, MAX_RTO_MS);
                } else {
                    self.rto = INITIAL_RTO_MS;
                }
            }
            self.dupacks = 0;
            self.rtx_at = (self.in_flight() > 0).then_some(now + self.rto);
        } else if ack == self.snd_una && self.in_flight() > 0 && !has_data && wnd == self.client_wnd {
            self.dupacks += 1;
            fast = self.dupacks == 3;
        }
        if self.fin_sent && ack == self.snd_nxt {
            self.fin_acked = true;
        }
        if seq_lt(self.wl1, seq) || (self.wl1 == seq && !seq_lt(ack, self.wl2)) {
            self.client_wnd = wnd;
            self.wl1 = seq;
            self.wl2 = ack;
        }
        if self.needs_probe() && self.rtx_at.is_none() {
            self.rtx_at = Some(now + self.rto);
        }
        fast
    }

    /// Resends the oldest unacknowledged segment, the FIN, or a window probe.
    fn retransmit(&mut self, out: &mut Out) {
        self.timed = None;
        if !self.syn_acked() {
            self.syn_ack(out); // the app's ACK of it was lost
        } else if self.unacked() > 0 {
            let n = self.mss.min(self.unacked());
            let data = self.sent[self.sent_at..self.sent_at + n].to_vec();
            let seq = self.snd_una;
            self.segment(out, seq, ACK | PSH, &data);
        } else {
            // The FIN again; or, for a probe, an old sequence number, which the client must
            // answer with an ACK carrying its window.
            let flags = if self.fin_sent && !self.fin_acked { FIN | ACK } else { ACK };
            let seq = self.snd_nxt.wrapping_sub(1);
            self.segment(out, seq, flags, &[]);
        }
    }

    /// The retransmission timer: fires when due, backing off each time.
    fn on_timer(&mut self, out: &mut Out, now: u64) {
        let Some(at) = self.rtx_at else { return };
        if at > now {
            return;
        }
        if self.in_flight() > 0 || self.needs_probe() {
            self.retransmit(out);
            self.rto = (self.rto * 2).min(MAX_RTO_MS);
            self.backed_off = true;
            self.rtx_at = Some(now + self.rto);
        } else {
            self.rtx_at = None;
        }
    }

    fn pending(&self) -> usize {
        self.to_up.len() - self.to_up_at
    }

    fn in_flight(&self) -> u32 {
        self.snd_nxt.wrapping_sub(self.snd_una)
    }

    /// Bytes the client's window lets us send now.
    fn room(&self) -> usize {
        self.client_wnd.min(MAX_IN_FLIGHT).saturating_sub(self.in_flight()) as usize
    }

    /// Whether to read upstream: not before a whole segment fits (no silly window), unless
    /// nothing is in flight, or the client would wait for data that never comes.
    fn wants_read(&self) -> bool {
        let room = self.room();
        // Not before our SYN is acknowledged: the retransmit buffer starts after it.
        self.open
            && self.syn_acked()
            && !self.up_eof
            && room > 0
            && (room >= self.mss || self.in_flight() == 0)
    }

    fn window_field(&mut self) -> u16 {
        let free = UP_BUF - self.pending();
        self.adv_wnd = free;
        let scaled = if self.client_ws.is_some() { free >> OUR_WS } else { free };
        scaled.min(65535) as u16
    }

    fn segment(&mut self, out: &mut Out, seq: u32, flags: u8, data: &[u8]) {
        let wnd = self.window_field();
        out.tcp(self.remote, self.client, seq, self.rcv_nxt, flags, wnd, &[], data);
        if flags & ACK != 0 {
            self.need_ack = false;
        }
    }

    fn syn_ack(&mut self, out: &mut Out) {
        let mss = (self.mss as u16).to_be_bytes();
        let mut opts = vec![2, 4, mss[0], mss[1]];
        if self.client_ws.is_some() {
            opts.extend_from_slice(&[1, 3, 3, OUR_WS]);
        }
        // The window in a SYN is never scaled.
        let wnd = UP_BUF.min(65535) as u16;
        out.tcp(self.remote, self.client, self.our_isn, self.rcv_nxt, SYN | ACK, wnd, &opts, &[]);
    }

    /// Sends the SYN-ACK and starts the timer that resends it until the app acknowledges it.
    fn open_with(&mut self, out: &mut Out, now: u64) {
        self.open = true;
        self.syn_ack(out);
        self.timed = Some((self.our_isn.wrapping_add(1), now));
        self.rtx_at = Some(now + self.rto);
    }

    fn rst(&self, out: &mut Out) {
        out.tcp(self.remote, self.client, self.snd_nxt, self.rcv_nxt, RST | ACK, 0, &[], &[]);
    }

    /// Writes what the client sent upstream; how much it wrote. Err: the upstream socket is
    /// broken.
    fn flush_up(&mut self, budget: usize) -> io::Result<usize> {
        let mut written = 0;
        while self.pending() > 0 && written < budget {
            let end = self.to_up.len().min(self.to_up_at.saturating_add(budget - written));
            let n = send(&self.fd, &self.to_up[self.to_up_at..end])?;
            if n == 0 {
                break;
            }
            self.to_up_at += n;
            written += n;
        }
        if self.pending() == 0 {
            self.to_up.clear();
            self.to_up_at = 0;
            if self.client_fin && !self.up_shut {
                // SAFETY: shutdown on a socket we own.
                unsafe { libc::shutdown(self.fd.as_raw_fd(), libc::SHUT_WR) };
                self.up_shut = true;
            }
        } else if self.to_up_at >= UP_BUF / 2 {
            self.to_up.drain(..self.to_up_at);
            self.to_up_at = 0;
        }
        // The client stops at a small window: tell it when there is room again.
        let free = UP_BUF - self.pending();
        if self.adv_wnd < UP_BUF / 4 && free >= UP_BUF / 2 {
            self.need_ack = true;
        }
        Ok(written)
    }

    /// Reads upstream, at most `budget` bytes and as far as the client's window allows, and
    /// sends it on in segments; how much it read. Err: the upstream socket is broken.
    fn read_up(&mut self, out: &mut Out, buf: &mut [u8], now: u64, mut budget: usize) -> io::Result<usize> {
        let mut read = 0;
        while self.wants_read() && budget > 0 {
            let want = self.room().min(budget).min(buf.len());
            match recv(&self.fd, &mut buf[..want])? {
                None => break,
                Some(0) => self.up_eof = true,
                Some(n) => {
                    budget -= n;
                    read += n;
                    let mut chunks = buf[..n].chunks(self.mss).peekable();
                    while let Some(c) = chunks.next() {
                        // PSH on the last segment of a read, as SocketChannelReader did.
                        let flags = if chunks.peek().is_none() { ACK | PSH } else { ACK };
                        let seq = self.snd_nxt;
                        self.segment(out, seq, flags, c);
                        self.snd_nxt = self.snd_nxt.wrapping_add(c.len() as u32);
                        self.sent.extend_from_slice(c);
                        if self.timed.is_none() {
                            self.timed = Some((self.snd_nxt, now));
                        }
                    }
                }
            }
        }
        if self.up_eof && !self.fin_sent {
            let seq = self.snd_nxt;
            self.segment(out, seq, FIN | ACK, &[]);
            self.snd_nxt = self.snd_nxt.wrapping_add(1);
            self.fin_sent = true;
        }
        if self.in_flight() > 0 && self.rtx_at.is_none() {
            self.rtx_at = Some(now + self.rto);
        }
        Ok(read)
    }

    /// Both FINs acknowledged, and everything the app sent written upstream.
    fn done(&self) -> bool {
        self.client_fin && self.fin_acked && self.pending() == 0 && self.up_shut
    }

    fn closing(&self) -> bool {
        self.client_fin || self.fin_sent
    }
}

struct Udp {
    fd: OwnedFd,
    client: SocketAddr,
    remote: SocketAddr,
    last_seen: u64,
}

struct Ping {
    fd: OwnedFd,
    key: PingKey,
    last_seen: u64,
}

#[derive(Clone, Copy)]
enum Polled {
    Tcp(Key),
    Udp(Key),
    Ping(PingKey),
}

// ------------------------------------------------------------------ the stack

/// The TCP/UDP/ping termination. One per tunnel, driven by the loop ([`crate::tunnel::run`]).
pub struct Stack<H = NoHooks> {
    protect: Protect,
    hooks: H,
    tcp: HashMap<Key, Tcp>,
    /// TCP sessions that closed cleanly, and when: see [`TIME_WAIT_MS`].
    closed: HashMap<Key, (u64, u32)>,
    udp: HashMap<Key, Udp>,
    ping: HashMap<PingKey, Ping>,
    /// Sessions that owe the client an ACK.
    acks: Vec<Key>,
    out: Out,
    polled: Vec<Polled>,
    buf: Vec<u8>,
    ipv6_upstream: bool,
    ipv4_only: bool,
    clock: Instant,
    last_maintain: u64,
    /// The earliest retransmission timer, on [`Stack::now`]'s clock.
    next_timer: Option<u64>,
    isn: std::hash::RandomState,
    /// Flows waiting for their verdict ([`Verdict::Hold`]): the app's SYN, or its datagrams.
    held_tcp: HashMap<Key, Vec<u8>>,
    held_udp: HashMap<Key, Vec<Vec<u8>>>,
    verdicts: Vec<(Flow, Verdict)>,
}

impl Stack {
    pub fn new(protect: Protect) -> Self {
        Stack::with_hooks(protect, NoHooks)
    }
}

impl<H: FlowHooks> Stack<H> {
    pub fn with_hooks(protect: Protect, hooks: H) -> Self {
        Stack {
            protect,
            hooks,
            tcp: HashMap::new(),
            closed: HashMap::new(),
            udp: HashMap::new(),
            ping: HashMap::new(),
            acks: Vec::new(),
            out: Out::default(),
            polled: Vec::new(),
            buf: vec![0; 64 * 1024],
            ipv6_upstream: false,
            ipv4_only: false,
            clock: Instant::now(),
            last_maintain: 0,
            next_timer: None,
            isn: std::hash::RandomState::new(),
            held_tcp: HashMap::new(),
            held_udp: HashMap::new(),
            verdicts: Vec::new(),
        }
    }

    pub fn hooks(&self) -> &H {
        &self.hooks
    }

    pub fn hooks_mut(&mut self) -> &mut H {
        &mut self.hooks
    }

    /// Open sessions: (TCP, UDP, ping).
    pub fn sessions(&self) -> (usize, usize, usize) {
        (self.tcp.len(), self.udp.len(), self.ping.len())
    }

    /// Flows waiting for their verdict.
    pub fn held(&self) -> usize {
        self.held_tcp.len() + self.held_udp.len()
    }

    /// The hooks' verdicts since the last turn.
    fn apply_verdicts(&mut self, now: u64) {
        let mut v = std::mem::take(&mut self.verdicts);
        self.hooks.take_verdicts(now, &mut v);
        for (flow, verdict) in v.drain(..) {
            let key = (flow.app, flow.remote);
            if flow.proto == PROTO_TCP {
                if let Some(syn) = self.held_tcp.remove(&key) {
                    let Some(info) = PacketInfo::parse(&syn) else { continue };
                    let Some(seg) = Seg::parse(&syn, &info) else { continue };
                    match verdict {
                        Verdict::Allow => self.connect_tcp(&seg),
                        Verdict::Reject => {
                            self.out.rst_for(&seg);
                            self.hooks.on_close(&flow);
                        }
                        Verdict::Drop | Verdict::Hold => self.hooks.on_close(&flow),
                    }
                } else if verdict != Verdict::Allow
                    && let Some(s) = self.tcp.remove(&key)
                {
                    if s.open {
                        s.rst(&mut self.out);
                    } else {
                        self.out.tcp(s.remote, s.client, 0, s.rcv_nxt, RST | ACK, 0, &[], &[]);
                    }
                    self.hooks.on_close(&flow);
                    abort(s.fd);
                }
            } else if let Some(datagrams) = self.held_udp.remove(&key) {
                if verdict != Verdict::Allow {
                    if verdict == Verdict::Reject
                        && let Some(d) = datagrams.first()
                        && let Some(info) = PacketInfo::parse(d)
                    {
                        self.out.unreachable(d, &info);
                    }
                    self.hooks.on_close(&flow);
                    continue;
                }
                let Ok((fd, _)) = open_socket(&flow.remote, libc::SOCK_DGRAM, 0, &mut *self.protect) else {
                    self.hooks.on_close(&flow);
                    continue;
                };
                self.udp.insert(key, Udp { fd, client: flow.app, remote: flow.remote, last_seen: now });
                for d in datagrams {
                    if let Some(info) = PacketInfo::parse(&d) {
                        self.on_udp(&d, &info);
                    }
                }
            } else if verdict != Verdict::Allow && self.udp.remove(&key).is_some() {
                self.hooks.on_close(&flow);
            }
        }
        self.verdicts = v;
    }

    fn now(&self) -> u64 {
        self.clock.elapsed().as_millis() as u64
    }

    fn ipv6_allowed(&self) -> bool {
        self.ipv6_upstream && !self.ipv4_only
    }

    // ---------------------------------------------------------------- TCP

    fn on_tcp(&mut self, b: &[u8], info: &PacketInfo) {
        let Some(seg) = Seg::parse(b, info) else { return };
        let key = (seg.src, seg.dst);
        if seg.flags & RST != 0 {
            // RFC 5961: only an RST at exactly the next expected sequence resets; one elsewhere
            // in the window gets a challenge ACK (the app answers it with an exact RST), and
            // others (late copies from an earlier connection on these ports) are ignored.
            if self.held_tcp.remove(&key).is_some() {
                // The app gave up before its verdict.
                self.hooks.on_close(&Flow::tcp(key));
                return;
            }
            let Some(s) = self.tcp.get_mut(&key) else { return };
            let off = seg.seq.wrapping_sub(s.rcv_nxt);
            if off == 0 {
                // The app gave up: reset upstream as well.
                let s = self.tcp.remove(&key).unwrap();
                self.hooks.on_close(&Flow::tcp(key));
                abort(s.fd);
            } else if (off as usize) < UP_BUF && s.open {
                let seq = s.snd_nxt;
                s.segment(&mut self.out, seq, ACK, &[]);
            }
            return;
        }
        if seg.flags & SYN != 0 {
            let late = self.closed.get(&key).is_some_and(|&(_, isn)| isn == seg.seq);
            match self.tcp.get_mut(&key) {
                // A retransmitted SYN: our SYN-ACK was lost or is late. While connecting the
                // SYN-ACK is still to come.
                Some(s) if s.open && seg.seq == s.client_isn => s.syn_ack(&mut self.out),
                // A new connection on ports we think are in use (the app's RST was lost): a
                // challenge ACK makes the app reset the old one, then its next SYN gets through.
                Some(s) if s.open => {
                    let seq = s.snd_nxt;
                    s.segment(&mut self.out, seq, ACK, &[]);
                }
                Some(_) => {}
                // A late copy of the SYN of a connection that has already ended.
                None if late => {}
                // Waiting for its verdict: a retransmission (or a new ISN) changes nothing.
                None if self.held_tcp.contains_key(&key) => {}
                None if seg.flags & ACK == 0 => {
                    self.closed.remove(&key);
                    self.open_tcp(&seg, b)
                }
                None => self.out.rst_for(&seg),
            }
            return;
        }
        let now = self.now();
        let Some(s) = self.tcp.get_mut(&key) else {
            if self.closed.contains_key(&key) && seg.flags & FIN == 0 {
                return; // a late segment of a session that ended well: nothing to say
            }
            if seg.flags & FIN != 0 && seg.flags & ACK != 0 {
                // Its session is gone (closed, or after cut all): let it finish closing.
                self.out.tcp(seg.dst, seg.src, seg.ack, seg.seq.wrapping_add(seg.seq_len()), ACK, 0, &[], &[]);
            } else {
                self.out.rst_for(&seg);
            }
            return;
        };
        if !s.open || seg.flags & ACK == 0 {
            return; // nothing is valid before our SYN-ACK, or without ACK
        }
        s.last_seen = now;

        if s.on_ack(seg.seq, seg.ack, seg.wnd, !seg.data.is_empty(), now) {
            s.retransmit(&mut self.out);
        }

        let diff = seg.seq.wrapping_sub(s.rcv_nxt) as i32;
        if diff > 0 {
            // A segment before this one is missing (dropped or reordered on purpose): drop
            // this one and repeat our ACK at once, one per segment, so three of them make the
            // client retransmit fast.
            let seq = s.snd_nxt;
            s.segment(&mut self.out, seq, ACK, &[]);
        } else {
            let behind = diff.unsigned_abs() as usize;
            let mut all_in = true;
            if seg.data.len() > behind && !s.client_fin {
                let new = &seg.data[behind..];
                let take = new.len().min(UP_BUF - s.pending());
                s.to_up.extend_from_slice(&new[..take]);
                s.rcv_nxt = s.rcv_nxt.wrapping_add(take as u32);
                all_in = take == new.len();
                s.need_ack = true;
            } else if !seg.data.is_empty() {
                s.need_ack = true; // all of it old: a retransmission
            }
            if seg.flags & FIN != 0 {
                let fin_at = seg.seq.wrapping_add(seg.data.len() as u32);
                if all_in && !s.client_fin && fin_at == s.rcv_nxt {
                    s.rcv_nxt = s.rcv_nxt.wrapping_add(1);
                    s.client_fin = true;
                }
                s.need_ack = true;
            }
        }
        let budget = self.hooks.write_budget(&Flow::tcp(key), now);
        let broken = match s.flush_up(budget) {
            Ok(n) => {
                if n > 0 {
                    self.hooks.on_bytes(&Flow::tcp(key), Direction::Outbound, n, now);
                }
                false
            }
            Err(_) => true,
        };
        self.after_tcp(key, broken);
    }

    /// Resets a broken session, forgets a finished one, queues the ACK a session owes.
    fn after_tcp(&mut self, key: Key, broken: bool) {
        let Some(s) = self.tcp.get_mut(&key) else { return };
        if broken {
            s.rst(&mut self.out);
            let s = self.tcp.remove(&key);
            self.hooks.on_close(&Flow::tcp(key));
            if let Some(s) = s {
                abort(s.fd);
            }
        } else if s.done() {
            if s.need_ack {
                let seq = s.snd_nxt;
                s.segment(&mut self.out, seq, ACK, &[]);
            }
            let isn = s.client_isn;
            let s = self.tcp.remove(&key);
            self.closed.insert(key, (self.clock.elapsed().as_millis() as u64, isn));
            self.hooks.on_close(&Flow::tcp(key));
            drop(s); // the socket closes after on_close (FlowHooks::on_connected)
        } else if s.need_ack {
            self.acks.push(key);
        }
    }

    fn open_tcp(&mut self, seg: &Seg, b: &[u8]) {
        let key = (seg.src, seg.dst);
        let now = self.now();
        match self.hooks.on_open(&Flow::tcp(key), now) {
            Verdict::Allow => self.connect_tcp(seg),
            Verdict::Reject => self.out.rst_for(seg),
            Verdict::Drop => {}
            Verdict::Hold if self.held() < MAX_HELD => {
                self.held_tcp.insert(key, b.to_vec());
            }
            Verdict::Hold => self.hooks.on_close(&Flow::tcp(key)),
        }
    }

    /// Opens the upstream socket of an allowed SYN.
    fn connect_tcp(&mut self, seg: &Seg) {
        let key = (seg.src, seg.dst);
        let now = self.now();
        let (mss, ws) = seg.syn_options();
        let v6 = seg.src.is_ipv6();
        // Segments to the client: its MSS (RFC 9293 defaults when it sent none), at most what
        // fits the tunnel's MTU.
        let own = MTU - if v6 { 40 } else { 20 } - 20;
        let client_mss = mss.map_or(if v6 { 1220 } else { 536 }, |m| m as usize);
        let isn = self.isn.hash_one((seg.src, seg.dst, self.clock.elapsed().as_nanos())) as u32;
        let flow = Flow::tcp(key);
        let (protect, hooks) = (&mut self.protect, &mut self.hooks);
        let mut before = |fd: RawFd| {
            let ok = protect(fd);
            if ok {
                hooks.before_connect(&flow, fd, now);
            }
            ok
        };
        let (fd, connected) = match open_socket(&seg.dst, libc::SOCK_STREAM, 0, &mut before) {
            Ok(r) => r,
            Err(_) => {
                self.hooks.on_close(&Flow::tcp(key));
                return self.out.rst_for(seg);
            }
        };
        let mut s = Tcp {
            fd,
            client: seg.src,
            remote: seg.dst,
            open: false,
            client_isn: seg.seq,
            our_isn: isn,
            rcv_nxt: seg.seq.wrapping_add(1),
            snd_una: isn,
            snd_nxt: isn.wrapping_add(1),
            client_wnd: seg.wnd as u32,
            client_ws: ws,
            mss: client_mss.clamp(64, own),
            to_up: Vec::new(),
            to_up_at: 0,
            adv_wnd: UP_BUF,
            need_ack: false,
            client_fin: false,
            up_shut: false,
            up_eof: false,
            fin_sent: false,
            fin_acked: false,
            last_seen: self.now(),
            sent: Vec::new(),
            sent_at: 0,
            srtt: None,
            rttvar: 0.0,
            rto: INITIAL_RTO_MS,
            timed: None,
            rtx_at: None,
            dupacks: 0,
            backed_off: false,
            wl1: seg.seq,
            wl2: isn,
        };
        if connected {
            s.open_with(&mut self.out, s.last_seen);
            self.hooks.on_connected(&Flow::tcp(key), s.fd.as_raw_fd(), now);
        }
        self.tcp.insert(key, s);
    }

    fn tcp_ready(&mut self, key: Key, revents: i16) {
        let Some(s) = self.tcp.get_mut(&key) else { return };
        if !s.open {
            if revents & (libc::POLLOUT | libc::POLLERR | libc::POLLHUP) == 0 {
                return;
            }
            if so_error(&s.fd) == 0 {
                let now = self.clock.elapsed().as_millis() as u64;
                s.open_with(&mut self.out, now);
                self.hooks.on_connected(&Flow::tcp(key), s.fd.as_raw_fd(), now);
            } else {
                // Refused or unreachable: what the client would see without the tunnel.
                let (client, remote, ack) = (s.client, s.remote, s.rcv_nxt);
                self.out.tcp(remote, client, 0, ack, RST | ACK, 0, &[], &[]);
                let s = self.tcp.remove(&key);
                self.hooks.on_close(&Flow::tcp(key));
                drop(s);
            }
            return;
        }
        let flow = Flow::tcp(key);
        let now = self.clock.elapsed().as_millis() as u64;
        let mut broken = false;
        if revents & libc::POLLOUT != 0 {
            match s.flush_up(self.hooks.write_budget(&flow, now)) {
                Ok(0) => {}
                Ok(n) => self.hooks.on_bytes(&flow, Direction::Outbound, n, now),
                Err(_) => broken = true,
            }
        }
        if !broken && revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR) != 0 {
            s.last_seen = now;
            let budget = READ_BUDGET.min(self.hooks.read_budget(&flow, now));
            match s.read_up(&mut self.out, &mut self.buf, now, budget) {
                Ok(0) => {}
                Ok(n) => self.hooks.on_bytes(&flow, Direction::Inbound, n, now),
                Err(_) => broken = true,
            }
        }
        self.after_tcp(key, broken);
    }

    /// Every session at once, as when the device changes network: TCP clients get an RST at
    /// the sequence they expect next, upstream sockets are reset, UDP sockets closed so the
    /// next datagram leaves from a new port.
    fn reset_all(&mut self) {
        for (key, s) in self.tcp.drain() {
            s.rst(&mut self.out);
            self.hooks.on_close(&Flow::tcp(key));
            abort(s.fd);
        }
        for (key, _) in self.udp.drain() {
            self.hooks.on_close(&Flow::udp(key));
        }
        for key in self.held_tcp.drain().map(|(k, _)| k).collect::<Vec<_>>() {
            self.hooks.on_close(&Flow::tcp(key));
        }
        for key in self.held_udp.drain().map(|(k, _)| k).collect::<Vec<_>>() {
            self.hooks.on_close(&Flow::udp(key));
        }
        self.ping.clear();
        self.acks.clear();
    }

    // ---------------------------------------------------------------- UDP

    fn on_udp(&mut self, b: &[u8], info: &PacketInfo) {
        let t = info.ip_header_len;
        if info.payload_offset != t + 8 {
            return;
        }
        let (s, d) = addrs(b, info);
        let client = SocketAddr::new(s, u16_at(b, t));
        let remote = SocketAddr::new(d, u16_at(b, t + 2));
        let data = &b[info.payload_offset..info.total_len];
        if !self.ipv6_allowed()
            && remote.port() == 53
            && let Some(reply) = empty_aaaa_answer(data)
        {
            self.out.udp(remote, client, &reply);
            return;
        }
        let now = self.now();
        let key = (client, remote);
        if let Some(held) = self.held_udp.get_mut(&key) {
            if held.len() < MAX_HELD_DATAGRAMS {
                held.push(b[..info.total_len].to_vec());
            }
            return;
        }
        if !self.udp.contains_key(&key) {
            match self.hooks.on_open(&Flow::udp(key), now) {
                Verdict::Allow => {}
                Verdict::Hold if self.held() < MAX_HELD => {
                    self.held_udp.insert(key, vec![b[..info.total_len].to_vec()]);
                    return;
                }
                Verdict::Hold => return self.hooks.on_close(&Flow::udp(key)),
                Verdict::Reject => return self.out.unreachable(b, info),
                Verdict::Drop => return,
            }
            let Ok((fd, _)) = open_socket(&remote, libc::SOCK_DGRAM, 0, &mut *self.protect) else {
                self.hooks.on_close(&Flow::udp(key));
                return;
            };
            self.udp.insert(key, Udp { fd, client, remote, last_seen: now });
        }
        let u = self.udp.get_mut(&key).unwrap();
        u.last_seen = now;
        // A full socket buffer or an ICMP error: the datagram is lost, as UDP may.
        if let Ok(n @ 1..) = send(&u.fd, data) {
            self.hooks.on_bytes(&Flow::udp(key), Direction::Outbound, n, now);
        }
    }

    fn udp_ready(&mut self, key: Key) {
        let Some(u) = self.udp.get_mut(&key) else { return };
        let now = self.clock.elapsed().as_millis() as u64;
        let flow = Flow::udp(key);
        let mut budget = READ_BUDGET;
        let mut allowed = self.hooks.read_budget(&flow, now);
        while budget > 0 {
            match recv(&u.fd, &mut self.buf) {
                Ok(Some(n)) => {
                    budget = budget.saturating_sub(n.max(1));
                    if n > allowed {
                        // Over the hooks' budget: dropped, and the rest of this turn's too, so
                        // a smaller datagram does not overtake.
                        allowed = 0;
                        self.hooks.on_dropped(&flow, n, now);
                        continue;
                    }
                    allowed -= n;
                    if n > 0 {
                        self.hooks.on_bytes(&flow, Direction::Inbound, n, now);
                    }
                    // Too big for the tunnel in one piece: the app's stack would get a fragment
                    // train we do not make. Rare (DNS over UDP stays small); dropped.
                    if n + 48 <= 65535 {
                        self.out.udp(u.remote, u.client, &self.buf[..n]);
                    }
                }
                Ok(None) => break,
                // ECONNREFUSED from an earlier datagram: no session to end, keep the socket.
                Err(_) => break,
            }
        }
    }

    // ---------------------------------------------------------------- ping

    fn on_ping(&mut self, b: &[u8], info: &PacketInfo) {
        // PacketInfo puts the payload of anything but TCP and UDP at the end: the ICMP message
        // starts right after the IP header.
        let msg = &b[info.ip_header_len..info.total_len];
        let request = if info.is_v6 { 128 } else { 8 };
        if msg.len() < 8 || msg[0] != request || msg[1] != 0 {
            return;
        }
        let (client, remote) = addrs(b, info);
        let key = (client, remote, u16_at(msg, 4));
        let now = self.now();
        if !self.ping.contains_key(&key) {
            let proto = if info.is_v6 { libc::IPPROTO_ICMPV6 } else { libc::IPPROTO_ICMP };
            // Unprivileged ICMP echo sockets (net.ipv4.ping_group_range); Android allows them.
            let Ok((fd, _)) = open_socket(&SocketAddr::new(remote, 0), libc::SOCK_DGRAM, proto, &mut *self.protect)
            else {
                return;
            };
            self.ping.insert(key, Ping { fd, key, last_seen: now });
        }
        let p = self.ping.get_mut(&key).unwrap();
        p.last_seen = now;
        // The kernel sets its own identifier and the checksum.
        let _ = send(&p.fd, msg);
    }

    fn ping_ready(&mut self, key: PingKey) {
        let Some(p) = self.ping.get(&key) else { return };
        while let Ok(Some(n)) = recv(&p.fd, &mut self.buf) {
            let (client, remote, id) = p.key;
            let reply = if client.is_ipv6() { 129 } else { 0 };
            if n < 8 || self.buf[0] != reply {
                continue;
            }
            let msg = &mut self.buf[..n];
            msg[4..6].copy_from_slice(&id.to_be_bytes()); // the app's identifier back
            msg[2..4].copy_from_slice(&[0, 0]);
            let proto = if client.is_ipv6() { PROTO_ICMPV6 } else { PROTO_ICMP };
            let msg = &self.buf[..n];
            self.out.ip(remote, client, proto, n, |v| v.extend_from_slice(msg));
        }
    }

    // ---------------------------------------------------------------- housekeeping

    fn maintain(&mut self, now: u64) {
        let hooks = &mut self.hooks;
        self.udp.retain(|k, u| {
            let idle = if k.1.port() == 53 { DNS_IDLE_MS } else { UDP_IDLE_MS };
            let keep = now.saturating_sub(u.last_seen) < idle;
            if !keep {
                hooks.on_close(&Flow::udp(*k));
            }
            keep
        });
        self.ping.retain(|_, p| now.saturating_sub(p.last_seen) < PING_IDLE_MS);
        self.closed.retain(|_, (at, _)| now.saturating_sub(*at) < TIME_WAIT_MS);
        let out = &mut self.out;
        self.tcp.retain(|k, s| {
            let idle = now.saturating_sub(s.last_seen);
            let keep = if s.closing() {
                idle < CLOSING_IDLE_MS
            } else if idle >= OPEN_IDLE_MS {
                s.rst(out);
                false // dropping the fd closes it; the server sees a FIN
            } else {
                true
            };
            if !keep {
                hooks.on_close(&Flow::tcp(*k));
            }
            keep
        });
    }
}

/// The empty NOERROR reply to a plain DNS query for AAAA records, so apps never try IPv6
/// addresses on a tunnel that drops IPv6. None for any other datagram.
fn empty_aaaa_answer(b: &[u8]) -> Option<Vec<u8>> {
    if b.len() < 17 {
        return None;
    }
    let flags = u16_at(b, 2);
    if flags & 0x8000 != 0 || u16_at(b, 4) != 1 {
        return None;
    }
    let mut i = 12;
    while i < b.len() && b[i] != 0 {
        if b[i] & 0xC0 != 0 {
            return None;
        }
        i += b[i] as usize + 1;
    }
    i += 1; // the terminating zero
    if i + 4 > b.len() || u16_at(b, i) != 28 {
        return None;
    }
    let mut r = b[..i + 4].to_vec(); // header and question only
    r[2] = 0x80 | (b[2] & 0x79); // QR, keep opcode and RD
    r[3] = 0x80; // RA, NOERROR
    r[6..12].fill(0); // no answer, authority or additional records
    Some(r)
}

impl<H: FlowHooks> Network for Stack<H> {
    fn send(&mut self, p: Vec<u8>) {
        let Some(info) = PacketInfo::parse(&p) else { return };
        // IPv4 fragments: no reassembly here, and only the first one has the ports.
        if !info.is_v6 && u16_at(&p, 6) & 0x3FFF != 0 {
            return;
        }
        if info.is_v6 && !self.ipv6_allowed() {
            // With IPv4 only on a network that has IPv6, the tunnel's DNS servers may be IPv6
            // ones: their queries still go out (and AAAA is answered empty).
            let dns = self.ipv6_upstream
                && info.is_udp()
                && info.payload_offset == info.ip_header_len + 8
                && u16_at(&p, info.ip_header_len + 2) == 53;
            if !dns {
                return;
            }
        }
        match info.protocol {
            PROTO_TCP => self.on_tcp(&p, &info),
            PROTO_UDP => self.on_udp(&p, &info),
            PROTO_ICMP if !info.is_v6 => self.on_ping(&p, &info),
            PROTO_ICMPV6 if info.is_v6 => self.on_ping(&p, &info),
            _ => {}
        }
    }

    fn recv(&mut self, out: &mut Vec<Vec<u8>>) {
        let now = self.now();
        self.apply_verdicts(now);
        let mut next: Option<u64> = None;
        for s in self.tcp.values_mut() {
            s.on_timer(&mut self.out, now);
            if let Some(at) = s.rtx_at {
                next = Some(next.map_or(at, |n| n.min(at)));
            }
        }
        self.next_timer = next;
        for key in std::mem::take(&mut self.acks) {
            if let Some(s) = self.tcp.get_mut(&key)
                && s.need_ack
            {
                let seq = s.snd_nxt;
                s.segment(&mut self.out, seq, ACK, &[]);
            }
        }
        out.append(&mut self.out.packets);
    }

    fn poll_fds(&mut self, fds: &mut Vec<libc::pollfd>) {
        let now = self.now();
        if now >= self.last_maintain + MAINTAIN_EVERY_MS {
            self.maintain(now);
            self.last_maintain = now;
        }
        self.polled.clear();
        for (k, s) in &self.tcp {
            let events = if !s.open {
                libc::POLLOUT
            } else {
                // No budget: the server's data waits in the socket (FlowHooks::wake_in_ms says
                // when to look again).
                let read = s.wants_read() && self.hooks.read_budget(&Flow::tcp(*k), now) > 0;
                let write = s.pending() > 0 && self.hooks.write_budget(&Flow::tcp(*k), now) > 0;
                (if read { libc::POLLIN } else { 0 }) | (if write { libc::POLLOUT } else { 0 })
            };
            // Nothing wanted: leave it out, or a hung-up socket would wake the loop forever.
            if events != 0 {
                fds.push(libc::pollfd { fd: s.fd.as_raw_fd(), events, revents: 0 });
                self.polled.push(Polled::Tcp(*k));
            }
        }
        for (k, u) in &self.udp {
            fds.push(libc::pollfd { fd: u.fd.as_raw_fd(), events: libc::POLLIN, revents: 0 });
            self.polled.push(Polled::Udp(*k));
        }
        for (k, p) in &self.ping {
            fds.push(libc::pollfd { fd: p.fd.as_raw_fd(), events: libc::POLLIN, revents: 0 });
            self.polled.push(Polled::Ping(*k));
        }
    }

    fn ready(&mut self, fds: &[libc::pollfd]) {
        let polled = std::mem::take(&mut self.polled);
        for (pfd, who) in fds.iter().zip(&polled) {
            if pfd.revents == 0 {
                continue;
            }
            match *who {
                Polled::Tcp(k) => self.tcp_ready(k, pfd.revents),
                Polled::Udp(k) => self.udp_ready(k),
                Polled::Ping(k) => self.ping_ready(k),
            }
        }
        self.polled = polled;
    }

    fn wake_in_ms(&self) -> Option<u64> {
        let now = self.now();
        let timer = self.next_timer.map(|at| at.saturating_sub(now));
        match (timer, self.hooks.wake_in_ms(now)) {
            (Some(a), Some(b)) => Some(a.min(b)),
            (a, b) => a.or(b),
        }
    }

    fn configure(&mut self, ipv6_upstream: bool, ipv4_only: bool) {
        self.ipv6_upstream = ipv6_upstream;
        self.ipv4_only = ipv4_only;
    }

    fn cut_all(&mut self) {
        self.reset_all();
    }
}

#[cfg(test)]
mod tests {
    //! The stack against real sockets on 127.0.0.1, driven the way the engine drives it, with
    //! a hand-written TCP client standing in for the app.
    use super::*;
    use std::io::{Read, Write};
    use std::net::{TcpListener, UdpSocket};
    use std::time::Duration;

    const APP: &str = "10.111.222.1";

    fn stack() -> Stack {
        Stack::new(Box::new(|_| true))
    }

    /// One turn of the engine's loop: poll the stack's sockets, let it act, collect output.
    fn turn<H: FlowHooks>(s: &mut Stack<H>, wait_ms: i32) -> Vec<Vec<u8>> {
        let mut fds = Vec::new();
        s.poll_fds(&mut fds);
        if !fds.is_empty() {
            unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as libc::nfds_t, wait_ms) };
            s.ready(&fds);
        }
        let mut out = Vec::new();
        s.recv(&mut out);
        out
    }

    struct Got {
        seq: u32,
        ack: u32,
        flags: u8,
        wnd: u16,
        opts: Vec<u8>,
        data: Vec<u8>,
    }

    fn tcp_of(p: &[u8]) -> Got {
        let info = PacketInfo::parse(p).expect("parses");
        assert!(info.is_tcp());
        // Every checksum we write must hold.
        let mut copy = p.to_vec();
        crate::packet::fix_transport_checksum(&mut copy, &info);
        assert_eq!(copy, p, "TCP checksum");
        if !info.is_v6 {
            assert_eq!(fold(sum16(&p[..20])), 0, "IPv4 header checksum");
        }
        let seg = Seg::parse(p, &info).unwrap();
        Got {
            seq: seg.seq,
            ack: seg.ack,
            flags: seg.flags,
            wnd: seg.wnd,
            opts: seg.opts.to_vec(),
            data: seg.data.to_vec(),
        }
    }

    /// The app's side of one TCP connection, as plain numbers.
    struct App {
        me: SocketAddr,
        to: SocketAddr,
        seq: u32,
        ack: u32,
        wnd: u16,
        out: Out,
    }

    impl App {
        fn new(port: u16, to: SocketAddr) -> Self {
            App { me: SocketAddr::new(APP.parse().unwrap(), port), to, seq: 1000, ack: 0, wnd: 65535, out: Out::default() }
        }
        fn send<H: FlowHooks>(&mut self, s: &mut Stack<H>, flags: u8, opts: &[u8], data: &[u8]) {
            self.out.tcp(self.me, self.to, self.seq, self.ack, flags, self.wnd, opts, data);
            for p in self.out.packets.drain(..) {
                s.send(p);
            }
            self.seq = self.seq.wrapping_add(data.len() as u32 + (flags & (SYN | FIN) != 0) as u32);
        }
        /// SYN (MSS 1460, window scale 7) up to an established connection.
        fn connect<H: FlowHooks>(&mut self, s: &mut Stack<H>) -> Got {
            self.send(s, SYN, &[2, 4, 0x05, 0xB4, 1, 3, 3, 7], &[]);
            let synack = until(s, |p| !p.is_empty()).remove(0);
            let g = tcp_of(&synack);
            assert_eq!(g.flags, SYN | ACK);
            assert_eq!(g.ack, 1001);
            self.ack = g.seq.wrapping_add(1);
            self.send(s, ACK, &[], &[]);
            g
        }
    }

    /// Turns until `done` holds for everything received so far (at most 3 s).
    fn until<H: FlowHooks>(s: &mut Stack<H>, mut done: impl FnMut(&Vec<Vec<u8>>) -> bool) -> Vec<Vec<u8>> {
        let mut got = Vec::new();
        let end = Instant::now() + Duration::from_secs(3);
        while !done(&got) {
            assert!(Instant::now() < end, "timed out with {} packets", got.len());
            got.extend(turn(s, 20));
        }
        got
    }

    #[test]
    fn tcp_exchange_and_close_from_the_server() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            let mut buf = [0u8; 5];
            c.read_exact(&mut buf).unwrap();
            c.write_all(&buf.to_ascii_uppercase()).unwrap();
            // closes: FIN to the app
        });
        let mut s = stack();
        let mut app = App::new(40000, addr);
        let synack = app.connect(&mut s);
        assert_eq!(&synack.opts, &[2, 4, 0x05, 0xB4, 1, 3, 3, OUR_WS]);

        app.send(&mut s, ACK | PSH, &[], b"hello");
        let got = until(&mut s, |g| g.iter().any(|p| tcp_of(p).flags & FIN != 0));
        let segs: Vec<Got> = got.iter().map(|p| tcp_of(p)).collect();
        let data: Vec<u8> = segs.iter().flat_map(|g| g.data.clone()).collect();
        assert_eq!(data, b"HELLO");
        assert!(segs.iter().any(|g| g.ack == 1006), "hello acknowledged");
        let fin = segs.last().unwrap();
        assert_eq!(fin.flags, FIN | ACK);
        srv.join().unwrap();

        // The app acknowledges and closes its side; the session is then gone.
        app.ack = fin.seq.wrapping_add(1);
        app.send(&mut s, ACK, &[], &[]);
        assert_eq!(s.sessions().0, 1);
        app.send(&mut s, FIN | ACK, &[], &[]);
        let last = turn(&mut s, 0);
        assert_eq!(tcp_of(&last[0]).ack, app.seq);
        assert_eq!(s.sessions().0, 0);
    }

    #[test]
    fn late_segments_of_a_closed_session_get_no_rst() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            c.write_all(b"bye").unwrap();
        });
        let mut s = stack();
        let mut app = App::new(40011, addr);
        app.connect(&mut s);
        app.send(&mut s, ACK | FIN, &[], &[]); // the app half-closes first, as nc does
        let got = until(&mut s, |g| g.iter().any(|p| tcp_of(p).flags & FIN != 0));
        let fin = tcp_of(got.last().unwrap());
        app.ack = fin.seq.wrapping_add(1);
        app.send(&mut s, ACK, &[], &[]);
        assert_eq!(s.sessions().0, 0, "closed");
        srv.join().unwrap();
        // A late duplicate makes the app ACK again: silence, not an RST.
        app.send(&mut s, ACK, &[], &[]);
        assert!(turn(&mut s, 0).is_empty());
    }

    /// Server-first (an SSH or SMTP banner) with the app's ACK of our SYN-ACK lost: no data
    /// before the SYN is acknowledged, the SYN-ACK comes again, and the banner then starts at
    /// ISN+1 with nothing shifted.
    #[test]
    fn banner_waits_for_the_handshake_and_the_syn_ack_is_resent() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            c.write_all(b"SSH-2.0-banner\r\n").unwrap();
            std::thread::sleep(Duration::from_millis(1500));
        });
        let mut s = stack();
        let mut app = App::new(40012, addr);
        app.send(&mut s, SYN, &[2, 4, 0x05, 0xB4], &[]);
        let first = tcp_of(&until(&mut s, |g| !g.is_empty())[0]);
        assert_eq!(first.flags, SYN | ACK);
        // The app's ACK is "dropped": only SYN-ACKs may come, the first again after the RTO.
        let again = until(&mut s, |g| !g.is_empty());
        let g = tcp_of(&again[0]);
        assert_eq!((g.flags, g.seq), (SYN | ACK, first.seq), "resent, no data yet");
        app.ack = first.seq.wrapping_add(1);
        app.send(&mut s, ACK, &[], &[]);
        let got = until(&mut s, |g| g.iter().any(|p| !tcp_of(p).data.is_empty()));
        let d = got.iter().map(|p| tcp_of(p)).find(|g| !g.data.is_empty()).unwrap();
        assert_eq!(d.seq, first.seq.wrapping_add(1));
        assert_eq!(d.data, b"SSH-2.0-banner\r\n");
        srv.join().unwrap();
    }

    #[test]
    fn late_syn_after_close_and_stray_rst_are_ignored() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            let mut b = [0u8; 3];
            c.read_exact(&mut b).unwrap();
            c.write_all(&b).unwrap();
            let mut rest = Vec::new();
            c.read_to_end(&mut rest).unwrap();
            assert!(server.set_nonblocking(true).is_ok());
            // no second connection may arrive from a late SYN
            std::thread::sleep(Duration::from_millis(200));
            server.accept().is_err()
        });
        let mut s = stack();
        let mut app = App::new(40013, addr);
        app.connect(&mut s);
        // An RST far outside the window (a late copy from an earlier connection): ignored.
        let real = app.seq;
        app.seq = real.wrapping_add(10 << 20);
        app.send(&mut s, RST, &[], &[]);
        app.seq = real;
        assert_eq!(s.sessions().0, 1, "still open");
        app.send(&mut s, ACK | PSH | FIN, &[], b"abc");
        let got = until(&mut s, |g| g.iter().any(|p| tcp_of(p).flags & FIN != 0));
        // (the echo may have been resent after the FIN: the app has not acknowledged it)
        let fin = got.iter().map(|p| tcp_of(p)).find(|g| g.flags & FIN != 0).unwrap();
        app.ack = fin.seq.wrapping_add(1);
        app.send(&mut s, ACK, &[], &[]);
        assert_eq!(s.sessions().0, 0);
        // The SYN of the finished connection, duplicated and late: no new upstream connection.
        app.seq = 1000;
        app.send(&mut s, SYN, &[], &[]);
        assert_eq!(s.sessions().0, 0);
        assert!(srv.join().unwrap(), "no spurious second connection");
    }

    #[test]
    fn half_close_from_the_app_keeps_the_download_going() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            let mut req = Vec::new();
            c.read_to_end(&mut req).unwrap(); // until the app's FIN
            c.write_all(&req.repeat(3)).unwrap();
        });
        let mut s = stack();
        let mut app = App::new(40001, addr);
        app.connect(&mut s);
        app.send(&mut s, ACK | PSH | FIN, &[], b"abc");
        let got = until(&mut s, |g| g.iter().any(|p| tcp_of(p).flags & FIN != 0));
        let data: Vec<u8> = got.iter().flat_map(|p| tcp_of(p).data).collect();
        assert_eq!(data, b"abcabcabc");
        srv.join().unwrap();
    }

    #[test]
    fn download_follows_the_window_and_arrives_whole() {
        const SIZE: usize = 3 << 20;
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let body: Vec<u8> = (0..SIZE).map(|i| (i * 7 % 251) as u8).collect();
        let expect = body.clone();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            c.write_all(&body).unwrap();
        });
        let mut s = stack();
        let mut app = App::new(40002, addr);
        app.wnd = 512; // × 128 (scale 7) = 64 KB
        app.connect(&mut s);

        let mut data = Vec::new();
        let end = Instant::now() + Duration::from_secs(10);
        loop {
            assert!(Instant::now() < end, "stalled at {}", data.len());
            let mut fin = false;
            let mut acked_upto = app.ack;
            for p in turn(&mut s, 20) {
                let g = tcp_of(&p);
                assert!(g.data.len() <= 1460);
                if !g.data.is_empty() {
                    assert_eq!(g.seq, acked_upto, "in order, no gaps");
                    // Never more in flight than the window allows.
                    let in_flight = g.seq.wrapping_add(g.data.len() as u32).wrapping_sub(app.ack);
                    assert!(in_flight <= 512 * 128, "in flight {in_flight}");
                    data.extend_from_slice(&g.data);
                    acked_upto = g.seq.wrapping_add(g.data.len() as u32);
                }
                if g.flags & FIN != 0 {
                    acked_upto = acked_upto.wrapping_add(1);
                    fin = true;
                }
            }
            if acked_upto != app.ack {
                app.ack = acked_upto;
                app.send(&mut s, ACK, &[], &[]);
            }
            if fin {
                break;
            }
        }
        assert_eq!(data.len(), SIZE);
        assert!(data == expect);
        srv.join().unwrap();
    }

    /// A download where the app loses every `lose`-th ACK it sends (an outbound drop) and
    /// also takes the window down to zero once, its update lost too. Without retransmission
    /// and probing, both ends would wait for each other.
    #[test]
    fn lost_acks_and_a_lost_window_update_do_not_stall_a_download() {
        const SIZE: usize = 1 << 20;
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let body: Vec<u8> = (0..SIZE).map(|i| (i * 13 % 241) as u8).collect();
        let expect = body.clone();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            c.write_all(&body).unwrap();
        });
        let mut s = stack();
        let mut app = App::new(40010, addr);
        app.wnd = 256; // × 128 = 32 KB
        app.connect(&mut s);

        let mut data = Vec::new();
        let mut sent_acks = 0u32;
        let mut closed_once = false;
        let mut retransmitted = 0;
        let end = Instant::now() + Duration::from_secs(20);
        loop {
            assert!(Instant::now() < end, "stalled at {} of {SIZE}", data.len());
            let mut fin = false;
            let mut got_any = false;
            for p in turn(&mut s, 20) {
                let g = tcp_of(&p);
                got_any = true;
                if !g.data.is_empty() {
                    if g.seq == app.ack {
                        data.extend_from_slice(&g.data);
                        app.ack = app.ack.wrapping_add(g.data.len() as u32);
                    } else {
                        retransmitted += 1; // already have it
                    }
                }
                if g.flags & FIN != 0 && g.seq == app.ack {
                    app.ack = app.ack.wrapping_add(1);
                    fin = true;
                }
            }
            if fin {
                app.send(&mut s, ACK, &[], &[]);
                break;
            }
            if got_any {
                // Halfway, the app's buffer is "full": window 0, and the update that opens it
                // again is lost. Only a probe from the stack gets things going.
                if !closed_once && data.len() >= SIZE / 2 {
                    closed_once = true;
                    app.wnd = 0;
                    app.send(&mut s, ACK, &[], &[]);
                    app.wnd = 256;
                    continue; // the opening update is never sent
                }
                sent_acks += 1;
                if !sent_acks.is_multiple_of(3) {
                    app.send(&mut s, ACK, &[], &[]);
                }
            }
        }
        assert!(data == expect, "{} bytes, intact", data.len());
        assert!(retransmitted > 0 || closed_once);
        srv.join().unwrap();
    }

    #[test]
    fn upload_is_flow_controlled_and_reordered_segments_are_refused() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let (tx, rx) = std::sync::mpsc::channel();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            rx.recv().unwrap(); // read nothing until told: our buffer fills up
            let mut all = Vec::new();
            c.read_to_end(&mut all).unwrap();
            all
        });
        let mut s = stack();
        let mut app = App::new(40003, addr);
        app.connect(&mut s);

        // A segment from the future is not taken; the ACK repeats what is expected.
        let start = app.seq;
        app.seq = start.wrapping_add(1000);
        app.send(&mut s, ACK, &[], &[1; 100]);
        let dup = tcp_of(&turn(&mut s, 0)[0]);
        assert_eq!(dup.ack, start);
        app.seq = start;

        // Push until the window we advertise closes; the stack never takes more than its room.
        let chunk = vec![9u8; 1400];
        let mut sent = 0usize;
        let mut last_wnd = 0;
        for _ in 0..4000 {
            app.send(&mut s, ACK, &[], &chunk);
            let acks = turn(&mut s, 0);
            let Some(a) = acks.last() else { continue };
            let g = tcp_of(a);
            last_wnd = g.wnd;
            app.seq = g.ack; // what was not taken is "lost": send it again
            sent = g.ack.wrapping_sub(start) as usize;
            if g.wnd == 0 {
                break;
            }
        }
        assert_eq!(last_wnd, 0, "window closes");
        assert!(sent >= UP_BUF, "sent {sent}");

        tx.send(()).unwrap();
        // The server drains; a window update follows, the rest goes and FIN closes.
        let wnd_open = until(&mut s, |g| g.iter().any(|p| tcp_of(p).wnd > 0));
        assert!(!wnd_open.is_empty());
        app.send(&mut s, ACK | FIN, &[], &[]);
        until(&mut s, |_| s_has_shut(&srv));
        let all = srv.join().unwrap();
        assert_eq!(all.len(), sent);
        assert!(all.iter().all(|&b| b == 9));
    }

    fn s_has_shut<T>(h: &std::thread::JoinHandle<T>) -> bool {
        h.is_finished()
    }

    #[test]
    fn refused_port_is_an_rst_and_the_app_reset_aborts_upstream() {
        let closed = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = closed.local_addr().unwrap();
        drop(closed);
        let mut s = stack();
        let mut app = App::new(40004, addr);
        app.send(&mut s, SYN, &[], &[]);
        let r = tcp_of(&until(&mut s, |g| !g.is_empty())[0]);
        assert_eq!(r.flags, RST | ACK);
        assert_eq!(r.ack, 1001);
        assert_eq!(s.sessions().0, 0);

        // RST from the app: the server sees a reset, not a clean close.
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let mut app = App::new(40005, addr);
        app.connect(&mut s);
        let (mut c, _) = server.accept().unwrap();
        app.send(&mut s, RST | ACK, &[], &[]);
        assert_eq!(s.sessions().0, 0);
        let mut b = [0u8; 1];
        let e = c.read(&mut b).unwrap_err();
        assert_eq!(e.kind(), io::ErrorKind::ConnectionReset);
    }

    #[test]
    fn cut_all_resets_the_app_at_its_next_sequence() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let mut s = stack();
        let mut app = App::new(40006, server.local_addr().unwrap());
        app.connect(&mut s);
        s.cut_all();
        let r = tcp_of(&turn(&mut s, 0)[0]);
        assert_eq!(r.flags, RST | ACK);
        assert_eq!(r.seq, app.ack);
        assert_eq!(s.sessions(), (0, 0, 0));
        // Its late packets get an RST, its FIN an ACK.
        app.send(&mut s, ACK | FIN, &[], &[]);
        assert_eq!(tcp_of(&turn(&mut s, 0)[0]).flags, ACK);
    }

    fn udp_packet(from: SocketAddr, to: SocketAddr, data: &[u8]) -> Vec<u8> {
        let mut o = Out::default();
        o.udp(from, to, data);
        o.packets.remove(0)
    }

    #[test]
    fn udp_round_trip() {
        let echo = UdpSocket::bind("127.0.0.1:0").unwrap();
        let to = echo.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let mut b = [0u8; 100];
            let (n, from) = echo.recv_from(&mut b).unwrap();
            echo.send_to(&b[..n].repeat(2), from).unwrap();
        });
        let mut s = stack();
        let me = SocketAddr::new(APP.parse().unwrap(), 5353);
        s.send(udp_packet(me, to, b"ping"));
        let got = until(&mut s, |g| !g.is_empty());
        let p = &got[0];
        let info = PacketInfo::parse(p).unwrap();
        let mut copy = p.clone();
        crate::packet::fix_transport_checksum(&mut copy, &info);
        assert_eq!(&copy, p);
        assert_eq!(addrs(p, &info), (to.ip(), me.ip()));
        assert_eq!(u16_at(p, 20), to.port());
        assert_eq!(u16_at(p, 22), 5353);
        assert_eq!(&p[28..], b"pingping");
        srv.join().unwrap();
    }

    /// Hooks that write down what they see, refuse one port, and give out a read budget.
    #[derive(Default)]
    struct Rec {
        opened: Vec<Flow>,
        closed: Vec<Flow>,
        bytes_in: usize,
        bytes_out: usize,
        refuse: Option<(u16, Verdict)>,
        /// None: no limit. Spent by what is read.
        budget: Option<usize>,
        /// The same for what is written to the server.
        write_budget: Option<usize>,
        dropped: usize,
        /// Upstream sockets as connected (with their own address), and at each TCP close
        /// whether that socket was still open.
        connected: Vec<(Flow, RawFd, Option<SocketAddr>)>,
        open_at_close: Vec<bool>,
        /// Flows whose socket the hooks saw before it connected (and whether it had no peer).
        before: Vec<(Flow, bool)>,
        /// Verdicts to hand out at the next turn.
        verdicts: Vec<(Flow, Verdict)>,
    }

    /// The socket's own address (it stays after the connection ends, until the fd closes).
    fn own(fd: RawFd) -> Option<SocketAddr> {
        let mut ss: libc::sockaddr_storage = unsafe { std::mem::zeroed() };
        let mut len = std::mem::size_of_val(&ss) as libc::socklen_t;
        let r = unsafe { libc::getsockname(fd, (&mut ss as *mut libc::sockaddr_storage).cast(), &mut len) };
        if r != 0 || ss.ss_family != libc::AF_INET as libc::sa_family_t {
            return None;
        }
        let a: libc::sockaddr_in = unsafe { std::ptr::read((&ss as *const libc::sockaddr_storage).cast()) };
        Some(SocketAddr::new(std::net::Ipv4Addr::from(u32::from_be(a.sin_addr.s_addr)).into(), u16::from_be(a.sin_port)))
    }

    impl FlowHooks for Rec {
        fn on_open(&mut self, flow: &Flow, _now: u64) -> Verdict {
            if let Some((port, v)) = self.refuse
                && flow.remote.port() == port
            {
                if v == Verdict::Hold {
                    self.opened.push(*flow);
                }
                return v;
            }
            self.opened.push(*flow);
            Verdict::Allow
        }
        fn read_budget(&mut self, _flow: &Flow, _now: u64) -> usize {
            self.budget.unwrap_or(usize::MAX)
        }
        fn write_budget(&mut self, _flow: &Flow, _now: u64) -> usize {
            self.write_budget.unwrap_or(usize::MAX)
        }
        fn on_dropped(&mut self, _flow: &Flow, n: usize, _now: u64) {
            self.dropped += n;
        }
        fn on_bytes(&mut self, _flow: &Flow, dir: Direction, n: usize, _now: u64) {
            match dir {
                Direction::Inbound => {
                    self.bytes_in += n;
                    if let Some(b) = &mut self.budget {
                        *b -= n;
                    }
                }
                Direction::Outbound => {
                    self.bytes_out += n;
                    if let Some(b) = &mut self.write_budget {
                        *b -= n;
                    }
                }
            }
        }
        fn take_verdicts(&mut self, _now: u64, out: &mut Vec<(Flow, Verdict)>) {
            out.append(&mut self.verdicts);
        }
        fn on_connected(&mut self, flow: &Flow, fd: RawFd, _now: u64) {
            self.connected.push((*flow, fd, own(fd)));
        }
        fn before_connect(&mut self, flow: &Flow, fd: RawFd, _now: u64) {
            // Not connected yet: no peer.
            let mut ss: libc::sockaddr_storage = unsafe { std::mem::zeroed() };
            let mut len = std::mem::size_of::<libc::sockaddr_storage>() as libc::socklen_t;
            let r = unsafe { libc::getpeername(fd, (&mut ss as *mut libc::sockaddr_storage).cast(), &mut len) };
            self.before.push((*flow, r != 0));
        }
        fn on_close(&mut self, flow: &Flow) {
            self.closed.push(*flow);
            if let Some(&(_, fd, at)) = self.connected.iter().find(|c| c.0 == *flow) {
                self.open_at_close.push(at.is_some() && own(fd) == at);
            }
        }
        fn wake_in_ms(&self, _now: u64) -> Option<u64> {
            (self.budget == Some(0) || self.write_budget == Some(0)).then_some(50)
        }
    }

    fn hooked(rec: Rec) -> Stack<Rec> {
        Stack::with_hooks(Box::new(|_| true), rec)
    }

    #[test]
    fn hooks_reject_or_drop_a_new_flow_before_any_socket() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let mut s = hooked(Rec { refuse: Some((addr.port(), Verdict::Reject)), ..Rec::default() });
        let mut app = App::new(40020, addr);
        app.send(&mut s, SYN, &[2, 4, 0x05, 0xB4], &[]);
        let r = tcp_of(&turn(&mut s, 0)[0]);
        assert_eq!(r.flags, RST | ACK, "refused at once, like a closed port");
        assert_eq!(r.ack, 1001);
        assert_eq!(s.sessions().0, 0);

        s.hooks_mut().refuse = Some((addr.port(), Verdict::Drop));
        let mut app = App::new(40021, addr);
        app.send(&mut s, SYN, &[2, 4, 0x05, 0xB4], &[]);
        assert!(turn(&mut s, 20).is_empty(), "dropped: no answer at all");
        assert_eq!(s.sessions().0, 0);

        let me = SocketAddr::new(APP.parse().unwrap(), 5354);
        s.send(udp_packet(me, addr, b"x"));
        assert_eq!(s.sessions().1, 0, "no UDP socket either");
        assert!(turn(&mut s, 0).is_empty(), "dropped UDP: silence");
        s.hooks_mut().refuse = Some((addr.port(), Verdict::Reject));
        let d = udp_packet(me, addr, b"quic");
        s.send(d.clone());
        let got = turn(&mut s, 0);
        assert_eq!(got.len(), 1, "rejected UDP: ICMP port unreachable");
        let p = &got[0];
        assert_eq!((p[9], p[20], p[21]), (PROTO_ICMP, 3, 3));
        assert_eq!(&p[12..16], &d[16..20], "from where the datagram went");
        assert_eq!(&p[28..], &d[..28], "quoting its IP header and 8 bytes");
        let sum = fold(sum16(&p[20..]));
        assert_eq!(sum, 0, "a valid ICMP checksum");
        assert!(s.hooks().opened.is_empty() && s.hooks().closed.is_empty(), "refused flows are never opened");
    }

    #[test]
    fn hooks_count_every_byte_and_close_each_flow_once() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            let mut buf = [0u8; 5];
            c.read_exact(&mut buf).unwrap();
            c.write_all(&buf.repeat(3)).unwrap();
        });
        let mut s = hooked(Rec::default());
        let mut app = App::new(40022, addr);
        app.connect(&mut s);
        app.send(&mut s, ACK | PSH, &[], b"hello");
        let got = until(&mut s, |g| g.iter().any(|p| tcp_of(p).flags & FIN != 0));
        let fin = tcp_of(got.last().unwrap());
        srv.join().unwrap();
        app.ack = fin.seq.wrapping_add(1);
        app.send(&mut s, ACK | FIN, &[], &[]);
        turn(&mut s, 0);
        assert_eq!(s.sessions().0, 0);

        // And a UDP flow, ended by cut_all.
        let echo = UdpSocket::bind("127.0.0.1:0").unwrap();
        let to = echo.local_addr().unwrap();
        let me = SocketAddr::new(APP.parse().unwrap(), 5355);
        s.send(udp_packet(me, to, b"ping"));
        let mut b = [0u8; 16];
        let (n, from) = echo.recv_from(&mut b).unwrap();
        echo.send_to(&b[..n], from).unwrap();
        until(&mut s, |g| !g.is_empty());
        s.cut_all();

        let h = s.hooks();
        let tcp = Flow { proto: PROTO_TCP, app: app.me, remote: addr };
        let udp = Flow { proto: PROTO_UDP, app: me, remote: to };
        assert_eq!(h.opened, [tcp, udp]);
        assert_eq!(h.closed, [tcp, udp], "one close per flow");
        assert_eq!(h.bytes_out, 5 + 4);
        assert_eq!(h.bytes_in, 15 + 4);
        assert_eq!(h.connected.iter().map(|c| c.0).collect::<Vec<_>>(), [tcp], "TCP only");
        assert_eq!(h.open_at_close, [true], "the socket outlives on_close");
    }

    #[test]
    fn a_held_syn_waits_for_its_verdict() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let mut s = hooked(Rec { refuse: Some((addr.port(), Verdict::Hold)), ..Rec::default() });
        let mut a = App::new(40040, addr);
        let mut b = App::new(40041, addr);
        a.send(&mut s, SYN, &[2, 4, 0x05, 0xB4], &[]);
        b.send(&mut s, SYN, &[2, 4, 0x05, 0xB4], &[]);
        assert!(turn(&mut s, 20).is_empty(), "no answer while held");
        a.send(&mut s, SYN, &[2, 4, 0x05, 0xB4], &[]); // the app retransmits
        assert!(turn(&mut s, 20).is_empty());
        assert_eq!((s.sessions().0, s.held()), (0, 2), "no socket yet");

        let (fa, fb) = (Flow { proto: PROTO_TCP, app: a.me, remote: addr }, Flow { proto: PROTO_TCP, app: b.me, remote: addr });
        s.hooks_mut().verdicts = vec![(fa, Verdict::Allow), (fb, Verdict::Reject)];
        let got = until(&mut s, |g| g.len() >= 2);
        let flags: Vec<u8> = got.iter().map(|p| tcp_of(p).flags).collect();
        assert!(flags.contains(&(SYN | ACK)), "allowed: connected, then SYN-ACK");
        assert!(flags.contains(&(RST | ACK)), "rejected: RST");
        assert_eq!((s.sessions().0, s.held()), (1, 0));
        let _up = server.accept().unwrap();
        assert_eq!(s.hooks().closed, [fb], "the rejected one is closed, once");
    }

    #[test]
    fn held_datagrams_go_out_once_allowed() {
        let echo = UdpSocket::bind("127.0.0.1:0").unwrap();
        let to = echo.local_addr().unwrap();
        let mut s = hooked(Rec { refuse: Some((to.port(), Verdict::Hold)), ..Rec::default() });
        let me = SocketAddr::new(APP.parse().unwrap(), 5360);
        s.send(udp_packet(me, to, b"one"));
        s.send(udp_packet(me, to, b"two"));
        turn(&mut s, 0);
        assert_eq!((s.sessions().1, s.held()), (0, 1));
        s.hooks_mut().verdicts = vec![(Flow { proto: PROTO_UDP, app: me, remote: to }, Verdict::Allow)];
        turn(&mut s, 0);
        let mut b = [0u8; 16];
        let (n, _) = echo.recv_from(&mut b).unwrap();
        assert_eq!(&b[..n], b"one", "in order");
        let (n, _) = echo.recv_from(&mut b).unwrap();
        assert_eq!(&b[..n], b"two");
        assert_eq!(s.hooks().bytes_out, 6);
    }

    #[test]
    fn a_verdict_resets_an_open_flow() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let mut s = hooked(Rec::default());
        let mut a = App::new(40050, addr);
        a.connect(&mut s);
        let _up = server.accept().unwrap();
        let f = Flow { proto: PROTO_TCP, app: a.me, remote: addr };
        s.hooks_mut().verdicts = vec![(f, Verdict::Allow)];
        assert!(turn(&mut s, 0).iter().all(|p| tcp_of(p).flags & RST == 0), "allow: nothing changes");
        s.hooks_mut().verdicts = vec![(f, Verdict::Reject)];
        let got = turn(&mut s, 0);
        assert!(got.iter().any(|p| tcp_of(p).flags & RST != 0), "the app gets an RST");
        assert_eq!(s.sessions().0, 0);
        assert_eq!(s.hooks().closed, [f]);
        assert_eq!(s.hooks().open_at_close, [true]);
    }

    #[test]
    fn held_flows_close_when_the_app_gives_up_or_on_cut_all() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let mut s = hooked(Rec { refuse: Some((addr.port(), Verdict::Hold)), ..Rec::default() });
        let mut a = App::new(40060, addr);
        let mut b = App::new(40061, addr);
        a.send(&mut s, SYN, &[], &[]);
        b.send(&mut s, SYN, &[], &[]);
        a.seq = 1001;
        a.send(&mut s, RST, &[], &[]);
        assert_eq!(s.held(), 1);
        s.cut_all();
        assert_eq!(s.held(), 0);
        assert_eq!(s.hooks().closed.len(), 2, "one close each");
        // A verdict for a flow gone is ignored.
        s.hooks_mut().verdicts = vec![(Flow { proto: PROTO_TCP, app: a.me, remote: addr }, Verdict::Allow)];
        assert!(turn(&mut s, 0).is_empty());
        assert_eq!(s.sessions().0, 0);
    }

    #[test]
    fn a_reset_flows_socket_is_still_open_in_on_close() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let held: Vec<_> = (0..2).map(|_| server.accept().unwrap().0).collect();
            held
        });
        let mut s = hooked(Rec::default());
        let mut a = App::new(40030, addr);
        let mut b = App::new(40031, addr);
        a.connect(&mut s);
        b.connect(&mut s);
        a.send(&mut s, RST, &[], &[]); // the app gives up
        turn(&mut s, 0);
        s.cut_all(); // the device changes network
        drop(srv.join().unwrap());
        let h = s.hooks();
        assert_eq!(h.connected.len(), 2);
        assert_eq!(h.closed.len(), 2);
        assert_eq!(h.open_at_close, [true, true]);
        assert_eq!(h.before.len(), 2, "each socket seen before its connect");
        assert!(h.before.iter().all(|b| b.1), "and not connected then");
    }

    #[test]
    fn no_write_budget_keeps_the_apps_data_in_the_stack() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let (tx, rx) = std::sync::mpsc::channel();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            let mut buf = [0u8; 8192];
            while let Ok(n @ 1..) = c.read(&mut buf) {
                tx.send(n).unwrap();
            }
        });
        let mut s = hooked(Rec { write_budget: Some(0), ..Rec::default() });
        let mut app = App::new(40025, addr);
        app.connect(&mut s);
        app.send(&mut s, ACK | PSH, &[], &[5u8; 5000]);
        let mut server_got = 0;
        let mut run = |s: &mut Stack<Rec>, turns: usize| {
            for _ in 0..turns {
                turn(s, 20);
            }
            std::thread::sleep(Duration::from_millis(50));
            server_got += rx.try_iter().sum::<usize>();
            server_got
        };
        assert_eq!(run(&mut s, 5), 0, "nothing written without a budget");
        assert!(s.wake_in_ms().is_some_and(|w| w <= 50));
        s.hooks_mut().write_budget = Some(2000);
        assert_eq!(run(&mut s, 5), 2000, "exactly the budget");
        assert_eq!(s.hooks().bytes_out, 2000);
        s.hooks_mut().write_budget = None;
        assert_eq!(run(&mut s, 5), 5000, "the rest once allowed");
        drop(s);
        srv.join().unwrap();
    }

    #[test]
    fn udp_over_the_read_budget_is_dropped() {
        let echo = UdpSocket::bind("127.0.0.1:0").unwrap();
        let to = echo.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let mut b = [0u8; 100];
            let (_, from) = echo.recv_from(&mut b).unwrap();
            for _ in 0..3 {
                echo.send_to(&[1u8; 100], from).unwrap();
            }
        });
        let mut s = hooked(Rec { budget: Some(150), ..Rec::default() });
        let me = SocketAddr::new(APP.parse().unwrap(), 5354);
        s.send(udp_packet(me, to, b"go"));
        srv.join().unwrap();
        let mut got = Vec::new();
        for _ in 0..5 {
            got.extend(turn(&mut s, 20));
        }
        assert_eq!(got.len(), 1, "one datagram fits the budget");
        assert_eq!((s.hooks().bytes_in, s.hooks().dropped), (100, 200));
    }

    #[test]
    fn no_read_budget_leaves_the_servers_data_in_the_socket() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            c.write_all(&[9u8; 100_000]).unwrap();
            c // kept open: the stack must not see an end
        });
        let mut s = hooked(Rec { budget: Some(0), ..Rec::default() });
        let mut app = App::new(40023, addr);
        app.connect(&mut s);
        let data = |g: &[Vec<u8>]| g.iter().map(|p| tcp_of(p).data.len()).sum::<usize>();
        let mut got = Vec::new();
        for _ in 0..5 {
            got.extend(turn(&mut s, 20));
        }
        assert_eq!(data(&got), 0, "nothing read without a budget");
        assert!(s.wake_in_ms().is_some_and(|w| w <= 50), "the hooks' wake-up reaches the loop");

        s.hooks_mut().budget = Some(3000);
        for _ in 0..5 {
            got.extend(turn(&mut s, 20));
        }
        assert_eq!(data(&got), 3000, "exactly the budget, then nothing");
        assert_eq!(s.hooks().bytes_in, 3000);
        drop(srv.join().unwrap());
    }

    fn dns_query(qtype: u16) -> Vec<u8> {
        let mut q = vec![0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0];
        q.extend_from_slice(b"\x07example\x03com\x00");
        q.extend_from_slice(&qtype.to_be_bytes());
        q.extend_from_slice(&[0, 1]);
        q
    }

    #[test]
    fn aaaa_is_answered_empty_without_ipv6_and_v6_is_dropped() {
        let mut s = stack();
        let me = SocketAddr::new(APP.parse().unwrap(), 5000);
        let dns: SocketAddr = "127.0.0.1:53".parse().unwrap();
        s.send(udp_packet(me, dns, &dns_query(28)));
        let got = turn(&mut s, 0);
        assert_eq!(got.len(), 1);
        let r = &got[0][28..];
        assert_eq!(&r[..4], &[0x12, 0x34, 0x81, 0x80]);
        assert_eq!(&r[4..12], &[0, 1, 0, 0, 0, 0, 0, 0]);
        assert_eq!(s.sessions().1, 0, "answered here, nothing sent");

        let v6: SocketAddr = "[2001:db8::1]:443".parse().unwrap();
        let me6: SocketAddr = "[fd00:111:222::1]:5000".parse().unwrap();
        s.send(udp_packet(me6, v6, b"x"));
        assert_eq!(s.sessions(), (0, 0, 0));
        // With IPv6 upstream but IPv4 only, DNS to an IPv6 server still goes (AAAA empty).
        s.configure(true, true);
        s.send(udp_packet(me6, "[2001:db8::53]:53".parse().unwrap(), &dns_query(28)));
        assert_eq!(turn(&mut s, 0).len(), 1);
    }

    #[test]
    fn ping_through_an_icmp_socket() {
        // Needs net.ipv4.ping_group_range to include us (Android does; many desktops do).
        let probe = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM, libc::IPPROTO_ICMP) };
        if probe < 0 {
            eprintln!("skipped: no unprivileged ICMP sockets here");
            return;
        }
        unsafe { libc::close(probe) };
        let mut s = stack();
        let me: IpAddr = APP.parse().unwrap();
        let to: IpAddr = "127.0.0.1".parse().unwrap();
        let mut o = Out::default();
        o.ip(me, to, PROTO_ICMP, 12, |v| v.extend_from_slice(&[8, 0, 0, 0, 0xAB, 0xCD, 0, 1, 1, 2, 3, 4]));
        s.send(o.packets.remove(0));
        let got = until(&mut s, |g| !g.is_empty());
        let p = &got[0];
        assert_eq!(fold(sum16(&p[20..])), 0, "ICMP checksum");
        assert_eq!(&p[20..22], &[0, 0]);
        assert_eq!(&p[24..], &[0xAB, 0xCD, 0, 1, 1, 2, 3, 4]);
        assert_eq!(&p[12..16], &[127, 0, 0, 1]);
    }
}
