package app.actionhub;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Settings UI, programmatic views (no androidx / no layout XML needed). */
public final class MainActivity extends Activity {
    private Prefs prefs;
    private TokenStore tokenStore;
    private EditText urlField;
    private EditText tokenField;
    private Switch enableSwitch;
    private TextView statusText;
    private TextView historyText;
    private TextView batteryText;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refreshStatus();
            handler.postDelayed(this, 2_000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        tokenStore = new TokenStore(this);
        Notifier.ensureChannels(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        handler.postDelayed(refresher, 2_000);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresher);
        super.onPause();
    }

    private ScrollView buildUi() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        root.addView(title("ACTION Hub"));
        root.addView(body("Giữ kết nối websocket tới hub để nhận cảnh báo "
                + "approval/manual/decision tức thì, không qua Google/FCM."));

        root.addView(label("Hub URL (https)"));
        urlField = new EditText(this);
        urlField.setHint("https://hub.example.com");
        urlField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlField.setText(prefs.hubUrl());
        root.addView(urlField);
        root.addView(body("App tự suy ra wss://<host>/ws và POST /ack từ URL này."));

        root.addView(label("App token"));
        tokenField = new EditText(this);
        tokenField.setHint(tokenStore.hasToken()
                ? "Đã lưu token — để trống nếu không đổi"
                : "Dán APP_TOKEN của hub");
        tokenField.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(tokenField);
        root.addView(body("Token được mã hoá bằng khoá AndroidKeyStore (AES-GCM), "
                + "không lưu dạng rõ."));

        Button save = new Button(this);
        save.setText("Lưu cấu hình");
        save.setOnClickListener(v -> saveConfig());
        root.addView(save);

        Button clearToken = new Button(this);
        clearToken.setText("Xoá token đã lưu");
        clearToken.setOnClickListener(v -> {
            tokenStore.clear();
            tokenField.setHint("Dán APP_TOKEN của hub");
            toast("Đã xoá token");
            if (prefs.enabled()) HubService.restart(this);
        });
        root.addView(clearToken);

        enableSwitch = new Switch(this);
        enableSwitch.setText("Bật kết nối hub (dịch vụ nền)");
        enableSwitch.setChecked(prefs.enabled());
        enableSwitch.setOnCheckedChangeListener((button, checked) -> {
            prefs.setEnabled(checked);
            if (checked) {
                HubService.start(this);
                toast("Đã bật dịch vụ hub");
            } else {
                HubService.stop(this);
                toast("Đã tắt dịch vụ hub");
            }
            refreshStatus();
        });
        root.addView(enableSwitch);

