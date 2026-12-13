package cloud.alvaschul.dashphone;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Singleton owning the relay WebSocket: pairing, token auth, auto-reconnect
 * with backoff (2s doubling to a 60s cap), status pushes, and dispatch of
 * the fixed command set. No shell, no arbitrary intents, no file access —
 * only the commands in PROTOCOL.md exist.
 */
final class ConnectionManager {
    private static final ConnectionManager INSTANCE = new ConnectionManager();

    static ConnectionManager get() { return INSTANCE; }

    private Context app;
    private Thread thread;
    private volatile WsClient client;
    private volatile boolean connected;
    private volatile boolean pairing;
    private volatile String pairCode;
    private volatile boolean restartRequested;
    private final ExecutorService commandExecutor = Executors.newSingleThreadExecutor();

    private ConnectionManager() {}

    boolean isConnected() { return connected; }
    boolean isPairing() { return pairing; }

    synchronized void start(Context ctx) {
        app = ctx.getApplicationContext();
        if (thread == null || !thread.isAlive()) {
            thread = new Thread(new Runnable() {
                @Override public void run() { loop(); }
            }, "dashphone-connection");
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** Begin (or restart) a pairing connection with the given 6-digit code. */
    synchronized void startPairing(Context ctx, String code) {
        start(ctx);
        pairCode = code;
        pairing = true;
        restartRequested = true;
        WsClient c = client;
        if (c != null) c.close();
        LogStore.add("Pairing started — code shown in app, waiting for relay");
        PhoneService.refreshNotification();
    }

    /** URL/token/paused changed: drop the socket so the loop reconnects fresh. */
    void reconnectNow() {
        restartRequested = true;
        WsClient c = client;
        if (c != null) c.close();
    }

    private void loop() {
        long backoffMs = 2000;
        while (true) {
            try {
                String token = Prefs.token(app);
                String code = pairCode;
                if ((token == null || token.isEmpty()) && code == null) {
                    connected = false;
                    sleepQuiet(1000);
                    continue;
                }
                restartRequested = false;

                Map<String, String> headers = new HashMap<String, String>();
                if (code != null) {
                    headers.put("X-Pair-Code", code);
                    headers.put("X-Device", Build.MODEL);
                } else {
                    headers.put("Authorization", "Bearer " + token);
                }

                final boolean[] gotHelloOrPaired = {false};
                WsClient ws = new WsClient(Prefs.url(app), headers, new WsClient.Listener() {
                    @Override public void onText(String text) {
                        handleMessage(text, gotHelloOrPaired);
                    }
                    @Override public void onClosed(String reason) {
                        LogStore.add("Relay closed connection (" + reason + ")");
                    }
                });
                client = ws;
                LogStore.add(code != null ? "Connecting for pairing…" : "Connecting to relay…");
                ws.run(); // blocks until close/error
                if (gotHelloOrPaired[0]) backoffMs = 2000;
            } catch (Exception e) {
                if (!restartRequested) {
                    LogStore.add("Connection error: " + e.getMessage());
                }
            } finally {
                connected = false;
                client = null;
                PhoneService.refreshNotification();
            }
            if (restartRequested) {
                restartRequested = false;
                continue; // immediate reconnect (pairing, token/url change)
            }
            // Pairing connections are held open by the relay for up to
            // 10 minutes; if one drops, keep the code and retry on backoff
            // until paired or the user generates a new code.
            sleepQuiet(backoffMs);
            backoffMs = Math.min(backoffMs * 2, 60000);
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void handleMessage(String text, boolean[] gotHelloOrPaired) {
        try {
            JSONObject msg = new JSONObject(text);
            String type = msg.optString("type", "");
            if ("hello".equals(type)) {
                connected = true;
                gotHelloOrPaired[0] = true;
                LogStore.add("Connected to relay");
                PhoneService.refreshNotification();
                sendStatus();
            } else if ("paired".equals(type)) {
                String token = msg.optString("token", "");
                if (!token.isEmpty()) {
                    Prefs.setToken(app, token);
                    pairCode = null;
                    pairing = false;
                    gotHelloOrPaired[0] = true;
                    LogStore.add("Paired — token stored, reconnecting with it");
                    restartRequested = true;
                    WsClient c = client;
                    if (c != null) c.close();
                } else {
                    LogStore.add("Relay said paired but sent no token");
                }
            } else if ("error".equals(type)) {
                LogStore.add("Relay error: " + msg.optString("error", "unknown"));
                WsClient c = client;
                if (c != null) c.close();
            } else if ("cmd".equals(type)) {
                final String id = msg.optString("id", "");
                final String cmd = msg.optString("cmd", "");
                final JSONObject args = msg.optJSONObject("args");
                commandExecutor.execute(new Runnable() {
                    @Override public void run() { executeCommand(id, cmd, args); }
                });
            } else {
                LogStore.add("Unknown relay message type: " + type);
            }
        } catch (Exception e) {
            LogStore.add("Bad relay message: " + e.getMessage());
        }
    }

    // ---- status ---------------------------------------------------------

    JSONObject statusJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("paused", Prefs.paused(app));
            o.put("accessibility", DashAccessibilityService.instance != null);
            o.put("screenshot_ready", ScreenshotManager.get().isReady());
            o.put("notifications", DashNotificationListener.instance != null);
            o.put("battery", batteryPercent());
            o.put("model", Build.MODEL);
            o.put("android", Build.VERSION.RELEASE);
        } catch (Exception ignored) {}
        return o;
    }

    private int batteryPercent() {
        try {
            Intent i = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) {
                int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (level >= 0 && scale > 0) return Math.round(level * 100f / scale);
            }
        } catch (Exception ignored) {}
        return -1;
    }

    void sendStatus() {
        if (app == null) return;
        WsClient c = client;
        if (c == null || !connected) return;
        try {
            JSONObject o = statusJson();
            o.put("type", "status");
            c.sendText(o.toString());
        } catch (Exception ignored) {}
    }

    private void sendResult(String id, boolean ok, JSONObject data, String error) {
        WsClient c = client;
        if (c == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("type", "result");
            o.put("id", id);
            o.put("ok", ok);
            if (ok) o.put("data", data == null ? new JSONObject() : data);
            else o.put("error", error == null ? "error" : error);
            c.sendText(o.toString());
        } catch (Exception e) {
            LogStore.add("Failed to send result: " + e.getMessage());
        }
    }

    // ---- commands (fixed set only) --------------------------------------

    private void executeCommand(String id, String cmd, JSONObject args) {
        if (args == null) args = new JSONObject();
        if ("push_file".equals(cmd)) {
            // name + size only in the log — never the payload
            String name = args.optString("filename", "?")
                    .replaceAll("[\\r\\n]", " ");
            LogStore.add("cmd push_file " + name + " (" + args.optLong("size", -1) + " bytes)");
        } else {
            LogStore.add("cmd " + cmd);
        }
        try {
            if (Prefs.paused(app) && !"status".equals(cmd)) {
                throw new Exception("paused");
            }
            JSONObject data = dispatch(cmd, args);
            sendResult(id, true, data, null);
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            LogStore.add("cmd " + cmd + " failed: " + m);
            sendResult(id, false, null, m);
        }
    }

    private DashAccessibilityService accessibility() throws Exception {
        DashAccessibilityService s = DashAccessibilityService.instance;
        if (s == null) throw new Exception("accessibility service not enabled");
        return s;
    }

    private JSONObject dispatch(String cmd, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        if ("ping".equals(cmd)) {
            out.put("pong", true);
            out.put("time", System.currentTimeMillis());
            return out;
        }
        if ("status".equals(cmd)) {
            return statusJson();
        }
        if ("tap".equals(cmd)) {
            accessibility().tap((float) args.getDouble("x"), (float) args.getDouble("y"));
            return out;
        }
        if ("long_press".equals(cmd)) {
            accessibility().longPress((float) args.getDouble("x"), (float) args.getDouble("y"),
                    clampDuration(args.optLong("duration_ms", 600)));
            return out;
        }
        if ("swipe".equals(cmd)) {
            accessibility().swipe(
                    (float) args.getDouble("x1"), (float) args.getDouble("y1"),
                    (float) args.getDouble("x2"), (float) args.getDouble("y2"),
                    clampDuration(args.optLong("duration_ms", 300)));
            return out;
        }
        if ("type_text".equals(cmd)) {
            accessibility().typeText(args.getString("text"));
            return out;
        }
        if ("key".equals(cmd)) {
            accessibility().key(args.getString("name"));
            return out;
        }
        if ("launch_app".equals(cmd)) {
            String pkg = args.getString("package");
            if (!pkg.matches("[A-Za-z0-9_.]+")) throw new Exception("invalid package name");
            Intent launch = app.getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch == null) throw new Exception("no launchable app for package " + pkg);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(launch);
            out.put("launched", pkg);
            return out;
        }
        if ("screenshot".equals(cmd)) {
            String b64 = ScreenshotManager.get().captureBase64Jpeg();
            if (b64 == null) throw new Exception("needs screen-capture grant");
            int[] size = ScreenshotManager.get().latestSize();
            out.put("image_base64", b64);
            out.put("format", "jpeg");
            if (size != null) {
                out.put("width", size[0]);
                out.put("height", size[1]);
            }
            return out;
        }
        if ("ui_dump".equals(cmd)) {
            return accessibility().uiDump();
        }
        if ("click_text".equals(cmd)) {
            return accessibility().clickText(args.getString("text"));
        }
        if ("push_file".equals(cmd)) {
            return FilePush.save(app, args);
        }
        if ("notifications".equals(cmd)) {
            DashNotificationListener listener = DashNotificationListener.instance;
            if (listener == null) throw new Exception("notification listener not granted");
            return listener.activeNotifications();
        }
        throw new Exception("unknown command: " + cmd);
    }

    private static long clampDuration(long ms) {
        if (ms < 1) return 1;
        if (ms > 10000) return 10000;
        return ms;
    }
}
