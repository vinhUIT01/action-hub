package app.actionhub;

import app.actionhub.ConnectionStatus.State;
import java.util.Random;

/** Deterministic service-session transitions without Android or a real clock. */
public final class ConnectionStatusTest {
    private static void check(String name, boolean condition) {
        if (!condition) throw new AssertionError(name);
        System.out.println("ok: " + name);
    }

    public static void main(String[] args) {
        ConnectionStatus.Session run = new ConnectionStatus.Session();
        check("disabled wins", run.snapshot(false, false, 0, 0).state == State.DISABLED);
        check("missing configuration", run.snapshot(true, false, 0, 0).state == State.UNCONFIGURED);
        ConnectionStatus initial = run.snapshot(true, true, 3000, 2500);
        check("fresh process only restores timestamps", initial.state == State.OFFLINE
                && initial.lastConnectedAt == 3000 && initial.lastAlertAt == 2500
                && initial.ackRttMs == -1 && initial.retryCount == 0);

        Object first = new Object();
        run.begin(first);
        run.helloSent(first, 10);
        check("upgrade alone is connecting", run.snapshot(true, true, 0, 0).state == State.CONNECTING);
        long timeout = 10 + ConnectionStatus.Session.HELLO_TIMEOUT_MS;
        check("hello timeout", !run.helloExpired(first, timeout - 1)
                && run.helloExpired(first, timeout) && !run.helloOk(first, timeout));
        long delay = new BackoffPolicy().nextDelayMs(new Random(4));
        run.disconnect(State.RECONNECTING, timeout + delay);
        ConnectionStatus waiting = run.snapshot(true, true, 0, 0);
        check("countdown uses jittered deadline", waiting.retryAtElapsed == timeout + delay
                && waiting.retrySeconds(timeout) == 1 && waiting.retrySeconds(timeout + delay) == 0
                && waiting.retrySeconds(timeout + delay + 3000) == 0 && waiting.retryCount == 0);

        Object next = new Object();
        run.begin(next);
        run.helloSent(next, 20000);
        ConnectionStatus attempting = run.snapshot(true, true, 0, 0);
        check("retry starts once", attempting.retryCount == 1 && attempting.state == State.RECONNECTING
                && attempting.retryAtElapsed == 0);
        check("only current hello accepted once", !run.helloOk(first, 20005)
                && run.helloOk(next, 20010) && !run.helloOk(next, 20011)
                && !run.helloExpired(next, 50000));
        run.ackSent(next, "a", 21000);
        run.ackReply(first, "a", true, 21001);
        run.ackReply(next, "b", true, 21002);
        check("wrong socket and unknown ack ignored", run.snapshot(true, true, 0, 0).ackRttMs == -1);
        run.ackReply(next, "a", true, 21050);
        run.ackReply(next, "a", true, 21060);
        ConnectionStatus live = run.snapshot(true, true, 100, 101);
        check("connected keeps retry count and matched RTT", live.state == State.CONNECTED
                && live.retryCount == 1 && live.ackRttMs == 50);
        run.ackSent(next, "a", 21200);
        run.ackSent(next, "a", 21201);
        run.ackReply(next, "a", true, 21202);
        check("ambiguous ack ignored", run.snapshot(true, true, 0, 0).ackRttMs == 50);
        for (int i = 0; i < 200; i++) run.ackSent(next, "id" + i, 22000 + i);
        run.ackReply(next, "id0", true, 22400);
        check("oldest ack evicted", run.snapshot(true, true, 0, 0).ackRttMs == 50);
        run.ackReply(next, "id199", true, 22400);
        check("latest ack retained", run.snapshot(true, true, 0, 0).ackRttMs == 201);
        run.disconnect(State.OFFLINE, 0);
        check("network loss clears live stats", run.snapshot(true, true, 0, 0).ackRttMs == -1);
        Object third = new Object();
        run.begin(third);
        run.helloSent(third, 23000);
        run.helloOk(third, 23001);
        run.ackReply(third, "id198", true, 23002);
        check("new socket cannot match stale ack", run.snapshot(true, true, 0, 0).ackRttMs == -1);
        run.ackSent(third, "again", 24000);
        run.ackReply(third, "again", false, 24001);
        run.ackReply(third, "again", true, 24002);
        check("failed ACK cannot produce a sample", run.snapshot(true, true, 0, 0).ackRttMs == -1);
        run.ackSent(third, "again", 25000);
        run.ackReply(third, "again", true, 25008);
        check("new ACK after error", run.snapshot(true, true, 0, 0).ackRttMs == 8);
        WsClient cancelled = new WsClient(HubUrl.parse("https://example.com"), "");
        cancelled.cancel();
        try {
            cancelled.connect();
            throw new AssertionError("cancelled connect succeeded");
        } catch (java.io.IOException expected) {
            check("cancel before socket creation", !cancelled.isOpen());
        }
    }
}
