# Hey Jarvis hands-free voice

1. In Pocket Agent, select a speech recognizer and **Enable Hey Jarvis**. Confirm the hands-free behavior and allow microphone access and notifications. Pocket starts the visible Android microphone foreground service while you are in the app. An install or update does not arm the listener.
2. Say **Hey Jarvis**, wait for the cue, then speak your request. Detection stays on the phone. Pocket releases the detector's microphone before recognizing your command; the wake utterance and its audio buffer are never sent to a speech provider. Only fresh command speech reaches the selected recognizer. Android continues to show its microphone indicator when applicable.
3. The final transcript goes straight to your active Pocket chat as **Hands-free** input. The main agent can reply, ask a spoken clarification, call tools or delegate just as it can for manual input. Normal tool permissions and confirmations still apply; there is no extra approval for the transcript itself. Only the current turn's response is spoken. A handoff can finish speaking before the worker completes, and its result arrives in chat rather than being read aloud later.
4. The armed listener can work with Pocket in the background or on a locked phone, subject to Android and device limits. **The wake phrase is not authentication.** Anyone nearby can say the phrase to start a real request, and anyone in earshot can hear the spoken answer. False activations can also start a request. If you do not want that, choose **Stop listening** in the foreground notification. **Stop all** disables it as well. Stopping listening or playback does not recall a request already accepted by the main agent.

A microphone interruption is retried twice while the original opt-in remains active. Revoked permissions or an invalid model stop listening immediately. If Android stops the Pocket process, reopen Pocket and enable Hey Jarvis again; the app does not silently reactivate the microphone after a restart.

**Speech routes.** System speech uses Android's recognizer and phone text-to-speech. Groq Whisper sends the fresh command to Groq for transcription and uses the phone for text-to-speech. Selecting Codex for voice uses the Android recognizer and phone text-to-speech for a wake request; it does not start a Codex live call. Explicit Codex live calls are unchanged. Deepgram uses the existing Deepgram/Android voice path, with the selected speech recognition mode and native streamed speech output.

## Local detector and private Spring evaluation

Ordinary installs without a private evaluation pack retain the existing openWakeWord detector. It listens at 16 kHz mono with 80 ms frames and a default 75% confidence threshold. The adjustable threshold and optional enrollment affect this legacy detector; they do not affect the pinned Spring evaluation model.

Spring (Phase 115) is for authorized private testing in the isolated debug Preview app, on an emulator or your own USB-connected Android phone. Public and release builds do not contain or download a Spring pack. Verify the debug Preview APK's source commit and checksums before installing it on a test device. If you already have and are authorized to use the private pack:

```sh
POCKET_LOCAL_WAKE=1 scripts/provision-rs1.sh emulator-NNNN /private/path/spring.jck
```

For your own non-rooted USB test phone, install the matching ARM64 or universal debug Preview APK. Stop wake listening first, then run:

```sh
POCKET_LOCAL_WAKE=1 POCKET_PRIVATE_PHONE=1 scripts/provision-rs1.sh USB_DEVICE_SERIAL /private/path/spring.jck
```

The helper puts the verified pack in the debug Preview app's private no-backup storage, not an APK asset. It does not enable the mic. An invalid pack is rejected before microphone capture instead of silently selecting the legacy detector. Do not commit the pack, upload it to CI, or distribute it. See the [Spring notice](rs1/NOTICE).

## Enrollment limitation

Optional on-device enrollment collects five examples of "Hey Jarvis" and three unrelated
phrases, then trains a small phrase-specific verifier. This reduces some false triggers for
that user's speech patterns, but **does not provide authenticated speaker recognition**:
another person who says the wake phrase may activate the assistant. The model has no
speaker-identity embedding and cannot determine whether the user, another speaker or a
synthetic voice said "Hey Jarvis". Sensitive actions must be authorized separately. The
app describes this as **wake-phrase calibration**, not Siri/Google-style Voice Match.

Only numerical features are retained during enrollment; the fitted filter is saved in
app-private storage. Raw audio is never persisted. Reset removes the calibration.

## Emulator verification

The `voice-emulator.yml` workflow runs microphone-capture/replay and legacy model instrumentation on an Android emulator. The mobile UI workflow records a screen-only exercise with a scripted model, synthetic recognition and a test speech engine. These native tests verify session routing, that capture is closed before submission, and that playback starts before the stream ends. Clean CI invokes the Spring parity test, but it skips because no private pack is provisioned. These tests do not estimate wake accuracy on human speech or idle battery cost.

`JarvisDeepgramTransportSmokeDeviceTest` optionally sends a PCM16 fixture to **real**
Deepgram Flux when a Deepgram API key is already configured in the test emulator. This is a
**detector-plus-transport smoke test, not proof of the whole agent handoff**. It skips when
credentials are missing. To validate the whole experience, test the armed listener on a
consented device, including locked and unlocked wake, the ready cue, fresh command speech,
a hands-free chat entry and a streamed reply. Confirm that stopping the listener prevents
further commands and that worker completion does not unexpectedly speak. A fixture or
screen-only recording does not establish live mic or speaker behavior.

## Licensing

The openWakeWord pretrained model weights are under CC BY-NC-SA 4.0, not the Apache license
for the openWakeWord source. The APK bundles `assets/wakeword/NOTICE.txt`, the three model
files and the ONNX Runtime MIT copyright notice. This is intended for permitted
noncommercial evaluation and must not be shipped commercially without licensing review.

## Low-confidence diagnostics

Synthetic wake-phrase fixture tests exercise the model but cannot establish accuracy for
an individual accent or Xiaomi microphone hardware. When enrollment shows a very low
generic confidence (for example 1–3%), first check the capture signal. The enrollment
recorder now warms up for 1.2 seconds before prompting "Speak now", captures 4.2 seconds
of wake-phrase audio, and displays its measured microphone RMS level alongside the peak
generic confidence. Users can switch between Android VOICE_RECOGNITION (original default)
and standard MIC sources under Settings; stop and restart wake listening to apply the source
to its foreground service. Both enrollment and wake listening use that same source.

If the audio level is low, investigate microphone routing, physical position, OS permissions
and noise suppression. If audio RMS is healthy but the generic confidence remains very low,
this pretrained model may not match the user's pronunciation. A lower threshold is only
for experimentation: it does **not** fix the model or provide speaker recognition. A
better model/retraining based on representative speech would be the next step.
