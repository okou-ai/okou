#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"

bash -n "${repo_root}/.github/scripts/deploy-pipe-worker.sh"
bash -n "${repo_root}/.github/scripts/build-iroh-relay-image.sh"

python3 - \
  "${repo_root}/.github/workflows/release-please.yml" \
  "${repo_root}/.github/scripts/deploy-pipe-worker.sh" << 'PY'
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


release_path, script_path = sys.argv[1], sys.argv[2]
turbo = yaml.safe_load(Path(release_path).with_name("turbo.yml").read_text())
api = turbo["jobs"]["deploy-api"]
preview_steps = api["steps"]
preview = next(step for step in preview_steps if step.get("name") == "Deploy preview pipe Worker")
validate = next(step for step in preview_steps if step.get("name") == "Validate API runtime environment")
assert preview_steps.index(preview) < preview_steps.index(validate)
assert preview["env"]["API_ENV_FILE"] == validate["env"]["API_ENV_FILE"]
assert preview["env"]["JOB_REF"] == "${{ needs.prepare.outputs.job-ref }}"
assert preview["env"]["IROH_RELAY_IMAGE_URI"] == "${{ needs.build-iroh-relay-image.outputs.image-uri }}"
assert preview["env"]["SECRETS_ENCRYPTION_KEY"] == "${{ secrets.SECRETS_ENCRYPTION_KEY }}"
assert preview["run"] == "bash .github/scripts/deploy-pipe-worker.sh preview"
assert "build-iroh-relay-image" in api["needs"]
build_img = turbo["jobs"]["build-iroh-relay-image"]
assert "container" not in build_img
assert build_img["runs-on"] == "ubuntu-latest"
push_step = next(
    step for step in build_img["steps"] if step.get("name") == "Build and push iroh-relay Container image"
)
assert push_step["run"] == "bash .github/scripts/build-iroh-relay-image.sh"

release = yaml.safe_load(Path(release_path).read_text())
job = release["jobs"]["deploy-pipe-worker-production"]

assert job["needs"] == [
    "release-please",
    "promote-api-production",
    "promote-runner-production",
], job["needs"]
assert job["environment"] == "production"
assert "container" not in job
assert "continue-on-error" not in job
assert job["concurrency"] == {
    "group": "deploy-pipe-worker-production",
    "cancel-in-progress": False,
}

condition = str(job["if"])
for fragment in (
    "always() && !cancelled()",
    "needs.release-please.result == 'success'",
    "needs.release-please.outputs.pipe_worker_release_created == 'true'",
    "needs.promote-api-production.result == 'success'",
    "needs.promote-runner-production.result == 'success'",
    "needs.release-please.outputs.runner_rs_release_created != 'true'",
    "needs.promote-runner-production.result == 'skipped'",
):
    assert fragment in condition, fragment

steps = job["steps"]
deploy_step = next(
    step for step in steps if step.get("name") == "Deploy Pipe Worker to Cloudflare"
)
health_step = next(
    step for step in steps if step.get("name") == "Verify Pipe Worker health"
)
assert steps.index(deploy_step) < steps.index(health_step)
assert deploy_step["run"] == "bash .github/scripts/deploy-pipe-worker.sh production"
assert deploy_step["env"] == {
    "CLOUDFLARE_API_TOKEN": "${{ secrets.CF_API_WORKER_DEPLOY_API_TOKEN }}",
    "CLOUDFLARE_ACCOUNT_ID": "${{ vars.CF_ACCOUNT_ID }}",
    "SECRETS_ENCRYPTION_KEY": "${{ secrets.SECRETS_ENCRYPTION_KEY }}",
    "CF_PIPE_LOGS_DESTINATION": "${{ vars.CF_PIPE_LOGS_DESTINATION }}",
    "RELEASE_COMMIT_SHA": "${{ needs.release-please.outputs.release_target }}",
}
assert "https://pipe.okou.site/healthz" in health_step["run"]
assert "https://pipe.okou.site/relay" in health_step["run"]

master_hex = "0123456789abcdef" * 4
expected_secret = hkdf_sha256(
    bytes.fromhex(master_hex), b"okou-pipe-signing-v1", 32
).hex()