        root.addView(label("Mức thông báo theo loại"));
        root.addView(body("Mỗi loại chọn một mức, áp dụng ngay cho cảnh báo "
                + "tiếp theo. Lặng lẽ = vẫn nhận vào khay thông báo nhưng "
                + "không chuông, không rung, không popup."));
        for (String kind : NotifyLevel.KINDS) {
            root.addView(body(NotifyLevel.kindLabelVi(kind) + " (" + kind + ")"));
            Spinner spinner = new Spinner(this);
            String[] labels = new String[NotifyLevel.values().length];
            for (int i = 0; i < labels.length; i++) {
                labels[i] = NotifyLevel.values()[i].labelVi;
            }
            spinner.setAdapter(new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_dropdown_item, labels));
            spinner.setSelection(prefs.levelFor(kind).ordinal());
            spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent,
                        android.view.View view, int position, long id) {
                    prefs.setLevel(kind, NotifyLevel.values()[position]);
                }
                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
            root.addView(spinner);
        }

        root.addView(label("Trạng thái"));
        statusText = body("");
        root.addView(statusText);

        Button test = new Button(this);
        test.setText("Gửi thông báo thử (local)");
        test.setOnClickListener(v -> {
            long now = System.currentTimeMillis();
            String id = "local-test-" + now;
            NotifyLevel level = prefs.levelFor("test");
            boolean posted = Notifier.showAlert(this, id, "test", "Kiểm tra ACTION Hub",
                    "Thông báo thử ở mức: " + level.labelVi, null, level, now);
            if (!posted) toast("Loại Kiểm tra đang tắt (OFF) nên không hiện thông báo");
            prefs.addHistory(id, "test", now, posted ? "local-test" : "local-test-tắt");
            refreshStatus();
        });
        root.addView(test);

        root.addView(label("Pin / chạy nền (HyperOS)"));
        batteryText = body("");
        root.addView(batteryText);
        Button battery = new Button(this);
        battery.setText("Xin miễn tối ưu pin");
        battery.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            try {
                startActivity(i);
            } catch (Exception e) {
                toast("Không mở được màn hình pin: " + e.getMessage());
            }
        });
        root.addView(battery);
        root.addView(body("Trên HyperOS cần thêm 3 bước thủ công, nếu không máy sẽ "
                + "giết kết nối khi tắt màn hình lâu:\n"
                + "1) Cài đặt → Ứng dụng → ACTION Hub → Tự khởi động (Autostart): BẬT.\n"
                + "2) Tiết kiệm pin của ứng dụng → Không hạn chế (No restrictions).\n"
                + "3) Mở màn hình đa nhiệm, vuốt xuống / giữ thẻ ACTION Hub → khoá "
                + "(biểu tượng ổ khoá) để không bị dọn khỏi recents.\n"
                + "Ngoài ra cho phép thông báo và tắt \"Tạm dừng ứng dụng khi không dùng\" "
                + "nếu có."));

        root.addView(label("Cảnh báo gần nhất"));
        historyText = body("");
        root.addView(historyText);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private void saveConfig() {
        String rawUrl = urlField.getText().toString().trim();
        HubUrl parsed;
        try {
            parsed = HubUrl.parse(rawUrl);
        } catch (IllegalArgumentException e) {
            toast(e.getMessage());
            return;
        }
        prefs.setHubUrl(parsed.baseDisplay());
        urlField.setText(parsed.baseDisplay());

        String token = tokenField.getText().toString().trim();
        if (!token.isEmpty()) {
            try {
                tokenStore.put(token);
            } catch (Exception e) {
                toast("Không lưu được token (KeyStore): " + e.getMessage());
                return;
            }
            tokenField.setText("");
            tokenField.setHint("Đã lưu token — để trống nếu không đổi");
        }
        toast("Đã lưu. Websocket: " + parsed.wsDisplay());
        if (prefs.enabled()) HubService.restart(this);
        refreshStatus();
    }

    private void refreshStatus() {
        if (statusText == null) return;
        String status = prefs.status();
        String label;
        switch (status) {
            case Prefs.STATUS_CONNECTED: label = "Đã kết nối"; break;
            case Prefs.STATUS_RECONNECTING: label = "Đang kết nối lại…"; break;
            case Prefs.STATUS_UNCONFIGURED: label = "Chưa cấu hình đủ"; break;
            default: label = "Đã tắt";
        }
        StringBuilder sb = new StringBuilder(label);
        long since = prefs.statusSince();
        if (since > 0) sb.append(" (từ ").append(fmtTime(since)).append(')');
        String err = prefs.lastError();
        if (err != null && !err.isEmpty()) sb.append("\nLỗi gần nhất: ").append(err);
        if (!prefs.hubUrl().isEmpty()) {
            try {
                sb.append("\n").append(HubUrl.parse(prefs.hubUrl()).wsDisplay());
            } catch (IllegalArgumentException ignored) { /* shown via status */ }
        }
        sb.append("\nToken: ").append(tokenStore.hasToken() ? "đã lưu" : "chưa có");
        statusText.setText(sb.toString());

        PowerManager pm = getSystemService(PowerManager.class);
        boolean exempt = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        batteryText.setText(exempt
                ? "Đã được miễn tối ưu pin."
                : "Chưa được miễn tối ưu pin — kết nối có thể bị ngắt khi máy ngủ sâu.");

        List<AlertHistory.Row> rows = prefs.history();
        if (rows.isEmpty()) {
            historyText.setText("Chưa có cảnh báo nào.");
        } else {
            StringBuilder hb = new StringBuilder();
            for (AlertHistory.Row r : rows) {
                hb.append(fmtTime(r.ts)).append(" · ").append(r.kind)
                        .append(" · ").append(r.channel)
                        .append("\n    id=").append(r.id).append('\n');
            }
            historyText.setText(hb.toString().trim());
        }
    }

    private static String fmtTime(long ts) {
        return new SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
                .format(new Date(ts));
    }

    private TextView title(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(24);
        return tv;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(16);
        tv.setPadding(0, dp(20), 0, dp(4));
        return tv;
    }

    private TextView body(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setPadding(0, dp(4), 0, dp(4));
        return tv;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
