#!/usr/bin/env bash
# Called by a PR recipe: <scenario directory> <required image.png or clip.mp4> [...].
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
cd "$root"
scenario=$(python3 android/scripts/screenshots.py validate "$@")
shift
record_video=false
for capture in "$@"; do
  if [[ "$capture" == *.mp4 ]]; then record_video=true; fi
done
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}
: "${OKOU_SCREENSHOT_RUN:?Invoke the recipe through screenshots.py run}"
cd android
# Configuration cache lets Gradle prepare the managed device alongside APK tasks.
python3 scripts/run-native-tests.py build/reports/instrumentation/logcat -- \
  ./gradlew :app:pixel2Api35Setup :app:assembleDebug :app:pixel2Api35DebugAndroidTest \
  --configuration-cache --no-daemon \
  "-Pokou.screenshotScenarioDir=$scenario" \
  "-Pokou.recordVideo=$record_video" \
  -Pandroid.testInstrumentationRunnerArguments.class=ai.okou.android.screenshots.ScreenshotScenario \
  "-Pandroid.testInstrumentationRunnerArguments.okouScreenshotRun=$OKOU_SCREENSHOT_RUN" \
  -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect \
  --stacktrace --console=plain --max-workers=2
cd "$root"
python3 android/scripts/screenshots.py collect "$@"
