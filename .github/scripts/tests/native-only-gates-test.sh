#!/usr/bin/env bash
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
python3 - "$repo_root" <<'PY'
import json
import os
from pathlib import Path
import re
import subprocess
import sys

root = Path(sys.argv[1])
def workflow(name):
    return json.loads(subprocess.check_output(
        ['yq', '-o=json', '.', str(root / f'.github/workflows/{name}.yml')], text=True))['jobs']

turbo, security, benchmark = workflow('turbo'), workflow('security'), workflow('benchmark')
script_tests = security['workflow-script-tests']
assert script_tests['strategy']['fail-fast'] is False
assert 'workflow-script-tests' in security['ci-gate-security']['needs']
assert 'codeql' in security['ci-gate-security']['needs']
for action in ['github/codeql-action/init@', 'github/codeql-action/analyze@']:
    assert any(step.get('uses', '').startswith(action) for step in security['codeql']['steps']), \
        'the required CodeQL job must initialize and execute its scanner'
ts_jobs = ['lint-eslint', 'lint-eslint-api', 'lint-eslint-app', 'lint-db-dependencies',
           'lint-style', 'lint-types', 'lint-type-app', 'lint-type-api',
           'lint-format', 'lint-knip', 'test-cli', 'test-app', 'test-api',
           'test-other', 'test-browser-extension-package', 'test-browser-extension']
artifacts = ['deploy-app']

def context(ios=True, ts=False, event='pull_request', release=False, codeql=None, api=None, crates=False, ci=False):
    if codeql is None:
        codeql = not ios
    if api is None:
        api = ts
    values = {
        'github.event_name': event,
        'github.actor': 'developer',
        'github.ref': 'refs/heads/main',
        'github.repository': 'test/repo',
        'github.event.pull_request.head.repo.full_name': 'test/repo',
        'needs.preflight.outputs.skip': str(release).lower(),
        'needs.preflight.outputs.lookup-failed': '',
        'needs.preflight.outputs.ios-only': str(ios).lower(),
        'needs.preflight.outputs.turbo-ts-checks-needed': str(ts).lower(),
        'needs.preflight.outputs.browser-contract': '',
        'needs.detect-release.outputs.skip': str(release).lower(),
        'needs.detect-release.outputs.lookup-failed': '',
        'needs.validate-release-presence.outputs.release-entry': 'true' if event == 'merge_group' and release else '',
        'vars.PRODUCTION_RELEASE_FREEZE': '',
        'needs.detect-turbo-ts-checks.outputs.ios-only': str(ios).lower(),
        'needs.detect-turbo-ts-checks.outputs.turbo-ts-checks-needed': str(ts).lower(),
        'needs.detect-turbo-ts-checks.outputs.browser-contract': '',
        'needs.detect-native-only.outputs.ios-only': str(ios).lower(),
        'needs.detect-native-only.outputs.codeql-needed': str(codeql).lower(),
        'needs.detect-native-only.outputs.workflow-script-tests-needed': 'true',
        'needs.preflight.outputs.api-changed': str(api).lower(),
        'needs.preflight.outputs.crates-changed': str(crates).lower(),
        'needs.preflight.outputs.ci-changed': str(ci).lower(),
        'needs.preflight.outputs.turbo-runner-consumer-needed': 'false',
        'needs.preflight.outputs.playwright-runner-consumer-needed': 'false',
        'needs.preflight.outputs.cli-e2e-consumer-needed': str(not ios and not release).lower(),
        'needs.preflight.outputs.job-ref': 'pr-42',
    }
    for job in set(turbo) | set(security) | set(benchmark):
        values[f'needs.{job}.result'] = 'success'
    return values

# Evaluate the actual job predicates with GitHub's default success condition.
def condition(job, values, cancelled=False):
    expression = job.get('if', 'True').strip().removeprefix('${{').removesuffix('}}').strip()
    has_status = any(f'{function}(' in expression for function in ['success', 'failure', 'cancelled', 'always'])
    dependencies = job.get('needs', [])
    if isinstance(dependencies, str):
        dependencies = [dependencies]
    if not has_status and any(values[f'needs.{name}.result'] != 'success' for name in dependencies):
        return False
    expression = re.sub(r'\b(?:github|needs|steps|vars)\.[\w.-]+', lambda m: repr(values[m[0]]), expression)
    expression = expression.replace('cancelled()', str(cancelled)).replace('always()', 'True')
    expression = expression.replace('&&', ' and ').replace('||', ' or ')
    expression = re.sub(r'!(?!=)', 'not ', expression)
    return bool(eval('(' + expression + ')', {'__builtins__': {}}, {}))

