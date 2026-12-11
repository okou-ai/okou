#!/usr/bin/env bash
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
python3 - "$repo_root" <<'PY'
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

root = Path(sys.argv[1])
jobs = json.loads(subprocess.check_output(
    ['yq', '-o=json', '.', str(root / '.github/workflows/crates.yml')], text=True))['jobs']
detect = next(step for step in jobs['detect']['steps'] if step.get('id') == 'detect')
consumer = next(step for step in jobs['detect']['steps'] if step.get('id') == 'runner-tests')
gate = jobs['ci-gate-crates']
gate_step = next(step for step in gate['steps'] if step.get('name') == 'Validate CI results')
standalone = 'runner-firewall-contract-test'
corpus = 'turbo/packages/connectors/src/__tests__/firewall-base-url-validation-contract.json'


def run(args, cwd, env=None):
    result = subprocess.run(args, cwd=cwd, env=env, text=True, capture_output=True)
    assert result.returncode == 0, f'{args}: {result.stdout}{result.stderr}'
    return result.stdout


def expression(text, values):
    text = text.strip().removeprefix('${{').removesuffix('}}').strip()
    text = re.sub(r'\b(?:github|needs|steps)\.[\w.-]+', lambda match: repr(values[match[0]]), text)
    text = text.replace('always()', 'True').replace('&&', ' and ').replace('||', ' or ')
    return eval('(' + text + ')', {'__builtins__': {}}, {})


def render(text, values):
    def substitute(match):
        value = expression(match[1], values)
        return str(value).lower() if isinstance(value, bool) else value
    return re.sub(r'\$\{\{\s*(.*?)\s*\}\}', substitute, text)


def selected(name, values):
    job = jobs[name]
    # GitHub applies an implicit success() unless a status function is present.
    if any(values[f'needs.{dependency}.result'] != 'success' for dependency in job['needs']):
        return False
    return bool(expression(job['if'], values))


def _resolve_internal_jobs():
    raw = os.environ.get('WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS', '').strip()
    if raw.isdigit() and int(raw) > 0:
        return int(raw)
    return max(1, min(4, os.cpu_count() or 1))


def assert_gate(values, results, expected, label):
    context = values | {f'needs.{name}.result': result for name, result in results.items()}
    assert expression(gate['if'], context), 'the gate must run after failed or skipped dependencies'
    env = os.environ | {name: render(value, context) for name, value in gate_step['env'].items()}
    result = subprocess.run(['bash', '-euo', 'pipefail', '-c', render(gate_step['run'], context)],
                            env=env, text=True, capture_output=True)
    assert (result.returncode == 0) == expected, f'{label}: {result.stdout}{result.stderr}'


def assert_gates_parallel(checks):
    if not checks:
        return
    workers = min(_resolve_internal_jobs(), len(checks))
    if workers <= 1:
        for args in checks:
            assert_gate(*args)
        return
    with ThreadPoolExecutor(max_workers=workers) as pool:
        futures = [pool.submit(assert_gate, *args) for args in checks]
        for future in futures:
            future.result()


for name in ['native-kerberos-runtime', 'native-gssapi-independent-peer']:
    job = jobs[name]
    assert job['strategy']['matrix']['os'] == ['ubuntu-24.04', 'ubuntu-24.04-arm']
    environment = next(step['run'] for step in job['steps']
                       if step.get('name') == 'Configure native build environment')
    assert 'github-hosted-${ImageOS:?}-${ImageVersion:?}' in environment, \
        'native cache identity must track the hosted runner image version'
    for native_step in [step for step in job['steps'] if 'check-native-' in step.get('run', '')]:
        assert native_step['shell'] == 'bash'
        assert 'sudo env' in native_step['run']
        assert 'NATIVE_TEST_OWNER=$(id -un)' in native_step['run'], \
            'host bootstrap must retain the capability-free compiler owner'
        assert 'RUSTUP_HOME=$RUSTUP_HOME' in native_step['run']
        assert 'KERBEROS_NATIVE_CACHE_DIR=$KERBEROS_NATIVE_CACHE_DIR' in native_step['run']

home_job = jobs['guest-home-cleanup-test']
assert home_job['container']['image'] == jobs['check']['container']['image']
assert home_job['container']['options'] == '--cap-add=SYS_ADMIN --security-opt apparmor=unconfined'
assert 'guest-home-cleanup-test' in gate['needs']
home_command = next(step['run'] for step in home_job['steps'] if 'run' in step)
for required in ['-p guest-agent', '--test bootstrap_contracts',
                 'bootstrap_cases::home_reuse_cleanup', '--ignored', '--test-threads=1']:
    assert required in home_command, f'Guest home native execution is missing {required}'
