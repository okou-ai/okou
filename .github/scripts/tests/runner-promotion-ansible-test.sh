#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/../../.." && pwd)"
ansible_config="$repo_root/ansible/ansible.cfg"
inventory="$script_dir/fixtures/runner-promotion-local.ini"
promote_playbook="$repo_root/ansible/playbooks/promote-runner.yml"
rollback_playbook="$repo_root/ansible/playbooks/rollback-runner.yml"
gc_task="$repo_root/ansible/tasks/garbage-collect-runner.yml"
release_workflow="$repo_root/.github/workflows/release-please.yml"

for command in ansible ansible-playbook jq yq; do
  if ! command -v "$command" >/dev/null; then
    echo "$command is required" >&2
    exit 1
  fi
done

assert_contains() {
  local file=$1
  local expected=$2
  if ! grep -Fq -- "$expected" "$file"; then
    echo "expected ${file} to contain: ${expected}" >&2
    cat "$file" >&2
    exit 1
  fi
}

assert_line_count() {
  local file=$1
  local expected=$2
  local pattern=$3
  local actual
  actual=$(grep -Fxc -- "$pattern" "$file" || true)
  if [ "$actual" -ne "$expected" ]; then
    echo "expected ${file} to contain ${expected} exact line(s): ${pattern}; got ${actual}" >&2
    cat "$file" >&2
    exit 1
  fi
}

assert_tree_contains() {
  local dir=$1
  local expected=$2
  if ! grep -RFq -- "$expected" "$dir"; then
    echo "expected files under ${dir} to contain: ${expected}" >&2
    find "$dir" -type f -maxdepth 1 -print -exec cat {} \; >&2
    exit 1
  fi
}

case "$(uname -m)" in
  x86_64)
    runner_target=x86_64-unknown-linux-musl
    ;;
  aarch64)
    runner_target=aarch64-unknown-linux-musl
    ;;
  *)
    echo "unsupported test architecture: $(uname -m)" >&2
    exit 1
    ;;
esac

tmp="$(mktemp -d)"
bg_pids=()
cleanup() {
  if (( ${#bg_pids[@]} > 0 )); then
    kill "${bg_pids[@]}" 2>/dev/null || true
    wait "${bg_pids[@]}" 2>/dev/null || true
  fi
  rm -rf "$tmp"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

python_bin="$(command -v python3)"
test_home="$tmp/home"
base_data_dir="$tmp/base-vm0-runner"
base_fake_bin="$base_data_dir/fake-bin"
runner_release=v999.0.0
mkdir -p \
  "$test_home" \
  "$base_fake_bin"

fake_runner="$tmp/fake-runner"
cat > "$fake_runner" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

host_dir="$(cd "$(dirname "$0")/../.." && pwd)"
data_dir="$(dirname "$host_dir")"
invocation_log="$data_dir/runner-invocations"
printf '%s\n' "$*" >> "$invocation_log"

case "${1:-}" in
  service)
    case "${2:-}" in
      install)
        [[ "$*" == *" --env-from-stdin" ]] || exit 45
        [[ "$(cat)" == $'AXIOM_TOKEN_SESSIONS=fixture-production=token\nAXIOM_TOKEN_TELEMETRY=fixture-prod-telemetry=token\nAXIOM_DATASET_SUFFIX=prod' ]] || exit 45
        exit 0
        ;;
      wait-running)
        if [ -f "$data_dir/fail-wait-running" ]; then
          echo "target readiness failed" >&2
          exit 41
        fi
        exit 0
        ;;
      drain)
        service_name=${4:-}
        if [ -f "$host_dir/fail-drain-$service_name" ]; then
          echo "drain acknowledgement timed out for $service_name" >&2
          exit 42
        fi
        exit 0
        ;;
      stop)
        exit 0
        ;;
    esac
    ;;
  build)
    printf '%s\n' rootfs_hash=fixture-rootfs snapshot_hash=fixture-snapshot
    exit 0
    ;;
  config | doctor | gc | setup)
    exit 0
    ;;
esac

