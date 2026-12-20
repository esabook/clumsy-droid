//! The packet loop: one thread owns the TUN fd, the [`Network`] and the app's [`Stage`].
//!
//! Each turn it reads a batch from the TUN into the stage, lets the stage release outbound
//! packets to the network, hands the network's replies to the stage and writes what the stage
//! releases inbound to the TUN. Then it sleeps in one `poll(2)` on the TUN fd, the [`Waker`]
//! and the network's sockets, until a packet arrives or the stage or the network has something
//! due. Everything the loop touches is owned by it, so there is nothing to lock on the packet
//! path; the rest of the app reaches the stage through its own shared state and wakes the loop
//! with the [`Waker`].

use crate::Direction;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::time::Instant;

/// The network side of the tunnel: takes the app's packets once the stage releases them and
/// hands back the replies. [`crate::net::Stack`] for real; tests use a reflector.
pub trait Network: Send + 'static {
    /// An outbound packet the stage has released.
    fn send(&mut self, packet: Vec<u8>);
    /// Moves packets for the app into `out`. Called every turn of the loop.
    fn recv(&mut self, out: &mut Vec<Vec<u8>>);
    /// Appends the descriptors (its sockets) and events that should wake the loop.
    fn poll_fds(&mut self, _fds: &mut Vec<libc::pollfd>) {}
    /// After `poll`: the entries `poll_fds` appended, in the same order, with `revents`.
    fn ready(&mut self, _fds: &[libc::pollfd]) {}
    /// How soon it needs `recv` called again for its own timers, if at all.
    fn wake_in_ms(&self) -> Option<u64> {
        None
    }
    /// Whether the network under the tunnel has IPv6, and whether the user wants IPv4 only.
    fn configure(&mut self, _ipv6_upstream: bool, _ipv4_only: bool) {}
    /// Resets every connection, as when the device changes network.
    fn cut_all(&mut self) {}
}

/// What the app does with the packets between the TUN and the network: delay, drop, queue or
/// pass them. Driven from outside on the loop's clock (`now`, ms since the loop started), so it
/// owns no thread, lock or wall clock, and tests can drive it on a virtual one.
pub trait Stage: Send + 'static {
    /// Once, before the first turn.
    fn start<N: Network>(&mut self, _net: &mut N) {}
    /// First thing every turn: apply what the rest of the app changed (it may reconfigure or
    /// cut the network). Should be cheap when nothing changed. False ends the loop.
    fn control<N: Network>(&mut self, net: &mut N) -> bool;
    /// A packet from the app ([`Direction::Outbound`]) or from the network.
    fn submit(&mut self, now: u64, dir: Direction, packet: Vec<u8>);
    /// Releases every packet of `dir` that is due by `now` to `sink`: the network for outbound
    /// packets, the TUN for inbound ones.
    fn poll(&mut self, now: u64, dir: Direction, sink: impl FnMut(Vec<u8>));
    /// When the next packet is due, if any is waiting.
    fn next_deadline(&self) -> Option<u64>;
    /// After each turn's work (not after the last one): a place to publish stats.
    fn turn_done(&mut self, _now: u64, _stats: &LoopStats) {}
    /// Once, when the loop ends, before the TUN fd is closed.
    fn finished(&mut self, _stats: &LoopStats) {}
}

/// What the loop itself counts.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LoopStats {
    /// Packets the TUN did not take whole.
    pub tun_write_errors: u64,
}

/// Wakes the loop from another thread: an eventfd in its `poll`.
pub struct Waker(OwnedFd);

