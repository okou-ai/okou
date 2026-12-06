#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PREPARE="${SCRIPT_DIR}/runner/prepare-runner-image.sh"
TMPDIR="$(mktemp -d)"
BG_PIDS=()
BG_LOGS=()
cleanup() {
  if (( ${#BG_PIDS[@]} > 0 )); then
    kill "${BG_PIDS[@]}" 2>/dev/null || true
    wait "${BG_PIDS[@]}" 2>/dev/null || true
  fi
  rm -rf "$TMPDIR"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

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

MAX_JOBS="$(resolve_internal_jobs)"
JOB_SLOT=0

drain_oldest_job() {
  local pid="${BG_PIDS[0]}"
  local log="${BG_LOGS[0]}"
  BG_PIDS=("${BG_PIDS[@]:1}")
  BG_LOGS=("${BG_LOGS[@]:1}")
  if ! wait "$pid"; then
    cat "$log" >&2
    exit 1
  fi
}

wait_all_jobs() {
  while (( ${#BG_PIDS[@]} > 0 )); do
    drain_oldest_job
  done
}

queue_job() {
  local fn=$1
  shift
  JOB_SLOT=$((JOB_SLOT + 1))
  local log="${TMPDIR}/job-${JOB_SLOT}.log"
  ("$fn" "$@") >"$log" 2>&1 &
  BG_PIDS+=("$!")
  BG_LOGS+=("$log")
  if (( ${#BG_PIDS[@]} >= MAX_JOBS )); then
    drain_oldest_job
  fi
}

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS=dev-1 \
  METAL_USER=ci \
  TARGET_TRIPLE='' \
  "$PREPARE" > "${TMPDIR}/empty.out" 2> "${TMPDIR}/empty.err"; then
  fail "expected empty target to fail"
fi
grep -q "missing runner image target" "${TMPDIR}/empty.err" || fail "expected missing target message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS=dev-1 \
  METAL_USER=ci \
  TARGET_TRIPLE=powerpc-unknown-linux-musl \
  "$PREPARE" > "${TMPDIR}/unsupported.out" 2> "${TMPDIR}/unsupported.err"; then
  fail "expected unsupported target to fail"
fi
grep -q "unsupported runner image target: powerpc-unknown-linux-musl" "${TMPDIR}/unsupported.err" || fail "expected unsupported target message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS=' ,  ' \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  "$PREPARE" > "${TMPDIR}/empty-hosts.out" 2> "${TMPDIR}/empty-hosts.err"; then
  fail "expected empty metal hosts to fail"
fi
grep -q "METAL_HOSTS is empty" "${TMPDIR}/empty-hosts.err" || fail "expected empty metal hosts message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS='bad/host' \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  "$PREPARE" > "${TMPDIR}/invalid-hosts.out" 2> "${TMPDIR}/invalid-hosts.err"; then
  fail "expected invalid metal hosts to fail"
fi
grep -q "invalid METAL_HOSTS entry: bad/host" "${TMPDIR}/invalid-hosts.err" || fail "expected invalid metal hosts message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS='user@host' \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  "$PREPARE" > "${TMPDIR}/invalid-user-host.out" 2> "${TMPDIR}/invalid-user-host.err"; then
  fail "expected user-qualified metal host to fail"
fi
grep -q "invalid METAL_HOSTS entry: user@host" "${TMPDIR}/invalid-user-host.err" || fail "expected user-qualified metal host message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS='host-' \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  "$PREPARE" > "${TMPDIR}/invalid-alias.out" 2> "${TMPDIR}/invalid-alias.err"; then
  fail "expected invalid metal host alias to fail"
fi
grep -qF "invalid METAL_HOSTS entry: host-" "${TMPDIR}/invalid-alias.err" || fail "expected invalid metal host alias message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS='dev-1, dev-1' \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  "$PREPARE" > "${TMPDIR}/duplicate-hosts.out" 2> "${TMPDIR}/duplicate-hosts.err"; then
  fail "expected duplicate metal hosts to fail"
fi
grep -q "duplicate METAL_HOSTS entry: dev-1" "${TMPDIR}/duplicate-hosts.err" || fail "expected duplicate metal hosts message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS='Dev-1, dev-1' \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  "$PREPARE" > "${TMPDIR}/duplicate-hosts-case.out" 2> "${TMPDIR}/duplicate-hosts-case.err"; then
  fail "expected case-insensitive duplicate metal hosts to fail"
fi
grep -q "duplicate METAL_HOSTS entry: dev-1" "${TMPDIR}/duplicate-hosts-case.err" || fail "expected case-insensitive duplicate metal hosts message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS=dev-1 \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH='' \
  "$PREPARE" > "${TMPDIR}/arch-empty.out" 2> "${TMPDIR}/arch-empty.err"; then
  fail "expected empty expected remote arch to fail"
fi
grep -q "EXPECTED_REMOTE_ARCH is empty" "${TMPDIR}/arch-empty.err" || fail "expected empty expected remote arch message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS=dev-1 \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=x86_64 \
  "$PREPARE" > "${TMPDIR}/arch-mismatch.out" 2> "${TMPDIR}/arch-mismatch.err"; then
  fail "expected expected remote arch mismatch to fail"
fi
grep -q "EXPECTED_REMOTE_ARCH mismatch: aarch64-unknown-linux-musl maps to aarch64, got x86_64" "${TMPDIR}/arch-mismatch.err" || fail "expected expected remote arch mismatch message"

if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS=dev-1 \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  "$PREPARE" > "${TMPDIR}/missing-runner.out" 2> "${TMPDIR}/missing-runner.err"; then
  fail "expected a missing supplied runner to fail"
fi
grep -q "missing required env: RUNNER_PATH" "${TMPDIR}/missing-runner.err" || fail "expected missing runner path message"

. "${SCRIPT_DIR}/runner/runner-guest-binaries.sh"
. "${SCRIPT_DIR}/runner/runner-binary-build/contract.env"
runner_guest_binaries_load
runner="${TMPDIR}/runner"
cat > "$runner" << 'BASH'
#!/usr/bin/env bash
[ "${1:-}" = --version ] || exit 2
echo runner-fixture
BASH
runner_sha=$(sha256sum "$runner" | awk '{print $1}')
runner_size=$(stat -c '%s' "$runner")
input_digest=$(printf 'a%.0s' {1..64})
guest_json='{}'
for guest in "${RUNNER_GUEST_BINARIES[@]}"; do
  guest_sha=$(printf '%s' "$guest" | sha256sum | awk '{print $1}')
  guest_json=$(jq -c --arg guest "$guest" --arg sha "$guest_sha" '. + {($guest): $sha}' <<< "$guest_json")
done
metadata="${TMPDIR}/metadata.json"
jq -n \
  --arg digest "$input_digest" \
  --arg toolchain "$RUNNER_BINARY_TOOLCHAIN_IMAGE" \
  --arg sha "$runner_sha" \
  --argjson size "$runner_size" \
  --argjson guests "$guest_json" '
    {
      schemaVersion: 1,
      binaryInputDigest: $digest,
      target: "aarch64-unknown-linux-musl",
      toolchainImage: $toolchain,
      runnerSha256: $sha,
      runnerSizeBytes: $size,
      guestSha256: $guests
    }
  ' > "$metadata"

printf 'wrong bytes\n' > "${TMPDIR}/wrong-runner"
if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS=dev-1 \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  RUNNER_PATH="${TMPDIR}/wrong-runner" \
  FRESH_METADATA_PATH="$metadata" \
  EXPECTED_BINARY_INPUT_DIGEST="$input_digest" \
  "$PREPARE" > "${TMPDIR}/wrong-bytes.out" 2> "${TMPDIR}/wrong-bytes.err"; then
  fail "expected mismatched supplied runner bytes to fail"
fi
grep -q "fresh runner size mismatch" "${TMPDIR}/wrong-bytes.err" || fail "expected supplied runner validation message"

ln -s "$metadata" "${TMPDIR}/metadata-link.json"
if JOB_REF=pr-123 \
  HEAD_SHA=abc \
  METAL_HOSTS=dev-1 \
  METAL_USER=ci \
  TARGET_TRIPLE=aarch64-unknown-linux-musl \
  EXPECTED_REMOTE_ARCH=aarch64 \
  RUNNER_PATH="$runner" \
  FRESH_METADATA_PATH="${TMPDIR}/metadata-link.json" \
  EXPECTED_BINARY_INPUT_DIGEST="$input_digest" \
  "$PREPARE" > "${TMPDIR}/metadata-link.out" 2> "${TMPDIR}/metadata-link.err"; then
  fail "expected symlinked supplied metadata to fail"
fi
grep -q "fresh runner metadata is not a regular file" "${TMPDIR}/metadata-link.err" || fail "expected metadata symlink validation message"

mkdir -p "${TMPDIR}/bin"
cat > "${TMPDIR}/bin/ssh" << 'BASH'
#!/usr/bin/env bash
set -euo pipefail

if [ "${1:-}" = -n ]; then
  shift
fi
remote=$1
shift
{
  printf '%s' "$remote"
  printf ' %s' "$@"
  printf '\n'
} >> "$SSH_LOG"

if [ "$#" -eq 2 ] && [ "$1" = "uname" ] && [ "$2" = "-m" ]; then
  if [ "${SSH_FAIL_FIRST_PROBE:-}" = 1 ] &&
    [ "$(grep -Fxc -- "$remote uname -m" "$SSH_LOG")" -eq 1 ]; then
    printf 'partial architecture output\n'
    exit 255
  fi
  echo "aarch64"
  exit 0
fi

if [ "${1:-}" = env ] && [ "${3:-}" = python3 ]; then
  shift 2
fi
if [ "${1:-}" = python3 ]; then
  # Image service execution has its own process-boundary suite. This SSH
  # endpoint returns the same public framed protocol to exercise preparation,
  # identity validation, original failures and structured manifest publication.
  MOCK_SSH_SELF="$0" MOCK_SSH_REMOTE="$remote" python3 -c '
import hashlib, json, os, subprocess, sys
from pathlib import Path
r = json.load(sys.stdin)
owner_marker = ".image-owner-" + hashlib.sha256(json.dumps(r["inputs"], sort_keys=True, separators=(",", ":")).encode()).hexdigest()
if r["action"] == "guard":
    os.environ["RUNNER_IMAGE_OWNER_MARKER"] = owner_marker
    p = subprocess.run([os.environ["MOCK_SSH_SELF"], os.environ["MOCK_SSH_REMOTE"], *r["command"]], input=r["stdin"], capture_output=True, text=True)
    sys.stderr.write(p.stderr)
    identity = hashlib.sha256(json.dumps({"inputs": r["inputs"], "phase": "guard", "nonce": r["nonce"], "commandDigest": hashlib.sha256(json.dumps({"command": r["command"], "stdin": r["stdin"]}, sort_keys=True, separators=(",", ":")).encode()).hexdigest()}, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    print(json.dumps({"log": p.stdout, "offset": len(p.stdout)}))
    print(json.dumps({"result": {"schemaVersion": 1, "identity": identity, "status": p.returncode, "logTruncated": False}}))
elif r["action"] != "run":
    if r["action"] == "claim":
        (Path(os.environ["SSH_UPLOAD_DIR"]) / owner_marker).touch()
    print(json.dumps({r["action"]: "ok"}))
else:
    identity = hashlib.sha256(json.dumps({"inputs": r["inputs"], "phase": r["phase"]}, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    if r["phase"] == "build" and os.environ.get("SSH_BUILD_RELEASE_PIPE"):
        print(json.dumps({"log": "live-build-progress\n", "offset": 20}), flush=True)
        with open(os.environ["SSH_BUILD_RELEASE_PIPE"]) as stream:
            stream.readline()
    status = int(os.environ.get("SSH_WARM_STATUS" if r["phase"] == "warm" else "SSH_BUILD_STATUS", "0"))
    print(json.dumps({"result": {"schemaVersion": 1, "identity": identity, "status": status, "logTruncated": False, "rootfsHash": "1" * 64, "snapshotHash": "2" * 64}}))
'
  exit 0
fi

if [ "${1:-}" = "bash" ] && [ "${2:-}" = "-s" ]; then
  if [[ "${4:-}" = *.XXXXXX ]]; then
    # Map the remote filesystem into the fixture, retaining the real allocator.
    bash -s -- "${SSH_UPLOAD_DIR}/${4##*/}"
    exit 0
  fi
  if [[ "${4:-}" = *.tmp.* ]]; then
    if [ -n "${SSH_UPLOAD_STATUSES:-}" ]; then
      # Execute the production checksum/executable validation and publication.
      "$@"
    fi
    exit 0
  fi

  "$@"
  if [ "${SSH_REACH_GC:-}" != "1" ]; then
    # Service cleanup cases stop before emulating binary installation.
    exit 42
  fi
  exit 0
fi

if [ "${1:-}" = "sudo" ] && [ "${2:-}" = "mkdir" ]; then
  # Artifact staging creates its remote directory outside a remote script.
  "$@"
  exit 0
fi

if [ "${1:-}" = "sudo" ] && [ "${2:-}" = "install" ]; then
  if [ -n "${SSH_UPLOAD_STATUSES:-}" ]; then
    upload_attempt=$(( $(< "$SSH_UPLOAD_COUNT_FILE") + 1 ))
    printf '%s\n' "$upload_attempt" > "$SSH_UPLOAD_COUNT_FILE"
    IFS=',' read -r -a upload_statuses <<< "$SSH_UPLOAD_STATUSES"
    if [ "$upload_attempt" -gt "${#upload_statuses[@]}" ]; then
      echo "unexpected upload attempt ${upload_attempt}" >&2
      exit 1
    fi
    candidate=${*: -1}
    status=${upload_statuses[$((upload_attempt - 1))]}
    if [ "$status" -ne 0 ]; then
      head -c 4 > "$candidate"
      printf '%s\n' "$candidate" > "${SSH_UPLOAD_DIR}/failed-candidate"
      echo "fixture transfer interrupted" >&2
      exit "$status"
    fi

    # Emulate the remote install's stream and mode without requiring the test
    # host to expose /dev/stdin (the production host remains the SSH boundary).
    cat > "$candidate"
    chmod 755 "$candidate"
    if [ "${SSH_UPLOAD_CORRUPT:-}" = 1 ]; then
      printf 'corrupt bytes\n' > "$candidate"
    fi
    if [ -f "${SSH_UPLOAD_DIR}/failed-candidate" ]; then
      # A previous remote writer resumes after the new transfer completes.
      printf 'late stale bytes\n' > "$(< "${SSH_UPLOAD_DIR}/failed-candidate")"
    fi
  fi
  exit 0
fi

if [ "${1:-}" = "sudo" ] && [ "${3:-}" = "gc" ]; then
  gc_attempt=$(( $(< "$SSH_GC_COUNT_FILE") + 1 ))
  printf '%s\n' "$gc_attempt" > "$SSH_GC_COUNT_FILE"
  IFS=',' read -r -a gc_statuses <<< "$SSH_GC_STATUSES"
  if [ "$gc_attempt" -gt "${#gc_statuses[@]}" ]; then
    echo "unexpected GC attempt ${gc_attempt}" >&2
    exit 1
  fi
  exit "${gc_statuses[$((gc_attempt - 1))]}"
fi

if [ "${1:-}" = "sudo" ] && [ "${3:-}" = "setup" ]; then
  [ "${SSH_COMPLETE:-}" = "1" ] && exit 0
  exit 42
fi

if [ "${SSH_COMPLETE:-}" = "1" ] &&
   [ "${1:-}" = "sudo" ] &&
   [ "${6:-}" = "/var/lib/vm0-runner/bin/pr-123/runner" ] &&
   [ "${7:-}" = "build" ] && [ "${8:-}" = "--profile" ] &&
   [ "${9:-}" = "vm0/default" ]; then
  if [ "$#" -eq 10 ] && [ "${10}" = "--warm-rootfs-cache" ]; then
    exit "${SSH_WARM_STATUS:-0}"
  fi
  if [ "$#" -eq 9 ]; then
    printf 'rootfs_hash=%064d\nsnapshot_hash=%064d\n' 1 2
    if [ -n "${SSH_BUILD_RELEASE_PIPE:-}" ]; then
      echo "live-build-progress"
      IFS= read -r release < "$SSH_BUILD_RELEASE_PIPE"
    fi
    exit "${SSH_BUILD_STATUS:-0}"
  fi
fi

exit 42
BASH
cat > "${TMPDIR}/bin/sudo" << 'BASH'
#!/usr/bin/env bash
set -euo pipefail

command=$1
shift
case "$command" in
  test)
    [ "$1" = -e ] && [ "$2" = /var/lib/vm0-runner/bin/pr-123-image-123/runner ]
    test -e "${SSH_UPLOAD_DIR}/runner"
    ;;
  sha256sum|mktemp)
    if [ "$command" = sha256sum ] && [ "$1" = /var/lib/vm0-runner/bin/pr-123-image-123/runner ]; then
      shift
      set -- "${SSH_UPLOAD_DIR}/runner" "$@"
    fi
    exec "$command" "$@"
    ;;
  mv)
    [ "$1" = -f ] || exit 1
    case "$3" in
      /var/lib/vm0-runner/bin/pr-123-image-123/runner)
        mv -f "$2" "${SSH_UPLOAD_DIR}/runner"
        ;;
      /var/lib/vm0-runner/bin/pr-123/okou-cli/*)
        mkdir -p "${SSH_UPLOAD_DIR}/okou-cli"
        mv -f "$2" "${SSH_UPLOAD_DIR}/okou-cli/${3##*/}"
        ;;
      *)
        exit 1
        ;;
    esac
    ;;
  "${SSH_UPLOAD_DIR}/"*)
    exec "$command" "$@"
    ;;
  systemctl)
    exec systemctl "$@"
    ;;
  rm|mkdir|find)
    if [ "$command" = rm ] && [[ "${2:-}" = "${SSH_UPLOAD_DIR}/"* ]]; then
      exec rm "$@"
    fi
    {
      printf 'mutate %s' "$command"
      printf ' %s' "$@"
      printf '\n'
    } >> "$SYSTEMCTL_LOG"
    if [ "$command" = find ] && [ "$1" = /var/lib/vm0-runner/bin/staging-aaaaaaaaaaaa ]; then
      shift
      exec find "$SSH_UPLOAD_DIR" "$@"
    fi
    ;;
  *)
    echo "unexpected sudo command: ${command}" >&2
    exit 1
    ;;
esac
BASH
cat > "${TMPDIR}/bin/systemctl" << 'BASH'
#!/usr/bin/env bash
set -euo pipefail

command=$1
shift
case "$command" in
  list-units)
    echo "list-units" >> "$SYSTEMCTL_LOG"
    if [ -n "${SYSTEMCTL_LIST_FAILURE:-}" ]; then
      echo "mock list-units failure" >&2
      exit 1
    fi
    for state_path in "${SYSTEMCTL_STATE_DIR}"/*; do
      [ -f "$state_path" ] || continue
      unit=${state_path##*/}
      state=$(< "$state_path")
      load_state=$(< "${SYSTEMCTL_LOAD_STATE_DIR}/${unit}")
      printf '%s %s %s fixture fixture\n' "$unit" "$load_state" "$state"
    done
    cat "$SYSTEMCTL_EXTRA_LIST_ROWS_FILE"
    ;;
  stop)
    {
      printf 'stop'
      printf ' %s' "$@"
      printf '\n'
    } >> "$SYSTEMCTL_LOG"
    for unit in "$@"; do
      if [ "$unit" = "${SYSTEMCTL_STOP_FAILURE_UNIT:-}" ]; then
        echo "mock stop failure for ${unit}" >&2
        exit 1
      fi
    done
    for unit in "$@"; do
      if [ "$unit" != "${SYSTEMCTL_STICKY_UNIT:-}" ]; then
        printf 'inactive\n' > "${SYSTEMCTL_STATE_DIR}/${unit}"
      fi
    done
    ;;
  show)
    unit=${*: -1}
    echo "show ${unit}" >> "$SYSTEMCTL_LOG"
    if [ -f "${SYSTEMCTL_STATE_DIR}/${unit}" ]; then
      cat "${SYSTEMCTL_STATE_DIR}/${unit}"
    else
      echo "inactive"
    fi
    ;;
  reset-failed)
    {
      printf 'reset-failed'
      printf ' %s' "$@"
      printf '\n'
    } >> "$SYSTEMCTL_LOG"
    ;;
  *)
    echo "unexpected systemctl command: ${command}" >&2
    exit 1
    ;;
