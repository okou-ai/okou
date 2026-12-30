#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" compact.png followup.mp4 open.png accepted.png narrow.png typing.mp4 late.mp4 key-focus.png key-accepted.png bulk.mp4 resume.mp4
