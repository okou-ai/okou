#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" \
    same-en-picker.png same-en-edit.png same-en-sent.png \
    same-zh-picker.png same-zh-edit.png same-zh-sent.png \
    normal-picker.png normal-edit.png normal-sent.png \
    large-picker.png large-edit.png large-sent.png \
    largest-picker.png largest-edit.png largest-sent.png