esac
BASH
# Retry outcomes and candidate isolation are exercised through the real script;
# waiting through each fixed backoff adds no independent coverage.
cat > "${TMPDIR}/bin/sleep" << 'BASH'
#!/usr/bin/env bash
exit 0
BASH
chmod +x "${TMPDIR}/bin/ssh" "${TMPDIR}/bin/sudo" "${TMPDIR}/bin/systemctl" "${TMPDIR}/bin/sleep"

prepare_remote_case() {
  local case_dir=$1
  mkdir -p "${case_dir}/state" "${case_dir}/load-state" "${case_dir}/uploads"
  : > "${case_dir}/ssh.log"
  : > "${case_dir}/systemctl.log"
  : > "${case_dir}/extra-list-rows"
  printf '0\n' > "${case_dir}/gc-count"
  printf '0\n' > "${case_dir}/upload-count"
}

set_unit_state() {
  local case_dir=$1
  local unit=$2
  local state=$3
  local load_state=${4:-loaded}
  printf '%s\n' "$state" > "${case_dir}/state/${unit}"
  printf '%s\n' "$load_state" > "${case_dir}/load-state/${unit}"
}

run_remote_case() {
  local case_dir=$1
  local list_failure=${2:-}
  local stop_failure_unit=${3:-}
  local sticky_unit=${4:-}
  if PATH="${TMPDIR}/bin:${PATH}" \
    SSH_LOG="${case_dir}/ssh.log" \
    SSH_FAIL_FIRST_PROBE="${REMOTE_FAIL_FIRST_PROBE:-}" \
    SSH_GC_COUNT_FILE="${case_dir}/gc-count" \
    SSH_GC_STATUSES="${REMOTE_GC_STATUSES:-}" \
    SSH_REACH_GC="${REMOTE_REACH_GC:-}" \
    SSH_COMPLETE="${REMOTE_COMPLETE:-}" \
    SSH_BUILD_STATUS="${REMOTE_BUILD_STATUS:-0}" \
    SSH_WARM_STATUS="${REMOTE_WARM_STATUS:-0}" \
    SSH_BUILD_RELEASE_PIPE="${REMOTE_BUILD_RELEASE_PIPE:-}" \
    SSH_UPLOAD_DIR="${case_dir}/uploads" \
    SSH_UPLOAD_COUNT_FILE="${case_dir}/upload-count" \
    SSH_UPLOAD_STATUSES="${REMOTE_UPLOAD_STATUSES:-}" \
    SSH_UPLOAD_CORRUPT="${REMOTE_UPLOAD_CORRUPT:-}" \
    SYSTEMCTL_LOG="${case_dir}/systemctl.log" \
    SYSTEMCTL_STATE_DIR="${case_dir}/state" \
    SYSTEMCTL_LOAD_STATE_DIR="${case_dir}/load-state" \
    SYSTEMCTL_EXTRA_LIST_ROWS_FILE="${case_dir}/extra-list-rows" \
    SYSTEMCTL_LIST_FAILURE="$list_failure" \
    SYSTEMCTL_STOP_FAILURE_UNIT="$stop_failure_unit" \
    SYSTEMCTL_STICKY_UNIT="$sticky_unit" \
    JOB_REF="${REMOTE_JOB_REF:-pr-123}" \
    HEAD_SHA=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    GITHUB_RUN_ID=123 \
    RUNNER_IMAGE_RUN_CREATED_AT="2026-10-01T00:00:00Z" \
    GITHUB_RUN_ATTEMPT=1 \
    METAL_HOSTS=dev-arm-1 \
    METAL_USER=ci \
    TARGET_TRIPLE=aarch64-unknown-linux-musl \
    EXPECTED_REMOTE_ARCH=aarch64 \
    RUNNER_PATH="$runner" \
    FRESH_METADATA_PATH="$metadata" \
    EXPECTED_BINARY_INPUT_DIGEST="$input_digest" \
    MANIFEST_PATH="${case_dir}/manifest.json" \
    "$PREPARE" > "${REMOTE_STDOUT:-${case_dir}/out}" 2> "${case_dir}/err"; then
    [ "${REMOTE_EXPECT_CANCELLED:-}" != 1 ] || fail "cancelled preparation must fail"
    if [ "${REMOTE_BUILD_STATUS:-0}" -ne 0 ] || [ "${REMOTE_WARM_STATUS:-0}" -ne 0 ]; then
      fail "expected the supplied SSH build status to fail preparation"
    fi
    [ "${REMOTE_COMPLETE:-}" = "1" ] || fail "expected mocked post-preparation SSH boundary to fail"
  else
    local command_status=$?
    if [ "${REMOTE_EXPECT_CANCELLED:-}" = 1 ]; then
      [ "$command_status" -eq 143 ] || fail "expected cancellation status 143, got ${command_status}"
      return
    fi
    if [ "${REMOTE_COMPLETE:-}" = "1" ] &&
      [ "${REMOTE_BUILD_STATUS:-0}" -eq 0 ] && [ "${REMOTE_WARM_STATUS:-0}" -eq 0 ]; then
      fail "expected full mocked image preparation to succeed"
    fi
  fi
}

