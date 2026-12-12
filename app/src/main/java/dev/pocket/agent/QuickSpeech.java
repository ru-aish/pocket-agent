package dev.pocket.agent;

import android.Manifest;
import android.annotation.TargetApi;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognitionSupport;
import android.speech.RecognitionSupportCallback;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/** One foreground turn. No default recognizer, account, contact hints or network fallback. */
@TargetApi(33)
class QuickSpeech implements RecognitionListener, AutoCloseable {
    interface Factory {
        QuickSpeech create(Context context, Consumer<String> status, Consumer<List<String>> result);
    }

    private final Context context;
    private final Consumer<String> status;
    private final Consumer<List<String>> result;
    private final Handler main = new Handler(Looper.getMainLooper());
    private SpeechRecognizer recognizer;
    private volatile boolean cancelled;
    private volatile AudioRecord microphone;

    QuickSpeech(Context context, Consumer<String> status, Consumer<List<String>> result) {
        this.context = context.getApplicationContext();
        this.status = status;
        this.result = result;
    }

    // The wake and ASR microphones are separate. Android may silently ignore EXTRA_AUDIO_SOURCE,
    // so command capture needs an explicit new tap after the wake recorder has been released.
    Thread waitForWake(Runnable ready) {
        main.postDelayed(() -> finish(null), 35_000);
        WakeWordService.pauseForLocalMic();
        Thread worker = new Thread(() -> {
            boolean detected = false;
            try { detected = detect(); }
            catch (Exception unavailable) { /* No speech or recorder errors in device logs. */ }
            finally {
                boolean triggered = detected;
                // close() cancels our handler queue. This separate executor must release the mic lease.
                context.getMainExecutor().execute(() -> {
                    WakeWordService.resumeAfterLocalMic();
                    if (cancelled) return;
                    if (!triggered) { finish(null); return; }
                    close();
                    ready.run();
                });
            }
        }, "QuickWake");
        worker.start();
        return worker;
    }

    boolean detect() throws Exception {
        try (JarvisDetector detector = new JarvisDetector(context)) {
            JarvisTrigger trigger = new JarvisTrigger(detector, JarvisProfile.read(context));
            int rate = JarvisDetector.SAMPLE_RATE;
            int channel = AudioFormat.CHANNEL_IN_MONO, format = AudioFormat.ENCODING_PCM_16BIT;
            int min = AudioRecord.getMinBufferSize(rate, channel, format);
            if (min < 0 || cancelled || context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) return false;
            AudioRecord record = new AudioRecord(WakeWordSettings.audioSource(context), rate, channel,
                format, Math.max(min, rate * 2));
            try {
                microphone = record;
                if (cancelled) return false;
                float threshold = WakeWordSettings.threshold(context);
                short[] block = new short[JarvisDetector.FRAME_SAMPLES];
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) return false;
                main.post(() -> { if (!cancelled) status.accept("Say “Hey Jarvis”, then wait for the prompt."); });
                long deadline = SystemClock.elapsedRealtime() + 30_000;
                while (!cancelled && SystemClock.elapsedRealtime() < deadline) {
                    if (record.read(block, 0, block.length) != block.length) return false;
                    byte[] tail = trigger.accept(block, threshold);
                    if (tail != null) {
                        Arrays.fill(tail, (byte) 0);
                        return true;
                    }
                }
                return false;
            } finally {
                microphone = null;
                record.release();
            }
        }
    }

    void start(String language) {
        try {
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) { finish(null); return; }
            recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
            recognizer.setRecognitionListener(this);
            Intent request = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
            main.postDelayed(() -> finish(null), 5000);
            recognizer.checkRecognitionSupport(request, context.getMainExecutor(), new RecognitionSupportCallback() {
                @Override public void onSupportResult(RecognitionSupport support) {
                    if (cancelled) return;
                    if (support == null || support.getInstalledOnDeviceLanguages().stream()
                            .noneMatch(language::equalsIgnoreCase)) { finish(null); return; }
                    main.removeCallbacksAndMessages(null);
                    main.postDelayed(() -> finish(null), 15_000);
                    try {
                        status.accept("Listening on this phone…");
                        recognizer.startListening(request);
                    } catch (RuntimeException unavailable) { finish(null); }
                }
                @Override public void onError(int error) { finish(null); }
            });
        } catch (RuntimeException unavailable) { finish(null); }
    }

    @Override public void onResults(Bundle results) {
        finish(results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION));
    }
    @Override public void onError(int error) { finish(null); }
    @Override public void onPartialResults(Bundle ignored) {}
    @Override public void onReadyForSpeech(Bundle ignored) {}
    @Override public void onBeginningOfSpeech() {}
    @Override public void onEndOfSpeech() {}
    @Override public void onRmsChanged(float ignored) {}
    @Override public void onBufferReceived(byte[] ignored) {}
    @Override public void onEvent(int type, Bundle ignored) {}

    private void finish(List<String> finals) {
        if (cancelled) return;
        close();
        result.accept(finals);
    }

    @Override public void close() {
        cancelled = true;
        main.removeCallbacksAndMessages(null);
        AudioRecord record = microphone;
        if (record != null) try { record.stop(); } catch (RuntimeException ignored) { }
        if (recognizer != null) {
            try { recognizer.cancel(); } catch (RuntimeException ignored) { }
            try { recognizer.destroy(); } catch (RuntimeException ignored) { }
            recognizer = null;
        }
    }
}
