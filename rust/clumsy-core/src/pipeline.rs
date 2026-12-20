//! Applies clumsy's functions to the packets of one direction. Port of `impair/Pipeline.kt`;
//! its doc explains the inbound-TCP "deliver late instead of losing" rule kept here.
//!
//! The big design difference: Kotlin's Pipeline owns a worker thread, a lock and the wall
//! clock. This one owns none of them. It is a state machine driven from outside:
//!
//!   submit(now, packet)   a packet arrives
//!   poll(now, sink)       release everything due by `now`
//!   next_deadline()       when to call poll again
//!
//! So tests run on a virtual clock (exact, no sleeps, no flakiness), and the engine drives
//! both directions from one thread with no locks at all.

use crate::config::{Config, Func, FUNC_COUNT};
use crate::packet::{self, PacketInfo};
use crate::random::JavaRandom;
use crate::Direction;
use std::collections::BTreeMap;

const MIN_RTO_MS: f64 = 200.0;
const OOD_GIVE_UP_MS: u64 = 10;

/// Release time, then arrival order: the BTreeMap key. Unlike a heap it lets the held
/// out-of-order packet be taken out and put back.
type Key = (u64, u64);

#[derive(Debug)]
struct Entry {
    data: Vec<u8>,
    /// Waited out Lag already: released as is.
    lagged: bool,
    /// When the packet entered the pipeline, for the report's delay.
    born: u64,
}

/// Buckets of the delay histogram, as Report.HIST.
pub const HIST: usize = 64;