build_timeout_case="${TMPDIR}/remote-build-timeout"
prepare_remote_case "$build_timeout_case"
REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 REMOTE_UPLOAD_STATUSES=0 \
  REMOTE_COMPLETE=1 REMOTE_BUILD_STATUS=124 run_remote_case "$build_timeout_case"
grep -q 'Runner image build failed on dev-arm-1 (status 124)' "${build_timeout_case}/out" || fail "expected timeout status in the CI annotation"
[ ! -e "${build_timeout_case}/manifest.json" ] || fail "timed-out build must not publish a manifest"

warm_timeout_case="${TMPDIR}/remote-warm-timeout"
prepare_remote_case "$warm_timeout_case"
REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 REMOTE_UPLOAD_STATUSES=0 \
  REMOTE_COMPLETE=1 REMOTE_WARM_STATUS=124 run_remote_case "$warm_timeout_case"
grep -q 'Shared template cache warm failed' "${warm_timeout_case}/out" || fail "expected warm failure to reach CI"
[ ! -e "${warm_timeout_case}/manifest.json" ] || fail "timed-out warming must not publish a manifest"

stream_case="${TMPDIR}/remote-live-build"
prepare_remote_case "$stream_case"
mkfifo "${stream_case}/output.pipe" "${stream_case}/release.pipe"
REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 REMOTE_UPLOAD_STATUSES=0 REMOTE_COMPLETE=1 \
  REMOTE_BUILD_RELEASE_PIPE="${stream_case}/release.pipe" REMOTE_STDOUT="${stream_case}/output.pipe" \
  run_remote_case "$stream_case" &
