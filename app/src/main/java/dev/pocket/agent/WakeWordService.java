package dev.pocket.agent;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Opt-in, non-sticky local listener. Main thread owns lifecycle and UI; the worker owns the
 * detector and PCM. Only an explicitly armed session may hand an event (never audio)
 * to a provider, after the old recorder has released the microphone.
 */
public final class WakeWordService extends Service implements WakeTurn.Host {
    private static final String ACTION_ENABLE = "dev.pocket.agent.WAKE_ENABLE";
    private static final String ACTION_END_TURN = "dev.pocket.agent.WAKE_TURN_END";
    private static final String ACTION_DISABLE = "dev.pocket.agent.WAKE_DISABLE";
    private static final int NOTIFICATION = 41;
    private static final String CHANNEL = "wakeword";
    private static final String LISTENING = "Listening on this phone";
    private static final String PAUSED = "Paused for voice input";
    private static final String STARTING = "Checking local Spring model";
    private static final String DETECTED = "Hey Jarvis detected · Open Pocket to start voice";
    private static final Set<Object> otherMics = new HashSet<>();
    private static final Set<Runnable> observers = new HashSet<>();
    // Never wait on this monitor from the main looper. A rapid resume, or even a new
    // Service instance, must wait for the old worker's finally to release AudioRecord.
    private static final Object captureSlot = new Object();
    private static volatile WakeWordService running;
    private static volatile String status = "Off";
    private static long generation;
    private WakeRoute automatic;
    private WakeTurn turn;
    private String recipient;
    private boolean settling;
    private final Runnable rearm = () -> { settling = false; listen(); };

    private final SharedPreferences.OnSharedPreferenceChangeListener routeChange = (prefs, key) -> {
        if (running != this || automatic == null) return;
        if ("secret".equals(key) || WakeRoute.selected(this) != automatic ||
                !recipient.equals(automatic.recipient(this)))
            fail("Voice or provider changed. Enable Hey Jarvis again.");
    };

    static boolean busy() { return running != null && running.turn != null; }

    static void stopTurn() {
        if (busy()) running.turn.end(null);
    }

    static WakeTurn claim(Service owner, Intent intent, Runnable stop) {
        WakeTurn pending = running == null ? null : running.turn;
        if (pending == null || !otherMics.isEmpty() || !pending.claim(owner, intent, stop)) return null;
        pauseFor(owner); // Do not rearm while Android is still destroying this child.
        return pending;
    }

    @Override public boolean permits(WakeTurn candidate) {
        return running == this && turn == candidate && !settling && permitted()
            && automatic != null && automatic == WakeRoute.selected(this);
    }

    private java.util.function.BiFunction<Context, WakeTurn, WakeDictation> dictation = WakeDictation::new;
    @Override public WakeDictation newDictation(WakeTurn candidate) { return dictation.apply(this, candidate); }

    @Override public boolean startLive(WakeRoute route, String nonce) {
        Intent intent = route == WakeRoute.CODEX
            ? SubscriptionVoiceSettings.conversationIntent(this)
            : SubscriptionVoiceSettings.assistantIntent(this);
        return startService(intent.putExtra(WakeTurn.EXTRA, nonce)) != null;
    }

    @Override public void systemReady(WakeTurn candidate) {
        if (turn != candidate || !candidate.active()) return;
        show("Listening · speak now");
        if (turn == candidate && sound != null) sound.play();
    }

    @Override public void turnStatus(WakeTurn candidate, String message) {
        if (running == this && turn == candidate) show(message);
    }

    @Override public void settled(WakeTurn candidate, String reason) {
        if (turn != candidate) return;
        turn = null;
        if (running != this) return;
        settling = true;
        show(reason == null ? "Returning to local listening" : reason);
        // Do not hear the speaker tail as another wake. Other owners must also
        // release (including delayed native WebRTC disposal) before listen().
        if (running == this) main.postDelayed(rearm, reason == null ? 600 : 2500);
    }

    // Only the app's foreground opt-in path may issue a fresh, one-use enable request.
    static long request() { return ++generation; }

    static boolean start(Context context, long token) {
        return start(context, token, null);
    }

    static boolean start(Context context, long token, WakeRoute route) {
        if (token == 0 || token != generation || running != null) return false;
        if (route != null) {
            String reason = route.unavailable(context);
            if (reason != null || AgentService.isStopping()) {
                Toast.makeText(context, reason == null ? "Pocket is stopping" : reason, Toast.LENGTH_LONG).show();
                return false;
            }
            // Start the ordinary runtime only from the user's visible opt-in,
            // never try to create a new foreground service at detection time.
            if (!AgentService.isRunning())
                context.startForegroundService(new Intent(context, AgentService.class)
                    .setAction(AgentService.ACTION_START));
        }
        // Called only from the visible opt-in Activity. Promote synchronously in onStartCommand.
        // A withdrawn request must be free to exit without Android's foreground-start timeout.
        context.startService(new Intent(context, WakeWordService.class)
            .setAction(ACTION_ENABLE).putExtra("request", ++generation)
            .putExtra("route", route == null ? "" : route.name()));
        return true;
    }

