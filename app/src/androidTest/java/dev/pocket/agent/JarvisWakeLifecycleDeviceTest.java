package dev.pocket.agent;

import android.Manifest;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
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
    private static void await(BooleanSupplier check) {
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (!check.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(75);
        assertTrue(check.getAsBoolean());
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
            await(WakeWordService::isListening);
            SystemClock.sleep(900);
            assertTrue(WakeWordService.isListening());
            inst.runOnMainSync(() -> WakeWordService.disableImmediately(app));
            await(() -> !WakeWordService.enabled(app) && !WakeWordService.isListening());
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
}
