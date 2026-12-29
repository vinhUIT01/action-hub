// Muse ACTION hub — Cloudflare Worker (model-agnostic, plain HTTP JSON API).
//
// Một alert được fan-out song song tới:
//   (a) Web Push (RFC 8291 + VAPID RFC 8292) cho mọi subscription trong KV,
//   (b) Durable Object `Hub` broadcast qua WebSocket cho companion app,
//       đồng thời lưu 50 alert gần nhất (TTL 1h) để app reconnect nhận replay.
//
// Routes:
//   GET  /                      trang PWA đăng ký Web Push (tiếng Việt)
//   GET  /sw.js                 service worker (dedupe theo id, ACK khi hiện)
//   GET  /manifest.webmanifest  PWA manifest
//   GET  /icon.svg              icon
//   GET  /vapid-public-key      { publicKey }
//   GET  /health                { ok, ts, bindings: {…boolean} }
//   GET  /ws                    WebSocket companion app (auth APP_TOKEN, xem Hub)
//   POST /subscribe             Bearer RELAY_TOKEN; { subscription, label? }
//                               -> { ok, id, ackToken }
//   POST /unsubscribe           Bearer RELAY_TOKEN; { endpoint }
//   POST /alert                 Bearer RELAY_TOKEN; { kind, message, click?, id? }
//                               -> { ok, id, kind, channels:{webpush,websocket}, ts }
//   POST /ack                   Bearer APP_TOKEN|RELAY_TOKEN, hoặc { ackToken }
//                               (per-subscription, cấp lúc subscribe cho SW)
//                               { id, channel, device?, shownAt?, latencyMs? }
//   GET  /acks?id=<alert-id>    Bearer RELAY_TOKEN -> { ok, id, acks:[…] }
//
// Bindings/secrets (xem wrangler.toml.example):
//   vars:    VAPID_PUBLIC_KEY, VAPID_SUBJECT
//   secrets: VAPID_PRIVATE_KEY (base64url private scalar), RELAY_TOKEN, APP_TOKEN
//   KV:      SUBSCRIPTIONS
//   DO:      HUB -> class Hub
//
// Test hook: env.__fetchPush (function) thay fetch khi gửi push, chỉ để
// test trong Node stub mạng. Wrangler không set được function nên production
// không bao giờ có hook này; đừng thêm đường nào khác nạp nó từ request.

export const KINDS = {
  approval: { title: "[CẦN ANH DUYỆT] Muse", urgency: "high", ttl: 300, requireInteraction: true, vibrate: [300, 100, 300, 100, 300] },
  manual: { title: "[CẦN ANH LÀM] Muse", urgency: "high", ttl: 300, requireInteraction: true, vibrate: [200, 100, 200] },
  decision: { title: "[CẦN ANH CHỌN] Muse", urgency: "high", ttl: 300, requireInteraction: true, vibrate: [200, 100, 200, 100, 200] },
  test: { title: "[TEST] Muse ACTION", urgency: "high", ttl: 300, requireInteraction: false, vibrate: [100] },
  info: { title: "[INFO] Muse", urgency: "normal", ttl: 3600, requireInteraction: false, vibrate: [80] },
};
const ACTION_KINDS = new Set(["approval", "manual", "decision"]);
const ALLOWED_PUSH_HOSTS = new Set([
  "fcm.googleapis.com",
  "updates.push.services.mozilla.com",
  "web.push.apple.com",
]);
const ACK_TTL_SECONDS = 7 * 24 * 3600;
const RECENT_LIMIT = 50;
const RECENT_TTL_MS = 3600 * 1000;
const ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;
const enc = new TextEncoder();

// ---------------------------------------------------------------- crypto ---
export function b64uToBytes(s) {
  s = String(s).replace(/-/g, "+").replace(/_/g, "/");
  while (s.length % 4) s += "=";
  const bin = atob(s);
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}
export function bytesToB64u(bytes) {
  let bin = "";
  for (const b of new Uint8Array(bytes)) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}
