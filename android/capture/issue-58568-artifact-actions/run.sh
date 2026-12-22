#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# Use the normal managed runner with a Gradle init script scoped to this invocation.
images=(directory.png actions.png delete.png favorites.png dark.png narrow.png wide-preview.png wide-menu.png)
scenario_dir=$(python3 android/scripts/capture.py validate "$scenario_dir" "${images[@]}")
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}
: "${OKOU_CAPTURE_RUN_ID:?Invoke the recipe through capture.py run}"
(
  cd android
  python3 scripts/run-native-tests.py "$OKOU_CAPTURE_OUTPUT_DIR/logcat" -- \
    ./gradlew --init-script "$scenario_dir/emulator.gradle" \
    :app:pixel2Api35Setup :app:assembleDebug :app:pixel2Api35DebugAndroidTest \
    --configuration-cache --no-daemon \
    "-Pokou.captureScenarioDir=$scenario_dir" \
    -Pokou.captureScenarioAnimationsEnabled=false \
    -Pandroid.testInstrumentationRunnerArguments.class=ai.okou.android.capture.CaptureScenario \
    "-Pandroid.testInstrumentationRunnerArguments.okouCaptureRunId=$OKOU_CAPTURE_RUN_ID" \
    -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect \
    --stacktrace --console=plain
)
python3 android/scripts/capture.py collect "${images[@]}"
