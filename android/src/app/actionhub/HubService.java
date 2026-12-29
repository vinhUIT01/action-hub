package app.actionhub;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Foreground service holding the websocket to the hub.
 *
 * One worker thread runs the connect/read/reconnect loop. A per-connection
 * ping thread sends the text frame "__ping" (answered by the Durable
 * Object auto-response "__pong" without waking the DO) adaptively:
 * every 120s on Wi-Fi/Ethernet, every 50s on cellular (shorter NAT
 * timeouts), and force-closes the socket if no pong arrives within 15s
 * (half-open TCP after NAT timeout / network switch), which drops the
 * reader into the reconnect path.
 * A default-network callback closes the old socket immediately on a
 * Wi-Fi/4G switch and wakes any backoff wait. A 10-minute watchdog alarm
 * (setAndAllowWhileIdle) checks lastPong in case both threads stall.
 * Short PARTIAL_WAKE_LOCK (10s max, released in finally) covers frame
 * processing / ping / reconnect so Doze cannot suspend mid-handling.
 */
public final class HubService extends Service {
    public static final String ACTION_START = "app.actionhub.START";
    public static final String ACTION_STOP = "app.actionhub.STOP";
    public static final String ACTION_RESTART = "app.actionhub.RESTART";
    public static final String ACTION_WATCHDOG = "app.actionhub.WATCHDOG";

    private static final long WAKE_LOCK_MS = 10_000L;
    private static final long WATCHDOG_INTERVAL_MS = 10 * 60_000L;
    private static final long UNCONFIGURED_RETRY_MS = 30_000L;


    private Prefs prefs;
    private TokenStore tokenStore;
    private DedupeStore dedupe;
    private final BackoffPolicy backoff = new BackoffPolicy();
    private final Random random = new Random();

    private volatile boolean running;
    private volatile WsClient client;
    private volatile Network currentNetwork;
    private Thread worker;
    private ConnectivityManager.NetworkCallback networkCallback;

    /** Wake-up latch for backoff/unconfigured waits. */
    private final Object wakeLock = new Object();
    private volatile boolean wakeRequested;

