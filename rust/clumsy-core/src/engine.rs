//! The packet loop: one thread owns the TUN fd, both pipelines and the host table.
//!
//! Kotlin today (TunThread.kt): a reader thread, two pipeline worker threads with a lock each,
//! a NIO thread, a global Hosts map and atomics shared between them.
//! Here: one thread, `poll(2)` on the TUN fd and an eventfd, and a deadline from the pipelines.
//! Everything the loop touches is owned by it, so there is nothing to lock on the packet path.
//! Control (config, pause, seed, stop) arrives through a mutex the loop checks only when the
//! eventfd says something changed; stats go out the same way, at most every 100 ms.
//!
//! Where packets go after the outbound pipeline is [`Network`]: for the app, [`crate::net::Stack`]
//! (the TCP/UDP termination of ConnectionHandler.kt); tests also use a reflector. Its sockets
//! join the same `poll`.

use crate::config::{Config, FUNC_COUNT};
use crate::filter::{self, Filter};
use crate::hosts::Hosts;
use crate::pipeline::{PipeStats, Pipeline};
use crate::Direction;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread::JoinHandle;
use std::time::Instant;

/// The network side of the tunnel: takes the app's packets after impairment and hands back
/// the replies.
pub trait Network: Send + 'static {
    /// An outbound packet that has been through the outbound pipeline.
    fn send(&mut self, packet: Vec<u8>);
    /// Moves packets for the app into `out`. Called every turn of the loop.
    fn recv(&mut self, out: &mut Vec<Vec<u8>>);
    /// Appends the descriptors (its sockets) and events that should wake the loop.
    fn poll_fds(&mut self, _fds: &mut Vec<libc::pollfd>) {}
    /// After `poll`: the entries `poll_fds` appended, in the same order, with `revents`.
    fn ready(&mut self, _fds: &[libc::pollfd]) {}
    /// Whether the network under the tunnel has IPv6, and whether the user wants IPv4 only.
    fn configure(&mut self, _ipv6_upstream: bool, _ipv4_only: bool) {}
    /// Resets every connection, as when the device changes network.
    fn cut_all(&mut self) {}
}

/// `VpnService.protect`, from Kotlin: keeps a socket of ours out of the tunnel.
#[uniffi::export(with_foreign)]
pub trait SocketProtector: Send + Sync {
    fn protect(&self, fd: i32) -> bool;
}

#[derive(Debug, Clone, PartialEq, uniffi::Error)]
pub enum EngineError {
    Io { message: String },
    AlreadyRunning,
}

impl std::fmt::Display for EngineError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            EngineError::Io { message } => write!(f, "I/O error: {message}"),
            EngineError::AlreadyRunning => f.write_str("engine already running"),
        }
    }
}

impl std::error::Error for EngineError {}

fn last_os_error() -> EngineError {
    EngineError::Io { message: std::io::Error::last_os_error().to_string() }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, uniffi::Record)]
pub struct DirStats {
    pub offered: u64,
    pub offered_bytes: u64,
    pub sent: u64,
    pub sent_bytes: u64,
    pub dropped: u64,
    pub delay_ms_total: u64,
    pub delay_ms_max: u64,
}

impl From<&PipeStats> for DirStats {
    fn from(s: &PipeStats) -> Self {
        DirStats {
            offered: s.offered,
            offered_bytes: s.offered_bytes,
            sent: s.sent,
            sent_bytes: s.sent_bytes,
            dropped: s.dropped,
            delay_ms_total: s.delay_ms_total,
            delay_ms_max: s.delay_ms_max,
        }
    }
}

/// Everything the UI shows, in one call.
#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct Snapshot {
    pub running: bool,
    pub inbound: DirStats,
    pub outbound: DirStats,
    /// Packets each function acted on, in `Func` order, both directions together.
    pub hits: Vec<u64>,
    pub queued: u64,
    pub recent_hosts: Vec<String>,
    pub tun_write_errors: u64,
}

#[derive(Default)]
struct Control {
    config: Option<Config>,
    paused: Option<bool>,
    seed: Option<i64>,
    clear_hosts: bool,
    ipv6_upstream: Option<bool>,
    cut_all: bool,
    stop: bool,
}

struct Shared {
    control: Mutex<Control>,
    dirty: AtomicBool,
    wake: OwnedFd,
    snapshot: Mutex<Snapshot>,
}

