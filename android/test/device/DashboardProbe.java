package app.actionhub;

import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Intent;
import android.provider.MediaStore;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.ScrollView;

import java.io.OutputStream;
import java.util.List;

import static app.actionhub.UpgradeProbe.require;

/** Synthetic events drive the real activity. No hub is contacted and no live service is started. */
final class DashboardProbe {
    static void verify(Instrumentation test, Prefs prefs, String stage, String directory) throws Exception {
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
            capture(test, activity, directory, "dashboard");
            session.disconnect(ConnectionStatus.State.RECONNECTING, SystemClock.elapsedRealtime() + 45_000);
            test.runOnMainSync(() -> activity.renderStatus(prefs.connectionStatus()));
            capture(test, activity, directory, "reconnecting");
            test.runOnMainSync(() -> activity.selectTab(1));
            capture(test, activity, directory, "history");
            test.runOnMainSync(() -> {
                ListView list = findList(activity.getWindow().getDecorView());
                int pos = list.getHeaderViewsCount();
                list.performItemClick(list.getChildAt(pos), pos, list.getItemIdAtPosition(pos));
            });
            require(prefs.history().get(0).read, "tap newest item");
            test.runOnMainSync(() -> findList(activity.getWindow().getDecorView()).setSelection(2));
            capture(test, activity, directory, "groups");
            prefs.setEnabled(false);
            test.runOnMainSync(() -> activity.selectTab(2));
            capture(test, activity, directory, "settings");
            View root = activity.getWindow().getDecorView();
            test.runOnMainSync(() -> {
                View config = (View) root.findViewWithTag("save-config").getParent();
                View content = (View) config.getParent();
                ((ScrollView) content.getParent()).scrollTo(0, config.getBottom());
            });
            capture(test, activity, directory, "levels");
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

    private static void capture(Instrumentation test, MainActivity activity, String directory, String name) throws Exception {
        test.waitForIdleSync();
        SystemClock.sleep(900);
        Bitmap bitmap = test.getUiAutomation().takeScreenshot();
        require(bitmap != null, "screenshot " + name);
        // On API 30 adb cannot pull another UID's Android/data files.
        // Publish only these synthetic emulator images through scoped storage.
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name + ".png");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, directory);
        var resolver = activity.getContentResolver();
        var uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        require(uri != null, "create screenshot " + name);
        try (OutputStream stream = resolver.openOutputStream(uri)) {
            require(stream != null && bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream), "PNG " + name);
        } finally {
            bitmap.recycle();
        }
    }
}
