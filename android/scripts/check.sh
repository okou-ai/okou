#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}

module_lint=(
  :core:auth:lintDebug :core:database:lintDebug :core:markdown:lintDebug :core:media:lintDebug
  :core:push:lintDebug :core:realtime:lintDebug :core:ui:lintDebug :feature:artifacts:lintDebug
  :feature:banking:lintDebug :feature:browser:lintDebug :feature:connectors:lintDebug
  :feature:mail:lintDebug :feature:remote-devices:lintDebug :feature:settings:lintDebug
  :feature:updates:lintDebug :feature:workflows:lintDebug
)
if [[ ${1:-} == --ci-lint ]]; then
  shift
  exec bash scripts/gradle.sh :app:lintDebug "${module_lint[@]}" "$@"
fi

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
  spotlessCheck :checks:test :core:api:test :core:api-artifacts:test :core:api-banking:test
  :core:api-browser:test :core:api-common:test :core:api-connectors:test :core:api-mail:test
  :core:api-push:test :core:api-remote-devices:test :core:api-settings:test :core:api-workflows:test
  :core:auth:testDebugUnitTest :core:chat:test :core:markdown:testDebugUnitTest :core:media:testDebugUnitTest
  :core:network:test :core:push:testDebugUnitTest :core:realtime:testDebugUnitTest
  :core:ui:testDebugUnitTest :feature:artifacts:testDebugUnitTest :feature:banking:testDebugUnitTest
  :feature:browser:testDebugUnitTest :feature:connectors:testDebugUnitTest
  :feature:mail:testDebugUnitTest :feature:remote-devices:testDebugUnitTest
  :feature:settings:testDebugUnitTest :feature:updates:testDebugUnitTest
  :feature:workflows:testDebugUnitTest
)
if [[ ${1:-} == --ci-build ]]; then
  # Separate CI jobs own app tests, lint and APK assembly.
  shift
else
  checks+=(:app:testDebugUnitTest "${module_lint[@]}" :app:lintDebug :app:assembleDebug)
fi
exec bash scripts/gradle.sh "${checks[@]}" "$@"
