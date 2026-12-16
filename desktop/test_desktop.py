#!/usr/bin/env python3
"""Unit + loopback integration tests cho action_hub_desktop.py.

Chạy:  python3 -m unittest test_desktop -v     (trong thư mục desktop/)
   hoặc python3 test_desktop.py

Không nối hub thật, không cần notify-send/GNOME: notification được giả lập,
websocket integration chạy với hub giả trên loopback (http://127.0.0.1).
Token trong test là chuỗi giả.
"""

import io
import json
import os
import socket
import stat
import struct
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import action_hub_desktop as ahd

FAKE_TOKEN = "t" * 64


def make_config(hub_url="https://hub.example.com", token=FAKE_TOKEN,
                device="test-desktop", device_id="desktop-test"):
    return ahd.validate_config({
        "hub_url": hub_url, "app_token": token,
        "device": device, "device_id": device_id,
    })


class SeenStoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name) / "state"

    def tearDown(self):
        self.tmp.cleanup()

    def test_add_and_duplicate(self):
        store = ahd.SeenStore(self.dir)
        self.assertTrue(store.record("alert-1", 1000))
        self.assertFalse(store.record("alert-1", 1000))
        self.assertIn("alert-1", store)
        self.assertEqual(len(store), 1)

    def test_cap_evicts_oldest(self):
        store = ahd.SeenStore(self.dir, cap=5)
        for i in range(8):
            self.assertTrue(store.record(f"id-{i}", 1000 + i))
        self.assertEqual(len(store), 5)
        self.assertNotIn("id-0", store)
        self.assertNotIn("id-2", store)
        self.assertIn("id-7", store)
        self.assertEqual(store.ids, ["id-3", "id-4", "id-5", "id-6", "id-7"])

    def test_default_cap_is_500(self):
        store = ahd.SeenStore(self.dir)
        for i in range(505):
            store.record(f"id-{i}", i)
        self.assertEqual(len(store), 500)
        self.assertNotIn("id-4", store)
        self.assertIn("id-504", store)

    def test_persistence_round_trip_and_last_ts(self):
        store = ahd.SeenStore(self.dir)
        store.record("a", 111)
        store.record("b", 222)
        store.record("a", 50)  # ts cũ hơn không kéo last_alert_ts lùi
        self.assertEqual(store.last_alert_ts, 222)
        reopened = ahd.SeenStore(self.dir)
        self.assertEqual(reopened.ids, ["a", "b"])
        self.assertEqual(reopened.last_alert_ts, 222)
        self.assertFalse(reopened.record("a", 333))
        self.assertEqual(ahd.SeenStore(self.dir).last_alert_ts, 333)

    def test_seen_file_permissions_600(self):
        store = ahd.SeenStore(self.dir)
        store.record("a", 1)
        mode = stat.S_IMODE(store.path.stat().st_mode)
        self.assertEqual(mode, 0o600)

    def test_corrupt_seen_file_starts_empty(self):
        self.dir.mkdir(parents=True)
        (self.dir / "seen.json").write_text("{not json", encoding="utf-8")
        store = ahd.SeenStore(self.dir)
        self.assertEqual(len(store), 0)
        self.assertEqual(store.last_alert_ts, 0)
        self.assertTrue(store.record("fresh", 10))


class UrgencyTests(unittest.TestCase):
    def test_mapping_per_kind(self):
        self.assertEqual(ahd.urgency_for("approval"), ("critical", 0))
        self.assertEqual(ahd.urgency_for("manual"), ("normal", 15000))
        self.assertEqual(ahd.urgency_for("decision"), ("normal", 15000))
        self.assertEqual(ahd.urgency_for("info"), ("low", 5000))
        self.assertEqual(ahd.urgency_for("test"), ("low", 5000))

    def test_unknown_kind_defaults_normal(self):
        self.assertEqual(ahd.urgency_for("something-new"), ("normal", 15000))
        self.assertEqual(ahd.urgency_for(None), ("normal", 15000))


