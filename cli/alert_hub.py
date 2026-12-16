#!/usr/bin/env python3
"""Gửi ACTION alert tới Muse ACTION hub (Cloudflare Worker) qua HTTP JSON.

Model-agnostic: bất kỳ agent/script nào cũng gọi được CLI này, hoặc gọi
thẳng API của hub (xem ../worker/README.md). Chỉ dùng thư viện chuẩn Python.

Nguồn token (RELAY_TOKEN của hub), theo thứ tự ưu tiên:
  1. --vault          : Muse Secure Vault, connector placeholder
                        `custom.action-hub` (surrogate, token thật không
                        bao giờ xuất hiện trong tiến trình này).
  2. --token-env NAME : đọc token từ biến môi trường NAME (bring-your-own).
  3. env ACTION_HUB_TOKEN.

URL hub: --hub-url hoặc env ACTION_HUB_URL. Bắt buộc https, trừ localhost
(để test). Token không bao giờ được in ra. Retry dùng lại cùng alert id để
hub/service worker/app dedupe.
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

sys.path.insert(0, "/opt/muse/skills/custom-connector-setup/bin")

KINDS = ("approval", "manual", "decision", "test", "info")
MAX_MESSAGE_CHARS = 500
VAULT_CONNECTOR = "custom.action-hub"  # placeholder: đăng ký connector này khi deploy hub
LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1"}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise RuntimeError("redirect refused, verify the hub URL")


def validate(args):
    """Chuẩn hoá + kiểm tra input; trả payload dict. Raise ValueError nếu sai."""
    message = " ".join(args.message.split())
    if not message:
        raise ValueError("message is empty")
    if len(message) > MAX_MESSAGE_CHARS:
        raise ValueError(f"message too long: {len(message)} > {MAX_MESSAGE_CHARS} chars")
    click = urllib.parse.urlparse(args.click)
    if click.scheme != "https" or not click.netloc or click.query:
        raise ValueError("click URL must be https with no query string")
    return {
        "kind": args.kind,
        "message": message,
        "click": args.click,
        "id": args.id or str(uuid.uuid4()),
    }


def hub_endpoint(hub_url):
    parsed = urllib.parse.urlparse(hub_url or "")
    if not parsed.netloc or parsed.query:
        raise ValueError("hub URL must look like https://<host> with no query string")
    if parsed.scheme != "https" and not (
        parsed.scheme == "http" and parsed.hostname in LOCAL_HOSTS
    ):
        raise ValueError("hub URL must be https (http only allowed for localhost)")
    return hub_url.rstrip("/") + "/alert", parsed.hostname


def resolve_token(args):
    """Trả token từ env; None nếu dùng --vault (surrogate gắn lúc gửi)."""
    if args.vault:
        return None
    if args.token_env:
        token = os.environ.get(args.token_env, "").strip()
        if not token:
            raise ValueError(f"environment variable {args.token_env} is empty")
        return token
    token = os.environ.get("ACTION_HUB_TOKEN", "").strip()
    if not token:
        raise ValueError(
            "no token: set ACTION_HUB_TOKEN, pass --token-env NAME, or --vault"
        )
    return token


def send_once(endpoint, hostname, payload, token, use_vault, timeout):
    headers = {
        "Content-Type": "application/json",
        "User-Agent": "muse-action-hub-cli/1.0",
    }
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(
        endpoint,
        data=json.dumps(payload).encode("utf-8"),
        method="POST",
        headers=headers,
    )
    if use_vault:
        # Surrogate của Secure Vault: token thật chỉ được thay vào trên
        # egress đã duyệt tới đúng host của hub, không lộ ở đây.
        from dynamic_credentials import add_surrogate_to_request

        add_surrogate_to_request(request, VAULT_CONNECTOR, allowed_hosts=[hostname])
    with urllib.request.build_opener(NoRedirect()).open(request, timeout=timeout) as response:
        return response.status, json.loads(response.read().decode("utf-8"))


def safe_result(payload, server, attempts):
    """Chỉ in các trường an toàn từ response của hub, không bao giờ in token."""
    server = server if isinstance(server, dict) else {}
    return {
        "ok": bool(server.get("ok")),
        "id": server.get("id", payload["id"]),
        "kind": server.get("kind", payload["kind"]),
        "channels": server.get("channels"),
        "ts": server.get("ts"),
        "attempts": attempts,
    }


def run(args):
    payload = validate(args)
    hub_url = args.hub_url or os.environ.get("ACTION_HUB_URL", "").strip()
    if args.dry_run:
        print(json.dumps({
            "dry_run": True,
            "hub_url": hub_url or None,
            "payload": payload,
        }, ensure_ascii=False))
        return 0
    if not hub_url:
        raise ValueError("no hub URL: pass --hub-url or set ACTION_HUB_URL")
    endpoint, hostname = hub_endpoint(hub_url)
    token = resolve_token(args)

    last_error = None
    attempts = max(1, args.retries + 1)
    for attempt in range(1, attempts + 1):
        if attempt > 1:
            time.sleep(args.retry_delay * (2 ** (attempt - 2)))
        try:
            status, server = send_once(
                endpoint, hostname, payload, token, args.vault, args.timeout
            )
            result = safe_result(payload, server, attempt)
            print(json.dumps(result, ensure_ascii=False))
            return 0 if result["ok"] else 1
        except urllib.error.HTTPError as exc:
            detail = ""
            try:
                detail = str(json.loads(exc.read().decode("utf-8")).get("error", ""))[:120]
            except Exception:
                pass
            last_error = {
                "ok": False, "id": payload["id"], "kind": payload["kind"],
                "http_status": exc.code, "error": detail, "attempts": attempt,
            }
            # Chỉ retry lỗi tạm thời; 4xx (auth/validation) retry vô ích.
            if exc.code not in (429, 500, 502, 503, 504):
                break
        except (urllib.error.URLError, TimeoutError, RuntimeError) as exc:
            last_error = {
                "ok": False, "id": payload["id"], "kind": payload["kind"],
                "error": type(exc).__name__, "attempts": attempt,
            }
    print(json.dumps(last_error, ensure_ascii=False))
    return 1


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kind", choices=KINDS, default="manual")
    parser.add_argument("--message", required=True, help="short alert text, no secrets")
    parser.add_argument("--click", default="https://muse.ai")
    parser.add_argument("--id", default="",
                        help="alert id; mặc định tự sinh UUID, retry giữ nguyên id này")
    parser.add_argument("--hub-url", default="",
                        help="vd https://muse-action-hub.<account>.workers.dev "
                             "(hoặc env ACTION_HUB_URL)")
    parser.add_argument("--token-env", default="",
                        help="tên biến môi trường chứa RELAY_TOKEN (BYO mode)")
    parser.add_argument("--vault", action="store_true",
                        help=f"token từ Muse Secure Vault ({VAULT_CONNECTOR})")
    parser.add_argument("--dry-run", action="store_true",
                        help="in payload sẽ gửi, không gửi thật, không cần token")
    parser.add_argument("--timeout", type=float, default=15,
                        help="giây chờ mỗi lần gửi")
    parser.add_argument("--retries", type=int, default=2,
                        help="số lần retry thêm khi 429/5xx/lỗi mạng (cùng id)")
    parser.add_argument("--retry-delay", type=float, default=1.0,
                        help="giây chờ trước retry đầu, gấp đôi mỗi lần sau")
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    try:
        return run(args)
    except ValueError as exc:
        print(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
