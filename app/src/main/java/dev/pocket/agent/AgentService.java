package dev.pocket.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.util.Log;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.util.concurrent.CopyOnWriteArraySet;
import org.json.JSONObject;

/** User-started foreground ownership survives Activity destruction, with CPU wake protection only during active work. */
public final class AgentService extends Service {
    public static final String ACTION_START = "dev.pocket.agent.START";
    public static final String ACTION_COMMAND = "dev.pocket.agent.COMMAND";
    public static final String ACTION_STOP = "dev.pocket.agent.STOP";
    public interface Observer { void onAgentEvent(JSONObject event); }
    private static final CopyOnWriteArraySet<Observer> observers = new CopyOnWriteArraySet<>();
    private static volatile AgentService instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private RuntimeHost host;
    private String mainThreadId = "";
    private boolean mainWakePaused;
    private RuntimeOwner runtimeLease;
    private volatile boolean stopping;
    private java.util.concurrent.CompletableFuture<Void> startup;
    public static void observe(Observer observer) { observers.add(observer); }
    public static void unobserve(Observer observer) { observers.remove(observer); }
    public static boolean isRunning() { return instance != null; }
    public static boolean isStopping() { AgentService current = instance; return current != null && current.stopping; }
    static RuntimeHost peekHost() { AgentService current = instance; return current == null ? null : current.host; }
    @Override public void onCreate() {
        super.onCreate(); instance = this;
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("agent", "Agent runtime", NotificationManager.IMPORTANCE_LOW));
        Notification notification = notification();
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(1, notification);
        runtimeLease=RuntimeOwner.acquire(this); host=runtimeLease.host; startup=runtimeLease.ready;
        startup.thenCompose(ignored -> stopping
            ? java.util.concurrent.CompletableFuture.completedFuture(null)
            : host.dispatch(Json.obj("action", "state")));
    }
    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, AgentService.class).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "agent").setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Pocket Agent is available").setContentText("User-started runtime · tap to chat").setContentIntent(open)
                .setOngoing(true).addAction(new Notification.Action.Builder(null, "Stop all", stop).build()).build();
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        if (ACTION_STOP.equals(intent.getAction())) {
            if (stopping) return START_NOT_STICKY;
            stopping = true;
            VoiceConversationInvitation.cancel(this, "runtime_stopped");
            AutonomyStore.requestEnabled(this,false,error->Log.w("PocketAgent","Could not persist automation pause",error));
            WakeWordService.disableImmediately(this);
            stopService(new Intent(this, VoiceListeningService.class));
            stopService(new Intent(this, SubscriptionVoiceService.class));
            // Keep the lease until Stop all reaches the runtime. Closing it first
            // can drop a queued Stop and make the shutdown look like idle eviction.
            Runnable finish = () -> { if (instance == this) stopSelf(); };
            main.postDelayed(finish, 15_000);
            startup.thenCompose(ignored -> host.dispatch(Json.obj("action","stop_all")))
                .whenComplete((ignored, error) -> { main.removeCallbacks(finish); main.post(finish); });
            return START_NOT_STICKY;
        }
        if (stopping) return START_NOT_STICKY;
        if (ACTION_START.equals(intent.getAction()) && host != null && host.terminalFailure()) {
            startup=host.recover();
            startup.exceptionally(error->{Log.w("PocketAgent","Runtime recovery failed after explicit restart request");return null;});
            return START_NOT_STICKY;
        }
        if (ACTION_COMMAND.equals(intent.getAction())) {
            String value = intent.getStringExtra("command");
            try {
                if(host!=null&&host.terminalFailure())startup=host.recover();
                JSONObject command = new JSONObject(value == null ? "{}" : value);
                if (command.has("handsFreeThreadId") || command.has("handsFreeProviderRevision"))
                    throw new IllegalArgumentException("Not a native wake request");
                String action = command.optString("action");
                if ("open_main".equals(action) || "new_main".equals(action) || "stop_main".equals(action))
                    WakeWordService.stopTurn();
                String voiceSessionId = command.optString("voiceSessionId", "");
                startup.thenCompose(ignored -> {
                    if (stopping) throw new java.util.concurrent.CancellationException();
                    return host.dispatch(command);
                }).whenComplete((response, failure) -> {
                    if (failure == null && response != null && response.optBoolean("ok")) return;
                    try {
                        JSONObject event = new JSONObject().put("type", voiceSessionId.isEmpty() ? "error" : "voice_error")
                            .put("error", failure == null && response != null ? response.optString("error", "Command rejected") : "Agent unavailable");
                        if ("list_models".equals(command.optString("action"))) {
                            event.put("type", "models").put("requestId", command.optString("requestId"));
                        }
                        if ("validate_connection".equals(command.optString("action"))) {
                            event.put("type", "connection_validation").put("requestId", command.optString("requestId"));
                        }
                        if (!voiceSessionId.isEmpty()) event.put("sessionId", voiceSessionId);
                        publish(event);
                    } catch (Exception ignored) { }
                });
            }
            catch (Exception e) { try { publish(new JSONObject().put("type", "error").put("error", "Invalid agent command")); } catch (Exception ignored) { } }
        }
        return START_NOT_STICKY;
    }
    static String wakeThread() {
        AgentService service = instance;
        return service != null && !service.stopping ? service.mainThreadId : "";
    }

    static boolean wakePaused() {
        AgentService service = instance;
        return service != null && service.mainWakePaused;
    }

    // Use the ordinary main voice command; only a live native wake can supply the
    // capture-time chat binding. Cancellation does not stop already accepted work.
    static void submitHandsFree(WakeWordService.WakeRequest wake, String session, String text) {
        AgentService service = instance;
        if (!wake.active()) return;
        if (service == null || service.stopping || service.startup == null) {
            wake.complete("Pocket is not ready. Try again.");
            return;
        }
        service.startup.whenComplete((ignored, failure) -> service.main.post(() -> {
            if (!wake.active()) return;
            if (failure != null || service != instance || service.stopping
                    || !wake.threadId.equals(service.mainThreadId)) {
                wake.complete("Pocket or the active chat changed. Try again.");
                return;
            }
            service.host.dispatch(Json.obj("action", "send", "inputSource", "voice",
                "handsFreeThreadId", wake.threadId, "handsFreeProviderRevision", wake.providerRevision,
                "voiceSessionId", session, "text", text))
                .whenComplete((response, error) -> service.main.post(() -> {
                    if (!wake.active()) return;
                    String code = response == null ? "" : response.optString("code");
                    if ("wake_paused".equals(code)) wake.complete("Pocket paused · Send a chat message to resume");
                    else if ("wake_provider_changed".equals(code)) {
                        wake.complete("Chat connection changed · Re-enable Hey Jarvis after checking AI & model");
                        WakeWordService.disableImmediately(service);
                        android.widget.Toast.makeText(service, "Hey Jarvis stopped because the chat connection changed.",
                            android.widget.Toast.LENGTH_LONG).show();
                    } else if (error != null || response == null || !response.optBoolean("ok"))
                        wake.complete("Pocket could not accept the request. Check chat and try again.");
                }));
        }));
    }

    static void reportVoiceFailure(Context context, String id, String reason) {
        try {
            JSONObject event = new JSONObject().put("type", "voice_delivery_error")
                .put("id", id).put("error", reason).put("atMs", System.currentTimeMillis());
            try (StateStore store = new StateStore(context)) { store.record(event); }
            catch (Exception persistenceError) { Log.w("PocketVoice", "Could not save speech failure", persistenceError); }
            try {
                NotificationManager notifications = context.getSystemService(NotificationManager.class);
                notifications.createNotificationChannel(new NotificationChannel("agent", "Agent runtime", NotificationManager.IMPORTANCE_LOW));
                notifications.notify(33, new Notification.Builder(context, "agent")
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle("Pocket Agent couldn't speak")
                    .setContentText(reason)
                    .setContentIntent(PendingIntent.getActivity(context, 33, new Intent(context, MainActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                    .setAutoCancel(true).build());
            } catch (RuntimeException notificationError) { Log.w("PocketVoice", "Could not display speech failure notification", notificationError); }
            AgentService running = instance;
            if (running != null && !running.stopping) running.publish(event);
        } catch (Exception error) { Log.w("PocketVoice", "Could not report speech failure", error); }
    }

    static void publishShared(Context context,JSONObject event) {
        AgentService service=instance;
        if(service!=null){service.publish(event);return;}
        new Handler(Looper.getMainLooper()).post(()->{
            if("voice_announce".equals(event.optString("type"))){reportVoiceFailure(context,event.optString("id"),"Background speech requires an active voice session");return;}
            for(Observer observer:observers)try{observer.onAgentEvent(event);}catch(Throwable ignored){}
        });
    }
    private void publish(JSONObject event) {
        main.post(() -> {
            if (stopping && "voice_announce".equals(event.optString("type"))) return;
            if ("state".equals(event.optString("type"))) {
                JSONObject state = event.optJSONObject("state");
                if (state != null) {
                    mainThreadId = state.optString("mainThreadId");
                    mainWakePaused = state.optBoolean("mainPaused") || state.optBoolean("mainInterrupted");
                }
            }
            if ("voice_announce".equals(event.optString("type"))) {
                try {
                    VoiceAnnouncement request = VoiceAnnouncement.fromEvent(event);
                    if (SubscriptionVoiceService.isActive()) {
                        startForegroundService(SubscriptionVoiceSettings.announcementIntent(this, request));
                    } else {
                        JSONObject outcome = VoiceConversationInvitation.request(this, Json.obj(
                            "threadId", VoiceConversationInvitation.currentThread(this),
                            "message", request.message));
                        if ("notification_failed".equals(outcome.optString("status"))) reportVoiceFailure(this, request.id,
                            "Android could not display the voice invitation; continue in chat");
                    }
                } catch (Exception failure) {
                    Log.w("PocketVoice", "Agent-initiated speech could not be started", failure);
                    reportVoiceFailure(this, event.optString("id"),
                        "Speech service could not start; check Pocket Agent voice permissions");
                }
            }
            for (Observer observer : observers) {
                try {observer.onAgentEvent(event);}
                catch (Throwable failure) {Log.w("PocketAgent","Observer callback failed; continuing other observers",failure);}
            }
        });
    }
    @Override public void onDestroy() {
        stopping = true;
        instance = null; if (runtimeLease != null) runtimeLease.close(); stopForeground(STOP_FOREGROUND_REMOVE);
        try { publish(new JSONObject().put("type", "stopped")); } catch (Exception ignored) { }
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
