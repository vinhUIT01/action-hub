package app.actionhub;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/** A bounded snapshot of bell metadata. No message text, click URL or credentials. */
public final class AlertHistory {
    public static final int LIMIT = 100;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Comparator<Row> ORDER = Comparator.comparingLong((Row r) -> r.ts)
            .reversed().thenComparing(r -> r.id);
    private final List<Row> rows = new ArrayList<>();

    public static final class Row {
        public final String id, kind, channel;
        public final long ts;
        public final boolean read;

        private Row(String id, String kind, long ts, String channel, boolean read) {
            this.id = id;
            this.kind = kind;
            this.ts = ts;
            this.channel = channel;
            this.read = read;
        }
    }

    /** Old four-field rows have no read flag. Ignore legacy replay log entries. */
    public AlertHistory(String data) {
        if (data == null || data.isEmpty()) return;
        for (String line : data.split("\n")) {
            String[] p = line.split("\\|", -1);
            if (p.length != 4 && p.length != 5) continue;
            if (p.length == 5 && !"0".equals(p[4]) && !"1".equals(p[4])) continue;
            try {
                insert(new Row(p[0], p[1], Long.parseLong(p[2]), p[3],
                        p.length == 5 && "1".equals(p[4])));
            } catch (NumberFormatException ignored) { /* skip corrupt row */ }
        }
    }

    public List<Row> rows() { return Collections.unmodifiableList(rows); }

    public boolean add(String id, String kind, long ts, String channel) {
        return insert(new Row(id, kind, ts, channel, false));
    }

    private boolean insert(Row row) {
        if (row.id == null || !ID.matcher(row.id).matches()
                || !Arrays.asList(NotifyLevel.KINDS).contains(row.kind)
                || row.ts <= 0 || row.ts > 253402300799999L
                || !("websocket".equals(row.channel) || "websocket-tắt".equals(row.channel)
                || "local-test".equals(row.channel) || "local-test-tắt".equals(row.channel))) {
            return false;
        }
        for (Row r : rows) if (r.id.equals(row.id)) return false;
        int index = -Collections.binarySearch(rows, row, ORDER) - 1;
        if (index >= LIMIT) return false;
        rows.add(index, row);
        if (rows.size() > LIMIT) rows.remove(LIMIT);
        return true;
    }

    public void setRead(String id, boolean read) {
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.id.equals(id) && r.read != read) {
                rows.set(i, new Row(r.id, r.kind, r.ts, r.channel, read));
                return;
            }
        }
    }

    public void markAllRead() {
        rows.replaceAll(r -> r.read ? r : new Row(r.id, r.kind, r.ts, r.channel, true));
    }

    public String encode() {
        StringBuilder out = new StringBuilder();
        for (Row r : rows) {
            out.append(r.id).append('|').append(r.kind).append('|').append(r.ts)
                    .append('|').append(r.channel).append('|').append(r.read ? '1' : '0')
                    .append('\n');
        }
        return out.toString();
    }
}
