//! Per-packet cost of the pure parts, same workload as BenchTest.kt.
//!   cargo run --release --example bench
//! Host numbers (x86-64), not a phone: they compare the code, not ART against native on ARM.

use clumsy_core::filter::{remote_of, Filter};
use clumsy_core::hosts::Hosts;
use clumsy_core::packet::{fix_transport_checksum, PacketInfo};
use clumsy_core::Direction;
use std::hint::black_box;
use std::time::Instant;

fn packet(i: usize, len: usize) -> Vec<u8> {
    let mut b = vec![0u8; len];
    b[0] = 0x45;
    b[2..4].copy_from_slice(&(len as u16).to_be_bytes());
    b[9] = if i.is_multiple_of(3) { 17 } else { 6 };
    b[12..16].copy_from_slice(&[10, 0, 0, 1]);
    b[16..20].copy_from_slice(&[93, 184, (i % 7) as u8, 34]);
    b[22..24].copy_from_slice(&[443u16, 53, 80, 7777][i % 4].to_be_bytes());
    b[32] = 0x50;
    for (k, v) in b.iter_mut().enumerate().skip(40) {
        *v = (k * 7 + i) as u8;
    }
    b
}

fn main() {
    let filter = Filter::parse("tcp 443 and not host cdn.example.com or udp and not port 53").unwrap();
    let mut hosts = Hosts::default();
    hosts.learn(&[93, 184, 3, 34], &["cdn.example.com"]);
    let small: Vec<Vec<u8>> = (0..64).map(|i| packet(i, 80)).collect();
    let mut big: Vec<Vec<u8>> = (0..64).map(|i| packet(i, 1400)).collect();
    let n = 5_000_000;

    for round in 0..3 {
        let t = Instant::now();
        let mut hits = 0u32;
        for i in 0..n {
            let b = &small[i & 63];
            if let Some(r) = remote_of(b, Direction::Outbound) {
                hits += filter.matches(&r, &hosts) as u32;
            }
        }
        black_box(hits);
        let match_ns = t.elapsed().as_nanos() as f64 / n as f64;

        let m = n / 10;
        let t = Instant::now();
        for i in 0..m {
            let b = &mut big[i & 63];
            let info = PacketInfo::parse(b).unwrap();
            fix_transport_checksum(b, &info);
        }
        black_box(&big);
        let csum_ns = t.elapsed().as_nanos() as f64 / m as f64;
        println!("round {round}: filter {match_ns:.1} ns/packet, checksum 1400 B {csum_ns:.0} ns/packet");
    }
}