assert not jobs['coverage']['container'].get('options'), 'coverage must retain its existing permission boundary'

# label, paths, contract owner, image needed, addon needed, worker needed, peer needed
scenarios = [
    ('guest-agent', ['crates/guest-agent/src/reuse_preparation.rs'], 'coverage', False, False, False, False),
    ('guest-contracts', ['crates/guest-contracts/src/disk_cleanup.rs'], 'coverage', True, True, False, False),
    ('guest-api-contracts', ['crates/api-contracts/src/lib.rs'], 'coverage', True, True, False, False),
    ('runner-types', ['crates/runner-types/src/types.rs'], 'coverage', True, True, False, False),
    ('gateway-only', ['crates/okou-gateway/src/pipe_host.rs'], 'coverage', False, False, False, False),
    ('gateway-dependency', ['crates/ably-subscriber/src/lib.rs'], 'coverage', False, True, False, False),
    ('rfb-client', ['crates/rfb-client/src/qemu_gssapi.rs'], 'coverage', True, True, False, True),
    ('kerberos-worker', ['crates/kerberos-worker/src/lib.rs'], 'coverage', True, True, True, True),
    ('vnc-admission', ['crates/runner-remote/src/vnc/authority.rs'], 'coverage', True, True, True, False),
    ('vnc-native-harness', ['crates/runner-remote/tests/check-native-vnc-kerberos.sh'], 'coverage', True, True, True, False),
    ('credentials', ['crates/kerberos-credentials/src/lib.rs'], 'coverage', True, True, True, True),
    ('other-crate', ['crates/xtask/src/main.rs'], 'coverage', False, True, False, False),
    ('workspace-lock', ['crates/Cargo.lock'], 'coverage', True, True, True, True),
    ('workspace-config', ['crates/.cargo/config.toml'], 'coverage', True, True, True, True),
    ('ci', ['.github/workflows/crates.yml'], 'coverage', True, True, True, True),
    ('worker-harness', ['crates/kerberos-worker/tests/check-native-kerberos.sh'], 'coverage', True, True, True, True),
    ('peer-harness', ['crates/rfb-client/tests/check-native-gssapi-peer.sh'], 'coverage', True, True, False, True),
    ('peer-provision', ['crates/rfb-client/tests/fixtures/prepare-kerberos-peer-fixture.py'], 'coverage', True, True, False, True),
    ('native-environment', ['crates/kerberos-worker/tests/native-test-environment.sh'], 'coverage', True, True, True, True),
    ('native-routing-tests', ['.github/scripts/tests/runner-firewall-contract-workflow-test.sh'],
     'coverage', True, True, True, True),
    ('base-selector', ['.github/scripts/checks/changed-base-ref.sh'], 'coverage', True, True, True, True),
    ('crate-selector', ['scripts/crate-changed.sh'], 'coverage', False, False, True, True),
    ('toolchain', ['docker/toolchain/Dockerfile'], 'coverage', False, False, True, True),
    ('qemu-producer', ['crates/rfb-client/tests/fixtures/prepare-qemu-gssapi-fixture.py'], 'coverage', True, True, False, True),
    ('qemu-download', ['.github/scripts/download-verified.sh'], 'coverage', True, True, False, False),
    ('fixture-only', [corpus], standalone, False, True, False, False),
    ('fixture-renamed', [corpus], standalone, False, True, False, False),
    ('pi-fixture', ['turbo/packages/pi-agent-runtime/src/test/fixtures/provider-stream-terminated.json'],
     'coverage', False, False, False, False),
    ('storage-contract-fixture',
     ['turbo/packages/api-contracts/src/contracts/__tests__/fixtures/storage-content-hash.json'],
     'coverage', False, False, False, False),
    ('public-destination-fixture', ['turbo/packages/connectors/src/__tests__/public-destination-policy-contract.json'],
     'coverage', False, True, False, False),
    ('turbo-source', ['turbo/packages/pi-agent-runtime/src/model-request-diagnostics.ts'],
     None, False, False, False, False),
    ('desktop-generated', ['desktop/Okou/Core/Generated/ApiTypes.swift'], None, False, False, False, False),
    ('fixture-and-rust', [corpus, 'crates/runner-types/src/types.rs'], 'coverage', True, True, False, False),
    ('fixture-and-ci', [corpus, '.github/workflows/crates.yml'], 'coverage', True, True, True, True),
    ('web-only', ['.github/scripts/tests/staging-workflow-test.sh'],
     None, True, True, False, False),
    ('fixture-and-web', [corpus, '.github/scripts/tests/staging-workflow-test.sh'],
     standalone, True, True, False, False),
    ('web-and-rust', ['.github/scripts/tests/staging-workflow-test.sh',
                      'crates/runner-types/src/types.rs'], 'coverage', True, True, False, False),
    ('unrelated', ['README.md'], None, False, False, False, False),
    ('firewall-semantics-fixture',
     ['turbo/packages/connectors/src/__tests__/firewall-semantics-contract.json'],
     standalone, False, True, False, False),
]
home_needed_labels = {
    'guest-agent', 'guest-contracts', 'guest-api-contracts', 'workspace-lock',
    'workspace-config', 'ci', 'native-routing-tests', 'base-selector',
    'crate-selector', 'toolchain', 'fixture-and-ci',
}
native_lane_cases = {
    'guest-agent': 'guest-home-cleanup-test',
    'rfb-client': 'native-gssapi-independent-peer',
    'vnc-admission': 'native-kerberos-runtime',
}

