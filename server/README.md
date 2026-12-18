# Clumsy usage server

Receives the opt-in crash reports and session summaries of Clumsy (see
[../docs/privacy.md](../docs/privacy.md)) and shows what people test with it. One Python file,
standard library only.

## Run

```sh
openssl rand -hex 24   # once for USAGE_TOKEN, once more for ADMIN_TOKEN
docker build -t clumsy-usage server
docker run -d --name clumsy-usage --restart unless-stopped -p 127.0.0.1:8080:8080 \
  -e USAGE_TOKEN=... -e ADMIN_TOKEN=... -v clumsy-usage:/data clumsy-usage
```

Without Docker: `USAGE_TOKEN=... ADMIN_TOKEN=... DATA_DIR=/var/lib/clumsy python3 server/usage_server.py`.

Or as a systemd service, no Docker (how the project's server runs):

```ini
# /etc/systemd/system/clumsy-usage.service
[Service]
User=clumsy-usage
EnvironmentFile=/etc/clumsy-usage.env      # USAGE_TOKEN, ADMIN_TOKEN, DATA_DIR, HOST=127.0.0.1, PORT=8099
ExecStart=/usr/bin/python3 /opt/clumsy-usage/usage_server.py
Restart=on-failure
ProtectSystem=strict
ReadWritePaths=/var/lib/clumsy-usage
```

With a Cloudflare Tunnel, add a hostname above the final `http_status:404` rule of the tunnel's
`config.yml` (keep its `credentials-file` line), run
`cloudflared tunnel route dns <tunnel> <hostname>` and restart cloudflared. Cloudflare's free
certificate covers one subdomain level (`usage.example.com`, not `a.b.example.com`).

Or put HTTPS in front of it with Caddy:

```
usage.example.com {
    reverse_proxy 127.0.0.1:8080
}
```

## Build the app against it

In `local.properties` (not committed), or as environment variables in CI:

```properties
usage.url=https://usage.example.com      # CLUMSY_USAGE_URL
usage.token=<USAGE_TOKEN>                # CLUMSY_USAGE_TOKEN
```

For the release workflow, add the repository secrets `CLUMSY_USAGE_URL` and `CLUMSY_USAGE_TOKEN`.
A build without a URL has no usage data at all: no question, no network calls. F-Droid style
builds from source stay that way.

The app token is inside every APK, so it only keeps random traffic out; posts are size and rate
limited. Reading needs `ADMIN_TOKEN`, which stays on the server.

## Read

- `https://usage.example.com/?token=<ADMIN_TOKEN>&days=30`: a page with the totals
- `curl -H "Authorization: Bearer <ADMIN_TOKEN>" https://usage.example.com/stats?days=30`: the same as JSON

What it answers: which apps are tested most (sessions and installs), how much of the traffic is
web, QUIC, DNS, email or other UDP/TCP, which functions and presets are used, how often scenarios
loop, use custom values or are run again (a hint for repeat or macro features), how much is
driven over adb, and the most frequent crashes.

Raw data is in `DATA_DIR/session-YYYY-MM.jsonl` and `crash-YYYY-MM.jsonl`. Delete old months to
keep what the privacy page promises (12 months).

## Test

```sh
cd server && python3 -m unittest -v test_usage_server
```
