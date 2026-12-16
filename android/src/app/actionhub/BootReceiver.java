package app.actionhub;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restart the hub connection after reboot when the user left it enabled. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        Prefs prefs = new Prefs(context);
        if (!prefs.enabled() || prefs.hubUrl().isEmpty()
                || !new TokenStore(context).hasToken()) {
            return;
        }
        try {
            HubService.start(context);
        } catch (Exception e) {
            // ForegroundServiceStartNotAllowedException (Android 12+ background
            // FGS restrictions, aggressive OEM builds): BOOT_COMPLETED is
            // normally exempt, but if the OEM blocks it, leave a visible
            // fallback notification the user can tap to start manually
            // instead of dying silently.
            Notifier.ensureChannels(context);
            Intent open = new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(context, 7, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(context, Notifier.CH_STATUS)
                    .setSmallIcon(R.drawable.ic_stat_bell)
                    .setContentTitle("ACTION Hub chưa tự khởi động được")
                    .setContentText("Chạm để mở app và bật lại kết nối hub")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(Notifier.statusNotificationId() + 1, n);
        }
    }
}
