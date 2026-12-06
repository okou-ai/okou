#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
TESTS_DIR="${WORKFLOW_SCRIPT_TESTS_DIR:-${SCRIPT_DIR}/tests}"
MANIFEST="${WORKFLOW_SCRIPT_TEST_MANIFEST:-${SCRIPT_DIR}/workflow-script-test-shards.txt}"
SHARD_COUNT="${WORKFLOW_SCRIPT_TEST_SHARD_COUNT:-6}"
JOBS="${WORKFLOW_SCRIPT_TEST_JOBS:-}"

fail() {
  echo "workflow script shard error: $*" >&2
  exit 1
}

if [[ ! "$SHARD_COUNT" =~ ^[1-9][0-9]*$ ]]; then
  fail "invalid shard count: ${SHARD_COUNT}"
fi
if [[ -n "$JOBS" ]]; then
  if [[ ! "$JOBS" =~ ^[1-9][0-9]*$ ]]; then
    fail "invalid jobs: ${JOBS}"
  fi
else
  detected_cpus=1
  if command -v nproc >/dev/null 2>&1; then
    detected_cpus="$(nproc)"
  fi
  if ((detected_cpus > 4)); then
    JOBS=4
  elif ((detected_cpus < 1)); then
    JOBS=1
  else
    JOBS=$detected_cpus
  fi
fi
if [[ ! -d "$TESTS_DIR" ]]; then
  fail "tests directory not found: ${TESTS_DIR}"
fi
if [[ ! -f "$MANIFEST" ]]; then
  fail "shard manifest not found: ${MANIFEST}"
fi