def gate(jobs, name, values, expected):
    step = next(s for s in jobs[name]['steps'] if s.get('name') == 'Validate CI results')
    def render(text):
        return re.sub(r'\$\{\{\s*(.*?)\s*\}\}', lambda m: (
            values[m[1]] if m[1] in values else str(condition({'if': m[1]}, values)).lower()
        ), str(text))
    env = dict(os.environ)
    env.update({key: render(value) for key, value in step.get('env', {}).items()})
    result = subprocess.run(['bash', '-c', render(step['run'])], env=env, text=True, capture_output=True)
    assert (result.returncode == 0) == expected, (
        f'{name}: expected success={expected}, got status={result.returncode}, context={values}\n'
        + result.stdout + result.stderr)

native = context()
fallback = context(ios=False, ts=True, event='merge_group') | {
    'needs.preflight.outputs.lookup-failed': 'true',
}
assert condition(turbo['validate-release-presence'], fallback)
assert condition(turbo['test-api'], fallback)
gate(turbo, 'ci-gate-turbo', fallback, True)
frozen = {'vars.PRODUCTION_RELEASE_FREEZE': 'true'}
gate(turbo, 'ci-gate-turbo', fallback | frozen, True)
gate(turbo, 'ci-gate-turbo', fallback | frozen | {
    'needs.validate-release-presence.outputs.release-entry': 'true',
}, False)
for result in ['failure', 'cancelled', 'skipped']:
    gate(turbo, 'ci-gate-turbo', fallback | {'needs.validate-release-presence.result': result}, False)

for event in ['pull_request', 'merge_group', 'push']:
    selected = context(ios=False, ts=True, event=event)
    assert not condition(turbo['cli-e2e-01-serial'], selected, cancelled=True), \
        'host CLI E2E must stop when the workflow is cancelled'
    for name in ['prepare-cli', 'cli-e2e-01-serial']:
        assert condition(turbo[name], selected), name
        for failure in ['failure', 'cancelled', 'skipped']:
            gate(turbo, 'ci-gate-turbo', selected | {f'needs.{name}.result': failure}, False)
for name in ['prepare-cli', 'cli-e2e-01-serial']:
    assert not condition(turbo[name], native), name
    gate(turbo, 'ci-gate-turbo', native | {f'needs.{name}.result': 'skipped'}, True)

preflight_steps = turbo['preflight']['steps']
admission_step = next(s for s in preflight_steps if s.get('name') == 'Check PR CI limits')
release_step = next(s for s in preflight_steps if s.get('id') == 'release')
ts_checks_step = next(s for s in preflight_steps if s.get('id') == 'ts-checks')
assert preflight_steps.index(admission_step) < preflight_steps.index(release_step) < preflight_steps.index(ts_checks_step)
assert condition(admission_step, {'github.event_name': 'pull_request'})
assert not condition(admission_step, {'github.event_name': 'merge_group'})
assert not condition(admission_step, {'github.event_name': 'push'})
assert condition(ts_checks_step, {'steps.release.outputs.skip': 'false'})
assert not condition(ts_checks_step, {'steps.release.outputs.skip': 'true'})

for result in ['failure', 'cancelled', 'skipped']:
    blocked = context(ios=False, ts=True) | {'needs.preflight.result': result}
    for downstream in ['validate-release-presence', 'file-size-check', 'test-api', 'deploy-api', 'deploy-app']:
        assert not condition(turbo[downstream], blocked), (downstream, result)
    assert condition(turbo['ci-gate-turbo'], blocked)
    gate(turbo, 'ci-gate-turbo', blocked, False)
    # Release classification cannot turn a rejected preflight into a pass.
    gate(turbo, 'ci-gate-turbo', blocked | {'needs.preflight.outputs.skip': 'true'}, False)

