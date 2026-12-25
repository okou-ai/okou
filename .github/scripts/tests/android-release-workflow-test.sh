#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
python3 - "$root" <<'PY'
import base64
import gzip
import hashlib
import json
import os
from pathlib import Path
import runpy
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

root = Path(sys.argv[1])
workflow = json.loads(subprocess.check_output(
    ['yq', '-o=json', '.', str(root / '.github/workflows/release-please.yml')], text=True))
jobs = workflow['jobs']
release = jobs['release-please']
job = jobs['publish-android']
condition = job['if'].removeprefix('${{').removesuffix('}}').strip()
for value, expected in [('true', True), ('false', False), ('', False)]:
    expression = condition.replace('needs.release-please.outputs.android_release_created', repr(value))
    assert eval(expression, {'__builtins__': {}}, {}) is expected
release_checkout = next(step for step in job['steps'] if step.get('uses', '').startswith('actions/checkout'))
assert release_checkout['with']['ref'] == '${{ needs.release-please.outputs.release_target }}'
assert release_checkout['with']['persist-credentials'] is False
assert release_checkout['with']['fetch-depth'] == 1
assert job['env']['ANDROID_RELEASE_SOURCE_SHA'] == release_checkout['with']['ref']
history, = (step for step in job['steps'] if step.get('name') == 'Fetch complete history for the release source')
publisher, = (step for step in job['steps'] if 'SENTRY_DSN_ANDROID' in step.get('env', {}))
assert job['steps'].index(release_checkout) < job['steps'].index(history) < job['steps'].index(publisher)

with tempfile.TemporaryDirectory() as temp:
    origin = Path(temp) / 'origin'
    source = Path(temp) / 'source'

    def git(directory, *args):
        return subprocess.check_output(['git', '-C', str(directory), *args], text=True).strip()

    origin.mkdir()
    git(origin, 'init', '-q', '--initial-branch=main')
    git(origin, 'config', 'uploadpack.allowFilter', 'true')
    for message in ('ancestor', 'release', 'later push'):
        git(origin, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.com',
            'commit', '-q', '--allow-empty', '-m', message)
    release_sha = git(origin, 'rev-parse', 'HEAD^')
    git(origin, 'tag', 'later-tag')
    source.mkdir()
    git(source, 'init', '-q')
    git(source, 'remote', 'add', 'origin', origin.as_uri())
    git(source, 'fetch', '-q', '--depth=1', '--no-tags', 'origin', release_sha)
    git(source, 'switch', '-q', '--detach', release_sha)
    subprocess.run(['bash', '-ec', history['run']], cwd=source, check=True,
                   env=dict(os.environ, ANDROID_RELEASE_SOURCE_SHA=release_sha, GITHUB_SHA='invalid'))
    assert git(source, 'rev-parse', 'HEAD') == release_sha
    assert git(source, 'rev-parse', '--is-shallow-repository') == 'false'
    assert git(source, 'rev-list', '--count', 'HEAD') == '2'
    assert git(source, 'for-each-ref', 'refs/remotes', 'refs/tags') == ''

    # Reject other ABIs before signing even if the Node library is ARM64-only.
    app = source / 'android'
    app.mkdir()
    (app / 'scripts').symlink_to(root / 'android/scripts')
    (app / 'version.txt').write_text('1.2.3')
    (app / 'gradlew').symlink_to('/bin/true')
    outputs = app / 'app/build/outputs'
    mapping = outputs / 'mapping/release/mapping.txt'
    mapping.parent.mkdir(parents=True)
    mapping.write_text('fixture')
    apk = outputs / 'apk/release/app-release.apk'
    apk.parent.mkdir(parents=True)
    with zipfile.ZipFile(apk, 'w') as archive:
        archive.writestr('lib/arm64-v8a/libokou_node_android.so', b'arm64')
        archive.writestr('lib/armeabi-v7a/libsqliteJni.so', b'arm')
    sdk = source / 'sdk'
    tools = sdk / 'build-tools/37.0.0'
    tools.mkdir(parents=True)
    (tools / 'apksigner').symlink_to('/bin/false')
    (tools / 'aapt').write_text(
        "#!/bin/sh\necho \"package: name='ai.okou.android' versionCode='2' versionName='1.2.3' fixture\"\n")
    (tools / 'zipalign').write_text('#!/bin/sh\nif [ "$1" = -f ]; then cp "$5" "$6"; fi\n')
    for name in ('aapt', 'zipalign'):
        (tools / name).chmod(0o755)
    staging = source / 'staging'
    result = subprocess.run(
        ['bash', root / '.github/scripts/artifacts/build-okou-android-apk.sh', '1.2.3', staging],
        cwd=source, env=dict(os.environ, ANDROID_HOME=str(sdk)), text=True, capture_output=True)
    assert result.returncode != 0 and 'armeabi-v7a' in result.stderr, result
    assert not staging.exists()

assert job['environment'] == 'production'
assert job['permissions'] == {'contents': 'write'}
# The only Actions artifact consumed by the publisher is the current run's JNI set.
release_download, = (s for s in job['steps'] if 'artifact' in s.get('uses', ''))
assert release_download['uses'].startswith('actions/download-artifact@')
sign = next(step for step in job['steps'] if 'ANDROID_RELEASE_KEYSTORE_BASE64' in step.get('env', {}))
assert sign['env'] == {
    'ANDROID_RELEASE_KEYSTORE_BASE64': '${{ secrets.ANDROID_RELEASE_KEYSTORE_BASE64 }}',
    'ANDROID_RELEASE_KEYSTORE_PASSWORD': '${{ secrets.ANDROID_RELEASE_KEYSTORE_PASSWORD }}',
    'ANDROID_RELEASE_KEY_ALIAS': '${{ vars.ANDROID_RELEASE_KEY_ALIAS }}',
}
assert not sign.get('continue-on-error', False)
for step in job['steps']:
    if step is not sign:
        assert 'secrets.ANDROID_RELEASE_' not in json.dumps(step)
assert job['env']['ANDROID_VERSION'] == '${{ needs.release-please.outputs.android_version }}'
assert job['env']['ANDROID_TAG'] == '${{ needs.release-please.outputs.android_tag }}'
for output, suffix in [('android_version', 'version'), ('android_tag', 'tag_name'),
                       ('android_release_created', 'release_created')]:
    assert release['outputs'][output] == "${{ steps.release.outputs['android--" + suffix + "'] }}"
assert 'publish-android' in jobs['update-rollback-dashboard']['needs']
play_job = jobs['publish-android-play']
assert play_job['if'] == job['if'] and set(play_job['needs']) == set(job['needs'])
assert 'publish-android-play' not in jobs['update-rollback-dashboard']['needs']
assert play_job['environment'] == 'production'
assert play_job['permissions'] == {'contents': 'read', 'id-token': 'write'}
for key in ('ANDROID_VERSION', 'ANDROID_TAG', 'ANDROID_RELEASE_SOURCE_SHA'):
    assert play_job['env'][key] == job['env'][key]
play_steps = play_job['steps']
assert release_checkout in play_steps and history in play_steps and release_download in play_steps
assert 'OKOU_ANDROID_CI_VERSION_CODE' not in json.dumps(play_job)
auth, = (s for s in play_steps if s.get('uses', '').startswith('google-github-actions/auth@'))
assert auth['with']['workload_identity_provider'] == '${{ vars.GOOGLE_PLAY_WORKLOAD_IDENTITY_PROVIDER }}'
assert auth['with']['service_account'] == '${{ vars.GOOGLE_PLAY_SERVICE_ACCOUNT_EMAIL }}'
assert auth['with']['token_format'] == 'access_token'
assert auth['with']['access_token_scopes'] == 'https://www.googleapis.com/auth/androidpublisher'
assert auth['with']['create_credentials_file'] is auth['with']['export_environment_variables'] is False
play_upload, = (s for s in play_steps if 'GOOGLE_PLAY_ACCESS_TOKEN' in s.get('env', {}))
assert play_upload['env'] == {'GOOGLE_PLAY_ACCESS_TOKEN': '${{ steps.' + auth['id'] + '.outputs.access_token }}'}

# A JNI-only fix has no android/ file for Release Please to match.
config = json.loads((root / 'release-please-config.json').read_text())
bridge = 'crates/okou-node-android'
assert config['packages'][bridge]['release-type'] == 'rust'
dependencies, = (p for p in config['plugins'] if p['type'] == 'release-dependencies')
assert {'source': bridge, 'dependent': 'android', 'minimumBump': 'patch'} in dependencies['rules']

# Execute the shared release action and Android's aggregate gate as Actions does.
android_workflow = json.loads(subprocess.check_output(
    ['yq', '-o=json', 'explode(.)', str(root / '.github/workflows/android.yml')], text=True))
android = android_workflow['jobs']
smoke_apk, = (step for step in android['release-smoke-apk']['steps'] if step.get('id') == 'release-smoke')
smoke_aab, = (step for step in android['release-smoke-aab']['steps'] if step.get('id') == 'release-smoke')
for smoke_step in (smoke_apk, smoke_aab):
    assert smoke_step['env']['SENTRY_DSN_ANDROID'] == publisher['env']['SENTRY_DSN_ANDROID']
    assert smoke_step['env']['POSTHOG_KEY'] == publisher['env']['POSTHOG_KEY'] == '${{ vars.POSTHOG_KEY }}'
ci_gradle_opts = shlex.split(android_workflow['env']['GRADLE_OPTS'])
assert '-Dorg.gradle.jvmargs=-Xmx6g -Dfile.encoding=UTF-8' in ci_gradle_opts
assert '-Dorg.gradle.parallel=true' in ci_gradle_opts
assert '-Dorg.gradle.workers.max=4' in ci_gradle_opts
assert shlex.split(publisher['env']['GRADLE_OPTS']) == ci_gradle_opts
# Keep the collector flag inside the JVM arguments of the Gradle daemon running R8.
r8_opts = [
    opt + ' -XX:+UseParallelGC' if opt.startswith('-Dorg.gradle.jvmargs=') else opt
    for opt in ci_gradle_opts
]
r8_opts.append('-Dorg.gradle.project.android.experimental.r8.enableR8ConfigurationAnalyzer=false')
for r8_step in (smoke_apk, smoke_aab):
    assert shlex.split(r8_step['env']['GRADLE_OPTS']) == r8_opts
app_build_gradle = (root / 'android/app/build.gradle.kts').read_text().splitlines()
assert 'checkReleaseBuilds = false' in (line.strip() for line in app_build_gradle)
assert any('OKOU_ANDROID_CI_VERSION_CODE' in line for line in app_build_gradle)
capture_workflow = json.loads(subprocess.check_output(
    ['yq', '-o=json', '.', str(root / '.github/workflows/android-capture.yml')], text=True))
capture_job = capture_workflow['jobs']['capture']
capture_run = next(s for s in capture_job['steps'] if 'GRADLE_OPTS' in s.get('env', {}))
assert shlex.split(capture_run['env']['GRADLE_OPTS']) == ci_gradle_opts
assert '--max-workers' not in (root / 'android/scripts/run-capture-scenario.sh').read_text()
manual_workflow = json.loads(subprocess.check_output(
    ['yq', '-o=json', '.', str(root / '.github/workflows/android-release-apk.yml')], text=True))
manual_job = manual_workflow['jobs']['build-release-apk']
manual_build = next(s for s in manual_job['steps'] if 'SENTRY_DSN_ANDROID' in s.get('env', {}))
assert shlex.split(manual_build['env']['GRADLE_OPTS']) == ci_gradle_opts
assert manual_build['env']['POSTHOG_KEY'] == publisher['env']['POSTHOG_KEY']
local_gradle_props = (root / 'android/gradle.properties').read_text().splitlines()
assert 'org.gradle.parallel=false' in local_gradle_props
assert 'org.gradle.workers.max=2' in local_gradle_props

resolver_name = 'resolve-r2-cache-credentials'
assert set(job['needs']) == {'release-please', resolver_name, 'android-node'}
assert set(manual_job['needs']) == {resolver_name, 'android-node'}
assert resolver_name in jobs['build-runner-production']['needs']
assert resolver_name in jobs['builds-complete']['needs']
resolve_if = jobs[resolver_name]['if']
for runner, apk in [('true', ''), ('', 'true'), ('true', 'true'), ('', ''), ('false', 'false')]:
    expression = (resolve_if.replace('||', 'or')
                  .replace('needs.release-please.outputs.runner_rs_release_created', repr(runner))
                  .replace('needs.release-please.outputs.android_release_created', repr(apk)))
    assert eval(expression, {'__builtins__': {}}, {}) == ('true' in (runner, apk))

credentials = {
    'R2_BUCKET_NAME': '${{ vars.R2_USER_STORAGES_BUCKET_NAME }}',
    'R2_ACCOUNT_ID': '${{ vars.R2_ACCOUNT_ID }}',
    'AWS_ACCESS_KEY_ID': '${{ secrets.R2_ACCESS_KEY_ID }}',
    'AWS_SECRET_ACCESS_KEY': '${{ secrets.R2_SECRET_ACCESS_KEY }}',
}


def assert_trusted_r2_if(expr, label):
    cond = (
        expr
        .replace('&&', 'and')
        .replace('||', 'or')
        .replace('github.event.pull_request.head.repo.full_name', 'head_repo')
        .replace('github.event.pull_request.user.login', 'pr_user')
        .replace('github.event_name', 'event_name')
        .replace('github.actor', 'actor')
        .replace('github.repository', 'repo')
    )
    for event_name, actor, pr_user, head_repo, allowed in [
        ('pull_request', 'alice', 'alice', 'okou-ai/okou', True),
        ('pull_request', 'alice', 'alice', 'fork/okou', False),
        ('pull_request', 'dependabot[bot]', 'dependabot[bot]', 'okou-ai/okou', False),
        ('pull_request', 'alice', 'dependabot[bot]', 'okou-ai/okou', False),
        ('pull_request', 'dependabot[bot]', 'alice', 'okou-ai/okou', False),
        ('pull_request', 'alice', 'alice', '', False),
        ('merge_group', 'github-merge-queue[bot]', '', '', True),
        ('merge_group', 'dependabot[bot]', '', '', False),
        ('push', 'alice', '', '', True),
        ('push', 'dependabot[bot]', '', '', False),
        ('workflow_dispatch', 'alice', '', '', True),
        ('workflow_dispatch', 'dependabot[bot]', '', '', False),
    ]:
        assert eval(
            cond,
            {'__builtins__': {}},
            {
                'event_name': event_name,
                'actor': actor,
                'pr_user': pr_user,
                'head_repo': head_repo,
                'repo': 'okou-ai/okou',
            },
        ) is allowed, (label, event_name, actor, pr_user, head_repo)


cache_drivers = set()
ci_restores = set()
gradle_inputs = []
authorize_steps = []
for smoke_job_name, smoke_step in (('release-smoke-apk', smoke_apk), ('release-smoke-aab', smoke_aab)):
    avd_steps = android[smoke_job_name]['steps']
    auth_step, = (s for s in avd_steps if s.get('id') == 'authorize-avd')
    assert auth_step['env'] == credentials | {
        'AVD_KEY': "${{ hashFiles('android/scripts/release_avd.py', 'android/scripts/release-smoke.py') }}",
    }
    assert_trusted_r2_if(auth_step['if'], f'{smoke_job_name}:authorize-avd')
    assert avd_steps.index(auth_step) < avd_steps.index(smoke_step)
    authorize_steps.append(auth_step)
authorize = authorize_steps[0]
avd_job = android['release-avd']
assert avd_job['needs'] == ['release-smoke-apk', 'release-smoke-aab']
assert 'release-avd' not in android['ci-gate-android']['needs']
assert avd_job['if'].startswith("github.event_name == 'push' && github.ref == 'refs/heads/main' && ")
publish_avd, = (s for s in avd_job['steps'] if 'secrets.R2_' in str(s))
assert credentials.items() <= publish_avd['env'].items()
assert publish_avd['env']['AVD_KEY'] == authorize['env']['AVD_KEY']
assert not publish_avd.get('continue-on-error', False)

gmd_steps = android['instrumentation']['steps']
gmd_device_step, = (s for s in gmd_steps if s.get('id') == 'device-test')
assert android['instrumentation']['outputs']['refresh-avd'] == '${{ steps.device-test.outputs.refresh-avd }}'
authorize_gmd, = (s for s in gmd_steps if s.get('id') == 'authorize-gmd-avd')
assert authorize_gmd['env'] == credentials | {
    'AVD_KEY': "${{ hashFiles('android/scripts/release_avd.py', 'android/scripts/test-instrumentation.sh') }}",
}
assert_trusted_r2_if(authorize_gmd['if'], 'instrumentation:authorize-gmd-avd')
assert gmd_steps.index(authorize_gmd) < gmd_steps.index(gmd_device_step)
capture_steps = capture_job['steps']
capture_authorize_gmd, = (s for s in capture_steps if s.get('id') == 'authorize-gmd-avd')
capture_prepare_gmd, = (s for s in capture_steps if s.get('name') == 'Prepare managed emulator and restore snapshot')
assert capture_authorize_gmd['env'] == authorize_gmd['env']
assert capture_authorize_gmd['continue-on-error'] is True
assert (
    capture_steps.index(capture_authorize_gmd)
    < capture_steps.index(capture_prepare_gmd)
    < capture_steps.index(capture_run)
)
assert capture_run['env']['ANDROID_AVD_HOME'] == '${{ runner.temp }}/okou-gmd/avd'
assert capture_prepare_gmd['env']['OKOU_AVD_ROOT'] == '${{ runner.temp }}/okou-gmd'
gmd_avd_job = android['instrumentation-avd']
assert gmd_avd_job['needs'] == 'instrumentation'
assert 'instrumentation-avd' not in android['ci-gate-android']['needs']
assert gmd_avd_job['continue-on-error'] is True
assert gmd_avd_job['if'].startswith("github.event_name == 'push' && github.ref == 'refs/heads/main' && ")
gmd_avd_reader, = (s for s in gmd_avd_job['steps'] if s.get('id') == 'gradle-r2')
publish_gmd_avd, = (s for s in gmd_avd_job['steps'] if s.get('id') == 'publish-gmd-avd')
assert credentials.items() <= publish_gmd_avd['env'].items()
assert publish_gmd_avd['env']['AVD_KEY'] == authorize_gmd['env']['AVD_KEY']
assert not publish_gmd_avd.get('continue-on-error', False)
for step in gmd_avd_job['steps']:
    if step not in (gmd_avd_reader, publish_gmd_avd):
        assert 'secrets.R2_' not in str(step)
prepare_gmd_avd, = (s for s in gmd_avd_job['steps'] if s.get('name') == 'Prepare an empty Pixel 2 API 35 managed device')
assert gmd_avd_job['steps'].index(prepare_gmd_avd) < gmd_avd_job['steps'].index(publish_gmd_avd)

with tempfile.TemporaryDirectory() as temp:
    work = Path(temp)
    sdk = work / 'sdk'
    (sdk / 'emulator').mkdir(parents=True)
    (sdk / 'emulator/stale').write_text('old')
    sdkmanager = sdk / 'cmdline-tools/17093898/bin/sdkmanager'
    sdkmanager.parent.mkdir(parents=True)
    sdkmanager.write_text('''#!/usr/bin/env bash
set -eu
test ! -e "$ANDROID_HOME/emulator/stale"
test "$1" = "--sdk_root=$ANDROID_HOME"
test "$2" = emulator
test "$3" = 'system-images;android-35;default;x86_64'
mkdir -p "$ANDROID_HOME/emulator" "$ANDROID_HOME/system-images/android-35/default/x86_64"
''')
    sdkmanager.chmod(0o755)
    (work / 'android/scripts').mkdir(parents=True)
    gradlew = work / 'android/gradlew'
    gradlew.write_text('''#!/usr/bin/env bash
set -eu
test -d "$ANDROID_AVD_HOME"
test "$ANDROID_AVD_HOME" = "$OKOU_AVD_ROOT/avd"
printf '%s\\n' "$@" > "$FIXTURE/setup-args.log"
''')
    gradlew.chmod(0o755)
    (work / 'android/scripts/release_avd.py').write_text(
        'import os, pathlib, sys\n'
        'assert sys.argv[1:] == ["--pack-gmd"], sys.argv\n'
        'pathlib.Path(os.environ["FIXTURE"], "packed").touch()\n'
    )
    env = dict(os.environ, ANDROID_HOME=str(sdk), FIXTURE=str(work), OKOU_AVD_ROOT=str(work / 'okou-gmd'))
    subprocess.run(['bash', '-ec', prepare_gmd_avd['run']], cwd=work, env=env, check=True)
    assert (work / 'setup-args.log').read_text().splitlines() == [
        ':app:pixel2Api35Setup', '--no-daemon',
        '-Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect',
        '--stacktrace', '--console=plain',
    ]
    assert (work / 'packed').exists()

with tempfile.TemporaryDirectory() as temp:
    runner = Path(temp)
    sha = 'b' * 64
    inputs_sha = 'c' * 64
    aws = runner / 'aws'
    aws.write_text('#!/bin/bash\necho "$@" > "$RUNNER_TEMP/request"\necho https://example.org/snapshot\n')
    aws.chmod(0o755)
    for auth_step, pub_step, avd_dir, prefix in [
        (authorize, publish_avd, 'okou-release', 'android-gradle-dependencies/avd-v1/'),
        (authorize_gmd, publish_gmd_avd, 'okou-gmd', 'android-gradle-dependencies/gmd-avd-v1/'),
        (capture_authorize_gmd, publish_gmd_avd, 'okou-gmd', 'android-gradle-dependencies/gmd-avd-v1/'),
    ]:
        (runner / avd_dir).mkdir(exist_ok=True)
        inputs_file = runner / avd_dir / 'avd-inputs'
        key = f'{prefix}pixel2-api35-{sha}.tar.zst'
        for bucket, avd_key, allowed in [
            ('cache-dev', sha, True),
            ('cache-prod', sha, False),
            ('cache-dev', '../other', False),
        ]:
            request = runner / 'request'
            request.unlink(missing_ok=True)
            env = dict(
                PATH=f'{runner}:/usr/bin:/bin', RUNNER_TEMP=temp, R2_BUCKET_NAME=bucket,
                R2_ACCOUNT_ID='a' * 32, AWS_ACCESS_KEY_ID='sample', AWS_SECRET_ACCESS_KEY='sample',
                AVD_KEY=avd_key, GITHUB_REPOSITORY='okou-ai/okou',
                GITHUB_WORKFLOW_REF='okou-ai/okou/.github/workflows/android-capture.yml@refs/heads/main',
            )
            result = subprocess.run(['bash', '-c', auth_step['run']], env=env, capture_output=True, text=True)
            assert (result.returncode == 0) == allowed, result.stderr
            assert request.exists() == allowed
            if allowed:
                args = shlex.split(request.read_text())
                assert args[:3] == ['s3', 'presign', f's3://{bucket}/{key}']
                assert args[args.index('--expires-in') + 1] == '600'
        for bucket, avd_key, meta_inputs, allowed in [
            ('cache-dev', sha, inputs_sha, True),
            ('cache-prod', sha, inputs_sha, False),
            ('cache-dev', '../other', inputs_sha, False),
            ('cache-dev', sha, '../bad', False),
        ]:
            inputs_file.write_text(f'{meta_inputs}\n')
            request = runner / 'request'
            request.unlink(missing_ok=True)
            env = dict(
                PATH=f'{runner}:/usr/bin:/bin', RUNNER_TEMP=temp, R2_BUCKET_NAME=bucket,
                R2_ACCOUNT_ID='a' * 32, AWS_ACCESS_KEY_ID='sample', AWS_SECRET_ACCESS_KEY='sample',
                AVD_KEY=avd_key,
            )
            result = subprocess.run(['bash', '-c', pub_step['run']], env=env, capture_output=True, text=True)
            assert (result.returncode == 0) == allowed, result.stderr
            assert request.exists() == allowed
            if allowed:
                args = shlex.split(request.read_text())
                assert args[:2] == ['s3api', 'put-object']
                assert args[args.index('--key') + 1] == key
                assert args[args.index('--metadata') + 1] == f'inputs={inputs_sha}'
    # Capture authorize-gmd-avd skips cleanly when a reusable caller omits both R2 secrets,
    # while direct dispatch and partial grants still fail closed.
    for workflow_name, access, secret, expected_rc, expects_url in [
        ('android-capture', '', '', 1, False),
        ('android', '', '', 0, False),
        ('android', 'sample', '', 1, False),
        ('android', '', 'sample', 1, False),
        ('android', 'sample', 'sample', 0, True),
    ]:
        (runner / 'gmd-avd-url').unlink(missing_ok=True)
        (runner / 'request').unlink(missing_ok=True)
        caller = f'okou-ai/okou/.github/workflows/{workflow_name}.yml@refs/heads/main'
        env = dict(
            PATH=f'{runner}:/usr/bin:/bin', RUNNER_TEMP=temp, R2_BUCKET_NAME='cache-dev',
            R2_ACCOUNT_ID='a' * 32, AWS_ACCESS_KEY_ID=access, AWS_SECRET_ACCESS_KEY=secret,
            AVD_KEY=sha, GITHUB_REPOSITORY='okou-ai/okou', GITHUB_WORKFLOW_REF=caller,
        )
        result = subprocess.run(['bash', '-c', capture_authorize_gmd['run']], env=env, capture_output=True, text=True)
        assert result.returncode == expected_rc, (workflow_name, access, secret, result.returncode, result.stderr)
        assert (runner / 'gmd-avd-url').exists() == expects_url, (workflow_name, access, secret)
        assert (runner / 'request').exists() == expects_url, (workflow_name, access, secret)
