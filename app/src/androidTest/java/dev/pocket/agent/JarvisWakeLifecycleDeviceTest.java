package dev.pocket.agent;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.*;

@RunWith(AndroidJUnit4.class)
public final class JarvisWakeLifecycleDeviceTest {
    private final Instrumentation inst = InstrumentationRegistry.getInstrumentation();
    private final Context context = inst.getTargetContext();

    private Activity activity() {
        assumeTrue("Use a dedicated emulator", CredentialStore.isEmulator());
        inst.getUiAutomation().grantRuntimePermission(context.getPackageName(), Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33)
            inst.getUiAutomation().grantRuntimePermission(context.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        return inst.startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void waitFor(BooleanSupplier condition) {
        long deadline = SystemClock.elapsedRealtime() + 20_000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
        assertTrue("Wake lifecycle did not settle: " + WakeWordService.state(), condition.getAsBoolean());
    }

    private static void assertLocal() {
        assertFalse(AgentService.isRunning());
        assertFalse(VoiceListeningService.isActive());
        assertFalse(SubscriptionVoiceService.isActive());
    }

    @Test public void cleanBuildHasNoFallbackEvenWithPermissionAndLegacyPrefs() throws Exception {
        assumeFalse(WakeWordSettings.provisioned(context));
        Activity activity = activity();
        android.content.SharedPreferences legacy = context.getSharedPreferences("wakeword", Context.MODE_PRIVATE);
        boolean old = legacy.getBoolean("enabled", false);
        try {
            assertTrue(legacy.edit().putBoolean("enabled", true).commit());
            context.startService(new Intent(context, WakeWordService.class));
            SystemClock.sleep(500);
            assertFalse(WakeWordService.enabled());
            try (JarvisDetector ignored = WakeWordSettings.load(context)) { fail("Missing pack accepted"); }
            catch (java.io.IOException expected) { }
            inst.runOnMainSync(() -> WakeWordService.start(context));
            SystemClock.sleep(750);
            assertFalse(WakeWordService.enabled());
            assertFalse(WakeWordService.isListening());
            assertLocal();
        } finally {
            inst.runOnMainSync(() -> WakeWordService.disableImmediately(context));
            legacy.edit().putBoolean("enabled", old).commit();
            activity.finish();
        }
    }

    @Test public void provisionedServicePausesForBothOwnersAndStopsFromNotification() throws Exception {
        assumeTrue("RS1 not provisioned", WakeWordSettings.provisioned(context));
        Activity activity = activity();
        Object first = new Object(), second = new Object();
        try {
            inst.runOnMainSync(() -> WakeWordService.start(context));
            waitFor(WakeWordService::isListening);
            assertLocal();
            inst.runOnMainSync(() -> { WakeWordService.pauseFor(first); WakeWordService.pauseFor(second); });
            assertFalse(WakeWordService.isListening());
            inst.runOnMainSync(() -> WakeWordService.resumeAfter(first));
            SystemClock.sleep(500);
            assertFalse(WakeWordService.isListening());
            inst.runOnMainSync(() -> WakeWordService.resumeAfter(second));
            waitFor(WakeWordService::isListening);
            assertLocal();
            StatusBarNotification wake = null;
            for (StatusBarNotification n : context.getSystemService(NotificationManager.class).getActiveNotifications()) {
                if ("wakeword".equals(n.getNotification().getChannelId())) wake = n;
            }
            assertNotNull(wake);
            assertEquals("Stop listening", wake.getNotification().actions[0].title.toString());
            wake.getNotification().actions[0].actionIntent.send();
            waitFor(() -> !WakeWordService.enabled() && !WakeWordService.isListening());
            assertLocal();
        } finally {
            inst.runOnMainSync(() -> {
                WakeWordService.disableImmediately(context);
                WakeWordService.resumeAfter(first);
                WakeWordService.resumeAfter(second);
            });
            activity.finish();
        }
    }
}
