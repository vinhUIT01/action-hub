package app.actionhub;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

import static app.actionhub.HubUi.*;

/** Both the preview and the full history use the same ordered snapshot and row format. */
final class AlertFeed extends BaseAdapter {
    private final HubUi ui;
    private final Prefs prefs;
    final ListView list;
    final LinearLayout preview;
    private final Button all, unread, mark;
    private final List<AlertHistory.Row> visible = new ArrayList<>();
    private List<AlertHistory.Row> rows;
    private final Set<Long> busySeconds = new HashSet<>();
    private boolean unreadOnly;
    private long now;
    private ZoneId zone;

    AlertFeed(HubUi ui, Prefs prefs) {
        this.ui = ui;
        this.prefs = prefs;
        preview = ui.column();
        list = new ListView(ui.context);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setPadding(ui.dp(ui.gutter), 0, ui.dp(ui.gutter), ui.dp(16));
        list.setClipToPadding(false);

        LinearLayout header = ui.column();
        ui.add(header, ui.heading("Lịch sử", 28), 20);
        ui.add(header, ui.text("Mới nhất trước · Chạm để đổi trạng thái đọc", 14, MUTED, false), 4);
        LinearLayout filters = ui.row();
        all = ui.button("Tất cả", 0, INK, v -> filter(false));
        unread = ui.button("", 0, INK, v -> filter(true));
        ui.flex(filters, all);
        ui.flex(filters, unread);
        filters.setBackground(ui.shape(SURFACE, 15, 0));
        ui.pad(filters, 3, 3);
        ui.add(header, filters, 16);
        mark = ui.button("Đánh dấu tất cả đã đọc", 0, AMBER, v -> {
            prefs.markAllRead();
            refresh();
        });
        ui.leading(mark, R.drawable.ic_done, 20, AMBER);
        header.addView(mark);
        list.addHeaderView(header, null, false);
        list.setAdapter(this);
        list.setOnItemClickListener((parent, view, position, id) -> {
            int index = position - list.getHeaderViewsCount();
            if (index >= 0 && index < visible.size()) toggle(visible.get(index));
        });
    }

    void showAll() {
        filter(false);
        list.setSelection(0);
    }

    private void filter(boolean unreadOnly) {
        this.unreadOnly = unreadOnly;
        update();
    }

    private void toggle(AlertHistory.Row row) {
        prefs.setRead(row.id, !row.read);
        refresh();
    }

    void refresh() {
        List<AlertHistory.Row> snapshot = prefs.history();
        long time = System.currentTimeMillis();
        if (sameRows(snapshot) && time / 60000 == now / 60000
                && ZoneId.systemDefault().equals(zone)) return;
        rows = snapshot;
        busySeconds.clear();
        long previous = -1;
        for (var row : rows) {
            long second = row.ts / 1000;
            if (second == previous) busySeconds.add(second);
            previous = second;
        }
        now = time;
        zone = ZoneId.systemDefault();
        preview.removeAllViews();
        if (rows.isEmpty()) preview.addView(empty(false));
        for (int i = 0; i < Math.min(3, rows.size()); i++) {
            var item = rows.get(i);
            LinearLayout v = card(item);
            v.setOnClickListener(click -> toggle(item));
            ui.add(preview, v, i == 0 ? 0 : 8);
        }
        update();
    }

    private boolean sameRows(List<AlertHistory.Row> next) {
        if (rows == null || rows.size() != next.size()) return false;
        for (int i = 0; i < rows.size(); i++) {
            var a = rows.get(i);
            var b = next.get(i);
            if (a.ts != b.ts || a.read != b.read || !a.id.equals(b.id)
                    || !a.kind.equals(b.kind) || !a.channel.equals(b.channel)) return false;
        }
        return true;
    }

