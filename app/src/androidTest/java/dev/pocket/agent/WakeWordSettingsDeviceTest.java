package dev.pocket.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaRecorder;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class WakeWordSettingsDeviceTest {
    @Test public void microphoneSourceIsOptionalAndPersistent() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SharedPreferences prefs = context.getSharedPreferences("wakeword", Context.MODE_PRIVATE);
        boolean existed = prefs.contains("audio_source");
        int previous = prefs.getInt("audio_source", 0);
        try {
            WakeWordSettings.setStandardMicrophone(context, true);
            assertTrue(WakeWordSettings.standardMicrophone(context));
            assertEquals(MediaRecorder.AudioSource.MIC, WakeWordSettings.audioSource(context));
            WakeWordSettings.setStandardMicrophone(context, false);
            assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, WakeWordSettings.audioSource(context));
        } finally {
            SharedPreferences.Editor restore = prefs.edit();
            if (existed) restore.putInt("audio_source", previous);
            else restore.remove("audio_source");
            assertTrue(restore.commit());
        }
    }
}
