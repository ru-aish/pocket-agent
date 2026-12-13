package dev.pocket.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaRecorder;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/** Research pack is provisioned privately after install. No download, asset fallback or release flag. */
final class WakeWordSettings {
    static final String UNAVAILABLE = "Spring (Phase 115) is unavailable. This build has no local model.";
    static final String PRIVACY = "Listen for “Hey Jarvis” in the background. Audio stays in memory "
        + "on this phone. Anyone nearby can trigger the phrase. A match only plays a sound and updates the notification. "
        + "Start voice separately to use your selected speech provider.";
    private static final String AUDIO_SOURCE_KEY = "audio_source";

    static File pack(Context context) {
        return new File(context.getNoBackupFilesDir(), "spring.jck");
    }

    static boolean candidatePresent(Context context) {
        return BuildConfig.DEBUG && pack(context).isFile() && pack(context).length() == JarvisDetector.PACK_SIZE;
    }

    // Background UI preflight. Check the same pin again at load time, never trust the UI
    // result or a file size as authorization to open AudioRecord.
    static boolean provisioned(Context context) {
        if (!candidatePresent(context)) return false;
        try (FileInputStream stream = new FileInputStream(pack(context))) {
            JarvisDetector.verified(stream);
            return true;
        } catch (IOException invalid) {
            return false;
        }
    }

    static JarvisDetector load(Context context) throws IOException {
        if (!candidatePresent(context)) throw new IOException(UNAVAILABLE);
        try (FileInputStream stream = new FileInputStream(pack(context))) {
            return new JarvisDetector(stream);
        }
    }

    static int audioSource(Context context) {
        return standardMicrophone(context) ? MediaRecorder.AudioSource.MIC : MediaRecorder.AudioSource.VOICE_RECOGNITION;
    }

    static boolean standardMicrophone(Context context) {
        return prefs(context).getInt(AUDIO_SOURCE_KEY, 0) == 1;
    }

    static void setStandardMicrophone(Context context, boolean standard) {
        prefs(context).edit().putInt(AUDIO_SOURCE_KEY, standard ? 1 : 0).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("wakeword", Context.MODE_PRIVATE);
    }

    private WakeWordSettings() {}
}
