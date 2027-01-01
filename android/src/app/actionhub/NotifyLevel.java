package app.actionhub;

/**
 * Per-kind notification presentation level, chosen in-app by the user.
 * Pure logic (no Android deps) so it is unit-testable on the JVM.
 *
 * Android notification channels are immutable after creation (importance,
 * sound and vibration cannot be changed by the app afterwards), so the app
 * creates one channel per LEVEL instead of per kind, and switching a kind's
 * level just routes its next alert to a different pre-made channel:
 *   LOUD    -> level_loud    IMPORTANCE_HIGH    sound + vibrate + heads-up
 *   POPUP   -> level_popup   IMPORTANCE_HIGH    vibrate + heads-up, no sound
 *   VIBRATE -> level_vibrate IMPORTANCE_DEFAULT vibrate only, no sound,
 *                                               no heads-up
 *   SILENT  -> level_silent  IMPORTANCE_LOW     no sound/vibrate/heads-up,
 *                                               still lands in the shade
 *   OFF     -> not posted at all (still ACKed, flagged suppressed)
 */
public enum NotifyLevel {
    LOUD("loud", "Kêu to (chuông + rung + popup)", "level_loud", true),
    POPUP("popup", "Rung + popup (không chuông)", "level_popup", true),
    VIBRATE("vibrate", "Chỉ rung, không chuông, không popup", "level_vibrate", true),
    SILENT("silent", "Lặng lẽ (không chuông/rung/popup, vẫn vào khay)", "level_silent", true),
    OFF("off", "Tắt hẳn (không hiện thông báo)", null, false);

    /** Stable persisted value; never rename. */
    public final String key;
    /** Vietnamese label for the settings UI. */
    public final String labelVi;
    /** Notification channel id, or null when nothing is posted. */
    public final String channelId;
    public final boolean postsNotification;

    NotifyLevel(String key, String labelVi, String channelId, boolean posts) {
        this.key = key;
        this.labelVi = labelVi;
        this.channelId = channelId;
        this.postsNotification = posts;
    }

    /** All alert kinds, in settings-UI order. */
    public static final String[] KINDS = {"approval", "manual", "decision", "test", "info"};

    public static String kindLabelVi(String kind) {
        switch (kind == null ? "" : kind) {
            case "approval": return "Cần phê duyệt";
            case "manual": return "Cần thao tác tay";
            case "decision": return "Cần quyết định";
            case "test": return "Kiểm tra";
            default: return "Thông tin";
        }
    }

    /** Default level when the user has not chosen one for this kind. */
    public static NotifyLevel defaultFor(String kind) {
        switch (kind == null ? "" : kind) {
            case "approval": return LOUD;
            case "manual": return POPUP;
            case "decision": return VIBRATE;
            case "test": return SILENT;
            default: return SILENT; // info and anything unknown
        }
    }

    /** Parse a persisted key; null/unknown falls back to the kind default. */
    public static NotifyLevel fromKey(String kind, String key) {
        if (key != null) {
            for (NotifyLevel level : values()) {
                if (level.key.equals(key)) return level;
            }
        }
        return defaultFor(kind);
    }
}
