#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}

core_test_checks=(
  spotlessCheck :checks:test :core:api:test :core:api-artifacts:test :core:api-banking:test
  :core:api-browser:test :core:api-common:test :core:api-connectors:test :core:api-mail:test
  :core:api-push:test :core:api-remote-devices:test :core:api-settings:test :core:api-workflows:test
  :core:auth:testDebugUnitTest :core:chat:test :core:markdown:testDebugUnitTest :core:media:testDebugUnitTest
  :core:network:test :core:push:testDebugUnitTest :core:realtime:testDebugUnitTest
  :core:ui:testDebugUnitTest
)
feature_test_checks=(
  :feature:artifacts:testDebugUnitTest :feature:banking:testDebugUnitTest
  :feature:browser:testDebugUnitTest :feature:chat-list:testDebugUnitTest :feature:composer:testDebugUnitTest
  :feature:connectors:testDebugUnitTest :feature:conversation:testDebugUnitTest
  :feature:mail:testDebugUnitTest :feature:play-updates:testDebugUnitTest :feature:remote-devices:testDebugUnitTest
  :feature:settings:testDebugUnitTest :feature:updates:testDebugUnitTest
  :feature:workflows:testDebugUnitTest
)
if [[ ${1:-} == --ci-module-tests ]]; then
  shift
  exec bash scripts/gradle.sh "${core_test_checks[@]}" "$@"
fi
if [[ ${1:-} == --ci-feature-tests ]]; then
  shift
  exec bash scripts/gradle.sh "${feature_test_checks[@]}" "$@"
fi

module_lint=(
  :core:auth:lintDebug :core:database:lintDebug :core:markdown:lintDebug :core:media:lintDebug
  :core:push:lintDebug :core:realtime:lintDebug :core:ui:lintDebug :feature:artifacts:lintDebug
  :feature:banking:lintDebug :feature:browser:lintDebug :feature:chat-list:lintDebug :feature:composer:lintDebug
  :feature:connectors:lintDebug :feature:conversation:lintDebug
  :feature:mail:lintDebug :feature:play-updates:lintDebug :feature:remote-devices:lintDebug :feature:settings:lintDebug
  :feature:updates:lintDebug :feature:workflows:lintDebug
)

check_logs=""
checks_running=false
check_pids=()
check_names=()
check_out=()
check_err=()

cleanup_check_logs() {
  if [[ -n "$check_logs" ]]; then
    rm -rf "$check_logs"
    check_logs=""
  fi
}

stop_python_checks() {
  if [[ "$checks_running" != true ]] || (( ${#check_pids[@]} == 0 )); then
    return 0
  fi
  local pid
  for pid in "${check_pids[@]}"; do
    [[ -n "$pid" ]] || continue
    kill "$pid" 2>/dev/null || true
  done
  for pid in "${check_pids[@]}"; do
    [[ -n "$pid" ]] || continue
    wait "$pid" 2>/dev/null || true
  done
  checks_running=false
}

start_python_check() {
  local idx=${#check_pids[@]}
  local out="$check_logs/$idx.out"
  local err="$check_logs/$idx.err"
  check_names+=("$*")
  check_out+=("$out")
  check_err+=("$err")
  python3 "$@" </dev/null >"$out" 2>"$err" &
  check_pids+=("$!")
}

trap 'stop_python_checks; cleanup_check_logs' EXIT
trap 'stop_python_checks; cleanup_check_logs; exit 130' INT
trap 'stop_python_checks; cleanup_check_logs; exit 143' TERM

check_logs=$(mktemp -d)
checks_running=true

start_python_check scripts/gradle.test.py
start_python_check scripts/r2-ci-cache.test.py
start_python_check scripts/node-r2-cache.test.py
start_python_check scripts/release-signing.test.py
start_python_check scripts/release-diagnostics.test.py
start_python_check scripts/check-release-dex.test.py
start_python_check scripts/retrace-release.test.py
start_python_check scripts/version-code.test.py
start_python_check scripts/check-auth-manifest.test.py
start_python_check scripts/capture.test.py
start_python_check scripts/check-saved-state.test.py
start_python_check scripts/check-compose-effects.test.py
start_python_check scripts/check-resources.test.py
start_python_check scripts/check-module-layers.test.py
start_python_check scripts/check-jvm-test-counts.test.py
start_python_check scripts/generate-open-source-licenses.test.py
start_python_check scripts/sync-design-assets.test.py
start_python_check scripts/check-saved-state.py
start_python_check scripts/check-compose-effects.py
start_python_check scripts/check-resources.py
start_python_check scripts/check-module-layers.py
start_python_check ../.github/scripts/checks/android_launcher.py ..

check_status=0
for i in "${!check_pids[@]}"; do
  rc=0
  wait "${check_pids[$i]}" || rc=$?
  check_pids[i]=""
  cat "${check_out[$i]}"
  cat "${check_err[$i]}" >&2
  if (( rc != 0 )); then
    printf 'Check failed (exit %d): python3 %s\n' "$rc" "${check_names[$i]}" >&2
    if (( check_status == 0 )); then
      check_status=$rc
    fi
  fi
done

checks_running=false
cleanup_check_logs
trap - EXIT INT TERM

if (( check_status != 0 )); then
  exit "$check_status"
fi

if [[ ${1:-} == --ci-lint ]]; then
  shift
  exec bash scripts/gradle.sh :app:lintDebug "${module_lint[@]}" "$@"
fi
exec bash scripts/gradle.sh "${core_test_checks[@]}" "${feature_test_checks[@]}" :app:testDebugUnitTest "${module_lint[@]}" \
  :app:lintDebug :app:assembleDebug "$@"
