package dev.pocket.agent;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Real offline Pi + output lifecycle, synthetic recognizer and speech engine. No provider keys. */
@RunWith(AndroidJUnit4.class)
public final class WakeHandoffDeviceTest {
    private final Instrumentation inst = InstrumentationRegistry.getInstrumentation();
    private final Context app = inst.getTargetContext();

    static void waitUntil(BooleanSupplier condition) {
        long deadline = SystemClock.elapsedRealtime() + 35_000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(40);
        assertTrue("Handoff did not settle: " + WakeWordService.state(), condition.getAsBoolean());
    }

    static final class Offline implements WakeTurn.Host, SubscriptionVoiceOutputSpeech.Engine {
        final AtomicInteger captures = new AtomicInteger(), submissions = new AtomicInteger(), replies = new AtomicInteger();
        volatile WakeDictation recognition;
        volatile WakeTurn current;
        volatile String spoken, utterance;
        volatile UtteranceProgressListener callback;
        volatile boolean closed;
        volatile String failure;
        private String liveTicket;
        private final Context context;
        Offline(Context context) { this.context = context; }

        void matched(WakeRoute route) { current = new WakeTurn(this, route); }
        @Override public boolean permits(WakeTurn candidate) { return current == candidate; }
        @Override public WakeDictation newDictation(WakeTurn candidate) { return create(context, candidate); }
        WakeDictation create(Context ctx, WakeTurn candidate) {
            return new WakeDictation(ctx, candidate) {
                @Override void recognize() {
                    assertFalse("Detector still owns mic", WakeWordService.isListening());
                    captures.incrementAndGet();
                    recognition = this;
                }
                @Override void submit(JSONObject command) {
                    assertEquals("voice", command.optString("inputSource"));
                    assertEquals("Hello Pocket", command.optString("text"));
                    assertEquals(4, command.length()); // action + source + id + transcript, never PCM
                    submissions.incrementAndGet();
                    super.submit(command);
                }
                @Override SubscriptionVoiceOutputSpeech output(SubscriptionVoiceOutputSpeech.Listener callbacks) {
                    return new SubscriptionVoiceOutputSpeech(ctx, callbacks, (c, init) -> {
                        init.onInit(TextToSpeech.SUCCESS);
                        return Offline.this;
                    });
                }
            };
        }
        @Override public boolean startLive(WakeRoute route, String nonce) {
            assertFalse(route.dictation());
            assertSame(current.route, route);
            assertNull("Duplicate live start", liveTicket);
            liveTicket = nonce;
            return true;
        }
        @Override public void turnStatus(WakeTurn candidate, String message) { }
        @Override public void systemReady(WakeTurn candidate) { assertSame(current, candidate); }
        @Override public void settled(WakeTurn candidate, String reason) {
            assertSame(current, candidate);
            failure = reason;
            current = null;
        }
        @Override public int setLanguage(Locale locale) { return TextToSpeech.LANG_AVAILABLE; }
        @Override public int setAudioAttributes(AudioAttributes attributes) { return TextToSpeech.SUCCESS; }
        @Override public int setOnUtteranceProgressListener(UtteranceProgressListener listener) {
            callback = listener; return TextToSpeech.SUCCESS;
        }
        @Override public int speak(String value, String id) {
            replies.incrementAndGet();
            utterance = id; spoken = value; return TextToSpeech.SUCCESS;
        }
        @Override public void stop() { }
        @Override public void shutdown() { closed = true; }

        void assertLiveOwnership() {
            AtomicInteger stops = new AtomicInteger();
            // Bare in-process objects: no service lifecycle, network or device microphone.
            VoiceListeningService assistant = new VoiceListeningService();
            SubscriptionVoiceService codex = new SubscriptionVoiceService();
            for (WakeRoute route : new WakeRoute[]{WakeRoute.DEEPGRAM, WakeRoute.HYBRID,
                    WakeRoute.ANDROID_DEEPGRAM, WakeRoute.CODEX}) {
                liveTicket = null;
                matched(route);
                WakeTurn turn = current;
                android.app.Service owner = route == WakeRoute.CODEX ? codex : assistant;
                android.app.Service other = route == WakeRoute.CODEX ? assistant : codex;
                Intent token = new Intent().putExtra(WakeTurn.EXTRA, turn.identifier());
                assertFalse(turn.claim(owner, token, stops::incrementAndGet));
                turn.released();
                turn.released();
                assertEquals(turn.identifier(), liveTicket);
                assertFalse(turn.claim(owner, new Intent().putExtra(WakeTurn.EXTRA, "old"), stops::incrementAndGet));
                assertFalse(turn.claim(other, token, stops::incrementAndGet));
                assertTrue(turn.claim(owner, token, stops::incrementAndGet));
                assertFalse(turn.claim(owner, token, stops::incrementAndGet));
                turn.destroyed(other);
                assertTrue(turn.active());
                if (route == WakeRoute.CODEX) turn.destroyed(owner);
                else turn.end(null);
                assertNull(current);
                turn.end(null);
                assertFalse(turn.claim(owner, token, stops::incrementAndGet));
            }
            assertEquals(3, stops.get());
        }