    private final AtomicLong lastPongAt = new AtomicLong(0);
    private final AtomicLong pingSentAt = new AtomicLong(0);
    private volatile boolean awaitingPong;
    private volatile String lastStatusText = "";

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, HubService.class).setAction(ACTION_START);
        ctx.startForegroundService(i);
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, HubService.class).setAction(ACTION_STOP);
        ctx.startService(i);
    }

    /** Re-read URL/token after a settings change (starts service if needed). */
    public static void restart(Context ctx) {
        Intent i = new Intent(ctx, HubService.class).setAction(ACTION_RESTART);
        ctx.startForegroundService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        tokenStore = new TokenStore(this);
        dedupe = prefs.dedupeStore();
        Notifier.ensureChannels(this);
        goForeground("Đang khởi động…");
        registerNetworkCallback();
        scheduleWatchdog();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            running = false;
            wake();
            WsClient c = client;
            if (c != null) c.close("stop");
            prefs.setStatus(Prefs.STATUS_STOPPED, "");
            cancelWatchdog();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_WATCHDOG.equals(action)) {
            // Watchdog tick: if we believe we are connected but no pong (or
            // any frame) arrived for well over one ping cycle, the socket
            // is half-dead — force the reconnect path. Reschedule first so
            // a crash here cannot kill the watchdog chain.
            scheduleWatchdog();
            WsClient c = client;
            long silenceMs = System.currentTimeMillis() - lastPongAt.get();
            if (running && c != null && c.isOpen()
                    && PingPolicy.watchdogShouldReconnect(silenceMs)) {
                prefs.setStatus(Prefs.STATUS_RECONNECTING,
                        "Watchdog: im lặng " + (silenceMs / 1000) + "s");
                withWakeLock(() -> c.close("watchdog silence"));
            }
            return START_STICKY;
        }
        scheduleWatchdog();
        // START or RESTART: (re)connect with current config.
        goForeground(lastStatusText.isEmpty() ? "Đang kết nối…" : lastStatusText);
        if (!running) {
            running = true;
            worker = new Thread(this::loop, "hub-ws");
            worker.setDaemon(true);
            worker.start();
        } else if (ACTION_RESTART.equals(action)) {
            WsClient c = client;
            if (c != null) c.close("config changed");
            backoff.reset();
            wake();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        wake();
        WsClient c = client;
        if (c != null) c.close("destroy");
        cancelWatchdog();
        unregisterNetworkCallback();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // --- connection loop ----------------------------------------------------

    private void loop() {
        while (running) {
            if (!prefs.enabled()) {
                prefs.setStatus(Prefs.STATUS_STOPPED, "");
                updateStatusNotification("Đã tắt trong cài đặt");
                waitMs(UNCONFIGURED_RETRY_MS);
                continue;
            }
            HubUrl url;
            String token = tokenStore.get();
            try {
                url = HubUrl.parse(prefs.hubUrl());
            } catch (IllegalArgumentException e) {
                prefs.setStatus(Prefs.STATUS_UNCONFIGURED, e.getMessage());
                updateStatusNotification("Chưa cấu hình hub URL");
                waitMs(UNCONFIGURED_RETRY_MS);
                continue;
            }
            if (token == null || token.isEmpty()) {
                prefs.setStatus(Prefs.STATUS_UNCONFIGURED, "Chưa nhập app token");
                updateStatusNotification("Chưa nhập app token");
                waitMs(UNCONFIGURED_RETRY_MS);
                continue;
            }

            WsClient c = new WsClient(url, token);
            client = c;
            try {
                updateStatusNotification("Đang kết nối tới " + url.host + "…");
                c.connect();
                backoff.reset();
                awaitingPong = false;
                lastPongAt.set(System.currentTimeMillis());
                c.sendText("{\"type\":\"hello\",\"device\":"
                        + Json.quote(deviceName())
                        + ",\"deviceId\":" + Json.quote(deviceName())
                        + ",\"since\":" + prefs.lastAlertTs() + "}");
                prefs.setStatus(Prefs.STATUS_CONNECTED, "");
                updateStatusNotification("Đã kết nối " + url.host);
                Thread pinger = startPinger(c);
                try {
                    c.readLoop(new WsClient.Listener() {
                        @Override public void onText(String message) {
                            withWakeLock(() -> handleMessage(c, url, token, message));
                        }
                        @Override public void onPong() {
                            awaitingPong = false;
                            lastPongAt.set(System.currentTimeMillis());
                        }
                        @Override public void onCloseFrame(int code, String reason) {
                            prefs.setStatus(Prefs.STATUS_RECONNECTING,
                                    "Hub đóng kết nối (" + code + ") " + reason);
                        }
                    });
                } finally {
                    pinger.interrupt();
                }
                if (running) {
                    prefs.setStatus(Prefs.STATUS_RECONNECTING, "Kết nối đã đóng");
                }
            } catch (Exception e) {
                if (running) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    prefs.setStatus(Prefs.STATUS_RECONNECTING, msg);
                    updateStatusNotification("Mất kết nối, đang thử lại…");
                }
            } finally {
                c.close("loop end");
                if (client == c) client = null;
            }
            if (running) {
                waitMs(backoff.nextDelayMs(random));
            }
        }
    }

    private Thread startPinger(WsClient c) {
        Thread t = new Thread(() -> {
            while (running && c.isOpen() && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(PingPolicy.pingIntervalMs(isCellular()));
                } catch (InterruptedException e) {
                    return;
                }
                if (!c.isOpen()) return;
                try {
                    // Plain-text frame: DO auto-response answers "__pong"
                    // without waking the Durable Object.
                    withWakeLock(() -> {
                        try { c.sendText(PingPolicy.PING_FRAME); }
                        catch (Exception e) { throw new RuntimeException(e); }
                    });
                    pingSentAt.set(System.currentTimeMillis());
                    awaitingPong = true;
                } catch (Exception e) {
                    c.close("ping send failed");
                    return;
                }
                // Wait for the pong with a hard deadline.
                long deadline = System.currentTimeMillis() + PingPolicy.PONG_TIMEOUT_MS;
                while (awaitingPong && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (awaitingPong && client == c) {
                    // Half-open connection: force reconnect.
                    prefs.setStatus(Prefs.STATUS_RECONNECTING, "Không nhận pong trong 15s");
                    c.close("pong timeout");
                    return;
                }
            }
        }, "hub-ping");
        t.setDaemon(true);
        t.start();
        return t;
    }

    // --- message handling -----------------------------------------------------

    private void handleMessage(WsClient c, HubUrl url, String token, String message) {
        if (PingPolicy.PONG_FRAME.equals(message)) {
            awaitingPong = false;
            lastPongAt.set(System.currentTimeMillis());
            return;
        }
        // Any inbound frame proves the path is alive.
        lastPongAt.set(System.currentTimeMillis());
        Map<String, Object> m;
        try {
            m = Json.parseObject(message);
        } catch (Json.ParseException e) {
            return; // ignore malformed frames; connection stays up
        }
        String type = Json.str(m, "type");
        if ("ping".equals(type)) {
            try {
                c.sendText("{\"type\":\"pong\"}");
            } catch (Exception ignored) { /* reader loop will surface the failure */ }
            return;
        }
        if ("pong".equals(type)) {
            awaitingPong = false;
            lastPongAt.set(System.currentTimeMillis());
            return;
        }
        if (!"alert".equals(type)) return;

        String id = Json.str(m, "id");
        String kind = Json.str(m, "kind");
        if (kind == null) kind = "info";
        String title = Json.str(m, "title");
        String body = Json.str(m, "body");
        String alertUrl = Json.str(m, "url");
        long shownAt = System.currentTimeMillis();
        long serverTime = AlertTime.serverTime(m.get("ts"), shownAt);
        long eventTime = AlertTime.eventTime(serverTime, shownAt);
        if (serverTime > 0) prefs.setLastAlertTs(serverTime);

        boolean isNew = dedupe.checkAndAdd(id);
        boolean suppressed = false;
        if (isNew) {
            boolean posted = Notifier.showAlert(this, id, kind, title, body,
                    alertUrl, prefs.levelFor(kind), eventTime);
            suppressed = !posted; // kind configured OFF in-app
            prefs.addHistory(id, kind, eventTime,
                    posted ? "websocket" : "websocket-tắt");
        }
        ack(c, url, token, id, !isNew, suppressed, shownAt);
    }

    private void ack(WsClient c, HubUrl url, String token,
                     String id, boolean duplicate, boolean suppressed, long shownAt) {
        if (id == null || id.isEmpty()) return;
        String payload = "{\"type\":\"ack\",\"id\":" + Json.quote(id)
                + ",\"channel\":\"websocket\",\"device\":" + Json.quote(deviceName())
                + ",\"shownAt\":" + shownAt
                + (duplicate ? ",\"duplicate\":true" : "")
                + (suppressed ? ",\"suppressed\":true" : "")
                + "}";
        try {
            c.sendText(payload);
        } catch (Exception e) {
            // Fallback: POST /ack on a side thread so the reader never blocks.
            Thread t = new Thread(() -> postAck(url, token, payload), "hub-ack-http");
            t.setDaemon(true);
            t.start();
        }
    }

    private void postAck(HubUrl url, String token, String payload) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) java.net.URI.create(url.ackUrl()).toURL().openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(10_000);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            conn.getResponseCode(); // drain; hub dedupes ACKs by id+channel
        } catch (Exception ignored) {
            // Best effort only; the alert was already shown/deduped locally.
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // --- plumbing ---------------------------------------------------------------

    private static String deviceName() {
        String model = Build.MODEL == null ? "Android" : Build.MODEL;
        return model;
    }

    private void goForeground(String text) {
        lastStatusText = text;
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.statusNotificationId(),
                    Notifier.statusNotification(this, text),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
        } else {
            startForeground(Notifier.statusNotificationId(),
                    Notifier.statusNotification(this, text));
        }
    }

    private void updateStatusNotification(String text) {
        if (text.equals(lastStatusText)) return;
        lastStatusText = text;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(Notifier.statusNotificationId(),
                    Notifier.statusNotification(this, text));
        }
    }

    private void waitMs(long ms) {
        synchronized (wakeLock) {
            if (wakeRequested) {
                wakeRequested = false;
                return;
            }
            try {
                wakeLock.wait(ms);
            } catch (InterruptedException ignored) { /* re-check loop conditions */ }
            wakeRequested = false;
        }
    }

    private void wake() {
        synchronized (wakeLock) {
            wakeRequested = true;
            wakeLock.notifyAll();
        }
    }

    private boolean isCellular() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return false;
        Network n = cm.getActiveNetwork();
        if (n == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    /** Short wake lock around a unit of work; always released in finally. */
    private void withWakeLock(Runnable work) {
        PowerManager pm = getSystemService(PowerManager.class);
        PowerManager.WakeLock lock = null;
        try {
            if (pm != null) {
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "actionhub:frame");
                lock.setReferenceCounted(false);
                lock.acquire(WAKE_LOCK_MS);
            }
            work.run();
        } finally {
            if (lock != null && lock.isHeld()) {
                try { lock.release(); } catch (Exception ignored) {}
            }
        }
    }

    private PendingIntent watchdogIntent() {
        Intent i = new Intent(this, HubService.class).setAction(ACTION_WATCHDOG);
        return PendingIntent.getService(this, 11, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void scheduleWatchdog() {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am == null) return;
        try {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS,
                    watchdogIntent());
        } catch (Exception ignored) { /* ping/pong path still guards */ }
    }

    private void cancelWatchdog() {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am != null) {
            try { am.cancel(watchdogIntent()); } catch (Exception ignored) {}
        }
    }

    private void registerNetworkCallback() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                Network previous = currentNetwork;
                currentNetwork = network;
                backoff.reset();
                wake();
                // Wi-Fi <-> 4G switch: the old socket is bound to a dead
                // path even if TCP has not noticed yet. Close it now so
                // reconnect happens in seconds, not after pong timeout.
                if (previous != null && !previous.equals(network)) {
                    WsClient c = client;
                    if (c != null && c.isOpen()) {
                        withWakeLock(() -> c.close("network switch"));
                    }
                }
            }

            @Override
            public void onLost(Network network) {
                if (network.equals(currentNetwork)) {
                    currentNetwork = null;
                    WsClient c = client;
                    if (c != null && c.isOpen()) {
                        withWakeLock(() -> c.close("network lost"));
                    }
                }
            }
        };
        try {
            // Default-network callback tracks exactly the network our
            // socket would use, including Wi-Fi/4G handovers.
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            try {
                cm.registerNetworkCallback(new NetworkRequest.Builder().build(), networkCallback);
            } catch (Exception ignored) { /* backoff alone still works */ }
        }
    }

    private void unregisterNetworkCallback() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null && networkCallback != null) {
            try { cm.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) {}
        }
    }
}
