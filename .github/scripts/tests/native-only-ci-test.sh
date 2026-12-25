#!/usr/bin/env bash
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
python3 - "$repo_root" <<'PY'
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

source = Path(sys.argv[1])
script = source / '.github/scripts/checks/detect-native-only.sh'

def run(args, *, cwd, env=None, check=True):
    return subprocess.run(args, cwd=cwd, env=env, text=True, capture_output=True, check=check)

with tempfile.TemporaryDirectory() as temp:
    repo = Path(temp)
    def git(*args):
        return run(['git', *args], cwd=repo).stdout.strip()
    git('init', '--quiet', '--initial-branch=main')
    git('config', 'user.name', 'CI Selection Test')
    git('config', 'user.email', 'ci-selection@example.invalid')
    git('config', 'commit.gpgsign', 'false')
    def write(path, text):
        target = repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)
    def commit(message):
        git('add', '--all')
        git('commit', '--quiet', '-m', message)
        return git('rev-parse', 'HEAD')
    for path in ['ios/App.swift', 'crates/lib.rs', 'turbo/app.ts']:
        write(path, 'original')
    base = commit('base')
    def branch(name):
        git('switch', '--quiet', '-C', name, base)
    def detect(event='pull_request', ref=base, checkout='refs/heads/feature', reject=False):
        env = dict(os.environ)
        for key in ['EVENT_NAME', 'GITHUB_EVENT_NAME', 'CHECKOUT_REF', 'GITHUB_REF',
                    'PULL_REQUEST_BASE_SHA', 'MERGE_GROUP_BASE_SHA']:
            env.pop(key, None)
        env.update(EVENT_NAME=event, CHECKOUT_REF=checkout)
        if ref is not None:
            env.update(PULL_REQUEST_BASE_SHA=ref, MERGE_GROUP_BASE_SHA=ref)
        result = run(['bash', str(script)], cwd=repo, env=env, check=False)
        if reject:
            assert result.returncode != 0, result.stdout
            assert 'ios-only=true' not in result.stdout
            return
        assert result.returncode == 0, result.stderr
        return dict(line.split('=', 1) for line in result.stdout.splitlines())
    def expect(ios_only, ts_needed, codeql_needed, *, scripts=True, desktop=False, **args):
        actual = detect(**args)
        assert actual == {'ios-only': str(ios_only).lower(),
                          'turbo-ts-checks-needed': str(ts_needed).lower(),
                          'codeql-needed': str(codeql_needed).lower(),
                          'workflow-script-tests-needed': str(scripts).lower(),
                          'desktop-needed': str(desktop).lower()}, actual

    expect(False, True, True, desktop=True)  # Empty diffs are not an exemption.
    branch('ios')
    write('ios/App.swift', 'changed')
    write('ios/name\nwith-newline.swift', 'changed')
    ios_head = commit('ios')
    expect(True, False, False, scripts=False, desktop=False)
    expect(True, False, False, scripts=False, desktop=False, event='merge_group')
    expect(False, True, True, desktop=True, event='push')
    git('rm', '--quiet', 'ios/App.swift')
    commit('delete ios')
    expect(True, False, False, scripts=False, desktop=False, ref=ios_head)

    branch('ios-docs')
    write('docs/ios/mobile-design-system.md', '# Design')
    commit('iOS guidance')
    expect(True, False, False, scripts=False, desktop=False)
    write('ios/App.swift', 'follow-up')
    write('ios/Tools/ComputerClient/README.md', '# Controls')
    commit('iOS app')
    for event in ['pull_request', 'merge_group']:
        expect(True, False, False, scripts=False, desktop=False, event=event)
    write('ios/Okou/Resources/Chat.xcstrings', '{}')
    commit('catalog still requires CodeQL')
    expect(True, False, True, scripts=False, desktop=False)
    write('docs/ios/example.js', 'example()')
    commit('executable documentation input')
    expect(False, True, True)

    branch('mobile-design-docs')
    write('mobile/design/principles.md', '# Mobile design principles\n')
    write('mobile/design/shared/foundations.md', '# Foundations\n')
    mobile_docs_head = commit('mobile design specs')
    for event in ['pull_request', 'merge_group']:
        expect(False, False, False, scripts=False, desktop=False, event=event)
    expect(False, True, True, desktop=True, event='push')
    write('mobile/design/example.js', 'example()\n')
    commit('non-markdown input under mobile/design')
    expect(False, True, True)
    git('switch', '--quiet', '-C', 'mobile-design-rename-out', mobile_docs_head)
    git('mv', 'mobile/design/principles.md', 'turbo/principles.md')
    commit('move out of mobile/design')
    expect(False, True, False, ref=mobile_docs_head)
    git('switch', '--quiet', '-C', 'mobile-design-mixed', mobile_docs_head)
    write('turbo/app.ts', 'api change')
    commit('mixed mobile design and turbo')
    expect(False, True, True)

    branch('desktop-cache')
    write('ios/scripts/build-cache.py', 'shared')
    commit('cache input')
    write('ios/App.swift', 'unrelated head')
    commit('app')
    expect(True, False, False, desktop=True, event='merge_group')
    git('mv', 'ios/scripts/build-cache.py', 'ios/cache.swift')
    commit('move cache helper')
    expect(True, False, False, desktop=True, ref='HEAD^')

    branch('ios-mjs')
    write('ios/scripts/testflight.mjs', 'console.log(1)\n')
    commit('ios js script')
    expect(True, False, True, desktop=False)  # Native scripts still require CodeQL and workflow tests.

    branch('ios-package')
    write('ios/Packages/ChatData/Package.swift', 'package')
    commit('package configuration')
    expect(True, False, False, desktop=False)

    branch('crates')
    write('crates/lib.rs', 'changed')
    commit('crates')
    expect(False, False, False)
    expect(False, False, False, event='merge_group')
    write('ios/App.swift', 'also changed')
    commit('mixed native')
    expect(False, True, False)

    branch('crates-mjs')
    write('crates/runner/tests/chromium-https.mjs', 'export {}\n')
    commit('crates js script')
    expect(False, False, True)

    branch('crates-yaml')
    write('crates/lefthook.yml', 'pre-commit: {}\n')
    commit('CodeQL YAML input')
    expect(False, False, True)

    branch('android-desktop-docs')
    write('android/app/Main.kt', 'class Main\n')
    write('desktop/Sources/App.swift', 'struct App {}\n')
    write('docs/testing.md', '# Testing\n')
    write('README.md', '# Repo\n')
    commit('non-js native and docs')
    expect(False, True, False, desktop=True)

    branch('desktop-mjs')
    write('desktop/scripts/update-manifest.mjs', 'export {}\n')
    commit('desktop js script')
    expect(False, True, True, desktop=True)

    for name, path, ts, codeql, desktop in [
        ('desktop', 'desktop/Okou/App/Window.swift', False, False, True),
        ('android', 'android/app/src/main/Main.kt', False, False, False),
        ('android-ui', 'android/core/ui/src/main/res/drawable/item.xml', False, True, False),
        ('android-js', 'android/scripts/validate.mjs', True, True, False),
        ('android-contract', 'android/core/api/src/main/kotlin/ai/okou/android/api/generated/Models.kt', True, False, False),
        ('android-history', 'android/core/api/src/test/kotlin/ai/okou/android/api/historyfixtures/ApiModels.kt', True, False, False),
        ('android-previews', 'android/feature/artifacts/src/main/kotlin/ai/okou/android/artifacts/OfficialArtifactPreviews.kt', True, False, False),
        ('desktop-contract', 'desktop/Okou/Core/Generated/ApiRoutes.swift', True, False, True),
        ('web', 'turbo/apps/platform/src/main.ts', True, True, False),
        ('api', 'turbo/apps/api/src/signals/routes/test.ts', True, True, False),
        ('chrome', 'turbo/apps/desktop-browser-extension/src/worker.js', True, True, True),
        ('node', 'crates/okou-node/src/main.rs', False, False, True),
        ('node-transport', 'crates/ably-subscriber/src/lib.rs', False, False, True),
        ('rust-deps', 'crates/Cargo.lock', False, False, True),
        ('desktop-cache', '.github/actions/restore-desktop-cache/action.yml', True, True, True),
        ('r2-cache-core', '.github/scripts/r2_cache_core.py', True, True, True),
        ('android-r2-cache', 'android/scripts/r2-ci-cache.py', True, False, False),
        ('classifier', '.github/scripts/checks/classify-native-changes.sh', True, True, True),
    ]:
        branch('change-' + name)
        write(path, 'changed')
        commit(name)
        for event in ['pull_request', 'merge_group']:
            expect(False, ts, codeql, desktop=desktop, event=event)

    branch('desktop-mixed')
    write('desktop/Okou/Screen\nView.swift', 'struct View {}')
    commit('earlier desktop change')
    write('turbo/app.ts', 'last web change')
    commit('web')
    expect(False, True, True, desktop=True, event='merge_group')
    git('mv', 'desktop/Okou/Screen\nView.swift', 'turbo/Screen.swift')
    commit('move away from Desktop')
    expect(False, True, True, desktop=True, ref='HEAD^')

    branch('rename-out')
    git('mv', 'ios/App.swift', 'turbo/App.swift')
    commit('move out of ios')
    expect(False, True, True)
    branch('rename-in')
    git('mv', 'turbo/app.ts', 'ios/app.ts')
    commit('move into ios')
    expect(False, True, True)

    branch('mixed')
    write('turbo/app.ts', 'earlier api change')
    commit('api')
    write('ios/App.swift', 'last native change')
    commit('ios')
    expect(False, True, True, event='merge_group')  # Include earlier queue entries.
    branch('workflow')
    write('.github/workflows/ios.yml', 'changed')
    write('ios/App.swift', 'changed')
    commit('workflow and native')
    expect(False, True, True)

    branch('advanced-main')
    write('turbo/app.ts', 'main advanced')
    advanced = commit('main change')
    git('merge', '--quiet', '--no-ff', ios_head, '-m', 'synthetic PR merge')
    expect(True, False, False, scripts=False, desktop=False, checkout='refs/pull/1/merge')
    git('switch', '--quiet', '--detach', ios_head)
    expect(True, False, False, scripts=False, desktop=False, ref=advanced)  # Direct PR heads use their merge base.
    detect(event='merge_group', ref=advanced, reject=True)
    detect(event='merge_group', ref='missing-ref', reject=True)
    detect(event='merge_group', ref=None, reject=True)
    detect(ref=None, reject=True)
    detect(event='unexpected', reject=True)

print('native-only change detection: ok')
PY