for job in ts_jobs + artifacts:
    assert not condition(turbo[job], native), job
assert condition(turbo['lint-runtime-api-compat'], native)
for job in ['bench-app']:
    assert not condition(benchmark[job], native), job
    assert condition(benchmark[job], context(ios=False, ts=True)), job
    assert condition(benchmark[job], context(ios=False, ts=True, event='push')), job
for job in ['codeql', 'pnpm-audit']:
    assert not condition(security[job], native), job
for job in ['action-pins', 'semgrep', 'gitleaks', 'actionlint', 'workflow-script-tests', 'pr-title']:
    assert condition(security[job], native), job
for job in ts_jobs:
    assert condition(turbo[job], context(ios=False, ts=True)), job
    assert condition(turbo[job], context(ios=False, ts=True, event='merge_group')), job
    assert not condition(turbo[job], context(ios=False, ts=True, event='push')), job
    assert not condition(turbo[job], context(ios=False, ts=False)), job
# A template-only runner change still exercises the pinned CLI and must
# fail the gate if this one browser job is cancelled, failed or skipped.
for event in ['pull_request', 'merge_group']:
    runner = context(ios=False, ts=False, crates=True, event=event) | {
        'needs.preflight.outputs.browser-contract': 'true',
    }
    assert condition(turbo['test-browser-extension'], runner)
    assert not condition(turbo['test-cli'], runner)
    gate(turbo, 'ci-gate-turbo', runner, True)
    for result in ['failure', 'cancelled', 'skipped']:
        gate(turbo, 'ci-gate-turbo', runner | {'needs.test-browser-extension.result': result}, False)
for job in ['lint-eslint-api', 'lint-eslint-app', 'lint-db-dependencies',
            'test-browser-extension-package', 'test-browser-extension']:
    for result in ['failure', 'cancelled', 'skipped']:
        gate(turbo, 'ci-gate-turbo', context(ios=False, ts=True) | {f'needs.{job}.result': result}, False)
for job in artifacts:
    assert 'preflight' in turbo[job]['needs']
    assert condition(turbo[job], context(ios=False, ts=True)), job
    assert condition(turbo[job], context(ios=False, ts=False)), job  # crates-only is unchanged.
    assert condition(turbo[job], context(ios=False, ts=True, event='push')), job
    released = context(ios=False, ts=True, event='merge_group', release=True)
    released['needs.preflight.outputs.ios-only'] = ''
    released['needs.preflight.outputs.turbo-ts-checks-needed'] = ''
    assert condition(turbo[job], released), job
    assert not condition(turbo[job], released, cancelled=True), job
    for result in ['failure', 'cancelled', 'skipped']:
        broken = context(ios=False, ts=True)
        broken['needs.preflight.result'] = result
        assert not condition(turbo[job], broken), (job, result)
        assert not condition(turbo[job], broken | {'needs.preflight.outputs.skip': 'true'}), (job, result)

for job in ts_jobs + artifacts:
    native[f'needs.{job}.result'] = 'skipped'
native['needs.test-subscription-usage-cli-parity.result'] = 'skipped'
gate(turbo, 'ci-gate-turbo', native, True)
for job in ts_jobs + ['lint-runtime-api-compat', 'test-subscription-usage-cli-parity'] + artifacts:
    for failure in ['failure', 'cancelled']:
        gate(turbo, 'ci-gate-turbo', native | {f'needs.{job}.result': failure}, False)
# Subscription usage CLI parity runs on API, crates, or CI changes (non-push),
# including pure crates PRs that skip TypeScript checks.
assert 'test-subscription-usage-cli-parity' in turbo['ci-gate-turbo']['needs']
assert not condition(turbo['test-subscription-usage-cli-parity'], native)
for event in ['pull_request', 'merge_group']:
    for selected in [
        context(ios=False, ts=True, event=event, api=True),
        context(ios=False, ts=False, event=event, api=False, crates=True),
        context(ios=False, ts=False, event=event, api=False, ci=True),
    ]:
        assert condition(turbo['test-subscription-usage-cli-parity'], selected)
        for job in ts_jobs:
            if selected['needs.preflight.outputs.turbo-ts-checks-needed'] == 'false':
                selected[f'needs.{job}.result'] = 'skipped'
        gate(turbo, 'ci-gate-turbo', selected, True)
        for result in ['failure', 'cancelled', 'skipped']:
            gate(turbo, 'ci-gate-turbo', selected | {'needs.test-subscription-usage-cli-parity.result': result}, False)
