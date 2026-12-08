#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" developer-entry.png switches-light.png switches-dark.png switches-search.png switches-filter.png switches-reset.png switches-large-top.png switches-large-rows.png
