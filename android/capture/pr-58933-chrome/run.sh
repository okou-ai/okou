#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" regular-picker.png regular-editor.png regular-sent.png large-picker.png large-editor.png large-sent.png
