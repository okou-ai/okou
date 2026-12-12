#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../../.." && pwd)"
WORKER="$REPO_ROOT/crates/sandbox-firecracker/tests/native/runner-behavior-guest-rpc.sh"
TEST_ROOT=$(mktemp -d)
trap 'rm -rf -- "$TEST_ROOT"' EXIT
mkdir -p "$TEST_ROOT/bin"

cat >"$TEST_ROOT/bin/ssh" <<'SSH'
#!/usr/bin/env bash
set -euo pipefail
if [ "$1" = -n ]; then shift; fi
shift
if [ "$#" -eq 1 ] && [[ "$1" == *native-test-stage* ]]; then
  command_source=${1//\/tmp\/runner-guest-rpc-${JOB_REF}-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}/"$RPC_CASE/remote-bin"}
  bash -c "$command_source"
  exit 0
fi
if [ "$1" = "rm -f -- /tmp/runner-guest-rpc-${JOB_REF}-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}" ]; then
  rm -f -- "$RPC_CASE/remote-bin"
  exit 0
fi
[ "$1" = sudo ] && [ "$2" = bash ] && [ "$3" = -s ] && [ "$4" = -- ]
shift 4
shift # uploaded binary path
source_text=$(cat)
source_text=${source_text//\/var\/lib\/vm0-runner/"$RPC_CASE/fixtures"}
bash -s -- "$RPC_CASE/remote-bin" "$@" <<<"$source_text"
printf 'submitted\n' >> "$RPC_CASE/submissions"
if [ "${RPC_LOST_RESPONSE:-0}" = 1 ]; then exit 255; fi
SSH
cat >"$TEST_ROOT/bin/systemctl" <<'SYSTEMCTL'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"$RPC_CASE/cleanup"
SYSTEMCTL
cat >"$TEST_ROOT/bin/systemd-run" <<'SYSTEMD_RUN'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$@" >"$RPC_CASE/launch"
case " $* " in
  *" --property=RuntimeMaxSec=180 "*) ;;
  *) exit 90 ;;
esac
case " $* " in
  *" --ignored --exact packaged_helper_completes_over_fresh_restored_and_reused_firecracker --nocapture --test-threads=1 ") ;;
  *) exit 91 ;;
esac
rootfs_seen=false
snapshot_seen=false
for argument in "$@"; do
  case "$argument" in
    --setenv=OKOU_TEST_RPC_ROOTFS=*) test -s "${argument#*=*=}"; rootfs_seen=true ;;
    --setenv=OKOU_TEST_RPC_SNAPSHOT_DIR=*) test -s "${argument#*=*=}/snapshot.bin"; snapshot_seen=true ;;
  esac
done
test "$rootfs_seen" = true && test "$snapshot_seen" = true
# Both image locks must remain held throughout native execution.
for lock in "$RPC_CASE/fixtures/locks/"*; do
  if flock --exclusive --nonblock "$lock" true; then exit 92; fi
done
exit "$RPC_NATIVE_STATUS"
SYSTEMD_RUN
cat >"$TEST_ROOT/native-test" <<'TEST_BIN'
#!/usr/bin/env bash
set -euo pipefail
test "$*" = '--ignored --list'
echo 'packaged_helper_completes_over_fresh_restored_and_reused_firecracker: test'
TEST_BIN
chmod +x "$TEST_ROOT/bin/"* "$TEST_ROOT/native-test"
ROOTFS_HASH=$(printf 'a%.0s' {1..64})
SNAPSHOT_HASH=$(printf 'b%.0s' {1..64})
FC_VERSION=$(sed -n 's/^pub const FIRECRACKER_VERSION: &str = "\([^"]*\)";$/\1/p' "$REPO_ROOT/crates/runner/src/deps.rs")
KERNEL_VERSION=$(sed -n 's/^pub const KERNEL_VERSION: &str = "\([^"]*\)";$/\1/p' "$REPO_ROOT/crates/runner/src/deps.rs")

