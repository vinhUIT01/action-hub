package app.actionhub;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import static app.actionhub.HubUi.*;

public final class MainActivity extends Activity {
    private HubUi ui;
    private Prefs prefs;
    private TokenStore tokens;
    private AlertFeed feed;
    private HubSettings settings;
    private View[] pages;
    private final Button[] tabs = new Button[3];
    private static final int[] ICONS = {R.drawable.ic_grid, R.drawable.ic_history, R.drawable.ic_sliders};
    private int current;
    private TextView state, protocol, retry, connected, alert, attempts, ack;
    private Button setup;
    private HubUi.Signal signal;
    private ConnectionStatus.State shown;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            renderStatus(prefs.connectionStatus());
            handler.postDelayed(this, 1000);
        }
    };
    private final Runnable historyRefresh = new Runnable() {
        @Override public void run() {
            if (current != 2) feed.refresh();
            handler.postDelayed(this, 3000);
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = new Prefs(this);
        tokens = new TokenStore(this);
        ui = new HubUi(this);
        Notifier.ensureChannels(this);
        feed = new AlertFeed(ui, prefs);
        settings = new HubSettings(this, ui, prefs, tokens);
        pages = new View[]{scroll(dashboard()), feed.list, scroll(settings.content)};
        LinearLayout root = ui.column();
        root.setBackgroundColor(BG);
        for (View page : pages) ui.flex(root, page);
        ui.divider(root, 0);
        LinearLayout nav = ui.row();
        nav.setBackgroundColor(0xff111926);
        ui.pad(nav, 4, 6);
        String[] labels = {"Tổng quan", "Lịch sử", "Cài đặt"};
        for (int i = 0; i < tabs.length; i++) {
            final int index = i;
            Button tab = ui.button(labels[i], 0, MUTED, v -> selectTab(index));
            tab.setTextSize(13);
            tab.setCompoundDrawablePadding(ui.dp(4));
            ui.pad(tab, 3, 7);
            ui.flex(nav, tab);
            tabs[i] = tab;
        }
        ui.add(root, nav, 0);
        setContentView(root);
        selectTab(saved == null ? 0 : saved.getInt("page"));
        if (Build.VERSION.SDK_INT >= 33 && saved == null
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("page", current);
    }

    @Override protected void onResume() {
        super.onResume();
        // A force-stop or OEM boot restriction may have killed the worker
        // while keeping the user's opt-in. START is idempotent on a live service.
        if (prefs.connectionStatus().state == ConnectionStatus.State.OFFLINE) {
            HubService.start(this);
        }
        settings.refreshDevice();
        ticker.run();
        historyRefresh.run();
    }

    @Override protected void onPause() {
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(historyRefresh);
        super.onPause();
    }

    void selectTab(int index) {
        if (current == 2 && index != current) {
            getSystemService(InputMethodManager.class)
                    .hideSoftInputFromWindow(pages[2].getWindowToken(), 0);
            pages[2].clearFocus();
        }
        current = index;
        for (int i = 0; i < tabs.length; i++) {
            boolean active = i == index;
            pages[i].setVisibility(active ? View.VISIBLE : View.GONE);
            Button b = tabs[i];
            b.setSelected(active);
            int color = active ? AMBER : MUTED;
            b.setCompoundDrawables(null, ui.icon(ICONS[i], 23, color), null, null);
            b.setTextColor(color);
            ui.ripple(b, active ? tint(AMBER) : 0, 17);
        }
        if (index == 2) settings.refreshDevice();
        else feed.refresh();
        renderStatus(prefs.connectionStatus());
    }

    private ScrollView scroll(LinearLayout body) {
        ScrollView page = new ScrollView(this);
        page.setVerticalScrollBarEnabled(false);
        ui.pad(body, ui.gutter, 20);
        page.addView(body);
        return page;
    }

    private LinearLayout dashboard() {
        LinearLayout home = ui.column();
        TextView brand = ui.heading("ACTION Hub", 23);
        var bell = getDrawable(R.drawable.ic_launcher_foreground);
        bell.setBounds(0, 0, ui.dp(43), ui.dp(43));
        brand.setCompoundDrawables(bell, null, null, null);
        brand.setCompoundDrawablePadding(ui.dp(3));
        ui.add(home, brand, 0);
        settings.addManualChoice(home);

        LinearLayout hero = ui.column();
        var panel = ui.shape(0, 22, 0xff34455e);
        panel.setColors(new int[]{0xff21334c, 0xff152135});
        panel.setOrientation(GradientDrawable.Orientation.TL_BR);
        hero.setBackground(panel);
        ui.pad(hero, 18, 12);
        LinearLayout top = ui.row();
        LinearLayout status = ui.column();
        protocol = ui.text("WebSocket", 14, 0xffc4d2e4, true);
        state = ui.heading("", 24);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        retry = ui.text("", 14, AMBER, true);
        ui.add(status, protocol, 0);
        ui.add(status, state, 4);
        ui.add(status, retry, 4);
        ui.flex(top, status);
        signal = new HubUi.Signal(this);
        int size = ui.dp(ui.narrow ? 64 : 94);
        top.addView(signal, size, size);
        ui.add(hero, top, 3);
        ui.divider(hero, 10);
        Switch service = new Switch(this);
        service.setMinimumHeight(ui.dp(48));
        service.setText("Kết nối nền");
        service.setTextColor(INK);
        service.setTextSize(16);
        service.setChecked(prefs.enabled());
        service.setOnCheckedChangeListener((button, on) -> {
            prefs.setEnabled(on);
            if (on) HubService.start(this);
            else HubService.stop(this);
            renderStatus(prefs.connectionStatus());
        });
        ui.add(hero, service, 3);
        setup = ui.button("Thiết lập kết nối", AMBER, BG, v -> selectTab(2));
        ui.add(hero, setup, 3);
        ui.add(home, hero, 13);

        LinearLayout metrics = ui.column();
        metrics.setBackground(ui.shape(SURFACE, 18, LINE));
        ui.pad(metrics, 15, 14);
        connected = metric(metrics, "Kết nối gần nhất", R.drawable.ic_link);
        ui.divider(metrics, 10);
        alert = metric(metrics, "Cảnh báo gần nhất", R.drawable.ic_bell);
        ui.divider(metrics, 10);
        attempts = metric(metrics, "Số lần kết nối lại", R.drawable.ic_retry);
        ui.divider(metrics, 10);
        ack = metric(metrics, "Độ trễ ACK", R.drawable.ic_pulse);
        ui.add(home, metrics, 12);

        LinearLayout recent = ui.narrow ? ui.column() : ui.row();
        TextView title = ui.heading("Cảnh báo gần đây", 19);
        if (ui.narrow) ui.add(recent, title, 0);
        else ui.flex(recent, title);
        Button more = ui.button("Xem tất cả", 0, AMBER, v -> {
            feed.showAll();
            selectTab(1);
        });
        more.setCompoundDrawables(null, null, ui.icon(R.drawable.ic_arrow, 17, AMBER), null);
        ui.pad(more, 0, 4);
        ui.add(recent, more, 0);
        ui.add(home, recent, 12);
        ui.add(home, feed.preview, 4);
        return home;
    }

    private TextView metric(LinearLayout parent, String label, int icon) {
        LinearLayout line = ui.narrow ? ui.column() : ui.row();
        TextView name = ui.text(label, 13, MUTED, false);
        ui.leading(name, icon, 17, MUTED);
        TextView value = ui.text("", 14, INK, true);
        if (ui.narrow) {
            ui.add(line, name, 0);
            ui.add(line, value, 2);
        } else {
            ui.add(line, name, 0);
            value.setGravity(Gravity.END);
            value.setPadding(ui.dp(6), 0, 0, 0);
            ui.flex(line, value);
        }
        ui.add(parent, line, parent.getChildCount() == 0 ? 0 : 10);
        return value;
    }

    void renderStatus(ConnectionStatus s) {
        if (shown != s.state) {
            shown = s.state;
            int color = switch (s.state) {
                case CONNECTED -> MINT;
                case OFFLINE -> RED;
                case DISABLED -> MUTED;
                case CONNECTING -> BLUE;
                default -> AMBER;
            };
            var dot = ui.shape(color, 5, 0);
            dot.setBounds(0, 0, ui.dp(9), ui.dp(9));
            protocol.setCompoundDrawables(dot, null, null, null);
            protocol.setCompoundDrawablePadding(ui.dp(7));
            state.setText(s.state.labelVi);
            state.setTextColor(color);
            signal.setColor(color);
        }
        setup.setVisibility(prefs.hubUrl().isEmpty() || !tokens.hasToken() ? View.VISIBLE : View.GONE);
        long seconds = s.retrySeconds(SystemClock.elapsedRealtime());
        retry.setVisibility(seconds > 0 ? View.VISIBLE : View.GONE);
        if (seconds > 0) put(retry, "Thử lại sau " + seconds + " giây");
        put(connected, timestamp(s.lastConnectedAt));
        put(alert, timestamp(s.lastAlertAt));
        put(attempts, String.valueOf(s.retryCount));
        put(ack, s.ackRttMs < 0 ? "Chưa có" : s.ackRttMs + " ms");
    }

    private static String timestamp(long ts) {
        return ts > 0 ? AlertTime.absolute(ts) : "Chưa có";
    }

    private static void put(TextView tv, String value) {
        if (!value.contentEquals(tv.getText())) tv.setText(value);
    }
}
