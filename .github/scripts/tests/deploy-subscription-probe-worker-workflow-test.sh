#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"

bash -n "${repo_root}/.github/scripts/deploy-subscription-probe-worker.sh"

python3 - \
  "${repo_root}/.github/workflows/release-please.yml" \
  "${repo_root}/.github/workflows/turbo.yml" \
  "${repo_root}/.github/workflows/cleanup.yml" \
  "${repo_root}/.github/scripts/deploy-subscription-probe-worker.sh" << 'PY'
from hashlib import sha256
import hmac
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile

import yaml


def hkdf_sha256(ikm: bytes, info: bytes, length: int = 32) -> bytes:
    prk = hmac.new(b"\x00" * 32, ikm, sha256).digest()
    okm = hmac.new(prk, info + b"\x01", sha256).digest()
    return okm[:length]


release_path, turbo_path, cleanup_path, script_path = sys.argv[1:5]
release = yaml.safe_load(Path(release_path).read_text())
job = release["jobs"]["deploy-subscription-probe-worker-production"]

assert job["needs"] == ["release-please"], job["needs"]
assert job["environment"] == "production"
assert "container" not in job, "Docker daemon on ubuntu-latest is required for Cloudflare Containers"

condition = str(job["if"])
for fragment in (
    "always() && !cancelled()",
    "needs.release-please.result == 'success'",
    "needs.release-please.outputs.subscription_probe_worker_release_created == 'true'",
):
    assert fragment in condition, fragment

promote_api = release["jobs"]["promote-api-production"]
assert "deploy-subscription-probe-worker-production" in promote_api["needs"]

steps = job["steps"]
deploy_step = next(
    step
    for step in steps
    if step.get("name") == "Deploy Subscription Probe Worker to Cloudflare"
)
health_step = next(
    step
    for step in steps
    if step.get("name") == "Verify Subscription Probe Worker health"
)
assert steps.index(deploy_step) < steps.index(health_step)
assert (
    deploy_step["run"]
    == "bash .github/scripts/deploy-subscription-probe-worker.sh production"
)
assert "https://subscription-probe.okou.site/healthz" in health_step["run"]

turbo = yaml.safe_load(Path(turbo_path).read_text())
assert "test-subscription-probe-worker" in turbo["jobs"]
assert "deploy-subscription-probe-worker" in turbo["jobs"]
assert "test-subscription-probe-worker" in turbo["jobs"]["ci-gate-turbo"]["needs"]

cleanup = yaml.safe_load(Path(cleanup_path).read_text())
assert "cleanup-subscription-probe-worker" in cleanup["jobs"]

master_hex = "0123456789abcdef" * 4
expected_secret = hkdf_sha256(
    bytes.fromhex(master_hex), b"okou-subscription-probe-v1", 32
).hex()

with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    fake_bin = root / "bin"
    fake_bin.mkdir()
    capture_file = root / "capture.json"
    github_output = root / "github_output.txt"
    pnpm = fake_bin / "pnpm"
    pnpm.write_text(
        """#!/usr/bin/env python3
import json
import os
from pathlib import Path
import stat
import sys

args = sys.argv[1:]
result = {
    "args": args,
    "cwd": os.getcwd(),
    "master_in_env": "SECRETS_ENCRYPTION_KEY" in os.environ,
}
if "--secrets-file" in args:
    secrets_path = Path(args[args.index("--secrets-file") + 1])
    result["secrets_mode"] = oct(stat.S_IMODE(secrets_path.stat().st_mode))
    result["secrets"] = json.loads(secrets_path.read_text())
if "--config" in args:
    config_path = Path(args[args.index("--config") + 1])
    result["config"] = json.loads(config_path.read_text())
Path(os.environ["CAPTURE_FILE"]).write_text(json.dumps(result))
if "delete" in args:
    print("Not found (10007)", file=sys.stderr)
    sys.exit(1)
print("Published https://okou-subscription-probe-pr-42.okou.workers.dev")
"""
    )
    pnpm.chmod(0o755)

    base_env = {
        **os.environ,
        "PATH": f"{fake_bin}:{os.environ['PATH']}",
        "CAPTURE_FILE": str(capture_file),
        "GITHUB_OUTPUT": str(github_output),
        "CLOUDFLARE_API_TOKEN": "cf-test-token",
        "CLOUDFLARE_ACCOUNT_ID": "cf-account-id",
        "SECRETS_ENCRYPTION_KEY": master_hex,
    }

    subprocess.run(
        ["bash", script_path, "production"],
        env=base_env,
        check=True,
    )
    prod_capture = json.loads(capture_file.read_text())
    assert prod_capture["master_in_env"] is False
    assert prod_capture["secrets_mode"] == "0o600"
    assert prod_capture["secrets"] == {
        "SUBSCRIPTION_PROBE_SECRET": expected_secret
    }
    assert "--env" in prod_capture["args"] and "production" in prod_capture["args"]
    assert "worker-url=https://subscription-probe.okou.site" in github_output.read_text()

    github_output.write_text("")
    subprocess.run(
        ["bash", script_path, "preview", "pr-42"],
        env=base_env,
        check=True,
    )
    preview_capture = json.loads(capture_file.read_text())
    assert preview_capture["config"]["name"] == "okou-subscription-probe-pr-42"
    assert preview_capture["config"]["containers"][0]["max_instances"] == 2
    assert (
        "worker-url=https://okou-subscription-probe-pr-42.okou.workers.dev"
        in github_output.read_text()
    )

    subprocess.run(
        ["bash", script_path, "cleanup", "pr-42"],
        env=base_env,
        check=True,
    )
    cleanup_capture = json.loads(capture_file.read_text())
    assert "delete" in cleanup_capture["args"]
    assert "okou-subscription-probe-pr-42" in cleanup_capture["args"]

print("deploy-subscription-probe-worker-workflow-test: PASS")
PY