assert not condition(turbo['test-subscription-usage-cli-parity'], context(ios=False, ts=True, event='push', api=True))
# The runtime API compatibility lint is required whenever it is selected.
assert 'lint-runtime-api-compat' in turbo['ci-gate-turbo']['needs']
assert 'continue-on-error' not in turbo['lint-runtime-api-compat']
for event in ['pull_request', 'merge_group']:
    for ios in [False, True]:
        selected = context(ios=ios, ts=not ios, event=event)
        assert condition(turbo['lint-runtime-api-compat'], selected)
        gate(turbo, 'ci-gate-turbo', selected, True)
        for result in ['failure', 'cancelled', 'skipped']:
            gate(turbo, 'ci-gate-turbo', selected | {'needs.lint-runtime-api-compat.result': result}, False)
for failure in ['failure', 'cancelled', 'skipped']:
    gate(turbo, 'ci-gate-turbo', native | {'needs.preflight.result': failure}, False)
for ios in ['false', '']:
    gate(turbo, 'ci-gate-turbo', native | {'needs.preflight.outputs.ios-only': ios}, False)
for needed in ['true', '']:
    gate(turbo, 'ci-gate-turbo', native | {'needs.preflight.outputs.turbo-ts-checks-needed': needed}, False)
released = context(ios=False, ts=True, event='merge_group', release=True)
for value in ['', 'false', '1']:
    gate(turbo, 'ci-gate-turbo', released | {'vars.PRODUCTION_RELEASE_FREEZE': value}, True)
for value in ['true', 'TRUE', 'True']:
    gate(turbo, 'ci-gate-turbo', released | {'vars.PRODUCTION_RELEASE_FREEZE': value}, False)
gate(turbo, 'ci-gate-turbo', context(ios=False, ts=True, event='merge_group') | frozen, True)
for event in ['pull_request', 'push']:
    gate(turbo, 'ci-gate-turbo', context(ios=False, ts=True, event=event, release=True) | frozen, True)
for job in artifacts:
    for failure in ['failure', 'cancelled', 'skipped']:
        gate(turbo, 'ci-gate-turbo', released | {f'needs.{job}.result': failure}, False)

# Exercise the actual E2E gate instead of pinning check_result command spelling.
e2e = ['cli-e2e-02-browser', 'cli-e2e-02-playwright',
       'cli-e2e-03-runner-prepare', 'cli-e2e-03-runner-bootstrap', 'cli-e2e-03-runner']
runner_e2e = e2e[2:]
for needed in ['false', 'true']:
    selected = context(ios=False, ts=True) | {
        'needs.preflight.outputs.turbo-runner-consumer-needed': needed,
    }
    for job in e2e:
        for failure in ['failure', 'cancelled']:
            gate(turbo, 'ci-gate-turbo', selected | {f'needs.{job}.result': failure}, False)
    for job in runner_e2e:
        gate(turbo, 'ci-gate-turbo', selected | {f'needs.{job}.result': 'skipped'}, needed == 'false')
    for job in ['cli-e2e-02-playwright-finalize', 'cli-e2e-03-runner-cleanup']:
        for failure in ['failure', 'cancelled']:
            gate(turbo, 'ci-gate-turbo', selected | {f'needs.{job}.result': failure}, True)

native = context()
for job in ['codeql', 'pnpm-audit']:
    native[f'needs.{job}.result'] = 'skipped'
gate(security, 'ci-gate-security', native, True)
for job in ['detect-release', 'action-pins', 'detect-native-only', 'pr-title', 'semgrep', 'codeql', 'pnpm-audit',
            'actionlint', 'workflow-script-tests', 'gitleaks']:
    for failure in ['failure', 'cancelled']:
        gate(security, 'ci-gate-security', native | {f'needs.{job}.result': failure}, False)
