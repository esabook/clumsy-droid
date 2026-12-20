//! Which packets the functions apply to. Port of `impair/Filter.kt` (the grammar is documented
//! there). Always about the *remote* end: the destination of outbound packets, the source of
//! inbound ones.
//!
//! Kotlin: `sealed interface Filter` with one class per node, `matches` as a virtual call,
//! errors as exceptions. Rust: one `enum`, `match` over it, errors as `Result`.

use crate::hosts::Hosts;
use crate::packet::{u16_at, PacketInfo, PROTO_ICMP, PROTO_ICMPV6, PROTO_TCP, PROTO_UDP};
use crate::Direction;
use std::fmt;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Filter {
    Proto(u8),
    Port(u16, u16),
    /// `net` is 4 or 16 bytes; only addresses of the same family match.
    Cidr { net: Vec<u8>, bits: u32 },
    Host(String),
    Not(Box<Filter>),
    And(Box<Filter>, Box<Filter>),
    Or(Box<Filter>, Box<Filter>),
}

/// The remote end of one packet. `port` is `None` for protocols without ports
/// (Kotlin uses -1).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Remote<'a> {
    pub protocol: u8,
    pub ip: &'a [u8],
    pub port: Option<u16>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FilterError(pub String);

impl fmt::Display for FilterError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for FilterError {}

impl Filter {
    pub fn matches(&self, p: &Remote, hosts: &Hosts) -> bool {
        match self {
            Filter::Proto(proto) => {
                p.protocol == *proto || (*proto == PROTO_ICMP && p.protocol == PROTO_ICMPV6)
            }
            Filter::Port(from, to) => p.port.is_some_and(|port| (*from..=*to).contains(&port)),
            Filter::Cidr { net, bits } => {
                if p.ip.len() != net.len() {
                    return false;
                }
                let mut left = *bits;
                for (a, n) in p.ip.iter().zip(net) {
                    if left == 0 {
                        break;
                    }
                    let mask = if left >= 8 { 0xFF } else { 0xFFu8 << (8 - left) };
                    if (a ^ n) & mask != 0 {
                        return false;
                    }
                    left = left.saturating_sub(8);
                }
                true
            }
            // that host or a subdomain: a suffix only on a label boundary
            Filter::Host(name) => hosts.any_name(p.ip, |it| {
                it == name || it.strip_suffix(name.as_str()).is_some_and(|rest| rest.ends_with('.'))
            }),
            Filter::Not(f) => !f.matches(p, hosts),
            Filter::And(a, b) => a.matches(p, hosts) && b.matches(p, hosts),
            Filter::Or(a, b) => a.matches(p, hosts) || b.matches(p, hosts),
        }
    }

    /// Parses `text`; blank text is not a filter.
    pub fn parse(text: &str) -> Result<Filter, FilterError> {
        let t = tokens(text);
        Parser { t: &t, i: 0 }.run()
    }
}

/// `None` when `text` is blank or valid, else why it is not.
pub fn check(text: &str) -> Option<String> {
    if text.chars().all(kt_is_whitespace) {
        return None;
    }
    Filter::parse(text).err().map(|e| e.0)
}

/// One space between tokens, lower case: the form stored and shown.
pub fn normalize(text: &str) -> String {
    tokens(text).join(" ").replace("( ", "(").replace(" )", ")")
}

/// The remote end of an IP packet in `dir`, or `None` if it is not one.
pub fn remote_of(b: &[u8], dir: Direction) -> Option<Remote<'_>> {
    let info = PacketInfo::parse(b)?;
    let ip_at = if dir == Direction::Outbound { info.dst_at() } else { info.src_at() };
    let ip = &b[ip_at..ip_at + info.addr_len()];
    let has_ports = (info.is_tcp() || info.is_udp()) && b.len() >= info.ip_header_len + 4;
    let port = has_ports
        .then(|| u16_at(b, info.ip_header_len + if dir == Direction::Outbound { 2 } else { 0 }));
    Some(Remote { protocol: info.protocol, ip, port })
}

// ---- Kotlin/JVM-compatible string helpers -------------------------------------------------
// The filter text is user input; to give the same verdict as the Kotlin version on every input,
// these copy the JVM's definitions rather than Rust's (which differ at the edges).

/// Kotlin's `Char.isWhitespace()` on the JVM: `Character.isWhitespace || Character.isSpaceChar`.
/// Rust's `char::is_whitespace` differs on U+0085 (Rust yes) and U+001C..U+001F (Rust no).
fn kt_is_whitespace(c: char) -> bool {
    (c.is_whitespace() && c != '\u{85}') || ('\u{1C}'..='\u{1F}').contains(&c)
}

