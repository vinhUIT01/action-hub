#!/usr/bin/env python3
"""Unit tests cho alert_hub.py với stub hub chạy local (http.server).

Chạy: python3 cli/test_alert_hub.py -v   (từ ~/workspace/action-hub)
"""

import contextlib
import io
import json
import os
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import alert_hub


class StubHub:
    """Hub giả: ghi lại request, trả response theo hàng đợi định sẵn."""

    def __init__(self):
        self.requests = []
        self.responses = []  # list[(status, dict)]
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                outer.requests.append({
                    "path": self.path,
                    "authorization": self.headers.get("Authorization"),
                    "body": json.loads(body.decode("utf-8")),
                })
                status, payload = outer.responses.pop(0) if outer.responses else (
                    200, {"ok": True, "id": "x", "kind": "test",
                          "channels": {"webpush": [], "websocket": {"clients": 0, "sent": 0, "queued": True}},
                          "ts": 1},
                )
                data = json.dumps(payload).encode("utf-8")
                self.send_response(status)
                self.send_header("content-type", "application/json")
                self.send_header("content-length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.server.shutdown()
        self.server.server_close()


def run_cli(argv, env=None):
    out = io.StringIO()
    old = dict(os.environ)
    try:
        os.environ.pop("ACTION_HUB_TOKEN", None)
        os.environ.pop("ACTION_HUB_URL", None)
        if env:
            os.environ.update(env)
        with contextlib.redirect_stdout(out):
            code = alert_hub.main(argv)
    finally:
        os.environ.clear()
        os.environ.update(old)
    return code, out.getvalue()


class AlertHubCliTest(unittest.TestCase):
    def test_dry_run_no_token_needed(self):
        code, out = run_cli([
            "--kind", "approval", "--message", "Cần duyệt", "--id", "dry-1",
            "--hub-url", "https://hub.example.invalid", "--dry-run",
        ])
        self.assertEqual(code, 0)
        data = json.loads(out)
        self.assertTrue(data["dry_run"])
        self.assertEqual(data["payload"]["id"], "dry-1")
        self.assertEqual(data["payload"]["kind"], "approval")

    def test_success_sends_auth_header_and_prints_safe_json(self):
        with StubHub() as hub:
            hub.responses = [(200, {
                "ok": True, "id": "a-1", "kind": "manual",
                "channels": {"webpush": [{"id": "s1", "status": 201, "ok": True}],
                             "websocket": {"clients": 1, "sent": 1, "queued": True}},
                "ts": 123,
            })]
            code, out = run_cli(
                ["--kind", "manual", "--message", "Làm giúp", "--id", "a-1",
                 "--hub-url", hub.url],
                env={"ACTION_HUB_TOKEN": "secret-token-xyz"},
            )
        self.assertEqual(code, 0)
        self.assertNotIn("secret-token-xyz", out)
        data = json.loads(out)
        self.assertTrue(data["ok"])
        self.assertEqual(data["attempts"], 1)
        self.assertEqual(len(hub.requests), 1)
        self.assertEqual(hub.requests[0]["path"], "/alert")
        self.assertEqual(hub.requests[0]["authorization"], "Bearer secret-token-xyz")
        self.assertEqual(hub.requests[0]["body"]["id"], "a-1")

    def test_retry_on_5xx_keeps_same_id(self):
        with StubHub() as hub:
            hub.responses = [
                (502, {"ok": False, "error": "upstream"}),
                (200, {"ok": True, "id": "retry-1", "kind": "decision",
                       "channels": {"webpush": [], "websocket": {"clients": 0, "sent": 0, "queued": True}},
                       "ts": 5}),
            ]
            code, out = run_cli(
                ["--kind", "decision", "--message", "Chọn đi", "--id", "retry-1",
                 "--hub-url", hub.url, "--retries", "2", "--retry-delay", "0.01"],
                env={"ACTION_HUB_TOKEN": "tok"},
            )
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(out)["attempts"], 2)
        self.assertEqual(len(hub.requests), 2)
        self.assertEqual(hub.requests[0]["body"]["id"], "retry-1")
        self.assertEqual(hub.requests[1]["body"]["id"], "retry-1")

    def test_no_retry_on_401(self):
        with StubHub() as hub:
            hub.responses = [(401, {"ok": False, "error": "unauthorized"})]
            code, out = run_cli(
                ["--kind", "test", "--message", "x", "--hub-url", hub.url,
                 "--retries", "3", "--retry-delay", "0.01"],
                env={"ACTION_HUB_TOKEN": "wrong"},
            )
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(out)["http_status"], 401)
        self.assertEqual(len(hub.requests), 1)

    def test_invalid_kind_rejected_by_argparse(self):
        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as ctx:
                alert_hub.main(["--kind", "bogus", "--message", "x"])
        self.assertEqual(ctx.exception.code, 2)

    def test_invalid_message_and_click(self):
        code, out = run_cli(["--message", "x" * 501, "--dry-run"])
        self.assertEqual(code, 2)
        self.assertFalse(json.loads(out)["ok"])
        code, out = run_cli([
            "--message", "x", "--click", "https://example.com/?token=leak", "--dry-run",
        ])
        self.assertEqual(code, 2)

    def test_token_env_mode(self):
        with StubHub() as hub:
            code, out = run_cli(
                ["--kind", "info", "--message", "tin", "--hub-url", hub.url,
                 "--token-env", "MY_HUB_TOKEN"],
                env={"MY_HUB_TOKEN": "byo-token"},
            )
        self.assertEqual(code, 0)
        self.assertEqual(hub.requests[0]["authorization"], "Bearer byo-token")
        self.assertNotIn("byo-token", out)

    def test_missing_token_and_hub_url(self):
        code, out = run_cli(["--message", "x", "--hub-url", "https://hub.example.invalid"])
        self.assertEqual(code, 2)
        self.assertIn("no token", json.loads(out)["error"])
        code, out = run_cli(["--message", "x"], env={"ACTION_HUB_TOKEN": "tok"})
        self.assertEqual(code, 2)
        self.assertIn("no hub URL", json.loads(out)["error"])

    def test_hub_url_must_be_https_except_localhost(self):
        code, out = run_cli(
            ["--message", "x", "--hub-url", "http://hub.example.invalid"],
            env={"ACTION_HUB_TOKEN": "tok"},
        )
        self.assertEqual(code, 2)
        self.assertIn("https", json.loads(out)["error"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
