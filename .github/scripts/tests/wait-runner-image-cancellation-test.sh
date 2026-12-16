#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
test_dir=$(mktemp -d)
bg_pids=()
bg_logs=()
cleanup() {
  if (( ${#bg_pids[@]} > 0 )); then
    kill "${bg_pids[@]}" 2>/dev/null || true
    wait "${bg_pids[@]}" 2>/dev/null || true
  fi
  rm -rf "$test_dir"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -p "$test_dir/bin"

fail() { echo "FAIL: $1" >&2; exit 1; }

cat >"$test_dir/bin/gh" <<'PY'
#!/usr/bin/env python3
import json, os, sys
from pathlib import Path

args = sys.argv[1:]
endpoint = next((a for a in args if a.startswith('repos/') or a == 'graphql'), '')
case = os.environ['MOCK_CASE']
base = Path(os.environ['MOCK_ROOT'])
with (base / 'gh.log').open('a') as f:
    f.write(' '.join(args) + '\n')

def respond(body, code=200, headers=''):
    print(f'HTTP/2.0 {code} Fixture\r\n{headers}\r\n' + json.dumps(body))
    if code >= 400:
        print(f'gh: fixture HTTP {code}', file=sys.stderr)
        sys.exit(1)

if endpoint == 'repos/okou-ai/okou/actions/runs/777/force-cancel':
    assert '--method' in args and args[args.index('--method') + 1] == 'POST'
    (base / 'cancelled').write_text(endpoint)
    if case == 'cancel-denied': respond({}, 403)
    if case == 'cancel-conflict': respond({}, 409)
    respond({}, 202)
elif endpoint == 'repos/okou-ai/okou/actions/runs/777':
    count_file = base / 'run-count'
    count = int(count_file.read_text()) + 1 if count_file.exists() else 1
    count_file.write_text(str(count))
    if case == 'initial-run-rate-limited' and count == 1: respond({}, 429, 'Retry-After: 1\r\n')
    if case in ['authority-restored-during-run-retry', 'authority-restored-during-run-transient']:
        if count == 2:
            if case.endswith('-retry'): respond({}, 429, 'Retry-After: 60\r\n')
            respond({}, 503)
        if count > 2: (base / 'ownership-restored').touch()
    event = os.environ['GITHUB_EVENT_NAME']
    branch = os.environ['GITHUB_REF'].removeprefix('refs/heads/') if event == 'merge_group' else os.environ['GITHUB_HEAD_REF']
    run = {'id':777, 'run_attempt':1, 'event':event, 'status':'in_progress',
           'head_sha':os.environ['LOOKUP_SHA'], 'head_branch':branch,
           'repository':{'full_name':'okou-ai/okou'}, 'head_repository':{'full_name':'okou-ai/okou'},
           'path':'.github/workflows/turbo.yml'}
    if case.startswith(('crates-', 'reopen-')): run['path'] = '.github/workflows/crates.yml'
    if case == 'wrong-workflow': run['path'] = '.github/workflows/runner-image.yml'
    if case == 'other-repository': run['repository']['full_name'] = 'other/repo'
    if case == 'other-pr': run['head_branch'] = 'gh-readonly-queue/main/pr-999-' + 'a'*40
    if case == 'wrong-sha': run['head_sha'] = 'c'*40
    if case == 'new-attempt' or (case == 'attempt-changed' and count > 1): run['run_attempt'] = 2
    if case == 'invalid-status': run['status'] = 'unknown'
    if case == 'cancel-conflict' and (base / 'cancelled').exists():
        run.update(status='completed', conclusion='cancelled')
    respond(run)
elif '/git/ref/' in endpoint:
    count_file = base / 'ref-count'
    count = int(count_file.read_text()) + 1 if count_file.exists() else 1
    count_file.write_text(str(count))
    if case == 'owner-restored' and count == 1: respond({}, 404)
    if case == 'ref-denied': respond({}, 403)
    if case in ['authority-restored-during-run-retry', 'authority-restored-during-run-transient'] and not (base / 'ownership-restored').exists(): respond({}, 404)
    if case == 'final-ref-rate-limited' and count == 2: respond({}, 429, 'Retry-After: 1\r\n')
    if case in ['missing-ref', 'crates-missing-ref', 'attempt-changed', 'cancel-denied', 'cancel-conflict', 'no-interruption', 'near-deadline', 'initial-run-rate-limited', 'final-ref-rate-limited']: respond({}, 404)
    if case == 'rate-limited':
        flag = base / 'rate-limit'
        if not flag.exists():
            flag.touch()
            respond({}, 429, 'Retry-After: 1\r\n')
        respond({}, 404)
    sha = 'c'*40 if case == 'changed-ref' else os.environ['GITHUB_SHA']
    if case == 'malformed-ref': sha = 'invalid'
    respond({'ref':os.environ['GITHUB_REF'], 'object':{'type':'commit','sha':sha}})
elif endpoint == 'graphql':
    state = 'CLOSED' if case == 'closed-pr' else 'OPEN'
    sha = 'c'*40 if case in ['changed-pr', 'crates-changed-pr'] else os.environ['LOOKUP_SHA']
    reopenings = []
    if case.startswith('reopen-') and (case != 'reopen-during-download' or (base / 'downloaded').exists()):
        reopenings = [{'createdAt':'2026-10-12T09:00:00Z'}]
    body = {'data':{'repository':{'pullRequest':{'state':state,'headRefOid':sha,
             'timelineItems':{'nodes':reopenings},
             'isInMergeQueue':case == 'queued-pr','headRepository':{'nameWithOwner':'okou-ai/okou'}}}}}
    if case == 'pr-query-error': body = {'errors':[{'message':'fixture'}]}
    respond(body)
elif case.startswith('reopen-'):
    env = os.environ
    name = f"runner-image-manifest-{env['TARGET']}-{env['HEAD_SHA']}-{env['JOB_REF']}"
    if '/actions/workflows/runner-image.yml/runs?' in endpoint:
        def producer(run, created, status, conclusion=None):
            return dict(id=run, event='pull_request', head_branch=env['GITHUB_HEAD_REF'],
                        head_repository={'full_name':env['GITHUB_REPOSITORY']}, pull_requests=[],
                        head_sha=env['LOOKUP_SHA'], created_at=created, status=status,
                        conclusion=conclusion, html_url=f'https://example.test/run/{run}')

        runs = [producer(42, '2026-10-12T08:00:00Z', 'completed', 'failure')]
        if case != 'reopen-no-producer':
            current = producer(43, '2026-10-12T09:00:00Z', 'in_progress')
            if case == 'reopen-failure':
                current.update(status='completed', conclusion='failure')
            runs.append(current)
        other = producer(44, '2026-10-12T09:00:01Z', 'completed', 'cancelled')
        other['pull_requests'] = [{'number':999}]
        respond({'workflow_runs':runs + [other]})
    elif '/actions/artifacts?' in endpoint:
        def artifact(run, key, created):
            return dict(workflow_run={'id':run}, name=key, expired=False, created_at=created)

        # Even a late upload by the old producer cannot revive its binary directory.
        old_upload = '2026-10-12T09:04:00Z' if case == 'reopen-reuse' else '2026-10-12T08:05:00Z'
        artifacts = [artifact(42, name, old_upload),
                     artifact(43, name.replace('aarch64', 'x86_64'), '2026-10-12T09:03:00Z')]
        if case == 'reopen-reuse' or (case in ('reopen-overlap', 'reopen-during-download')
                                     and int((base / 'clock').read_text()) >= 1030):
            image = base / 'images/rootfs'
            snapshot = image / 'snapshots/snapshot'
            snapshot.mkdir(parents=True, exist_ok=True)
            (image / 'rootfs.ext4').touch()
            (snapshot / 'snapshot.bin').touch()
            binary = base / 'bin/pr-123-image-43/runner'
            binary.parent.mkdir(parents=True, exist_ok=True)
            binary.touch(mode=0o755)
            artifacts.append(artifact(43, name, '2026-10-12T09:02:00Z'))
        respond({'artifacts':artifacts})
    elif args[:2] == ['run', 'download']:
        run = int(args[2])
        (base / 'downloaded').touch()
        guests = json.loads(Path(env['GUEST_INVENTORY']).read_text())
        manifest = dict(schemaVersion=1, headSha=env['HEAD_SHA'], jobRef=env['JOB_REF'],
                        target=env['TARGET'], profile=env['PROFILE'],
                        binDir=f'/var/lib/vm0-runner/bin/pr-123-image-{run}',
                        runnerDir='/var/lib/vm0-runner/runners/pr-123', runnerSha256='a'*64,
                        guestSha256={g['binary']:'b'*64 for g in guests},
                        hosts={'fixture':{'rootfsHash':'rootfs','snapshotHash':'snapshot'}})
        (Path(args[args.index('-D') + 1]) / 'manifest.json').write_text(json.dumps(manifest))
    else:
        sys.exit(64)
elif '/actions/artifacts?' in endpoint:
    respond({'artifacts':[]})
elif '/actions/workflows/runner-image.yml/runs?' in endpoint:
    conclusion = 'failure' if case == 'producer-failed' else 'cancelled'
    respond({'workflow_runs':[{'id':42,'status':'completed','conclusion':conclusion,
             'created_at':'2026-10-12T08:00:00Z','html_url':'https://example.test/run/42'}]})
else:
    print('unexpected fixture API operation: ' + endpoint, file=sys.stderr)
    sys.exit(64)
PY

cat >"$test_dir/bin/date" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[ "$*" = '+%s' ]
cat "$MOCK_ROOT/clock"
SH
cat >"$test_dir/bin/sleep" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [ -f "$MOCK_ROOT/cancelled" ] && [ "$MOCK_CASE" != no-interruption ]; then
  kill -TERM "$PPID"
  exit 0
fi
now=$(cat "$MOCK_ROOT/clock")
echo "$((now + $1))" >"$MOCK_ROOT/clock"
SH
chmod +x "$test_dir/bin/gh" "$test_dir/bin/date" "$test_dir/bin/sleep"

build_sha=$(printf 'a%.0s' {1..40})
pr_sha=$(printf 'b%.0s' {1..40})
run_case() {
  local case=$1 event=${2:-merge_group}
  local case_dir="$test_dir/$case" lookup_sha="$build_sha" ref="refs/heads/gh-readonly-queue/main/pr-123-$build_sha"
  local wait_seconds=1800 poll_seconds=0
  if [[ "$case" == reopen-* ]]; then wait_seconds=90; poll_seconds=30; fi
  if [ "$case" = near-deadline ]; then wait_seconds=1; fi
  mkdir -p "$case_dir"
  echo 1000 >"$case_dir/clock"
  if [ "$event" = pull_request ]; then lookup_sha=$pr_sha; ref=refs/pull/123/merge; fi
  env -i PATH="$test_dir/bin:$PATH" GH_TOKEN=fixture MOCK_ROOT="$case_dir" MOCK_CASE="$case" \
    GITHUB_REPOSITORY=okou-ai/okou GITHUB_RUN_ID=777 GITHUB_RUN_ATTEMPT=1 \
    GITHUB_EVENT_NAME="$event" GITHUB_REF="$ref" GITHUB_HEAD_REF=fixture-head GITHUB_SHA="$build_sha" \
    HEAD_SHA="$build_sha" LOOKUP_SHA="$lookup_sha" JOB_REF=pr-123 METAL_HOSTS=fixture TARGET=aarch64-unknown-linux-musl \
    PROFILE=vm0/default OUTPUT_DIR="$case_dir/output" GITHUB_OUTPUT="$case_dir/outputs" \
    GUEST_INVENTORY="$root/crates/runner/guest-binaries.json" SELECTED_HOST=fixture \
    CONSUMER_CANCEL_WAIT_SECONDS=5 TIMEOUT_SECONDS="$wait_seconds" POLL_SECONDS="$poll_seconds" \
    bash "$root/.github/scripts/runner/wait-runner-image.sh" >"$case_dir/stdout" 2>"$case_dir/stderr"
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
case_slot=0

drain_oldest() {
  local pid="${bg_pids[0]}"
  local log="${bg_logs[0]}"
  if ! wait "$pid"; then
    cat "$log" >&2
    exit 1
  fi
  bg_pids=("${bg_pids[@]:1}")
  bg_logs=("${bg_logs[@]:1}")
}

wait_all_cases() {
  while (( ${#bg_pids[@]} > 0 )); do
    drain_oldest
  done
}

queue_case() {
  local kind=$1 case=$2 event=$3
  case_slot=$((case_slot + 1))
  local worker_log="$test_dir/worker-${case_slot}.log"
  (
    set -euo pipefail
    local status=0
    case "$kind" in
      ready)
        local dir="$test_dir/$case" bin rootfs snapshot
        run_case "$case" "$event" || { cat "$dir/stderr" >&2; fail "$case failed"; }
        bin=$(sed -n 's/^bin-dir=//p' "$dir/outputs")
        rootfs=$(sed -n 's/^selected-rootfs-hash=//p' "$dir/outputs")
        snapshot=$(sed -n 's/^selected-snapshot-hash=//p' "$dir/outputs")
        [[ -f "$dir/images/$rootfs/rootfs.ext4" && -f "$dir/images/$rootfs/snapshots/$snapshot/snapshot.bin" &&
           -x "$dir/${bin#/var/lib/vm0-runner/}/runner" ]] ||
          fail "$case released missing native inputs: $bin $rootfs $snapshot"
        if [ "$case" = reopen-reuse ]; then
          [ "$(cat "$dir/clock")" = 1000 ] || fail "current image should be reusable immediately"
        fi
        ;;
      obsolete)
        if run_case "$case" "$event"; then fail "obsolete $case must await interruption, never succeed"; else status=$?; fi
        [ "$status" -eq 143 ] || fail "$case must terminate through the external cancellation signal (got $status)"
        [ "$(cat "$test_dir/$case/cancelled")" = 'repos/okou-ai/okou/actions/runs/777/force-cancel' ] || fail "wrong native cancellation target"
        [ ! -s "$test_dir/$case/outputs" ] || fail "cancelled wait must not emit manifest outputs"
        ;;
      retain-failure)
        if run_case "$case" "$event"; then fail "$case must retain its failure, never pass"; else status=$?; fi
        [ "$status" -eq 1 ] || fail "unexpected $case status: $status"
        [ ! -f "$test_dir/$case/cancelled" ] || fail "$case must not cancel a native run"
        if [ "$case" = producer-failed ]; then
          grep -q 'conclusion=failure' "$test_dir/producer-failed/stderr" || fail "true producer failure must be preserved"
        fi
        ;;
      not-success)
        if run_case "$case" "$event"; then fail "$case must not become success"; else status=$?; fi
        [ "$status" -eq 1 ] || fail "unexpected $case status: $status"
        [ ! -s "$test_dir/$case/outputs" ] || fail "$case must not emit manifest outputs"
        if [ "$case" = no-interruption ]; then
          grep -q 'did not interrupt obsolete consumer' "$test_dir/no-interruption/stderr" || fail "accepted cancellation still needs interruption"
        fi
        if [ "$case" = reopen-failure ]; then
          grep -q 'conclusion=failure: https://example.test/run/43' "$test_dir/$case/stderr" || fail "lost current producer failure"
        fi
        if [ "$case" = reopen-no-producer ]; then
          grep -q 'deadline' "$test_dir/$case/stderr" || fail "earlier failure must not end discovery"
        fi
        ;;
      push)
        if run_case push push; then fail "push dependency cancellation must not pass"; fi
        [ ! -f "$test_dir/push/cancelled" ] || fail "must not cancel a production/staging run"
        if grep -q 'actions/runs/777 ' "$test_dir/push/gh.log"; then fail "push must skip native consumer inspection"; fi
        ;;
    esac
  ) >"$worker_log" 2>&1 &
  bg_pids+=("$!")
  bg_logs+=("$worker_log")
  if (( ${#bg_pids[@]} >= max_jobs )); then
    drain_oldest
  fi
}

for case in reopen-overlap reopen-reuse reopen-during-download; do
  queue_case ready "$case" pull_request
done
queue_case not-success reopen-failure pull_request
queue_case not-success reopen-no-producer pull_request

for case in missing-ref changed-ref rate-limited changed-pr closed-pr queued-pr cancel-conflict near-deadline crates-missing-ref crates-changed-pr initial-run-rate-limited final-ref-rate-limited; do
  event=merge_group
  case "$case" in *-pr) event=pull_request ;; esac
  queue_case obsolete "$case" "$event"
done

for case in current current-pr producer-failed wrong-workflow other-repository other-pr wrong-sha new-attempt attempt-changed invalid-status ref-denied malformed-ref pr-query-error owner-restored authority-restored-during-run-retry authority-restored-during-run-transient; do
  event=merge_group
  case "$case" in current-pr|pr-query-error) event=pull_request ;; esac
  queue_case retain-failure "$case" "$event"
done

for case in cancel-denied no-interruption; do
  queue_case not-success "$case" merge_group
done

# Staging / production consumers must retain dependency failures and cannot
# enter the native PR cancellation path when using the same waiter.
queue_case push push push
wait_all_cases

ruby -ryaml - "$root" <<'RUBY'
root = ARGV.fetch(0)
{"turbo" => ["deploy-runner-prepare"], "crates" => ["runner-test-prepare"]}.each do |workflow, names|
  jobs = YAML.load_file("#{root}/.github/workflows/#{workflow}.yml").fetch("jobs")
  names.each do |name|
    job = jobs.fetch(name)
    raise "missing native cancellation permission: #{name}" unless job.fetch("permissions") == {
      "actions" => "write", "contents" => "read", "pull-requests" => "read"
    }
  end
end
RUBY
echo "wait-runner-image-cancellation-test: ok"
