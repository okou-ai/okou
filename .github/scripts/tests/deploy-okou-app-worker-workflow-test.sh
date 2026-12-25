#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"

bash -n "${repo_root}/.github/scripts/verify-okou-production-domains.sh"

python3 - \
  "${repo_root}/.github/workflows/release-please.yml" \
  "${repo_root}/.github/workflows/rollback-production.yml" \
  "${repo_root}/.github/scripts/verify-okou-production-domains.sh" \
  "${repo_root}/turbo/apps/app-worker/wrangler.jsonc" \
  "${repo_root}/.github/workflows/turbo.yml" << 'PY'
from pathlib import Path
import hashlib
import json
import os
import subprocess
import sys
import tarfile
import tempfile

import yaml


def load_workflow(path: str) -> tuple[dict[str, object], str]:
    source = Path(path).read_text()
    return yaml.safe_load(source), source


def find_step(job: dict[str, object], name: str) -> dict[str, object]:
    steps = job["steps"]
    if not isinstance(steps, list):
        raise RuntimeError(f"job steps are not a list: {name}")
    for step in steps:
        if isinstance(step, dict) and step.get("name") == name:
            return step
    raise RuntimeError(f"missing workflow step: {name}")


def require_fragments(step: dict[str, object], fragments: list[str]) -> str:
    source = step.get("run")
    if not isinstance(source, str):
        raise RuntimeError(f"step has no run source: {step.get('name')}")
    for fragment in fragments:
        if fragment not in source:
            raise RuntimeError(
                f"step {step.get('name')} is missing deployment input: {fragment}"
            )
    return source


release, _release_source = load_workflow(sys.argv[1])
rollback, _rollback_source = load_workflow(sys.argv[2])
production_verifier_source = Path(sys.argv[3]).read_text()
worker_config_source = Path(sys.argv[4]).read_text()
turbo, _turbo_source = load_workflow(sys.argv[5])

# The public static origin needs public same-zone fetch compatibility.
if '"global_fetch_strictly_public"' not in worker_config_source:
    raise RuntimeError("app Worker must allow public same-zone fetches")
# The shell is embedded in the Worker, not served by the Workers Assets service.
if '"assets"' in worker_config_source:
    raise RuntimeError("app Worker shell must not depend on the Workers Assets service")

release_jobs = release["jobs"]
rollback_jobs = rollback["jobs"]
release_controller_job = release_jobs["release-please"]
worker_release_job = release_jobs["promote-app-worker-production"]
host_worker_release_job = release_jobs["deploy-host-worker-production"]
if "promote-app-worker-production" not in host_worker_release_job["needs"]:
    raise RuntimeError("Host Worker recovery routes must wait for the App deployment")
for fragment in (
    "needs.release-please.outputs.app_deploy_required != 'true'",
    "needs.promote-app-worker-production.result == 'success'",
):
    if fragment not in host_worker_release_job["if"]:
        raise RuntimeError(f"Host Worker App dependency is missing: {fragment}")
release_dashboard_job = release_jobs["update-rollback-dashboard"]
rollback_verification_job = rollback_jobs["verify-production-domains"]

# App rollback has a distinct queue-dependent branch. API/Runner jobs retain
# their normal dependencies, so a skipped resolver cannot reach SSH/mutations.
inputs = rollback[True]["workflow_dispatch"]["inputs"]
assert inputs["component"]["default"] == "api-runner"
assert inputs["component"]["options"] == ["api-runner", "app"]
assert inputs["confirmed_compatible"]["default"] == "no"
assert rollback_jobs["resolve-target"]["if"] == "inputs.component != 'app'"
assert rollback_jobs["rollback-app"]["if"] == "inputs.component == 'app'"
for job_id in ("rollback-app", "resolve-target"):
    assert rollback_jobs[job_id]["needs"] == "queue-production-deploy"
    assert rollback_jobs[job_id]["environment"] == "production"
for job_id in ("rollback-api", "rollback-runner"):
    assert rollback_jobs[job_id]["needs"] == "resolve-target"
    assert "if" not in rollback_jobs[job_id]  # retain success() dependency gating
