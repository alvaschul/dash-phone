package cloud.alvaschul.dashphone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

public class PhoneService extends Service {
    static final String ACTION_PROJECTION = "cloud.alvaschul.dashphone.PROJECTION_GRANTED";
    private static final String CHANNEL = "dashphone";
    private static final int NOTIF_ID = 1001;
    private static volatile PhoneService instance;

    static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, PhoneService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception e) {
            LogStore.add("Foreground service start deferred: " + e.getMessage());
        }
    }

    static void refreshNotification() {
        PhoneService s = instance;
        if (s != null) s.updateNotification();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "Dash Phone", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Shows whether Dash can control this phone right now");
        nm.createNotificationChannel(ch);
        goForeground(false);
        ConnectionManager.get().start(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_PROJECTION.equals(intent.getAction())) {
            // Android 14: the foreground service must declare the
            // mediaProjection type (after the user grants consent) before
            // createVirtualDisplay is called.
            goForeground(true);
            int resultCode = intent.getIntExtra("resultCode", 0);
            Intent data = intent.getParcelableExtra("data");
            try {
                ScreenshotManager.get().init(this, resultCode, data);
                ConnectionManager.get().sendStatus();
            } catch (Exception e) {
                LogStore.add("Screen capture failed: " + e.getMessage());
            }
            updateNotification();
        } else {
            goForeground(ScreenshotManager.get().hasGrant());
            ConnectionManager.get().start(this);
            updateNotification();
        }
        return START_STICKY;
    }

    private void goForeground(boolean withProjection) {
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
                if (withProjection) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                startForeground(NOTIF_ID, n, type);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            // e.g. mediaProjection type requested without a live grant token.
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } else {
                    startForeground(NOTIF_ID, n);
                }
            } catch (Exception ignored) {}
            LogStore.add("startForeground note: " + e.getMessage());
        }
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Exception ignored) {}
    }

    private Notification buildNotification() {
        String state;
        if (Prefs.paused(this)) state = "PAUSED — Dash cannot control this phone";
        else if (ConnectionManager.get().isConnected()) state = "Connected — Dash can control this phone";
        else if (ConnectionManager.get().isPairing()) state = "Pairing… waiting for relay";
        else state = "Disconnected — reconnecting when possible";

        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("Dash Phone")
                .setContentText(state)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
