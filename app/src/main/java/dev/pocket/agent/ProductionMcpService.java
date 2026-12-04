package dev.pocket.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import java.security.SecureRandom;

public final class ProductionMcpService extends Service {
    static final String START = "dev.pocket.agent.MCP_START_ONE_APP";
    static final String STOP = "dev.pocket.agent.MCP_STOP";
    private static final String CHANNEL = "scoped-mcp";
    private static final int NOTICE = 89;
    static final int PORT = 8768;
    private static volatile String connection;
    private static volatile String state = "Not sharing";
    private static volatile boolean sharing;
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final Runnable expiry = this::stopSharing;
    private void stopSharing() {
        stopped = true;
        ProductionMcpServer active = server;
        if (active != null) active.revoke();
        connection = null;
        stopSelf();
    }
    private volatile ProductionMcpServer server;
    private volatile boolean stopped;
    private boolean started;

    static String status() { return state; }
    static boolean isSharing() { return sharing; }
    static String connectionDetails() { return connection; }
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(CHANNEL, "Pocket Agent app sharing", NotificationManager.IMPORTANCE_LOW));
    }
    private Notification notice(String text) {
        int flag = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, NOTICE, new Intent(this, ProductionMcpActivity.class), flag);
        PendingIntent stop = PendingIntent.getService(this, NOTICE, new Intent(this, ProductionMcpService.class).setAction(STOP), flag);
        return new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mcp_connection).setContentTitle("Pocket Agent app sharing")
            .setContentText(text).setShowWhen(false).setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true).setContentIntent(open)
            .addAction(new Notification.Action.Builder(null, "Stop sharing", stop).build()).build();
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSharing();
            return START_NOT_STICKY;
        }
        if (started || !START.equals(intent.getAction())) return START_NOT_STICKY;
        String pkg = intent.getStringExtra("app");
        if (pkg == null || pkg.startsWith("dev.pocket.") || pkg.equals(getPackageName()) || pkg.equals("com.android.settings")
                || getPackageManager().getLaunchIntentForPackage(pkg) == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = notifications.getNotificationChannel(CHANNEL);
        if (!notifications.areNotificationsEnabled() || channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
            state = "Enable the app sharing notification before starting.";
            stopSelf();
            return START_NOT_STICKY;
        }
        started = true;
        sharing = true;
        state = "Starting USB sharing: " + pkg;
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTICE, notice(state), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTICE, notice(state));
        clock.postDelayed(expiry, 15 * 60 * 1000L);
        new Thread(() -> start(pkg), "pocket-scoped-mcp-start").start();
        return START_NOT_STICKY;
    }
    private void start(String pkg) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String token = Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        try {
            synchronized (this) {
                if (stopped) return;
                server = new ProductionMcpServer(this, pkg, token);
                server.start(6000, true);
                if (stopped) { server.revoke(); return; }
                connection = Json.obj("url", "http://127.0.0.1:" + PORT + "/mcp", "bearer_token", token).toString();
                state = "USB sharing active: " + pkg + " (up to 15 minutes)";
            }
            clock.post(() -> {
                if (!stopped) getSystemService(NotificationManager.class).notify(NOTICE, notice("USB sharing is active"));
            });
        } catch (Exception failure) {
            clock.post(this::stopSelf);
        }
    }
    @Override public void onDestroy() {
        clock.removeCallbacksAndMessages(null);
        ProductionMcpServer close;
        synchronized (this) {
            stopped = true;
            connection = null;
            state = "Not sharing";
            sharing = false;
            close = server;
            server = null;
        }
        if (close != null) {
            close.revoke();
            new Thread(close::stop, "pocket-scoped-mcp-stop").start();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