echo "unexpected runner invocation: $*" >&2
exit 1
EOF
chmod +x "$fake_runner"
for host in runner-promotion-a runner-promotion-b; do
  runner_bin_dir="$base_data_dir/$host/bin/$runner_release"
  mkdir -p "$runner_bin_dir" "$base_data_dir/$host/runners/$runner_release"
  cp "$fake_runner" "$runner_bin_dir/runner"
done

fake_systemctl="$base_fake_bin/systemctl"
cat > "$fake_systemctl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

data_dir="$(cd "$(dirname "$0")/.." && pwd)"

if [ -f "$data_dir/fail-service-discovery" ]; then
  echo "systemctl discovery unavailable" >&2
  exit 43
fi

case "${1:-}" in
  show)
    echo inactive
    ;;
  list-units)
    cat <<'UNITS'
vm0-runner-v999.0.0.service loaded active running VM0 target
vm0-runner-v100.0.0.service loaded active running VM0 old running
vm0-runner-v101.0.0.service loaded activating start VM0 old activating
UNITS
    ;;
  list-unit-files)
    cat <<'UNITS'
vm0-runner-v999.0.0.service enabled
vm0-runner-v102.0.0.service enabled
UNITS
    ;;
  *)
    echo "unexpected systemctl invocation: $*" >&2
    exit 44
    ;;
esac
EOF
chmod +x "$fake_systemctl"

assert_contains "$promote_playbook" "include_tasks: ../tasks/garbage-collect-runner.yml"
assert_contains "$rollback_playbook" "include_tasks: ../tasks/garbage-collect-runner.yml"
if grep -Fq -- "flock" "$gc_task"; then
  echo "shared GC task must rely on runner-owned serialization" >&2
  cat "$gc_task" >&2
  exit 1
fi

prepare_case_data_dir() {
  local case_dir=$1
  cp -a "$base_data_dir" "$case_dir"
  mkdir -p "$case_dir/home"
}

run_production_playbook() {
  local case_data_dir=$1 playbook=$2 output=$3
  shift 3
  HOME="$case_data_dir/home" \
    PATH="$case_data_dir/fake-bin:$PATH" \
    ANSIBLE_CONFIG="$ansible_config" \
    ANSIBLE_NOCOLOR=1 \
    AXIOM_TOKEN_SESSIONS=fixture-production=token \
    AXIOM_TOKEN_TELEMETRY=fixture-prod-telemetry=token \
    ansible-playbook \
      -i "$inventory" \
      --forks 2 \
      -e "ansible_python_interpreter=$python_bin" \
      -e "data_dir=$case_data_dir/{{ inventory_hostname }}" \
      -e "runner_host_env_file=$case_data_dir/host.env" \
      -e "runner_version=999.0.0" \
      -e "runner_target=$runner_target" \
      -v "$@" "$playbook" >"$output" 2>&1 </dev/null
}

run_promotion() {
  run_production_playbook "$1" "$promote_playbook" "$2" -e "promotion_warning_dir=$3"
}

# Run the four independent playbook scenarios in two concurrent pairs (isolated
# fixture directories) so parallel shard runs stay within 4 vCPUs.
drain_data_dir="$tmp/case-drain"
prepare_case_data_dir "$drain_data_dir"
touch "$drain_data_dir/runner-promotion-a/fail-drain-v101.0.0"
drain_warning_dir="$tmp/drain-warnings"
mkdir -p "$drain_warning_dir"
run_promotion "$drain_data_dir" "$tmp/drain-warning-output" "$drain_warning_dir" &
drain_pid=$!
bg_pids+=("$drain_pid")

discovery_data_dir="$tmp/case-discovery"
prepare_case_data_dir "$discovery_data_dir"
touch "$discovery_data_dir/fail-service-discovery"
discovery_warning_dir="$tmp/discovery-warnings"
mkdir -p "$discovery_warning_dir"
run_promotion "$discovery_data_dir" "$tmp/discovery-warning-output" "$discovery_warning_dir" &
discovery_pid=$!
bg_pids+=("$discovery_pid")

if ! wait "$drain_pid"; then
  cat "$tmp/drain-warning-output" >&2
  exit 1
