#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../../.." && pwd)"
fairness_script=${1:-"${repo_root}/crates/sandbox-firecracker/tests/native/runner-behavior-host-cpu-fairness.sh"}
tmp_dir=$(mktemp -d)

cleanup() {
  rm -rf "$tmp_dir"
}
trap cleanup EXIT

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

[ -f "$fairness_script" ] || fail "fairness wrapper not found: $fairness_script"
command -v flock >/dev/null || fail "flock is required"

fake_bin="${tmp_dir}/bin"
test_bin="${tmp_dir}/host-cpu-fairness-test"
rootfs_hash=0000000000000000000000000000000000000000000000000000000000000000
online_cpus=$'# CPU,ONLINE\n0,Y\n1,Y\n2,Y'
mkdir -p "$fake_bin"

cat >"${fake_bin}/ssh" <<'FAKE_SSH'
#!/usr/bin/env bash
set -euo pipefail

# Execute the real remote scripts, mapping only host filesystem boundaries.
map_paths() {
  local value=$1
  value=${value//"/tmp/vm0-runner-behavior/host-cpu-fairness-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}"/"${MOCK_CASE_DIR}/durable"}
  value=${value//"/tmp/runner-host-cpu-fairness-"/"${MOCK_CASE_DIR}/upload/runner-host-cpu-fairness-"}
  value=${value//"/run/lock/vm0-host-cpu-fairness"/"${MOCK_LOCK_ROOT}/pre-r5c"}
  value=${value//"/run/lock/runner-host-cpu-fairness"/"${MOCK_LOCK_ROOT}/interim"}
  value=${value//"/var/lib/vm0-runner/host-cpu-fairness"/"${MOCK_CASE_DIR}/base"}
  value=${value//"/var/lib/vm0-runner/firecracker"/"${MOCK_FIXTURE_ROOT}/firecracker"}
  value=${value//"/var/lib/vm0-runner/images"/"${MOCK_FIXTURE_ROOT}/images"}
  printf '%s' "$value"
}

if [ "$1" = -n ]; then shift; fi
shift
phase=cleanup
if [ "$#" -eq 1 ]; then
  case "$1" in
    *native-test-stage*) phase=upload ;;
    *worker.XXXXXX*) phase=stage ;;
    "cat -- "*) phase=fetch ;;
  esac
elif [ "$#" -ge 10 ]; then
  phase=launch
elif [[ "${4:-}" == */status ]]; then
  phase=state
fi
count_file="${MOCK_CASE_DIR}/${phase}-count"
count=0
[ ! -f "$count_file" ] || count=$(<"$count_file")
count=$((count + 1))
printf '%s\n' "$count" >"$count_file"
if [ "${MOCK_SSH_FAILURES:-0}" = 1 ] && [ "$count" -eq 1 ] && [ "$phase" = state ]; then
  exit 255
fi

if [ "$#" -eq 1 ]; then
  command_source=$(map_paths "$1")
  if [ "$phase" = upload ]; then
    mkdir -p "${MOCK_CASE_DIR}/upload"
  fi
  if [ "$phase" = stage ]; then
    worker_source=$(cat)
    worker_source=$(map_paths "$worker_source")
    bash -c "$command_source" <<<"$worker_source"
  else
    bash -c "$command_source"
  fi
else
  [ "$1" = bash ] && [ "$2" = -s ] && [ "$3" = -- ]
  shift 3
  remote_arguments=()
  for argument in "$@"; do
    if [ "$argument" = /tmp ]; then
      remote_arguments+=("${MOCK_CASE_DIR}/upload")
    else
      remote_arguments+=("$(map_paths "$argument")")
    fi
  done
  remote_source=$(cat)
  bash -s -- "${remote_arguments[@]}" <<<"$remote_source"
fi

if [ "${MOCK_SSH_FAILURES:-0}" = 1 ] && [ "$count" -eq 1 ]; then
  case "$phase" in
    upload|launch|fetch) exit 255 ;;
  esac
fi
FAKE_SSH

cat >"${fake_bin}/sudo" <<'FAKE_SUDO'
#!/usr/bin/env bash
set -euo pipefail
exec "$@"
FAKE_SUDO

cat >"${fake_bin}/lscpu" <<'FAKE_LSCPU'
#!/usr/bin/env bash
set -euo pipefail
[ "$*" = "--parse=CPU,ONLINE" ] || {
  echo "unexpected lscpu invocation: $*" >&2
  exit 1
}
if [ -n "${MOCK_CONTENDER_START_FIFO:-}" ]; then
  IFS= read -r marker <"$MOCK_CONTENDER_START_FIFO"
  [ "$marker" = select ]
fi
printf '%s\n' "$MOCK_LSCPU_OUTPUT"
FAKE_LSCPU

cat >"${fake_bin}/systemd" <<'FAKE_SYSTEMD'
#!/usr/bin/env bash
set -euo pipefail
printf 'systemd 254 (254)\n'
FAKE_SYSTEMD

cat >"${fake_bin}/systemctl" <<'FAKE_SYSTEMCTL'
#!/usr/bin/env bash
set -euo pipefail
case "$*" in
  *--property=LoadState*)
    if [ -f "${MOCK_CASE_DIR}/active" ]; then
      echo loaded
    else
      echo not-found
    fi
    ;;
  *--property=ActiveState*) echo active ;;
  stop*) printf '%s\n' "$2" >>"${MOCK_CASE_DIR}/stopped-units" ;;
  *) exit 2 ;;