/// Java regex `\s` (without UNICODE_CHARACTER_CLASS): ASCII only. So U+00A0 is *not* a separator.
fn java_regex_space(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\u{0B}' | '\u{0C}' | '\r')
}

/// Kotlin's `asciiInt` (Filter.kt): `toIntOrNull(radix)` with an optional sign, no overflow,
/// ASCII digits only.
fn kt_int(s: &str, radix: u32) -> Option<i32> {
    let (neg, digits) = match s.as_bytes().first()? {
        b'-' => (true, &s[1..]),
        b'+' => (false, &s[1..]),
        _ => (false, s),
    };
    if digits.is_empty() {
        return None;
    }
    let mut v: i64 = 0;
    for c in digits.chars() {
        v = v * radix as i64 + c.to_digit(radix)? as i64;
        if v > i32::MAX as i64 + 1 {
            return None;
        }
    }
    let v = if neg { -v } else { v };
    i32::try_from(v).ok()
}

fn tokens(text: &str) -> Vec<String> {
    text.to_lowercase()
        .replace('(', " ( ")
        .replace(')', " ) ")
        .replace("&&", " and ")
        .replace("||", " or ")
        .replace('!', " not ")
        .split(java_regex_space)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .collect()
}

pub fn ipv4(s: &str) -> Option<[u8; 4]> {
    let mut v = [0u8; 4];
    let mut parts = s.split('.');
    for slot in &mut v {
        let p = parts.next()?;
        let n = kt_int(p, 10).filter(|n| (0..=255).contains(n) && p.chars().count() <= 3)?;
        *slot = n as u8;
    }
    parts.next().is_none().then_some(v)
}

/// An IPv6 literal (`::` shorthand and a trailing dotted IPv4 allowed), without DNS.
pub fn ipv6(s: &str) -> Option<[u8; 16]> {
    if !s.contains(':') || s.matches(':').count() > 7 || s.find("::") != s.rfind("::") {
        return None;
    }
    fn words(part: &str) -> Option<Vec<i32>> {
        let mut out = Vec::new();
        if part.is_empty() {
            return Some(out);
        }
        let groups: Vec<&str> = part.split(':').collect();
        for (i, g) in groups.iter().enumerate() {
            if i == groups.len() - 1 && g.contains('.') {
                let v4 = ipv4(g)?;
                out.push(((v4[0] as i32) << 8) | v4[1] as i32);
                out.push(((v4[2] as i32) << 8) | v4[3] as i32);
            } else {
                if g.is_empty() || g.chars().count() > 4 {
                    return None;
                }
                out.push(kt_int(g, 16)?);
            }
        }
        Some(out)
    }
    let halves: Vec<&str> = s.split("::").collect();
    let head = words(halves[0])?;
    let tail = if halves.len() == 2 { words(halves[1])? } else { Vec::new() };
    let gap = 8 - head.len() as i64 - tail.len() as i64;
    if (halves.len() == 1 && gap != 0) || (halves.len() == 2 && gap < 1) {
        return None;
    }
    let all: Vec<i32> = head
        .into_iter()
        .chain(std::iter::repeat_n(0, gap as usize))
        .chain(tail)
        .collect();
    let mut v = [0u8; 16];
    for (i, b) in v.iter_mut().enumerate() {
        // `as u8` truncates like Kotlin's Int.toByte(); `>>` is arithmetic like `shr`.
        *b = (all[i / 2] >> if i % 2 == 0 { 8 } else { 0 }) as u8;
    }
    Some(v)
}

fn cidr(s: &str) -> Option<Filter> {
    if s.matches('/').count() > 1 {
        return None;
    }
    let (addr, bits) = match s.split_once('/') {
        Some((a, b)) => (a, Some(b)),
        None => (s, None),
    };
    let net: Vec<u8> = match ipv4(addr) {
        Some(v) => v.to_vec(),
        None => ipv6(addr)?.to_vec(),
    };
    let max = net.len() as i32 * 8;
    let bits = match bits {
        None => max,
        Some(b) => kt_int(b, 10).filter(|n| (0..=max).contains(n))?,
    };
    Some(Filter::Cidr { net, bits: bits as u32 })
}

fn port_range(s: &str) -> Option<Filter> {
    let parts: Vec<&str> = s.split('-').collect();
    let from = kt_int(parts[0], 10)?;
    let to = if parts.len() == 1 { from } else { kt_int(parts[1], 10)? };
    if parts.len() > 2 || !(0..=65535).contains(&from) || !(from..=65535).contains(&to) {
        return None;
    }
    Some(Filter::Port(from as u16, to as u16))
}

