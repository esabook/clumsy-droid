//! A user-space tunnel for Android VPN apps, without any idea of what the app does with the
//! packets. clumsy-droid builds its impairments on it; other apps can build other things.
//!
//! - [`tunnel`]: the loop. One thread owns the TUN fd, the network side and the app's
//!   [`tunnel::Stage`], and sleeps in one `poll(2)`. Nothing on the packet path is locked.
//! - [`net`]: the network side. Ends the apps' TCP, UDP and ping traffic and carries it over
//!   real sockets, with [`net::FlowHooks`] for an app that wants a say per connection.
//! - [`packet`]: offsets into a raw IPv4/IPv6 packet. [`hosts`]: remote address → host names,
//!   learned from DNS answers and TLS SNI.

pub mod hosts;
pub mod net;
pub mod packet;
pub mod tunnel;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum Direction {
    /// From the network to the app (written to the TUN).
    Inbound = 0,
    /// From the app to the network (read from the TUN).
    Outbound = 1,
}