stream_pid=$!
if ! timeout 10 bash -s -- "$stream_case" << 'BASH'; then
set -euo pipefail
case_dir=$1
exec 3< "${case_dir}/output.pipe"
while IFS= read -r line <&3; do
  printf '%s\n' "$line" >> "${case_dir}/out"
  if [ "$line" = '[dev-arm-1] live-build-progress' ]; then
    printf 'continue\n' > "${case_dir}/release.pipe"
    cat <&3 >> "${case_dir}/out"
    exit 0
  fi
done
exit 1
BASH
  timeout 2 bash -s -- "${stream_case}/release.pipe" << 'BASH' || true
printf 'continue\n' > "$1"
BASH
  wait "$stream_pid" || true
  fail "image build output must arrive before its SSH command completes"
fi
wait "$stream_pid" || fail "expected the streamed build to finish successfully"
[ -f "${stream_case}/manifest.json" ] || fail "streaming must preserve manifest hash extraction"

cancel_case="${TMPDIR}/remote-cancel-build"
prepare_remote_case "$cancel_case"
mkfifo "${cancel_case}/output.pipe" "${cancel_case}/release.pipe"
REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 REMOTE_UPLOAD_STATUSES=0 REMOTE_COMPLETE=1 \
  REMOTE_BUILD_RELEASE_PIPE="${cancel_case}/release.pipe" REMOTE_STDOUT="${cancel_case}/output.pipe" \
  REMOTE_EXPECT_CANCELLED=1 run_remote_case "$cancel_case" &
