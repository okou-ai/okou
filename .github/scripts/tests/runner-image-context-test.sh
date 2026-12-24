#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CONTEXT="${SCRIPT_DIR}/runner/runner-image-context.sh"

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

assert_contains() {
  local output=$1 expected=$2
  grep -qxF "$expected" <<<"$output" || fail "expected line '${expected}' in output: ${output}"
}

run_clean() {
  env -i PATH="$PATH" HOME="${HOME:-/tmp}" "$@"
}

assert_fails() {
  local name=$1
  shift
  if run_clean "$@" >/dev/null 2>&1; then
    fail "expected failure: ${name}"
  fi
}

assert_needed_case() {
  local name=$1
  shift
  local out
  if ! out=$(run_clean "$@" "$CONTEXT" needed); then
    fail "needed case failed: ${name}"
  fi
  printf '%s\n' "$out"
}

out=$(run_clean EVENT_NAME=pull_request PR_NUMBER=123 HEAD_REF=feature HEAD_SHA=merge PRODUCER_HEAD_SHA=head "$CONTEXT" resolve)
assert_contains "$out" "release-skip=false"
assert_contains "$out" "job-ref=pr-123"
assert_contains "$out" "head-sha=merge"
assert_contains "$out" "producer-head-sha=head"
assert_contains "$out" "pr-number=123"
assert_contains "$out" "pr-head-ref=feature"

out=$(run_clean EVENT_NAME=pull_request PR_NUMBER=123 HEAD_REF=release-please--branches--main HEAD_SHA=abc "$CONTEXT" resolve)
assert_contains "$out" "release-skip=true"
assert_contains "$out" "skip-reason=release-please-pr"
assert_contains "$out" "job-ref="
assert_contains "$out" "pr-number=123"
assert_contains "$out" "pr-head-ref=release-please--branches--main"

out=$(run_clean EVENT_NAME=merge_group MQ_HEAD_REF=refs/heads/gh-readonly-queue/main/pr-456-abc MOCK_PR_BRANCH=feature HEAD_SHA=def "$CONTEXT" resolve)
assert_contains "$out" "release-skip=false"
assert_contains "$out" "job-ref=pr-456"
assert_contains "$out" "pr-number=456"
assert_contains "$out" "pr-head-ref=feature"
assert_contains "$out" "head-sha=def"
assert_contains "$out" "producer-head-sha=def"

out=$(run_clean EVENT_NAME=merge_group MQ_HEAD_REF=refs/heads/gh-readonly-queue/main/pr-456-abc MOCK_PR_BRANCH=release-please--branches--main HEAD_SHA=def "$CONTEXT" resolve)
assert_contains "$out" "release-skip=true"
assert_contains "$out" "skip-reason=release-please-merge-queue"
assert_contains "$out" "job-ref="
assert_contains "$out" "pr-number=456"
assert_contains "$out" "pr-head-ref=release-please--branches--main"

out=$(run_clean EVENT_NAME=push COMMIT_MSG='regular commit' HEAD_SHA=ghi "$CONTEXT" resolve)
assert_contains "$out" "release-skip=false"
assert_contains "$out" "job-ref=staging-ghi"
assert_contains "$out" "pr-number="
assert_contains "$out" "pr-head-ref="
assert_contains "$out" "head-sha=ghi"
assert_contains "$out" "producer-head-sha=ghi"

out=$(run_clean EVENT_NAME=push COMMIT_MSG='chore: release 1.2.3' HEAD_SHA=ghi "$CONTEXT" resolve)
assert_contains "$out" "release-skip=true"
assert_contains "$out" "skip-reason=release-please-push"
assert_contains "$out" "job-ref="

assert_fails "turbo-consumer requires EVENT_NAME" \
  WEB_CHANGED=true \
  "$CONTEXT" turbo-consumer

for flag in WEB_CHANGED API_CHANGED CLI_CHANGED CRATES_CHANGED CI_CHANGED E2E_CHANGED; do
  out=$(run_clean \
    EVENT_NAME=pull_request \
    "${flag}=true" \
    "$CONTEXT" turbo-consumer)
  assert_contains "$out" "turbo-runner-consumer-needed=true"
