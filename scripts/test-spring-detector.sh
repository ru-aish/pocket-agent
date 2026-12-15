#!/usr/bin/env bash
# Pure JVM checks; does not build an APK, need the Android SDK, or touch a device.
set -euo pipefail
if [[ $# -gt 1 ]]; then
    echo 'Usage: scripts/test-spring-detector.sh [private-spring-pack]' >&2
    exit 2
fi
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
staging=$(mktemp -d)
trap 'rm -r -- "$staging"' EXIT
package="$root/app/src/main/java/dev/pocket/agent"
javac --release 17 -d "$staging" "$package"/{WakeDetector,SpringDetector,Rs1Frontend,Rs1Gate,Rs1Layers}.java \
    "$root/scripts/tests/SpringDetectorCheck.java"
# Seed the positional arguments before expanding them, including on older Bash
# versions that reject an empty positional expansion under nounset.
if [[ $# -eq 1 ]]; then
    set -- "$root/app/src/androidTest/assets" "$1"
else
    set -- "$root/app/src/androidTest/assets"
fi
java -cp "$staging" dev.pocket.agent.SpringDetectorCheck "$@"
