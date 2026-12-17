#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}
python3 scripts/gradle.test.py
python3 scripts/release-signing.test.py
python3 scripts/release-diagnostics.test.py
python3 scripts/retrace-release.test.py
python3 scripts/version-code.test.py
python3 scripts/check-auth-manifest.test.py
python3 scripts/capture.test.py
python3 scripts/check-saved-state.test.py
python3 scripts/check-compose-effects.test.py
python3 scripts/check-module-layers.test.py
python3 scripts/check-jvm-test-counts.test.py
python3 scripts/generate-open-source-licenses.test.py
python3 scripts/check-saved-state.py
python3 scripts/check-compose-effects.py
python3 scripts/check-module-layers.py
python3 ../.github/scripts/checks/android_launcher.py ..

checks=(
  spotlessCheck :checks:test :core:api:test :core:auth:testDebugUnitTest
  :core:markdown:testDebugUnitTest :core:media:testDebugUnitTest :core:push:testDebugUnitTest
  :core:ui:testDebugUnitTest :feature:connectors:testDebugUnitTest :feature:settings:testDebugUnitTest
  :app:testDebugUnitTest
  :core:auth:lintDebug :core:database:lintDebug :core:markdown:lintDebug :core:media:lintDebug
  :core:push:lintDebug :core:ui:lintDebug :feature:connectors:lintDebug :feature:settings:lintDebug
)
if [[ ${1:-} == --app-lint-first ]]; then
  # Let Gradle schedule the app's dependencies alongside independent project checks.
  shift
  checks=(:app:lintDebug "${checks[@]}")
else
  checks+=(:app:lintDebug)
fi
bash scripts/gradle.sh "${checks[@]}" :app:assembleDebug "$@"
