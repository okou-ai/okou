#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" normal-choices.png normal-filtered.png normal-edit.png normal-sent.png normal-note.png normal-long.png normal-zh.png large-choices.png large-scrolled.png large-edit.png large-sent.png large-note.png large-long.png large-zh.png largest-choices.png largest-scrolled.png largest-edit.png largest-sent.png largest-note.png largest-note-top.png largest-long.png largest-zh.png
