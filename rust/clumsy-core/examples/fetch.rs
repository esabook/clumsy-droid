//! Traffic for measuring the tunnel: downloads over plain HTTP and reports the rate.
//!   fetch <host:port> <path> [times] [half]
//! `half`: close the sending side after the request (as `nc` does), and print the exact byte
//! count and an FNV-1a hash of the body, to check a stream arrives whole.
//! Run as `adb shell` with Clumsy targeting com.android.shell, so it goes through the VPN.

use std::io::{Read, Write};
use std::net::TcpStream;
use std::time::Instant;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let (addr, path) = (&args[1], &args[2]);
    let times: usize = args.get(3).map_or(1, |t| t.parse().unwrap());
    let half = args.get(4).is_some_and(|a| a == "half");
    let mut buf = vec![0u8; 256 * 1024];
    for _ in 0..times {
        let t = Instant::now();
        let mut s = TcpStream::connect(addr).expect("connect");
        write!(s, "GET {path} HTTP/1.0\r\nHost: {addr}\r\n\r\n").unwrap();
        if half {
            s.shutdown(std::net::Shutdown::Write).unwrap();
        }
        let mut total = 0usize;
        let mut first = None;
        let mut body: Vec<u8> = Vec::new();
        loop {
            let n = s.read(&mut buf).expect("read");
            if n == 0 {
                break;
            }
            first.get_or_insert_with(|| t.elapsed());
            total += n;
            if half {
                body.extend_from_slice(&buf[..n]);
            }
        }
        if half {
            let at = body.windows(4).position(|w| w == b"\r\n\r\n").map_or(0, |i| i + 4);
            let h = body[at..].iter().fold(0xcbf29ce484222325u64, |h, &b| (h ^ b as u64).wrapping_mul(0x100000001b3));
            println!("body {} bytes, fnv1a {h:016x}", body.len() - at);
        }
        let secs = t.elapsed().as_secs_f64();
        println!(
            "{:.1} MB in {secs:.2} s = {:.1} MB/s (first byte {} ms)",
            total as f64 / 1e6,
            total as f64 / 1e6 / secs,
            first.map_or(0, |f| f.as_millis())
        );
    }
}
