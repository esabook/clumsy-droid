"""python3 -m unittest server/test_usage_server.py (from the repo root) or inside server/."""
import base64
import json
import os
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

import usage_server as us

APP, ADMIN = "app-token-1234567890", "admin-token-1234567890"


class ServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        os.environ.update(USAGE_TOKEN=APP, ADMIN_TOKEN=ADMIN, DATA_DIR=cls.tmp.name)
        cls.httpd = ThreadingHTTPServer(("127.0.0.1", 0), us.Handler)
        cls.base = f"http://127.0.0.1:{cls.httpd.server_port}"
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.tmp.cleanup()

    def call(self, path, body=None, auth=None):
        req = urllib.request.Request(self.base + path, data=None if body is None else json.dumps(body).encode(),
                                     method="POST" if body is not None else "GET")
        if auth:
            req.add_header("Authorization", auth)
        req.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(req) as r:
                return r.status, r.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()

    def basic(self, token):
        return "Basic " + base64.b64encode(f"clumsy:{token}".encode()).decode()

    def test_flow(self):
        s1 = {"v": 1, "install": "a", "app": "0.5.0", "android": 34, "duration_s": 600, "all_apps": False,
              "targets": ["com.shop"], "traffic": {"web": {"packets": 10, "bytes": 9000}, "quic": {"packets": 2, "bytes": 1000}},
              "functions": ["lag", "drop"], "presets": ["3g"], "scenarios": [
                  {"name": "elevator", "loops": 3, "custom_values": False, "again": True}],
              "events": {"pause": 2, "report_open": 1}, "adb": {"set": 4}}
        s2 = {"v": 1, "install": "b", "app": "0.5.0", "android": 30, "duration_s": 1200, "all_apps": True,
              "targets": [], "traffic": {"email": {"packets": 5, "bytes": 0}}, "functions": ["lag"],
              "scenarios": [], "events": {}, "adb": {}}
        self.assertEqual(401, self.call("/session", s1)[0])
        self.assertEqual(401, self.call("/session", s1, self.basic("wrong"))[0])
        self.assertEqual(204, self.call("/session", s1, self.basic(APP))[0])
        self.assertEqual(204, self.call("/session", s2, self.basic(APP))[0])
        self.assertEqual(204, self.call("/crash", {"APP_VERSION_NAME": "0.5.0", "STACK_TRACE": "java.lang.X: boom\n at a"},
                                        self.basic(APP))[0])
        self.assertEqual(400, self.call("/session", [1, 2], self.basic(APP))[0])
        # the app token cannot read
        self.assertEqual(401, self.call("/stats", auth="Bearer " + APP)[0])
        code, body = self.call("/stats", auth="Bearer " + ADMIN)
        self.assertEqual(200, code)
        s = json.loads(body)
        self.assertEqual(2, s["sessions"])
        self.assertEqual(2, s["installs"])
        self.assertEqual(0.5, s["hours_tested"])
        self.assertEqual([["com.shop", 1, 1]], s["top_targets"])
        self.assertEqual(100.0, s["functions_pct"]["lag"])
        self.assertEqual(50.0, s["traffic_sessions_pct"]["email"])
        self.assertEqual(90.0, s["traffic_bytes_pct"]["web"])
        self.assertEqual(100.0, s["scenario_loops_pct"])
        self.assertEqual(1, s["scenario_again"])
        self.assertEqual(1, s["events"]["report_open"])
        self.assertEqual(50.0, s["adb_pct"])
        self.assertEqual([["0.5.0: java.lang.X: boom", 1]], s["top_crashes"])
        code, page = self.call("/?token=" + ADMIN)
        self.assertEqual(200, code)
        self.assertIn(b"com.shop", page)

    def test_escapes_html(self):
        self.assertNotIn("<script>", us.stats_html(dict(us.stats(1), top_targets=[["<script>", 1, 1]])))

    def test_rate_limit(self):
        for i in range(us.RATE_PER_HOUR):
            self.assertTrue(us.rate_ok("9.9.9.9", now=1000 + i))
        self.assertFalse(us.rate_ok("9.9.9.9", now=2000))
        self.assertTrue(us.rate_ok("9.9.9.9", now=1000 + 3601 + us.RATE_PER_HOUR))


if __name__ == "__main__":
    unittest.main()