cancel_pid=$!
if ! timeout 10 bash -s -- "$cancel_case" "$cancel_pid" << 'BASH'; then
set -euo pipefail
case_dir=$1
owner=$2
exec 3< "${case_dir}/output.pipe"
while IFS= read -r line <&3; do
  printf '%s\n' "$line" >> "${case_dir}/out"
  if [ "$line" = '[dev-arm-1] live-build-progress' ]; then
    prepare_pid=$(ps -o pid= --ppid "$owner" | awk 'NR == 1 { print $1 }')
    [ -n "$prepare_pid" ]
    kill -TERM "$prepare_pid"
    # EOF proves that preparation retired the local adapter/SSH descendants,
    # rather than leaving a pipe writer alive after its parent shell exited.
    cat <&3 >> "${case_dir}/out"
    exit 0
  fi
done
exit 1
BASH
  timeout 2 bash -s -- "${cancel_case}/release.pipe" << 'BASH' || true
printf 'continue\n' > "$1"
BASH
  wait "$cancel_pid" || true
  fail "cancellation must retire image clients and close their output"
fi
wait "$cancel_pid" || fail "expected verified preparation cancellation"
[ ! -e "${cancel_case}/manifest.json" ] || fail "cancelled preparation must not publish a manifest"

success_case="${TMPDIR}/remote-success"
prepare_remote_case "$success_case"
set_unit_state "$success_case" "vm0-runner-staging-aaaaaaaaaaaa-2.service" active
set_unit_state "$success_case" "vm0-runner-staging-aaaaaaaaaaaa-7.service" active
set_unit_state "$success_case" "vm0-runner-staging-aaaaaaaaaaaa-exec.service" active
set_unit_state "$success_case" "vm0-runner-staging-aaaaaaaaaaaa-keepalive.service" active
set_unit_state "$success_case" "vm0-runner-staging-aaaaaaaaaaaa-cancel.service" active
set_unit_state "$success_case" "vm0-runner-staging-aaaaaaaaaaaa-9.service" active not-found
set_unit_state "$success_case" "vm0-runner-staging-aaaaaaaaaaaa-10.service" active masked
REMOTE_JOB_REF=staging-aaaaaaaaaaaa run_remote_case "$success_case"
[ "$(grep -Fxc 'ci@dev-arm-1 uname -m' "${success_case}/ssh.log")" -eq 1 ] || fail "healthy preparation must probe architecture once"
grep -Eq '^stop .*vm0-runner-staging-aaaaaaaaaaaa-2\.service([[:space:]]|$)' "${success_case}/systemctl.log" || fail "expected primary runner suffix 2 to stop"
grep -Eq '^stop .*vm0-runner-staging-aaaaaaaaaaaa-7\.service([[:space:]]|$)' "${success_case}/systemctl.log" || fail "expected primary runner suffix 7 to stop"
if grep '^stop ' "${success_case}/systemctl.log" | grep -Eq 'vm0-runner-staging-aaaaaaaaaaaa-(exec|keepalive|cancel)\.service'; then
  fail "auxiliary runner services must not stop"
