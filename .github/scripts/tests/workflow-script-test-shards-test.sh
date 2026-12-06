#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUNNER="${SCRIPT_DIR}/run-workflow-script-test-shard.sh"
TEST_ROOT="$(mktemp -d)"
TESTS_DIR="${TEST_ROOT}/tests"
MANIFEST="${TEST_ROOT}/manifest"
EXECUTION_LOG="${TEST_ROOT}/execution.log"
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

mkdir -p "$TESTS_DIR"
cat > "${TESTS_DIR}/alpha-test.sh" <<'SCRIPT'
#!/usr/bin/env bash
printf 'alpha\n' >> "$EXECUTION_LOG"
SCRIPT
cat > "${TESTS_DIR}/beta-test.sh" <<'SCRIPT'
#!/usr/bin/env bash
printf 'beta\n' >> "$EXECUTION_LOG"
SCRIPT

run_runner() {
  WORKFLOW_SCRIPT_TESTS_DIR="$TESTS_DIR" \
    WORKFLOW_SCRIPT_TEST_MANIFEST="$MANIFEST" \
    WORKFLOW_SCRIPT_TEST_SHARD_COUNT=2 \
    EXECUTION_LOG="$EXECUTION_LOG" \
    "$RUNNER" "$@"
}

expect_failure() {
  local expected=$1
  shift
  local output
  if output="$(run_runner "$@" 2>&1)"; then
    fail "expected shard runner to fail"
  fi
  if [[ "$output" != *"$expected"* ]]; then
    fail "expected failure containing '${expected}', got: ${output}"
  fi
}

cat > "$MANIFEST" <<'MANIFEST'
1 alpha-test.sh
2 beta-test.sh
MANIFEST
run_runner --validate-only >/dev/null

: > "$EXECUTION_LOG"
run_runner 1 >/dev/null
run_runner 2 >/dev/null
if [[ "$(LC_ALL=C sort "$EXECUTION_LOG")" != $'alpha\nbeta' ]]; then
  fail "valid shards must execute every test exactly once"
fi

cat > "$MANIFEST" <<'MANIFEST'
1 alpha-test.sh
2 alpha-test.sh
MANIFEST
expect_failure "tests assigned more than once" --validate-only

cat > "$MANIFEST" <<'MANIFEST'
1 alpha-test.sh
2 gamma-test.sh
MANIFEST
expect_failure "tests missing from manifest: beta-test.sh" --validate-only

cat > "$MANIFEST" <<'MANIFEST'
1 alpha-test.sh
2 beta-test.sh
2 gamma-test.sh
MANIFEST
expect_failure "unknown tests in manifest: gamma-test.sh" --validate-only

cat > "$MANIFEST" <<'MANIFEST'
1 alpha-test.sh
3 beta-test.sh
MANIFEST
expect_failure "invalid shard: 3" --validate-only

cat > "$MANIFEST" <<'MANIFEST'
1 alpha-test.sh
1 beta-test.sh
MANIFEST
expect_failure "shard 2 has no tests" --validate-only

cat > "${TESTS_DIR}/beta-test.sh" <<'SCRIPT'
#!/usr/bin/env bash
exit 23
SCRIPT
cat > "$MANIFEST" <<'MANIFEST'
1 alpha-test.sh
2 beta-test.sh
MANIFEST
status=0
run_runner 2 >/dev/null 2>&1 || status=$?
if [[ "$status" -ne 23 ]]; then
  fail "test failure status must propagate, got ${status}"
fi

# Exercise default discovery across real owner-relative paths in an isolated
# checkout layout, including execution from an unrelated working directory.
repo="$TEST_ROOT/repository"
ci="$repo/.github/scripts"
native="crates/runner/tests/behavior/tests/owned-test.sh"
mkdir -p "$ci/tests" "$repo/crates/runner/tests/behavior/tests" \
  "$repo/crates/sandbox-firecracker/tests/native/tests" \
  "$repo/crates/nbd-cow/tests/infrastructure" \
  "$repo/crates/kerberos-worker/tests/infrastructure"
