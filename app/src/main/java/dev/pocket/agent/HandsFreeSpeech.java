package dev.pocket.agent;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.speech.SpeechRecognizer;
import java.util.UUID;
import org.json.JSONObject;

/** A single fresh command on the ordinary main voice stream, using native phone speech. */
final class HandsFreeSpeech implements AutoCloseable, AgentService.Observer {
    interface Turn {
        boolean active();
        void status(String status);
        void complete(String status);
        void submit(String session, String text);
        String engine();
    }

    interface Capture extends AutoCloseable {
        boolean start();
        @Override void close();
    }

    interface CaptureFactory { Capture create(Context context, String engine, Input input); }
    interface Input {
        void ready();
        void status(String status);
        void result(String text);
        void failed(String status);
    }

    private static final int CAPTURE_TIMEOUT_MS = 85_000;
    private static final int RESPONSE_TIMEOUT_MS = 90_000;
    private static final int TTS_INIT_TIMEOUT_MS = 10_000;
    private static final int GROQ_CUE_SETTLE_MS = 300;
    private static final int MAX_CHUNK = 320;
    private static final int MAX_SPOKEN_TEXT = 8_000;

    private final Context context;
    private final Turn turn;
    private final Runnable cue;
    private final CaptureFactory inputFactory;
    private final SubscriptionVoiceOutputSpeech output;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String session = UUID.randomUUID().toString();
    private final StringBuilder pending = new StringBuilder();
    private final Runnable captureTimeout = () -> finish("No speech detected. Try Hey Jarvis again.");
    private final Runnable responseTimeout = () -> finish("Voice reply timed out. Check chat.");
    private final Runnable outputTimeout = () -> finish("Phone speech did not start. Check chat.");
    private final Runnable startCapture = this::beginCapture;
    private Capture capture;
    private boolean started, closed, submitted, responseEnded, outputConnected, outputReady, speaking, cuePlayed;
    private int remaining = MAX_SPOKEN_TEXT;

    HandsFreeSpeech(Context context, Turn turn, Runnable cue) {
        this(context, turn, cue, HandsFreeSpeech::nativeCapture, null);
    }

    HandsFreeSpeech(Context context, Turn turn, Runnable cue, CaptureFactory inputFactory,
            SubscriptionVoiceOutputSpeech.EngineFactory outputFactory) {
        this.context = context.getApplicationContext();
        this.turn = turn;
        this.cue = cue;
        this.inputFactory = inputFactory;
        SubscriptionVoiceOutputSpeech.Listener listener = new SubscriptionVoiceOutputSpeech.Listener() {
            @Override public void ready(long id) {
                if (!live()) return;
                main.removeCallbacks(outputTimeout);
                outputReady = true;
                pump();
            }

            @Override public void finished(long id) {
                if (!live()) return;
                speaking = false;
                pump();
            }

            @Override public void failed(long id) {
                finish("Phone speech was unavailable. Read the reply in chat.");
            }
        };
        output = outputFactory == null ? new SubscriptionVoiceOutputSpeech(context, listener)
            : new SubscriptionVoiceOutputSpeech(context, listener, outputFactory);
    }

