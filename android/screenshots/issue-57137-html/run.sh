#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" light.png dragging.png released.png scrolled1.png returned1.png scrolled2.png returned2.png dark.png
