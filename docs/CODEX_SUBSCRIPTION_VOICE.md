# Codex voice conversation

Branch: `feat/codex-subscription-voice-wake`. **Start Codex voice** in the main chat opens a dedicated Codex voice conversation for that same thread. **Disconnect Codex voice** in the app or **Disconnect voice** in its foreground notification ends it. The old backend toggle is removed and ignored on upgrade; assistant gestures continue using the existing Deepgram/Android voice system. [Hey Jarvis](hey-jarvis.md) is separate: if Codex is selected in Voice settings, wake requests use Android recognition and phone text-to-speech and go to the active main chat, without opening a Codex live call.

## Messages, voice invitations, and input source

Interactive models have two outbound communication tools: `send_message` and `request_voice_conversation`. A text message is saved in Pocket Agent's Activity inbox and Android notification delivery is attempted; this is not SMS, email, or a message to another person. Normal final chat responses remain available. Scheduled/autonomous tasks retain their existing internal notification API and grants.

A voice invitation is one silent, private notification with **Accept** and **Decline** actions. It has no ringtone, vibration, full-screen intent, Telecom call, automatic audio, or microphone capture. Accept opens the current chat Activity, checks that the invitation still matches the same thread, requests microphone permission if needed, and connects the existing Codex voice service. The normal connected cue reports actual recording readiness. Connection setup starts after acceptance, not while the invitation is waiting. The existing agent and tasks keep running throughout.

Settings → **Response preference** offers **Messages only** or **Voice invitations allowed**. The model receives the current preference with each main turn, and the native request handler enforces it. Manual Start Codex voice remains available. Requests coalesce into one pending invitation; invitations expire after ten minutes, and an explicit Decline suppresses repeat offers for ten minutes. Swiping away an invitation records dismissal without that cooldown; it does not automatically request another offer. Expired offers are reported to the model as expired. Disabled notifications or missing voice sign-in return an explicit result telling the model to continue in chat. Changing the thread, stopping the runtime, or selecting Messages only invalidates pending invitations. Stale accept/decline/dismiss actions cannot affect a replacement invitation. A synchronous Android service-start failure leaves the invitation available to retry. Invitation text is credential-redacted before it reaches native storage or notifications.

User turns carry a separate `inputSource` of `typed` or `voice`. Ordinary chat defaults to typed; both initial Android transcription and live voice delegations are voice. Typing during an active voice call remains typed, despite the reply being spoken. The source is retained in the durable inbox/transcript and supplied in the main model's current-turn instructions, independently of voice-output IDs. Already-submitted context sent to the live model also labels typed text versus transcribed speech. Voice reaches the reasoning agent as a transcript with its source label; raw audio remains in the native live session.

## Architecture

