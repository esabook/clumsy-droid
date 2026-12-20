//! Remote address → host names, learned from DNS answers and TLS SNI. Port of `object Hosts`
//! in `impair/Filter.kt`.
//!
//! Kotlin: a global `object` with a ConcurrentHashMap and `synchronized`, read by two pipeline
//! threads; truncated packets are caught as IndexOutOfBoundsException.
//! Rust: a plain struct owned by the single packet loop (no locks needed: the compiler knows
//! only one thread has it); every read is checked and a short packet is `None`.

use crate::packet::PacketInfo;
use crate::Direction;
use std::collections::{HashMap, HashSet};

const MAX: usize = 4096;
const RECENT_MAX: usize = 40;

#[derive(Default, Debug)]
pub struct Hosts {
    names: HashMap<Vec<u8>, HashSet<String>>,
    /// Oldest first, unique.
    recent: Vec<String>,
}

fn byte(b: &[u8], i: usize) -> Option<usize> {
    b.get(i).map(|&v| v as usize)
}

fn u16_(b: &[u8], i: usize) -> Option<usize> {
    Some(byte(b, i)? << 8 | byte(b, i + 1)?)
}

fn clean(name: &str) -> String {
    let n = name.to_lowercase();
    n.strip_suffix('.').map(str::to_owned).unwrap_or(n)
}

impl Hosts {
    pub fn any_name(&self, ip: &[u8], mut pred: impl FnMut(&str) -> bool) -> bool {
        self.names.get(ip).is_some_and(|set| set.iter().any(|n| pred(n)))
    }

    pub fn names_of(&self, ip: &[u8]) -> Vec<String> {
        let mut v: Vec<String> = self.names.get(ip).into_iter().flatten().cloned().collect();
        v.sort();
        v
    }

    /// Host names the target asked for (DNS questions, SNI), most recent first.
    pub fn recent(&self, limit: usize) -> Vec<String> {
        self.recent.iter().rev().take(limit).cloned().collect()
    }

    pub fn clear(&mut self) {
        self.names.clear();
        self.recent.clear();
    }

    fn seen(&mut self, name: &str) {
        let n = clean(name);
        if n.is_empty() || !n.contains('.') {
            return;
        }
        self.recent.retain(|r| *r != n);
        self.recent.push(n);
        if self.recent.len() > RECENT_MAX {
            self.recent.remove(0);
        }
    }

    pub fn learn<S: AsRef<str>>(&mut self, ip: &[u8], hosts: &[S]) {
        if hosts.is_empty() {
            return;
        }
        if self.names.len() > MAX {
            self.names.clear();
        }
        self.names
            .entry(ip.to_vec())
            .or_default()
            .extend(hosts.iter().map(|h| clean(h.as_ref())));
    }

    /// Looks at one packet before it is filtered. Cheap for everything but DNS answers and
    /// ClientHellos.
    pub fn observe(&mut self, b: &[u8], dir: Direction) {
        let Some(info) = PacketInfo::parse(b) else { return };
        let l4 = info.ip_header_len;
        if info.payload_len() == 0 || b.len() < l4 + 4 {
            return;
        }
        if dir == Direction::Inbound && info.is_udp() && u16_(b, l4) == Some(53) {
            let _ = self.dns_answers(b, info.payload_offset, info.total_len);
        } else if dir == Direction::Outbound
            && info.is_tcp()
            && b[info.payload_offset] == 0x16
            && let Some(name) = sni(b, info.payload_offset, info.total_len)
        {
            let dst = &b[info.dst_at()..info.dst_at() + info.addr_len()];
            self.learn(dst, &[&name]);
            self.seen(&name);
        }
    }

