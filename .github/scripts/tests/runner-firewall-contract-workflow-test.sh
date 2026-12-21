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
corpus = 'turbo/packages/connectors/src/__tests__/firewall-semantics-contract.json'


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


home_job = jobs['guest-home-cleanup-test']
assert home_job['container']['image'] == jobs['check']['container']['image']
assert home_job['container']['options'] == '--cap-add=SYS_ADMIN --security-opt apparmor=unconfined'
assert 'guest-home-cleanup-test' in gate['needs']
home_command = next(step['run'] for step in home_job['steps'] if 'run' in step)
for required in ['-p guest-agent', '--test bootstrap_contracts',
                 'bootstrap_cases::home_reuse_cleanup', '--ignored', '--test-threads=1']:
    assert required in home_command, f'Guest home native execution is missing {required}'
assert not jobs['coverage']['container'].get('options'), 'coverage must retain its existing permission boundary'

# label, paths, contract owner, image needed, addon needed
scenarios = [
    ('guest-agent', ['crates/guest-agent/src/reuse_preparation.rs'], 'coverage', False, False),
    ('guest-contracts', ['crates/guest-contracts/src/disk_cleanup.rs'], 'coverage', True, True),
    ('guest-api-contracts', ['crates/api-contracts/src/lib.rs'], 'coverage', True, True),
    ('runner-types', ['crates/runner-types/src/types.rs'], 'coverage', True, True),
    ('node-only', ['crates/okou-node/src/node/session.rs'], 'coverage', False, False),
    ('other-crate', ['crates/xtask/src/main.rs'], 'coverage', False, True),
    ('workspace-lock', ['crates/Cargo.lock'], 'coverage', True, True),
    ('workspace-config', ['crates/.cargo/config.toml'], 'coverage', True, True),
    ('ci', ['.github/workflows/crates.yml'], 'coverage', True, True),
    ('native-routing-tests', ['.github/scripts/tests/runner-firewall-contract-workflow-test.sh'],
     'coverage', True, True),
    ('base-selector', ['.github/scripts/checks/changed-base-ref.sh'], 'coverage', True, True),
    ('crate-selector', ['scripts/crate-changed.sh'], 'coverage', False, False),
    ('toolchain', ['docker/toolchain/Dockerfile'], 'coverage', False, False),
    ('qemu-download', ['.github/scripts/download-verified.sh'], 'coverage', True, True),
    ('fixture-only', [corpus], standalone, False, True),
    ('fixture-renamed', [corpus], standalone, False, True),
    ('pi-fixture', ['turbo/packages/pi-agent-runtime/src/test/fixtures/provider-stream-terminated.json'],
     'coverage', False, False),
    ('storage-contract-fixture',
     ['turbo/packages/api-contracts/src/contracts/__tests__/fixtures/storage-content-hash.json'],
     'coverage', False, False),
    ('public-destination-fixture', ['turbo/packages/connectors/src/__tests__/public-destination-policy-contract.json'],
     'coverage', False, True),
    ('turbo-source', ['turbo/packages/pi-agent-runtime/src/model-request-diagnostics.ts'],
     None, False, False),
    ('desktop-generated', ['desktop/Okou/Core/Generated/ApiTypes.swift'], None, False, False),
    ('fixture-and-rust', [corpus, 'crates/runner-types/src/types.rs'], 'coverage', True, True),
    ('fixture-and-ci', [corpus, '.github/workflows/crates.yml'], 'coverage', True, True),
    ('web-only', ['.github/scripts/tests/staging-workflow-test.sh'],
     None, True, True),
    ('fixture-and-web', [corpus, '.github/scripts/tests/staging-workflow-test.sh'],
     standalone, True, True),
    ('web-and-rust', ['.github/scripts/tests/staging-workflow-test.sh',
                      'crates/runner-types/src/types.rs'], 'coverage', True, True),
    ('unrelated', ['README.md'], None, False, False),
    ('firewall-base-url-fixture',
     ['turbo/packages/connectors/src/__tests__/firewall-base-url-validation-contract.json'],
     'coverage', False, True),
]
home_needed_labels = {
    'guest-agent', 'guest-contracts', 'guest-api-contracts', 'workspace-lock',
    'workspace-config', 'ci', 'native-routing-tests', 'base-selector',
    'crate-selector', 'toolchain', 'fixture-and-ci',
}
native_lane_cases = {
    'guest-agent': 'guest-home-cleanup-test',
}

