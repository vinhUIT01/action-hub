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
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Random;

import app.actionhub.ConnectionStatus.State;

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
 * (setAndAllowWhileIdle) checks the last inbound frame in case both threads stall.
 * Short PARTIAL_WAKE_LOCK (10s max, released in finally) covers frame
 * processing and ping so Doze cannot suspend mid-handling.
 */
public final class HubService extends Service {
    public static final String ACTION_START = "app.actionhub.START";
    public static final String ACTION_STOP = "app.actionhub.STOP";
    public static final String ACTION_RESTART = "app.actionhub.RESTART";
    public static final String ACTION_WATCHDOG = "app.actionhub.WATCHDOG";

    private static final long WAKE_LOCK_MS = 10_000L;
    private static final long WATCHDOG_INTERVAL_MS = 10 * 60_000L;
    private static final long IDLE_RECHECK_MS = 30_000L;

    private Prefs prefs;
    private TokenStore tokenStore;
    private DedupeStore dedupe;
    private final BackoffPolicy backoff = new BackoffPolicy();
    private final Random random = new Random();

    // Guard lifecycle, status publication and retry waits with the service monitor.
    // Never hold it through network or Keystore operations.
    private Thread worker;
    private long generation;
    private ConnectionStatus.Session session;
    private WsClient client;
    private Network currentNetwork;
    private ConnectivityManager.NetworkCallback networkCallback;
    private long lastFrameAt;
    private boolean awaitingPong;
    private String lastStatusText = "";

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
    }

    @Override
    public synchronized int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action) || !prefs.enabled()) {
            shutdown();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        scheduleWatchdog();
        if (worker == null) {
            session = prefs.beginSession();
            backoff.reset();
            session.disconnect(State.CONNECTING, 0);
            goForeground(prefs.connectionStatus().state.labelVi);
            worker = new Thread(this::loop, "hub-ws");
            worker.setDaemon(true);
            worker.start();
        } else if (ACTION_RESTART.equals(action)) {
            reconnect();
        } else if (ACTION_WATCHDOG.equals(action) && client != null
                && PingPolicy.watchdogShouldReconnect(SystemClock.elapsedRealtime() - lastFrameAt)) {
            reconnect();
        }
        return START_STICKY;
    }

    private synchronized void shutdown() {
        worker = null;
        generation++;
        if (client != null) client.cancel();
        client = null;
        if (session != null) session.disconnect(State.OFFLINE, 0);
        notifyAll();
        cancelWatchdog();
    }

    @Override
    public void onDestroy() {
        shutdown();
        unregisterNetworkCallback();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // --- connection loop ----------------------------------------------------

    private void reconnect() {
        generation++;
        if (client != null) client.cancel();
        client = null;
        backoff.reset();
        State next = currentNetwork == null ? State.OFFLINE : session.connecting();
        session.disconnect(next, 0);
        updateStatusNotification(prefs.connectionStatus().state.labelVi);
        notifyAll();
    }

    private boolean current(long version) {
        return worker == Thread.currentThread() && generation == version;
    }

    private void waitUntil(long version, long deadline) {
        while (current(version)) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) return;
            try { wait(remaining); }
            catch (InterruptedException ignored) { return; }
        }
    }

    private void loop() {
        while (true) {
            long version;
            synchronized (this) {
                if (worker != Thread.currentThread()) return;
                version = generation;
            }
            HubUrl parsed;
            try { parsed = HubUrl.parse(prefs.hubUrl()); }
            catch (IllegalArgumentException ignored) { parsed = null; }
            String token = tokenStore.get();
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            Network network = cm == null ? null : cm.getActiveNetwork();
            State idle = !prefs.enabled() ? State.DISABLED
                    : parsed == null || token == null || token.isEmpty() ? State.UNCONFIGURED
                    : network == null ? State.OFFLINE : null;
            WsClient c = idle == null ? new WsClient(parsed, token) : null;
            synchronized (this) {
                if (!current(version)) continue;
                currentNetwork = network;
                if (idle != null) {
                    session.disconnect(idle, 0);
                    updateStatusNotification(idle.labelVi);
                    waitUntil(version, SystemClock.elapsedRealtime() + IDLE_RECHECK_MS);
                    continue;
                }
                client = c;
                lastFrameAt = SystemClock.elapsedRealtime();
                awaitingPong = false;
                session.begin(c);
                updateStatusNotification(prefs.connectionStatus().state.labelVi);
            }
            try {
                connectAndRead(c, parsed, token);
            } catch (Exception ignored) {
                // Exceptions and close reasons may contain server-controlled or private data.
            } finally {
                c.cancel();
            }
            synchronized (this) {
                if (!current(version)) continue;
                client = null;
                long deadline = SystemClock.elapsedRealtime() + backoff.nextDelayMs(random);
                session.disconnect(State.RECONNECTING, deadline);
                updateStatusNotification(State.RECONNECTING.labelVi);
                waitUntil(version, deadline);
            }
        }
    }

    private void connectAndRead(WsClient c, HubUrl url, String token) throws Exception {
        c.connect();
        synchronized (this) {
            if (client != c || !prefs.enabled()) return;
            session.helloSent(c, SystemClock.elapsedRealtime());
        }
        Thread pinger = startPinger(c);
        try {
            c.sendText("{\"type\":\"hello\",\"device\":"
                    + Json.quote(deviceName())
                    + ",\"deviceId\":" + Json.quote(deviceName())
                    + ",\"since\":" + prefs.lastAlertTs() + "}");
            c.readLoop(new WsClient.Listener() {
                @Override public void onText(String message) {
                    withWakeLock(() -> handleMessage(c, url, token, message));
                }
                @Override public void onPing() {
                    synchronized (HubService.this) {
                        if (client == c) lastFrameAt = SystemClock.elapsedRealtime();
                    }
                }
                @Override public void onPong() { pong(c); }
                @Override public void onCloseFrame(int code, String reason) {}
            });
        } finally {
            pinger.interrupt();
        }
    }

    private synchronized void pong(WsClient c) {
        if (client != c) return;
        lastFrameAt = SystemClock.elapsedRealtime();
        awaitingPong = false;
    }

    private Thread startPinger(WsClient c) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(ConnectionStatus.Session.HELLO_TIMEOUT_MS);
                synchronized (this) {
                    if (client != c) return;
                    if (session.helloExpired(c, SystemClock.elapsedRealtime())) {
                        c.cancel();
                        return;
                    }
                }
                long firstWait = PingPolicy.pingIntervalMs(isCellular())
                        - ConnectionStatus.Session.HELLO_TIMEOUT_MS;
                Thread.sleep(firstWait);
                while (c.isOpen()) {
                    synchronized (this) {
                        if (client != c) return;
                        awaitingPong = true; // arm before writing, even loopback can reply immediately
                    }
                    withWakeLock(() -> {
                        try { c.sendText(PingPolicy.PING_FRAME); }
                        catch (Exception e) { c.cancel(); }
                    });
                    long deadline = SystemClock.elapsedRealtime() + PingPolicy.PONG_TIMEOUT_MS;
                    while (true) {
                        synchronized (this) {
                            if (client != c) return;
                            if (!awaitingPong) break;
                            if (SystemClock.elapsedRealtime() >= deadline) {
                                c.cancel();
                                return;
                            }
                        }
                        Thread.sleep(500);
                    }
                    Thread.sleep(PingPolicy.pingIntervalMs(isCellular()));
                }
            } catch (InterruptedException ignored) { /* reader finished */ }
        }, "hub-ping");
        t.setDaemon(true);
        t.start();
        return t;
    }

    // --- message handling -----------------------------------------------------

    private void handleMessage(WsClient c, HubUrl url, String token, String message) {
        synchronized (this) {
            if (client != c || !c.isOpen()) return;
            lastFrameAt = SystemClock.elapsedRealtime();
            if (PingPolicy.PONG_FRAME.equals(message)) {
                awaitingPong = false;
                return;
            }
        }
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
            pong(c);
            return;
        }
        synchronized (this) {
            if (client != c || !c.isOpen()) return;
            if ("hello-ok".equals(type) && session.helloOk(c, SystemClock.elapsedRealtime())) {
                backoff.reset();
                prefs.markConnected(System.currentTimeMillis());
                updateStatusNotification(State.CONNECTED.labelVi);
            } else if ("ack-ok".equals(type) || "ack-error".equals(type)) {
                session.ackReply(c, Json.str(m, "id"), "ack-ok".equals(type),
                        SystemClock.elapsedRealtime());
            }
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
        boolean isNew;
        synchronized (this) {
            if (client != c || !prefs.enabled()) return;
            isNew = dedupe.checkAndAdd(id);
            prefs.recordRemoteTime(serverTime, isNew ? eventTime : 0);
        }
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
            long sentAt = SystemClock.elapsedRealtime();
            c.sendText(payload);
            // This reader processes ack-ok serially. Failed sends never enter the map.
            synchronized (this) {
                if (client == c) session.ackSent(c, id, sentAt);
            }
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
                synchronized (HubService.this) {
                    if (network.equals(currentNetwork)) return;
                    currentNetwork = network;
                    if (worker != null) reconnect();
                }
            }

            @Override
            public void onLost(Network network) {
                synchronized (HubService.this) {
                    if (!network.equals(currentNetwork)) return;
                    currentNetwork = null;
                    if (worker != null) reconnect();
                }
            }
        };
        try {
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception ignored) { /* worker also checks the active network each attempt */ }
    }

    private void unregisterNetworkCallback() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null && networkCallback != null) {
            try { cm.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) {}
        }
    }
}
