#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
keep_failure_report() {
  local output="$OKOU_CAPTURE_OUTPUT_DIR/diagnostics"
  mkdir -p "$output"
  find android/app/build/outputs/androidTest-results \
    android/app/build/outputs/managed_device_android_test_additional_output \
    -type f \( -name 'TEST-*.xml' -o -name 'gallery-*' -o -name 'logcat-*CaptureScenario*.txt' \) \
    -exec cp '{}' "$output/" \;
}
trap keep_failure_report ERR

outputs=(single.png gallery.png portrait.png viewer.png returned.png large.png)
if [[ ${1:-motion} == motion ]]; then outputs=(append.mp4 paging.mp4 dismiss.mp4 wide.png narrow.png); fi
bash android/scripts/run-capture-scenario.sh "$scenario_dir" "${outputs[@]}"
