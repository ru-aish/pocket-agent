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
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognitionSupport;
import android.speech.RecognitionSupportCallback;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.IOException;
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
    private ParcelFileDescriptor read, write;
    private volatile boolean cancelled, delivered;
    private volatile AudioRecord microphone;

    QuickSpeech(Context context, Consumer<String> status, Consumer<List<String>> result) {
        this.context = context.getApplicationContext();
        this.status = status;
        this.result = result;
    }

    void start(String language, boolean waitForWake) {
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
            if (waitForWake) {
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                read = pipe[0];
                write = pipe[1];
                request.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, JarvisDetector.SAMPLE_RATE)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            }
            main.postDelayed(() -> finish(null), 5000);
            recognizer.checkRecognitionSupport(request, context.getMainExecutor(), new RecognitionSupportCallback() {
                @Override public void onSupportResult(RecognitionSupport support) {
                    if (cancelled) return;
                    if (support == null || support.getInstalledOnDeviceLanguages().stream()
                            .noneMatch(language::equalsIgnoreCase)) { finish(null); return; }
                    main.removeCallbacksAndMessages(null);
                    main.postDelayed(() -> finish(null), waitForWake ? 50_000 : 15_000);
                    if (waitForWake) {
                        WakeWordService.pauseForEnrollment(); // keep exclusivity until the recorder is released
                        new Thread(() -> capture(request), "QuickWake").start();
                    } else listen(request);
                }
                @Override public void onError(int error) { finish(null); }
            });
        } catch (IOException | RuntimeException unavailable) { finish(null); }
    }

    private void listen(Intent request) {
        if (cancelled) return;
        try {
            status.accept(read == null ? "Listening on this phone…" : "Recognizing on this phone…");
            recognizer.startListening(request);
        } catch (RuntimeException unavailable) { finish(null); }
    }

    private void capture(Intent request) {
        byte[] pcm = null;
        try {
            pcm = record();
        } catch (Exception unavailable) {
            // No speech or recorder errors in device logs.
        } finally {
            main.post(WakeWordService::resumeAfterEnrollment);
        }
        if (pcm == null || cancelled) { main.post(() -> finish(null)); return; }
        main.post(() -> listen(request));
        // A recognizer may ignore EXTRA_AUDIO_SOURCE. Bound the writer and reject unconsumed audio.
        try {
            Os.fcntlInt(write.getFileDescriptor(), OsConstants.F_SETFL, OsConstants.O_NONBLOCK);
            int offset = 0;
            while (!cancelled && offset < pcm.length) {
                try { offset += Os.write(write.getFileDescriptor(), pcm, offset, pcm.length - offset); }
                catch (ErrnoException e) {
                    if (e.errno != OsConstants.EAGAIN) throw e;
                    SystemClock.sleep(10);
                }
            }
            delivered = offset == pcm.length;
        } catch (Exception unavailable) {
            main.post(() -> finish(null));
        } finally {
            Arrays.fill(pcm, (byte) 0);
            try { write.close(); } catch (IOException ignored) { }
        }
    }

    private byte[] record() throws Exception {
        try (JarvisDetector detector = new JarvisDetector(context)) {
            JarvisTrigger trigger = new JarvisTrigger(detector, JarvisProfile.read(context));
            int rate = JarvisDetector.SAMPLE_RATE;
            int channel = AudioFormat.CHANNEL_IN_MONO, format = AudioFormat.ENCODING_PCM_16BIT;
            int min = AudioRecord.getMinBufferSize(rate, channel, format);
            if (min < 0 || cancelled || context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) return null;
            AudioRecord record = new AudioRecord(WakeWordSettings.audioSource(context), rate, channel,
                format, Math.max(min, rate * 2));
            try {
                microphone = record;
                if (cancelled) return null;
                float threshold = WakeWordSettings.threshold(context);
                short[] block = new short[JarvisDetector.FRAME_SAMPLES];
                record.startRecording();
                main.post(() -> { if (!cancelled) status.accept("Say “Hey Jarvis” and your command."); });
                long deadline = SystemClock.elapsedRealtime() + 30_000;
                while (!cancelled && SystemClock.elapsedRealtime() < deadline) {
                    if (record.read(block, 0, block.length) != block.length) return null;
                    byte[] tail = trigger.accept(block, threshold);
                    if (tail == null) continue;
                    main.post(() -> { if (!cancelled) status.accept("Heard Hey Jarvis. Finish your command…"); });
                    // Same AudioRecord. No microphone gap between detection and command capture.
                    byte[] clip = Arrays.copyOf(tail, tail.length + 5 * rate * 2);
                    int offset = tail.length;
                    while (!cancelled && offset < clip.length) {
                        int n = record.read(clip, offset, Math.min(2560, clip.length - offset));
                        if (n <= 0) return null;
                        offset += n;
                    }
                    return cancelled ? null : clip;
                }
                return null;
            } finally {
                microphone = null;
                record.release();
            }
        }
    }

    @Override public void onResults(Bundle results) {
        if (cancelled) return;
        if (read != null) {
            try {
                if (!delivered || new ParcelFileDescriptor.AutoCloseInputStream(read).available() != 0) {
                    finish(null); return;
                }
            } catch (IOException | RuntimeException unavailable) { finish(null); return; }
        }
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
        try { if (read != null) read.close(); } catch (IOException ignored) { }
        try { if (write != null) write.close(); } catch (IOException ignored) { }
    }
}