with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    fake_bin = root / "bin"
    fake_bin.mkdir()
    capture_file = root / "capture.json"
    pnpm = fake_bin / "pnpm"
    pnpm.write_text(
        """#!/usr/bin/env python3
import json
import os
from pathlib import Path
import stat
import sys

args = sys.argv[1:]
secrets_index = args.index("--secrets-file")
secrets_path = Path(args[secrets_index + 1])
mode = stat.S_IMODE(secrets_path.stat().st_mode)
config_path = None
config_data = None
if "--config" in args:
    config_index = args.index("--config")
    config_path = Path(args[config_index + 1])
    config_data = json.loads(config_path.read_text())
Path(os.environ["CAPTURE_FILE"]).write_text(
    json.dumps(
        {
            "args": args,
            "cwd": os.getcwd(),
            "master_in_env": "SECRETS_ENCRYPTION_KEY" in os.environ,
            "secrets_path": str(secrets_path),
            "secrets_mode": oct(mode),
            "secrets": json.loads(secrets_path.read_text()),
            "config_path": str(config_path) if config_path else None,
            "config": config_data,
        }
    )
)
"""
    )
    pnpm.chmod(0o755)

    base_env = {
        **os.environ,
        "PATH": f"{fake_bin}:{os.environ['PATH']}",
        "CAPTURE_FILE": str(capture_file),
        "CLOUDFLARE_API_TOKEN": "cf-token",
        "CLOUDFLARE_ACCOUNT_ID": "cf-account",
        "SECRETS_ENCRYPTION_KEY": master_hex,
    }
    base_env.pop("CF_PIPE_LOGS_DESTINATION", None)
    subprocess.run(["bash", script_path, "production"], env=base_env, check=True)
    captured = json.loads(capture_file.read_text())
    assert captured["args"][:6] == [
        "--filter",
        "@okouai/pipe-worker",
        "exec",
        "wrangler",
        "deploy",
        "--env",
    ], captured["args"]
    assert captured["args"][6] == "production"
    assert captured["args"][7] == "--secrets-file"
    assert "--config" not in captured["args"]
    assert "--var" not in captured["args"]
    assert captured["master_in_env"] is False
    assert captured["secrets_mode"] == "0o600", captured["secrets_mode"]
    assert captured["secrets"] == {"PIPE_SIGNING_SECRET": expected_secret}
    assert not Path(captured["secrets_path"]).exists()

    release_sha = "a" * 40
    subprocess.run(
        ["bash", script_path, "production"],
        env={
            **base_env,
            "CF_PIPE_LOGS_DESTINATION": "okou-pipe-prod-logs",
            "RELEASE_COMMIT_SHA": release_sha,
        },
        check=True,
    )
    captured_with_dest = json.loads(capture_file.read_text())
    assert "--config" in captured_with_dest["args"]
    assert captured_with_dest["args"][captured_with_dest["args"].index("--tag") + 1] == release_sha
    assert captured_with_dest["config"]["observability"]["redact_query_string"] is True
    assert captured_with_dest["config"]["observability"]["logs"]["destinations"] == [
        "okou-pipe-prod-logs"
    ]
    assert captured_with_dest["config"]["env"]["production"]["containers"][0]["name"] == (
        "okou-pipe-production-iroh-relay"
    )
    assert not Path(captured_with_dest["config_path"]).exists()
    assert not Path(captured_with_dest["secrets_path"]).exists()

    # Exercise the real PR identity check with an offline GitHub response.
    setup = root / "github.cjs"
    setup.write_text("""
global.fetch = async (url) => {
  if (url !== 'https://api.github.com/repos/test/repo/pulls/42') throw Error();
  return Response.json({state:'open', head:{sha:'head',repo:{full_name:'test/repo'}}});
};
""")
    curl = fake_bin / "curl"
    curl.write_text("""#!/bin/bash
set -euo pipefail
url="${!#}"
base="https://okou-pipe-preview-$JOB_REF.test.workers.dev"
while [[ "$1" != --output ]]; do shift; done
out="$2"
case "$url" in
  "$base/healthz")
    if (( $(<"$ELAPSED") < READY_AFTER )); then
      printf 'Not found' > "$out"
      printf 404
    else
      printf %s "$BODY" > "$out"
      printf %s "$STATUS"
      exit "$CURL_EXIT"
    fi
    ;;
  "$base/ping")
    printf %s "${PING_BODY:-ok}" > "$out"
    printf %s "${PING_STATUS:-200}"
    ;;
  "$base/generate_204")
    : > "$out"
    printf %s "${GEN204_STATUS:-204}"
    ;;
  "$base/relay")
    : > "$out"
    printf %s "${RELAY_STATUS:-426}"
    ;;
  *)
    echo "unexpected curl url: $url" >&2
    exit 99
    ;;
esac
""")
    curl.chmod(0o755)
    sleep = fake_bin / "sleep"
    sleep.write_text("""#!/bin/bash
set -euo pipefail
echo "$(( $(<"$ELAPSED") + $1 ))" > "$ELAPSED"
""")
    sleep.chmod(0o755)
    elapsed = root / "elapsed"
    temp = root / "temp"
    temp.mkdir()
    api_file = root / "preview.env"

    def preview_deploy(
        ref,
        *,
        ready_after=0,
        status=200,
        body="ok",
        curl_exit=0,
        relay_status=426,
        image_uri=f"registry.cloudflare.com/{'a' * 32}/okou-iroh-relay:0123456789ab",
        success=True,
        initial_env="ENV=preview\n",
    ):
        elapsed.write_text("0")
        api_file.write_text(initial_env)
        env = {
            **base_env,
            "TMPDIR": str(temp),
            "ELAPSED": str(elapsed),
            "CURL_EXIT": str(curl_exit),
            "READY_AFTER": str(ready_after),
            "STATUS": str(status),
            "BODY": body,
            "RELAY_STATUS": str(relay_status),
            "IROH_RELAY_IMAGE_URI": image_uri,
            "API_ENV_FILE": str(api_file),
            "CLOUDFLARE_ACCOUNT_ID": "a"*32,
            "CF_WORKERS_SUBDOMAIN": "test",
            "JOB_REF": ref,
            "GH_TOKEN": "mock",
            "GITHUB_REPOSITORY": "test/repo",
            "GITHUB_EVENT_NAME": "pull_request" if ref == "pr-42" else "push",
            "EXPECTED_PR_HEAD_SHA": "head",
            "NODE_OPTIONS": f"--require={setup}",
        }
        deploy = subprocess.run(
            ["bash", script_path, "preview"], env=env, timeout=15, capture_output=True
        )
        result = json.loads(capture_file.read_text())
        expected_host = f"okou-pipe-preview-{ref}.test.workers.dev"
        assert result["args"][6:13] == [
            "test",
            "--name",
            f"okou-pipe-preview-{ref}",
            "--var",
            "IROH_RELAY_ENABLED:true",
            "--var",
            f"IROH_RELAY_CANONICAL_URLS:https://{expected_host}/",
        ], result["args"]
        assert "--config" in result["args"]
        container = result["config"]["env"]["test"]["containers"][0]
        assert container["name"] == f"okou-pipe-preview-{ref}-iroh-relay"
        assert container["image"] == image_uri
        assert not Path(result["config_path"]).exists()
        assert result["secrets"] == {"PIPE_SIGNING_SECRET": expected_secret}
        assert not list(temp.iterdir())
        assert (deploy.returncode == 0) == success, deploy.stderr
        if success:
            base_lines = [
                line
                for line in initial_env.splitlines()
                if not line.startswith("OKOU_IROH_RELAY_URLS=")
            ]
            expected = (
                "\n".join(base_lines)
                + "\n"
                + f"OKOU_PIPE_RELAY_URL=wss://{expected_host}\n"
                + f"OKOU_IROH_RELAY_URLS=https://{expected_host}\n"
            )
        else:
            expected = initial_env
        assert api_file.read_text() == expected
        return int(elapsed.read_text())

    assert preview_deploy("staging") == 0
    assert (
        preview_deploy(
            "staging",
            initial_env="ENV=preview\nOKOU_IROH_RELAY_URLS=https://old-relay.example\n",
        )
        == 0
    )
    # The incident saw six quick 404s and a healthy response by about 97s.
    assert 97 <= preview_deploy("pr-42", ready_after=97) <= 120
    assert 97 <= preview_deploy("pr-42", status=404, success=False) <= 120
    assert preview_deploy("pr-42", body="error\nok\n", success=False) == 0
    assert preview_deploy("pr-42", status=302, success=False) == 0
    assert preview_deploy("pr-42", relay_status=404, success=False) == 0
    # A partial transfer may have already delivered both HTTP 200 and "ok".
    preview_deploy("pr-42", curl_exit=18, success=False)

    bad_image = subprocess.run(
        ["bash", script_path, "production"],
        env={**base_env, "IROH_RELAY_IMAGE_URI": "https://evil.example/img:latest"},
        capture_output=True,
        text=True,
    )
    assert bad_image.returncode == 2
    assert "IROH_RELAY_IMAGE_URI" in bad_image.stderr

    bad_dest = subprocess.run(
        ["bash", script_path, "production"],
        env={**base_env, "CF_PIPE_LOGS_DESTINATION": "bad dest/slug"},
        capture_output=True,
        text=True,
    )
    assert bad_dest.returncode == 2
    assert "CF_PIPE_LOGS_DESTINATION" in bad_dest.stderr

    bad_env = subprocess.run(
        ["bash", script_path, "staging"],
        env=base_env,
        capture_output=True,
        text=True,
    )
    assert bad_env.returncode == 2

    bad_key = subprocess.run(
        ["bash", script_path, "production"],
        env={**base_env, "SECRETS_ENCRYPTION_KEY": "not-hex"},
        capture_output=True,
        text=True,
    )
    assert bad_key.returncode != 0
    assert "64 hexadecimal characters" in bad_key.stderr

assert stat.S_IMODE(Path(script_path).stat().st_mode) & 0o111 != 0
print("deploy pipe Worker workflow tests passed")
PY
