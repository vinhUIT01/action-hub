#!/usr/bin/env python3
"""Client desktop GNOME cho Muse ACTION hub (Cloudflare Worker).

Giữ một kết nối WebSocket tới hub, hiện thông báo GNOME qua ``notify-send``
(libnotify) và ACK về hub sau khi hiện. Chỉ dùng thư viện chuẩn Python 3:
không pip, không thư viện websocket ngoài — RFC 6455 tự cài ở dưới
(handshake + verify Sec-WebSocket-Accept, frame client có mask,
fragmentation, ping/pong/close, độ dài 16/64-bit), TLS verify hostname
bằng ``ssl.create_default_context``.

Model-agnostic: hub là HTTP JSON/WebSocket thuần, client này không khoá
vào model hay vendor nào. Token (APP_TOKEN của hub, cùng token app Android
dùng — KHÔNG phải RELAY_TOKEN) chỉ nằm trong file config chmod 600 và
header ``Authorization``; không bao giờ nằm trong argv, log hay thông báo.
Nhập token bằng ``--setup`` (getpass, không hiện ký tự).

Cách dùng:
    action_hub_desktop.py --setup            # nhập hub URL + APP_TOKEN
    action_hub_desktop.py --check-config     # kiểm tra config (không in token)
    action_hub_desktop.py --test-notify approval
    action_hub_desktop.py                    # chạy vòng kết nối (systemd)
"""

import argparse
import base64
import fcntl
import getpass
import hashlib
import json
import os
import random
import re
import shutil
import signal
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections import namedtuple
from pathlib import Path

VERSION = "1.0"
DEFAULT_HUB_URL = "https://muse-action-hub.dynu-eift9.workers.dev"
KINDS = ("approval", "manual", "decision", "test", "info")
# Tiêu đề mặc định khớp worker (KINDS trong worker.js); alert thật mang
# sẵn title/body từ hub, bảng này chỉ dùng cho --test-notify và fallback.
KIND_TITLES = {
    "approval": "[CẦN ANH DUYỆT] Muse",
    "manual": "[CẦN ANH LÀM] Muse",
    "decision": "[CẦN ANH CHỌN] Muse",
    "test": "[TEST] Muse ACTION",
    "info": "[INFO] Muse",
}
APP_NAME = "Muse ACTION"
TOKEN_FORMAT = re.compile(r"^[A-Za-z0-9_-]{64}$")
ID_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
DEVICE_ID_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,119}$")
LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1"}

PING_INTERVAL_SECONDS = 120.0
PONG_TIMEOUT_SECONDS = 15.0
CONNECT_TIMEOUT_SECONDS = 10.0
BACKOFF_BASE_SECONDS = 1.0
BACKOFF_CAP_SECONDS = 60.0
SEEN_CAP = 500
MAX_FRAME_PAYLOAD = 1024 * 1024      # alert tối đa ~500 ký tự; 1 MiB là trần chống OOM
MAX_MESSAGE_BYTES = 1024 * 1024
MAX_HANDSHAKE_BYTES = 16 * 1024
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"  # RFC 6455 §1.3

OP_CONTINUATION = 0x0
OP_TEXT = 0x1
OP_BINARY = 0x2
OP_CLOSE = 0x8
OP_PING = 0x9
OP_PONG = 0xA
_KNOWN_OPCODES = {OP_CONTINUATION, OP_TEXT, OP_BINARY, OP_CLOSE, OP_PING, OP_PONG}


def log(message, stream=None):
    """Một dòng log có mốc giờ local; caller chịu trách nhiệm không đưa secret vào."""
    stamp = time.strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{stamp}] {message}", file=stream or sys.stdout, flush=True)


# ------------------------------------------------------------------ config --
Config = namedtuple("Config", ["hub_url", "app_token", "device", "device_id"])


def default_config_path():
    base = os.environ.get("XDG_CONFIG_HOME") or str(Path.home() / ".config")
    return Path(base) / "action-hub" / "config.json"


def default_state_dir():
    base = os.environ.get("XDG_STATE_HOME") or str(Path.home() / ".local" / "state")
    return Path(base) / "action-hub"


def _has_control(text):
    return any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in text)


def validate_hub_url(raw):
    """Chuẩn hoá hub URL; raise ValueError (không echo giá trị vào lỗi)."""
    if not isinstance(raw, str) or not raw.strip():
        raise ValueError("hub_url is missing")
    url = raw.strip()
    if not url.isascii() or _has_control(url) or any(ch.isspace() for ch in url):
        raise ValueError("hub_url contains whitespace/control/non-ASCII characters")
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme not in ("https", "http") or not parsed.hostname:
        raise ValueError("hub_url must look like https://<host>")
    if parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise ValueError("hub_url must not contain credentials, query or fragment")
    try:
        port = parsed.port
    except ValueError:
        raise ValueError("hub_url has an invalid port") from None
    # Token đi trong header Authorization: http trần chỉ chấp nhận loopback
    # (test local), còn lại bắt buộc https/wss có TLS verify hostname.
    if parsed.scheme == "http" and parsed.hostname not in LOCAL_HOSTS:
        raise ValueError("hub_url must be https (http only allowed for localhost)")
    host = parsed.hostname
    netloc = f"[{host}]" if ":" in host else host
    if port:
        netloc = f"{netloc}:{port}"
    path = parsed.path.rstrip("/")
    return f"{parsed.scheme}://{netloc}{path}"


