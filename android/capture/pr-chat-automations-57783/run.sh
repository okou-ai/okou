#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" menu.png rules.png queue.png manage.png large-dark.png wide.png
cd android
./gradlew --no-daemon --max-workers=2 --console=plain \
    :core:api-workflows:test :core:realtime:testDebugUnitTest :feature:workflows:testDebugUnitTest