class NotificationTests(unittest.TestCase):
    def test_notify_send_args(self):
        calls = []

        class Result:
            returncode = 0

        def fake_runner(args, **kwargs):
            calls.append((args, kwargs))
            return Result()

        shown = ahd.show_notification(
            "approval", "[CẦN ANH DUYỆT] Muse", "Cần duyệt việc X",
            runner=fake_runner, which=lambda name: "/usr/bin/notify-send")
        self.assertTrue(shown)
        args, kwargs = calls[0]
        self.assertEqual(args[0], "/usr/bin/notify-send")
        self.assertIn("--app-name=Muse ACTION", args)
        self.assertIn("--urgency=critical", args)
        self.assertIn("--expire-time=0", args)
        self.assertEqual(args[-2:], ["[CẦN ANH DUYỆT] Muse", "Cần duyệt việc X"])
        self.assertEqual(kwargs["timeout"], 5)

    def test_missing_notify_send_returns_false(self):
        shown = ahd.show_notification(
            "info", "t", "b",
            runner=lambda *a, **k: self.fail("runner must not be called"),
            which=lambda name: None)
        self.assertFalse(shown)

    def test_notify_send_failure_returns_false(self):
        class Result:
            returncode = 1

        shown = ahd.show_notification(
            "manual", "t", "b",
            runner=lambda args, **kwargs: Result(),
            which=lambda name: "/usr/bin/notify-send")
        self.assertFalse(shown)


class ConfigTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = Path(self.tmp.name) / "config" / "config.json"

    def tearDown(self):
        self.tmp.cleanup()

    def test_write_read_round_trip_and_600(self):
        config = make_config()
        ahd.write_config(self.path, config)
        self.assertEqual(stat.S_IMODE(self.path.stat().st_mode), 0o600)
        loaded = ahd.load_config(self.path)
        self.assertEqual(loaded, config)
        on_disk = json.loads(self.path.read_text(encoding="utf-8"))
        self.assertEqual(on_disk["device_id"], "desktop-test")

    def test_validation_rejects_bad_configs(self):
        bad = [
            {"hub_url": "http://hub.example.com", "app_token": FAKE_TOKEN},
            {"hub_url": "https://hub.example.com/?token=x", "app_token": FAKE_TOKEN},
            {"hub_url": "https://user:pw@hub.example.com", "app_token": FAKE_TOKEN},
            {"hub_url": "not a url", "app_token": FAKE_TOKEN},
            {"hub_url": "", "app_token": FAKE_TOKEN},
            {"hub_url": "https://hub.example.com", "app_token": ""},
            {"hub_url": "https://hub.example.com", "app_token": "short"},
            {"hub_url": "https://hub.example.com", "app_token": "has space in it......"},
            {"hub_url": "https://hub.example.com", "app_token": "tökén-unicode-1234567890"},
            {"hub_url": "https://hub.example.com", "app_token": FAKE_TOKEN,
             "device_id": "bad id!"},
            "not-a-dict",
        ]
        for data in bad:
            with self.subTest(data=str(data)[:60]):
                with self.assertRaises(ValueError):
                    ahd.validate_config(data)

    def test_validation_error_never_contains_token(self):
        secret = "s" * 64
        try:
            ahd.validate_config({"hub_url": "http://evil.example.com",
                                 "app_token": secret})
            self.fail("expected ValueError")
        except ValueError as exc:
            self.assertNotIn(secret, str(exc))

    def test_http_loopback_allowed_for_local_test(self):
        config = make_config(hub_url="http://127.0.0.1:9999")
        self.assertEqual(config.hub_url, "http://127.0.0.1:9999")

    def test_missing_device_id_derived_from_device(self):
        config = ahd.validate_config({
            "hub_url": "https://hub.example.com", "app_token": FAKE_TOKEN,
            "device": "Zen Desktop"})
        self.assertEqual(config.device_id, "zen-desktop")

    def test_check_config_never_prints_token(self):
        ahd.write_config(self.path, make_config())
        out = io.StringIO()
        self.assertEqual(ahd.check_config(self.path, out=out), 0)
        text = out.getvalue()
        self.assertIn("app_token: present (hidden)", text)
        self.assertNotIn(FAKE_TOKEN, text)
        self.assertIn("permissions: 600", text)

    def test_check_config_missing(self):
        out = io.StringIO()
        self.assertEqual(ahd.check_config(self.path, out=out), 2)
        self.assertIn("missing", out.getvalue())

    def test_setup_with_fake_prompts(self):
        answers = iter(["", "zen-desktop"])  # hub mặc định, tên thiết bị
        out = io.StringIO()
        code = ahd.setup_config(
            self.path,
            input_fn=lambda prompt: next(answers),
            getpass_fn=lambda prompt: FAKE_TOKEN,
            out=out)
        self.assertEqual(code, 0)
        self.assertNotIn(FAKE_TOKEN, out.getvalue())
        config = ahd.load_config(self.path)
        self.assertEqual(config.hub_url, ahd.DEFAULT_HUB_URL)
        self.assertEqual(config.device, "zen-desktop")
        self.assertTrue(config.device_id.startswith("desktop-"))
        self.assertEqual(stat.S_IMODE(self.path.stat().st_mode), 0o600)

    def test_setup_preserves_device_id_and_token_on_blank(self):
        ahd.write_config(self.path, make_config())
        answers = iter(["", "renamed-desktop"])
        code = ahd.setup_config(
            self.path,
            input_fn=lambda prompt: next(answers),
            getpass_fn=lambda prompt: "",
            out=io.StringIO())
        self.assertEqual(code, 0)
        config = ahd.load_config(self.path)
        self.assertEqual(config.device, "renamed-desktop")
        self.assertEqual(config.device_id, "desktop-test")
        self.assertEqual(config.app_token, FAKE_TOKEN)


