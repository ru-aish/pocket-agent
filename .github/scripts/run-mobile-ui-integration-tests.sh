#!/usr/bin/env bash
set -euo pipefail
serial="${ANDROID_SERIAL:-$(adb get-serialno)}"
[[ "$serial" == emulator-* ]] || { echo 'An isolated emulator is required'; exit 1; }
package=dev.pocket.agent.uipreview
evidence=app/build/outputs/mobile-ui-integration-evidence
mkdir -p "$evidence"
rm -f -- "$evidence/hands-free.mp4" "$evidence/hands-free.sha256"
command -v ffmpeg >/dev/null && command -v ffprobe >/dev/null || { echo 'ffmpeg and ffprobe are required for evidence validation'; exit 1; }
adb -s "$serial" install -r app/build/outputs/apk/debug/app-x86_64-debug.apk
adb -s "$serial" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
prior_hidden_api_policy=$(adb -s "$serial" shell settings get global hidden_api_policy | tr -d '\r')
recorder=
recorder_job=
recording=
partial=
recorder_log="$evidence/.hands-free-recorder.txt"
# HandsFreeMainDeviceTest permits six 25s waits plus setup and teardown.
# Reserve the end of the device capture window for stopping and finalizing.
readonly recording_limit_s=180
readonly finalize_reserve_s=8
recording_deadline=0

read_recorder_pid() {
  head -n 1 "$recorder_log" | tr -d '\r'
}

signal_recorder() {
  local signal=$1
  [[ "$recorder" =~ ^[1-9][0-9]*$ && -n "$recording" ]] || return 1
  # Check the exact output-path argument before addressing the process. A
  # reused PID or another test recorder must never receive the signal.
  timeout 3 adb -s "$serial" shell "tr '\000' '\n' </proc/$recorder/cmdline | grep -Fqx -- '$recording' && kill -$signal $recorder" >/dev/null 2>&1
}

start_recording() {
  recording="/data/local/tmp/pocket-hands-free-$$-$RANDOM.mp4"
  # No remote backgrounding: adb remains attached to this exact screenrecord
  # and propagates its exit status. The PID stays the same across exec.
  local readiness_deadline=$(( SECONDS + 5 ))
  recording_deadline=$(( SECONDS + recording_limit_s - finalize_reserve_s ))
  adb -s "$serial" shell "echo \$\$; exec screenrecord --size 720x1280 --time-limit $recording_limit_s '$recording'" >"$recorder_log" 2>&1 &
  recorder_job=$!
  while (( SECONDS < readiness_deadline )); do
    recorder=$(read_recorder_pid)
    if signal_recorder 0; then return 0; fi
    if ! kill -0 "$recorder_job" 2>/dev/null; then break; fi
    sleep 0.25
  done
  echo 'Could not start the isolated recorder' >&2
  return 1
}

finalize_recording() {
  if ! signal_recorder 2; then
    echo 'Isolated recorder stopped before the test finished or could not be signaled' >&2
    return 1
  fi
  for _ in {1..20}; do
    if ! kill -0 "$recorder_job" 2>/dev/null; then
      local status=0
      wait "$recorder_job" || status=$?
      recorder_job=
      return "$status"
    fi
    sleep 0.25
  done
  echo 'Isolated recorder did not finalize' >&2
  return 1
}

preserve_recording() {
  partial=$(mktemp "$evidence/.hands-free-XXXXXX.mp4") || return 1
  adb -s "$serial" pull "$recording" "$partial" && test -s "$partial" || return 1
  # Reject truncated/empty recordings rather than blessing a byte stream with
  # a checksum. A frame count and full decode together check usable video.
  local frames
  frames=$(ffprobe -v error -select_streams v:0 -show_entries stream=nb_frames -of csv=p=0 "$partial") || return 1
  [[ "$frames" =~ ^[1-9][0-9]*$ ]] || return 1
  ffmpeg -nostdin -v error -xerror -i "$partial" -map 0:v:0 -f null - || return 1
  mv -- "$partial" "$evidence/hands-free.mp4" || return 1
  partial=
  if ! (cd "$evidence" && sha256sum hands-free.mp4 > hands-free.sha256); then
    rm -f -- "$evidence/hands-free.mp4" "$evidence/hands-free.sha256"
    return 1
  fi
}

abort_recording() {
  [[ -n "$recorder_job" ]] || return 0
  # The signal may arrive before start_recording sees the child's PID.
  for _ in {1..4}; do
    [[ "$recorder" =~ ^[1-9][0-9]*$ ]] || recorder=$(read_recorder_pid)
    if signal_recorder 2 || ! kill -0 "$recorder_job" 2>/dev/null; then break; fi
    sleep 0.25
  done
  for _ in {1..12}; do
    kill -0 "$recorder_job" 2>/dev/null || break
    sleep 0.25
  done
  if kill -0 "$recorder_job" 2>/dev/null; then
    signal_recorder 9 || true
    kill "$recorder_job" 2>/dev/null || true
  fi
  wait "$recorder_job" 2>/dev/null || true
  recorder_job=
}

restore_hidden_api_policy() {
  if [[ "$prior_hidden_api_policy" == null ]]; then
    adb -s "$serial" shell settings delete global hidden_api_policy
  else
    adb -s "$serial" shell settings put global hidden_api_policy "$prior_hidden_api_policy"
  fi
}

cleanup() {
  local status=$?
  trap - EXIT
  set +e
  abort_recording
  if [[ -n "$recording" ]]; then timeout 3 adb -s "$serial" shell rm -f "$recording"; fi
  if [[ -n "$partial" ]]; then rm -f -- "$partial"; fi
  if ! restore_hidden_api_policy && [[ "$status" == 0 ]]; then status=1; fi
  exit "$status"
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
  test_failed=0
  record_started=0
  instrument=(adb -s "$serial" shell am instrument -w -r -e class "dev.pocket.agent.$test" "$package.test/androidx.test.runner.AndroidJUnitRunner")
  if [[ "$test" == HandsFreeMainDeviceTest ]]; then
    if start_recording; then record_started=1; else test_failed=1; abort_recording; fi
    remaining=$(( recording_deadline - SECONDS ))
    if (( remaining > 0 )); then
      instrument=(timeout --kill-after=2s "${remaining}s" "${instrument[@]}")
    else
      instrument=(false)
      echo 'Recorded test deadline expired before instrumentation' >&2
    fi
  fi
  if ! "${instrument[@]}" | tee "$log"; then test_failed=1; fi
  if ! grep -Eq 'OK \([0-9]+ tests?\)' "$log" || grep -Eq 'FAILURES|INSTRUMENTATION_FAILED|Process crashed' "$log"; then test_failed=1; fi
  if (( record_started )); then
    if ! finalize_recording; then
      abort_recording
      test_failed=1
    elif (( ! test_failed )) && ! preserve_recording; then
      echo 'Isolated player evidence failed validation' >&2
      test_failed=1
    fi
  fi
  if (( test_failed )); then failed=1; fi
  if [[ "$test" == NativeUiDeviceTest ]]; then
    adb -s "$serial" pull "/sdcard/Android/data/$package/files/ui-qa" "$evidence/screenshots" || failed=1
  fi
done
adb -s "$serial" shell am force-stop "$package"
exit "$failed"
