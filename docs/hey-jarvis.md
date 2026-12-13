# Hey Jarvis (Spring)

**Experimental, private evaluation only.** This integration uses Spring (Phase 115) at its recall-first R30 operating point. A clean install shows **Unavailable**. There is no bundled model, download, fallback detector or microphone permission prompt when the model is absent. Release builds cannot enable Spring, even with a pack present. This intentionally retires the old openWakeWord path, including its threshold and enrollment UI. Old settings, cached models and profile files are ignored, not reused or uploaded. This means an unprovisioned build loses wake functionality.

## What happens on the phone

1. From the drawer, open **Settings → Voice & wake word → Hey Jarvis**. Read the separate opt-in and grant microphone and notification access. No voice provider or API key is needed.
2. A microphone foreground service verifies the entire local model before recording. A match plays a local sound and changes the notification briefly. It does **not** start an assistant session, transcribe speech or perform an action. Tap the notification to open Pocket; explicitly start dictation or voice if wanted. Those separate sessions may use network providers and capture **new** audio.
3. Use **Stop listening**, the settings switch or **Stop all work** to end the session. The listener pauses across system dictation, Groq capture and assistant/call sessions. After the last owner releases input, a fresh detector starts if the session is still enabled. Android process death, revoking access, blocking the notification or an input error can end the session. There is no sticky restart, boot receiver, permanent wake lock or retry loop.

**Audio boundary.** Mono PCM16 at 16 kHz flows from Android's `AudioRecord` to a single Java worker. It reads up to 640 samples (40 ms) into a reusable block. The detector holds a 400-sample overlapping analysis frame plus fixed-size feature histories and clipping flags. Neither block nor frame is handed off; both are cleared on close. Digital zero frames avoid FFT work and exactly repeated receptive fields reuse their previous outputs. All temporal clocks still advance. This does not skip quiet speech or approximate noisy input. There are no wake audio files, replay buffers, audio IPC payloads, analytics, confidence logs, speech services or HTTP clients in the detector. No copy of the old 800 ms tail enters any voice provider. This is an application-level data-flow boundary, not a claim about the OS, a compromised phone, or a separate process sandbox.

The frozen acoustic encoder runs at 80 ms; the classifier votes at sample 80 and every 640 samples thereafter, independent of read boundaries. Two consecutive probabilities at least `0.8581489324569702` are required. After a match, at least 24,000 samples must pass and three consecutive votes must have fallen below 60% of the cutoff. The legacy 75% slider and 16×96 profile do not apply. The model is not identity verification. Do not use a wake event to approve any action.

## Private reproduction

Use a fresh, isolated API 35 x86_64 emulator. Do not install over a personal app or grant permissions to an untrusted build. The **Spring · offline emulator** Actions workflow builds the preview APK and instrumentation APK without the pack. Verify the download's `SOURCE_COMMIT.txt` against the reviewed branch and `SHA256SUMS.txt` before installing. Keep the emulator offline for private testing. Only if already entitled to use the private pack:

```sh
serial=emulator-5554 # replace with the isolated emulator serial
app=dev.pocket.agent.uipreview
(cd /path/to/rs1-isolated-debug && sha256sum -c SHA256SUMS.txt)
adb -s "$serial" install /path/to/rs1-isolated-debug/app-x86_64-debug.apk
adb -s "$serial" install /path/to/rs1-isolated-debug/app-debug-androidTest.apk
POCKET_LOCAL_WAKE=1 scripts/provision-rs1.sh "$serial" /private/path/spring.jck
```

The script streams directly into the debug app's private `no_backup` directory. It does not enable the microphone. Pack: JCH1 v1, mode 2, **1,847,204 bytes**. SHA-256 (including the internal checksum): `845f48f7fb2fc642a69c272123485da8cf5034c111bd5d1dbed643ab04cfef58`. A wrong hash fails before parsing or mic acquisition. This pin identifies a private input; this repository alone cannot reproduce the weights. Do not commit, publish, cache in CI or embed a locally provisioned model in a distributed build.

For optional automation **on that disposable emulator only**, with host microphone passthrough off:

```sh
adb -s "$serial" shell pm grant "$app" android.permission.RECORD_AUDIO
adb -s "$serial" shell pm grant "$app" android.permission.POST_NOTIFICATIONS
classes=dev.pocket.agent.NativeUiDeviceTest#localWakeRequiresProvisioningAndExplicitConsent
classes="$classes,dev.pocket.agent.JarvisDetectorDeviceTest,dev.pocket.agent.JarvisWakeLifecycleDeviceTest"
adb -s "$serial" shell am instrument -w -r -e class "$classes" "$app.test/androidx.test.runner.AndroidJUnitRunner"
# Remove the private pack and test apps when finished, or destroy the disposable emulator.
adb -s "$serial" uninstall "$app.test"
adb -s "$serial" uninstall "$app"
```

Clean CI exercises the disabled settings path, invalid packs and the vote/rearm policy, not the real weights. Provisioned tests exercise the settings dialog, real Android service and microphone lifecycle, notification Stop, synthetic replay and stale callback protection. The callback test supplies a fixture detection at the event boundary; it does not feed a speaker through the microphone. A separate optional `DeepgramTransportSmokeDeviceTest` requires an emulator, an explicit `-e liveDeepgram true` opt-in and a key. It uses an explicit query fixture, **not** wake audio.

## Known limits and release gate

* The reference fires on `hey_jarvis` and `wake_us_f`, misses the positive `wake_gb`, and does not fire on the four unrelated repository fixtures. These fixed synthetic tests check parity, not population accuracy.
* On a reused synthetic panel, Spring R30 detected 177/224 difficult competing-speech targets but triggered on 1,241/5,376 hard negatives (including 231/672 similar-name “Jeremy” examples). These stress counts are not an estimate of ordinary false wakes/hour. The cutoff prioritizes recall and needs further field validation. No speaker authentication, production reliability or idle-battery claim.
* Before any release: resolve redistribution rights for the **assembled** detector and all dependencies, audit performer/data permissions and attribution, establish a vetted asset supply, and measure long-running CPU, battery, notification visibility, OEM background behavior and false wakes/misses on consented devices. See [source notices](../THIRD_PARTY_NOTICES.md). The model is not licensed for outbound distribution by this integration.
