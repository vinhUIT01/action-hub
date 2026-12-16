package app.actionhub;

import java.util.Random;

/**
 * Exponential reconnect backoff with jitter. Pure logic, JVM-testable.
 * Base 1s, doubling per consecutive failure, capped at 5 minutes.
 * Jitter: uniform in [cap/2, cap] ("equal jitter") so a fleet of clients
 * does not reconnect in lockstep, while never waiting less than half.
 */
public final class BackoffPolicy {
    public static final long BASE_MS = 1_000L;
    public static final long MAX_MS = 5 * 60_000L;

    private int attempt;

    public synchronized void reset() { attempt = 0; }

    public synchronized int attempt() { return attempt; }

    /** Un-jittered ceiling for the next delay, then advance the attempt. */
    public synchronized long nextCeilingMs() {
        long ceiling = BASE_MS << Math.min(attempt, 20);
        if (ceiling <= 0 || ceiling > MAX_MS) ceiling = MAX_MS;
        attempt++;
        return ceiling;
    }

    /** Next delay with jitter, advancing the attempt counter. */
    public long nextDelayMs(Random random) {
        long ceiling = nextCeilingMs();
        long half = ceiling / 2;
        // nextLong(bound) needs bound > 0; half >= 500 here.
        return half + (long) (random.nextDouble() * (half + 1));
    }
}
