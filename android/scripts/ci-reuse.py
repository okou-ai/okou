#!/usr/bin/env python3
"""Deterministic Android input-tree hashing and verified merge_group CI reuse.

Contract:
- `hash [--commit COMMIT]`: print the SHA-256 hash of watched Android Git tree entries.
- `write-receipt --output-dir DIR`: write `android-ci-receipt-<hash>.json` for a trusted
  passing full `pull_request` or `merge_group` run and emit GitHub output key-values.
- `resolve --base BASE_SHA`: on non-release `merge_group` runs, look up and independently
  verify a recent passing trusted `Android` workflow run whose exact Git tree matches
  `HEAD`. Fails closed for reuse (emits `reused-ci=false`) on any miss, mismatch,
  API error, or timeout so callers fall back to normal full Android CI execution.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

WORKFLOW_PATH = ".github/workflows/android.yml"
RECEIPT_PREFIX = "android-ci-receipt-"
RECEIPT_SUFFIX = ".json"
RECEIPT_VERSION = 1
MAX_RECEIPT_BYTES = 4096
MAX_CANDIDATES = 5
LOCAL_ANCESTOR_LIMIT = 64
BUDGET_SECONDS = 24.0
COMMAND_TIMEOUT_SECONDS = 8.0

SHA_RE = re.compile(r"^[0-9a-f]{40}$")
HASH_RE = re.compile(r"^[0-9a-f]{64}$")
DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")
REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")

# Disjoint root pathspecs covering every path watched by android/scripts/ci-changed.sh
# plus workflow/action/cargo inputs directly executed by android.yml and android-node.yml.
# Keep aligned with android/scripts/ci-changed.sh (verified by android/scripts/ci-reuse.test.py).
LS_TREE_PATHS = (
    "android",
    "rust-toolchain.toml",
    ".cargo",
    "crates/.cargo",
    "crates/Cargo.toml",
    "crates/Cargo.lock",
    "crates/okou-node-android",
    "crates/okou-node/src",
    "crates/okou-node/build.rs",
    "crates/okou-node/Cargo.toml",
    "crates/ably-subscriber/src",
    "crates/ably-subscriber/build.rs",
    "crates/ably-subscriber/Cargo.toml",
    ".github/workflows/android.yml",
    ".github/workflows/android-node.yml",
    ".github/workflows/android-release-apk.yml",
    ".github/actions/detect-release",
    ".github/actions/setup-r2-sccache",
    ".github/actions/validate-android-wrapper",
    ".github/scripts/artifacts",
    ".github/scripts/download-verified.sh",
    ".github/scripts/r2_cache_core.py",
    ".github/scripts/runner/runner-binary-build/stabilize-ci-versions.py",
    ".github/scripts/report-sccache-stats.sh",
    ".github/scripts/checks/changed-base-ref.sh",
    ".github/scripts/checks/android_launcher.py",
    "ios/Okou/Resources/Fonts",
    "turbo/packages/api-contracts/src/validators/fixtures",
)

REQUIRED_ANCHOR_PATHS = frozenset(
    {
        "android/version.txt",
        WORKFLOW_PATH,
    }
)

SHALLOW_DISCOVERY_STEP = "Verify dependency discovery with shallow history"
NODE_PROBE_STEP = "Probe prebuilt native libraries in R2"
NODE_FETCH_STEP = "Fetch native libraries built for this run"
NODE_R2_RESTORE_STEP = "Restore prebuilt native libraries from R2"
NODE_MATRIX_PREFIX = "node / build ("
NODE_MATRIX_STEPS = ("Validate immutable source",)

REQUIRED_SINGLETON_JOBS = {
    "detect": (
        "Verify generated Android palette",
        "Select Android checks",
        "Verify Android CI scripts",
        "Validate Gradle Wrapper",
    ),
    "module-tests": (
        "Run Spotless and module tests",
        "Check core JVM test class size",
    ),
    "lint": ("Run source checks and Debug lint",),
    "release-smoke-apk": ("Smoke-test the optimized Release APK",),
    "release-smoke-aab": ("Smoke-test the optimized Play AAB",),
    "ci-gate-android": (
        "Validate CI results",
        "Verify complete Debug JVM coverage",
        "Verify complete Debug device coverage",
    ),
}

REQUIRED_MATRIX_FAMILIES = {
    "feature-tests (": (
        "Run feature module tests",
        "Check feature JVM test class size",
    ),
    "app-jvm-tests (": (
        "Run Debug JVM test shard",
        "Check JVM test class size",
    ),
    "instrumentation (": ("Run Debug device test shard",),
}


def log(message: str) -> None:
    print(f"ci-reuse: {message}", file=sys.stderr)


def parse_positive_int(raw: str, label: str) -> int:
    if not raw or not raw.isdigit():
        raise ValueError(f"{label} must be a positive integer")
    value = int(raw)
    if value < 1:
        raise ValueError(f"{label} must be a positive integer")
    return value


def is_positive_int(value: object) -> bool:
    return type(value) is int and value >= 1


def is_dependabot_login(login: object) -> bool:
    return isinstance(login, str) and login.lower() == "dependabot[bot]"


def is_watched_input(path: str) -> bool:
    lower = path.lower()
    if path.startswith("android/") and lower.endswith(".md"):
        return False
    if path.startswith("ios/Okou/Resources/Fonts/") and lower.endswith(".md"):
        return False
    if path.startswith(".github/scripts/artifacts/"):
        return path.endswith("okou-android-apk.sh") or path.endswith(
            "okou-android-aab.sh"
        )
    return True


def remaining_timeout(deadline: float | None) -> float:
    if deadline is None:
        return COMMAND_TIMEOUT_SECONDS
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("Android CI reuse lookup exceeded time budget")
    return min(COMMAND_TIMEOUT_SECONDS, remaining)


def run_bytes(args: list[str], *, deadline: float | None = None) -> bytes:
    result = subprocess.run(
        args,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=remaining_timeout(deadline),
        check=False,
    )
    if result.returncode != 0:
        stderr = result.stderr.decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"Command failed ({args[0]}): {stderr or result.returncode}")
    return result.stdout


def run_text(args: list[str], *, deadline: float | None = None) -> str:
    return run_bytes(args, deadline=deadline).decode("utf-8").strip()


def gh_bytes(route: str, *extra: str, deadline: float | None = None) -> bytes:
    return run_bytes(["gh", "api", route, *extra], deadline=deadline)


def gh_json(route: str, *extra: str, deadline: float | None = None):
    raw = gh_bytes(route, *extra, deadline=deadline)
    return json.loads(raw.decode("utf-8"))


def compute_input_tree_hash(commit: str, *, deadline: float | None = None) -> str:
    if commit != "HEAD" and not SHA_RE.fullmatch(commit):
        raise ValueError(f"Expected HEAD or 40-hex commit SHA, got {commit!r}")
    raw = run_bytes(
        ["git", "ls-tree", "-r", "-z", commit, "--", *LS_TREE_PATHS],
        deadline=deadline,
    )
    entries = []
    seen_paths = set()
    for record in raw.split(b"\0"):
        if not record:
            continue
        header, raw_path = record.split(b"\t", 1)
        mode, kind, oid = header.decode("ascii").split(" ")
        path = raw_path.decode("utf-8")
        if not is_watched_input(path):
            continue
        if kind != "blob" or mode not in ("100644", "100755"):
            raise ValueError(f"Unsupported Android input entry ({mode} {kind}): {path}")
        if not SHA_RE.fullmatch(oid):
            raise ValueError(f"Invalid Git object ID for {path}: {oid!r}")
        if path in seen_paths:
            raise ValueError(f"Duplicate Git tree entry: {path}")
        seen_paths.add(path)
        entries.append([path, mode, oid])
    missing_anchors = sorted(REQUIRED_ANCHOR_PATHS - seen_paths)
    if missing_anchors:
        raise ValueError(f"Missing required Android input anchors: {missing_anchors}")
    entries.sort()
    payload = json.dumps(
        {"version": RECEIPT_VERSION, "entries": entries},
        separators=(",", ":"),
        ensure_ascii=False,
    ).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


def receipt_name(tree_hash: str) -> str:
    if not HASH_RE.fullmatch(tree_hash):
        raise ValueError(f"Invalid input tree hash: {tree_hash!r}")
    return f"{RECEIPT_PREFIX}{tree_hash}{RECEIPT_SUFFIX}"


def canonical_json_bytes(value: dict) -> bytes:
    return (
        json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
        + "\n"
    ).encode("utf-8")


def write_receipt(output_dir: str) -> None:
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    if not REPO_RE.fullmatch(repo):
        raise ValueError(f"Invalid GITHUB_REPOSITORY: {repo!r}")
    event = os.environ.get("GITHUB_EVENT_NAME", "")
    if event not in ("pull_request", "merge_group"):
        raise ValueError(f"Unsupported event for receipt: {event!r}")
    env_sha = os.environ.get("GITHUB_SHA", "")
    if not SHA_RE.fullmatch(env_sha):
        raise ValueError(f"Invalid GITHUB_SHA: {env_sha!r}")
    head_sha = run_text(["git", "rev-parse", "HEAD"])
    if head_sha != env_sha:
        raise ValueError(f"HEAD ({head_sha}) does not match GITHUB_SHA ({env_sha})")
    run_id = parse_positive_int(os.environ.get("GITHUB_RUN_ID", ""), "GITHUB_RUN_ID")
    run_attempt = parse_positive_int(
        os.environ.get("GITHUB_RUN_ATTEMPT", ""), "GITHUB_RUN_ATTEMPT"
    )
    directory = Path(output_dir)
    if directory.is_symlink() or not directory.is_dir():
        raise ValueError(f"Output directory must be an existing non-symlink dir: {output_dir}")
    tree_hash = compute_input_tree_hash(head_sha)
    name = receipt_name(tree_hash)
    target = directory / name
    if target.is_symlink():
        raise ValueError(f"Refusing to write receipt through symlink: {target}")
    payload = {
        "version": RECEIPT_VERSION,
        "repository": repo,
        "event": event,
        "commitSha": head_sha,
        "runId": run_id,
        "runAttempt": run_attempt,
        "inputTreeSha256": tree_hash,
    }
    target.write_bytes(canonical_json_bytes(payload))
    print(f"artifact-name={name}")
    print(f"artifact-path={target.resolve()}")
    print(f"input-tree-sha256={tree_hash}")


def has_local_commit(sha: str, *, deadline: float) -> bool:
    """Check local commit presence without triggering promisor lazy fetches."""
    result = subprocess.run(
        ["git", "rev-list", "--max-count=1", "--missing=allow-promisor", sha],
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        timeout=remaining_timeout(deadline),
        check=False,
    )
    return (
        result.returncode == 0
        and result.stdout.decode("ascii", errors="ignore").strip() == sha
    )


def ensure_commit(sha: str, *, deadline: float) -> None:
    if not SHA_RE.fullmatch(sha):
        raise ValueError(f"Invalid commit SHA: {sha!r}")
    if has_local_commit(sha, deadline=deadline):
        return
    run_bytes(
        [
            "git",
            "-c",
            "protocol.version=2",
            "fetch",
            "--no-tags",
            "--no-recurse-submodules",
            "--depth=1",
            "--filter=blob:none",
            "origin",
            sha,
        ],
        deadline=deadline,
    )
    if not has_local_commit(sha, deadline=deadline):
        raise RuntimeError(f"Fetched object {sha} is not a commit")


def commit_parents(sha: str, *, deadline: float) -> list[str]:
    """Read raw commit parents directly so --depth=1 shallow grafts do not hide them."""
    raw = run_bytes(["git", "cat-file", "commit", sha], deadline=deadline)
    header = raw.split(b"\n\n", 1)[0]
    parents = []
    for line in header.split(b"\n"):
        if line.startswith(b"parent "):
            parent = line[len(b"parent ") :].decode("ascii")
            if not SHA_RE.fullmatch(parent):
                raise ValueError(f"Malformed parent SHA in {sha}: {parent!r}")
            parents.append(parent)
    return parents


def is_ancestor_of(repo: str, ancestor: str, descendant: str, *, deadline: float) -> bool:
    if ancestor == descendant:
        return True
    # Walk only local shallow commits without triggering an unbounded promisor fetch;
    # older ancestors fall through directly to GitHub's compare API.
    local = subprocess.run(
        [
            "git",
            "rev-list",
            f"--max-count={LOCAL_ANCESTOR_LIMIT}",
            "--missing=allow-promisor",
            descendant,
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        timeout=remaining_timeout(deadline),
        check=False,
    )
    if (
        local.returncode == 0
        and ancestor in local.stdout.decode("ascii", errors="ignore").splitlines()
    ):
        return True
    compare = gh_json(
        f"repos/{repo}/compare/{ancestor}...{descendant}?per_page=1",
        deadline=deadline,
    )
    return (
        isinstance(compare, dict)
        and compare.get("status") in ("ahead", "identical")
        and compare.get("behind_by") == 0
    )


def commit_is_dependabot(repo: str, sha: str, *, deadline: float) -> bool:
    info = gh_json(f"repos/{repo}/commits/{sha}", deadline=deadline)
    if not isinstance(info, dict):
        return True
    for field in ("author", "committer"):
        user = info.get(field)
        if isinstance(user, dict) and is_dependabot_login(user.get("login")):
            return True
    git_commit = info.get("commit")
    if not isinstance(git_commit, dict):
        return True
    for field in ("author", "committer"):
        party = git_commit.get(field)
        if isinstance(party, dict):
            for key in ("name", "email"):
                val = party.get(key)
                if isinstance(val, str) and "dependabot[bot]" in val.lower():
                    return True
    return False


def step_succeeded(job: dict, step_name: str) -> bool:
    steps = job.get("steps")
    if not isinstance(steps, list):
        return False
    return any(
        isinstance(step, dict)
        and step.get("name") == step_name
        and step.get("status") == "completed"
        and step.get("conclusion") == "success"
        for step in steps
    )


def verify_jobs(
    repo: str,
    run_id: int,
    run_attempt: int,
    *,
    require_shallow: bool,
    deadline: float,
) -> None:
    pages = gh_json(
        f"repos/{repo}/actions/runs/{run_id}/attempts/{run_attempt}/jobs?per_page=100",
        "--paginate",
        "--slurp",
        deadline=deadline,
    )
    if not isinstance(pages, list) or not pages:
        raise ValueError("Jobs API returned no pages")
    jobs = []
    for page in pages:
        if not isinstance(page, dict) or not isinstance(page.get("jobs"), list):
            raise ValueError("Malformed jobs API page")
        jobs.extend(job for job in page["jobs"] if isinstance(job, dict))

    singleton_jobs: dict[str, dict] = {}
    for job_name, required_steps in REQUIRED_SINGLETON_JOBS.items():
        matches = [job for job in jobs if job.get("name") == job_name]
        if len(matches) != 1:
            raise ValueError(f"Expected 1 {job_name} job, found {len(matches)}")
        job = matches[0]
        if job.get("status") != "completed" or job.get("conclusion") != "success":
            raise ValueError(
                f"Job {job_name} did not succeed (status={job.get('status')}, conclusion={job.get('conclusion')})"
            )
        steps_to_check = list(required_steps)
        if job_name == "module-tests" and require_shallow:
            steps_to_check.append(SHALLOW_DISCOVERY_STEP)
        for step_name in steps_to_check:
            if not step_succeeded(job, step_name):
                raise ValueError(f"Job {job_name} did not pass required step {step_name!r}")
        singleton_jobs[job_name] = job

    matrix_jobs: dict[str, list[dict]] = {}
    for prefix, required_steps in REQUIRED_MATRIX_FAMILIES.items():
        matches = [
            job
            for job in jobs
            if isinstance(job.get("name"), str)
            and job["name"].startswith(prefix)
            and job["name"].endswith(")")
        ]
        if not matches:
            raise ValueError(f"Missing required matrix jobs matching {prefix!r}")
        seen_names = set()
        for job in matches:
            name = job["name"]
            if name in seen_names:
                raise ValueError(f"Duplicate matrix job name {name!r}")
            seen_names.add(name)
            if job.get("status") != "completed" or job.get("conclusion") != "success":
                raise ValueError(
                    f"Matrix job {name!r} did not succeed "
                    f"(status={job.get('status')}, conclusion={job.get('conclusion')})"
                )
            for step_name in required_steps:
                if not step_succeeded(job, step_name):
                    raise ValueError(
                        f"Matrix job {name!r} did not pass required step {step_name!r}"
                    )
        matrix_jobs[prefix] = matches

    node_matrix_jobs = [
        job
        for job in jobs
        if isinstance(job.get("name"), str)
        and job["name"].startswith(NODE_MATRIX_PREFIX)
        and job["name"].endswith(")")
    ]
    node_singleton_jobs = [job for job in jobs if job.get("name") == "node"]
    native_consumers = [
        singleton_jobs["release-smoke-apk"],
        singleton_jobs["release-smoke-aab"],
        *matrix_jobs["instrumentation ("],
    ]
    if node_matrix_jobs:
        if node_singleton_jobs:
            raise ValueError("Unexpected skipped node job alongside node / build matrix jobs")
        seen_node_names = set()
        for job in node_matrix_jobs:
            name = job["name"]
            if name in seen_node_names:
                raise ValueError(f"Duplicate matrix job name {name!r}")
            seen_node_names.add(name)
            if job.get("status") != "completed" or job.get("conclusion") != "success":
                raise ValueError(
                    f"Matrix job {name!r} did not succeed "
                    f"(status={job.get('status')}, conclusion={job.get('conclusion')})"
                )
            for step_name in NODE_MATRIX_STEPS:
                if not step_succeeded(job, step_name):
                    raise ValueError(
                        f"Matrix job {name!r} did not pass required step {step_name!r}"
                    )
        required_consumer_step = NODE_FETCH_STEP
    else:
        if (
            len(node_singleton_jobs) != 1
            or node_singleton_jobs[0].get("status") != "completed"
            or node_singleton_jobs[0].get("conclusion") != "skipped"
        ):
            raise ValueError(
                "Missing successful node / build matrix or skipped node R2 fast path"
            )
        if not step_succeeded(singleton_jobs["detect"], NODE_PROBE_STEP):
            raise ValueError(
                f"Job detect did not pass required step {NODE_PROBE_STEP!r} for R2 node fast path"
            )
        required_consumer_step = NODE_R2_RESTORE_STEP

    for consumer in native_consumers:
        if not step_succeeded(consumer, required_consumer_step):
            raise ValueError(
                f"Job {consumer.get('name')!r} did not pass required step {required_consumer_step!r}"
            )


def verify_candidate(
    artifact: dict,
    *,
    repo: str,
    target_hash: str,
    base_sha: str,
    require_shallow: bool,
    deadline: float,
) -> tuple[int, int, str, str]:
    artifact_id = artifact["id"]
    size = artifact.get("size_in_bytes")
    if not is_positive_int(size) or size > MAX_RECEIPT_BYTES:
        raise ValueError(f"Invalid receipt size: {size!r}")
    digest_header = artifact.get("digest")
    if not isinstance(digest_header, str) or not DIGEST_RE.fullmatch(digest_header):
        raise ValueError(f"Missing or invalid artifact digest: {digest_header!r}")

    raw = gh_bytes(f"repos/{repo}/actions/artifacts/{artifact_id}/zip", deadline=deadline)
    if len(raw) != size:
        raise ValueError(f"Receipt byte length mismatch ({len(raw)} != {size})")
    actual_digest = "sha256:" + hashlib.sha256(raw).hexdigest()
    if actual_digest != digest_header:
        raise ValueError("Receipt SHA-256 digest mismatch")

    receipt = json.loads(raw.decode("utf-8"))
    if not isinstance(receipt, dict):
        raise ValueError("Receipt JSON must be an object")
    workflow_run = artifact["workflow_run"]
    if (
        type(receipt.get("version")) is not int
        or receipt["version"] != RECEIPT_VERSION
        or receipt.get("repository") != repo
        or receipt.get("event") not in ("pull_request", "merge_group")
        or receipt.get("inputTreeSha256") != target_hash
        or not is_positive_int(receipt.get("runId"))
        or receipt["runId"] != workflow_run["id"]
        or not is_positive_int(receipt.get("runAttempt"))
        or not isinstance(receipt.get("commitSha"), str)
        or not SHA_RE.fullmatch(receipt["commitSha"])
    ):
        raise ValueError("Receipt fields failed schema or identity validation")

    run_id = receipt["runId"]
    run_attempt = receipt["runAttempt"]
    commit_sha = receipt["commitSha"]
    event = receipt["event"]

    run = gh_json(
        f"repos/{repo}/actions/runs/{run_id}/attempts/{run_attempt}",
        deadline=deadline,
    )
    if not isinstance(run, dict):
        raise ValueError("Malformed workflow run payload")
    if (
        run.get("id") != run_id
        or run.get("run_attempt") != run_attempt
        or (run.get("repository") or {}).get("full_name") != repo
        or (run.get("head_repository") or {}).get("full_name") != repo
        or workflow_run.get("head_sha") != run.get("head_sha")
        or workflow_run.get("head_branch") != run.get("head_branch")
        or run.get("path") != WORKFLOW_PATH
        or run.get("event") != event
        or run.get("status") != "completed"
        or run.get("conclusion") != "success"
    ):
        raise ValueError("Workflow run metadata failed trust boundary checks")
    if is_dependabot_login((run.get("actor") or {}).get("login")) or is_dependabot_login(
        (run.get("triggering_actor") or {}).get("login")
    ):
        raise ValueError("Rejecting Dependabot-triggered workflow run")

    head_branch = run.get("head_branch") or ""
    if not isinstance(head_branch, str) or head_branch.startswith("dependabot/"):
        raise ValueError("Rejecting Dependabot or invalid head_branch")

    if event == "merge_group":
        if not head_branch.startswith("gh-readonly-queue/main/"):
            raise ValueError(f"Unexpected merge_group branch: {head_branch!r}")
        if run.get("head_sha") != commit_sha:
            raise ValueError("merge_group commitSha does not match workflow_run head_sha")
        ensure_commit(commit_sha, deadline=deadline)
    else:
        if not head_branch:
            raise ValueError("pull_request run is missing head_branch")
        run_head_sha = run.get("head_sha")
        if not isinstance(run_head_sha, str) or not SHA_RE.fullmatch(run_head_sha):
            raise ValueError("pull_request run is missing valid head_sha")
        repo_id = (run.get("repository") or {}).get("id")
        pulls = run.get("pull_requests")
        if isinstance(pulls, list) and pulls:
            matching_pr = is_positive_int(repo_id) and any(
                isinstance(pr, dict)
                and (pr.get("base") or {}).get("ref") == "main"
                and (pr.get("head") or {}).get("ref") == head_branch
                and ((pr.get("head") or {}).get("repo") or {}).get("id") == repo_id
                for pr in pulls
            )
            if not matching_pr:
                raise ValueError("pull_request run does not match a same-repo PR targeting main")
        if commit_is_dependabot(repo, run_head_sha, deadline=deadline):
            raise ValueError("Rejecting Dependabot-authored PR head commit")
        ensure_commit(commit_sha, deadline=deadline)
        parents = commit_parents(commit_sha, deadline=deadline)
        if len(parents) != 2 or parents[1] != run_head_sha:
            raise ValueError(
                "pull_request commitSha is not a 2-parent merge commit for workflow_run head_sha"
            )
        if not is_ancestor_of(repo, parents[0], base_sha, deadline=deadline):
            raise ValueError(
                "pull_request merge commit base parent is not an ancestor of merge_group base"
            )

    actual_hash = compute_input_tree_hash(commit_sha, deadline=deadline)
    if actual_hash != target_hash:
        raise ValueError(
            f"Candidate commit {commit_sha} tree hash {actual_hash} != target {target_hash}"
        )

    verify_jobs(
        repo,
        run_id,
        run_attempt,
        require_shallow=require_shallow,
        deadline=deadline,
    )
    return run_id, run_attempt, commit_sha, event


def emit_miss() -> None:
    print("reused-ci=false")
    print("reused-run-id=")
    print("reused-sha=")


def resolve(base_sha: str) -> None:
    deadline = time.monotonic() + BUDGET_SECONDS
    try:
        if os.environ.get("GITHUB_EVENT_NAME") != "merge_group":
            raise ValueError("Reuse lookup is restricted to merge_group events")
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        if not REPO_RE.fullmatch(repo):
            raise ValueError(f"Invalid GITHUB_REPOSITORY: {repo!r}")
        current_sha = os.environ.get("GITHUB_SHA", "")
        if not SHA_RE.fullmatch(current_sha):
            raise ValueError(f"Invalid GITHUB_SHA: {current_sha!r}")
        head_sha = run_text(["git", "rev-parse", "HEAD"], deadline=deadline)
        if head_sha != current_sha:
            raise ValueError(f"HEAD ({head_sha}) does not match GITHUB_SHA ({current_sha})")
        if not SHA_RE.fullmatch(base_sha):
            raise ValueError(f"Invalid --base SHA: {base_sha!r}")
        if not has_local_commit(base_sha, deadline=deadline):
            raise ValueError(f"Base commit {base_sha} is not present locally")
        ancestor_check = subprocess.run(
            ["git", "merge-base", "--is-ancestor", base_sha, "HEAD"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=remaining_timeout(deadline),
            check=False,
        )
        if ancestor_check.returncode != 0:
            raise ValueError(f"Base commit {base_sha} is not an ancestor of HEAD")
        current_run_id = parse_positive_int(
            os.environ.get("GITHUB_RUN_ID", ""), "GITHUB_RUN_ID"
        )
        shallow_raw = os.environ.get("SHALLOW_DISCOVERY", "")
        if shallow_raw not in ("true", "false"):
            raise ValueError(f"SHALLOW_DISCOVERY must be true or false, got {shallow_raw!r}")
        require_shallow = shallow_raw == "true"

        target_hash = compute_input_tree_hash("HEAD", deadline=deadline)
        expected_name = receipt_name(target_hash)
        listing = gh_json(
            f"repos/{repo}/actions/artifacts?name={expected_name}&per_page=100",
            deadline=deadline,
        )
        raw_artifacts = listing.get("artifacts") if isinstance(listing, dict) else None
        if not isinstance(raw_artifacts, list):
            raise ValueError("Malformed artifacts API response")

        candidates = []
        for artifact in raw_artifacts:
            if not isinstance(artifact, dict):
                continue
            if artifact.get("name") != expected_name or artifact.get("expired") is not False:
                continue
            workflow_run = artifact.get("workflow_run")
            if not isinstance(workflow_run, dict):
                continue
            if not is_positive_int(artifact.get("id")) or not is_positive_int(
                workflow_run.get("id")
            ):
                continue
            if workflow_run["id"] == current_run_id:
                continue
            if (
                workflow_run.get("repository_id") is None
                or workflow_run.get("repository_id") != workflow_run.get("head_repository_id")
            ):
                continue
            candidates.append(artifact)

        candidates.sort(
            key=lambda item: (str(item.get("created_at") or ""), item["id"]),
            reverse=True,
        )

        for artifact in candidates[:MAX_CANDIDATES]:
            if time.monotonic() >= deadline:
                log("Time budget reached before inspecting remaining candidates.")
                break
            try:
                run_id, run_attempt, commit_sha, event = verify_candidate(
                    artifact,
                    repo=repo,
                    target_hash=target_hash,
                    base_sha=base_sha,
                    require_shallow=require_shallow,
                    deadline=deadline,
                )
            except Exception as exc:
                run_ref = (artifact.get("workflow_run") or {}).get("id")
                log(f"Skipping candidate artifact {artifact.get('id')} (run {run_ref}): {exc}")
                continue
            log(
                f"Reusing verified Android CI from {event} run {run_id} "
                f"(attempt {run_attempt}) at {commit_sha} (tree {target_hash[:12]})"
            )
            print("reused-ci=true")
            print(f"reused-run-id={run_id}")
            print(f"reused-sha={commit_sha}")
            return

        log(f"No verified Android CI receipt matched tree {target_hash[:12]}; running full checks.")
    except Exception as exc:
        log(f"Reuse lookup fell back to full checks: {exc}")
    emit_miss()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)

    hash_cmd = subparsers.add_parser("hash", help="Print the Android input-tree SHA-256 hash.")
    hash_cmd.add_argument("--commit", default="HEAD", help="Git commit SHA or HEAD.")

    receipt_cmd = subparsers.add_parser(
        "write-receipt", help="Write a verified Android CI receipt JSON for HEAD."
    )
    receipt_cmd.add_argument("--output-dir", required=True, help="Directory for the receipt file.")

    resolve_cmd = subparsers.add_parser(
        "resolve", help="Resolve a verified prior Android CI run for the current merge_group."
    )
    resolve_cmd.add_argument("--base", required=True, help="MERGE_GROUP_BASE_SHA (40-hex).")

    args = parser.parse_args(argv)
    if args.command == "hash":
        print(compute_input_tree_hash(args.commit))
    elif args.command == "write-receipt":
        write_receipt(args.output_dir)
    elif args.command == "resolve":
        resolve(args.base)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
