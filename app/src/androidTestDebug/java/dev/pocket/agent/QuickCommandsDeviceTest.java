package dev.pocket.agent;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Bundle;
import android.os.SystemClock;
import android.speech.SpeechRecognizer;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.ActivityTestRule;
import dev.pocket.control.ControlBackend;
import dev.pocket.control.ControlException;
import org.json.JSONObject;
import java.io.DataInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class QuickCommandsDeviceTest {
    public static class Sink extends Activity {
        @Override protected void onCreate(Bundle saved) { super.onCreate(saved); finish(); }
    }

    @Rule public ActivityTestRule<MainActivity> rule = new ActivityTestRule<>(MainActivity.class);
    private final Instrumentation test = InstrumentationRegistry.getInstrumentation();
    private final Context context = test.getTargetContext();
    private final List<Intent> attempts = new ArrayList<>();
    private QuickCommandsActivity screen;
    private QuickSpeech fixture;
    private static final String COMMAND = "Call a name or text someone saying…";

    private final Instrumentation.ActivityMonitor block = new Instrumentation.ActivityMonitor() {
        @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
            attempts.add(new Intent(intent));
            return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
        }
    };

    private void until(BooleanSupplier predicate, String label) {
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate.getAsBoolean()) return;
            SystemClock.sleep(80);
        }
        fail(label);
    }

    private <T extends View> T find(View v, Class<T> type, String label) {
        if (type.isInstance(v)) {
            if (label == null) return type.cast(v);
            CharSequence value = v instanceof EditText ? ((EditText)v).getHint() : ((TextView)v).getText();
            if (label.contentEquals(value)) return type.cast(v);
        }
        if (v instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            T match = find(group.getChildAt(i), type, label);
            if (match != null) return match;
        }
        return null;
    }

    // Only labels and headings from the disposable fixture, never text inputs.
    private String summary(View v) {
        if (v instanceof EditText) return "";
        if (v instanceof TextView text) return "[" + text.getText() + "]";
        StringBuilder visible = new StringBuilder();
        if (v instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++)
            visible.append(summary(group.getChildAt(i)));
        return visible.toString();
    }

    private <T extends View> T view(Class<T> type, String label) {
        T v = find(screen.getWindow().getDecorView(), type, label);
        assertNotNull("Missing control: " + label + "; UI: " + summary(screen.getWindow().getDecorView()), v);
        return v;
    }

    private void tap(String label) { test.runOnMainSync(() -> view(Button.class, label).performClick()); }
    private void see(String label) { test.runOnMainSync(() -> view(TextView.class, label)); }
    private void type(String hint, String text) { test.runOnMainSync(() -> view(EditText.class, hint).setText(text)); }
    private void pause() { SystemClock.sleep(1100); }
    private void awaitButton(String label) {
        until(() -> {
            AtomicReference<Button> ready = new AtomicReference<>();
            test.runOnMainSync(() -> ready.set(find(screen.getWindow().getDecorView(), Button.class, label)));
            return ready.get() != null;
        }, "Expected control: " + label);
    }

    private void javascript(String expression) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        test.runOnMainSync(() -> find(rule.getActivity().getWindow().getDecorView(), WebView.class, null)
            .evaluateJavascript(expression, value -> { result.set(value); done.countDown(); }));
        assertTrue(done.await(12, TimeUnit.SECONDS));
        assertEquals("true", result.get());
    }

    private void settings() throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        for (;;) {
            try { javascript("typeof window.pocketRequest==='function'"); break; }
            catch (AssertionError notReady) {
                if (SystemClock.elapsedRealtime() >= deadline) throw notReady;
                SystemClock.sleep(150);
            }
        }
        pause();
        javascript("document.querySelector('#open-chats').click();true");
        pause();
        javascript("document.querySelector('[data-action=settings]').click();true");
        pause();
        for (String page : List.of("Voice & wake word", "Quick commands")) {
            javascript("Array.from(document.querySelectorAll('.settings-row-label')).find(n=>n.textContent==='"
                + page + "').closest('button').click();true");
            pause();
        }
    }

    private void assertIntent(int index, String action, String scheme, String number, String body) {
        assertEquals(index + 1, attempts.size());
        Intent sent = attempts.get(index);
        assertEquals(action, sent.getAction());
        assertEquals(scheme, sent.getData().getScheme());
        assertEquals(number, sent.getData().getSchemeSpecificPart());
        assertEquals(body, sent.getStringExtra("sms_body"));
        assertEquals(test.getContext().getPackageName(), sent.getComponent().getPackageName());
        assertEquals(Sink.class.getName(), sent.getComponent().getClassName());
    }

    private void fixtureWake() throws Exception {
        // Real model and PCM fixture, not a physical microphone or a speech-recognition claim.
        byte[] tail = null;
        try (JarvisDetector detector = new JarvisDetector(context);
             DataInputStream pcm = new DataInputStream(test.getContext().getAssets().open("hey_jarvis.pcm"))) {
            JarvisTrigger trigger = new JarvisTrigger(detector, null);
            short[] frame = new short[1280];
            for (int i = 0; i < 16; i++) assertNull(trigger.accept(frame, .75f));
            while (pcm.available() >= 2560 && tail == null) {
                for (int i = 0; i < frame.length; i++) frame[i] = Short.reverseBytes(pcm.readShort());
                tail = trigger.accept(frame, .75f);
            }
        }
        assertNotNull(tail);
        assertEquals(25600, tail.length);
    }

    private void localMicTests() throws Exception {
        // Exercise the production AudioRecord wait path, with an emulator mic and no speech service.
        CountDownLatch recording = new CountDownLatch(1);
        QuickSpeech real = new QuickSpeech(context, status -> recording.countDown(), ignored -> fail("Recorder failed"));
        AtomicReference<Thread> recorder = new AtomicReference<>();
        test.runOnMainSync(() -> recorder.set(real.waitForWake(() -> fail("Unexpected wake"))));
        assertTrue("Local mic did not start", recording.await(10, TimeUnit.SECONDS));
        assertFalse(WakeWordService.isListening());
        test.runOnMainSync(real::close);
        recorder.get().join(5000);
        assertFalse("Wake worker did not stop", recorder.get().isAlive());
        test.waitForIdleSync(); // The terminated worker has now posted its main-thread lease release.
        assertEquals(30_000, QuickSpeech.WAKE_WINDOW_MS);
        QuickSpeech expired = new QuickSpeech(context, ignored -> fail("Expired mic opened"), ignored -> {});
        assertFalse(expired.detect(SystemClock.elapsedRealtime()));

        // Force close() to run after the worker queues release but before the main looper can run it.
        test.runOnMainSync(() -> {
            QuickSpeech queued = new QuickSpeech(context, ignored -> {}, ignored -> fail("Stale result")) {
                @Override boolean detect(long deadline) { return false; }
            };
            Thread worker = queued.waitForWake(() -> fail("Stale ready"));
            try { worker.join(1000); } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            assertFalse(worker.isAlive());
            queued.close();
        });
        test.waitForIdleSync();
        // A leaked extra lease will prevent the original wake mic restarting after close, checked below.
    }

    private void rejectAutomation() throws Exception {
        AccessibilityProxyBackend screenTools = new AccessibilityProxyBackend(context, 0);
        try { screenTools.observe(false, 512, 50); fail("Read private window"); }
        catch (ControlException denied) { assertEquals(ControlException.Code.ACTION_REJECTED, denied.code); }
        try {
            screenTools.execute(new ControlBackend.Action(ControlBackend.Kind.TAP, "fixture", 100, 100,
                null, null, 100, null, false, null, null, null));
            fail("Tapped private window");
        } catch (ControlException denied) { assertEquals(ControlException.Code.ACTION_REJECTED, denied.code); }
        try { new AccessibilityProxyBackend(context, 7).observe(false, 512, 50); fail("Read other display"); }
        catch (ControlException denied) { assertEquals(ControlException.Code.ACTION_REJECTED, denied.code); }
        for (String action : List.of("exec", "poll", "image", "capture", "context")) {
            try {
                NativeTools.shell(Json.obj("action", action), request -> { throw new AssertionError("Called shell"); });
                fail("Allowed private shell action: " + action);
            } catch (ControlException denied) { assertEquals(ControlException.Code.ACTION_REJECTED, denied.code); }
        }
        for (JSONObject invalid : List.of(Json.obj("action", "stop"), Json.obj("action", "stop", "session_id", "bad"))) {
            try {
                NativeTools.shell(invalid, request -> { throw new AssertionError("Attempted malformed stop"); });
                fail("Accepted missing or invalid session_id");
            } catch (ControlException denied) { assertEquals(ControlException.Code.INVALID_ARGUMENT, denied.code); }
        }
        String jobId = java.util.UUID.randomUUID().toString();
        JSONObject receipt = NativeTools.shell(Json.obj("action", "stop", "session_id", jobId, "offset", 0),
            request -> {
                assertEquals(2, request.length());
                assertEquals("stop_only", request.getString("action"));
                assertEquals(jobId, request.getString("session_id"));
                return Json.obj("stop_requested", true, "output", "must not return", "path", "must not return");
            });
        assertTrue(receipt.getBoolean("stop_requested"));
        assertFalse(receipt.has("output") || receipt.has("path"));
    }

    private boolean failureRecorded(String id) {
        try (StateStore store = new StateStore(context)) {
            org.json.JSONArray events = store.recentEvents();
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.optJSONObject(i);
                if (id.equals(event.optString("id")) && "voice_delivery_error".equals(event.optString("type"))) {
                    assertEquals("Speech request expired before playback", event.optString("error"));
                    assertFalse(event.has("message"));
                    return true;
                }
            }
            return false;
        }
    }

    private void heard(String... alternatives) {
        Bundle finals = new Bundle();
        finals.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, new ArrayList<>(List.of(alternatives)));
        test.runOnMainSync(() -> fixture.onResults(finals));
    }

    @Test public void isolatedSettingsToReviewAndInterceptedAndroidIntents() throws Exception {
        assertEquals("dev.pocket.agent.uipreview", context.getPackageName());
        assertTrue(CredentialStore.isEmulator());
        assertEquals("Only on a fresh disposable emulator", "fresh", InstrumentationRegistry.getArguments().getString("sandbox"));
        assertTrue(new QuickBook(context).read().people().isEmpty());
        dev.pocket.android.QuickWindowFixture.verify();
        long queued = PrivateWindow.check();
        try (PrivateWindow.Lease operation = PrivateWindow.begin(queued)) {
            assertFalse("Overlapped a bridge operation", PrivateWindow.tryEnter());
        }
        assertTrue(PrivateWindow.tryEnter());
        PrivateWindow.leave();
        try (PrivateWindow.Lease obsolete = PrivateWindow.begin(queued)) { fail("Ran stale queued IPC"); }
        catch (ControlException denied) { assertEquals(ControlException.Code.STALE_OBSERVATION, denied.code); }
        // App-owned, empty display. Check both a headless launch and both halves of a reparent.
        android.view.Display phone = rule.getActivity().getDisplay();
        assertTrue(QuickCommandsActivity.onPhone(phone, null));
        assertFalse(QuickCommandsActivity.onPhone(null, null));
        VirtualDisplay empty = context.getSystemService(DisplayManager.class).createVirtualDisplay(
            "QuickDisplayFixture", 480, 800, 240, null, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
        assertNotNull(empty);
        try {
            android.view.Display other = empty.getDisplay();
            assertNotNull(other);
            assertFalse(QuickCommandsActivity.onPhone(other, null));
            assertFalse(QuickCommandsActivity.onPhone(phone, other));
            assertFalse(QuickCommandsActivity.onPhone(other, phone));
        } finally { empty.release(); }
        for (String permission : List.of(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE,
                Manifest.permission.SEND_SMS)) assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(permission));
        context.getSharedPreferences("wakeword", 0).edit().putBoolean("enabled", true).apply();
        context.startForegroundService(new Intent(context, WakeWordService.class));
        try {
            until(WakeWordService::isListening, "Original wake mic did not start");
            Intent queuedWake = SubscriptionVoiceSettings.wakeIntent(context)
                .putExtra(WakeWordService.EXTRA_WAKE_PREROLL, new byte[25600]);
            Intent queuedSubscription = SubscriptionVoiceSettings.conversationIntent(context);
            Intent queuedAnnouncement = VoiceAnnouncement.intent(context, VoiceAnnouncement.fromEvent(new JSONObject()
                .put("id", java.util.UUID.randomUUID().toString()).put("message", "Fixture").put("listenAfter", true)));
            Intent subscriptionAnnouncement = new Intent(queuedAnnouncement)
                .setClass(context, SubscriptionVoiceService.class).setAction(SubscriptionVoiceService.ACTION_ANNOUNCE)
                .putExtra("id", java.util.UUID.randomUUID().toString());
            assertTrue(WakeWordService.acceptsRemote(context, queuedWake));
            long beforePrivate = PrivateWindow.check();
            PrivateWindow.observed(beforePrivate, "fixture");
            Instrumentation.ActivityMonitor opened = test.addMonitor(QuickCommandsActivity.class.getName(), null, false);
            settings();
            screen = (QuickCommandsActivity) test.waitForMonitorWithTimeout(opened, 10000);
            assertNotNull(screen);
            until(screen::hasWindowFocus, "Quick commands did not gain focus");
            test.addMonitor(block);
            assertFalse(WakeWordService.isListening());
            rejectAutomation();
            assertFalse(WakeWordService.acceptsRemote(context, SubscriptionVoiceSettings.wakeIntent(context)));
            // Each service's later announcement is an ordered delivery barrier for its earlier start.
            for (Intent request : List.of(queuedWake, queuedSubscription, queuedAnnouncement, subscriptionAnnouncement)) {
                assertFalse(WakeWordService.acceptsRemote(context, request));
                assertEquals(request.getComponent(), context.startService(request));
            }
            for (Intent request : List.of(queuedAnnouncement, subscriptionAnnouncement)) {
                until(() -> failureRecorded(request.getStringExtra("id")), "Missing announcement rejection");
            }
            until(() -> {
                AtomicReference<Boolean> stopped = new AtomicReference<>();
                test.runOnMainSync(() -> stopped.set(!VoiceListeningService.isRunning() && !SubscriptionVoiceService.isRunning()));
                return stopped.get();
            }, "Remote service was not rejected");
            assertFalse(AgentService.isRunning());
            assertNull(QuickBook.canonical("2025550142", ""));
            assertNull(QuickBook.canonical("2025550142", "ZZ"));
            assertEquals("+12025550142", QuickBook.canonical("202-555-0142", "US"));
            assertEquals("+12025550142", QuickBook.canonical("+1 (202) 555-0142", ""));
            assertEquals("+12025550142", QuickBook.pickedNumber("202-555-0142", "+12025550142"));
            assertEquals("2025550142", QuickBook.pickedNumber("202-555-0142", null));
            assertEquals("2025550142", QuickBook.pickedNumber("202-555-0142", "+12025550143"));
            assertNull(QuickBook.pickedNumber("+12025550142", "+12025550143"));
            assertNull(QuickBook.pickedNumber("202-555-0142", "not a number"));
            test.runOnMainSync(() -> {
                assertTrue(screen.hasWindowFocus());
                assertTrue((screen.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
                // Synthetic demo only. The shipping window remains secure.
                screen.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
                screen.handoff = new QuickHandoff() {
                    @Override String defaultPackage(Context c, QuickCommand.Action action) {
                        return test.getContext().getPackageName();
                    }
                };
                screen.speechFactory = (c, status, callback) -> fixture = new QuickSpeech(c, status, callback) {
                    @Override boolean detect(long deadline) throws Exception {
                        fixtureWake();
                        return true;
                    }
                    @Override void start(String language) { status.accept("Test fixture · speech alternatives"); }
                };
            });

            pause();
            tap("Add recipient");
            type("Name", "Rudrakumar");
            type("mobile", "+12025550142");
            type("work", "+12025550143");
            pause();
            tap("Save recipient");
            awaitButton("Prepare");
            pause();
            type(COMMAND, "Call Rudra");
            pause();
            tap("Prepare");
            see("Did you mean Rudrakumar?");
            pause();
            tap("Rudrakumar\nmobile · ending 42  /  work · ending 43");
            pause();
            tap("work · ending 43");
            see("Review call");
            pause();
            tap("Remember “rudra” for Rudrakumar");
            awaitButton("Open dialer");
            pause();
            assertTrue(attempts.isEmpty());
            test.runOnMainSync(() -> {
                Button old = view(Button.class, "Open dialer");
                old.performClick();
                old.performClick();
            });
            assertIntent(0, Intent.ACTION_DIAL, "tel", "+12025550143", null);

            tap("Wait for Hey Jarvis");
            awaitButton("Speak command");
            pause();
            tap("Speak command");
            pause();
            test.runOnMainSync(() -> fixture.onReadyForSpeech(new Bundle()));
            see("Ready. Speak now.");
            test.runOnMainSync(() -> {
                fixture.onBeginningOfSpeech();
                fixture.onPartialResults(new Bundle());
                fixture.onReadyForSpeech(new Bundle());
            });
            see("Listening on this phone…");
            see("Local speech");
            heard("Message Rudra on mobile saying Call Mira when you arrive.");
            see("Call Mira when you arrive.");
            see("Review text");
            pause();
            tap("Edit message");
            type("Message", "Call Mira when you arrive. Thanks!");
            pause();
            tap("Review draft");
            pause();
            tap("Open draft");
            assertIntent(1, Intent.ACTION_SENDTO, "smsto", "+12025550142", "Call Mira when you arrive. Thanks!");
            pause();

            tap("Listen now");
            heard("Call Rudra", "Text Rudra");
            see("Try one clear call or text command.");
            tap("Listen now");
            QuickSpeech obsolete = fixture;
            tap("Cancel");
            heard("Call Rudra on mobile");
            see("Quick commands");
            tap("Listen now");
            test.runOnMainSync(() -> {
                obsolete.onReadyForSpeech(new Bundle());
                obsolete.onBeginningOfSpeech();
                obsolete.onError(1);
            });
            see("Test fixture · speech alternatives");
            tap("Cancel");
            // A spoken reply may resolve one visible choice or dictate a body, never open an app.
            type(COMMAND, "Text Rudra");
            tap("Prepare");
            tap("Speak a reply");
            heard("Work");
            see("What should it say?");
            tap("Speak a reply");
            heard("yes");
            see("Review text");
            see("yes");
            test.runOnMainSync(() -> view(TextView.class, "yes").setText("changed"));
            tap("Open draft");
            see("Review changed or expired. Start again.");
            assertEquals(2, attempts.size());

            type(COMMAND, "Call Rudra on mobile");
            tap("Prepare");
            see("Open dialer");
            QuickBook book = new QuickBook(context);
            QuickCommand.Book before = book.read();
            QuickCommand.Person old = before.people().get(0);
            assertNotNull(book.replace(before, old, new QuickCommand.Person(old.id(), old.display(), "Rudy",
                List.of(new QuickCommand.Phone("mobile", "+12025550144")))));
            tap("Open dialer");
            see("Review changed or expired. Start again.");
            assertEquals(2, attempts.size());
            // A missing default is not permission to launch an unbound chooser.
            QuickHandoff normal = screen.handoff;
            test.runOnMainSync(() -> screen.handoff = new QuickHandoff() {
                @Override String defaultPackage(Context c, QuickCommand.Action a) { return null; }
            });
            type(COMMAND, "Call Rudy");
            tap("Prepare");
            see("No supported default app. Check Android settings.");
            test.runOnMainSync(() -> screen.handoff = normal);

            localMicTests();
            // Cover and reopen the real activity. A review cannot survive losing the foreground.
            type(COMMAND, "Call Rudy");
            tap("Prepare");
            see("Open dialer");
            test.removeMonitor(block);
            Instrumentation.ActivityMonitor openedCover = test.addMonitor(MainActivity.class.getName(), null, false);
            test.runOnMainSync(() -> screen.startActivity(new Intent(screen, MainActivity.class)));
            Activity cover = test.waitForMonitorWithTimeout(openedCover, 10000);
            assertNotNull(cover);
            until(WakeWordService::isListening, "Original wake did not resume in background");
            test.runOnMainSync(cover::finish);
            until(() -> screen.hasWindowFocus() && !WakeWordService.isListening(), "Did not return to local mode");
            test.addMonitor(block);
            see("Quick commands");
            test.runOnMainSync(() -> assertNull(find(screen.getWindow().getDecorView(), Button.class, "Open dialer")));
            assertEquals(2, attempts.size());
            assertFalse(SubscriptionVoiceService.isActive());
            assertFalse(VoiceListeningService.isActive());
            assertFalse(AgentService.isRunning());
            tap("Close");
            until(WakeWordService::isListening, "Original wake mic did not resume");
            until(() -> {
                try { PrivateWindow.check(); return true; } catch (ControlException busy) { return false; }
            }, "Private window did not release");
            try { PrivateWindow.verify("fixture"); fail("Reused stale snapshot"); }
            catch (ControlException stale) { assertEquals(ControlException.Code.STALE_OBSERVATION, stale.code); }
            assertFalse(WakeWordService.acceptsRemote(context, queuedWake));
            assertFalse(WakeWordService.acceptsRemote(context, queuedAnnouncement));
            assertTrue(WakeWordService.acceptsRemote(context, SubscriptionVoiceSettings.wakeIntent(context)));
        } finally {
            test.removeMonitor(block);
            WakeWordService.disableImmediately(context);
            context.stopService(new Intent(context, WakeWordService.class));
            if (screen != null) test.runOnMainSync(screen::finish);
            context.getSharedPreferences("quick-recipients", 0).edit().clear().apply();
        }
    }
}