fi
if grep '^stop ' "${success_case}/systemctl.log" | grep -q 'vm0-runner-staging-aaaaaaaaaaaa-1\.service'; then
  fail "architecture-subset index must not determine the stopped service"
fi
if grep -Eq '^(stop|show|reset-failed).*vm0-runner-staging-aaaaaaaaaaaa-(9|10)\.service' "${success_case}/systemctl.log"; then
  fail "non-loaded primary runner rows must not participate in cleanup"
fi
[ "$(< "${success_case}/state/vm0-runner-staging-aaaaaaaaaaaa-2.service")" = "inactive" ] || fail "expected primary runner suffix 2 to be inactive"
[ "$(< "${success_case}/state/vm0-runner-staging-aaaaaaaaaaaa-7.service")" = "inactive" ] || fail "expected primary runner suffix 7 to be inactive"
[ "$(< "${success_case}/state/vm0-runner-staging-aaaaaaaaaaaa-exec.service")" = "active" ] || fail "expected auxiliary runner to remain active"
[ "$(< "${success_case}/state/vm0-runner-staging-aaaaaaaaaaaa-9.service")" = "active" ] || fail "expected not-found runner row to remain untouched"
[ "$(< "${success_case}/state/vm0-runner-staging-aaaaaaaaaaaa-10.service")" = "active" ] || fail "expected masked runner row to remain untouched"
last_show_line=$(grep -n '^show ' "${success_case}/systemctl.log" | tail -n1 | cut -d: -f1)
first_mutation_line=$(grep -n '^mutate ' "${success_case}/systemctl.log" | head -n1 | cut -d: -f1)
[ -n "$last_show_line" ] || fail "expected post-stop state verification"
[ -n "$first_mutation_line" ] || fail "expected shared-path mutation after verification"
[ "$last_show_line" -lt "$first_mutation_line" ] || fail "shared paths must not change before state verification"

no_primary_case="${TMPDIR}/remote-no-primary"
prepare_remote_case "$no_primary_case"
set_unit_state "$no_primary_case" "vm0-runner-staging-aaaaaaaaaaaa-exec.service" active
REMOTE_JOB_REF=staging-aaaaaaaaaaaa run_remote_case "$no_primary_case"
if grep -q '^stop ' "${no_primary_case}/systemctl.log"; then
  fail "preparation without a primary runner must not stop auxiliary services"
fi
grep -q '^mutate rm ' "${no_primary_case}/systemctl.log" || fail "preparation without a primary runner must continue"

discovery_failure_case="${TMPDIR}/remote-discovery-failure"
prepare_remote_case "$discovery_failure_case"
set_unit_state "$discovery_failure_case" "vm0-runner-staging-aaaaaaaaaaaa-2.service" active
REMOTE_JOB_REF=staging-aaaaaaaaaaaa run_remote_case "$discovery_failure_case" 1
if grep -q '^mutate ' "${discovery_failure_case}/systemctl.log"; then
  fail "discovery failure must prevent shared-path mutation"
fi
grep -q 'mock list-units failure' "${discovery_failure_case}/out" || fail "expected discovery failure output"

malformed_loaded_case="${TMPDIR}/remote-malformed-loaded"
prepare_remote_case "$malformed_loaded_case"
printf '%s\n' "vm0-runner-staging-aaaaaaaaaaaa-2.service loaded active" >> "${malformed_loaded_case}/extra-list-rows"
REMOTE_JOB_REF=staging-aaaaaaaaaaaa run_remote_case "$malformed_loaded_case"
if grep -q '^mutate ' "${malformed_loaded_case}/systemctl.log"; then
  fail "malformed loaded row must prevent shared-path mutation"
fi
grep -q 'malformed loaded runner service row: vm0-runner-staging-aaaaaaaaaaaa-2.service loaded active' "${malformed_loaded_case}/out" || fail "expected malformed loaded row output"

stop_failure_case="${TMPDIR}/remote-stop-failure"
prepare_remote_case "$stop_failure_case"
set_unit_state "$stop_failure_case" "vm0-runner-staging-aaaaaaaaaaaa-2.service" active
REMOTE_JOB_REF=staging-aaaaaaaaaaaa run_remote_case "$stop_failure_case" '' "vm0-runner-staging-aaaaaaaaaaaa-2.service"
if grep -q '^mutate ' "${stop_failure_case}/systemctl.log"; then
  fail "stop failure must prevent shared-path mutation"