/// The Kotlin regex
/// `^(\*\.)?[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?(\.[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?)*\.?$`,
/// written out by hand: the `regex` crate would cost more binary than this whole module.
fn is_host(v: &str) -> bool {
    let v = v.strip_prefix("*.").unwrap_or(v);
    let v = v.strip_suffix('.').unwrap_or(v);
    let edge = |c: u8| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'_';
    !v.is_empty()
        && v.split('.').all(|label| {
            let b = label.as_bytes();
            !b.is_empty()
                && edge(b[0])
                && edge(b[b.len() - 1])
                && b.iter().all(|&c| edge(c) || c == b'-')
        })
}

const KEYWORDS: [&str; 5] = ["and", "or", "not", "(", ")"];

/// Recursive descent: or < and < not < term.
struct Parser<'a> {
    t: &'a [String],
    i: usize,
}

fn err<T>(msg: impl Into<String>) -> Result<T, FilterError> {
    Err(FilterError(msg.into()))
}

impl<'a> Parser<'a> {
    fn run(mut self) -> Result<Filter, FilterError> {
        if self.t.is_empty() {
            return err("empty filter");
        }
        let f = self.or()?;
        if let Some(extra) = self.peek() {
            return err(format!("unexpected '{extra}'"));
        }
        Ok(f)
    }

    fn peek(&self) -> Option<&'a str> {
        self.t.get(self.i).map(String::as_str)
    }

    /// Like Kotlin's `t.getOrNull(i++)`: advances even past the end.
    fn next(&mut self) -> Option<&'a str> {
        self.i += 1;
        self.t.get(self.i - 1).map(String::as_str)
    }

    fn or(&mut self) -> Result<Filter, FilterError> {
        let mut f = self.and()?;
        while self.peek() == Some("or") {
            self.i += 1;
            f = Filter::Or(Box::new(f), Box::new(self.and()?));
        }
        Ok(f)
    }

    fn and(&mut self) -> Result<Filter, FilterError> {
        let mut f = self.unary()?;
        while let Some(p) = self.peek() {
            if p == "and" {
                self.i += 1;
            } else if p == "or" || p == ")" {
                break;
            } // else side by side: and
            f = Filter::And(Box::new(f), Box::new(self.unary()?));
        }
        Ok(f)
    }

    fn unary(&mut self) -> Result<Filter, FilterError> {
        match self.peek() {
            Some("not") => {
                self.i += 1;
                Ok(Filter::Not(Box::new(self.unary()?)))
            }
            Some("(") => {
                self.i += 1;
                let f = self.or()?;
                if self.next() != Some(")") {
                    return err("missing ')'");
                }
                Ok(f)
            }
            _ => self.term(),
        }
    }

    fn term(&mut self) -> Result<Filter, FilterError> {
        let Some(w) = self.next() else { return err("filter ends too early") };
        match w {
            "tcp" | "udp" | "icmp" => {
                let proto = Filter::Proto(match w {
                    "tcp" => PROTO_TCP,
                    "udp" => PROTO_UDP,
                    _ => PROTO_ICMP,
                });
                // `tcp 443`: a port right after the protocol
                match self.peek().and_then(port_range) {
                    Some(port) if w != "icmp" => {
                        self.i += 1;
                        Ok(Filter::And(Box::new(proto), Box::new(port)))
                    }
                    _ => Ok(proto),
                }
            }
            "port" => {
                let Some(v) = self.next() else { return err("port needs a number") };
                port_range(v).ok_or_else(|| FilterError(format!("bad port '{v}'")))
            }
            "ip" => {
                let Some(v) = self.next() else { return err("ip needs an address") };
                cidr(v).ok_or_else(|| FilterError(format!("bad IP address '{v}'")))
            }
            "host" => {
                let Some(v) = self.next() else { return err("host needs a name") };
                if KEYWORDS.contains(&v) || !is_host(v) {
                    return err(format!("bad host '{v}'"));
                }
                let v = v.strip_prefix("*.").unwrap_or(v);
                Ok(Filter::Host(v.strip_suffix('.').unwrap_or(v).to_owned()))
            }
            ")" => err("unexpected ')'"),
            "and" | "or" => err(format!("'{w}' needs something before it")),
            _ => port_range(w)
                .or_else(|| cidr(w))
                .ok_or_else(|| FilterError(format!("unknown word '{w}'"))),
        }
    }
}

#[cfg(test)]
mod tests {
    //! The cases of FilterTest.kt, one for one.
    use super::*;
    use crate::hosts::testing::dns_response;