target = root / 'crates/target'
assert not target.is_symlink() and target.resolve() == target
assert subprocess.run(['git', 'check-ignore', '-q', str(target)], cwd=root).returncode == 0
target.mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix='firewall-contract-workflow-', dir=target) as temporary:
    directory = Path(temporary)
    # This public, synthetic fixture must be traversable by the container's
    # unprivileged build owner; no production directory permissions are changed.
    directory.chmod(0o755)
    native = directory / 'native-environment'
    native.mkdir()
    (native / 'crates').mkdir()
    helper = str(root / 'crates/kerberos-worker/tests/native-test-environment.sh')
    host_env = os.environ | {'NATIVE_TEST_OWNER': ''}
    host_check = '''source "$1"
[[ $native_uid == "$(id -u)" && $native_gid == "$(id -g)" ]]
[[ ${#native_build_command[@]} == 0 && ${native_privileged_command[*]} == sudo ]]
[[ $(native_build id -u) == "$(id -u)" ]]
'''
    run(['bash', '-euo', 'pipefail', '-c', host_check, 'bash', helper], native, host_env)
    invalid = subprocess.run(
        ['bash', '-euo', 'pipefail', '-c', 'source "$1"', 'bash', helper],
        cwd=native, env=host_env | {'NATIVE_TEST_OWNER': 'native-fixture-missing-user'},
        text=True, capture_output=True)
    assert invalid.returncode != 0, 'unknown container owner must refuse'
    if os.geteuid() == 0:
        owner = run(['id', '-un', '1000'], native).strip()
        root_command = []
    else:
        owner = run(['id', '-un'], native).strip()
        root_command = ['sudo', '-n']
    owner_uid = int(run(['id', '-u', owner], native).strip())
    assert owner_uid != 0

    # Exercise the actual setpriv/UID/capability/environment boundary, not a
    # fabricated compiler or a namespace mock. This is not Docker/native success.
    cold_temp = native / 'cold-temp'
    cold_temp.mkdir()
    cold_cache = cold_temp / 'kerberos-native-cache'
    run(root_command + [
        'env', f'NATIVE_TEST_OWNER={owner}', f'RUNNER_TEMP={cold_temp}',
        f'KERBEROS_NATIVE_CACHE_DIR={cold_cache}', 'bash', '-euo', 'pipefail',
        '-c', 'source "$1"; native_build touch "$KERBEROS_NATIVE_CACHE_DIR/cold-lock"',
        'bash', helper], native, host_env)
    assert cold_cache.stat().st_uid == (cold_cache / 'cold-lock').stat().st_uid == owner_uid
    container_check = '''
# Model Actions restoring trusted material as root, including private entry
# directories and the lock inode that the unprivileged compiler must reopen.
mkdir -p "$KERBEROS_NATIVE_CACHE_DIR/entry"
chmod 0700 "$KERBEROS_NATIVE_CACHE_DIR/entry"
printf 'restored archive\\n' > "$KERBEROS_NATIVE_CACHE_DIR/entry/archive"
printf 'old completion\\n' > "$KERBEROS_NATIVE_CACHE_DIR/entry/complete"
: > "$KERBEROS_NATIVE_CACHE_DIR/entry.lock"
source "$1"
[[ $native_uid != 0 && ${#native_privileged_command[@]} == 0 ]]
printf 'synthetic caller receipt\\n' > crates/target/caller-receipt.txt
chmod 0644 crates/target/caller-receipt.txt
native_build python3 - "$native_uid" "$native_gid" <<'CHECK'
import json
import fcntl
import os
from pathlib import Path
import sys
assert os.geteuid() == int(sys.argv[1]) != 0
assert os.getegid() == int(sys.argv[2]) != 0
assert os.getgroups() == []
status = dict(line.split(':', 1) for line in Path('/proc/self/status').read_text().splitlines())
for name in ('CapInh', 'CapPrm', 'CapEff', 'CapBnd', 'CapAmb'):
    assert int(status[name].strip(), 16) == 0
assert int(status['NoNewPrivs'].strip()) == 1
for name in ('HOME', 'CARGO_HOME'):
    path = Path(os.environ[name])
    assert path.is_dir() and path.stat().st_uid == os.geteuid()
    (path / 'owner-canary').write_text('synthetic owner canary\\n')
cache = Path(os.environ['KERBEROS_NATIVE_CACHE_DIR'])
assert all(path.stat().st_uid == os.geteuid() for path in [cache, *cache.rglob('*')])
assert (cache / 'entry/archive').read_text() == 'restored archive\\n'
with (cache / 'entry.lock').open('w') as lock:
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    (cache / 'entry/complete').write_text('rebuilt completion\\n')
    (cache / 'new-entry').mkdir()
assert (cache / 'entry/complete').read_text() == 'rebuilt completion\\n'
receipt = Path('crates/target/caller-receipt.txt')
assert receipt.stat().st_uid == 0
assert receipt.read_text() == 'synthetic caller receipt\\n'
metadata = Path('crates/target/owner-metadata.json')
metadata.write_text(json.dumps({'synthetic': True, 'owner': os.geteuid()}))
assert metadata.stat().st_uid == os.geteuid()
data = json.loads(metadata.read_text())
data['roundTrip'] = True
metadata.write_text(json.dumps(data))
assert json.loads(metadata.read_text())['roundTrip'] is True
CHECK
'''
    runner_temp = native / 'runner-temp'
    runner_temp.mkdir()
    cache = runner_temp / 'kerberos-native-cache'
    cache_env = [f'RUNNER_TEMP={runner_temp}', f'KERBEROS_NATIVE_CACHE_DIR={cache}']
    run(root_command + ['env', f'NATIVE_TEST_OWNER={owner}', *cache_env, 'bash', '-euo', 'pipefail',
                        '-c', container_check, 'bash', helper], native, host_env)

    # Exercise actual bootstrap refusal before ownership changes. Cache roots,
    # ancestors, descendants and hard links must not reach outside the cache.
    outside = native / 'outside-cache'
    outside.mkdir()
    # Public synthetic resources only; the ordinary fixture owner can clean
    # them even when assertions fail after the root-owned restoration canary.
    outside.chmod(0o777)
    canary = outside / 'canary'
    canary.write_text('outside ownership canary\\n')
    run(root_command + ['chown', '0:0', str(outside), str(canary)], native, host_env)
    before = (outside.stat().st_uid, canary.stat().st_uid, canary.read_bytes())
    for case in ('root-link', 'ancestor-link', 'entry-link', 'hard-link', 'special-file', 'outside-path'):
        case_temp = native / case
        case_temp.mkdir()
        case_cache = case_temp / 'kerberos-native-cache'
        if case == 'root-link':
            case_cache.symlink_to(outside, target_is_directory=True)
        elif case == 'ancestor-link':
            (case_temp / 'link').symlink_to(outside, target_is_directory=True)
            case_temp = case_temp / 'link'
            case_cache = case_temp / 'kerberos-native-cache'
        elif case == 'outside-path':
            case_cache = outside
        else:
            case_cache.mkdir()
            if case == 'entry-link':
                (case_cache / 'linked').symlink_to(canary)
            elif case == 'special-file':
                os.mkfifo(case_cache / 'fifo')
            else:
                run(root_command + ['ln', str(canary), str(case_cache / 'linked')], native, host_env)
        refused = subprocess.run(root_command + [
            'env', f'NATIVE_TEST_OWNER={owner}', f'RUNNER_TEMP={case_temp}',
            f'KERBEROS_NATIVE_CACHE_DIR={case_cache}', 'bash', '-euo', 'pipefail',
            '-c', 'source "$1"', 'bash', helper], cwd=native, env=host_env,
            text=True, capture_output=True)
        assert refused.returncode != 0, f'{case}: unsafe cache must refuse'
        assert (outside.stat().st_uid, canary.stat().st_uid, canary.read_bytes()) == before
    refused = subprocess.run(root_command + [
        'env', 'NATIVE_TEST_OWNER=root', 'bash', '-euo', 'pipefail',
        '-c', 'source "$1"', 'bash', helper], cwd=native, env=host_env,
        text=True, capture_output=True)
    assert refused.returncode != 0 and 'must be unprivileged' in refused.stderr
    repo = directory / 'repo'
    repo.mkdir()
    for relative in ['scripts/crate-changed.sh', '.github/scripts/checks/changed-base-ref.sh',
                     '.github/scripts/checks/crates-coverage-needed.sh',
                     '.github/scripts/runner/runner-image-context.sh', '.github/scripts/runner/runner-image-target.sh']:
        destination = repo / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(root / relative, destination)
    for relative in {path for _, paths, *_ in scenarios for path in paths}:
        destination = repo / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        if not destination.exists():
            destination.write_text('fixture baseline\n')
    run(['git', 'init', '-q', '--initial-branch=main'], repo)
    run(['git', 'config', 'maintenance.auto', 'false'], repo)
    run(['git', 'config', 'user.name', 'Workflow fixture'], repo)
    run(['git', 'config', 'user.email', 'workflow@example.invalid'], repo)
    run(['git', 'add', '.'], repo)
    run(['git', '-c', 'core.hooksPath=/dev/null', 'commit', '-qm', 'baseline'], repo)
    base = run(['git', 'rev-parse', 'HEAD'], repo).strip()

    # Cargo is the external boundary; dependency traversal and Git change
    # detection still run through the actual repository scripts.
    metadata = directory / 'metadata.json'
    names = ['ably-subscriber', 'api-contracts', 'runner', 'runner-types', 'runner-remote', 'sandbox-firecracker',
             'nbd-cow', 'guest-control-tests', 'xtask', 'rfb-client', 'kerberos-worker',
             'kerberos-credentials', 'guest-agent', 'guest-contracts', 'okou-gateway']
    dependencies = {
        'okou-gateway': ['ably-subscriber'],
        'runner': ['runner-types', 'rfb-client', 'runner-remote'],
        'runner-remote': ['runner-types', 'rfb-client'],
        'runner-types': ['api-contracts', 'guest-contracts'],
        'guest-agent': ['api-contracts', 'guest-contracts'],
        'rfb-client': ['kerberos-worker', 'kerberos-credentials'],
        'kerberos-worker': ['kerberos-credentials'],
    }
    metadata.write_text(json.dumps({'packages': [
        {'name': name, 'dependencies': [
            {'name': dependency, 'path': str(repo / 'crates' / dependency)}
            for dependency in dependencies.get(name, [])]}
        for name in names
    ]}))
    bin_dir = directory / 'bin'
    bin_dir.mkdir()
    cargo = bin_dir / 'cargo'
    cargo.write_text('''#!/usr/bin/env bash
set -euo pipefail
[ "$*" = "metadata --no-deps --format-version 1" ]
if [[ -n ${CARGO_METADATA_FAILURE_AT:-} ]]; then
  count=0
  [[ ! -f "$CARGO_METADATA_CALLS" ]] || read -r count < "$CARGO_METADATA_CALLS"
  count=$((count + 1))
  printf '%s\\n' "$count" > "$CARGO_METADATA_CALLS"
  [[ $count != "$CARGO_METADATA_FAILURE_AT" ]] || exit 37
fi
cat "$CARGO_METADATA_FIXTURE"
''')
    cargo.chmod(0o755)

    detect_pr_script = render(detect['run'], {'github.event_name': 'pull_request'})
    base_env = os.environ | {
        'PATH': f'{bin_dir}:{os.environ["PATH"]}', 'CARGO_METADATA_FIXTURE': str(metadata),
        'EVENT_NAME': 'pull_request', 'CHECKOUT_REF': 'refs/heads/fixture',
        'PULL_REQUEST_BASE_SHA': base,
    }
    env = base_env
    scenario_workers = min(_resolve_internal_jobs(), len(scenarios))

    def run_scenario(spec):
        label, paths, owner, image_needed, addon_needed, worker_needed, peer_needed = spec
        case_repo = directory / f'repo-{label}'
        shutil.copytree(repo, case_repo)
        try:
            for relative in paths:
                if label == 'fixture-renamed':
                    run(['git', 'mv', relative, 'renamed-contract.json'], case_repo)
                else:
                    with (case_repo / relative).open('a') as changed:
                        changed.write(f'# {label} change\n')
            run(['git', 'add', '.'], case_repo)
            run(['git', '-c', 'core.hooksPath=/dev/null', 'commit', '-qm', label], case_repo)
            output = directory / f'{label}.output'
            output.write_text('')
            case_env = base_env | {'GITHUB_OUTPUT': str(output)}
            run(['bash', '-euo', 'pipefail', '-c', detect_pr_script], case_repo, case_env)
            outputs = dict(line.split('=', 1) for line in output.read_text().splitlines())
            values = {f'steps.detect.outputs.{name}': value for name, value in outputs.items()}
            case_env.update({name: render(value, values) for name, value in consumer['env'].items()})
            run(['bash', '-euo', 'pipefail', '-c', consumer['run']], case_repo, case_env)
            outputs = dict(line.split('=', 1) for line in output.read_text().splitlines())
            assert outputs['crates-runner-consumer-needed'] == str(image_needed).lower(), label
            values.update({f'needs.detect.outputs.{name}': value for name, value in outputs.items()})
            values.update({f'needs.{name}.result': 'success' for name in gate['needs']})
            values.update({
                'github.event_name': 'pull_request',
                'needs.detect-release.outputs.skip': 'false',
                'needs.detect.outputs.metal-job-ref': 'pr-1-test',
            })
            actual_owners = [name for name in ['coverage', standalone] if selected(name, values)]
            assert actual_owners == ([] if owner is None else [owner]), f'{label}: {actual_owners}'
            assert selected('mitm-addon-test', values) == addon_needed, label
            home_needed = label in home_needed_labels
            native_selection = {'native-kerberos-runtime': worker_needed,
                                'native-gssapi-independent-peer': peer_needed,
                                'guest-home-cleanup-test': home_needed}
            assert outputs['native-kerberos-needed'] == str(worker_needed).lower(), label
            assert outputs['native-gssapi-peer-needed'] == str(peer_needed).lower(), label
            assert outputs['guest-home-cleanup-needed'] == str(home_needed).lower(), label
            for name, needed in native_selection.items():
                assert selected(name, values) == needed, f'{label}: {name}'
            normal = {name: 'success' if name == owner else 'skipped' for name in ['coverage', standalone]}
            normal.update({name: 'success' if needed else 'skipped' for name, needed in native_selection.items()})
            checks = [(values, normal, True, label)]

            # Check result handling once per native lane, with the other lanes skipped.
            if label in native_lane_cases:
                name = native_lane_cases[label]
                for result in ['failure', 'cancelled', 'skipped', '']:
                    checks.append((values, normal | {name: result}, False, f'{label}: {name} {result!r}'))

            if label in {'workspace-lock', 'fixture-only'}:
                for result in ['failure', 'cancelled', 'skipped', '']:
                    checks.append((values, normal | {owner: result}, False, f'{label}: {owner} {result!r}'))
                # A successful wrong owner cannot hide a failed or skipped owner.
                other = standalone if owner == 'coverage' else 'coverage'
                checks.append((values, {owner: 'skipped', other: 'success'}, False, f'{label}: wrong owner'))
            return label, values, checks
        finally:
            shutil.rmtree(case_repo, ignore_errors=True)

    contexts = {}
    pending_gate_checks = []
    if scenario_workers <= 1:
        scenario_results = [run_scenario(spec) for spec in scenarios]
    else:
        with ThreadPoolExecutor(max_workers=scenario_workers) as pool:
            scenario_results = list(pool.map(run_scenario, scenarios))
    for label, values, checks in scenario_results:
        contexts[label] = values
        pending_gate_checks.extend(checks)

    gateway = contexts['gateway-only']
    for name in ['check', 'check-docs']:
        assert selected(name, gateway), f'gateway-only must select {name}'
        for label in ['desktop-generated', 'fixture-only']:
            assert not selected(name, contexts[label]), f'{label} must skip {name}'
        pending_gate_checks.append((gateway, {name: 'skipped'}, False, f'gateway-only: {name} skipped'))
    assert not selected('mitm-addon-packaged-control', gateway)
    assert selected('api-contracts-rust-bindings', contexts['desktop-generated'])

    gateway_macos = 'check-gateway-macos'
    for label in ['gateway-only', 'gateway-dependency', 'workspace-lock', 'ci']:
        values = contexts[label]
        assert selected(gateway_macos, values), label
        pending_gate_checks.append((values, {gateway_macos: 'skipped'}, False, f'{label}: macOS skipped'))
    for label in ['other-crate', 'desktop-generated', 'turbo-source', 'pi-fixture', 'web-only']:
        assert not selected(gateway_macos, contexts[label]), label

    # Optional jobs may skip, but their failures must still fail the gate.
    unrelated = contexts['unrelated']
    skipped = {name: 'skipped' for name in gate['needs'] if name not in ['detect-release', 'detect']}
    pending_gate_checks.append((unrelated, skipped, True, 'unrelated jobs skip'))
    for name in ['coverage', standalone, 'native-kerberos-runtime', 'native-gssapi-independent-peer', 'guest-home-cleanup-test']:
        for result in ['failure', 'cancelled', '']:
            pending_gate_checks.append((unrelated, skipped | {name: result}, False, f'unrelated: {name} {result!r}'))
    for result in ['failure', 'cancelled', 'skipped', '']:
        pending_gate_checks.append((unrelated, skipped | {'detect': result}, False, f'detect: {result!r}'))
        assert not selected('coverage', unrelated | {'needs.detect.result': result})
        assert not selected(standalone, contexts['fixture-only'] | {'needs.detect.result': result})

    for name in ['native-kerberos-needed', 'native-gssapi-peer-needed', 'guest-home-cleanup-needed']:
        for invalid in ['', 'TRUE', 'false ', '1']:
            pending_gate_checks.append((unrelated | {f'needs.detect.outputs.{name}': invalid}, skipped, False,
                                        f'invalid {name}: {invalid!r}'))

    # Optional tooling follows the owning RFB crate's native selection.
    # Neither deletion nor moving the tool can recreate a QEMU job/dependency.
    for operation in ['delete', 'rename']:
        run(['git', 'reset', '--hard', base], repo)
        source = 'crates/rfb-client/tests/fixtures/prepare-qemu-gssapi-fixture.py'
        if operation == 'delete':
            (repo / source).unlink()
        else:
            run(['git', 'mv', source, 'renamed-qemu-fixture.py'], repo)
        run(['git', 'add', '-A'], repo)
        run(['git', '-c', 'core.hooksPath=/dev/null', 'commit', '-qm', operation], repo)
        output = directory / f'{operation}.output'
        output.write_text('')
        run(['bash', '-euo', 'pipefail', '-c', render(detect['run'], {'github.event_name': 'pull_request'})],
            repo, env | {'GITHUB_OUTPUT': str(output)})
        operation_outputs = dict(line.split('=', 1) for line in output.read_text().splitlines())
        # Both operations charge the removed crate input, even when its new
        # path is outside crates. Neither adds a routine full-QEMU producer.
        expected_native = True
        assert operation_outputs['ci-changed'] == 'false', operation
        assert operation_outputs['any-changed'] == 'true', operation
        values = contexts['qemu-producer'] | {
            f'needs.detect.outputs.{name}': value for name, value in operation_outputs.items()}
        assert selected('coverage', values) == expected_native, operation
        assert not selected('native-kerberos-runtime', values), operation
        assert selected('native-gssapi-independent-peer', values), operation
        results = {'coverage': 'success' if expected_native else 'skipped',
                   'native-kerberos-runtime': 'skipped', 'native-gssapi-independent-peer': 'success'}
        assert_gate(values, results | {standalone: 'skipped'}, True, operation)

    # Restore the baseline commit before cloning per-mutation fixture repos.
    run(['git', 'reset', '--hard', base], repo)

    # Charge actual deleted/renamed harness and transitive crate inputs.
    required_inputs = [
        ('crates/guest-agent/src/reuse_preparation.rs', False, False),
        ('crates/guest-contracts/src/disk_cleanup.rs', False, False),
        ('crates/kerberos-worker/tests/check-native-kerberos.sh', True, True),
        ('crates/runner-remote/tests/check-native-vnc-kerberos.sh', True, False),
        ('crates/rfb-client/tests/check-native-gssapi-peer.sh', False, True),
        ('crates/kerberos-credentials/src/lib.rs', True, True),
    ]
    mutation_specs = [
        (idx, source, worker_needed, peer_needed, operation)
        for idx, (source, worker_needed, peer_needed) in enumerate(required_inputs)
        for operation in ['delete', 'rename']
    ]

    def run_required_mutation(spec):
        idx, source, worker_needed, peer_needed, operation = spec
        case_repo = directory / f'repo-req-{idx}-{operation}'
        shutil.copytree(repo, case_repo)
        try:
            if operation == 'delete':
                (case_repo / source).unlink()
            else:
                run(['git', 'mv', source, 'retired-native-input.txt'], case_repo)
            run(['git', 'add', '-A'], case_repo)
            run(['git', '-c', 'core.hooksPath=/dev/null', 'commit', '-qm', operation], case_repo)
            case_output = directory / f'req-{idx}-{operation}.output'
            case_output.write_text('')
            run(['bash', '-euo', 'pipefail', '-c', detect_pr_script],
                case_repo, base_env | {'GITHUB_OUTPUT': str(case_output)})
            changed = dict(line.split('=', 1) for line in case_output.read_text().splitlines())
            assert changed['native-kerberos-needed'] == str(worker_needed).lower(), (source, operation)
            assert changed['native-gssapi-peer-needed'] == str(peer_needed).lower(), (source, operation)
            assert changed['guest-home-cleanup-needed'] == str(source.startswith(('crates/guest-agent/', 'crates/guest-contracts/'))).lower(), (source, operation)
        finally:
            shutil.rmtree(case_repo, ignore_errors=True)

    if scenario_workers <= 1:
        for spec in mutation_specs:
            run_required_mutation(spec)
    else:
        with ThreadPoolExecutor(max_workers=scenario_workers) as pool:
            list(pool.map(run_required_mutation, mutation_specs))

    # Main/merge queue use the same precise native selection, never QEMU builds.
    for event in ['push', 'merge_group']:
        output = directory / f'{event}.output'
        output.write_text('')
        # The last synthetic commit is unrelated; make a real Rust delta again.
        run(['git', 'reset', '--hard', base], repo)
        with (repo / 'crates/xtask/src/main.rs').open('a') as changed:
            changed.write(f'{event} Rust change\n')
        run(['git', 'add', '.'], repo)
        run(['git', '-c', 'core.hooksPath=/dev/null', 'commit', '-qm', event], repo)
        event_env = env | {
            'EVENT_NAME': event, 'CHECKOUT_REF': 'refs/heads/main' if event == 'push' else 'refs/heads/gh-readonly-queue/main/fixture',
            'MERGE_GROUP_BASE_SHA': base, 'GITHUB_OUTPUT': str(output),
        }
        run(['bash', '-euo', 'pipefail', '-c', render(detect['run'], {'github.event_name': event})], repo, event_env)
        event_outputs = dict(line.split('=', 1) for line in output.read_text().splitlines())
        assert event_outputs['any-changed'] == 'true', event
        values = contexts['other-crate'] | {'github.event_name': event} | {
            f'needs.detect.outputs.{name}': value for name, value in event_outputs.items()}
        assert selected('coverage', values), event
        assert not selected('native-kerberos-runtime', values), event
        assert not selected('native-gssapi-independent-peer', values), event
        assert not selected('guest-home-cleanup-test', values), event
        native_skipped = {'native-kerberos-runtime': 'skipped', 'native-gssapi-independent-peer': 'skipped',
                          'guest-home-cleanup-test': 'skipped'}
        pending_gate_checks.append((values, native_skipped, True, f'{event}: unrelated native jobs skip'))
        for result in ['failure', 'cancelled', 'skipped', '']:
            pending_gate_checks.append((values, native_skipped | {'coverage': result}, False, f'{event}: Rust {result!r}'))
        for name in native_skipped:
            for result in ['failure', 'cancelled', '']:
                pending_gate_checks.append((values, native_skipped | {name: result}, False, f'{event}: native {result!r}'))

    # Every platform-specific dependency closure must fail closed after generic outputs.
    for call in [8, 9, 10, 11]:
        output = directory / f'metadata-error-{call}.output'
        output.write_text('')
        failed = subprocess.run(
            ['bash', '-euo', 'pipefail', '-c', render(detect['run'], {'github.event_name': 'pull_request'})],
            cwd=repo, env=env | {'GITHUB_OUTPUT': str(output), 'CARGO_METADATA_FAILURE_AT': str(call),
                                'CARGO_METADATA_CALLS': str(directory / f'metadata-calls-{call}')},
            text=True, capture_output=True)
        assert failed.returncode == 2, 'platform metadata failure must fail detect'
        partial = dict(line.split('=', 1) for line in output.read_text().splitlines())
        assert all(name not in partial for name in [
            'gateway-macos-needed', 'native-kerberos-needed', 'native-gssapi-peer-needed', 'guest-home-cleanup-needed'])

    released = unrelated | {'needs.detect-release.outputs.skip': 'true'}
    release_results = {name: 'skipped' for name in gate['needs'] if name != 'detect-release'}
    pending_gate_checks.append((released, release_results, True, 'release fast path'))
    assert_gates_parallel(pending_gate_checks)

print('runner-firewall-contract-workflow-test: ok')
PY