fi
grep -q 'mock stop failure for vm0-runner-staging-aaaaaaaaaaaa-2.service' "${stop_failure_case}/out" || fail "expected stop failure output"

verification_failure_case="${TMPDIR}/remote-verification-failure"
prepare_remote_case "$verification_failure_case"
set_unit_state "$verification_failure_case" "vm0-runner-staging-aaaaaaaaaaaa-2.service" active
REMOTE_JOB_REF=staging-aaaaaaaaaaaa run_remote_case "$verification_failure_case" '' '' "vm0-runner-staging-aaaaaaaaaaaa-2.service"
if grep -q '^mutate ' "${verification_failure_case}/systemctl.log"; then
  fail "verification failure must prevent shared-path mutation"
fi
grep -q 'runner service vm0-runner-staging-aaaaaaaaaaaa-2.service is active after stop' "${verification_failure_case}/out" || fail "expected verification failure output"

gc_command='ci@dev-arm-1 sudo /var/lib/vm0-runner/bin/pr-123-image-123/runner gc --keep-latest 6'
setup_command='ci@dev-arm-1 sudo /var/lib/vm0-runner/bin/pr-123-image-123/runner setup'

gc_success_case="${TMPDIR}/gc-success"
prepare_remote_case "$gc_success_case"
REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 run_remote_case "$gc_success_case"
[ "$(< "${gc_success_case}/gc-count")" -eq 1 ] || fail "successful GC must run once"
[ "$(grep -Fxc -- "$gc_command" "${gc_success_case}/ssh.log")" -eq 1 ] || fail "successful GC must invoke the runner directly once"
grep -Fqx -- "$setup_command" "${gc_success_case}/ssh.log" || fail "successful GC must continue to runner setup"

gc_failure_case="${TMPDIR}/gc-failure"
prepare_remote_case "$gc_failure_case"
REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=7 run_remote_case "$gc_failure_case"
[ "$(< "${gc_failure_case}/gc-count")" -eq 1 ] || fail "ordinary GC failure must not retry"
grep -Fq 'runner GC failed on dev-arm-1 with status 7' "${gc_failure_case}/out" || fail "expected ordinary GC failure status"
if grep -Fqx -- "$setup_command" "${gc_failure_case}/ssh.log"; then
  fail "failed GC must not continue to runner setup"
fi

gc_transport_failure_case="${TMPDIR}/gc-remote-status-255"
prepare_remote_case "$gc_transport_failure_case"
REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=255 \
  run_remote_case "$gc_transport_failure_case"
[ "$(< "${gc_transport_failure_case}/gc-count")" -eq 1 ] || fail "known original remote GC status 255 must not replay"
[ "$(grep -Fxc -- "$gc_command" "${gc_transport_failure_case}/ssh.log")" -eq 1 ] || fail "known remote GC failure must run once"
grep -Fq 'runner GC failed on dev-arm-1 with status 255' "${gc_transport_failure_case}/out" || fail "expected final SSH failure status"
if grep -Fqx -- "$setup_command" "${gc_transport_failure_case}/ssh.log"; then
  fail "persistent SSH failure must not continue to runner setup"
fi

upload_success_case="${TMPDIR}/upload-success"
prepare_remote_case "$upload_success_case"
REMOTE_FAIL_FIRST_PROBE=1 REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 REMOTE_UPLOAD_STATUSES=0 \
  run_remote_case "$upload_success_case"
[ "$(grep -Fxc 'ci@dev-arm-1 uname -m' "${upload_success_case}/ssh.log")" -eq 2 ] || fail "failed architecture read must retry before upload"
cmp "$runner" "${upload_success_case}/uploads/runner" || fail "successful upload must publish the complete executable"
[ "$(< "${upload_success_case}/upload-count")" -eq 1 ] || fail "healthy upload must run once"
grep -Fqx -- "$setup_command" "${upload_success_case}/ssh.log" || fail "validated upload must continue to setup"
grep -Fq 'runner upload completed: host=dev-arm-1 attempt=1/3 elapsed_seconds=' "${upload_success_case}/out" || fail "expected successful upload timing"

generation_conflict_case="${TMPDIR}/generation-conflict"
prepare_remote_case "$generation_conflict_case"
printf 'runner from the existing generation\n' > "${generation_conflict_case}/uploads/runner"
REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 REMOTE_UPLOAD_STATUSES=0 run_remote_case "$generation_conflict_case"
grep -Fq 'runner generation already has a different binary' "${generation_conflict_case}/out" || fail "expected immutable generation rejection"
grep -Fxq 'runner from the existing generation' "${generation_conflict_case}/uploads/runner" || fail "a retry must preserve the published binary"
[ "$(< "${generation_conflict_case}/gc-count")" -eq 0 ] || fail "an incompatible retry must not start GC"

