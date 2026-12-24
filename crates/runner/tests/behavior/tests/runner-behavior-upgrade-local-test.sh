#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/../../../../.." && pwd)"
export UPGRADE_WORKER="${1:-$REPO_ROOT/crates/runner/tests/behavior/runner-behavior-upgrade-local-remote.sh}"

# Exercise the standalone worker at the runner/systemd command boundary. Queue
# requests, status/result files, FIFO readers/writers and submit processes are
# real local resources; this helper does not replace the native CI lane.
python3 - <<'PYTHON'
from concurrent.futures import ThreadPoolExecutor, as_completed
import json
from contextlib import ExitStack
import os
from pathlib import Path
import select
import shutil
import signal
import subprocess
import tempfile
import time

fixture = r'''#!/usr/bin/env python3
import fcntl
import json
import os
from pathlib import Path
import signal
import subprocess
import sys

root = Path(os.environ['UPGRADE_CASE'])
scenario = os.environ['UPGRADE_SCENARIO']
args = sys.argv[1:]
command = Path(sys.argv[0]).name
if command in ('sudo', 'fake-command'):
    command, *args = args
command = Path(command).name

def event(kind, **fields):
    with (root / 'events').open('a') as log:
        log.write(json.dumps({'kind': kind, **fields}) + '\n')

def inject_failure(operation):
    if scenario == operation or (scenario == 'cleanup-failure' and operation == 'drain-a'):
        (root / 'failed').touch()
        print(f'injected failure: {operation}', file=sys.stderr)
        sys.exit(42)

def mapped(path):
    return str(root / 'host' / path.lstrip('/')) if path.startswith('/var/lib/vm0-runner/') else path

def status_path(owner):
    return Path(mapped(f'/var/lib/vm0-runner/runners/test-upgrade-{owner}/status.json'))

def update(owner, change):
    path = status_path(owner)
    path.parent.mkdir(parents=True, exist_ok=True)
    with (root / f'lock-{owner}').open('w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        status = json.loads(path.read_text()) if path.exists() else {'mode': 'running', 'active_runs': []}
        change(status)
        tmp = path.with_suffix(f'.{os.getpid()}.tmp')
        tmp.write_text(json.dumps(status))
        tmp.replace(path)
        return status

def stop_guest(pid):
    try:
        # Retire the guest shell and its FIFO reader together without racing /proc children.
        os.killpg(pid, signal.SIGTERM)
    except ProcessLookupError:
        pass

if command == 'journalctl':
    event('journal', owner=args[args.index('--unit') + 1].rsplit('-', 1)[-1])
    sys.exit(65 if scenario == 'cleanup-failure' else 0)
if command == 'rm':
    if '-rf' in args and args[-1].startswith('/tmp/vm0-upgrade.'):
        event('remove-results', path=args[-1])
    sys.exit(subprocess.run(['/usr/bin/rm', *args]).returncode)
host_timeout = None
if command == 'timeout':
    host_timeout = float(args[0])
    command, *args = args[1:]
    command = Path(command).name
if command != 'runner':
    sys.exit(f'unexpected command: {command} {args}')

if args[0] == 'service':
    action = args[1]
    owner = 'a' if args[args.index('--name') + 1].endswith('-a') else 'b'
    event(action, owner=owner)
    counter = root / f'{action}-{owner}-count'
    count = int(counter.read_text()) + 1 if counter.exists() else 1
    counter.write_text(str(count))
    operation = f'{action}-{owner}'
    if action == 'uninstall':
        if scenario == 'cleanup-failure' and (root / 'failed').exists():
            sys.exit(65)
    else:
        if operation == 'drain-a' and count == 2:
            operation = 'inactive-drain-a'
        inject_failure(operation)
    if action == 'install':
        if owner == 'b':
            assert (root / 'ready-1').exists(), 'B installed before exact job 1 readiness'
            assert not (root / 'released-1').exists(), 'job 1 released before B installed'
        (root / f'active-{owner}').touch()
        (root / f'enabled-{owner}').touch()
        update(owner, lambda s: s.update(mode='running', active_runs=[{'run_id': 'unrelated', 'sandbox_id': 'wrong-sandbox', 'phase': 'running'}]))
    elif action == 'drain':
        if owner == 'a' and (root / 'active-a').exists():
            assert (root / 'ready-1').exists() and (root / 'ready-2').exists(), 'drain before both FIFOs ready'
            if scenario != 'missing-drain-mode':
                update(owner, lambda s: s.update(mode='draining', active_runs=[r for r in s['active_runs'] if r['run_id'] != 'unrelated']))
        else:
            (root / f'active-{owner}').unlink(missing_ok=True)
        (root / f'enabled-{owner}').unlink(missing_ok=True)
    elif action == 'uninstall':
        for file in root.glob('client-*.json'):
            client = json.loads(file.read_text())
            if client['owner'] == owner:
                stop_guest(client['guest_pid'])
        (root / f'active-{owner}').unlink(missing_ok=True)
        (root / f'enabled-{owner}').unlink(missing_ok=True)
        if owner == 'a' and (root / 'drain-observed').exists():
            (root / 'retired-a').touch()
    else:
        sys.exit(91)
    sys.exit(0)

if args[:2] == ['local', 'submit']:
    prompt = args[args.index('--prompt') + 1]
    number = int(prompt[-1])
    owner = 'a' if number == 1 or (number == 2 and scenario == 'job2-a') else 'b'
    if number == 1 and scenario == 'wrong-owner':
        owner = 'b'
    run_id = f'00000000-0000-4000-8000-{number:012d}'
    event('submit', number=number, owner=owner, prompt=prompt, pid=os.getpid())
    if number == 3:
        assert (root / 'retired-a').exists() and (root / 'active-b').exists(), 'fresh job did not run with only B left'
        print(json.dumps({'run_id': run_id, 'exit_code': 0}))
        sys.exit(0)
    event('output', path=os.readlink('/proc/self/fd/1'))
    queue = Path(mapped('/var/lib/vm0-runner/groups/vm0/upgrade-test'))
    jobs = queue / 'jobs/vm0/default'
    jobs.mkdir(parents=True, exist_ok=True)
    job = jobs / f'{run_id}.job'
    request = {'job_id': run_id, 'prompt': prompt}
    temporary = job.with_suffix('.tmp')
    temporary.write_text(json.dumps(request))
    claims = queue / 'claims'
    claims.mkdir(exist_ok=True)
    if scenario != 'missing-claim':
        (claims / f'{run_id}.claim').touch()
    sandbox_id = f'sandbox-{number}'
    record = {'run_id': run_id, 'sandbox_id': sandbox_id, 'phase': 'preparing'}
    update(owner, lambda s: s['active_runs'].append(record))
    fifo = prompt.split()[2]
    guest_prompt = prompt
    if scenario == 'missing-fifo':
        guest_prompt = prompt.replace(fifo, str(root / f'other-fifo-{number}'))
    guest = subprocess.Popen(['/bin/sh', '-c', guest_prompt], stdout=subprocess.DEVNULL, start_new_session=True)
    (root / f'client-{number}.json').write_text(json.dumps({'owner': owner, 'pid': os.getpid(), 'guest_pid': guest.pid, 'fifo': fifo}))
    def interrupted(_signum, _frame):
        stop_guest(guest.pid)
        guest.wait(timeout=3)
        raise SystemExit(143)
    signal.signal(signal.SIGTERM, interrupted)
    if scenario != 'preparing-only':
        update(owner, lambda s: [r.update(phase='running') for r in s['active_runs'] if r['sandbox_id'] == sandbox_id])
    # Publish only after cleanup can retire this submission and its guest.
    if scenario == 'ambiguous-request' and number == 1:
        # Expose both matches together so a poll cannot bind to just one.
        staged = jobs.with_name('ambiguous')
        staged.mkdir()
        temporary.replace(staged / job.name)
        (staged / 'duplicate.job').write_text(json.dumps({'job_id': 'duplicate', 'prompt': prompt}))
        staged.replace(jobs)
    else:
        temporary.replace(job)
    try:
        # FIFO release or worker cleanup owns the held workload's lifetime.
        # A second deadline can turn a missing-FIFO case into an early exit.
        result = guest.wait()
    finally:
        stop_guest(guest.pid)
    if scenario == 'stalled-completion':
        gate = root / f'completion-gate-{number}'
        os.mkfifo(gate)
        with gate.open() as reader:
            reader.read()
    status = update(owner, lambda s: s.update(active_runs=[r for r in s['active_runs'] if r['sandbox_id'] != sandbox_id]))
    if status['mode'] == 'draining' and not status['active_runs']:
        (root / f'active-{owner}').unlink(missing_ok=True)
    job.unlink(missing_ok=True)
    (claims / f'{run_id}.claim').unlink(missing_ok=True)
    if scenario == 'mismatched-result' and number == 1:
        run_id = 'unrelated-result'
    print(json.dumps({'run_id': run_id, 'exit_code': result}), flush=True)
    event('completed', number=number, result=result)
    sys.exit(0 if result == 0 else 1)

if args[0] == 'exec':
    sandbox = args[args.index('--sandbox') + 1]
    assert sandbox in ('sandbox-1', 'sandbox-2'), f'exec targeted unrelated sandbox {sandbox}'
    number = int(sandbox[-1])
    guest_args = args[args.index('--') + 1:]
    if guest_args[:2] == ['test', '-p']:
        result = subprocess.run(guest_args)
        if result.returncode == 0:
            (root / f'ready-{number}').touch()
            event('ready', number=number)
        sys.exit(result.returncode)
    assert (root / 'drain-observed').exists(), 'workload released before drain observation'
    event('release', number=number)
    if scenario == 'release-failure':
        sys.exit(23)
    assert host_timeout == 20, 'release omitted host timeout'
    assert guest_args[:2] == ['timeout', '10'], 'release omitted guest timeout'
    # Keep the simulated guest timeout inside the case-owned process group.
    result = subprocess.run([guest_args[0], '--foreground', *guest_args[1:]], timeout=host_timeout)
    if result.returncode == 0:
        (root / f'released-{number}').touch()
    sys.exit(result.returncode)
sys.exit(f'unexpected runner invocation: {args}')
'''