validation_jobs = ('module-tests', 'feature-tests', 'lint', 'app-jvm-tests', 'instrumentation', 'release-smoke-apk', 'release-smoke-aab')
for consumer in [android[name] for name in validation_jobs] + [android['instrumentation-avd'], capture_job, job, manual_job]:
    steps = consumer['steps']
    setup, = (s for s in steps if s.get('uses', '').startswith('gradle/actions/setup-gradle@'))
    assert setup['with']['cache-provider'] == 'external'
    reader, = (s for s in steps if s.get('id') == 'gradle-r2')
    assert steps.index(setup) < steps.index(reader)
    assert not reader.get('continue-on-error', False)
    gradle_inputs.append(reader['env']['GRADLE_INPUTS'])
    if consumer is job or consumer is manual_job:
        build = next(s for s in steps if 'SENTRY_DSN_ANDROID' in s.get('env', {}))
        assert steps.index(reader) < steps.index(build)
        assert 'if' not in reader
        assert 'R2_USER_STORAGES_BUCKET_NAME' not in str(consumer)
        assert 'secrets.R2_ACCESS_KEY_ID' not in str(consumer)
        assert 'secrets.R2_SECRET_ACCESS_KEY' not in str(consumer)
        for step in steps:
            if step is not reader:
                assert 'GRAFANA_CLOUD_API_KEY' not in str(step)
                assert 'needs.resolve-r2-cache-credentials.outputs' not in str(step)
            assert 'gradle-cache.py publish' not in str(step)
        continue
    assert 'environment' not in consumer
    assert credentials.items() <= reader['env'].items()
    driver = reader['env']['CACHE_DRIVER']
    pr_head_expr = reader['env']['PULL_REQUEST_HEAD_SHA']
    cache_drivers.add((driver, pr_head_expr))
    assert 'github.event.pull_request.base.sha' in driver
    assert 'github.event.merge_group.base_sha' in driver
    assert 'github.workflow_sha' in driver
    assert pr_head_expr == '${{ github.event.pull_request.head.sha }}'
    assert_trusted_r2_if(reader['if'], 'gradle-r2')
    if consumer is capture_job:
        capture_restore = reader['run']
    else:
        ci_restores.add(reader['run'])
    writers = [s for s in steps if s.get('id') == 'publish-gradle']
    if consumer is android['instrumentation']:
        writer, = writers
        assert "matrix.shard == 0 && github.event_name == 'push' && github.ref == 'refs/heads/main'" in writer['if']
        assert not writer.get('continue-on-error', False)
        assert credentials.items() <= writer['env'].items()
        assert "steps.gradle-r2.outputs.refresh == 'true'" in writer['if']
        assert writer['env']['GRADLE_INPUTS'] == '${{ steps.gradle-r2.outputs.inputs }}'
    else:
        assert not writers
    test_writers = [s for s in steps if s.get('id') == 'publish-gradle-test']
    if consumer is android['module-tests']:
        test_writer, = test_writers
        assert test_writer['if'] == "github.event_name == 'push' && github.ref == 'refs/heads/main'"
        assert not test_writer.get('continue-on-error', False)
        assert credentials.items() <= test_writer['env'].items()
        assert test_writer['env']['GRADLE_INPUTS'] == '${{ steps.gradle-r2.outputs.test-inputs }}'
        assert test_writer['env']['GRADLE_TEST_REFRESH'] == '${{ steps.gradle-r2.outputs.test-refresh }}'
        assert test_writer['env']['ROBOLECTRIC_REFRESH'] == '${{ steps.gradle-r2.outputs.robolectric-refresh }}'
        assert test_writer['run'] == 'python3 -I android/scripts/gradle-cache.py publish-test'
    elif consumer is android['feature-tests']:
        test_writer, = test_writers
        assert test_writer['if'] == "github.event_name == 'push' && github.ref == 'refs/heads/main'"
        assert not test_writer.get('continue-on-error', False)
        assert credentials.items() <= test_writer['env'].items()
        for key in ('GRADLE_INPUTS', 'GRADLE_TEST_REFRESH', 'ROBOLECTRIC_REFRESH'):
            assert key not in test_writer['env'], key
        assert test_writer['run'] == 'python3 -I android/scripts/gradle-cache.py publish-test'
    else:
        assert not test_writers
        assert all('gradle-cache.py publish-test' not in str(s) for s in steps)
    r2_gradle_proxies = [s for s in steps if s.get('id') == 'r2-gradle-cache']
    if consumer in [android[name] for name in validation_jobs] + [capture_job]:
        assert len(r2_gradle_proxies) == 1
    else:
        assert not r2_gradle_proxies
    for step in steps:
        if (
            step is not reader
            and step not in authorize_steps
            and step is not authorize_gmd
            and step is not capture_authorize_gmd
            and step is not publish_gmd_avd
            and step not in writers
            and step not in test_writers
            and step not in r2_gradle_proxies
        ):
            assert 'secrets.R2_' not in str(step)
assert len(cache_drivers) == 1
assert len(ci_restores) == 1
ci_restore, = ci_restores
assert capture_restore.endswith(ci_restore)
assert all(spec == gradle_inputs[0] for spec in gradle_inputs)

# Compilation and per-module lint analysis share per-entry R2 remote build cache entries across
# trusted PR, merge_group, and main runs without exposing R2 credentials to Gradle or tests.
gate_steps = android['ci-gate-android']['steps']
assert any('check-native-results.py' in s.get('run', '') for s in gate_steps)

settings_gradle = (root / 'android/settings.gradle.kts').read_text()
assert 'import org.gradle.caching.http.HttpBuildCache' in settings_gradle
assert 'OKOU_GRADLE_REMOTE_CACHE_URL' in settings_gradle
assert 'OKOU_GRADLE_REMOTE_CACHE_PUSH' in settings_gradle
assert 'OKOU_MAVEN_CENTRAL_MIRROR_URL' in settings_gradle
assert 'remote<HttpBuildCache>' in settings_gradle

root_build_gradle = (root / 'android/build.gradle.kts').read_text()
assert 'OKOU_ANDROID_CI_BUILD_CACHE' in root_build_gradle
assert 'OKOU_MAVEN_CENTRAL_MIRROR_URL' in root_build_gradle
assert 'robolectric.dependency.repo.url' in root_build_gradle
assert '!name.startsWith("lintAnalyze")' in root_build_gradle
assert '!(name.startsWith("minify") && name.endsWith("WithR8"))' in root_build_gradle
assert 'outputs.doNotCacheIf(' in root_build_gradle

# All Android validation jobs share cone-mode sparse-checkout covering Gradle, scripts, and lint inputs.
expected_android_sparse_paths = [
    '.github/scripts',
    'android',
    'crates/okou-node-android',
    'docs/android',
    'docs/ios',
    'ios/Okou/Resources/Fonts',
    'mobile/design',
    'scripts',
    'turbo/packages/api-contracts/src/validators/fixtures',
    'turbo/packages/core/src',
]
for sparse_job_name in (*validation_jobs, 'instrumentation-avd'):
    checkout_step, = (
        s for s in android[sparse_job_name]['steps'] if s.get('uses', '').startswith('actions/checkout@')
    )
    assert checkout_step['with'].get('sparse-checkout-cone-mode', True) is True, sparse_job_name
    assert checkout_step['with'].get('sparse-checkout', '').splitlines() == expected_android_sparse_paths, (
        sparse_job_name,
        checkout_step['with'].get('sparse-checkout'),
    )

# Only Debug lint and the two R8 validation checkouts use a fixed version name and code.
ci_version, = (s for s in android['lint']['steps'] if s.get('name') == 'Set stable Android CI version')
assert 'if' not in ci_version and not ci_version.get('continue-on-error', False)
lint_step, = (step for step in android['lint']['steps'] if step.get('name') == 'Run source checks and Debug lint')
ci_version_jobs = {'lint': lint_step, 'release-smoke-apk': smoke_apk, 'release-smoke-aab': smoke_aab}
for ci_job_name, build_step in ci_version_jobs.items():
    ci_job = android[ci_job_name]
    steps = ci_job['steps']
    checkout_step, = (s for s in steps if s.get('uses', '').startswith('actions/checkout@'))
    assert steps.count(ci_version) == 1
    assert steps.index(checkout_step) < steps.index(ci_version) < steps.index(build_step)
    assert ci_job.get('env', {}).get('OKOU_ANDROID_CI_VERSION_CODE') == '1', ci_job_name
    assert all(
        s.get('name') != 'Fetch complete history for versioned builds'
        and '--unshallow' not in s.get('run', '')
        for s in steps
    ), ci_job_name

with tempfile.TemporaryDirectory() as work:
    version_file = Path(work) / 'android/version.txt'
    version_file.parent.mkdir()
    command = ['bash', '-e', '-c', ci_version['run']]
    assert subprocess.run(command, cwd=work, capture_output=True).returncode != 0
    assert not version_file.exists()
    for version in ('0.199.1', '0.200.0'):
        version_file.write_text(version + '\n')
        subprocess.run(command, cwd=work, check=True)
        assert version_file.read_text() == '0.0.1\n'
    for invalid in ('invalid-version', '1.2.' + '3' * 61, '1.2.3\x00'):
        version_file.write_text(invalid)
        result = subprocess.run(command, cwd=work, capture_output=True)
        assert result.returncode != 0 and version_file.read_text() == invalid

for config in (android_workflow, capture_workflow, workflow, manual_workflow):
    assert 'OKOU_ANDROID_CI_VERSION_CODE' not in config.get('env', {})
    for job_name, spec in config['jobs'].items():
        if config is android_workflow and job_name in ci_version_jobs:
            continue
        assert 'OKOU_ANDROID_CI_VERSION_CODE' not in str(spec), job_name
        assert all(step.get('run') != ci_version['run'] for step in spec.get('steps', [])), job_name

expected_gradle_steps = {
    'module-tests': (
        'Verify dependency discovery with shallow history',
        'Run Spotless and module tests',
    ),
    'feature-tests': ('Run feature module tests',),
    'lint': ('Run source checks and Debug lint',),
    'app-jvm-tests': ('Run Debug JVM test shard',),
    'instrumentation': ('Run Debug device test shard',),
    'release-smoke-apk': ('Smoke-test the optimized Release APK',),
    'release-smoke-aab': ('Smoke-test the optimized Play AAB',),
}


for name in validation_jobs:
    steps = android[name]['steps']
    reader, = (s for s in steps if s.get('id') == 'gradle-r2')
    proxy, = (s for s in steps if s.get('id') == 'r2-gradle-cache')
    report, = (s for s in steps if s.get('name') == 'Report R2 Gradle build cache statistics')
    assert report is steps[-1], (name, steps[-1])
    assert not proxy.get('continue-on-error', False), name
    for gradle_step_name in expected_gradle_steps[name]:
        gradle_step, = (s for s in steps if s.get('name') == gradle_step_name)
        assert steps.index(reader) < steps.index(proxy) < steps.index(gradle_step) < steps.index(report), (
            name, gradle_step_name,
        )
    assert proxy['env'] == credentials
    assert_trusted_r2_if(proxy['if'], name)
    assert proxy['run'] == 'python3 -I android/scripts/r2-ci-cache.py start-gradle-proxy'
    assert report['if'] == "always() && steps.r2-gradle-cache.outputs.started == 'true'"
    assert report['run'] == 'python3 -I android/scripts/r2-ci-cache.py stop-gradle-proxy'
    assert report.get('env') == {'JOB_STATUS': '${{ job.status }}'}, (name, report.get('env'))
    assert 'secrets.' not in str(report)

# Only shard 0 of parallel test jobs and single-instance validation jobs push to the remote
# Gradle build cache; r2-ci-cache.py derives OKOU_GRADLE_REMOTE_CACHE_PUSH from SHARD_INDEX
# and matches the exact validation/sharded job families for L1 seed reading and main-only refresh.
assert 'SHARD_INDEX' not in android_workflow.get('env', {})
sharded_validation_jobs = {'app-jvm-tests', 'instrumentation'}
import importlib.util as _r2_importlib_util
_r2_spec = _r2_importlib_util.spec_from_file_location('r2_ci_cache_contract', root / 'android/scripts/r2-ci-cache.py')
assert _r2_spec and _r2_spec.loader
_r2_mod = _r2_importlib_util.module_from_spec(_r2_spec)
_r2_spec.loader.exec_module(_r2_mod)
assert _r2_mod.GRADLE_SEED_WRITER_JOBS == frozenset(validation_jobs), _r2_mod.GRADLE_SEED_WRITER_JOBS
assert _r2_mod.GRADLE_SEED_SHARDED_JOBS == frozenset(sharded_validation_jobs), _r2_mod.GRADLE_SEED_SHARDED_JOBS
assert 'capture' not in _r2_mod.GRADLE_SEED_WRITER_JOBS
assert _r2_mod.GRADLE_SEED_READER_ALIASES == {'capture': 'instrumentation'}
for name in validation_jobs:
    job_spec = android[name]
    job_env = job_spec.get('env', {})
    if name in sharded_validation_jobs:
        assert job_env.get('SHARD_INDEX') == '${{ matrix.shard }}', name
        shards = job_spec['strategy']['matrix']['shard']
        assert isinstance(shards, list) and all(type(shard) is int and shard >= 0 for shard in shards), (name, shards)
        assert 0 in shards and any(shard > 0 for shard in shards), (name, shards)
    else:
        assert 'SHARD_INDEX' not in job_env, name
        assert 'strategy' not in job_spec, name

# Android Capture shares the same R2 Gradle build cache and OKOU_ANDROID_CI_BUILD_CACHE guard,
# gating both live R2 proxy and GMD AVD authorization on target-trust provenance verification
# and fetching r2-ci-cache.py from the trusted driver revision.
assert capture_job['needs'] == 'android-node'
assert capture_job['env']['OKOU_ANDROID_CI_BUILD_CACHE'] == 'true'
assert 'SHARD_INDEX' not in capture_workflow.get('env', {})
assert 'SHARD_INDEX' not in capture_job.get('env', {})
capture_verify, = (s for s in capture_steps if s.get('name') == 'Verify checked-out source')
capture_history, = (s for s in capture_steps if '--unshallow' in s.get('run', ''))
capture_reader, = (s for s in capture_steps if s.get('id') == 'gradle-r2')
capture_target_trust, = (s for s in capture_steps if s.get('id') == 'target-trust')
capture_proxy, = (s for s in capture_steps if s.get('id') == 'r2-gradle-cache')
capture_report, = (s for s in capture_steps if s.get('name') == 'Report R2 Gradle build cache statistics')
assert capture_report is capture_steps[-1]
assert not capture_proxy.get('continue-on-error', False)
assert 'secrets.' not in str(capture_target_trust)
# A recipe push can change branch eligibility until this step completes.
assert (
    capture_steps.index(capture_verify)
    < capture_steps.index(capture_target_trust)
    < capture_steps.index(capture_history)
    < capture_steps.index(capture_reader)
    < capture_steps.index(capture_proxy)
    < capture_steps.index(capture_authorize_gmd)
    < capture_steps.index(capture_run)
    < capture_steps.index(capture_report)
)
assert capture_target_trust['env'] == {'GH_TOKEN': '${{ github.token }}'}
assert_trusted_r2_if(capture_target_trust['if'], 'capture:target-trust')
assert credentials.items() <= capture_proxy['env'].items()
assert (capture_proxy['env']['CACHE_DRIVER'], capture_proxy['env']['PULL_REQUEST_HEAD_SHA']) in cache_drivers
assert capture_proxy['env']['GH_TOKEN'] == '${{ github.token }}'
assert capture_proxy['if'].startswith("steps.target-trust.outputs.trusted == 'true' &&")
assert_trusted_r2_if(
    capture_proxy['if'].removeprefix("steps.target-trust.outputs.trusted == 'true' &&").strip(),
    'capture:r2-gradle-cache',
)
assert capture_authorize_gmd['if'].startswith("steps.target-trust.outputs.trusted == 'true' &&")
assert_trusted_r2_if(
    capture_authorize_gmd['if'].removeprefix("steps.target-trust.outputs.trusted == 'true' &&").strip(),
    'capture:authorize-gmd-avd',
)
assert 'python3 -I android/scripts/release_avd.py --restore-gmd' in capture_prepare_gmd['run']
assert 'android/scripts/r2-ci-cache.py start-gradle-proxy' not in capture_proxy['run']
assert 'python3 -I "$RUNNER_TEMP/r2-ci-cache.py" start-gradle-proxy' in capture_proxy['run']
assert capture_report['if'] == "always() && steps.r2-gradle-cache.outputs.started == 'true'"
assert capture_report['run'] == 'python3 -I "$RUNNER_TEMP/r2-ci-cache.py" stop-gradle-proxy'
assert 'env' not in capture_report and 'secrets.' not in str(capture_report)

for non_cache_consumer in (
    *[android[j] for j in android if j not in validation_jobs],
    job,
    manual_job,
):
    assert 'r2-ci-cache.py' not in str(non_cache_consumer)
    assert 'OKOU_GRADLE_REMOTE_CACHE_URL' not in str(non_cache_consumer)
    assert 'OKOU_MAVEN_CENTRAL_MIRROR_URL' not in str(non_cache_consumer)

