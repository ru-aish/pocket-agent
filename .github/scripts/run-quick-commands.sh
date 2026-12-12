#!/usr/bin/env bash
set -euo pipefail
serial="$(adb get-serialno)"
[[ "$serial" == emulator-* && "${GITHUB_ACTIONS:-}" == true ]] || exit 1
device() { adb -s "$serial" "$@"; }
package=dev.pocket.agent.uipreview
evidence=app/build/outputs/quick-evidence
mkdir -p "$evidence"
device install app/build/outputs/apk/debug/app-x86_64-debug.apk
device install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
device shell pm grant "$package" android.permission.RECORD_AUDIO
device shell pm grant "$package" android.permission.POST_NOTIFICATIONS
device shell svc wifi disable
device shell svc data disable
device shell input keyevent KEYCODE_WAKEUP
device shell wm dismiss-keyguard
device shell screenrecord --size 720x1280 --bit-rate 1800000 --time-limit 100 /sdcard/quick.mp4 &
recording=$!
finish() {
  device shell pkill -INT screenrecord || true
  wait "$recording" || true
  device pull /sdcard/quick.mp4 "$evidence/quick.mp4" || true
}
trap finish EXIT
device shell am instrument -w -r -e class dev.pocket.agent.QuickCommandsDeviceTest -e sandbox fresh \
  "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$evidence/result.txt"
grep -Eq 'OK \(1 test\)' "$evidence/result.txt"
! grep -Eq 'FAILURES|INSTRUMENTATION_FAILED|Process crashed' "$evidence/result.txt"
