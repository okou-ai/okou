#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
export REPO_ROOT
TEST_ROOT=$(mktemp -d)
trap 'rm -rf "$TEST_ROOT"' EXIT
yq -o=json '.' "${REPO_ROOT}/.github/actions/setup-r2-sccache/action.yml" > "${TEST_ROOT}/action.json"

# Execute the actual composite shell steps; mock only the external native process.
# No storage connection or real credential is used.
python3 - "$TEST_ROOT" <<'PY'
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

root = Path(sys.argv[1])
action = json.loads((root / "action.json").read_text())
inputs = {
    "architecture": "arm64",
    "r2-access-key-id": "fixture-access",
    "r2-secret-access-key": "fixture-secret",
    "r2-account-id": "0123456789abcdef0123456789abcdef",
    "r2-bucket-name": "fixture-bucket",
    "seed-family": "",
}
steps = action["runs"]["steps"]
assert all(s["shell"] == "bash" and not s.get("continue-on-error", False) for s in steps)
assert action["outputs"]["started"]["value"] == "${{ steps.configure.outputs.started }}"
bash = shutil.which("bash")
assert bash
action_dir = Path(os.environ["REPO_ROOT"]) / ".github/actions/setup-r2-sccache"
fixture = root / "bin"
fixture.mkdir()
program = fixture / "sccache"
program.write_text(r'''#!/usr/bin/env bash
set -euo pipefail
if [ "$#" = 1 ] && [ "$1" = --stop-server ]; then
  exit 0
fi
if [ "$#" = 1 ] && [ "$1" = --show-stats ]; then
  echo "Compile requests 10"
  exit 0
fi
if [ "$#" = 2 ] && [ "$1" = --show-stats ] && [ "$2" = --stats-format=json ]; then
  echo '{"stats":{}}'
  exit 0
fi
[ "$#" = 1 ] && [ "$1" = --start-server ]
if [ "${EXPECTED_PROXY_MODE:-0}" = 1 ]; then
  [ -z "${AWS_ACCESS_KEY_ID:-}" ]
  [ -z "${AWS_SECRET_ACCESS_KEY:-}" ]
  [ "$SCCACHE_S3_NO_CREDENTIALS" = true ]
  [ "$SCCACHE_S3_USE_SSL" = false ]
  [ "$SCCACHE_SKIP_CACHE_CHECK" = true ]
  [[ "$SCCACHE_ENDPOINT" =~ ^http://127\.0\.0\.1:[0-9]+$ ]]
  [[ "$SCCACHE_BUCKET" =~ ^[a-f0-9]{32}$ ]]
else
  [ "$AWS_ACCESS_KEY_ID" = fixture-access ]
  [ "$AWS_SECRET_ACCESS_KEY" = fixture-secret ]
  [ "$SCCACHE_BUCKET" = fixture-bucket ]
  [ "$SCCACHE_ENDPOINT" = https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com ]
fi
[ "$SCCACHE_REGION" = auto ]
[ "$SCCACHE_S3_KEY_PREFIX" = "$EXPECTED_PREFIX" ]
[ "$SCCACHE_GHA_ENABLED" = false ]
[ "$SCCACHE_IDLE_TIMEOUT" = 0 ]
grep -qx 'server_startup_timeout_ms = 60000' "$SCCACHE_CONF"
[ "$FIXTURE_MODE" != failed-start ] || exit 23
touch "$SERVER_STARTED"
''')
program.chmod(0o755)


def run_case(label, architecture="arm64", overrides=None, mode="valid", export_failure=False):
    directory = root / label
    directory.mkdir()
    env_file = directory / "github-env"
    output = directory / "github-output"
    output.write_text("")
    if export_failure:
        env_file.mkdir()
    else:
        env_file.write_text("")
    values = {**inputs, "architecture": architecture, **(overrides or {})}
    proxy_mode = bool(values.get("seed-family"))
    env = {
        "PATH": str(fixture) + os.pathsep + os.environ["PATH"],
        "RUNNER_TEMP": str(directory),
        "GITHUB_ACTION_PATH": str(action_dir),
        "GITHUB_ENV": str(env_file),
        "GITHUB_OUTPUT": str(output),
        "FIXTURE_MODE": mode,
        "EXPECTED_PROXY_MODE": "1" if proxy_mode else "0",
        "SERVER_STARTED": str(directory / "started"),
        "EXPECTED_PREFIX": f"runner-sccache/{architecture}/",
    }
    if mode == "missing-binary":
        empty = directory / "empty-bin"
        empty.mkdir()
        env["PATH"] = str(empty)
    transcript = ""
    for step in steps:
        rendered = {}
        for key, value in step.get("env", {}).items():
            match = re.fullmatch(r"\$\{\{ inputs\.([a-z0-9-]+) \}\}", value)
            rendered[key] = values[match[1]] if match else value
        result = subprocess.run([bash, "-e", "-o", "pipefail", "-c", step["run"]],
                                env={**env, **rendered}, text=True, capture_output=True)
        transcript += result.stdout + result.stderr
        if result.returncode:
            break
    assert "fixture-access" not in transcript and "fixture-secret" not in transcript, label
    return result, directory, env_file, output


