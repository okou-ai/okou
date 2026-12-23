#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# Use the offline iOS gallery's wide cover, alongside the native Android workspace designs.
mkdir -p android/app/src/androidTest/assets
cp ios/Okou/Resources/Assets.xcassets/ForYouCover.imageset/cover.jpg android/app/src/androidTest/assets/gallery-train.jpg
bash android/scripts/run-capture-scenario.sh "$scenario_dir" gallery.mp4