        void assertReply(Instrumentation inst) {
            waitUntil(() -> recognition != null);
            assertEquals(1, captures.get());
            assertEquals(0, submissions.get());
            inst.runOnMainSync(() -> {
                recognition.transcript("Hello Pocket");
                recognition.transcript("duplicate final must not be sent");
                recognition.onAgentEvent(Json.obj("type", "voice_delta", "sessionId", "unrelated", "text", "ignored"));
            });
            waitUntil(() -> spoken != null || failure != null);
            assertNull(failure);
            assertEquals("Main is responsive: Hello Pocket", spoken);
            assertEquals(1, submissions.get());
            callback.onDone("unrelated");
            inst.waitForIdleSync();
            assertFalse(closed);
            assertFalse(WakeWordService.isListening());
            SystemClock.sleep(600);
            callback.onDone(utterance);
            waitUntil(() -> closed);
            inst.runOnMainSync(() -> recognition.transcript("late final must not be sent"));
            assertEquals(1, submissions.get());
            assertEquals(1, replies.get());
        }
    }

    @Test public void twoVotesThenFreshCommandPiAndPhonePlayback() throws Exception {
        assumeTrue(CredentialStore.isEmulator() && app.getPackageName().endsWith(".uipreview"));
        assumeTrue("scripted".equals(new CredentialStore(app).get().optString("authMode")));
        assumeTrue(!AgentService.isRunning());
        Activity activity = inst.startActivitySync(new Intent(app, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Offline test = new Offline(app);
        try {
            activity.startForegroundService(new Intent(activity, AgentService.class).setAction(AgentService.ACTION_START));
            waitUntil(AgentService::isRunning);
            Rs1Gate policy = new Rs1Gate();
            assertFalse(policy.accept(640, 1f));
            assertEquals(0, test.captures.get());
            assertTrue(policy.accept(1280, 1f));
            inst.runOnMainSync(() -> {
                test.matched(WakeRoute.SYSTEM);
                assertEquals(0, test.captures.get()); // still waiting for detector release
                test.current.released();
                test.current.released();
            });
            test.assertReply(inst);
            waitUntil(() -> test.current == null);
            // Recreate an idle service, not the explicit Stop all action. The new
            // runtime waits for the old owner's durable shutdown checkpoint.
            assertTrue(app.stopService(new Intent(app, AgentService.class)));
            waitUntil(() -> !AgentService.isRunning() && RuntimeOwner.peekHost() == null);
            activity.startForegroundService(new Intent(activity, AgentService.class).setAction(AgentService.ACTION_START));
            waitUntil(AgentService::isRunning);
            // Also exercise foreground-runtime delivery with the Activity in the
            // background on clean CI. The actual listener requires a private pack.
            inst.runOnMainSync(() -> assertTrue(activity.moveTaskToBack(true)));
            waitUntil(() -> !activity.hasWindowFocus() && AgentService.isRunning());
            Offline second = new Offline(app);
            Rs1Gate rearmed = new Rs1Gate();
            assertFalse(rearmed.accept(640, 1f));
            assertTrue(rearmed.accept(1280, 1f));
            inst.runOnMainSync(() -> {
                second.matched(WakeRoute.GROQ);
                second.current.released();
            });
            second.assertReply(inst);
            waitUntil(() -> second.current == null);
            assertFalse(activity.hasWindowFocus());
            // Ending a turn during capture fences a late result; silence cannot submit either.
            inst.runOnMainSync(() -> {
                test.matched(WakeRoute.GROQ);
                test.current.released();
                test.current.end(null);
                test.recognition.transcript("stale");
                test.matched(WakeRoute.SYSTEM);
                test.current.released();
                test.recognition.transcript("  ");
                assertNull(test.current);
                assertNotNull(test.failure);
                test.matched(WakeRoute.SYSTEM);
                test.current.released();
                test.current.timeout(1);
            });
            waitUntil(() -> test.current == null);
            inst.runOnMainSync(() -> {
                assertEquals("Voice timed out", test.failure);
                test.recognition.transcript("late after timeout");
                assertEquals(1, test.submissions.get());
                test.assertLiveOwnership();
            });
        } finally {
            inst.runOnMainSync(() -> { if (test.current != null) test.current.end(null); });
            app.stopService(new Intent(app, AgentService.class));
            waitUntil(() -> !AgentService.isRunning());
            activity.finish();
        }
    }
}
