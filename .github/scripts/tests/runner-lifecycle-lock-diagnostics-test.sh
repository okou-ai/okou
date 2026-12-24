#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
lock_script="${repo_root}/.github/scripts/runner/with-runner-lifecycle-lock.sh"
tmp_dir=$(mktemp -d)
test_owner_pid=$$
owner_pid=""
declare -a burst_pids=()
cleanup() {
  if [ "$BASHPID" != "$test_owner_pid" ]; then
    trap - EXIT
    return 0
  fi
  local pid
  if [ -n "$owner_pid" ]; then
    kill "$owner_pid" 2>/dev/null || true
    wait "$owner_pid" 2>/dev/null || true
  fi
  for pid in "${burst_pids[@]}"; do
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  done
  rm -rf "$tmp_dir"
}
trap cleanup EXIT

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

mkdir -p "${tmp_dir}/bin"
cat >"${tmp_dir}/bin/ssh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

if [ "$1" = -n ]; then
  shift
  printf '%s %s\n' "$1" "$2" >>"${MOCK_ROOT}/queries"
  if [ "$MOCK_MODE" = receipt-unreachable ] ||
    { [ "$MOCK_MODE" = receipt-reset ] && [ "$(wc -l <"${MOCK_ROOT}/queries")" -eq 1 ]; }; then
    exit 255
  fi
  query=${2#sudo }
  query=${query//"/run/vm0-runner-lifecycle-receipts"/"${MOCK_ROOT}/receipts"}
  flock --exclusive --nonblock "${MOCK_ROOT}/holder.lock" true
  exec sh -c "$query"
fi

host=${1#*@}
if [ "$MOCK_MODE" = acquire-error ] ||
  { [ "$MOCK_MODE" = acquire-error-second-host ] && [ "$host" = metal-b.example.test ]; }; then
  printf '%09000d\n' 0 >&2
  printf '::error::CF_ACCESS_CLIENT_SECRET=test-secret Authorization: Bearer test-bearer\n' >&2
  exit 255
fi

# Keep the actual remote holder and real flock; replace only the external SSH
# transport, remote privilege escalation and host-local filesystem location.
local_command=${2#sudo }
local_command=${local_command//"/var/lock/vm0-runner-lifecycle-${JOB_REF}.lock"/"${MOCK_ROOT}/holder.lock"}
local_command=${local_command//"/run/vm0-runner-lifecycle-receipts"/"${MOCK_ROOT}/receipts"}
case "$MOCK_MODE" in
  release-error)
    bash -c "$local_command"
    exit 255
    ;;
  lost-release-ack|wrong-receipt|receipt-reset|receipt-unreachable)
    bash -c "$local_command" 2>"${MOCK_ROOT}/remote.err"
    if [ "$MOCK_MODE" = wrong-receipt ]; then
      printf '%s\n' 'a different lifecycle operation' >"${MOCK_ROOT}/receipts/${JOB_REF}"
    fi
    exit 255
    ;;
  lost-release-request)
    sed '/^VM0_RUNNER_LIFECYCLE_LOCK_RELEASE$/d' | bash -c "$local_command"
    exit 255
    ;;
  missing-confirmation)
    bash -c "$local_command" 2>"${MOCK_ROOT}/remote.err"
    sed '/^VM0_RUNNER_LIFECYCLE_LOCK_RELEASED$/d; /^VM0_RUNNER_LIFECYCLE_LOCK_RELEASED_AFTER_REQUEST$/d' "${MOCK_ROOT}/remote.err" >&2
    ;;
  receipt-write-error)
    touch "${MOCK_ROOT}/receipts"
    exec sh -c "$local_command"
    ;;
  early-eof)
    # End the remote input only after the protected command has started. The
    # holder genuinely releases its flock and exits zero, but ownership is lost.
    mkfifo "${MOCK_ROOT}/input" "${MOCK_ROOT}/command-started"
    exec {input_fd}<>"${MOCK_ROOT}/input"
    exec {ready_fd}<>"${MOCK_ROOT}/command-started"
    bash -c "$local_command" <"${MOCK_ROOT}/input" {input_fd}>&- {ready_fd}>&- &
    remote_pid=$!
    IFS= read -r -t 10 ready <&"$ready_fd"
    [ "$ready" = ready ]
    exec {ready_fd}>&-
    exec {input_fd}>&-
    wait "$remote_pid"
    ;;
  normal|acquire-error-second-host) exec bash -c "$local_command" ;;
  *) exit 2 ;;
esac
SH

