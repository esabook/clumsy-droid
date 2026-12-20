# Privacy

[Bahasa Indonesia](privacy.id.md)

Clumsy works on your phone. The traffic it impairs is never sent anywhere else.

## Improvement program (opt-in)

On first start Clumsy asks whether to join the improvement program: it shares crash reports and
session summaries with the developer to help make Clumsy better. It is off unless you tap SHARE,
and you can change it any time under **Profiles → Improvement program** or in **About & help**. Turning it
off also deletes what was not sent yet. Builds without a usage server (for example builds from
source) do not ask and send nothing.

**Session summary**, sent when you stop the VPN:
- the package names of the target apps (or "all apps")
- per kind of traffic, packets and bytes: web (TCP 80/443/8080/8443), QUIC (UDP 443), DNS,
  email (SMTP, POP3, IMAP ports), other UDP, other TCP, ICMP
- which functions were on, which built-in presets were used, whether a filter or IPv4-only was on
- per scenario run: the built-in scenario key (your own scenarios are just "saved" or "steps"),
  the number of steps and loops, whether it had custom values or cuts, used a fixed seed or was
  a RUN AGAIN
- counts of pause, cut, next, cancel, capture, floating panel, opening a report, and adb actions
- session length, Clumsy version, Android version, phone maker and model
- a random install id made when you agree, dropped when you say no

**Crash report**, sent after Clumsy crashes: the error and its stack trace, Clumsy and Android
version, phone maker and model, when the app started and crashed, and the install id.

**Never sent:** packet contents, IP addresses or host names of the traffic, filters, names of
your saved profiles or scenarios, captures, reports, the list of installed apps, or any account
or device identifier.

Data goes only to Clumsy's own server over HTTPS. It is used to decide what to improve, kept
for at most 12 months, and not shared or sold. Questions or deletion requests:
https://github.com/esabook/clumsy-droid/issues

## Permissions

See the [manual](manual.md) and the store description: VPN (only for the target apps, on the
device), query all packages (for the app picker), display over other apps (optional floating
panel), notifications.