# A PR or capture target can contain its own helper and merge history.
# Exercise both shared restore steps across shallow PR merges, target checkouts,
# push/merge_group/dispatch events, and safe online resolution failures.
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    bin_dir = work / 'bin'
    bin_dir.mkdir()
    runner_temp = work / 'runner-temp'
    runner_temp.mkdir()

    def git_fixture(directory, *args):
        return subprocess.check_output(['git', '-C', str(directory), *args], text=True).strip()

    git_author = ['-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.com']
    origin = work / 'origin'
    origin.mkdir()
    git_fixture(origin, 'init', '-q', '--initial-branch=main')
    git_fixture(origin, *git_author, 'commit', '-q', '--allow-empty', '-m', 'stale base before helper')
    stale_base = git_fixture(origin, 'rev-parse', 'HEAD')
    git_fixture(origin, 'checkout', '-q', '-b', 'pr-branch')
    (origin / 'android/scripts').mkdir(parents=True)
    (origin / 'android/scripts/gradle-cache.py').write_text("raise SystemExit('executed target revision')\n")
    git_fixture(origin, 'add', 'android/scripts/gradle-cache.py')
    git_fixture(origin, *git_author, 'commit', '-q', '-m', 'pr head with untrusted helper')
    pr_head = git_fixture(origin, 'rev-parse', 'HEAD')
    git_fixture(origin, 'checkout', '-q', 'main')
    git_fixture(origin, *git_author, 'commit', '-q', '--allow-empty', '-m', 'main with trusted helper')
    tested_base = git_fixture(origin, 'rev-parse', 'HEAD')
    git_fixture(origin, *git_author, 'merge', '-q', '--no-ff', 'pr-branch', '-m', 'GitHub PR test merge')
    merge_sha = git_fixture(origin, 'rev-parse', 'HEAD')
    git_fixture(origin, 'update-ref', 'refs/pull/56143/merge', merge_sha)

    shallow_pr = work / 'shallow-pr'
    shallow_pr.mkdir()
    git_fixture(shallow_pr, 'init', '-q')
    git_fixture(shallow_pr, 'remote', 'add', 'origin', origin.as_uri())
    git_fixture(shallow_pr, 'fetch', '-q', '--depth=1', 'origin', 'refs/pull/56143/merge')
    git_fixture(shallow_pr, 'checkout', '-q', '--detach', 'FETCH_HEAD')
    assert git_fixture(shallow_pr, 'rev-parse', '--is-shallow-repository') == 'true'
    assert git_fixture(shallow_pr, 'rev-parse', 'HEAD') == merge_sha

    # The capture job checks out inputs.commit_sha, which can be a different
    # merge commit with untrusted parents and its own cache helper scripts.
    capture_checkout = work / 'capture-target'
    capture_checkout.mkdir()
    git_fixture(capture_checkout, 'init', '-q', '--initial-branch=attacker-base')
    (capture_checkout / 'android/scripts').mkdir(parents=True)
    (capture_checkout / 'android/scripts/gradle-cache.py').write_text("raise SystemExit('executed target revision')\n")
    (capture_checkout / 'android/scripts/r2-ci-cache.py').write_text("raise SystemExit('executed target revision')\n")
    git_fixture(capture_checkout, 'add', 'android/scripts/gradle-cache.py', 'android/scripts/r2-ci-cache.py')
    git_fixture(capture_checkout, *git_author, 'commit', '-q', '-m', 'untrusted base')
    git_fixture(capture_checkout, 'checkout', '-q', '-b', 'attacker-side')
    git_fixture(capture_checkout, *git_author, 'commit', '-q', '--allow-empty', '-m', 'untrusted side')
    git_fixture(capture_checkout, 'checkout', '-q', 'attacker-base')
    git_fixture(capture_checkout, *git_author, 'commit', '-q', '--allow-empty', '-m', 'untrusted base tip')
    git_fixture(capture_checkout, *git_author, 'merge', '-q', '--no-ff', 'attacker-side', '-m', 'untrusted target merge')
    assert git_fixture(capture_checkout, 'rev-parse', 'HEAD') != merge_sha

    gh = bin_dir / 'gh'
    gh.write_text("""#!/usr/bin/env python3
import json
import os
import sys

endpoint = sys.argv[-1]
assert sys.argv[1] == 'api', sys.argv
with open(os.environ['MOCK_GH_LOG'], 'a', encoding='utf-8') as log:
    log.write(endpoint + '\\n')
config = json.loads(os.environ['MOCK_GH_CONFIG'])
if endpoint.startswith('repos/owner/repo/git/commits/'):
    if config.get('commit_exit', 0):
        sys.stderr.write(config.get('commit_err', 'gh: API error\\n'))
        sys.exit(config['commit_exit'])
    sys.stdout.write(config['commit_stdout'])
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/contents/android/scripts/gradle-cache.py?ref='):
    assert 'Accept: application/vnd.github.raw+json' in sys.argv, sys.argv
    ref = endpoint.split('?ref=', 1)[1]
    if ref != config.get('expected_ref') or config.get('content_exit', 0):
        sys.stderr.write('gh: Not Found (HTTP 404)\\n')
        sys.exit(config.get('content_exit', 1) or 1)
    print(
        'import os, pathlib, re, sys; '
        'assert sys.argv[1:] == ["restore"]; '
        'ms = os.environ.get("GRADLE_CACHE_HELPER_FETCH_MS", ""); '
        'assert (re.fullmatch(r"[0-9]+", ms) is not None) if pathlib.Path("/proc/uptime").is_file() else (ms == ""); '
        f'print("trusted restore:{ref}")'
    )
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/compare/'):
    if config.get('compare_exit', 0):
        sys.exit(config['compare_exit'])
    sys.stdout.write(json.dumps(config.get('compare_json', {'status': 'diverged', 'ahead_by': 1, 'behind_by': 1})))
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/commits/') and endpoint.endswith('/branches-where-head'):
    if config.get('branches_exit', 0):
        sys.exit(config['branches_exit'])
    sys.stdout.write(json.dumps(config.get('branches_json', [])))
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/commits/'):
    if config.get('target_commit_exit', 0):
        sys.exit(config['target_commit_exit'])
    sys.stdout.write(json.dumps(config.get('target_commit_json', {'author': {'login': 'alice'}, 'committer': {'login': 'alice'}})))
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/contents/android/scripts/r2-ci-cache.py?ref='):
    assert 'Accept: application/vnd.github.raw+json' in sys.argv, sys.argv
    ref = endpoint.split('?ref=', 1)[1]
    if ref != config.get('expected_ref') or config.get('content_exit', 0):
        sys.stderr.write('gh: Not Found (HTTP 404)\\n')
        sys.exit(config.get('content_exit', 1) or 1)
    if config.get('empty_content'):
        sys.exit(0)
    print(
        'import os, pathlib, sys\\n'
        'assert sys.argv[1:] == ["start-gradle-proxy"]\\n'
        'assert "GH_TOKEN" not in os.environ, "GH_TOKEN leaked to proxy"\\n'
        'core_file = pathlib.Path(__file__).with_name("r2_cache_core.py")\\n'
        f'assert core_file.is_file() and core_file.read_text().strip() == "CORE_REF = {ref}", core_file\\n'
        'gh_env = os.environ.get("GITHUB_ENV")\\n'
        'if gh_env:\\n'
        '    with open(gh_env, "a", encoding="utf-8") as env_out:\\n'
        '        env_out.write("OKOU_GRADLE_REMOTE_CACHE_PUSH=true\\\\n")\\n'
        f'print("trusted r2-proxy:{ref}")'
    )
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/contents/.github/scripts/r2_cache_core.py?ref='):
    assert 'Accept: application/vnd.github.raw+json' in sys.argv, sys.argv
    ref = endpoint.split('?ref=', 1)[1]
    if ref != config.get('expected_ref') or config.get('core_content_exit', 0):
        sys.stderr.write('gh: Not Found (HTTP 404)\\n')
        sys.exit(config.get('core_content_exit', 1) or 1)
    if config.get('empty_core_content'):
        sys.exit(0)
    print(f'CORE_REF = {ref}')
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/contents/.github/actions/setup-r2-sccache/action.yml?ref='):
    assert 'Accept: application/vnd.github.raw+json' in sys.argv, sys.argv
    ref = endpoint.split('?ref=', 1)[1]
    if ref != config.get('expected_ref') or config.get('content_exit', 0):
        sys.stderr.write('gh: Not Found (HTTP 404)\\n')
        sys.exit(config.get('content_exit', 1) or 1)
    if config.get('empty_content'):
        sys.exit(0)
    print(f'name: trusted-sccache-{ref}')
    sys.exit(0)
raise AssertionError(f'unexpected gh api endpoint: {endpoint}')
""")
    gh.chmod(0o755)

    def run_restore(script, cwd, extra_env, config):
        log_file = work / 'gh-calls.log'
        log_file.write_text('')
        for name in ('gradle-cache.py', 'r2-ci-cache.py', 'r2_cache_core.py'):
            helper_copy = runner_temp / name
            if helper_copy.exists():
                helper_copy.unlink()
        base_env = dict(
            PATH=f"{bin_dir}:{os.environ['PATH']}",
            RUNNER_TEMP=str(runner_temp),
            GITHUB_REPOSITORY='owner/repo',
            MOCK_GH_LOG=str(log_file),
            MOCK_GH_CONFIG=json.dumps(config),
        )
        result = subprocess.run(['bash', '-euo', 'pipefail', '-c', script], cwd=cwd, text=True,
                                capture_output=True, env=base_env | extra_env, check=True)
        calls = [line for line in log_file.read_text().splitlines() if line]
        return result.stdout.strip(), calls

    valid_merge_json = json.dumps({
        'sha': merge_sha,
        'parents': [{'sha': tested_base}, {'sha': pr_head}],
    })
    pr_env = dict(
        GITHUB_REF='refs/pull/56143/merge',
        GITHUB_SHA=merge_sha,
        CACHE_DRIVER=stale_base,
        PULL_REQUEST_HEAD_SHA=pr_head,
    )
    capture_caller_env = dict(
        GITHUB_WORKFLOW_REF='owner/repo/.github/workflows/android.yml@refs/pull/56143/merge',
        AWS_ACCESS_KEY_ID='key',
        AWS_SECRET_ACCESS_KEY='secret',
    )

    # Stale PR payload base resolves tested base (parent 1) on shallow checkout and target checkout.
    def restore_targets(capture_env):
        return [(ci_restore, shallow_pr, {}), (capture_restore, capture_checkout, capture_env)]

    pr_calls = [
        f'repos/owner/repo/git/commits/{merge_sha}',
        f'repos/owner/repo/contents/android/scripts/gradle-cache.py?ref={tested_base}',
    ]
    for script, cwd, caller in restore_targets(capture_caller_env):
        out, calls = run_restore(script, cwd, pr_env | caller,
                                 {'commit_stdout': valid_merge_json, 'expected_ref': tested_base})
        assert out == f'trusted restore:{tested_base}', out
        assert calls == pr_calls, calls
    assert git_fixture(shallow_pr, 'rev-parse', '--is-shallow-repository') == 'true'

    # Ordinary push, merge_group, and workflow_dispatch fetch CACHE_DRIVER directly without git/commits.
    main_sha = '1' * 40
    queue_base = '2' * 40
    queue_sha = '3' * 40
    for ref, sha, driver_sha, capture_env in [
        (
            'refs/heads/main', main_sha, main_sha,
            dict(GITHUB_WORKFLOW_REF='owner/repo/.github/workflows/android-capture.yml@refs/heads/main',
                 AWS_ACCESS_KEY_ID='', AWS_SECRET_ACCESS_KEY=''),
        ),
        (
            'refs/heads/gh-readonly-queue/main/pr-1', queue_sha, queue_base,
            dict(GITHUB_WORKFLOW_REF='owner/repo/.github/workflows/android.yml@refs/heads/gh-readonly-queue/main/pr-1',
                 AWS_ACCESS_KEY_ID='key', AWS_SECRET_ACCESS_KEY='secret'),
        ),
    ]:
        event_env = dict(GITHUB_REF=ref, GITHUB_SHA=sha, CACHE_DRIVER=driver_sha, PULL_REQUEST_HEAD_SHA='')
        for script, cwd, caller in restore_targets(capture_env):
            out, calls = run_restore(script, cwd, event_env | caller, {'expected_ref': driver_sha})
            assert out == f'trusted restore:{driver_sha}', out
            assert calls == [f'repos/owner/repo/contents/android/scripts/gradle-cache.py?ref={driver_sha}'], calls

    # A reusable caller can run with only the two capture inputs. Direct
    # dispatch and partial grants must still reach the CLI's configuration checks.
    grants = capture_workflow['on']['workflow_call']['secrets']
    for key in ('R2_ACCESS_KEY_ID', 'R2_SECRET_ACCESS_KEY'):
        assert not grants[key]['required']
    for workflow_name, access, secret, selected in [
        ('android-capture', '', '', True),
        ('android', '', '', False),
        ('android', 'key', '', True),
        ('android', 'key', 'secret', True),
    ]:
        caller = f'owner/repo/.github/workflows/{workflow_name}.yml@refs/heads/main'
        out, calls = run_restore(
            capture_restore, capture_checkout,
            pr_env | dict(GITHUB_WORKFLOW_REF=caller, AWS_ACCESS_KEY_ID=access, AWS_SECRET_ACCESS_KEY=secret),
            {'commit_stdout': valid_merge_json, 'expected_ref': tested_base},
        )
        assert (f'trusted restore:{tested_base}' in out) == selected, (workflow_name, access, secret, out)
        if not selected:
            assert calls == [], calls

    # Missing helper at the resolved trusted base exits 0 with warning and leaves Gradle online.
    for script, cwd, caller in restore_targets(capture_caller_env):
        out, calls = run_restore(script, cwd, pr_env | caller,
                                 {'commit_stdout': valid_merge_json, 'expected_ref': tested_base, 'content_exit': 1})
        assert '::warning::Unable to fetch the Android cache helper' in out, out
        assert calls == pr_calls, calls

    # Failed or invalid PR merge resolution warns, exits 0, and never falls back to stale CACHE_DRIVER.
    bad_pr_cases = [
        (pr_env, {'commit_exit': 1, 'expected_ref': stale_base}),
        (pr_env, {'commit_stdout': 'not-json', 'expected_ref': stale_base}),
        (pr_env, {'commit_stdout': json.dumps({'sha': 'f' * 40, 'parents': [{'sha': tested_base}, {'sha': pr_head}]}),
                  'expected_ref': stale_base}),
        (pr_env, {'commit_stdout': json.dumps({'sha': merge_sha, 'parents': [{'sha': tested_base}]}),
                  'expected_ref': stale_base}),
        (pr_env, {'commit_stdout': json.dumps({'sha': merge_sha, 'parents': [{'sha': tested_base}, {'sha': pr_head}, {'sha': main_sha}]}),
                  'expected_ref': stale_base}),
        (pr_env, {'commit_stdout': json.dumps({'sha': merge_sha, 'parents': [{'sha': tested_base}, {'sha': 'e' * 40}]}),
                  'expected_ref': stale_base}),
        (pr_env, {'commit_stdout': json.dumps({'sha': merge_sha, 'parents': [{'sha': 'main'}, {'sha': pr_head}]}),
                  'expected_ref': stale_base}),
        (pr_env | {'PULL_REQUEST_HEAD_SHA': ''}, {'commit_stdout': valid_merge_json, 'expected_ref': stale_base}),
        (pr_env | {'GITHUB_SHA': 'not-a-sha'}, {'commit_stdout': valid_merge_json, 'expected_ref': stale_base}),
    ]
    for extra, config in bad_pr_cases:
        for script, cwd, caller_extra in restore_targets(capture_caller_env):
            out, calls = run_restore(script, cwd, extra | caller_extra, config)
            assert '::warning::Unable to resolve the trusted Android cache helper revision' in out, (extra, config, out)
            assert all('/contents/' not in call for call in calls), (extra, config, calls)

    # Non-40-hex CACHE_DRIVER (e.g. mutable branch name) is rejected before fetching.
    out, calls = run_restore(
        ci_restore, shallow_pr,
        dict(GITHUB_REF='refs/heads/main', GITHUB_SHA=main_sha, CACHE_DRIVER='main', PULL_REQUEST_HEAD_SHA=''),
        {'expected_ref': 'main'},
    )
    assert '::warning::Unable to fetch the Android cache helper' in out, out
    assert calls == [], calls

    # Capture's R2 Gradle build cache proxy must use the same trusted driver resolution,
    # workflow_call optional-secret gate, cross-SHA repository-branch provenance verification,
    # GH_TOKEN scrubbing, and read-only push override without ever executing TARGET_SHA's script.
    gh_env_log = work / 'capture-proxy-env'
    gh_env_log.write_text('')
    capture_proxy_env = pr_env | capture_caller_env | dict(
        TARGET_SHA=merge_sha, GH_TOKEN='sample-gh-token', GITHUB_ENV=str(gh_env_log),
    )
    out, calls = run_restore(capture_proxy['run'], capture_checkout, capture_proxy_env,
                             {'commit_stdout': valid_merge_json, 'expected_ref': tested_base})
    assert out == f'trusted r2-proxy:{tested_base}', out
    assert calls == [
        f'repos/owner/repo/git/commits/{merge_sha}',
        f'repos/owner/repo/contents/android/scripts/r2-ci-cache.py?ref={tested_base}',
        f'repos/owner/repo/contents/.github/scripts/r2_cache_core.py?ref={tested_base}',
    ], calls
    gh_env_lines = gh_env_log.read_text().splitlines()
    assert gh_env_lines == [
        'OKOU_GRADLE_REMOTE_CACHE_PUSH=true',
        'OKOU_GRADLE_REMOTE_CACHE_PUSH=false',
    ], gh_env_lines

    # Cross-SHA target-trust provenance gate (shared by r2-gradle-cache and authorize-gmd-avd):
    # allow same-SHA non-Dependabot, main ancestors, and non-Dependabot repo branch heads;
    # reject fork commits, behind/unmerged commits, Dependabot branches/commits, and dependabot GITHUB_REF.
    cross_target = '9' * 40
    trust_out = work / 'target-trust-out'
    cross_env = dict(
        GITHUB_REF='refs/heads/main', GITHUB_SHA=main_sha, TARGET_SHA=cross_target,
        GH_TOKEN='sample-gh-token', GITHUB_OUTPUT=str(trust_out),
    )
    for label, cfg, extra_override, allowed in [
        ('same-sha', {}, {'TARGET_SHA': main_sha}, True),
        ('main-ancestor', {'compare_json': {'status': 'ahead', 'behind_by': 0}}, {}, True),
        ('main-identical', {'compare_json': {'status': 'identical', 'behind_by': 0}}, {}, True),
        ('repo-branch-head', {
            'compare_json': {'status': 'diverged', 'behind_by': 1},
            'branches_json': [{'name': 'feat/android-ui'}],
            'target_commit_json': {'author': {'login': 'alice'}, 'committer': {'login': 'alice'}},
        }, {}, True),
        ('fork-pr-behind', {'compare_json': {'status': 'behind', 'behind_by': 1}, 'branches_json': []}, {}, False),
        ('fork-pr-diverged', {'compare_json': {'status': 'diverged', 'behind_by': 2}, 'branches_json': []}, {}, False),
        ('dependabot-branch', {
            'compare_json': {'status': 'diverged', 'behind_by': 1},
            'branches_json': [{'name': 'dependabot/gradle/foo'}],
        }, {}, False),
        ('dependabot-author-on-other-branch', {
            'compare_json': {'status': 'diverged', 'behind_by': 1},
            'branches_json': [{'name': 'mirror/dep'}],
            'target_commit_json': {'author': {'login': 'dependabot[bot]'}, 'committer': {'login': 'alice'}},
        }, {}, False),
        ('dependabot-ref-same-sha', {},
         {'GITHUB_REF': 'refs/heads/dependabot/gradle/foo', 'TARGET_SHA': main_sha}, False),
    ]:
        trust_out.write_text('')
        out, calls = run_restore(capture_target_trust['run'], capture_checkout, cross_env | extra_override, cfg)
        assert (trust_out.read_text().strip() == 'trusted=true') == allowed, (label, out, trust_out.read_text(), calls)

    for workflow_name, access, secret, selected in [
        ('android-capture', '', '', True),
        ('android', '', '', False),
        ('android', 'key', '', True),
        ('android', 'key', 'secret', True),
    ]:
        caller = f'owner/repo/.github/workflows/{workflow_name}.yml@refs/heads/main'
        out, calls = run_restore(
            capture_proxy['run'], capture_checkout,
            capture_proxy_env | dict(GITHUB_WORKFLOW_REF=caller, AWS_ACCESS_KEY_ID=access, AWS_SECRET_ACCESS_KEY=secret),
            {'commit_stdout': valid_merge_json, 'expected_ref': tested_base},
        )
        assert (f'trusted r2-proxy:{tested_base}' in out) == selected, (workflow_name, access, secret, out)
        if not selected:
            assert calls == [], calls

    for fail_cfg in (
        {'commit_stdout': valid_merge_json, 'expected_ref': tested_base, 'content_exit': 1},
        {'commit_stdout': valid_merge_json, 'expected_ref': tested_base, 'empty_content': True},
        {'commit_stdout': valid_merge_json, 'expected_ref': tested_base, 'core_content_exit': 1},
        {'commit_stdout': valid_merge_json, 'expected_ref': tested_base, 'empty_core_content': True},
    ):
        out, calls = run_restore(capture_proxy['run'], capture_checkout, capture_proxy_env, fail_cfg)
        assert '::warning::Unable to fetch the Android build cache helper' in out, out
        assert not (runner_temp / 'r2-ci-cache.py').exists()
        assert not (runner_temp / 'r2_cache_core.py').exists()

    out, calls = run_restore(
        capture_proxy['run'], capture_checkout,
        dict(GITHUB_REF='refs/heads/main', GITHUB_SHA=main_sha, TARGET_SHA=main_sha, CACHE_DRIVER='main',
             PULL_REQUEST_HEAD_SHA='', GH_TOKEN='sample-gh-token',
             GITHUB_WORKFLOW_REF='owner/repo/.github/workflows/android-capture.yml@refs/heads/main',
             AWS_ACCESS_KEY_ID='key', AWS_SECRET_ACCESS_KEY='secret'),
        {'expected_ref': 'main'},
    )
    assert '::warning::Unable to fetch the Android build cache helper' in out, out
    assert calls == [], calls

    for extra, config in bad_pr_cases[:3]:
        out, calls = run_restore(
            capture_proxy['run'], capture_checkout,
            extra | capture_caller_env | dict(TARGET_SHA=extra['GITHUB_SHA'], GH_TOKEN='sample-gh-token'),
            config,
        )
        assert '::warning::Unable to resolve the trusted Android build cache helper revision' in out, out
        assert all('/contents/' not in call for call in calls), calls

action = json.loads(subprocess.check_output(
    ['yq', '-o=json', '.', str(root / '.github/actions/detect-release/action.yml')], text=True))
classify = action['runs']['steps'][0]['run']
gate = android['ci-gate-android']['steps'][0]['run']
selection = android['detect']
release_step, = (step for step in selection['steps'] if step.get('uses') == './.github/actions/detect-release')
target, = (step for step in selection['steps'] if step.get('id') == 'target')
selection_steps = [step for step in selection['steps'] if 'run' in step and step is not target]
assert selection['permissions']['pull-requests'] == 'read'
assert selection['outputs']['skip'] == '${{ steps.' + release_step['id'] + '.outputs.skip }}'
assert selection['outputs']['shallow-discovery'] == '${{ steps.changes.outputs.shallow-discovery }}'
module_test_steps = android['module-tests']['steps']
shallow = next(step for step in module_test_steps if step.get('name') == 'Verify dependency discovery with shallow history')
history = next(step for step in module_test_steps if step.get('name') == 'Fetch complete history for versioned builds')
assert shallow['if'] == "needs.detect.outputs.shallow-discovery == 'true'"
assert 'if' not in history
assert module_test_steps.index(shallow) < module_test_steps.index(history)
assert 'detect' in android['ci-gate-android']['needs']
assert android['ci-gate-android']['if'] == 'always()'
assert android['node']['needs'] == 'detect'
assert 'node' in android['ci-gate-android']['needs']
# Native jobs must build the consumer's revision, even when release_target differs from the push.
release_node = jobs['android-node']
manual_node = manual_workflow['jobs']['android-node']
assert release_node['needs'] == 'release-please'
assert release_node['permissions'] == {'contents': 'read'}
# A failed matrix skips both publishers and their individual Slack notifications.
notice = jobs['notify-android-node-failure']
assert set(notice['needs']) == {'release-please', 'android-node'}
assert notice['permissions'] == {} and 'environment' not in notice
for result, failed, channel, expected in [
    ('failure', True, 'release', True),
    ('failure', True, '', False),
    ('skipped', True, 'release', False),  # Release Please itself failed.
    ('success', False, 'release', False),
    ('cancelled', False, 'release', False),
]:
    expression = (notice['if'].replace('&&', 'and').replace('failure()', repr(failed))
                  .replace('needs.android-node.result', repr(result))
                  .replace('vars.SLACK_RELEASE_CHANNEL_ID', repr(channel)))
    assert eval(expression, {'__builtins__': {}}, {}) is expected
post, = notice['steps']
assert post['with']['method'] == 'chat.postMessage'
assert 'channel: ${{ vars.SLACK_RELEASE_CHANNEL_ID }}' in post['with']['payload']

capture_node = capture_workflow['jobs']['android-node']
for call, consumer, sha in [
    (android['node'], android['release-smoke-apk'], '${{ github.sha }}'),
    (android['node'], android['release-smoke-aab'], '${{ github.sha }}'),
    (release_node, job, release_checkout['with']['ref']),
    (manual_node, manual_job, '${{ github.sha }}'),
]:
    assert call['if'] == consumer['if']
    assert call['uses'] == './.github/workflows/android-node.yml'
    assert call['with'] == {'source_sha': sha}
    assert call['secrets'] == {
        'R2_ACCESS_KEY_ID': '${{ secrets.R2_ACCESS_KEY_ID }}',
        'R2_SECRET_ACCESS_KEY': '${{ secrets.R2_SECRET_ACCESS_KEY }}',
    }
assert capture_node['uses'] == './.github/workflows/android-node.yml'
assert capture_node['with'] == {
    'source_sha': '${{ inputs.commit_sha }}',
    'allow_missing_r2_secrets': "${{ !startsWith(github.workflow_ref, format('{0}/.github/workflows/android-capture.yml@', github.repository)) }}",
    'read_only_cache': True,
}
assert capture_node['secrets'] == {
    'R2_ACCESS_KEY_ID': '${{ secrets.R2_ACCESS_KEY_ID }}',
    'R2_SECRET_ACCESS_KEY': '${{ secrets.R2_SECRET_ACCESS_KEY }}',
}

native_workflow = json.loads(subprocess.check_output(
    ['yq', '-o=json', '.', str(root / '.github/workflows/android-node.yml')], text=True))
