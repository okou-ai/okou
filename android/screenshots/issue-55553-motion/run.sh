#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  phone-share.png phone-image.png phone-instructions.png phone-automations.png \
  phone-zero-scale.png wide-peer.png wide-image-expanded.png
