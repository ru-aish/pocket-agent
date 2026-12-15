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
import android.os.SystemClock;
import java.util.Arrays;
import java.util.UUID;
import org.json.JSONObject;

/** Owns the user-armed microphone. A wake passes a single event, never its audio. */
public final class WakeWordService extends Service {
    static final String ACTION_ENABLE = "dev.pocket.agent.WAKE_ENABLE";
    static final String ACTION_DISABLE = "dev.pocket.agent.WAKE_DISABLE";
    private static final String ACTION_END = "dev.pocket.agent.WAKE_END";
    static final String EXTRA_REQUEST = "dev.pocket.agent.WAKE_REQUEST";
    private static final int NOTIFICATION = 41;
    private static final String CHANNEL = "wakeword";
    private static final Object CAPTURE_SLOT = new Object();
    private static volatile WakeWordService running;
    private static long generation;
    private static int enrollment; // Main looper only, like the wake route state.
    private static String pendingDeepgramStart;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable rearm = () -> { settling = false; listen(); };
    private final MicrophoneRetry microphoneRetry = new MicrophoneRetry();
    private volatile AudioRecord microphone;
    private volatile Thread reader;
    private volatile float threshold = JarvisDetector.DEFAULT_THRESHOLD;
    private WakeAcknowledgementSound sound;
    private WakeRequest request;
    private String engine, recipient;
    private boolean pause, settling;
    private final SharedPreferences.OnSharedPreferenceChangeListener preferences = (prefs, key) -> {
        if (running != this) return;
        if ("encrypted".equals(key)) checkMainRecipient(this);
        else if ("voiceEngine".equals(key) || "secret".equals(key) || "mode".equals(key))
            disableImmediately(this);
    };
    private final BroadcastReceiver notificationAvailability = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (running == WakeWordService.this && !permitted()) disableImmediately(context);
        }
    };

    static String engine(Context context) {
        return context.getSharedPreferences("pocket-ui", MODE_PRIVATE).getString("voiceEngine", "system");
    }

    // Keep secrets in the credential store. A revision identifies the active recipient,
    // and does not change on ordinary OAuth rotation for the same account.
    static String mainRecipient(Context context) {
        try {
            JSONObject config = new CredentialStore(context).get();
            String mode = config.optString("authMode");
            boolean configured = switch (mode) {
                case "scripted" -> BuildConfig.DEBUG && CredentialStore.isEmulator();
                case "codex-account" -> !config.optString("accessToken").isEmpty();
                default -> !mode.isEmpty() && !config.optString("apiKey").isEmpty();
            };
            return configured ? config.optString("providerRevision") : "";
        } catch (Exception unavailable) { return ""; }
    }

    static void arm(Context context) {
        if (running != null || AgentService.isStopping()) return;
        if (mainRecipient(context).isEmpty()) {
            android.widget.Toast.makeText(context, "Connect your main chat model in AI & model first",
                android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        if (!manager.areNotificationsEnabled() || (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE)) {
            android.widget.Toast.makeText(context, "Allow the Hey Jarvis notification channel to start listening",
                android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (!AgentService.isRunning()) context.startForegroundService(
            new Intent(context, AgentService.class).setAction(AgentService.ACTION_START));
        // The visible Activity may start this service normally. Once the arm
        // token and permissions are verified, onStartCommand promotes it.
        context.startService(new Intent(context, WakeWordService.class)
            .setAction(ACTION_ENABLE).putExtra("arm", ++generation));
    }

    static boolean enabled(Context context) { return running != null; }
    static boolean isListening() { WakeWordService owner = running; return owner != null && owner.microphone != null; }
    static boolean busy() { return running != null && running.request != null; }
    static void stopTurn() { if (busy()) running.request.complete(null); }

    static void updateThreshold(float value) { if (running != null) running.threshold = value; }
    static boolean playAcknowledgement() {
        return running != null && running.sound != null && running.sound.play();
    }

    static boolean deepgramStartPending() { return pendingDeepgramStart != null; }

    static void discardDeepgramStart(String id) {
        if (id == null || !id.equals(pendingDeepgramStart)) return;
        pendingDeepgramStart = null;
        WakeRequest pending = running == null ? null : running.request;
        if (pending != null && id.equals(pending.id)) pending.complete(null);
    }

    static WakeRequest claim(String id, Runnable close) {
        if (id == null || !id.equals(pendingDeepgramStart)) return null;
        pendingDeepgramStart = null;
        WakeRequest pending = running == null ? null : running.request;
        if (pending == null || !pending.active() || !pending.id.equals(id) || pending.cancel != null
                || !"deepgram".equals(pending.engine())) return null;
        pending.cancel = close;
        return pending;
    }

    static void disableImmediately(Context context) {
        generation++;
        if (running != null) running.shutdown();
        context.stopService(new Intent(context, WakeWordService.class));
    }

    static void checkMainRecipient(Context context) {
        WakeWordService owner = running;
        if (owner != null && !owner.recipient.equals(mainRecipient(context))) {
            disableImmediately(context);
            android.widget.Toast.makeText(context,
                "Hey Jarvis stopped because your main chat connection changed. Re-enable it in Voice settings.",
                android.widget.Toast.LENGTH_LONG).show();
        }
    }

    static void pauseForConversation() {
        WakeWordService owner = running;
        if (owner == null) return;
        owner.pause = true;
        owner.retire();
    }

    static void retryListening() { if (running != null) running.listen(); }

    static void resumeAfterConversation(Context context) {
        if (running != null) { running.pause = false; running.listen(); }
    }
    static void pauseForEnrollment() {
        enrollment++;
        stopTurn();
        if (running != null) running.retire();
    }

    static void resumeAfterEnrollment() {
        if (enrollment > 0 && --enrollment == 0) retryListening();
    }

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(
            CHANNEL, "Hey Jarvis wake word", NotificationManager.IMPORTANCE_LOW));
        IntentFilter filter = new IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED);
        filter.addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(notificationAvailability, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(notificationAvailability, filter);
    }

    private boolean permitted() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            && manager.areNotificationsEnabled() && channel != null
            && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_DISABLE.equals(action)) { disableImmediately(this); return START_NOT_STICKY; }
        if (ACTION_END.equals(action) && running == this) {
            if (request != null && request.id.equals(intent.getIdentifier())) request.complete(null);
            return START_NOT_STICKY;
        }
        if (!ACTION_ENABLE.equals(action) || intent.getLongExtra("arm", -1) != generation || !permitted()) {
            if (running != this) stopSelf(startId);
            return START_NOT_STICKY;
        }
        generation++;
        if (running != null) return START_NOT_STICKY;
        try {
            engine = engine(this);
            recipient = mainRecipient(this);
            if (recipient.isEmpty()) { stopSelf(startId); return START_NOT_STICKY; }
            threshold = WakeWordSettings.threshold(this);
            startForeground(NOTIFICATION, notification("Checking local wake word"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            sound = new WakeAcknowledgementSound(this);
            running = this;
            AgentService.publishShared(this, Json.obj("type", "wake_status", "enabled", true));
            for (String name : new String[]{"pocket-ui","voice_stt","voice-credentials","groq-voice-credentials","provider-secrets"})
                getSharedPreferences(name, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(preferences);
            listen();
        } catch (RuntimeException denied) { shutdown(); stopSelf(startId); }
        return START_NOT_STICKY;
    }

    private Notification notification(String status) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, NOTIFICATION, new Intent(this, MainActivity.class), flags);
        PendingIntent stop = PendingIntent.getService(this, NOTIFICATION,
            new Intent(this, WakeWordService.class).setAction(ACTION_DISABLE), flags);
        Notification.Builder message = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Pocket Agent · Hey Jarvis")
            .setContentText(status).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setLocalOnly(true).setDeleteIntent(stop)
            .addAction(new Notification.Action.Builder(null, "Stop listening", stop).build());
        if (request != null) {
            PendingIntent end = PendingIntent.getService(this, NOTIFICATION+1, new Intent(this, WakeWordService.class)
                .setAction(ACTION_END).setIdentifier(request.id), flags);
            message.addAction(new Notification.Action.Builder(null, "End voice request", end).build());
        }
        return message.build();
    }

    private void show(String status) {
        if (running == this) getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(status));
    }

    private synchronized void listen() {
        if (running != this || reader != null || request != null || settling || pause || enrollment != 0
                || VoiceListeningService.isRunning() || SubscriptionVoiceService.isActive()) return;
        if (!permitted()) { disableImmediately(this); return; }
        reader = new Thread(() -> {
            synchronized (CAPTURE_SLOT) {
                if (reader == Thread.currentThread()) capture();
            }
        }, "PocketWake");
        reader.start();
    }

    private synchronized void retire() {
        // Invalidate any in-flight acquisition under the same lock as startRecording.
        // Stop active recording before a manual handoff. The reader releases its
        // record and detector on exit; the main looper does not wait for model I/O.
        reader = null;
        if (microphone != null) {
            try { microphone.stop(); } catch (RuntimeException ignored) { }
            microphone = null;
        }
    }

    private void capture() {
        AudioRecord record = null;
        short[] block = new short[WakeDetector.BLOCK_SAMPLES];
        Thread current = Thread.currentThread();
        boolean matched = false, microphoneFailure = false;
        long inputStartedAt = -1;
        try (WakeDetector detector = WakeWordSettings.open(this, () -> threshold)) {
            microphoneFailure = true;
            int rate = WakeDetector.SAMPLE_RATE;
            int size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (size <= 0) throw new IllegalStateException("Input unavailable");
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Microphone permission was revoked");
            record = new AudioRecord(WakeWordSettings.audioSource(this), rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, Math.max(4096, size));
            synchronized (this) {
                if (reader != current) return;
                if (!permitted()) throw new SecurityException("Microphone or notification permission was revoked");
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                    throw new IllegalStateException("Input unavailable");
                microphone = record;
                inputStartedAt = SystemClock.elapsedRealtime();
            }
            main.post(() -> {
                if (reader == current) show(AgentService.wakePaused() ? "Pocket paused · Send a chat message to resume"
                    : "Listening on this phone");
            });
            while (reader == current) {
                microphoneFailure = true;
                int count = record.read(block, 0, block.length, AudioRecord.READ_BLOCKING);
                if (reader != current) break;
                if (count <= 0) throw new IllegalStateException("Input stopped");
                microphoneFailure = false;
                matched = detector.accept(block, count);
                Arrays.fill(block, (short) 0);
                if (matched) break;
            }
        } catch (SecurityException denied) {
            matched = false;
            microphoneFailure = false;
        } catch (Exception unavailable) {
            // Don't log audio, detector scores or provider information.
            matched = false;
        } finally {
            Arrays.fill(block, (short) 0);
            if (record != null) {
                try { record.release(); } catch (RuntimeException ignored) { }
            }
            synchronized (this) { if (microphone == record) microphone = null; }
            boolean trigger = matched, retryable = microphoneFailure;
            long activeFor = inputStartedAt < 0 ? 0 : SystemClock.elapsedRealtime() - inputStartedAt;
            main.post(() -> {
                if (reader != current || running != this) return;
                reader = null;
                if (trigger) {
                    microphoneRetry.reset();
                    detected();
                } else {
                    long delay = retryable && permitted() ? microphoneRetry.delayAfterFailure(activeFor) : -1;
                    if (delay >= 0) {
                        settling = true;
                        show("Microphone interrupted · Retrying");
                        main.postDelayed(rearm, delay);
                    } else {
                        disableImmediately(this);
                        android.widget.Toast.makeText(this, "Hey Jarvis stopped. Check the model and microphone.",
                            android.widget.Toast.LENGTH_LONG).show();
                    }
                }
            });
        }
    }

    // A still-armed service can recover from temporary audio failures, but
    // prompt fail-closed for permission/model errors and don't loop forever.
    static final class MicrophoneRetry {
        private int attempts;
        void reset() { attempts = 0; }
        long delayAfterFailure(long activeForMs) {
            if (activeForMs >= 30_000) reset();
            return switch (attempts) {
                case 0 -> { attempts++; yield 1_000; }
                case 1 -> { attempts++; yield 2_500; }
                default -> -1;
            };
        }
    }

    private void detected() {
        if (pause || enrollment != 0 || VoiceListeningService.isRunning() || SubscriptionVoiceService.isActive()) return;
        String thread = AgentService.wakeThread();
        if (!permitted() || !engine.equals(engine(this)) || !recipient.equals(mainRecipient(this))) {
            disableImmediately(this);
            return;
        }
        if (AgentService.wakePaused() || !thread.matches("[a-f0-9-]{36}")) {
            listen();
            return;
        }
        WakeRequest wake = new WakeRequest(thread);
        request = wake;
        wake.timeout("groq".equals(engine) ? 85_000 : 30_000);
        wake.status("Hey Jarvis detected · preparing voice");
        try {
            if ("deepgram".equals(engine)) {
                // The trigger's audio is already cleared; the manual voice
                // service claims only this one-use request ID.
                pendingDeepgramStart = wake.id;
                if (startService(SubscriptionVoiceSettings.wakeIntent(this)
                        .putExtra(EXTRA_REQUEST, wake.id)) == null) {
                    pendingDeepgramStart = null;
                    wake.complete("Voice unavailable");
                }
            } else {
                HandsFreeSpeech speech = new HandsFreeSpeech(this, wake, WakeWordService::playAcknowledgement);
                wake.cancel = speech::close;
                speech.start();
            }
        } catch (RuntimeException denied) {
            if (wake.id.equals(pendingDeepgramStart)) pendingDeepgramStart = null;
            wake.complete("Android could not start voice");
        }
    }

    final class WakeRequest implements HandsFreeSpeech.Turn {
        final String threadId;
        final String providerRevision;
        private final String id = UUID.randomUUID().toString();
        private final Runnable expiry = () -> complete("Voice timed out");
        private Runnable cancel;
        private boolean submitted;
        WakeRequest(String threadId) {
            this.threadId = threadId;
            this.providerRevision = recipient;
        }
        @Override public String engine() { return engine; }
        @Override public boolean active() { return running == WakeWordService.this && request == this && permitted(); }
        @Override public void status(String text) { if (active()) show(text); }
        void timeout(long ms) { main.removeCallbacks(expiry); if (active()) main.postDelayed(expiry, ms); }
        @Override public void submit(String session, String text) {
            if (!active() || submitted) return;
            if (!providerRevision.equals(mainRecipient(WakeWordService.this))) {
                disableImmediately(WakeWordService.this); return;
            }
            if (text == null || text.trim().isEmpty() || text.length() > 50_000) { complete("No usable speech"); return; }
            submitted = true;
            timeout(120_000);
            AgentService.submitHandsFree(this, session, text.trim());
        }
        @Override public void complete(String result) {
            main.removeCallbacks(expiry);
            if (request != this) return;
            request = null;
            try { if (cancel != null) cancel.run(); }
            finally {
                cancel = null;
                if (running == WakeWordService.this) {
                    settling = true;
                    show(result == null ? "Returning to local listening" : result);
                    main.postDelayed(rearm, 650);
                }
            }
        }
    }

    private void shutdown() {
        if (running == this) {
            running = null;
            AgentService.publishShared(this, Json.obj("type", "wake_status", "enabled", false));
        }
        retire();
        if (request != null) request.complete(null);
        main.removeCallbacksAndMessages(null);
        microphoneRetry.reset();
        settling = false;
        pause = false;
        for (String name : new String[]{"pocket-ui","voice_stt","voice-credentials","groq-voice-credentials","provider-secrets"})
            getSharedPreferences(name, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(preferences);
        if (sound != null) { sound.close(); sound = null; }
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    @Override public void onDestroy() {
        unregisterReceiver(notificationAvailability);
        shutdown();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