assert 'r2-ci-cache.py' not in str(native_workflow)
assert 'OKOU_GRADLE_REMOTE_CACHE_URL' not in str(native_workflow)
assert set(native_workflow['on']) == {'workflow_call'}
assert set(native_workflow['on']['workflow_call']['inputs']) == {'source_sha', 'allow_missing_r2_secrets', 'read_only_cache'}
assert native_workflow['on']['workflow_call']['inputs']['allow_missing_r2_secrets']['default'] is False
assert native_workflow['on']['workflow_call']['inputs']['read_only_cache']['default'] is False
assert native_workflow['permissions'] == {'contents': 'read'}
node = native_workflow['jobs']['build']
assert 'environment' not in node
assert set(node['strategy']['matrix']['abi']) == {'arm64-v8a', 'armeabi-v7a', 'x86_64'}
node_steps = node['steps']
validate_source, = (s for s in node_steps if s.get('name') == 'Validate immutable source')
node_checkout, = (s for s in node_steps if s.get('uses', '').startswith('actions/checkout@'))
assert node_checkout['with']['ref'] == '${{ inputs.source_sha }}'
assert node_checkout['with']['persist-credentials'] is False
assert node_checkout['with'].get('sparse-checkout-cone-mode', True) is True
node_sparse_paths = node_checkout['with'].get('sparse-checkout', '').splitlines()
assert node_sparse_paths == [
    '.cargo',
    '.github/actions/setup-r2-sccache',
    '.github/scripts',
    'android/scripts',
    'crates',
], node_sparse_paths
assert not any(
    p.startswith(('turbo', 'ios', 'android/app', 'desktop')) for p in node_sparse_paths
), node_sparse_paths
ndk_version_text = (root / 'android/ndk-version.txt').read_text().strip()
assert ndk_version_text and len(ndk_version_text.split('.')) == 3 and all(p.isdigit() for p in ndk_version_text.split('.')), ndk_version_text
app_build_lines = [line.strip() for line in (root / 'android/app/build.gradle.kts').read_text().splitlines()]
assert 'val androidNdkVersion = rootProject.file("ndk-version.txt").readText().trim()' in app_build_lines
assert 'ndkVersion = androidNdkVersion' in app_build_lines
assert all(ndk_version_text not in line for line in app_build_lines), 'app/build.gradle.kts must read android/ndk-version.txt'
assert ndk_version_text not in json.dumps(node_steps), 'native builds must read android/ndk-version.txt'
assert node['env'] == {'ABI': '${{ matrix.abi }}'}
by_id = {s['id']: s for s in node_steps if 'id' in s}
node_inputs = by_id['node-inputs']
node_key = by_id['node-key']
node_cache = by_id['node-cache']
trusted_sccache = by_id['trusted-sccache']
node_publish = by_id['node-publish']
install_sccache, = (s for s in node_steps if s.get('name') == 'Install sccache')
setup_sccache = by_id['sccache']
build_node, = (s for s in node_steps if s.get('name') == 'Build viewer and host together')
report_sccache, = (s for s in node_steps if s.get('name') == 'Report sccache statistics')
node_upload, = (s for s in node_steps if s.get('uses', '').startswith('actions/upload-artifact@'))
assert (
    node_steps.index(validate_source)
    < node_steps.index(node_checkout)
    < node_steps.index(node_inputs)
    < node_steps.index(node_key)
    < node_steps.index(node_cache)
    < node_steps.index(trusted_sccache)
    < node_steps.index(install_sccache)
    < node_steps.index(setup_sccache)
    < node_steps.index(build_node)
    < node_steps.index(report_sccache)
    < node_steps.index(node_publish)
    < node_steps.index(node_upload)
)
assert node_inputs['if'] == node_key['if']
assert node_key['env']['INPUTS'] == '${{ steps.node-inputs.outputs.digest }}'
inputs = node_inputs['env']['SOURCES']
assert "'crates/Cargo.lock'" not in inputs
assert "'rust-toolchain.toml'" in inputs and "'crates/Cargo.toml'" in inputs
assert "'crates/okou-node-android/**'" in inputs
for crate in ('okou-node', 'ably-subscriber'):
    for path in ('src/**', 'build.rs', 'Cargo.toml'):
        assert f"'crates/{crate}/{path}'" in inputs
assert "'android/ndk-version.txt'" in inputs and "'android/scripts/build-node.py'" in inputs
assert "'.cargo/**'" in inputs and "'crates/.cargo/**'" in inputs
assert 'android/app/build.gradle.kts' not in inputs and ndk_version_text not in inputs
assert "github.actor != 'dependabot[bot]'" in node_key['if']
assert "github.event.pull_request.user.login != 'dependabot[bot]'" in node_key['if']
assert 'github.event.pull_request.head.repo.full_name == github.repository' in node_key['if']
assert node_cache['if'] == "steps.node-key.outputs.key != ''"
assert credentials.items() <= node_cache['env'].items() and node_cache['env'] == node_publish['env']
assert node_cache['env']['CACHE_KEY'] == '${{ steps.node-key.outputs.key }}'
assert [s for s in node_steps if 'secrets.R2_' in str(s)] == [node_key, node_cache, setup_sccache, node_publish]
assert 'secrets.' not in str(trusted_sccache)
for step in (node_cache, report_sccache, node_publish):
    assert step['continue-on-error'] is True
assert install_sccache['with']['tool'] == 'sccache@0.18.0'
assert setup_sccache['uses'] == './.github/actions/setup-r2-sccache'
assert setup_sccache['with']['architecture'] == 'x86_64'
assert build_node['if'] == "steps.node-cache.outcome != 'success'"
assert trusted_sccache['if'] == "steps.node-key.outputs.key != '' && " + build_node['if']
assert node_publish['if'] == "!inputs.read_only_cache && steps.node-key.outputs.key != '' && " + build_node['if']
for step in (install_sccache, setup_sccache):
    assert step['if'] == "steps.trusted-sccache.outputs.ready == 'true'"
assert 'android/ndk-version.txt' in build_node['run'] and ndk_version_text not in build_node['run'], build_node['run']
assert report_sccache['if'] == "always() && steps.sccache.outputs.started == 'true'"
assert report_sccache['run'] == '.github/scripts/report-sccache-stats.sh'
assert report_sccache['continue-on-error'] is True
assert node_upload['with']['name'] == 'node-jni-${{ matrix.abi }}'
assert node_upload['with']['path'] == '${{ runner.temp }}/node-jni/'
assert node_upload['with']['if-no-files-found'] == 'error'
assert not node.get('continue-on-error') and not build_node.get('continue-on-error')

with tempfile.TemporaryDirectory() as temp:
    checkout = Path(temp)
    (checkout / 'tomllib.py').write_text('raise AssertionError("imported target checkout")')
    output = checkout / 'output'

    base_manifests = {
        'crates/Cargo.toml': '''[workspace]
members = [
    "okou-node-android",
    "okou-node",
    "ably-subscriber",
    "dev-helper",
    "cli-test-support",
    "runner",
    "runner-executor",
]

[workspace.dependencies]
okou-node = { path = "okou-node" }
ably-subscriber = { path = "ably-subscriber" }
dev-helper = { path = "dev-helper" }
cli-test-support = { path = "cli-test-support" }
runner-executor = { path = "runner-executor" }
serde = "1.0"
ws-renamed = { package = "actual-ws-dep", version = "1.0" }
''',
        'crates/okou-node-android/Cargo.toml': '''[package]
name = "okou-node-android"
version = "0.2.0"
publish = false

[lib]
crate-type = ["cdylib"]

[dependencies]
okou-node = { workspace = true }

[target.'cfg(target_os = "android")'.dependencies]
android-only-dep = "1.0"

[dev-dependencies]
dev-helper = { workspace = true }
''',
        'crates/okou-node/Cargo.toml': '''[package]
name = "okou-node"
version = "1.40.0"

[dependencies]
ably-subscriber = { workspace = true }
serde = { workspace = true }
ws-renamed = { workspace = true }
inline-alias = { package = "renamed-dep", version = "1.0" }

[build-dependencies]
cc-tool = "1.0"

[dev-dependencies]
dev-helper = { workspace = true }
''',
        'crates/ably-subscriber/Cargo.toml': '''[package]
name = "ably-subscriber"
version = "2.4.0"

[dependencies]
serde = { workspace = true }

[dev-dependencies]
cli-test-support = { workspace = true }
''',
        'crates/dev-helper/Cargo.toml': '''[package]
name = "dev-helper"
version = "0.1.0"

[dependencies]
dev-ext = "1.0"
''',
        'crates/cli-test-support/Cargo.toml': '''[package]
name = "cli-test-support"
version = "0.2.0"
''',
        'crates/runner/Cargo.toml': '''[package]
name = "runner"
version = "0.283.2"

[dependencies]
runner-executor = { workspace = true }
''',
        'crates/runner-executor/Cargo.toml': '''[package]
name = "runner-executor"
version = "0.38.12"

[dependencies]
runner-only-ext = "0.5"
''',
    }
    base_lock = '''version = 4
[[package]]
name = "okou-node-android"
version = "0.2.0"
dependencies = ["android-only-dep", "dev-helper", "okou-node"]
[[package]]
name = "okou-node"
version = "1.40.0"
dependencies = ["ably-subscriber", "actual-ws-dep", "cc-tool", "dev-helper", "renamed-dep", "serde"]
[[package]]
name = "ably-subscriber"
version = "2.4.0"
dependencies = ["cli-test-support", "serde"]
[[package]]
name = "android-only-dep"
version = "1.0.0"
source = "registry+https://example.org/index"
checksum = "and1"
[[package]]
name = "actual-ws-dep"
version = "1.0.0"
source = "registry+https://example.org/index"
checksum = "ws1"
[[package]]
name = "renamed-dep"
version = "1.0.0"
source = "registry+https://example.org/index"
checksum = "ren1"
[[package]]
name = "cc-tool"
version = "1.0.0"
source = "registry+https://example.org/index"
checksum = "cc1"
[[package]]
name = "serde"
version = "1.0.0"
source = "registry+https://example.org/index"
checksum = "abc"
[[package]]
name = "dev-helper"
version = "0.1.0"
dependencies = ["dev-ext"]
[[package]]
name = "dev-ext"
version = "1.0.0"
source = "registry+https://example.org/index"
checksum = "dev1"
[[package]]
name = "cli-test-support"
version = "0.2.0"
[[package]]
name = "runner"
version = "0.283.2"
dependencies = ["runner-executor"]
[[package]]
name = "runner-executor"
version = "0.38.12"
dependencies = ["runner-only-ext"]
[[package]]
name = "runner-only-ext"
version = "0.5.0"
source = "registry+https://example.org/index"
checksum = "run1"
'''

    def write_fixture(manifests, lock):
        crates_dir = checkout / 'crates'
        if crates_dir.exists():
            shutil.rmtree(crates_dir)
        for rel, content in manifests.items():
            path = checkout / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
        lockfile = crates_dir / 'Cargo.lock'
        lockfile.write_text(lock)
        return lockfile

    def run_native_inputs(manifests, lock, sources='a' * 64, check=True):
        lockfile = write_fixture(manifests, lock)
        output.write_text('')
        res = subprocess.run(
            ['bash', '-c', node_inputs['run']],
            cwd=checkout,
            check=check,
            capture_output=True,
            text=True,
            env=dict(os.environ, SOURCES=sources, GITHUB_OUTPUT=str(output)),
        )
        assert lockfile.read_text() == lock
        for rel, content in manifests.items():
            assert (checkout / rel).read_text() == content
        if not check:
            return res
        name, digest = output.read_text().strip().split('=')
        assert name == 'digest' and len(bytes.fromhex(digest)) == 32
        return digest

    digest = run_native_inputs(base_manifests, base_lock)

    # Unrelated root, unrelated referenced workspace library, dev-only local/external crates,
    # and dev-edge qualification all preserve the digest.
    for mutate_manifests, mutate_lock in [
        ({}, lambda s: s.replace('0.283.2', '0.283.3')),
        (
            {'crates/runner-executor/Cargo.toml': base_manifests['crates/runner-executor/Cargo.toml'].replace('0.38.12', '0.38.13')},
            lambda s: s.replace('0.38.12', '0.38.13').replace('0.5.0', '0.5.1'),
        ),
        (
            {'crates/dev-helper/Cargo.toml': base_manifests['crates/dev-helper/Cargo.toml'].replace('0.1.0', '0.1.1')},
            lambda s: s.replace('version = "0.1.0"', 'version = "0.1.1"').replace('"dev-helper"', '"dev-helper 0.1.1"').replace('checksum = "dev1"', 'checksum = "dev2"'),
        ),
        (
            {'crates/cli-test-support/Cargo.toml': base_manifests['crates/cli-test-support/Cargo.toml'].replace('0.2.0', '0.2.1')},
            lambda s: s.replace('name = "cli-test-support"\nversion = "0.2.0"', 'name = "cli-test-support"\nversion = "0.2.1"'),
        ),
    ]:
        manifests = dict(base_manifests, **mutate_manifests)
        assert run_native_inputs(manifests, mutate_lock(base_lock)) == digest

    # Changes to SOURCES, compiled local crate versions (okou-node-android, okou-node,
    # ably-subscriber), reachable external deps (including target/build/renamed deps), and newly
    # promoted local dependencies all invalidate the digest.
    assert run_native_inputs(base_manifests, base_lock, 'b' * 64) != digest
    for before, after in [
        ('name = "okou-node-android"\nversion = "0.2.0"', 'name = "okou-node-android"\nversion = "0.2.1"'),
        ('1.40.0', '1.41.0'),
        ('2.4.0', '2.4.1'),
        ('checksum = "abc"', 'checksum = "def"'),
        ('checksum = "and1"', 'checksum = "and2"'),
        ('checksum = "ws1"', 'checksum = "ws2"'),
        ('checksum = "ren1"', 'checksum = "ren2"'),
        ('checksum = "cc1"', 'checksum = "cc2"'),
        ('example.org', 'example.com'),
    ]:
        assert run_native_inputs(base_manifests, base_lock.replace(before, after)) != digest, before

    # Promoting runner-executor into okou-node's normal dependencies invalidates and tracks its bumps.
    promoted_manifests = dict(
        base_manifests,
        **{'crates/okou-node/Cargo.toml': base_manifests['crates/okou-node/Cargo.toml'].replace(
            'serde = { workspace = true }',
            'serde = { workspace = true }\nrunner-executor = { workspace = true }',
        )},
    )
    promoted_lock = base_lock.replace(
        '"renamed-dep", "serde"',
        '"renamed-dep", "runner-executor", "serde"',
    )
    promoted_digest = run_native_inputs(promoted_manifests, promoted_lock)
    assert promoted_digest != digest
    assert run_native_inputs(
        dict(promoted_manifests, **{'crates/runner-executor/Cargo.toml': promoted_manifests['crates/runner-executor/Cargo.toml'].replace('0.38.12', '0.38.13')}),
        promoted_lock.replace('0.38.12', '0.38.13'),
    ) != promoted_digest

    # Qualified version/source edges resolve accurately when multiple versions share a name.
    second_serde = '''[[package]]
name = "serde"
version = "2.0.0"
source = "registry+https://example.org/index"
checksum = "abc2"
'''
    for ref in ('serde 2.0.0', 'serde 2.0.0 (registry+https://example.org/index)'):
        q_lock = base_lock.replace('"serde"', f'"{ref}"') + second_serde
        q_digest = run_native_inputs(base_manifests, q_lock)
        assert q_digest != digest
        assert run_native_inputs(base_manifests, q_lock.replace('checksum = "abc2"', 'checksum = "abc3"')) != q_digest
        assert run_native_inputs(base_manifests, q_lock.replace('checksum = "abc"', 'checksum = "unused"')) == q_digest

    # Fail closed on unsafe member path escaping crates/ or unresolved lockfile dependency.
    bad_member = dict(base_manifests, **{'crates/Cargo.toml': base_manifests['crates/Cargo.toml'].replace('"runner"', '"../outside"')})
    assert run_native_inputs(bad_member, base_lock, check=False).returncode != 0
    missing_serde_pkg = base_lock.replace('name = "serde"\nversion = "1.0.0"', 'name = "other"\nversion = "1.0.0"')
    assert run_native_inputs(base_manifests, missing_serde_pkg, check=False).returncode != 0

    # Smoke-test against the live repository workspace.
    live_output = checkout / 'live-output'
    live_output.write_text('')
    subprocess.run(
        ['bash', '-c', node_inputs['run']],
        cwd=root,
        check=True,
        env=dict(os.environ, SOURCES='a' * 64, GITHUB_OUTPUT=str(live_output)),
    )
    live_name, live_digest = live_output.read_text().strip().split('=')
    assert live_name == 'digest' and len(bytes.fromhex(live_digest)) == 32

