# Pocket Agent → T3 Code

Use Pocket Agent's existing Remote MCP settings to read T3 conversations and,
optionally, request a task in one supervised thread. No APK change, Codex
process, or direct terminal forwarding is needed.

Phone → private HTTPS + phone bearer → bridge → T3's official MCP endpoint.
The bridge keeps the T3 OAuth credential on the host, separate from the phone's
secret. It never advertises raw terminal, filesystem, browser, or setup tools.

## Real deployment checklist (not run on your PC)

1. Use a recent T3 version that surfaces the official MCP URL in **Settings →
   Connections**. This is not the separate Terminal Linux MCP. Keep T3 bound
   to loopback when the bridge runs on the same host. Note the T3 project ID
   you want to expose. Use a separate test project initially.
2. On the bridge host, install Node 22+ and run **npm ci --ignore-scripts** in
   this folder. Create a private directory and independent phone token:

       mkdir -m 700 private
       umask 077
       openssl rand -hex 32 > private/pocket.token

3. Pair with T3's official endpoint (substitute your configured host port):

       node pair.mjs http://127.0.0.1:3773/mcp private/t3.token

   Open the printed link in a browser on that same computer. Approve **Read
   only** first. The script uses standard OAuth with PKCE and saves only the
   temporary access token with mode 0600. When it expires or is revoked,
   pair again. Revoke unused approvals in T3 Connections. Do not publish,
   paste into chat, or commit either token. The phone does not need T3's
   credential.
4. Start read-only mode with a fixed, non-sensitive project:

       export T3_MCP_URL=http://127.0.0.1:3773/mcp
       export T3_TOKEN_FILE="$PWD/private/t3.token"
       export POCKET_TOKEN_FILE="$PWD/private/pocket.token"
       export T3_PROJECT_ID='<T3 project ID>'
       npm start

   The bridge listens on loopback port 8765. Provide a trusted HTTPS front
   end reachable from the phone **over your private network** (such as
   Tailscale Serve, not Funnel). Route /mcp to the loopback service, and
   preserve Authorization, Accept, and MCP-Protocol-Version. Pocket Agent
   requires HTTPS and does not accept a self-signed certificate by default.
5. In Pocket Agent → **Settings → Remote MCP servers**, add the private HTTPS
   endpoint ending /mcp, select **Bearer**, enter the *phone* token, and test
   discovery. Ask it to list the project's threads and summarize one.
6. To enable task sends, explicitly pair a second time with **Supervised**
   access. Set **T3_WRITE_THREAD_ID** to an existing thread in that test
   project and **T3_PROVIDER_ID** to the configured provider instance from
   that thread. Restart the bridge. The thread must be in T3's
   **approval-required** mode. Change its provider/mode in T3, not by
   granting the adapter broader access. The bridge checks the thread's
   provider and mode immediately before queueing, but those checks are not
   atomic with the send. Keep the supervised thread dedicated to this bridge
   and stop the bridge before reconfiguring that thread.

   The write-enabled phone token can queue a task without a separate
   per-request prompt in Pocket Agent. The bridge cannot tell whether a tool
   call came from your direct request or was influenced by model-visible
   content. Keep writes disabled for untrusted conversations or data.
   To turn writes off, stop the bridge, revoke the Supervised approval in
   T3 Connections, and pair again with **Read only** before restarting with
   both write variables unset. Re-pairing alone does not revoke the old
   approval.

This is a starting bridge, not a multi-user gateway. Treat the token as
access to all exposed project messages (and the one thread's queue if
enabled). Use a private trust boundary, bind the local backend to loopback,
and never forward the upstream OAuth credential to the phone. Don't put
secrets in project conversations, and keep the supervised thread isolated.
Only the configured project is exposed; cross-project results are rejected
before returning data to the phone. Inherited messages from other threads are
not returned. Write operations reuse the user task's
operation ID so T3 can deduplicate requests. After a lost response,
inspect the thread before trying again; do not invent a new operation ID.

## Read messages and track a task

- Call `t3_context` with `threadId`. If `hasMore` is true, pass
  `nextPosition` as `afterPosition` even when the page has no local messages.
- Each message carries its `itemId` and, when available, `runId`. For a
  truncated message, fetch the rest with `threadId`, `itemId`, and
  `textOffset` set to the returned `nextTextOffset`. Repeat until the offset
  is null. Offsets count UTF-16 code units.
- To check a task queued by `t3_run`, pass its receipt's `runId` and the same
  `threadId` to `t3_context`. This checks the newest 50 runs in that thread
  without using the thread-wide status as a substitute. Use the message run IDs
  to match output to the receipt. Older run statuses may require the T3 UI.

## Reproduce the isolated test

Use a checkout of Pocket Agent at 3790d7650aaf73d906d0f21739dc9dbdce010fb6
and install its runtime dependencies with npm ci inside its runtime folder.
Run this bundle's npm ci, then run from this folder:

    POCKET_RUNTIME_DIR=/absolute/path/to/pocket-agent/runtime npm test

The test uses Pocket Agent's actual MCP tool registry, HTTPS with a temporary
local certificate, and a T3 protocol fixture that answers a harmless task
without a live model. It covers discovery, context, queue receipt, duplicate
suppression, result retrieval, refusal of a cross-project read, refusal of a
different write thread, no unauthenticated or browser-origin requests, and
read-only discovery, direct denial of writes, paginated text, and per-run
status. It does not install an APK or contact Fedora.

### Stronger smoke test with the real T3 server

With the T3 Code v0.1.13 server executable installed, run:

    POCKET_RUNTIME_DIR=/absolute/path/to/pocket-agent/runtime \
      T3_BIN=/absolute/path/to/t3 bash test-real.sh

This uses a throwaway T3 database, isolated Git project, fresh test-only OAuth
grants, and a locally scripted Pi provider with Codex disabled. It checks
the actual Pocket Agent remote MCP registry against the actual T3 server,
submits two tasks, tracks both by their receipts, and verifies that both the
answer “12” and a long result are recovered without truncation. It does not use an Android emulator,
live model, existing T3 account, or public tunnel. Port 38765 must be free.
