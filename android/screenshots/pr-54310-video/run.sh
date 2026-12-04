#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
fixture=android/app/src/androidTest/assets/pr54310-walkthrough.mp4
portrait=android/app/src/androidTest/assets/pr54310-portrait.mp4
test ! -e "$fixture"
test ! -e "$portrait"
mkdir -p "$(dirname "$fixture")"
trap 'rm -f -- "$fixture" "$portrait"' EXIT
cp "$scenario/walkthrough.mp4" "$fixture"
cp "$scenario/portrait.mp4" "$portrait"
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-chat-video-poster.png 02-attachment-no-poster.png 03-artifact-video-poster.png 04-native-playback.png 05-portrait-playback.png 06-m3-controls-paused.png 07-dark-playback.png 08-audio-controls.png