cp "$RUNNER" "$ci/run-workflow-script-test-shard.sh"
cp "$TESTS_DIR/alpha-test.sh" "$ci/tests/alpha-test.sh"
cat > "$repo/$native" <<'SCRIPT'
#!/usr/bin/env bash
printf 'native\n' >> "$EXECUTION_LOG"
exit "${NATIVE_STATUS:-0}"
SCRIPT
printf '1 alpha-test.sh\n2 %s\n' "$native" > "$ci/workflow-script-test-shards.txt"
run_owned() {
  (
    cd "$TEST_ROOT"
    unset WORKFLOW_SCRIPT_TESTS_DIR WORKFLOW_SCRIPT_TEST_MANIFEST
    WORKFLOW_SCRIPT_TEST_SHARD_COUNT=2 EXECUTION_LOG="$EXECUTION_LOG" \
      bash "$ci/run-workflow-script-test-shard.sh" "$@"
  )
}
: > "$EXECUTION_LOG"
run_owned --validate-only >/dev/null
run_owned 1 >/dev/null
run_owned 2 >/dev/null
[[ "$(LC_ALL=C sort "$EXECUTION_LOG")" == $'alpha\nnative' ]] \
  || fail "owner-relative shards must execute every suite exactly once"
status=0
NATIVE_STATUS=37 run_owned 2 >/dev/null 2>&1 || status=$?
[[ "$status" -eq 37 ]] || fail "native failure status must propagate, got $status"

for invalid in "${native%/*}/../owned-test.sh" \
  "${native%/*}/nested/owned-test.sh" "/$native"; do
  printf '1 alpha-test.sh\n2 %s\n' "$invalid" > "$ci/workflow-script-test-shards.txt"
  if run_owned --validate-only >/dev/null 2>&1; then
    fail "invalid native path accepted: $invalid"
  fi
done
printf '1 alpha-test.sh\n2 %s\n' "$native" > "$ci/workflow-script-test-shards.txt"
printf '#!/usr/bin/env bash\nexit 0\n' > "${repo}/${native%/*}/unregistered-test.sh"
if run_owned --validate-only >/dev/null 2>&1; then
  fail "unregistered native suite was omitted"
fi
rm "${repo}/${native%/*}/unregistered-test.sh" "$repo/$native"
if run_owned --validate-only >/dev/null 2>&1; then
  fail "missing native suite was accepted"
fi

for invalid_jobs in 0 -1 abc; do
  WORKFLOW_SCRIPT_TEST_JOBS="$invalid_jobs" expect_failure "invalid jobs" --validate-only
done

# Verify parallel execution truly overlaps sibling tests, caps nested
# internal concurrency, preserves non-interleaved group/timing output, and
# propagates exact non-zero exit codes without launching queued tests.
parallel_dir="${TEST_ROOT}/parallel-tests"
parallel_manifest="${TEST_ROOT}/parallel-manifest"
mkdir -p "$parallel_dir"
fifo_a="${TEST_ROOT}/fifo-a"
fifo_b="${TEST_ROOT}/fifo-b"
mkfifo "$fifo_a" "$fifo_b"

cat > "${parallel_dir}/first-test.sh" <<SCRIPT
#!/usr/bin/env bash
set -euo pipefail
printf 'first-internal=%s\n' "\${WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS:-unset}"
printf 'a\n' > "${fifo_a}"
IFS= read -r peer < "${fifo_b}"
[ "\$peer" = "b" ]
printf 'first-done\n'
SCRIPT

cat > "${parallel_dir}/second-test.sh" <<SCRIPT
#!/usr/bin/env bash
set -euo pipefail
printf 'second-internal=%s\n' "\${WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS:-unset}"
IFS= read -r peer < "${fifo_a}"
[ "\$peer" = "a" ]
printf 'b\n' > "${fifo_b}"
# Parallel workers must restore default SIGINT disposition so tests can trap INT.
caught_int=0
trap 'caught_int=1' INT
kill -INT \$\$
[ "\$caught_int" -eq 1 ]
printf 'second-done\n'
SCRIPT

cat > "$parallel_manifest" <<'MANIFEST'
1 first-test.sh
1 second-test.sh
MANIFEST

parallel_output="$(
  WORKFLOW_SCRIPT_TESTS_DIR="$parallel_dir" \
    WORKFLOW_SCRIPT_TEST_MANIFEST="$parallel_manifest" \
    WORKFLOW_SCRIPT_TEST_SHARD_COUNT=1 \
    WORKFLOW_SCRIPT_TEST_JOBS=2 \
    "$RUNNER" 1
)"
[[ "$parallel_output" == *"first-internal=2"* ]] \
  || fail "parallel shard runner must default WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS=2"