app_rollback = rollback_jobs["rollback-app"]
assert len(app_rollback["steps"]) == 2
checkout, execute = app_rollback["steps"]
assert checkout["with"] == {"fetch-depth": 0, "ref": "main"}
assert execute["run"] == "bash .github/scripts/release/rollback-app-production.sh"
assert execute["env"]["CONFIRMED_COMPATIBLE"] == "${{ inputs.confirmed_compatible }}"
assert execute["env"]["APP_VERSION_ID"] == "${{ inputs.app_version_id }}"
assert execute["env"]["TARGET_COMMIT"] == "${{ inputs.target_commit }}"
assert not any("SSH" in key or "RUNNER" in key for key in execute["env"])
assert not any("continue-on-error" in step for step in app_rollback["steps"])

expected_needs = ["release-please", "builds-complete", "promote-api-production"]
if worker_release_job.get("needs") != expected_needs:
    raise RuntimeError("the production Worker must wait for App builds and API production")
worker_condition = str(worker_release_job.get("if", ""))
for fragment in (
    "needs.release-please.outputs.app_deploy_required == 'true'",
    "needs.builds-complete.result == 'success'",
    "needs.promote-api-production.result == 'success'",
):
    if fragment not in worker_condition:
        raise RuntimeError(f"production Worker condition is missing: {fragment}")
if "continue-on-error" in worker_release_job:
    raise RuntimeError("production Worker promotion must fail closed")
if worker_release_job.get("timeout-minutes") != 45:
    raise RuntimeError("production Worker promotion must have a bounded runtime")
if worker_release_job.get("environment") != "production":
    raise RuntimeError("production Worker promotion must use production credentials")

prepare_step = find_step(
    worker_release_job, "Prepare standalone App Worker production deployment"
)
deploy_step = find_step(worker_release_job, "Deploy App Worker production")
start_step = find_step(worker_release_job, "Start GitHub Deployment")
finish_step = find_step(worker_release_job, "Finish GitHub Deployment")

preview_job = turbo["jobs"]["deploy-app"]
preview_prepare_step = find_step(
    preview_job, "Prepare standalone app Worker preview"
)
build_step = find_step(preview_job, "Build canonical app artifact")
preview_publish_step = find_step(preview_job, "Publish app artifact and immutable assets to R2")
preview_deploy_step = find_step(preview_job, "Deploy standalone app Worker preview")
preview_verify_step = find_step(preview_job, "Verify public app preview ingress")
preview_deploy_env = preview_deploy_step["env"]
assert preview_deploy_env["CLOUDFLARE_API_TOKEN"] == "${{ secrets.CF_API_WORKER_DEPLOY_API_TOKEN }}"
assert preview_deploy_env["CLERK_PUBLISHABLE_KEY"] == (
    "${{ github.event_name == 'pull_request' && vars.CLERK_PUBLISHABLE_KEY_PREVIEW || '' }}"
)
assert preview_deploy_env["CLERK_SECRET_KEY"] == (
    "${{ github.event_name == 'pull_request' && secrets.CLERK_SECRET_KEY || '' }}"
)
assert preview_deploy_env["EXPECTED_PREVIEW_URL"] == "${{ steps.app-preview.outputs.url }}"
assert build_step["env"]["VITE_AXIOM_CLIENT_TELEMETRY_TOKEN"] == (
    "${{ github.event_name != 'pull_request' && vars.AXIOM_CLIENT_TELEMETRY_TOKEN || '' }}"
)

# The shared bootstrap must never receive PR credentials. Only the version
# upload receives the private secrets file with that preview's origin.
preview_source = preview_deploy_step["run"]
bootstrap, upload_command, upload = preview_source.partition("wrangler versions upload")
assert upload_command
assert bootstrap.index("unset CLERK_PUBLISHABLE_KEY CLERK_SECRET_KEY") < bootstrap.index(
    "wrangler deploy"
)
assert "${worker_secret_args[@]}" not in bootstrap
assert '"${worker_secret_args[@]}"' in upload
assert "APP_PREVIEW_ORIGIN:$EXPECTED_PREVIEW_URL" in upload
assert '--var CLERK_SECRET_KEY' not in preview_source
for fragment in (
    "pk_test_*",
    "sk_test_*",
    "umask 077",
    'worker_secrets="$(mktemp)"',
    'trap \'rm -f "$worker_secrets"\' EXIT',
    'worker_secret_args=(--secrets-file "$worker_secrets")',
    "CLERK_EDGE_AUTHORIZED_PARTY: env.EXPECTED_PREVIEW_URL",
):
    assert fragment in bootstrap, fragment