/// A poisoned mutex only means another thread panicked holding it; the data is still usable.
fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

impl Shared {
    fn signal(&self) {
        self.dirty.store(true, Ordering::Release);
        let one: u64 = 1;
        // SAFETY: writing 8 bytes from a valid u64 to an eventfd we own.
        unsafe { libc::write(self.wake.as_raw_fd(), (&one as *const u64).cast(), 8) };
    }

    fn change(&self, f: impl FnOnce(&mut Control)) {
        f(&mut lock(&self.control));
        self.signal();
    }
}

#[derive(uniffi::Object)]
pub struct Engine {
    shared: Arc<Shared>,
    initial: Mutex<Config>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

#[uniffi::export]
impl Engine {
    #[uniffi::constructor]
    pub fn new(config: Config) -> Result<Arc<Self>, EngineError> {
        // SAFETY: plain syscall; the fd is checked and then owned.
        let fd = unsafe { libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC) };
        if fd < 0 {
            return Err(last_os_error());
        }
        Ok(Arc::new(Engine {
            shared: Arc::new(Shared {
                control: Mutex::new(Control::default()),
                dirty: AtomicBool::new(false),
                // SAFETY: fd is a fresh, valid descriptor nobody else owns.
                wake: unsafe { OwnedFd::from_raw_fd(fd) },
                snapshot: Mutex::new(Snapshot::default()),
            }),
            initial: Mutex::new(config.sanitized()),
            thread: Mutex::new(None),
        }))
    }

    /// New settings; the loop picks them up before the next packet.
    pub fn update(&self, config: Config) {
        let config = config.sanitized();
        *lock(&self.initial) = config.clone();
        self.shared.change(|c| c.config = Some(config));
    }

    /// Paused: the tunnel stays up, every function is bypassed.
    pub fn set_paused(&self, paused: bool) {
        self.shared.change(|c| c.paused = Some(paused));
    }

    /// Starts both random sequences over from `seed`.
    pub fn reseed(&self, seed: i64) {
        self.shared.change(|c| c.seed = Some(seed));
    }

    pub fn clear_hosts(&self) {
        self.shared.change(|c| c.clear_hosts = true);
    }

    /// Whether the network under the tunnel has IPv6 (see ClumsyVpnService.underlyingHasIpv6).
    pub fn set_ipv6_upstream(&self, has: bool) {
        self.shared.change(|c| c.ipv6_upstream = Some(has));
    }

    /// Resets every open connection: TCP clients get an RST, UDP flows a new source port.
    pub fn cut_all(&self) {
        self.shared.change(|c| c.cut_all = true);
    }

    /// Takes the TUN fd (`ParcelFileDescriptor.detachFd()`; closed by [`Engine::stop`]) and runs
    /// the tunnel with the TCP/UDP termination on its own thread.
    pub fn start(&self, tun_fd: i32, protector: Arc<dyn SocketProtector>, seed: i64) -> Result<(), EngineError> {
        if tun_fd < 0 {
            return Err(EngineError::Io { message: format!("bad fd {tun_fd}") });
        }
        // SAFETY: Kotlin detached the fd and hands its ownership over.
        let tun = unsafe { OwnedFd::from_raw_fd(tun_fd) };
        let stack = crate::net::Stack::new(Box::new(move |fd| protector.protect(fd)));
        self.start_with(tun, stack, seed)
    }

    /// The latest stats; at most 100 ms old while running.
    pub fn snapshot(&self) -> Snapshot {
        lock(&self.shared.snapshot).clone()
    }

    pub fn is_running(&self) -> bool {
        lock(&self.thread).as_ref().is_some_and(|t| !t.is_finished())
    }

    /// Stops the loop, waits for it and closes the TUN fd. Safe to call twice.
    pub fn stop(&self) {
        self.shared.change(|c| c.stop = true);
        if let Some(t) = lock(&self.thread).take() {
            let _ = t.join();
        }
    }
}

