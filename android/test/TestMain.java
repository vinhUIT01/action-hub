import app.actionhub.AlertHistory;
import app.actionhub.AlertTime;
import app.actionhub.BackoffPolicy;
import app.actionhub.DedupeStore;
import app.actionhub.HubUrl;
import app.actionhub.Json;
import app.actionhub.NotifyLevel;
import app.actionhub.PingPolicy;
import app.actionhub.WsClient;
import app.actionhub.WsFrame;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/** JVM unit tests for pure logic + WsClient loopback integration. Exit 1 on failure. */
public final class TestMain {
    private static int passed = 0;

    private static void check(String name, boolean cond) {
        if (!cond) {
            System.out.println("FAIL: " + name);
            System.exit(1);
        }
        passed++;
        System.out.println("ok: " + name);
    }

    private static void expectProtocolError(String name, byte[] bytes) {
        try {
            WsFrame.decode(new ByteArrayInputStream(bytes));
            check(name, false);
        } catch (WsFrame.ProtocolException e) {
            check(name, true);
        } catch (Exception e) {
            System.out.println("FAIL: " + name + " wrong exception " + e);
            System.exit(1);
        }
    }

    public static void main(String[] args) throws Exception {
        testFrameCodec();
        testReassembler();
        testHandshakeHelpers();
        testJson();
        testDedupe();
        testAlertTime();
        testAlertHistory();
        testBackoff();
        testHubUrl();
        testNotifyLevel();
        if (args.length >= 2) {
            testWsClientLoopback(args[0], args[1]);
        } else {
            System.out.println("skip: loopback integration (no test keystore arg)");
        }
        System.out.println("ALL " + passed + " TESTS PASSED");
    }

