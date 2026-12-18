# FAQ

**English** · [Bahasa Indonesia](faq.id.md)

**Lag is much higher than the value I set.**
Lag applies per packet, per direction. With 300 ms on both IN and OUT, one ping (there and back)
gains 600 ms; on an emulator, a 13 ms ping became about 630 ms. A new HTTPS connection needs
several round trips (TCP handshake, TLS handshake, then the request), so the lag adds up. A page
that makes several requests in sequence adds up even more. The parameters control behaviour; they
are not a precise total.

**Does Clumsy add overhead?**
Yes. All of the target app's traffic goes through a userspace TCP/UDP stack, even when no function
is on or packets do not match the filter. It is rarely noticeable, but for clean results target one
app rather than *All apps*.

**A `host ...` filter does not match.**
Host names are learned from DNS answers and HTTPS SNI seen after the VPN starts. Connections opened
before Start have no name, so close and reopen the app after Start. Servers contacted by IP without
TLS have no name either; use `ip` for those. With *Private DNS* on, names come from SNI only.
Details in [docs/filter.md](filter.md). The easiest way: use the app for a moment, then pick
the host from the *Seen hosts* list.

**Traffic suddenly went back to normal.**
Android allows only one active VPN. If another VPN app is turned on, the system revokes Clumsy and
it stops (the notification disappears). The same happens if an aggressive battery saver kills the
process; see [Notification & floating panel](manual.md#notification--floating-panel). When Clumsy stops,
traffic returns to normal; it is not blocked.

**The app under test cannot connect at all.**
First check for a function with 100% Chance, a very small Bandwidth, or a high Set TCP RST. Press
Pause in the notification or panel: if the app recovers at once, the impairment settings are the
cause. If not, the app probably uses something not yet supported (see [Limitations](how-it-works.md#limitations)),
such as UDP P2P.

**Does it need root, or changes to the app under test?**
No. Clumsy only uses the regular VPN permission, and the app under test needs no changes.
