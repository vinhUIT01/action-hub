package app.actionhub;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/** SharedPreferences wrapper: config, connection status, dedupe, history. */
public final class Prefs {
    private static final String FILE = "actionhub";
    private static final String K_URL = "hub_url";
    private static final String K_ENABLED = "enabled";
    private static final String K_STATUS = "status";
    private static final String K_STATUS_SINCE = "status_since";
    private static final String K_LAST_ERROR = "last_error";
    private static final String K_DEDUPE = "dedupe_ids";
    private static final String K_HISTORY = "last_alerts";
    private static final String K_LAST_ALERT_TS = "last_alert_ts";
    private static final String K_LEVEL_PREFIX = "notify_level_";
    private static final int HISTORY_MAX = 20;

    public static final String STATUS_CONNECTED = "connected";
    public static final String STATUS_RECONNECTING = "reconnecting";
    public static final String STATUS_STOPPED = "stopped";
    public static final String STATUS_UNCONFIGURED = "unconfigured";

    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public String hubUrl() { return sp.getString(K_URL, ""); }
    public void setHubUrl(String url) { sp.edit().putString(K_URL, url).apply(); }

    public boolean enabled() { return sp.getBoolean(K_ENABLED, false); }
    public void setEnabled(boolean on) { sp.edit().putBoolean(K_ENABLED, on).apply(); }

    public String status() { return sp.getString(K_STATUS, STATUS_STOPPED); }
    public long statusSince() { return sp.getLong(K_STATUS_SINCE, 0); }
    public String lastError() { return sp.getString(K_LAST_ERROR, ""); }

    public void setStatus(String status, String error) {
        sp.edit()
                .putString(K_STATUS, status)
                .putLong(K_STATUS_SINCE, System.currentTimeMillis())
                .putString(K_LAST_ERROR, error == null ? "" : error)
                .apply();
    }

    /** Hub-side ts of the newest alert seen; sent as hello.since for replay. */
    public long lastAlertTs() { return sp.getLong(K_LAST_ALERT_TS, 0); }
    public void setLastAlertTs(long ts) {
        if (ts > lastAlertTs()) sp.edit().putLong(K_LAST_ALERT_TS, ts).apply();
    }

    /** Presentation level for one alert kind; default per NotifyLevel. */
    public NotifyLevel levelFor(String kind) {
        return NotifyLevel.fromKey(kind, sp.getString(K_LEVEL_PREFIX + kind, null));
    }

    public void setLevel(String kind, NotifyLevel level) {
        sp.edit().putString(K_LEVEL_PREFIX + kind, level.key).apply();
    }

    public DedupeStore dedupeStore() {
        return new DedupeStore(System::currentTimeMillis, new DedupeStore.Storage() {
            @Override public String load() { return sp.getString(K_DEDUPE, ""); }
            @Override public void save(String data) {
                sp.edit().putString(K_DEDUPE, data).apply();
            }
        });
    }

    /** One history row: id, kind, epoch ms, channel ("websocket", "websocket-trùng", "local-test"). */
    public static final class HistoryRow {
        public final String id, kind, channel;
        public final long ts;
        HistoryRow(String id, String kind, long ts, String channel) {
            this.id = id; this.kind = kind; this.ts = ts; this.channel = channel;
        }
    }

    public synchronized void addHistory(String id, String kind, long ts, String channel) {
        List<HistoryRow> rows = history();
        rows.add(0, new HistoryRow(clean(id), clean(kind), ts, clean(channel)));
        while (rows.size() > HISTORY_MAX) rows.remove(rows.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (HistoryRow r : rows) {
            sb.append(r.id).append('|').append(r.kind).append('|')
                    .append(r.ts).append('|').append(r.channel).append('\n');
        }
        sp.edit().putString(K_HISTORY, sb.toString()).apply();
    }

    public List<HistoryRow> history() {
        List<HistoryRow> rows = new ArrayList<>();
        String data = sp.getString(K_HISTORY, "");
        if (data == null || data.isEmpty()) return rows;
        for (String line : data.split("\n")) {
            String[] p = line.split("\\|", -1);
            if (p.length != 4) continue;
            try {
                rows.add(new HistoryRow(p[0], p[1], Long.parseLong(p[2]), p[3]));
            } catch (NumberFormatException ignored) { /* skip corrupt row */ }
        }
        return rows;
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('|', '_').replace('\n', '_');
    }
}
