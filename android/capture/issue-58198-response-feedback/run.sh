#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" opening.mp4 cold-wait.png cold-ready.png warm-wait.png warm-ready.png dark-wait.png dark-ready.png failed.png