def _slug(text):
    slug = re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")
    return slug or "desktop"


def default_device_name():
    host = socket.gethostname().split(".")[0].strip() or "desktop"
    return f"{host}-desktop"[:120]


def validate_config(data):
    """Dict config -> Config. Lỗi không bao giờ chứa giá trị token."""
    if not isinstance(data, dict):
        raise ValueError("config must be a JSON object")
    hub_url = validate_hub_url(data.get("hub_url"))
    token = data.get("app_token")
    if not isinstance(token, str) or not token.strip():
        raise ValueError("app_token is missing (run --setup)")
    token = token.strip()
    # Chỉ ASCII in được: token đi vào header Authorization, ký tự lạ vừa
    # là dấu hiệu dán nhầm vừa có thể phá vỡ header/encode.
    if len(token) < 16 or not all(0x21 <= ord(ch) <= 0x7E for ch in token):
        raise ValueError("app_token looks invalid (too short or bad characters)")
    device = data.get("device") or default_device_name()
    if not isinstance(device, str):
        raise ValueError("device must be a string")
    device = " ".join(device.split())[:120]
    if not device:
        device = default_device_name()
    device_id = data.get("device_id")
    if device_id is None or device_id == "":
        # Config viết tay thiếu device_id: suy ra ổn định từ tên thiết bị.
        # --setup luôn sinh id ngẫu nhiên riêng để không trùng máy khác
        # (hub đóng socket cũ khi cùng deviceId nối lại).
        device_id = _slug(device)
    if not isinstance(device_id, str) or not DEVICE_ID_PATTERN.match(device_id):
        raise ValueError("device_id has invalid characters or length")
    return Config(hub_url=hub_url, app_token=token, device=device, device_id=device_id)


def _ensure_private_dir(path):
    existed = path.exists()
    path.mkdir(parents=True, exist_ok=True)
    if not existed:
        try:
            path.chmod(0o700)
        except OSError:
            pass


def atomic_write_json(path, data, mode=0o600):
    """Ghi JSON nguyên tử: file tạm cùng thư mục (0600) + fsync + os.replace."""
    path = Path(path)
    _ensure_private_dir(path.parent)
    tmp = path.parent / f".{path.name}.tmp-{os.getpid()}-{uuid.uuid4().hex[:8]}"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(data, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp, path)
        path.chmod(mode)
    except BaseException:
        try:
            tmp.unlink()
        except OSError:
            pass
        raise
    try:  # fsync thư mục để rename bền qua mất điện; best-effort
        dir_fd = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(dir_fd)
        finally:
            os.close(dir_fd)
    except OSError:
        pass


def write_config(path, config):
    atomic_write_json(Path(path), {
        "hub_url": config.hub_url,
        "app_token": config.app_token,
        "device": config.device,
        "device_id": config.device_id,
    }, mode=0o600)


def load_config(path):
    path = Path(path)
    try:
        raw = path.read_text(encoding="utf-8")
    except FileNotFoundError:
        raise ValueError(f"config not found at {path} (run --setup)") from None
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        raise ValueError(f"config at {path} is not valid JSON") from None
    return validate_config(data)


def check_config(path, out=None):
    """In trạng thái config; chỉ báo token có/không, không in giá trị/độ dài."""
    out = out or sys.stdout
    path = Path(path)
    print(f"config: {path}", file=out)
    if not path.exists():
        print("status: missing (run --setup)", file=out)
        return 2
    try:
        perms = path.stat().st_mode & 0o777
    except OSError as exc:
        print(f"status: cannot stat ({type(exc).__name__})", file=out)
        return 2
    print(f"permissions: {perms:03o}" + ("" if perms == 0o600 else "  (should be 600)"), file=out)
    try:
        config = load_config(path)
    except ValueError as exc:
        print(f"status: invalid ({exc})", file=out)
        return 2
    print("status: ok", file=out)
    print(f"hub_url: {config.hub_url}", file=out)
    print(f"device: {config.device}", file=out)
    print(f"device_id: {config.device_id}", file=out)
    print("app_token: present (hidden)", file=out)
    return 0