fi
if ! wait "$discovery_pid"; then
  cat "$tmp/discovery-warning-output" >&2
  exit 1
fi
bg_pids=()

readiness_data_dir="$tmp/case-readiness"
prepare_case_data_dir "$readiness_data_dir"
touch "$readiness_data_dir/fail-wait-running"
readiness_warning_dir="$tmp/readiness-warnings"
mkdir -p "$readiness_warning_dir"
run_promotion "$readiness_data_dir" "$tmp/readiness-failure-output" "$readiness_warning_dir" &
readiness_pid=$!
bg_pids+=("$readiness_pid")

rollback_data_dir="$tmp/case-rollback"
prepare_case_data_dir "$rollback_data_dir"
run_production_playbook "$rollback_data_dir" "$rollback_playbook" "$tmp/rollback-output" \
  -e rollback_mode=graceful -e official_runner_secret=test -e api_url=https://api.example.test &
rollback_pid=$!
bg_pids+=("$rollback_pid")

drain_invocation_log="$drain_data_dir/runner-invocations"
if grep -Fq -e 'fixture-production=token' -e 'fixture-prod-telemetry=token' "$drain_invocation_log" "$tmp/drain-warning-output"; then
  echo "Axiom token appeared in Runner arguments or promotion output" >&2
  exit 1
fi

assert_line_count "$drain_invocation_log" 2 \
  "gc --keep-latest 6 --protect-version $runner_release"
assert_line_count "$drain_invocation_log" 4 "doctor --name $runner_release"
assert_line_count "$drain_invocation_log" 2 \
  "service wait-running --name $runner_release --timeout-secs 300"
assert_line_count "$drain_invocation_log" 0 "service drain --name $runner_release"
for old_release in v100.0.0 v101.0.0 v102.0.0; do
  assert_line_count "$drain_invocation_log" 2 "service drain --name $old_release"
done
jq -es '
  length == 1 and (.[0] | length == 1 and (.[0] |
    .host == "runner-promotion-a" and
    .service == "vm0-runner-v101.0.0.service" and .version == "v101.0.0" and
    .state == "drain_failed" and .error == "drain acknowledgement timed out for v101.0.0"
  ))
' "$drain_warning_dir"/*.json >/dev/null

discovery_invocation_log="$discovery_data_dir/runner-invocations"
assert_line_count "$discovery_invocation_log" 0 "service drain --name v100.0.0"
assert_line_count "$discovery_invocation_log" 2 \
  "gc --keep-latest 6 --protect-version $runner_release"
assert_tree_contains "$discovery_warning_dir" '"service": "vm0-runner-*.service"'
assert_tree_contains "$discovery_warning_dir" '"state": "enumeration_failed"'
assert_tree_contains "$discovery_warning_dir" '"error": "systemctl discovery unavailable"'

if wait "$readiness_pid"; then
  echo "target readiness failure unexpectedly succeeded" >&2
  cat "$tmp/readiness-failure-output" >&2
  exit 1
fi
readiness_invocation_log="$readiness_data_dir/runner-invocations"
assert_contains "$tmp/readiness-failure-output" \
  "Runner $runner_release failed readiness or health checks."
assert_line_count "$readiness_invocation_log" 2 \
  "service stop --name $runner_release --force --cleanup failed-start"
for old_release in v100.0.0 v101.0.0 v102.0.0; do
  assert_line_count "$readiness_invocation_log" 0 "service drain --name $old_release"
done
assert_line_count "$readiness_invocation_log" 0 \
  "gc --keep-latest 6 --protect-version $runner_release"

if ! wait "$rollback_pid"; then
  cat "$tmp/rollback-output" >&2
  exit 1
fi
bg_pids=()
rollback_invocation_log="$rollback_data_dir/runner-invocations"
assert_line_count "$rollback_invocation_log" 1 \
  "service install --name $runner_release --config $rollback_data_dir/runner-promotion-a/runners/$runner_release/runner.yaml --env-from-stdin"
assert_line_count "$rollback_invocation_log" 1 \
  "service install --name $runner_release --config $rollback_data_dir/runner-promotion-b/runners/$runner_release/runner.yaml --env-from-stdin"