class FrameCodecTests(unittest.TestCase):
    def test_accept_rfc6455_example(self):
        # RFC 6455 §1.3 worked example.
        self.assertEqual(ahd.compute_accept("dGhlIHNhbXBsZSBub25jZQ=="),
                         "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")

    def test_masked_text_frame_round_trip(self):
        payload = "hello hub".encode()
        wire = ahd.encode_frame(ahd.OP_TEXT, payload, mask_key=b"\x01\x02\x03\x04")
        self.assertTrue(wire[1] & 0x80)          # MASK bit set
        self.assertNotIn(payload, wire)          # payload đã bị mask
        frame, rest = ahd.decode_frame(wire)
        self.assertEqual(rest, b"")
        self.assertTrue(frame.fin)
        self.assertTrue(frame.masked)
        self.assertEqual(frame.opcode, ahd.OP_TEXT)
        self.assertEqual(frame.payload, payload)

    def test_unmasked_server_frame(self):
        wire = ahd.encode_frame(ahd.OP_TEXT, b'{"type":"pong"}', mask=False)
        frame, _ = ahd.decode_frame(wire)
        self.assertFalse(frame.masked)
        self.assertEqual(frame.payload, b'{"type":"pong"}')

    def test_fragmented_message_reassembly_with_interleaved_ping(self):
        reassembler = ahd.MessageReassembler()
        decoder = ahd.FrameDecoder()
        wire = b"".join([
            ahd.encode_frame(ahd.OP_TEXT, b'{"type":"ale', fin=False, mask=False),
            ahd.encode_frame(ahd.OP_PING, b"hb", mask=False),
            ahd.encode_frame(ahd.OP_CONTINUATION, b'rt","id":"x"}', mask=False),
        ])
        messages = []
        for frame in decoder.feed(wire):
            messages.extend(reassembler.feed(frame))
        self.assertEqual(messages, [
            (ahd.OP_PING, b"hb"),
            (ahd.OP_TEXT, b'{"type":"alert","id":"x"}'),
        ])

    def test_ping_and_close_parsing(self):
        frame, _ = ahd.decode_frame(ahd.encode_frame(ahd.OP_PING, b"abc", mask=False))
        self.assertEqual((frame.opcode, frame.payload), (ahd.OP_PING, b"abc"))
        close_payload = struct.pack("!H", 1000) + b"bye"
        frame, _ = ahd.decode_frame(ahd.encode_frame(ahd.OP_CLOSE, close_payload,
                                                     mask=False))
        self.assertEqual(frame.opcode, ahd.OP_CLOSE)
        self.assertEqual(struct.unpack("!H", frame.payload[:2])[0], 1000)
        self.assertEqual(frame.payload[2:], b"bye")

    def test_16bit_length(self):
        payload = b"x" * 200
        wire = ahd.encode_frame(ahd.OP_BINARY, payload, mask_key=b"\x00\x00\x00\x00")
        self.assertEqual(wire[1] & 0x7F, 126)
        self.assertEqual(struct.unpack("!H", wire[2:4])[0], 200)
        frame, rest = ahd.decode_frame(wire)
        self.assertEqual(frame.payload, payload)
        self.assertEqual(rest, b"")

    def test_64bit_length(self):
        payload = b"y" * 70000
        wire = ahd.encode_frame(ahd.OP_BINARY, payload, mask=False)
        self.assertEqual(wire[1] & 0x7F, 127)
        self.assertEqual(struct.unpack("!Q", wire[2:10])[0], 70000)
        frame, _ = ahd.decode_frame(wire)
        self.assertEqual(frame.payload, payload)

    def test_incomplete_frame_waits_for_more(self):
        wire = ahd.encode_frame(ahd.OP_TEXT, b"hello world", mask=False)
        self.assertIsNone(ahd.decode_frame(wire[:3]))
        decoder = ahd.FrameDecoder()
        self.assertEqual(decoder.feed(wire[:3]), [])
        frames = decoder.feed(wire[3:])
        self.assertEqual(len(frames), 1)
        self.assertEqual(frames[0].payload, b"hello world")

    def test_multiple_frames_one_feed(self):
        wire = (ahd.encode_frame(ahd.OP_TEXT, b"one", mask=False)
                + ahd.encode_frame(ahd.OP_TEXT, b"two", mask=False))
        frames = ahd.FrameDecoder().feed(wire)
        self.assertEqual([f.payload for f in frames], [b"one", b"two"])

    def test_protocol_violations_rejected(self):
        with self.assertRaises(ahd.ProtocolError):   # RSV bit
            ahd.decode_frame(bytes([0xC1, 0x00]))
        with self.assertRaises(ahd.ProtocolError):   # opcode lạ
            ahd.decode_frame(bytes([0x83, 0x00]))
        with self.assertRaises(ahd.ProtocolError):   # control frame phân mảnh
            ahd.decode_frame(bytes([0x09, 0x00]))
        with self.assertRaises(ahd.ProtocolError):   # 64-bit length MSB set
            ahd.decode_frame(bytes([0x82, 0x7F]) + struct.pack("!Q", 1 << 63))
        with self.assertRaises(ahd.ProtocolError):   # payload quá lớn
            ahd.decode_frame(bytes([0x82, 0x7F])
                             + struct.pack("!Q", ahd.MAX_FRAME_PAYLOAD + 1))
        with self.assertRaises(ahd.ProtocolError):   # continuation mồ côi
            ahd.MessageReassembler().feed(
                ahd.Frame(True, ahd.OP_CONTINUATION, b"x", False))
        with self.assertRaises(ValueError):          # encode control quá dài
            ahd.encode_frame(ahd.OP_PING, b"x" * 126)