target = root / 'crates/target'
assert not target.is_symlink() and target.resolve() == target
assert subprocess.run(['git', 'check-ignore', '-q', str(target)], cwd=root).returncode == 0
target.mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix='firewall-contract-workflow-', dir=target) as temporary:
    directory = Path(temporary)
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
             'nbd-cow', 'guest-control-tests', 'xtask',
             'guest-agent', 'guest-contracts', 'okou-node']
    dependencies = {
        'runner': ['runner-types', 'runner-remote'],
        'runner-remote': ['runner-types'],
        'runner-types': ['api-contracts', 'guest-contracts'],
        'guest-agent': ['api-contracts', 'guest-contracts'],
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
        label, paths, owner, image_needed, addon_needed = spec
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
            native_selection = {'guest-home-cleanup-test': home_needed}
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

    node_context = contexts['node-only']
    for name in ['check', 'check-docs']:
        assert selected(name, node_context), f'node-only must select {name}'
        for label in ['desktop-generated', 'fixture-only']:
            assert not selected(name, contexts[label]), f'{label} must skip {name}'
        pending_gate_checks.append((node_context, {name: 'skipped'}, False, f'node-only: {name} skipped'))
    assert not selected('mitm-addon-packaged-control', node_context)
    assert selected('api-contracts-rust-bindings', contexts['desktop-generated'])

    # Optional jobs may skip, but their failures must still fail the gate.
    unrelated = contexts['unrelated']
    skipped = {name: 'skipped' for name in gate['needs'] if name not in ['detect-release', 'detect']}
    pending_gate_checks.append((unrelated, skipped, True, 'unrelated jobs skip'))
    for name in ['coverage', standalone, 'guest-home-cleanup-test']:
        for result in ['failure', 'cancelled', '']:
            pending_gate_checks.append((unrelated, skipped | {name: result}, False, f'unrelated: {name} {result!r}'))
    for result in ['failure', 'cancelled', 'skipped', '']:
        pending_gate_checks.append((unrelated, skipped | {'detect': result}, False, f'detect: {result!r}'))
        assert not selected('coverage', unrelated | {'needs.detect.result': result})
        assert not selected(standalone, contexts['fixture-only'] | {'needs.detect.result': result})

    for name in ['guest-home-cleanup-needed']:
        for invalid in ['', 'TRUE', 'false ', '1']:
            pending_gate_checks.append((unrelated | {f'needs.detect.outputs.{name}': invalid}, skipped, False,
                                        f'invalid {name}: {invalid!r}'))

    # Restore the baseline commit before cloning per-mutation fixture repos.
    run(['git', 'reset', '--hard', base], repo)

    # Charge actual deleted/renamed harness and transitive crate inputs.
    required_inputs = [
        'crates/guest-agent/src/reuse_preparation.rs',
        'crates/guest-contracts/src/disk_cleanup.rs',
    ]
    mutation_specs = [
        (idx, source, operation)
        for idx, source in enumerate(required_inputs)
        for operation in ['delete', 'rename']
    ]

    def run_required_mutation(spec):
        idx, source, operation = spec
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
        assert not selected('guest-home-cleanup-test', values), event
        native_skipped = {'guest-home-cleanup-test': 'skipped'}
        pending_gate_checks.append((values, native_skipped, True, f'{event}: unrelated native jobs skip'))
        for result in ['failure', 'cancelled', 'skipped', '']:
            pending_gate_checks.append((values, native_skipped | {'coverage': result}, False, f'{event}: Rust {result!r}'))
        for name in native_skipped:
            for result in ['failure', 'cancelled', '']:
                pending_gate_checks.append((values, native_skipped | {name: result}, False, f'{event}: native {result!r}'))

    # Every native dependency closure must fail closed after generic outputs.
    for call in [8]:
        output = directory / f'metadata-error-{call}.output'
        output.write_text('')
        failed = subprocess.run(
            ['bash', '-euo', 'pipefail', '-c', render(detect['run'], {'github.event_name': 'pull_request'})],
            cwd=repo, env=env | {'GITHUB_OUTPUT': str(output), 'CARGO_METADATA_FAILURE_AT': str(call),
                                'CARGO_METADATA_CALLS': str(directory / f'metadata-calls-{call}')},
            text=True, capture_output=True)
        assert failed.returncode == 2, 'native metadata failure must fail detect'
        partial = dict(line.split('=', 1) for line in output.read_text().splitlines())
        assert all(name not in partial for name in [
            'guest-home-cleanup-needed'])

    released = unrelated | {'needs.detect-release.outputs.skip': 'true'}
    release_results = {name: 'skipped' for name in gate['needs'] if name != 'detect-release'}
    pending_gate_checks.append((released, release_results, True, 'release fast path'))
    assert_gates_parallel(pending_gate_checks)

print('runner-firewall-contract-workflow-test: ok')
PY