    private void update() {
        // Keep the first visible alert anchored when a newer one arrives above it.
        int first = list.getFirstVisiblePosition() - list.getHeaderViewsCount();
        String anchor = first >= 0 && first < visible.size() ? visible.get(first).id : null;
        int top = list.getChildCount() == 0 ? 0 : list.getChildAt(0).getTop();
        visible.clear();
        int count = 0;
        for (var item : rows) {
            if (!item.read) count++;
            if (!unreadOnly || !item.read) visible.add(item);
        }
        unread.setText("Chưa đọc (" + count + ")");
        mark.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        select(all, !unreadOnly);
        select(unread, unreadOnly);
        notifyDataSetChanged();
        if (anchor == null) return;
        for (int i = 0; i < visible.size(); i++) {
            if (visible.get(i).id.equals(anchor)) {
                list.setSelectionFromTop(i + list.getHeaderViewsCount(), top);
                break;
            }
        }
    }

    private void select(Button b, boolean selected) {
        b.setSelected(selected);
        b.setTextColor(selected ? AMBER : MUTED);
        ui.ripple(b, selected ? tint(AMBER) : 0, 12);
    }

    @Override public int getCount() { return Math.max(visible.size(), 1); }
    @Override public AlertHistory.Row getItem(int i) { return visible.isEmpty() ? null : visible.get(i); }
    @Override public long getItemId(int i) { return i; }
    @Override public boolean areAllItemsEnabled() { return false; }
    @Override public boolean isEnabled(int i) { return !visible.isEmpty(); }

    @Override public View getView(int i, View recycled, ViewGroup parent) {
        LinearLayout block = ui.column();
        if (visible.isEmpty()) {
            ui.add(block, empty(unreadOnly), 18);
            return block;
        }
        var item = visible.get(i);
        String day = AlertTime.day(item.ts, now);
        if (i == 0 || !AlertTime.day(visible.get(i - 1).ts, now).equals(day)) {
            ui.add(block, ui.heading(day, 17), 14);
        }
        LinearLayout card = card(item);
        card.setFocusable(false);
        ui.add(block, card, 9);
        return block;
    }

    private View empty(boolean readAll) {
        TextView msg = ui.text(readAll ? "Bạn đã đọc hết cảnh báo" : "Chưa có cảnh báo", 15, MUTED, true);
        msg.setCompoundDrawables(null, ui.icon(readAll ? R.drawable.ic_done : R.drawable.ic_bell,
                28, MUTED), null, null);
        msg.setCompoundDrawablePadding(ui.dp(10));
        msg.setGravity(Gravity.CENTER);
        msg.setBackground(ui.shape(SURFACE, 18, LINE));
        ui.pad(msg, 12, 24);
        return msg;
    }

    private LinearLayout card(AlertHistory.Row item) {
        LinearLayout card = ui.column();
        ui.ripple(card, SURFACE, 16);
        ui.pad(card, 15, 12);
        String kind = NotifyLevel.kindLabelVi(item.kind);
        String relative = AlertTime.relative(item.ts, now);
        String absolute = AlertTime.absolute(item.ts, busySeconds.contains(item.ts / 1000));
        String extra = (item.channel.startsWith("local") ? "Thử trên máy" : "")
                + (item.channel.endsWith("tắt") ? (item.channel.startsWith("local") ? " · " : "")
                + "Đã tắt thông báo" : "");
        String read = item.read ? "Đã đọc" : "Chưa đọc";
        card.setContentDescription(kind + ", " + item.kind + ", " + read + ", "
                + relative + ", " + absolute + ", " + extra);

        LinearLayout line = ui.row();
        ui.add(line, ui.badge(item.kind), 0);
        TextView time = ui.text(relative, 13, MUTED, false);
        time.setGravity(Gravity.END);
        ui.flex(line, time);
        if (!item.read) {
            View dot = new View(ui.context);
            dot.setBackground(ui.shape(AMBER, 5, 0));
            var p = new LinearLayout.LayoutParams(ui.dp(8), ui.dp(8));
            p.leftMargin = ui.dp(8);
            line.addView(dot, p);
        }
        ui.add(card, line, 0);
        ui.add(card, ui.text(kind, 16, item.read ? MUTED : INK, !item.read), 5);
        ui.add(card, ui.text(absolute, 14, MUTED, false), 1);
        if (!extra.isEmpty()) ui.add(card, ui.text(extra, 13, MUTED, false), 3);
        return card;
    }
}