    void start() {
        requireMain();
        if (started || closed || !turn.active()) return;
        started = true;
        AgentService.observe(this);
        main.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS);
        turn.status("Preparing hands-free speech");
        if ("groq".equals(turn.engine())) {
            // Groq owns PCM capture; play the earcon before it starts so it never uploads the cue.
            playCue();
            main.postDelayed(startCapture, GROQ_CUE_SETTLE_MS);
        } else beginCapture();
    }

    private void beginCapture() {
        if (!live()) return;
        try {
            capture = inputFactory.create(context, turn.engine(), new Input() {
                @Override public void ready() {
                    if (!live() || submitted) return;
                    playCue();
                    turn.status("Listening for your request");
                }

                @Override public void status(String status) {
                    if (live() && !submitted) turn.status(status);
                }

                @Override public void result(String text) {
                    if (live() && !submitted) accept(text);
                }

                @Override public void failed(String status) {
                    if (!submitted) finish(status);
                }
            });
            if (!capture.start()) finish("System speech recognition is unavailable.");
        } catch (RuntimeException unavailable) {
            finish("Could not start hands-free speech. Check microphone access.");
        }
    }

    private static Capture nativeCapture(Context context, String engine, Input input) {
        if ("groq".equals(engine)) {
            GroqSpeechInput groq = new GroqSpeechInput(context, new GroqSpeechInput.Listener() {
                @Override public void status(String status) {
                    input.status(status.startsWith("Listening") ? "Listening for your request" : status);
                }
                @Override public void result(String text) { input.result(text); }
                @Override public void failure(String status) { input.failed(status); }
            });
            return new Capture() {
                @Override public boolean start() { groq.start(); return true; }
                @Override public void close() { groq.close(); }
            };
        }
        // System, and Codex-selected wake only: explicit Codex live calls are unchanged.
        AndroidDefaultSpeechRecognizer recognizer = new AndroidDefaultSpeechRecognizer(context,
            new AndroidDefaultSpeechRecognizer.Callback() {
                @Override public void onReady() { input.ready(); }
                @Override public void onSpeechStarted() { }
                @Override public void onSpeechEnded() { input.status("Finishing transcription"); }
                @Override public void onPartial(String text) { /* never submit partial recognition */ }
                @Override public void onResult(String text) { input.result(text); }
                @Override public void onError(int error) {
                    input.failed(error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        ? "No speech detected. Try Hey Jarvis again."
                        : "System speech recognition stopped. Check microphone access.");
                }
            });
        return new Capture() {
            @Override public boolean start() { return recognizer.start(); }
            @Override public void close() { recognizer.close(); }
        };
    }

    private void playCue() {
        if (cuePlayed) return;
        cuePlayed = true;
        cue.run();
    }

    private void accept(String text) {
        main.removeCallbacks(captureTimeout);
        releaseCapture();
        String transcript = text == null ? "" : text.trim();
        if (transcript.isEmpty()) {
            finish("No speech detected. Try Hey Jarvis again.");
            return;
        }
        submitted = true;
        turn.status("Thinking");
        main.postDelayed(responseTimeout, RESPONSE_TIMEOUT_MS);
        try {
            turn.submit(session, transcript);
        } catch (RuntimeException rejected) {
            finish("Could not submit the hands-free request. Check chat.");
        }
    }

    @Override public void onAgentEvent(JSONObject event) {
        if (!session.equals(event.optString("sessionId"))) return;
        String type = event.optString("type");
        String text = event.optString("text");
        if (Looper.myLooper() == Looper.getMainLooper()) handleEvent(type, text);
        else main.post(() -> handleEvent(type, text));
    }

    private void handleEvent(String type, String text) {
        if (!live() || !submitted || responseEnded) return;
        switch (type) {
            case "voice_delta":
                main.removeCallbacks(responseTimeout);
                main.postDelayed(responseTimeout, RESPONSE_TIMEOUT_MS);
                append(text);
                pump();
                break;
            case "voice_end":
                main.removeCallbacks(responseTimeout);
                responseEnded = true;
                if (pending.length() > 0 && Character.isHighSurrogate(pending.charAt(pending.length() - 1)))
                    pending.setLength(pending.length() - 1);
                pump();
                break;
            case "voice_error":
                finish("Voice request failed. Check chat.");
                break;
        }
    }

    private void append(String text) {
        for (int i = 0; i < text.length() && remaining > 0; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) && remaining == 1) {
                remaining = 0;
                break;
            }
            if (!Character.isISOControl(c)) pending.append(c);
            else if (Character.isWhitespace(c)) pending.append(' ');
            else continue;
            remaining--;
        }
    }

    private void pump() {
        if (!live() || speaking) return;
        int split = chunkEnd(pending, responseEnded || remaining == 0);
        if (split == 0) {
            if (responseEnded) finish(null);
            return;
        }
        String chunk = pending.substring(0, split).trim();
        if (chunk.isEmpty()) {
            pending.delete(0, split);
            pump();
            return;
        }
        if (!outputConnected) {
            outputConnected = true;
            main.postDelayed(outputTimeout, TTS_INIT_TIMEOUT_MS);
            output.connect(1);
        }
        if (!outputReady) return;
        pending.delete(0, split);
        speaking = true;
        turn.status("Speaking");
        output.speak(1, chunk);
    }

    private static int chunkEnd(StringBuilder value, boolean streamEnded) {
        int length = value.length(), limit = Math.min(MAX_CHUNK, length);
        int whitespace = 0;
        for (int i = 0; i < limit; i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c)) whitespace = i + 1;
            if ("。！？".indexOf(c) >= 0 || (".!?".indexOf(c) >= 0 && i + 1 < length
                    && Character.isWhitespace(value.charAt(i + 1)))) return i + 1;
        }
        if (length < MAX_CHUNK && !streamEnded) return 0;
        if (limit > 0 && Character.isHighSurrogate(value.charAt(limit - 1))) limit--;
        return length > limit && whitespace > MAX_CHUNK / 2 ? whitespace : limit;
    }

    private boolean live() {
        return started && !closed && turn.active();
    }

    private void finish(String status) {
        if (!live()) return;
        close();
        turn.complete(status);
    }

    private void releaseCapture() {
        Capture previous = capture;
        capture = null;
        if (previous != null) previous.close();
    }

    private static void requireMain() {
        if (Looper.myLooper() != Looper.getMainLooper())
            throw new IllegalStateException("Hands-free speech must run on the main thread");
    }

    @Override public void close() {
        requireMain();
        if (closed) return;
        closed = true;
        AgentService.unobserve(this);
        main.removeCallbacksAndMessages(null);
        try { releaseCapture(); }
        finally {
            pending.setLength(0);
            output.close();
        }
    }
}
