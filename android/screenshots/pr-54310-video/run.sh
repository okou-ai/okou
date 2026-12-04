#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
fixture=android/app/src/androidTest/assets/pr54310-walkthrough.mp4
test ! -e "$fixture"
mkdir -p "$(dirname "$fixture")"
trap 'rm -f -- "$fixture"' EXIT
cp "$scenario/walkthrough.mp4" "$fixture"
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-chat-video-poster.png 02-attachment-no-poster.png 03-artifact-video-poster.png 04-native-playback.png