run_upload_retry_case() {
  local status=$1 statuses=$2
  local upload_retry_case="${TMPDIR}/upload-retry-${statuses}"
  prepare_remote_case "$upload_retry_case"
  REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 REMOTE_UPLOAD_STATUSES="$statuses" \
    run_remote_case "$upload_retry_case"
  local -a expected_statuses=()
  IFS=',' read -r -a expected_statuses <<< "$statuses"
  local expected_attempts=${#expected_statuses[@]}
  [ "$(< "${upload_retry_case}/upload-count")" -eq "$expected_attempts" ] || fail "transient upload failures must recover within three attempts"
  cmp "$runner" "${upload_retry_case}/uploads/runner" || fail "retry must restart input and publish only the complete candidate"
  local failed_candidate
  failed_candidate=$(< "${upload_retry_case}/uploads/failed-candidate")
  grep -Fxq 'late stale bytes' "$failed_candidate" || fail "expected a late write to the failed candidate"
  grep -Fqx -- "$setup_command" "${upload_retry_case}/ssh.log" || fail "recovered upload must continue to setup"
  [ ! -s "${upload_retry_case}/systemctl.log" ] || fail "PR image preparation must not mutate preview services or runtime directories"
  [ "$(find "${upload_retry_case}/uploads" -name '.image-owner-*' | wc -l)" -eq 1 ] || fail "preparation must preserve current owner admission"
  [ "$(< "${upload_retry_case}/gc-count")" -eq 1 ] || fail "upload retry must not repeat GC"
  grep -Fq "runner upload failed: host=dev-arm-1 attempt=1/3 status=${status} elapsed_seconds=" "${upload_retry_case}/out" || fail "expected original upload status and timing"
  grep -Fq "runner upload completed: host=dev-arm-1 attempt=${expected_attempts}/3 elapsed_seconds=" "${upload_retry_case}/out" || fail "expected recovered upload timing"
  grep -Fq "expected_bytes=${runner_size}" "${upload_retry_case}/out" || fail "expected upload size diagnostic"
  grep -Fq 'fixture transfer interrupted' "${upload_retry_case}/out" || fail "expected original upload stderr"
}

run_upload_failure_case() {
  local statuses=$1
  local upload_failure_case="${TMPDIR}/upload-failure-${statuses}"
  prepare_remote_case "$upload_failure_case"
  REMOTE_REACH_GC=1 REMOTE_UPLOAD_STATUSES="$statuses" \
    run_remote_case "$upload_failure_case"
  local -a expected_statuses=()
  IFS=',' read -r -a expected_statuses <<< "$statuses"
  local expected_attempts=${#expected_statuses[@]}
  [ "$(< "${upload_failure_case}/upload-count")" -eq "$expected_attempts" ] || fail "upload failures must respect retry and cancellation boundaries"
  [ ! -e "${upload_failure_case}/uploads/runner" ] || fail "failed upload must not publish an executable"
  [ ! -e "${upload_failure_case}/manifest.json" ] || fail "failed upload must not publish a manifest"
  [ "$(< "${upload_failure_case}/gc-count")" -eq 0 ] || fail "failed upload must not reach GC"
  grep -Fq "attempt=${expected_attempts}/3 status=${statuses##*,}" "${upload_failure_case}/out" || fail "expected terminal upload status"
}

for status in 255 124 141; do
  for statuses in "${status},0" "${status},${status},0"; do
    queue_job run_upload_retry_case "$status" "$statuses"
  done
done

for statuses in 255,255,255 124,124,124 141,141,141 7 130 137 143 124,143; do
  queue_job run_upload_failure_case "$statuses"
done

wait_all_jobs

upload_corrupt_case="${TMPDIR}/upload-corrupt"
prepare_remote_case "$upload_corrupt_case"
REMOTE_REACH_GC=1 REMOTE_UPLOAD_STATUSES=0 REMOTE_UPLOAD_CORRUPT=1 \
  run_remote_case "$upload_corrupt_case"
grep -Fq 'runner sha mismatch' "${upload_corrupt_case}/out" || fail "successful SSH must not bypass checksum validation"
[ "$(< "${upload_corrupt_case}/upload-count")" -eq 1 ] || fail "checksum failure must not retry upload"
[ ! -e "${upload_corrupt_case}/uploads/runner" ] || fail "corrupt upload must not publish an executable"
[ -z "$(find "${upload_corrupt_case}/uploads" -type f -name 'runner.*')" ] || fail "verification failure must clean up its candidate"
[ ! -e "${upload_corrupt_case}/manifest.json" ] || fail "corrupt upload must not publish a manifest"
[ "$(< "${upload_corrupt_case}/gc-count")" -eq 0 ] || fail "corrupt upload must not reach GC"

# Reuse the private compile input for manifest metadata, but never send either
# file to metal. A mismatched input must be rejected before any SSH call.
cli_input="${TMPDIR}/cli-compile-input"
cli_manifest="${TMPDIR}/cli-install-metadata.json"
mkdir -p "$cli_input"
printf 'bundled CLI fixture\n' > "${cli_input}/package.tgz"
cli_sha=$(sha256sum "${cli_input}/package.tgz" | awk '{print $1}')
cli_size=$(stat -c '%s' "${cli_input}/package.tgz")
jq -n --arg sha "$cli_sha" --argjson size "$cli_size" '{
  commitSha: "abc",
  package: {path: "package.tgz", sha256: $sha, size: $size},
  versions: {cli: "9.353.0", piAgentRuntime: "1.36.0", piSdk: "0.86.1+okou.0123456789ab"}
}' > "$cli_manifest"
metadata_case="${TMPDIR}/embedded-cli-metadata"
prepare_remote_case "$metadata_case"
GUEST_CLI_PATH="${cli_input}/package.tgz" GUEST_CLI_MANIFEST_PATH="$cli_manifest" \
  REMOTE_REACH_GC=1 REMOTE_GC_STATUSES=0 REMOTE_UPLOAD_STATUSES=0 REMOTE_COMPLETE=1 \
  run_remote_case "$metadata_case"
[ "$(< "${metadata_case}/upload-count")" -eq 1 ] || fail "compile input metadata must keep a single runner upload"
jq -e --arg sha "$cli_sha" '
  .okouCli == {
    cliVersion: "9.353.0",
    piAgentRuntimeVersion: "1.36.0",
    piSdkVersion: "0.86.1+okou.0123456789ab",
    packageSha256: $sha
  }
' "${metadata_case}/manifest.json" > /dev/null || fail "image manifest must describe the validated embedded CLI"

printf 'tampered\n' > "${cli_input}/package.tgz"
tampered_case="${TMPDIR}/embedded-cli-tampered"
prepare_remote_case "$tampered_case"
GUEST_CLI_PATH="${cli_input}/package.tgz" GUEST_CLI_MANIFEST_PATH="$cli_manifest" run_remote_case "$tampered_case"
grep -q 'embedded CLI compile input does not match' "${tampered_case}/err" || fail "tampered compile input must fail"
[ ! -s "${tampered_case}/ssh.log" ] || fail "tampered compile input must fail before SSH"

echo "prepare-runner-image-test: ok"
