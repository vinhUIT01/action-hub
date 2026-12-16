package app.actionhub;

/**
 * Adaptive websocket ping cadence (pure logic, JVM-tested).
 *
 * Cellular NAT mappings typically expire in a few minutes, Wi-Fi ones last
 * much longer, so ping more often on cellular. Pong deadline is short:
 * a live path answers in well under a second; 15s of silence means the
 * socket is half-open and reconnecting beats waiting.
 */
public final class PingPolicy {
    public static final long PING_WIFI_MS = 120_000L;
    public static final long PING_CELLULAR_MS = 50_000L;
    public static final long PONG_TIMEOUT_MS = 15_000L;
    /** Text frame answered by the Durable Object auto-response. */
    public static final String PING_FRAME = "__ping";
    public static final String PONG_FRAME = "__pong";

    private PingPolicy() {}

    public static long pingIntervalMs(boolean cellular) {
        return cellular ? PING_CELLULAR_MS : PING_WIFI_MS;
    }

    /** Watchdog: silence beyond one Wi-Fi cycle + pong deadline + slack. */
    public static boolean watchdogShouldReconnect(long silenceMs) {
        return silenceMs > PING_WIFI_MS + PONG_TIMEOUT_MS + 60_000L;
    }
}