public_preview = "${{ steps.worker-deploy.outputs.url }}"
assert preview_job["outputs"]["preview-url"] == public_preview
assert preview_verify_step["env"]["APP_PREVIEW_URL"] == public_preview
assert preview_verify_step["env"]["ARTIFACT_SHA"] == "${{ steps.artifact.outputs.sha }}"
assert "verify-app-preview-ingress.sh" in preview_verify_step["run"]
assert "if" not in preview_verify_step
assert not preview_verify_step.get("continue-on-error", False)
for name in ("cli-e2e-02-browser", "cli-e2e-02-playwright"):
    consumer = turbo["jobs"][name]
    assert "deploy-app" in consumer["needs"]
    assert "needs.deploy-app.result == 'success'" in consumer["if"]

# ready.json is committed strictly after both archive and shared assets succeed,
# so artifact reuse skips publication while fresh builds still fail closed.
if preview_publish_step.get("if") != "steps.existing.outputs.exists != 'true'":
    raise RuntimeError("publish step must be skipped when the artifact already exists")
if preview_publish_step.get("continue-on-error"):
    raise RuntimeError("publish step must fail closed")
if preview_publish_step.get("env", {}).get("CANONICAL_ASSETS") != (
    "${{ steps.worker-preview.outputs.canonical-dist }}/assets"
):
    raise RuntimeError("static publication must consume the prepared canonical assets")
preview_steps = preview_job["steps"]
if not (
    preview_steps.index(preview_prepare_step)
    < preview_steps.index(preview_publish_step)
    < preview_steps.index(preview_deploy_step)
    < preview_steps.index(preview_verify_step)
):
    raise RuntimeError(
        "canonical readiness and static publication must precede Worker deployment and ingress verification"
    )

repo_root = Path(sys.argv[1]).resolve().parents[2]
test_artifact_prefix = "okou-app/" + ("a" * 40)

# Run the actual workflow command and real asset publisher with only AWS
# controlled. A provider failure must stop the step before committing ready.json.
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    assets = root / "canonical assets"
    assets.mkdir()
    (assets / "app-AbCd1234.js").write_text("javascript\n")
    (root / ".github/scripts/artifacts").mkdir(parents=True)
    (root / ".github/scripts/release").mkdir(parents=True)
    (root / ".github/scripts/artifacts/upload-okou-app-artifact.sh").write_text("exit 0\n")
    (root / ".github/scripts/release/publish-okou-app-assets.sh").symlink_to(
        repo_root / ".github/scripts/release/publish-okou-app-assets.sh"
    )
    fake_bin = root / "bin"
    fake_bin.mkdir()
    ready_log = root / "ready.log"
    aws = fake_bin / "aws"
    aws.write_text(
        "#!/usr/bin/env bash\n"
        "set -euo pipefail\n"
        'if [[ "$*" == *"ready.json"* ]]; then\n'
        '  printf "%s\\n" "$*" >> "$MOCK_READY_LOG"\n'
        "  exit 0\n"
        "fi\n"
        "echo 'storage publication failed' >&2\n"
        "exit 23\n"
    )
    aws.chmod(0o755)
    result = subprocess.run(
        ["bash", "-euo", "pipefail", "-c", preview_publish_step["run"]],
        cwd=root,
        env={
            **os.environ,
            "PATH": f"{fake_bin}:{os.environ['PATH']}",
            "R2_ACCOUNT_ID": "test-account",
            "R2_BUCKET_NAME": "test-bucket",
            "ARTIFACT_PREFIX": test_artifact_prefix,
            "CANONICAL_ASSETS": str(assets),
            "MOCK_READY_LOG": str(ready_log),
        },
        capture_output=True,
        text=True,
    )
    assert result.returncode != 0, result.stdout
    assert "storage publication failed" in result.stderr, result.stderr
    assert not ready_log.exists(), "ready.json must not be committed when asset publication fails"

