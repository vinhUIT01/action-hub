package app.actionhub;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers recently shown alert ids so the same alert arriving over a
 * second channel (Web Push fallback, websocket replay after
 * reconnect) is not notified twice. Pure logic with injected clock and
 * storage; the Android side supplies a SharedPreferences-backed Storage.
 *
 * Keeps the newest {@link #MAX_IDS} ids and drops entries older than
 * {@link #TTL_MS}. Serialized form: one "id\ttimestamp" per line, oldest
 * first. Ids must not contain tab/newline (hub ids are opaque tokens;
 * such ids are sanitized on insert).
 */
public final class DedupeStore {
    public static final int MAX_IDS = 200;
    public static final long TTL_MS = 7L * 24 * 3600 * 1000;

    public interface Clock { long nowMs(); }

    public interface Storage {
        String load();          // may return null/empty
        void save(String data);
    }

    private final Clock clock;
    private final Storage storage;
    private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>();

    public DedupeStore(Clock clock, Storage storage) {
        this.clock = clock;
        this.storage = storage;
        String data = storage.load();
        if (data != null) {
            for (String line : data.split("\n")) {
                int tab = line.lastIndexOf('\t');
                if (tab <= 0) continue;
                try {
                    seen.put(line.substring(0, tab), Long.parseLong(line.substring(tab + 1)));
                } catch (NumberFormatException ignored) { /* skip corrupt line */ }
            }
        }
        prune(clock.nowMs());
    }

    /**
     * Record {@code id}. Returns true when it is new (caller should show
     * the notification), false when it is a duplicate (ACK only).
     */
    public synchronized boolean checkAndAdd(String id) {
        if (id == null || id.isEmpty()) return true; // nothing to dedupe on
        String key = sanitize(id);
        long now = clock.nowMs();
        prune(now);
        if (seen.containsKey(key)) {
            // Refresh position/timestamp so a replay loop cannot age it out.
            seen.remove(key);
            seen.put(key, now);
            persist();
            return false;
        }
        seen.put(key, now);
        while (seen.size() > MAX_IDS) {
            Iterator<String> it = seen.keySet().iterator();
            it.next();
            it.remove();
        }
        persist();
        return true;
    }

    public synchronized boolean contains(String id) {
        return id != null && seen.containsKey(sanitize(id));
    }

    public synchronized int size() { return seen.size(); }

    private void prune(long now) {
        Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > TTL_MS) it.remove();
            else break; // insertion-ordered by time
        }
        while (seen.size() > MAX_IDS) {
            Iterator<String> keys = seen.keySet().iterator();
            keys.next();
            keys.remove();
        }
    }

    private void persist() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> e : seen.entrySet()) {
            sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        storage.save(sb.toString());
    }

    static String sanitize(String id) {
        return id.replace('\t', '_').replace('\n', '_').replace('\r', '_');
    }
}
