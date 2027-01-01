package app.actionhub;

import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import static app.actionhub.HubUi.*;

final class HubSettings {
    private final MainActivity activity;
    private final HubUi ui;
    private final Prefs prefs;
    private final TokenStore tokens;
    final LinearLayout content;
    private final EditText url, token;
    private final TextView hint, battery;
    private TextView manualLevel;
    private LinearLayout manualChoice;
    private final Button clear, request, permission;

    HubSettings(MainActivity activity, HubUi ui, Prefs prefs, TokenStore tokens) {
        this.activity = activity;
        this.ui = ui;
        this.prefs = prefs;
        this.tokens = tokens;
        content = ui.column();
        content.setFocusableInTouchMode(true);
        ui.add(content, ui.heading("Cài đặt", 28), 0);
        LinearLayout config = section("Kết nối Hub");
        url = field(config, "Địa chỉ Hub", "https://hub.example.com", false);
        url.setText(prefs.hubUrl());
        token = field(config, "Token ứng dụng", "Nhập APP_TOKEN", true);
        hint = ui.text("", 13, MUTED, false);
        ui.leading(hint, R.drawable.ic_lock, 16, MUTED);
        ui.add(config, hint, 7);
        Button save = ui.button("Lưu cấu hình", AMBER, BG, v -> saveConfig());
        save.setTag("save-config");
        ui.add(config, save, 16);
        clear = ui.button("Xóa token đã lưu", 0, RED, v -> confirmDelete());
        ui.add(config, clear, 3);
        tokenState();

        LinearLayout levels = section("Mức thông báo");
        ui.add(levels, ui.text("Chạm vào từng loại để thay đổi mức cho cảnh báo tiếp theo.",
                14, MUTED, false), 0);
        for (String kind : NotifyLevel.KINDS) {
            ui.divider(levels, 8);
            LinearLayout row = ui.narrow ? ui.column() : ui.row();
            ui.ripple(row, 0, 10);
            ui.pad(row, 0, 7);
            LinearLayout label = ui.column();
            ui.add(label, ui.text(NotifyLevel.kindLabelVi(kind), 16, INK, true), 0);
            label.addView(ui.badge(kind), -2, -2);
            TextView selected = ui.text(shortName(prefs.levelFor(kind)), 14, MUTED, true);
            if ("manual".equals(kind)) manualLevel = selected;
            selected.setCompoundDrawables(null, null, ui.icon(R.drawable.ic_arrow, 18, MUTED), null);
            selected.setCompoundDrawablePadding(ui.dp(4));
            if (ui.narrow) ui.add(row, label, 0);
            else ui.flex(row, label);
            ui.add(row, selected, 6);
            row.setOnClickListener(v -> chooseLevel(kind, selected));
            ui.add(levels, row, 6);
        }
        ui.add(levels, ui.button("Gửi thông báo thử trên máy", tint(AMBER), AMBER,
                v -> localTest()), 12);
        LinearLayout device = section("Quyền và chạy nền");
        permission = ui.button("", LINE, INK, v -> open(new Intent(
                Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())));
        ui.add(device, permission, 0);
        battery = ui.text("", 14, MUTED, false);
        ui.add(device, battery, 16);
        request = ui.button("Miễn tối ưu pin", LINE, INK, v -> open(new Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + activity.getPackageName()))));
        ui.add(device, request, 10);
        ui.divider(device, 16);
        ui.add(device, ui.heading("Duy trì kết nối trên HyperOS", 16), 14);
        ui.add(device, ui.text("1. Trong Cài đặt → Ứng dụng → ACTION Hub, bật Tự khởi động.\n\n"
                + "2. Trong Tiết kiệm pin của ứng dụng, chọn Không hạn chế.\n\n"
                + "3. Mở màn hình đa nhiệm, nhấn giữ thẻ ACTION Hub rồi chọn biểu tượng khóa.\n\n"
                + "Nếu có, hãy tắt “Tạm dừng ứng dụng khi không dùng”.", 14, MUTED, false), 8);
    }

    private LinearLayout section(String title) {
        ui.add(content, ui.heading(title, 19), 20);
        LinearLayout section = ui.column();
        section.setBackground(ui.shape(SURFACE, 18, LINE));
        ui.pad(section, 16, 16);
        ui.add(content, section, 10);
        return section;
    }

    private EditText field(LinearLayout parent, String name, String placeholder, boolean secret) {
        TextView label = ui.text(name, 15, INK, true);
        ui.add(parent, label, secret ? 16 : 0);
        EditText input = new EditText(activity);
        input.setId(View.generateViewId());
        label.setLabelFor(input.getId());
        input.setTag(secret ? "app-token" : "hub-url");
        input.setHint(placeholder);
        input.setTextSize(15);
        input.setHintTextColor(MUTED);
        input.setTextColor(INK);
        input.setBackground(ui.shape(BG, 12, LINE));
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | (secret
                ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_VARIATION_URI));
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                | (secret ? EditorInfo.IME_ACTION_DONE : EditorInfo.IME_ACTION_NEXT));
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        ui.pad(input, 12, 10);
        input.setMinimumHeight(ui.dp(50));
        input.setOnFocusChangeListener((v, focused) ->
                v.setBackground(ui.shape(BG, 12, focused ? AMBER : LINE)));
        ui.add(parent, input, 6);
        return input;
    }

    void refreshDevice() {
        boolean exempt = activity.getSystemService(PowerManager.class)
                .isIgnoringBatteryOptimizations(activity.getPackageName());
        battery.setText(exempt ? "Đã được miễn tối ưu pin."
                : "Tối ưu pin có thể ngắt kết nối khi máy ở chế độ ngủ.");
        request.setVisibility(exempt ? View.GONE : View.VISIBLE);
        permission.setText(canNotify() ? "Quản lý quyền thông báo" : "Bật quyền thông báo");
    }

    private boolean canNotify() {
        return activity.getSystemService(NotificationManager.class).areNotificationsEnabled();
    }

    private void open(Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (RuntimeException e) {
            toast("Không mở được cài đặt trên thiết bị này.");
        }
    }

    private void tokenState() {
        boolean saved = tokens.hasToken();
        hint.setText(saved ? "Đã mã hóa token. Để trống để giữ nguyên."
                : "Token được mã hóa trên thiết bị.");
        token.setHint(saved ? "••••••••" : "Nhập APP_TOKEN");
        clear.setVisibility(saved ? View.VISIBLE : View.GONE);
    }

    private void saveConfig() {
        String canonical;
        try {
            canonical = HubUrl.parse(url.getText().toString()).baseDisplay();
        } catch (IllegalArgumentException e) {
            url.setError("Nhập địa chỉ HTTPS hợp lệ, không kèm thông tin đăng nhập, truy vấn hoặc phần neo.");
            url.requestFocus();
            return;
        }
        String secret = token.getText().toString().trim();
        if (tokens.hasToken() && secret.isEmpty() && !prefs.hubUrl().equals(canonical)) {
            new AlertDialog.Builder(activity).setTitle("Dùng lại token đã lưu?")
                    .setMessage("Ứng dụng sẽ gửi token hiện tại đến địa chỉ Hub mới khi kết nối. "
                            + "Chỉ tiếp tục nếu bạn tin cậy địa chỉ này.")
                    .setNegativeButton("Hủy", null)
                    .setPositiveButton("Dùng lại", (dialog, which) -> save(canonical, secret))
                    .show();
        } else {
            save(canonical, secret);
        }
    }

    private void save(String canonical, String secret) {
        try {
            prefs.saveConfig(canonical, secret);
        } catch (Exception e) {
            toast("Không thể lưu cấu hình. Hãy thử lại.");
            return;
        }
        url.setText(canonical);
        token.setText("");
        tokenState();
        content.requestFocus();
        activity.getSystemService(InputMethodManager.class)
                .hideSoftInputFromWindow(content.getWindowToken(), 0);
        if (prefs.enabled()) HubService.restart(activity);
        toast(!tokens.hasToken() ? "Đã lưu địa chỉ. Cần thêm token để kết nối."
                : prefs.enabled() ? "Đã lưu cấu hình." : "Đã lưu. Bật kết nối nền trong Tổng quan.");
    }

    private void confirmDelete() {
        new AlertDialog.Builder(activity).setTitle("Xóa token đã lưu?")
                .setMessage("Bạn cần nhập lại token để tiếp tục nhận cảnh báo từ Hub.")
                .setNegativeButton("Hủy", null)
                .setPositiveButton("Xóa", (dialog, which) -> {
                    tokens.clear();
                    token.setText("");
                    tokenState();
                    if (prefs.enabled()) HubService.restart(activity);
                    toast("Đã xóa token.");
                }).show();
    }

    void addManualChoice(LinearLayout home) {
        if (!prefs.needsManualPopupChoice()) return;
        manualChoice = ui.column();
        ui.add(manualChoice, ui.heading("Cảnh báo cần thao tác tay", 18), 0);
        ui.add(manualChoice, ui.text("Hiện máy chỉ rung. Bạn có muốn hiện thêm thông báo nổi "
                + "khi có việc cần thao tác tay? Cả hai lựa chọn đều không đổ chuông.",
                15, MUTED, false), 6);
        Button popup = ui.button("Rung và popup", AMBER, BG,
                v -> selectLevel("manual", NotifyLevel.POPUP, manualLevel));
        popup.setTag("manual-popup");
        ui.add(manualChoice, popup, 10);
        Button keep = ui.button("Giữ chỉ rung", LINE, INK,
                v -> selectLevel("manual", NotifyLevel.VIBRATE, manualLevel));
        keep.setTag("manual-keep");
        ui.add(manualChoice, keep, 6);
        ui.add(home, manualChoice, 16);
    }

    private void selectLevel(String kind, NotifyLevel level, TextView selected) {
        prefs.setLevel(kind, level);
        selected.setText(shortName(level));
        if ("manual".equals(kind) && manualChoice != null) manualChoice.setVisibility(View.GONE);
    }

    private static String shortName(NotifyLevel level) {
        return switch (level) {
            case LOUD -> "Chuông và rung";
            case POPUP -> "Rung và popup";
            case VIBRATE -> "Chỉ rung";
            case SILENT -> "Im lặng";
            case OFF -> "Tắt";
        };
    }

    private void chooseLevel(String kind, TextView selected) {
        LinearLayout choices = ui.column();
        ui.pad(choices, 18, 10);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(choices);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(NotifyLevel.kindLabelVi(kind)).setView(scroll)
                .setNegativeButton("Hủy", null).create();
        for (NotifyLevel level : NotifyLevel.values()) {
            RadioButton choice = new RadioButton(activity);
            choice.setText(level.labelVi);
            choice.setTextSize(16);
            choice.setGravity(Gravity.CENTER_VERTICAL);
            choice.setChecked(prefs.levelFor(kind) == level);
            ui.pad(choice, 8, 12);
            choice.setMinimumHeight(ui.dp(52));
            choice.setOnClickListener(v -> {
                selectLevel(kind, level, selected);
                dialog.dismiss();
            });
            ui.add(choices, choice, 0);
        }
        dialog.show();
    }

    private void localTest() {
        long now = System.currentTimeMillis();
        String id = "local-test-" + now;
        NotifyLevel level = prefs.levelFor("test");
        boolean posted = Notifier.showAlert(activity, id, "test", "Kiểm tra ACTION Hub",
                "Thông báo thử trên máy", null, level, now);
        prefs.addHistory(id, "test", now, posted ? "local-test" : "local-test-tắt");
        toast(!posted ? "Loại Kiểm tra đang tắt. Đã ghi vào lịch sử."
                : canNotify() ? "Đã gửi thông báo thử trên máy." : "Hãy bật quyền thông báo.");
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
    }
}