class BackoffTests(unittest.TestCase):
    def test_bounds(self):
        for attempt in range(0, 30):
            for rand in (0.0, 0.5, 1.0):
                delay = ahd.backoff_delay(attempt, rand_value=rand)
                self.assertGreater(delay, 0)
                self.assertLessEqual(delay, 60.0)

    def test_growth_and_cap(self):
        self.assertEqual(ahd.backoff_delay(0, rand_value=1.0), 1.0)
        self.assertEqual(ahd.backoff_delay(0, rand_value=0.0), 0.5)
        self.assertEqual(ahd.backoff_delay(1, rand_value=1.0), 2.0)
        self.assertEqual(ahd.backoff_delay(5, rand_value=1.0), 32.0)
        self.assertEqual(ahd.backoff_delay(6, rand_value=1.0), 60.0)
        self.assertEqual(ahd.backoff_delay(100, rand_value=1.0), 60.0)
        self.assertEqual(ahd.backoff_delay(-3, rand_value=1.0), 1.0)


class HandleAlertTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = ahd.SeenStore(Path(self.tmp.name) / "state")
        self.notified = []
        self.acks = []

    def tearDown(self):
        self.tmp.cleanup()

    def notifier(self, kind, title, body):
        self.notified.append((kind, title, body))
        return True

    def test_new_alert_notifies_records_and_acks(self):
        ts = int(time.time() * 1000) - 250
        alert = {"id": "alert-1", "kind": "approval", "title": "T",
                 "body": "B", "ts": ts}
        self.assertTrue(ahd.handle_alert(alert, self.store, "dev",
                                         self.acks.append, self.notifier))
        self.assertEqual(self.notified, [("approval", "T", "B")])
        self.assertIn("alert-1", self.store)
        self.assertEqual(self.store.last_alert_ts, ts)
        self.assertEqual(len(self.acks), 1)
        ack = self.acks[0]
        self.assertEqual(ack["type"], "ack")
        self.assertEqual(ack["id"], "alert-1")
        self.assertEqual(ack["device"], "dev")
        self.assertGreaterEqual(ack["latencyMs"], 250)
        self.assertLess(ack["latencyMs"], 10000)

    def test_duplicate_not_reshown_but_reacked_without_latency(self):
        ts = int(time.time() * 1000)
        alert = {"id": "alert-1", "kind": "manual", "title": "T",
                 "body": "B", "ts": ts}
        ahd.handle_alert(alert, self.store, "dev", self.acks.append, self.notifier)
        self.assertFalse(ahd.handle_alert(alert, self.store, "dev",
                                          self.acks.append, self.notifier))
        self.assertEqual(len(self.notified), 1)
        self.assertEqual(len(self.acks), 2)
        self.assertNotIn("latencyMs", self.acks[1])

    def test_invalid_id_ignored(self):
        alert = {"id": "bad id!", "kind": "info", "title": "T", "body": "B"}
        self.assertFalse(ahd.handle_alert(alert, self.store, "dev",
                                          self.acks.append, self.notifier))
        self.assertEqual(self.notified, [])
        self.assertEqual(self.acks, [])

    def test_ack_still_sent_when_notification_fails(self):
        alert = {"id": "alert-2", "kind": "info", "title": "T", "body": "B",
                 "ts": int(time.time() * 1000)}
        ahd.handle_alert(alert, self.store, "dev", self.acks.append,
                         lambda kind, title, body: False)
        self.assertEqual(len(self.acks), 1)