function concat(...parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let off = 0;
  for (const p of parts) { out.set(p, off); off += p.length; }
  return out;
}
async function sha256Bytes(text) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(text)));
}
async function sha256Hex(text) {
  return [...await sha256Bytes(text)].map((b) => b.toString(16).padStart(2, "0")).join("");
}
// So sánh token không lộ độ dài/thời gian: hash cả hai rồi XOR từng byte.
export async function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || !a || !b) return false;
  const [ha, hb] = await Promise.all([sha256Bytes(a), sha256Bytes(b)]);
  let diff = 0;
  for (let i = 0; i < ha.length; i++) diff |= ha[i] ^ hb[i];
  return diff === 0;
}
function publicJwkParts(publicRaw) {
  if (publicRaw.length !== 65 || publicRaw[0] !== 4) throw new Error("VAPID public key must be a 65-byte uncompressed P-256 point");
  return { x: bytesToB64u(publicRaw.slice(1, 33)), y: bytesToB64u(publicRaw.slice(33, 65)) };
}
async function importVapidPrivate(env) {
  const publicRaw = b64uToBytes(env.VAPID_PUBLIC_KEY);
  const { x, y } = publicJwkParts(publicRaw);
  return crypto.subtle.importKey(
    "jwk",
    { kty: "EC", crv: "P-256", x, y, d: env.VAPID_PRIVATE_KEY, ext: true },
    { name: "ECDSA", namedCurve: "P-256" },
    false,
    ["sign"],
  );
}
export async function signVapidJwt({ audience, subject, privateKey, nowSeconds }) {
  const header = bytesToB64u(enc.encode(JSON.stringify({ typ: "JWT", alg: "ES256" })));
  const payload = bytesToB64u(enc.encode(JSON.stringify({
    aud: audience,
    exp: nowSeconds + 12 * 60 * 60,
    sub: subject,
  })));
  const signingInput = `${header}.${payload}`;
  const signature = await crypto.subtle.sign(
    { name: "ECDSA", hash: "SHA-256" },
    privateKey,
    enc.encode(signingInput),
  );
  return `${signingInput}.${bytesToB64u(signature)}`;
}
async function hkdf(ikm, salt, info, length) {
  const key = await crypto.subtle.importKey("raw", ikm, "HKDF", false, ["deriveBits"]);
  return new Uint8Array(await crypto.subtle.deriveBits(
    { name: "HKDF", hash: "SHA-256", salt, info },
    key,
    length * 8,
  ));
}
// RFC 8291 aes128gcm encryption (kế thừa prototype, đã qua known-answer vector).
export async function encryptPayload(plaintext, subscription, opts = {}) {
  const uaPublic = b64uToBytes(subscription.keys.p256dh);
  const authSecret = b64uToBytes(subscription.keys.auth);
  if (uaPublic.length !== 65 || uaPublic[0] !== 4) throw new Error("subscription p256dh is invalid");
  if (authSecret.length < 16) throw new Error("subscription auth secret is too short");

  const ephemeral = opts.ephemeralKeyPair || await crypto.subtle.generateKey(
    { name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"],
  );
  const asPublic = new Uint8Array(await crypto.subtle.exportKey("raw", ephemeral.publicKey));
  const uaKey = await crypto.subtle.importKey(
    "raw", uaPublic, { name: "ECDH", namedCurve: "P-256" }, false, [],
  );
  const ecdhSecret = new Uint8Array(await crypto.subtle.deriveBits(
    { name: "ECDH", public: uaKey }, ephemeral.privateKey, 256,
  ));
  const keyInfo = concat(enc.encode("WebPush: info\0"), uaPublic, asPublic);
  const ikm = await hkdf(ecdhSecret, authSecret, keyInfo, 32);
  const salt = opts.salt || crypto.getRandomValues(new Uint8Array(16));
  const cek = await hkdf(ikm, salt, enc.encode("Content-Encoding: aes128gcm\0"), 16);
  const nonce = await hkdf(ikm, salt, enc.encode("Content-Encoding: nonce\0"), 12);
  const aesKey = await crypto.subtle.importKey("raw", cek, "AES-GCM", false, ["encrypt"]);
  const record = concat(enc.encode(plaintext), new Uint8Array([2]));
  const ciphertext = new Uint8Array(await crypto.subtle.encrypt(
    { name: "AES-GCM", iv: nonce, tagLength: 128 }, aesKey, record,
  ));
  const rs = new Uint8Array(4);
  new DataView(rs.buffer).setUint32(0, 4096, false);
  return concat(salt, rs, new Uint8Array([asPublic.length]), asPublic, ciphertext);
}
export function isAllowedPushEndpoint(endpoint) {
  try {
    const u = new URL(endpoint);
    // https only, default port only (explicit :443 normalizes to ""),
    // no credentials. Host must match exactly, or be a true subdomain
    // (suffix WITH leading dot) of notify.windows.com — never a bare
    // suffix like evilnotify.windows.com or fcm.googleapis.com.evil.com.
    if (u.protocol !== "https:" || u.port !== "" || u.username || u.password) return false;
    return ALLOWED_PUSH_HOSTS.has(u.hostname)
      || u.hostname.endsWith(".notify.windows.com");
  } catch { return false; }
}
export async function sendPush(subscription, payload, env, fetchImpl) {
  if (!isAllowedPushEndpoint(subscription.endpoint)) throw new Error("push endpoint host is not allowed");
  const endpoint = new URL(subscription.endpoint);
  const privateKey = await importVapidPrivate(env);
  const jwt = await signVapidJwt({
    audience: endpoint.origin,
    subject: env.VAPID_SUBJECT,
    privateKey,
    nowSeconds: Math.floor(Date.now() / 1000),
  });
  const body = await encryptPayload(JSON.stringify(payload), subscription);
  const doFetch = fetchImpl || env.__fetchPush || fetch;
  const response = await doFetch(subscription.endpoint, {
    signal: AbortSignal.timeout(8000),
    method: "POST",
    headers: {
      Authorization: `vapid t=${jwt}, k=${env.VAPID_PUBLIC_KEY}`,
      "Content-Encoding": "aes128gcm",
      "Content-Type": "application/octet-stream",
      TTL: String(payload.ttl ?? 300),
      Urgency: payload.urgency || "high",
    },
    body,
  });
  return { status: response.status, ok: response.status >= 200 && response.status < 300 };
}

// ------------------------------------------------------------ validation ---
export function validateAlert(body) {
  if (!body || typeof body !== "object") return { error: "body must be a JSON object" };
  const spec = KINDS[body.kind];
  if (!spec) return { error: `kind must be one of ${Object.keys(KINDS).join("/")}` };
  const message = String(body.message ?? "").replace(/\s+/g, " ").trim();
  if (!message) return { error: "message is empty" };
  if (message.length > 500) return { error: "message longer than 500 chars" };
  let click = "https://muse.ai";
  if (body.click !== undefined && body.click !== null && body.click !== "") {
    try {
      const u = new URL(String(body.click));
      if (u.protocol !== "https:" || u.search || u.username || u.password) {
        return { error: "click must be an https URL with no query string" };
      }
      click = u.toString();
    } catch { return { error: "click must be an https URL with no query string" }; }
  }
  let id = body.id;
  if (id === undefined || id === null || id === "") id = crypto.randomUUID();
  if (typeof id !== "string" || !ID_PATTERN.test(id)) return { error: "id has invalid characters or length" };
  return { kind: body.kind, spec, message, click, id };
}
function validSubscription(sub) {
  try {
    return Boolean(sub) && typeof sub.endpoint === "string" && isAllowedPushEndpoint(sub.endpoint)
      && typeof sub.keys?.p256dh === "string" && typeof sub.keys?.auth === "string"
      && b64uToBytes(sub.keys.p256dh).length === 65
      && b64uToBytes(sub.keys.auth).length >= 16;
  } catch { return false; }
}

// ------------------------------------------------------------------ http ---
function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });
}
function bearerToken(request) {
  const header = request.headers.get("authorization") || "";
  return header.startsWith("Bearer ") ? header.slice(7).trim() : "";
}
async function authorized(request, expected) {
  return timingSafeEqual(bearerToken(request), expected || "");
}
async function readJson(request) {
  const text = await request.text();
  if (text.length > 16384) throw new Error("request too large");
  return JSON.parse(text || "{}");
}

// ------------------------------------------------------------------- ack ---
export async function recordAck(env, body) {
  const id = body?.id;
  const channel = body?.channel;
  if (typeof id !== "string" || !ID_PATTERN.test(id)) return { error: "id is required and must be a valid alert id" };
  if (channel !== "webpush" && channel !== "websocket") return { error: "channel must be webpush or websocket" };
  const device = String(body.device || "unknown").slice(0, 120);
  // Cap numeric fields: reject absurd/future values instead of storing
  // attacker-sized records (record size is bounded by construction).
  const now = Date.now();
  const shownAt = typeof body.shownAt === "number" && Number.isFinite(body.shownAt)
    && body.shownAt > 0 && body.shownAt <= now + 5 * 60_000 ? body.shownAt : null;
  const latencyMs = typeof body.latencyMs === "number" && Number.isFinite(body.latencyMs)
    && body.latencyMs >= 0 && body.latencyMs <= 24 * 3600_000 ? body.latencyMs : null;
  const record = {
    id,
    channel,
    device,
    shownAt,
    latencyMs,
    receivedAt: new Date().toISOString(),
  };
  if (JSON.stringify(record).length > 1024) return { error: "ack record too large" };
  const deviceHash = (await sha256Hex(device)).slice(0, 16);
  await env.SUBSCRIPTIONS.put(
    `ack:${id}:${channel}:${deviceHash}`,
    JSON.stringify(record),
    { expirationTtl: ACK_TTL_SECONDS },
  );
  return { record };
}
// ackToken của SW: tra index ackidx:<sha256(token)> -> sub key, rồi đối chiếu
// token lưu trong subscription record (timing-safe). Trả record hoặc null.
async function subscriptionForAckToken(env, ackToken) {
  if (typeof ackToken !== "string" || ackToken.length < 16) return null;
  const subKey = await env.SUBSCRIPTIONS.get(`ackidx:${await sha256Hex(ackToken)}`);
  if (!subKey) return null;
  const raw = await env.SUBSCRIPTIONS.get(subKey);
  if (!raw) return null;
  const record = JSON.parse(raw);
  if (!(await timingSafeEqual(ackToken, record.ackToken || ""))) return null;
  return { subKey, record };
}