# Exercise Validate immutable source, node-key secret grants, trusted-sccache refresh,
# and both R2 node-jni transfer scripts.
with tempfile.TemporaryDirectory() as temp:
    runner = Path(temp)
    for sha_candidate, valid in [
        ('a' * 40, True),
        ('0123456789abcdef' * 2 + '01234567', True),
        ('main', False),
        ('A' * 40, False),
        ('a' * 39, False),
        ('', False),
    ]:
        res = subprocess.run(['bash', '-c', validate_source['run']],
                             env=dict(os.environ, SOURCE_SHA=sha_candidate), capture_output=True, text=True)
        assert (res.returncode == 0) == valid, (sha_candidate, res.returncode, res.stderr)

    aws = runner / 'aws'
    aws.write_text('''#!/usr/bin/env python3
import os
from pathlib import Path
import sys

def option(name):
    return sys.argv[sys.argv.index(name) + 1]

assert sys.argv[1] == 's3api'
if option('--bucket') != 'cache-dev':
    sys.stderr.write('An error occurred (AccessDenied) when calling the S3 operation\\n')
    sys.exit(254)
assert option('--endpoint-url') == 'https://' + 'b' * 32 + '.r2.cloudflarestorage.com'
obj = Path(os.environ['RUNNER_TEMP']) / 'r2' / option('--key')
if sys.argv[2] == 'put-object':
    assert option('--if-none-match') == '*'
    if obj.exists():
        sys.stderr.write('An error occurred (PreconditionFailed) when calling the PutObject operation: At least one of the pre-conditions you specified did not hold\\n')
        sys.exit(254)
    obj.parent.mkdir(parents=True, exist_ok=True)
    obj.write_bytes(Path(option('--body')).read_bytes())
else:
    assert sys.argv[2] == 'get-object'
    assert option('--range') == 'bytes=0-67108863'
    if not obj.is_file():
        sys.stderr.write('An error occurred (NoSuchKey) when calling the GetObject operation: The specified key does not exist.\\n')
        sys.exit(254)
    Path(sys.argv[-1]).write_bytes(obj.read_bytes())
''')
    aws.chmod(0o755)
    cache_key = f"android-gradle-dependencies/node-jni-v1/arm64-v8a-{'a' * 64}.so.zst"
    env = dict(node_cache['env'], RUNNER_TEMP=temp, PATH=temp + ':' + os.environ['PATH'],
               R2_BUCKET_NAME='cache-dev', R2_ACCOUNT_ID='b' * 32, ABI='arm64-v8a',
               ALLOW_MISSING_R2_SECRETS='false', CACHE_KEY=cache_key,
               AWS_ACCESS_KEY_ID='key', AWS_SECRET_ACCESS_KEY='secret',
               GITHUB_OUTPUT=str(runner / 'output'), INPUTS='a' * 64)

    def run_native(step, success=True, **overrides):
        (runner / 'output').write_text('')
        result = subprocess.run(['bash', '-c', step['run']], env={**env, **overrides}, capture_output=True, text=True)
        assert (result.returncode == 0) == success, result
        return result

    expected_node_key_output = 'key=' + cache_key
    run_native(node_key, False, R2_BUCKET_NAME='cache-prod')
    run_native(node_key, False, ABI='../escape')
    run_native(node_key, False, INPUTS='../escape')
    run_native(node_key, False, AWS_ACCESS_KEY_ID='', AWS_SECRET_ACCESS_KEY='')
    run_native(node_key, False, ALLOW_MISSING_R2_SECRETS='true', AWS_ACCESS_KEY_ID='key', AWS_SECRET_ACCESS_KEY='')
    run_native(node_key, False, ALLOW_MISSING_R2_SECRETS='true', AWS_ACCESS_KEY_ID='', AWS_SECRET_ACCESS_KEY='secret')
    run_native(node_key, True, ALLOW_MISSING_R2_SECRETS='true', AWS_ACCESS_KEY_ID='', AWS_SECRET_ACCESS_KEY='')
    assert (runner / 'output').read_text().strip() == ''
    run_native(node_key, True, ALLOW_MISSING_R2_SECRETS='true')
    assert (runner / 'output').read_text().strip() == expected_node_key_output
    run_native(node_key)
    assert (runner / 'output').read_text().strip() == expected_node_key_output

    library = runner / 'node-jni' / env['ABI'] / 'libokou_node_android.so'
    library.parent.mkdir(parents=True)
    obj = runner / 'r2' / cache_key
    miss_res = run_native(node_cache, False)
    assert 'Native cache miss for arm64-v8a' in miss_res.stdout and '::warning::' not in miss_res.stdout
    assert not library.exists() and not (runner / 'node-cache.err').exists()
    err_res = run_native(node_cache, False, R2_BUCKET_NAME='unavailable-dev')
    assert '::warning::Native cache unavailable, rebuilding arm64-v8a' in err_res.stdout
    assert not library.exists() and not (runner / 'node-cache.err').exists()
    library.write_bytes(b'compiled library')
    run_native(node_publish, True)
    assert obj.exists() and not (runner / 'node-publish.err').exists()
    first_bytes = obj.read_bytes()
    library.write_bytes(b'concurrent competitor library')
    race_res = run_native(node_publish, True)
    assert '::warning::' not in race_res.stdout and obj.read_bytes() == first_bytes
    library.unlink()
    (runner / 'node-jni.so.zst').unlink()
    run_native(node_cache, True)
    assert library.read_bytes() == b'compiled library'
    library.unlink()
    obj.write_bytes(b'not a valid zstd frame')
    corrupt_res = run_native(node_cache, False)
    assert '::warning::Native cache archive invalid' in corrupt_res.stdout
    assert not library.exists() and not (library.parent / 'libokou_node_android.so.tmp').exists()
    library.write_bytes(b'rebuilt library')
    fail_pub = run_native(node_publish, False, R2_BUCKET_NAME='unavailable-dev')
    assert '::warning::Could not cache' in fail_pub.stdout and library.read_bytes() == b'rebuilt library'

    # Exercise trusted-sccache provenance gate and action refresh across same-SHA, cross-SHA
    # (main ancestor, repo branch head, fork/Dependabot rejections), PR merge, symlink, and failure paths.
    sccache_bin = runner / 'sccache-bin'
    sccache_bin.mkdir()
    mock_gh = sccache_bin / 'gh'
    mock_gh.write_text('''#!/usr/bin/env python3
import json, os, sys
endpoint = sys.argv[-1]
with open(os.environ['MOCK_GH_LOG'], 'a', encoding='utf-8') as log:
    log.write(endpoint + '\\n')
cfg = json.loads(os.environ['MOCK_GH_CONFIG'])
if endpoint.startswith('repos/owner/repo/compare/'):
    if cfg.get('compare_exit', 0):
        sys.exit(cfg['compare_exit'])
    sys.stdout.write(json.dumps(cfg.get('compare_json', {'status': 'diverged', 'ahead_by': 1, 'behind_by': 1})))
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/commits/') and endpoint.endswith('/branches-where-head'):
    if cfg.get('branches_exit', 0):
        sys.exit(cfg['branches_exit'])
    sys.stdout.write(json.dumps(cfg.get('branches_json', [])))
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/commits/'):
    if cfg.get('target_commit_exit', 0):
        sys.exit(cfg['target_commit_exit'])
    sys.stdout.write(json.dumps(cfg.get('target_commit_json', {'author': {'login': 'alice'}, 'committer': {'login': 'alice'}})))
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/git/commits/'):
    if cfg.get('commit_exit', 0):
        sys.exit(cfg['commit_exit'])
    sys.stdout.write(cfg['commit_stdout'])
    sys.exit(0)
if endpoint.startswith('repos/owner/repo/contents/.github/actions/setup-r2-sccache/action.yml?ref='):
    ref = endpoint.split('?ref=', 1)[1]
    if ref != cfg.get('expected_ref') or cfg.get('content_exit', 0):
        sys.exit(1)
    if not cfg.get('empty_content'):
        print(f'name: trusted-{ref}')
    sys.exit(0)
raise AssertionError(endpoint)
''')
    mock_gh.chmod(0o755)
    ts_ws = runner / 'ts-ws'
    ts_out = runner / 'ts-out'
    ts_log = runner / 'ts-gh.log'

    def run_trusted_sccache(extra_env, cfg, setup_fn=None):
        if ts_ws.exists():
            shutil.rmtree(ts_ws)
        ts_ws.mkdir()
        if setup_fn:
            setup_fn(ts_ws)
        ts_out.write_text('')
        ts_log.write_text('')
        res = subprocess.run(
            ['bash', '-c', trusted_sccache['run']],
            cwd=ts_ws, text=True, capture_output=True, check=True,
            env=dict(
                PATH=f"{sccache_bin}:{os.environ['PATH']}",
                GITHUB_REPOSITORY='owner/repo',
                GITHUB_OUTPUT=str(ts_out),
                MOCK_GH_LOG=str(ts_log),
                MOCK_GH_CONFIG=json.dumps(cfg),
                GITHUB_REF='refs/heads/main',
                PULL_REQUEST_HEAD_SHA='',
            ) | extra_env,
        )
        return res.stdout.strip(), ts_out.read_text().strip(), [l for l in ts_log.read_text().splitlines() if l]

    same_sha = '1' * 40
    target_sha = '2' * 40
    driver_sha = '3' * 40
    pr_merge_sha = '4' * 40
    pr_head_sha = '5' * 40
    base_sha = '6' * 40
    trusted_main_cfg = {'compare_json': {'status': 'ahead', 'behind_by': 0}, 'expected_ref': driver_sha}

    def seed_untrusted(ws):
        p = ws / '.github/actions/setup-r2-sccache'
        p.mkdir(parents=True)
        (p / 'action.yml').write_text('name: untrusted-target\n')

    # Same SHA keeps local checkout without network calls (except on dependabot/* refs).
    _, out_kv, calls = run_trusted_sccache(
        dict(SOURCE_SHA=same_sha, GITHUB_SHA=same_sha, CACHE_DRIVER=driver_sha),
        {}, seed_untrusted,
    )
    assert out_kv == 'ready=true' and calls == []
    assert (ts_ws / '.github/actions/setup-r2-sccache/action.yml').read_text() == 'name: untrusted-target\n'

    stdout, out_kv, calls = run_trusted_sccache(
        dict(SOURCE_SHA=same_sha, GITHUB_SHA=same_sha, GITHUB_REF='refs/heads/dependabot/cargo/x', CACHE_DRIVER=driver_sha),
        {}, seed_untrusted,
    )
    assert out_kv == '' and calls == [] and 'Dependabot branch' in stdout

    # Cross SHA on main ancestor replaces target action with trusted driver revision.
    _, out_kv, calls = run_trusted_sccache(
        dict(SOURCE_SHA=target_sha, GITHUB_SHA=driver_sha, CACHE_DRIVER=driver_sha),
        trusted_main_cfg, seed_untrusted,
    )
    assert out_kv == 'ready=true'
    assert calls == [
        f'repos/owner/repo/compare/{target_sha}...main',
        f'repos/owner/repo/contents/.github/actions/setup-r2-sccache/action.yml?ref={driver_sha}',
    ]
    assert (ts_ws / '.github/actions/setup-r2-sccache/action.yml').read_text().strip() == f'name: trusted-{driver_sha}'

    # Cross SHA on non-Dependabot repo branch head replaces target action and emits ready=true.
    _, out_kv, calls = run_trusted_sccache(
        dict(SOURCE_SHA=target_sha, GITHUB_SHA=driver_sha, CACHE_DRIVER=driver_sha),
        {'compare_json': {'status': 'diverged', 'behind_by': 1},
         'branches_json': [{'name': 'feat/node'}],
         'target_commit_json': {'author': {'login': 'alice'}, 'committer': {'login': 'alice'}},
         'expected_ref': driver_sha},
        seed_untrusted,
    )
    assert out_kv == 'ready=true'
    assert calls[-1] == f'repos/owner/repo/contents/.github/actions/setup-r2-sccache/action.yml?ref={driver_sha}'

    # Cross SHA from fork PR or Dependabot is rejected before touching .github or fetching action.yml.
    for reject_cfg in (
        {'compare_json': {'status': 'behind', 'behind_by': 1}, 'branches_json': [], 'expected_ref': driver_sha},
        {'compare_json': {'status': 'diverged', 'behind_by': 1}, 'branches_json': [], 'expected_ref': driver_sha},
        {'compare_json': {'status': 'diverged', 'behind_by': 1}, 'branches_json': [{'name': 'dependabot/cargo/x'}], 'expected_ref': driver_sha},
        {'compare_json': {'status': 'diverged', 'behind_by': 1}, 'branches_json': [{'name': 'mirror/x'}],
         'target_commit_json': {'author': {'login': 'dependabot[bot]'}, 'committer': {'login': 'alice'}}, 'expected_ref': driver_sha},
    ):
        stdout, out_kv, calls = run_trusted_sccache(
            dict(SOURCE_SHA=target_sha, GITHUB_SHA=driver_sha, CACHE_DRIVER=driver_sha),
            reject_cfg, seed_untrusted,
        )
        assert out_kv == '' and 'not on main or a non-Dependabot repository branch' in stdout
        assert all('/contents/' not in c for c in calls), calls

    # Cross SHA on PR merge resolves parent[0] (tested base) rather than stale CACHE_DRIVER.
    _, out_kv, calls = run_trusted_sccache(
        dict(SOURCE_SHA=pr_head_sha, GITHUB_SHA=pr_merge_sha, GITHUB_REF='refs/pull/99/merge',
             CACHE_DRIVER=driver_sha, PULL_REQUEST_HEAD_SHA=pr_head_sha),
        {'compare_json': {'status': 'diverged', 'behind_by': 1},
         'branches_json': [{'name': 'feat/pr'}],
         'target_commit_json': {'author': {'login': 'alice'}, 'committer': {'login': 'alice'}},
         'commit_stdout': json.dumps({'sha': pr_merge_sha, 'parents': [{'sha': base_sha}, {'sha': pr_head_sha}]}),
         'expected_ref': base_sha},
        seed_untrusted,
    )
    assert out_kv == 'ready=true'
    assert calls[-2:] == [
        f'repos/owner/repo/git/commits/{pr_merge_sha}',
        f'repos/owner/repo/contents/.github/actions/setup-r2-sccache/action.yml?ref={base_sha}',
    ]
    assert (ts_ws / '.github/actions/setup-r2-sccache/action.yml').read_text().strip() == f'name: trusted-{base_sha}'

    # Symlinked .github or .github/actions skips sccache cleanly without touching outside paths.
    outside = runner / 'outside-dir'
    outside.mkdir()
    for link_setup in (
        lambda ws: (ws / '.github').symlink_to(outside),
        lambda ws: ((ws / '.github').mkdir(), (ws / '.github/actions').symlink_to(outside)),
    ):
        stdout, out_kv, calls = run_trusted_sccache(
            dict(SOURCE_SHA=target_sha, GITHUB_SHA=driver_sha, CACHE_DRIVER=driver_sha),
            trusted_main_cfg, link_setup,
        )
        assert out_kv == '' and all('/contents/' not in c for c in calls) and 'unsafe .github paths' in stdout

    # Failed or empty fetch warns, omits ready=true, and removes setup-r2-sccache dir.
    for fail_cfg in (trusted_main_cfg | {'content_exit': 1}, trusted_main_cfg | {'empty_content': True}):
        stdout, out_kv, _ = run_trusted_sccache(
            dict(SOURCE_SHA=target_sha, GITHUB_SHA=driver_sha, CACHE_DRIVER=driver_sha),
            fail_cfg, seed_untrusted,
        )
        assert out_kv == '' and 'Unable to fetch the trusted sccache action' in stdout
        assert not (ts_ws / '.github/actions/setup-r2-sccache').exists()

# Prevent silent drift between setup-sdk.sh, release_avd.py, test-instrumentation.sh,
# android.yml (instrumentation-avd), and android-capture.yml emulator staging.
setup_sdk_text = (root / 'android/scripts/setup-sdk.sh').read_text()
tools_ver = next(line.split('=', 1)[1].strip() for line in setup_sdk_text.splitlines() if line.startswith('tools_version='))
release_avd_text = (root / 'android/scripts/release_avd.py').read_text()
gmd_image = next(
    line.split('=', 1)[1].strip().strip('"')
    for line in release_avd_text.splitlines()
    if line.startswith('GMD_IMAGE = ')
)
for label, body in (
    ('test-instrumentation.sh', (root / 'android/scripts/test-instrumentation.sh').read_text()),
    ('android.yml:instrumentation-avd', prepare_gmd_avd['run']),
    ('android-capture.yml:prepare-gmd', capture_prepare_gmd['run']),
):
    assert f'cmdline-tools/{tools_ver}' in body, (label, tools_ver)
    assert gmd_image in body, (label, gmd_image)

for native in validation_jobs:
    if native in ('instrumentation', 'release-smoke-apk', 'release-smoke-aab'):
        assert android[native]['needs'] == ['detect', 'node']
    else:
        assert android[native]['needs'] == 'detect'

# Only the current run's per-ABI artifacts may be handed to Gradle, including in signing and capture jobs.
for consumer in (android['instrumentation'], android['release-smoke-apk'], android['release-smoke-aab'], capture_job, job, manual_job):
    steps = consumer['steps']
    fetch, = (s for s in steps if s.get('uses', '').startswith('actions/download-artifact@'))
    build, = (s for s in steps if 'ORG_GRADLE_PROJECT_okouNodeJniDir' in s.get('env', {}))
    assert steps.index(fetch) < steps.index(build)
    assert 'if' not in fetch and not fetch.get('continue-on-error')
    assert build['env']['ORG_GRADLE_PROJECT_okouNodeJniDir']
    assert fetch['with'] == {
        'pattern': 'node-jni-*',
        'merge-multiple': True,
        'path': build['env']['ORG_GRADLE_PROJECT_okouNodeJniDir'],
    }

# Exercise capture's managed emulator preparation and GMD snapshot restore step:
# retry on corrupt system image ZIP, conditional --restore-gmd, guaranteed gmd-avd-url cleanup,
# and promotion into ANDROID_HOME while preserving OKOU_AVD_ROOT/avd.
for mode in ('restore-retry', 'no-url', 'fail-cleanup'):
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        sdk = work / 'sdk'
        (sdk / 'licenses').mkdir(parents=True)
        (sdk / 'platform-tools').mkdir()
        (sdk / 'emulator').mkdir(parents=True)
        (sdk / 'emulator/stale').write_text('old')
        sdkmanager = sdk / 'cmdline-tools/17093898/bin/sdkmanager'
        sdkmanager.parent.mkdir(parents=True)
        sdkmanager.write_text('''#!/usr/bin/env bash
set -eu
test "$ANDROID_HOME" != "$FIXTURE/sdk"
test "$ANDROID_SDK_ROOT" = "$ANDROID_HOME"
test "$1" = "--sdk_root=$ANDROID_HOME"
test "$2" = emulator
test "$3" = 'system-images;android-35;default;x86_64'
if [[ "$MODE" == fail-cleanup ]]; then
  echo 'fatal sdkmanager error' >&2
  exit 29
fi
if [[ "$MODE" == restore-retry && ! -e "$FIXTURE/retried" ]]; then
  touch "$FIXTURE/retried"
  echo partial > "$ANDROID_HOME/x86_64-35_r09.zip"
  echo 'Warning: An error occurred while preparing SDK package Android System Image: Error on ZipFile unknown archive.' >&2
  exit 1
fi
mkdir -p "$ANDROID_HOME/emulator" "$ANDROID_HOME/system-images/android-35/default/x86_64"
echo fresh > "$ANDROID_HOME/emulator/fresh"
echo img > "$ANDROID_HOME/system-images/android-35/default/x86_64/source.properties"
''')
        sdkmanager.chmod(0o755)
        (work / 'android/scripts').mkdir(parents=True)
        (work / 'android/scripts/release_avd.py').write_text('''import os, pathlib, sys
assert sys.argv[1:] == ["--restore-gmd"], sys.argv
assert (pathlib.Path(os.environ["RUNNER_TEMP"]) / "gmd-avd-url").is_file()
(pathlib.Path(os.environ["OKOU_AVD_ROOT"]) / "avd/gradle-managed").mkdir(parents=True, exist_ok=True)
(pathlib.Path(os.environ["OKOU_AVD_ROOT"]) / "avd/gradle-managed/restored").write_text("ok")
(pathlib.Path(os.environ["FIXTURE"]) / "restored.flag").touch()
''')
        url_file = work / 'gmd-avd-url'
        if mode != 'no-url':
            url_file.write_text('url = "https://example.invalid/snapshot"\n')
        avd_root = work / 'okou-gmd'
        res = subprocess.run(
            ['bash', '-c', capture_prepare_gmd['run']],
            cwd=work, text=True, capture_output=True,
            env=dict(os.environ, ANDROID_HOME=str(sdk), RUNNER_TEMP=str(work),
                     OKOU_AVD_ROOT=str(avd_root), FIXTURE=str(work), MODE=mode),
        )
        assert not url_file.exists(), (mode, 'gmd-avd-url must always be removed before recipe runs')
        if mode == 'fail-cleanup':
            assert res.returncode == 29, res.stderr
        else:
            assert res.returncode == 0, res.stderr
            assert (sdk / 'emulator/fresh').read_text().strip() == 'fresh'
            assert not (sdk / 'emulator/stale').exists()
            assert (sdk / 'system-images/android-35/default/x86_64/source.properties').is_file()
            assert not (avd_root / 'sdk').exists()
            assert (avd_root / 'avd').is_dir()
            if mode == 'restore-retry':
                assert (work / 'retried').exists()
                assert (work / 'restored.flag').exists()
                assert (avd_root / 'avd/gradle-managed/restored').read_text() == 'ok'
            else:
                assert not (work / 'restored.flag').exists()
assert android['app-jvm-tests']['strategy'] == {'fail-fast': False, 'matrix': {'shard': [0, 1, 2, 3, 4, 5]}}
assert android['instrumentation']['strategy'] == {'fail-fast': False, 'matrix': {'shard': [0, 1, 2]}}
jvm_steps = android['app-jvm-tests']['steps']
jvm_step, = (step for step in jvm_steps if step.get('name') == 'Run Debug JVM test shard')
assert all(step.get('name') != shallow['name'] for step in jvm_steps)
assert 'continue-on-error' not in jvm_step
assert set(validation_jobs) <= set(android['ci-gate-android']['needs'])
module_test_step, = (step for step in module_test_steps if step.get('name') == 'Run Spotless and module tests')
feature_test_steps = android['feature-tests']['steps']
feature_test_step, = (step for step in feature_test_steps if step.get('name') == 'Run feature module tests')
assert all(step.get('name') != shallow['name'] for step in feature_test_steps)
assert history in feature_test_steps
lint_steps = android['lint']['steps']
assert history not in lint_steps
java, = (s for s in lint_steps if s.get('uses', '').startswith('actions/setup-java@'))
sdk, = (s for s in lint_steps if s.get('name') == 'Install Android SDK')
node_setup, = (s for s in module_test_steps + feature_test_steps + lint_steps if s.get('uses', '').startswith('actions/setup-node@'))
pnpm, = (s for s in module_test_steps + feature_test_steps + lint_steps if s.get('uses', '').startswith('pnpm/action-setup@'))
palette, = (s for s in module_test_steps + feature_test_steps + lint_steps if s.get('name') == 'Verify generated Android palette')
assert java['with']['java-version'] == '21'
assert node_setup['with']['node-version-file'] == '.node-version'
assert pnpm['with']['package_json_file'] == 'android/scripts/theme/package.json'
assert lint_steps.index(java) < lint_steps.index(sdk) < lint_steps.index(node_setup)
assert lint_steps.index(node_setup) < lint_steps.index(pnpm) < lint_steps.index(palette) < lint_steps.index(lint_step)
assert palette['run'].splitlines() == [
    'pnpm --dir scripts/theme install --frozen-lockfile --ignore-scripts',
    'node scripts/theme/generate.mjs --check',
]
for step in (module_test_step, feature_test_step, palette, lint_step):
    assert step['working-directory'] == 'android'
    assert 'if' not in step and 'continue-on-error' not in step
# Drive build, lint and report expectations from the modules that own the tests.
core_tests = []
feature_tests = []
module_lint = []
core_report_dirs = []
feature_report_dirs = []
for layer, tests, reports in (
    ('core', core_tests, core_report_dirs),
    ('feature', feature_tests, feature_report_dirs),
):
    for build_file in sorted((root / 'android' / layer).glob('*/build.gradle.kts')):
        module = build_file.parent
        path = f':{layer}:{module.name}'
        library = 'libs.plugins.android.library' in build_file.read_text()
        if library:
            module_lint.append(f'{path}:lintDebug')
        if (module / 'src/test').is_dir():
            task = 'testDebugUnitTest' if library else 'test'
            tests.append(f'{path}:{task}')
            reports.append(f'android/{layer}/{module.name}/build/test-results/{task}')
core_count_step, = (step for step in module_test_steps if 'check-jvm-test-counts.py' in step.get('run', ''))
assert shlex.split(core_count_step['run']) == ['python3', 'android/scripts/check-jvm-test-counts.py', *core_report_dirs]
assert module_test_steps.index(module_test_step) < module_test_steps.index(core_count_step)
feature_count_step, = (step for step in feature_test_steps if 'check-jvm-test-counts.py' in step.get('run', ''))
assert shlex.split(feature_count_step['run']) == ['python3', 'android/scripts/check-jvm-test-counts.py', *feature_report_dirs]
assert feature_test_steps.index(feature_test_step) < feature_test_steps.index(feature_count_step)
feature_publish_step, = (step for step in feature_test_steps if step.get('id') == 'publish-gradle-test')
assert feature_test_steps.index(feature_count_step) < feature_test_steps.index(feature_publish_step)
device_steps = android['instrumentation']['steps']
device_step, = (step for step in device_steps if step.get('name') == 'Run Debug device test shard')
debug_artifact, = (step for job in (*android.values(), node) for step in job.get('steps', [])
                   if step.get('with', {}).get('name', '').startswith('okou-android-debug-'))
assert device_steps.index(debug_artifact) > device_steps.index(device_step)
assert not device_step.get('continue-on-error') and not debug_artifact.get('continue-on-error')
assert debug_artifact['uses'].startswith('actions/upload-artifact@')
assert debug_artifact['if'] == (
    "matrix.shard == 2 && !cancelled() && "
    "(success() || hashFiles('android/app/build/outputs/apk/debug/output-metadata.json') != '')"
)
assert debug_artifact['with']['name'] == 'okou-android-debug-${{ github.sha }}'
assert debug_artifact['with']['path'] == 'android/app/build/outputs/apk/debug/app-debug.apk'
assert debug_artifact['with']['if-no-files-found'] == 'error'
assert debug_artifact['with']['overwrite'] is True
assert debug_artifact['with']['retention-days'] == 1
native_results, = (
    step['with'] for step in device_steps
    if step.get('with', {}).get('name', '').startswith('android-native-results-')
)
assert native_results['retention-days'] == 1
assert native_results['overwrite'] is True
retrace = android['retrace-failure']
assert retrace['needs'] == ['release-smoke-apk', 'release-smoke-aab']
assert '!cancelled()' in retrace['if']
assert "needs.release-smoke-apk.result == 'failure'" in retrace['if']
assert "needs.release-smoke-aab.result == 'failure'" in retrace['if']
assert 'retrace-failure' not in android['ci-gate-android']['needs']
retrace_downloads = [step for step in retrace['steps'] if step.get('uses', '').startswith('actions/download-artifact@')]
assert [(step['with']['artifact-ids'], step['with']['path']) for step in retrace_downloads] == [
    ('${{ needs.release-smoke-apk.outputs.retrace-artifact-id }}', 'release-evidence/apk'),
    ('${{ needs.release-smoke-aab.outputs.retrace-artifact-id }}', 'release-evidence/aab'),
]
for smoke_job_name, fmt in (('release-smoke-apk', 'apk'), ('release-smoke-aab', 'aab')):
    steps = android[smoke_job_name]['steps']
    verify_step, = (s for s in steps if s.get('id') == 'release-artifacts')
    evidence_step, = (s for s in steps if s.get('id') == 'smoke-evidence')
    assert verify_step['env']['SMOKE_OUTCOME'] == '${{ steps.release-smoke.outcome }}'
    evidence_paths = evidence_step['with']['path'].splitlines()
    assert evidence_paths == [
        'android/build/reports/release/',
        f'!android/build/reports/release/**/okou-android-*-unsigned.{fmt}',
    ], (smoke_job_name, evidence_paths)
    # Verify tested-app.<fmt> is removed on success and preserved on failure for retrace-failure.
    for outcome, expect_tested in (('success', False), ('failure', True)):
        with tempfile.TemporaryDirectory() as tmp_dir:
            repo_dir = Path(tmp_dir)
            (repo_dir / 'android').mkdir()
            (repo_dir / 'android/version.txt').write_text('0.0.1\n')
            rel_dir = repo_dir / 'android/build/reports/release/run.fixture'
            rel_dir.mkdir(parents=True)
            (rel_dir / f'okou-android-0.0.1-unsigned.{fmt}').write_bytes(b'unsigned')
            (rel_dir / 'okou-android-0.0.1-mapping.txt.gz').write_bytes(b'mapping')
            tested_pkg = rel_dir / f'tested-app.{fmt}'
            tested_pkg.write_bytes(b'signed')
            subprocess.run(
                ['bash', '-ec', verify_step['run']],
                cwd=repo_dir,
                env=dict(os.environ, RELEASE_ARTIFACTS=str(rel_dir), SMOKE_OUTCOME=outcome),
                check=True,
            )
            assert tested_pkg.exists() is expect_tested, (smoke_job_name, outcome)

