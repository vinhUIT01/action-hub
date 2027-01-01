package app.actionhub;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Hub timestamps are epoch milliseconds. Presentation uses the device time zone. */
public final class AlertTime {
    private static final DateTimeFormatter FULL =
            DateTimeFormatter.ofPattern("HH:mm:ss · dd/MM/yyyy", Locale.ROOT);
    private static final DateTimeFormatter PRECISE =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS · dd/MM/yyyy", Locale.ROOT);
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ROOT);

    private AlertTime() {}

    /** Reject seconds, fractional timestamps and implausible clock skew before advancing since. */
    public static long serverTime(Object value, long receivedAt) {
        if (!(value instanceof Number)) return 0;
        Number number = (Number) value;
        long ts = number.longValue();
        return number.doubleValue() == ts && ts >= 946684800000L // 2000-01-01 UTC
                && ts <= receivedAt + 300_000L ? ts : 0;
    }

    public static long eventTime(long serverTime, long receivedAt) {
        return serverTime > 0 ? serverTime : receivedAt;
    }

    /** Android compares keys lexically within a group. Smaller keys come first. */
    public static String sortKey(long eventTime) {
        return String.format(Locale.ROOT, "%019d", Long.MAX_VALUE - eventTime);
    }

    public static long nextSince(long since, long serverTime) {
        return Math.max(since, serverTime);
    }

    public static String absolute(long ts) {
        return absolute(ts, false);
    }

    public static String absolute(long ts, boolean milliseconds) {
        return (milliseconds ? PRECISE : FULL)
                .format(Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()));
    }

    public static String day(long ts, long now) {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate date = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate();
        LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        if (date.equals(today)) return "Hôm nay";
        if (date.equals(today.minusDays(1))) return "Hôm qua";
        return DATE.format(date);
    }

    public static String relative(long ts, long now) {
        long minutes = (now - ts) / 60_000L;
        if (minutes < 1) return "Vừa xong";
        if (minutes < 60) return minutes + " phút trước";
        if (minutes < 1440) return minutes / 60 + " giờ trước";
        return minutes / 1440 + " ngày trước";
    }
}