done

out=$(run_clean \
  EVENT_NAME=merge_group \
  API_CHANGED=true \
  "$CONTEXT" turbo-consumer)
assert_contains "$out" "turbo-runner-consumer-needed=true"

out=$(run_clean \
  EVENT_NAME=push \
  WEB_CHANGED=true \
  "$CONTEXT" turbo-consumer)
assert_contains "$out" "turbo-runner-consumer-needed=false"

for flag in API_CHANGED CLI_CHANGED CRATES_CHANGED CI_CHANGED E2E_CHANGED; do
  out=$(run_clean "${flag}=true" "$CONTEXT" cli-consumer)
  assert_contains "$out" "cli-e2e-consumer-needed=true"
done
out=$(run_clean PLATFORM_CHANGED=true "$CONTEXT" cli-consumer)
assert_contains "$out" "cli-e2e-consumer-needed=false"

out=$(run_clean "$CONTEXT" playwright-consumer)
assert_contains "$out" "playwright-runner-consumer-needed=false"

for flag in API_CHANGED PLATFORM_CHANGED CLI_CHANGED CI_CHANGED E2E_CHANGED; do
  out=$(run_clean \
    "${flag}=true" \
    "$CONTEXT" playwright-consumer)
  assert_contains "$out" "playwright-runner-consumer-needed=true"
done

for flag in CI_CHANGED RUNNER_CHANGED; do
  out=$(run_clean \
    "${flag}=true" \
    "$CONTEXT" crates-consumer)
  assert_contains "$out" "crates-runner-consumer-needed=true"
done

out=$(run_clean "$CONTEXT" crates-consumer)
assert_contains "$out" "crates-runner-consumer-needed=false"

out=$(run_clean "$CONTEXT" image-inputs)
assert_contains "$out" "crate-image-inputs-changed=false"
assert_contains "$out" "ci-image-inputs-changed=false"
assert_contains "$out" "runner-image-inputs-changed=false"

out=$(run_clean \
  RUNNER_CHANGED=true \
  "$CONTEXT" image-inputs)
assert_contains "$out" "crate-image-inputs-changed=true"
assert_contains "$out" "ci-image-inputs-changed=false"
assert_contains "$out" "runner-image-inputs-changed=true"

out=$(run_clean \
  RUNNER_IMAGE_CI_CHANGED=true \
  "$CONTEXT" image-inputs)
assert_contains "$out" "crate-image-inputs-changed=false"
assert_contains "$out" "ci-image-inputs-changed=true"
assert_contains "$out" "runner-image-inputs-changed=true"

assert_fails "needed requires EVENT_NAME" \
  RELEASE_SKIP=false \
  METAL_HOSTS=dev-1 \
  PLAYWRIGHT_RUNNER_CONSUMER_NEEDED=true \
  "$CONTEXT" needed

out=$(assert_needed_case "release skip" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=true \
  METAL_HOSTS=dev-1 \
  PLAYWRIGHT_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=true)
assert_contains "$out" "has-metal-hosts=true"
assert_contains "$out" "playwright-runner-consumer-needed=false"
assert_contains "$out" "crates-runner-consumer-needed=false"
assert_contains "$out" "runner-image-consumer-needed=false"
assert_contains "$out" "runner-image-inputs-changed=false"
assert_contains "$out" "current-runner-image-needed=false"
assert_contains "$out" "stable-runner-image-allowed=false"
assert_contains "$out" "image-selection-reason=release-skip"

out=$(assert_needed_case "release skip with runner host groups" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=true \
  RUNNER_HOST_GROUPS_CONFIGURED=true \
  PLAYWRIGHT_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=true)
assert_contains "$out" "has-metal-hosts=true"
assert_contains "$out" "playwright-runner-consumer-needed=false"
assert_contains "$out" "crates-runner-consumer-needed=false"
assert_contains "$out" "runner-image-consumer-needed=false"
assert_contains "$out" "runner-image-inputs-changed=false"
assert_contains "$out" "current-runner-image-needed=false"
assert_contains "$out" "stable-runner-image-allowed=false"
assert_contains "$out" "image-selection-reason=release-skip"

