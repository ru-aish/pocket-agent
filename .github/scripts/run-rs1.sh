#!/usr/bin/env bash
set -euo pipefail
serial=$(adb get-serialno)
[[ "$serial" == emulator-* && "${GITHUB_ACTIONS:-}" == true ]] || exit 1
device() { adb -s "$serial" "$@"; }
app=dev.pocket.agent.uipreview
mkdir -p rs1-evidence
device install rs1-apks/app-x86_64-debug.apk
device install rs1-apks/app-debug-androidTest.apk
device shell pm grant "$app" android.permission.RECORD_AUDIO
device shell pm grant "$app" android.permission.POST_NOTIFICATIONS
device shell svc wifi disable
device shell svc data disable
device shell input keyevent KEYCODE_WAKEUP
device shell wm dismiss-keyguard
device shell screenrecord --size 720x1280 --bit-rate 1800000 --time-limit 165 /sdcard/rs1.mp4 &
recording=$!
finish() {
  device shell pkill -INT screenrecord || true
  wait "$recording" || true
  device pull /sdcard/rs1.mp4 rs1-evidence/no-model.mp4 || true
}
trap finish EXIT
classes=dev.pocket.agent.NativeUiDeviceTest#localWakeRequiresProvisioningAndExplicitConsent
classes+=,dev.pocket.agent.JarvisDetectorDeviceTest,dev.pocket.agent.JarvisWakeLifecycleDeviceTest
classes+=,dev.pocket.agent.WakeWordSettingsDeviceTest,dev.pocket.agent.WakeHandoffDeviceTest
device shell am instrument -w -r -e requireWakeReview true -e class "$classes" \
  "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee rs1-evidence/result.txt
grep -Eq 'OK \([1-9][0-9]* tests?\)' rs1-evidence/result.txt
if grep -Eq 'FAILURES|INSTRUMENTATION_FAILED|Process crashed' rs1-evidence/result.txt; then exit 1; fi
grep -Fq 'test=reviewedWakeReturnsToListeningWhileOneWorkerFinishesInChat' rs1-evidence/result.txt
git rev-parse HEAD > rs1-evidence/SOURCE_COMMIT.txt
trap - EXIT
finish
test -s rs1-evidence/no-model.mp4
