#!/usr/bin/env bash
set -euo pipefail
serial="${ANDROID_SERIAL:-$(adb get-serialno)}"
[[ "$serial" == emulator-* ]] || { echo 'An isolated emulator is required'; exit 1; }
package=dev.pocket.agent.uipreview
evidence=app/build/outputs/mobile-ui-integration-evidence
mkdir -p "$evidence"
adb -s "$serial" install -r app/build/outputs/apk/debug/app-x86_64-debug.apk
adb -s "$serial" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
prior_hidden_api_policy=$(adb -s "$serial" shell settings get global hidden_api_policy | tr -d '\r')
cleanup() {
  if [[ "$prior_hidden_api_policy" == null ]]; then
    adb -s "$serial" shell settings delete global hidden_api_policy
  else
    adb -s "$serial" shell settings put global hidden_api_policy "$prior_hidden_api_policy"
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
adb -s "$serial" shell settings put global hidden_api_policy 1
failed=0
printf '%s\n' "$(git rev-parse HEAD)" > "$evidence/SOURCE_COMMIT.txt"
if [[ -n "${GITHUB_EVENT_PATH:-}" ]]; then
  jq -r '.pull_request.head.sha // empty' "$GITHUB_EVENT_PATH" > "$evidence/PR_HEAD.txt"
  jq -r '.pull_request.base.sha // empty' "$GITHUB_EVENT_PATH" > "$evidence/PR_BASE.txt"
fi
for test in NativeUiDeviceTest ConversationHistoryDeviceTest ProviderProfilesDeviceTest CodexAuthDeviceTest SubscriptionVoiceActivationDeviceTest VoiceInvitationDeviceTest SpringDetectorDeviceTest HandsFreeSpeechDeviceTest HandsFreeMainDeviceTest 'LifecycleDeviceTest#mainThreadPromptAndDebugControlsWorkOnDevice'; do
  adb -s "$serial" shell am force-stop "$package"
  adb -s "$serial" shell pm grant "$package" android.permission.RECORD_AUDIO
  adb -s "$serial" shell pm grant "$package" android.permission.POST_NOTIFICATIONS
  log="$evidence/${test//#/_}.txt"
  if [[ "$test" == HandsFreeMainDeviceTest ]]; then
    recording="/sdcard/pocket-hands-free-$(git rev-parse --short HEAD).mp4"
    adb -s "$serial" shell rm -f "$recording"
    recorder=$(adb -s "$serial" shell "screenrecord --size 720x1280 --time-limit 75 '$recording' </dev/null >/dev/null 2>&1 & echo \$!" | tr -d '\r')
    [[ "$recorder" =~ ^[0-9]+$ ]] || { echo "Could not start the isolated recording"; failed=1; }
  fi
  if ! adb -s "$serial" shell am instrument -w -r -e class "dev.pocket.agent.$test" "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$log"; then failed=1; fi
  if ! grep -Eq 'OK \([0-9]+ tests?\)' "$log" || grep -Eq 'FAILURES|INSTRUMENTATION_FAILED|Process crashed' "$log"; then failed=1; fi
  if [[ "$test" == HandsFreeMainDeviceTest && "$recorder" =~ ^[0-9]+$ ]]; then
    adb -s "$serial" shell kill -2 "$recorder" || true
    for _ in {1..12}; do
      if ! adb -s "$serial" shell kill -0 "$recorder" >/dev/null 2>&1; then break; fi
      sleep 0.25
    done
    local_video="$evidence/hands-free.mp4"
    if adb -s "$serial" pull "$recording" "$local_video" && test -s "$local_video"; then
      sha256sum "$local_video" > "$evidence/hands-free.sha256"
    else
      failed=1
    fi
  fi
  if [[ "$test" == NativeUiDeviceTest ]]; then
    adb -s "$serial" pull "/sdcard/Android/data/$package/files/ui-qa" "$evidence/screenshots" || failed=1
  fi
done
adb -s "$serial" shell am force-stop "$package"
exit "$failed"