WORK_DIR="$(mktemp -d)"
declare -a worker_pids=()
done_fd_open=0
cleanup() {
  local pid
  for pid in "${worker_pids[@]}"; do
    if [[ -n "$pid" ]]; then
      kill "$pid" 2>/dev/null || true
    fi
  done
  for pid in "${worker_pids[@]}"; do
    if [[ -n "$pid" ]]; then
      wait "$pid" 2>/dev/null || true
    fi
  done
  if ((done_fd_open)); then
    exec 9>&- 2>/dev/null || true
  fi
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
ACTUAL_TESTS="${WORK_DIR}/actual-tests"
MANIFEST_TESTS="${WORK_DIR}/manifest-tests"
NORMALIZED_MANIFEST="${WORK_DIR}/manifest"

find "$TESTS_DIR" -maxdepth 1 -type f -name '*.sh' -printf '%f\n' > "$ACTUAL_TESTS"
# Native suites keep their actual owners while retaining the existing shards.
# An explicit CI test-directory override selects only that isolated fixture.
if [[ -z "${WORKFLOW_SCRIPT_TESTS_DIR:-}" ]]; then
  (
    cd "$REPO_ROOT"
    find crates/runner/tests/behavior/tests \
      crates/sandbox-firecracker/tests/native/tests \
      crates/nbd-cow/tests/infrastructure \
      crates/kerberos-worker/tests/infrastructure \
      -maxdepth 1 -type f -name '*.sh' -print
  ) >> "$ACTUAL_TESTS"
fi
LC_ALL=C sort -o "$ACTUAL_TESTS" "$ACTUAL_TESTS"

line_number=0
while read -r shard test_script extra; do
  line_number=$((line_number + 1))
  if [[ -z "${shard:-}" && -z "${test_script:-}" && -z "${extra:-}" ]]; then
    continue
  fi
  if [[ "${shard:-}" == \#* ]]; then
    continue
  fi
  if [[ -n "${extra:-}" ]]; then
    fail "manifest line ${line_number} must contain exactly a shard and test path"
  fi
  if [[ ! "${shard:-}" =~ ^[1-9][0-9]*$ ]] || ((shard > SHARD_COUNT)); then
    fail "manifest line ${line_number} has invalid shard: ${shard:-<empty>}"
  fi
  if [[ -z "${test_script:-}" || "$test_script" != *-test.sh ]]; then
    fail "manifest line ${line_number} has invalid test path: ${test_script:-<empty>}"
  fi
  case "$test_script" in
    */*)
      [[ -z "${WORKFLOW_SCRIPT_TESTS_DIR:-}" ]] || fail "native paths cannot use a CI test-directory override"
      # Only a direct file under an owned root is accepted; no traversal/nesting.
      native_directory=${test_script%/*}
      case "$native_directory" in
        crates/runner/tests/behavior/tests | \
        crates/sandbox-firecracker/tests/native/tests | \
        crates/nbd-cow/tests/infrastructure | \
        crates/kerberos-worker/tests/infrastructure) ;;
        *) fail "manifest line ${line_number} has invalid native test path: ${test_script}" ;;
      esac
      ;;
  esac
  printf '%s %s\n' "$shard" "$test_script" >> "$NORMALIZED_MANIFEST"
  printf '%s\n' "$test_script" >> "$MANIFEST_TESTS"
done < "$MANIFEST"

if [[ ! -s "$NORMALIZED_MANIFEST" ]]; then
  fail "shard manifest is empty"
fi

duplicates="$(LC_ALL=C sort "$MANIFEST_TESTS" | uniq -d)"
if [[ -n "$duplicates" ]]; then
  fail "tests assigned more than once: $(tr '\n' ' ' <<< "$duplicates")"
fi

LC_ALL=C sort -o "$MANIFEST_TESTS" "$MANIFEST_TESTS"
missing="$(comm -23 "$ACTUAL_TESTS" "$MANIFEST_TESTS")"
unknown="$(comm -13 "$ACTUAL_TESTS" "$MANIFEST_TESTS")"
if [[ -n "$missing" ]]; then
  fail "tests missing from manifest: $(tr '\n' ' ' <<< "$missing")"
fi
if [[ -n "$unknown" ]]; then
  fail "unknown tests in manifest: $(tr '\n' ' ' <<< "$unknown")"
fi

for ((shard = 1; shard <= SHARD_COUNT; shard++)); do
  if ! awk -v shard="$shard" '$1 == shard { found = 1 } END { exit !found }' "$NORMALIZED_MANIFEST"; then
    fail "shard ${shard} has no tests"
  fi
done

if [[ "${1:-}" == "--validate-only" ]]; then
  if (($# != 1)); then
    fail "usage: $0 --validate-only | <shard>"
  fi
  echo "workflow script shard manifest: ok"
  exit 0
fi

if (($# != 1)) || [[ ! "$1" =~ ^[1-9][0-9]*$ ]] || (($1 > SHARD_COUNT)); then
  fail "usage: $0 --validate-only | <shard 1-${SHARD_COUNT}>"
fi

requested_shard=$1

# Reuse an already-installed rustup toolchain so workflow script tests that
# invoke cargo in fixture directories never trigger internet toolchain downloads.
if [[ -z "${RUSTUP_TOOLCHAIN:-}" ]] && command -v rustup >/dev/null 2>&1; then
  installed_toolchain="$(
    rustup toolchain list 2>/dev/null | awk '
      /no installed/ || NF == 0 { next }
      /\([^)]*default[^)]*\)/ { preferred = $1; exit }
      !fallback { fallback = $1 }
      END { if (preferred != "") print preferred; else if (fallback != "") print fallback }
    '
  )"
  if [[ -n "$installed_toolchain" ]]; then
    export RUSTUP_TOOLCHAIN="$installed_toolchain"
  fi
fi

declare -a shard_tests=()
while read -r shard test_script; do
  if ((shard == requested_shard)); then
    shard_tests+=("$test_script")
  fi
done < "$NORMALIZED_MANIFEST"

shard_started_ns="$(date +%s%N)"
total_tests=${#shard_tests[@]}

if ((JOBS == 1 || total_tests <= 1)); then
  for test_script in "${shard_tests[@]}"; do
    echo "::group::${test_script}"
    test_started_ns="$(date +%s%N)"
    if [[ "$test_script" == crates/* ]]; then
      seq_path="${REPO_ROOT}/${test_script}"
    else
      seq_path="${TESTS_DIR}/${test_script}"
    fi
    # Restore SIGINT/SIGQUIT to SIG_DFL before exec so sequential background
    # execution behaves identically to foreground execution while allowing
    # immediate SIGTERM interruption of wait.
    python3 -c 'import os, signal, sys; signal.signal(signal.SIGINT, signal.SIG_DFL); signal.signal(signal.SIGQUIT, signal.SIG_DFL); os.execvp(sys.argv[1], sys.argv[1:])' \
      bash "$seq_path" &
    seq_pid=$!
    worker_pids=("$seq_pid")
    set +e
    wait "$seq_pid"
    test_status=$?
    set -e
    worker_pids=()
    test_elapsed_ms=$((( $(date +%s%N) - test_started_ns ) / 1000000))
    echo "::notice title=Workflow script timing::${test_script}: ${test_elapsed_ms} ms"
    echo "::endgroup::"

    if ((test_status != 0)); then
      exit "$test_status"
    fi
  done
else
  # Cap nested internal parallelism inside heavy suites while sibling shard
  # tests run concurrently so 4-vCPU runners stay fast without thrashing.
  if [[ -z "${WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS:-}" ]]; then
    export WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS=2
  fi

  done_fifo="${WORK_DIR}/done.fifo"
  mkfifo "$done_fifo"
  exec 9<>"$done_fifo"
  rm -f "$done_fifo"
  done_fd_open=1

  launch_worker() {
    local worker_idx=$1
    local worker_script=$2
    local worker_dir="${WORK_DIR}/job-${worker_idx}"
    local worker_path
    if [[ "$worker_script" == crates/* ]]; then
      worker_path="${REPO_ROOT}/${worker_script}"
    else
      worker_path="${TESTS_DIR}/${worker_script}"
    fi
    mkdir -p "$worker_dir"
    (
      worker_slot="$worker_idx"
      worker_status_file="${worker_dir}/status"
      worker_ms_file="${worker_dir}/ms"
      worker_started_ns="$(date +%s%N)"
      worker_child_pid=""
      printf '1\n' > "$worker_status_file"
      printf '0\n' > "$worker_ms_file"
      # shellcheck disable=SC2329 # Invoked indirectly by trap EXIT.
      notify_done() {
        printf '%s\n' "$worker_slot" >&9 2>/dev/null || true
      }
      # shellcheck disable=SC2329 # Invoked indirectly by trap TERM INT.
      forward_signal() {
        if [[ -n "$worker_child_pid" ]]; then
          kill -TERM "$worker_child_pid" 2>/dev/null || true
          wait "$worker_child_pid" 2>/dev/null || true
        fi
        exit 143
      }
      trap notify_done EXIT
      trap forward_signal TERM INT
      set +e
      # Non-interactive background jobs (`&`) inherit SIG_IGN for SIGINT and
      # SIGQUIT under POSIX, preventing child bash scripts from trapping INT.
      # Restore SIG_DFL before exec so cancellation tests behave identically
      # to foreground execution, and close the internal completion FD (9).
      python3 -c 'import os, signal, sys; signal.signal(signal.SIGINT, signal.SIG_DFL); signal.signal(signal.SIGQUIT, signal.SIG_DFL); os.execvp(sys.argv[1], sys.argv[1:])' \
        bash "$worker_path" 9>&- &
      worker_child_pid=$!
      wait "$worker_child_pid"
      worker_status=$?
      worker_child_pid=""
      set -e
      worker_elapsed_ms=$((( $(date +%s%N) - worker_started_ns ) / 1000000))
      printf '%s\n' "$worker_elapsed_ms" > "$worker_ms_file"
      printf '%s\n' "$worker_status" > "$worker_status_file"
    ) >"${worker_dir}/output" 2>&1 &
    worker_pids[worker_idx]=$!
  }

  next_idx=0
  active_jobs=0
  first_failure_status=0

  while ((next_idx < total_tests && active_jobs < JOBS)); do
    launch_worker "$next_idx" "${shard_tests[next_idx]}"
    next_idx=$((next_idx + 1))
    active_jobs=$((active_jobs + 1))
  done

  while ((active_jobs > 0)); do
    IFS= read -r completed_idx <&9
    active_jobs=$((active_jobs - 1))
    completed_pid="${worker_pids[completed_idx]:-}"
    worker_pids[completed_idx]=""
    if [[ -n "$completed_pid" ]]; then
      wait "$completed_pid" 2>/dev/null || true
    fi

    completed_script="${shard_tests[completed_idx]}"
    completed_dir="${WORK_DIR}/job-${completed_idx}"
    completed_ms="$(<"${completed_dir}/ms")"
    completed_status="$(<"${completed_dir}/status")"

    echo "::group::${completed_script}"
    cat "${completed_dir}/output"
    echo "::notice title=Workflow script timing::${completed_script}: ${completed_ms} ms"
    echo "::endgroup::"

    if ((completed_status != 0 && first_failure_status == 0)); then
      first_failure_status=$completed_status
    fi

    if ((first_failure_status == 0 && next_idx < total_tests)); then
      launch_worker "$next_idx" "${shard_tests[next_idx]}"
      next_idx=$((next_idx + 1))
      active_jobs=$((active_jobs + 1))
    fi
  done

  if ((first_failure_status != 0)); then
    exit "$first_failure_status"
  fi
fi

shard_elapsed_ms=$((( $(date +%s%N) - shard_started_ns ) / 1000000))
echo "Workflow script shard ${requested_shard}/${SHARD_COUNT}: ${shard_elapsed_ms} ms"
