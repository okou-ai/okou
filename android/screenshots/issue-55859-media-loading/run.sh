#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    normal-image.png normal-video.png reduced-image.png reduced-video.png \
    light-large-image.png light-large-video.png dark-large-image.png dark-large-video.png