esac
FAKE_SYSTEMCTL

cat >"${fake_bin}/sleep" <<'FAKE_SLEEP'
#!/usr/bin/env bash
set -euo pipefail
/bin/sleep 0.01
FAKE_SLEEP

cat >"${fake_bin}/modprobe" <<'FAKE_MODPROBE'
#!/usr/bin/env bash
set -euo pipefail
exit 0
FAKE_MODPROBE

cat >"${fake_bin}/systemd-run" <<'FAKE_SYSTEMD_RUN'
#!/usr/bin/env bash
set -euo pipefail

selected_cpu=""
saw_wait=false
owner=""
after=""
runtime_bound=""
unit=""
environment=()
for argument in "$@"; do
  case "$argument" in
    --wait) saw_wait=true ;;
    --property=AllowedCPUs=*) selected_cpu=${argument##*=} ;;
    --property=BindsTo=*) owner=${argument##*=} ;;
    --property=After=*) after=${argument##*=} ;;
    --property=RuntimeMaxSec=*) runtime_bound=${argument##*=} ;;
    --unit=*) unit=${argument#*=} ;;
    --setenv=*) environment+=("${argument#*=}") ;;
  esac
done
if [ "$saw_wait" = false ]; then
  while [ "$#" -gt 0 ] && [ "$1" != /bin/bash ]; do
    shift
  done
  [ "$#" -gt 0 ]
  touch "${MOCK_CASE_DIR}/active"
  (
    exec 9>&-
    status=0
    env "${environment[@]}" "$@" || status=$?
    printf '%s\n' "$status" >"${MOCK_CASE_DIR}/unit-status"
    rm -f "${MOCK_CASE_DIR}/active"
  ) </dev/null >/dev/null 2>&1 &
  exit 0
fi
[ "$owner" = "$RUNNER_BEHAVIOR_DURABLE_UNIT" ] && [ "$after" = "$owner" ] || {
  echo "delegated test unit is not ordered under its durable owner" >&2
  exit 1
}
[ "$runtime_bound" = 180 ] || {
  echo "delegated test unit has no bounded runtime" >&2
  exit 1
}
[ -n "$selected_cpu" ] || {
  echo "systemd-run did not receive AllowedCPUs" >&2
  exit 1
}
expected_test=${MOCK_EXPECTED_TEST:-real_firecracker_guests_have_managed_host_cpu_placement}
case " $* " in
  *" --ignored --exact $expected_test --test-threads=1 --nocapture ") ;;
  *)
    echo "host CPU fairness test arguments changed" >&2
    exit 1
    ;;
esac
printf '%s\n' "$selected_cpu" >"${MOCK_CASE_DIR}/child-cpu"
printf '%s\n' "$expected_test" >"${MOCK_CASE_DIR}/child-test"
printf '%s\n' "$unit" >>"${MOCK_CASE_DIR}/native-invocations"

if [ -n "${MOCK_CHILD_ENTER_FIFO:-}" ]; then
  printf 'entered\n' >"$MOCK_CHILD_ENTER_FIFO"
  IFS= read -r release <"$MOCK_CHILD_RELEASE_FIFO"
  [ "$release" = release ]