def alive(pid):
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False

def terminate(pid):
    try:
        descriptor = os.pidfd_open(pid)
    except ProcessLookupError:
        return
    try:
        signal.pidfd_send_signal(descriptor, signal.SIGTERM)
        if not select.select([descriptor], [], [], 5)[0]:
            signal.pidfd_send_signal(descriptor, signal.SIGKILL)
            select.select([descriptor], [], [], 5)
    except ProcessLookupError:
        pass
    finally:
        os.close(descriptor)

def cleanup_case(case):
    # Also retire owned resources if an assertion or the outer worker deadline
    # aborts the helper. Normal-path leak assertions run before this fallback.
    for file in case.glob('client-*.json'):
        client = json.loads(file.read_text())
        terminate(client['pid'])
        try:
            os.killpg(client['guest_pid'], signal.SIGTERM)
        except ProcessLookupError:
            pass
        terminate(client['guest_pid'])
        Path(client['fifo']).unlink(missing_ok=True)
    if (case / 'events').exists():
        for event in map(json.loads, (case / 'events').read_text().splitlines()):
            if event['kind'] == 'remove-results':
                shutil.rmtree(event['path'], ignore_errors=True)

def run_case(scenario, failure, case, binary):
    environment = {**os.environ, 'PATH': f'{binary}:{os.environ["PATH"]}', 'UPGRADE_CASE': str(case), 'UPGRADE_SCENARIO': scenario}
    with subprocess.Popen(
        ['bash', os.environ['UPGRADE_WORKER'], '/fake/bin', 'test'],
        env=environment, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        start_new_session=True,
    ) as result:
        try:
            stdout, stderr = result.communicate(timeout=20)
        except BaseException as error:
            # Stop owned clients/guests before draining inherited output pipes.
            # Normal leak assertions below still run before fallback cleanup.
            try:
                cleanup_case(case)
            finally:
                try:
                    os.killpg(result.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                stdout, stderr = result.communicate()
            if isinstance(error, subprocess.TimeoutExpired):
                raise AssertionError(f'{scenario}: worker exceeded {error.timeout}s case watchdog\n{stdout}{stderr}') from error
            raise
    output = stdout + stderr
    assert (result.returncode == 0) == (failure is None), f'{scenario}: unexpected exit {result.returncode}\n{output}'
    if failure:
        assert failure in output and '=== Upgrade test passed ===' not in output, f'{scenario}: missing failure\n{output}'
        if scenario in error_statuses:
            assert result.returncode == error_statuses[scenario], f'{scenario}: original status replaced: {result.returncode}\n{output}'
            following = following_phases.get(scenario)
            assert not following or following not in output, f'{scenario}: continued after failure\n{output}'
    else:
        assert '=== Upgrade test passed ===' in output, output
    events = [json.loads(line) for line in (case / 'events').read_text().splitlines()]
    if not failure:
        second_owner = 'a' if scenario == 'job2-a' else 'b'
        assert [e['owner'] for e in events if e['kind'] == 'submit'] == ['a', second_owner, 'b']
        assert sum(e['kind'] == 'install' for e in events) == 2
        assert sum(e['kind'] == 'drain' for e in events) == 3
        assert sum(e['kind'] == 'uninstall' for e in events) == 4
        assert sum(e['kind'] == 'release' for e in events) == 2
        assert not (case / 'enabled-a').exists() and not (case / 'active-b').exists()
        summary = f'PASS: {scenario}: 3 submissions, 2 installs, 3 drains, 4 uninstalls, 2 explicit releases'
    else:
        assert sum(e['kind'] == 'uninstall' for e in events) >= 4, f'{scenario}: exit cleanup missing'
        assert {e['owner'] for e in events if e['kind'] == 'journal'} == {'a', 'b'}, f'{scenario}: failure journals missing'
        summary = f'PASS: {scenario}: bounded failure and cleanup'
    for event in events:
        if event['kind'] == 'output':
            assert not Path(event['path']).parent.exists(), f'{scenario}: result directory leaked'
        if event['kind'] == 'submit':
            assert not alive(event['pid']), f'{scenario}: submit client leaked'
    for file in case.glob('client-*.json'):
        client = json.loads(file.read_text())
        assert not alive(client['guest_pid']), f'{scenario}: FIFO workload leaked'
    if scenario != 'cleanup-failure':
        assert not any((case / f'{kind}-{owner}').exists() for kind in ('active', 'enabled') for owner in ('a', 'b')), f'{scenario}: service state leaked'
    return summary

error_statuses = {
    'inactive-drain-a': 1, 'cleanup-failure': 42,
}
following_phases = {
    'inactive-drain-a': '--- Uninstalling runner A',
    'cleanup-failure': '--- Waiting for job 1',
}

with tempfile.TemporaryDirectory(prefix='upgrade-worker-test-') as temporary:
    root = Path(temporary)
    binary = root / 'bin'
    binary.mkdir()
    helper = binary / 'fake-command'
    helper.write_text(fixture)
    helper.chmod(0o755)
    for name in ('journalctl', 'rm'):
        (binary / name).symlink_to(helper)
    # Keep hot-path polling wrappers in /bin/sh so 4 parallel cases do not
    # starve background local submit startup with Python interpreter forks.
    seq_command = binary / 'seq'
    seq_command.write_text('''#!/bin/sh
start=$1
end=$2
case "$UPGRADE_SCENARIO" in
  missing-claim|wrong-owner|preparing-only|missing-fifo)
    [ "$end" -gt 16 ] && end=16
    ;;
  stalled-completion)
    if [ -e "$UPGRADE_CASE/released-1" ]; then
      [ "$end" -gt 16 ] && end=16
    elif [ "$end" -eq 60 ]; then
      # Match the 50x compressed mock sleep so readiness waits keep budget under CI load.
      end=500
    fi
    ;;
  *)
    if [ "$end" -eq 60 ]; then
      end=500
    fi
    ;;
esac
exec /usr/bin/seq "$start" "$end"
''')
    seq_command.chmod(0o755)
    systemctl_command = binary / 'systemctl'
    systemctl_command.write_text('''#!/bin/sh
action=$1
last=""
for arg in "$@"; do
  last=$arg
done
case "$last" in
  *upgrade-a*) owner=a ;;
  *) owner=b ;;
esac
active="$UPGRADE_CASE/active-$owner"
enabled="$UPGRADE_CASE/enabled-$owner"
case "$action" in
  enable)
    if [ -e "$active" ]; then
      echo "inactive drain assertion ran while A was active" >&2
      exit 1
    fi
    : > "$enabled"
    printf '{"kind": "enable-inactive", "owner": "%s"}\\n' "$owner" >> "$UPGRADE_CASE/events"
    exit 0
    ;;
  is-enabled)
    [ -e "$enabled" ] && exit 0 || exit 1
    ;;
  is-active)
    [ -e "$active" ] && exit 0 || exit 3
    ;;
  *)
    exit 90
    ;;
esac
''')
    systemctl_command.chmod(0o755)
    sudo_command = binary / 'sudo'
    sudo_command.write_text(f'''#!/bin/sh
cmd=$1
shift
base=${{cmd##*/}}
case "$base" in
  systemctl)
    exec "{binary}/systemctl" "$@"
    ;;
  find|test|jq)
    is_drain=0
    n=$#
    i=0
    while [ "$i" -lt "$n" ]; do
      arg=$1
      shift
      case "$arg" in
        *'.mode == "draining"'*) is_drain=1 ;;
      esac
      case "$arg" in
        /var/lib/vm0-runner/*) arg="$UPGRADE_CASE/host$arg" ;;
      esac
      set -- "$@" "$arg"
      i=$((i + 1))
    done
    if [ "$base" = "jq" ]; then
      /usr/bin/jq "$@"
      rc=$?
      if [ "$rc" -eq 0 ] && [ "$is_drain" -eq 1 ]; then
        : > "$UPGRADE_CASE/drain-observed"
        printf '{{"kind": "drain-observed"}}\\n' >> "$UPGRADE_CASE/events"
      fi
      exit "$rc"
    fi
    exec "/usr/bin/$base" "$@"
    ;;
  *)
    exec "{helper}" "$cmd" "$@"
    ;;
esac
''')
    sudo_command.chmod(0o755)
    # Keep the fixture's short poll delay without starting the Python dispatcher.
    sleep_command = binary / 'sleep'
    sleep_command.write_text('#!/bin/sh\nexec /bin/sleep 0.02\n')
    sleep_command.chmod(0o755)
    cases = {
        'job2-a': None,
        'job2-b': None,
        'missing-claim': 'not ready within observation budget',
        'wrong-owner': 'not ready within observation budget',
        'preparing-only': 'not ready within observation budget',
        'missing-fifo': 'not ready within observation budget',
        'ambiguous-request': 'ambiguous submission',
        'missing-drain-mode': 'did not retain job 1 while draining',
        'release-failure': 'failed to release workload',
        'stalled-completion': 'did not finish after release',
        'mismatched-result': 'submission result did not confirm success',
    }
    cases.update({name: f'injected failure: {name}' for name in error_statuses})
    cases['cleanup-failure'] = 'injected failure: drain-a'
    def run_isolated(scenario, failure):
        case = root / scenario
        case.mkdir()
        with ExitStack() as cleanup:
            cleanup.callback(cleanup_case, case)
            return run_case(scenario, failure, case, binary)

    raw_jobs = os.environ.get('WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS', '').strip()
    max_workers = int(raw_jobs) if raw_jobs.isdigit() and int(raw_jobs) > 0 else max(1, min(4, os.cpu_count() or 1))
    with ThreadPoolExecutor(max_workers=min(max_workers, len(cases))) as pool:
        futures = [pool.submit(run_isolated, scenario, failure) for scenario, failure in cases.items()]
        for future in as_completed(futures):
            print(future.result(), flush=True)
    print(f'PASS: {len(cases)} upgrade synchronization/error cases; native lifecycle remains covered by CI')

PYTHON
