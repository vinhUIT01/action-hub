package app.actionhub;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.List;
import java.util.function.Consumer;

/** SharedPreferences wrapper: config, connection status, dedupe, history. */
public final class Prefs {
    private static final String FILE = "actionhub";
    private static final String K_URL = "hub_url";
    private static final String K_ENABLED = "enabled";
    private static final String K_LAST_CONNECTED = "last_connected_at";
    private static final String K_DEDUPE = "dedupe_ids";
    private static final String K_HISTORY = "last_alerts";
    private static final String K_LAST_REMOTE = "last_remote_at";
    private static final String K_LAST_ALERT_TS = "last_alert_ts";
    private static final String K_LEVEL_PREFIX = "notify_level_";
    private static final String K_MANUAL_REVIEWED = "manual_popup_reviewed_v1";
    // Service and activity hold distinct Prefs wrappers over the same file.
    private static final Object CONFIG_LOCK = new Object();
    private static final Object ALERT_LOCK = new Object();

    // Activity and service share a process. Never restore a live socket from disk.
    private static volatile ConnectionStatus.Session session = new ConnectionStatus.Session();
    private final TokenStore tokens;
    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        tokens = new TokenStore(ctx);
        sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public String hubUrl() { return sp.getString(K_URL, ""); }

    // One critical section across Activity and Service. Never pair the old
    // secret with a new host if encrypting the replacement secret fails.
    public void saveConfig(String canonicalUrl, String token) throws Exception {
        synchronized (CONFIG_LOCK) {
            if (!token.isEmpty()) tokens.put(token);
            sp.edit().putString(K_URL, canonicalUrl).apply();
        }
    }

    static final class Config {
        final String url, token;
        Config(String url, String token) { this.url = url; this.token = token; }
    }

    Config configForConnection() {
        synchronized (CONFIG_LOCK) {
            return new Config(hubUrl(), tokens.get());
        }
    }

    public boolean enabled() { return sp.getBoolean(K_ENABLED, false); }
    public void setEnabled(boolean on) { sp.edit().putBoolean(K_ENABLED, on).apply(); }

    public ConnectionStatus connectionStatus() {
        return session.snapshot(enabled(), !hubUrl().isEmpty() && tokens.hasToken(),
                sp.getLong(K_LAST_CONNECTED, 0), sp.getLong(K_LAST_REMOTE, lastAlertTs()));
    }

    ConnectionStatus.Session beginSession() {
        session = new ConnectionStatus.Session();
        return session;
    }

    void markConnected(long now) {
        sp.edit().putLong(K_LAST_CONNECTED, now).apply();
    }

    /** Hub-side ts of the newest alert seen; sent as hello.since for replay. */
    public long lastAlertTs() { return sp.getLong(K_LAST_ALERT_TS, 0); }
    // Receipt time can fill a missing display timestamp, never a replay cursor.
    void recordRemoteTime(long ts, long displayTime) {
        synchronized (ALERT_LOCK) {
            long since = lastAlertTs();
            long next = AlertTime.nextSince(since, ts);
            long last = sp.getLong(K_LAST_REMOTE, since);
            if (next != since || displayTime > last) {
                sp.edit().putLong(K_LAST_ALERT_TS, next)
                        .putLong(K_LAST_REMOTE, Math.max(last, displayTime)).apply();
            }
        }
    }

    /** Presentation level for one alert kind; default per NotifyLevel. */
    public NotifyLevel levelFor(String kind) {
        return NotifyLevel.fromKey(kind, sp.getString(K_LEVEL_PREFIX + kind, null));
    }

    // The old Spinner saved the initial selection and user taps identically.
    // Only ask about that ambiguous value. An absent key already uses POPUP.
    boolean needsManualPopupChoice() {
        return NotifyLevel.VIBRATE.key.equals(sp.getString(K_LEVEL_PREFIX + "manual", null))
                && !sp.getBoolean(K_MANUAL_REVIEWED, false);
    }

    public void setLevel(String kind, NotifyLevel level) {
        SharedPreferences.Editor edit = sp.edit().putString(K_LEVEL_PREFIX + kind, level.key);
        if ("manual".equals(kind)) edit.putBoolean(K_MANUAL_REVIEWED, true);
        edit.apply();
    }

    public DedupeStore dedupeStore() {
        return new DedupeStore(System::currentTimeMillis, new DedupeStore.Storage() {
            @Override public String load() { return sp.getString(K_DEDUPE, ""); }
            @Override public void save(String data) {
                sp.edit().putString(K_DEDUPE, data).apply();
            }
        });
    }

    private AlertHistory loadHistory() {
        return new AlertHistory(sp.getString(K_HISTORY, ""));
    }

    public List<AlertHistory.Row> history() { return loadHistory().rows(); }

    private void updateHistory(Consumer<AlertHistory> change) {
        synchronized (ALERT_LOCK) {
            AlertHistory history = loadHistory();
            change.accept(history);
            sp.edit().putString(K_HISTORY, history.encode()).apply();
        }
    }

    public void addHistory(String id, String kind, long ts, String channel) {
        updateHistory(h -> h.add(id, kind, ts, channel));
    }

    public void setRead(String id, boolean read) {
        updateHistory(h -> h.setRead(id, read));
    }

    public void markAllRead() { updateHistory(AlertHistory::markAllRead); }
}
