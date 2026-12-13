package dev.pocket.agent;

import android.content.Context;
import java.util.UUID;
import org.json.JSONObject;

/**
 * System/Groq are normally composer-only. Only a freshly opted-in wake turn
 * converts a final transcript to a normal, scoped voice request and phone TTS.
 * Each instance owns its recognizer, observer and playback callbacks exactly once.
 */
class WakeDictation implements AgentService.Observer, AutoCloseable {
    private enum Phase { NEW, CAPTURE, WAITING, SPEAKING, CLOSED }
    private Phase phase = Phase.NEW;
    private final Context context;
    private final WakeTurn turn;
    private final String session = UUID.randomUUID().toString();
    private final StringBuilder text = new StringBuilder();
    private AndroidDefaultSpeechRecognizer system;
    private GroqSpeechInput groq;
    private SubscriptionVoiceOutputSpeech speech;

    WakeDictation(Context context, WakeTurn turn) {
        this.context = context;
        this.turn = turn;
    }

    final void start() {
        if (phase != Phase.NEW || !turn.active()) return;
        phase = Phase.CAPTURE;
        turn.status(turn.route == WakeRoute.SYSTEM ? "Preparing Android speech" : "Listening · " + turn.route.label);
        if (turn.active()) recognize();
    }

    void recognize() {
        if (turn.route == WakeRoute.GROQ) {
            groq = new GroqSpeechInput(context, new GroqSpeechInput.Listener() {
                @Override public void status(String message) {
                    if (phase == Phase.CAPTURE && message.startsWith("Transcribing"))
                        turn.status("Transcribing with Groq");
                }
                @Override public void result(String message) { transcript(message); }
                @Override public void failure(String reason) { failed(reason); }
            }, true);
            groq.start();
        } else {
            system = new AndroidDefaultSpeechRecognizer(context, new AndroidDefaultSpeechRecognizer.Callback() {
                private boolean ready;
                @Override public void onReady() {
                    if (phase != Phase.CAPTURE || ready) return;
                    ready = true;
                    turn.systemReady();
                }
                @Override public void onSpeechStarted() { }
                @Override public void onSpeechEnded() { }
                @Override public void onPartial(String partial) { /* Never submit speculative words. */ }
                @Override public void onResult(String message) { transcript(message); }
                @Override public void onError(int error) { failed("No speech match or Android speech unavailable"); }
            });
            if (!system.start()) failed("Android speech is unavailable");
        }
    }

    private void failed(String message) {
        if (phase == Phase.CAPTURE) turn.end(message);
    }

    private void releaseInput() {
        if (system != null) { system.close(); system = null; }
        if (groq != null) { groq.close(); groq = null; }
    }

    final void transcript(String message) {
        if (phase != Phase.CAPTURE || !turn.active()) return;
        if (message == null || message.trim().isEmpty() || message.length() > 50_000) {
            failed("No usable speech detected");
            return;
        }
        phase = Phase.WAITING;
        releaseInput();
        turn.timeout(120_000);
        turn.status("Waiting for Pocket");
        if (!turn.active()) return;
        AgentService.observe(this);
        submit(Json.obj("action", "send", "inputSource", "voice", "voiceSessionId", session,
            "text", message.trim()));
    }

    void submit(JSONObject command) { AgentService.submitWake(turn, command); }

    @Override public final void onAgentEvent(JSONObject event) {
        if (phase != Phase.WAITING || !turn.active()) return;
        String type = event.optString("type");
        if ("stopped".equals(type)) { turn.end("Pocket stopped"); return; }
        if (!session.equals(event.optString("sessionId"))) return;
        switch (type) {
            case "voice_delta":
                String delta = event.optString("text");
                if (text.length() < 8000) text.append(delta, 0, Math.min(delta.length(), 8000 - text.length()));
                break;
            case "voice_error":
                turn.end("Request failed. Check chat.");
                break;
            case "voice_end":
                AgentService.unobserve(this);
                if (text.toString().trim().isEmpty()) { turn.end("No spoken reply. Check chat."); return; }
                phase = Phase.SPEAKING;
                turn.status("Speaking · phone speech");
                if (turn.active()) speak();
                break;
        }
    }

    void speak() {
        speech = output(new SubscriptionVoiceOutputSpeech.Listener() {
            @Override public void ready(long epoch) { nextChunk(); }
            @Override public void finished(long epoch) { nextChunk(); }
            @Override public void failed(long epoch) { playbackDone("Phone speech unavailable. See chat."); }
        });
        speech.connect(1);
    }

    SubscriptionVoiceOutputSpeech output(SubscriptionVoiceOutputSpeech.Listener callbacks) {
        return new SubscriptionVoiceOutputSpeech(context, callbacks);
    }

    private void nextChunk() {
        if (phase != Phase.SPEAKING || !turn.active()) return;
        if (text.toString().trim().isEmpty()) { playbackDone(null); return; }
        int end = Math.min(text.length(), 800);
        if (end < text.length()) {
            int space = text.lastIndexOf(" ", end - 1);
            if (space > 400) end = space + 1;
            if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        }
        String chunk = text.substring(0, end);
        text.delete(0, end);
        turn.timeout(95_000);
        speech.speak(1, chunk);
    }

    final void playbackDone(String error) { if (phase == Phase.SPEAKING) turn.end(error); }

    @Override public final void close() {
        phase = Phase.CLOSED;
        AgentService.unobserve(this);
        releaseInput();
        if (speech != null) { speech.close(); speech = null; }
        text.setLength(0);
    }
}
