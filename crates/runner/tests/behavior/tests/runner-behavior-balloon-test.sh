#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../../.." && pwd)"
worker=${1:-"$repo_root/crates/runner/tests/behavior/runner-behavior-balloon-remote.sh"}
fixture_root=$(mktemp -d)
case_pids=()
case_logs=()
cleanup() {
  local pid_file pid
  if (( ${#case_pids[@]} > 0 )); then
    kill "${case_pids[@]}" 2>/dev/null || true
    wait "${case_pids[@]}" 2>/dev/null || true
  fi
  # A worker-cleanup regression must fail the assertion without leaving its
  # controlled peers running after this test exits.
  for pid_file in "$fixture_root"/*/allocator-pid "$fixture_root"/*/submit-pid-*; do
    [ -f "$pid_file" ] || continue
    pid=$(<"$pid_file")
    kill "$pid" 2>/dev/null || true
  done
  rm -rf "$fixture_root"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -p "$fixture_root/bin"

# Exercise the complete worker with controlled external Runner/Firecracker
# responses. Native CI still owns the real allocation and host-backing proof.
# Keep the mock sudo wrapper in POSIX sh so polling loops do not spawn a
# Python interpreter per sudo/jq call under CI shard contention, and publish
# status.json atomically so concurrent jq reads never observe a partial write.
cat >"$fixture_root/bin/sudo" <<'SH'
#!/bin/sh
set -eu

root="$BALLOON_CASE_DIR"
scenario="$BALLOON_SCENARIO"

increment() {
  path="$root/$1"
  value=0
  if [ -f "$path" ]; then
    IFS= read -r value <"$path"
  fi
  value=$((value + 1))
  printf '%s\n' "$value" >"$path"
  printf '%s\n' "$value"
}

phase() {
  IFS= read -r turn <"$root/turn"
  if [ -f "$root/finish-$turn" ]; then
    printf 'parked\n'
  elif [ "$turn" -eq 2 ]; then
    printf 'reuse\n'
  elif [ -f "$root/released" ]; then
    printf 'released\n'
  elif [ -f "$root/allocated" ]; then
    printf 'held\n'
  else
    printf 'initial\n'
  fi
}

write_status() {
  idle=$1
  target="$root/runner/runners/test-balloon/status.json"
  tmp="${target}.tmp.$$"
  if [ "$idle" = "idle" ]; then
    printf '{"active_runs":[],"idle_sandboxes":[{"sandbox_id":"sandbox","phase":"running"}]}' >"$tmp"
  else
    printf '{"active_runs":[{"sandbox_id":"sandbox","phase":"running"}],"idle_sandboxes":[]}' >"$tmp"
  fi
  mv "$tmp" "$target"
}

case "${1:-}" in
  */runner)
    case "${2:-} ${3:-}" in
      "service stop")
        increment stops >/dev/null
        ;;
      "service start")
        ;;
      "local submit")
        turn=$(increment turn)
        printf '%s' "$$" >"$root/submit-pid-$turn"
        write_status active
        while [ ! -f "$root/finish-$turn" ]; do
          /bin/sleep 0.01
        done
        write_status idle
        ;;
      exec\ *)
        while [ "$#" -gt 0 ] && [ "$1" != "--" ]; do
          shift
        done
        shift
        case "${1:-}" in
          python3)
            printf '%s' "$$" >"$root/allocator-pid"
            : >"$root/allocated"
            if [ "$scenario" = "allocator-early-exit" ]; then
              exit 42
            fi
            if [ "$scenario" != "allocator-not-ready" ]; then
              : >"$root/ready"
            fi
            while [ ! -f "$root/released" ]; do
              /bin/sleep 0.01
            done
            if [ "$scenario" = "allocator-failure" ]; then
              exit 42
            fi
            ;;
          test)
            if [ "${2:-}" = "-f" ]; then
              [ -f "$root/ready" ]
              exit $?
            fi
            printf 'unexpected Guest command: %s\n' "$*" >&2
            exit 1
            ;;
          touch)
            case "${2:-}" in
              /tmp/balloon-alloc-release)
                : >"$root/released"
                ;;
              /tmp/balloon-test-finish)
                IFS= read -r turn <"$root/turn"
                : >"$root/finish-$turn"
                ;;
              *)
                printf 'unexpected Guest command: %s\n' "$*" >&2
                exit 1
                ;;
            esac
            ;;
          *)
            printf 'unexpected Guest command: %s\n' "$*" >&2
            exit 1
            ;;
        esac
        ;;
      *)
        printf 'unexpected Runner command: %s\n' "$*" >&2
        exit 1
        ;;
    esac
    ;;
  ps)
    printf '999 firecracker --api-sock %s/sock/sandbox/api.sock\n' "$root"
    ;;
  curl)
    current=$(phase)
    last_arg=""
    for arg in "$@"; do
      last_arg=$arg
    done
    case "$last_arg" in
      */balloon/statistics)
        sample=$(increment "samples-$current")
        target=0
        actual=0
        if [ "$scenario" = "${current}-statistics-failure" ]; then
          exit 42
        fi
        if [ "$current" = "initial" ] || [ "$current" = "reuse" ]; then
          if [ "$scenario" = "${current}-late-convergence" ] && [ "$sample" -eq 2 ]; then
            actual=8
          fi
          if [ "$scenario" = "${current}-nonconvergence" ] && [ "$sample" -ge 2 ]; then
            actual=8
          fi
          if [ "$scenario" = "${current}-target" ] && [ "$sample" -eq 2 ]; then
            target=1
          fi
        fi
        if [ "$scenario" = "${current}-target" ] && [ "$current" != "initial" ] && [ "$current" != "reuse" ]; then
          target=1
        fi
        if [ "$scenario" = "${current}-actual" ]; then
          actual=1
        fi
        if [ "$scenario" = "held-after-rss" ] && [ "$current" = "held" ] && [ -f "$root/baseline-read" ]; then
          actual=1
        fi
        printf '{"target_pages": %d, "actual_pages": %d}\n' "$target" "$actual"
        ;;
      */balloon)
        printf '{"free_page_reporting":true,"deflate_on_oom":true}\n'
        ;;
      http://localhost/)
        printf '{"state":"Paused"}\n'
        ;;
      *)
        printf 'unexpected API request: %s\n' "$*" >&2
        exit 1
        ;;
    esac
    ;;
  awk)
    current=$(phase)
    case "$current" in
      held)
        : >"$root/baseline-read"
        printf '%d\n' $((640 * 1024))
        ;;
      released)
        sample=$(increment rss-released)
        if [ "$scenario" = "reporting-no-return" ] || [ "$sample" -eq 1 ]; then
          printf '%d\n' $((640 * 1024))
        else
          printf '%d\n' $((300 * 1024))
        fi
        ;;
      parked)
        printf '%d\n' $((300 * 1024))
        ;;
      *)
        printf 'unexpected RSS phase: %s\n' "$current" >&2
        exit 1
        ;;
    esac
    ;;
  jq)
    shift
    exec jq "$@"
    ;;
  *)
    printf 'unexpected sudo command: %s\n' "$*" >&2
    exit 1
    ;;
