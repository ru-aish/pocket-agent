package dev.pocket.agent;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Test a fresh final transcript and simulated speaker against the actual native service and Pi runtime. */
@RunWith(AndroidJUnit4.class)
public final class HandsFreeMainDeviceTest {
    private final Instrumentation test = InstrumentationRegistry.getInstrumentation();
    private final Context context = test.getTargetContext();

    private void waitFor(BooleanSupplier ok, String description) {
        long expiry = SystemClock.elapsedRealtime() + 25_000;
        while (!ok.getAsBoolean() && SystemClock.elapsedRealtime() < expiry) SystemClock.sleep(35);
        assertTrue(description, ok.getAsBoolean());
    }

    private static final class Speaker implements SubscriptionVoiceOutputSpeech.Engine {
        final AtomicInteger count = new AtomicInteger();
        volatile UtteranceProgressListener progress;
        volatile String text = "", utterance;
        @Override public int setLanguage(Locale locale) { return TextToSpeech.LANG_AVAILABLE; }
        @Override public int setAudioAttributes(AudioAttributes value) { return TextToSpeech.SUCCESS; }
        @Override public int setOnUtteranceProgressListener(UtteranceProgressListener value) { progress = value; return TextToSpeech.SUCCESS; }
        @Override public int speak(String text, String utterance) {
            this.text += " " + text; this.utterance = utterance; count.incrementAndGet(); return TextToSpeech.SUCCESS;
        }
        @Override public void stop() { }
        @Override public void shutdown() { }
    }