/// Log-scale bucket of a delay, four per doubling: Report.bucketOf.
pub fn bucket_of(ms: u64) -> usize {
    if ms == 0 { 0 } else { (((ms as f64 + 1.0).ln() / 2f64.ln() * 4.0) as usize).min(HIST - 1) }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PipeStats {
    pub offered: u64,
    pub offered_bytes: u64,
    pub sent: u64,
    pub sent_bytes: u64,
    pub dropped: u64,
    pub delay_ms_total: u64,
    pub delay_ms_max: u64,
    /// Largest delay since the owner last reset it (the report wants one per interval).
    pub delay_ms_window_max: u64,
    /// Packets sent per delay bucket ([`bucket_of`]).
    pub hist: Vec<u64>,
    pub hits: [u64; FUNC_COUNT],
}

impl Default for PipeStats {
    fn default() -> Self {
        PipeStats {
            offered: 0,
            offered_bytes: 0,
            sent: 0,
            sent_bytes: 0,
            dropped: 0,
            delay_ms_total: 0,
            delay_ms_max: 0,
            delay_ms_window_max: 0,
            hist: vec![0; HIST],
            hits: [0; FUNC_COUNT],
        }
    }
}

pub struct Pipeline {
    dir: Direction,
    queue: BTreeMap<Key, Entry>,
    next_seq: u64,
    throttle_end: u64,
    ood_held: Option<Key>,
    bandwidth_busy_until: f64,
    lag_last: u64,
    rng: JavaRandom,
    tamper_ix: usize,
    pub stats: PipeStats,
}

impl Pipeline {
    pub fn new(dir: Direction, seed: i64) -> Self {
        Pipeline {
            dir,
            queue: BTreeMap::new(),
            next_seq: 0,
            throttle_end: 0,
            ood_held: None,
            bandwidth_busy_until: 0.0,
            lag_last: 0,
            rng: Self::rng_for(dir, seed),
            tamper_ix: 0,
            stats: PipeStats::default(),
        }
    }

    /// Same sequence as Kotlin's `java.util.Random(seed * 31 + dir.ordinal)`.
    fn rng_for(dir: Direction, seed: i64) -> JavaRandom {
        JavaRandom::new(seed.wrapping_mul(31).wrapping_add(dir as i64))
    }

    /// Starts the random sequence over: the same seed gives the same decisions.
    pub fn reseed(&mut self, seed: i64) {
        self.rng = Self::rng_for(self.dir, seed);
    }

    pub fn len(&self) -> usize {
        self.queue.len()
    }

    pub fn is_empty(&self) -> bool {
        self.queue.is_empty()
    }

    pub fn clear(&mut self) {
        self.queue.clear();
        self.ood_held = None;
    }

    /// When the next packet is due, if any.
    pub fn next_deadline(&self) -> Option<u64> {
        self.queue.keys().next().map(|k| k.0)
    }

    fn push(&mut self, at: u64, e: Entry) -> Key {
        let key = (at, self.next_seq);
        self.next_seq += 1;
        self.queue.insert(key, e);
        key
    }

    fn hit(&mut self, f: Func) {
        self.stats.hits[f as usize] += 1;
    }

    fn chance(&mut self, pct: f64) -> bool {
        pct >= 100.0 || (pct > 0.0 && self.rng.next_double() * 100.0 < pct)
    }

    /// A packet arrives at `now` (ms). `bypass`: outside the filter, so it only keeps its place
    /// in line.
    pub fn submit(&mut self, now: u64, data: Vec<u8>, cfg: &Config, bypass: bool) {
        self.stats.offered += 1;
        self.stats.offered_bytes += data.len() as u64;
        if bypass {
            self.push(now, Entry { data, lagged: true, born: now });
            return;
        }
        let lag = cfg.sw(Func::Lag).applies_to(self.dir) && (cfg.lag_ms > 0 || cfg.lag_jitter_ms > 0);
        let mut at = now;
        if lag {
            self.hit(Func::Lag);
            let j = cfg.lag_jitter_ms;
            let delay = if j > 0 { cfg.lag_ms + self.rng.next_int(2 * j + 1) - j } else { cfg.lag_ms };
            // Jitter never reorders: a packet waits for the one before it, like on a real link.
            at = (at + delay.max(0) as u64).max(self.lag_last);
            self.lag_last = at;
        }
        self.push(at, Entry { data, lagged: false, born: now });
    }

    /// Releases every packet due by `now` into `sink`, in order.
    pub fn poll(&mut self, now: u64, cfg: &Config, mut sink: impl FnMut(Vec<u8>)) {
        while let Some(entry) = self.queue.first_entry() {
            if entry.key().0 > now {
                break;
            }
            let key = *entry.key();
            let e = entry.remove();
            if self.ood_held == Some(key) {
                self.ood_held = None;
            }
            if e.lagged {
                let delay = now.saturating_sub(e.born);
                self.stats.sent += 1;
                self.stats.sent_bytes += e.data.len() as u64;
                self.stats.delay_ms_total += delay;
                self.stats.delay_ms_max = self.stats.delay_ms_max.max(delay);
                self.stats.delay_ms_window_max = self.stats.delay_ms_window_max.max(delay);
                self.stats.hist[bucket_of(delay)] += 1;
                sink(e.data);
            } else {
                self.after_lag(now, e, cfg);
            }
        }
    }

    /// Runs every function after lag on one packet.
    fn after_lag(&mut self, now: u64, e: Entry, cfg: &Config) {
        let dir = self.dir;
        let info = PacketInfo::parse(&e.data);
        let retransmits = dir == Direction::Inbound && info.is_some_and(|i| i.is_tcp());
        let mut at = now as f64;

        // Drop
        if cfg.sw(Func::Drop).applies_to(dir) && self.chance(cfg.drop_chance) {
            self.hit(Func::Drop);
            if !retransmits {
                self.stats.dropped += 1;
                return;
            }
            at += self.retransmit_delay(cfg.drop_chance, 6);
        }

        // Throttle: a time frame starts by chance; everything inside it is held until it ends.
        if cfg.sw(Func::Throttle).applies_to(dir) {
            if now >= self.throttle_end && self.chance(cfg.throttle_chance) {
                self.throttle_end = now + cfg.throttle_frame_ms as u64;
            }
            if now < self.throttle_end {
                self.hit(Func::Throttle);
                at = at.max(self.throttle_end as f64);
                if cfg.throttle_drop {
                    if !retransmits {
                        self.stats.dropped += 1;
                        return;
                    }
                    at += self.retransmit_delay(100.0, 1);
                }
            }
        }

        // Duplicate: count copies in total, like clumsy.
        let copies = if cfg.sw(Func::Duplicate).applies_to(dir) && self.chance(cfg.dup_chance) {
            self.hit(Func::Duplicate);
            cfg.dup_count as usize
        } else {
            1
        };

        // Every copy starts from the bytes as they arrived. Each `data` is its own `Vec`, so a
        // copy cannot see another's tampering. (Kotlin's array aliasing did, before 2026-12-19.)
        let mut original = e.data;
        for i in 0..copies {
            let mut data = if i + 1 == copies { std::mem::take(&mut original) } else { original.clone() };
            let mut p_at = at;

            if let Some(info) = info {
                if cfg.sw(Func::Tamper).applies_to(dir)
                    && info.payload_len() > 0
                    && self.chance(cfg.tamper_chance)
                {
                    self.hit(Func::Tamper);
                    let good = (retransmits && !cfg.tamper_checksum).then(|| data.clone());
                    packet::tamper(&mut data, &info, &mut self.tamper_ix);
                    if cfg.tamper_checksum {
                        packet::fix_transport_checksum(&mut data, &info);
                    } else if dir == Direction::Outbound {
                        // The tunnel never checks client checksums; a real receiver would discard it.
                        self.stats.dropped += 1;
                        continue;
                    } else if let Some(good) = good {
                        // The app's kernel discards the corrupt copy; the intact one follows as a
                        // retransmission.
                        self.schedule(std::mem::replace(&mut data, good), p_at, e.born, cfg);
                        p_at += self.retransmit_delay(0.0, 6);
                    }
                }

                if info.is_tcp()
                    && cfg.sw(Func::Reset).applies_to(dir)
                    && info.total_len > info.ip_header_len + 20
                    && self.chance(cfg.reset_chance)
                {
                    self.hit(Func::Reset);
                    packet::set_rst(&mut data, &info);
                    packet::fix_transport_checksum(&mut data, &info);
                }
            }

            // Bandwidth: paced through the queue (clumsy drops instead, which inbound TCP cannot
            // survive here).
            let kbps = if dir == Direction::Inbound { cfg.bandwidth_kbps } else { cfg.bandwidth_up_kbps };
            if cfg.sw(Func::Bandwidth).applies_to(dir) && kbps > 0 {
                let start = p_at.max(self.bandwidth_busy_until);
                if start > p_at {
                    self.hit(Func::Bandwidth);
                }
                self.bandwidth_busy_until = start + data.len() as f64 * 1000.0 / (kbps as f64 * 1024.0);
                p_at = start;
            }

            self.schedule(data, p_at, e.born, cfg);
        }
    }

    /// Queues a final packet; implements out-of-order by holding one packet back.
    fn schedule(&mut self, data: Vec<u8>, at: f64, born: u64, cfg: &Config) {
        let release = at.ceil() as u64;
        let key = self.push(release, Entry { data, lagged: true, born });

        if let Some(held) = self.ood_held.take() {
            // Release the held packet right after this one: the two have swapped places.
            if let Some(h) = self.queue.remove(&held) {
                self.push(release, h);
            }
        } else if cfg.sw(Func::Ood).applies_to(self.dir) && self.chance(cfg.ood_chance) {
            self.hit(Func::Ood);
            let e = self.queue.remove(&key).expect("just inserted");
            // sent anyway if nothing follows soon
            self.ood_held = Some(self.push(release + OOD_GIVE_UP_MS, e));
        }
    }

    /// Time a TCP sender needs to recover a lost segment: 200 ms RTO doubling per repeated loss.
    fn retransmit_delay(&mut self, loss_pct: f64, max_tries: u32) -> f64 {
        let mut delay = 0.0;
        let mut rto = MIN_RTO_MS;
        let mut tries = 0;
        loop {
            delay += rto;
            rto *= 2.0;
            tries += 1;
            if !(tries < max_tries && self.chance(loss_pct)) {
                return delay;
            }
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    //! PipelineTest.kt on a virtual clock: exact times instead of sleeps and tolerances.
    use super::*;
    use crate::config::FnSwitch;

    pub const PAYLOAD_AT: usize = 40;

    fn ipv4(proto: u8, l4: usize, payload_len: usize, id: u8, payload_at: usize) -> Vec<u8> {
        let total = 20 + l4 + payload_len;
        let mut b = vec![0u8; total];
        b[0] = 0x45;
        b[2..4].copy_from_slice(&(total as u16).to_be_bytes());
        b[8] = 64;
        b[9] = proto;
        b[12..16].copy_from_slice(&[10, 0, 0, 1]);
        b[16..20].copy_from_slice(&[93, 184, 216, 34]);
        for (i, v) in b.iter_mut().enumerate().skip(payload_at) {
            *v = (i * 7) as u8;
        }
        b[payload_at] = id;
        if proto == 17 {
            b[24..26].copy_from_slice(&((8 + payload_len) as u16).to_be_bytes());
        }
        b
    }

    pub fn tcp(id: u8, payload_len: usize) -> Vec<u8> {
        let mut b = ipv4(6, 20, payload_len, id, PAYLOAD_AT);
        b[32] = 0x50; // data offset 5
        b[33] = 0x18; // PSH|ACK
        let info = PacketInfo::parse(&b).unwrap();
        packet::fix_transport_checksum(&mut b, &info);
        b
    }

    pub fn udp(id: u8) -> Vec<u8> {
        ipv4(17, 8, 8, id, 28)
    }

    /// Independent check: one's-complement sum over pseudo-header + segment must be 0xFFFF.
    pub fn checksum_valid(b: &[u8]) -> bool {
        let w = |i: usize| u16::from_be_bytes([b[i], b[i + 1]]) as u64;
        let total = w(2) as usize;
        let mut sum: u64 = (12..20).step_by(2).map(w).sum::<u64>() + b[9] as u64 + (total - 20) as u64;
        let mut i = 20;
        while i + 1 < total {
            sum += w(i);
            i += 2;
        }
        if i < total {
            sum += (b[i] as u64) << 8;
        }
        while sum >> 16 != 0 {
            sum = (sum & 0xFFFF) + (sum >> 16);
        }
        sum == 0xFFFF
    }

    /// Runs the clock forward from deadline to deadline until the pipeline is empty.
    fn drain(p: &mut Pipeline, cfg: &Config, out: &mut Vec<(u64, Vec<u8>)>) {
        while let Some(t) = p.next_deadline() {
            p.poll(t, cfg, |d| out.push((t, d)));
        }
    }

    fn run(dir: Direction, cfg: &Config, pkts: Vec<(u64, Vec<u8>)>) -> Vec<(u64, Vec<u8>)> {
        let mut p = Pipeline::new(dir, 1);
        let mut out = Vec::new();
        for (t, data) in pkts {
            // release what is due before this arrival
            while p.next_deadline().is_some_and(|d| d <= t) {
                let d = p.next_deadline().unwrap();
                p.poll(d, cfg, |x| out.push((d, x)));
            }
            p.submit(t, data, cfg, false);
            p.poll(t, cfg, |x| out.push((t, x)));
        }
        drain(&mut p, cfg, &mut out);
        out
    }

    fn ids(out: &[(u64, Vec<u8>)]) -> Vec<u8> {
        out.iter().map(|(_, d)| d[PAYLOAD_AT]).collect()
    }

    #[test]
    fn passes_through_unchanged_when_nothing_enabled() {
        let pkts: Vec<_> = (1..=20).map(|i| (0, tcp(i, 8))).collect();
        let out = run(Direction::Inbound, &Config::default(), pkts.clone());
        assert_eq!(ids(&out), (1..=20).collect::<Vec<_>>());
        assert!(out.iter().zip(&pkts).all(|((t, a), (_, b))| *t == 0 && a == b));
    }

    #[test]
    fn lag_delays_and_keeps_order() {
        let cfg = Config { lag_ms: 150, ..Config::default() }.on(Func::Lag);
        let out = run(Direction::Outbound, &cfg, (1..=10).map(|i| (i as u64, tcp(i, 8))).collect());
        assert_eq!(ids(&out), (1..=10).collect::<Vec<_>>());
        assert_eq!(out[0].0, 151);
        assert_eq!(out[9].0, 160);
    }

    #[test]
    fn lag_only_applies_to_selected_direction() {
        let cfg = Config { lag_ms: 500, ..Config::default() }
            .with(Func::Lag, FnSwitch { enabled: true, inbound: false, outbound: true });
        let out = run(Direction::Inbound, &cfg, vec![(0, tcp(1, 8))]);
        assert_eq!(out[0].0, 0);
    }

    #[test]
    fn drop_removes_outbound_and_udp() {
        let cfg = Config { drop_chance: 100.0, ..Config::default() }.on(Func::Drop);
        assert!(run(Direction::Inbound, &cfg, vec![(0, udp(1))]).is_empty());
        assert!(run(Direction::Outbound, &cfg, vec![(0, tcp(2, 8))]).is_empty());
    }

    #[test]
    fn inbound_tcp_drop_is_delivered_late_not_lost() {
        let cfg = Config { drop_chance: 100.0, ..Config::default() }.on(Func::Drop);
        let out = run(Direction::Inbound, &cfg, vec![(0, tcp(1, 8))]);
        // 100 % loss: six tries of a doubling 200 ms RTO = 200+400+...+6400
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].0, 12_600);
    }

    #[test]
    fn duplicate_makes_count_copies() {
        let cfg = Config { dup_chance: 100.0, dup_count: 3, ..Config::default() }.on(Func::Duplicate);
        assert_eq!(ids(&run(Direction::Outbound, &cfg, vec![(0, tcp(7, 8))])), [7, 7, 7]);
    }

    #[test]
    fn duplicates_are_tampered_independently() {
        let cfg = Config { dup_chance: 100.0, dup_count: 2, tamper_chance: 100.0, ..Config::default() }
            .on(Func::Duplicate)
            .on(Func::Tamper);
        let original = tcp(1, 40);
        let out = run(Direction::Inbound, &cfg, vec![(0, original.clone())]);
        assert_eq!(out.len(), 2);
        for (_, d) in &out {
            assert!(checksum_valid(d));
            // each copy differs from the original only in the payload's middle quarter
            let changed: Vec<usize> = (0..d.len()).filter(|&i| d[i] != original[i] && i != 36 && i != 37).collect();
            assert_eq!(changed.len(), 10, "{changed:?}");
        }
    }

    #[test]
    fn out_of_order_swaps_with_next_packet() {
        let cfg = Config { ood_chance: 100.0, ..Config::default() }.on(Func::Ood);
        let out = run(Direction::Inbound, &cfg, (1..=3).map(|i| (0, tcp(i, 8))).collect());
        assert_eq!(ids(&out), [2, 1, 3]);
    }

    #[test]
    fn throttle_holds_then_releases_together() {
        let cfg = Config { throttle_chance: 100.0, throttle_frame_ms: 200, ..Config::default() }.on(Func::Throttle);
        let out = run(Direction::Outbound, &cfg, vec![(0, tcp(1, 8)), (50, tcp(2, 8))]);
        assert_eq!(ids(&out), [1, 2]);
        assert!(out.iter().all(|(t, _)| *t == 200));
    }

    #[test]
    fn tamper_with_checksum_keeps_packet_valid() {
        let cfg = Config { tamper_chance: 100.0, tamper_checksum: true, ..Config::default() }.on(Func::Tamper);
        let original = tcp(1, 40);
        let out = run(Direction::Inbound, &cfg, vec![(0, original.clone())]);
        let got = &out[0].1;
        assert_ne!(&original, got);
        assert!(checksum_valid(got));
        assert_eq!(original[..36], got[..36]);
    }

    #[test]
    fn inbound_tcp_corrupt_without_checksum_is_followed_by_retransmission() {
        let cfg = Config { tamper_chance: 100.0, tamper_checksum: false, ..Config::default() }.on(Func::Tamper);
        let original = tcp(1, 40);
        let out = run(Direction::Inbound, &cfg, vec![(0, original.clone())]);
        assert_eq!(out.len(), 2);
        assert!(!checksum_valid(&out[0].1));
        assert_eq!(out[1].1, original);
        assert_eq!(out[1].0 - out[0].0, 200);
    }

    #[test]
    fn reset_sets_rst_flag() {
        let cfg = Config { reset_chance: 100.0, ..Config::default() }.on(Func::Reset);
        let out = run(Direction::Inbound, &cfg, vec![(0, tcp(1, 8))]);
        assert_ne!(out[0].1[33] & 0x04, 0);
        assert!(checksum_valid(&out[0].1));
    }

    #[test]
    fn bandwidth_paces_packets() {
        // 1 KB/s, 256-byte packets: 250 ms apart
        let cfg = Config { bandwidth_kbps: 1, ..Config::default() }.on(Func::Bandwidth);
        let out = run(Direction::Inbound, &cfg, (1..=4).map(|i| (0, tcp(i, 216))).collect());
        assert_eq!(ids(&out), [1, 2, 3, 4]);
        assert_eq!(out.iter().map(|o| o.0).collect::<Vec<_>>(), [0, 250, 500, 750]);
    }

    #[test]
    fn bandwidth_has_separate_upload_limit() {
        let cfg = Config { bandwidth_kbps: 1000, bandwidth_up_kbps: 1, ..Config::default() }.on(Func::Bandwidth);
        let out = run(Direction::Outbound, &cfg, (1..=4).map(|i| (0, tcp(i, 216))).collect());
        assert_eq!(out[3].0 - out[0].0, 750);
    }

    #[test]
    fn jitter_varies_delay_but_keeps_order() {
        let cfg = Config { lag_ms: 200, lag_jitter_ms: 150, ..Config::default() }.on(Func::Lag);
        let out = run(Direction::Inbound, &cfg, (1..=40).map(|i| (i as u64 * 3, tcp(i, 8))).collect());
        assert_eq!(ids(&out), (1..=40).collect::<Vec<_>>());
        assert!(out[0].0 >= 50 && out[39].0 < 1000);
        assert!(out.windows(2).any(|w| w[1].0 - w[0].0 >= 20));
    }

    #[test]
    fn same_seed_same_run() {
        let cfg = Config { drop_chance: 30.0, lag_ms: 100, lag_jitter_ms: 80, ood_chance: 20.0, ..Config::default() }
            .on(Func::Drop)
            .on(Func::Lag)
            .on(Func::Ood);
        let pkts: Vec<_> = (1..=200).map(|i| (i as u64, udp(i as u8))).collect();
        let a = run(Direction::Outbound, &cfg, pkts.clone());
        let b = run(Direction::Outbound, &cfg, pkts);
        assert_eq!(a, b);
        assert!(a.len() < 200 && a.len() > 100);
    }
}
