# Remote Phone Control (development APK)

Pocket Agent's development APK offers an owner-started, authenticated network mode
for a remote assistant. It reuses Shizuku's existing private virtual displays
and native phone tools. The regular release APK has no remote bridge. The full
local on-phone terminal and USB diagnostics remain separate; the network bridge
does **not** export arbitrary shell commands, application storage, direct
Pocket Agent history/contacts/SMS/notification/phone-call APIs, other workers,
or the physical display. If enabled, ordinary app interaction can still show
personal content on its private display.

## Start and stop

1. Install the distribution-signed **Pocket-Agent-development-arm64.apk** from
   the exact GitHub Actions build artifact. The wireless SDK requires ARM64;
   the x86_64 emulator is for localhost tests only.
2. On the phone, start Shizuku and authorize Pocket Agent as usual. Turn on the
   Pocket Agent Accessibility service and notification permission.
3. In Settings, open **Remote Phone Control** (also available under advanced
   settings as Remote Phone Control and local diagnostics). Enter your
   **ngrok authtoken** in the password field and tap **Save ngrok token**. It is
   encrypted with Android Keystore and not backed up or displayed. Enter or
   reset an HTTPS hostname only if it is assigned to your ngrok account; leaving
   it blank lets the SDK assign its default, which is saved after the first
   successful connection. The URL is stable if that domain remains available.
   The app does not buy or reserve a domain for you.
4. The access switch starts OFF. For remote app taps, launches, and typing,
   separately enable **Allow remote app interaction** before toggling **Enable
   remote access** and approving the prompt. Otherwise it offers app-list and
   private display observation only (a newly acquired display may be empty).
5. Once online, tap **Copy remote MCP URL** for the HTTPS endpoint and use **Copy remote MCP bearer**
   in the trusted client's connection setup. That random bearer is **not** the
   ngrok authtoken. Never paste either secret into chat, source control, URLs,
   screenshots or logs. The token and assigned domain persist across toggles;
   use Rotate MCP bearer while OFF if the paired credential is lost.
6. Keep the persistent Android notification available while the bridge is on.
   Toggle access OFF or use **Emergency disconnect** in the app/notification
   to close admission immediately, cancel remote work, release the remote
   display, and close the tunnel. Already-dispatched Android actions cannot be
   rolled back; inspect outcomes instead of blindly retrying. Local phone
   conversations are not cancelled by the remote disconnect.

There is no boot auto-start, no secure keyguard bypass, and no access when
the device is locked. Normal Android/OEM restrictions and Shizuku availability
still apply. Screen-off while unlocked and secure lock are different conditions;
do not assume locked-phone UI work functions. ngrok handles HTTPS forwarding,
so use it only if you trust the provider and the data being viewed. Private
display content itself can contain personal data.

## Client contract

Connect through Streamable HTTP MCP over the shown HTTPS URL using
`Authorization: Bearer <remote pairing credential>`. Every wireless
request must authenticate and may not supply a browser Origin header. Use
`initialize` to obtain a random `Mcp-Session-Id`; include it with subsequent
requests and send `DELETE /mcp` with that header to end the session. A fresh
session is required after toggling OFF/ON. One client session is active at a
time; 30-minute idle sessions expire. Tool-call JSON-RPC IDs must be unique
within the current session; duplicate or exhausted IDs are rejected instead
of replayed. Requests are serialized per wireless session.

The restricted tools are `phone_capabilities` (sanitized status and operation
prefix), `phone_apps`, `phone_observe`, `phone_screen`, and display-only
`phone_shell` actions `acquire`, `capture`, and `release`. With app
interaction enabled, `phone_open_app` and `phone_act` are also available.
Only the session-owned private virtual display is accepted. Launcher visibility,
secure content, permission dialogs and app restrictions depend on Android.
Remote access does not automatically grant authorization to make consequential
changes inside an app; the operator must follow the user's specific intent.

MCP client registration, authentication support and permissions vary. A
standard custom MCP connection in ChatGPT Business may require a workspace
admin and supported authentication. Do not remove authentication to make a
client connect. Direct attachment to a particular Dot/Solo instance is not
guaranteed by the phone app. A user-started relay on a trusted, connected
computer is an alternative integration path; see [the optional local relay](REMOTE_CONTROL_RELAY.md).

## Development scope and tests

Local USB diagnostic mode remains explicitly privileged and mutually exclusive
with wireless mode. It binds loopback port 8767 with no bearer under the existing
USB development contract. The wireless server binds its **own ephemeral**
loopback port and requires authenticated session requests; its tunnel cannot
fall through to the local debug port during rapid mode transitions.

The runtime test suite checks isolated owner/session revocation and denied
physical-display/raw-shell calls. The Android instrumentation tests exercise
the real localhost MCP HTTP entry point and Settings activity using synthetic
credentials. They cover auth, scope, session expiry by explicit stop/restart,
duplicate requests and credential encryption/reuse. The signed CI workflow
builds the development ARM64 APK and runs an x86_64 emulator lane; physical ARM64
Shizuku/ngrok end-to-end testing requires the owner's device and ngrok token.
No live phone or public tunnel is required for these tests.