    static void disableImmediately(Context context) {
        generation++;
        WakeWordService service = running;
        if (service != null) service.shutdown();
        context.stopService(new Intent(context, WakeWordService.class));
    }

    // All mic reservations are created and removed on the main looper. A lease can predate
    // the wake service. Ending one of two overlapping sessions must not start a listener.
    static void pauseFor(Object owner) {
        if (otherMics.add(owner) && running != null) {
            running.retire();
            if (running.turn == null && !running.settling) running.show(PAUSED);
        }
    }

    static void resumeAfter(Object owner) {
        if (otherMics.remove(owner) && otherMics.isEmpty() && running != null) running.listen();
    }

    static boolean enabled() { return running != null; }
    static String state() { return status; }
    static boolean isListening() {
        WakeWordService service = running;
        return service != null && service.microphone != null;
    }

    static void observe(Runnable onChange) { observers.add(onChange); }
    static void unobserve(Runnable onChange) { observers.remove(onChange); }

    private static void publish(String description) {
        status = description;
        for (Runnable observer : observers) observer.run();
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable restore = () -> show(LISTENING);
    private volatile AudioRecord microphone;
    private volatile Thread worker;
    private WakeAcknowledgementSound sound;

    // Android can hide an ongoing foreground notification while audio is already flowing.
    // Do not wait for a match (or poll Android on every 40 ms tick) to notice that.
    private final BroadcastReceiver visibility = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (running == WakeWordService.this && !permitted()) fail("Wake notification disabled.");
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(CHANNEL, "Hey Jarvis on this phone", NotificationManager.IMPORTANCE_LOW));
        IntentFilter filter = new IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED);
        filter.addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(visibility, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(visibility, filter);
    }

    private boolean permitted() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = notifications.getNotificationChannel(CHANNEL);
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            && notifications.areNotificationsEnabled() && channel != null
            && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_END_TURN.equals(action)) {
            if (running != this) stopSelf(startId);
            else if (turn != null && turn.identifier().equals(intent.getIdentifier())) stopTurn();
        } else if (ACTION_DISABLE.equals(action)) {
            disableImmediately(this);
        } else if (!ACTION_ENABLE.equals(action) || intent.getLongExtra("request", -1) != generation) {
            if (running != this) stopSelf(startId);
        } else {
            generation++;
            if (!permitted()) fail("Allow microphone access and notifications to use Hey Jarvis.");
            else if (!WakeWordSettings.candidatePresent(this)) fail(WakeWordSettings.UNAVAILABLE);
            else if (running != this) {
                try {
                    String selected = intent.getStringExtra("route");
                    automatic = selected == null || selected.isEmpty() ? null : WakeRoute.valueOf(selected);
                    if (automatic != null && automatic != WakeRoute.selected(this)) {
                        fail("Voice mode changed. Enable Hey Jarvis again.");
                        return START_NOT_STICKY;
                    }
                    int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                    if (automatic != null) {
                        recipient = automatic.recipient(this);
                        if (recipient == null) { fail("Check your voice and AI connections."); return START_NOT_STICKY; }
                        types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                        getSharedPreferences("provider-secrets", 0).registerOnSharedPreferenceChangeListener(routeChange);
                        if (automatic.voicePrefs() != null) getSharedPreferences(automatic.voicePrefs(), 0)
                            .registerOnSharedPreferenceChangeListener(routeChange);
                        getSharedPreferences("pocket-ui", 0).registerOnSharedPreferenceChangeListener(routeChange);
                        getSharedPreferences("voice_stt", 0).registerOnSharedPreferenceChangeListener(routeChange);
                    }
                    startForeground(NOTIFICATION, notification(STARTING), types);
                    sound = new WakeAcknowledgementSound(this);
                    running = this;
                    listen();
                } catch (RuntimeException denied) {
                    fail("Could not start the local listener.");
                }
            }
        }
        return START_NOT_STICKY;
    }

    private Notification notification(String description) {
        PendingIntent open = PendingIntent.getActivity(this, 41, new Intent(this, MainActivity.class),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 41, new Intent(this, WakeWordService.class)
            .setAction(ACTION_DISABLE), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder note = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Pocket Agent · Spring (Phase 115)")
            .setContentText(description).setContentIntent(open)
            .setDeleteIntent(stop).setLocalOnly(true).setOngoing(true).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(new Notification.Action.Builder(null, "Stop listening", stop).build());
        if (turn != null) {
            PendingIntent end = PendingIntent.getService(this, 42, new Intent(this, WakeWordService.class)
                .setAction(ACTION_END_TURN).setIdentifier(turn.identifier()), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            note.addAction(new Notification.Action.Builder(null,
                automatic == WakeRoute.CODEX ? "Disconnect voice" : "End request", end).build());
        }
        return note.setStyle(new Notification.BigTextStyle().bigText(description)).build();
    }

    private void show(String description) {
        if (running != this) return;
        if (!permitted()) { fail("Microphone or notification permission unavailable."); return; }
        getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(description));
        publish(description);
    }

    private void listen() {
        if (running != this || worker != null || turn != null || settling) return;
        if (!otherMics.isEmpty()) { show(PAUSED); return; }
        show(STARTING);
        if (running != this) return;
        worker = new Thread(() -> {
            synchronized (captureSlot) {
                if (worker == Thread.currentThread()) capture();
            }
        }, "Spring-local");
        worker.start();
    }

    private synchronized void retire() {
        main.removeCallbacks(restore);
        worker = null; // invalidate in-flight loading, model ticks and queued notifications
        if (microphone != null) {
            try { microphone.stop(); } catch (IllegalStateException ignored) { }
            microphone = null;
        }
    }

    private synchronized boolean acquire(Thread session, AudioRecord record) {
        if (worker != session || !permitted()) return false;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Microphone permission unavailable");
        record.startRecording();
        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
            throw new IllegalStateException("Microphone not recording");
        microphone = record;
        return true;
    }

    private void capture() {
        Thread session = Thread.currentThread();
        short[] block = new short[JarvisDetector.BLOCK];
        AudioRecord record = null;
        try (JarvisDetector detector = WakeWordSettings.load(this)) {
            if (worker != session) return;
            int size = AudioRecord.getMinBufferSize(JarvisDetector.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (size <= 0) throw new IllegalStateException("16 kHz audio unavailable");
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Microphone permission unavailable");
            record = new AudioRecord(WakeWordSettings.audioSource(this), JarvisDetector.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(4096, size));
            if (record.getState() != AudioRecord.STATE_INITIALIZED || !acquire(session, record))
                throw new IllegalStateException("Microphone unavailable");
            main.post(() -> { if (worker == session) show(automatic == null
                ? LISTENING + " · Sound only" : "Auto voice armed · " + automatic.label); });
            while (worker == session) {
                int n = record.read(block, 0, block.length, AudioRecord.READ_BLOCKING);
                if (n <= 0) throw new IllegalStateException("Audio input interrupted");
                if (worker != session) break;
                boolean detected = detector.accept(block, n);
                Arrays.fill(block, (short) 0);
                if (detected) {
                    main.post(() -> acknowledge(session));
                    if (automatic != null) break;
                }
            }
        } catch (IOException invalid) {
            main.post(() -> { if (worker == session) fail("Spring model is missing or invalid."); });
        } catch (RuntimeException unavailable) {
            main.post(() -> { if (worker == session) fail("Local listener stopped. Check microphone access."); });
        } finally {
            Arrays.fill(block, (short) 0);
            synchronized (this) {
                if (microphone == record) microphone = null;
                if (record != null) record.release();
            }
        }
    }

    private void acknowledge(Thread session) {
        if (worker != session || running != this) return;
        if (automatic != null) {
            if (turn != null || settling || !otherMics.isEmpty()) return;
            retire();
            if (!permitted() || automatic.unavailable(this) != null ||
                    !recipient.equals(automatic.recipient(this))) {
                fail("Voice settings or permission changed. Enable Hey Jarvis again.");
                return;
            }
            if (VoiceListeningService.isRunning() || SubscriptionVoiceService.isActive()) {
                show(PAUSED);
                main.postDelayed(rearm, 500);
                return;
            }
            WakeTurn next = new WakeTurn(this, automatic);
            turn = next;
            show("Hey Jarvis detected · preparing voice");
            if (!next.active()) return;
            // Android's system recognizer can take time to bind. Give its single
            // cue on ready, not when the user would still lose the first words.
            boolean cue = automatic != WakeRoute.SYSTEM && sound != null && sound.play();
            // stop() unblocks read but does not imply release(). Cross the same
            // monitor as capture's finally, without ever blocking the main looper.
            new Thread(() -> {
                synchronized (captureSlot) { /* detector and AudioRecord are gone */ }
                main.postDelayed(() -> {
                    if (turn != next) return;
                    if (!otherMics.isEmpty()) next.end("Microphone busy");
                    else next.released();
                }, cue ? 250 : 0); // 220 ms cue must not reach the command VAD.
            }, "Spring-handoff").start();
            return;
        }
        show(DETECTED);
        if (sound != null) sound.play();
        main.removeCallbacks(restore);
        main.postDelayed(restore, 5000);
    }

    private void fail(String reason) {
        shutdown();
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show();
        stopSelf();
    }

    private void shutdown() {
        retire();
        if (running == this) {
            running = null;
            publish("Off");
        }
        if (turn != null) turn.end(null);
        main.removeCallbacks(rearm);
        settling = false;
        getSharedPreferences("provider-secrets", 0).unregisterOnSharedPreferenceChangeListener(routeChange);
        if (automatic != null && automatic.voicePrefs() != null)
            getSharedPreferences(automatic.voicePrefs(), 0).unregisterOnSharedPreferenceChangeListener(routeChange);
        getSharedPreferences("pocket-ui", 0).unregisterOnSharedPreferenceChangeListener(routeChange);
        getSharedPreferences("voice_stt", 0).unregisterOnSharedPreferenceChangeListener(routeChange);
        if (sound != null) { sound.close(); sound = null; }
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    @Override public void onDestroy() {
        unregisterReceiver(visibility);
        shutdown();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