// --------------------------------------------------------- Durable Object ---
// Hub giữ kết nối WebSocket của companion app bằng Hibernation API: DO có thể
// bị evict khỏi RAM khi idle mà socket vẫn sống, Cloudflare đánh thức DO khi
// có message. Ping/pong dùng auto-response để không đánh thức DO.
// Lưu ý: phần này không chạy được trong Node (không có WebSocketPair /
// ctx.acceptWebSocket) — test chỉ stub DO ở phía worker.
export class Hub {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.recentTail = Promise.resolve();
    // Client gửi đúng text frame "__ping" -> runtime tự trả "__pong",
    // DO không thức (hibernation). App Android dùng đường này; JSON
    // {"type":"ping"} vẫn được xử lý trong webSocketMessage cho client cũ.
    try {
      if (typeof WebSocketRequestResponsePair !== "undefined" && ctx.setWebSocketAutoResponse) {
        ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("__ping", "__pong"));
      }
    } catch { /* runtime cũ không có auto-response: bỏ qua */ }
  }

  // Keep read/modify/write and socket sends in one order. Never wait for
  // request bodies, external fetches or ACKs inside this queue.
  withRecent(operation) {
    const result = this.recentTail.then(operation);
    this.recentTail = result.then(() => {}, () => {});
    return result;
  }

  async recentAlerts() {
    const stored = (await this.ctx.storage.get("recent")) || [];
    const cutoff = Date.now() - RECENT_TTL_MS;
    // Older versions stored alerts in arrival order, even across clock skew.
    return stored.filter((a) => a.ts >= cutoff).sort((a, b) => a.ts - b.ts);
  }

  async fetch(request) {
    const url = new URL(request.url);

    // Nội bộ: chỉ worker gọi qua stub (không có route public nào forward
    // /broadcast), nên không cần auth ở đây.
    if (request.method === "POST" && url.pathname === "/broadcast") {
      const alert = await request.json();
      return this.withRecent(async () => {
        const recent = await this.recentAlerts();
        const index = recent.findIndex((a) => a.id === alert.id);
        if (index >= 0) {
          // A retry must not advance hello.since past other missed alerts.
          alert.ts = recent[index].ts;
          recent[index] = alert;
        } else {
          // The persisted maximum doubles as the replay sequence after wake.
          alert.ts = Math.max(alert.ts, (recent.at(-1)?.ts ?? 0) + 1);
          recent.push(alert);
        }
        await this.ctx.storage.put("recent", recent.slice(-RECENT_LIMIT));
        try { await this.ctx.storage.setAlarm(recent.at(-1).ts + RECENT_TTL_MS + 1); } catch { /* cleanup only */ }
        const message = JSON.stringify({ type: "alert", ...alert });
        let sent = 0;
        const sockets = this.ctx.getWebSockets();
        for (const ws of sockets) {
          try { ws.send(message); sent++; } catch { /* socket chết: runtime sẽ close */ }
        }
        // queued=true kể cả khi 0 client: alert đã nằm trong storage, app
        // reconnect trong 1h sẽ nhận replay. Đây là lý do /alert coi là ok.
        return json({ ok: true, clients: sockets.length, sent, queued: true });
      });
    }

    if (url.pathname === "/ws") {
      if (request.headers.get("upgrade") !== "websocket") {
        return json({ ok: false, error: "expected websocket upgrade" }, 426);
      }
      // Auth APP_TOKEN: ưu tiên header Authorization: Bearer (Android client
      // OkHttp set header được). ?token= chỉ là fallback cho client không set
      // được header (WebSocket API của trình duyệt) — token trên URL dễ lọt
      // vào log, nên companion app phải dùng header.
      const headerOk = await authorized(request, this.env.APP_TOKEN);
      const queryOk = !headerOk && await timingSafeEqual(url.searchParams.get("token") || "", this.env.APP_TOKEN || "");
      // Browser clients offer a credential separately. Echo only the public protocol.
      const offered = request.headers.get("Sec-WebSocket-Protocol") || "";
      const browser = /^action-v1, *auth\.([A-Za-z0-9_-]+)$/.exec(offered);
      const browserOk = browser && this.env.APP_TOKEN && await timingSafeEqual(
        browser[1], bytesToB64u(new TextEncoder().encode(this.env.APP_TOKEN)),
      );
      if (!headerOk && !queryOk && !browserOk) return json({ ok: false, error: "unauthorized" }, 401);
      if (typeof WebSocketPair === "undefined") {
        return json({ ok: false, error: "websocket not available in this runtime" }, 501);
      }
      const pair = new WebSocketPair();
      this.ctx.acceptWebSocket(pair[1]);
      return new Response(null, { status: 101, headers: browserOk ? { "Sec-WebSocket-Protocol": "action-v1" } : {}, webSocket: pair[0] });
    }

    return json({ ok: false, error: "not found" }, 404);
  }

  async webSocketMessage(ws, message) {
    let data;
    try { data = JSON.parse(typeof message === "string" ? message : new TextDecoder().decode(message)); }
    catch { return; }
    if (data.type === "ping") {
      try { ws.send(JSON.stringify({ type: "pong", ts: Date.now() })); } catch { /* ignore */ }
      return;
    }
    if (data.type === "hello") {
      const device = String(data.device || "unknown").slice(0, 120);
      const deviceId = String(data.deviceId || device).slice(0, 120);
      // Same device reconnecting: close its previous socket so a zombie
      // half-open connection cannot swallow broadcasts or double-ACK.
      for (const other of this.ctx.getWebSockets()) {
        if (other === ws) continue;
        try {
          if (other.deserializeAttachment()?.deviceId === deviceId) {
            other.close(4000, "replaced by new connection");
          }
        } catch { /* attachment unreadable: leave socket alone */ }
      }
      try { ws.serializeAttachment({ device, deviceId }); } catch { /* attachment optional */ }
      // Replay only what the client has not seen: hello.since is the
      // hub ts of its newest alert (dedupe client-side still applies).
      const since = typeof data.since === "number" && Number.isFinite(data.since) ? data.since : 0;
      return this.withRecent(async () => {
        const missed = (await this.recentAlerts()).filter((a) => a.ts > since);
        // Gửi từng alert với replay:true để client dùng chung một đường xử lý
        // (dedupe theo id phía client), sau hello-ok báo số lượng.
        try {
          ws.send(JSON.stringify({ type: "hello-ok", device, ts: Date.now(), replayCount: missed.length }));
          for (const alert of missed) ws.send(JSON.stringify({ type: "alert", ...alert, replay: true }));
        } catch { /* socket chết giữa chừng */ }
      });
    }
    if (data.type === "ack") {
      let device = data.device;
      if (!device) {
        try { device = ws.deserializeAttachment()?.device; } catch { /* ignore */ }
      }
      // DO có env nên ghi KV SUBSCRIPTIONS trực tiếp, cùng format với POST /ack.
      const result = await recordAck(this.env, {
        id: data.id,
        channel: "websocket",
        device: device || "unknown",
        shownAt: data.shownAt ?? null,
        latencyMs: data.latencyMs,
      });
      try {
        ws.send(JSON.stringify(result.error
          ? { type: "ack-error", id: data.id ?? null, error: result.error }
          : { type: "ack-ok", id: data.id }));
      } catch { /* ignore */ }
    }
  }

  async webSocketClose(ws, code, reason) {
    // 1005/1006/1015 are reserved "no status/abnormal" codes that must
    // never appear in a close frame; echo 1000 instead. Cap reason size.
    const safeCode = Number.isInteger(code) && code >= 1000 && code <= 4999
      && code !== 1005 && code !== 1006 && code !== 1015 ? code : 1000;
    try { ws.close(safeCode, String(reason || "").slice(0, 120)); } catch { /* đã đóng */ }
  }
  async webSocketError() { /* runtime tự đóng socket lỗi */ }

  async alarm() {
    return this.withRecent(async () => {
      const recent = await this.recentAlerts();
      if (recent.length) await this.ctx.storage.put("recent", recent);
      else await this.ctx.storage.delete("recent");
    });
  }
}

