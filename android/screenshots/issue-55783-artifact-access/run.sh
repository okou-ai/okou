#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  invited.png workspace.png public.png restricted-on-retry.png site-dark.png narrow.png workspace-large.png roles-large.png public-viewer.png invited-zh.png
