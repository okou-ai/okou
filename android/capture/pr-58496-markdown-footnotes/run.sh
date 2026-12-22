#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# Capture only exercises native Markdown. Build the transport before starting the emulator.
export CARGO_PROFILE_RELEASE_OPT_LEVEL=0
export CARGO_PROFILE_RELEASE_CODEGEN_UNITS=128
export CARGO_BUILD_JOBS=2
(
  cd android
  ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest \
    --configuration-cache --no-daemon \
    "-Pokou.captureScenarioDir=$scenario_dir" \
    -Pokou.captureScenarioAnimationsEnabled=false \
    -Pandroid.testInstrumentationRunnerArguments.class=ai.okou.android.capture.CaptureScenario \
    "-Pandroid.testInstrumentationRunnerArguments.okouCaptureRunId=$OKOU_CAPTURE_RUN_ID" \
    -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect \
    --stacktrace --console=plain
)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" reply.png note.png resumed.png large-dark.png