cat >"${tmp_dir}/bin/protected-command" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
trap 'printf "cancelled\n" >"${MOCK_ROOT}/command-cancelled"; exit 143' TERM
printf 'ready\n' >"${MOCK_ROOT}/command-ready"
printf 'ready\n' >"${MOCK_ROOT}/command-started"
sleep 30 &
wait "$!"
printf 'completed\n' >"${MOCK_ROOT}/command-completed"
SH
chmod +x "${tmp_dir}/bin/ssh" "${tmp_dir}/bin/protected-command"

assert_acquire_error_diagnostics() {
  local host=$1 err_file=$2 ready_file=$3 max_bytes=$4
  grep -Fq "namespace=pr-42 host=${host} phase=acquire local_exit=255 remote_release=unconfirmed" \
    "$err_file" || fail "acquisition did not preserve the SSH status"
  [ ! -e "$ready_file" ] || fail "command ran without a lock"
  ! grep -Eq 'test-secret|test-bearer|::error::' "$err_file" || fail "unsafe diagnostics"
  grep -Fq 'CF_ACCESS_CLIENT_SECRET=[redacted]' "$err_file" || fail "missing sanitized evidence"
  [ "$(wc -c <"$err_file")" -lt "$max_bytes" ] || fail "unbounded holder diagnostics"
}

export PATH="${tmp_dir}/bin:$PATH"
export JOB_REF=pr-42 METAL_HOSTS=metal.example.test METAL_USER=runner
export RUNNER_LIFECYCLE_LOCK_TIMEOUT_SECONDS=5 RUNNER_LIFECYCLE_LOCK_LEASE_SECONDS=5
export MOCK_ROOT MOCK_MODE

for scenario in acquire-error release-error lost-release-ack wrong-receipt lost-release-request missing-confirmation receipt-write-error command-error early-eof receipt-reset receipt-unreachable; do
  MOCK_ROOT="${tmp_dir}/${scenario}"
  MOCK_MODE=$scenario
  mkdir -p "$MOCK_ROOT"
  command=(printf 'executed\n')
  if [ "$scenario" = command-error ]; then
    MOCK_MODE=release-error
    command=(bash -c 'exit 37')
  elif [ "$scenario" = early-eof ]; then
    command=(protected-command)
  elif [ "$scenario" = acquire-error ]; then
    command=(touch "${MOCK_ROOT}/command-ready")
  fi
  status=0
  timeout 15 "$lock_script" "${command[@]}" >"${MOCK_ROOT}/out" 2>"${MOCK_ROOT}/err" || status=$?
  expected_status=1
  case "$scenario" in
    release-error|lost-release-ack|receipt-write-error|receipt-reset) expected_status=0 ;;
  esac
  [ "$scenario" != command-error ] || expected_status=37
  [ "$status" -eq "$expected_status" ] || {
    sed 's/^/  /' "${MOCK_ROOT}/err" >&2
    fail "${scenario}: expected exit ${expected_status}, got ${status}"
  }
  case "$scenario" in
    acquire-error)
      assert_acquire_error_diagnostics metal.example.test "${MOCK_ROOT}/err" "${MOCK_ROOT}/command-ready" 8700
      ;;
    release-error)
      grep -q 'phase=release local_exit=255 remote_release=confirmed' "${MOCK_ROOT}/err" ||
        fail "release confirmation hid the transport failure"
      grep -q 'remote_release=reconciled' "${MOCK_ROOT}/err"
      ;;
    lost-release-ack)
      grep -q 'phase=release local_exit=255 remote_release=unconfirmed' "${MOCK_ROOT}/err"
      grep -q 'remote_release=reconciled' "${MOCK_ROOT}/err"
      ;;
    wrong-receipt|lost-release-request)
      [ "$(wc -l <"${MOCK_ROOT}/queries")" -eq 1 ] || fail "unexpected release lookup count"
      ! grep -q 'remote_release=reconciled' "${MOCK_ROOT}/err" || fail "accepted unproven release"
      ;;
    receipt-reset|receipt-unreachable)
      [ "$(wc -l <"${MOCK_ROOT}/queries")" -eq 2 ] || fail "expected two receipt attempts"
      [ "$(sort -u "${MOCK_ROOT}/queries" | wc -l)" -eq 1 ] || fail "retry changed release identity"
      [ "$(grep -cx executed "${MOCK_ROOT}/out")" -eq 1 ] || fail "expected one protected command execution"
      if [ "$scenario" = receipt-reset ]; then
        grep -q 'remote_release=reconciled' "${MOCK_ROOT}/err"
      else
        ! grep -q 'remote_release=reconciled' "${MOCK_ROOT}/err" || fail "accepted unproven release"
      fi
      ;;
    command-error)
      [ ! -e "${MOCK_ROOT}/queries" ] || fail "command failure must not query for recovery"
      ;;
    receipt-write-error)
      grep -q 'VM0_RUNNER_LIFECYCLE_LOCK_RECEIPT_UNAVAILABLE' "${MOCK_ROOT}/err"
      [ ! -e "${MOCK_ROOT}/queries" ] || fail "direct acknowledgement must not need a lookup"
      ;;
    missing-confirmation)
      grep -q 'phase=release local_exit=0 remote_release=unconfirmed' "${MOCK_ROOT}/err" ||
        fail "missing remote confirmation was not reported"
      ;;
    early-eof)
      grep -q 'phase=running local_exit=0 remote_release=confirmed' "${MOCK_ROOT}/err" ||
        fail "early successful remote exit was not reported as ownership loss"
      [ -e "${MOCK_ROOT}/command-cancelled" ] || fail "ownership loss did not cancel the command"
      [ ! -e "${MOCK_ROOT}/command-completed" ] || fail "command completed after ownership loss"
      ;;
  esac
  flock --exclusive --nonblock "${MOCK_ROOT}/holder.lock" true || fail "${scenario}: lock leaked"
