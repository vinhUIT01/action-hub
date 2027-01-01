package app.actionhub;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Objects;

/**
 * Notification channels + alert/status notifications.
 * One channel per presentation LEVEL (see NotifyLevel), not per kind:
 * Android locks a channel's importance/sound/vibration at creation, so
 * per-kind tuning in-app works by routing each kind to a level channel.
 * The kind stays visible as a title prefix. Old per-kind channels from
 * earlier versions are deleted on upgrade.
 * No fullScreenIntent: HIGH allows System UI to show a heads-up and avoids
 * the USE_FULL_SCREEN_INTENT permission/policy surface.
 */
public final class Notifier {
    public static final String CH_STATUS = "hub_status";
    private static final int STATUS_NOTIF_ID = 1;
    private static final int ALERT_ID = 2;
    private static final int SUMMARY_ID = 3;
    private static final String GROUP = "actionhub_alerts";
    private static final String[] OLD_KIND_CHANNELS = {
            "kind_approval", "kind_manual", "kind_decision", "kind_test", "kind_info"};

    private Notifier() {}

    public static void ensureChannels(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;

        for (String old : OLD_KIND_CHANNELS) nm.deleteNotificationChannel(old);

        NotificationChannel status = new NotificationChannel(
                CH_STATUS, "Trạng thái kết nối hub", NotificationManager.IMPORTANCE_LOW);
        status.setDescription("Thông báo thường trực của dịch vụ giữ kết nối websocket tới hub");
        status.setShowBadge(false);
        nm.createNotificationChannel(status);

        NotificationChannel loud = new NotificationChannel(
                NotifyLevel.LOUD.channelId, "Cảnh báo kêu to",
                NotificationManager.IMPORTANCE_HIGH);
        loud.setDescription("Chuông + rung + popup heads-up");
        loud.enableVibration(true);
        loud.setVibrationPattern(new long[]{0, 400, 200, 400, 200, 600});
        loud.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
        nm.createNotificationChannel(loud);

        // High importance makes this eligible for heads-up without sound.
        NotificationChannel popup = new NotificationChannel(
                NotifyLevel.POPUP.channelId, "Cảnh báo rung và popup",
                NotificationManager.IMPORTANCE_HIGH);
        popup.setDescription("Rung + popup heads-up, không chuông");
        popup.enableVibration(true);
        popup.setVibrationPattern(new long[]{0, 250, 150, 250});
        popup.setSound(null, null);
        nm.createNotificationChannel(popup);

        // IMPORTANCE_DEFAULT never heads-up; vibrate with explicitly no sound.
        NotificationChannel vibrate = new NotificationChannel(
                NotifyLevel.VIBRATE.channelId, "Cảnh báo chỉ rung",
                NotificationManager.IMPORTANCE_DEFAULT);
        vibrate.setDescription("Chỉ rung, không chuông, không popup");
        vibrate.enableVibration(true);
        vibrate.setVibrationPattern(new long[]{0, 250, 150, 250});
        vibrate.setSound(null, null);
        nm.createNotificationChannel(vibrate);

        // IMPORTANCE_LOW: lands in the shade silently, no popup.
        NotificationChannel silent = new NotificationChannel(
                NotifyLevel.SILENT.channelId, "Cảnh báo lặng lẽ",
                NotificationManager.IMPORTANCE_LOW);
        silent.setDescription("Không chuông, không rung, không popup; vẫn hiện trong khay thông báo");
        silent.enableVibration(false);
        silent.setSound(null, null);
        nm.createNotificationChannel(silent);
    }

    /** Persistent foreground-service notification. */
    public static Notification statusNotification(Context ctx, String text) {
        Intent open = new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(ctx, CH_STATUS)
                .setSmallIcon(R.drawable.ic_stat_bell)
                .setContentTitle("ACTION Hub")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .build();
    }

    public static int statusNotificationId() { return STATUS_NOTIF_ID; }

    /**
     * Show one alert at the kind's configured level.
     * Tag = alert id, so a re-show replaces rather than stacks.
     * Returns false when the level is OFF (nothing posted).
     */
    public static synchronized boolean showAlert(Context ctx, String id, String kind,
                                    String title, String body, String url,
                                    NotifyLevel level, long eventTime) {
        if (level == null) level = NotifyLevel.defaultFor(kind);
        if (!level.postsNotification) return false;
        ensureChannels(ctx);
        Intent tap;
        if (url != null && (url.startsWith("https://") || url.startsWith("http://"))) {
            tap = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        } else {
            tap = new Intent(ctx, MainActivity.class);
        }
        tap.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx,
                id == null ? 0 : id.hashCode(), tap,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String safeTitle = title == null || title.isEmpty()
                ? NotifyLevel.kindLabelVi(kind)
                : "[" + NotifyLevel.kindLabelVi(kind) + "] " + title;
        Notification.Builder b = new Notification.Builder(ctx, level.channelId)
                .setSmallIcon(R.drawable.ic_stat_bell)
                .setContentTitle(safeTitle)
                .setContentText(body == null ? "" : body)
                .setStyle(new Notification.BigTextStyle().bigText(body == null ? "" : body))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setContentIntent(pi)
                .setGroup(GROUP)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .setSortKey(AlertTime.sortKey(eventTime))
                .setWhen(eventTime)
                .setShowWhen(true);
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return false;
        Notification child = b.build();
        nm.notify(id, ALERT_ID, child);
        updateSummary(ctx, nm, id, child);
        return true;
    }

    private static void updateSummary(Context ctx, NotificationManager nm,
                                      String tag, Notification child) {
        // The just-posted child can still be in the system queue. Include it
        // exactly once, even when replacing an older alert with the same tag.
        ArrayList<Notification> alerts = new ArrayList<>();
        NotificationChannel channel = nm.getNotificationChannel(child.getChannelId());
        if (channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE
                || !nm.areNotificationsEnabled()) return;
        alerts.add(child);
        for (StatusBarNotification active : nm.getActiveNotifications()) {
            Notification n = active.getNotification();
            if (active.getId() == ALERT_ID && GROUP.equals(n.getGroup())
                    && !Objects.equals(tag, active.getTag())) alerts.add(n);
        }
        // Some shades render the summary, others render the sorted children.
        alerts.sort(Comparator.comparingLong((Notification n) -> n.when).reversed());
        Notification.InboxStyle inbox = new Notification.InboxStyle();
        for (int i = 0; i < Math.min(6, alerts.size()); i++) {
            inbox.addLine(alerts.get(i).extras.getCharSequence(Notification.EXTRA_TITLE));
        }
        PendingIntent open = PendingIntent.getActivity(ctx, SUMMARY_ID,
                new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification latest = alerts.get(0);
        nm.notify(SUMMARY_ID, new Notification.Builder(ctx, NotifyLevel.SILENT.channelId)
                .setSmallIcon(R.drawable.ic_stat_bell)
                .setContentTitle("ACTION Hub")
                .setContentText(latest.extras.getCharSequence(Notification.EXTRA_TITLE))
                .setContentIntent(open)
                .setStyle(inbox)
                .setWhen(latest.when)
                .setGroup(GROUP)
                .setGroupSummary(true)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .setOnlyAlertOnce(true)
                .build());
    }

}