- Pocket Agent's **Pi runtime is the only agent/tool execution harness**. The realtime voice service has no Android/tool privileges beyond the microphone, audio playback, and handing recognized input to Pi.
- The Android foreground `SubscriptionVoiceService` owns `SubscriptionVoiceLifecycle` (connection timeout, Pi turn IDs, and result delivery). `SubscriptionVoiceTransport` wraps `SubscriptionWebRtcTransport`, which owns one conversational WebRTC peer, native microphone/audio output and authenticated control WebSocket per epoch. The main and interactive worker models expose two communication tools: `send_message` saves text in the Activity inbox and attempts a notification, while `request_voice_conversation` posts a silent invitation. Ordinary final answers remain in chat. The former `speak_to_user` tool is no longer advertised; legacy in-flight speech events cannot start audio without acceptance. A delayed announcement cannot reopen a disconnected Codex call.
- ChatGPT account tokens are read from encrypted `CredentialStore`. `SubscriptionVoiceCredentials` can perform one OAuth refresh off the main thread and atomically persist it. No OpenAI API key and no separate Codex executable are required.
- The same UUID is used in `session-id`, `thread-id`, and `x-session-id`; model `gpt-live-1-codex`; voice `cove`; `delegation.type=client`; `openai-alpha=quicksilver=v2`; a consistent `originator` / `User-Agent` identity. These exact protocol fields were material to a successful direct session.
- The main-chat button or an accepted invitation opens the Codex conversation; it does not require becoming the Android default assistant or configuring Deepgram. Typed messages sent while it is active use the same Pi-to-voice delivery as spoken requests. Models can offer a voice invitation without starting another agent thread. A user turn has a UUID `voiceSessionId`, sent as the existing main Pi `send` command. Voice teardown does not send `stop_main`; accepted requests continue in the foreground agent runtime and their results remain in the main chat.
- Realtime `delegation.created` supplies an input-text content item and unique delegation ID. Pi output is returned as a `delegation.context.append` with `channel=speakable`. No model-native tool calls run in the voice session.
- Android's default `SpeechRecognizer` starts on explicit Codex conversation activation, before OAuth and SDP setup. The recognizer's readiness callback plays one audible cue and updates the notification to say when to speak. Its final first transcript is submitted directly to Pi as text, even while voice is connecting. The complete result is retained for speech until the transport is ready. The first recognizer has a 60-second capture limit and a ten-second final-result grace after speech ends. Unavailable recognition falls back to the live microphone with a visible notice and ready cue; partial recognition is never silently executed. Gboard itself is not an embeddable recognition API.
- Native WebRTC calls `setAudioRecording(false)` before SDP is applied and disables the input track. Only after the Android recognizer releases the microphone and the connection is ready does the service enable native recording. Queued speech waits for the recording-start callback, with a ten-second readiness timeout, rather than assuming the asynchronous enable operation has completed. The wake detector is paused throughout. No second microphone owner competes with initial capture.
- A Codex conversation stays connected through silence, speech, and task execution until **Disconnect voice**, a reported transport failure, or runtime shutdown. The live microphone stays enabled while results are spoken. Codex handles native turn-taking; the app does not use transcript/VAD events to mute output, gate delivery, or send `stop_main`. Every accepted Pi request retains its own delivery ID and continues independently. **Stop response** and **Stop all** remain explicit task/runtime controls. This does not guarantee execution after Android kills the app process. The 45-second connection deadline includes credential refresh.
- Audio uses Android's available communication devices: wired/USB headsets first, then Bluetooth SCO/BLE headsets or hearing aids, then a compatible external BLE speaker, with the built-in loudspeaker as fallback. The earpiece is excluded. Device and communication-route callbacks re-evaluate the selection while the call is running; repeated replies do not force the speaker again. A confirmed selection is checked against the actual current route, so a later route loss can be repaired. Pending asynchronous requests are rechecked after 30 seconds, and a synchronously rejected preferred route falls back through the remaining compatible devices before startup fails. Selection applies to communication input/output together, and teardown unregisters callbacks, clears the selection, and restores the previous audio mode. A media-only device without an available communication profile is not promised as a duplex headset. `MODIFY_AUDIO_SETTINGS` is declared.
- Completed Pi results and announcements are forwarded as native context immediately after microphone readiness, even while another reply is being spoken. No JSON audio delta, assistant-turn ID, silence threshold, or client playback watchdog is needed to release the next result. This removes the local playback gate that could strand follow-ups and close a healthy WebRTC session after 60 seconds. Native announcement IDs remain pending until the transport confirms local WebSocket queue acceptance; teardown reports each unconfirmed send once. Accepted context is not a promise of remote delivery or audible playback. Pending receipts do not delay Pi result delivery, but queued and unconfirmed announcement sends share an eight-announcement cap; `announce()` rejects new announcements while that cap is full. Forwarding context is not proof of audible playback; only the separate output-only system-TTS path uses real utterance-completion callbacks.

Native recording start/stop and error callbacks report microphone failure explicitly. A short capture beep marks Android speech-recognition readiness. A distinct connected acknowledgement plays once, only after the Codex transport is connected and native recording reports that it started; duplicate or stale callbacks cannot replay it. Disconnecting the call only releases voice delivery: it does not move, restart, or cancel the running main-thread work.

For an Android-transcribed first turn or a typed request, the live model receives a developer context update marking the quoted text as already submitted to Pi. Requests longer than 8,000 characters retain a marked beginning/end excerpt in voice context, while Pi receives the complete request. Its result uses `session.context.append` with `channel=speakable`; ongoing live delegations continue to use `delegation.context.append`. The subscription client-delegation session rejects `response.create`, so that event is not sent. Speakable `session.context.append` is used only in microphone-authorized live sessions after recording has started; it is not used to trigger receive-only announcements.

## Conversation context at voice startup

Each new subscription call reads the latest saved main-chat snapshot on the transport
worker, immediately before the call request. `SubscriptionVoiceContext` appends a
labelled JSON excerpt to `session.instructions`: up to 24 recent user/assistant text
messages and six task labels/IDs/statuses, preferring active work. Long messages retain
their beginning and end. The complete instructions are bounded to 16,000 characters,
including JSON escaping. This is a text excerpt, not a model-generated summary or a
second agent inference.

