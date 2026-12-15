#!/usr/bin/env bash
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
helper="$repo_root/.github/scripts/runner/run-native-test.py"
system_timeout=$(command -v timeout)
test_root=$(mktemp -d)
destination="/tmp/okou-native-stage-test-$$"
rootfs_destination="/tmp/runner-rootfs-process-test-0$$-1-x86_64"
cleanup() {
  for pid_file in "$test_root"/*/writer.pid; do
    [ -f "$pid_file" ] || continue
    kill -TERM -- "-$(cat "$pid_file")" 2>/dev/null || true
  done
  rm -rf -- "$destination" "$destination".upload.*
  rm -rf -- "$rootfs_destination" "$rootfs_destination".upload.*
  rm -rf -- "$test_root"
}
trap cleanup EXIT

assert_stage_removed() {
  if compgen -G "$destination.upload.*" >/dev/null; then
    echo "staging directory leaked after $1" >&2
    return 1
  fi
}

assert_exited() {
  local case_dir=$1 role=$2 initial current pid
  local -a initial_fields current_fields
  IFS= read -r initial < "$case_dir/$role.stat"
  pid=${initial%% *}
  if IFS= read -r current 2>/dev/null < "/proc/$pid/stat"; then
    # Compare start times to identify the original process. A reaper may
    # still have an exited process in its table after staging has returned.
    read -r -a initial_fields <<< "${initial##*) }"
    read -r -a current_fields <<< "${current##*) }"
    if [[ ${current_fields[19]} != "${initial_fields[19]}" ||
      ${current_fields[0]} == Z || ${current_fields[0]} == X ]]; then
      return 0
    fi
    echo "staging $role $pid is still running (state=${current_fields[0]})" >&2
  elif [[ -d /proc/$pid ]]; then
    echo "could not read the staging $role's process state: $pid" >&2
  else
    return 0
  fi
  cat "$case_dir/out" >&2
  return 1
}

mkdir "$test_root/bin"
cat >"$test_root/test binary" <<'BINARY'
#!/usr/bin/env bash
echo native-test
BINARY
chmod +x "$test_root/test binary"

cat >"$test_root/bin/ssh" <<'SSH'
#!/usr/bin/env bash
set -euo pipefail
record_process() {
  local role=$1 pid=$2 stat
  IFS= read -r stat < "/proc/$pid/stat"
  printf '%s\n' "$stat" > "$CASE_DIR/$role.stat"
}

await_cancellation() {
  record_process "$1" "$$"
  record_process supervisor "$PPID"
  exec 3<> "$CASE_DIR/hold"
  echo ready > "$CASE_DIR/ready"
  read -r _ <&3
}

# Exercise cancellation both before and after a caller can be submitted.
if [ "${!#}" = true ]; then
  if [ -e "$CASE_DIR/setup.stat" ]; then exit 0; fi
  case "$SCENARIO" in
    probe-cancelled) await_cancellation setup ;;
    recovery-cancelled) exit 255 ;;
  esac
  exit 0
fi
if [ "$SCENARIO" = recovery-cancelled ] && [ "${!#}" = metal@host.vm3.ai ]; then
  await_cancellation setup
  exit 0
fi
if [ "$1" = -n ]; then
  [ "$2" = metal@host.vm3.ai ]
  shift 2
  if [ "$*" = "uname -m" ]; then echo x86_64; exit 0; fi
  # Cancel the in-flight removal before it reaches the host. The final
  # request must still release both the upload directory and executable.
  if [ "$SCENARIO" = cleanup-cancelled ] && [ ! -e "$CASE_DIR/cleanup.stat" ]; then
    await_cancellation cleanup
  fi
  if [[ "$*" == "rm -f -- "* ]]; then
    echo cleanup >> "$CASE_DIR/releases"
    if [ "$SCENARIO" = cleanup-failed ]; then exit 255; fi
    if [[ "$SCENARIO" == durable-* ]]; then exit 0; fi
    exec sh -c "$*"
  fi
  sh -c "$*"
  case "$SCENARIO" in
    mkdir-cancelled)
      # A setup request still in flight can create the directory after
      # removal has succeeded. Open read/write in case it already exited.
      echo removed 1<> "$CASE_DIR/hold"
      touch "$CASE_DIR/removed"
      ;;
    cleanup-cancelled) echo cleanup >> "$CASE_DIR/releases" ;;
    guarded-cancelled)
      trap 'exit 143' TERM
      record_process cleanup "$$"
      record_process cleanup-supervisor "$PPID"
      read -r _ < "$CASE_DIR/hold"
      ;;
  esac
  exit 0
fi
[ "$1" = metal@host.vm3.ai ]
if [[ "$SCENARIO" == durable-* ]]; then
  # Hold the durable worker upload after native staging. Its driver can
  # exit while this guard is still stopping, or block on a new EXIT request.
  case "$2" in
    *native-test-stage*) cat >/dev/null ;;
    *"/worker.sh"*)
      trap '' TERM
      await_cancellation transfer
      ;;
    "rm -rf -- "*)
      record_process cleanup "$$"
      record_process cleanup-supervisor "$PPID"
      if [ "$SCENARIO" = durable-cleanup-blocked ]; then
        exec 3<> "$CASE_DIR/hold"
        read -r _ <&3
      fi
      ;;
    *) exit 1 ;;
  esac
  exit 0
fi
if [ "$SCENARIO" = mkdir-cancelled ]; then
  trap '' TERM
  await_cancellation setup
  sh -c "$2"
  exit 0
fi
if [[ "$2" == *" native-chunk /tmp/"* ]]; then
  read -r path _ <<<"${2##* native-chunk }"
  index=${path##*.}
  printf '%s\n' "$index" >> "$CASE_DIR/chunks"
  case "$SCENARIO" in
    chunk-corrupt) head -c 3 | sh -c "$2"; exit $? ;;
  esac
  if [ "$index" = 1 ] && [ "$SCENARIO" = chunk-reset ]; then
    tries=$(grep -Fxc -- "$index" "$CASE_DIR/chunks")
    if [ "$tries" -lt 3 ]; then
      head -c 1048576 | sh -c "$2" || true
      echo 1048576 >> "$CASE_DIR/bytes"
      exit 255
    fi
  fi
  stat -Lc %s "/proc/$$/fd/0" >> "$CASE_DIR/bytes"
elif [ "$SCENARIO" = guarded-cancelled ]; then
  # Let setup complete. Only the chunk itself counts as an upload.
  sh -c "$2"
  exit 0
fi

count=0
if [ -f "$CASE_DIR/count" ]; then count=$(cat "$CASE_DIR/count"); fi
count=$((count + 1))
echo "$count" > "$CASE_DIR/count"
case "$SCENARIO" in
  rootfs-cancelled | rootfs-handoff | cleanup-failed)
    if [ "$2" = sh ]; then
      cmp "$TEST_BIN" "$ROOTFS_DESTINATION"
      echo submitted >> "$CASE_DIR/launches"
      # The transport fails before the test can install its EXIT trap.
      exit 255
    fi
    sh -c "$2"
    if [[ "$2" == *" native-test-stage /tmp/"* || "$2" == *" native-publish /tmp/"* ]]; then
      cmp "$TEST_BIN" "$ROOTFS_DESTINATION"
      if [ "$SCENARIO" = rootfs-cancelled ]; then exit 143; fi
      if [ "$SCENARIO" = cleanup-failed ]; then exit 17; fi
    fi
    exit 0
    ;;
  publish-cancelled)
    sh -c "$2"
    if [[ "$2" == *" native-publish /tmp/"* ]]; then await_cancellation transfer; fi
    exit 0
    ;;
  permanent) exit 7 ;;
  exhausted) exit 255 ;;
  cancelled | guarded-cancelled)
    if [ "$2" = sh ]; then touch "$CASE_DIR/launched"; exit 1; fi
    if [ "$SCENARIO" = guarded-cancelled ]; then
      # Require the guard to finish escalating its separate caller group.
      trap '' TERM
    else
      trap 'exit 143' TERM
    fi
    await_cancellation transfer
    ;;
  guarded-timeout)
    if [ "$count" -eq 1 ]; then
      trap 'exit 143' TERM
      record_process transfer "$$"
      read -r _ < "$CASE_DIR/hold"
    fi
    ;;
  corrupt)
    head -c 3 | sh -c "$2"
    exit $?
    ;;
  pipe)
    if [ "$count" -eq 1 ]; then
      head -c 3 | sh -c "$2" || true
      exit 141
    fi
    ;;
  late-writer)
    if [ "$count" -eq 1 ]; then
      # Real remote program waits with a partial candidate after its SSH
      # client has failed; second transfer will publish before it resumes.
      cat > "$CASE_DIR/input"
      timeout --kill-after=1s 20s bash -c '
        {
          head -c 3 "$CASE_DIR/input"
          read -r _ < "$CASE_DIR/release"
          printf "stale truncated data"
        } | sh -c "$1" || true
        echo done > "$CASE_DIR/done"
      ' late-writer "$2" > "$CASE_DIR/late.log" 2>&1 &
      echo "$!" > "$CASE_DIR/writer.pid"
      exit 255
    fi
    sh -c "$2"
    if ! timeout --kill-after=1s 20s bash -c '
      echo release > "$CASE_DIR/release"
      read -r _ < "$CASE_DIR/done"
    '; then
      echo 'late writer did not complete its fixture handshake' >&2
      exit 1
    fi
    exit 0
    ;;
esac
sh -c "$2"
if [ "$SCENARIO" = lost-ack ] && [ "$count" -eq 1 ]; then exit 255; fi
SSH
chmod +x "$test_root/bin/ssh"

assert_checksum_rejection() {
  local log=$1 expected=$2
  if ! grep -Fxq -- "$expected" "$log"; then
    cat "$log" >&2
    echo "missing checksum rejection: $expected" >&2
    exit 1
  fi
}

for scenario in success pipe lost-ack late-writer corrupt permanent exhausted; do
  case_dir="$test_root/$scenario"
  mkdir "$case_dir"
  if [[ "$scenario" == late-writer ]]; then
    mkfifo "$case_dir/release" "$case_dir/done"
  fi
  rm -f -- "$destination"
  status=0
  PATH="$test_root/bin:$PATH" CASE_DIR="$case_dir" SCENARIO="$scenario" \
    python3 "$helper" "$test_root/test binary" metal@host.vm3.ai "$destination" \
    touch "$case_dir/launched" \
    >"$case_dir/out" 2>&1 || status=$?
  case "$scenario" in
    corrupt)
      expected=1
      attempts=1
      ;;
    permanent)
      expected=7
      attempts=1
      ;;
    exhausted)
      expected=255
      attempts=3
      ;;
    success)
      expected=0
      attempts=1
      ;;
    *)
      expected=0
      attempts=2
      ;;
  esac
  if [ "$status" -ne "$expected" ]; then
    cat "$case_dir/out" >&2
    echo "unexpected staging result for $scenario: $status" >&2
    exit 1
  fi
  test "$(cat "$case_dir/count")" -eq "$attempts"
  case "$scenario" in
    corrupt) assert_checksum_rejection "$case_dir/out" "native test binary checksum mismatch" ;;
    late-writer) assert_checksum_rejection "$case_dir/late.log" "native test binary checksum mismatch" ;;
  esac
  if [ "$status" -eq 0 ]; then
    test -e "$case_dir/launched"
    cmp "$test_root/test binary" "$destination"
    test -x "$destination"
  else
    test ! -e "$case_dir/launched"
    test ! -e "$destination"
  fi
  rm -f "$case_dir/writer.pid"
done

large="$test_root/large-binary"
ln -s "$large" "$test_root/linked-binary"
case_dir="$test_root/chunk-reset"
mkdir "$case_dir"
cp "$test_root/test binary" "$large"
# Two full chunks and a short tail cover publication with the minimum chunk count.
size=$((129 * 1024 * 1024 + 37))
truncate -s "$size" "$large"
started=$SECONDS
if ! PATH="$test_root/bin:$PATH" CASE_DIR="$case_dir" SCENARIO=chunk-reset \
  python3 "$helper" "$test_root/linked-binary" metal@host.vm3.ai "$destination" \
  cmp "$large" "$destination" >"$case_dir/out" 2>&1; then
  cat "$case_dir/out" >&2
  exit 1
fi
cmp "$large" "$destination"
test -x "$destination"
# The initial chunk must not be sent again when the second resets.
printf '%s\n' 0 1 1 1 2 | cmp - "$case_dir/chunks"
expected_bytes=$((size + 2 * 1048576))
test "$(awk '{bytes += $1} END {print bytes}' "$case_dir/bytes")" -eq "$expected_bytes"
assert_stage_removed chunk-reset
printf 'chunk-reset: %s bytes, 5 chunk attempts, %s seconds\n' \
  "$expected_bytes" "$((SECONDS - started))"
rm -f -- "$destination"

case_dir="$test_root/chunk-corrupt"
mkdir "$case_dir"
status=0
PATH="$test_root/bin:$PATH" CASE_DIR="$case_dir" SCENARIO=chunk-corrupt \
  python3 "$helper" "$large" metal@host.vm3.ai "$destination" false >"$case_dir/out" 2>&1 || status=$?
if [ "$status" -ne 1 ]; then
  cat "$case_dir/out" >&2
  echo "corrupt chunk returned unexpected status: $status" >&2
  exit 1
fi
test "$(wc -l <"$case_dir/chunks")" -eq 1
assert_checksum_rejection "$case_dir/out" "native test chunk checksum mismatch"
test ! -e "$destination"
assert_stage_removed chunk-corrupt

# Failure on either side of publication must release the executable once.
yq -r '.jobs.runner-rootfs-process-test.steps[] | select(.name == "Run rootfs process ownership tests on metal") | .run' \
  "$repo_root/.github/workflows/crates.yml" > "$test_root/rootfs.sh"
rootfs_step=(env METAL_USER=metal AWS_METAL_RUNNER_HOSTS=host.vm3.ai RUNNER_HOST_GROUP_ID=x86_64
  JOB_REF=fixture GITHUB_RUN_ID="0$$" GITHUB_RUN_ATTEMPT=1 ROOTFS_DESTINATION="$rootfs_destination"
  bash -eo pipefail "$test_root/rootfs.sh")
cd "$repo_root"
for scenario in rootfs-cancelled rootfs-handoff cleanup-failed; do
  case_dir="$test_root/$scenario"
  mkdir "$case_dir"
  binary="$test_root/test binary"
  expected=143
  if [ "$scenario" = rootfs-handoff ]; then binary=$large; expected=255; fi
  if [ "$scenario" = cleanup-failed ]; then expected=17; fi
  status=0
  PATH="$test_root/bin:$PATH" CASE_DIR="$case_dir" SCENARIO="$scenario" TEST_BIN="$binary" \
    "${rootfs_step[@]}" >"$case_dir/out" 2>&1 || status=$?
  if [ "$status" -ne "$expected" ]; then
    cat "$case_dir/out" >&2
    echo "$scenario returned $status, expected $expected" >&2
    exit 1
  fi
  test "$(wc -l < "$case_dir/releases")" -eq 1
  if [ "$scenario" = rootfs-handoff ]; then
    test "$(wc -l < "$case_dir/launches")" -eq 1
    if compgen -G "$rootfs_destination.upload.*" >/dev/null; then
      echo 'handoff leaked private staging files' >&2
      exit 1
    fi
  else
    test "$(cat "$case_dir/count")" -eq 1
    test ! -e "$case_dir/launches"
  fi
  if [ "$scenario" = cleanup-failed ]; then
    grep -Fq 'cleanup unconfirmed' "$case_dir/out"
    rm -f -- "$rootfs_destination"
  else
    test ! -e "$rootfs_destination"
  fi
done

# A real guard timeout must allow exactly one verified retry.
case_dir="$test_root/guarded-timeout"
mkdir -p "$case_dir/state" "$test_root/guard-bin"
mkfifo "$case_dir/hold"
ln -s "$repo_root/.github/scripts/runner/cloudflare-ssh-command.sh" "$test_root/guard-bin/ssh"
rm -f -- "$destination"
status=0
export OKOU_CLOUDFLARE_SSH_REAL_SSH="$test_root/bin/ssh"
export OKOU_CLOUDFLARE_SSH_SCRIPTS_DIR="$repo_root/.github/scripts/runner"
PATH="$test_root/guard-bin:$PATH" \
  CASE_DIR="$case_dir" SCENARIO=guarded-timeout OKOU_CLOUDFLARE_SSH_OPERATION_TIMEOUT_SECONDS=2 \
  OKOU_CLOUDFLARE_SSH_STATE_DIR="$case_dir/state" RUNNER_TEMP="$case_dir" \
  python3 "$helper" "$test_root/test binary" metal@host.vm3.ai "$destination" true \
  >"$case_dir/out" 2>&1 || status=$?
if [ "$status" -ne 0 ]; then
  cat "$case_dir/out" >&2
  echo "guarded transfer deadline did not recover: $status" >&2
  exit 1
fi
test "$(cat "$case_dir/count")" -eq 2
cmp "$test_root/test binary" "$destination"
assert_exited "$case_dir" transfer

# Cancellation retires the external transfer rather than submitting again.
check_cancellation() {
  local scenario=$1 bin=$2 binary=$3 case_dir="$test_root/$1" owner ready_marker status=0
  local -a command=(python3 -B "${4:-$helper}" "$binary" metal@host.vm3.ai "$destination" touch "$case_dir/launched")
  if [ "$scenario" = cancelled ]; then
    # Signal the workflow entry PID, including the shell-to-owner handoff.
    command=("${rootfs_step[@]}")
  elif [[ "$scenario" == durable-* ]]; then
    command=(env METAL_USER=metal HOST=host.vm3.ai JOB_REF=fixture
      GITHUB_RUN_ID="0$$" GITHUB_RUN_ATTEMPT=1 DEFAULT_ROOTFS_HASH="$(printf '%064d' 0)"
      OKOU_CLOUDFLARE_SSH_OPERATION_TIMEOUT_SECONDS=10
      crates/sandbox-firecracker/tests/native/runner-behavior-host-cpu-fairness.sh)
  fi
  mkdir -p "$case_dir/state" "$case_dir/tmp"
  mkfifo "$case_dir/hold" "$case_dir/ready"
  rm -f -- "$destination"
  PATH="$test_root/$bin:$PATH" CASE_DIR="$case_dir" SCENARIO="$scenario" TMPDIR="$case_dir/tmp" \
    OKOU_CLOUDFLARE_SSH_STATE_DIR="$case_dir/state" RUNNER_TEMP="$case_dir" \
    TEST_BIN="$binary" "${command[@]}" \
    >"$case_dir/out" 2>&1 &
  owner=$!
  # read -t cannot bound the shell's preceding FIFO open if the child exits early.
  if ! ready_marker=$("$system_timeout" --kill-after=1s 10s head -n 1 "$case_dir/ready") || [ "$ready_marker" != ready ]; then
    kill -TERM "$owner" 2>/dev/null || true
    wait "$owner" 2>/dev/null || true
    cat "$case_dir/out" >&2
    echo "staging did not become ready for $scenario" >&2
    exit 1
  fi
  kill -TERM "$owner"
  wait "$owner" || status=$?
  if [ "$status" -ne 143 ]; then
    cat "$case_dir/out" >&2
    echo "$scenario transfer returned $status, expected 143" >&2
    exit 1
  fi
  assert_exited "$case_dir" supervisor
  test ! -e "$case_dir/launched"
  test ! -e "$rootfs_destination"
  case "$scenario" in
    durable-*)
      assert_exited "$case_dir" transfer
      assert_exited "$case_dir" cleanup
      assert_exited "$case_dir" cleanup-supervisor
      test "$(wc -l < "$case_dir/releases")" -eq 1
      ;;
    cleanup-cancelled)
      assert_exited "$case_dir" cleanup
      test "$(wc -l < "$case_dir/releases")" -eq 1
      ;;
    publish-cancelled)
      assert_exited "$case_dir" transfer
      ;;
    mkdir-cancelled)
      assert_exited "$case_dir" setup
      test -e "$case_dir/removed"
      ;;
    probe-cancelled | recovery-cancelled)
      assert_exited "$case_dir" setup
      test ! -e "$case_dir/count"
      if compgen -G "$case_dir/state/*.probe.*" >/dev/null; then
        echo "temporary probe files leaked after $scenario" >&2
        return 1
      fi
      ;;
    cancelled | guarded-cancelled)
      assert_exited "$case_dir" transfer
      test "$(cat "$case_dir/count")" -eq 1
      if [ "$scenario" = guarded-cancelled ]; then
        assert_exited "$case_dir" cleanup
        assert_exited "$case_dir" cleanup-supervisor
        grep -Fq 'staging cleanup unconfirmed' "$case_dir/out"
      fi
      ;;
  esac
  test ! -e "$destination"
  if [[ "$scenario" == publish-cancelled || "$scenario" == cleanup-cancelled ]]; then
    printf '%s\n' 0 1 2 | cmp - "$case_dir/chunks"
  fi
  assert_stage_removed "$scenario"
  rmdir "$case_dir/tmp"
}
check_cancellation cancelled bin "$test_root/test binary"
check_cancellation probe-cancelled guard-bin "$test_root/test binary"
check_cancellation recovery-cancelled guard-bin "$test_root/test binary"
check_cancellation mkdir-cancelled guard-bin "$large"
# Keep the real chunk boundary in chunk-reset above. These two checkpoints
# need a completed multi-chunk upload inside the readiness deadline.
small="$test_root/small-chunked-binary"
cp "$test_root/test binary" "$small"
truncate -s $((129 * 1024 + 37)) "$small"
small_helper="$repo_root/.github/scripts/tests/fixtures/stage-small-chunks.py"
check_cancellation publish-cancelled bin "$small" "$small_helper"
check_cancellation cleanup-cancelled bin "$small" "$small_helper"
check_cancellation guarded-cancelled guard-bin "$large"
check_cancellation durable-cancelled guard-bin "$test_root/test binary"
check_cancellation durable-cleanup-blocked guard-bin "$test_root/test binary"
echo 'stage-native-test-binary: verified publication, isolated writers and cancellation passed'
