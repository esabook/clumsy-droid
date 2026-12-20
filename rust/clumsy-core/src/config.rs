//! The settings the pipelines read. Mirrors `ClumsyConfig.kt`; crosses JNI as a UniFFI record
//! (typed, no JSON parser in the binary).

use crate::Direction;

/// The functions of clumsy, in the order clumsy applies them. Same order as Kotlin's `Fn`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum Func {
    Lag,
    Drop,
    Throttle,
    Duplicate,
    Ood,
    Tamper,
    Reset,
    Bandwidth,
}

pub const FUNC_COUNT: usize = 8;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FnSwitch {
    pub enabled: bool,
    pub inbound: bool,
    pub outbound: bool,
}

impl Default for FnSwitch {
    fn default() -> Self {
        FnSwitch { enabled: false, inbound: true, outbound: true }
    }
}

impl FnSwitch {
    pub fn applies_to(&self, dir: Direction) -> bool {
        self.enabled && if dir == Direction::Inbound { self.inbound } else { self.outbound }
    }
}

/// Defaults and ranges follow clumsy 0.3 and ClumsyConfig.kt. Chances are percentages, 0..100.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Config {
    /// One per [`Func`], in its order; missing ones are off.
    pub switches: Vec<FnSwitch>,
    pub lag_ms: i32,
    pub lag_jitter_ms: i32,
    pub drop_chance: f64,
    pub throttle_frame_ms: i32,
    pub throttle_chance: f64,
    pub throttle_drop: bool,
    pub dup_count: i32,
    pub dup_chance: f64,
    pub ood_chance: f64,
    pub tamper_chance: f64,
    pub tamper_checksum: bool,
    pub reset_chance: f64,
    pub bandwidth_kbps: i32,
    pub bandwidth_up_kbps: i32,
    pub filter: String,
    /// IPv6 is dropped (and DNS AAAA answered empty) even when the network has it.
    pub ipv4_only: bool,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            switches: vec![FnSwitch::default(); FUNC_COUNT],
            lag_ms: 50,
            lag_jitter_ms: 0,
            drop_chance: 10.0,
            throttle_frame_ms: 30,
            throttle_chance: 10.0,
            throttle_drop: false,
            dup_count: 2,
            dup_chance: 10.0,
            ood_chance: 10.0,
            tamper_chance: 10.0,
            tamper_checksum: true,
            reset_chance: 0.0,
            bandwidth_kbps: 10,
            bandwidth_up_kbps: 10,
            filter: String::new(),
            ipv4_only: false,
        }
    }
}

fn pct(v: f64) -> f64 {
    if v.is_nan() { 0.0 } else { v.clamp(0.0, 100.0) }
}

impl Config {
    pub fn sw(&self, f: Func) -> FnSwitch {
        self.switches.get(f as usize).copied().unwrap_or_default()
    }

    pub fn with(mut self, f: Func, s: FnSwitch) -> Self {
        self.switches.resize(FUNC_COUNT, FnSwitch::default());
        self.switches[f as usize] = s;
        self
    }

    /// Turns `f` on in both directions.
    pub fn on(self, f: Func) -> Self {
        self.with(f, FnSwitch { enabled: true, ..FnSwitch::default() })
    }

    pub fn any_enabled(&self) -> bool {
        self.switches.iter().any(|s| s.enabled)
    }

    pub fn all_off(&self) -> Self {
        let mut c = self.clone();
        c.switches.iter_mut().for_each(|s| s.enabled = false);
        c
    }

    /// Ranges of ClumsyConfig.fromJson: the engine never trusts what crosses JNI.
    pub fn sanitized(mut self) -> Self {
        self.switches.resize(FUNC_COUNT, FnSwitch::default());
        self.lag_ms = self.lag_ms.clamp(0, 15000);
        self.lag_jitter_ms = self.lag_jitter_ms.clamp(0, 15000);
        self.drop_chance = pct(self.drop_chance);
        self.throttle_frame_ms = self.throttle_frame_ms.clamp(0, 1000);
        self.throttle_chance = pct(self.throttle_chance);
        self.dup_count = self.dup_count.clamp(2, 50);
        self.dup_chance = pct(self.dup_chance);
        self.ood_chance = pct(self.ood_chance);
        self.tamper_chance = pct(self.tamper_chance);
        self.reset_chance = pct(self.reset_chance);
        self.bandwidth_kbps = self.bandwidth_kbps.clamp(0, 99999);
        self.bandwidth_up_kbps = self.bandwidth_up_kbps.clamp(0, 99999);
        self
    }
}