elif [ -n "${MOCK_HOLDER_RELEASE_FIFO:-}" ]; then
  # Selection is now observable. The holder need not wait for our result collection.
  printf 'release\n' >"$MOCK_HOLDER_RELEASE_FIFO"
fi
echo "native fairness result: ${MOCK_NATIVE_STATUS:-0}"
exit "${MOCK_NATIVE_STATUS:-0}"
FAKE_SYSTEMD_RUN

cat >"$test_bin" <<'FAKE_TEST_BIN'
#!/usr/bin/env bash
set -euo pipefail
[ "$#" -eq 4 ] && [ "$1" = --list ] && [ "$2" = --ignored ] && [ "$3" = --exact ]
case "$4" in
  real_firecracker_guests_have_managed_host_cpu_placement|real_firecracker_guests_receive_weighted_host_cpu_service) ;;
  *) exit 91 ;;
esac
if [ "${MOCK_NATIVE_TEST_MISSING:-0}" = 1 ]; then
  echo '0 tests, 0 benchmarks'
else
  printf '%s: test\n\n1 test, 0 benchmarks\n' "$4"
fi
FAKE_TEST_BIN
chmod +x "$test_bin" "${fake_bin}"/*

prepare_case() {
  local case_root=$1
  local fixture_root="${case_root}/fixtures"
  mkdir -p \
    "${case_root}/locks/pre-r5c" \
    "${case_root}/locks/interim" \
    "${fixture_root}/firecracker/v1" \
    "${fixture_root}/images/${rootfs_hash}"
  : >"${fixture_root}/firecracker/v1/firecracker"
  : >"${fixture_root}/firecracker/v1/vmlinux-test"
  : >"${fixture_root}/images/${rootfs_hash}/rootfs.ext4"
}

job_ref_for_start_index() {
  local prefix=$1
  local run_id=$2
  local desired_index=$3
  local candidate_count=$4
  local suffix checksum candidate execution_key

  for ((suffix = 0; suffix < 1000; suffix++)); do
    candidate="${prefix}-${suffix}"
    execution_key="${candidate}-${run_id}-1"
    checksum=$(printf '%s' "$execution_key" | cksum)
    checksum=${checksum%% *}
    if [ $((checksum % candidate_count)) -eq "$desired_index" ]; then
      printf '%s\n' "$candidate"
      return
    fi
  done
  fail "could not derive a deterministic selection key"
}

run_invocation() {
  local case_root=$1
  local invocation_name=$2
  local job_ref=$3
  local run_id=$4
  local invocation_dir="${case_root}/${invocation_name}"

  mkdir -p "$invocation_dir"
  env \
    PATH="${fake_bin}:$PATH" \
    MOCK_CASE_DIR="$invocation_dir" \
    MOCK_LOCK_ROOT="${case_root}/locks" \
    MOCK_FIXTURE_ROOT="${case_root}/fixtures" \
    MOCK_LSCPU_OUTPUT="$online_cpus" \
    MOCK_CHILD_ENTER_FIFO="${MOCK_CHILD_ENTER_FIFO:-}" \
    MOCK_CHILD_RELEASE_FIFO="${MOCK_CHILD_RELEASE_FIFO:-}" \
    MOCK_CONTENDER_START_FIFO="${MOCK_CONTENDER_START_FIFO:-}" \
    MOCK_HOLDER_RELEASE_FIFO="${MOCK_HOLDER_RELEASE_FIFO:-}" \
    MOCK_SSH_FAILURES="${MOCK_SSH_FAILURES:-0}" \
    MOCK_NATIVE_STATUS="${MOCK_NATIVE_STATUS:-0}" \
    MOCK_NATIVE_TEST_MISSING="${MOCK_NATIVE_TEST_MISSING:-0}" \
    MOCK_EXPECTED_TEST="${MOCK_EXPECTED_TEST:-real_firecracker_guests_have_managed_host_cpu_placement}" \
    HOST_CPU_TEST_MODE="${HOST_CPU_TEST_MODE:-}" \
    METAL_USER=test-user \
    HOST=test-host \
    JOB_REF="$job_ref" \
    DEFAULT_ROOTFS_HASH="$rootfs_hash" \
    TEST_BIN="$test_bin" \
    GITHUB_RUN_ID="$run_id" \
    GITHUB_RUN_ATTEMPT=1 \
    timeout --verbose 15 bash "$fairness_script"
}

assert_selected_cpu() {
  local invocation_dir=$1
  local expected_cpu=$2
  local reason=$3

  [ "$(cat "${invocation_dir}/child-cpu")" = "$expected_cpu" ] ||
    fail "$reason"
}

assert_existing_lock_available() {
  local lock_file=$1
  local reason=$2
  local probe_fd

  [ -e "$lock_file" ] || fail "lock file was unlinked: $lock_file"
  exec {probe_fd}>"$lock_file"
  if ! flock --nonblock "$probe_fd"; then
    exec {probe_fd}>&-
    fail "$reason"
  fi
  flock --unlock "$probe_fd"
  exec {probe_fd}>&-
}

assert_lock_held() {
  local lock_file=$1
  local reason=$2
  local probe_fd

  [ -e "$lock_file" ] || fail "expected held lock file: $lock_file"
  exec {probe_fd}>"$lock_file"
  if flock --nonblock "$probe_fd"; then
    flock --unlock "$probe_fd"
    exec {probe_fd}>&-
    fail "$reason"
  fi
  exec {probe_fd}>&-
}

test_pre_r5c_holder() (
  local case_root="${tmp_dir}/pre-r5c-holder"
  local output="${case_root}/invocation.out"
  local errors="${case_root}/invocation.err"
  local job_ref holder_fd
  prepare_case "$case_root"

  exec {holder_fd}>"${case_root}/locks/pre-r5c/cpu-1.lock"
  flock --nonblock "$holder_fd" || fail "could not acquire pre-R5c fixture lock"
  job_ref=$(job_ref_for_start_index pre-r5c 101 0 2)

  run_invocation "$case_root" invocation "$job_ref" 101 >"$output" 2>"$errors" || {
    sed 's/^/  /' "$errors" >&2
    fail "repaired invocation failed with a pre-R5c holder"
  }
  # The #31906 single-interim-namespace implementation selects CPU 1 here.
  assert_selected_cpu "${case_root}/invocation" 2 \
    "pre-R5c holder did not rotate selection to the free candidate"
  assert_existing_lock_available \
    "${case_root}/locks/pre-r5c/cpu-2.lock" \
    "pre-R5c CPU 2 lock remained held after exit"
  assert_existing_lock_available \
    "${case_root}/locks/interim/cpu-2.lock" \
    "interim CPU 2 lock remained held after exit"
)

test_interim_holder_and_partial_release() (
  local case_root="${tmp_dir}/interim-holder"
  local output="${case_root}/invocation.out"
  local errors="${case_root}/invocation.err"
  local entered_fifo="${case_root}/child-entered"
  local release_fifo="${case_root}/child-release"
  local job_ref invocation_pid="" holder_fd entry_fd release_fd marker
  local pre_inode interim_inode

  cleanup_case() {
    if [ -n "$invocation_pid" ]; then
      kill "$invocation_pid" 2>/dev/null || true
      wait "$invocation_pid" 2>/dev/null || true
    fi
  }
  trap cleanup_case EXIT

  prepare_case "$case_root"
  mkfifo "$entered_fifo" "$release_fifo"
  exec {entry_fd}<>"$entered_fifo"
  exec {release_fd}<>"$release_fifo"
  exec {holder_fd}>"${case_root}/locks/interim/cpu-1.lock"
  flock --nonblock "$holder_fd" || fail "could not acquire interim fixture lock"
  job_ref=$(job_ref_for_start_index interim 102 0 2)

  MOCK_CHILD_ENTER_FIFO="$entered_fifo" \
    MOCK_CHILD_RELEASE_FIFO="$release_fifo" \
    run_invocation "$case_root" invocation "$job_ref" 102 \
    >"$output" 2>"$errors" &
  invocation_pid=$!
  IFS= read -r -t 5 marker <&"$entry_fd" || {
    sed 's/^/  /' "$errors" >&2
    fail "child did not start for interim contention case"
  }
  [ "$marker" = entered ] || fail "invalid child entry marker"

  assert_selected_cpu "${case_root}/invocation" 2 \
    "interim holder did not rotate selection to the free candidate"
  [ -e "${case_root}/locks/pre-r5c/cpu-1.lock" ] ||
    fail "legacy-first partial acquisition was not attempted"
  assert_existing_lock_available \
    "${case_root}/locks/pre-r5c/cpu-1.lock" \
    "partial pre-R5c acquisition was not released before rotation"
  assert_lock_held "${case_root}/locks/pre-r5c/cpu-2.lock" \
    "pre-R5c selected lock was not held through child execution"
  assert_lock_held "${case_root}/locks/interim/cpu-2.lock" \
    "interim selected lock was not held through child execution"

  pre_inode=$(stat -c '%i' "${case_root}/locks/pre-r5c/cpu-2.lock")
  interim_inode=$(stat -c '%i' "${case_root}/locks/interim/cpu-2.lock")
  printf 'release\n' >&"$release_fd"
  wait "$invocation_pid" || {
    sed 's/^/  /' "$errors" >&2
    fail "interim contention invocation failed after child release"
  }
  invocation_pid=""

  [ "$(stat -c '%i' "${case_root}/locks/pre-r5c/cpu-2.lock")" = "$pre_inode" ] ||
    fail "pre-R5c lock inode changed during exit"
  [ "$(stat -c '%i' "${case_root}/locks/interim/cpu-2.lock")" = "$interim_inode" ] ||
    fail "interim lock inode changed during exit"
  assert_existing_lock_available \
    "${case_root}/locks/pre-r5c/cpu-2.lock" \
    "pre-R5c selected lock remained held after child exit"
  assert_existing_lock_available \
    "${case_root}/locks/interim/cpu-2.lock" \
    "interim selected lock remained held after child exit"
  cleanup_case
  trap - EXIT
)

test_repaired_holder() (
  local case_root="${tmp_dir}/repaired-holder"
  local holder_output="${case_root}/holder.out"
  local holder_errors="${case_root}/holder.err"
  local contender_output="${case_root}/contender.out"
  local contender_errors="${case_root}/contender.err"
  local entered_fifo="${case_root}/child-entered"
  local release_fifo="${case_root}/child-release"
  local start_fifo="${case_root}/contender-start"
  local holder_job_ref contender_job_ref entry_fd holder_release_fd start_fd marker
  local holder_pid="" contender_pid="" holder_status=0 contender_status=0

  report_invocation() {
    local role=$1 status=$2 worker=unknown
    local dir="${case_root}/${role}"
    if [ -f "$dir/unit-status" ]; then
      worker=$(<"$dir/unit-status")
    fi
    echo "  $role: wrapper=$status worker=$worker" >&2
    if [ -d "$dir/durable" ]; then
      echo "  durable result directory still present" >&2
    fi
    sed -n -e '/^timeout: sending signal /p' \
      -e '/^HOST_CPU_SELECTED_CPU=/p' -e '/^native fairness result: /p' \
      -e '/^durable runner behavior unit was not collected$/p' \
      "$dir.out" "$dir.err" >&2
  }

  finish_invocations() {
    # Unblock both gates if a readiness or lock assertion failed.
    if [ "$1" = abort ]; then
      printf 'abort\n' >&"$start_fd"
      printf 'release\n' >&"$holder_release_fd"
    fi
    if [ -n "$contender_pid" ]; then
      wait "$contender_pid" || contender_status=$?
      contender_pid=""
    fi
    if [ "$contender_status" -ne 0 ]; then
      # A failed contender may never have reached its delegated child.
      printf 'release\n' >&"$holder_release_fd"
    fi
    if [ -n "$holder_pid" ]; then
      wait "$holder_pid" || holder_status=$?
      holder_pid=""
    fi
    if [ "$1" = abort ] || [ "$holder_status" -ne 0 ] || [ "$contender_status" -ne 0 ]; then
      report_invocation holder "$holder_status"
      report_invocation contender "$contender_status"
    fi
  }

  prepare_case "$case_root"
  mkfifo "$entered_fifo" "$release_fifo" "$start_fifo"
  exec {entry_fd}<>"$entered_fifo"
  exec {holder_release_fd}<>"$release_fifo"
  exec {start_fd}<>"$start_fifo"
  holder_job_ref=$(job_ref_for_start_index repaired-holder 103 0 2)
  contender_job_ref=$(job_ref_for_start_index repaired-contender 104 0 2)

  # Stage concurrently, but only let the contender enumerate CPUs after both lock probes.
  trap 'finish_invocations abort' EXIT
  MOCK_CHILD_ENTER_FIFO="$entered_fifo" \
    MOCK_CHILD_RELEASE_FIFO="$release_fifo" \
    run_invocation "$case_root" holder "$holder_job_ref" 103 \
    >"$holder_output" 2>"$holder_errors" &
  holder_pid=$!
  MOCK_CONTENDER_START_FIFO="$start_fifo" \
    MOCK_HOLDER_RELEASE_FIFO="$release_fifo" \
    run_invocation "$case_root" contender "$contender_job_ref" 104 \
    >"$contender_output" 2>"$contender_errors" &
  contender_pid=$!
  IFS= read -r -t 5 marker <&"$entry_fd" ||
    fail "repaired holder child did not start"
  [ "$marker" = entered ] || fail "invalid repaired holder entry marker"
  assert_selected_cpu "${case_root}/holder" 1 \
    "first repaired invocation did not select the first candidate"
  assert_lock_held "${case_root}/locks/pre-r5c/cpu-1.lock" \
    "repaired holder did not retain the pre-R5c lock"
  assert_lock_held "${case_root}/locks/interim/cpu-1.lock" \
    "repaired holder did not retain the interim lock"

  printf 'select\n' >&"$start_fd"
  finish_invocations normal
  trap - EXIT
  [ "$holder_status" -eq 0 ] || fail "repaired holder failed after child release"
  [ "$contender_status" -eq 0 ] ||
    fail "contender failed while another repaired invocation held CPU 1"
  assert_selected_cpu "${case_root}/contender" 2 \
    "another repaired holder did not force rotation"

  assert_existing_lock_available \
    "${case_root}/locks/pre-r5c/cpu-1.lock" \
    "repaired holder retained the pre-R5c lock after exit"
  assert_existing_lock_available \
    "${case_root}/locks/interim/cpu-1.lock" \
    "repaired holder retained the interim lock after exit"
)

test_all_busy_failure() (
  local case_root="${tmp_dir}/all-busy"
  local output="${case_root}/invocation.out"
  local errors="${case_root}/invocation.err"
  local job_ref legacy_fd interim_fd
  prepare_case "$case_root"

  exec {legacy_fd}>"${case_root}/locks/pre-r5c/cpu-1.lock"
  exec {interim_fd}>"${case_root}/locks/interim/cpu-2.lock"
  flock --nonblock "$legacy_fd" || fail "could not acquire CPU 1 fixture lock"
  flock --nonblock "$interim_fd" || fail "could not acquire CPU 2 fixture lock"
  job_ref=$(job_ref_for_start_index all-busy 105 0 2)

  if run_invocation "$case_root" invocation "$job_ref" 105 \
    >"$output" 2>"$errors"; then
    fail "all-busy invocation unexpectedly succeeded"
  fi
  grep -Fq "no online host CPU is available for the fairness test" "$output" || {
    sed 's/^/  /' "$errors" >&2
    fail "all-busy failure was not visible"
  }
  if grep -q '^HOST_CPU_SELECTED_CPU=' "$output"; then
    fail "all-busy invocation reported a selected CPU"
  fi
  assert_existing_lock_available \
    "${case_root}/locks/pre-r5c/cpu-2.lock" \
    "all-busy partial acquisition was not released"
)

test_durable_recovery() (
  local native_status=$1
  local case_root="${tmp_dir}/recovery-${native_status}"
  local invocation_dir="${case_root}/invocation"
  local output="${case_root}/invocation.out"
  local errors="${case_root}/invocation.err"
  local status=0
  prepare_case "$case_root"

  MOCK_SSH_FAILURES=1 MOCK_NATIVE_STATUS="$native_status" \
    run_invocation "$case_root" invocation recovery 106 \
    >"$output" 2>"$errors" || status=$?
  [ "$status" -eq "$native_status" ] || {
    sed 's/^/  /' "$output" "$errors" >&2
    fail "lost SSH responses changed native result ${native_status} to ${status}"
  }
  [ "$(wc -l <"${invocation_dir}/native-invocations")" -eq 1 ] ||
    fail "lost launch response replayed the native test"
  [ "$(cat "${invocation_dir}/launch-count")" -eq 2 ] ||
    fail "lost launch response was not recovered"
  [ "$(cat "${invocation_dir}/state-count")" -ge 2 ] ||
    fail "lost state response was not recovered"
  [ "$(cat "${invocation_dir}/fetch-count")" -eq 2 ] ||
    fail "lost log response was not recovered"
  [ "$(grep -Fc "native fairness result: ${native_status}" "$output")" -eq 1 ] ||
    fail "recovered log was missing or duplicated"
  grep -q '^HOST_CPU_SELECTED_CPU=' "$output" || fail "CPU selection log was lost"
  [ ! -e "${invocation_dir}/upload/runner-host-cpu-fairness-recovery-106-1" ] ||
    fail "uploaded binary was not cleaned"
  [ ! -e "${invocation_dir}/durable" ] || fail "durable result was not cleaned"
  [ ! -d "${invocation_dir}/base/recovery-106-1" ] || fail "test state was not cleaned"
  grep -Fxq "runner-host-cpu-managed-recovery-106-1.service" \
    "${invocation_dir}/stopped-units" || fail "delegated unit was not stopped"
  local selected_cpu
  selected_cpu=$(cat "${invocation_dir}/child-cpu")
  assert_existing_lock_available "${case_root}/locks/pre-r5c/cpu-${selected_cpu}.lock" \
    "recovered test retained pre-R5c CPU lock"
  assert_existing_lock_available "${case_root}/locks/interim/cpu-${selected_cpu}.lock" \
    "recovered test retained interim CPU lock"
)

test_native_selection() (
  local mode=$1 expected_test=$2
  local case_root="${tmp_dir}/selection-${mode:-default}"
  prepare_case "$case_root"
  HOST_CPU_TEST_MODE="$mode" MOCK_EXPECTED_TEST="$expected_test" \
    run_invocation "$case_root" invocation selection 107 >"${case_root}/output" 2>&1 || {
    cat "${case_root}/output" >&2
    fail "native selection failed for ${mode:-default}"
  }
  [ "$(cat "${case_root}/invocation/child-test")" = "$expected_test" ] ||
    fail "wrong native test ran for ${mode:-default}"
  [ "$(wc -l <"${case_root}/invocation/native-invocations")" -eq 1 ] ||
    fail "native selection did not execute exactly once"
)

test_invalid_mode() (
  local case_root="${tmp_dir}/invalid-mode" status=0
  prepare_case "$case_root"
  HOST_CPU_TEST_MODE=invalid run_invocation "$case_root" invocation invalid 108 \
    >"${case_root}/output" 2>&1 || status=$?
  [ "$status" -eq 2 ] || fail "invalid mode did not fail validation"
  if [ -e "${case_root}/invocation/upload" ] || [ -e "${case_root}/invocation/stage-count" ]; then
    fail "invalid mode contacted the host"
  fi

  status=0
  bash "${fairness_script%.sh}-remote.sh" unused execution "$rootfs_hash" invalid \
    >"${case_root}/remote-output" 2>&1 || status=$?
  [ "$status" -eq 2 ] || fail "remote invalid mode did not fail validation"
  grep -Fq 'host CPU test mode must be placement or measurement' "${case_root}/remote-output" ||
    fail "remote invalid mode did not report its validation error"
)

test_missing_native_case() (
  local case_root="${tmp_dir}/missing-case" status=0
  prepare_case "$case_root"
  MOCK_NATIVE_TEST_MISSING=1 run_invocation "$case_root" invocation missing 109 \
    >"${case_root}/output" 2>&1 || status=$?
  [ "$status" -eq 1 ] || fail "missing native case did not fail"
  grep -Fq 'selected host CPU test is missing:' "${case_root}/output" ||
    fail "missing native case was not reported"
  [ ! -e "${case_root}/invocation/native-invocations" ] ||
    fail "missing native case started a delegated workload"
)

test_pre_r5c_holder
test_interim_holder_and_partial_release
test_repaired_holder
test_all_busy_failure
test_durable_recovery 0
test_durable_recovery 37
test_native_selection '' real_firecracker_guests_have_managed_host_cpu_placement
test_native_selection placement real_firecracker_guests_have_managed_host_cpu_placement
test_native_selection measurement real_firecracker_guests_receive_weighted_host_cpu_service
test_invalid_mode
test_missing_native_case

echo "runner-behavior-host-cpu-fairness-test: ok"
