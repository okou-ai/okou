#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  image-fit-phone.png image-fit-wide.png image-fit-expanded.png \
  image-loading-light.png image-loading-dark-static.png image-failure.png \
  image-access-unavailable.png image-original-unavailable.png \
  document-loading.png document-ready.png document-embedded-image.png file-unsupported.png \
  website-covered-wide.png website-coverless-wide.png presentation-wide.png \
  video-preview.png audio-preview.png