if grep -Fq -e 'fixture-production=token' -e 'fixture-prod-telemetry=token' "$rollback_invocation_log" "$tmp/rollback-output"; then
  echo "Axiom token appeared in Runner arguments or rollback output" >&2
  exit 1
fi

assert_contains "$release_workflow" \
  "steps.promote-runner.outputs.has_warnings != 'true'"
assert_contains "$release_workflow" \
  "steps.promote-runner.outputs.has_warnings == 'true'"

promotion_script="$(
  yq -r '.jobs.promote-runner-production.steps[] | select(.id == "promote-runner") | .run' \
    "$release_workflow"
)"
workflow_fake_bin="$tmp/workflow-fake-bin"
mkdir -p "$workflow_fake_bin"
cat > "$workflow_fake_bin/ansible-playbook" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

[[ "$AXIOM_TOKEN_SESSIONS" == fixture-production=token ]]
[[ "$AXIOM_TOKEN_TELEMETRY" == fixture-prod-telemetry=token ]]
[[ "$*" != *fixture-production=token* && "$*" != *fixture-prod-telemetry=token* ]]

case "$PROMOTION_WORKFLOW_CASE" in
  empty)
    ;;
  warnings)
    cp "$PROMOTION_TEST_WARNING_SOURCE/"*.json "$RUNNER_TEMP/runner-promotion-warnings/"
    ;;
  missing-directory)
    rmdir "$RUNNER_TEMP/runner-promotion-warnings"
    ;;
  *)
    echo "unexpected workflow test case: $PROMOTION_WORKFLOW_CASE" >&2
    exit 1
    ;;
esac
EOF
chmod +x "$workflow_fake_bin/ansible-playbook"

run_promotion_workflow() (
  local case_name=$1
  local work_dir="$tmp/workflow-$case_name"
  mkdir -p "$work_dir"
  cd "$repo_root"
  PATH="$workflow_fake_bin:$PATH" \
    RUNNER_TEMP="$work_dir" \
    GITHUB_OUTPUT="$work_dir/output" \
    GITHUB_STEP_SUMMARY="$work_dir/summary" \
    RUNNER_HOSTS=promotion-test \
    AWS_METAL_RUNNER_USER=runner-test \
    SENTRY_DSN_RUNNER='' \
    AXIOM_TOKEN_SESSIONS=fixture-production=token \
    AXIOM_TOKEN_TELEMETRY=fixture-prod-telemetry=token \
    RUNNER_VERSION=999.0.0 \
    RUNNER_TARGET="$runner_target" \
    PROMOTION_WORKFLOW_CASE="$case_name" \
    PROMOTION_TEST_WARNING_SOURCE="$discovery_warning_dir" \
    bash --noprofile --norc -e -o pipefail -c "$promotion_script" >"$work_dir/log" 2>&1
)

for workflow_case in empty warnings; do
  if ! run_promotion_workflow "$workflow_case"; then
    cat "$tmp/workflow-$workflow_case/log" >&2
    exit 1
  fi
done
assert_line_count "$tmp/workflow-empty/output" 1 'has_warnings=false'
assert_line_count "$tmp/workflow-warnings/output" 1 'has_warnings=true'
assert_contains "$tmp/workflow-warnings/summary" '## Runner promotion warnings'
assert_contains "$tmp/workflow-warnings/summary" \
  '"error": "systemctl discovery unavailable"'
for host in runner-promotion-a runner-promotion-b; do
  assert_contains "$tmp/workflow-warnings/summary" "\"host\": \"$host\""
done

if run_promotion_workflow missing-directory; then
  echo "warning discovery failure unexpectedly succeeded" >&2
  cat "$tmp/workflow-missing-directory/log" >&2
  exit 1
fi
if [ -s "$tmp/workflow-missing-directory/output" ]; then
  echo "warning discovery failure must not publish a success output" >&2
  cat "$tmp/workflow-missing-directory/output" >&2
  exit 1
fi

echo "runner-promotion-ansible-test: ok"
