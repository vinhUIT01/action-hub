package app.actionhub;

import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ListView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;

import static app.actionhub.UpgradeProbe.require;

/** Synthetic events drive the real activity. No hub is contacted and no live service is started. */
final class DashboardProbe {
    static void verify(Instrumentation test, Prefs prefs, String stage) throws Exception {
        long now = System.currentTimeMillis();
        List<AlertHistory.Row> old = prefs.history();
        if ("verify".equals(stage)) {
            require(old.size() == 1 && old.get(0).id.equals("previous")
                    && old.get(0).ts == prefs.lastAlertTs(), "upgrade of v1 history and cursor");
            prefs.setRead("previous", true);
            prefs.addHistory("test", "test", now - 87_000_000, "local-test");
            prefs.addHistory("manual", "manual", now - 17 * 60_000, "websocket");
            prefs.addHistory("approval", "approval", now - 2 * 60_000, "websocket");
            prefs.addHistory("decision", "decision", now - 42 * 60_000, "websocket");
            prefs.setRead("decision", true);
            prefs.setRead("test", true);
            prefs.recordRemoteTime(now - 120_000, now - 120_000);
        } else {
            require(old.size() == 5 && old.get(0).read, "read survives process restart");
            if ("reopen".equals(stage)) return;
            prefs.setRead("approval", false);
        }
        List<AlertHistory.Row> rows = prefs.history();
        require(rows.size() == 5 && rows.get(0).id.equals("approval")
                && rows.get(1).id.equals("manual") && rows.get(2).id.equals("decision")
                && rows.get(3).id.equals("previous") && rows.get(3).read, "sorted inbox");

        // Simulate a successful second attempt and a matched reply in the in-memory session.
        prefs.setEnabled(true);
        ConnectionStatus.Session session = prefs.beginSession();
        session.begin(new Object());
        Object socket = new Object();
        session.begin(socket);
        session.helloSent(socket, 100);
        session.helloOk(socket, 200);
        session.ackSent(socket, "approval", 300);
        session.ackReply(socket, "approval", true, 382);
        prefs.markConnected(now - 3_840_000);
        try {
            MainActivity activity = (MainActivity) test.startActivitySync(
                    new Intent(test.getTargetContext(), MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            capture(test, activity, "dashboard");
            session.disconnect(ConnectionStatus.State.RECONNECTING, SystemClock.elapsedRealtime() + 45_000);
            test.runOnMainSync(() -> activity.renderStatus(prefs.connectionStatus()));
            capture(test, activity, "reconnecting");
            test.runOnMainSync(() -> activity.selectTab(1));
            capture(test, activity, "history");
            test.runOnMainSync(() -> {
                ListView list = findList(activity.getWindow().getDecorView());
                int pos = list.getHeaderViewsCount();
                list.performItemClick(list.getChildAt(pos), pos, list.getItemIdAtPosition(pos));
            });
            require(prefs.history().get(0).read, "tap newest item");
            prefs.setEnabled(false);
            test.runOnMainSync(() -> activity.selectTab(2));
            capture(test, activity, "settings");
            View root = activity.getWindow().getDecorView();
            test.runOnMainSync(() -> {
                EditText field = root.findViewWithTag("hub-url");
                field.setText(prefs.hubUrl() + "/");
                root.findViewWithTag("save-config").performClick();
                require(field.getText().toString().equals(prefs.hubUrl()), "save normalized URL");
                require(((EditText) root.findViewWithTag("app-token")).length() == 0, "blank token field");
            });
            test.runOnMainSync(activity::finish);
        } finally {
            prefs.setEnabled(false);
        }
    }

    private static ListView findList(View view) {
        if (view instanceof ListView) return (ListView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                ListView list = findList(group.getChildAt(i));
                if (list != null) return list;
            }
        }
        return null;
    }

    private static void capture(Instrumentation test, MainActivity activity, String name) throws Exception {
        test.waitForIdleSync();
        SystemClock.sleep(900);
        Bitmap bitmap = test.getUiAutomation().takeScreenshot();
        require(bitmap != null, "screenshot " + name);
        File file = new File(activity.getExternalFilesDir(null), name + ".png");
        try (FileOutputStream stream = new FileOutputStream(file)) {
            require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream), "PNG " + name);
        } finally {
            bitmap.recycle();
        }
    }
}