# ------------------------------------------------------- loopback integration --
class FakeHub:
    """Hub giả tối thiểu trên loopback: handshake, hello, alert phân mảnh, ACK."""

    def __init__(self, alert, reject_auth=False, ping_mode=None):
        # ping_mode: None = gửi alert ngay sau hello; "respond" = chờ
        # __ping, trả __pong rồi mới gửi alert; "ignore" = không trả pong
        # để client tự timeout và ngắt.
        self.alert = alert
        self.reject_auth = reject_auth
        self.ping_mode = ping_mode
        self.errors = []
        self.hello = None
        self.ack = None
        self.got_pong = False
        self.got_ping_text = False
        self.auth_header = None
        self.server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.server.bind(("127.0.0.1", 0))
        self.server.listen(1)
        self.port = self.server.getsockname()[1]
        self.thread = threading.Thread(target=self._run, daemon=True)

    def start(self):
        self.thread.start()
        return self

    def _read_headers(self, conn):
        data = bytearray()
        while b"\r\n\r\n" not in data:
            chunk = conn.recv(4096)
            if not chunk:
                raise ConnectionError("client closed during handshake")
            data += chunk
        head, leftover = bytes(data).split(b"\r\n\r\n", 1)
        headers = {}
        for line in head.decode("iso-8859-1").split("\r\n")[1:]:
            if ":" in line:
                name, value = line.split(":", 1)
                headers[name.strip().lower()] = value.strip()
        return headers, leftover

    def _run(self):
        try:
            conn, _ = self.server.accept()
            with conn:
                conn.settimeout(5)
                headers, leftover = self._read_headers(conn)
                self.auth_header = headers.get("authorization")
                if self.reject_auth:
                    conn.sendall(b"HTTP/1.1 401 Unauthorized\r\n"
                                 b"Content-Type: application/json\r\n"
                                 b"Content-Length: 2\r\n\r\n{}")
                    return
                accept = ahd.compute_accept(headers["sec-websocket-key"])
                hello_ok = ahd.encode_frame(
                    ahd.OP_TEXT,
                    json.dumps({"type": "hello-ok", "device": "test-desktop",
                                "ts": int(time.time() * 1000),
                                "replayCount": 1}).encode(),
                    mask=False)
                # Gửi frame hello-ok dính ngay sau header 101 để test
                # đường byte-thừa của handshake phía client.
                conn.sendall((
                    "HTTP/1.1 101 Switching Protocols\r\n"
                    "Upgrade: websocket\r\n"
                    "Connection: Upgrade\r\n"
                    f"Sec-WebSocket-Accept: {accept}\r\n"
                    "\r\n").encode() + hello_ok)
                decoder = ahd.FrameDecoder()
                pending = decoder.feed(leftover)
                alert_sent = False

                def send_alert():
                    payload = json.dumps(
                        {"type": "alert", **self.alert}).encode()
                    cut = len(payload) // 2
                    conn.sendall(b"".join([
                        ahd.encode_frame(ahd.OP_TEXT, payload[:cut],
                                         fin=False, mask=False),
                        ahd.encode_frame(ahd.OP_PING, b"hb", mask=False),
                        ahd.encode_frame(ahd.OP_CONTINUATION,
                                         payload[cut:], mask=False),
                    ]))

                while True:
                    while pending:
                        frame = pending.pop(0)
                        if frame.opcode == ahd.OP_PONG:
                            self.got_pong = True
                            continue
                        if frame.opcode == ahd.OP_CLOSE:
                            return
                        if frame.payload == b"__ping":
                            self.got_ping_text = True
                            if self.ping_mode == "respond" and not alert_sent:
                                conn.sendall(ahd.encode_frame(
                                    ahd.OP_TEXT, b"__pong", mask=False))
                                send_alert()
                                alert_sent = True
                            continue
                        message = json.loads(frame.payload.decode())
                        if message["type"] == "hello" and not alert_sent:
                            self.hello = message
                            if self.ping_mode is None:
                                send_alert()
                                alert_sent = True
                        elif message["type"] == "ack":
                            self.ack = message
                            conn.sendall(ahd.encode_frame(
                                ahd.OP_CLOSE, struct.pack("!H", 1000),
                                mask=False))
                            return
                    chunk = conn.recv(65536)
                    if not chunk:
                        return
                    pending.extend(decoder.feed(chunk))
        except Exception as exc:  # ghi lại để test assert, không nuốt lỗi
            self.errors.append(exc)
        finally:
            self.server.close()


