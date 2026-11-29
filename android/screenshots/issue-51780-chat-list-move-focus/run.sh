#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" direct-move-dark.png picker-light.png picker-move-light.png compact-move-light.png filtered-move-light.png