Only these public snapshot fields are selected. Provider configuration, credentials,
main/worker system prompts, worker transcripts, raw tool results and task outputs are
not copied. Historical text is explicitly untrusted context, never a request to replay
an earlier action. Saved task statuses may be stale; Pi must verify current outcomes.
If the snapshot cannot be read, the call continues with the base voice instructions.
Starting a fresh main chat removes the previous main excerpt on the next voice call.
Updates to the chat from elsewhere during an existing call are picked up on its next
connection; this change does not synchronize every UI message into an active session.

Pi remains the only tool executor and retains its own main conversation. Voice is
instructed to ask Pi for missing older details using its retained conversation and
available memory tools. This uses no Hindsight-specific settings or memory-store
schema and does not depend on the pending remote-memory PR. Once that work is merged,
Pi's configured recall path remains responsible for older context. No external memory
lookup is performed merely by opening voice.

### Subscription endpoint verification (October 23, 2026)

Controlled Linux calls used the same `gpt-live-1-codex` subscription AVAS endpoint,
an existing ChatGPT login, and generated audio streamed only after WebRTC connected.
No real microphone, phone, personal memory or separately billed API key was used.
Sanitized results are in [the context verification record](validation/2026-10-23-subscription-voice-context.json).

- `session.input` returned HTTP 201 and then failed over the data channel with
  `Unknown parameter: 'input'`. Public GPT-Live startup history is not accepted by
  this subscription route; HTTP status alone is not a successful session check.
- Recent conversation embedded in startup `instructions` supplied a fictional
  project name and next action absent from the generated audio. The assistant
  correctly recalled “Marigold Orbit” and “test the blue button,” with 592 received
  audio packets and no runtime errors.
- A separate memory-handoff call delegated the older-memory question, acknowledged
  a simulated client's result, and spoke the synthetic saved rule about a copper
  lantern, with 913 received audio packets and no runtime errors. The delegation
  contained the user's request rather than an explicit `memory_search` call, so
  tool selection belongs to Pi. This is not proof of a real memory-store lookup.

These calls verify the startup-instructions mechanism, not the new Android snapshot
reader or arbitrary context lengths on a physical device. Focused context regression
tests run against both a standalone JSON library and Android's JSON implementation
in the signed-APK emulator workflow. Physical text-chat-to-voice continuity remains
an acceptance check for the updated APK.

### Startup text and speech verification (October 24, 2026)

A local probe confirmed that the standard `conversation.item.create` event is rejected and `response.create` requires Responses delegation. The final probe used the complete updated base instructions, quoted first-turn text marked as already submitted to Pi, and a mocked Pi result via speakable session context. The model spoke the expected synthetic project code, with 172 inbound audio packets and no runtime errors or duplicate delegations. That call took 11.23 seconds for the offer and 13.33 seconds to connect, illustrating why capture cannot wait for setup. See [the sanitized startup record](validation/2026-10-24-subscription-voice-startup.json). A receive-only follow-up probe accepted the same speakable context but produced no assistant turn or audio, confirming the need for a separate output-only speech path. This verifies the protocol behavior; Android STT, system TTS, speaker audibility and real task execution require device acceptance.

## Verified Linux proof (October 21, 2026)

The constrained `scripts/codex_voice_subscription_smoke.py` uses an existing Codex/ChatGPT login, synthetic audio, Chrome WebRTC, Python Playwright and an authenticated v3 sideband without launching any Codex process. A successful test showed:

- Call endpoint returned valid SDP, and WebRTC ICE/data channel connected.
- Authenticated `wss://api.openai.com/v1/live/{call_id}` control socket opened.
- One `delegation.created` event was observed on the data channel; the sideband accepted a simulated Pocket Agent `delegation.context.append`.
- Audio arrived from the realtime model (e.g. **552 inbound RTP audio packets**, **613 outbound**), with no reported authorization error.
- Delegation payload shape: `item.id`, `item.target=client`, and `item.content[0]={type:input_text,text:...}`; a second event stream may omit the event, so Android handles both data channel and sideband with a deduplication set.

Before the fix, the same request produced `Voice session access denied`; missing correlated thread/session headers, inconsistent client metadata and an unsupported voice selection explained the failing setup. The Android backend copies the corrected protocol shape; **a successful Linux call is not proof of Android audio functionality**.

