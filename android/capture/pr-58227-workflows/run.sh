#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" directory.png import.png import-expired.png files.png instructions-refreshed.png delete-file.png attachment.png file-matched.png file-copy.png sharing.png delete-workflow.png rules.png delete-automation.png frequency.png interval.png interval-initial.png interval-equal.png interval-refreshed.png daily-refreshed.png interval-restored.png cron-refreshed.png cron-equivalent.png interval-confirmed.png gmail-refreshed.png once.png gmail.png filters.png