// ---------------------------------------------------------------- fan-out ---
async function webPushFanout(env, payload) {
  const listed = await env.SUBSCRIPTIONS.list({ prefix: "sub:" });
  // Song song + allSettled: một endpoint chậm/lỗi (timeout 8s trong
  // sendPush) không chặn hay làm hỏng kết quả các endpoint còn lại.
  const settled = await Promise.allSettled(listed.keys.map(async (key) => {
    const shortId = key.name.slice(4, 20);
    try {
      const record = JSON.parse(await env.SUBSCRIPTIONS.get(key.name));
      const result = await sendPush(record.subscription, payload, env);
      if (result.status === 404 || result.status === 410) {
        await env.SUBSCRIPTIONS.delete(key.name);
        if (record.ackToken) {
          await env.SUBSCRIPTIONS.delete(`ackidx:${await sha256Hex(record.ackToken)}`);
        }
      }
      return { id: shortId, status: result.status, ok: result.ok };
    } catch (error) {
      return { id: shortId, status: null, ok: false, error: String(error.message || error).slice(0, 120) };
    }
  }));
  return settled.map((r, i) => r.status === "fulfilled" ? r.value
    : { id: listed.keys[i].name.slice(4, 20), status: null, ok: false,
        error: String(r.reason?.message || r.reason).slice(0, 120) });
}

async function websocketBroadcast(env, alert) {
  if (!env.HUB) return { clients: 0, sent: 0, queued: false, error: "HUB binding missing" };
  try {
    const stub = env.HUB.get(env.HUB.idFromName("main"));
    const response = await stub.fetch("https://hub.internal/broadcast", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify(alert),
    });
    const data = await response.json();
    return { clients: data.clients ?? 0, sent: data.sent ?? 0, queued: Boolean(data.queued) };
  } catch (error) {
    return { clients: 0, sent: 0, queued: false, error: String(error.message || error).slice(0, 120) };
  }
}

async function handleAlert(request, env) {
  if (!(await authorized(request, env.RELAY_TOKEN))) return json({ ok: false, error: "unauthorized" }, 401);
  let body;
  try { body = await readJson(request); } catch { return json({ ok: false, error: "bad json" }, 400); }
  const valid = validateAlert(body);
  if (valid.error) return json({ ok: false, error: valid.error }, 400);
  const { kind, spec, message, click, id } = valid;
  const ts = Date.now();
  const alert = {
    id, kind, title: spec.title, body: message, url: click, ts,
    requireInteraction: spec.requireInteraction,
  };
  const pushPayload = {
    ...alert,
    tag: id, // SW dùng tag=id: cùng alert retry không nhân đôi notification
    urgency: spec.urgency,
    ttl: ACTION_KINDS.has(kind) ? 300 : spec.ttl,
    vibrate: spec.vibrate,
  };
  const [webpush, websocket] = await Promise.all([
    webPushFanout(env, pushPayload),
    websocketBroadcast(env, alert),
  ]);
  // ok khi có kênh nào nhận, hoặc alert đã queue trong DO chờ replay.
  const ok = webpush.some((r) => r.ok) || websocket.sent > 0 || websocket.queued;
  return json({ ok, id, kind, channels: { webpush, websocket }, ts }, ok ? 200 : 502);
}

async function handleAck(request, env) {
  let body;
  try { body = await readJson(request); } catch { return json({ ok: false, error: "bad json" }, 400); }
  const bearerOk = await authorized(request, env.APP_TOKEN) || await authorized(request, env.RELAY_TOKEN);
  if (!bearerOk) {
    // SW không có token dùng chung; nó giữ ackToken riêng của subscription
    // (page truyền qua postMessage lúc subscribe, SW lưu trong Cache).
    const sub = await subscriptionForAckToken(env, body.ackToken);
    if (!sub) return json({ ok: false, error: "unauthorized" }, 401);
    if (!body.device) body.device = sub.record.label || sub.subKey.slice(4, 20);
    if (body.channel === undefined) body.channel = "webpush";
  }
  const result = await recordAck(env, body);
  if (result.error) return json({ ok: false, error: result.error }, 400);
  return json({ ok: true, ack: result.record });
}

async function handleAcks(request, env, url) {
  if (!(await authorized(request, env.RELAY_TOKEN))) return json({ ok: false, error: "unauthorized" }, 401);
  const id = url.searchParams.get("id") || "";
  if (!ID_PATTERN.test(id)) return json({ ok: false, error: "id query param is required" }, 400);
  const acks = [];
  const ACK_MAX = 100; // 1 user, few devices: anything beyond is abuse/bug
  let cursor;
  do {
    const listed = await env.SUBSCRIPTIONS.list({ prefix: `ack:${id}:`, cursor });
    for (const key of listed.keys) {
      if (acks.length >= ACK_MAX) break;
      const raw = await env.SUBSCRIPTIONS.get(key.name);
      if (raw) { try { acks.push(JSON.parse(raw)); } catch { /* bỏ record hỏng */ } }
    }
    cursor = listed.list_complete || acks.length >= ACK_MAX ? undefined : listed.cursor;
  } while (cursor);
  acks.sort((a, b) => String(a.receivedAt).localeCompare(String(b.receivedAt)));
  return json({ ok: true, id, acks });
}

async function handleSubscribe(request, env) {
  if (!(await authorized(request, env.RELAY_TOKEN))) return json({ ok: false, error: "unauthorized" }, 401);
  let body;
  try { body = await readJson(request); } catch { return json({ ok: false, error: "bad json" }, 400); }
  if (!validSubscription(body.subscription)) return json({ ok: false, error: "invalid subscription" }, 400);
  const subKey = `sub:${await sha256Hex(body.subscription.endpoint)}`;
  // Subscribe lại cùng endpoint: xoay ackToken, xoá index cũ.
  const existingRaw = await env.SUBSCRIPTIONS.get(subKey);
  if (existingRaw) {
    try {
      const existing = JSON.parse(existingRaw);
      if (existing.ackToken) await env.SUBSCRIPTIONS.delete(`ackidx:${await sha256Hex(existing.ackToken)}`);
    } catch { /* record cũ hỏng: ghi đè */ }
  }
  const ackToken = bytesToB64u(crypto.getRandomValues(new Uint8Array(32)));
  await env.SUBSCRIPTIONS.put(subKey, JSON.stringify({
    subscription: body.subscription,
    label: String(body.label || "").slice(0, 120),
    ackToken,
    updatedAt: new Date().toISOString(),
  }));
  await env.SUBSCRIPTIONS.put(`ackidx:${await sha256Hex(ackToken)}`, subKey);
  return json({ ok: true, id: subKey.slice(4, 20), ackToken });
}

