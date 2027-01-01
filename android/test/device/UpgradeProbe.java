package app.actionhub;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.Intent;
import android.view.View;
import android.os.Bundle;
import android.os.Build;

import android.service.notification.StatusBarNotification;

import java.util.UUID;

/** Separate test APK, installed only by the emulator script. Never ships in the client. */
public final class UpgradeProbe extends Instrumentation {
    private String stage;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        stage = args.getString("stage");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            Context context = getTargetContext();
            Prefs prefs = new Prefs(context);
            TokenStore tokens = new TokenStore(context);
            SharedPreferences encrypted = context.getSharedPreferences("actionhub_token", 0);
            SharedPreferences marker = context.getSharedPreferences("probe_fixture", 0);
            // Test only with a disposable fixture. Do not print it, even on failure.
            String fixture = UUID.nameUUIDFromBytes(("upgrade-probe-" + Build.FINGERPRINT)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            if ("seed".equals(stage)) {
                require(!tokens.hasToken() && prefs.hubUrl().isEmpty(), "requires clean test image");
                tokens.put(fixture);
                require(marker.edit().putString("iv", encrypted.getString("iv", null))
                        .putString("ct", encrypted.getString("ct", null)).commit(), "snapshot v1");
                long previous = System.currentTimeMillis() - 86_400_000L;
                // Exercise the actual installed 1.0 implementation, including its old row format.
                prefs.addHistory("previous", "info", previous, "websocket");
                prefs.setLevel("manual", NotifyLevel.SILENT);
                prefs.dedupeStore().checkAndAdd("previous");
                require(context.getSharedPreferences("actionhub", 0).edit()
                        .putString("hub_url", "https://hub.example.com")
                        .putLong("last_alert_ts", previous).putBoolean("enabled", false)
                        .putBoolean("emulator_fixture", true).commit(), "seed");
            } else {
                require(context.getSharedPreferences("actionhub", 0)
                        .getBoolean("emulator_fixture", false), "fixture missing");
                require(fixture.equals(tokens.get()), "decrypt before opening settings");
                Notifier.ensureChannels(context);
                NotificationManager nm = context.getSystemService(NotificationManager.class);
                NotificationChannel loud = nm.getNotificationChannel(NotifyLevel.LOUD.channelId);
                NotificationChannel vibrate = nm.getNotificationChannel(NotifyLevel.VIBRATE.channelId);
                NotificationChannel silent = nm.getNotificationChannel(NotifyLevel.SILENT.channelId);
                require(loud.getImportance() == NotificationManager.IMPORTANCE_HIGH
                        && loud.getSound() != null && loud.shouldVibrate(), "loud channel");
                require(vibrate.getImportance() == NotificationManager.IMPORTANCE_DEFAULT
                        && vibrate.getSound() == null && vibrate.shouldVibrate(), "vibrate channel");
                require(silent.getImportance() == NotificationManager.IMPORTANCE_LOW
                        && silent.getSound() == null && !silent.shouldVibrate(), "silent channel");
                NotificationChannel popup = nm.getNotificationChannel("level_popup");
                require(popup != null && popup.getImportance() == NotificationManager.IMPORTANCE_HIGH
                        && popup.getSound() == null && popup.shouldVibrate(), "manual popup channel");
                String directory = "Pictures/ActionHub-" + UUID.randomUUID();
                DashboardProbe.verify(this, prefs, stage, directory);
                result.putString("directory", directory);
            }
            require(fixture.equals(tokens.get()), "Keystore decryption");
            require(marker.getString("iv", "").equals(encrypted.getString("iv", null))
                    && marker.getString("ct", "").equals(encrypted.getString("ct", null)),
                    "blank save must not rewrite stored token");
            require("https://hub.example.com".equals(prefs.hubUrl()), "saved URL");
            require(prefs.levelFor("manual") == NotifyLevel.SILENT, "saved level");
            if ("verify".equals(stage)) {
                verifyManualMigration(context, context.getSystemService(NotificationManager.class));
                require(prefs.levelFor("manual") == NotifyLevel.SILENT, "restored saved level");
            }
            require(!prefs.enabled() && prefs.dedupeStore().contains("previous"), "service and dedupe");
            result.putString("result", "PASS " + stage);
            finish(Activity.RESULT_OK, result);
        } catch (Throwable t) {
            result.putString("result", "FAIL " + stage + " " + t.getClass().getSimpleName()
                    + (t instanceof AssertionError ? " " + t.getMessage() : ""));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void chooseManual(String tag) {
        waitForIdleSync();
        Activity activity = startActivitySync(new Intent(getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            runOnMainSync(() -> {
                View choice = activity.getWindow().getDecorView().findViewWithTag(tag);
                require(choice != null && choice.isShown(), "visible manual choice");
                require(choice.performClick() && !choice.isShown(), "one-time choice");
            });
        } finally {
            runOnMainSync(activity::finish);
            waitForIdleSync();
        }
    }

    private void verifyManualMigration(Context ctx, NotificationManager nm)
            throws InterruptedException {
        SharedPreferences sp = ctx.getSharedPreferences("actionhub", 0);
        String levelKey = "notify_level_manual";
        String reviewedKey = "manual_popup_reviewed_v1";
        boolean hadLevel = sp.contains(levelKey);
        String savedLevel = sp.getString(levelKey, null);
        boolean hadReviewed = sp.contains(reviewedKey);
        boolean savedReviewed = sp.getBoolean(reviewedKey, false);
        try {
            require(sp.edit().remove(levelKey).remove(reviewedKey).commit(), "clear manual choice");
            Prefs prefs = new Prefs(ctx);
            require(prefs.levelFor("manual") == NotifyLevel.POPUP
                    && !prefs.needsManualPopupChoice(), "new manual default");
            require(sp.edit().putString(levelKey, "vibrate").commit(), "seed legacy vibrate");
            require(prefs.levelFor("manual") == NotifyLevel.VIBRATE
                    && prefs.needsManualPopupChoice(), "legacy vibrate prompt");
            require(sp.edit().putBoolean(reviewedKey, false).commit(), "seed unreviewed");
            require(new Prefs(ctx).needsManualPopupChoice(), "false review prompts");
            chooseManual("manual-keep");
            prefs = new Prefs(ctx);
            require(prefs.levelFor("manual") == NotifyLevel.VIBRATE
                    && !prefs.needsManualPopupChoice(), "keep vibrate persists");
            require(sp.edit().remove(levelKey).remove(reviewedKey).commit(), "fresh settings");
            prefs.setLevel("manual", NotifyLevel.VIBRATE);
            require(!new Prefs(ctx).needsManualPopupChoice(), "explicit vibrate in settings");
            require(sp.edit().remove(reviewedKey).commit(), "reset review");
            require(prefs.needsManualPopupChoice(), "legacy prompt before opt in");
            chooseManual("manual-popup");
            prefs = new Prefs(ctx);
            require(prefs.levelFor("manual") == NotifyLevel.POPUP
                    && !prefs.needsManualPopupChoice(), "opt in persists");
            verifyTray(ctx, nm, prefs);
            for (NotifyLevel level : new NotifyLevel[]{NotifyLevel.LOUD, NotifyLevel.POPUP,
                    NotifyLevel.SILENT, NotifyLevel.OFF}) {
                require(sp.edit().putString(levelKey, level.key).remove(reviewedKey).commit(),
                        "seed other manual level");
                prefs = new Prefs(ctx);
                require(prefs.levelFor("manual") == level && !prefs.needsManualPopupChoice(),
                        "other manual level " + level.key);
            }
        } finally {
            SharedPreferences.Editor editor = sp.edit();
            if (hadLevel) editor.putString(levelKey, savedLevel); else editor.remove(levelKey);
            if (hadReviewed) editor.putBoolean(reviewedKey, savedReviewed); else editor.remove(reviewedKey);
            require(editor.commit(), "restore manual fixture");
        }
    }

    // Exercise framework records on the disposable AVD. System UI decides
    // whether a HIGH child actually floats on a particular phone.
    private static void verifyTray(Context ctx, NotificationManager nm, Prefs prefs) throws InterruptedException {
        String[] kinds = {"approval", "manual", "info", "test", "approval"};
        String[] channels = {"level_loud", "level_popup", "level_silent", "level_silent", "level_loud"};
        long base = System.currentTimeMillis() - 10000;
        int[] times = {1, 2, 3, 0, 4}; // delayed silent delivery, then another HIGH
        try {
            for (int i = 0; i < kinds.length; i++) {
                long when = base + times[i];
                Notifier.showAlert(ctx, "probe-" + i, kinds[i], "item-" + i, "", null,
                        "manual".equals(kinds[i]) ? prefs.levelFor("manual") : null, when);
                Notification child = null;
                Notification summary = null;
                for (int retry = 0; retry < 60; retry++) {
                    Thread.sleep(50);
                    for (StatusBarNotification record : nm.getActiveNotifications()) {
                        Notification n = record.getNotification();
                        if ("actionhub_alerts".equals(n.getGroup())) {
                            if (("probe-" + i).equals(record.getTag())) child = n;
                            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) summary = n;
                        }
                    }
                    if (child != null && summary != null
                            && summary.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) != null
                            && summary.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).length == i + 1)
                        break;
                }
                require(child != null && channels[i].equals(child.getChannelId()), "alert channel " + i);
                require(child.getGroupAlertBehavior() == Notification.GROUP_ALERT_CHILDREN
                        && child.fullScreenIntent == null && AlertTime.sortKey(when).equals(child.getSortKey()),
                        "child policy " + i);
                require(summary != null && "level_silent".equals(summary.getChannelId())
                        && summary.getGroupAlertBehavior() == Notification.GROUP_ALERT_CHILDREN
                        && (summary.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0, "quiet summary");
                CharSequence[] lines = summary.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
                require(lines != null && lines.length == i + 1, "summary count " + i);
                int pos = 0;
                for (int index : new int[]{4, 2, 1, 0, 3}) {
                    if (index <= i) require(lines[pos++].toString().endsWith("item-" + index),
                            "summary order " + i);
                }
            }
        } finally {
            nm.cancelAll(); // disposable fixture only
        }
    }

    static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