gate(security, 'ci-gate-security', native | {'needs.detect-native-only.result': 'skipped'}, False)
for event in ['pull_request', 'merge_group']:
    for needed in ['false', 'true', '']:
        selection = native | {
            'github.event_name': event,
            'needs.detect-native-only.outputs.workflow-script-tests-needed': needed,
            'needs.workflow-script-tests.result': 'skipped',
        }
        assert condition(script_tests, selection) == (needed != 'false')
        gate(security, 'ci-gate-security', selection, needed == 'false')
        for job in ['detect-native-only', 'workflow-script-tests']:
            for result in ['failure', 'cancelled']:
                gate(security, 'ci-gate-security', selection | {f'needs.{job}.result': result}, False)
for ios in ['false', '']:
    gate(security, 'ci-gate-security', native | {'needs.detect-native-only.outputs.ios-only': ios}, False)
for codeql_needed in ['true', '']:
    gate(security, 'ci-gate-security', native | {'needs.detect-native-only.outputs.codeql-needed': codeql_needed}, False)
# Non-iOS native/docs PRs (e.g. android/crates/desktop/docs) skip CodeQL while still running pnpm-audit.
non_js_native = context(ios=False, ts=False, codeql=False)
assert not condition(security['codeql'], non_js_native)
assert condition(security['pnpm-audit'], non_js_native)
gate(security, 'ci-gate-security', non_js_native | {'needs.codeql.result': 'skipped'}, True)
gate(security, 'ci-gate-security', non_js_native | {'needs.codeql.result': 'failure'}, False)
# Native PRs that edit JS/TS scripts under ios/ still run and require CodeQL.
ios_js_script = context(ios=True, ts=False, codeql=True)
assert condition(security['codeql'], ios_js_script)
assert not condition(security['pnpm-audit'], ios_js_script)
gate(security, 'ci-gate-security', ios_js_script | {'needs.pnpm-audit.result': 'skipped'}, True)
gate(security, 'ci-gate-security', ios_js_script | {'needs.pnpm-audit.result': 'skipped', 'needs.codeql.result': 'skipped'}, False)
normal = context(ios=False, ts=True)
gate(security, 'ci-gate-security', normal, True)
for job in ['codeql', 'pnpm-audit']:
    assert condition(security[job], normal)
    assert condition(security[job], context(ios=False, ts=True, event='push'))

# Even a requested publication can only run on a push to protected main.
publish = next(step for step in security['codeql']['steps']
               if step.get('env', {}).get('CODEQL_PATH'))
for event, ref, expected in [('pull_request', 'refs/pull/42/merge', False),
                             ('push', 'refs/heads/topic', False),
                             ('push', 'refs/heads/main', True)]:
    assert condition(publish, {'github.event_name': event, 'github.ref': ref,
                               'steps.overlay-cache.outputs.publish': 'true'}) == expected

queued = context(ios=False, ts=True, event='merge_group')
assert not condition(security['codeql'], queued)
queued['needs.codeql.result'] = 'skipped'
gate(security, 'ci-gate-security', queued, True)
released = context(ios=False, ts=True, event='merge_group', release=True)
for job in ['detect-native-only', 'pr-title', 'semgrep', 'codeql', 'pnpm-audit', 'actionlint',
            'workflow-script-tests', 'gitleaks']:
    released[f'needs.{job}.result'] = 'skipped'
for job in ['action-pins', 'release-workspace-coverage']:
    assert not condition(security[job], released)
    released[f'needs.{job}.result'] = 'skipped'
gate(security, 'ci-gate-security', released, True)
gate(security, 'ci-gate-security', released | {'needs.detect-release.result': 'failure'}, False)
assert 'action-pins' in security['ci-gate-security']['needs']
for event in ['pull_request', 'merge_group', 'push']:
    for result in ['failure', 'cancelled', 'skipped']:
        for release in [False, True]:
            values = context(event=event, release=release)
            values['needs.action-pins.result'] = result
            if event == 'merge_group' and release:
                values['needs.release-workspace-coverage.result'] = 'skipped'
                assert not condition(security['action-pins'], values)
                gate(security, 'ci-gate-security', values, result == 'skipped')
                continue
            assert condition(security['action-pins'], values)
            gate(security, 'ci-gate-security', values, False)