async function handleUnsubscribe(request, env) {
  if (!(await authorized(request, env.RELAY_TOKEN))) return json({ ok: false, error: "unauthorized" }, 401);
  let body;
  try { body = await readJson(request); } catch { return json({ ok: false, error: "bad json" }, 400); }
  if (typeof body.endpoint !== "string") return json({ ok: false, error: "endpoint required" }, 400);
  const subKey = `sub:${await sha256Hex(body.endpoint)}`;
  const raw = await env.SUBSCRIPTIONS.get(subKey);
  if (raw) {
    try {
      const record = JSON.parse(raw);
      if (record.ackToken) await env.SUBSCRIPTIONS.delete(`ackidx:${await sha256Hex(record.ackToken)}`);
    } catch { /* ignore */ }
  }
  await env.SUBSCRIPTIONS.delete(subKey);
  return json({ ok: true });
}

// ------------------------------------------------------------- PWA / SW ---
// SW dedupe theo data.id: seen-ids lưu trong Cache API (entry /seen-ids.json),
// ack config (ackToken + device) ở /ack-config.json, page gửi qua postMessage
// lúc subscribe. Không dùng IndexedDB cho việc nhỏ này.
const HISTORY = `
let database;
function historyStore(change) {
  if (!database) database = new Promise((resolve, reject) => {
    const request = indexedDB.open('action-history', 1);
    request.onupgradeneeded = () => request.result.createObjectStore('feed');
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  return database.then(db => new Promise((resolve, reject) => {
    const tx = db.transaction('feed', change ? 'readwrite' : 'readonly');
    const store = tx.objectStore('feed');
    const request = store.get('items');
    let items;
    request.onsuccess = () => {
      items = request.result || [];
      if (change) {
        change(items);
        items.sort((a,b) => b.ts - a.ts);
        items.splice(200);
        store.put(items, 'items');
      }
    };
    tx.oncomplete = () => resolve(items);
    tx.onabort = () => reject(tx.error);
  }));
}
function remember(alert, socket) {
  return historyStore(items => {
    const prior = items.find(item => item.id === alert.id);
    // Hub timestamps are monotonic. Prefer them over the push copy.
    if (prior) {
      if (socket) prior.ts = alert.ts;
      return;
    }
    const {id, kind, ts, body} = alert;
    items.unshift({id, kind, ts, body, read:false});
  });
}
`;

const SW = `
${HISTORY}
var CACHE = 'muse-action-v1';
var VIBRATE = {
  approval: [300, 100, 300, 100, 300],
  manual: [200, 100, 200],
  decision: [200, 100, 200, 100, 200],
  test: [100],
  info: [80]
};
function cacheGet(path) {
  return caches.open(CACHE).then(function (cache) { return cache.match(path); })
    .then(function (res) { return res ? res.json() : null; })
    .catch(function () { return null; });
}
function cachePut(path, value) {
  return caches.open(CACHE).then(function (cache) {
    return cache.put(path, new Response(JSON.stringify(value), {
      headers: { 'content-type': 'application/json' }
    }));
  });
}
self.addEventListener('message', function (event) {
  var data = event.data || {};
  if (data.type === 'ack-config' && data.ackToken) {
    event.waitUntil(cachePut('/ack-config.json', {
      ackToken: data.ackToken,
      subscriptionId: data.subscriptionId || null,
      device: data.device || 'web'
    }));
  }
});
self.addEventListener('push', function (event) {
  var data = {};
  try { data = event.data ? event.data.json() : {}; } catch (e) {}
  var id = data.id || ('no-id-' + Date.now());
  if (data.id && Number.isFinite(data.ts)) {
    event.waitUntil(remember(data, false).then(() => {
      if (typeof BroadcastChannel === 'function') {
        const updates = new BroadcastChannel('action-feed');
        updates.postMessage('refresh');
        updates.close();
      }
    }).catch(() => {}));
  }
  event.waitUntil(cacheGet('/seen-ids.json').then(function (seen) {
    seen = Array.isArray(seen) ? seen : [];
    if (seen.indexOf(id) !== -1) return null; // retry cùng id: không hiện lại
    seen.push(id);
    if (seen.length > 200) seen = seen.slice(seen.length - 200);
    return cachePut('/seen-ids.json', seen).then(function () {
      return self.registration.showNotification(data.title || '[CẦN ANH] Muse', {
        body: data.body || 'Mở Muse để xem việc đang chờ.',
        tag: id,
        renotify: true,
        requireInteraction: Boolean(data.requireInteraction),
        vibrate: data.vibrate || VIBRATE[data.kind] || [200, 100, 200],
        icon: '/icon.svg',
        data: { url: data.url || 'https://muse.ai', id: id, kind: data.kind || null }
      });
    }).then(function () {
      // ACK khi notification đã hiện; ackToken riêng của subscription này.
      return cacheGet('/ack-config.json').then(function (config) {
        if (!config || !config.ackToken) return null;
        return fetch('/ack', {
          method: 'POST',
          headers: { 'content-type': 'application/json' },
          body: JSON.stringify({
            id: id,
            channel: 'webpush',
            device: config.device || 'web',
            shownAt: Date.now(),
            ackToken: config.ackToken
          })
        }).catch(function () { return null; });
      });
    });
  }));
});
self.addEventListener('notificationclick', function (event) {
  event.notification.close();
  var url = (event.notification.data && event.notification.data.url) || 'https://muse.ai';
  event.waitUntil(clients.matchAll({ type: 'window', includeUncontrolled: true }).then(function (list) {
    for (var i = 0; i < list.length; i++) {
      if (list[i].url === url && 'focus' in list[i]) return list[i].focus();
    }
    return clients.openWindow(url);
  }));
});
`;