    fn ip(s: &str) -> Vec<u8> {
        ipv4(s).map(|v| v.to_vec()).or_else(|| ipv6(s).map(|v| v.to_vec())).unwrap()
    }

    fn m(expr: &str, proto: u8, addr: &str, port: Option<u16>, hosts: &Hosts) -> bool {
        let ip = ip(addr);
        Filter::parse(expr).unwrap().matches(&Remote { protocol: proto, ip: &ip, port }, hosts)
    }

    #[test]
    fn protocol_and_port() {
        let h = Hosts::default();
        let udp7777 = |e| m(e, 17, "203.0.113.7", Some(7777), &h);
        let tcp443 = |e| m(e, 6, "93.184.216.34", Some(443), &h);
        let icmp = |e| m(e, 1, "8.8.8.8", None, &h);
        assert!(udp7777("udp port 7777"));
        assert!(!tcp443("udp port 7777"));
        assert!(tcp443("tcp 443"));
        assert!(!m("tcp 443", 6, "1.1.1.1", Some(80), &h));
        assert!(udp7777("udp 7000-8000"));
        assert!(udp7777("7777"));
        assert!(icmp("icmp"));
        assert!(!icmp("port 443"));
    }

    #[test]
    fn addresses_and_cidr() {
        let h = Hosts::default();
        assert!(m("ip 203.0.113.7", 17, "203.0.113.7", Some(7777), &h));
        assert!(m("203.0.113.0/24", 17, "203.0.113.7", Some(7777), &h));
        assert!(!m("ip 203.0.114.0/24", 17, "203.0.113.7", Some(7777), &h));
        assert!(m("ip 0.0.0.0/0", 6, "93.184.216.34", Some(443), &h));
        assert!(m("ip 2001:db8::/32", 6, "2001:db8::5", Some(443), &h));
        assert!(!m("ip 2001:db8::/32", 6, "10.0.0.1", Some(443), &h));
    }

    #[test]
    fn boolean_logic_and_precedence() {
        let h = Hosts::default();
        assert!(m("tcp or udp", 17, "203.0.113.7", Some(7777), &h));
        assert!(!m("not udp", 17, "203.0.113.7", Some(7777), &h));
        assert!(m("!udp", 6, "93.184.216.34", Some(443), &h));
        assert!(m("udp && port 7777 || tcp", 6, "93.184.216.34", Some(443), &h));
        assert!(m("icmp or udp and port 1", 1, "8.8.8.8", None, &h));
        assert!(!m("(icmp or udp) and port 1", 1, "8.8.8.8", None, &h));
        assert!(m("not (tcp 443)", 17, "203.0.113.7", Some(7777), &h));
    }

    #[test]
    fn bad_expressions_explain_why() {
        for bad in ["udp port", "port 70000", "ip 300.1.1.1", "(tcp", "tcp)", "and udp", "banana"] {
            assert!(check(bad).is_some(), "{bad}");
        }
        assert_eq!(check(""), None);
        assert_eq!(check("host *.example.com"), None);
        assert_eq!(normalize("  UDP  port 7777 and ( tcp or icmp ) "), "udp port 7777 and (tcp or icmp)");
    }

    #[test]
    fn host_from_dns_answer_including_cname() {
        let mut h = Hosts::default();
        let dns = dns_response("api.example.com", "edge.cdn.net", [198, 51, 100, 9]);
        h.dns_answers(&dns, 0, dns.len());
        let hm = |e| m(e, 6, "198.51.100.9", Some(443), &h);
        assert!(hm("host api.example.com"));
        assert!(hm("host example.com"));
        assert!(hm("host cdn.net"));
        assert!(!hm("host other.com"));
        assert!(!hm("host ample.com"));
    }

    #[test]
    fn every_preset_is_valid_and_normalized() {
        let private = "ip 10.0.0.0/8 or ip 172.16.0.0/12 or ip 192.168.0.0/16";
        let internet = format!("not ({private})");
        let presets = [
            "", "tcp", "udp", "tcp 80 or tcp 443", "port 443",
            "udp and not port 53 and not port 443", "port 53", "not port 53", "icmp",
            private, &internet,
        ];
        for p in presets {
            assert_eq!(check(p), None, "{p}");
            assert_eq!(normalize(p), p);
        }
        let h = Hosts::default();
        assert!(m(private, 6, "192.168.1.5", Some(80), &h));
        assert!(!m(&internet, 6, "192.168.1.5", Some(80), &h));
        assert!(m("udp and not port 53 and not port 443", 17, "203.0.113.7", Some(7777), &h));
    }
}
