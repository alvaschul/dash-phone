package cloud.alvaschul.dashphone;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

public class DashNotificationListener extends NotificationListenerService {
    static volatile DashNotificationListener instance;

    @Override
    public void onListenerConnected() {
        instance = this;
        LogStore.add("Notification listener connected");
        ConnectionManager.get().sendStatus();
    }

    @Override
    public void onListenerDisconnected() {
        instance = null;
        ConnectionManager.get().sendStatus();
    }

    JSONObject activeNotifications() throws Exception {
        StatusBarNotification[] all = getActiveNotifications();
        JSONArray arr = new JSONArray();
        if (all != null) {
            int limit = Math.min(all.length, 50);
            for (int i = 0; i < limit; i++) {
                StatusBarNotification sbn = all[i];
                JSONObject o = new JSONObject();
                o.put("package", sbn.getPackageName());
                o.put("time", sbn.getPostTime());
                String title = null;
                String text = null;
                Notification n = sbn.getNotification();
                if (n != null && n.extras != null) {
                    Bundle ex = n.extras;
                    CharSequence t = ex.getCharSequence(Notification.EXTRA_TITLE);
                    CharSequence x = ex.getCharSequence(Notification.EXTRA_TEXT);
                    if (x == null) x = ex.getCharSequence(Notification.EXTRA_BIG_TEXT);
                    title = t == null ? null : t.toString();
                    text = x == null ? null : x.toString();
                }
                o.put("title", title == null ? JSONObject.NULL : truncate(title));
                o.put("text", text == null ? JSONObject.NULL : truncate(text));
                arr.put(o);
            }
        }
        JSONObject out = new JSONObject();
        out.put("notifications", arr);
        out.put("count", arr.length());
        return out;
    }

    private static String truncate(String s) {
        return s.length() > 500 ? s.substring(0, 500) : s;
    }
}