out=$(assert_needed_case "no metal hosts" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=false \
  METAL_HOSTS= \
  PLAYWRIGHT_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=true)
assert_contains "$out" "has-metal-hosts=false"
assert_contains "$out" "runner-image-consumer-needed=false"
assert_contains "$out" "runner-image-inputs-changed=false"
assert_contains "$out" "current-runner-image-needed=false"
assert_contains "$out" "image-selection-reason=no-metal-hosts"

out=$(assert_needed_case "no runner host groups" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=false \
  RUNNER_HOST_GROUPS_CONFIGURED=false \
  PLAYWRIGHT_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=true)
assert_contains "$out" "has-metal-hosts=false"
assert_contains "$out" "runner-image-consumer-needed=false"
assert_contains "$out" "runner-image-inputs-changed=false"
assert_contains "$out" "current-runner-image-needed=false"
assert_contains "$out" "image-selection-reason=no-metal-hosts"

out=$(assert_needed_case "runner host group without legacy metal hosts" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=false \
  RUNNER_HOST_GROUPS_CONFIGURED=true \
  PLAYWRIGHT_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=true)
assert_contains "$out" "has-metal-hosts=true"
assert_contains "$out" "playwright-runner-consumer-needed=true"
assert_contains "$out" "runner-image-consumer-needed=true"
assert_contains "$out" "runner-image-inputs-changed=true"
assert_contains "$out" "current-runner-image-needed=true"
assert_contains "$out" "image-selection-reason=runner-image-inputs-changed"

out=$(assert_needed_case "no consumer" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=false \
  METAL_HOSTS=dev-1 \
  RUNNER_IMAGE_INPUTS_CHANGED=true)
assert_contains "$out" "has-metal-hosts=true"
assert_contains "$out" "playwright-runner-consumer-needed=false"
assert_contains "$out" "crates-runner-consumer-needed=false"
assert_contains "$out" "runner-image-consumer-needed=false"
assert_contains "$out" "runner-image-inputs-changed=true"
assert_contains "$out" "current-runner-image-needed=false"
assert_contains "$out" "stable-runner-image-allowed=false"
assert_contains "$out" "image-selection-reason=no-runner-image-consumer"

out=$(assert_needed_case "Turbo runner E2E consumer" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=false \
  METAL_HOSTS=dev-1 \
  TURBO_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=false)
assert_contains "$out" "turbo-runner-consumer-needed=true"
assert_contains "$out" "playwright-runner-consumer-needed=false"
assert_contains "$out" "runner-image-consumer-needed=true"
assert_contains "$out" "stable-runner-image-allowed=true"
assert_contains "$out" "current-runner-image-needed=true"

out=$(assert_needed_case "crates ci-only consumer before stable reuse" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=false \
  METAL_HOSTS=dev-1 \
  CRATES_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=false)
assert_contains "$out" "playwright-runner-consumer-needed=false"
assert_contains "$out" "crates-runner-consumer-needed=true"
assert_contains "$out" "runner-image-consumer-needed=true"
assert_contains "$out" "runner-image-inputs-changed=false"
assert_contains "$out" "stable-runner-image-allowed=true"
assert_contains "$out" "current-runner-image-needed=true"
assert_contains "$out" "image-selection-reason=runner-image-consumer-without-stable-reuse"

out=$(assert_needed_case "main Playwright runner consumer" \
  EVENT_NAME=push \
  RELEASE_SKIP=false \
  METAL_HOSTS=dev-1 \
  PLAYWRIGHT_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=false)
assert_contains "$out" "playwright-runner-consumer-needed=true"
assert_contains "$out" "crates-runner-consumer-needed=false"
assert_contains "$out" "runner-image-consumer-needed=true"
assert_contains "$out" "runner-image-inputs-changed=false"
assert_contains "$out" "stable-runner-image-allowed=true"
assert_contains "$out" "current-runner-image-needed=true"
assert_contains "$out" "image-selection-reason=runner-image-consumer-without-stable-reuse"

