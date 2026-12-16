#!/usr/bin/env bash
# Called by a PR recipe: <scenario directory> <required image.png or clip.mp4> [...].
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
cd "$root"
scenario_dir=$(python3 android/scripts/capture.py validate "$@")
shift
scenario_animations_enabled=false
for capture in "$@"; do
  if [[ "$capture" == *.mp4 ]]; then scenario_animations_enabled=true; fi
done
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}
: "${OKOU_CAPTURE_RUN_ID:?Invoke the recipe through capture.py run}"
cd android
# Configuration cache lets Gradle prepare the managed device alongside APK tasks.
python3 scripts/run-native-tests.py build/reports/instrumentation/logcat -- \
  ./gradlew :app:pixel2Api35Setup :app:assembleDebug :app:pixel2Api35DebugAndroidTest \
  --configuration-cache --no-daemon \
  "-Pokou.captureScenarioDir=$scenario_dir" \
  "-Pokou.captureScenarioAnimationsEnabled=$scenario_animations_enabled" \
  -Pandroid.testInstrumentationRunnerArguments.class=ai.okou.android.capture.CaptureScenario \
  "-Pandroid.testInstrumentationRunnerArguments.okouCaptureRunId=$OKOU_CAPTURE_RUN_ID" \
  -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect \
  --stacktrace --console=plain --max-workers=2
cd "$root"
python3 android/scripts/capture.py collect "$@"
