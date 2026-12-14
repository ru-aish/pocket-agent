#!/usr/bin/env bash
# Only for a private, isolated emulator. Does not install an app or enable its microphone.
set -euo pipefail
[[ $# == 2 && $1 =~ ^emulator-[0-9]+$ && -f $2 && ${POCKET_LOCAL_WAKE:-} == 1 &&
   -z ${CI:-}${GITHUB_ACTIONS:-}${RUNNER_ENVIRONMENT:-}${GITLAB_CI:-}${JENKINS_URL:-}${BUILDKITE:-} ]] || {
  echo 'Usage (local only): POCKET_LOCAL_WAKE=1 scripts/provision-rs1.sh emulator-SERIAL /private/path/spring.jck' >&2
  exit 2
}
serial=$1
pack=$2
pin=845f48f7fb2fc642a69c272123485da8cf5034c111bd5d1dbed643ab04cfef58
[[ $(sha256sum < "$pack" | cut -d' ' -f1) == "$pin" ]] || { echo 'Not the pinned Spring pack' >&2; exit 1; }
app=dev.pocket.agent.uipreview
device() { adb -s "$serial" "$@"; }
[[ $(device shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
device shell run-as "$app" mkdir -p no_backup
# Stream directly into the app sandbox. Never stage in /sdcard, build outputs or repo assets.
device shell -T "run-as $app sh -c 'umask 077; cat > no_backup/spring.jck.part'" < "$pack"
actual=$(device shell run-as "$app" sha256sum no_backup/spring.jck.part | cut -d' ' -f1)
[[ "$actual" == "$pin" ]] || { echo 'Device copy did not verify' >&2; exit 1; }
device shell run-as "$app" mv no_backup/spring.jck.part no_backup/spring.jck
echo 'Private Spring pack verified. Open Settings → Voice & wake word to opt in.'
