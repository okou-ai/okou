#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" weekly-edited.png weekly-refreshed.png weekly-reverted.png interval-default.png interval-confirmed.png
