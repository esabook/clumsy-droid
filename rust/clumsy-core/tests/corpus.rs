//! Differential test: the Rust port must answer exactly what the Kotlin code answered.
//! The corpus is written by app/src/test/.../RustCorpusTest.kt; see its doc to regenerate.

use clumsy_core::filter::{self, Filter, Remote};
use clumsy_core::hosts::{self, Hosts};
use clumsy_core::packet::{fix_transport_checksum, PacketInfo};
use clumsy_core::random::JavaRandom;
use clumsy_core::Direction;
use serde_json::Value;

fn load(name: &str) -> Value {
    let path = format!("{}/tests/corpus/{name}", env!("CARGO_MANIFEST_DIR"));
    serde_json::from_str(&std::fs::read_to_string(&path).expect(&path)).unwrap()
}

fn hex(v: &Value) -> Vec<u8> {
    let s = v.as_str().unwrap();
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect()
}

fn port(v: &Value) -> Option<u16> {
    let p = v.as_i64().unwrap();
    (p >= 0).then_some(p as u16)
}

/// Collects mismatches and fails once with the first few, so one run shows the pattern.
struct Diffs(Vec<String>, usize);

impl Diffs {
    fn new() -> Self {
        Diffs(Vec::new(), 0)
    }
    fn check<T: PartialEq + std::fmt::Debug>(&mut self, what: impl FnOnce() -> String, kotlin: T, rust: T) {
        self.1 += 1;
        if kotlin != rust {
            self.0.push(format!("{}\n    kotlin: {kotlin:?}\n    rust:   {rust:?}", what()));
        }
    }
    fn assert(self, name: &str) {
        assert!(
            self.0.is_empty(),
            "{name}: {} of {} differ:\n{}",
            self.0.len(),
            self.1,
            self.0.iter().take(15).cloned().collect::<Vec<_>>().join("\n")
        );
        eprintln!("{name}: {} checks agree", self.1);
    }
}

#[test]
fn filter_matches_kotlin() {
    let c = load("filter.json");
    let mut hosts = Hosts::default();
    let dns = hex(&c["hosts"]["dns"]);
    hosts.dns_answers(&dns, 0, dns.len());
    for l in c["hosts"]["learn"].as_array().unwrap() {
        hosts.learn(&hex(&l[0]), &[l[1].as_str().unwrap()]);
    }
    let remotes: Vec<(u8, Vec<u8>, Option<u16>)> = c["remotes"]
        .as_array()
        .unwrap()
        .iter()
        .map(|r| (r[0].as_u64().unwrap() as u8, hex(&r[1]), port(&r[2])))
        .collect();

    let mut d = Diffs::new();
    for case in c["cases"].as_array().unwrap() {
        let text = case["text"].as_str().unwrap();
        d.check(|| format!("check({text:?})"), case["check"].as_str().map(str::to_owned), filter::check(text));
        d.check(|| format!("normalize({text:?})"), case["normalize"].as_str().unwrap().to_owned(), filter::normalize(text));
        let rust = Filter::parse(text).ok().map(|f| {
            remotes
                .iter()
                .map(|(p, ip, port)| if f.matches(&Remote { protocol: *p, ip, port: *port }, &hosts) { '1' } else { '0' })
                .collect::<String>()
        });
        d.check(|| format!("matches({text:?})"), case["matches"].as_str().map(str::to_owned), rust);
    }
    d.assert("filter");
}

#[test]
fn packets_match_kotlin() {
    let mut d = Diffs::new();
    for case in load("packets.json").as_array().unwrap() {
        let b = hex(&case["b"]);
        let info = PacketInfo::parse(&b);
        let kotlin = case.get("info").map(|i| {
            let n = |k: usize| i[k].as_u64().unwrap() as usize;
            (n(0), n(1), n(2) as u8, n(3), i[4].as_bool().unwrap())
        });
        let rust = info.map(|i| (i.ip_header_len, i.total_len, i.protocol, i.payload_offset, i.is_v6));
        d.check(|| format!("parse({})", case["b"]), kotlin, rust);
        let Some(info) = info else { continue };
        for (key, dir) in [("out", Direction::Outbound), ("in", Direction::Inbound)] {
            let k = &case[key];
            let kotlin = Some((k[0].as_u64().unwrap() as u8, hex(&k[1]), port(&k[2])));
            let rust = filter::remote_of(&b, dir).map(|r| (r.protocol, r.ip.to_vec(), r.port));
            d.check(|| format!("remote_of({}, {key})", case["b"]), kotlin, rust);
        }
        if let Some(csum) = case.get("csum") {
            let mut c = b.clone();
            fix_transport_checksum(&mut c, &info);
            d.check(|| format!("checksum({})", case["b"]), hex(csum), c);
        }
    }
    d.assert("packets");
}

#[test]
fn java_random_matches_jvm() {
    let mut d = Diffs::new();
    for case in load("random.json").as_array().unwrap() {
        let seed: i64 = case["seed"].as_str().unwrap().parse().unwrap();
        let mut r = JavaRandom::new(seed);
        for (k, op) in case["ops"].as_array().unwrap().iter().enumerate() {
            let bound = op[0].as_i64().unwrap() as i32;
            if bound == 0 {
                let bits: i64 = op[1].as_str().unwrap().parse().unwrap();
                d.check(|| format!("seed {seed} op {k} nextDouble"), f64::from_bits(bits as u64), r.next_double());
            } else {
                d.check(|| format!("seed {seed} op {k} nextInt({bound})"), op[1].as_i64().unwrap() as i32, r.next_int(bound));
            }
        }
    }
    d.assert("random");
}

#[test]
fn sni_matches_kotlin() {
    let mut d = Diffs::new();
    for case in load("sni.json").as_array().unwrap() {
        let b = hex(&case[0]);
        // Kotlin threw IndexOutOfBounds ("!oob"), which Hosts.observe treats as no name.
        let kotlin = case[1].as_str().filter(|s| *s != "!oob").map(str::to_owned);
        d.check(|| format!("sni({})", case[0]), kotlin, hosts::sni(&b, 0, b.len()));
    }
    d.assert("sni");
}