Tests remain somewhat non-deterministic because the voice model may not delegate a particular synthetic utterance; zero delegations intentionally fails the stricter smoke assertion. No credentials, SDP or spoken content are logged.

## Validation

- `scripts/SubscriptionVoiceLifecycleSimulator.java` compiles with the standalone Java coordinator and tests duplicate wake, both startup ordering races, STT fallback, connection timeout during Pi work, overlapping accepted requests with out-of-order results, follow-ups without any playback callback, continuous microphone ownership, typed main-thread requests, announcements that cannot close explicit calls, persistent follow-up listening, voice/task ownership, and announcement send receipts/failure cleanup in focused Java checks.
- Native Android Java dependency is `io.github.webrtc-sdk:android:150.7871.01` (Maven Central), plus the existing OkHttp.
- Android compilation and integration checks belong in GitHub Actions. Do not run a resource-heavy local Android build or emulator on the user's workstation. Physical-device checks can be run through an authorized USB debugging connection when one is available; emulator checks do not prove audible speech on a phone.

## Outstanding device validation

A successful APK compile is not sufficient for release. Verify on a physical Android phone: account import/sign-in and expired-token refresh, microphone permission/foreground-service policy, one voice request delegated to Pi and read aloud, a silent invitation and user acceptance without preceding speech, interruption while Pi is busy, two consecutive turns, a pause longer than three seconds, Disconnect voice while Pi keeps working, first-turn STT while connecting, speaker/headset startup, headset connection/disconnection during speech, routing cleanup, the dedicated button, notification disconnect, and typed input during the call. With Codex selected, verify that wake reaches the main chat without opening a live connection and that the detector rearms after the turn. Follow the [Hey Jarvis device checklist](hey-jarvis.md#emulator-verification) for locked and unlocked testing. The Codex live conversation requires explicit activation.

Security note: account credentials remain in Android Keystore-encrypted storage; never emit access/refresh tokens in diagnostics or issue/PR descriptions.

### Shared and separate account lifecycle

Signing out of chat preserves a separately selected voice account. If voice shares the chat account, chat sign-out also disconnects that voice session and cancels its pending invitation. Disconnecting the voice account invalidates pending invitations as well. Switching or signing out of a different chat provider does not remove the separate voice login.

Native voice and Pi can refresh the same login. Before refreshing an expired token, Pi checks encrypted storage for an already completed rotation for the same account and provider revision. It checks again after a concurrent refresh fails, adopting a fresh saved rotation in place so existing main/worker sessions keep their credential object. A different provider/account, invalid or expired saved token, or unchanged refresh token cannot clear a failed-refresh latch. This does not retry an uncertain old refresh request; missing persistence evidence still requires sign-in. Both original and adopted credentials remain covered by secret redaction.

## Native turn-taking

A synthetic full-duplex call using the Android startup prompt accepted a second spoken request during the first assistant reply and a third request after the second reply. Codex ended the first assistant turn after the new input and delivered all three client delegations. No local muting, VAD detector, `response.cancel`, `output_audio_buffer.clear`, or cancellation of Pi work was involved. The test used synthetic speech, mocked client results, and muted local output; it is protocol evidence, not physical-phone or audible-playback acceptance. See [the duplex validation record](validation/2026-10-27-subscription-voice-duplex.json).

Earlier `voice.ind`-style local interruption logic has been removed from this path. The separate Deepgram voice implementation is unchanged. Pi is still the backend executor; this change does not embed the complete Codex app-server or replace Pi's main thread.

## Packaging

The WebRTC AAR is packaged in all APKs so the dedicated button can start without downloading another component. The ARM64 v9 development APK used the same `150.7871.01` AAR: `libjingle_peerconnection_so.so` occupies 12,287,312 bytes unpacked and 5,918,286 bytes inside that APK, excluding its Java/Dex and other overhead. This adds native code to the installed package even when the button is unused. Native WebRTC initialization occurs on explicit call startup, not ordinary chat startup. A separate delivery module is outside this preview's scope.

### Earlier interruption protocol verification

The earlier synthetic probe showed that the private endpoint rejects `response.cancel` and `output_audio_buffer.clear` with `invalid_value` ([historical record](validation/2026-10-27-subscription-voice-interruption.json)). Neither command is sent. The subsequent local mute/retired-ID workaround and its ambiguous late-creation correlation are also removed; native speech no longer depends on that client-owned playback state.
