//! Minimal read/write view over a raw IPv4 or IPv6 packet. Port of `impair/Packets.kt`.
//!
//! Kotlin: a class with a nullable factory over a `ByteArray`.
//! Rust: a `Copy` struct of offsets over a `&[u8]`; `parse` returns `Option`, so an
//! out-of-range read is impossible without the compiler noticing.

pub const PROTO_ICMP: u8 = 1;
pub const PROTO_TCP: u8 = 6;
pub const PROTO_UDP: u8 = 17;
pub const PROTO_ICMPV6: u8 = 58;
const TCP_FLAG_RST: u8 = 0x04;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PacketInfo {
    pub ip_header_len: usize,
    pub total_len: usize,
    pub protocol: u8,
    pub payload_offset: usize,
    pub is_v6: bool,
}

#[inline]
pub fn u16_at(b: &[u8], i: usize) -> u16 {
    u16::from_be_bytes([b[i], b[i + 1]])
}

impl PacketInfo {
    pub fn is_tcp(&self) -> bool {
        self.protocol == PROTO_TCP
    }
    pub fn is_udp(&self) -> bool {
        self.protocol == PROTO_UDP
    }
    pub fn payload_len(&self) -> usize {
        self.total_len - self.payload_offset
    }
    /// Where the source address starts; the destination follows it.
    pub fn src_at(&self) -> usize {
        if self.is_v6 { 8 } else { 12 }
    }
    pub fn dst_at(&self) -> usize {
        if self.is_v6 { 24 } else { 16 }
    }
    pub fn addr_len(&self) -> usize {
        if self.is_v6 { 16 } else { 4 }
    }

    pub fn parse(b: &[u8]) -> Option<Self> {
        let first = *b.first()?;
        let v6 = match first >> 4 {
            4 => false,
            6 => true,
            _ => return None,
        };
        let (mut ihl, total, mut proto);
        if v6 {
            if b.len() < 40 {
                return None;
            }
            total = (40 + u16_at(b, 4) as usize).min(b.len());
            proto = b[6];
            ihl = 40;
            // hop-by-hop, routing, destination options
            while matches!(proto, 0 | 43 | 60) {
                if ihl + 8 > total {
                    return None;
                }
                proto = b[ihl];
                ihl += (b[ihl + 1] as usize + 1) * 8;
            }
            if ihl > total {
                return None;
            }
        } else {
            if b.len() < 20 {
                return None;
            }
            ihl = (first & 0xF) as usize * 4;
            total = (u16_at(b, 2) as usize).min(b.len());
            if ihl < 20 || total < ihl {
                return None;
            }
            proto = b[9];
        }
        let payload = match proto {
            PROTO_TCP if total < ihl + 20 => return None,
            PROTO_TCP => ihl + (b[ihl + 12] >> 4) as usize * 4,
            PROTO_UDP if total < ihl + 8 => return None,
            PROTO_UDP => ihl + 8,
            _ => total,
        };
        Some(PacketInfo {
            ip_header_len: ihl,
            total_len: total,
            protocol: proto,
            payload_offset: payload.min(total),
            is_v6: v6,
        })
    }
}

const TAMPER_PATTERNS: [u8; 8] = [0x64, 0x13, 0x88, 0x40, 0x1F, 0xA0, 0xAA, 0x55];

/// Same bytes and pattern as clumsy's tamper.c: all of a short payload, else the middle quarter.
///
/// The caller owns the pattern index, so a seeded run tampers the same way every time.
pub fn tamper(b: &mut [u8], info: &PacketInfo, pattern_ix: &mut usize) {
    let off = info.payload_offset;
    let len = info.payload_len();
    if len == 0 {
        return;
    }
    let (start, count) = if len <= 4 {
        (off, len)
    } else {
        let q = len / 4;
        (off + len / 2 - q / 2 + 1, q)
    };
    for byte in &mut b[start..start + count] {
        *byte ^= TAMPER_PATTERNS[*pattern_ix & 7];
        *pattern_ix = pattern_ix.wrapping_add(1);
    }
}

pub fn set_rst(b: &mut [u8], info: &PacketInfo) {
    b[info.ip_header_len + 13] |= TCP_FLAG_RST;
}

/// Recomputes the TCP or UDP checksum (an IPv4 header checksum is unaffected).
pub fn fix_transport_checksum(b: &mut [u8], info: &PacketInfo) {
    let csum_at = if info.is_tcp() {
        info.ip_header_len + 16
    } else if info.is_udp() {
        info.ip_header_len + 6
    } else {
        return;
    };
    b[csum_at] = 0;
    b[csum_at + 1] = 0;
    let seg_len = (info.total_len - info.ip_header_len) as u64;
    let mut sum: u64 = 0;
    // `as_chunks::<2>` gives `[u8; 2]` words: no index, so no bounds check per word.
    let (addrs, _) = b[info.src_at()..info.dst_at() + info.addr_len()].as_chunks::<2>();
    sum += addrs.iter().map(|w| u16::from_be_bytes(*w) as u64).sum::<u64>();
    sum += info.protocol as u64 + seg_len;
    let (words, rest) = b[info.ip_header_len..info.total_len].as_chunks::<2>();
    sum += words.iter().map(|w| u16::from_be_bytes(*w) as u64).sum::<u64>();
    if let [last] = rest {
        sum += (*last as u64) << 8;
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    let mut c = !(sum as u16);
    if c == 0 && info.is_udp() {
        c = 0xFFFF;
    }
    b[csum_at..csum_at + 2].copy_from_slice(&c.to_be_bytes());
}
