#!/usr/bin/env bash
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
command -v zstd >/dev/null || {
  echo "install-subscription-usage-clis-test error: zstd is required" >&2
  exit 1
}

python3 - "$repo_root" <<'PY'
import io
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile

root = Path(sys.argv[1])
script = root / '.github/scripts/checks/install-subscription-usage-clis.sh'
real_template = root / 'crates/runner/scripts/build-template.sh'

def write_exec(path: Path, content: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content)
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

def parse_kv(path: Path):
    if not path.exists():
        return {}
    out = {}
    for line in path.read_text().splitlines():
        if '=' in line:
            k, v = line.split('=', 1)
            out[k] = v
    return out

def build_zst_archive(entries, out_path: Path):
    raw_tar = out_path.with_suffix('.tar')
    with tarfile.open(raw_tar, 'w') as tf:
        for kind, name, payload in entries:
            ti = tarfile.TarInfo(name)
            if kind == 'dir':
                ti.type = tarfile.DIRTYPE
                ti.mode = 0o755
                tf.addfile(ti)
            elif kind == 'file':
                ti.type = tarfile.REGTYPE
                ti.mode = 0o755
                data = payload.encode() if isinstance(payload, str) else payload
                ti.size = len(data)
                tf.addfile(ti, io.BytesIO(data))
            elif kind == 'sym':
                ti.type = tarfile.SYMTYPE
                ti.linkname = payload
                tf.addfile(ti)
            elif kind == 'lnk':
                ti.type = tarfile.LNKTYPE
                ti.linkname = payload
                tf.addfile(ti)
    subprocess.run(['zstd', '-q', '-f', str(raw_tar), '-o', str(out_path)], check=True)
    raw_tar.unlink()