out=$(assert_needed_case "crates runner input" \
  EVENT_NAME=push \
  RELEASE_SKIP=false \
  METAL_HOSTS=dev-1 \
  CRATES_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=true)
assert_contains "$out" "playwright-runner-consumer-needed=false"
assert_contains "$out" "crates-runner-consumer-needed=true"
assert_contains "$out" "runner-image-consumer-needed=true"
assert_contains "$out" "runner-image-inputs-changed=true"
assert_contains "$out" "stable-runner-image-allowed=false"
assert_contains "$out" "current-runner-image-needed=true"
assert_contains "$out" "image-selection-reason=runner-image-inputs-changed"

out=$(assert_needed_case "Turbo runner E2E ignored on push" \
  EVENT_NAME=push \
  RELEASE_SKIP=false \
  METAL_HOSTS=dev-1 \
  TURBO_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=false)
assert_contains "$out" "turbo-runner-consumer-needed=false"
assert_contains "$out" "runner-image-consumer-needed=false"
assert_contains "$out" "current-runner-image-needed=false"

out=$(assert_needed_case "guest input" \
  EVENT_NAME=pull_request \
  RELEASE_SKIP=false \
  METAL_HOSTS=dev-1 \
  CRATES_RUNNER_CONSUMER_NEEDED=true \
  RUNNER_IMAGE_INPUTS_CHANGED=true)
assert_contains "$out" "crates-runner-consumer-needed=true"
assert_contains "$out" "runner-image-inputs-changed=true"
assert_contains "$out" "current-runner-image-needed=true"

assert_fails "artifact-name requires TARGET" \
  HEAD_SHA=abc \
  JOB_REF=pr-123 \
  "$CONTEXT" artifact-name

assert_fails "artifact-name rejects unsupported TARGET" \
  HEAD_SHA=abc \
  JOB_REF=pr-123 \
  TARGET=powerpc-unknown-linux-musl \
  "$CONTEXT" artifact-name

out=$(run_clean HEAD_SHA=abc JOB_REF=pr-123 TARGET=aarch64-unknown-linux-musl "$CONTEXT" artifact-name)
assert_contains "$out" "artifact-name=runner-image-manifest-aarch64-unknown-linux-musl-abc-pr-123"

out=$(run_clean HEAD_SHA=abc JOB_REF=pr-123 TARGET=x86_64-unknown-linux-musl "$CONTEXT" artifact-name)
assert_contains "$out" "artifact-name=runner-image-manifest-x86_64-unknown-linux-musl-abc-pr-123"

assert_fails "ci-changed requires scope and base ref" "$CONTEXT" ci-changed
assert_fails "ci-changed rejects unsupported scope" "$CONTEXT" ci-changed android HEAD
assert_fails "ci-changed rejects invalid base ref" "$CONTEXT" ci-changed crates missing-base-ref
assert_fails "ci-changed rejects flag-like base ref" "$CONTEXT" ci-changed crates --stat

REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
python3 - "$REPO_ROOT" <<'PY'
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import yaml

root = Path(sys.argv[1])
context_rel = ".github/scripts/runner/runner-image-context.sh"
target_rel = ".github/scripts/runner/runner-image-target.sh"


def run(args, cwd, env=None):
    result = subprocess.run(args, cwd=cwd, env=env, text=True, capture_output=True)
    assert result.returncode == 0, f"{args}: stdout={result.stdout!r} stderr={result.stderr!r}"
    return result.stdout.strip()