def setup_config(path, input_fn=input, getpass_fn=getpass.getpass, out=None):
    """Hỏi hub URL/tên thiết bị qua stdin, token qua getpass (không hiện)."""
    out = out or sys.stdout
    path = Path(path)
    existing = None
    if path.exists():
        try:
            existing = load_config(path)
        except ValueError:
            existing = None  # config hỏng: setup ghi đè, device_id sinh mới
    hub_default = existing.hub_url if existing else DEFAULT_HUB_URL
    device_default = existing.device if existing else default_device_name()
    print("Thiết lập Action Hub desktop client.", file=out)
    print("APP_TOKEN: 64 ký tự A-Za-z0-9-_ (cùng token app Android dùng, "
          "không phải RELAY_TOKEN).", file=out)
    try:
        hub_url = input_fn(f"Hub URL [{hub_default}]: ").strip() or hub_default
        device = input_fn(f"Tên thiết bị [{device_default}]: ").strip() or device_default
        prompt = "APP_TOKEN (gõ/dán, không hiện ký tự"
        prompt += ", Enter để giữ token cũ): " if existing else "): "
        token = getpass_fn(prompt).strip()
    except (EOFError, KeyboardInterrupt):
        print("\nĐã huỷ setup; config không thay đổi.", file=sys.stderr)
        return 130
    if not token and existing:
        token = existing.app_token
    if not token:
        print("Lỗi: chưa nhập APP_TOKEN.", file=sys.stderr)
        return 2
    if not TOKEN_FORMAT.match(token):
        # Không chặn cứng: token có thể được xoay theo định dạng khác.
        # Chỉ cảnh báo để anh kiểm tra lại nếu dán thiếu/thừa.
        print("Cảnh báo: token không khớp định dạng 64 ký tự A-Za-z0-9-_ "
              "thường dùng; vẫn lưu, hub sẽ trả 401 nếu sai.", file=sys.stderr)
    device_id = existing.device_id if existing else f"desktop-{uuid.uuid4().hex}"
    try:
        config = validate_config({
            "hub_url": hub_url, "app_token": token,
            "device": device, "device_id": device_id,
        })
    except ValueError as exc:
        print(f"Lỗi config: {exc}", file=sys.stderr)
        return 2
    write_config(path, config)
    print(f"Đã lưu config tại {path} (chmod 600).", file=out)
    print(f"hub_url: {config.hub_url}", file=out)
    print(f"device: {config.device} (device_id: {config.device_id})", file=out)
    print("app_token: present (hidden)", file=out)
    print("Nếu service đang chạy: systemctl --user restart action-hub.service", file=out)
    return 0


# -------------------------------------------------------------- dedupe store --
class SeenStore:
    """Id alert đã hiện + ts alert mới nhất (cho hello.since), bền trên đĩa.

    Ghi nguyên tử sau mỗi alert (tần suất thấp). Trần 500 id, bỏ id cũ nhất.
    File hỏng/không đọc được thì bắt đầu lại từ rỗng thay vì chết vòng lặp;
    dedupe phía hub replay + id vẫn đỡ phần lớn trùng lặp.
    """

    def __init__(self, state_dir, cap=SEEN_CAP):
        self.dir = Path(state_dir)
        self.path = self.dir / "seen.json"
        self.cap = cap
        self._ids = []
        self._id_set = set()
        self.last_alert_ts = 0
        self._load()

    def _load(self):
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return
        except (OSError, json.JSONDecodeError):
            log(f"seen store at {self.path} unreadable; starting empty", sys.stderr)
            return
        if isinstance(data, dict):
            raw_ids = data.get("seen") or []
            ts = data.get("last_alert_ts") or 0
        elif isinstance(data, list):  # định dạng list trần, phòng khi sửa tay
            raw_ids, ts = data, 0
        else:
            raw_ids, ts = [], 0
        for item in raw_ids:
            if isinstance(item, str) and item and item not in self._id_set:
                self._ids.append(item)
                self._id_set.add(item)
        self._ids = self._ids[-self.cap:]
        self._id_set = set(self._ids)
        if isinstance(ts, (int, float)) and ts > 0:
            self.last_alert_ts = int(ts)

    def __contains__(self, alert_id):
        return alert_id in self._id_set

    def __len__(self):
        return len(self._ids)

    @property
    def ids(self):
        return list(self._ids)

    def record(self, alert_id, ts=0):
        """Ghi id + cập nhật last_alert_ts (chỉ tăng). True nếu id mới."""
        is_new = alert_id not in self._id_set
        if is_new:
            self._ids.append(alert_id)
            self._id_set.add(alert_id)
            while len(self._ids) > self.cap:
                self._id_set.discard(self._ids.pop(0))
        ts_changed = False
        if isinstance(ts, (int, float)) and int(ts) > self.last_alert_ts:
            self.last_alert_ts = int(ts)
            ts_changed = True
        if is_new or ts_changed:
            self._save()
        return is_new

    def _save(self):
        atomic_write_json(self.path, {
            "seen": self._ids,
            "last_alert_ts": self.last_alert_ts,
        }, mode=0o600)


# ------------------------------------------------------------- notifications --
def urgency_for(kind):
    """kind -> (urgency notify-send, expire-time ms). Kind lạ: normal."""
    if kind == "approval":
        return "critical", 0          # persistent: không tự hết hạn
    if kind in ("manual", "decision"):
        return "normal", 15000
    if kind in ("info", "test"):
        return "low", 5000
    return "normal", 15000


def sanitize_text(text, max_chars, fallback=""):
    if not isinstance(text, str):
        text = "" if text is None else str(text)
    cleaned = "".join(ch if (ord(ch) >= 0x20 and ord(ch) != 0x7F) else " " for ch in text)
    cleaned = " ".join(cleaned.split())[:max_chars].strip()
    return cleaned or fallback


