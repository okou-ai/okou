#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" menu.png photo.png capture.png location.png staged.png pinned.png partial.png damaged.png animated.png photo-zh.png location-zh.png large.png wide.png