def collect_workflow_closure(workflow_jobs_map, skip_scripts=()):
    """Collect transitive actions and .github/scripts files referenced by selected jobs."""
    actions = set()
    scripts = set()
    queue = []
    skip_scripts = set(skip_scripts)
    scripts_root = (root / ".github/scripts").resolve()

    def add_script_path(cand):
        if not cand.is_file():
            return
        resolved_abs = cand.resolve()
        try:
            resolved_abs.relative_to(scripts_root)
        except ValueError:
            return
        resolved = str(resolved_abs.relative_to(root.resolve()))
        if resolved not in scripts and resolved not in skip_scripts:
            scripts.add(resolved)
            queue.append(resolved)

    def scan_text(text, base_dir=None, *, scan_actions=False, file_suffix=""):
        if scan_actions:
            for action in re.findall(r"\./(\.github/actions/[A-Za-z0-9_/-]+)", text):
                action = action.rstrip("/")
                if action not in actions:
                    actions.add(action)
                    action_dir = root / action
                    if action_dir.is_dir():
                        for f in sorted(action_dir.rglob("*")):
                            if f.is_file():
                                scan_text(
                                    f.read_text(errors="ignore"),
                                    f.parent,
                                    scan_actions=f.suffix in (".yml", ".yaml"),
                                    file_suffix=f.suffix,
                                )
        for match in re.findall(r"\.github/scripts/[A-Za-z0-9_./-]+", text):
            add_script_path(root / match.rstrip("/"))
        if base_dir is not None:
            for rel_ref in re.findall(
                r"\$\{?(?:SCRIPT_DIR|script_dir)\}?(?:/\.\.)*/([A-Za-z0-9_./-]+\.(?:sh|py|mjs|cjs|env))",
                text,
            ):
                for cand in (base_dir / rel_ref, base_dir.parent / rel_ref, root / ".github/scripts" / rel_ref):
                    add_script_path(cand)
            for src_ref in re.findall(r"shellcheck source=([A-Za-z0-9_./-]+)", text):
                for cand in (root / src_ref, base_dir / src_ref, root / ".github/scripts" / src_ref):
                    add_script_path(cand)
            for js_ref in re.findall(r"""(?:from\s+|require\(\s*|import\(\s*)['"](\.[^'"]+)['"]""", text):
                add_script_path(base_dir / js_ref)
            if file_suffix == ".py":
                for mod in re.findall(r"^\s*(?:from|import)\s+([A-Za-z0-9_]+)", text, re.M):
                    for cand in (base_dir / f"{mod}.py", root / ".github/scripts" / f"{mod}.py"):
                        add_script_path(cand)
            for sib_ref in re.findall(
                r"(?:__file__|BASH_SOURCE\[0\]|dirname[^;\n]+).*?([A-Za-z0-9_./-]+\.(?:sh|py|mjs|cjs|env))",
                text,
            ):
                for cand in (base_dir / sib_ref, base_dir.parent / sib_ref, root / ".github/scripts" / sib_ref):
                    add_script_path(cand)

    for wf_rel, job_selector in workflow_jobs_map.items():
        wf_data = yaml.safe_load((root / wf_rel).read_text())
        jobs = wf_data.get("jobs", {})
        selected = set(jobs.keys()) if job_selector is None else job_selector(jobs)
        for job_name in sorted(selected):
            scan_text(yaml.dump(jobs[job_name]), scan_actions=True)

    while queue:
        script_rel = queue.pop(0)
        script_path = root / script_rel
        if script_path.is_file():
            text = script_path.read_text(errors="ignore")
            if script_rel == context_rel:
                # Strip path-classification case tables so excluded paths listed as data
                # are not mistaken for scripts executed by runner-image-context.sh.
                text = re.sub(
                    r"(?:ci_script_path_matches|ci_changed_path_matches)\(\)\s*\{.*?\n\}",
                    "",
                    text,
                    flags=re.S,
                )
            scan_text(text, script_path.parent, file_suffix=script_path.suffix)

    return sorted(actions), sorted(scripts)


def select_turbo_ci_jobs(jobs):
    """Select preflight plus all turbo.yml jobs gated on ci-changed/consumers and their downstream jobs."""
    tokens = (
        "ci-changed",
        "turbo-runner-consumer-needed",
        "playwright-runner-consumer-needed",
        "cli-e2e-consumer-needed",
    )
    direct = {
        name
        for name, job_def in jobs.items()
        if any(token in str(job_def.get("if", "")) for token in tokens)
    }
    closure = set(direct)
    changed = True
    while changed:
        changed = False
        for name, job_def in jobs.items():
            if name in closure or name == "ci-gate-turbo":
                continue
            needs = job_def.get("needs", [])
            if isinstance(needs, str):
                needs = [needs]
            if any(dep in closure for dep in needs):
                closure.add(name)
                changed = True
    closure.add("preflight")
    return closure


