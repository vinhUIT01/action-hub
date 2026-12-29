# Action Hub PWA · 2026-12-29

- Worker only. Existing relay token, device, opt-out keys and SW ACK cache retained.
- IndexedDB stores the latest 200 alert IDs, bodies, kinds, timestamps and read flags on this browser profile. Clearing the saved relay credential leaves history intact. Clear site data to remove all local state.
- Optional foreground WebSocket uses a tab-local app credential. The browser offers action-v1 and auth.<base64url> in Sec-WebSocket-Protocol. Treat this header as sensitive and redact it from logs. Only action-v1 is echoed. Bearer and legacy query auth remain supported.
- Replay starts from zero on page load and uses the latest persisted socket timestamp on reconnect within that page. ACK timing measures send to ack-ok.
- Run `node worker/test.mjs`. Chromium smoke test with simulated socket and fixture alerts passed for ordering, dedupe, read persistence, ACK, offline and reconnect. [Desktop](demo-1200.png) · [Mobile](demo-390.png)
- Pending environment checks include a real Cloudflare upgrade handshake and background push on installed devices. No deployment or credential changes.
