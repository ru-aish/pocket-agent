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
import android.os.SystemClock;
import android.util.Base64;
import com.ngrok.Forwarder;
import com.ngrok.Session;
import java.net.URL;
import java.security.SecureRandom;

public final class ProductionMcpService extends Service {
    static final String START = "dev.pocket.agent.MCP_START_ONE_APP";
    static final String IDLE_MINUTES = "idle_minutes";
    static final String STOP = "dev.pocket.agent.MCP_STOP";
    private static final String CHANNEL = "scoped-mcp";
    private static final int NOTICE = 89;
    static final int PORT = 8768;
    private static volatile String connection;
    private static volatile String state = "Not sharing";
    private static volatile boolean sharing;
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final Runnable expiry = this::checkExpiry;
    private final Runnable startupTimeout = () -> failStart("The sharing connection timed out.");
    private McpShareLease lease;
    private Session session;
    private Forwarder.Endpoint endpoint;
    private boolean failed;
    private void checkExpiry() {
        if (stopped) return;
        long remaining = lease.remainingMs();
        if (remaining == 0) stopSharing();
        else if (remaining != McpShareLease.NO_EXPIRY) clock.postDelayed(expiry, remaining);
    }
    private void failStart(String message) {
        if (stopped) return;
        failed = true;
        state = message;
        stopSharing();
    }
    private void stopSharing() {
        stopped = true;
        if (lease != null) lease.revoke();
        synchronized (this) { connection = null; }
        stopSelf();
    }
    private volatile ProductionMcpServer server;
    private volatile boolean stopped;
    private boolean started;

    static boolean supportsWireless(android.content.Context c) {
        return new java.io.File(c.getApplicationInfo().nativeLibraryDir, "libngrok_java.so").isFile();
    }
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
        boolean wireless = intent.getBooleanExtra("wireless", false);
        if (wireless && !supportsWireless(this)) {
            failStart("Wireless sharing requires an ARM64 build.");
            return START_NOT_STICKY;
        }
        int idleMinutes = intent.getIntExtra(IDLE_MINUTES, McpShareLease.DEFAULT_IDLE_MINUTES);
        if (!McpShareLease.validIdleMinutes(idleMinutes)) {
            failStart("Invalid idle timeout.");
            return START_NOT_STICKY;
        }
        started = true;
        sharing = true;
        lease = new McpShareLease(SystemClock::elapsedRealtime, idleMinutes);
        String mode = wireless ? "Wireless" : "USB";
        state = "Starting " + mode + " sharing: " + pkg;
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTICE, notice(state), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTICE, notice(state));
        checkExpiry();
        clock.postDelayed(startupTimeout, 45_000L);
        new Thread(() -> start(pkg, wireless, mode, idleMinutes), "pocket-scoped-mcp-start").start();
        return START_NOT_STICKY;
    }
    private void start(String pkg, boolean wireless, String mode, int idleMinutes) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String token = Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        ProductionMcpServer local = null;
        Session openedSession = null;
        Forwarder.Endpoint openedEndpoint = null;
        try {
            String auth = wireless ? new McpTunnelCredential(this).read() : null;
            local = new ProductionMcpServer(this, pkg, token, wireless ? 0 : PORT, lease);
            local.start(6000, true);
            int localPort = local.getListeningPort();
            if (localPort <= 0) throw new IllegalStateException("Listener not ready");
            String loopback = "http://127.0.0.1:" + localPort;
            synchronized (this) {
                if (stopped || !lease.active()) return;
                server = local;
                local = null;
            }
            String url = loopback;
            if (wireless) {
                System.loadLibrary("ngrok_java");
                openedSession = Session.withAuthtoken(auth)
                    .addClientInfo("pocket-agent-scoped", BuildConfig.VERSION_NAME).connect();
                Session activeSession = openedSession;
                synchronized (this) {
                    if (stopped || !lease.active()) return;
                    session = openedSession;
                    openedSession = null;
                }
                openedEndpoint = activeSession.httpEndpoint().scheme(com.ngrok.Http.Scheme.HTTPS)
                    .forward(new URL(loopback));
                URL address = new URL(openedEndpoint.getUrl());
                if (!"https".equals(address.getProtocol()) || address.getUserInfo() != null
                        || address.getHost().isEmpty() || address.getQuery() != null || address.getRef() != null)
                    throw new IllegalStateException("Expected an HTTPS endpoint");
                url = address.getProtocol() + "://" + address.getAuthority();
            }
            synchronized (this) {
                if (stopped || !lease.active()) return;
                endpoint = openedEndpoint;
                openedEndpoint = null;
                connection = Json.obj("url", url + "/mcp", "bearer_token", token).toString();
                state = mode + " sharing active: " + pkg + (idleMinutes == 0 ? " (no idle timeout)" : " (" + idleMinutes + "-minute idle limit)");
            }
            clock.post(() -> {
                if (stopped || !lease.active()) return;
                clock.removeCallbacks(startupTimeout);
                getSystemService(NotificationManager.class).notify(NOTICE, notice(mode + " sharing is active" + (idleMinutes == 0 ? " · no idle timeout" : "")));
            });
        } catch (Exception | LinkageError failure) {
            clock.post(() -> failStart(wireless
                ? "Wireless sharing failed. Check your ngrok token, account, and connection."
                : "USB sharing failed. Check that the local port is free."));
        } finally {
            if (local != null) local.stop();
            closeTunnel(openedEndpoint, openedSession);
        }
    }
    private static void closeTunnel(Forwarder.Endpoint endpoint, Session session) {
        try { if (endpoint != null) endpoint.close(); } catch (Exception ignored) {}
        try { if (session != null) session.close(); } catch (Exception ignored) {}
    }
    @Override public void onDestroy() {
        clock.removeCallbacksAndMessages(null);
        if (lease != null) lease.revoke();
        ProductionMcpServer close;
        Session closeSession;
        Forwarder.Endpoint closeEndpoint;
        synchronized (this) {
            stopped = true;
            connection = null;
            if (!failed) state = "Not sharing";
            sharing = false;
            close = server;
            server = null;
            closeSession = session;
            session = null;
            closeEndpoint = endpoint;
            endpoint = null;
        }
        if (close != null) {
            close.revoke();
            new Thread(close::stop, "pocket-scoped-mcp-stop").start();
        }
        new Thread(() -> closeTunnel(closeEndpoint, closeSession), "pocket-ngrok-stop").start();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