impl Engine {
    /// Takes the TUN fd (from `ParcelFileDescriptor.detachFd()`) and runs the loop on its own
    /// thread until [`Engine::stop`].
    pub fn start_with<N: Network>(&self, tun: OwnedFd, net: N, seed: i64) -> Result<(), EngineError> {
        let mut slot = lock(&self.thread);
        if slot.as_ref().is_some_and(|t| !t.is_finished()) {
            return Err(EngineError::AlreadyRunning);
        }
        // SAFETY: fcntl on a descriptor we own.
        let ok = unsafe {
            let flags = libc::fcntl(tun.as_raw_fd(), libc::F_GETFL);
            flags >= 0 && libc::fcntl(tun.as_raw_fd(), libc::F_SETFL, flags | libc::O_NONBLOCK) >= 0
        };
        if !ok {
            return Err(last_os_error());
        }
        lock(&self.shared.control).stop = false;
        let shared = self.shared.clone();
        let config = lock(&self.initial).clone();
        let t = std::thread::Builder::new()
            .name("clumsy-rs".into())
            .spawn(move || Loop::new(shared, tun, net, config, seed).run())
            .map_err(|e| EngineError::Io { message: e.to_string() })?;
        *slot = Some(t);
        Ok(())
    }
}

/// Packets read from the TUN per turn before the pipelines get to run.
const READ_BATCH: usize = 64;
const STATS_EVERY_MS: u64 = 100;
/// Longest sleep when nothing is due: keeps stats and a polling-only Network fresh.
const IDLE_MS: u64 = 250;

struct Loop<N> {
    shared: Arc<Shared>,
    tun: OwnedFd,
    net: N,
    config: Config,
    paused: bool,
    /// What the pipelines apply: all off while paused.
    effective: Config,
    filter: Option<Filter>,
    hosts: Hosts,
    outbound: Pipeline,
    inbound: Pipeline,
    clock: Instant,
    tun_write_errors: u64,
    ipv6_upstream: bool,
}

impl<N: Network> Loop<N> {
    fn new(shared: Arc<Shared>, tun: OwnedFd, net: N, config: Config, seed: i64) -> Self {
        let mut l = Loop {
            shared,
            tun,
            net,
            config: Config::default(),
            paused: false,
            effective: Config::default(),
            filter: None,
            hosts: Hosts::default(),
            outbound: Pipeline::new(Direction::Outbound, seed),
            inbound: Pipeline::new(Direction::Inbound, seed),
            clock: Instant::now(),
            tun_write_errors: 0,
            ipv6_upstream: false,
        };
        l.set_config(config);
        l
    }

    fn now(&self) -> u64 {
        self.clock.elapsed().as_millis() as u64
    }

    fn set_config(&mut self, config: Config) {
        // Parsed once per change, not per packet. A bad filter means everything is in scope,
        // as in Impairer.inScope.
        self.filter = Filter::parse(&config.filter).ok();
        self.net.configure(self.ipv6_upstream, config.ipv4_only);
        self.config = config;
        self.effective = if self.paused { self.config.all_off() } else { self.config.clone() };
    }

    /// Applies pending control changes; false when asked to stop.
    fn take_control(&mut self) -> bool {
        if !self.shared.dirty.swap(false, Ordering::AcqRel) {
            return true;
        }
        let c = std::mem::take(&mut *lock(&self.shared.control));
        if let Some(p) = c.paused {
            self.paused = p;
            let cfg = c.config.clone().unwrap_or_else(|| self.config.clone());
            self.set_config(cfg);
        } else if let Some(cfg) = c.config {
            self.set_config(cfg);
        }
        if let Some(seed) = c.seed {
            self.outbound.reseed(seed);
            self.inbound.reseed(seed);
        }
        if c.clear_hosts {
            self.hosts.clear();
        }
        if let Some(v6) = c.ipv6_upstream {
            self.ipv6_upstream = v6;
            self.net.configure(v6, self.config.ipv4_only);
        }
        if c.cut_all {
            self.net.cut_all();
        }
        !c.stop
    }

    fn bypass(&self, b: &[u8], dir: Direction) -> bool {
        if !self.effective.any_enabled() {
            return false;
        }
        let Some(f) = &self.filter else { return false };
        match filter::remote_of(b, dir) {
            Some(remote) => !f.matches(&remote, &self.hosts),
            None => true,
        }
    }

    fn submit(&mut self, dir: Direction, now: u64, packet: Vec<u8>) {
        self.hosts.observe(&packet, dir);
        let bypass = self.bypass(&packet, dir);
        let p = if dir == Direction::Outbound { &mut self.outbound } else { &mut self.inbound };
        p.submit(now, packet, &self.effective, bypass);
    }

