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
import java.util.Arrays;
import java.util.UUID;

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
    private static int enrollment;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable rearm = this::listen;
    private volatile AudioRecord microphone;
    private volatile Thread reader;
    private volatile float threshold = JarvisDetector.DEFAULT_THRESHOLD;
    private WakeAcknowledgementSound sound;
    private WakeRequest request;
    private String engine;
    private boolean pause, settling;
    private final SharedPreferences.OnSharedPreferenceChangeListener preferences = (prefs, key) -> {
        if (running == this && ("voiceEngine".equals(key) || "secret".equals(key) || "mode".equals(key)))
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

    static void arm(Context context) {
        if (running != null || AgentService.isStopping()) return;
        if (!AgentService.isRunning()) context.startForegroundService(
            new Intent(context, AgentService.class).setAction(AgentService.ACTION_START));
        context.startForegroundService(new Intent(context, WakeWordService.class)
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

    static WakeRequest claim(String id, Runnable close) {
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

    static void pauseForConversation() {
        WakeWordService owner = running;
        if (owner == null) return;
        owner.pause = true;
        Thread previous = owner.retire();
        // Preserve existing manual-mic ownership contract. Wake handoff itself
        // never joins the audio thread on the main looper.
        if (previous != null && previous != Thread.currentThread()) {
            try { previous.join(1000); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    static void resumeAfterConversation(Context context) {
        if (running != null) { running.pause = false; running.listen(); }
    }
    static void pauseForEnrollment() { enrollment++; stopTurn(); pauseForConversation(); }
    static void resumeAfterEnrollment() {
        if (enrollment > 0) enrollment--;
        if (enrollment == 0 && running != null) resumeAfterConversation(running);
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
            threshold = WakeWordSettings.threshold(this);
            startForeground(NOTIFICATION, notification("Checking local wake word"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            sound = new WakeAcknowledgementSound(this);
            running = this;
            AgentService.publishShared(this, Json.obj("type", "wake_status", "enabled", true));
            for (String name : new String[]{"pocket-ui","voice_stt","voice-credentials","groq-voice-credentials"})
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

    private synchronized Thread retire() {
        Thread previous = reader;
        reader = null;
        if (microphone != null) {
            try { microphone.stop(); } catch (IllegalStateException ignored) { }
            microphone = null;
        }
        return previous;
    }

    private void capture() {
        AudioRecord record = null;
        short[] block = new short[WakeDetector.BLOCK_SAMPLES];
        Thread current = Thread.currentThread();
        boolean matched = false;
        try (WakeDetector detector = WakeWordSettings.open(this, () -> threshold)) {
            int rate = WakeDetector.SAMPLE_RATE;
            int size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (size <= 0) throw new IllegalStateException("Input unavailable");
            record = new AudioRecord(WakeWordSettings.audioSource(this), rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, Math.max(4096, size));
            synchronized (this) {
                if (reader != current || !permitted()) return;
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                    throw new IllegalStateException("Input unavailable");
                microphone = record;
            }
            main.post(() -> { if (reader == current) show("Listening on this phone"); });
            while (reader == current) {
                int count = record.read(block, 0, block.length, AudioRecord.READ_BLOCKING);
                if (reader != current) break;
                if (count <= 0) throw new IllegalStateException("Input stopped");
                matched = detector.accept(block, count);
                Arrays.fill(block, (short) 0);
                if (matched) break;
            }
        } catch (Exception unavailable) {
            // Don't log audio, detector scores or provider information.
        } finally {
            Arrays.fill(block, (short) 0);
            if (record != null) {
                try { record.release(); } catch (RuntimeException ignored) { }
            }
            synchronized (this) { if (microphone == record) microphone = null; }
            boolean trigger = matched;
            main.post(() -> {
                if (reader != current || running != this) return;
                reader = null;
                if (trigger) detected();
                else {
                    disableImmediately(this);
                    android.widget.Toast.makeText(this, "Hey Jarvis stopped. Check the model and microphone.",
                        android.widget.Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    private void detected() {
        String thread = AgentService.wakeThread();
        if (!thread.matches("[a-f0-9-]{36}") || !permitted() || !engine.equals(engine(this))) {
            listen();
            return;
        }
        WakeRequest wake = new WakeRequest(thread);
        request = wake;
        wake.timeout("groq".equals(engine) ? 85_000 : 30_000);
        wake.status("Hey Jarvis detected · preparing voice");
        try {
            if ("deepgram".equals(engine)) {
                // Wait for streaming or Android speech input to report that it is
                // ready before cueing. The trigger's audio has already been cleared.
                if (startService(SubscriptionVoiceSettings.wakeIntent(this)
                        .putExtra(EXTRA_REQUEST, wake.id)) == null) wake.complete("Voice unavailable");
            } else {
                HandsFreeSpeech speech = new HandsFreeSpeech(this, wake, WakeWordService::playAcknowledgement);
                wake.cancel = speech::close;
                speech.start();
            }
        } catch (RuntimeException denied) { wake.complete("Android could not start voice"); }
    }

    final class WakeRequest implements HandsFreeSpeech.Turn {
        final String threadId;
        private final String id = UUID.randomUUID().toString();
        private final Runnable expiry = () -> complete("Voice timed out");
        private Runnable cancel;
        private boolean submitted;
        WakeRequest(String threadId) { this.threadId = threadId; }
        @Override public String engine() { return engine; }
        @Override public boolean active() { return running == WakeWordService.this && request == this && permitted(); }
        @Override public void status(String text) { if (active()) show(text); }
        void timeout(long ms) { main.removeCallbacks(expiry); if (active()) main.postDelayed(expiry, ms); }
        @Override public void submit(String session, String text) {
            if (!active() || submitted) return;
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
                    main.postDelayed(() -> { settling = false; rearm.run(); }, 650);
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
        for (String name : new String[]{"pocket-ui","voice_stt","voice-credentials","groq-voice-credentials"})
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
