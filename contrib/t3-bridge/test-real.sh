#!/bin/bash
set -eu
cd "$(dirname "$0")"
B=$(realpath "${T3_BIN:?Set T3_BIN to the T3 server executable}")
S=$(mktemp -d /tmp/pat3-realtest-XXXX)
trap 'if [ -n "${P:-}" ]; then kill "$P" 2>/dev/null || true; wait "$P" 2>/dev/null || true; fi; rm -rf "$S"' EXIT
umask 077
if curl -sS -o /dev/null --max-time 1 http://127.0.0.1:38765/mcp 2>/dev/null; then echo "Test port 38765 occupied. Refusing to touch another server."; exit 1; fi
mkdir "$S/fixture"
git -C "$S/fixture" init -q
mkdir -p "$S/state/userdata"
node --input-type=module -e 'console.log(JSON.stringify({providerInstances:{pi:{driver:"pi",enabled:true,config:{binaryPath:process.cwd()+"/simulated-pi.mjs",customModels:["fixture/math"]}},codex:{driver:"codex",enabled:false}}}))' >"$S/state/userdata/settings.json"
: >"$S/server.log"
env PATH="$(dirname "$(command -v node)"):/usr/bin:/bin" "$B" serve --host 127.0.0.1 --port 38765 --no-browser --base-dir "$S/state" >"$S/server.log" 2>&1 & P=$!
for ((i=0;i<35;i++)); do if grep -q "Listening on http://127.0.0.1:38765" "$S/server.log" && curl -s -o /dev/null http://127.0.0.1:38765/mcp; then break; fi; sleep 1; done
if ! kill -0 "$P" || ! grep -q "Listening on http://127.0.0.1:38765" "$S/server.log"; then echo "Disposable T3 did not start."; grep -Ei "address already|error|failed|listening" "$S/server.log" | tail -5; exit 1; fi
"$B" auth pairing create --base-dir "$S/state" --scope orchestration:read --scope orchestration:operate --scope settings:write --scope source-control:write --ttl 5m --json >"$S/pair.json"
"$B" auth pairing create --base-dir "$S/state" --scope orchestration:read --ttl 5m --json >"$S/read.json"
"$B" auth pairing create --base-dir "$S/state" --scope orchestration:read --scope orchestration:operate --ttl 5m --json >"$S/write.json"
T3_SMOKE_WRITE_FILE="$S/write.json" POCKET_RUNTIME_DIR="${POCKET_RUNTIME_DIR:?Set POCKET_RUNTIME_DIR}" T3_SMOKE_READ_FILE="$S/read.json" T3_SMOKE_URL=http://127.0.0.1:38765/mcp T3_SMOKE_FIXTURE="$S/fixture" T3_SMOKE_PAIRING_FILE="$S/pair.json" node real-smoke.mjs
