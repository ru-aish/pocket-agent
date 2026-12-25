# Optional local command-line relay (Fedora/Linux)

The personal Solo chat does not currently expose a verified arbitrary MCP
registration tool. If Solo has an attached Linux computer and command execution
on it, this optional relay provides a local, user-armed route to Pocket Agent
without putting the MCP bearer in chat or command history.

1. On the phone, open the development APK's **Remote Phone Control** settings.
   Save your ngrok authtoken on the phone, choose viewing or controlling access,
   and explicitly enable wireless access. Keep this off when not needed.
2. In your interactive Fedora terminal, run (replace the example hostname with
   the HTTPS MCP URL shown by Pocket Agent):

   ```sh
   python3 scripts/pocket_remote_client.py start https://YOUR-DOMAIN/mcp
   ```

   Enter the **MCP bearer**, not the ngrok authtoken, into the hidden terminal
   prompt. It is kept in this relay process's memory only. Do not send either
   credential in chat. Keep the terminal running.

3. From another terminal or the authorized Solo computer task:

   ```sh
   python3 scripts/pocket_remote_client.py status
   python3 scripts/pocket_remote_client.py list
   python3 scripts/pocket_remote_client.py call phone_capabilities
   python3 scripts/pocket_remote_client.py call phone_shell --arguments '{"action":"acquire"}'
   python3 scripts/pocket_remote_client.py call phone_shell --arguments '{"action":"capture"}' --image-out /tmp/pocket-private-screen.jpg
   python3 scripts/pocket_remote_client.py call phone_shell --arguments '{"action":"release"}'
   python3 scripts/pocket_remote_client.py stop
   ```

   The relay connects only to the explicitly configured HTTPS /mcp endpoint,
   checks TLS normally, uses one fresh MCP session per relay start and a unique request ID per call, and
   never follows HTTP redirects. It writes no token or response logs. The
   Unix socket has mode 0600 inside a same-user-only directory, with Linux peer
   UID checks. **Any process running as your own Linux user can call it while
   it is active**. Only arm it on a trusted computer. There is no TCP listener.
   Do not send private output to unintended recipients; the local command
   returns the remote tool payload. Avoid putting confidential text in command
   arguments because local process listings and shell history may expose it.
   Use `--arguments-stdin` for sensitive JSON and `--image-out` with a
   new file for screenshots; it stores the image locally with permissions 0600
   and omits the encoded image from printed output. Delete private screenshots
   when no longer needed.

4. Stop the relay via Ctrl-C or the local stop command, then turn remote access
   off on the phone. Normal relay shutdown sends MCP DELETE. A crash, network
   failure, or interrupted tool call may leave an uncertain outcome; turn the
   phone toggle off to revoke it immediately. Never blindly retry a mutation.
   The server also expires idle sessions. If a stale local socket remains after
   a crash, confirm no relay is active before removing it.

The relay does not grant additional phone permissions; the server's current
session and tool scope are authoritative. It does not provide unrestricted
remote shell or access to a locked device. Tests use a synthetic HTTP transport
and an actual local Unix socket, not a personal phone or live ngrok endpoint.
