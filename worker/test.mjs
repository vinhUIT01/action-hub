// Tests cho ACTION hub worker — Node thuần, không dependency.
// Chạy: node worker/test.mjs   (từ ~/workspace/action-hub)
// Lưu ý: Durable Object Hub (hibernation WebSocket) không chạy được trong
// Node; ở đây stub HUB theo đúng shape binding để test fan-out phía worker.
import assert from "node:assert/strict";
import worker, {
  Hub, b64uToBytes, bytesToB64u, encryptPayload, isAllowedPushEndpoint,
  recordAck, sendPush, timingSafeEqual, validateAlert,
} from "./worker.js";

// --- RFC 8291 section 5 / Appendix A known-answer vector ---
const uaPublic = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcx" +
  "aOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4";
const asPublic = "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml" +
  "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8";
const asRaw = b64uToBytes(asPublic);
const ephemeralKeyPair = {
  publicKey: await crypto.subtle.importKey(
    "raw", asRaw, { name: "ECDH", namedCurve: "P-256" }, true, [],
  ),
  privateKey: await crypto.subtle.importKey(
    "jwk",
    {
      kty: "EC", crv: "P-256",
      x: bytesToB64u(asRaw.slice(1, 33)),
      y: bytesToB64u(asRaw.slice(33, 65)),
      d: "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw",
      ext: true,
    },
    { name: "ECDH", namedCurve: "P-256" }, false, ["deriveBits"],
  ),
};
const encrypted = await encryptPayload(
  "When I grow up, I want to be a watermelon",
  { endpoint: "https://push.example.net/push/test", keys: { p256dh: uaPublic, auth: "BTBZMqHH6r4Tts7J_aSIgg" } },
  { ephemeralKeyPair, salt: b64uToBytes("DGv6ra1nlYgDCS1FRnbzlw") },
);
assert.equal(
  bytesToB64u(encrypted),
  "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml" +
  "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT" +
  "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
);
assert.equal(encrypted.length, 144);

// --- Endpoint allowlist chặn SSRF-shaped subscription ---
assert.equal(isAllowedPushEndpoint("https://fcm.googleapis.com/fcm/send/x"), true);
assert.equal(isAllowedPushEndpoint("https://updates.push.services.mozilla.com/wpush/v2/x"), true);
assert.equal(isAllowedPushEndpoint("https://web.push.apple.com/x"), true);
assert.equal(isAllowedPushEndpoint("https://abc.notify.windows.com/x"), true);
assert.equal(isAllowedPushEndpoint("https://example.com/push"), false);
assert.equal(isAllowedPushEndpoint("http://fcm.googleapis.com/fcm/send/x"), false);

// --- timingSafeEqual ---
assert.equal(await timingSafeEqual("abc", "abc"), true);
assert.equal(await timingSafeEqual("abc", "abd"), false);
assert.equal(await timingSafeEqual("abc", "abcd"), false);
assert.equal(await timingSafeEqual("", ""), false);
assert.equal(await timingSafeEqual("abc", ""), false);

// --- validateAlert ---
assert.ok(validateAlert({ kind: "approval", message: "x" }).id); // tự sinh id
assert.equal(validateAlert({ kind: "approval", message: "x", id: "my-id-1" }).id, "my-id-1");
assert.ok(validateAlert({ kind: "bogus", message: "x" }).error);
assert.ok(validateAlert({ kind: "info", message: "   " }).error);
assert.ok(validateAlert({ kind: "info", message: "x".repeat(501) }).error);
assert.equal(validateAlert({ kind: "info", message: "x".repeat(500) }).error, undefined);
assert.ok(validateAlert({ kind: "info", message: "x", click: "http://example.com" }).error);
assert.ok(validateAlert({ kind: "info", message: "x", click: "https://example.com/?a=1" }).error);
assert.ok(validateAlert({ kind: "info", message: "x", id: "bad id!" }).error);