    private static void testAlertTime() {
        long now = Instant.parse("2026-12-31T17:00:01Z").toEpochMilli();
        long server = AlertTime.serverTime(now - 1000, now);
        java.util.Map<String, String> tray = new java.util.TreeMap<>();
        tray.put(AlertTime.sortKey(now - 2), NotifyLevel.defaultFor("approval").channelId);
        tray.put(AlertTime.sortKey(now), NotifyLevel.defaultFor("info").channelId);
        tray.put(AlertTime.sortKey(now - 1), NotifyLevel.defaultFor("manual").channelId);
        check("newest first across kinds with default channels",
                java.util.List.copyOf(tray.values()).equals(
                        java.util.List.of("level_silent", "level_popup", "level_loud")));
        check("sort keys retain lexical order across digit boundaries",
                AlertTime.sortKey(Long.MAX_VALUE - 9).compareTo(AlertTime.sortKey(Long.MAX_VALUE - 10)) < 0);
        check("event time uses server ms", AlertTime.eventTime(server, now) == now - 1000);
        check("since advances only to a higher server timestamp",
                AlertTime.nextSince(0, server) == server
                && AlertTime.nextSince(server, server - 1000) == server);
        for (Object bad : new Object[]{null, -1, 0, "bad", now / 1000, now + 0.5,
                now + 300001, Double.NaN, Long.MAX_VALUE}) {
            long invalid = AlertTime.serverTime(bad, now);
            check("invalid ts falls back without advancing since: " + bad,
                    AlertTime.eventTime(invalid, now) == now
                    && AlertTime.nextSince(server, invalid) == server);
        }

        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"));
            check("absolute time is device local", "00:00:01 · 01/01/2027".equals(AlertTime.absolute(now)));
            check("subsecond alerts remain distinguishable",
                    "00:00:01.023 · 01/01/2027".equals(AlertTime.absolute(now + 23, true)));
            check("day buckets use local midnight across year boundary",
                    "Hôm nay".equals(AlertTime.day(now - 1000, now))
                    && "Hôm qua".equals(AlertTime.day(now - 2000, now))
                    && "30/12/2026".equals(AlertTime.day(now - 2 * 86400000L, now)));
            check("relative time units and clock skew",
                    "Vừa xong".equals(AlertTime.relative(now + 60000, now))
                    && "1 phút trước".equals(AlertTime.relative(now - 60000, now))
                    && "2 giờ trước".equals(AlertTime.relative(now - 7200000, now))
                    && "1 ngày trước".equals(AlertTime.relative(now - 86400000, now)));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    private static void testAlertHistory() {
        AlertHistory h = new AlertHistory("b|info|40|websocket-trùng\n"
                + "c|decision|20|websocket-tắt\nb|info|30|websocket\n"
                + "b|info|10|websocket\n|test|1|local-test\nbad|test|0|local-test\n"
                + "no|test|oops|local-test\nx|info|2|websocket|broken\ncorrupt\n");
        check("legacy rows sorted, replay and corrupt records dropped", h.rows().size() == 2
                && h.rows().get(0).ts == 30 && !h.rows().get(0).read
                && "websocket-tắt".equals(h.rows().get(1).channel));
        h.add("a", "approval", 30, "websocket");
        h.add("local", "test", 25, "local-test-tắt");
        h.add("late", "manual", 1, "websocket");
        check("ties by ID and older replay last", h.rows().get(0).id.equals("a")
                && h.rows().get(1).id.equals("b") && h.rows().get(2).id.equals("local")
                && h.rows().get(4).id.equals("late"));
        h.setRead("b", true);
        h = new AlertHistory(h.encode());
        check("reload and replay preserve original row and read flag",
                !h.add("b", "test", 50, "websocket") && h.rows().get(1).read
                && h.rows().get(1).ts == 30 && !h.rows().get(0).read);
        h.markAllRead();
        h = new AlertHistory(h.encode());
        check("mark all read survives reload", h.rows().stream().allMatch(r -> r.read));
        h.setRead("a", false);
        check("mark one unread survives reload", !new AlertHistory(h.encode()).rows().get(0).read);
        check("invalid fields cannot inject rows", !h.add("id|bad", "test", 5, "local-test")
                && !h.add("id", "test", 5, "local-test\nsecond|test|5|local-test"));
        for (int i = 0; i < AlertHistory.LIMIT + 1; i++) h.add("id" + i, "info", 100 + i, "websocket");
        check("bounded by newest event, late delivery cannot evict",
                !h.add("old", "info", 1, "websocket") && h.rows().size() == AlertHistory.LIMIT
                && h.rows().get(AlertHistory.LIMIT - 1).ts == 101);
    }

    // --- notification levels -------------------------------------------------

    private static void testNotifyLevel() {
        check("default approval LOUD", NotifyLevel.defaultFor("approval") == NotifyLevel.LOUD);
        check("default manual POPUP", NotifyLevel.defaultFor("manual") == NotifyLevel.POPUP);
        check("default decision VIBRATE", NotifyLevel.defaultFor("decision") == NotifyLevel.VIBRATE);
        check("default test SILENT", NotifyLevel.defaultFor("test") == NotifyLevel.SILENT);
        check("default info SILENT", NotifyLevel.defaultFor("info") == NotifyLevel.SILENT);
        check("default unknown SILENT", NotifyLevel.defaultFor("whatever") == NotifyLevel.SILENT);
        check("default null SILENT", NotifyLevel.defaultFor(null) == NotifyLevel.SILENT);

        check("loud channel", "level_loud".equals(NotifyLevel.LOUD.channelId));
        check("popup channel", "level_popup".equals(NotifyLevel.POPUP.channelId));
        check("manual saved vibrate remains vibrate", NotifyLevel.fromKey("manual", "vibrate") == NotifyLevel.VIBRATE);
        check("manual saved silent remains silent", NotifyLevel.fromKey("manual", "silent") == NotifyLevel.SILENT);
        check("manual saved off remains off", NotifyLevel.fromKey("manual", "off") == NotifyLevel.OFF);
        check("vibrate channel", "level_vibrate".equals(NotifyLevel.VIBRATE.channelId));
        check("silent channel", "level_silent".equals(NotifyLevel.SILENT.channelId));
        check("off has no channel", NotifyLevel.OFF.channelId == null);
        check("off does not post", !NotifyLevel.OFF.postsNotification);
        check("silent still posts", NotifyLevel.SILENT.postsNotification);

        // Persistence round-trip: key -> level, for every level and kind.
        for (NotifyLevel level : NotifyLevel.values()) {
            for (String kind : NotifyLevel.KINDS) {
                check("roundtrip " + kind + "/" + level.key,
                        NotifyLevel.fromKey(kind, level.key) == level);
            }
        }
        check("null key falls back to default",
                NotifyLevel.fromKey("approval", null) == NotifyLevel.LOUD);
        check("garbage key falls back to default",
                NotifyLevel.fromKey("info", "bogus") == NotifyLevel.SILENT);
        check("kinds list complete", NotifyLevel.KINDS.length == 5);
        check("kind label approval", "Cần phê duyệt".equals(NotifyLevel.kindLabelVi("approval")));
    }

    // --- frame codec ---------------------------------------------------------

    private static void testFrameCodec() throws Exception {
        byte[] mask = {0x37, (byte) 0xFA, 0x21, 0x3D};

        // RFC 6455 §5.7 example: single-frame masked "Hello"
        byte[] hello = WsFrame.encode(WsFrame.OP_TEXT,
                "Hello".getBytes(StandardCharsets.UTF_8), true, mask);
        check("rfc6455 masked Hello bytes", Arrays.equals(hello, new byte[]{
                (byte) 0x81, (byte) 0x85, 0x37, (byte) 0xFA, 0x21, 0x3D,
                0x7F, (byte) 0x9F, 0x4D, 0x51, 0x58}));
        WsFrame.Frame f = WsFrame.decode(new ByteArrayInputStream(hello));
        check("decode masked fin/opcode", f.fin && f.opcode == WsFrame.OP_TEXT && f.masked);
        check("decode masked payload unmasked", f.text().equals("Hello"));

        // Unmasked (server-style) round trip
        byte[] srv = WsFrame.encode(WsFrame.OP_TEXT,
                "hi".getBytes(StandardCharsets.UTF_8), true, null);
        check("server frame mask bit clear", (srv[1] & 0x80) == 0);
        WsFrame.Frame sf = WsFrame.decode(new ByteArrayInputStream(srv));
        check("decode unmasked", !sf.masked && sf.text().equals("hi"));

        // Empty payload, ping/pong/close
        for (int op : new int[]{WsFrame.OP_PING, WsFrame.OP_PONG}) {
            WsFrame.Frame pf = WsFrame.decode(new ByteArrayInputStream(
                    WsFrame.encode(op, new byte[0], true, mask)));
            check("control op " + op + " round trip", pf.opcode == op && pf.payload.length == 0);
        }
        byte[] close = WsFrame.encode(WsFrame.OP_CLOSE,
                WsFrame.closePayload(1000, "bye"), true, mask);
        WsFrame.Frame cf = WsFrame.decode(new ByteArrayInputStream(close));
        check("close code", WsFrame.closeCode(cf.payload) == 1000);
        check("close reason", new String(cf.payload, 2, cf.payload.length - 2,
                StandardCharsets.UTF_8).equals("bye"));

        // 16-bit length (126..65535)
        byte[] medium = new byte[300];
        Arrays.fill(medium, (byte) 'a');
        byte[] encMed = WsFrame.encode(WsFrame.OP_TEXT, medium, true, mask);
        check("16-bit length marker", (encMed[1] & 0x7F) == 126
                && ((encMed[2] & 0xFF) << 8 | (encMed[3] & 0xFF)) == 300);
        check("16-bit length round trip", Arrays.equals(
                WsFrame.decode(new ByteArrayInputStream(encMed)).payload, medium));

        // Boundary 125 / 126
        check("125 inline length", (WsFrame.encode(WsFrame.OP_TEXT,
                new byte[125], true, null)[1] & 0x7F) == 125);
        check("126 extended length", (WsFrame.encode(WsFrame.OP_TEXT,
                new byte[126], true, null)[1] & 0x7F) == 126);

        // 64-bit length (>65535)
        byte[] large = new byte[70_000];
        for (int i = 0; i < large.length; i++) large[i] = (byte) (i % 251);
        byte[] encLarge = WsFrame.encode(WsFrame.OP_BINARY, large, true, mask);
        check("64-bit length marker", (encLarge[1] & 0x7F) == 127);
        check("64-bit length round trip", Arrays.equals(
                WsFrame.decode(new ByteArrayInputStream(encLarge)).payload, large));

        // Two frames back-to-back on one stream decode sequentially
        ByteArrayOutputStream both = new ByteArrayOutputStream();
        both.write(WsFrame.encode(WsFrame.OP_TEXT, "one".getBytes(StandardCharsets.UTF_8), true, null));
        both.write(WsFrame.encode(WsFrame.OP_TEXT, "two".getBytes(StandardCharsets.UTF_8), true, null));
        InputStream in = new ByteArrayInputStream(both.toByteArray());
        check("sequential frames", WsFrame.decode(in).text().equals("one")
                && WsFrame.decode(in).text().equals("two"));

        // Protocol errors
        expectProtocolError("RSV bit rejected", new byte[]{(byte) 0xC1, 0x00});
        expectProtocolError("unknown opcode rejected", new byte[]{(byte) 0x83, 0x00});
        expectProtocolError("fragmented ping rejected", new byte[]{0x09, 0x00});
        expectProtocolError("oversized control rejected",
                new byte[]{(byte) 0x89, 126, 0, (byte) 126});
        expectProtocolError("huge payload rejected",
                new byte[]{(byte) 0x82, 127, 0, 0, 0, 0, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
        expectProtocolError("64-bit MSB rejected",
                new byte[]{(byte) 0x82, 127, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0});
        try {
            WsFrame.decode(new ByteArrayInputStream(new byte[]{(byte) 0x81, 0x05, 'h', 'i'}));
            check("truncated payload rejected", false);
        } catch (java.io.EOFException e) {
            check("truncated payload rejected", true);
        }
        try {
            WsFrame.encode(WsFrame.OP_PING, new byte[126], true, mask);
            check("encode oversized ping rejected", false);
        } catch (IllegalArgumentException e) {
            check("encode oversized ping rejected", true);
        }
    }

    private static void testReassembler() throws Exception {
        WsFrame.Reassembler r = new WsFrame.Reassembler();
        WsFrame.Frame part1 = WsFrame.decode(new ByteArrayInputStream(WsFrame.encode(
                WsFrame.OP_TEXT, "Hel".getBytes(StandardCharsets.UTF_8), false, null)));
        WsFrame.Frame part2 = WsFrame.decode(new ByteArrayInputStream(WsFrame.encode(
                WsFrame.OP_CONTINUATION, "lo".getBytes(StandardCharsets.UTF_8), true, null)));
        check("fragment 1 incomplete", r.add(part1) == null && r.pendingOpcode() == WsFrame.OP_TEXT);
        byte[] done = r.add(part2);
        check("fragment reassembled", done != null
                && new String(done, StandardCharsets.UTF_8).equals("Hello")
                && r.pendingOpcode() == -1);

        // Unfragmented message passes straight through
        WsFrame.Frame whole = WsFrame.decode(new ByteArrayInputStream(WsFrame.encode(
                WsFrame.OP_TEXT, "x".getBytes(StandardCharsets.UTF_8), true, null)));
        check("unfragmented passthrough", r.add(whole) != null);

        // Continuation without start
        try {
            new WsFrame.Reassembler().add(part2);
            check("orphan continuation rejected", false);
        } catch (WsFrame.ProtocolException e) {
            check("orphan continuation rejected", true);
        }
        // New data frame mid-fragment
        WsFrame.Reassembler r2 = new WsFrame.Reassembler();
        r2.add(part1);
        try {
            r2.add(whole);
            check("data frame mid-fragment rejected", false);
        } catch (WsFrame.ProtocolException e) {
            check("data frame mid-fragment rejected", true);
        }
        // Control frame must not be fed in (caller handles interleaved ping)
        WsFrame.Frame ping = WsFrame.decode(new ByteArrayInputStream(
                WsFrame.encode(WsFrame.OP_PING, new byte[0], true, null)));
        try {
            new WsFrame.Reassembler().add(ping);
            check("control into reassembler rejected", false);
        } catch (WsFrame.ProtocolException e) {
            check("control into reassembler rejected", true);
        }
    }

    private static void testHandshakeHelpers() throws Exception {
        // RFC 6455 §1.3 example
        check("Sec-WebSocket-Accept RFC example",
                WsClientAccept.compute("dGhlIHNhbXBsZSBub25jZQ==")
                        .equals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="));
    }

    /** WsClient.computeAccept is package-private; recompute expectation via reflection. */
    private static final class WsClientAccept {
        static String compute(String key) throws Exception {
            java.lang.reflect.Method m = WsClient.class
                    .getDeclaredMethod("computeAccept", String.class);
            m.setAccessible(true);
            return (String) m.invoke(null, key);
        }
    }

    // --- JSON ------------------------------------------------------------------

    private static void testJson() throws Exception {
        Map<String, Object> m = Json.parseObject(
                "{\"type\":\"alert\",\"id\":\"a-1\",\"kind\":\"approval\","
                        + "\"title\":\"Duyệt \\\"x\\\"\",\"body\":\"dòng 1\\ndòng 2\","
                        + "\"url\":\"https://example.com/?a=1&b=2\",\"ts\":1734300000000,"
                        + "\"replay\":true,\"extra\":null}");
        check("json type", "alert".equals(Json.str(m, "type")));
        check("json escaped quote", "Duyệt \"x\"".equals(Json.str(m, "title")));
        check("json escaped newline", "dòng 1\ndòng 2".equals(Json.str(m, "body")));
        check("json long ts", Json.lng(m, "ts", 0) == 1734300000000L);
        check("json bool", Json.bool(m, "replay", false));
        check("json null field", Json.str(m, "extra") == null);
        check("json missing field fallback", Json.lng(m, "nope", 42) == 42);

        Map<String, Object> u = Json.parseObject("{\"s\":\"\\u0041\\ud83d\\ude00\"}");
        check("json unicode + surrogate pair", "A😀".equals(Json.str(u, "s")));

        String quoted = Json.quote("a\"b\\c\nde");
        Map<String, Object> round = Json.parseObject("{\"v\":" + quoted + "}");
        check("json quote round trip", "a\"b\\c\nde".equals(Json.str(round, "v")));
        check("json quote null", Json.quote(null).equals("null"));

        for (String bad : new String[]{"", "{", "{\"a\":}", "{\"a\":1}x", "[1,2]", "{\"a\" 1}"}) {
            try {
                Json.parseObject(bad);
                check("json rejects: " + bad, false);
            } catch (Json.ParseException e) {
                check("json rejects: " + bad, true);
            }
        }
    }

    // --- dedupe ------------------------------------------------------------------

    private static final class MemStorage implements DedupeStore.Storage {
        String data = "";
        public String load() { return data; }
        public void save(String d) { data = d; }
    }

    private static void testDedupe() {
        AtomicLong now = new AtomicLong(1_000_000L);
        MemStorage storage = new MemStorage();
        DedupeStore store = new DedupeStore(now::get, storage);
        check("dedupe new id", store.checkAndAdd("id-1"));
        check("dedupe duplicate id", !store.checkAndAdd("id-1"));
        check("dedupe other id new", store.checkAndAdd("id-2"));
        check("dedupe null id always new", store.checkAndAdd(null));
        check("dedupe empty id always new", store.checkAndAdd(""));

        // Persistence: a fresh store over the same storage sees prior ids.
        DedupeStore reloaded = new DedupeStore(now::get, storage);
        check("dedupe survives reload", !reloaded.checkAndAdd("id-1"));

        // Cap: oldest evicted beyond MAX_IDS.
        MemStorage s2 = new MemStorage();
        DedupeStore capped = new DedupeStore(now::get, s2);
        for (int i = 0; i < DedupeStore.MAX_IDS + 5; i++) {
            now.incrementAndGet();
            capped.checkAndAdd("bulk-" + i);
        }
        check("dedupe cap size", capped.size() == DedupeStore.MAX_IDS);
        check("dedupe oldest evicted", !capped.contains("bulk-0"));
        check("dedupe newest kept", capped.contains("bulk-" + (DedupeStore.MAX_IDS + 4)));

        // TTL: entry older than TTL is forgotten.
        AtomicLong t = new AtomicLong(0);
        DedupeStore ttl = new DedupeStore(t::get, new MemStorage());
        check("dedupe ttl insert", ttl.checkAndAdd("old"));
        t.set(DedupeStore.TTL_MS + 1);
        check("dedupe ttl expired is new again", ttl.checkAndAdd("old"));

        // Duplicate refresh: replaying keeps the id alive past original TTL.
        AtomicLong t2 = new AtomicLong(0);
        DedupeStore refresh = new DedupeStore(t2::get, new MemStorage());
        refresh.checkAndAdd("keep");
        t2.set(DedupeStore.TTL_MS - 1000);
        check("dedupe refresh dup", !refresh.checkAndAdd("keep"));
        t2.set(DedupeStore.TTL_MS + 1000);
        check("dedupe refreshed survives", !refresh.checkAndAdd("keep"));

        // Hostile id characters cannot corrupt serialization.
        MemStorage s3 = new MemStorage();
        DedupeStore hostile = new DedupeStore(now::get, s3);
        hostile.checkAndAdd("a\tb\nc");
        DedupeStore hostileReloaded = new DedupeStore(now::get, s3);
        check("dedupe hostile id sanitized", !hostileReloaded.checkAndAdd("a\tb\nc"));
    }

    // --- ping policy (Neon review) ---------------------------------------------
    {
        check("ping wifi 120s", PingPolicy.pingIntervalMs(false) == 120_000L);
        check("ping cellular 50s", PingPolicy.pingIntervalMs(true) == 50_000L);
        check("pong timeout 15s", PingPolicy.PONG_TIMEOUT_MS == 15_000L);
        check("ping frame text", "__ping".equals(PingPolicy.PING_FRAME)
                && "__pong".equals(PingPolicy.PONG_FRAME));
        check("watchdog quiet at 60s", !PingPolicy.watchdogShouldReconnect(60_000L));
        check("watchdog fires at 200s", PingPolicy.watchdogShouldReconnect(200_000L));
    }

    // --- backoff -----------------------------------------------------------------

    private static void testBackoff() {
        BackoffPolicy b = new BackoffPolicy();
        check("backoff ceiling 1s", b.nextCeilingMs() == 1_000);
        check("backoff ceiling 2s", b.nextCeilingMs() == 2_000);
        check("backoff ceiling 4s", b.nextCeilingMs() == 4_000);
        for (int i = 0; i < 30; i++) b.nextCeilingMs();
        check("backoff capped at 5min", b.nextCeilingMs() == BackoffPolicy.MAX_MS);
        b.reset();
        check("backoff reset", b.nextCeilingMs() == 1_000 && b.attempt() == 1);

        Random rnd = new Random(42);
        BackoffPolicy jittered = new BackoffPolicy();
        boolean inBounds = true;
        for (int i = 0; i < 200; i++) {
            long ceiling = Math.min(BackoffPolicy.MAX_MS, 1_000L << Math.min(i, 20));
            long delay = jittered.nextDelayMs(rnd);
            if (delay < ceiling / 2 || delay > ceiling) inBounds = false;
        }
        check("backoff jitter within [ceiling/2, ceiling]", inBounds);
    }

    // --- hub URL -------------------------------------------------------------------

    private static void testHubUrl() {
        HubUrl u = HubUrl.parse("https://hub.example.com");
        check("huburl host", u.host.equals("hub.example.com") && u.port == 443);
        check("huburl ws path", u.wsPath().equals("/ws"));
        check("huburl ws display", u.wsDisplay().equals("wss://hub.example.com/ws"));
        check("huburl ack", u.ackUrl().equals("https://hub.example.com/ack"));

        HubUrl p = HubUrl.parse("https://hub.example.com:8443/base/");
        check("huburl explicit port+base", p.port == 8443 && p.basePath.equals("/base"));
        check("huburl ws with base", p.wsDisplay().equals("wss://hub.example.com:8443/base/ws"));
        check("huburl ack with base", p.ackUrl().equals("https://hub.example.com:8443/base/ack"));
        check("huburl base display", p.baseDisplay().equals("https://hub.example.com:8443/base"));

        for (String bad : new String[]{
                "", "http://hub.example.com", "hub.example.com",
                "https://user:pass@hub.example.com", "https://hub.example.com/?x=1",
                "https:///path", "wss://hub.example.com/ws"}) {
            try {
                HubUrl.parse(bad);
                check("huburl rejects: " + bad, false);
            } catch (IllegalArgumentException e) {
                check("huburl rejects: " + bad, true);
            }
        }
    }

    // --- WsClient loopback integration ---------------------------------------------
    // Real TLS socket + fake hub: verifies upgrade request (Authorization,
    // Sec-WebSocket-Key), masked client frames, fragmented server message
    // with interleaved ping -> pong, JSON ping/pong, ACK send, close.

    private static void testWsClientLoopback(String keystorePath, String password)
            throws Exception {
        KeyStore ks = KeyStore.getInstance("JKS");
        try (InputStream fis = new FileInputStream(keystorePath)) {
            ks.load(fis, password.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, password.toCharArray());
        SSLContext serverCtx = SSLContext.getInstance("TLS");
        serverCtx.init(kmf.getKeyManagers(), null, null);
        // Bind IPv6 loopback: some sandboxed dev VMs never deliver Java
        // accept() events on IPv4 loopback, while ::1 works. Prefer a fixed
        // port (such VMs also gate loopback TCP per port); fall back to
        // ephemeral if taken.
        SSLServerSocket server;
        try {
            server = (SSLServerSocket) serverCtx.getServerSocketFactory()
                    .createServerSocket(36793, 1, java.net.InetAddress.getByName("::1"));
        } catch (java.io.IOException e) {
            server = (SSLServerSocket) serverCtx.getServerSocketFactory()
                    .createServerSocket(0, 1, java.net.InetAddress.getByName("::1"));
        }
        final SSLServerSocket serverSocket = server;
        int port = server.getLocalPort();

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext clientCtx = SSLContext.getInstance("TLS");
        clientCtx.init(null, tmf.getTrustManagers(), null);
        SSLSocketFactory clientFactory = clientCtx.getSocketFactory();

        List<String> serverSeen = new ArrayList<>();
        AtomicReference<Exception> serverError = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try (SSLSocket sock = (SSLSocket) serverSocket.accept()) {
                sock.setSoTimeout(10_000);
                InputStream in = new java.io.BufferedInputStream(sock.getInputStream());
                OutputStream out = sock.getOutputStream();
                String headers = readHttpHeaders(in);
                synchronized (serverSeen) { serverSeen.add("headers:" + headers); }
                String key = headerValue(headers, "sec-websocket-key");
                java.lang.reflect.Method m = WsClient.class
                        .getDeclaredMethod("computeAccept", String.class);
                m.setAccessible(true);
                String accept = (String) m.invoke(null, key);
                out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();

                // Expect hello (masked text).
                WsFrame.Frame hello = WsFrame.decode(in);
                synchronized (serverSeen) {
                    serverSeen.add("hello masked=" + hello.masked + " " + hello.text());
                }
                // Fragmented alert with an interleaved ping.
                String alert = "{\"type\":\"alert\",\"id\":\"it-1\",\"kind\":\"approval\","
                        + "\"title\":\"Test\",\"body\":\"loopback\",\"ts\":1}";
                byte[] alertBytes = alert.getBytes(StandardCharsets.UTF_8);
                int split = 20;
                out.write(WsFrame.encode(WsFrame.OP_TEXT,
                        Arrays.copyOfRange(alertBytes, 0, split), false, null));
                out.write(WsFrame.encode(WsFrame.OP_PING, new byte[]{1, 2}, true, null));
                out.write(WsFrame.encode(WsFrame.OP_CONTINUATION,
                        Arrays.copyOfRange(alertBytes, split, alertBytes.length), true, null));
                out.write(WsFrame.encode(WsFrame.OP_TEXT,
                        "{\"type\":\"ping\"}".getBytes(StandardCharsets.UTF_8), true, null));
                out.flush();

                // Collect client frames: pong (for ping), ack text, pong-json text.
                for (int i = 0; i < 3; i++) {
                    WsFrame.Frame f = WsFrame.decode(in);
                    synchronized (serverSeen) {
                        serverSeen.add("frame op=" + f.opcode + " masked=" + f.masked
                                + " " + f.text());
                    }
                }
                // Close from server side.
                out.write(WsFrame.encode(WsFrame.OP_CLOSE,
                        WsFrame.closePayload(1000, "done"), true, null));
                out.flush();
                WsFrame.Frame closeEcho = WsFrame.decode(in);
                synchronized (serverSeen) {
                    serverSeen.add("closeEcho op=" + closeEcho.opcode
                            + " code=" + WsFrame.closeCode(closeEcho.payload));
                }
            } catch (Exception e) {
                System.out.println("fake-hub error: " + e);
                serverError.set(e);
            }
        }, "fake-hub");
        serverThread.setDaemon(true);
        serverThread.start();

        HubUrl url = HubUrl.parse("https://[::1]:" + port);
        WsClient client = new WsClient(url, "test-token-123", clientFactory);
        client.connect();
        check("loopback handshake 101 + accept verified", client.isOpen());
        client.sendText("{\"type\":\"hello\",\"device\":\"loopback-test\"}");

        List<String> clientSeen = new ArrayList<>();
        CountDownLatch closed = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            try {
                client.readLoop(new WsClient.Listener() {
                    @Override public void onText(String message) {
                        synchronized (clientSeen) { clientSeen.add(message); }
                        try {
                            if (message.contains("\"alert\"")) {
                                client.sendText("{\"type\":\"ack\",\"id\":\"it-1\","
                                        + "\"channel\":\"websocket\"}");
                            } else if (message.contains("\"ping\"")) {
                                client.sendText("{\"type\":\"pong\"}");
                            }
                        } catch (Exception ignored) {}
                    }
                    @Override public void onPong() {
                        synchronized (clientSeen) { clientSeen.add("ws-pong"); }
                    }
                    @Override public void onCloseFrame(int code, String reason) {
                        synchronized (clientSeen) {
                            clientSeen.add("close " + code + " " + reason);
                        }
                        closed.countDown();
                    }
                });
            } catch (Exception e) {
                synchronized (clientSeen) { clientSeen.add("reader-error " + e); }
                closed.countDown();
            }
        }, "loopback-reader");
        reader.setDaemon(true);
        reader.start();

        boolean finished = closed.await(15, TimeUnit.SECONDS);
        serverThread.join(15_000);
        server.close();
        client.close("test end");

        if (serverError.get() != null) {
            System.out.println("fake-hub error: " + serverError.get());
        }
        check("loopback completed before timeout", finished);
        String serverLog;
        synchronized (serverSeen) { serverLog = String.join("\n", serverSeen); }
        String clientLog;
        synchronized (clientSeen) { clientLog = String.join("\n", clientSeen); }
        check("loopback server saw Authorization bearer",
                serverLog.contains("Authorization: Bearer test-token-123"));
        check("loopback server saw GET /ws upgrade",
                serverLog.contains("GET /ws HTTP/1.1")
                        && serverLog.contains("Sec-WebSocket-Version: 13"));
        check("loopback hello masked", serverLog.contains("hello masked=true")
                && serverLog.contains("\"type\":\"hello\""));
        check("loopback client got reassembled alert",
                clientLog.contains("\"id\":\"it-1\""));
        check("loopback client replied pong frame (masked)",
                serverLog.contains("frame op=10 masked=true"));
        check("loopback client acked", serverLog.contains("\"type\":\"ack\""));
        check("loopback client pong-json", serverLog.contains("{\"type\":\"pong\"}"));
        check("loopback close handshake", clientLog.contains("close 1000 done")
                && serverLog.contains("closeEcho op=8 code=1000"));
    }

    private static String readHttpHeaders(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        int[] term = {'\r', '\n', '\r', '\n'};
        while (matched < 4) {
            int b = in.read();
            if (b < 0) throw new java.io.EOFException("headers truncated");
            buf.write(b);
            matched = b == term[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return buf.toString(StandardCharsets.US_ASCII.name());
    }

    private static String headerValue(String headers, String name) {
        for (String line : headers.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }
}
