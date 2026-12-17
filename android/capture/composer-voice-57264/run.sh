#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" direction.png dictating.png transcribed.png fork-recording.png fork-draft.png pending.png confirmed.png fork-open.png fork-hold.png fork-followup.png
