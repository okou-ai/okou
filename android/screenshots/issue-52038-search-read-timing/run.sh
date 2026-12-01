#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" partial-reading-phone.png partial-reading-wide.png cold-reading-phone.png cold-reading-wide.png