    /// Parses a DNS response and learns every A and AAAA record under the question and CNAME
    /// names. `None` when the message is cut short (nothing is learned then, as in Kotlin).
    pub fn dns_answers(&mut self, b: &[u8], start: usize, end: usize) -> Option<()> {
        if end.saturating_sub(start) < 12 {
            return Some(());
        }
        let flags = u16_(b, start + 2)?;
        if flags & 0x8000 == 0 {
            return Some(()); // a query, not a response
        }
        let qd = u16_(b, start + 4)?;
        let an = u16_(b, start + 6)?;
        let mut p = start + 12;
        // insertion-ordered set, like Kotlin's mutableSetOf()
        let mut related: Vec<String> = Vec::new();
        let add = |set: &mut Vec<String>, n: String| {
            if !set.contains(&n) {
                set.push(n)
            }
        };
        for _ in 0..qd {
            let (name, after) = read_name(b, start, p, end)?;
            add(&mut related, name);
            p = after + 4;
        }
        let asked = related.clone();
        let mut ips: Vec<&[u8]> = Vec::new();
        for _ in 0..an {
            let (name, after) = read_name(b, start, p, end)?;
            let ty = u16_(b, after)?;
            let len = u16_(b, after + 8)?;
            let rdata = after + 10;
            if rdata + len > end {
                continue; // Kotlin: return@repeat, p unchanged
            }
            add(&mut related, name);
            if (ty == 1 && len == 4) || (ty == 28 && len == 16) {
                ips.push(b.get(rdata..rdata + len)?);
            } else if ty == 5 {
                add(&mut related, read_name(b, start, rdata, end)?.0);
            }
            p = rdata + len;
        }
        related.retain(|n| !n.is_empty());
        for ip in &ips {
            self.learn(ip, &related);
        }
        if !ips.is_empty() {
            for n in &asked {
                self.seen(n);
            }
        }
        Some(())
    }
}

/// A DNS name at `at` (following compression pointers) and the offset just after it.
fn read_name(b: &[u8], msg: usize, at: usize, end: usize) -> Option<(String, usize)> {
    let mut sb = String::new();
    let mut p = at;
    let mut after: Option<usize> = None;
    let mut jumps = 0;
    while p < end {
        let len = byte(b, p)?;
        if len == 0 {
            after.get_or_insert(p + 1);
            break;
        } else if len & 0xC0 == 0xC0 {
            after.get_or_insert(p + 2);
            jumps += 1;
            if jumps > 16 {
                break;
            }
            p = msg + ((len & 0x3F) << 8 | byte(b, p + 1)?);
        } else {
            if !sb.is_empty() {
                sb.push('.');
            }
            // Latin-1, like Kotlin's `Int.toChar()` on a byte
            sb.extend(b.get(p + 1..p + 1 + len)?.iter().map(|&c| c as char));
            p += len + 1;
        }
    }
    Some((sb.to_lowercase(), after.unwrap_or(end)))
}

/// server_name of a TLS ClientHello starting at `start`, if it is one and fits in this packet.
pub fn sni(b: &[u8], start: usize, end: usize) -> Option<String> {
    if end.saturating_sub(start) < 43 || byte(b, start)? != 0x16 || byte(b, start + 5)? != 0x01 {
        return None;
    }
    let mut p = start + 5 + 4 + 2 + 32; // record header, handshake header, version, random
    p += 1 + byte(b, p)?; // session id
    p += 2 + u16_(b, p)?; // cipher suites
    p += 1 + byte(b, p)?; // compression methods
    let ext_end = end.min(p + 2 + u16_(b, p)?);
    p += 2;
    while p + 4 <= ext_end {
        let ty = u16_(b, p)?;
        let len = u16_(b, p + 2)?;
        if ty == 0 {
            let mut q = p + 4 + 2; // server name list length
            if q + 3 > ext_end || byte(b, q)? != 0 {
                return None;
            }
            let name_len = u16_(b, q + 1)?;
            q += 3;
            if q + name_len > end {
                return None;
            }
            // US-ASCII decoding: bytes above 0x7F become U+FFFD, as on the JVM
            let name = b.get(q..q + name_len)?.iter()
                .map(|&c| if c < 0x80 { c as char } else { '\u{FFFD}' })
                .collect::<String>();
            return Some(name.to_lowercase());
        }
        p += 4 + len;
    }
    None
}