[[ "$parallel_output" == *"second-internal=2"* ]] \
  || fail "parallel shard runner must export WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS=2 to all workers"
[[ "$parallel_output" == *"::group::first-test.sh"* && "$parallel_output" == *"::group::second-test.sh"* ]] \
  || fail "parallel shard runner must emit group headers for each test"
[[ "$parallel_output" == *"::notice title=Workflow script timing::first-test.sh:"* ]] \
  || fail "parallel shard runner must emit timing notice for first-test.sh"
[[ "$parallel_output" == *"::notice title=Workflow script timing::second-test.sh:"* ]] \
  || fail "parallel shard runner must emit timing notice for second-test.sh"

queued_marker="${TEST_ROOT}/queued-ran"
cat > "${parallel_dir}/first-test.sh" <<'SCRIPT'
#!/usr/bin/env bash
exit 29
SCRIPT
cat > "${parallel_dir}/second-test.sh" <<'SCRIPT'
#!/usr/bin/env bash
sleep 0.1
exit 0
SCRIPT
cat > "${parallel_dir}/third-test.sh" <<SCRIPT
#!/usr/bin/env bash
touch "${queued_marker}"
SCRIPT
cat > "$parallel_manifest" <<'MANIFEST'
1 first-test.sh
1 second-test.sh
1 third-test.sh
MANIFEST

status=0
WORKFLOW_SCRIPT_TESTS_DIR="$parallel_dir" \
  WORKFLOW_SCRIPT_TEST_MANIFEST="$parallel_manifest" \
  WORKFLOW_SCRIPT_TEST_SHARD_COUNT=1 \
  WORKFLOW_SCRIPT_TEST_JOBS=2 \
  "$RUNNER" 1 >/dev/null 2>&1 || status=$?
if [[ "$status" -ne 29 ]]; then
  fail "parallel shard runner must propagate exact failure exit status, got ${status}"
fi
if [[ -e "$queued_marker" ]]; then
  fail "parallel shard runner must not start queued tests after an earlier failure"
fi

# Verify SIGTERM cancellation retires active parallel child test processes
# instead of leaving them orphaned.
cancel_dir="${TEST_ROOT}/cancel-tests"
cancel_manifest="${TEST_ROOT}/cancel-manifest"
cancel_ready_fifo="${TEST_ROOT}/cancel-ready.fifo"
cancel_pid_file="${TEST_ROOT}/cancel-child.pid"
mkdir -p "$cancel_dir"
mkfifo "$cancel_ready_fifo"
cat > "${cancel_dir}/blocking-test.sh" <<SCRIPT
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "\$\$" > "${cancel_pid_file}"
printf 'ready\n' > "${cancel_ready_fifo}"
sleep 30 &
child_sleep=\$!
trap 'kill "\$child_sleep" 2>/dev/null || true; wait "\$child_sleep" 2>/dev/null || true; exit 143' TERM
wait "\$child_sleep"
SCRIPT
cat > "$cancel_manifest" <<'MANIFEST'
1 blocking-test.sh
MANIFEST

WORKFLOW_SCRIPT_TESTS_DIR="$cancel_dir" \
  WORKFLOW_SCRIPT_TEST_MANIFEST="$cancel_manifest" \
  WORKFLOW_SCRIPT_TEST_SHARD_COUNT=1 \
  WORKFLOW_SCRIPT_TEST_JOBS=2 \
  "$RUNNER" 1 >/dev/null 2>&1 &
cancel_runner_pid=$!
IFS= read -r ready_line < "$cancel_ready_fifo"
[[ "$ready_line" == "ready" ]] || fail "blocking worker did not signal readiness"
blocking_child_pid="$(<"$cancel_pid_file")"
kill -TERM "$cancel_runner_pid"
cancel_status=0
wait "$cancel_runner_pid" || cancel_status=$?
if [[ "$cancel_status" -ne 143 ]]; then
  fail "SIGTERM on parallel shard runner must exit 143, got ${cancel_status}"
fi
if kill -0 "$blocking_child_pid" 2>/dev/null; then
  kill -KILL "$blocking_child_pid" 2>/dev/null || true
  fail "SIGTERM on parallel shard runner left child test process ${blocking_child_pid} orphaned"
fi

echo "workflow-script-test-shards-test: ok"
