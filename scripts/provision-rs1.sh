#!/usr/bin/env bash
# Private evaluation only. No APK installation, microphone access, or model download.
set -euo pipefail
if [[ $# != 2 || ! $1 =~ ^emulator-[0-9]+$ || ! -f $2 || ${POCKET_LOCAL_WAKE:-} != 1 ||
    -n ${CI:-}${GITHUB_ACTIONS:-}${RUNNER_ENVIRONMENT:-}${GITLAB_CI:-}${JENKINS_URL:-}${BUILDKITE:-} ]]; then
    echo 'Usage (local only): POCKET_LOCAL_WAKE=1 scripts/provision-rs1.sh emulator-NNNN /private/path/spring.jck' >&2
    exit 2
fi

pin=845f48f7fb2fc642a69c272123485da8cf5034c111bd5d1dbed643ab04cfef58
package=dev.pocket.agent.uipreview
device() { adb -s "$1" "${@:2}"; }
serial=$1
pack=$2
[[ $(sha256sum < "$pack" | cut -d ' ' -f 1) == "$pin" ]] || {
    echo 'Not the pinned Spring pack' >&2
    exit 1
}
[[ $(device "$serial" shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]] || {
    echo 'An isolated emulator is required' >&2
    exit 1
}

temp="no_backup/spring.jck.part.$$"
cleanup() { device "$serial" shell run-as "$package" rm -f "$temp" >/dev/null 2>&1 || true; }
trap cleanup EXIT
device "$serial" shell run-as "$package" mkdir -p no_backup
# Stream directly to the debuggable Preview app's no-backup sandbox.
device "$serial" shell -T "run-as $package sh -c 'umask 077; cat > $temp'" < "$pack"
[[ $(device "$serial" shell run-as "$package" sha256sum "$temp" | cut -d ' ' -f 1) == "$pin" ]] || {
    echo 'Device transfer did not verify' >&2
    exit 1
}
device "$serial" shell run-as "$package" mv "$temp" no_backup/spring.jck
trap - EXIT
echo 'Private Spring pack verified. Enable Hey Jarvis explicitly in the Preview app.'