# 1. Verify wiring parity across all six CI change-detection sites.
wiring_checks = [
    (".github/workflows/crates.yml", "runner-image-context.sh ci-changed crates"),
    (".github/workflows/runner-image.yml", "runner-image-context.sh ci-changed turbo"),
    (".github/workflows/runner-image.yml", "runner-image-context.sh ci-changed crates"),
    (".github/workflows/runner-image.yml", "runner-image-context.sh ci-changed runner-image"),
    (".github/workflows/turbo.yml", "runner-image-context.sh ci-changed turbo"),
    (".github/scripts/checks/crates-coverage-needed.sh", "runner-image-context.sh\" ci-changed crates"),
]
for rel_path, expected_call in wiring_checks:
    content = (root / rel_path).read_text()
    assert expected_call in content, f"{rel_path} must delegate to {expected_call}"
    assert r"^\.github/scripts/" not in content, f"{rel_path} must not retain broad ^\\.github/scripts/ wildcard"

crates_cov_text = (root / ".github/scripts/checks/crates-coverage-needed.sh").read_text()
assert ".github/scripts/*" not in crates_cov_text, "crates-coverage-needed.sh must delegate .github/scripts/* to runner-image-context.sh"
runner_img_text = (root / ".github/workflows/runner-image.yml").read_text()
assert r"^\.github/scripts/runner/runner-binary-build/" not in runner_img_text, (
    "runner-image.yml image-inputs must not duplicate an inline script allowlist"
)

# 2. Verify every literal excluded .github/scripts/ path in runner-image-context.sh exists (anti-staleness).
context_text = (root / context_rel).read_text()
fn_match = re.search(r"ci_script_path_matches\(\)\s*\{(.*?)\n\}", context_text, re.S)
assert fn_match, "ci_script_path_matches function missing from runner-image-context.sh"
fn_code = "\n".join(
    line.split("#", 1)[0] for line in fn_match.group(1).splitlines()
)
literal_scripts = [
    s for s in sorted(set(re.findall(r"\.github/scripts/[A-Za-z0-9_./*-]+", fn_code)))
    if "*" not in s and not s.endswith("/")
]
assert literal_scripts, "expected explicit literal script entries in ci_script_path_matches"
for literal_script in literal_scripts:
    assert (root / literal_script).is_file(), (
        f"stale script path in runner-image-context.sh ci_script_path_matches: {literal_script}"
    )

# 3. Verify runner-firewall-contract-workflow-test.sh remains independently routed in crates.yml.
crates_wf_text = (root / ".github/workflows/crates.yml").read_text()
assert ".github/scripts/tests/runner-firewall-contract-workflow-test.sh" in crates_wf_text

# 4. Collect transitive action & script closures for crates, turbo, and runner-image.
universal_actions = {".github/actions/detect-release", ".github/actions/toolchain-init"}
crates_only_independent_tests = {".github/scripts/tests/runner-firewall-contract-workflow-test.sh"}
preflight_admission_scripts = {
    ".github/scripts/checks/check-pr-ci-capacity.sh",
    ".github/scripts/checks/detect-native-only.sh",
}

crates_actions, crates_scripts = collect_workflow_closure(
    {
        ".github/workflows/crates.yml": None,
        ".github/workflows/runner-image.yml": None,
        ".github/workflows/runner-image-architecture.yml": None,
    },
    skip_scripts=crates_only_independent_tests,
)
turbo_actions, turbo_scripts = collect_workflow_closure(
    {
        ".github/workflows/turbo.yml": select_turbo_ci_jobs,
        ".github/workflows/runner-image.yml": None,
        ".github/workflows/runner-image-architecture.yml": None,
    },
    skip_scripts=preflight_admission_scripts,
)
runner_image_actions, runner_image_scripts = collect_workflow_closure(
    {
        ".github/workflows/runner-image.yml": None,
        ".github/workflows/runner-image-architecture.yml": None,
    }
)