# Both release and instrumentation run Gradle concurrently with SDK staging.
# Neither tool can finish until both have started. A surviving child would keep the pipe open.
def check_parallel_build(step, failure, expected):
    instrumentation = step is device_step
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        sdk = work / 'sdk'
        (sdk / 'licenses').mkdir(parents=True)
        (sdk / 'platform-tools').mkdir()
        if instrumentation:
            files = ('android/scripts/test-instrumentation.sh', 'android/scripts/run-native-tests.py')
            (sdk / 'platform-tools/adb').symlink_to('/bin/true')
        else:
            files = ('android/scripts/test-release.sh', 'android/scripts/version-code.sh',
                     '.github/scripts/artifacts/build-okou-android-apk.sh',
                     '.github/scripts/artifacts/build-okou-android-aab.sh')
            git(work, 'init', '-q')
            git(work, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.com',
                '-c', 'commit.gpgsign=false', 'commit', '--allow-empty', '-qm', 'fixture')
            (work / 'keytool').symlink_to('/bin/true')
        for filename in files:
            (work / filename).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(root / filename, work / filename)
        if not instrumentation:
            (work / 'android/version.txt').write_text('1.2.3')
        (work / 'android/scripts/release_avd.py').write_text(
            'import os, pathlib, subprocess, sys\n'
            'if os.environ["FIXTURE_IMAGE"] == "default": assert sys.argv[1:] == ["--restore-gmd"], sys.argv\n'
            'pathlib.Path(os.environ["FIXTURE"], "restore.ready").touch()\n'
            'subprocess.run(["sleep", "30"], check=True)\n')
        for tool in (work / 'android/gradlew', sdk / 'cmdline-tools/17093898/bin/sdkmanager'):
            tool.parent.mkdir(parents=True, exist_ok=True)
            tool.write_text('''#!/usr/bin/env bash
set -eu
name=$(basename "$0")
if [[ $FIXTURE_IMAGE == default && $name == gradlew && "${1:-}" == --stop ]]; then
  touch "$FIXTURE/daemon.stopped"
  exit 0
fi
if [[ $name == sdkmanager ]]; then
  test "$ANDROID_HOME" != "$FIXTURE/sdk"
  test "$ANDROID_SDK_ROOT" = "$ANDROID_HOME"
  test "$1" = "--sdk_root=$ANDROID_HOME"
  test "$2" = emulator
  test "$3" = "system-images;android-35;$FIXTURE_IMAGE;x86_64"
  echo "$ANDROID_HOME" > "$FIXTURE/device-sdk"
  code=42
else
  test "$ANDROID_HOME" = "$FIXTURE/sdk"
  code=41
fi
if [[ -e $FIXTURE/$name.ready ]]; then
  [[ $name == sdkmanager && ( $FAILURE == image-* || $FAILURE == emulator-always ) ]] || exit 43
  [[ ! -e $ANDROID_HOME/x86_64-35_r09.zip ]] || exit 43
  if [[ $FAILURE == image-once ]]; then exit 0; fi
  mkdir "$FIXTURE/exhausted" || exit 43
fi
touch "$FIXTURE/$name.ready"
until [[ -e $FIXTURE/gradlew.ready && -e $FIXTURE/sdkmanager.ready ]]; do sleep 0.01; done
if [[ $FAILURE == "$name" ]]; then exit "$code"; fi
if [[ $name == sdkmanager && $FAILURE == license ]]; then
  echo 'Warning: License for package Android Emulator not accepted.' >&2
  exit 1
fi
if [[ $name == sdkmanager && $FAILURE == image-* ]]; then
  echo partial > "$ANDROID_HOME/x86_64-35_r09.zip"
  label=Android
  if [[ $FIXTURE_IMAGE == google_apis ]]; then label="Google APIs"; fi
  echo "Warning: An error occurred while preparing SDK package $label System Image: Error on ZipFile unknown archive." >&2
  exit 1
fi
if [[ $name == sdkmanager && $FAILURE == emulator-always ]]; then
  echo 'Warning: An error occurred while preparing SDK package Android Emulator: Error on ZipFile unknown archive.' >&2
  exit 1
fi
if [[ $FAILURE == cancel-restore && $name == sdkmanager ]]; then exit 0; fi
exec sleep 30
''')
            tool.chmod(0o755)
        env = dict(os.environ, PATH=f"{work}:{os.environ['PATH']}", ANDROID_HOME=str(sdk),
                   ANDROID_SDK_ROOT=str(sdk), FIXTURE=str(work), FAILURE=failure,
                   FIXTURE_IMAGE='default' if instrumentation else 'google_apis',
                   GITHUB_OUTPUT=str(work / 'output'), OKOU_AVD_ROOT=str(work / 'device'))
        if instrumentation:
            env.update(SHARD_INDEX='0', SHARD_COUNT='3')
        with subprocess.Popen(['bash', '-ec', step['run']], cwd=work, env=env,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as process:
            try:
                if failure.startswith('cancel') or failure == 'image-once':
                    deadline = time.monotonic() + 5
                    # Image recovery must reach restore while the build is still running.
                    ready = 'sdkmanager' if failure == 'cancel' else 'restore'
                    while not all((work / f'{name}.ready').exists() for name in ('gradlew', ready)):
                        assert process.poll() is None and time.monotonic() < deadline, failure
                        time.sleep(0.01)
                    process.terminate()
                output, _ = process.communicate(timeout=5)
                assert process.returncode == expected, output
                if failure in ('image-always', 'emulator-always'):
                    assert (work / 'exhausted').exists(), output
            finally:
                if process.poll() is None:
                    process.terminate()
        if instrumentation:
            assert (work / 'daemon.stopped').exists(), failure
        assert not Path((work / 'device-sdk').read_text().strip()).exists()
        assert not (work / 'device').exists()
        assert not (work / 'output').exists()

failures = [
    ('gradlew', 41), ('sdkmanager', 42), ('cancel', 143), ('cancel-restore', 143),
    ('image-once', 143), ('image-always', 1), ('license', 1),
]
for step in (smoke_apk, device_step):
    for failure, expected in failures:
        check_parallel_build(step, failure, expected)
for failure, expected in (('gradlew', 41), ('sdkmanager', 42), ('cancel', 143), ('cancel-restore', 143)):
    check_parallel_build(smoke_aab, failure, expected)
check_parallel_build(device_step, 'emulator-always', 1)

# Exercise test-release.sh post-Gradle parallel signing/verification + emulator smoke overlap.
def check_post_build_overlap(fmt, scenario, expected_rc):
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        android_dir = work / 'android'
        scripts_dir = android_dir / 'scripts'
        artifacts_scripts = work / '.github/scripts/artifacts'
        scripts_dir.mkdir(parents=True)
        artifacts_scripts.mkdir(parents=True)
        shutil.copyfile(root / 'android/scripts/test-release.sh', scripts_dir / 'test-release.sh')
        (android_dir / 'version.txt').write_text('0.0.1\n')
        keytool = work / 'keytool'
        keytool.write_text('''#!/usr/bin/env bash
set -eu
while [[ $# -gt 0 ]]; do
  if [[ $1 == -keystore ]]; then
    printf 'fake-keystore' > "$2"
    exit 0
  fi
  shift
done
exit 1
''')
        keytool.chmod(0o755)
        bundletool = work / 'bundletool.jar'
        bundletool.write_bytes(b'bundletool')
        if fmt == 'apk':
            (android_dir / 'app/build/outputs/mapping/release').mkdir(parents=True)
            (android_dir / 'app/build/outputs/mapping/release/mapping.txt').write_text('map\n')
            build_script = artifacts_scripts / 'build-okou-android-apk.sh'
            build_script.write_text('''#!/usr/bin/env bash
set -eu
mkdir -p "$2"
echo unsigned > "$2/okou-android-$1-unsigned.apk"
echo mapping > "$2/okou-android-$1-mapping.txt.gz"
''')
            sign_script = artifacts_scripts / 'sign-okou-android-apk.sh'
            sign_script.write_text('''#!/usr/bin/env bash
set -eu
cp "$2" "$3"
''')
        else:
            (android_dir / 'app/build/outputs/bundle/play').mkdir(parents=True)
            (android_dir / 'app/build/outputs/bundle/play/app-play.aab').write_bytes(b'unsigned-aab')
            (android_dir / 'app/build/outputs/mapping/play').mkdir(parents=True)
            (android_dir / 'app/build/outputs/mapping/play/mapping.txt').write_text('map\n')
            build_script = artifacts_scripts / 'build-okou-android-aab.sh'
            build_script.write_text('#!/usr/bin/env bash\nexit 0\n')
            sign_script = artifacts_scripts / 'sign-okou-android-aab.sh'
            sign_script.write_text('''#!/usr/bin/env bash
set -eu
trap 'echo sign-term > "$FIXTURE/sign.term"; exit 143' TERM
touch "$FIXTURE/sign.started"
if [[ $SCENARIO == smoke-fails-early ]]; then
  until [[ -e $FIXTURE/smoke.exiting ]]; do sleep 0.01; done
  sleep 0.1
fi
if [[ $SCENARIO == verifier-fails ]]; then
  until [[ -e $FIXTURE/smoke.started ]]; do sleep 0.01; done
  exit 37
fi
cp "$1" "$2"
touch "$FIXTURE/sign.done"
''')
        for script in (build_script, sign_script):
            script.chmod(0o755)
        (scripts_dir / 'verify-release-pair.py').write_text('''import os, pathlib, sys, time
fixture = pathlib.Path(os.environ["FIXTURE"])
(fixture / "verify.started").touch()
if os.environ["SCENARIO"] == "verifier-fails":
    deadline = time.monotonic() + 5
    while not (fixture / "smoke.started").exists() and time.monotonic() < deadline:
        time.sleep(0.01)
    assert (fixture / "smoke.started").exists()
    sys.exit(37)
pathlib.Path(sys.argv[5]).write_text("ok\\n")
''')
        (scripts_dir / 'check-release-api.py').write_text('''import os, pathlib
(pathlib.Path(os.environ["FIXTURE"]) / "api.done").touch()
''')
        (scripts_dir / 'release-smoke.py').write_text('''import os, pathlib, signal, sys, time
fixture = pathlib.Path(os.environ["FIXTURE"])
scenario = os.environ["SCENARIO"]
def on_term(_sig, _frame):
    (fixture / "smoke.term").touch()
    sys.exit(143)
signal.signal(signal.SIGTERM, on_term)
(fixture / "smoke.args").write_text("\\n".join(sys.argv[1:]) + "\\n")
(fixture / "smoke.started").touch()
if scenario == "smoke-fails-early":
    (fixture / "smoke.exiting").touch()
    sys.exit(29)
if scenario == "verifier-fails":
    time.sleep(30)
if scenario == "both-pass":
    deadline = time.monotonic() + 5
    while not (fixture / "api.done").exists() and time.monotonic() < deadline:
        time.sleep(0.01)
    assert (fixture / "api.done").exists(), "verifier did not run concurrently with smoke"
''')
        env = dict(
            os.environ,
            PATH=f"{work}:{os.environ['PATH']}",
            FIXTURE=str(work),
            SCENARIO=scenario,
            OKOU_BUNDLETOOL_JAR=str(bundletool),
            GITHUB_OUTPUT=str(work / 'github-output'),
        )
        result = subprocess.run(
            ['bash', str(scripts_dir / 'test-release.sh'), '--format', fmt],
            cwd=work, env=env, text=True, capture_output=True, timeout=10,
        )
        assert result.returncode == expected_rc, (fmt, scenario, result.returncode, result.stdout, result.stderr)
        rel_dir = Path((work / 'github-output').read_text().strip().split('=', 1)[1])
        smoke_args = (work / 'smoke.args').read_text().splitlines()
        if fmt == 'apk':
            assert str(rel_dir / 'tested-app.apk') in smoke_args, smoke_args
        else:
            assert str(rel_dir / 'okou-android-0.0.1-unsigned.aab') in smoke_args, smoke_args
            assert str(rel_dir / 'tested-app.aab') not in smoke_args, smoke_args
        if scenario == 'both-pass':
            assert (rel_dir / f'tested-app.{fmt}').is_file()
            assert (rel_dir / 'pair-identity.json').is_file()
            assert (work / 'api.done').is_file()
        elif scenario == 'verifier-fails':
            assert (work / 'smoke.term').is_file(), (fmt, 'smoke was not terminated gracefully')
        elif scenario == 'smoke-fails-early':
            assert (rel_dir / f'tested-app.{fmt}').is_file(), (fmt, 'tested-app missing for retrace-failure')
            assert not (work / 'sign.term').exists(), (fmt, 'signing should finish cleanly when smoke fails')

for fmt in ('apk', 'aab'):
    check_post_build_overlap(fmt, 'both-pass', 0)
    check_post_build_overlap(fmt, 'verifier-fails', 37)
    check_post_build_overlap(fmt, 'smoke-fails-early', 29)

def device_args(shard):
    return [
        '-Pandroid.testInstrumentationRunnerArguments.filter=ai.okou.android.DeviceShardFilter',
        f'-Pandroid.testInstrumentationRunnerArguments.okouShardIndex={shard}',
        '-Pandroid.testInstrumentationRunnerArguments.okouShardCount=3',
        '-Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect',
        '--stacktrace', '--console=plain',
    ]

# Warm-daemon reuse, SDK promotion and failure propagation across all three shards.
for shard in range(3):
    for phase2_exit in (7, 0):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            sdk = work / 'sdk'
            for filename in ('android/scripts/test-instrumentation.sh', 'android/scripts/run-native-tests.py'):
                (work / filename).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(root / filename, work / filename)
            (work / 'android/scripts/release_avd.py').write_text('''import os, pathlib, sys
log = pathlib.Path(os.environ["FIXTURE"], "avd-calls.log")
with log.open("a", encoding="utf-8") as out:
    out.write(" ".join(sys.argv[1:]) + "\\n")
if sys.argv[1:] == ["--check-gmd-refresh"]:
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as gh:
        gh.write("refresh-avd=true\\n")
''')
            (sdk / 'licenses').mkdir(parents=True)
            (sdk / 'platform-tools').mkdir()
            (sdk / 'platform-tools/adb').symlink_to('/bin/true')
            (sdk / 'emulator').mkdir(parents=True)
            (sdk / 'emulator/stale-preinstalled').write_text('old')
            sdkmanager = sdk / 'cmdline-tools/17093898/bin/sdkmanager'
            sdkmanager.parent.mkdir(parents=True)
            sdkmanager.write_text('''#!/usr/bin/env bash
set -eu
if [[ $SHARD_INDEX == 2 && ! -e $FIXTURE/emulator-attempted ]]; then
  touch "$FIXTURE/emulator-attempted"
  echo partial > "$ANDROID_HOME/emulator-linux_x64-16900000.zip"
  echo 'Warning: An error occurred while preparing SDK package Android Emulator: Error on ZipFile unknown archive.' >&2
  exit 1
fi
test ! -e "$ANDROID_HOME/emulator-linux_x64-16900000.zip"
mkdir -p "$ANDROID_HOME/emulator" "$ANDROID_HOME/system-images/android-35/default/x86_64"
echo fresh > "$ANDROID_HOME/emulator/fresh-emulator"
echo img > "$ANDROID_HOME/system-images/android-35/default/x86_64/source.properties"
''')
            sdkmanager.chmod(0o755)
            gradlew = work / 'android/gradlew'
            gradlew.write_text('''#!/usr/bin/env bash
set -eu
if [[ "${1:-}" == --stop ]]; then
  echo "--stop" >> "$FIXTURE/gradle-calls.log"
  exit 0
fi
if [[ "${1:-}" == :app:pixel2Api35DebugAndroidTest ]]; then
  test -f "$ANDROID_HOME/emulator/fresh-emulator"
  test ! -e "$ANDROID_HOME/emulator/stale-preinstalled"
  test -f "$ANDROID_HOME/system-images/android-35/default/x86_64/source.properties"
  test -d "$ANDROID_AVD_HOME"
  test "$ANDROID_AVD_HOME" = "$OKOU_AVD_ROOT/avd"
  printf '%s\\n' "$@"
  echo "phase2:$*" >> "$FIXTURE/gradle-calls.log"
  exit "$PHASE2_EXIT"
fi
test -d "$ANDROID_AVD_HOME"
test "$ANDROID_AVD_HOME" = "$OKOU_AVD_ROOT/avd"
printf '%s\\n' "$@"
echo "phase1:$*" >> "$FIXTURE/gradle-calls.log"
''')
            gradlew.chmod(0o755)
            output_file = work / 'github-output'
            extra_path = os.environ['PATH']
            if shard == 0 and phase2_exit == 0:
                stub_bin = work / 'bin'
                stub_bin.mkdir()
                real_rm = shutil.which('rm')
                (stub_bin / 'sleep').symlink_to('/bin/true')
                rm_stub = stub_bin / 'rm'
                rm_stub.write_text(f'''#!/usr/bin/env bash
if [[ "$*" == "-rf $OKOU_AVD_ROOT" && ! -e "$FIXTURE/rm-retried" ]]; then
  touch "$FIXTURE/rm-retried"
  echo "rm: cannot remove '$OKOU_AVD_ROOT': Directory not empty" >&2
  exit 1
fi
exec {shlex.quote(real_rm)} "$@"
''')
                rm_stub.chmod(0o755)
                extra_path = f"{stub_bin}{os.pathsep}{extra_path}"
            env = dict(os.environ, PATH=extra_path, ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk),
                       FIXTURE=str(work), SHARD_INDEX=str(shard), SHARD_COUNT='3',
                       PHASE2_EXIT=str(phase2_exit),
                       OKOU_AVD_ROOT=str(work / 'okou-gmd'), GITHUB_OUTPUT=str(output_file))
            result = subprocess.run(['bash', '-ec', device_step['run']], cwd=work, env=env,
                                    text=True, capture_output=True)
            assert result.returncode == phase2_exit, result.stdout + result.stderr
            if shard == 2:
                assert '::warning::Unreadable Android Emulator archive' in result.stdout, result.stdout
                assert 'emulator-linux_x64-16900000.zip' in result.stdout, result.stdout
            if shard == 0 and phase2_exit == 0:
                assert (work / 'rm-retried').exists()
            calls = (work / 'gradle-calls.log').read_text().splitlines()
            package = ':app:assembleDebug' if shard == 2 else ':app:packageDebug'
            expected_phase1 = f'{package} :app:packageDebugAndroidTest --stacktrace --console=plain'
            expected_phase2 = ' '.join([':app:pixel2Api35DebugAndroidTest', *device_args(shard)])
            assert calls == [f'phase1:{expected_phase1}', f'phase2:{expected_phase2}', '--stop'], calls
            gradle_log = (work / 'android/build/reports/instrumentation/gradle.log').read_text()
            assert ':app:packageDebugAndroidTest' in gradle_log and ':app:pixel2Api35DebugAndroidTest' in gradle_log
            assert (work / 'android/build/reports/instrumentation/logcat/adb.log').is_file()
            avd_calls = (work / 'avd-calls.log').read_text().splitlines()
            if phase2_exit == 0:
                assert avd_calls == ['--restore-gmd', '--check-gmd-refresh'], avd_calls
                assert output_file.read_text() == 'refresh-avd=true\n'
            else:
                assert avd_calls == ['--restore-gmd'], avd_calls
                assert not output_file.exists()
            assert not (work / 'okou-gmd').exists()