# Both fresh-build writers must start before either completes, and ready.json
# must be committed only after both succeed.
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    for side, script in [
        ("archive", "artifacts/upload-okou-app-artifact.sh"),
        ("assets", "release/publish-okou-app-assets.sh"),
    ]:
        stub = root / ".github/scripts" / script
        stub.parent.mkdir(parents=True, exist_ok=True)
        peer = "assets" if side == "archive" else "archive"
        stub.write_text(f"""
touch {side}.started
for i in {{1..100}}; do
  [[ -f {peer}.started ]] && break
  sleep 0.02
done
[[ -f {peer}.started ]] || exit 3
touch {side}.finished
[[ "$FAIL" != "{side}" ]]
""")
    fake_bin = root / "bin"
    fake_bin.mkdir()
    aws_log = root / "aws.log"
    aws = fake_bin / "aws"
    aws.write_text(
        "#!/usr/bin/env bash\n"
        "set -euo pipefail\n"
        '[[ -f archive.finished && -f assets.finished ]] || { echo "ready committed before parallel uploads finished" >&2; exit 9; }\n'
        'printf "%s\\n" "$*" >> "$MOCK_AWS_LOG"\n'
        'if [[ "$FAIL" == "ready" ]]; then\n'
        '  echo "ready commit failed" >&2\n'
        "  exit 23\n"
        "fi\n"
    )
    aws.chmod(0o755)
    for fail in ("", "archive", "assets", "ready"):
        for marker in [*root.glob("*.started"), *root.glob("*.finished")]:
            marker.unlink()
        aws_log.unlink(missing_ok=True)
        result = subprocess.run(
            ["bash", "-euo", "pipefail", "-c", preview_publish_step["run"]],
            cwd=root,
            env={
                **os.environ,
                "PATH": f"{fake_bin}:{os.environ['PATH']}",
                "R2_ACCOUNT_ID": "test",
                "R2_BUCKET_NAME": "test-bucket",
                "ARTIFACT_PREFIX": test_artifact_prefix,
                "CANONICAL_ASSETS": "dist/assets",
                "FAIL": fail,
                "MOCK_AWS_LOG": str(aws_log),
            },
            capture_output=True,
            text=True,
            timeout=10,
        )
        assert (result.returncode == 0) == (fail == ""), (fail, result.stderr)
        assert all((root / f"{side}.finished").exists() for side in ("archive", "assets"))
        if fail in ("archive", "assets"):
            assert not aws_log.exists(), f"ready.json must not be written when {fail} fails"
        else:
            ready_calls = aws_log.read_text().splitlines()
            assert len(ready_calls) == 1, ready_calls
            ready_call = ready_calls[0]
            for fragment in (
                "s3api put-object",
                "--endpoint-url https://test.r2.cloudflarestorage.com",
                "--bucket test-bucket",
                f"--key {test_artifact_prefix}/ready.json",
                "--body /tmp/okou-app-ready.json",
                "--content-type application/json",
                "--cache-control public, max-age=31536000, immutable",
                "--if-none-match *",
            ):
                assert fragment in ready_call, (fragment, ready_call)