# 5. Exercise real runner-image-context.sh ci-changed in an isolated temp git repository.
with tempfile.TemporaryDirectory(prefix="runner-image-context-ci-changed-") as temporary:
    directory = Path(temporary)
    repo = directory / "repo"
    repo.mkdir()
    for rel in (context_rel, target_rel):
        dest = repo / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(root / rel, dest)
    script = repo / context_rel

    run(["git", "init", "-q", "--initial-branch=main"], repo)
    run(["git", "config", "user.name", "CI Context Fixture"], repo)
    run(["git", "config", "user.email", "ci-context@example.invalid"], repo)
    run(["git", "config", "maintenance.auto", "false"], repo)

    def commit():
        run(["git", "add", "-A"], repo)
        run(["git", "-c", "core.hooksPath=/dev/null", "commit", "-qm", "fixture"], repo)

    (repo / "README.md").write_text("baseline\n")
    commit()
    base = run(["git", "rev-parse", "HEAD"], repo)

    def eval_scopes(path, *, delete=False, move_to=None):
        run(["git", "reset", "--hard", base], repo)
        run(["git", "clean", "-fdq"], repo)
        target = repo / path
        if delete:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("baseline\n")
            commit()
            old_base = run(["git", "rev-parse", "HEAD"], repo)
            target.unlink()
            commit()
            ref = old_base
        elif move_to is not None:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("baseline\n")
            commit()
            old_base = run(["git", "rev-parse", "HEAD"], repo)
            dest = repo / move_to
            dest.parent.mkdir(parents=True, exist_ok=True)
            run(["git", "mv", path, move_to], repo)
            commit()
            ref = old_base
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            if path in (context_rel, target_rel):
                with target.open("a") as f:
                    f.write("\n# changed\n")
            else:
                target.write_text("changed\n")
            commit()
            ref = base
        # Invoke from outside the repo to verify repo_root resolution independent of cwd.
        return {
            scope: run(["bash", str(script), "ci-changed", scope, ref], directory) == "true"
            for scope in ("crates", "turbo", "runner-image")
        }

    # Empty diff -> false across all scopes.
    for scope in ("crates", "turbo", "runner-image"):
        assert run(["bash", str(script), "ci-changed", scope, base], directory) == "false"

    # Transitive closure guard: every consumed action & script must return True in its scope.
    closure_expectations = {}
    for scope, acts, scs in [
        ("crates", crates_actions, crates_scripts),
        ("turbo", turbo_actions, turbo_scripts),
        ("runner-image", runner_image_actions, runner_image_scripts),
    ]:
        for act in acts:
            if act in universal_actions:
                continue
            closure_expectations.setdefault(f"{act}/action.yml", set()).add(scope)
        for sc in scs:
            closure_expectations.setdefault(sc, set()).add(scope)

    for path, required_scopes in sorted(closure_expectations.items()):
        actual = eval_scopes(path)
        for scope in sorted(required_scopes):
            assert actual[scope] is True, (
                f"transitive closure omission: {path} is consumed by {scope} but ci-changed {scope} returned False"
            )

    # Behavioral matrix: unrelated scripts, scope-specific scripts, ansible, unknown fail-closed paths.
    cases = [
        ("README.md", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/tests/android-release-workflow-test.sh", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/tests/staging-workflow-test.sh", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/__tests__/verify-app-preview-ingress.test.mjs", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/release/publish-okou-app-assets.sh", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/release/resolve-production-rollback-target.sh", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/artifacts/cleanup-okou-app-artifacts.py", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/artifacts/upload-okou-app-artifact.sh", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/checks/check-action-pins.py", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/checks/classify-native-changes.sh", {"crates": False, "turbo": False, "runner-image": False}),
        (".github/scripts/deploy-discord-gateway.sh", {"crates": False, "turbo": False, "runner-image": False}),
        # Scope differentiation:
        (".github/scripts/release/browser-extension-registry.mjs", {"crates": False, "turbo": True, "runner-image": False}),
        (".github/scripts/release/resolve-browser-extension.mjs", {"crates": False, "turbo": True, "runner-image": False}),
        (".github/actions/web-api-env/action.yml", {"crates": False, "turbo": True, "runner-image": False}),
        (".github/scripts/api-worker-preview.cjs", {"crates": False, "turbo": True, "runner-image": False}),
        (".github/scripts/checks/install-subscription-usage-clis.sh", {"crates": False, "turbo": True, "runner-image": False}),
        (".github/scripts/checks/crates-coverage-needed.sh", {"crates": True, "turbo": False, "runner-image": False}),
        (".github/scripts/check-packaged-addon-control.sh", {"crates": True, "turbo": False, "runner-image": False}),
        (".github/workflows/turbo.yml", {"crates": False, "turbo": True, "runner-image": True}),
        (".github/workflows/crates.yml", {"crates": True, "turbo": True, "runner-image": True}),
        # Ansible wholesale (including tasks/templates/files previously missed by runner-image.yml):
        ("ansible/tasks/provision-runner-caddy.yml", {"crates": True, "turbo": True, "runner-image": True}),
        ("ansible/templates/runner-caddy.Caddyfile.j2", {"crates": True, "turbo": True, "runner-image": True}),
        ("ansible/files/reload-runner-caddy.py", {"crates": True, "turbo": True, "runner-image": True}),
        # Fail closed on unknown / brand-new .github/scripts/ paths and whitespace/newlines:
        (".github/scripts/new-shared-helper.sh", {"crates": True, "turbo": True, "runner-image": True}),
        (".github/scripts/checks/new-unknown-check.sh", {"crates": True, "turbo": True, "runner-image": True}),
        (".github/scripts/artifacts/new-unknown-artifact.sh", {"crates": True, "turbo": True, "runner-image": True}),
        (".github/scripts/runner/new-runner-script.sh", {"crates": True, "turbo": True, "runner-image": True}),
        (".github/scripts/checks/path with\nnewline.sh", {"crates": True, "turbo": True, "runner-image": True}),
    ]
    for path, expected in cases:
        actual = eval_scopes(path)
        assert actual == expected, f"{path}: expected={expected} actual={actual}"

    # Renames (--no-renames) and deletions preserve fail-closed classification.
    assert eval_scopes(".github/scripts/tests/staging-workflow-test.sh", move_to=".github/scripts/new-shared-helper.sh") == {
        "crates": True, "turbo": True, "runner-image": True
    }
    assert eval_scopes(".github/scripts/download-verified.sh", move_to="retired.txt") == {
        "crates": True, "turbo": True, "runner-image": True
    }
    assert eval_scopes(".github/scripts/download-verified.sh", delete=True) == {
        "crates": True, "turbo": True, "runner-image": True
    }

    # Failing git diff must propagate non-zero exit with empty stdout (fail closed).
    run(["git", "reset", "--hard", base], repo)
    bin_dir = directory / "bin"
    bin_dir.mkdir()
    fake_git = bin_dir / "git"
    fake_git.write_text(
        "#!/usr/bin/env bash\n"
        "set -euo pipefail\n"
        'if [[ "${3:-}" == diff ]]; then exit 37; fi\n'
        'exec "$CI_CONTEXT_REAL_GIT" "$@"\n'
    )
    fake_git.chmod(0o755)
    failed = subprocess.run(
        ["bash", str(script), "ci-changed", "crates", base],
        cwd=directory,
        env=os.environ | {"PATH": f"{bin_dir}:{os.environ['PATH']}", "CI_CONTEXT_REAL_GIT": shutil.which("git")},
        text=True,
        capture_output=True,
    )
    assert failed.returncode == 37 and not failed.stdout, failed

print(
    f"runner-image-context ci-changed guard: ok "
    f"({len(closure_expectations)} transitive closure paths, {len(cases)} behavioral cases)"
)
PY

echo "runner-image-context-test: ok"