// --- VAPID: sendPush ký + mã hoá, verify chữ ký ---
const vapidPair = await crypto.subtle.generateKey(
  { name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"],
);
const vapidPublicRaw = new Uint8Array(await crypto.subtle.exportKey("raw", vapidPair.publicKey));
const vapidPrivateJwk = await crypto.subtle.exportKey("jwk", vapidPair.privateKey);
const baseEnv = {
  VAPID_PUBLIC_KEY: bytesToB64u(vapidPublicRaw),
  VAPID_PRIVATE_KEY: vapidPrivateJwk.d,
  VAPID_SUBJECT: "mailto:action@example.invalid",
  RELAY_TOKEN: "relay-test-token",
  APP_TOKEN: "app-test-token",
};
let captured;
const pushResult = await sendPush(
  { endpoint: "https://fcm.googleapis.com/fcm/send/test", keys: { p256dh: uaPublic, auth: "BTBZMqHH6r4Tts7J_aSIgg" } },
  { title: "[TEST]", body: "hello", urgency: "high", ttl: 300 },
  baseEnv,
  async (url, init) => { captured = { url, init }; return new Response(null, { status: 201 }); },
);
assert.deepEqual(pushResult, { status: 201, ok: true });
assert.equal(captured.init.headers.Urgency, "high");
assert.equal(captured.init.headers.TTL, "300");
assert.equal(captured.init.headers["Content-Encoding"], "aes128gcm");
const jwt = captured.init.headers.Authorization.match(/^vapid t=([^,]+),/)[1];
const [jwtHeader, jwtPayload, jwtSignature] = jwt.split(".");
assert.deepEqual(JSON.parse(new TextDecoder().decode(b64uToBytes(jwtHeader))), { typ: "JWT", alg: "ES256" });
const claims = JSON.parse(new TextDecoder().decode(b64uToBytes(jwtPayload)));
assert.equal(claims.aud, "https://fcm.googleapis.com");
assert.equal(claims.sub, baseEnv.VAPID_SUBJECT);
assert.equal(await crypto.subtle.verify(
  { name: "ECDSA", hash: "SHA-256" },
  vapidPair.publicKey,
  b64uToBytes(jwtSignature),
  new TextEncoder().encode(`${jwtHeader}.${jwtPayload}`),
), true);

// --- Fake KV + fake DO stub + fake push fetch ---
function fakeKv() {
  const map = new Map();
  const ttls = new Map();
  return {
    map, ttls,
    async put(k, v, opts) { map.set(k, v); if (opts?.expirationTtl) ttls.set(k, opts.expirationTtl); },
    async get(k) { return map.has(k) ? map.get(k) : null; },
    async delete(k) { map.delete(k); },
    async list({ prefix, cursor }) {
      const keys = [...map.keys()].filter((k) => k.startsWith(prefix)).map((name) => ({ name }));
      return { keys, list_complete: true, cursor: undefined };
    },
  };
}
const kv = fakeKv();
let doBroadcasts = [];
let doBehavior = { clients: 1, sent: 1, queued: true };
const fakeHub = {
  idFromName(name) { assert.equal(name, "main"); return name; },
  get() {
    return {
      async fetch(url, init) {
        assert.equal(url, "https://hub.internal/broadcast");
        doBroadcasts.push(JSON.parse(init.body));
        return Response.json({ ok: true, ...doBehavior });
      },
    };
  },
};
let pushCalls = [];
let pushStatus = 201;
const env = {
  ...baseEnv,
  SUBSCRIPTIONS: kv,
  HUB: fakeHub,
  __fetchPush: async (url, init) => {
    pushCalls.push({ url, init });
    return new Response(null, { status: pushStatus });
  },
};
function req(path, { method = "POST", token, body } = {}) {
  return new Request(`https://worker.example${path}`, {
    method,
    headers: {
      "content-type": "application/json",
      ...(token ? { authorization: `Bearer ${token}` } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
}
const subscription = {
  endpoint: "https://fcm.googleapis.com/fcm/send/test",
  keys: { p256dh: uaPublic, auth: "BTBZMqHH6r4Tts7J_aSIgg" },
};

// Auth failures
let res = await worker.fetch(req("/subscribe", { body: { subscription } }), env);
assert.equal(res.status, 401);
res = await worker.fetch(req("/subscribe", { token: "wrong", body: { subscription } }), env);
assert.equal(res.status, 401);
res = await worker.fetch(req("/alert", { token: "app-test-token", body: { kind: "test", message: "x" } }), env);
assert.equal(res.status, 401); // APP_TOKEN không gửi được alert

// Subscribe -> ackToken
res = await worker.fetch(req("/subscribe", { token: "relay-test-token", body: { subscription, label: "poco-web" } }), env);
assert.equal(res.status, 200);
const subData = await res.json();
assert.equal(subData.ok, true);
assert.ok(subData.id);
assert.ok(typeof subData.ackToken === "string" && subData.ackToken.length >= 32);
assert.equal([...kv.map.keys()].filter((k) => k.startsWith("sub:")).length, 1);
assert.equal([...kv.map.keys()].filter((k) => k.startsWith("ackidx:")).length, 1);

// Alert fan-out: id passthrough (dedupe), cả hai kênh, TTL/Urgency action kind
res = await worker.fetch(req("/alert", {
  token: "relay-test-token",
  body: { kind: "approval", message: "Cần duyệt deploy", id: "alert-001" },
}), env);
assert.equal(res.status, 200);
let data = await res.json();
assert.equal(data.ok, true);
assert.equal(data.id, "alert-001");
assert.equal(data.kind, "approval");
assert.deepEqual(data.channels.webpush, [{ id: subData.id, status: 201, ok: true }]);
assert.deepEqual(data.channels.websocket, { clients: 1, sent: 1, queued: true });
assert.equal(typeof data.ts, "number");
assert.equal(pushCalls.length, 1);
assert.equal(pushCalls[0].init.headers.TTL, "300");
assert.equal(pushCalls[0].init.headers.Urgency, "high");
assert.equal(doBroadcasts.length, 1);
assert.equal(doBroadcasts[0].id, "alert-001");
assert.equal(doBroadcasts[0].kind, "approval");
assert.equal(doBroadcasts[0].requireInteraction, true);
assert.ok(doBroadcasts[0].title.includes("DUYỆT"));

// Retry cùng id: id giữ nguyên để SW/app dedupe
res = await worker.fetch(req("/alert", {
  token: "relay-test-token",
  body: { kind: "approval", message: "Cần duyệt deploy", id: "alert-001" },
}), env);
assert.equal((await res.json()).id, "alert-001");
assert.equal(doBroadcasts[1].id, "alert-001");

// info kind: urgency normal, không requireInteraction
res = await worker.fetch(req("/alert", {
  token: "relay-test-token",
  body: { kind: "info", message: "Tin thường", id: "alert-info" },
}), env);
data = await res.json();
assert.equal(data.ok, true);
assert.equal(pushCalls.at(-1).init.headers.Urgency, "normal");
assert.equal(doBroadcasts.at(-1).requireInteraction, false);

// Invalid alert bị reject, không fan-out
const pushesBefore = pushCalls.length;
for (const bad of [
  { kind: "bogus", message: "x" },
  { kind: "manual", message: "x".repeat(501) },
  { kind: "manual", message: "" },
  { kind: "manual", message: "x", click: "https://example.com/?token=leak" },
]) {
  res = await worker.fetch(req("/alert", { token: "relay-test-token", body: bad }), env);
  assert.equal(res.status, 400, JSON.stringify(bad));
}
assert.equal(pushCalls.length, pushesBefore);

// Push fail nhưng DO queue (0 client) -> vẫn ok (replay khi app reconnect)
pushStatus = 500;
doBehavior = { clients: 0, sent: 0, queued: true };
res = await worker.fetch(req("/alert", {
  token: "relay-test-token",
  body: { kind: "manual", message: "x", id: "alert-queued" },
}), env);
assert.equal(res.status, 200);
data = await res.json();
assert.equal(data.ok, true);
assert.equal(data.channels.webpush[0].ok, false);
assert.equal(data.channels.websocket.queued, true);

// Cả hai kênh fail (không HUB, push 500) -> 502, ok=false
const envNoHub = { ...env, HUB: undefined };
res = await worker.fetch(req("/alert", {
  token: "relay-test-token",
  body: { kind: "manual", message: "x", id: "alert-fail" },
}), envNoHub);
assert.equal(res.status, 502);
assert.equal((await res.json()).ok, false);
pushStatus = 201;
doBehavior = { clients: 1, sent: 1, queued: true };

// Push 410 -> subscription + ack index bị xoá
pushStatus = 410;
res = await worker.fetch(req("/alert", {
  token: "relay-test-token",
  body: { kind: "test", message: "x", id: "alert-gone" },
}), env);
assert.equal(res.status, 200); // DO vẫn queue
assert.equal([...kv.map.keys()].filter((k) => k.startsWith("sub:")).length, 0);
assert.equal([...kv.map.keys()].filter((k) => k.startsWith("ackidx:")).length, 0);
pushStatus = 201;

// Subscribe lại để test ACK
res = await worker.fetch(req("/subscribe", { token: "relay-test-token", body: { subscription, label: "poco-web" } }), env);
const ackToken = (await res.json()).ackToken;

// ACK bằng ackToken (đường của service worker, không bearer)
res = await worker.fetch(req("/ack", {
  body: { id: "alert-001", channel: "webpush", device: "poco-web", shownAt: 123, ackToken },
}), env);
assert.equal(res.status, 200);
data = await res.json();
assert.equal(data.ok, true);
assert.equal(data.ack.device, "poco-web");
assert.ok(data.ack.receivedAt);
const ackKeys = [...kv.map.keys()].filter((k) => k.startsWith("ack:alert-001:webpush:"));
assert.equal(ackKeys.length, 1);
assert.equal(kv.ttls.get(ackKeys[0]), 7 * 24 * 3600);

// ACK sai ackToken / không auth -> 401
res = await worker.fetch(req("/ack", {
  body: { id: "alert-001", channel: "webpush", ackToken: "x".repeat(43) },
}), env);
assert.equal(res.status, 401);
res = await worker.fetch(req("/ack", { body: { id: "alert-001", channel: "webpush" } }), env);
assert.equal(res.status, 401);

// ACK bằng APP_TOKEN (companion app qua HTTP)
res = await worker.fetch(req("/ack", {
  token: "app-test-token",
  body: { id: "alert-001", channel: "websocket", device: "poco-app", shownAt: 456, latencyMs: 42 },
}), env);
assert.equal(res.status, 200);

// ACK channel sai -> 400
res = await worker.fetch(req("/ack", {
  token: "app-test-token",
  body: { id: "alert-001", channel: "sms", device: "x" },
}), env);
assert.equal(res.status, 400);

// GET /acks: chỉ RELAY_TOKEN
res = await worker.fetch(req("/acks?id=alert-001", { method: "GET", token: "app-test-token" }), env);
assert.equal(res.status, 401);
res = await worker.fetch(req("/acks?id=alert-001", { method: "GET", token: "relay-test-token" }), env);
assert.equal(res.status, 200);
data = await res.json();
assert.equal(data.acks.length, 2);
assert.deepEqual(data.acks.map((a) => a.channel).sort(), ["webpush", "websocket"]);

// Static routes
res = await worker.fetch(req("/health", { method: "GET" }), env);
data = await res.json();
assert.equal(data.ok, true);
assert.deepEqual(data.bindings, {
  SUBSCRIPTIONS: true, HUB: true, RELAY_TOKEN: true, APP_TOKEN: true,
  VAPID_PUBLIC_KEY: true, VAPID_PRIVATE_KEY: true, VAPID_SUBJECT: true,
});
res = await worker.fetch(req("/manifest.webmanifest", { method: "GET" }), env);
data = await res.json();
assert.equal(data.name, "Muse ACTION");
assert.equal(data.icons[0].src, "/icon.svg");
res = await worker.fetch(req("/icon.svg", { method: "GET" }), env);
assert.match(res.headers.get("content-type"), /image\/svg\+xml/);
res = await worker.fetch(req("/vapid-public-key", { method: "GET" }), env);
assert.equal((await res.json()).publicKey, baseEnv.VAPID_PUBLIC_KEY);
res = await worker.fetch(req("/", { method: "GET" }), env);
const indexHtml = await res.text();
assert.ok(indexHtml.includes("Bật thông báo"));
assert.ok(indexHtml.includes("ack-config"));
res = await worker.fetch(req("/sw.js", { method: "GET" }), env);
const sw = await res.text();
assert.ok(sw.includes("seen-ids.json")); // dedupe theo id
assert.ok(sw.includes("tag: id"));
assert.ok(sw.includes("renotify: true"));
assert.ok(sw.includes("'/ack'")); // ACK khi hiện
res = await worker.fetch(req("/nope", { method: "GET" }), env);
assert.equal(res.status, 404);

// PWA scripts must parse as served, including template literal escaping.
const pageScript = indexHtml.split("<script>")[1].split("</script>")[0];
new Function(pageScript);
new Function(sw);
assert.ok(sw.includes("remember(data, false)"));
assert.ok(pageScript.includes("museActionRelayToken"));
assert.ok(pageScript.includes("museActionDevice"));
assert.ok(pageScript.includes("museActionAutoSubscribe"));

// Upgrade with an existing opt-out must preserve credentials and device.
{
  const values = new Map([
    ["museActionRelayToken", crypto.randomUUID()],
    ["museActionDevice", "Demo"],
    ["museActionAutoSubscribe", "0"],
  ]);
  const fields = new Map();
  const document = { querySelector(selector) {
    if (!fields.has(selector)) fields.set(selector, { addEventListener() {} });
    return fields.get(selector);
  } };
  const init = pageScript.slice(0, pageScript.indexOf("const el ="));
  new Function("document", "localStorage", "sessionStorage", "Notification", "navigator", init)(
    document, { getItem: key => values.get(key) }, { removeItem() {} },
    { permission: "granted" }, { serviceWorker: {} },
  );
  assert.equal(fields.get("#token").value, values.get("museActionRelayToken"));
  assert.equal(fields.get("#device").value, "Demo");
  assert.equal(fields.get("#log").textContent.includes("đã tắt đăng ký"), true);
}

// Exercise the actual shared storage code against a minimal transaction stub.
{
  let stored = [];
  const db = {
    transaction() {
      const tx = { objectStore: () => ({
        get() {
          const request = { result: structuredClone(stored) };
          queueMicrotask(() => { request.onsuccess(); tx.oncomplete(); });
          return request;
        },
        put(items) { stored = structuredClone(items); },
      }) };
      return tx;
    },
  };
  const shared = pageScript.slice(0, pageScript.indexOf("var logEl"));
  const { remember, historyStore } = new Function("indexedDB", shared +
    "return {remember, historyStore};")({
    open() {
      const request = { result: db };
      queueMicrotask(() => request.onsuccess());
      return request;
    },
  });
  await remember({ id: "a", ts: 10 }, false);
  await historyStore(items => { items[0].read = true; });
  await remember({ id: "b", ts: 11 }, true);
  await remember({ id: "c", ts: 9 }, true);
  assert.deepEqual(stored.map(a => a.id), ["b", "a", "c"]);
  await remember({ id: "a", ts: 12 }, true);
  await remember({ id: "a", ts: 1 }, false);
  assert.deepEqual(stored.map(a => a.id), ["a", "b", "c"]);
  assert.equal(stored[0].read, true);
  await historyStore(items => {
    for (let ts = 13; ts <= 213; ts++) items.push({ id: String(ts), ts });
  });
  assert.equal(stored.length, 200);
  assert.equal(stored[0].ts, 213);
}

// Unsubscribe xoá cả sub lẫn ack index
res = await worker.fetch(req("/unsubscribe", {
  token: "relay-test-token",
  body: { endpoint: subscription.endpoint },
}), env);
assert.equal(res.status, 200);
assert.equal([...kv.map.keys()].filter((k) => k.startsWith("sub:")).length, 0);
assert.equal([...kv.map.keys()].filter((k) => k.startsWith("ackidx:")).length, 0);


// --- Neon review 16/12: endpoint allowlist hardening ---
assert.equal(isAllowedPushEndpoint("https://fcm.googleapis.com:443/fcm/send/x"), true);
assert.equal(isAllowedPushEndpoint("https://fcm.googleapis.com:8443/fcm/send/x"), false);
assert.equal(isAllowedPushEndpoint("https://user:pass@fcm.googleapis.com/x"), false);
assert.equal(isAllowedPushEndpoint("https://fcm.googleapis.com.evil.com/x"), false);
assert.equal(isAllowedPushEndpoint("https://evilnotify.windows.com/x"), false);
assert.equal(isAllowedPushEndpoint("https://notify.windows.com/x"), false);

// --- Neon review: ack record caps ---
{
  const store = new Map();
  const ackEnv = { SUBSCRIPTIONS: {
    async put(k, v) { store.set(k, v); },
    async get(k) { return store.get(k) ?? null; },
  }};
  const future = await recordAck(ackEnv, { id: "a1", channel: "websocket",
    device: "x".repeat(5000), shownAt: Date.now() + 3600_000, latencyMs: 1e12 });
  assert.equal(future.record.device.length, 120);
  assert.equal(future.record.shownAt, null);      // future beyond skew: dropped
  assert.equal(future.record.latencyMs, null);    // absurd latency: dropped
  assert.ok(JSON.stringify(future.record).length <= 1024);
  const okAck = await recordAck(ackEnv, { id: "a2", channel: "webpush",
    device: "Zen", shownAt: Date.now(), latencyMs: 250 });
  assert.equal(okAck.record.latencyMs, 250);
}

// --- Neon review: Hub DO unit (fake ctx) ---
{
  const storage = new Map();
  let autoPair = null;
  const sockets = [];
  const ctx = {
    storage: {
      async get(k) { return storage.get(k); },
      async put(k, v) { storage.set(k, v); },
      async delete(k) { storage.delete(k); },
      async setAlarm() {},
    },
    setWebSocketAutoResponse(pair) { autoPair = pair; },
    getWebSockets() { return sockets; },
    acceptWebSocket(ws) { sockets.push(ws); },
  };
  globalThis.WebSocketRequestResponsePair = class {
    constructor(request, response) { this.request = request; this.response = response; }
  };
  const hub = new Hub(ctx, { APP_TOKEN: "t", SUBSCRIPTIONS: {
    async put() {}, async get() { return null; },
  }});
  // Node returns 501 after successful authentication (no WebSocketPair).
  for (const [value, expected] of [["t", 501], ["wrong", 401]]) {
    const response = await hub.fetch(new Request("https://example.invalid/ws", {
      headers: {
        Upgrade: "websocket",
        "Sec-WebSocket-Protocol": "action-v1, auth." + bytesToB64u(new TextEncoder().encode(value)),
      },
    }));
    assert.equal(response.status, expected);
  }
  assert.equal(autoPair.request, "__ping");
  assert.equal(autoPair.response, "__pong");

  const now = Date.now();
  storage.set("recent", [
    { id: "old", kind: "test", ts: now - 60_000 },
    { id: "new", kind: "test", ts: now - 1_000 },
  ]);
  const mkWs = (deviceId) => ({
    sent: [], closedWith: null, attachment: deviceId ? { deviceId } : null,
    send(m) { this.sent.push(JSON.parse(m)); },
    close(code, reason) { this.closedWith = [code, reason]; },
    serializeAttachment(a) { this.attachment = a; },
    deserializeAttachment() { return this.attachment; },
  });
  const oldSock = mkWs("POCO");
  const newSock = mkWs(null);
  sockets.push(oldSock, newSock);
  await hub.webSocketMessage(newSock, JSON.stringify(
    { type: "hello", device: "POCO", deviceId: "POCO", since: now - 30_000 }));
  assert.deepEqual(oldSock.closedWith, [4000, "replaced by new connection"]);
  const replayed = newSock.sent.filter((m) => m.type === "alert");
  assert.equal(replayed.length, 1);               // since filter drops "old"
  assert.equal(replayed[0].id, "new");
  assert.equal(replayed[0].replay, true);
  assert.equal(newSock.sent[0].type, "hello-ok");

  // Feed the Hub the same millisecond values as the Worker, including a
  // clock rollback. Recreate it over the same storage to simulate wake-up.
  storage.clear();
  sockets.length = 0;
  const live = mkWs("observer");
  sockets.push(live);
  function broadcast(target, id, ts, body = id) {
    return target.fetch(new Request("https://hub.internal/broadcast", {
      method: "POST", body: JSON.stringify({ id, kind: "test", ts, body }),
    }));
  }
  async function replay(target, since) {
    const ws = mkWs(null);
    await target.webSocketMessage(ws, JSON.stringify({ type: "hello", since }));
    const [hello, ...alerts] = ws.sent;
    assert.equal(hello.type, "hello-ok");
    assert.equal(hello.replayCount, alerts.length);
    assert.ok(alerts.every(a => a.replay === true));
    return alerts;
  }
  await broadcast(hub, "first", now);
  const cursor = live.sent[0].ts;
  const awake = new Hub(ctx, {});
  await broadcast(awake, "second", now);
  assert.deepEqual((await replay(awake, cursor)).map(a => a.id), ["second"]);
  await broadcast(awake, "third", now - 1000);
  await broadcast(awake, "first", now + 1000, "retry");
  assert.deepEqual(live.sent.map(a => a.ts), [now, now + 1, now + 2, now]);
  const all = await replay(awake, 0);
  assert.deepEqual(all.map(a => a.body), ["retry", "second", "third"]);
  assert.deepEqual((await replay(awake, live.sent.at(-1).ts)).map(a => a.id),
    ["second", "third"]);
  assert.deepEqual(await replay(awake, now + 2), []);

  // Overlapping requests must neither overwrite one another nor send in
  // a different order from the queue, even during alarm cleanup.
  await Promise.all([broadcast(awake, "fourth", now), broadcast(awake, "fifth", now), awake.alarm()]);
  const burst = await replay(awake, now + 2);
  assert.deepEqual(burst.map(a => a.ts), [now + 3, now + 4]);
  assert.deepEqual(burst.map(a => a.id), live.sent.slice(-2).map(a => a.id));
  assert.deepEqual(burst.map(a => a.id).sort(), ["fifth", "fourth"]);

  // Pre-upgrade storage may be unsorted. Keep the original timestamps,
  // drop expired alerts, and continue from the largest retained cursor.
  storage.set("recent", [
    { id: "later", ts: now + 10 }, { id: "expired", ts: now - 3600001 },
    { id: "earlier", ts: now },
  ]);
  await broadcast(awake, "next", now);
  assert.deepEqual((await replay(awake, 0)).map(a => [a.id, a.ts]),
    [["earlier", now], ["later", now + 10], ["next", now + 11]]);

  // webSocketClose must never echo reserved codes
  const c1 = mkWs(null); await hub.webSocketClose(c1, 1006, "abnormal");
  assert.equal(c1.closedWith[0], 1000);
  const c2 = mkWs(null); await hub.webSocketClose(c2, 1001, "going away");
  assert.equal(c2.closedWith[0], 1001);
  delete globalThis.WebSocketRequestResponsePair;
}

console.log("action-hub worker tests: PASS (RFC8291 vector, VAPID verify, allowlist, auth, fanout+queue, ack/acks, dedupe id, validation, static, neon-review, replay ordering)");
