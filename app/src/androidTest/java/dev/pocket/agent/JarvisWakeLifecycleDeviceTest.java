package dev.pocket.agent;

import android.Manifest;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.os.Build;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Real Android AudioRecord service lifecycle on an isolated emulator. */
@RunWith(AndroidJUnit4.class)
public final class JarvisWakeLifecycleDeviceTest {
    private static void await(String why, BooleanSupplier check) {
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (!check.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(75);
        assertTrue(why, check.getAsBoolean());
    }

    @Test public void microphoneRecoveryUsesABoundedBudgetThatResetsAfterStableCapture() {
        WakeWordService.MicrophoneRetry timeout = new WakeWordService.MicrophoneRetry();
        assertEquals(1_000, timeout.delayAfterFailure(0));
        assertEquals(2_500, timeout.delayAfterFailure(100));
        assertEquals(-1, timeout.delayAfterFailure(100));
        assertEquals(-1, timeout.delayAfterFailure(29_999));
        assertEquals(1_000, timeout.delayAfterFailure(30_000));
        timeout.reset();
        assertEquals(1_000, timeout.delayAfterFailure(0));
    }

    @Test public void wakeNeedsFreshOptInAndReleasesMicrophoneOnStop() {
        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        Context app = inst.getTargetContext();
        inst.getUiAutomation().grantRuntimePermission(app.getPackageName(), Manifest.permission.RECORD_AUDIO);
        if (android.os.Build.VERSION.SDK_INT >= 33)
            inst.getUiAutomation().grantRuntimePermission(app.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        MainActivity activity = (MainActivity)inst.startActivitySync(
            new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            // An old sticky preference cannot rearm the mic without fresh opt-in.
            app.getSharedPreferences("wakeword",Context.MODE_PRIVATE).edit().putBoolean("enabled",true).commit();
            inst.runOnMainSync(() -> activity.startService(new Intent(activity, WakeWordService.class)));
            inst.waitForIdleSync();
            assertFalse(WakeWordService.isListening());
            inst.runOnMainSync(() -> WakeWordService.arm(activity));
            await("Wake microphone did not start after opt-in", WakeWordService::isListening);
            SystemClock.sleep(900);
            assertTrue("Wake microphone did not stay active", WakeWordService.isListening());
            inst.runOnMainSync(() -> WakeWordService.checkMainRecipient(app));
            assertTrue("Unchanged main connection stopped wake capture", WakeWordService.isListening());

            inst.runOnMainSync(WakeWordService::pauseForConversation);
            assertFalse("Wake microphone remained active at manual handoff", WakeWordService.isListening());
            verifyManualMicrophone(app);
            inst.runOnMainSync(WakeWordService::pauseForEnrollment);
            try {
                // A replacement enrollment window may open before the old worker
                // has finished releasing its microphone.
                inst.runOnMainSync(WakeWordService::pauseForEnrollment);
                inst.runOnMainSync(WakeWordService::resumeAfterEnrollment);
                assertFalse("Wake restarted during the remaining enrollment", WakeWordService.isListening());
            } finally { inst.runOnMainSync(WakeWordService::resumeAfterEnrollment); }
            SystemClock.sleep(300);
            assertFalse("Enrollment cleanup cleared the manual microphone pause", WakeWordService.isListening());
            inst.runOnMainSync(() -> WakeWordService.resumeAfterConversation(app));
            await("Wake microphone did not resume after manual handoff", WakeWordService::isListening);

            // A replacement enrollment window may open before the old worker
            // has finished releasing its microphone.
            inst.runOnMainSync(() -> {
                WakeWordService.pauseForEnrollment();
                WakeWordService.pauseForEnrollment();
                WakeWordService.resumeAfterEnrollment();
            });
            try {
                SystemClock.sleep(300);
                assertFalse("Wake restarted during the remaining enrollment", WakeWordService.isListening());
            } finally { inst.runOnMainSync(WakeWordService::resumeAfterEnrollment); }
            await("Wake microphone did not resume when enrollments ended", WakeWordService::isListening);

            inst.runOnMainSync(() -> WakeWordService.disableImmediately(app));
            await("Disabling wake did not stop the service and microphone",
                () -> !WakeWordService.enabled(app) && !WakeWordService.isListening());
            SystemClock.sleep(900);
            assertFalse(WakeWordService.isListening());
        } finally {
            inst.runOnMainSync(() -> {
                WakeWordService.disableImmediately(app);
                app.stopService(new Intent(app, AgentService.class));
                app.getSharedPreferences("wakeword",Context.MODE_PRIVATE).edit().remove("enabled").apply();
                activity.finish();
            });
        }
    }

    private static void verifyManualMicrophone(Context app) {
        int rate = WakeDetector.SAMPLE_RATE;
        int encoding = AudioFormat.ENCODING_PCM_16BIT;
        int size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, encoding);
        assertTrue("Manual recorder buffer unavailable", size > 0);
        AudioRecord manual = new AudioRecord(WakeWordSettings.audioSource(app), rate,
            AudioFormat.CHANNEL_IN_MONO, encoding, Math.max(size, 4096));
        try {
            manual.startRecording();
            assertEquals("Manual recorder failed to acquire input",
                AudioRecord.RECORDSTATE_RECORDING, manual.getRecordingState());
            if (Build.VERSION.SDK_INT >= 29) {
                await("Manual recorder input was unavailable or silenced after handoff", () -> {
                    android.media.AudioRecordingConfiguration active = manual.getActiveRecordingConfiguration();
                    return active != null && !active.isClientSilenced();
                });
            }
        } finally { manual.release(); }
    }
}
