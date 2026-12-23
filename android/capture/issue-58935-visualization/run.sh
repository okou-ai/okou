#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" \
  light-360-editor.png light-360-picker.png light-360-history.png \
  dark-320-150-editor.png dark-320-150-picker.png dark-320-150-history.png \
  light-320-200-editor.png light-320-200-picker.png light-320-200-history.png