# Android must publish a result even when detection fails or native work is skipped.
android = workflow('android')
android_gate = android['ci-gate-android']
validation_jobs = ['module-tests', 'lint', 'app-jvm-tests', 'node', 'instrumentation', 'release-smoke', 'play-bundle']
assert {'detect', *validation_jobs} <= set(android_gate['needs'])
for needed, play in [(True, True), (True, False), (False, False)]:
    selected = dict.fromkeys(validation_jobs, needed)
    selected['play-bundle'] = play
    values = {
        'github.event_name': 'pull_request',
        'needs.detect.result': 'success',
        'needs.detect.outputs.skip': 'false',
        'needs.detect.outputs.android-release': '',
        'needs.detect.outputs.needed': str(needed).lower(),
        'needs.detect.outputs.play-needed': str(play).lower(),
        'needs.detect.outputs.bypass-android-test': 'false',
        **{f'needs.{job}.result': 'success' if enabled else 'skipped' for job, enabled in selected.items()},
    }
    for job in validation_jobs:
        assert condition(android[job], values) == selected[job]
    assert condition(android_gate, values, cancelled=True)
    gate(android, 'ci-gate-android', values, True)
    for failure in ['failure', 'cancelled', 'skipped']:
        blocked = values | {'needs.detect.result': failure}
        for job in validation_jobs:
            assert not condition(android[job], blocked)
        assert condition(android_gate, blocked)
        gate(android, 'ci-gate-android', blocked, False)
    for job in validation_jobs:
        for result in ['failure', 'cancelled', 'skipped' if selected[job] else 'success']:
            blocked = values | {f'needs.{job}.result': result}
            if job == 'node':
                for consumer in ['instrumentation', 'release-smoke', 'play-bundle']:
                    assert not condition(android[consumer], blocked)
            assert condition(android_gate, blocked)
            gate(android, 'ci-gate-android', blocked, False)
    for invalid in ['', 'unknown']:
        gate(android, 'ci-gate-android', values | {'needs.detect.outputs.needed': invalid}, False)
        gate(android, 'ci-gate-android', values | {'needs.detect.outputs.play-needed': invalid}, False)
        gate(android, 'ci-gate-android', values | {'needs.detect.outputs.bypass-android-test': invalid}, False)

bypass_android = {
    'github.event_name': 'merge_group',
    'needs.detect.result': 'success',
    'needs.detect.outputs.skip': 'false',
    'needs.detect.outputs.android-release': 'false',
    'needs.detect.outputs.needed': 'true',
    'needs.detect.outputs.play-needed': 'true',
    'needs.detect.outputs.bypass-android-test': 'true',
    **{f'needs.{job}.result': 'skipped' for job in validation_jobs},
}
for job in validation_jobs:
    assert not condition(android[job], bypass_android), job
gate(android, 'ci-gate-android', bypass_android, True)
gate(android, 'ci-gate-android', bypass_android | {'needs.detect.outputs.play-needed': 'false'}, True)
gate(android, 'ci-gate-android', bypass_android | {'needs.detect.outputs.needed': 'false'}, True)
for event in ['pull_request', 'push', 'workflow_dispatch']:
    gate(android, 'ci-gate-android', bypass_android | {'github.event_name': event}, False)
gate(android, 'ci-gate-android', bypass_android | {'needs.detect.outputs.needed': 'false', 'needs.detect.outputs.play-needed': 'false'}, False)
for job in validation_jobs:
    for result in ['success', 'failure', 'cancelled']:
        gate(android, 'ci-gate-android', bypass_android | {f'needs.{job}.result': result}, False)

# A release must run the full suite even when release-please lookup failed
# and the ordinary merge queue is bypassed.
outputs = android['detect']['outputs']
for flag in ['true', '1', 'false']:
    for skip, target in [('true', 'true'), ('false', 'true'), ('false', 'false')]:
        inputs = {
            'github.event_name': 'merge_group',
            'steps.release.outputs.skip': skip,
            'steps.target.outputs.android': target,
            'steps.changes.outputs.needed': 'true',
            'steps.changes.outputs.play-needed': 'true',
            'vars.CI_BYPASS_ANDROID_TEST': flag,
        }
        bypass = condition({'if': outputs['bypass-android-test']}, inputs)
        assert bypass == (target == 'false' and flag != 'false')

