package app.actionhub;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Build;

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
            require(!prefs.enabled() && prefs.dedupeStore().contains("previous"), "service and dedupe");
            result.putString("result", "PASS " + stage);
            finish(Activity.RESULT_OK, result);
        } catch (Throwable t) {
            result.putString("result", "FAIL " + stage + " " + t.getClass().getSimpleName()
                    + (t instanceof AssertionError ? " " + t.getMessage() : ""));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
