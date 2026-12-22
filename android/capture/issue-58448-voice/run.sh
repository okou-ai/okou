#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# Build the four native libraries before the device test deadline starts.
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}
(cd android && ./gradlew :app:buildDebugNode --no-daemon --console=plain)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" dark.png playing.png paused.png light.png large.png large-dark.png