release_android = bypass_android | {
    'needs.detect.outputs.skip': 'true',
    'needs.detect.outputs.android-release': 'true',
    'needs.detect.outputs.bypass-android-test': 'false',
    **{f'needs.{job}.result': 'success' for job in validation_jobs},
}
for job in validation_jobs:
    assert condition(android[job], release_android), job
    for result in ['skipped', 'failure', 'cancelled']:
        gate(android, 'ci-gate-android', release_android | {f'needs.{job}.result': result}, False)
gate(android, 'ci-gate-android', release_android, True)
gate(android, 'ci-gate-android', release_android | {'needs.detect.outputs.skip': 'false'}, True)
gate(android, 'ci-gate-android', bypass_android | {'needs.detect.outputs.android-release': 'true'}, False)
gate(android, 'ci-gate-android', release_android | {
    'needs.detect.outputs.play-needed': 'false', 'needs.play-bundle.result': 'skipped',
}, False)
other_release = bypass_android | {
    'needs.detect.outputs.skip': 'true',
    'needs.detect.outputs.bypass-android-test': 'false',
    'needs.detect.outputs.needed': '',
    'needs.detect.outputs.play-needed': '',
}
gate(android, 'ci-gate-android', other_release, True)
for target in ['', 'unknown', 'true']:
    gate(android, 'ci-gate-android', other_release | {'needs.detect.outputs.android-release': target}, False)

# ci-gate-android and ci-gate-ios steps follow CI_BYPASS_ANDROID_TEST / CI_BYPASS_IOS_TEST
# via continue-on-error on non-release runs (including pull_request) while keeping releases
# and failed detect hard-gated.
android_validate = next(s for s in android_gate['steps'] if s.get('name') == 'Validate CI results')
android_download = next(s for s in android_gate['steps'] if s.get('name') == 'Download Debug device shard results')
android_coverage = next(s for s in android_gate['steps'] if s.get('name') == 'Verify complete Debug device coverage')
assert android_validate.get('id') == 'validate'
assert android_download.get('id') == 'download'
for step in [android_validate, android_download, android_coverage]:
    for detect_result in ['success', 'failure']:
        for release_flag in ['', 'false', 'true']:
            for bypass_flag in ['true', '1', 'false', '']:
                inputs = {
                    'needs.detect.result': detect_result,
                    'needs.detect.outputs.android-release': release_flag,
                    'vars.CI_BYPASS_ANDROID_TEST': bypass_flag,
                }
                expected_coe = (
                    detect_result == 'success'
                    and release_flag != 'true'
                    and bypass_flag in ('true', '1')
                )
                assert condition({'if': step['continue-on-error']}, inputs) == expected_coe, (step['name'], inputs)
for step in android_gate['steps'][1:]:
    assert "steps.validate.outcome == 'success'" in step['if'], step

ios = workflow('ios')
ios_gate = ios['ci-gate-ios']
ios_validate = next(s for s in ios_gate['steps'] if s.get('name') == 'Validate iOS check results')
ios_receipt = next(s for s in ios_gate['steps'] if s.get('name') == 'Record ordinary queue test evidence')
assert ios_validate.get('id') == 'validate'
assert "steps.validate.outcome == 'success'" in ios_receipt['if']
for detect_result in ['success', 'failure']:
    for release_flag in ['false', 'true', '']:
        for bypass_flag in ['true', '1', 'false', '']:
            inputs = {
                'needs.detect.result': detect_result,
                'needs.detect.outputs.release': release_flag,
                'vars.CI_BYPASS_IOS_TEST': bypass_flag,
            }
            expected_coe = (
                detect_result == 'success'
                and release_flag == 'false'
                and bypass_flag in ('true', '1')
            )
            assert condition({'if': ios_validate['continue-on-error']}, inputs) == expected_coe, inputs

print('native-only workflow selection and gates: ok')
PY