def show_notification(kind, title, body, runner=subprocess.run, which=shutil.which):
    """Hiện thông báo GNOME qua notify-send. True nếu notify-send chạy ok.

    Thiếu notify-send / lỗi: log stderr và trả False — caller vẫn ACK
    (alert đã tới máy; không ACK sẽ làm replay hiện lại mãi).
    """
    urgency, expire_ms = urgency_for(kind)
    title = sanitize_text(title, 120, KIND_TITLES.get(kind, "[CẦN ANH] Muse"))
    body = sanitize_text(body, 500, "Mở Muse để xem việc đang chờ.")
    notify_send = which("notify-send")
    if not notify_send:
        log("notify-send not found (install libnotify-bin); notification not shown",
            sys.stderr)
        return False
    icon = "dialog-warning" if kind == "approval" else "dialog-information"
    args = [
        notify_send,
        f"--app-name={APP_NAME}",
        f"--urgency={urgency}",
        f"--expire-time={expire_ms}",
        f"--icon={icon}",
        "--", title, body,
    ]
    try:
        result = runner(args, timeout=5, stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL, check=False)
    except (OSError, subprocess.TimeoutExpired) as exc:
        log(f"notify-send failed ({type(exc).__name__}); notification not shown",
            sys.stderr)
        return False
    if result.returncode != 0:
        log(f"notify-send exited {result.returncode}; notification may not be shown",
            sys.stderr)
        return False
    return True


# ------------------------------------------------------------------- backoff --
def backoff_delay(attempt, rand_value=None):
    """Exponential backoff 1s -> trần 60s, jitter 50–100% của mức trần đó."""
    attempt = max(0, int(attempt))
    base = min(BACKOFF_CAP_SECONDS, BACKOFF_BASE_SECONDS * (2 ** min(attempt, 30)))
    fraction = random.random() if rand_value is None else min(1.0, max(0.0, rand_value))
    return base * (0.5 + 0.5 * fraction)


# ------------------------------------------------------------ websocket codec --
class ProtocolError(Exception):
    """Peer vi phạm RFC 6455."""


class HubError(ConnectionError):
    """Lỗi kết nối/handshake với hub."""


class AuthError(HubError):
    """Hub trả 401: APP_TOKEN sai."""


class ConnectionClosed(HubError):
    def __init__(self, code=1006, reason=""):
        super().__init__(f"websocket closed by peer (code {code})")
        self.code = code
        self.reason = reason


Frame = namedtuple("Frame", ["fin", "opcode", "payload", "masked"])


