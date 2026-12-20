//! Clumsy's packet path in Rust: a spike next to the Kotlin app, not wired into it yet.
//!
//! - [`filter`], [`hosts`], [`packet`]: ports of Filter.kt and Packets.kt
//! - [`pipeline`]: Pipeline.kt as a clock-driven state machine (no threads, no locks)
//! - [`net`]: the TCP/UDP/ping termination (ConnectionHandler.kt and the NIO service)
//! - [`engine`]: one thread that owns the TUN fd, both pipelines and the sockets; Kotlin only
//!   hands over the fd and then talks to it a few times a second (config, pause, stats)
//!
//! What crosses JNI is in this file and [`engine::Engine`]; nothing per packet does.

pub mod config;
pub mod engine;
pub mod filter;
pub mod hosts;
pub mod net;
pub mod packet;
pub mod pipeline;
pub mod random;

uniffi::setup_scaffolding!();

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum Direction {
    /// From the network to the app (written to the TUN).
    Inbound = 0,
    /// From the app to the network (read from the TUN).
    Outbound = 1,
}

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