const INDEX = `<!doctype html><html lang="vi"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<link rel="manifest" href="/manifest.webmanifest">
<link rel="icon" href="/icon.svg">
<meta name="theme-color" content="#14253c">
<title>Action Hub</title>
<style>
*{box-sizing:border-box}
body{margin:0;background:#f2f5f8;color:#14253c;font:15px/1.5 system-ui,sans-serif}
main{width:min(1080px,92%);margin:auto;padding:26px 0}
header,.line,summary{display:flex;align-items:center;gap:12px;justify-content:space-between;flex-wrap:wrap}
h1,h2,p{margin:0}h1{font-size:23px;letter-spacing:-.9px}h2{font-size:19px}
img{vertical-align:middle;margin-right:10px;width:40px}
button,input{font:inherit;border:1px solid #d7dfe8;border-radius:10px;background:white;color:inherit;padding:10px 14px}
button,summary{cursor:pointer;font-weight:600}
button:hover,summary:hover{filter:brightness(.94);text-decoration:underline}
.primary{background:#2256ce;color:white;border-color:transparent}
section,details{background:white;border:1px solid #dfe5ed;border-radius:18px;padding:21px;box-shadow:0 3px 8px #132b5105}
#panel{margin:24px 0;background:radial-gradient(ellipse at right top,#264d73,transparent 70%),#14253c;color:white;border:0;padding:24px}
#state,.badge{font-size:13px;border-radius:8px;padding:4px 10px;background:#344961;color:white;font-weight:650}
#state:before{content:"● ";color:#ffbf43}#state[data-live=true]:before{color:#53edbf}
.metrics,.layout{display:grid;gap:20px;grid-template-columns:repeat(4,1fr)}
.metrics{border-top:1px solid #ffffff30;margin-top:20px;padding-top:18px;font-size:13px;color:#c4d4e7}
.metrics b{display:block;font-size:16px;color:white;margin-top:4px;font-variant-numeric:tabular-nums}
.layout{grid-template-columns:1fr 330px;align-items:start}
small,p,label,time,#log{font-size:13px;color:#586981}
p,label,#log:not(:empty){display:block;margin-top:14px;overflow-wrap:anywhere}
input{display:block;width:100%;margin:5px 0 14px;font-size:16px;color:#14253c}
aside{display:grid;gap:14px}summary{font-size:16px}summary:after{content:"+"}details[open] summary:after{content:"−"}
.link{color:#2256ce;font-size:13px;padding:8px 0;border:0}
h3{font-size:13px;color:#586981;margin:22px 0 0;background:#f3f6fa;padding:7px 12px;border-radius:8px}
.row{display:block;text-align:left;width:100%;border:0;border-bottom:1px solid #ebeff5;border-radius:0;padding:17px 8px;font-weight:400;overflow-wrap:anywhere}
.row:hover{background:#f7faff;text-decoration:none}
.row .line{margin-bottom:7px;gap:6px}
.unread{font-weight:600}.unread .line:before{content:"";width:8px;height:8px;background:#2256ce;border-radius:50%}
.badge{margin-right:auto;color:#46566a;background:#edf1f5}
.approval{color:#ad283e;background:#ffe6eb}.manual{color:#934500;background:#fff0ce}.decision{color:#6137aa;background:#eee7ff}.info{color:#086859;background:#dcf7ef}
.empty{text-align:center;padding:52px 10px}.empty img{display:block;margin:0 auto 16px}
@media(max-width:820px){.layout{grid-template-columns:1fr}.metrics{grid-template-columns:1fr 1fr;gap:14px}.metrics b{font-size:14px}section,details,#panel{padding:16px}main{padding:15px 0}#panel{margin:16px 0}time{font-size:12px}}
</style>
<body><main>
<header><h1><img src="/icon.svg" alt="">Action Hub</h1><button class="primary" id="test">Gửi test</button></header>
<section id="panel">
<div class="line"><h2>WebSocket</h2><span id="state" role="status">Chưa kết nối</span></div>
<div class="metrics">
<div>Kết nối gần nhất<b id="last">—</b></div><div>Thông báo gần nhất<b id="latest">—</b></div>
<div>Số lần kết nối lại<b id="tries">0</b></div><div>Phản hồi ACK<b id="ack">—</b></div>
</div></section>
<div class="layout"><section>
<div class="line"><h2>Thông báo</h2><button class="link" id="all">Đọc tất cả</button></div>
<small id="count"></small><div id="feed"></div>
</section>
<aside>
<details id="socketSettings"><summary>Kết nối WebSocket</summary>
<label>App token<input type="password" autocomplete="off" id="app"></label>
<button class="primary" id="connect">Kết nối</button>
<p>Chỉ dùng trong tab này. Web Push vẫn hoạt động độc lập khi đóng tab.</p></details>
<details open><summary>Web Push</summary>
<label>Tên thiết bị<input id="device" placeholder="Ví dụ: Điện thoại"></label>
<label>Relay token<input id="token" type="password" autocomplete="current-password"></label>
<div class="line"><button class="primary" id="subscribe">Bật thông báo</button><button id="unsubscribe">Tắt đăng ký</button></div>
<p>Token và tên thiết bị được lưu trong trình duyệt để tự đăng ký lại khi đã cấp quyền. Ai dùng hồ sơ này cũng có thể đọc token và lịch sử.</p>
<button class="link" id="clear-token">Xoá token đã lưu</button></details>
<div role="status" id="log"></div>
<details><summary>Cài đặt ứng dụng</summary><p>Android / Chrome → ⋮ → Cài đặt ứng dụng.</p><p>iPhone / iPad → Chia sẻ → Thêm vào màn hình chính. Mở từ biểu tượng đó để bật Web Push.</p></details>
</aside></div></main>
<script>
${HISTORY}
var logEl = document.querySelector('#log');
function log(m) { logEl.textContent = m + '\\n'; }
function token() { return document.querySelector('#token').value.trim(); }
function device() {
  return document.querySelector('#device').value.trim() || ('web-' + navigator.platform);
}
function b64u(s) {
  s = s.replace(/-/g, '+').replace(/_/g, '/');
  while (s.length % 4) s += '=';
  return Uint8Array.from(atob(s), function (c) { return c.charCodeAt(0); });
}
function registration() { return navigator.serviceWorker.register('/sw.js'); }
var TOKEN_KEY = 'museActionRelayToken';
var DEVICE_KEY = 'museActionDevice';
var AUTO_KEY = 'museActionAutoSubscribe';
function storageGet(key) {
  try { return localStorage.getItem(key) || ''; } catch (e) { return ''; }
}
function storageSet(key, value) {
  try {
    if (value) localStorage.setItem(key, value);
    else localStorage.removeItem(key);
  } catch (e) { /* private mode / storage bị chặn: trang vẫn dùng tay được */ }
}
// Lưu token + tên thiết bị vào localStorage của profile này (không phải
// sessionStorage như trước) để mở lại trang khỏi nhập lại. Ô token xoá
// trắng rồi rời ô cũng xoá bản đã lưu, tránh token cũ tự hiện lại.
function saveSaved() {
  storageSet(TOKEN_KEY, token());
  storageSet(DEVICE_KEY, document.querySelector('#device').value.trim());
}
// Prefill lúc load; nâng cấp token cũ trong sessionStorage (bản trước)
// sang localStorage để khỏi nhập lại một lần nữa, rồi xoá bản session.
var savedToken = storageGet(TOKEN_KEY);
if (!savedToken) {
  try { savedToken = sessionStorage.getItem('relayToken') || ''; } catch (e) {}
  if (savedToken) storageSet(TOKEN_KEY, savedToken);
}
try { sessionStorage.removeItem('relayToken'); } catch (e) {}
document.querySelector('#token').value = savedToken;
document.querySelector('#device').value = storageGet(DEVICE_KEY);
document.querySelector('#token').addEventListener('change', saveSaved);
document.querySelector('#device').addEventListener('change', saveSaved);
document.querySelector('#clear-token').onclick = function () {
  storageSet(TOKEN_KEY, '');
  storageSet(AUTO_KEY, '');
  try { sessionStorage.removeItem('relayToken'); } catch (e) {}
  document.querySelector('#token').value = '';
  log('Đã xoá token đã lưu khỏi trình duyệt này. Tên thiết bị vẫn được giữ.');
};
var subscribing = false;
// Dùng chung cho nút “Bật thông báo” và auto-resubscribe lúc load trang.
// auto=true: không bao giờ xin quyền (không có thao tác của người dùng),
// chỉ chạy khi quyền đã granted sẵn; guard subscribing chặn chạy trùng
// khi auto và cú bấm tay chồng nhau.
async function subscribeFlow(auto) {
  if (subscribing) { log('Đang đăng ký rồi, bỏ qua lần chạy trùng.'); return; }
  subscribing = true;
  try {
    if (!token()) throw new Error('Thiếu relay token');
    var reg = await registration();
    var permission = Notification.permission;
    if (permission !== 'granted') {
      if (auto) throw new Error('Quyền thông báo chưa granted (' + permission + '), không tự xin quyền');
      permission = await Notification.requestPermission();
    }
    if (permission !== 'granted') throw new Error('Quyền thông báo: ' + permission);
    var keyRes = await fetch('/vapid-public-key');
    var publicKey = (await keyRes.json()).publicKey;
    var sub = await reg.pushManager.getSubscription();
    if (!sub) {
      sub = await reg.pushManager.subscribe({
        userVisibleOnly: true,
        applicationServerKey: b64u(publicKey)
      });
    }
    var res = await fetch('/subscribe', {
      method: 'POST',
      headers: { 'content-type': 'application/json', authorization: 'Bearer ' + token() },
      body: JSON.stringify({ subscription: sub.toJSON(), label: device() })
    });
    var data = await res.json();
    if (!res.ok || !data.ackToken) throw new Error('Subscribe HTTP ' + res.status);
    // Truyền ackToken cho service worker để nó tự ACK khi notification hiện.
    var ready = await navigator.serviceWorker.ready;
    var target = ready.active || reg.active || navigator.serviceWorker.controller;
    if (target) {
      target.postMessage({
        type: 'ack-config',
        ackToken: data.ackToken,
        subscriptionId: data.id,
        device: device()
      });
    }
    saveSaved();
    storageSet(AUTO_KEY, '1');
    log((auto ? 'Tự động đăng ký lại' : 'Đã bật thông báo') +
      ' cho thiết bị này (id ' + data.id + '). Token đã lưu local cho lần sau.');
  } catch (e) {
    log((auto ? 'Lỗi tự động đăng ký lại: ' : 'Lỗi: ') + e.message);
  } finally { subscribing = false; }
}
document.querySelector('#subscribe').onclick = function () { subscribeFlow(false); };
// Auto-resubscribe lúc mở trang: chỉ khi quyền đã granted và có token đã
// lưu (và chưa bấm Tắt đăng ký — AUTO_KEY='0' thì tôn trọng ý đó, token
// vẫn giữ). Quyền default/denied hoặc chưa có token: không làm gì tự
// động, không bật hộp xin quyền khi chưa có thao tác của người dùng.
if (savedToken && typeof Notification !== 'undefined' && 'serviceWorker' in navigator) {
  if (Notification.permission === 'granted' && storageGet(AUTO_KEY) !== '0') {
    log('Có token đã lưu và quyền thông báo đã granted: tự đăng ký lại…');
    subscribeFlow(true);
  } else if (Notification.permission !== 'granted') {
    log('Có token đã lưu nhưng quyền thông báo đang là ' + Notification.permission +
      ': bấm “Bật thông báo” để cấp quyền (trang không tự xin quyền).');
  } else {
    log('Có token đã lưu nhưng thiết bị này đã tắt đăng ký trước đó: bấm “Bật thông báo” nếu muốn bật lại.');
  }
}
document.querySelector('#unsubscribe').onclick = async function () {
  try {
    var reg = await registration();
    var sub = await reg.pushManager.getSubscription();
    if (sub) {
      await fetch('/unsubscribe', {
        method: 'POST',
        headers: { 'content-type': 'application/json', authorization: 'Bearer ' + token() },
        body: JSON.stringify({ endpoint: sub.endpoint })
      });
      await sub.unsubscribe();
    }
    // Giữ token đã lưu để bật lại nhanh, nhưng tắt auto-resubscribe:
    // không thì mở lại trang là đăng ký tự sống lại, trái ý vừa tắt.
    // Chỉ nút “Xoá token đã lưu” mới xoá token.
    storageSet(AUTO_KEY, '0');
    log('Đã tắt đăng ký trên thiết bị này. Token đã lưu vẫn giữ (trang sẽ không tự đăng ký lại cho tới khi bấm “Bật thông báo”); bấm “Xoá token đã lưu” nếu muốn xoá hẳn.');
  } catch (e) { log('Lỗi: ' + e.message); }
};
document.querySelector('#test').onclick = async function () {
  try {
    var res = await fetch('/alert', {
      method: 'POST',
      headers: { 'content-type': 'application/json', authorization: 'Bearer ' + token() },
      body: JSON.stringify({ kind: 'test', message: 'Test chuông Muse ACTION từ trang đăng ký.' })
    });
    log(res.ok ? 'Đã gửi thông báo thử.' : 'Gửi thử thất bại · HTTP ' + res.status);
  } catch (e) { log('Lỗi: ' + e.message); }
};
const el = id => document.getElementById(id);
const day = ts => new Date(ts).toLocaleDateString('vi-VN');
const clock = ts => new Date(ts).toLocaleTimeString('vi-VN',{hour12:false});
const stamp = ts => clock(ts) + ' · ' + day(ts);
function relative(ts) {
  const mins = Math.floor((Date.now()-ts)/60000);
  if (mins < 1) return 'Vừa xong';
  if (mins < 60) return mins + ' phút trước';
  if (mins < 1440) return Math.floor(mins/60) + ' giờ trước';
  return Math.floor(mins/1440) + ' ngày trước';
}
function element(tag, text, style) {
  const node = document.createElement(tag);
  node.textContent = text;
  if (style) node.className = style;
  return node;
}
function render(items) {
  const feed = el('feed');
  const focus = document.activeElement.dataset.alert;
  const unread = items.filter(a => !a.read).length;
  el('count').textContent = unread + ' chưa đọc · Mới nhất trước · Lưu tối đa 200 trên máy';
  el('all').disabled = !unread;
  el('latest').textContent = items.length ? stamp(items[0].ts) : '—';
  feed.replaceChildren();
  if (!items.length) feed.innerHTML = '<div class="empty"><img src="/icon.svg" alt=""><b>Chưa có thông báo</b><p>Bật Web Push hoặc kết nối WebSocket để nhận chuông.</p></div>';
  let group;
  for (const a of items) {
    if (day(a.ts) !== group) {
      group = day(a.ts);
      feed.append(element('h3',(group === day(Date.now()) ? 'Hôm nay · ' : '') + group));
    }
    const row = element('button','','row' + (a.read ? '' : ' unread'));
    row.dataset.alert = a.id;
    const line = element('span','','line');
    const time = element('time', relative(a.ts) + ' · ' + clock(a.ts));
    time.dateTime = new Date(a.ts).toISOString();
    line.append(element('span',a.kind,'badge ' + a.kind),time);
    row.append(line,document.createTextNode(a.body));
    row.setAttribute('aria-pressed', String(a.read));
    row.title = a.read ? 'Đánh dấu chưa đọc' : 'Đánh dấu đã đọc';
    row.onclick = () => refresh(list => {
      const item = list.find(x => x.id === a.id);
      if (item) item.read = !a.read;
    });
    feed.append(row);
    if (focus === a.id) row.focus({preventScroll:true});
  }
}
const updates = typeof BroadcastChannel === 'function' && new BroadcastChannel('action-feed');
function storageError() { log('Không truy cập được lịch sử trên máy.'); }
function refresh(change) {
  historyStore(change).then(items => {
    render(items);
    if (change && updates) updates.postMessage('refresh');
  }).catch(storageError);
}
if (updates) updates.onmessage = () => refresh();
el('all').onclick = () => refresh(items => items.forEach(a => a.read = true));
document.addEventListener('visibilitychange', () => { if (!document.hidden) refresh(); });
setInterval(() => { if (!document.hidden) refresh(); },30000);
refresh();

let socket, credential, retry, heartbeat, deadline, failures = 0, since = 0;
const deviceId = 'web-' + crypto.randomUUID();
function statusText(value, live=false) {
  el('state').textContent = value;
  el('state').dataset.live = live;
}
function stopSocket() {
  clearTimeout(retry);
  clearTimeout(deadline);
  clearInterval(heartbeat);
  const old = socket;
  socket = null;
  if (old) old.close();
}
function reconnect() {
  stopSocket();
  if (!credential || !navigator.onLine) {
    statusText(navigator.onLine ? 'Chưa kết nối' : 'Ngoại tuyến');
    return;
  }
  const delay = Math.min(30, 2 ** failures++);
  statusText('Kết nối lại lúc ' + clock(Date.now()+delay*1000));
  retry = setTimeout(openSocket,delay*1000);
}
function openSocket() {
  if (!navigator.onLine) return reconnect();
  if (failures) el('tries').textContent = Number(el('tries').textContent)+1;
  statusText(failures ? 'Đang kết nối lại' : 'Đang kết nối');
  const url = new URL('/ws',location.href);
  url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const ws = socket = new WebSocket(url,['action-v1',credential]);
  const pending = new Map();
  deadline = setTimeout(reconnect,15000);
  ws.onclose = () => { if (ws === socket) reconnect(); };
  ws.onopen = () => {
    if (ws === socket) ws.send(JSON.stringify({type:'hello',device:device(),deviceId,since}));
  };
  ws.onmessage = async event => {
    if (socket !== ws) return;
    if (event.data === '__pong') { clearTimeout(deadline); return; }
    let a;
    try { a = JSON.parse(event.data); } catch { return; }
    if (a.type === 'hello-ok') {
      failures = 0;
      clearTimeout(deadline);
      statusText('Đã kết nối',true);
      el('last').textContent = stamp(Date.now());
      heartbeat = setInterval(() => {
        ws.send('__ping');
        deadline = setTimeout(reconnect,10000);
      },25000);
    } else if (a.type === 'alert') {
      try {
        render(await remember(a,true));
        if (updates) updates.postMessage('refresh');
      } catch { storageError(); return; }
      if (ws !== socket || ws.readyState !== 1) return;
      since = Math.max(since,a.ts);
      pending.set(a.id,performance.now());
      if (pending.size > 200) pending.delete(pending.keys().next().value);
      ws.send(JSON.stringify({type:'ack',id:a.id,shownAt:Date.now()}));
    } else if (a.type === 'ack-ok' && pending.has(a.id)) {
      el('ack').textContent = Math.round(performance.now()-pending.get(a.id)) + ' ms';
      pending.delete(a.id);
    }
  };
}
el('connect').onclick = () => {
  if (credential) {
    credential = null;
    reconnect();
    el('app').disabled = false;
    el('connect').textContent = 'Kết nối';
    return;
  }
  const value = el('app').value.trim();
  if (!value) return el('app').focus();
  credential = 'auth.' + btoa(String.fromCharCode(...new TextEncoder().encode(value))).replaceAll('=','').replaceAll('/','_').replaceAll('+','-');
  el('app').value = '';
  el('app').disabled = true;
  el('connect').textContent = 'Ngắt kết nối';
  failures = 0;
  openSocket();
};
window.addEventListener('offline',reconnect);
window.addEventListener('online',reconnect);
if (!navigator.onLine) reconnect();
</script></body></html>`;

