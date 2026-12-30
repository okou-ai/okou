#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" original.png skills.png

# Retain this same debug app and test bundle for a physical-device run.
mkdir -p "$OKOU_CAPTURE_OUTPUT_DIR/device"
cp android/app/build/outputs/apk/debug/app-debug.apk "$OKOU_CAPTURE_OUTPUT_DIR/device/"
cp android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk "$OKOU_CAPTURE_OUTPUT_DIR/device/"
