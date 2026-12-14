package dev.pocket.agent;

import android.content.Context;
import org.json.JSONObject;

/** A fresh opt-in is required to change the recipients of post-wake speech. */
enum WakeRoute {
    SYSTEM("Android speech → Pocket → phone speech"),
    GROQ("Groq Whisper → Pocket → phone speech"),
    DEEPGRAM("Deepgram speech → Pocket → Deepgram"),
    HYBRID("Android + Deepgram speech → Pocket → Deepgram"),
    ANDROID_DEEPGRAM("Android speech → Pocket → Deepgram"),
    CODEX("Android first turn → Pocket → Codex live voice");

    final String label;
    WakeRoute(String label) { this.label = label; }
    boolean dictation() { return this == SYSTEM || this == GROQ; }

    static WakeRoute selected(Context context) {
        return switch (context.getSharedPreferences("pocket-ui", 0).getString("voiceEngine", "system")) {
            case "system" -> SYSTEM;
            case "groq" -> GROQ;
            case "codex" -> CODEX;
            case "deepgram" -> switch (VoiceSttSettings.mode(context)) {
                case ANDROID_DEFAULT_ONLY -> ANDROID_DEEPGRAM;
                case HYBRID_THRESHOLD -> HYBRID;
                case DEEPGRAM_ONLY -> DEEPGRAM;
            };
            default -> null;
        };
    }

    String disclosure() {
        return label + ". " + (this == CODEX
            ? "Your first command connects live audio with recent chat and task context until Disconnect or two minutes."
            : "One request and a spoken reply, then back to local listening.")
            + " Speak after the cue. Speech and replies may go online. Your configured agent gets the transcript automatically, "
            + "without review. Starts Pocket. Anyone nearby or a false wake can send a request and hear replies "
            + "from your chat, even when locked. Only tapping Use tools once on the first transcript "
            + "in unlocked, visible Pocket lets that request use manual chat tools and workers.";
    }

    // Stable across normal OAuth rotation; changes on provider or account replacement.
    String recipient(Context context) {
        try {
            CredentialStore store = new CredentialStore(context);
            JSONObject config = store.get();
            return config.getString("authMode") + ":" + config.getString("providerRevision")
                + (this == CODEX ? ":" + store.getVoiceCodex().getString("accountId") : "");
        } catch (Exception inaccessible) { return null; }
    }

    String voicePrefs() {
        if (this == GROQ) return "groq-voice-credentials";
        return dictation() || this == CODEX ? null : "voice-credentials";
    }

    String unavailable(Context context) {
        try {
            if (selected(context) != this) return "Voice mode changed. Enable Hey Jarvis again.";
            if ((this == SYSTEM || this == ANDROID_DEEPGRAM || this == CODEX)
                    && !AndroidDefaultSpeechRecognizer.supported(context))
                return "Enable Android speech recognition or choose another speech mode.";
            if (this == GROQ && !new VoiceCredentialStore(context, "groq").configured())
                return "Save a Groq speech key in Voice settings first.";
            if (!dictation() && this != CODEX && !new VoiceCredentialStore(context).configured())
                return "Save a Deepgram voice key in Voice settings first.";
            CredentialStore store = new CredentialStore(context);
            if (this == CODEX && store.getVoiceCodex().optString("accessToken").isEmpty())
                return "Sign in to Codex voice first.";
            JSONObject config = store.get();
            String mode = config.optString("authMode");
            if ("scripted".equals(mode) ? !CredentialStore.isEmulator() :
                    config.optString("codex-account".equals(mode) ? "accessToken" : "apiKey").isEmpty())
                return "Set up your chat provider under AI & model first.";
            return null;
        } catch (Exception unreadable) {
            return "Check your protected voice and chat connections.";
        }
    }
}
