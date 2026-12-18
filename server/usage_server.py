#!/usr/bin/env python3
"""Clumsy usage server: receives opt-in crash reports and session summaries, and sums them up.

Python 3.9+ standard library only. Put it behind an HTTPS reverse proxy (see README.md).

  POST /crash     ACRA JSON report          Basic auth, password = USAGE_TOKEN (built into the app)
  POST /session   session summary JSON      Basic auth, password = USAGE_TOKEN
  GET  /stats     totals as JSON            Bearer ADMIN_TOKEN   (?days=30)
  GET  /          totals as an HTML page    Bearer ADMIN_TOKEN, or ?token=ADMIN_TOKEN

The app token ships inside every APK, so anyone can post with it: it only keeps out random
traffic. Reading needs ADMIN_TOKEN, which never leaves the server.

Environment: USAGE_TOKEN, ADMIN_TOKEN (both required), DATA_DIR (default ./data), PORT (8080),
HOST (127.0.0.1). Data is appended to DATA_DIR/<kind>-YYYY-MM.jsonl, one JSON object per line.
"""
import base64
import collections
import datetime as dt
import hmac
import html
import json
import os
import pathlib
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

MAX_BODY = 256 * 1024
RATE_PER_HOUR = 120  # posts per client address

_lock = threading.Lock()
_posts = collections.defaultdict(collections.deque)


def data_dir():
    return pathlib.Path(os.environ.get("DATA_DIR", "data"))


def _same(a, b):
    return bool(a) and bool(b) and hmac.compare_digest(a.encode(), b.encode())


def app_authorized(header):
    if not header or not header.startswith("Basic "):
        return False
    try:
        _, _, password = base64.b64decode(header[6:]).decode().partition(":")
    except Exception:
        return False
    return _same(password, os.environ.get("USAGE_TOKEN", ""))


def admin_authorized(header, query):
    token = header[7:] if header and header.startswith("Bearer ") else (query.get("token") or [""])[0]
    return _same(token, os.environ.get("ADMIN_TOKEN", ""))


def rate_ok(addr, now=None):
    now = now or time.time()
    with _lock:
        q = _posts[addr]
        while q and q[0] < now - 3600:
            q.popleft()
        if len(q) >= RATE_PER_HOUR:
            return False
        q.append(now)
        return True


def store(kind, obj, now=None):
    now = now or dt.datetime.now(dt.timezone.utc)
    obj = dict(obj)
    obj["received"] = now.strftime("%Y-%m-%dT%H:%M:%SZ")
    d = data_dir()
    d.mkdir(parents=True, exist_ok=True)
    line = json.dumps(obj, separators=(",", ":"), ensure_ascii=False) + "\n"
    with _lock, open(d / f"{kind}-{now:%Y-%m}.jsonl", "a", encoding="utf-8") as f:
        f.write(line)


def load(kind, days, now=None):
    now = now or dt.datetime.now(dt.timezone.utc)
    since = (now - dt.timedelta(days=days)).strftime("%Y-%m-%dT%H:%M:%SZ")
    out = []
    for p in sorted(data_dir().glob(f"{kind}-*.jsonl")):
        with open(p, encoding="utf-8") as f:
            for line in f:
                try:
                    o = json.loads(line)
                except ValueError:
                    continue
                if o.get("received", "") >= since:
                    out.append(o)
    return out


def _top(counter, n=20):
    return [[k, v] for k, v in counter.most_common(n)]


def stats(days=30, now=None):
    """Totals over the last [days]: what was tested, with which traffic and features."""
    sessions = load("session", days, now)
    crashes = load("crash", days, now)
    n = len(sessions)
    installs = {s.get("install") for s in sessions if s.get("install")}
    targets, target_installs = collections.Counter(), collections.defaultdict(set)
    kinds_sessions, kinds_bytes = collections.Counter(), collections.Counter()
    functions, presets, scen, events, adb = (collections.Counter() for _ in range(5))
    versions, androids = collections.Counter(), collections.Counter()
    loops_runs = custom_runs = again_runs = fixed_seed_runs = runs = 0
    all_apps = filters = adb_sessions = 0
    duration = 0
    for s in sessions:
        duration += int(s.get("duration_s") or 0)
        versions[str(s.get("app"))] += 1
        androids[str(s.get("android"))] += 1
        all_apps += bool(s.get("all_apps"))
        filters += bool(s.get("filter"))
        for t in s.get("targets") or []:
            targets[t] += 1
            target_installs[t].add(s.get("install"))
        for k, v in (s.get("traffic") or {}).items():
            kinds_sessions[k] += 1
            kinds_bytes[k] += int((v or {}).get("bytes") or 0)
        functions.update(set(s.get("functions") or []))
        presets.update(set(s.get("presets") or []))
        for r in s.get("scenarios") or []:
            runs += 1
            scen[str(r.get("name"))] += 1
            loops_runs += int(r.get("loops") or 1) > 1
            custom_runs += bool(r.get("custom_values"))
            again_runs += bool(r.get("again"))
            fixed_seed_runs += bool(r.get("fixed_seed"))
        for k, v in (s.get("events") or {}).items():
            events[k] += int(v or 0)
        if s.get("adb"):
            adb_sessions += 1
            for k, v in s["adb"].items():
                adb[k] += int(v or 0)
    total_bytes = sum(kinds_bytes.values()) or 1
    crash_tops = collections.Counter()
    for c in crashes:
        lines = (c.get("STACK_TRACE") or "").strip().splitlines()
        crash_tops[f"{c.get('APP_VERSION_NAME', '?')}: {lines[0] if lines else '?'}"] += 1

    def share(x):
        return round(100.0 * x / n, 1) if n else 0.0

    return {
        "days": days,
        "sessions": n,
        "installs": len(installs),
        "hours_tested": round(duration / 3600, 1),
        "all_apps_pct": share(all_apps),
        "filter_pct": share(filters),
        "adb_pct": share(adb_sessions),
        "top_targets": [[t, c, len(target_installs[t])] for t, c in targets.most_common(30)],
        "traffic_sessions_pct": {k: share(v) for k, v in kinds_sessions.most_common()},
        "traffic_bytes_pct": {k: round(100.0 * v / total_bytes, 1) for k, v in kinds_bytes.most_common()},
        "functions_pct": {k: share(v) for k, v in functions.most_common()},
        "presets": _top(presets),
        "scenario_runs": runs,
        "scenarios": _top(scen),
        "scenario_loops_pct": round(100.0 * loops_runs / runs, 1) if runs else 0.0,
        "scenario_custom_values_pct": round(100.0 * custom_runs / runs, 1) if runs else 0.0,
        "scenario_again": again_runs,
        "scenario_fixed_seed": fixed_seed_runs,
        "events": dict(events.most_common()),
        "adb_actions": dict(adb.most_common()),
        "app_versions": _top(versions),
        "android": _top(androids),
        "crashes": len(crashes),
        "top_crashes": _top(crash_tops, 15),
    }