for scenario in success native-failure lost-response; do
  native_status=0
  lost_response=0
  expected_status=0
  if [ "$scenario" = native-failure ]; then native_status=42; expected_status=42; fi
  if [ "$scenario" = lost-response ]; then lost_response=1; expected_status=255; fi
  case_dir="$TEST_ROOT/case-$scenario"
  fixture_dir="$case_dir/fixtures"
  snapshot_dir="$fixture_dir/images/$ROOTFS_HASH/snapshots/$SNAPSHOT_HASH"
  mkdir -p "$fixture_dir/firecracker/$FC_VERSION" "$fixture_dir/locks" "$snapshot_dir"
  for fixture in "$fixture_dir/firecracker/$FC_VERSION/firecracker" \
    "$fixture_dir/firecracker/$FC_VERSION/vmlinux-$KERNEL_VERSION" \
    "$fixture_dir/images/$ROOTFS_HASH/rootfs.ext4" \
    "$snapshot_dir/snapshot.bin" "$snapshot_dir/memory.bin" "$snapshot_dir/cow.img"; do
    printf 'immutable fixture\n' >"$fixture"
  done
  status=0
  env PATH="$TEST_ROOT/bin:$PATH" RPC_CASE="$case_dir" RPC_NATIVE_STATUS="$native_status" RPC_LOST_RESPONSE="$lost_response" \
    METAL_USER=test HOST=test JOB_REF=pr-123 DEFAULT_ROOTFS_HASH="$ROOTFS_HASH" \
    DEFAULT_SNAPSHOT_HASH="$SNAPSHOT_HASH" TEST_BIN="$TEST_ROOT/native-test" \
    GITHUB_RUN_ID=17 GITHUB_RUN_ATTEMPT=2 bash "$WORKER" || status=$?
  test "$status" -eq "$expected_status"
  if [ "$native_status" -eq 0 ]; then test "$(wc -l < "$case_dir/submissions")" -eq 1; fi
  test -s "$case_dir/launch" && test -s "$case_dir/cleanup"
  test ! -e "$case_dir/remote-bin"
  test ! -e "$fixture_dir/guest-rpc-tests/pr-123-17-2"
  test "$(cat "$fixture_dir/images/$ROOTFS_HASH/rootfs.ext4")" = 'immutable fixture'
  for lock in "$fixture_dir/locks/"*; do
    flock --exclusive --nonblock "$lock" true
  done
done

if env PATH="$TEST_ROOT/bin:$PATH" METAL_USER=test HOST=test JOB_REF=../escape \
  DEFAULT_ROOTFS_HASH="$ROOTFS_HASH" DEFAULT_SNAPSHOT_HASH="$SNAPSHOT_HASH" \
  TEST_BIN="$TEST_ROOT/native-test" GITHUB_RUN_ID=17 GITHUB_RUN_ATTEMPT=2 \
  bash "$WORKER"; then
  echo 'unsafe artifact identity accepted' >&2
  exit 1
fi

ruby -ryaml - "$REPO_ROOT/.github/workflows/crates.yml" <<'RUBY'
jobs = YAML.load_file(ARGV.fetch(0)).fetch('jobs')
native = jobs.fetch('guest-rpc-firecracker-test')
raise 'native test must follow its compiled binary and architecture selection' unless %w[detect runner-host-groups guest-rpc-firecracker-build].all? { |owner| native.fetch('needs').include?(owner) }
raise 'container steps require Bash' unless native.dig('defaults', 'run', 'shell') == 'bash'
validation = native.fetch('steps').index { |step| step['run'] == 'bash .github/scripts/runner/runner-native-test-artifact.sh validate' }
ssh_setup = native.fetch('steps').index { |step| step['uses'] == './.github/actions/setup-ssh-tunnel' }
raise 'native artifact must be validated before contacting metal' unless validation && ssh_setup && validation < ssh_setup
%w[rootfs snapshot].each do |kind|
  launch = native.fetch('steps').find { |step| step['run'] == 'exec bash crates/sandbox-firecracker/tests/native/runner-behavior-guest-rpc.sh' }
  expected = "${{ steps.manifest.outputs.selected-#{kind}-hash }}"
  raise "wrong #{kind} source" unless launch.fetch('env').fetch("DEFAULT_#{kind.upcase}_HASH") == expected
end
raise 'native target must match its architecture matrix' unless native.dig('env', 'TARGET_TRIPLE') == '${{ matrix.target }}'
gate = jobs.fetch('ci-gate-crates')
raise 'missing native gate dependency' unless gate.fetch('needs').include?('guest-rpc-firecracker-test')
raise 'native failure must block' unless gate.fetch('steps').any? { |step| step.fetch('run', '').include?('check_result "guest-rpc-firecracker-test"') }
RUBY
echo 'PASS: native RPC selection, image locks, failure propagation and cleanup'