for architecture in ["arm64", "x86_64", "macos-arm64"]:
    result, directory, env_file, output = run_case(architecture, architecture)
    assert result.returncode == 0, result.stderr
    assert (directory / "started").exists()
    assert not (directory / "r2-sccache-proxy.json").exists()
    assert output.read_text() == "started=true\n"
    assert env_file.read_text().splitlines() == [
        "CARGO_INCREMENTAL=0", f"SCCACHE_CONF={directory}/sccache.toml", "RUSTC_WRAPPER=sccache",
    ]

# Proxy mode starts loopback proxy, strips R2 credentials from sccache, and tears down cleanly via report-sccache-stats.sh.
result, directory, env_file, output = run_case(
    "proxy-valid", architecture="x86_64", overrides={"seed-family": "check"}
)
assert result.returncode == 0, result.stderr
assert (directory / "started").exists()
control_file = directory / "r2-sccache-proxy.json"
assert control_file.is_file()
assert output.read_text() == "started=true\n"
summary_file = directory / "step-summary.md"
summary_file.write_text("")
rep = subprocess.run(
    [bash, str(Path(os.environ["REPO_ROOT"]) / ".github/scripts/report-sccache-stats.sh")],
    env={
        "PATH": str(fixture) + os.pathsep + os.environ["PATH"],
        "RUNNER_TEMP": str(directory),
        "GITHUB_STEP_SUMMARY": str(summary_file),
    },
    text=True,
    capture_output=True,
    check=True,
)
assert not control_file.exists()
assert "R2 sccache L1 seed proxy:" in rep.stdout
assert "R2 sccache L1 seed proxy:" in summary_file.read_text()

# Proxy mode failure and export-failure must stop the proxy and remove its control file.
for label, kwargs in [
    ("proxy-failed-start", {"mode": "failed-start"}),
    ("proxy-export-failure", {"export_failure": True}),
]:
    res, directory, _, output = run_case(
        label, architecture="x86_64", overrides={"seed-family": "check"}, **kwargs
    )
    assert res.returncode != 0, label
    assert output.read_text() == "", label
    assert not (directory / "r2-sccache-proxy.json").exists(), label

# Unsupported seed-family fails cleanly without starting sccache.
res, directory, env_file, output = run_case(
    "proxy-bad-family", architecture="x86_64", overrides={"seed-family": "unknown"}
)
assert res.returncode != 0 and not (directory / "started").exists()
assert env_file.read_text() == "" and output.read_text() == ""

for mode in ["missing-binary", "failed-start"]:
    result, directory, env_file, output = run_case(mode, mode=mode)
    assert result.returncode != 0, mode
    assert not (directory / "started").exists(), mode
    assert env_file.read_text() == "" and output.read_text() == "", mode

for key in [k for k in inputs if k != "seed-family"]:
    result, directory, env_file, output = run_case("missing-" + key, overrides={key: ""})
    assert result.returncode != 0, key
    assert not (directory / "started").exists(), key
    assert env_file.read_text() == "" and output.read_text() == "", key

result, directory, env_file, output = run_case("unsupported", architecture="ppc64")
assert result.returncode != 0 and not (directory / "started").exists()
assert env_file.read_text() == "" and output.read_text() == ""

# Startup alone must not authorize reporting when compiler exports could not be written.
result, directory, _, output = run_case("export-failure", export_failure=True)
assert result.returncode != 0 and (directory / "started").exists()
assert output.read_text() == ""
PY

python3 -I -W error "${REPO_ROOT}/.github/scripts/tests/r2-cache-core.test.py"
python3 -I -W error "${REPO_ROOT}/.github/actions/setup-r2-sccache/r2-sccache-proxy.test.py"

echo "setup-r2-sccache-test: ok"