    @Test public void handsFreeWakeSpeaksAndReturnsToListeningWhileWorkerFinishesInChat() throws Exception {
        assertTrue(context.getPackageName().endsWith(".uipreview"));
        assertTrue(CredentialStore.isEmulator());
        assertEquals("scripted", new CredentialStore(context).get().optString("authMode"));
        MainActivity activity = (MainActivity)test.startActivitySync(new Intent(context, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        AtomicReference<JSONObject> current = new AtomicReference<>(new JSONObject());
        AtomicReference<HandsFreeSpeech> voice = new AtomicReference<>();
        AtomicInteger endings = new AtomicInteger();
        AtomicReference<String> voiceSession = new AtomicReference<>();
        AtomicReference<String> endedSession = new AtomicReference<>();
        AtomicReference<String> voiceDelta = new AtomicReference<>("");
        AgentService.Observer observer = event -> {
            switch (event.optString("type")) {
                case "state": current.set(event.optJSONObject("state")); break;
                case "voice_delta":
                    voiceSession.compareAndSet(null, event.optString("sessionId"));
                    if (event.optString("sessionId").equals(voiceSession.get()))
                        voiceDelta.getAndUpdate(text -> text + event.optString("text"));
                    break;
                case "voice_end":
                    endedSession.set(event.optString("sessionId"));
                    endings.incrementAndGet();
                    break;
            }
        };
        AgentService.observe(observer);
        String command = "Delegate delay=6000";
        Speaker speaker = new Speaker();
        try {
            test.runOnMainSync(() -> WakeWordService.arm(activity));
            waitFor(() -> current.get().optString("mainThreadId").length() == 36 && WakeWordService.isListening(),
                "Runtime and real emulator microphone should be available");
            String previousThread = current.get().optString("mainThreadId");
            test.runOnMainSync(() -> activity.startService(new Intent(activity, AgentService.class)
                .setAction(AgentService.ACTION_COMMAND).putExtra("command", Json.obj("action", "new_main").toString())));
            waitFor(() -> current.get().optString("mainThreadId").length() == 36
                && !previousThread.equals(current.get().optString("mainThreadId")), "Expected a fresh fixture chat");
            JSONObject initial = current.get();
            int before = initial.optJSONArray("tasks").length();
            // Explicitly replace only the detection + recognizer + speaker boundaries.
            // Reflection lives in the instrumentation APK; the app exposes no trigger override.
            Field running = WakeWordService.class.getDeclaredField("running");
            Field request = WakeWordService.class.getDeclaredField("request");
            Field cancel = WakeWordService.WakeRequest.class.getDeclaredField("cancel");
            Method retire = WakeWordService.class.getDeclaredMethod("retire");
            running.setAccessible(true); request.setAccessible(true); cancel.setAccessible(true); retire.setAccessible(true);
            test.runOnMainSync(() -> {
                try {
                    WakeWordService service = (WakeWordService)running.get(null);
                    assertNotNull(service);
                    retire.invoke(service);
                    WakeWordService.WakeRequest wake = service.new WakeRequest(initial.optString("mainThreadId"));
                    request.set(service, wake);
                    HandsFreeSpeech s = new HandsFreeSpeech(context, wake, () -> {},
                        (ctx, engine, input) -> new HandsFreeSpeech.Capture() {
                            @Override public boolean start() {
                                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                                    input.ready(); input.result(command); input.result("duplicate final must be ignored");
                                });
                                return true;
                            }
                            @Override public void close() { }
                        }, (ctx, init) -> {
                            init.onInit(TextToSpeech.SUCCESS); return speaker;
                        });
                    voice.set(s);
                    cancel.set(wake, (Runnable)s::close);
                    s.start();
                } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
            });
            // This is the runtime's voice_delta acknowledgment at dispatch, not
            // the scripted provider continuation (which remains in chat).
            String handoff = "I’ve handed this to a worker. I’ll post the result in chat.";
            waitFor(() -> speaker.count.get() == 1 && endings.get() == 1, "Expected spoken worker handoff");
            assertNotNull(voiceSession.get());
            assertFalse(voiceSession.get().isEmpty());
            assertEquals(voiceSession.get(), endedSession.get());
            assertEquals(handoff, voiceDelta.get());
            assertEquals("I’ve handed this to a worker.", speaker.text.trim());
            String firstUtterance = speaker.utterance;
            test.runOnMainSync(() -> speaker.progress.onDone(firstUtterance));
            waitFor(() -> speaker.count.get() == 2, "Expected the rest of the spoken handoff");
            assertEquals(handoff, speaker.text.trim());
            test.runOnMainSync(() -> speaker.progress.onDone(speaker.utterance));
            int spokenChunks = speaker.count.get();
            waitFor(() -> !WakeWordService.busy() && WakeWordService.isListening(),
                "Wake microphone should return after the spoken reply");
            JSONArray tasks = current.get().optJSONArray("tasks");
            assertEquals(before+1, tasks.length());
            assertEquals("running", tasks.optJSONObject(before).optString("status"));
            String workerId = tasks.optJSONObject(before).optString("conversationId");
            assertFalse(workerId.isEmpty());
            waitFor(() -> !current.get().optBoolean("busy")
                && "completed".equals(current.get().optJSONArray("tasks").optJSONObject(before).optString("status"))
                && current.get().optJSONArray("messages").toString().contains("Worker finished: " + workerId),
                "This worker's completion should appear in the fresh main chat");
            JSONArray messages = current.get().optJSONArray("messages");
            assertTrue(messages.toString().contains("I delegated the task."));
            int hits = 0;
            for (int i=0; i<messages.length(); i++) {
                JSONObject message = messages.optJSONObject(i);
                if (command.equals(message.optString("text"))) {
                    assertEquals("hands-free", message.optString("inputSource"));
                    hits++;
                }
            }
            assertEquals(1, hits);
            assertEquals(spokenChunks, speaker.count.get());
            assertEquals(1, endings.get());
            SystemClock.sleep(1200); // Let the evidence recording show the worker result.
        } finally {
            AgentService.unobserve(observer);
            test.runOnMainSync(() -> {
                if (voice.get() != null) voice.get().close();
                WakeWordService.disableImmediately(context);
                context.stopService(new Intent(context, AgentService.class));
                activity.finish();
            });
        }
    }
}
