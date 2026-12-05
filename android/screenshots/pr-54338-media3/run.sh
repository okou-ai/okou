#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  chat-video-tiles-light.png \
  video-viewer-landscape-light.png \
  video-viewer-portrait-light.png \
  audio-preview-light.png \
  chat-video-tiles-dark.png \
  video-viewer-landscape-dark.png