# Verify upload-okou-app-artifact.sh uploads dist.tar.gz (retaining source maps
# for production publication) and manifest.json without committing ready.json.
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    dist_assets = root / "turbo/apps/platform/dist/assets"
    dist_assets.mkdir(parents=True)
    (root / "turbo/apps/platform/dist/index.html").write_text("<!doctype html>\n")
    (dist_assets / "app-AbCd1234.js").write_text("console.log('app');\n")
    (dist_assets / "app-AbCd1234.js.map").write_text('{"version":3}\n')
    fake_bin = root / "bin"
    fake_bin.mkdir()
    aws_log = root / "aws.log"
    tar_entries_log = root / "tar-entries.log"
    aws = fake_bin / "aws"
    aws.write_text(
        "#!/usr/bin/env bash\n"
        "set -euo pipefail\n"
        'printf "%s\\n" "$*" >> "$MOCK_AWS_LOG"\n'
        'if [[ "$1" == "s3api" && "$2" == "put-object" ]]; then\n'
        '  key=""\n'
        '  body=""\n'
        '  shift 2\n'
        '  while (( $# > 0 )); do\n'
        '    case "$1" in\n'
        '      --key) key=$2; shift 2 ;;\n'
        '      --body) body=$2; shift 2 ;;\n'
        '      *) shift 2 ;;\n'
        '    esac\n'
        '  done\n'
        '  if [[ "$key" == */dist.tar.gz ]]; then\n'
        '    tar -tzf "$body" > "$MOCK_TAR_ENTRIES"\n'
        '  fi\n'
        'fi\n'
    )
    aws.chmod(0o755)
    result = subprocess.run(
        [
            "bash",
            str(repo_root / ".github/scripts/artifacts/upload-okou-app-artifact.sh"),
            "https://test.r2.cloudflarestorage.com",
        ],
        cwd=root,
        env={
            **os.environ,
            "PATH": f"{fake_bin}:{os.environ['PATH']}",
            "R2_BUCKET_NAME": "test-bucket",
            "ARTIFACT_PREFIX": test_artifact_prefix,
            "MOCK_AWS_LOG": str(aws_log),
            "MOCK_TAR_ENTRIES": str(tar_entries_log),
        },
        capture_output=True,
        text=True,
        check=True,
    )
    aws_calls = aws_log.read_text().splitlines()
    assert len(aws_calls) == 3, aws_calls
    assert f"s3 rm s3://test-bucket/{test_artifact_prefix}/ --endpoint-url https://test.r2.cloudflarestorage.com --recursive" == aws_calls[0]
    assert f"--key {test_artifact_prefix}/dist.tar.gz" in aws_calls[1]
    assert f"--key {test_artifact_prefix}/manifest.json" in aws_calls[2]
    assert "--body /tmp/okou-app-manifest.json" in aws_calls[2]
    assert all("ready.json" not in call for call in aws_calls), aws_calls
    tar_entries = set(tar_entries_log.read_text().splitlines())
    for expected_entry in ("./index.html", "./assets/app-AbCd1234.js", "./assets/app-AbCd1234.js.map"):
        assert expected_entry in tar_entries, (expected_entry, tar_entries)

with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    (root / "turbo").mkdir()
    command_log = root / "commands.log"
    subprocess.run(
        [
            "bash",
            "-euo",
            "pipefail",
            "-c",
            'pnpm() { printf "%s\\n" "$*" >> "$COMMAND_LOG"; }\n'
            + build_step["run"],
        ],
        cwd=root,
        env={**os.environ, "COMMAND_LOG": str(command_log)},
        check=True,
    )
    if command_log.read_text().splitlines() != [
        "--filter @okouai/app exec vite build --sourcemap",
    ]:
        raise RuntimeError("App deployment must build once and leave hashed Vite output unchanged")
require_fragments(preview_prepare_step, ["bash .github/scripts/prepare-okou-app-worker-shell.sh"])
assert not prepare_step.get("continue-on-error")
assert "SENTRY_AUTH_TOKEN" not in str(worker_release_job)

