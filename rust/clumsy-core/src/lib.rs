//! Clumsy's packet path in Rust, on [`tunnel_core`]: what clumsy does to the packets, and the
//! interface Kotlin talks to.
//!
//! - [`filter`]: port of Filter.kt; [`pipeline`]: Pipeline.kt as a clock-driven state machine
//!   (no threads, no locks); [`config`], [`random`]: the settings and Java's RNG
//! - [`engine`]: the [`engine::Engine`] Kotlin drives, and the stage it runs in tunnel-core's
//!   loop. Kotlin only hands over the fd and then talks to it a few times a second
//! - [`hosts`], [`net`], [`packet`]: tunnel-core's, re-exported under their old paths
//!
//! What crosses JNI is in this file and [`engine::Engine`]; nothing per packet does.

pub mod config;
pub mod engine;
pub mod filter;
pub mod pipeline;
pub mod random;

pub use tunnel_core::{hosts, net, packet, Direction};

uniffi::setup_scaffolding!();

/// `None` when `text` is blank or a valid filter, else why it is not.
#[uniffi::export]
pub fn filter_check(text: String) -> Option<String> {
    filter::check(&text)
}

/// The form a filter is stored and shown in: lower case, one space between tokens.
#[uniffi::export]
pub fn filter_normalize(text: String) -> String {
    filter::normalize(&text)
}