def compute_accept(key):
    """Sec-WebSocket-Accept từ Sec-WebSocket-Key (RFC 6455 §1.3)."""
    digest = hashlib.sha1((key + WS_GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


def encode_frame(opcode, payload=b"", fin=True, mask=True, mask_key=None):
    """Encode một frame. Client BẮT BUỘC mask (RFC 6455 §5.3) — mặc định mask.

    ``mask=False`` chỉ để test giả lập frame phía server.
    """
    if opcode not in _KNOWN_OPCODES:
        raise ValueError(f"unknown opcode {opcode}")
    payload = bytes(payload)
    if opcode >= 0x8:
        if not fin:
            raise ValueError("control frames must not be fragmented")
        if len(payload) > 125:
            raise ValueError("control frame payload longer than 125 bytes")
    header = bytearray()
    header.append((0x80 if fin else 0x00) | opcode)
    mask_bit = 0x80 if mask else 0x00
    length = len(payload)
    if length < 126:
        header.append(mask_bit | length)
    elif length <= 0xFFFF:
        header.append(mask_bit | 126)
        header += struct.pack("!H", length)
    else:
        header.append(mask_bit | 127)
        header += struct.pack("!Q", length)
    if not mask:
        return bytes(header) + payload
    if mask_key is None:
        mask_key = os.urandom(4)
    if len(mask_key) != 4:
        raise ValueError("mask_key must be 4 bytes")
    masked = bytes(b ^ mask_key[i % 4] for i, b in enumerate(payload))
    return bytes(header) + bytes(mask_key) + masked


def _parse_one(buffer):
    """Parse một frame từ đầu buffer; None nếu chưa đủ byte.

    Codec chấp nhận cả frame có mask (để test round-trip frame client);
    tầng kết nối tự từ chối frame server có mask theo RFC 6455 §5.1.
    """
    if len(buffer) < 2:
        return None
    b0, b1 = buffer[0], buffer[1]
    fin = bool(b0 & 0x80)
    rsv = b0 & 0x70
    opcode = b0 & 0x0F
    masked = bool(b1 & 0x80)
    length = b1 & 0x7F
    offset = 2
    if rsv:
        raise ProtocolError("RSV bits set but no extension negotiated")
    if opcode not in _KNOWN_OPCODES:
        raise ProtocolError(f"unknown opcode {opcode}")
    if opcode >= 0x8 and not fin:
        raise ProtocolError("fragmented control frame")
    if length == 126:
        if len(buffer) < offset + 2:
            return None
        length = struct.unpack("!H", buffer[offset:offset + 2])[0]
        offset += 2
    elif length == 127:
        if len(buffer) < offset + 8:
            return None
        length = struct.unpack("!Q", buffer[offset:offset + 8])[0]
        offset += 8
        if length & (1 << 63):
            raise ProtocolError("64-bit length with MSB set")
    if opcode >= 0x8 and length > 125:
        raise ProtocolError("control frame payload longer than 125 bytes")
    if length > MAX_FRAME_PAYLOAD:
        raise ProtocolError(f"frame payload too large ({length} bytes)")
    mask_key = None
    if masked:
        if len(buffer) < offset + 4:
            return None
        mask_key = bytes(buffer[offset:offset + 4])
        offset += 4
    if len(buffer) < offset + length:
        return None
    payload = bytes(buffer[offset:offset + length])
    if masked:
        payload = bytes(b ^ mask_key[i % 4] for i, b in enumerate(payload))
    return Frame(fin=fin, opcode=opcode, payload=payload, masked=masked), offset + length


def decode_frame(data):
    """Decode đúng một frame: (frame, phần còn lại) hoặc None nếu thiếu byte."""
    parsed = _parse_one(bytes(data))
    if parsed is None:
        return None
    frame, consumed = parsed
    return frame, bytes(data[consumed:])


class FrameDecoder:
    """Parser tăng dần: feed() byte tuỳ ý, nhận list Frame hoàn chỉnh."""

    def __init__(self):
        self._buffer = bytearray()

    def feed(self, data):
        self._buffer += data
        frames = []
        while True:
            parsed = _parse_one(self._buffer)
            if parsed is None:
                break
            frame, consumed = parsed
            del self._buffer[:consumed]
            frames.append(frame)
        return frames


class MessageReassembler:
    """Ghép message phân mảnh (RFC 6455 §5.4); control frame đi qua ngay."""

    def __init__(self, max_bytes=MAX_MESSAGE_BYTES):
        self.max_bytes = max_bytes
        self._opcode = None
        self._parts = bytearray()

    def feed(self, frame):
        """Trả list (opcode, payload) message/control đã hoàn chỉnh."""
        if frame.opcode >= 0x8:
            return [(frame.opcode, frame.payload)]
        if frame.opcode == OP_CONTINUATION:
            if self._opcode is None:
                raise ProtocolError("continuation frame without a started message")
            self._parts += frame.payload
            if len(self._parts) > self.max_bytes:
                raise ProtocolError("reassembled message too large")
            if not frame.fin:
                return []
            message = (self._opcode, bytes(self._parts))
            self._opcode, self._parts = None, bytearray()
            return [message]
        # OP_TEXT / OP_BINARY
        if self._opcode is not None:
            raise ProtocolError("new data frame while fragmented message incomplete")
        if len(frame.payload) > self.max_bytes:
            raise ProtocolError("message too large")
        if frame.fin:
            return [(frame.opcode, frame.payload)]
        self._opcode = frame.opcode
        self._parts = bytearray(frame.payload)
        return []


# ------------------------------------------------------------------ hub http --
class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise RuntimeError("redirect refused, verify the hub URL")


def post_ack_fallback(config, payload, timeout=5.0):
    """POST /ack khi gửi ACK qua websocket thất bại. True nếu hub nhận."""
    body = dict(payload)
    body["channel"] = "websocket"  # recordAck phía worker bắt buộc field này
    request = urllib.request.Request(
        config.hub_url + "/ack",
        data=json.dumps(body).encode("utf-8"),
        method="POST",
        headers={
            "Authorization": f"Bearer {config.app_token}",
            "Content-Type": "application/json",
            "User-Agent": f"muse-action-hub-desktop/{VERSION}",
        },
    )
    try:
        opener = urllib.request.build_opener(_NoRedirect())
        with opener.open(request, timeout=timeout) as response:
            return 200 <= response.status < 300
    except urllib.error.HTTPError as exc:
        log(f"ack fallback POST /ack HTTP {exc.code}", sys.stderr)
    except (urllib.error.URLError, TimeoutError, OSError, RuntimeError) as exc:
        log(f"ack fallback POST /ack failed ({type(exc).__name__})", sys.stderr)
    return False


def handle_alert(alert, seen_store, device, ack_sender, notifier=show_notification):
    """Xử lý một alert: dedupe -> hiện thông báo -> ghi seen -> ACK.

    Thứ tự hiện-trước-ghi-seen: crash giữa chừng thì replay hiện lại
    (trùng một banner) thay vì mất alert. Alert trùng vẫn ACK lại —
    ACK đầu có thể đã mất khi rớt kết nối — nhưng không hiện lại và
    không gửi latencyMs (số đo lần hiện đầu mới có nghĩa).
    ``ack_sender(payload)`` có thể raise ConnectionError nếu socket chết
    (nó tự lo fallback POST /ack trước khi raise).
    Trả True nếu alert mới, False nếu trùng/không hợp lệ.
    """
    alert_id = alert.get("id")
    if not isinstance(alert_id, str) or not ID_PATTERN.match(alert_id):
        log("ignoring alert with invalid id", sys.stderr)
        return False
    kind = alert.get("kind") if isinstance(alert.get("kind"), str) else "info"
    ts = alert.get("ts") if isinstance(alert.get("ts"), (int, float)) else 0
    is_new = alert_id not in seen_store
    if is_new:
        notifier(kind, alert.get("title"), alert.get("body"))
    try:
        seen_store.record(alert_id, ts)
    except OSError as exc:
        log(f"cannot persist seen store ({type(exc).__name__}); "
            "replay may re-show this alert", sys.stderr)
    shown_at = int(time.time() * 1000)
    payload = {"type": "ack", "id": alert_id, "device": device, "shownAt": shown_at}
    if is_new and ts:
        latency = shown_at - int(ts)
        if 0 <= latency <= 24 * 3600 * 1000:
            payload["latencyMs"] = latency
    log(f"alert id={alert_id} kind={kind} "
        f"{'shown' if is_new else 'duplicate, not re-shown'}; acking")
    ack_sender(payload)
    return is_new


# -------------------------------------------------------------------- client --
def hub_ws_target(config):
    """(host, port, path, use_tls, host_header) cho kết nối /ws."""
    parsed = urllib.parse.urlparse(config.hub_url)
    use_tls = parsed.scheme == "https"
    host = parsed.hostname
    port = parsed.port or (443 if use_tls else 80)
    path = parsed.path.rstrip("/") + "/ws"
    host_header = f"[{host}]" if ":" in host else host
    if parsed.port:
        host_header = f"{host_header}:{parsed.port}"
    return host, port, path, use_tls, host_header


def websocket_handshake(sock, host_header, path, app_token):
    """HTTP upgrade; verify 101 + Sec-WebSocket-Accept. Trả byte thừa sau header.

    Byte thừa (frame hub gửi dính ngay sau header) phải đưa vào FrameDecoder,
    không được bỏ.
    """
    key = base64.b64encode(os.urandom(16)).decode("ascii")
    request = (
        f"GET {path} HTTP/1.1\r\n"
        f"Host: {host_header}\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\n"
        "Sec-WebSocket-Version: 13\r\n"
        f"Authorization: Bearer {app_token}\r\n"
        f"User-Agent: muse-action-hub-desktop/{VERSION}\r\n"
        "\r\n"
    )
    sock.sendall(request.encode("ascii"))
    buffer = bytearray()
    while b"\r\n\r\n" not in buffer:
        if len(buffer) > MAX_HANDSHAKE_BYTES:
            raise HubError("handshake response too large")
        chunk = sock.recv(4096)
        if not chunk:
            raise HubError("hub closed connection during handshake")
        buffer += chunk
    head, leftover = bytes(buffer).split(b"\r\n\r\n", 1)
    lines = head.decode("iso-8859-1").split("\r\n")
    status_parts = lines[0].split(" ", 2)
    try:
        status = int(status_parts[1])
    except (IndexError, ValueError):
        raise HubError("malformed handshake response") from None
    if status == 401:
        raise AuthError("hub rejected APP_TOKEN (HTTP 401); "
                        "check --setup uses APP_TOKEN, not RELAY_TOKEN")
    if status != 101:
        raise HubError(f"handshake failed with HTTP {status}")
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            name, value = line.split(":", 1)
            headers[name.strip().lower()] = (
                headers.get(name.strip().lower(), "") + "," + value.strip()
            ).strip(",")
    if "websocket" not in headers.get("upgrade", "").lower():
        raise HubError("handshake response missing Upgrade: websocket")
    if "upgrade" not in headers.get("connection", "").lower():
        raise HubError("handshake response missing Connection: Upgrade")
    if headers.get("sec-websocket-accept", "") != compute_accept(key):
        raise HubError("Sec-WebSocket-Accept mismatch; refusing connection")
    return leftover


class ActionHubClient:
    """Vòng kết nối một luồng: recv timeout ngắn để lo ping/deadline/signal.

    Mọi lần gửi (hello, __ping, pong, ACK, close) đều từ luồng này nên
    không cần lock quanh socket. notify-send/POST fallback chặn tối đa
    ~5 giây, không đáng kể so với chu kỳ ping 120 giây.
    """

    def __init__(self, seen_store, notifier=show_notification,
                 ping_interval=PING_INTERVAL_SECONDS,
                 pong_timeout=PONG_TIMEOUT_SECONDS,
                 connect_timeout=CONNECT_TIMEOUT_SECONDS,
                 stop_event=None):
        self.seen_store = seen_store
        self.notifier = notifier
        self.ping_interval = ping_interval
        self.pong_timeout = pong_timeout
        self.connect_timeout = connect_timeout
        self.stop_event = stop_event or threading.Event()
        self.last_connection_hello_ok = False

    # -- gửi ---------------------------------------------------------------
    @staticmethod
    def _send_frame(sock, opcode, payload=b""):
        sock.sendall(encode_frame(opcode, payload))

    def _send_text(self, sock, text):
        self._send_frame(sock, OP_TEXT, text.encode("utf-8"))

    def _send_json(self, sock, obj):
        self._send_text(sock, json.dumps(obj))

    def _ack_sender(self, sock, config):
        def send(payload):
            try:
                self._send_json(sock, payload)
            except OSError:
                # Socket đã chết: ACK qua HTTP rồi buộc reconnect.
                ok = post_ack_fallback(config, payload)
                raise ConnectionError(
                    "websocket send failed; ack fallback "
                    + ("succeeded" if ok else "also failed")) from None
        return send

    # -- một kết nối ---------------------------------------------------------
    def connect_once(self, config):
        """Nối, hello, phục vụ tới khi rớt/stop. Raise HubError/OSError nếu rớt."""
        self.last_connection_hello_ok = False
        host, port, path, use_tls, host_header = hub_ws_target(config)
        log(f"connecting to {config.hub_url} as device {config.device!r}")
        raw_sock = socket.create_connection((host, port), timeout=self.connect_timeout)
        sock = raw_sock
        try:
            raw_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            if use_tls:
                context = ssl.create_default_context()
                sock = context.wrap_socket(raw_sock, server_hostname=host)
            sock.settimeout(self.connect_timeout)
            leftover = websocket_handshake(sock, host_header, path, config.app_token)
            self._send_json(sock, {
                "type": "hello",
                "device": config.device,
                "deviceId": config.device_id,
                "since": self.seen_store.last_alert_ts,
            })
            self._serve(sock, config, leftover)
        finally:
            try:
                sock.close()
            except OSError:
                pass
            if sock is not raw_sock:
                try:
                    raw_sock.close()
                except OSError:
                    pass

    def _serve(self, sock, config, leftover):
        decoder = FrameDecoder()
        reassembler = MessageReassembler()
        pending = decoder.feed(leftover)
        now = time.monotonic()
        next_ping = now + self.ping_interval
        ping_deadline = None
        sock.settimeout(0.5)
        while not self.stop_event.is_set():
            while pending:
                frame = pending.pop(0)
                if frame.masked:
                    # RFC 6455 §5.1: server MUST NOT mask.
                    raise ProtocolError("server sent a masked frame")
                if ping_deadline is not None:
                    # Bất kỳ frame nào tới sau __ping cũng chứng minh
                    # đường truyền còn sống (kể cả alert thay cho __pong).
                    ping_deadline = None
                for opcode, payload in reassembler.feed(frame):
                    self._handle_message(sock, config, opcode, payload)
            now = time.monotonic()
            if ping_deadline is not None and now > ping_deadline:
                raise HubError(
                    f"no pong within {self.pong_timeout:.0f}s; reconnecting")
            # Không gửi ping mới khi đang chờ pong: deadline tính từ ping
            # chưa được trả lời đầu tiên, nếu không timeout không bao giờ
            # nổ khi ping_interval < pong_timeout.
            if now >= next_ping and ping_deadline is None:
                self._send_text(sock, "__ping")
                ping_deadline = now + self.pong_timeout
                next_ping = now + self.ping_interval
            # Ngủ tối đa 0.5s (để phản ứng signal), nhưng thức đúng hạn
            # ping/pong thay vì trễ thêm một vòng timeout.
            if ping_deadline is not None:
                wake_in = min(0.5, max(0.05, ping_deadline - now))
            else:
                wake_in = min(0.5, max(0.05, next_ping - now))
            sock.settimeout(wake_in)
            try:
                chunk = sock.recv(65536)
            except (socket.timeout, TimeoutError):
                continue
            except (ssl.SSLError, OSError) as exc:
                raise HubError(f"recv failed ({type(exc).__name__})") from None
            if not chunk:
                raise HubError("hub closed the connection")
            pending.extend(decoder.feed(chunk))
        # Stop có chủ đích: chào close 1000 best-effort rồi thoát sạch.
        try:
            self._send_frame(sock, OP_CLOSE, struct.pack("!H", 1000))
        except OSError:
            pass
        log("stopped")

    def _handle_message(self, sock, config, opcode, payload):
        if opcode == OP_PING:
            self._send_frame(sock, OP_PONG, payload)
            return
        if opcode == OP_PONG:
            return  # liveness đã ghi nhận ở vòng recv
        if opcode == OP_CLOSE:
            code = 1005
            reason = ""
            if len(payload) >= 2:
                code = struct.unpack("!H", payload[:2])[0]
                reason = sanitize_text(payload[2:].decode("utf-8", "replace"), 120)
            try:
                self._send_frame(sock, OP_CLOSE, struct.pack("!H", 1000))
            except OSError:
                pass
            raise ConnectionClosed(code, reason)
        if opcode == OP_BINARY:
            log("ignoring binary websocket message", sys.stderr)
            return
        # OP_TEXT
        try:
            text = payload.decode("utf-8")
        except UnicodeDecodeError:
            raise ProtocolError("text message is not valid UTF-8") from None
        if text == "__pong":
            return
        if text == "__ping":
            self._send_text(sock, "__pong")
            return
        try:
            message = json.loads(text)
        except json.JSONDecodeError:
            log("ignoring non-JSON websocket message", sys.stderr)
            return
        if not isinstance(message, dict):
            log("ignoring non-object websocket message", sys.stderr)
            return
        msg_type = message.get("type")
        if msg_type == "hello-ok":
            self.last_connection_hello_ok = True
            log(f"connected; hub will replay {message.get('replayCount', 0)} alert(s)")
        elif msg_type == "alert":
            handle_alert(message, self.seen_store, config.device,
                         self._ack_sender(sock, config), self.notifier)
        elif msg_type == "ack-ok":
            log(f"ack confirmed id={sanitize_text(message.get('id'), 128)}")
        elif msg_type == "ack-error":
            log(f"ack rejected id={sanitize_text(message.get('id'), 128)}: "
                f"{sanitize_text(message.get('error'), 120)}", sys.stderr)
        elif msg_type == "pong":
            pass
        else:
            log(f"ignoring websocket message type={sanitize_text(msg_type, 40)!r}",
                sys.stderr)

    # -- vòng reconnect --------------------------------------------------------
    def run(self, config_loader):
        """Chạy tới khi stop_event set. Config nạp lại mỗi lần nối.

        Nạp lại config giúp sửa token trong file là tự hồi phục sau tối đa
        một chu kỳ backoff, không cần restart service. Backoff reset chỉ
        sau hello-ok (nối TCP/handshake suông chưa đủ).
        """
        attempt = 0
        while not self.stop_event.is_set():
            self.last_connection_hello_ok = False
            try:
                config = config_loader()
                self.connect_once(config)
                if self.stop_event.is_set():
                    break
                log("connection ended; will reconnect", sys.stderr)
            except (HubError, ProtocolError, OSError, ValueError) as exc:
                log(f"connection error: {exc}", sys.stderr)
            except Exception as exc:  # chuông không được chết vì một lỗi lạ
                log(f"unexpected error ({type(exc).__name__}: "
                    f"{sanitize_text(str(exc), 200)}); will reconnect", sys.stderr)
            if self.last_connection_hello_ok:
                attempt = 0
            delay = backoff_delay(attempt)
            attempt += 1
            if self.stop_event.is_set():
                break
            log(f"reconnecting in {delay:.1f}s")
            self.stop_event.wait(delay)
        return 0


# ----------------------------------------------------------------------- main --
def acquire_instance_lock(state_dir):
    """Một instance duy nhất: hai client cùng deviceId sẽ đá nhau khỏi hub.

    Trả file object giữ lock (phải giữ sống), hoặc None nếu đã có instance.
    """
    _ensure_private_dir(Path(state_dir))
    lock_path = Path(state_dir) / "client.lock"
    handle = open(lock_path, "a+")
    try:
        fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        handle.close()
        return None
    return handle


def build_parser():
    parser = argparse.ArgumentParser(
        description="GNOME desktop client cho Muse ACTION hub "
                    "(websocket + notify-send, chỉ thư viện chuẩn Python).")
    parser.add_argument("--setup", action="store_true",
                        help="nhập hub URL/tên thiết bị/APP_TOKEN (getpass) rồi lưu config 600")
    parser.add_argument("--check-config", action="store_true",
                        help="kiểm tra config; chỉ báo token có/không, không in giá trị")
    parser.add_argument("--test-notify", choices=KINDS, metavar="KIND",
                        help="hiện một thông báo local để test GNOME (không cần hub/config)")
    parser.add_argument("--config", default="",
                        help="đường dẫn config (mặc định ~/.config/action-hub/config.json)")
    parser.add_argument("--state-dir", default="",
                        help="thư mục state dedupe (mặc định ~/.local/state/action-hub)")
    parser.add_argument("--version", action="version", version=f"%(prog)s {VERSION}")
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    config_path = Path(args.config or os.environ.get("ACTION_HUB_CONFIG")
                       or default_config_path())
    state_dir = Path(args.state_dir or os.environ.get("ACTION_HUB_STATE_DIR")
                     or default_state_dir())

    if args.test_notify:
        kind = args.test_notify
        shown = show_notification(
            kind, KIND_TITLES[kind],
            f"Test local thông báo {kind} từ Action Hub desktop client.")
        if shown:
            print(f"Đã gửi thông báo test kind={kind} qua notify-send.")
            return 0
        print("Không hiện được thông báo (xem lỗi ở trên).", file=sys.stderr)
        return 1
    if args.setup:
        return setup_config(config_path)
    if args.check_config:
        return check_config(config_path)

    stop_event = threading.Event()

    def on_signal(signum, _frame):
        if stop_event.is_set():
            raise SystemExit(128 + signum)
        log(f"received signal {signum}; shutting down")
        stop_event.set()

    signal.signal(signal.SIGTERM, on_signal)
    signal.signal(signal.SIGINT, on_signal)

    lock = acquire_instance_lock(state_dir)
    if lock is None:
        log("another action-hub desktop client is already running; exiting",
            sys.stderr)
        return 1
    log(f"action-hub desktop client {VERSION} starting "
        f"(config {config_path}, state {state_dir})")
    client = ActionHubClient(SeenStore(state_dir), stop_event=stop_event)
    try:
        return client.run(lambda: load_config(config_path))
    finally:
        lock.close()


if __name__ == "__main__":
    raise SystemExit(main())