const ICON_SVG = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100">
<rect width="100" height="100" rx="20" fill="#111111"/>
<path d="M50 18a6 6 0 0 1 6 6c10 3 16 12 16 24v10l6 10H22l6-10V48c0-12 6-21 16-24a6 6 0 0 1 6-6z" fill="#ffb300"/>
<circle cx="50" cy="78" r="7" fill="#ffb300"/>
</svg>`;

// ----------------------------------------------------------------- router ---
export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/") {
      return new Response(INDEX, { headers: { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" } });
    }
    if (request.method === "GET" && url.pathname === "/sw.js") {
      return new Response(SW, { headers: { "content-type": "text/javascript; charset=utf-8", "cache-control": "no-store" } });
    }
    if (request.method === "GET" && url.pathname === "/icon.svg") {
      return new Response(ICON_SVG, { headers: { "content-type": "image/svg+xml", "cache-control": "public, max-age=86400" } });
    }
    if (request.method === "GET" && url.pathname === "/manifest.webmanifest") {
      return json({
        name: "Muse ACTION",
        short_name: "Muse ACTION",
        start_url: "/",
        scope: "/",
        display: "standalone",
        background_color: "#111111",
        theme_color: "#111111",
        icons: [{ src: "/icon.svg", sizes: "any", type: "image/svg+xml", purpose: "any" }],
      });
    }
    if (request.method === "GET" && url.pathname === "/vapid-public-key") {
      return json({ publicKey: env.VAPID_PUBLIC_KEY || null });
    }
    if (request.method === "GET" && url.pathname === "/health") {
      return json({
        ok: true,
        ts: Date.now(),
        bindings: {
          SUBSCRIPTIONS: Boolean(env.SUBSCRIPTIONS),
          HUB: Boolean(env.HUB),
          RELAY_TOKEN: Boolean(env.RELAY_TOKEN),
          APP_TOKEN: Boolean(env.APP_TOKEN),
          VAPID_PUBLIC_KEY: Boolean(env.VAPID_PUBLIC_KEY),
          VAPID_PRIVATE_KEY: Boolean(env.VAPID_PRIVATE_KEY),
          VAPID_SUBJECT: Boolean(env.VAPID_SUBJECT),
        },
      });
    }
    if (url.pathname === "/ws") {
      if (!env.HUB) return json({ ok: false, error: "HUB binding missing" }, 503);
      const stub = env.HUB.get(env.HUB.idFromName("main"));
      return stub.fetch(request);
    }
    if (request.method === "GET" && url.pathname === "/acks") return handleAcks(request, env, url);
    if (request.method === "POST" && url.pathname === "/alert") return handleAlert(request, env);
    if (request.method === "POST" && url.pathname === "/ack") return handleAck(request, env);
    if (request.method === "POST" && url.pathname === "/subscribe") return handleSubscribe(request, env);
    if (request.method === "POST" && url.pathname === "/unsubscribe") return handleUnsubscribe(request, env);
    return json({ ok: false, error: "not found" }, 404);
  },
};
