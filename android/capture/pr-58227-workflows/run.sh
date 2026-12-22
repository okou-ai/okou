#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" rejected-cron.png corrected-cron.png confirmed-cron.png lost-response.png confirmed-title.png
