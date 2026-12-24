#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" \
  normal-before.png \
  normal-options.png \
  normal-pending.png \
  normal-picker.png \
  normal-scrolled.png \
  normal-return.png \
  normal-settings.png \
  normal-rejected.png \
  normal-edit.png \
  normal-selected.png \
  normal-sent.png \
  large-options.png \
  large-picker.png \
  large-settings.png \
  large-edit.png \
  large-selected.png \
  large-sent.png \
  largest-cancel.png \
  largest-options.png \
  largest-picker.png \
  largest-settings.png \
  largest-rejected.png \
  largest-edit.png \
  largest-selected.png \
  largest-sent.png
