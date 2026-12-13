package cloud.alvaschul.dashphone;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final String DEFAULT_URL = "wss://agentring.alvaschul.cloud/phone/ws";
    private static final String FILE = "dashphone";

    private Prefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static String url(Context c) {
        String u = sp(c).getString("url", DEFAULT_URL);
        return (u == null || u.trim().isEmpty()) ? DEFAULT_URL : u.trim();
    }

    static void setUrl(Context c, String u) {
        sp(c).edit().putString("url", u == null ? "" : u.trim()).apply();
    }

    static String token(Context c) {
        String t = sp(c).getString("token", "");
        return t == null ? "" : t.trim();
    }

    static void setToken(Context c, String t) {
        sp(c).edit().putString("token", t == null ? "" : t.trim()).apply();
    }

    static boolean paused(Context c) {
        return sp(c).getBoolean("paused", false);
    }

    static void setPaused(Context c, boolean p) {
        sp(c).edit().putBoolean("paused", p).apply();
    }
}