impl Waker {
    pub fn new() -> io::Result<Self> {
        // SAFETY: plain syscall; the fd is checked and then owned.
        let fd = unsafe { libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: fd is a fresh, valid descriptor nobody else owns.
        Ok(Waker(unsafe { OwnedFd::from_raw_fd(fd) }))
    }

    pub fn wake(&self) {
        let one: u64 = 1;
        // SAFETY: writing 8 bytes from a valid u64 to an eventfd we own.
        unsafe { libc::write(self.0.as_raw_fd(), (&one as *const u64).cast(), 8) };
    }

    fn drain(&self) {
        let mut v: u64 = 0;
        // SAFETY: reading 8 bytes into a u64 from our eventfd.
        unsafe { libc::read(self.0.as_raw_fd(), (&mut v as *mut u64).cast(), 8) };
    }
}

/// Makes the TUN fd non-blocking, as [`run`] needs it.
pub fn set_nonblocking(tun: &OwnedFd) -> io::Result<()> {
    // SAFETY: fcntl on a descriptor we own.
    let ok = unsafe {
        let flags = libc::fcntl(tun.as_raw_fd(), libc::F_GETFL);
        flags >= 0 && libc::fcntl(tun.as_raw_fd(), libc::F_SETFL, flags | libc::O_NONBLOCK) >= 0
    };
    if ok { Ok(()) } else { Err(io::Error::last_os_error()) }
}

/// Packets read from the TUN per turn before the stage gets to release any.
const READ_BATCH: usize = 64;
/// Longest sleep when nothing is due: keeps stats and a polling-only Network fresh.
const IDLE_MS: u64 = 250;

/// Runs the tunnel on the calling thread until the stage says stop or the TUN closes, then
/// closes the TUN fd (`tun` must be non-blocking: [`set_nonblocking`]).
pub fn run<N: Network, S: Stage>(tun: OwnedFd, mut net: N, mut stage: S, waker: &Waker) {
    let clock = Instant::now();
    let now = || clock.elapsed().as_millis() as u64;
    let mut stats = LoopStats::default();
    let mut buf = vec![0u8; 65536];
    let mut inbox: Vec<Vec<u8>> = Vec::new();
    let mut fds: Vec<libc::pollfd> = Vec::new();
    let tun_fd = tun.as_raw_fd();
    let wake_fd = waker.0.as_raw_fd();
    stage.start(&mut net);
    loop {
        if !stage.control(&mut net) {
            break;
        }
        let t = now();

        // app → stage → network
        let tun_ok = read_tun(&tun, &mut buf, |p| stage.submit(t, Direction::Outbound, p));
        stage.poll(t, Direction::Outbound, |p| net.send(p));

        // network → stage → app
        net.recv(&mut inbox);
        for p in inbox.drain(..) {
            stage.submit(t, Direction::Inbound, p);
        }
        let mut errors = 0;
        stage.poll(t, Direction::Inbound, |p| {
            // SAFETY: writing a buffer we own to the TUN fd we own.
            let n = unsafe { libc::write(tun_fd, p.as_ptr().cast(), p.len()) };
            if n != p.len() as isize {
                errors += 1;
            }
        });
        stats.tun_write_errors += errors;

        if !tun_ok {
            break;
        }
        stage.turn_done(t, &stats);

        // Sleep until a packet is due, the TUN or the network has data, or control changes.
        let mut timeout = stage.next_deadline().map_or(IDLE_MS, |d| d.saturating_sub(now()).min(IDLE_MS));
        if let Some(w) = net.wake_in_ms() {
            timeout = timeout.min(w);
        }
        fds.clear();
        fds.extend([tun_fd, wake_fd].map(|fd| libc::pollfd { fd, events: libc::POLLIN, revents: 0 }));
        net.poll_fds(&mut fds);
        // SAFETY: fds is a valid array of pollfd for the duration of the call.
        let n = unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as libc::nfds_t, timeout as i32) };
        if n > 0 {
            net.ready(&fds[2..]);
        }
        if fds[1].revents & libc::POLLIN != 0 {
            waker.drain();
        }
    }
    stage.finished(&stats);
    // `tun` drops here: the TUN fd is closed.
}

/// Reads up to a batch from the TUN into `submit`; false when it is closed or broken.
fn read_tun(tun: &OwnedFd, buf: &mut [u8], mut submit: impl FnMut(Vec<u8>)) -> bool {
    for _ in 0..READ_BATCH {
        // SAFETY: reading into a buffer we own, at most its length.
        let n = unsafe { libc::read(tun.as_raw_fd(), buf.as_mut_ptr().cast(), buf.len()) };
        if n > 0 {
            submit(buf[..n as usize].to_vec());
        } else if n == 0 {
            return false;
        } else {
            let e = io::Error::last_os_error();
            return matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted);
        }
    }
    true
}
