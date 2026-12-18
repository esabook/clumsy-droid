# Filter traffic

**English** · [Bahasa Indonesia](filter.id.md)

A filter limits Clumsy's disturbance to certain servers, ports or protocols of the target app.
Packets that do not match pass untouched. An empty field means all of the target app's traffic is hit.

Target picks the *app*; Filter picks *traffic inside that app*. Together they replace the WinDivert
filter of clumsy for Windows.

A filter is always matched against the **remote** end (the server): the destination of outgoing
packets, or the source of incoming ones. So one filter applies the same way to IN and OUT.

## When to use it

- **Game UDP**: only the connection to the game server is disturbed. Login, chat and asset
  downloads over HTTPS stay normal.
- **One backend**: only `api.example.com` gets lag or drops. CDN, analytics and crash reporting
  are left alone.
- **Failover testing**: drop one host 100% while its backup stays normal.
- **Per protocol**: for example, slow down only DNS (port 53).

## Syntax

Case-insensitive. Two terms side by side mean `and`. Precedence is `not`, then `and`, then `or`.
Use parentheses for anything else.

| Syntax | Meaning |
|---|---|
| `tcp`, `udp`, `icmp` | Protocol (`icmp` includes ICMPv6). `tcp 443` and `udp 7000-7100` add a port as well |
| `port 443`, `port 7000-7100`, or just a number | Remote port, single or range |
| `ip 203.0.113.7`, `ip 10.0.0.0/8`, `ip 2001:db8::/32`, or just an address | Remote IPv4 or IPv6 address or CIDR (an IPv4 range never matches IPv6, and the reverse) |
| `host example.com` | That host and all its subdomains. `*.example.com` also works |
| `not`, `and`, `or`, `( )` | Logic. Also written `!`, `&&`, `\|\|` |

| Example | What is disturbed |
|---|---|
| `udp port 7777` | UDP traffic to port 7777 |
| `host api.example.com` | Connections to api.example.com and its subdomains |
| `tcp 443 and not host cdn.example.com` | HTTPS, except to the CDN |
| `ip 1.1.1.0/24 or ip 8.8.8.8` | Two address blocks at once |
| `not icmp` | Everything except ping |

An invalid filter is not applied. The reason is shown (for example `port needs a number`) and the
previous filter stays in effect. Filters are stored normalized: lower case, one space between words.

## Presets

The key to the right of the Filter field opens a list of presets below the field. Tap a row to
apply it at once; the active preset is marked with an LED. The list follows clumsy's presets,
adapted to a single app on Android.

| Preset | Filter |
|---|---|
| All traffic | (empty) |
| TCP only | `tcp` |
| UDP only | `udp` |
| Web (HTTP, HTTPS) | `tcp 80 or tcp 443` |
| HTTPS and QUIC | `port 443` |
| Game UDP (not DNS, not QUIC) | `udp and not port 53 and not port 443` |
| DNS lookups | `port 53` |
| All but DNS | `not port 53` |
| Ping (ICMP) | `icmp` |
| Local network | `ip 10.0.0.0/8 or ip 172.16.0.0/12 or ip 192.168.0.0/16` |
| Internet only | `not (ip 10.0.0.0/8 or ip 172.16.0.0/12 or ip 192.168.0.0/16)` |

Below them is **Seen hosts**: up to 12 host names the target app has just contacted (names asked of
DNS, and HTTPS SNI), most recent first. Picking one sets `host <name>`. The list stays empty until
the target app is used while the VPN is on, and is cleared every time the VPN starts.

## How host names are recognised

Host names are learned from the traffic going through the tunnel, so `host` keeps working even when
a server's IP behind a CDN keeps changing.

- **DNS answers**: the name asked for, every CNAME in the chain, and the addresses in the A records
  are recorded together.
- **SNI in the TLS ClientHello**: the server name in the first packet of an HTTPS connection. This
  also works for apps that do their own DNS-over-HTTPS.

Limitations:

- Connections opened before the VPN started have no host name. Neither do hard-coded IPs without
  TLS. Use `ip` for those.
- With Android's *Private DNS* (DNS-over-TLS) on, names can only be learned from SNI.
- When a host name is known only from SNI, the TCP packets before the ClientHello (SYN and
  handshake) are not yet filtered.
- The host name table is cleared every time the VPN starts. It holds up to 4096 addresses.

## Usage

**Main screen**: the **FILTER** field sits below Target. Tap to type, then press Done to apply.
Clear the field to go back to all traffic. **CHANGE** at the right of the field opens the ready-made
filters and the hosts the target app just contacted.

**Floating panel**: the same field is below the panel header, so the filter can be changed without
leaving the app under test.

**Notification**: when a filter is set, it is shown in the expanded notification.

**adb**:

```sh
# set
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es filter "'udp port 7777'"
# clear
adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es filter all
```

Values containing spaces need two layers of quotes, because `adb shell` splits them again on the
device. Without the inner quotes, `am` receives only the first word. An invalid filter is answered
with `"ok":false` and `"error":"filter: ..."`. The active filter is shown in `config.filter` in the
`status` reply.

## Test results

Tested on an Android 11 (API 30) emulator, targeting all apps, with 300 ms lag and `ping` from
`adb shell`. Matching packets took about 610–630 ms round trip; non-matching ones stayed normal.

| Filter | Match (RTT) | No match (RTT) |
|---|---|---|
| `ip 8.8.8.8` | 8.8.8.8: 628 ms | 1.1.1.1: 13 ms |
| `host dns.google` | dns.google: 629 ms | 1.1.1.1: 13 ms, one.one.one.one: 17 ms |
| `ip 1.1.1.0/24 or ip 8.8.8.8` | 1.1.1.1: 613 ms | 8.8.4.4: 31 ms |
| `not icmp` | — | 8.8.8.8: 29 ms |

DNS and SNI parsing, the parser and the pipeline are also covered by unit tests (`FilterTest`). SNI
parsing on a real HTTPS connection has not been tested end-to-end.

## Code

- `app/src/main/java/dev/clumsydroid/impair/Filter.kt`: parser, matcher and the host name table
  (`Hosts`).
- `Pipeline.submit`: records host names from every packet, then passes non-matching packets straight
  to the sink, still through the same worker so their order is kept.
