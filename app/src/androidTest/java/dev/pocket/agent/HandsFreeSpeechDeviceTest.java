package dev.pocket.agent;

import android.app.Instrumentation;
import android.content.Context;
import android.media.AudioAttributes;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class HandsFreeSpeechDeviceTest {
    private final Instrumentation device = InstrumentationRegistry.getInstrumentation();
    private final Context context = device.getTargetContext();

    @Test public void releaseCaptureBeforeSendAndSpeakOnlyTheScopedLiveResponse() {
        Harness h = new Harness("system");
        try {
            device.runOnMainSync(() -> {
                h.speech.start();
                h.input.ready();
                h.input.ready();
                h.input.status("Finishing");
                assertEquals(List.of("startMic", "cue"), h.order);
                h.input.result("  Ask the main agent  ");
                h.input.result("Duplicate final result");
                assertEquals(List.of("startMic", "cue", "releaseMic", "submit"), h.order);
                assertEquals("Ask the main agent", h.transcript);
                assertEquals(h.session, UUID.fromString(h.session).toString());
                h.speech.onAgentEvent(event("voice_delta", "other-turn", "Wrong chat. "));
                assertNull(h.engine);
                h.speech.onAgentEvent(event("voice_delta", h.session, "Here's the "));
                h.speech.onAgentEvent(event("voice_delta", h.session, "answer. It "));
                h.engine.init.onInit(TextToSpeech.SUCCESS);
            });
            device.waitForIdleSync();
            assertEquals(List.of("Here's the answer."), h.engine.spoken);
            assertFalse(h.completed); // The first sentence is audible before voice_end.
            device.runOnMainSync(() -> {
                h.speech.onAgentEvent(event("voice_delta", h.session, "continues"));
                h.speech.onAgentEvent(event("voice_end", h.session, ""));
                h.speech.onAgentEvent(event("voice_delta", h.session, "Do not read the worker's report."));
                assertFalse(h.completed);
                h.engine.progress.onDone(h.engine.utterance);
            });
            device.waitForIdleSync();
            assertEquals(List.of("Here's the answer.", "It continues"), h.engine.spoken);
            assertFalse(h.completed);
            device.runOnMainSync(() -> h.engine.progress.onDone(h.engine.utterance));
            device.waitForIdleSync();
            assertTrue(h.completed);
            assertNull(h.completionStatus);
            assertTrue(h.engine.closed);
        } finally {
            device.runOnMainSync(h.speech::close);
        }
    }

    @Test public void stopRejectsLateRecognitionAndCancelsDelayedGroqAcquisition() {
        Harness android = new Harness("codex");
        try {
            device.runOnMainSync(() -> {
                android.speech.start();
                android.speech.close();
                android.input.ready();
                android.input.result("Late result");
                assertNull(android.session);
                assertEquals(List.of("startMic", "releaseMic"), android.order);
                assertNull(android.engine);
            });
        } finally {
            device.runOnMainSync(android.speech::close);
        }

        Harness groq = new Harness("groq");
        try {
            device.runOnMainSync(() -> {
                groq.speech.start();
                assertEquals(List.of("cue"), groq.order);
                groq.speech.close();
            });
            SystemClock.sleep(350);
            device.waitForIdleSync();
            assertEquals(List.of("cue"), groq.order);
            assertNull(groq.input);
        } finally {
            device.runOnMainSync(groq.speech::close);
        }
    }

    @Test public void renderLongResponsesInBoundedUnicodeSafeChunksAndStopOnFailure() {
        Harness h = new Harness("system");
        String longReply = "a".repeat(319) + "🐢" + "b".repeat(500);
        try {
            device.runOnMainSync(() -> {
                h.speech.start();
                h.input.result("Test long reply");
                h.speech.onAgentEvent(event("voice_delta", h.session, longReply.substring(0, 320)));
                h.engine.init.onInit(TextToSpeech.SUCCESS);
            });
            device.waitForIdleSync();
            assertEquals("a".repeat(319), h.engine.spoken.get(0));
            device.runOnMainSync(() -> {
                h.speech.onAgentEvent(event("voice_delta", h.session, longReply.substring(320)));
                h.engine.progress.onDone(h.engine.utterance);
            });
            device.waitForIdleSync();
            assertTrue(h.engine.spoken.get(1).startsWith("🐢"));
            assertTrue(h.engine.spoken.get(1).length() <= 320);
            device.runOnMainSync(() -> h.speech.onAgentEvent(event("voice_error", h.session, "")));
            assertTrue(h.completed);
            assertTrue(h.engine.closed);
            assertTrue(h.completionStatus.contains("failed"));
        } finally {
            device.runOnMainSync(h.speech::close);
        }
    }

    @Test public void startsSpeakingAtCjkSentenceBoundaryWithoutASpace() {
        Harness h = new Harness("system");
        try {
            device.runOnMainSync(() -> {
                h.speech.start();
                h.input.result("Test sentence boundaries");
                h.speech.onAgentEvent(event("voice_delta", h.session, "第一句。第二句"));
                assertNotNull(h.engine);
                h.engine.init.onInit(TextToSpeech.SUCCESS);
            });
            device.waitForIdleSync();
            assertEquals(List.of("第一句。"), h.engine.spoken);
            assertFalse(h.completed);
            device.runOnMainSync(() -> {
                h.speech.onAgentEvent(event("voice_delta", h.session, "结束了！"));
                h.speech.onAgentEvent(event("voice_end", h.session, ""));
                h.engine.progress.onDone(h.engine.utterance);
            });
            device.waitForIdleSync();
            assertEquals(List.of("第一句。", "第二句结束了！"), h.engine.spoken);
        } finally {
            device.runOnMainSync(h.speech::close);
        }
    }

    private static JSONObject event(String type, String id, String text) {
        return Json.obj("type", type, "sessionId", id, "text", text);
    }

    private final class Harness implements HandsFreeSpeech.Turn {
        final String source;
        final List<String> order = new ArrayList<>();
        final HandsFreeSpeech speech;
        HandsFreeSpeech.Input input;
        FakeSpeech engine;
        String session, transcript, completionStatus;
        boolean completed;

        Harness(String source) {
            this.source = source;
            speech = new HandsFreeSpeech(context, this, () -> order.add("cue"),
                (ctx, voice, input) -> {
                    this.input = input;
                    return new HandsFreeSpeech.Capture() {
                        @Override public boolean start() { order.add("startMic"); return true; }
                        @Override public void close() { order.add("releaseMic"); }
                    };
                }, (ctx, init) -> engine = new FakeSpeech(init));
        }

        @Override public boolean active() { return !completed; }
        @Override public void status(String status) { }
        @Override public void complete(String status) { completed = true; completionStatus = status; }
        @Override public void submit(String session, String text) {
            this.session = session;
            transcript = text;
            order.add("submit");
        }
        @Override public String engine() { return source; }
    }

    private static final class FakeSpeech implements SubscriptionVoiceOutputSpeech.Engine {
        final TextToSpeech.OnInitListener init;
        final List<String> spoken = new ArrayList<>();
        String utterance;
        UtteranceProgressListener progress;
        boolean closed;

        FakeSpeech(TextToSpeech.OnInitListener init) { this.init = init; }
        @Override public int setLanguage(Locale locale) { return TextToSpeech.LANG_AVAILABLE; }
        @Override public int setAudioAttributes(AudioAttributes attributes) { return TextToSpeech.SUCCESS; }
        @Override public int setOnUtteranceProgressListener(UtteranceProgressListener progress) {
            this.progress = progress;
            return TextToSpeech.SUCCESS;
        }
        @Override public int speak(String text, String utterance) {
            spoken.add(text);
            this.utterance = utterance;
            return TextToSpeech.SUCCESS;
        }
        @Override public void stop() { }
        @Override public void shutdown() { closed = true; }
    }
}