with tempfile.TemporaryDirectory() as tmp:
    base = Path(tmp)
    bin_dir = base / 'bin'
    bin_dir.mkdir()
    r2_dir = base / 'r2'
    r2_dir.mkdir()
    template = base / 'build-template.sh'
    shutil.copyfile(real_template, template)

    # Parse expected pinned versions from the real build-template.sh.
    template_text = template.read_text()
    def extract_var(name):
        for line in template_text.splitlines():
            if line.startswith(f'{name}="'):
                return line.split('"', 2)[1]
        raise AssertionError(f'missing {name}')

    claude_ver = extract_var('CLAUDE_CODE_VERSION')
    codex_ver = extract_var('CODEX_CLI_VERSION')
    agy_ver = extract_var('AGY_VERSION')
    agy_build = extract_var('AGY_BUILD')
    arch = subprocess.check_output(['dpkg', '--print-architecture'], text=True).strip()

    # Extract arch-specific Antigravity SHA-512 digest scoped to the AGY block.
    agy_digest = None
    in_agy = False
    in_arch = False
    for line in template_text.splitlines():
        s = line.strip()
        if 'env AGY_VERSION=' in line:
            in_agy = True
            in_arch = False
            continue
        if in_agy and (s == 'esac' or s.startswith('esac ')):
            in_agy = False
            in_arch = False
            continue
        if in_agy and s.startswith(f'{arch})'):
            in_arch = True
        if in_agy and in_arch and s.startswith('digest='):
            agy_digest = s.removeprefix('digest=')
            break
        if in_agy and in_arch and ';;' in s:
            in_arch = False
    assert agy_digest and len(agy_digest) == 128, f'missing SHA-512 digest for {arch}'
    expected_stamp = (
        f'arch={arch};claude={claude_ver};codex={codex_ver};'
        f'agy={agy_ver}-{agy_build};agy_sha512={agy_digest}'
    )

    # Local fake AWS CLI backed by a temp directory.
    write_exec(bin_dir / 'aws', f'''#!/usr/bin/env python3
import json, os, shutil, sys
from pathlib import Path

root = Path({str(r2_dir)!r})
args = sys.argv[1:]
def option(name):
    return args[args.index(name) + 1]

def reject(code):
    print(json.dumps({{'Error': {{'Code': code}}}}), file=sys.stderr)
    sys.exit(254)

path = root / option('--bucket') / option('--key')
if args[:2] == ['s3api', 'get-object']:
    if os.environ.get('FAKE_R2_ERROR') == '1':
        reject('InternalError')
    if not path.is_file():
        reject('NoSuchKey')
    data = path.read_bytes()
    last = int(option('--range').removeprefix('bytes=0-'))
    Path(args[-1]).write_bytes(data[:last + 1])
    print(json.dumps({{'ContentLength': len(data)}}))
elif args[:2] == ['s3api', 'put-object']:
    if os.environ.get('FAKE_R2_ERROR') == '1':
        reject('InternalError')
    if option('--if-none-match') == '*' and path.exists():
        reject('PreconditionFailed')
    path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(option('--body'), path)
    print(json.dumps({{'ETag': '"fake"'}}))
else:
    sys.exit(2)
''')

    def make_valid_install(target_dir: Path, stamp: str = expected_stamp, env_leak_log: Path | None = None):
        if target_dir.exists():
            shutil.rmtree(target_dir)
        (target_dir / 'bin').mkdir(parents=True)
        (target_dir / 'codex-npm/node_modules/.bin').mkdir(parents=True)
        (target_dir / 'codex-npm/node_modules/@openai/codex/bin').mkdir(parents=True)

        leak_check = ''
        if env_leak_log is not None:
            leak_check = (
                f'if [ -n "${{AWS_ACCESS_KEY_ID:-}}${{AWS_SECRET_ACCESS_KEY:-}}${{R2_ACCOUNT_ID:-}}${{R2_BUCKET_NAME:-}}" ]; then '
                f'echo LEAK >> {str(env_leak_log)!r}; exit 99; fi\n'
            )

        write_exec(target_dir / 'bin/claude', f'#!/usr/bin/env bash\n{leak_check}echo "{claude_ver} (Claude Code)"\n')
        write_exec(target_dir / 'bin/agy', f'#!/usr/bin/env bash\n{leak_check}echo "{agy_ver}"\n')
        write_exec(
            target_dir / 'codex-npm/node_modules/@openai/codex/bin/codex.js',
            f'#!/usr/bin/env bash\n{leak_check}echo "codex-cli {codex_ver}"\n',
        )
        (target_dir / 'codex-npm/node_modules/.bin/codex').symlink_to('../@openai/codex/bin/codex.js')
        (target_dir / 'bin/codex').symlink_to('../codex-npm/node_modules/.bin/codex')
        (target_dir / '.installed-stamp').write_text(stamp + '\n')

    def run_cmd(subcmd, install_dir, **extra_env):
        gh_out = base / f'gh_out_{subcmd}.txt'
        if gh_out.exists():
            gh_out.unlink()
        env = dict(os.environ)
        env['PATH'] = f"{bin_dir}:{env['PATH']}"
        env.update({
            'RUNNER_TEMP': str(base / 'runner_temp'),
            'SUBSCRIPTION_USAGE_CLI_BUILD_TEMPLATE': str(template),
            'R2_ACCOUNT_ID': 'acct123',
            'R2_BUCKET_NAME': 'ci-cache-bucket',
            'AWS_ACCESS_KEY_ID': 'ak-secret-test',
            'AWS_SECRET_ACCESS_KEY': 'sk-secret-test',
            'GITHUB_OUTPUT': str(gh_out),
        })
        for k, v in extra_env.items():
            if v is None:
                env.pop(k, None)
            else:
                env[k] = str(v)
        res = subprocess.run(
            ['bash', str(script), subcmd, str(install_dir)],
            cwd=root,
            env=env,
            text=True,
            capture_output=True,
        )
        return res, parse_kv(gh_out)

    # 1. Invalid arguments and unsafe install directories fail with exit 2.
    for bad_args in (['bogus', str(base / 'x')], ['restore', '/'], ['restore', '..'], ['restore', '.']):
        res = subprocess.run(['bash', str(script), *bad_args], cwd=root, text=True, capture_output=True)
        assert res.returncode == 2, (bad_args, res.returncode, res.stderr)

    # 2. Missing R2 credentials fail safe on restore and publish.
    res, out = run_cmd('restore', base / 'install-no-creds', AWS_ACCESS_KEY_ID=None)
    assert res.returncode == 0, res.stderr
    assert out['cache-hit'] == 'false' and out['cache-status'] == 'unavailable', out

    res, out = run_cmd('publish', base / 'install-no-creds', AWS_SECRET_ACCESS_KEY=None)
    assert res.returncode == 0, res.stderr
    assert out['cache-status'] == 'unavailable', out

    # 3. Cold R2 miss fails safe with cache-hit=false, cache-status=miss.
    res, out = run_cmd('restore', base / 'install-miss')
    assert res.returncode == 0, res.stderr
    assert out['cache-hit'] == 'false' and out['cache-status'] == 'miss', out
    cache_key = out['cache-key']
    assert cache_key.startswith(f'subscription-usage-clis/v1/{arch}/') and cache_key.endswith('.tar.zst'), cache_key

    # 4. Publish valid install (with chained relative symlinks), verify credential scrubbing, then restore hit.
    src_install = base / 'src-install'
    leak_log = base / 'env-leak.log'
    make_valid_install(src_install, env_leak_log=leak_log)
    res, out = run_cmd('publish', src_install)
    assert res.returncode == 0, res.stderr
    assert out['cache-status'] == 'published', out
    assert not leak_log.exists(), 'R2 credentials leaked to CLI during publish verification'

    restored_install = base / 'restored-install'
    res, out = run_cmd('restore', restored_install)
    assert res.returncode == 0, res.stderr
    assert out['cache-hit'] == 'true' and out['cache-status'] == 'hit', out
    assert (restored_install / 'bin/codex').is_symlink()
    assert not leak_log.exists(), 'R2 credentials leaked to CLI during restore verification'

    # Re-restoring an already valid install hits locally without touching R2.
    res, out = run_cmd('restore', restored_install, FAKE_R2_ERROR='1')
    assert res.returncode == 0, res.stderr
    assert out['cache-hit'] == 'true' and out['cache-status'] == 'local-hit', out

    # 5. Concurrent duplicate publish gets PreconditionFailed and exits 0 with already-exists.
    r2_obj = r2_dir / 'ci-cache-bucket' / cache_key
    original_bytes = r2_obj.read_bytes()
    res, out = run_cmd('publish', src_install)
    assert res.returncode == 0, res.stderr
    assert out['cache-status'] == 'already-exists', out
    assert r2_obj.read_bytes() == original_bytes

    # 6. Unrelated edits to build-template.sh keep the exact same cache key; bumping a version changes it.
    unrelated_template = base / 'build-template-unrelated.sh'
    unrelated_template.write_text(template_text + '\n# unrelated comment\n')
    res, out = run_cmd('restore', base / 'install-unrelated', SUBSCRIPTION_USAGE_CLI_BUILD_TEMPLATE=unrelated_template)
    assert res.returncode == 0, res.stderr
    assert out['cache-key'] == cache_key and out['cache-hit'] == 'true', out

    bumped_template = base / 'build-template-bumped.sh'
    bumped_template.write_text(
        template_text.replace(f'CODEX_CLI_VERSION="{codex_ver}"', 'CODEX_CLI_VERSION="99.99.99"', 1)
    )
    res, out = run_cmd('restore', base / 'install-bumped', SUBSCRIPTION_USAGE_CLI_BUILD_TEMPLATE=bumped_template)
    assert res.returncode == 0, res.stderr
    assert out['cache-key'] != cache_key and out['cache-hit'] == 'false' and out['cache-status'] == 'miss', out

    # Other tool blocks with identical arch/digest syntax before AGY must not shadow AGY's digest.
    decoy_block = (
        '  sudo chroot "$ROOTFS_DIR" env DECOY_VERSION="1.0.0" bash -c \'\n'
        '    case "$(dpkg --print-architecture)" in\n'
        '      amd64)\n'
        '        asset=decoy_linux_amd64\n'
        f'        digest={"a" * 128}\n'
        '        ;;\n'
        '      arm64)\n'
        '        asset=decoy_linux_arm64\n'
        f'        digest={"b" * 128}\n'
        '        ;;\n'
        '    esac\n'
        '  \'\n'
    )
    agy_marker = '  sudo chroot "$ROOTFS_DIR" env AGY_VERSION='
    assert agy_marker in template_text
    decoy_template = base / 'build-template-decoy.sh'
    decoy_template.write_text(template_text.replace(agy_marker, decoy_block + agy_marker, 1))
    res, out = run_cmd('restore', base / 'install-decoy', SUBSCRIPTION_USAGE_CLI_BUILD_TEMPLATE=decoy_template)
    assert res.returncode == 0, res.stderr
    assert out['cache-key'] == cache_key and out['cache-hit'] == 'true', out

    bad_agy_digest_template = base / 'build-template-bad-agy-digest.sh'
    bad_agy_digest_template.write_text(
        decoy_template.read_text().replace(f'digest={agy_digest}', f'digest={"c" * 64}', 1)
    )
    res, _ = run_cmd(
        'restore',
        base / 'install-bad-agy-digest',
        SUBSCRIPTION_USAGE_CLI_BUILD_TEMPLATE=bad_agy_digest_template,
    )
    assert res.returncode == 1, (res.returncode, res.stderr)

    # 7. Size limit rejects oversized cached archive cleanly without leaving partial install dir.
    res, out = run_cmd('restore', base / 'install-oversized', SUBSCRIPTION_USAGE_CLI_MAX_ARCHIVE_BYTES='16')
    assert res.returncode == 0, res.stderr
    assert out['cache-hit'] == 'false' and out['cache-status'] == 'size-exceeded', out
    assert not (base / 'install-oversized').exists()

    # 8. Unsafe archives (corrupt zstd, path traversal, escaping symlink, out-of-order symlink chain, hardlink) are rejected.
    bad_dir = base / 'install-bad'
    r2_obj.write_bytes(b'not-zstd-data')
    res, out = run_cmd('restore', bad_dir)
    assert res.returncode == 0 and out['cache-hit'] == 'false' and out['cache-status'] == 'unsafe-archive', (res.stderr, out)
    assert not bad_dir.exists()

    unsafe_archives = [
        [('file', '../escape.txt', 'pwn')],
        [('dir', 'bin', None), ('sym', 'bin/evil', '../../etc/passwd')],
        [('dir', 'bin', None), ('sym', 'bin/evil', '/etc/passwd')],
        # Out-of-order chained symlink escape: x/up2 -> up/.. created before x/up -> ..
        [('dir', 'x', None), ('sym', 'x/up2', 'up/..'), ('sym', 'x/up', '..')],
        [('file', 'a.txt', 'x'), ('lnk', 'b.txt', 'a.txt')],
    ]
    for entries in unsafe_archives:
        build_zst_archive(entries, r2_obj)
        res, out = run_cmd('restore', bad_dir)
        assert res.returncode == 0, res.stderr
        assert out['cache-hit'] == 'false' and out['cache-status'] == 'unsafe-archive', (entries, out)
        assert not bad_dir.exists()

    # 9. Valid archive layout with symlinked .installed-stamp or wrong CLI version fails verification safely.
    build_zst_archive([
        ('dir', 'bin', None),
        ('file', 'real-stamp', expected_stamp + '\n'),
        ('sym', '.installed-stamp', 'real-stamp'),
        ('file', 'bin/claude', f'#!/usr/bin/env bash\necho "{claude_ver}"\n'),
        ('file', 'bin/agy', f'#!/usr/bin/env bash\necho "{agy_ver}"\n'),
        ('file', 'bin/codex', f'#!/usr/bin/env bash\necho "codex-cli {codex_ver}"\n'),
    ], r2_obj)
    res, out = run_cmd('restore', bad_dir)
    assert res.returncode == 0 and out['cache-hit'] == 'false' and out['cache-status'] == 'verification-failed', out
    assert not bad_dir.exists()

    # 10. Transient R2 server errors fail safe on both restore and publish.
    res, out = run_cmd('restore', base / 'install-r2-err', FAKE_R2_ERROR='1')
    assert res.returncode == 0 and out['cache-hit'] == 'false' and out['cache-status'] == 'download-failed', out

    res, out = run_cmd('publish', src_install, FAKE_R2_ERROR='1')
    assert res.returncode == 0 and out['cache-status'] == 'upload-failed', out

print('install-subscription-usage-clis-test: ok')
PY