    /// Reads up to a batch from the TUN; false when it is closed or broken.
    fn read_tun(&mut self, buf: &mut [u8], now: u64) -> bool {
        for _ in 0..READ_BATCH {
            // SAFETY: reading into a buffer we own, at most its length.
            let n = unsafe { libc::read(self.tun.as_raw_fd(), buf.as_mut_ptr().cast(), buf.len()) };
            if n > 0 {
                self.submit(Direction::Outbound, now, buf[..n as usize].to_vec());
            } else if n == 0 {
                return false;
            } else {
                let e = std::io::Error::last_os_error();
                return matches!(e.kind(), std::io::ErrorKind::WouldBlock | std::io::ErrorKind::Interrupted);
            }
        }
        true
    }

    fn publish(&self, running: bool) {
        let mut hits = vec![0u64; FUNC_COUNT];
        for (i, h) in hits.iter_mut().enumerate() {
            *h = self.outbound.stats.hits[i] + self.inbound.stats.hits[i];
        }
        *lock(&self.shared.snapshot) = Snapshot {
            running,
            inbound: (&self.inbound.stats).into(),
            outbound: (&self.outbound.stats).into(),
            hits,
            queued: (self.inbound.len() + self.outbound.len()) as u64,
            recent_hosts: self.hosts.recent(12),
            tun_write_errors: self.tun_write_errors,
        };
    }

    fn run(mut self) {
        let mut buf = vec![0u8; 65536];
        let mut inbox: Vec<Vec<u8>> = Vec::new();
        let mut last_stats = 0;
        let mut fds: Vec<libc::pollfd> = Vec::new();
        let tun_fd = self.tun.as_raw_fd();
        let wake_fd = self.shared.wake.as_raw_fd();
        loop {
            if !self.take_control() {
                break;
            }
            let now = self.now();

            // app → outbound pipeline → network
            let tun_ok = self.read_tun(&mut buf, now);
            let cfg = &self.effective;
            let net = &mut self.net;
            self.outbound.poll(now, cfg, |p| net.send(p));

            // network → inbound pipeline → app
            self.net.recv(&mut inbox);
            for p in inbox.drain(..) {
                self.submit(Direction::Inbound, now, p);
            }
            let mut errors = 0;
            self.inbound.poll(now, &self.effective, |p| {
                // SAFETY: writing a buffer we own to the TUN fd we own.
                let n = unsafe { libc::write(tun_fd, p.as_ptr().cast(), p.len()) };
                if n != p.len() as isize {
                    errors += 1;
                }
            });
            self.tun_write_errors += errors;

            if !tun_ok {
                break;
            }
            if now >= last_stats + STATS_EVERY_MS {
                self.publish(true);
                last_stats = now;
            }

            // Sleep until a packet is due, the TUN or the network has data, or control changes.
            let due = [self.outbound.next_deadline(), self.inbound.next_deadline()]
                .into_iter()
                .flatten()
                .min();
            let timeout = due.map_or(IDLE_MS, |d| d.saturating_sub(self.now()).min(IDLE_MS));
            fds.clear();
            fds.extend([tun_fd, wake_fd].map(|fd| libc::pollfd { fd, events: libc::POLLIN, revents: 0 }));
            self.net.poll_fds(&mut fds);
            // SAFETY: fds is a valid array of pollfd for the duration of the call.
            let n = unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as libc::nfds_t, timeout as i32) };
            if n > 0 {
                self.net.ready(&fds[2..]);
            }
            if fds[1].revents & libc::POLLIN != 0 {
                let mut v: u64 = 0;
                // SAFETY: reading 8 bytes into a u64 from our eventfd.
                unsafe { libc::read(wake_fd, (&mut v as *mut u64).cast(), 8) };
            }
        }
        self.publish(false);
        // `self.tun` drops here: the TUN fd is closed.
    }
}

#[cfg(test)]
mod tests {
    //! The loop end to end on the host: a SOCK_SEQPACKET socketpair stands in for the TUN
    //! (it keeps packet boundaries like a TUN does), a reflector for the network.
    use super::*;
    use crate::config::Func;
    use crate::pipeline::tests::{tcp, udp, PAYLOAD_AT};
    use std::time::Duration;