with tempfile.TemporaryDirectory() as temp:
    work = Path(temp)
    scripts = work / 'scripts'
    scripts.mkdir()
    for name in ('check.sh', 'gradle.sh', 'run-native-tests.py', 'test-instrumentation.sh'):
        shutil.copyfile(root / 'android/scripts' / name, scripts / name)
    (work / 'platform-tools').mkdir()
    (work / 'platform-tools/adb').symlink_to('/bin/true')
    python = work / 'python3'
    python.write_text('''#!/usr/bin/env bash
if [[ "$1" == scripts/gradle.test.py || "$1" == scripts/generate-open-source-licenses.test.py ]]; then
    printf '%s\\n' "$1"
fi
''')
    python.chmod(0o755)
    gradlew = work / 'gradlew'
    gradlew.write_text('#!/usr/bin/env bash\nprintf "%s\\n" "$@"\nexit "${GRADLE_EXIT:-0}"\n')
    gradlew.chmod(0o755)
    env = dict(os.environ)
    for key in ('GRADLE_OPTS', 'JAVA_OPTS', 'OKOU_ANDROID_GRADLE_HEAP', 'SHARD_COUNT'):
        env.pop(key, None)
    android_env = {
        key: str(value).lower() if isinstance(value, bool) else str(value)
        for key, value in android_workflow['env'].items()
    }
    for shard in range(6):
        args = ['--no-daemon', '-Pokou.debugUnitTestForks=2',
                f'-Pokou.debugUnitTestShardIndex={shard}', '-Pokou.debugUnitTestShardCount=6']
        shard_env = env | android_env | {
            'SHARD_INDEX': str(shard), 'SHARD_COUNT': '6', 'GRADLE_EXIT': '7', 'ANDROID_HOME': str(work),
        }
        result = subprocess.run(['bash', '-c', jvm_step['run']], cwd=work, env=shard_env,
                                text=True, capture_output=True)
        assert result.returncode == 7, result.stderr
        assert result.stdout.splitlines() == [':app:testDebugUnitTest', *args], result.stdout
    for shard in range(3):
        shard_env = env | android_env | {
            'SHARD_INDEX': str(shard), 'SHARD_COUNT': '3', 'GRADLE_EXIT': '7', 'ANDROID_HOME': str(work),
        }
        # Local test-instrumentation.sh (without --install-emulator) preserves single-invocation --no-daemon and failures.
        result = subprocess.run(['bash', 'scripts/test-instrumentation.sh'], cwd=work, env=shard_env,
                                text=True, capture_output=True)
        assert result.returncode == 7, result.stderr
        assert (work / 'build/reports/instrumentation/gradle.log').read_text() == result.stdout
        assert (work / 'build/reports/instrumentation/logcat/adb.log').is_file()
        assembly = [':app:assembleDebug'] if shard == 2 else []
        assert result.stdout.splitlines() == [
            *assembly, ':app:pixel2Api35DebugAndroidTest', '--no-daemon',
            *device_args(shard),
        ], result.stdout
    env['PATH'] = str(work) + os.pathsep + env['PATH']
    script_checks = ['scripts/gradle.test.py', 'scripts/generate-open-source-licenses.test.py']
    module_test_tasks = ['spotlessCheck', ':checks:test', *core_tests]
    ci_env = env | android_env | dict(GITHUB_EVENT_NAME='push', GITHUB_REF='refs/heads/main', GRADLE_EXIT='7')
    for step, expected in [
        (module_test_step, module_test_tasks),
        (feature_test_step, feature_tests),
        (lint_step, [*script_checks, ':app:lintDebug', *module_lint]),
    ]:
        result = subprocess.run(['bash', '-c', step['run']], cwd=work, env=ci_env, text=True, capture_output=True)
        assert result.returncode == 7, result.stderr
        assert result.stdout.splitlines() == [*expected, '--no-daemon', '--stacktrace'], result.stdout
    local = subprocess.check_output(['bash', 'scripts/check.sh'], cwd=work, env=env, text=True).splitlines()
    assert local[:2] == script_checks, local
    assert local[2] in {
        f'-Dorg.gradle.jvmargs=-Xmx{heap} -Dfile.encoding=UTF-8'
        for heap in ('2304m', '3072m', '4g')
    }, local
    assert local[3:] == [
        *module_test_tasks, *feature_tests, ':app:testDebugUnitTest', *module_lint, ':app:lintDebug', ':app:assembleDebug',
    ], local

    # Verify check.sh runs Python checks in parallel with deterministic ordered stdout/stderr,
    # fails closed before Gradle on any check error, and cleans up its temporary log directory.
    check_tmp = work / 'check-tmp'
    check_tmp.mkdir()
    sync_dir = work / 'check-sync'
    sync_dir.mkdir()
    invoked_dir = work / 'check-invoked'
    invoked_dir.mkdir()
    gradle_marker = work / 'gradle-ran'
    gradlew.write_text(f'#!/usr/bin/env bash\n: > "{gradle_marker}"\nprintf "%s\\n" "$@"\n')
    gradlew.chmod(0o755)
    python.write_text(f'''#!/usr/bin/env bash
set -euo pipefail
sync_dir="{sync_dir}"
invoked_dir="{invoked_dir}"
key=$(printf '%s' "$*" | tr '/ .' '___')
printf '%s\\n' "$*" > "$invoked_dir/$key"
if [[ "${{CHECK_TEST_MODE:-}}" == parallel ]]; then
    if [[ "$1" == scripts/gradle.test.py ]]; then
        : > "$sync_dir/first.started"
        for _ in $(seq 1 250); do
            [[ -f "$sync_dir/last.started" ]] && break
            sleep 0.02
        done
        [[ -f "$sync_dir/last.started" ]] || {{ echo "last check did not run concurrently" >&2; exit 91; }}
        # Wait until the last check has flushed its output to prove registration-order replay.
        for _ in $(seq 1 250); do
            [[ -f "$sync_dir/last.done" ]] && break
            sleep 0.02
        done
        [[ -f "$sync_dir/last.done" ]] || {{ echo "last check did not complete before first" >&2; exit 93; }}
        echo "first-out"
        echo "first-err" >&2
    elif [[ "$1" == ../.github/scripts/checks/android_launcher.py ]]; then
        : > "$sync_dir/last.started"
        for _ in $(seq 1 250); do
            [[ -f "$sync_dir/first.started" ]] && break
            sleep 0.02
        done
        [[ -f "$sync_dir/first.started" ]] || {{ echo "first check did not run concurrently" >&2; exit 92; }}
        echo "last-out"
        echo "last-err" >&2
        : > "$sync_dir/last.done"
    fi
elif [[ "${{CHECK_TEST_MODE:-}}" == failure ]]; then
    if [[ "$1" == scripts/release-signing.test.py ]]; then
        echo "signing-out"
        echo "signing-err" >&2
        exit 13
    elif [[ "$1" == scripts/capture.test.py ]]; then
        echo "capture-out"
        echo "capture-err" >&2
    elif [[ "$1" == scripts/check-saved-state.py ]]; then
        echo "saved-state-err" >&2
        exit 19
    fi
fi
''')
    python.chmod(0o755)

    def run_check(task, mode='parallel', expected=0):
        result = subprocess.run(
            ['bash', 'scripts/check.sh', task, '--no-daemon'], cwd=work, text=True, capture_output=True,
            env=ci_env | {'TMPDIR': str(check_tmp), 'CHECK_TEST_MODE': mode},
        )
        assert result.returncode == expected, (result.returncode, result.stderr)
        assert list(check_tmp.iterdir()) == [], list(check_tmp.iterdir())
        return result

    parallel_res = run_check('--ci-lint')
    assert parallel_res.stdout.splitlines()[:2] == ['first-out', 'last-out'], parallel_res.stdout
    assert parallel_res.stderr.splitlines() == ['first-err', 'last-err'], parallel_res.stderr
    assert gradle_marker.exists()
    invoked = {p.read_text().strip() for p in invoked_dir.iterdir()}
    assert invoked == {
        'scripts/gradle.test.py',
        'scripts/r2-ci-cache.test.py',
        'scripts/release-signing.test.py',
        'scripts/release-diagnostics.test.py',
        'scripts/check-release-dex.test.py',
        'scripts/retrace-release.test.py',
        'scripts/version-code.test.py',
        'scripts/check-auth-manifest.test.py',
        'scripts/capture.test.py',
        'scripts/check-saved-state.test.py',
        'scripts/check-compose-effects.test.py',
        'scripts/check-resources.test.py',
        '../scripts/check-mobile-design-docs.test.py',
        'scripts/check-module-layers.test.py',
        'scripts/check-jvm-test-counts.test.py',
        'scripts/generate-open-source-licenses.test.py',
        'scripts/sync-design-assets.test.py',
        'scripts/check-saved-state.py',
        'scripts/check-compose-effects.py',
        'scripts/check-resources.py',
        '../scripts/check-mobile-design-docs.py',
        'scripts/check-module-layers.py',
        '../.github/scripts/checks/android_launcher.py ..',
    }, invoked

    gradle_marker.unlink()
    failure_res = run_check('--ci-lint', mode='failure', expected=13)
    assert not gradle_marker.exists(), 'gradlew must not run when a Python check fails'
    assert failure_res.stdout.splitlines() == ['signing-out', 'capture-out'], failure_res.stdout
    assert failure_res.stderr.splitlines() == [
        'signing-err',
        'Check failed (exit 13): python3 scripts/release-signing.test.py',
        'capture-err',
        'saved-state-err',
        'Check failed (exit 19): python3 scripts/check-saved-state.py',
    ], failure_res.stderr

    for flag in ('--ci-module-tests', '--ci-feature-tests'):
        for p in invoked_dir.iterdir():
            p.unlink()
        run_check(flag)
        assert list(invoked_dir.iterdir()) == [], f'{flag} must not repeat the Python checks'

with tempfile.TemporaryDirectory() as temp:
    work = Path(temp)
    gh = work / 'gh'
    gh.write_text('''#!/usr/bin/env python3
import os
import sys
assert sys.argv[1:] == ['pr', 'view', '47986', '--repo', 'okou-ai/okou',
                        '--json', 'headRefName', '--jq', '.headRefName']
if os.environ.get('FAIL_LOOKUP') == 'true':
    sys.exit(23)
print(os.environ['QUEUED_BRANCH'])
''')
    gh.chmod(0o755)
    env = dict(os.environ, PATH=str(work) + os.pathsep + os.environ['PATH'],
               HEAD_REF='', COMMIT_MSG='', MQ_HEAD_REF='', REPO='okou-ai/okou',
               QUEUED_BRANCH='feature/android', FAIL_LOOKUP='false',
               GITHUB_OUTPUT=str(work / 'output'))

    def execute(script, values):
        return subprocess.run(['bash', '--noprofile', '--norc', '-e', '-o', 'pipefail', '-c', script],
                              cwd=work, env=env | values, text=True, capture_output=True)

    # The current squash entry determines which component is being released.
    git(work, 'init', '-q', '--initial-branch=main')
    (work / 'android').mkdir()
    for version in ('1.0.0', '1.0.1'):
        (work / 'android/version.txt').write_text(version + '\n')
        git(work, 'add', 'android/version.txt')
        git(work, *git_author, 'commit', '-qm', 'chore: release main')

    def android_release(skip, lookup_failed=''):
        output = Path(env['GITHUB_OUTPUT'])
        output.write_text('')
        inputs = {
            '${{ steps.release.outputs.skip }}': skip,
            '${{ steps.release.outputs.lookup-failed }}': lookup_failed,
        }
        result = execute(target['run'], {key: inputs[value] for key, value in target['env'].items()})
        assert result.returncode == 0, result.stderr
        return dict(line.split('=', 1) for line in output.read_text().splitlines())['android']

    queued = 'refs/heads/gh-readonly-queue/main/pr-47986-0123456789abcdef'
    for event, values, expected in [
        ('pull_request', {'HEAD_REF': 'release-please--branches--main'}, 'true'),
        ('pull_request', {'HEAD_REF': 'feature/android'}, 'false'),
        ('pull_request', {'HEAD_REF': 'release-please-imitation'}, 'false'),
        ('push', {'COMMIT_MSG': 'chore: release main (#47986)'}, 'true'),
        ('push', {'COMMIT_MSG': 'feat(android): update chat'}, 'false'),
        ('merge_group', {'MQ_HEAD_REF': queued, 'QUEUED_BRANCH': 'release-please--branches--main'}, 'true'),
        ('merge_group', {'MQ_HEAD_REF': queued}, 'false'),
        ('workflow_dispatch', {}, 'false'),
    ]:
        Path(env['GITHUB_OUTPUT']).write_text('')
        result = execute(classify, values | {'EVENT_NAME': event})
        assert result.returncode == 0, result.stderr
        decision = Path(env['GITHUB_OUTPUT']).read_text().strip()
        assert decision == 'skip=' + expected, (event, decision)
        queued_target = eval(target['if'].replace('github.event_name', repr(event)), {'__builtins__': {}}, {})
        assert queued_target == (event == 'merge_group')
        bump = android_release(expected) if queued_target else ''
        assert (bump == 'true') == (queued_target and expected == 'true')
        for step in selection_steps:
            condition = step['if'].replace(f"steps.{release_step['id']}.outputs.skip", repr(expected))
            condition = condition.replace('steps.target.outputs.android', repr(bump)).replace('||', ' or ')
            assert eval(condition, {'__builtins__': {}}, {}) is (expected == 'false' or queued_target)
    Path(env['GITHUB_OUTPUT']).write_text('')
    failed = execute(classify, {'EVENT_NAME': 'merge_group', 'MQ_HEAD_REF': queued, 'FAIL_LOOKUP': 'true'})
    assert failed.returncode == 0, failed.stderr
    assert Path(env['GITHUB_OUTPUT']).read_text().splitlines() == ['lookup-failed=true', 'skip=false']
    assert android_release('false', 'true') == 'true'
    git(work, *git_author, 'commit', '-q', '--allow-empty', '-m', 'chore: release main')
    assert android_release('true') == 'false'
    failed = execute(classify, {'EVENT_NAME': 'merge_group', 'MQ_HEAD_REF': 'unexpected-ref'})
    assert failed.returncode != 0, failed.stderr

    gate_env = dict(EVENT_NAME='pull_request', IS_RELEASE='false', DETECT='success',
                    NEEDED='true', BYPASS_ANDROID_TEST='false', MODULE_TESTS='success', FEATURE_TESTS='success', LINT='success', APP_JVM_TESTS='success', NODE='success',
                    INSTRUMENTATION='success', RELEASE_SMOKE_APK='success', RELEASE_SMOKE_AAB='success')
    skipped = dict(MODULE_TESTS='skipped', FEATURE_TESTS='skipped', LINT='skipped', APP_JVM_TESTS='skipped', NODE='skipped',
                   INSTRUMENTATION='skipped', RELEASE_SMOKE_APK='skipped', RELEASE_SMOKE_AAB='skipped')
    for values, passed in [
        ({}, True),
        (skipped | {'IS_RELEASE': 'true', 'NEEDED': ''}, True),
        (skipped | {'NEEDED': 'false'}, True),
        (skipped | {'EVENT_NAME': 'merge_group', 'BYPASS_ANDROID_TEST': 'true'}, True),
        (skipped | {'EVENT_NAME': 'merge_group', 'BYPASS_ANDROID_TEST': 'true', 'NEEDED': 'false'}, False),
        (skipped | {'EVENT_NAME': 'pull_request', 'BYPASS_ANDROID_TEST': 'true'}, False),
        (skipped | {'EVENT_NAME': 'merge_group', 'BYPASS_ANDROID_TEST': 'true', 'RELEASE_SMOKE_APK': 'failure'}, False),
        (skipped | {'EVENT_NAME': 'merge_group', 'BYPASS_ANDROID_TEST': 'true', 'RELEASE_SMOKE_AAB': 'failure'}, False),
        (skipped | {'EVENT_NAME': 'merge_group', 'BYPASS_ANDROID_TEST': 'true', 'MODULE_TESTS': 'success'}, False),
        (skipped | {'EVENT_NAME': 'merge_group', 'BYPASS_ANDROID_TEST': 'true', 'FEATURE_TESTS': 'success'}, False),
        ({'BYPASS_ANDROID_TEST': ''}, False),
        ({'BYPASS_ANDROID_TEST': 'unknown'}, False),
        ({'DETECT': 'failure', 'IS_RELEASE': 'true'}, False),
        ({'IS_RELEASE': ''}, False),
        ({'IS_RELEASE': 'unknown'}, False),
        ({'DETECT': 'failure'}, False),
        ({'MODULE_TESTS': 'failure'}, False),
        ({'FEATURE_TESTS': 'failure'}, False),
        ({'FEATURE_TESTS': 'skipped'}, False),
        ({'LINT': 'failure'}, False),
        ({'APP_JVM_TESTS': 'failure'}, False),
        ({'NODE': 'failure'}, False),
        ({'NODE': 'skipped'}, False),
        ({'INSTRUMENTATION': 'cancelled'}, False),
        ({'INSTRUMENTATION': 'skipped'}, False),
        ({'RELEASE_SMOKE_APK': 'failure'}, False),
        ({'RELEASE_SMOKE_APK': 'skipped'}, False),
        ({'RELEASE_SMOKE_AAB': 'failure'}, False),
        ({'RELEASE_SMOKE_AAB': 'skipped'}, False),
    ]:
        context = gate_env | values
        context['ANDROID_RELEASE'] = 'false' if context['EVENT_NAME'] == 'merge_group' else ''
        result = execute(gate, context)
        assert (result.returncode == 0) is passed, (values, result.stdout, result.stderr)

publish = next(step for step in job['steps'] if step.get('name') == 'Publish APK on the Android Release')
verify = next(step for step in job['steps'] if step.get('name') == 'Verify Android release tag')
assert not publish.get('continue-on-error', False)

# Each publisher updates its own Slack message, even when the other job fails.
for release_job, upload, package in [(job, publish, 'APK'), (play_job, play_upload, 'AAB')]:
    steps = release_job['steps']
    start, *updates = (s for s in steps if s.get('uses', '').startswith('slackapi/slack-github-action@'))
    assert steps.index(start) < steps.index(release_checkout)
    assert start['with']['method'] == 'chat.postMessage'
    for status, icon in [('success()', '✅'), ('failure()', '❌')]:
        update, = (s for s in updates if status in s['if'])
        assert icon in update['with']['payload']
    for step in [start, *updates]:
        payload = step['with']['payload']
        for key, value in release_job['env'].items():
            payload = payload.replace('${{ env.' + key + ' }}', value)
        message = json.loads(subprocess.check_output(['yq', '-o=json', '.'], input=payload, text=True))
        assert message['channel'] == '${{ vars.SLACK_RELEASE_CHANNEL_ID }}'
        assert package in message['text'] and package in message['blocks'][0]['text']['text']
        if step is not start:
            assert steps.index(step) > steps.index(upload)
            assert step['with']['method'] == 'chat.update'
            assert message['ts'] == '${{ steps.' + start['id'] + '.outputs.ts }}'

