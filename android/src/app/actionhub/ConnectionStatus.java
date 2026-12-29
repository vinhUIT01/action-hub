package app.actionhub;

import java.util.LinkedHashMap;

/** Immutable UI snapshot. Only historical timestamps survive process death. */
public final class ConnectionStatus {
    public enum State {
        DISABLED("Đã tắt"), UNCONFIGURED("Chưa cấu hình"), OFFLINE("Ngoại tuyến"),
        CONNECTING("Đang kết nối"), CONNECTED("Đã kết nối"), RECONNECTING("Đang kết nối lại");

        public final String labelVi;
        State(String labelVi) { this.labelVi = labelVi; }
    }

    public final State state;
    public final long lastConnectedAt, lastAlertAt; // epoch ms, 0 if unknown
    public final int retryCount; // attempts after the first in this service session
    public final long retryAtElapsed; // monotonic deadline or 0
    public final long ackRttMs; // -1 until the current socket receives a matching ack-ok

    public ConnectionStatus(State state, long lastConnectedAt, long lastAlertAt,
                            int retryCount, long retryAtElapsed, long ackRttMs) {
        this.state = state;
        this.lastConnectedAt = lastConnectedAt;
        this.lastAlertAt = lastAlertAt;
        this.retryCount = retryCount;
        this.retryAtElapsed = retryAtElapsed;
        this.ackRttMs = ackRttMs;
    }

    public long retrySeconds(long nowElapsed) {
        return (Math.max(0, retryAtElapsed - nowElapsed) + 999) / 1000;
    }

    /** Owned by one service run. Socket identity fences late callbacks after cancellation. */
    static final class Session {
        static final long HELLO_TIMEOUT_MS = 15_000;
        private static final int MAX_PENDING = 128;
        private static final class Pending {
            final long sentAt;
            int replies = 1;
            boolean ambiguous;
            Pending(long sentAt) { this.sentAt = sentAt; }
        }
        private final LinkedHashMap<String, Pending> pending = new LinkedHashMap<>();
        private State state = State.OFFLINE;
        private int attempts;
        private long deadline, helloDeadline;
        private long rtt = -1;
        private Object socket;

        synchronized ConnectionStatus snapshot(boolean enabled, boolean configured,
                                               long connectedAt, long alertAt) {
            State visible = !enabled ? State.DISABLED : !configured ? State.UNCONFIGURED : state;
            return new ConnectionStatus(visible, connectedAt, alertAt, Math.max(0, attempts - 1),
                    visible == State.RECONNECTING ? deadline : 0, visible == State.CONNECTED ? rtt : -1);
        }

        synchronized void disconnect(State next, long retryAt) {
            socket = null;
            pending.clear();
            helloDeadline = 0;
            rtt = -1;
            deadline = retryAt;
            state = next;
        }

        synchronized State connecting() {
            return attempts == 0 ? State.CONNECTING : State.RECONNECTING;
        }

        synchronized void begin(Object client) {
            disconnect(connecting(), 0);
            attempts++;
            socket = client;
        }

        synchronized void helloSent(Object client, long now) {
            if (client == socket) helloDeadline = now + HELLO_TIMEOUT_MS;
        }

        synchronized boolean helloExpired(Object client, long now) {
            return client == socket && helloDeadline != 0 && now >= helloDeadline;
        }

        synchronized boolean helloOk(Object client, long now) {
            if (client != socket || helloDeadline == 0 || now >= helloDeadline) return false;
            state = State.CONNECTED;
            helloDeadline = 0;
            return true;
        }

        synchronized void ackSent(Object client, String id, long now) {
            // Bound retained memory even if the server sends unusually large IDs.
            if (client != socket || id == null || id.isEmpty() || id.length() > 512) return;
            // Overlapping sends of the same ID have indistinguishable replies.
            Pending p = pending.get(id);
            if (p == null) pending.put(id, new Pending(now));
            else {
                p.replies++;
                p.ambiguous = true;
            }
            if (pending.size() > MAX_PENDING) pending.remove(pending.keySet().iterator().next());
        }

        synchronized void ackReply(Object client, String id, boolean ok, long now) {
            if (client != socket) return;
            Pending p = pending.get(id);
            if (p == null) return;
            if (--p.replies == 0) pending.remove(id);
            if (ok && !p.ambiguous && now >= p.sentAt) rtt = now - p.sentAt;
        }
    }
}