done

# Multi-host partial acquisition failure must preserve the failing host's
# sanitized diagnostics while still releasing the already-acquired host cleanly.
MOCK_ROOT="${tmp_dir}/multi-host-acquire-error"
MOCK_MODE=acquire-error-second-host
mkdir -p "$MOCK_ROOT"
status=0
METAL_HOSTS=metal-a.example.test,metal-b.example.test \
  timeout 15 "$lock_script" touch "${MOCK_ROOT}/command-ready" \
  >"${MOCK_ROOT}/out" 2>"${MOCK_ROOT}/err" || status=$?
[ "$status" -eq 1 ] || fail "multi-host acquire failure: expected exit 1, got ${status}"
assert_acquire_error_diagnostics metal-b.example.test "${MOCK_ROOT}/err" "${MOCK_ROOT}/command-ready" 9400
grep -Fq 'namespace=pr-42 host=metal-a.example.test phase=acquire local_exit=0 remote_release=confirmed' \
  "${MOCK_ROOT}/err" || fail "multi-host acquire failure did not confirm release of earlier host"
flock --exclusive --nonblock "${MOCK_ROOT}/holder.lock" true ||
  fail "multi-host acquire failure leaked the earlier host lock"

# Concurrent fast acquisition failures under scheduling contention must neither
# lose state_dir diagnostics to a subshell EXIT trap nor stall waiting on the
# readiness reader after SIGTERM.
for burst_index in {1..16}; do
  burst_root="${tmp_dir}/acquire-error-burst-${burst_index}"
  mkdir -p "$burst_root"
  (
    MOCK_ROOT=$burst_root
    MOCK_MODE=acquire-error
    status=0
    timeout 15 "$lock_script" touch "${MOCK_ROOT}/command-ready" \
      >"${MOCK_ROOT}/out" 2>"${MOCK_ROOT}/err" || status=$?
    [ "$status" -eq 1 ] || fail "concurrent acquire-error ${burst_index}: expected exit 1, got ${status}"
    assert_acquire_error_diagnostics metal.example.test "${MOCK_ROOT}/err" "${MOCK_ROOT}/command-ready" 8700
  ) &
  burst_pids+=("$!")
done
for pid in "${burst_pids[@]}"; do
  wait "$pid" || fail "concurrent acquire-error burst failed"
done
burst_pids=()

# Cancellation preserves the caller's signal exit while releasing real locks
# and stopping the protected command's process group.
MOCK_ROOT="${tmp_dir}/cancellation"
MOCK_MODE=normal
mkdir -p "$MOCK_ROOT"
mkfifo "${MOCK_ROOT}/command-started"
exec {command_ready_fd}<>"${MOCK_ROOT}/command-started"
"$lock_script" protected-command {command_ready_fd}>&- >"${MOCK_ROOT}/out" 2>"${MOCK_ROOT}/err" &
owner_pid=$!
IFS= read -r -t 10 ready <&"$command_ready_fd" || fail "protected command did not start"
[ "$ready" = ready ] || fail "invalid protected-command readiness marker"
exec {command_ready_fd}>&-
kill -TERM "$owner_pid"
status=0
wait "$owner_pid" || status=$?
owner_pid=""
[ "$status" -eq 143 ] || fail "cancellation did not preserve exit 143"
[ -e "${MOCK_ROOT}/command-cancelled" ] || fail "cancellation did not stop the command"
grep -q 'local_exit=0 remote_release=confirmed' "${MOCK_ROOT}/err" || fail "cancellation did not confirm release"
flock --exclusive --nonblock "${MOCK_ROOT}/holder.lock" true || fail "cancellation leaked the lock"

echo "runner-lifecycle-lock-diagnostics-test: ok"