class IntegrationTests(unittest.TestCase):
    def test_full_flow_handshake_hello_fragmented_alert_ack(self):
        with tempfile.TemporaryDirectory() as tmp:
            ts = int(time.time() * 1000)
            alert = {"id": "integration-1", "kind": "approval",
                     "title": "[CẦN ANH DUYỆT] Muse", "body": "Duyệt việc test",
                     "url": "https://muse.ai", "ts": ts,
                     "requireInteraction": True, "replay": True}
            hub = FakeHub(alert).start()
            notified = []
            store = ahd.SeenStore(Path(tmp) / "state")
            client = ahd.ActionHubClient(
                store,
                notifier=lambda k, t, b: notified.append((k, t, b)) or True,
                ping_interval=60, pong_timeout=5, connect_timeout=5)
            config = make_config(hub_url=f"http://127.0.0.1:{hub.port}")
            with self.assertRaises(ahd.ConnectionClosed):
                client.connect_once(config)
            hub.thread.join(timeout=5)
            self.assertEqual(hub.errors, [])
            self.assertEqual(hub.auth_header, f"Bearer {FAKE_TOKEN}")
            self.assertEqual(hub.hello["device"], "test-desktop")
            self.assertEqual(hub.hello["deviceId"], "desktop-test")
            self.assertEqual(hub.hello["since"], 0)
            self.assertTrue(client.last_connection_hello_ok)
            self.assertEqual(notified,
                             [("approval", "[CẦN ANH DUYỆT] Muse", "Duyệt việc test")])
            self.assertTrue(hub.got_pong)  # trả pong cho ping chen giữa fragment
            self.assertIsNotNone(hub.ack)
            self.assertEqual(hub.ack["id"], "integration-1")
            self.assertEqual(hub.ack["device"], "test-desktop")
            self.assertIn("latencyMs", hub.ack)
            self.assertIn("integration-1", store)
            self.assertEqual(store.last_alert_ts, ts)

    def test_ping_pong_keepalive_then_alert(self):
        with tempfile.TemporaryDirectory() as tmp:
            alert = {"id": "ping-1", "kind": "test", "title": "T", "body": "B",
                     "ts": int(time.time() * 1000)}
            hub = FakeHub(alert, ping_mode="respond").start()
            notified = []
            client = ahd.ActionHubClient(
                ahd.SeenStore(Path(tmp) / "state"),
                notifier=lambda k, t, b: notified.append(k) or True,
                ping_interval=0.2, pong_timeout=2, connect_timeout=5)
            config = make_config(hub_url=f"http://127.0.0.1:{hub.port}")
            with self.assertRaises(ahd.ConnectionClosed):
                client.connect_once(config)
            hub.thread.join(timeout=5)
            self.assertEqual(hub.errors, [])
            self.assertTrue(hub.got_ping_text)
            self.assertEqual(notified, ["test"])
            self.assertEqual(hub.ack["id"], "ping-1")

    def test_pong_timeout_disconnects(self):
        with tempfile.TemporaryDirectory() as tmp:
            alert = {"id": "ping-2", "kind": "test", "title": "T", "body": "B",
                     "ts": int(time.time() * 1000)}
            hub = FakeHub(alert, ping_mode="ignore").start()
            client = ahd.ActionHubClient(
                ahd.SeenStore(Path(tmp) / "state"),
                notifier=lambda k, t, b: True,
                ping_interval=0.2, pong_timeout=0.5, connect_timeout=5)
            config = make_config(hub_url=f"http://127.0.0.1:{hub.port}")
            with self.assertRaises(ahd.HubError):
                client.connect_once(config)
            hub.thread.join(timeout=5)
            self.assertEqual(hub.errors, [])
            self.assertTrue(hub.got_ping_text)
            self.assertIsNone(hub.ack)

    def test_401_raises_auth_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            hub = FakeHub({}, reject_auth=True).start()
            client = ahd.ActionHubClient(
                ahd.SeenStore(Path(tmp) / "state"),
                notifier=lambda k, t, b: True, connect_timeout=5)
            config = make_config(hub_url=f"http://127.0.0.1:{hub.port}")
            with self.assertRaises(ahd.AuthError):
                client.connect_once(config)
            hub.thread.join(timeout=5)
            self.assertEqual(hub.errors, [])
            self.assertFalse(client.last_connection_hello_ok)


if __name__ == "__main__":
    unittest.main(verbosity=2)