    /// Sends every packet straight back with source and destination swapped.
    struct Reflect(Vec<Vec<u8>>);

    impl Network for Reflect {
        fn send(&mut self, mut p: Vec<u8>) {
            let (a, b) = p.split_at_mut(16);
            a[12..16].swap_with_slice(&mut b[..4]);
            self.0.push(p);
        }
        fn recv(&mut self, out: &mut Vec<Vec<u8>>) {
            out.append(&mut self.0);
        }
    }

    fn tun_pair() -> (OwnedFd, OwnedFd) {
        let mut sv = [0; 2];
        // SAFETY: socketpair fills two fresh descriptors on success.
        let r = unsafe { libc::socketpair(libc::AF_UNIX, libc::SOCK_SEQPACKET, 0, sv.as_mut_ptr()) };
        assert_eq!(r, 0);
        unsafe { (OwnedFd::from_raw_fd(sv[0]), OwnedFd::from_raw_fd(sv[1])) }
    }

    fn send(fd: &OwnedFd, p: &[u8]) {
        let n = unsafe { libc::write(fd.as_raw_fd(), p.as_ptr().cast(), p.len()) };
        assert_eq!(n, p.len() as isize);
    }

    /// Packets the "app" receives within `wait`, with when they arrived.
    fn recv_all(fd: &OwnedFd, wait: Duration, start: Instant) -> Vec<(u128, Vec<u8>)> {
        let mut out = Vec::new();
        let end = Instant::now() + wait;
        let mut buf = [0u8; 2048];
        while let Some(left) = end.checked_duration_since(Instant::now()) {
            let mut pfd = libc::pollfd { fd: fd.as_raw_fd(), events: libc::POLLIN, revents: 0 };
            if unsafe { libc::poll(&mut pfd, 1, left.as_millis() as i32) } <= 0 {
                break;
            }
            let n = unsafe { libc::read(fd.as_raw_fd(), buf.as_mut_ptr().cast(), buf.len()) };
            if n <= 0 {
                break;
            }
            out.push((start.elapsed().as_millis(), buf[..n as usize].to_vec()));
        }
        out
    }

    #[test]
    fn reflects_untouched_when_nothing_is_on() {
        let (app, tun) = tun_pair();
        let e = Engine::new(Config::default()).unwrap();
        e.start_with(tun, Reflect(Vec::new()), 1).unwrap();
        let t0 = Instant::now();
        for i in 1..=50 {
            send(&app, &udp(i));
        }
        let got = recv_all(&app, Duration::from_millis(300), t0);
        assert_eq!(got.len(), 50);
        assert_eq!(got.iter().map(|g| g.1[28]).collect::<Vec<_>>(), (1..=50).collect::<Vec<_>>());
        assert_eq!(&got[0].1[12..16], &[93, 184, 216, 34]); // swapped by the reflector
        e.stop();
        assert!(!e.is_running());
    }

    #[test]
    fn lag_and_filter_apply_end_to_end_and_live_updates_take_effect() {
        let (app, tun) = tun_pair();
        let cfg = Config { lag_ms: 150, filter: "tcp".into(), ..Config::default() }.on(Func::Lag);
        let e = Engine::new(cfg.clone()).unwrap();
        e.start_with(tun, Reflect(Vec::new()), 1).unwrap();

        let t0 = Instant::now();
        send(&app, &tcp(1, 8)); // lagged out and back in: ~300 ms
        send(&app, &udp(2)); // outside the filter: straight through
        let got = recv_all(&app, Duration::from_millis(600), t0);
        assert_eq!(got.len(), 2);
        assert_eq!(got[0].1[28], 2);
        assert!(got[0].0 < 50, "udp at {}", got[0].0);
        assert_eq!(got[1].1[PAYLOAD_AT], 1);
        assert!((295..450).contains(&got[1].0), "tcp at {}", got[1].0);

        // live: drop every TCP packet both ways (outbound TCP really drops)
        e.update(Config { drop_chance: 100.0, ..cfg }.on(Func::Drop));
        std::thread::sleep(Duration::from_millis(20));
        let t1 = Instant::now();
        send(&app, &tcp(3, 8));
        send(&app, &udp(4));
        let got = recv_all(&app, Duration::from_millis(500), t1);
        assert_eq!(got.iter().map(|g| g.1[28]).collect::<Vec<_>>(), [4]);

        // paused: everything passes at once
        e.set_paused(true);
        std::thread::sleep(Duration::from_millis(20));
        let t2 = Instant::now();
        send(&app, &tcp(5, 8));
        let got = recv_all(&app, Duration::from_millis(200), t2);
        assert_eq!(got.len(), 1);
        assert!(got[0].0 < 50);

        std::thread::sleep(Duration::from_millis(120));
        let s = e.snapshot();
        assert!(s.running);
        assert_eq!(s.outbound.offered, 5);
        assert_eq!(s.outbound.dropped, 1);
        assert_eq!(s.hits[Func::Drop as usize], 1);
        e.stop();
        assert!(!e.snapshot().running);
    }