esac
SH
chmod +x "$fixture_root/bin/sudo"

# Advance the worker's polling clock instead of waiting through observation
# windows. Mock process peers use real bounded synchronization independently.
cat >"$fixture_root/clock.bash" <<'BASH'
sleep() {
  SECONDS=$((SECONDS + $1))
  /bin/sleep 0.01
}
BASH

run_case() {
  local scenario=$1 expected_status=$2 expected_message=$3
  local case_dir="$fixture_root/$scenario" status=0 source
  mkdir -p "$case_dir/runner/runners/test-balloon" "$case_dir/sock/sandbox"
  BALLOON_CASE_DIR="$case_dir" python3 - <<'PYTHON'
import os
import pathlib
import socket

root = pathlib.Path(os.environ["BALLOON_CASE_DIR"])
(root / "runner/runners/test-balloon/status.json").write_text(
    '{"active_runs":[],"idle_sandboxes":[]}'
)
sock = socket.socket(socket.AF_UNIX)
sock.bind(str(root / "sock/sandbox/control.sock"))
sock.close()
PYTHON
  source=$(<"$worker")
  source=${source//\/var\/lib\/vm0-runner/"$case_dir/runner"}
  source=${source//\/run\/vm0\/sock/"$case_dir/sock"}
  env PATH="$fixture_root/bin:$PATH" BASH_ENV="$fixture_root/clock.bash" \
    BALLOON_CASE_DIR="$case_dir" BALLOON_SCENARIO="$scenario" \
    timeout 15 bash -c "$source" -- "$fixture_root/bin" test \
    >"$case_dir/output" 2>&1 || status=$?
  if [ "$status" -ne "$expected_status" ] \
    || ! grep -Fq "$expected_message" "$case_dir/output"; then
    cat "$case_dir/output" >&2
    echo "FAIL: $scenario expected status $expected_status ($expected_message), got $status" >&2
    exit 1
  fi
  # The worker must stop its service and physically join both owned peers on
  # success or failure, including allocator/readiness/reporting failures.
  BALLOON_CASE_DIR="$case_dir" python3 - <<'PYTHON'
import os
import pathlib

root = pathlib.Path(os.environ["BALLOON_CASE_DIR"])
assert int((root / "stops").read_text()) >= 2, "service was not stopped"
for path in root.glob("*-pid*"):
    try:
        os.kill(int(path.read_text()), 0)
    except ProcessLookupError:
        continue
    raise AssertionError(f"owned process survived worker exit: {path.name}")
PYTHON
  echo "PASS: $scenario"
}

resolve_internal_jobs() {
  local jobs="${WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS:-}"
  if [[ "$jobs" =~ ^[1-9][0-9]*$ ]]; then
    printf '%s\n' "$jobs"
    return
  fi
  local cpus=1
  if command -v nproc >/dev/null 2>&1; then
    cpus="$(nproc)"
  fi
  if (( cpus > 4 )); then
    cpus=4
  elif (( cpus < 1 )); then
    cpus=1
  fi
  printf '%s\n' "$cpus"
}

max_jobs="$(resolve_internal_jobs)"

drain_oldest_case() {
  local pid="${case_pids[0]}"
  local log="${case_logs[0]}"
  case_pids=("${case_pids[@]:1}")
  case_logs=("${case_logs[@]:1}")
  if ! wait "$pid"; then
    cat "$log" >&2
    exit 1
  fi
  cat "$log"
}

queue_case() {
  local scenario=$1
  local log_file="$fixture_root/${scenario}.worker.log"
  run_case "$@" >"$log_file" 2>&1 &
  case_pids+=("$!")
  case_logs+=("$log_file")
  if (( ${#case_pids[@]} >= max_jobs )); then
    drain_oldest_case
  fi
}

queue_case success 0 '=== Balloon test passed ==='
queue_case initial-late-convergence 0 '=== Balloon test passed ==='
queue_case initial-nonconvergence 1 'active balloon pages did not converge'
queue_case initial-target 1 'active balloon target changed'
queue_case reuse-nonconvergence 1 'active balloon pages did not converge'
queue_case held-actual 1 'active capacity changed'
queue_case held-statistics-failure 1 'balloon statistics unavailable'
queue_case held-after-rss 1 'active capacity changed'
queue_case released-target 1 'runtime reclamation used inflation'
queue_case released-actual 1 'runtime reclamation used inflation'
queue_case allocator-early-exit 1 'allocator exited before readiness'
queue_case allocator-not-ready 1 'allocator did not become ready'
queue_case allocator-failure 1 'bounded allocation failed'
queue_case reporting-no-return 1 'free-page reporting did not return backing'

while (( ${#case_pids[@]} > 0 )); do
  drain_oldest_case
done

echo 'runner-behavior-balloon-test: ok'
