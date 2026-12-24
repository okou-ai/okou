#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" \
  normal-loading.png normal-picker.png normal-composing.png normal-edit.png normal-sent.png normal-note.png \
  large-loading.png large-picker.png large-composing.png large-edit.png large-sent.png large-note.png \
  largest-loading.png largest-picker.png largest-composing.png largest-scrolled.png largest-edit.png largest-sent.png largest-note.png
