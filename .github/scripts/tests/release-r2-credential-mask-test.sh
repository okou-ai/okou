#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../../.."
# Use the workflow commands and real OpenSSL. Only GitHub's expression bindings
# and the remote storage endpoint are fixtures.
python3 - <<'PY'
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

access = "fixture-r2-access-key"
secret = "fixture-r2-secret-key"
passphrase = "fixture-passphrase"
repo = {
    'vars.R2_ACCOUNT_ID': '1' * 32,
    'vars.R2_USER_STORAGES_BUCKET_NAME': 'dependencies-dev',
    'secrets.R2_ACCESS_KEY_ID': access,
    'secrets.R2_SECRET_ACCESS_KEY': secret,
    'secrets.GRAFANA_CLOUD_API_KEY': passphrase,
}
resolver = 'resolve-r2-cache-credentials'


def jobs(file):
    return json.loads(subprocess.check_output(
        ['yq', '-o=json', '.jobs', f'.github/workflows/{file}.yml'], text=True))


def run(step, values, tmp, *, export=False, fail=False):
    output = tmp / 'output'
    env_file = tmp / 'env'
    transcript = env_file if export else tmp / 'log'
    for f in (output, env_file, transcript):
        f.write_text('')
    env = dict(PATH=f"{tmp}:{os.environ['PATH']}", GITHUB_ENV=str(env_file),
               GITHUB_OUTPUT=str(output), RUNNER_OS='Linux', RUNNER_ARCH='X64',
               GRADLE_USER_HOME=str(tmp), TRANSCRIPT=str(transcript))
    for key, expression in step['env'].items():
        env[key] = 'fixture' if key == 'GRADLE_INPUTS' else values[expression[4:-3]]
    with transcript.open('a') as log:
        result = subprocess.run(['bash', '-ec', step['run']], env=env, stdout=log,
                                stderr=subprocess.PIPE, text=True)
    assert (result.returncode != 0) == fail, result.stderr
    if not export or fail:
        assert not env_file.read_text()
    for value in (access, secret, passphrase):
        assert value not in output.read_text() + result.stderr
    return transcript.read_text().splitlines(), dict(
        line.split('=', 1) for line in output.read_text().splitlines())


def resolve(definition, tmp):
    job = definition[resolver]
    assert 'environment' not in job and job['permissions'] == {'contents': 'read'}
    producer, = (s for s in job['steps'] if s.get('id') == 'resolve')
    for override in ({'vars.R2_USER_STORAGES_BUCKET_NAME': 'dependencies-prod'},
                     {'secrets.R2_SECRET_ACCESS_KEY': ''}):
        assert run(producer, repo | override, tmp, fail=True) == ([], {})
    lines, outputs = run(producer, repo, tmp)
    assert not lines
    values = {key: 'production-override' for key in repo}
    values['vars.R2_USER_STORAGES_BUCKET_NAME'] = 'dependencies-prod'
    values['secrets.GRAFANA_CLOUD_API_KEY'] = passphrase
    for key, binding in job['outputs'].items():
        assert binding == '${{ steps.resolve.outputs.' + key + ' }}'
        values[f'needs.{resolver}.outputs.{key}'] = outputs[key]
    return values


with tempfile.TemporaryDirectory() as directory:
    tmp = Path(directory)
    release = jobs('release-please')
    manual = jobs('android-release-apk')
    masks = [f'::add-mask::{access}', f'::add-mask::{secret}']
    runner, = (s for s in release['build-runner-production']['steps']
               if 'ENCRYPTED_ACCESS_KEY_ID' in s.get('env', {}))
    values = resolve(release, tmp)
    # Join mask commands and environment-file writes in one transcript.
    lines, _ = run(runner, values, tmp, export=True)
    assert lines == masks + [f'R2_ACCESS_KEY_ID={access}', f'R2_SECRET_ACCESS_KEY={secret}']

    # Both decrypted values must be nonempty before any export.
    empty = subprocess.check_output(
        ['openssl', 'enc', '-aes-128-cbc', '-pbkdf2', '-pass', 'env:PASSPHRASE', '-a', '-A'],
        env={'PASSPHRASE': passphrase}, input='', text=True)
    for key in ('r2-access-key-id', 'r2-secret-access-key'):
        invalid = values | {f'needs.{resolver}.outputs.{key}': empty}
        run(runner, invalid, tmp, export=True, fail=True)

    # The Android restore must see masked development keys without publishing
    # them to later signing steps. The storage fixture observes the mask order.
    aws = tmp / 'aws'
    aws.write_text("""#!/usr/bin/env python3
import os, pathlib, sys
assert sys.argv[2] == 'get-object'
assert sys.argv[sys.argv.index('--bucket') + 1] == 'dependencies-dev'
assert sys.argv[sys.argv.index('--endpoint-url') + 1] == 'https://' + '1' * 32 + '.r2.cloudflarestorage.com'
assert os.environ['AWS_ACCESS_KEY_ID'] == 'fixture-r2-access-key'
assert os.environ['AWS_SECRET_ACCESS_KEY'] == 'fixture-r2-secret-key'
assert not {'PASSPHRASE', 'ENCRYPTED_ACCESS_KEY_ID', 'ENCRYPTED_SECRET_ACCESS_KEY'} & os.environ.keys()
assert pathlib.Path(os.environ['TRANSCRIPT']).read_text().splitlines() == [
    '::add-mask::fixture-r2-access-key', '::add-mask::fixture-r2-secret-key']
sys.exit('An error occurred (NoSuchKey) when calling the GetObject operation')
""")
    aws.chmod(0o755)
    for definition, job in [(release, 'publish-android'), (release, 'publish-android-play'),
                            (manual, 'build-release-apk')]:
        restore, = (s for s in definition[job]['steps'] if s.get('id') == 'gradle-r2')
        bindings = resolve(definition, tmp)
        lines, outputs = run(restore, bindings, tmp)
        assert lines[:len(masks)] == masks and len(lines) == len(masks) + 1
        assert re.fullmatch(r'Android dependencies: no R2 seed \(transfer_ms=\d+ total_ms=\d+\)', lines[-1]), lines[-1]
        for sensitive in ('dependencies-dev', '1' * 32, 'r2.cloudflarestorage.com', 'android-gradle-dependencies'):
            assert sensitive not in lines[-1]
        assert outputs == {'refresh': 'true', 'inputs': 'fixture'}
        run(restore, bindings | {'secrets.GRAFANA_CLOUD_API_KEY': ''}, tmp, fail=True)
PY

echo "release-r2-credential-mask-test: ok"
