#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}

core_test_checks=(
  :checks:test :core:action-cards:testDebugUnitTest
  :core:api:test :core:api-artifacts:test
  :core:api-browser:test :core:api-common:test :core:api-composer:test
  :core:api-connectors:test :core:api-mail:test
  :core:api-push:test :core:api-remote-devices:test :core:api-settings:test :core:api-updates:test
  :core:api-workflows:test
  :core:auth:testDebugUnitTest :core:chat:test :core:chat-cache:testDebugUnitTest
  :core:markdown:testDebugUnitTest :core:media:testDebugUnitTest
  :core:network:test :core:push:testDebugUnitTest :core:realtime:testDebugUnitTest
  :core:ui:testDebugUnitTest :core:workspace-cache:testDebugUnitTest
)
# Balanced across three 4-core CI shards by test and Robolectric suite count; heavier modules appear first.
feature_modules_shard_0=(
  artifacts conversation mail browser
)
feature_modules_shard_1=(
  composer connectors settings updates account workspace-selection
)
feature_modules_shard_2=(
  remote-devices workflows chat-list play-updates for-you authenticated-web home-screen
)

feature_test_checks=()
feature_lint_checks=()
for mod in "${feature_modules_shard_0[@]}" "${feature_modules_shard_1[@]}" "${feature_modules_shard_2[@]}"; do
  feature_test_checks+=(":feature:${mod}:testDebugUnitTest")
  feature_lint_checks+=(":feature:${mod}:lintDebug")
done

append_test_tasks() {
  local rerun="$1"
  shift
  local task
  for task in "$@"; do
    gradle_tasks+=("$task")
    if [[ "$rerun" == true ]]; then
      gradle_tasks+=(--rerun)
    fi
  done
}

select_feature_shard_modules() {
  local shard="$1"
  selected_feature_modules=()
  case "$shard" in
    0) selected_feature_modules=("${feature_modules_shard_0[@]}") ;;
    1) selected_feature_modules=("${feature_modules_shard_1[@]}") ;;
    2) selected_feature_modules=("${feature_modules_shard_2[@]}") ;;
    *)
      printf 'Invalid feature test shard: "%s" (expected 0, 1, or 2)\n' "$shard" >&2
      exit 2
      ;;
  esac
}

if [[ ${1:-} == --ci-feature-test-result-dirs ]]; then
  if (( $# != 2 )); then
    printf 'Usage: scripts/check.sh --ci-feature-test-result-dirs <0|1|2>\n' >&2
    exit 2
  fi
  select_feature_shard_modules "$2"
  for mod in "${selected_feature_modules[@]}"; do
    printf 'feature/%s/build/test-results/testDebugUnitTest\n' "$mod"
  done
  exit 0
fi

if [[ ${1:-} == --ci-module-tests ]]; then
  shift
  rerun_tests=false
  if [[ ${1:-} == --rerun-tests ]]; then
    rerun_tests=true
    shift
  fi
  gradle_tasks=(spotlessCheck)
  append_test_tasks "$rerun_tests" "${core_test_checks[@]}"
  exec bash scripts/gradle.sh "${gradle_tasks[@]}" "$@"
fi

if [[ ${1:-} == --ci-feature-tests ]]; then
  shift
  rerun_tests=false
  has_feature_shard=false
  feature_shard=""
  while (( $# > 0 )); do
    case "$1" in
      --rerun-tests)
        rerun_tests=true
        shift
        ;;
      --shard)
        if (( $# < 2 )); then
          printf 'Missing shard index after --shard (expected 0, 1, or 2)\n' >&2
          exit 2
        fi
        has_feature_shard=true
        feature_shard="$2"
        shift 2
        ;;
      *)
        break
        ;;
    esac
  done
  selected_tasks=()
  if [[ "$has_feature_shard" == true ]]; then
    select_feature_shard_modules "$feature_shard"
    for mod in "${selected_feature_modules[@]}"; do
      selected_tasks+=(":feature:${mod}:testDebugUnitTest")
    done
  else
    selected_tasks=("${feature_test_checks[@]}")
  fi
  gradle_tasks=()
  append_test_tasks "$rerun_tests" "${selected_tasks[@]}"
  exec bash scripts/gradle.sh "${gradle_tasks[@]}" "$@"
fi

module_lint=(
  :core:action-cards:lintDebug :core:auth:lintDebug :core:chat-cache:lintDebug
  :core:database:lintDebug :core:markdown:lintDebug
  :core:media:lintDebug :core:push:lintDebug :core:realtime:lintDebug :core:ui:lintDebug
  :core:workspace-cache:lintDebug
  "${feature_lint_checks[@]}"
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

start_python_check scripts/check.test.py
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
start_python_check scripts/check-app-test-sharding.test.py
start_python_check scripts/check-jvm-test-counts.test.py
start_python_check scripts/generate-open-source-licenses.test.py
start_python_check scripts/sync-design-assets.test.py
start_python_check scripts/check-saved-state.py
start_python_check scripts/check-compose-effects.py
start_python_check scripts/check-resources.py
start_python_check scripts/check-module-layers.py
start_python_check scripts/check-app-test-sharding.py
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
exec bash scripts/gradle.sh spotlessCheck "${core_test_checks[@]}" "${feature_test_checks[@]}" :app:testDebugUnitTest "${module_lint[@]}" \
  :app:lintDebug :app:assembleDebug "$@"