# Promote a ready archive through the real fetch, verification and shell steps.
# Only the storage boundary is simulated. Production must leave runtime assets alone.
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    (root / ".github").symlink_to(repo_root / ".github")
    (root / "turbo/apps/app-worker").mkdir(parents=True)
    bucket = root / "bucket"
    artifact = bucket / test_artifact_prefix
    artifact.mkdir(parents=True)
    dist = root / "dist"
    for name in (
        "index.html", "sw.js", "manifest.webmanifest", "robots.txt",
        "icons/icon-192.png", "icons/icon-512.png", "icons/icon-512-maskable.png",
        "assets/clerk-ui-AbCd1234.js", "assets/runtime.js.map",
        "assets/unreferenced-AbCd1234.js.map",
    ):
        (dist / name).parent.mkdir(parents=True, exist_ok=True)
        (dist / name).write_text(name)
    chunk = "index-AbCd1234.js"
    (dist / "assets" / chunk).write_text(f"run();\n//# sourceMappingURL={chunk}.map\n")
    source_map = dist / "assets" / f"{chunk}.map"
    source_map.write_text('{"version":3,"sources":["src/main.ts"],"mappings":"AAAA"}')
    sha = "a" * 40
    manifest = artifact / "manifest.json"
    files = [
        {"path": path.relative_to(dist).as_posix(), "size": path.stat().st_size,
         "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
        for path in dist.rglob("*") if path.is_file()
    ]
    manifest.write_text(json.dumps({"version": 1, "commitSha": sha, "files": files}))
    (artifact / "ready.json").write_text(json.dumps({
        "version": 1, "commitSha": sha,
        "manifestSha256": hashlib.sha256(manifest.read_bytes()).hexdigest(),
    }))
    aws = root / "aws"
    aws.write_text(f"#!{sys.executable}\n" + """
import os, shutil, sys
from pathlib import Path
args = sys.argv[1:]
def value(flag):
    return args[args.index(flag) + 1]
assert value("--endpoint-url") == "https://test.r2.cloudflarestorage.com"
bucket = Path("bucket")
if args[:2] == ["s3", "cp"]:
    assert args[2].startswith("s3://test-bucket/")
    shutil.copyfile(bucket / args[2].removeprefix("s3://test-bucket/"), args[3])
else:
    assert value("--bucket") == "test-bucket"
    path = bucket / value("--key")
    if args[:2] == ["s3api", "head-object"]:
        assert path.is_file()
    else:
        assert args[:2] == ["s3api", "put-object"]
        assert value("--if-none-match") == "*"
        assert value("--content-type") == "application/json"
        assert value("--cache-control") == "public, max-age=31536000, immutable"
        if os.environ["FAIL_UPLOAD"]:
            print("map upload denied", file=sys.stderr)
            sys.exit(23)
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(value("--body"), path)
""")
    aws.chmod(0o755)
    public = bucket / "okou-app/assets"
    verified_bytes = source_map.read_bytes()
    for failure in ("tampered", "upload", ""):
        source_map.write_bytes(b"tampered" if failure == "tampered" else verified_bytes)
        with tarfile.open(artifact / "dist.tar.gz", "w:gz") as archive:
            archive.add(dist, arcname=".")
        result = subprocess.run(
            ["bash", "-euo", "pipefail", "-c", prepare_step["run"]],
            cwd=root,
            env={
                **os.environ, "PATH": f"{root}:{os.environ['PATH']}", "TMPDIR": str(root),
                "AWS_ACCESS_KEY_ID": "test", "AWS_SECRET_ACCESS_KEY": "test",
                "R2_ACCOUNT_ID": "test", "R2_BUCKET_NAME": "test-bucket",
                "ARTIFACT_SHA": sha, "FAIL_UPLOAD": "yes" if failure == "upload" else "",
            },
            capture_output=True,
            text=True,
        )
        assert (result.returncode != 0) == bool(failure), (result.stdout, result.stderr)
        if failure == "tampered":
            assert not public.exists()
        elif failure == "upload":
            assert "map upload denied" in result.stderr, result.stderr
            assert not public.exists()
            (root / "turbo/apps/app-worker/shell").rename(root / "failed-shell")
        else:
            assert list(public.iterdir()) == [public / source_map.name]
            assert (public / source_map.name).read_bytes() == verified_bytes

deploy_source = require_fragments(
    deploy_step,
    [
        "wrangler deploy",
        "--env production",
        '--secrets-file "$worker_secrets"',
        '--message "app artifact ${ARTIFACT_SHA}"',
        ': "${CLERK_PUBLISHABLE_KEY:?production Clerk publishable key is required}"',
        ': "${CLERK_SECRET_KEY:?production Clerk secret key is required}"',
        'case "$CLERK_PUBLISHABLE_KEY" in',
        "pk_live_*",
        'case "$CLERK_SECRET_KEY" in',
        "sk_live_*",
        "umask 077",
        'worker_secrets="$(mktemp)"',
        'trap \'rm -f "$worker_secrets"\' EXIT',
        "CLERK_PUBLISHABLE_KEY: env.CLERK_PUBLISHABLE_KEY",
        "CLERK_SECRET_KEY: env.CLERK_SECRET_KEY",
        "unset CLERK_PUBLISHABLE_KEY CLERK_SECRET_KEY",
        'app_origin="https://app.okou.ai"',
        'api_origin="https://api.okou.ai"',
        "Access-Control-Request-Method: GET",
        "%header{access-control-allow-origin}",
        "%header{access-control-allow-credentials}",
    ],
)
if deploy_source.count("wrangler deploy") != 1:
    raise RuntimeError("production Worker must deploy exactly once")
if deploy_source.count('--secrets-file "$worker_secrets"') != 1:
    raise RuntimeError("production Worker must bind Clerk keys exactly once")
if "--var CLERK_SECRET_KEY" in deploy_source:
    raise RuntimeError("production Worker must not expose the Clerk secret on the command line")
secrets_file_index = deploy_source.index('worker_secrets="$(mktemp)"')
unset_index = deploy_source.index("unset CLERK_PUBLISHABLE_KEY CLERK_SECRET_KEY")
deploy_index = deploy_source.index("wrangler deploy")
if not secrets_file_index < unset_index < deploy_index:
    raise RuntimeError("production Clerk keys must be captured and unset before deployment")
if deploy_step.get("env", {}).get("CLOUDFLARE_API_TOKEN") != (
    "${{ secrets.CF_API_WORKER_DEPLOY_API_TOKEN }}"
):
    raise RuntimeError("production Worker deployment must use the Worker token")
if deploy_step.get("env", {}).get("CLERK_PUBLISHABLE_KEY") != (
    "${{ vars.CLERK_PUBLISHABLE_KEY }}"
):
    raise RuntimeError("production Worker deployment must use the production Clerk key")
if deploy_step.get("env", {}).get("CLERK_SECRET_KEY") != (
    "${{ secrets.CLERK_SECRET_KEY }}"
):
    raise RuntimeError("production Worker deployment must use the production Clerk secret")
if start_step.get("with", {}).get("env") != "app/production":
    raise RuntimeError("production Worker must own the canonical App deployment")
if finish_step.get("with", {}).get("status") != "${{ job.status }}":
    raise RuntimeError("production Worker deployment must report its final job status")
if finish_step.get("with", {}).get("env_url") != "https://app.okou.ai":
    raise RuntimeError("production Worker deployment must report the Okou App URL")

steps = worker_release_job["steps"]
if not (
    steps.index(prepare_step)
    < steps.index(deploy_step)
    < steps.index(finish_step)
):
    raise RuntimeError("Worker artifact preparation must precede deployment reporting")

dashboard_needs = release_dashboard_job.get("needs", [])
if "promote-app-worker-production" not in dashboard_needs:
    raise RuntimeError("production Worker must gate the rollback dashboard")
dashboard_condition = str(release_dashboard_job.get("if", ""))
for fragment in (
    "needs.release-please.outputs.app_deploy_required != 'true'",
    "needs.promote-app-worker-production.result == 'success'",
):
    if fragment not in dashboard_condition:
        raise RuntimeError(f"rollback dashboard condition is missing: {fragment}")

if rollback_verification_job.get("needs") != "rollback-api":
    raise RuntimeError("domain verification must follow the API rollback")
rollback_verification_step = find_step(
    rollback_verification_job, "Verify production App and API domains"
)
if rollback_verification_step.get("run") != (
    "bash .github/scripts/verify-okou-production-domains.sh"
):
    raise RuntimeError("rollback must verify the unchanged App and rolled-back API")

for fragment in (
    '"pattern": "app.okou.ai/*"',
    '"zone_name": "okou.ai"',
):
    if fragment not in worker_config_source:
        raise RuntimeError(f"production Worker config is missing: {fragment}")

for fragment in (
    "https://app.okou.ai",
    "https://api.okou.ai",
    "sign-in",
    "sign-up",
    "%{redirect_url}",
    "Access-Control-Request-Method: GET",
    "%header{access-control-allow-origin}",
    "%header{access-control-allow-credentials}",
    "/api/__brand-smoke__",
):
    if fragment not in production_verifier_source:
        raise RuntimeError(f"production verifier is missing: {fragment}")

for api_origin, app_origin in (("https://api.okou.ai", "https://app.okou.ai"),):
    for invocation in (
        f'verify_auth_redirect "{api_origin}" "{app_origin}"',
        f'verify_api_cors "{api_origin}" "{app_origin}"',
    ):
        if invocation not in production_verifier_source:
            raise RuntimeError(f"production verifier is missing mapping: {invocation}")

release_outputs = release_controller_job["outputs"]
expected_release_outputs = {
    "app_worker_release_created": "${{ steps.release.outputs['turbo/apps/app-worker--release_created'] }}",
    "app_worker_version": "${{ steps.release.outputs['turbo/apps/app-worker--version'] }}",
    "app_deploy_required": "${{ steps.app-release.outputs.required }}",
    "app_deploy_tag": "${{ steps.app-release.outputs.tag }}",
    "app_deploy_version": "${{ steps.app-release.outputs.version }}",
}
for output_name, expression in expected_release_outputs.items():
    if release_outputs.get(output_name) != expression:
        raise RuntimeError(f"Release Please output {output_name} must be {expression}")

print("deploy okou app Worker workflow tests passed")
PY