    /// The whole path with the real termination: a hand-written TCP client on the TUN side,
    /// lag both ways, a real server on 127.0.0.1 sending 2 MB.
    #[test]
    fn tcp_download_through_the_engine_with_lag() {
        use crate::net::{Out, Stack, ACK, FIN, SYN};
        use std::io::Write;
        use std::net::{SocketAddr, TcpListener};
        const SIZE: usize = 2 << 20;
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let to = server.local_addr().unwrap();
        let srv = std::thread::spawn(move || {
            let (mut c, _) = server.accept().unwrap();
            c.write_all(&vec![7u8; SIZE]).unwrap();
        });
        let (app, tun) = tun_pair();
        let e = Engine::new(Config { lag_ms: 20, ..Config::default() }.on(Func::Lag)).unwrap();
        e.start_with(tun, Stack::new(Box::new(|_| true)), 1).unwrap();

        let me: SocketAddr = "10.111.222.1:40100".parse().unwrap();
        let seg = |seq: u32, ack: u32, flags: u8, opts: &[u8]| {
            let mut o = Out::default();
            o.tcp(me, to, seq, ack, flags, 1024, opts, &[]); // window 1024 << 7 = 128 KB
            o.packets.remove(0)
        };
        let t0 = Instant::now();
        send(&app, &seg(1, 0, SYN, &[2, 4, 0x05, 0xB4, 1, 3, 3, 7]));
        let synack = recv_all(&app, Duration::from_millis(500), t0);
        let p = &synack[0].1;
        assert_eq!(p[33] & (SYN | ACK), SYN | ACK);
        assert!(synack[0].0 >= 40, "SYN and SYN-ACK both lagged: {} ms", synack[0].0);
        let mut ack = u32::from_be_bytes(p[24..28].try_into().unwrap()).wrapping_add(1);
        send(&app, &seg(2, ack, ACK, &[]));

        let mut got = 0usize;
        let end = Instant::now() + Duration::from_secs(20);
        'outer: while Instant::now() < end {
            for (_, p) in recv_all(&app, Duration::from_millis(30), t0) {
                let seq = u32::from_be_bytes(p[24..28].try_into().unwrap());
                let data = p.len() - 20 - (p[32] >> 4) as usize * 4;
                if data > 0 {
                    assert_eq!(seq, ack, "in order");
                    got += data;
                    ack = ack.wrapping_add(data as u32);
                }
                if p[33] & FIN != 0 {
                    ack = ack.wrapping_add(1);
                    send(&app, &seg(2, ack, ACK | FIN, &[]));
                    break 'outer;
                }
            }
            send(&app, &seg(2, ack, ACK, &[]));
        }
        assert_eq!(got, SIZE);
        srv.join().unwrap();
        std::thread::sleep(Duration::from_millis(150));
        let s = e.snapshot();
        assert!(s.inbound.sent as usize >= SIZE / 1460);
        e.stop();
    }

    #[test]
    fn closing_the_tun_ends_the_loop() {
        let (app, tun) = tun_pair();
        let e = Engine::new(Config::default()).unwrap();
        e.start_with(tun, Reflect(Vec::new()), 1).unwrap();
        assert_eq!(e.start_with(tun_pair().1, Reflect(Vec::new()), 1), Err(EngineError::AlreadyRunning));
        drop(app);
        let end = Instant::now() + Duration::from_secs(2);
        while e.is_running() && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(!e.is_running());
    }
}
