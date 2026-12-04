# Production MCP app sharing (USB)

This is separate from **Development MCP and ngrok**. It does not use the runtime's debug tool dispatch, expose saved chats, or ship ngrok in the release APK.

1. In Pocket Agent, open **Settings → Share one app over MCP (USB)**.
2. With Pocket Agent notifications and virtual displays already set up, choose one installed app and confirm the share on the phone. The foreground notification has a Stop action. The session never starts itself and lasts at most 15 minutes.
3. On a trusted computer, forward the **local-only** port with `adb forward tcp:8768 tcp:8768`. Do not publish or proxy the forwarded port. Copy the connection details from Pocket Agent and use `Authorization: Bearer ...` on requests to `http://127.0.0.1:8768/mcp`. The per-session token is kept in memory, not stored in preferences or shown in the notification.
4. The client can launch only the approved package, get text-only observations while it is on its separate virtual display, and tap or swipe from a fresh observation. The scope does not include screenshots, typed text, the physical display, developer diagnostics, scripts, contacts, notifications, calendar, or messaging APIs. An approved app can still perform real actions in response to taps; only share apps you trust the client to use.
5. Stop sharing from Pocket Agent or its notification. New requests are rejected immediately when sharing is revoked. An already-dispatched Android action may finish. Remove the ADB forward when done.

## Release gate

Do not ship the production feature until the signed release build and emulator instrumentation verify authentication, expiry and stop; no open on display zero; app and node package isolation; gesture routing and stale-snapshot rejection; and release-vs-development tool separation. Verify a denied/bad token never launches a display. Verify another app replacing the window does not disclose text or accept a stale action. Verify only the phone's loopback listener exists. Wireless/ngrok is not part of this PR. Adding it requires a separate opt-in, external endpoint and expiry testing, and encrypted on-device storage for the user's ngrok authtoken.
