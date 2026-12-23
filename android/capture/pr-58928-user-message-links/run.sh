#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" \
  normal-edit.png normal-selected.png normal-sent.png normal-note.png normal-objects.png normal-rtl.png normal-zh.png normal-links.png normal-longpress.png \
  large-edit.png large-selected.png large-sent.png large-note.png large-objects.png large-rtl.png large-zh.png large-links.png large-longpress.png \
  largest-edit.png largest-selected.png largest-sent.png largest-note.png largest-objects.png largest-rtl.png largest-zh.png largest-links.png