def stats_html(s):
    def table(title, rows):
        body = "".join("<tr>" + "".join(f"<td>{html.escape(str(c))}</td>" for c in r) + "</tr>" for r in rows)
        return f"<h2>{html.escape(title)}</h2><table>{body or '<tr><td>none</td></tr>'}</table>"
    head = (f"<p>{s['sessions']} sessions · {s['installs']} installs · {s['hours_tested']} h tested · "
            f"last {s['days']} days · {s['crashes']} crashes</p>")
    parts = [
        table("Apps tested (sessions, installs)", s["top_targets"]),
        table("Traffic: % of sessions", s["traffic_sessions_pct"].items()),
        table("Traffic: % of bytes", s["traffic_bytes_pct"].items()),
        table("Functions: % of sessions", s["functions_pct"].items()),
        table("Presets (sessions)", s["presets"]),
        table(f"Scenarios ({s['scenario_runs']} runs; {s['scenario_loops_pct']}% looped, "
              f"{s['scenario_custom_values_pct']}% custom values, {s['scenario_again']} run again)", s["scenarios"]),
        table("Events", s["events"].items()),
        table(f"adb ({s['adb_pct']}% of sessions)", s["adb_actions"].items()),
        table("App versions", s["app_versions"]),
        table("Android SDK", s["android"]),
        table("Top crashes", s["top_crashes"]),
    ]
    return ("<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'>"
            "<title>Clumsy usage</title><style>body{font:14px system-ui;margin:24px;max-width:900px}"
            "table{border-collapse:collapse}td{border-bottom:1px solid #ddd;padding:4px 12px 4px 0}"
            "h2{font-size:15px;margin-top:24px}</style><h1>Clumsy usage</h1>" + head + "".join(parts))


class Handler(BaseHTTPRequestHandler):
    server_version = "clumsy-usage/1"

    def _reply(self, code, body=b"", ctype="application/json"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _client(self):
        # Behind Cloudflare (Tunnel) or another reverse proxy; only used for rate limiting.
        cf = self.headers.get("CF-Connecting-IP", "").strip()
        fwd = self.headers.get("X-Forwarded-For", "")
        return cf or fwd.split(",")[0].strip() or self.client_address[0]

    def do_POST(self):
        kind = {"/crash": "crash", "/session": "session"}.get(urlparse(self.path).path)
        if not kind:
            return self._reply(404)
        if not app_authorized(self.headers.get("Authorization")):
            return self._reply(401)
        if not rate_ok(self._client()):
            return self._reply(429)
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0 or length > MAX_BODY:
            return self._reply(413)
        try:
            obj = json.loads(self.rfile.read(length))
        except ValueError:
            return self._reply(400)
        if not isinstance(obj, dict):
            return self._reply(400)
        store(kind, obj)
        self._reply(204)

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if u.path == "/health":
            return self._reply(200, b'{"ok":true}')
        if u.path not in ("/", "/stats"):
            return self._reply(404)
        if not admin_authorized(self.headers.get("Authorization"), q):
            return self._reply(401)
        try:
            days = max(1, min(366, int((q.get("days") or ["30"])[0])))
        except ValueError:
            days = 30
        s = stats(days)
        if u.path == "/stats":
            return self._reply(200, json.dumps(s, ensure_ascii=False).encode())
        self._reply(200, stats_html(s).encode(), "text/html; charset=utf-8")

    def log_message(self, fmt, *args):  # no client addresses in the log
        pass


def main():
    for key in ("USAGE_TOKEN", "ADMIN_TOKEN"):
        if len(os.environ.get(key, "")) < 16:
            raise SystemExit(f"{key} must be set (16+ characters)")
    host, port = os.environ.get("HOST", "127.0.0.1"), int(os.environ.get("PORT", "8080"))
    print(f"clumsy usage server on {host}:{port}, data in {data_dir().resolve()}", flush=True)
    ThreadingHTTPServer((host, port), Handler).serve_forever()


if __name__ == "__main__":
    main()
