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
        long deadline = SystemClock.elapsedRealtime() + 45_000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
        assertTrue("Wake lifecycle did not settle: " + WakeWordService.state(), condition.getAsBoolean());
    }

    private static void assertLocal() {
        assertFalse(AgentService.isRunning());
        assertFalse(VoiceListeningService.isActive());
        assertFalse(SubscriptionVoiceService.isActive());
    }

    @Test public void stopAllInvalidatesAPendingPermissionResponse() {
        inst.runOnMainSync(() -> {
            long grantedLater = WakeWordService.request();
            WakeWordService.disableImmediately(context);
            assertFalse(WakeWordService.start(context, grantedLater));
            assertFalse(WakeWordService.enabled());
        });
    }

    @Test public void cleanBuildHasNoFallbackEvenWithPermissionAndLegacyPrefs() throws Exception {
        assumeFalse(WakeWordSettings.provisioned(context));
        Activity activity = activity();
        android.content.SharedPreferences legacy = context.getSharedPreferences("wakeword", Context.MODE_PRIVATE);
        boolean hadEnabled = legacy.contains("enabled");
        boolean old = legacy.getBoolean("enabled", false);
        try {
            assertTrue(legacy.edit().putBoolean("enabled", true).commit());
            context.startService(new Intent(context, WakeWordService.class));
            SystemClock.sleep(500);
            assertFalse(WakeWordService.enabled());
            try (JarvisDetector ignored = WakeWordSettings.load(context)) { fail("Missing pack accepted"); }
            catch (java.io.IOException expected) { }
            inst.runOnMainSync(() -> WakeWordService.start(context, WakeWordService.request()));
            SystemClock.sleep(750);
            assertFalse(WakeWordService.enabled());
            assertFalse(WakeWordService.isListening());
            assertLocal();
        } finally {
            inst.runOnMainSync(() -> WakeWordService.disableImmediately(context));
            if (hadEnabled) legacy.edit().putBoolean("enabled", old).commit();
            else legacy.edit().remove("enabled").commit();
            activity.finish();
        }
    }

    // Deliver an actual local fixture event to the same callback as AudioRecord. Reflection
    // stays in the debug test: no fake provider, test intent or injection hook in production.
    static Runnable fixtureMatch() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (JarvisDetector detector = WakeWordSettings.load(context)) {
            short[] pcm = JarvisDetectorDeviceTest.fixture("hey_jarvis");
            assertTrue(detector.accept(pcm, pcm.length));
        }
        java.lang.reflect.Field instance = WakeWordService.class.getDeclaredField("running");
        java.lang.reflect.Field worker = WakeWordService.class.getDeclaredField("worker");
        java.lang.reflect.Method ack = WakeWordService.class.getDeclaredMethod("acknowledge", Thread.class);
        instance.setAccessible(true);
        worker.setAccessible(true);
        ack.setAccessible(true);
        WakeWordService service = (WakeWordService) instance.get(null);
        Thread session = (Thread) worker.get(service);
        assertNotNull(session);
        return () -> {
            try { ack.invoke(service, session); }
            catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        };
    }

    @Test public void provisionedServicePausesForBothOwnersAndStopsFromNotification() throws Exception {
        assumeTrue("RS1 not provisioned", WakeWordSettings.provisioned(context));
        Activity activity = activity();
        Object first = new Object(), second = new Object();
        try {
            inst.runOnMainSync(() -> WakeWordService.start(context, WakeWordService.request()));
            waitFor(WakeWordService::isListening);
            assertLocal();
            Runnable match = fixtureMatch();
            inst.runOnMainSync(match);
            assertTrue(WakeWordService.state().contains("detected"));
            SystemClock.sleep(400);
            assertLocal();
            inst.runOnMainSync(() -> { WakeWordService.pauseFor(first); WakeWordService.pauseFor(second); });
            assertFalse(WakeWordService.isListening());
            inst.runOnMainSync(() -> WakeWordService.resumeAfter(first));
            SystemClock.sleep(500);
            assertFalse(WakeWordService.isListening());
            inst.runOnMainSync(() -> WakeWordService.resumeAfter(second));
            waitFor(WakeWordService::isListening);
            assertLocal();
            inst.runOnMainSync(match);
            assertFalse("Discard late callbacks from a retired session", WakeWordService.state().contains("detected"));
            // No delay: a new listener must not acquire input before the retired one releases it.
            inst.runOnMainSync(() -> {
                WakeWordService.pauseFor(first);
                WakeWordService.resumeAfter(first);
            });
            waitFor(() -> WakeWordService.isListening() && WakeWordService.state().startsWith("Listening"));
            SystemClock.sleep(500);
            assertTrue("Resumed microphone closed immediately", WakeWordService.isListening());
            assertLocal();
            StatusBarNotification wake = null;
            for (StatusBarNotification n : context.getSystemService(NotificationManager.class).getActiveNotifications()) {
                if ("wakeword".equals(n.getNotification().getChannelId())) wake = n;
            }
            assertNotNull(wake);
            assertEquals("Stop listening", wake.getNotification().actions[0].title.toString());
            wake.getNotification().actions[0].actionIntent.send();
            waitFor(() -> !WakeWordService.enabled() && !WakeWordService.isListening());
            inst.runOnMainSync(match);
            assertEquals("Off", WakeWordService.state());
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
