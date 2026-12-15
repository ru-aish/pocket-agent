package dev.pocket.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaRecorder;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.function.DoubleSupplier;

/** Wake-word tuning is independent from the Deepgram/provider credentials. */
final class WakeWordSettings {
    static final int DEFAULT_PERCENT = 75;
    static final int MIN_PERCENT = 1;
    static final int MAX_PERCENT = 99;
    static final int SOURCE_VOICE_RECOGNITION = 0;
    static final int SOURCE_STANDARD_MIC = 1;
    private static final String PREFS = "wakeword";
    private static final String THRESHOLD_KEY = "threshold_percent";
    private static final String AUDIO_SOURCE_KEY = "audio_source";
    private static final String PREVIEW_PACKAGE = "dev.pocket.agent.uipreview";

    static File springPack(Context context) {
        return new File(context.getNoBackupFilesDir(), "spring.jck");
    }

    static boolean springSelected(Context context) {
        // A regular debug install, private-phone APK or signed release cannot
        // activate the evaluation detector. The pack is never an app asset.
        return BuildConfig.DEBUG && PREVIEW_PACKAGE.equals(context.getPackageName())
            && Files.exists(springPack(context).toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    static WakeDetector open(Context context, DoubleSupplier threshold) throws Exception {
        if (springSelected(context)) {
            File file = springPack(context);
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                    || file.length() != SpringDetector.PACK_SIZE)
                throw new IOException("Invalid private Spring pack");
            // Verify the complete pinned file from the same stream we parse.
            // No corrupt-pack fallback to a detector the user did not choose.
            try (FileInputStream stream = new FileInputStream(file)) {
                return new SpringDetector(stream);
            }
        }
        JarvisProfile.Profile profile = JarvisProfile.read(context);
        return new LegacyDetector(new JarvisDetector(context), profile, threshold);
    }

    private static final class LegacyDetector implements WakeDetector {
        private final JarvisDetector engine;
        private final JarvisProfile.Profile profile;
        private final DoubleSupplier threshold;
        private final short[] frame = new short[JarvisDetector.FRAME_SAMPLES];
        private int filled;
        private boolean closed;

        LegacyDetector(JarvisDetector engine, JarvisProfile.Profile profile, DoubleSupplier threshold) {
            this.engine = engine;
            this.profile = profile;
            this.threshold = threshold;
        }

        @Override public boolean accept(short[] pcm, int count) throws Exception {
            if (closed) throw new IllegalStateException("Detector closed");
            if (count < 0 || count > pcm.length) throw new IllegalArgumentException("Invalid PCM length");
            boolean matched = false;
            for (int offset = 0; offset < count; ) {
                int take = Math.min(frame.length - filled, count - offset);
                System.arraycopy(pcm, offset, frame, filled, take);
                filled += take;
                offset += take;
                if (filled == frame.length) {
                    try {
                        float score = engine.process(frame);
                        if (profile != null) score = profile.adjust(engine.featureSnapshot(), score);
                        matched |= score >= threshold.getAsDouble();
                    } finally {
                        Arrays.fill(frame, (short) 0);
                        filled = 0;
                    }
                }
            }
            return matched;
        }

        @Override public void close() throws Exception {
            if (closed) return;
            closed = true;
            Arrays.fill(frame, (short) 0);
            filled = 0;
            engine.close();
        }
    }

    static int thresholdPercent(Context context) {
        int value = prefs(context).getInt(THRESHOLD_KEY, DEFAULT_PERCENT);
        return Math.max(MIN_PERCENT, Math.min(MAX_PERCENT, value));
    }

    static float threshold(Context context) {
        return thresholdPercent(context) / 100f;
    }

    static void setThresholdPercent(Context context, int value) {
        if (value < MIN_PERCENT || value > MAX_PERCENT)
            throw new IllegalArgumentException("Wake threshold must be between 1 and 99 percent");
        prefs(context).edit().putInt(THRESHOLD_KEY, value).apply();
        WakeWordService.updateThreshold(value / 100f);
    }

    static int audioSource(Context context) {
        return prefs(context).getInt(AUDIO_SOURCE_KEY, SOURCE_VOICE_RECOGNITION) == SOURCE_STANDARD_MIC
            ? MediaRecorder.AudioSource.MIC : MediaRecorder.AudioSource.VOICE_RECOGNITION;
    }

    static boolean standardMicrophone(Context context) {
        return prefs(context).getInt(AUDIO_SOURCE_KEY, SOURCE_VOICE_RECOGNITION) == SOURCE_STANDARD_MIC;
    }

    static void setStandardMicrophone(Context context, boolean standard) {
        prefs(context).edit().putInt(AUDIO_SOURCE_KEY,
            standard ? SOURCE_STANDARD_MIC : SOURCE_VOICE_RECOGNITION).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private WakeWordSettings() { }
}