# Exercise the actual publication step with GitHub at its external CLI boundary.
with tempfile.TemporaryDirectory() as temp:
    work = Path(temp)
    binary = work / 'gh'
    binary.write_text('''#!/usr/bin/env python3
import hashlib
import json
import os
from pathlib import Path
import sys
args = sys.argv[1:]
root = Path(os.environ['RUNNER_TEMP'])
if args[0] == 'api':
    if args[1] == 'repos/okou-ai/okou/commits/android-v0.2.0':
        if os.environ.get('FAIL_LOOKUP') == 'true':
            sys.exit(17)
        print(os.environ.get('TAG_SOURCE', 'a' * 40))
    else:
        assert args[1] == 'repos/okou-ai/okou/releases/tags/android-v0.2.0'
        mapping = root / 'archived-map'
        print(json.dumps({'assets': [{'name': 'okou-android-0.2.0-mapping.txt.gz',
              'digest': 'sha256:' + hashlib.sha256(mapping.read_bytes()).hexdigest()}] if mapping.exists() else []}))
elif args[:2] == ['release', 'upload']:
    assert args[2] == 'android-v0.2.0'
    assert '--clobber' not in args
    if args[3].endswith('-mapping.txt.gz'):
        assert Path(args[3]).read_bytes() == (
            root / 'android-release' / 'okou-android-0.2.0-mapping.txt.gz').read_bytes()
        if os.environ.get('FAIL_MAPPING_UPLOAD') == 'true':
            sys.exit(29)
        with (root / 'archived-map').open('xb') as output:
            output.write(Path(args[3]).read_bytes())
        if os.environ.get('UNKNOWN_MAPPING_UPLOAD') == 'true':
            sys.exit(31)  # Commit happened before the caller lost the receipt.
        sys.exit(0)
    assert Path(args[3]).read_bytes() == (
        root / 'android-release' / 'okou-android-0.2.0.apk').read_bytes()
    if os.environ.get('FAIL_UPLOAD') == 'true':
        sys.exit(23)
    with (root / 'uploaded').open('x') as output:
        output.write(args[2])
elif args[:2] == ['release', 'view']:
    assert args[2] == 'android-v0.2.0'
    print('Fixture release notes')
else:
    raise AssertionError(args)
''')
    binary.chmod(0o755)
    apk_dir = work / 'android-release'
    apk_dir.mkdir()
    apk_path = apk_dir / 'okou-android-0.2.0.apk'
    map_uuid = 'e1ae3b30-0b1d-3184-a915-040836dd85bd'

    def write_apk(*dex_files):
        with zipfile.ZipFile(apk_path, 'w') as apk:
            for index, contents in enumerate(dex_files, 1):
                apk.writestr('classes.dex' if index == 1 else f'classes{index}.dex', contents)
            apk.writestr('assets/sentry-debug-meta.properties', f'io.sentry.ProguardUuids={map_uuid}\n')

    def marker(backend, version='fixture', map_id='fixture-map'):
        return '~~R8' + json.dumps({'backend': backend, 'version': version, 'pg-map-id': map_id}) + '\0'

    app_marker = marker('dex')
    write_apk(marker('cf', 'library', 'library-map') + app_marker, app_marker)
    map_body = b'fixture-r8-mapping'
    mapping = (f'# compiler_version: fixture\n# pg_map_id: fixture-map\n'
               f'# pg_map_hash: SHA-256 {hashlib.sha256(map_body).hexdigest()}\n').encode() + map_body
    (apk_dir / 'okou-android-0.2.0-mapping.txt.gz').write_bytes(gzip.compress(mapping, mtime=0))
    cli = work / 'sentry-cli'
    cli.write_text('''#!/usr/bin/env python3
import gzip
import os
from pathlib import Path
import sys
archived = Path(os.environ['RUNNER_TEMP']) / 'archived-map'
assert sys.argv[1:5] == ['upload-proguard', '--require-one', '--uuid', os.environ['FIXTURE_MAP_UUID']]
assert Path(sys.argv[5]).read_bytes() == gzip.decompress(archived.read_bytes())
sys.exit(37 if os.environ.get('FAIL_SENTRY_UPLOAD') == 'true' else 0)
''')
    cli.chmod(0o755)
    env = dict(os.environ, PATH=str(work) + os.pathsep + os.environ['PATH'],
               RUNNER_TEMP=str(work), GITHUB_REPOSITORY='okou-ai/okou',
               ANDROID_VERSION='0.2.0', ANDROID_TAG='android-v0.2.0',
               ANDROID_RELEASE_SOURCE_SHA='a' * 40, FIXTURE_MAP_UUID=map_uuid,
               SENTRY_AUTH_TOKEN='fixture', SENTRY_ORG='okou', SENTRY_PROJECT='android')
    def run(**overrides):
        for step in [verify, publish]:
            result = subprocess.run(['bash', '-e', '-c', step['run']], env=env | overrides,
                                    text=True, capture_output=True)
            if result.returncode:
                break
        return result
    result = run()
    assert result.returncode == 0, result.stderr
    assert (work / 'uploaded').read_text() == 'android-v0.2.0'
    result = run()
    assert result.returncode != 0
    assert (work / 'uploaded').read_text() == 'android-v0.2.0'
    (work / 'uploaded').unlink()
    result = run(FAIL_UPLOAD='true')
    assert result.returncode == 23, result.stderr
    assert not (work / 'uploaded').exists()
    result = run(ANDROID_TAG='android-v0.3.0')
    assert result.returncode != 0
    assert not (work / 'uploaded').exists()
    result = run(TAG_SOURCE='b' * 40)
    assert result.returncode != 0
    assert not (work / 'uploaded').exists()
    result = run(FAIL_LOOKUP='true')
    assert result.returncode == 17, result.stderr
    assert not (work / 'uploaded').exists()

    # Exercise the real R2 publisher and actual workflow ordering. GitHub is a
    # secondary copy: a previous upload must not prevent repairing discovery.
    aws = work / 'aws'
    aws.write_text('''#!/usr/bin/env python3
import hashlib
import json
import os
from pathlib import Path
import sys
args = sys.argv[1:]
assert args[0] == 's3api'
key = args[args.index('--key') + 1]
path = Path(os.environ['RUNNER_TEMP']) / 'r2' / key
def etag():
    return '"' + hashlib.sha256(path.read_bytes()).hexdigest() + '"'
if args[1] == 'get-object':
    if not path.exists():
        print(json.dumps({'Error': {'Code': 'NoSuchKey'}}), file=sys.stderr)
        sys.exit(1)
    Path(args[args.index('--key') + 2]).write_bytes(path.read_bytes())
    print(json.dumps({'ETag': etag()}))
elif args[1] == 'put-object':
    if key.endswith('manifest.json') and os.environ.get('FAIL_R2') == 'true':
        sys.exit(19)
    if '--if-none-match' in args:
        if path.exists():
            sys.exit(12)
    elif not path.exists() or args[args.index('--if-match') + 1] != etag():
        sys.exit(12)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(Path(args[args.index('--body') + 1]).read_bytes())
    print(json.dumps({'ETag': etag()}))
else:
    raise AssertionError(args)
''')
    aws.chmod(0o755)
    # The release job has full history, while this suite also runs in shallow
    # CI checkouts. Give the publisher its own complete, real source history.
    source = work / 'source'
    for relative in ['.github/scripts/release/publish-android-update.py',
                     '.github/scripts/release/archive-android-mapping.py',
                     'android/scripts/check-release-dex.py',
                     'android/scripts/release_mapping.py',
                     'android/scripts/upload-sentry-mapping.py',
                     'android/scripts/version-code.sh']:
        target = source / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(root / relative, target)
    subprocess.run(['git', 'init', '--initial-branch=main', str(source)],
                   check=True, capture_output=True)
    subprocess.run(['git', '-C', str(source), 'add', '.'], check=True, capture_output=True)
    subprocess.run(['git', '-C', str(source), '-c', 'user.name=Release Fixture',
                    '-c', 'user.email=release-fixture@example.com', 'commit', '-m', 'fixture'],
                   check=True, capture_output=True)
    tools = work / 'sdk/build-tools/37.0.0'
    tools.mkdir(parents=True)
    for name in ['apksigner', 'aapt2']:
        tool = tools / name
        tool.write_text('''#!/usr/bin/env python3
import os
from pathlib import Path
import sys
if Path(sys.argv[0]).name == 'aapt2':
    print("package: name='ai.okou.android' versionCode='" + os.environ['FIXTURE_VERSION_CODE'] + "' versionName='0.2.0' ")
    print("minSdkVersion:'24'")
else:
    assert sys.argv[1] == 'verify'
''')
        tool.chmod(0o755)
    env |= dict(ANDROID_HOME=str(work / 'sdk'), R2_BUCKET_NAME='fixture-static',
                R2_ACCOUNT_ID='fixture-account', FIXTURE_VERSION_CODE=subprocess.check_output(
                    ['bash', str(source / 'android/scripts/version-code.sh')], text=True).strip())
    steps = [step for step in job['steps'] if step.get('name') in {
        'Verify Android release tag', 'Publish verified Android update',
        'Publish APK on the Android Release', 'Archive Android release mapping',
        'Upload Android R8 mapping to Sentry',
    }]
    def run_publication(**overrides):
        for step in steps:
            result = subprocess.run(['bash', '-e', '-c', step['run']], cwd=source,
                                    env=env | overrides, text=True, capture_output=True)
            if result.returncode:
                break
        return result

    (work / 'uploaded').write_text('android-v0.2.0')
    result = run_publication()
    assert result.returncode != 0  # The immutable GitHub copy still refuses overwrite.
    manifest = work / 'r2/android-updates/manifest.json'
    assert manifest.exists(), f'R2 manifest was not published before the GitHub APK upload: {result.stderr}'
    data = json.loads(manifest.read_text())
    assert data['release']['version'] == '0.2.0'
    assert data['release']['minimumSdk'] == 24
    assert (work / 'r2' / data['release']['url'].removeprefix('https://static.okou.io/')).read_bytes() == apk_path.read_bytes()
    assert (work / 'uploaded').read_text() == 'android-v0.2.0'
    assert (work / 'archived-map').read_bytes() == (apk_dir / 'okou-android-0.2.0-mapping.txt.gz').read_bytes()

    shutil.rmtree(work / 'r2')
    (work / 'uploaded').unlink()
    result = run_publication(TAG_SOURCE='b' * 40)
    assert result.returncode != 0
    assert not (work / 'r2').exists(), 'Wrong release source reached R2'
    assert not (work / 'uploaded').exists()
    result = run_publication(FAIL_SENTRY_UPLOAD='true')
    assert result.returncode != 0
    assert not manifest.exists(), 'Failed Sentry upload allowed update discovery'
    assert not (work / 'uploaded').exists()
    result = run_publication(FAIL_R2='true')
    assert result.returncode != 0
    assert not manifest.exists()
    assert not (work / 'uploaded').exists()

    (work / 'archived-map').unlink()
    result = run_publication(FAIL_MAPPING_UPLOAD='true')
    assert result.returncode != 0
    assert not manifest.exists(), 'Unarchived mapping allowed update discovery'
    result = run_publication(UNKNOWN_MAPPING_UPLOAD='true')
    assert result.returncode == 0, result.stderr
    assert manifest.exists(), 'Committed mapping was not recovered by readback'
    shutil.rmtree(work / 'r2')
    (work / 'uploaded').unlink()
    (work / 'archived-map').write_bytes(b'wrong-version-mapping')
    result = run_publication()
    assert result.returncode != 0
    assert not manifest.exists(), 'A mismatched same-name mapping allowed publication'

    # Manual builds default to the website APK and can explicitly request a Play AAB.
    assert set(manual_workflow['on']) == {'workflow_dispatch'}
    formats = manual_workflow['on']['workflow_dispatch']['inputs']['format']
    assert formats['type'] == 'choice' and formats['default'] == 'apk'
    assert set(formats['options']) == {'apk', 'aab'}
    assert manual_job['env']['PACKAGE_FORMAT'] == '${{ inputs.format }}'
    assert manual_workflow['permissions'] == {'contents': 'read'}
    assert manual_job['environment'] == 'production'
    assert manual_job['permissions'] == {'contents': 'read'}
    manual_if = manual_job['if'].removeprefix('${{').removesuffix('}}').strip()
    assert manual_job['if'] == manual_workflow['jobs'][resolver_name]['if']
    for event_name, ref, expected in [
        ('workflow_dispatch', 'refs/heads/main', True),
        ('workflow_dispatch', 'refs/heads/feature', False),
        ('workflow_dispatch', 'refs/tags/android-v0.90.1', False),
        ('push', 'refs/heads/main', False),
        ('pull_request', 'refs/heads/main', False),
    ]:
        expr = (manual_if
                .replace('&&', 'and')
                .replace('github.event_name', repr(event_name))
                .replace('github.ref', repr(ref)))
        assert eval(expr, {'__builtins__': {}}, {}) is expected, (event_name, ref)

    manual_steps = manual_job['steps']
    manual_checkout = next(s for s in manual_steps if s.get('uses', '').startswith('actions/checkout@'))
    resolver_checkout, = (s for s in manual_workflow['jobs'][resolver_name]['steps']
                          if s.get('uses', '').startswith('actions/checkout@'))
    assert resolver_checkout['with']['ref'] == manual_checkout['with']['ref']
    assert manual_checkout['with'] == {
        'ref': '${{ github.sha }}',
        'persist-credentials': False,
        'fetch-depth': 1,
    }
    manual_history, = (s for s in manual_steps if s.get('name') == 'Fetch complete history for versioned builds')
    manual_meta, = (s for s in manual_steps if s.get('id') == 'build-meta')
    manual_build, = (s for s in manual_steps if 'SENTRY_DSN_ANDROID' in s.get('env', {}))
    manual_sign, = (s for s in manual_steps if 'ANDROID_RELEASE_KEYSTORE_BASE64' in s.get('env', {}))
    manual_sentry_install, = (s for s in manual_steps if s.get('name') == 'Install verified Android Sentry CLI')
    manual_sentry_upload, = (s for s in manual_steps if 'SENTRY_AUTH_TOKEN' in s.get('env', {}))
    manual_artifacts = [s for s in manual_steps if s.get('uses', '').startswith('actions/upload-artifact@')]
    assert len(manual_artifacts) == 2
    manual_package_artifact, = (s for s in manual_artifacts if s.get('id') == 'package-artifact')
    manual_mapping_artifact, = (s for s in manual_artifacts if s.get('id') == 'mapping-artifact')
    manual_summary, = (s for s in manual_steps if 'GITHUB_STEP_SUMMARY' in s.get('run', ''))

    assert (manual_steps.index(manual_checkout)
            < manual_steps.index(manual_history)
            < manual_steps.index(manual_meta)
            < manual_steps.index(manual_build)
            < manual_steps.index(manual_sign)
            < manual_steps.index(manual_sentry_install)
            < manual_steps.index(manual_sentry_upload)
            < manual_steps.index(manual_package_artifact)
            < manual_steps.index(manual_mapping_artifact)
            < manual_steps.index(manual_summary))

    assert manual_build['env']['SENTRY_DSN_ANDROID'] == publisher['env']['SENTRY_DSN_ANDROID']
    assert manual_sign['env'] == sign['env']
    assert manual_sentry_upload['env'] == {
        'SENTRY_AUTH_TOKEN': '${{ secrets.SENTRY_AUTH_TOKEN }}',
        'SENTRY_ORG': '${{ vars.SENTRY_ORG }}',
        'SENTRY_PROJECT': 'android',
    }
    pub_sentry_install, = (s for s in job['steps'] if s.get('name') == 'Install verified Android Sentry CLI')
    assert '.github/scripts/download-verified.sh' in manual_sentry_install['run']
    assert manual_sentry_install['run'].replace('set -euo pipefail\n', '').strip() == pub_sentry_install['run'].strip()
    for critical in (manual_build, manual_sign, manual_sentry_install, manual_sentry_upload,
                     manual_package_artifact, manual_mapping_artifact):
        assert not critical.get('continue-on-error', False)
    assert 'secrets.' not in json.dumps(manual_workflow.get('env', {}))
    assert 'secrets.' not in json.dumps(manual_job.get('env', {}))
    for step in manual_steps:
        if step is not manual_sign:
            assert 'secrets.ANDROID_RELEASE_' not in json.dumps(step)
        if step is not manual_sentry_upload:
            assert 'secrets.SENTRY_AUTH_TOKEN' not in json.dumps(step)

    for step, expected_name in (
        (manual_package_artifact, '${{ steps.build-meta.outputs.package }}'),
        (manual_mapping_artifact, 'okou-android-${{ steps.build-meta.outputs.version }}-mapping.txt.gz'),
    ):
        artifact_paths = [line.strip() for line in step['with']['path'].splitlines() if line.strip()]
        assert artifact_paths == ['${{ runner.temp }}/android-release/' + expected_name]
        assert not any('unsigned' in p for p in artifact_paths)
        assert step['with']['name'] == expected_name
        assert step['with']['archive'] is False
        assert step['with']['overwrite'] is True
        assert step['with']['if-no-files-found'] == 'error'
        assert step['with']['retention-days'] == 1
    assert manual_summary['env'] == {
        'PACKAGE_ARTIFACT_URL': '${{ steps.package-artifact.outputs.artifact-url }}',
        'MAPPING_ARTIFACT_URL': '${{ steps.mapping-artifact.outputs.artifact-url }}',
        'VERSION_CODE': '${{ steps.build-meta.outputs.version_code }}',
    }

    manual_serialized = json.dumps(manual_workflow)
    for forbidden in ('gh release', 'publish-android-update.py', 'archive-android-mapping.py',
                      'R2_STATIC_', 'slackapi/slack-github-action'):
        assert forbidden not in manual_serialized, f'Manual workflow must not reference {forbidden}'

    # Exercise manual unshallow + build identity + fail-closed DSN + Sentry upload + summary steps.
    with tempfile.TemporaryDirectory() as manual_temp:
        mroot = Path(manual_temp)
        morigin = mroot / 'origin'
        mcheckout = mroot / 'checkout'

        def mgit(directory, *args):
            return subprocess.check_output(['git', '-C', str(directory), *args], text=True).strip()

        morigin.mkdir()
        mgit(morigin, 'init', '-q', '--initial-branch=main')
        mgit(morigin, 'config', 'uploadpack.allowFilter', 'true')
        mgit(morigin, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.com',
             'commit', '-q', '--allow-empty', '-m', 'ancestor')
        (morigin / 'android/scripts').mkdir(parents=True)
        shutil.copyfile(root / 'android/scripts/version-code.sh', morigin / 'android/scripts/version-code.sh')
        (morigin / 'android/version.txt').write_text('0.2.0\n')
        mgit(morigin, 'add', '.')
        mgit(morigin, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.com', 'commit', '-q', '-m', 'base')
        target_sha = mgit(morigin, 'rev-parse', 'HEAD')
        mgit(morigin, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.com',
             'commit', '-q', '--allow-empty', '-m', 'later main commit')
        mgit(morigin, 'tag', 'later-tag')

        mcheckout.mkdir()
        mgit(mcheckout, 'init', '-q')
        mgit(mcheckout, 'remote', 'add', 'origin', morigin.as_uri())
        mgit(mcheckout, 'fetch', '-q', '--depth=1', '--no-tags', 'origin', target_sha)
        mgit(mcheckout, 'switch', '-q', '--detach', target_sha)
        subprocess.run(['bash', '-ec', manual_history['run']], cwd=mcheckout, check=True,
                       env=dict(os.environ, GITHUB_SHA=target_sha))
        assert mgit(mcheckout, 'rev-parse', '--is-shallow-repository') == 'false'
        assert mgit(mcheckout, 'for-each-ref', 'refs/remotes', 'refs/tags') == ''

        gh_env_file = mroot / 'github_env'
        gh_out_file = mroot / 'github_out'
        manual_env = dict(os.environ, GITHUB_SHA=target_sha, PACKAGE_FORMAT=formats['default'],
                          GITHUB_ENV=str(gh_env_file), GITHUB_OUTPUT=str(gh_out_file))
        for extension in formats['options']:
            gh_env_file.write_text('')
            gh_out_file.write_text('')
            subprocess.run(['bash', '-ec', manual_meta['run']], cwd=mcheckout, check=True,
                           env=manual_env | {'PACKAGE_FORMAT': extension})
            assert gh_env_file.read_text().splitlines() == ['ANDROID_VERSION=0.2.0']
            meta_out = dict(line.split('=', 1) for line in gh_out_file.read_text().splitlines())
            assert meta_out == {'version': '0.2.0', 'version_code': '2',
                                'package': f'okou-android-0.2.0.{extension}'}

        gh_env_file.write_text('')
        gh_out_file.write_text('')
        for invalid in [{'GITHUB_SHA': '0' * 40}, {'PACKAGE_FORMAT': 'debug'}]:
            rejected = subprocess.run(['bash', '-ec', manual_meta['run']], cwd=mcheckout,
                                      env=manual_env | invalid, text=True, capture_output=True)
            assert rejected.returncode != 0
            assert gh_env_file.read_text() == '' and gh_out_file.read_text() == ''

        (mcheckout / 'android/version.txt').write_text('invalid-version\n')
        bad_meta = subprocess.run(['bash', '-ec', manual_meta['run']], cwd=mcheckout,
                                  env=manual_env, text=True, capture_output=True)
        assert bad_meta.returncode != 0

        missing_dsn = subprocess.run(['bash', '-ec', manual_build['run']], cwd=mcheckout,
                                     env=dict(manual_env, ANDROID_VERSION='0.2.0',
                                              SENTRY_DSN_ANDROID='', RUNNER_TEMP=str(work)),
                                     text=True, capture_output=True)
        assert missing_dsn.returncode != 0
        assert 'Sentry DSN' in missing_dsn.stderr

        bad_sha_build = subprocess.run(['bash', '-ec', manual_build['run']], cwd=mcheckout,
                                       env=dict(manual_env, GITHUB_SHA='0' * 40, ANDROID_VERSION='0.2.0',
                                                SENTRY_DSN_ANDROID='https://public@example.ingest.sentry.io/1',
                                                RUNNER_TEMP=str(work)),
                                       text=True, capture_output=True)
        assert bad_sha_build.returncode != 0

    # Reuse the real upload-sentry-mapping.py + stubbed sentry-cli boundary on the manual step.
    env['PACKAGE_FORMAT'] = formats['default']
    (work / 'archived-map').write_bytes((apk_dir / 'okou-android-0.2.0-mapping.txt.gz').read_bytes())

    def run_manual_upload(**overrides):
        return subprocess.run(['bash', '-ec', manual_sentry_upload['run']], cwd=source,
                              env=env | overrides, text=True, capture_output=True)

    manual_sentry_ok = run_manual_upload()
    assert manual_sentry_ok.returncode == 0, manual_sentry_ok.stderr
    manual_sentry_fail = run_manual_upload(FAIL_SENTRY_UPLOAD='true')
    assert manual_sentry_fail.returncode != 0, manual_sentry_fail.stderr
    assert 'exit status 37' in manual_sentry_fail.stderr, manual_sentry_fail.stderr

    def check_summary(package, build_env):
        summary_file = work / 'step_summary.md'
        summary_file.write_text('')
        subprocess.run(['bash', '-ec', manual_summary['run']], check=True, env=build_env | {
            'GITHUB_SHA': 'a' * 40,
            'GITHUB_STEP_SUMMARY': str(summary_file),
            'PACKAGE_ARTIFACT_URL': 'https://github.com/okou-ai/okou/actions/runs/1/artifacts/2',
            'MAPPING_ARTIFACT_URL': 'https://github.com/okou-ai/okou/actions/runs/1/artifacts/3',
            'VERSION_CODE': '42',
        })
        summary = summary_file.read_text()
        assert hashlib.sha256(package.read_bytes()).hexdigest() in summary
        assert '0.2.0' in summary and '`42`' in summary
        assert f'[Download `{package.name}`](https://github.com/okou-ai/okou/actions/runs/1/artifacts/2)' in summary
        assert '[Download `okou-android-0.2.0-mapping.txt.gz`](https://github.com/okou-ai/okou/actions/runs/1/artifacts/3)' in summary

    check_summary(apk_path, env)

    # Route the real manual build steps to the Gradle boundary. Stop the APK
    # build there and supply Play outputs for signing with a disposable key.
    (source / '.github/scripts/artifacts').symlink_to(root / '.github/scripts/artifacts')
    (source / 'android/version.txt').write_text('0.2.0\n')
    gradlew = source / 'android/gradlew'
    gradlew.write_text('''#!/bin/bash
case "$1" in
  :app:assembleRelease) exit 31 ;;
  :app:bundlePlay) exit 0 ;;
  *) exit 32 ;;
esac
''')
    gradlew.chmod(0o755)
    build_env = env | {'GITHUB_SHA': git(source, 'rev-parse', 'HEAD'),
                       'SENTRY_DSN_ANDROID': 'https://public@example.ingest.sentry.io/1'}
    website = subprocess.run(['bash', '-ec', manual_build['run']], cwd=source, env=build_env)
    assert website.returncode == 31

    play = work / 'play'
    play.mkdir()
    play_env = build_env | {'PACKAGE_FORMAT': 'aab', 'RUNNER_TEMP': str(play)}
    outputs = source / 'android/app/build/outputs'
    play_map = outputs / 'mapping/play/mapping.txt'
    play_map.parent.mkdir(parents=True)
    play_map.write_bytes(mapping.replace(b'fixture-map', b'play-map'))
    bundle = outputs / 'bundle/play/app-play.aab'
    bundle.parent.mkdir(parents=True)
    build_dex = runpy.run_path(str(root / 'android/scripts/check-release-dex.test.py'))['build_dex']
    play_dex = build_dex([('Lai/okou/android/App;', 'run', (), 4, 10)]) + marker('dex', map_id='play-map').encode()
    with zipfile.ZipFile(bundle, 'w') as archive:
        archive.writestr('base/manifest/AndroidManifest.xml', b'manifest')
        archive.writestr('base/dex/classes.dex', play_dex)
        archive.writestr('base/assets/sentry-debug-meta.properties', f'io.sentry.ProguardUuids={map_uuid}\n')
        for abi in ['arm64-v8a', 'armeabi-v7a', 'x86_64']:
            archive.writestr(f'base/lib/{abi}/libokou_node_android.so', abi)
    subprocess.run(['bash', '-ec', manual_build['run']], cwd=source, env=play_env, check=True)
    signed = play / 'android-release/okou-android-0.2.0.aab'
    key = play / 'fixture.p12'
    store = ['-storetype', 'PKCS12', '-keystore', str(key), '-storepass:env', 'ANDROID_RELEASE_KEYSTORE_PASSWORD']
    signing = play_env | {'ANDROID_RELEASE_KEYSTORE_PASSWORD': 'test-only-pass', 'ANDROID_RELEASE_KEY_ALIAS': 'fixture'}
    subprocess.run(['keytool', '-genkeypair', *store, '-alias', 'fixture', '-keyalg', 'RSA',
                    '-validity', '2', '-dname', 'CN=Fixture'], check=True, env=signing, capture_output=True)
    signing['ANDROID_RELEASE_KEYSTORE_BASE64'] = base64.b64encode(key.read_bytes()).decode()
    bad = subprocess.run(['bash', '-ec', manual_sign['run']], cwd=source, capture_output=True,
                         env=signing | {'ANDROID_RELEASE_KEY_ALIAS': 'unknown'})
    assert bad.returncode != 0 and not signed.exists()
    subprocess.run(['bash', '-ec', manual_sign['run']], cwd=source, env=signing, check=True)
    assert not list(signed.parent.glob('android-signing.*'))
    subprocess.run(['jarsigner', '-verify', '-strict', *store, str(signed), 'fixture'],
                   env=signing, check=True, capture_output=True)
    check_summary(signed, play_env)
    (play / 'sentry-cli').symlink_to(cli)
    (play / 'archived-map').write_bytes(gzip.compress(play_map.read_bytes()))
    uploaded = run_manual_upload(**play_env)
    assert uploaded.returncode == 0, uploaded.stderr

    # Run the release steps with a push SHA different from the release target.
    # Reuse the Gradle outputs, disposable key and Sentry boundary from the manual build.
    release_env = play_env | {'ANDROID_RELEASE_SOURCE_SHA': build_env['GITHUB_SHA'],
                              'TAG_SOURCE': build_env['GITHUB_SHA'], 'GITHUB_SHA': 'b' * 40}
    play_build, = (s for s in play_steps if 'SENTRY_DSN_ANDROID' in s.get('env', {}))
    play_sign, = (s for s in play_steps if 'ANDROID_RELEASE_KEYSTORE_BASE64' in s.get('env', {}))
    play_mapping, = (s for s in play_steps if 'SENTRY_AUTH_TOKEN' in s.get('env', {}))
    assert play_sign['env'] == sign['env']
    sequence = [verify, play_build, play_sign, play_mapping, auth, play_upload]
    assert [s for s in play_steps if s in sequence] == sequence
    for overrides in [{'ANDROID_VERSION': '0.3.0'}, {'ANDROID_RELEASE_SOURCE_SHA': 'c' * 40}]:
        assert subprocess.run(['bash', '-ec', play_build['run']], cwd=source,
                              env=release_env | overrides).returncode != 0
    for step in [verify, play_build, play_sign, play_mapping]:
        step_env = signing | release_env if step is play_sign else release_env
        subprocess.run(['bash', '-ec', step['run']], cwd=source, env=step_env, check=True)

    # Stop at the Play command boundary. The publisher tests use a fake HTTP transport.
    (source / '.github/scripts/release/upload-android-play.py').write_text('''
import hashlib, sys
from pathlib import Path
print(hashlib.sha256(Path(sys.argv[1]).read_bytes()).hexdigest(), sys.argv[2])
''')
    args = subprocess.check_output(['bash', '-ec', play_upload['run']], cwd=source, env=release_env, text=True)
    release_bundle = play / 'play.aab'
    subprocess.run(['jarsigner', '-verify', '-strict', *store, str(release_bundle), 'fixture'],
                   env=signing, check=True, capture_output=True)
    assert args.split() == [hashlib.sha256(release_bundle.read_bytes()).hexdigest(), env['FIXTURE_VERSION_CODE']]

    shutil.copyfile(work / 'archived-map', signed.with_name('okou-android-0.2.0-mapping.txt.gz'))
    rejected = run_manual_upload(**play_env)
    assert rejected.returncode != 0 and 'identities do not match' in rejected.stderr

    # A class-file marker alone cannot identify the APK. All DEX markers must agree.
    for dex_files in [
        (marker('cf'),),
        (app_marker, marker('dex', map_id='other')),
        (app_marker, marker('dex', version='other')),
        (app_marker, marker('unknown')),
    ]:
        write_apk(*dex_files)
        rejected = run_manual_upload()
        assert rejected.returncode != 0 and 'identities do not match' in rejected.stderr, (dex_files, rejected.stderr)

    write_apk(app_marker)
    (apk_dir / 'okou-android-0.2.0-mapping.txt.gz').write_bytes(gzip.compress(mapping + b'corrupt'))
    rejected = run_manual_upload()
    assert rejected.returncode != 0 and 'SHA-256 hash' in rejected.stderr, rejected.stderr

print('Android release selection, publication and failure propagation: ok')
PY
python3 "$root/.github/scripts/tests/android-update-publication.test.py"
python3 "$root/.github/scripts/tests/android-play-upload.test.py"
python3 "$root/android/scripts/gradle-cache.test.py"
python3 -I -W error "$root/.github/scripts/tests/r2-cache-core.test.py"
python3 -I "$root/android/scripts/r2-ci-cache.test.py"
python3 "$root/android/scripts/release-avd.test.py"
python3 "$root/android/scripts/check-release-dex.test.py"