/// Made-up messages for tests, here and in crates built on this one (feature `test-util`).
#[cfg(any(test, feature = "test-util"))]
pub mod testing {
    fn name(out: &mut Vec<u8>, n: &str) {
        for label in n.split('.') {
            out.push(label.len() as u8);
            out.extend_from_slice(label.as_bytes());
        }
        out.push(0);
    }

    /// Same bytes as FilterTest.dnsResponse: q CNAME cname, cname A a.
    pub fn dns_response(q: &str, cname: &str, a: [u8; 4]) -> Vec<u8> {
        let mut b = Vec::new();
        for v in [0x1234u16, 0x8180, 1, 2, 0, 0] {
            b.extend_from_slice(&v.to_be_bytes());
        }
        name(&mut b, q);
        b.extend_from_slice(&[0, 1, 0, 1]);
        for v in [0xC00Cu16, 5, 1, 0, 60] {
            b.extend_from_slice(&v.to_be_bytes());
        }
        let mut c = Vec::new();
        name(&mut c, cname);
        b.extend_from_slice(&(c.len() as u16).to_be_bytes());
        b.extend_from_slice(&c);
        name(&mut b, cname);
        for v in [1u16, 1, 0, 60, 4] {
            b.extend_from_slice(&v.to_be_bytes());
        }
        b.extend_from_slice(&a);
        b
    }

    /// Same bytes as FilterTest.clientHello.
    pub fn client_hello(host: &str) -> Vec<u8> {
        let h = host.as_bytes();
        let list_len = 3 + h.len();
        let mut ext = vec![0, 0];
        ext.extend_from_slice(&((list_len + 2) as u16).to_be_bytes());
        ext.extend_from_slice(&(list_len as u16).to_be_bytes());
        ext.push(0);
        ext.extend_from_slice(&(h.len() as u16).to_be_bytes());
        ext.extend_from_slice(h);
        let mut body = vec![3, 3];
        body.extend_from_slice(&[0; 32]);
        body.extend_from_slice(&[0, 0, 2, 0x13, 0x01, 1, 0]);
        body.extend_from_slice(&(ext.len() as u16).to_be_bytes());
        body.extend_from_slice(&ext);
        let mut hs = vec![1, 0];
        hs.extend_from_slice(&(body.len() as u16).to_be_bytes());
        hs.extend_from_slice(&body);
        let mut rec = vec![0x16, 3, 1];
        rec.extend_from_slice(&(hs.len() as u16).to_be_bytes());
        rec.extend_from_slice(&hs);
        rec
    }
}

#[cfg(test)]
mod tests {
    use super::testing::{client_hello, dns_response};
    use super::*;

    #[test]
    fn seen_hosts_lists_asked_names_most_recent_first() {
        let mut h = Hosts::default();
        let a = dns_response("a.example.com", "edge.cdn.net", [1, 2, 3, 4]);
        let b = dns_response("b.example.com", "edge2.cdn.net", [1, 2, 3, 5]);
        h.dns_answers(&a, 0, a.len());
        h.dns_answers(&b, 0, b.len());
        assert_eq!(h.recent(12), ["b.example.com", "a.example.com"]);
    }

    #[test]
    fn host_from_tls_sni() {
        let hello = client_hello("game.example.org");
        assert_eq!(sni(&hello, 0, hello.len()).as_deref(), Some("game.example.org"));
    }

    #[test]
    fn truncated_messages_never_panic() {
        let dns = dns_response("api.example.com", "edge.cdn.net", [198, 51, 100, 9]);
        let hello = client_hello("game.example.org");
        let mut h = Hosts::default();
        for n in 0..dns.len() {
            h.dns_answers(&dns[..n], 0, dns.len()); // `end` past the slice on purpose
        }
        for n in 0..hello.len() {
            let _ = sni(&hello[..n], 0, hello.len());
        }
    }
}
