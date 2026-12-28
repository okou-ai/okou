#!/usr/bin/env python3
"""Exact-input iOS test evidence and immutable archive promotion protocol."""

import argparse
import hashlib
import io
import json
import os
import platform
import re
import subprocess
import tarfile
import time
import tomllib
import urllib.parse
from pathlib import Path, PurePosixPath

INPUT_PATHS = (
    "ios",
    ".github/workflows/ios.yml",
    ".github/workflows/ios-simulator.yml",
    ".github/workflows/ios-build-cache.yml",
    ".github/actions/setup-ios-build-cache",
    ".github/workflows/ios-archive-proof.yml",
    ".github/workflows/release-please.yml",
    ".github/scripts/checks/changed-base-ref.sh",
    "release-please-config.json",
)
SEMVER = r"[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?"
VERSION_LINE = re.compile(
    rb"(?m)^(MARKETING_VERSION = )"
    + SEMVER.encode()
    + rb"( // x-release-please-version)$"
)
LINT_STEP = "Lint owned Swift sources"
RELEASE_STEP = "Save release check selection"
TEST_STEP = "Build app and run isolated simulator tests"
PACKAGE_STEP = "Run isolated Swift package tests"
ARCHIVE_STEP = "Build unsigned device Release archive"
NATIVE_RECEIPT = "Verify sea-mini-1 lint and both test suites"
NATIVE_JOBS = {
    ARCHIVE_STEP: "build-archive",
    RELEASE_STEP: "ci-gate-ios",
    LINT_STEP: "swiftlint",
    TEST_STEP: "build-test",
    PACKAGE_STEP: "test-packages",
}
PENDING_STATUSES = ("queued", "pending", "in_progress")
TERMINAL_RUNS = {}
TERMINAL_JOBS = {}


def command(*args):
    return subprocess.check_output(args, text=True).strip()


def git_bytes(*args):
    return subprocess.check_output(["git", *args])


def digest(data):
    return hashlib.sha256(data).hexdigest()


def file_digest(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def json_bytes(value):
    return (json.dumps(value, sort_keys=True, indent=2) + "\n").encode()


def write_json(path, value):
    path.write_bytes(json_bytes(value))


def read_json(path):
    return json.loads(path.read_bytes())


def toolchain():
    return {
        "xcode": command("xcodebuild", "-version"),
        "deviceSDK": command("xcrun", "--sdk", "iphoneos", "--show-sdk-build-version"),
        "simulatorSDK": command(
            "xcrun", "--sdk", "iphonesimulator", "--show-sdk-build-version"
        ),
        "architecture": platform.machine(),
        "testDestination": os.environ["IOS_TEST_DESTINATION"],
    }


def pinned_toolchain():
    return {
        "xcode": os.environ["IOS_EXPECTED_XCODE"],
        "deviceSDK": os.environ["IOS_EXPECTED_SDK_BUILD"],
        "simulatorSDK": os.environ["IOS_EXPECTED_SDK_BUILD"],
        "architecture": "arm64",
        "testDestination": os.environ["IOS_TEST_DESTINATION"],
    }


def is_excluded_ios_doc(path):
    return path.startswith("ios/") and path.lower().endswith(".md")


def inputs(commit, tools):
    entries = git_bytes("ls-tree", "-r", "-z", commit, "--", *INPUT_PATHS).split(b"\0")
    files = []
    for entry in entries:
        if not entry:
            continue
        header, raw_path = entry.split(b"\t", 1)
        mode, kind, oid = header.decode().split()
        path = raw_path.decode()
        if is_excluded_ios_doc(path):
            continue
        if kind != "blob" or mode not in ("100644", "100755"):
            raise ValueError(f"Unsupported promotion input: {path}")
        files.append((path, mode, oid.encode()))
    # One Git process reads every blob, including binary assets and repeated OIDs.
    blobs = io.BytesIO(
        subprocess.check_output(
            ["git", "cat-file", "--batch"],
            input=b"".join(oid + b"\n" for _, _, oid in files),
        )
    )
    sources = []
    for path, mode, oid in files:
        header = blobs.readline().split()
        if len(header) != 3 or header[:2] != [oid, b"blob"]:
            raise ValueError(f"Invalid promotion input blob: {path}")
        data = blobs.read(int(header[2]))
        if blobs.read(1) != b"\n":
            raise ValueError(f"Truncated promotion input blob: {path}")
        if path == "ios/version.txt":
            if not re.fullmatch(SEMVER, data.decode().strip()):
                raise ValueError("Invalid iOS release version")
            data = b"<release-version>\n"
        elif path == "ios/Config/Shared.xcconfig":
            data, count = VERSION_LINE.subn(rb"\1<release-version>\2", data)
            if count != 1:
                raise ValueError(
                    "Expected exactly one release-please marketing version"
                )
        sources.append([path, mode, digest(data)])
    if not any(entry[0] == "ios/version.txt" for entry in sources):
        raise ValueError("Missing iOS promotion inputs")
    # The release version is bundle metadata stamped at promotion, so compiled
    # archives and executed tests share one version-normalized identity.
    identity = digest(json_bytes([sources, tools]))
    return {
        "version": 1,
        "toolchain": tools,
        "archiveInputSha256": identity,
        "testInputSha256": identity,
    }


def ensure_commit(sha):
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError("Expected a full builder commit SHA")
    result = subprocess.run(
        ["git", "cat-file", "-e", f"{sha}^{{commit}}"], capture_output=True, check=False
    )
    if result.returncode:
        subprocess.run(
            ["git", "fetch", "--no-tags", "--depth=1", "origin", sha], check=True
        )


def version_only(before, after):
    before, after = dict(before), dict(after)
    old, new = before.pop("version", None), after.pop("version", None)
    return bool(
        isinstance(old, str)
        and isinstance(new, str)
        and re.fullmatch(SEMVER, old)
        and re.fullmatch(SEMVER, new)
        and before == after
    )


def release_target(base):
    """Find the queue entry that bumped iOS, including in a batched push."""
    if not re.fullmatch(r"[0-9a-f]{40}", base):
        raise ValueError("Expected the previous main SHA")
    command("git", "merge-base", "--is-ancestor", base, "HEAD")
    commits = command("git", "rev-list", "--first-parent", f"{base}..HEAD")
    target = ""
    for sha in commits.splitlines():
        if not git_bytes(
            "diff",
            "--no-renames",
            "--name-only",
            f"{sha}^",
            sha,
            "--",
            "ios/version.txt",
        ):
            continue
        if target or not command("git", "log", "-1", "--format=%s", sha).startswith(
            "chore: release"
        ):
            raise ValueError("Unexpected or ambiguous iOS version change in push")
        target = sha
    return target


def release_only(base):
    """Conservative whole-group allowlist; unknown metadata changes run tests."""
    command("git", "merge-base", "--is-ancestor", base, "HEAD")
    packages = json.loads(git_bytes("show", f"{base}:release-please-config.json"))[
        "packages"
    ]
    changes = git_bytes(
        "diff", "--no-renames", "--name-only", "-z", base, "HEAD"
    ).split(b"\0")
    changed = [path.decode() for path in changes if path]
    if not changed:
        return False
    for path in changed:
        # No additions, deletions, mode changes, or renames can be version-only.
        old_entry = git_bytes("ls-tree", base, "--", path).split()
        new_entry = git_bytes("ls-tree", "HEAD", "--", path).split()
        if not old_entry or not new_entry or old_entry[:2] != new_entry[:2]:
            return False
        before = git_bytes("show", f"{base}:{path}")
        after = git_bytes("show", f"HEAD:{path}")
        if path in {f"{package}/CHANGELOG.md" for package in packages}:
            continue
        if path == ".release-please-manifest.json":
            old, new = json.loads(before), json.loads(after)
            if old.keys() == new.keys() and all(
                key in packages
                and re.fullmatch(SEMVER, old[key])
                and re.fullmatch(SEMVER, new[key])
                for key in old
            ):
                continue
        if path == "ios/Config/Shared.xcconfig":
            old, old_count = VERSION_LINE.subn(rb"\1<release-version>\2", before)
            new, new_count = VERSION_LINE.subn(rb"\1<release-version>\2", after)
            if old_count == new_count == 1 and old == new:
                continue
        for package, config in packages.items():
            if (
                config["release-type"] == "simple"
                and path == f"{package}/{config.get('version-file', 'version.txt')}"
            ):
                if re.fullmatch(SEMVER, before.decode().strip()) and re.fullmatch(
                    SEMVER, after.decode().strip()
                ):
                    break
            elif (
                config["release-type"] == "node"
                and path == f"{package}/package.json"
                or any(
                    isinstance(extra, dict)
                    and extra.get("type") == "json"
                    and extra.get("jsonpath") == "$.version"
                    and path == f"{package}/{extra['path']}"
                    for extra in config.get("extra-files", [])
                )
            ):
                if version_only(json.loads(before), json.loads(after)):
                    break
            elif config["release-type"] == "rust" and path == f"{package}/Cargo.toml":
                old, new = tomllib.loads(before.decode()), tomllib.loads(after.decode())
                if version_only(old.pop("package"), new.pop("package")) and old == new:
                    break
        else:
            if path == "crates/Cargo.lock":
                old, new = tomllib.loads(before.decode()), tomllib.loads(after.decode())
                for lock in (old, new):
                    for locked_package in lock["package"]:
                        if "source" not in locked_package and re.fullmatch(
                            SEMVER, locked_package["version"]
                        ):
                            locked_package["version"] = "<release-version>"
                if old == new:
                    continue
            return False
    return True


def same_native_sources(sha):
    """Compare trees; release-version files still need normalized fingerprints."""
    unchanged = subprocess.run(
        [
            "git",
            "diff",
            "--quiet",
            "--no-ext-diff",
            "--no-textconv",
            "--no-renames",
            sha,
            "HEAD",
            "--",
            *INPUT_PATHS,
            ":(exclude,icase)ios/*.md",
            ":(exclude)ios/version.txt",
            ":(exclude)ios/Config/Shared.xcconfig",
        ],
        check=False,
    )
    if unchanged.returncode == 1:
        return False
    unchanged.check_returncode()
    return True


def main_input_commits(base):
    seen = set()
    for path in INPUT_PATHS:
        query = urllib.parse.urlencode(
            {"sha": base, "path": path, "per_page": 32 if path == "ios" else 1}
        )
        commits = json.loads(
            command(
                "gh", "api", f"repos/{os.environ['GITHUB_REPOSITORY']}/commits?{query}"
            )
        )
        for commit in commits:
            sha = commit["sha"]
            if sha not in seen:
                seen.add(sha)
                ensure_commit(sha)
                yield sha


def main_queue_run(run, sha):
    return (
        run["head_sha"] == sha
        and run["event"] == "merge_group"
        and run["path"] == ".github/workflows/ios.yml"
        and run["head_branch"].startswith("gh-readonly-queue/main/")
    )


def successful_queue_runs(sha):
    repository = os.environ["GITHUB_REPOSITORY"]
    runs = json.loads(
        command(
            "gh",
            "api",
            f"repos/{repository}/actions/workflows/ios.yml/runs"
            f"?head_sha={sha}&event=merge_group&status=success&per_page=100",
        )
    )["workflow_runs"]
    for run in runs:
        if main_queue_run(run, sha) and run["conclusion"] == "success":
            yield run


def release_pr_tests(base):
    """Verify prior main tests for release metadata without claiming a new SDK run.

    The merge group independently checks the pinned toolchain and lint.
    Search bounded input-changing ancestors, not unrelated main commits.
    """
    base = command("git", "merge-base", base, "HEAD")
    if not release_only(base):
        return {"reuse": False}
    target = inputs("HEAD", {})["testInputSha256"]
    repository = os.environ["GITHUB_REPOSITORY"]
    for sha in main_input_commits(base):
        if not git_bytes("ls-tree", sha, "--", "ios/version.txt"):
            continue
        if not same_native_sources(sha):
            continue
        if inputs(sha, {})["testInputSha256"] != target:
            continue
        for run in successful_queue_runs(sha):
            record = {
                "repository": repository,
                "commitSha": sha,
                "runId": run["id"],
                "runAttempt": run["run_attempt"],
            }
            route = (
                f"repos/{repository}/actions/runs/{run['id']}"
                f"/attempts/{run['run_attempt']}"
            )
            # A successful release-only builder can itself have reused App tests.
            # Keep searching for an ancestor that actually executed both suites.
            jobs = github_jobs(route, NATIVE_JOBS[TEST_STEP])
            if any(
                job["conclusion"] == "skipped"
                or any(
                    step["name"] == required_job_step(job, TEST_STEP)
                    and step["conclusion"] == "skipped"
                    for step in job.get("steps", [])
                )
                for job in jobs
            ):
                continue
            github_record(record, TEST_STEP)
            github_record(record, PACKAGE_STEP)
            return {
                "reuse": True,
                "commitSha": sha,
                "runUrl": f"{run['html_url']}/attempts/{run['run_attempt']}",
            }
    return {"reuse": False}


class Store:
    def __init__(self):
        self.bucket = os.environ["R2_BUCKET_NAME"]
        self.endpoint = (
            f"https://{os.environ['R2_ACCOUNT_ID']}.r2.cloudflarestorage.com"
        )
        for name in ("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"):
            if not os.environ.get(name):
                raise ValueError(f"{name} is required")

    def call(self, operation, key, *args):
        return subprocess.run(
            [
                "aws",
                "s3api",
                operation,
                "--endpoint-url",
                self.endpoint,
                "--bucket",
                self.bucket,
                "--key",
                key,
                *args,
            ],
            capture_output=True,
            text=True,
            check=False,
        )

    def get(self, key, destination):
        result = self.call("get-object", key, str(destination))
        if result.returncode:
            if re.search(r"\((NoSuchKey|404|NotFound)\)", result.stderr):
                return False
            raise RuntimeError(result.stderr)
        return True

    def put(self, key, source):
        result = self.call(
            "put-object", key, "--body", str(source), "--if-none-match", "*"
        )
        if result.returncode:
            if re.search(r"\((PreconditionFailed|412)\)", result.stderr):
                return False
            raise RuntimeError(result.stderr)
        return True


def required_object(store, key, path):
    if not store.get(key, path):
        raise ValueError(f"Required promotion object is missing: {key}")
    return read_json(path)


def github_run(route):
    # The gate may have uploaded its receipt just before the run completed.
    if route in TERMINAL_RUNS:
        return TERMINAL_RUNS[route]
    run = json.loads(command("gh", "api", route))
    if run.get("conclusion") is not None:
        TERMINAL_RUNS[route] = run
    return run


def required_job_step(job, required_step):
    if job["name"] == "build-native-mini":
        return NATIVE_RECEIPT
    # The controller requires the actual test step to pass on the approved
    # Mac. Its parent imports a receipt bound to that run and queue SHA.
    if required_step == TEST_STEP and job["name"] == "build-test-mini":
        receipt = "Verify sea-mini-1 simulator test evidence"
        if any(step["name"] == receipt for step in job.get("steps", ())):
            return receipt
    return required_step


def job_step_pending(job, required_step):
    return any(
        step["name"] == required_job_step(job, required_step)
        and step.get("conclusion") is None
        and step.get("status") in PENDING_STATUSES
        for step in job.get("steps", ())
    )


def job_pending(jobs, required_step):
    if len(jobs) != 1:
        return False
    job = jobs[0]
    if job["conclusion"] is None and job.get("status") in PENDING_STATUSES:
        return True
    return job["conclusion"] == "success" and job_step_pending(job, required_step)


def matching_jobs(jobs, name):
    matches = [job for job in jobs if job["name"] == name]
    if name in (NATIVE_JOBS[ARCHIVE_STEP], NATIVE_JOBS[RELEASE_STEP]):
        return matches
    alternatives = {"build-native-mini"}
    if name == NATIVE_JOBS[TEST_STEP]:
        alternatives.add("build-test-mini")
    # Preserve skipped records for historical release reuse. Never select
    # between multiple active producers for the same proof.
    mini = [
        job
        for job in jobs
        if job["name"] in alternatives and job["conclusion"] != "skipped"
    ]
    if mini:
        return [job for job in matches if job["conclusion"] != "skipped"] + mini
    return matches


def github_jobs(route, job_name):
    key = (route, job_name)
    if key not in TERMINAL_JOBS:
        pages = json.loads(
            command("gh", "api", f"{route}/jobs?per_page=100", "--paginate", "--slurp")
        )
        jobs = [job for page in pages for job in page["jobs"]]
        # Only terminal records are immutable within this exact run attempt.
        # Pending job or step results remain uncached so API-lag retries see fresh state.
        for required_step, name in NATIVE_JOBS.items():
            matches = matching_jobs(jobs, name)
            if matches and all(
                job["conclusion"] is not None
                and not job_step_pending(job, required_step)
                for job in matches
            ):
                TERMINAL_JOBS[(route, name)] = matches
        return matching_jobs(jobs, job_name)
    return TERMINAL_JOBS[key]


def main_archive_run(run, record):
    push = record["pushSha"]
    if not (
        re.fullmatch(r"[0-9a-f]{40}", push)
        and run["head_sha"] == push
        and run["event"] == "push"
        and run["path"] == ".github/workflows/release-please.yml"
        and run["head_branch"] == "main"
    ):
        return False
    sha = record["commitSha"]
    if push == sha:
        return True
    # A later queue entry may be the tip of the same push.
    route = f"repos/{record['repository']}/compare/{sha}...{push}?per_page=1"
    return json.loads(command("gh", "api", route))["status"] == "ahead"


def github_record(record, required_step, *, hosted=False):
    if record["repository"] != os.environ["GITHUB_REPOSITORY"]:
        raise ValueError("Evidence belongs to another repository")
    sha = record["commitSha"]
    ensure_commit(sha)
    run_id, attempt = record["runId"], record["runAttempt"]
    if (
        not isinstance(run_id, int)
        or not isinstance(attempt, int)
        or min(run_id, attempt) < 1
    ):
        raise ValueError("Invalid evidence run identity")
    # A failed publisher may be retried without rerunning its successful producer.
    producer = {
        ARCHIVE_STEP: "buildAttempt",
        RELEASE_STEP: "runAttempt",
        LINT_STEP: "lintAttempt",
        PACKAGE_STEP: "packageAttempt",
        TEST_STEP: "simulatorAttempt",
    }[required_step]
    source_attempt = record.get(producer, attempt)
    if type(source_attempt) is not int or not 1 <= source_attempt <= attempt:
        raise ValueError("Invalid producer attempt")
    route = (
        f"repos/{record['repository']}/actions/runs/{run_id}/attempts/{source_attempt}"
    )
    run = github_run(route)
    if run["id"] != run_id or run["run_attempt"] != source_attempt:
        raise ValueError("Unexpected producer run or attempt")
    if required_step == ARCHIVE_STEP:
        if not main_archive_run(run, record):
            raise ValueError("Expected an exact main release-please archive builder")
    elif not main_queue_run(run, sha):
        raise ValueError("Expected an exact main merge-group iOS builder")
    if required_step == RELEASE_STEP and run["conclusion"] != "success":
        raise ValueError("Release queue run did not succeed")
    job_name = NATIVE_JOBS[required_step]
    # The Jobs API can lag behind needs.*, including reporting job success
    # before step conclusions settle. Bound pending retries to seven minutes;
    # terminal results still need the exact successful job and test step.
    deadline = time.monotonic() + 420
    delay = 1
    while True:
        jobs = github_jobs(route, job_name)
        if not job_pending(jobs, required_step):
            break
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        time.sleep(min(delay, remaining))
        delay = min(delay * 2, 30)
    if (
        len(jobs) != 1
        or (hosted and jobs[0]["name"] != job_name)
        or jobs[0]["conclusion"] != "success"
        or not any(
            step["name"] == required_job_step(jobs[0], required_step)
            and step["conclusion"] == "success"
            for step in jobs[0]["steps"]
        )
    ):
        raise ValueError(f"Builder did not pass {required_step}")


def verify_evidence(evidence, target, *, hosted=False):
    if (
        evidence["version"] != 1
        or evidence["testInputSha256"] != target["testInputSha256"]
    ):
        raise ValueError("Test evidence does not match these inputs")
    for step in (TEST_STEP, PACKAGE_STEP, LINT_STEP):
        github_record(evidence, step, hosted=hosted)
    actual = inputs(evidence["commitSha"], target["toolchain"])
    if (
        evidence["toolchain"] != target["toolchain"]
        or actual["testInputSha256"] != target["testInputSha256"]
    ):
        raise ValueError(
            "Test evidence source/configuration/dependencies/toolchain mismatch"
        )


def provenance():
    return {
        "version": 1,
        "repository": os.environ["GITHUB_REPOSITORY"],
        "commitSha": command("git", "rev-parse", "HEAD"),
        "runId": int(os.environ["GITHUB_RUN_ID"]),
        "runAttempt": int(os.environ["GITHUB_RUN_ATTEMPT"]),
    }


def test_evidence(record, target):
    return record | {
        "testInputSha256": target["testInputSha256"],
        "toolchain": target["toolchain"],
    }


def receipt_name(target):
    fingerprint = target["testInputSha256"]
    if not re.fullmatch(r"[0-9a-f]{64}", fingerprint):
        raise ValueError("Invalid queue test fingerprint")
    return f"ios-queue-tests-{fingerprint}.json"


def native_inputs():
    target = json.loads(os.environ["IOS_SIMULATOR_INPUTS"])
    if target != json.loads(os.environ["IOS_PACKAGE_INPUTS"]):
        raise ValueError("Simulator and package test inputs differ")
    return target


def queue_receipt(work):
    """Record matching native inputs after the ordinary queue gate passes."""
    record = provenance()
    if (
        os.environ["GITHUB_EVENT_NAME"] != "merge_group"
        or os.environ["GITHUB_SHA"] != record["commitSha"]
        or record["runAttempt"] != 1
    ):
        raise ValueError("Expected a first-attempt queue checkout")
    target = native_inputs()
    write_json(work / receipt_name(target), test_evidence(record, target))


def compare_main(sha):
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError("Invalid queue commit")
    repo = os.environ["GITHUB_REPOSITORY"]
    return json.loads(
        command("gh", "api", f"repos/{repo}/compare/{sha}...main?per_page=1")
    )["status"]


def ordinary_evidence(sha, run_id, target):
    return test_evidence(
        {
            "version": 1,
            "repository": os.environ["GITHUB_REPOSITORY"],
            "commitSha": sha,
            "runId": run_id,
            "runAttempt": 1,
        },
        target,
    )


def queue_evidence(target):
    """Match the raw receipt digest without downloading data from other runs."""
    repo = os.environ["GITHUB_REPOSITORY"]
    name = receipt_name(target)
    artifacts = json.loads(
        command("gh", "api", f"repos/{repo}/actions/artifacts?name={name}&per_page=100")
    )["artifacts"]
    for artifact in artifacts:
        source = artifact.get("workflow_run")
        if (
            artifact["expired"]
            or artifact["name"] != name
            or not source
            or not (source["head_branch"] or "").startswith("gh-readonly-queue/main/")
        ):
            continue
        sha, run_id = source["head_sha"], source["id"]
        run = github_run(f"repos/{repo}/actions/runs/{run_id}/attempts/1")
        if (
            run["id"] != run_id
            or run["run_attempt"] != 1
            or not main_queue_run(run, sha)
            or run["head_branch"] != source["head_branch"]
            or run["conclusion"] != "success"
            or compare_main(sha) not in ("ahead", "identical")
        ):
            continue
        evidence = ordinary_evidence(sha, run_id, target)
        if artifact["digest"] != "sha256:" + digest(json_bytes(evidence)):
            raise ValueError("Queue test receipt digest mismatch")
        return evidence
    return None


def resolve_tests(base):
    """Preflight on Linux. Only an exact, landed first-attempt receipt can skip jobs."""
    if os.environ["GITHUB_EVENT_NAME"] != "merge_group" or not release_only(base):
        return
    target = inputs("HEAD", pinned_toolchain())
    evidence = queue_evidence(target)
    if evidence is not None:
        verify_evidence(evidence, target)
        print(json.dumps(evidence, separators=(",", ":")))


def release_receipt(work):
    """Carry the exact gate decision to main without publishing from the queue."""
    record = provenance()
    if (
        os.environ["GITHUB_EVENT_NAME"] != "merge_group"
        or os.environ["GITHUB_SHA"] != record["commitSha"]
    ):
        raise ValueError("Expected a release merge-group checkout")
    reused = os.environ["IOS_REUSED_TESTS"]
    if reused:
        evidence = json.loads(reused)
        record["baseSha"] = os.environ["MERGE_GROUP_BASE_SHA"]
        if (
            evidence["runAttempt"] != 1
            or evidence["toolchain"] != pinned_toolchain()
            or not re.fullmatch(r"[0-9a-f]{64}", evidence["testInputSha256"])
        ):
            raise ValueError("Invalid release check selection")
    else:
        evidence = test_evidence(record, native_inputs())
        for name, variable in (
            ("simulatorAttempt", "IOS_SIMULATOR_ATTEMPT"),
            ("packageAttempt", "IOS_PACKAGE_ATTEMPT"),
            ("lintAttempt", "IOS_LINT_ATTEMPT"),
        ):
            attempt = int(os.environ[variable])
            if not 1 <= attempt <= record["runAttempt"]:
                raise ValueError("Invalid producer attempt")
            if attempt != record["runAttempt"]:
                evidence[name] = attempt
    write_json(
        work / f"ios-release-checks-{record['runAttempt']}.json",
        record | {"testEvidence": evidence},
    )


def release_selection(sha):
    """Read only the raw JSON uploaded by a successful gate for this exact entry."""
    repo = os.environ["GITHUB_REPOSITORY"]
    for run in successful_queue_runs(sha):
        attempt, run_id = run["run_attempt"], run["id"]
        name = f"ios-release-checks-{attempt}.json"
        route = f"repos/{repo}/actions/runs/{run_id}/artifacts?name={name}"
        artifacts = json.loads(command("gh", "api", route))["artifacts"]
        matches = [a for a in artifacts if a["name"] == name and not a["expired"]]
        if not matches:
            continue
        (artifact,) = matches
        if not 0 < artifact["size_in_bytes"] <= 4096:
            raise ValueError("Invalid release selection size")
        raw = subprocess.check_output(
            ["gh", "api", f"repos/{repo}/actions/artifacts/{artifact['id']}/zip"]
        )
        if (
            len(raw) != artifact["size_in_bytes"]
            or artifact["digest"] != "sha256:" + digest(raw)
        ):
            raise ValueError("Release selection digest mismatch")
        proof = json.loads(raw)
        if (
            proof["commitSha"] != sha
            or proof["runId"] != run_id
            or proof["runAttempt"] != attempt
        ):
            raise ValueError("Wrong release selection identity")
        return proof
    raise ValueError("Missing successful release queue selection")


def verify_selection(proof, sha, target):
    if proof["version"] != 1 or proof["commitSha"] != sha:
        raise ValueError("Release validation does not match archive inputs")
    github_record(proof, RELEASE_STEP)
    evidence = proof["testEvidence"]
    if "baseSha" in proof:
        # The ordinary receipt may expire after the gate. Its selected run and
        # inputs are preserved, and all three original steps must still verify.
        source = evidence["commitSha"]
        if (
            not re.fullmatch(r"[0-9a-f]{40}", proof["baseSha"])
            or not release_only(proof["baseSha"])
            or type(evidence["runId"]) is not int
            or evidence != ordinary_evidence(source, evidence["runId"], target)
            or compare_main(source) not in ("ahead", "identical")
        ):
            raise ValueError("Invalid reused release checks")
        run_id = evidence["runId"]
        route = f"repos/{proof['repository']}/actions/runs/{run_id}/attempts/1"
        if github_run(route)["conclusion"] != "success":
            raise ValueError("Reused queue run did not succeed")
    elif any(
        evidence[key] != proof[key] for key in ("commitSha", "runId", "runAttempt")
    ):
        raise ValueError("Hosted checks must belong to the release queue run")
    verify_evidence(evidence, target, hosted="baseSha" not in proof)
    return evidence


def release_validation(work, store, sha, target):
    """Bind validation once, with the main archive's actual toolchain."""
    key = f"okou-ios/releases/{sha}/validation.json"
    path = work / "release-validation.json"
    if not store.get(key, path):
        proof = release_selection(sha)
        evidence = verify_selection(proof, sha, target)
        write_json(path, proof)
        if store.put(key, path):
            return evidence
        required_object(store, key, path)
    return verify_selection(read_json(path), sha, target)


def publish(work):
    record = provenance()
    if (
        os.environ["GITHUB_EVENT_NAME"] != "push"
        or os.environ["GITHUB_REF"] != "refs/heads/main"
        or os.environ["RELEASE_TARGET"] != record["commitSha"]
    ):
        raise ValueError("Expected a main push checked out at the release target")
    record["pushSha"] = os.environ["GITHUB_SHA"]
    record["buildAttempt"] = int(os.environ["IOS_ARCHIVE_ATTEMPT"])
    target = read_json(work / "inputs.json")
    if inputs(record["commitSha"], target["toolchain"]) != target:
        raise ValueError("Builder inputs changed")
    github_record(record, ARCHIVE_STEP)
    archive_checksum = (work / "archive-sha256.txt").read_text().strip()
    if archive_checksum != file_digest(work / "archive.tar.gz"):
        raise ValueError("Archive transfer checksum mismatch")
    store = Store()
    evidence = release_validation(work, store, record["commitSha"], target)
    prefix = (
        f"okou-ios/archives/{target['archiveInputSha256']}/{record['commitSha']}/"
        f"{record['runId']}/{record['runAttempt']}"
    )
    manifest = (
        record
        | target
        | {
            "iosVersion": git_bytes("show", "HEAD:ios/version.txt").decode().strip(),
            "archiveSha256": archive_checksum,
            "testEvidence": evidence,
        }
    )
    manifest_file = work / "manifest.json"
    write_json(manifest_file, manifest)
    for name in ("archive.tar.gz", "manifest.json"):
        if not store.put(f"{prefix}/{name}", work / name):
            raise ValueError(
                "Builder artifact already exists; never overwrite immutable objects"
            )
    ready = {
        "version": 1,
        "archiveInputSha256": target["archiveInputSha256"],
        "manifestKey": f"{prefix}/manifest.json",
        "manifestSha256": digest(manifest_file.read_bytes()),
    }
    ready_file = work / "ready.json"
    write_json(ready_file, ready)
    # A unique builder namespace prevents cross-run partial-upload races. The
    # first completed exact-input archive wins; no mutable latest-success index.
    if not store.put(
        f"okou-ios/inputs/{target['archiveInputSha256']}/ready.json", ready_file
    ):
        existing_work = work / "existing-ready"
        existing_work.mkdir()
        download_archive(existing_work, store, target, 0)
    print(f"Published immutable archive: {prefix}")


def download_archive(work, store, target, wait_seconds):
    ready_file = work / "ready.json"
    key = f"okou-ios/inputs/{target['archiveInputSha256']}/ready.json"
    deadline = time.monotonic() + wait_seconds
    while not store.get(key, ready_file):
        if time.monotonic() >= deadline:
            raise ValueError("Exact-input archive is not ready; no rebuild fallback")
        time.sleep(min(10, max(0, deadline - time.monotonic())))
    ready = read_json(ready_file)
    if (
        ready["version"] != 1
        or ready["archiveInputSha256"] != target["archiveInputSha256"]
    ):
        raise ValueError("Readiness identity mismatch")
    if not re.fullmatch(
        rf"okou-ios/archives/{target['archiveInputSha256']}/[0-9a-f]{{40}}/[1-9][0-9]*/[1-9][0-9]*/manifest\.json",
        ready["manifestKey"],
    ):
        raise ValueError("Noncanonical archive mapping")
    manifest_file = work / "manifest.json"
    manifest = required_object(store, ready["manifestKey"], manifest_file)
    if digest(manifest_file.read_bytes()) != ready["manifestSha256"]:
        raise ValueError("Manifest checksum mismatch")
    github_record(manifest, ARCHIVE_STEP)
    actual = inputs(manifest["commitSha"], target["toolchain"])
    for field in ("version", "archiveInputSha256", "testInputSha256", "toolchain"):
        if manifest[field] != target[field] or actual[field] != target[field]:
            raise ValueError(f"Archive input mismatch: {field}")
    verify_evidence(manifest["testEvidence"], target)
    if not re.fullmatch(SEMVER, manifest["iosVersion"]):
        raise ValueError("Invalid archive version")
    prefix = (
        f"okou-ios/archives/{target['archiveInputSha256']}/{manifest['commitSha']}/"
        f"{manifest['runId']}/{manifest['runAttempt']}"
    )
    if ready["manifestKey"] != f"{prefix}/manifest.json":
        raise ValueError("Noncanonical archive mapping")
    archive_file = work / "archive.tar.gz"
    if not store.get(f"{prefix}/archive.tar.gz", archive_file):
        raise ValueError("Mapped archive is missing")
    if file_digest(archive_file) != manifest["archiveSha256"]:
        raise ValueError("Archive checksum mismatch")
    return manifest, ready


def extract_archive(archive_file, work):
    archive_root = (work / "Original.xcarchive").resolve()

    def archive_member(member, destination):
        safe = tarfile.data_filter(member, destination)
        if safe is None:
            return None
        member_path = Path(destination) / safe.name
        if not member_path.resolve().is_relative_to(archive_root):
            raise ValueError("Archive member escapes the application archive")
        if safe.issym() or safe.islnk():
            link_base = member_path.parent if safe.issym() else Path(destination)
            if not (link_base / safe.linkname).resolve().is_relative_to(archive_root):
                raise ValueError("Archive link escapes the application archive")
        return safe

    with tarfile.open(archive_file) as archive:
        members = archive.getmembers()
        for member in members:
            path = PurePosixPath(member.name)
            if (
                path.is_absolute()
                or ".." in path.parts
                or path.parts[0] != "Original.xcarchive"
            ):
                raise ValueError("Unexpected archive member path")
        archive.extractall(work, members=members, filter=archive_member)


def verify_mini(work):
    """Verify ordinary queue tests on Linux. The worker cannot supply an archive."""
    fingerprints = ("test-inputs.json", "package-inputs.json", "lint-inputs.json")
    files = {"identity", *fingerprints}
    if {p.name for p in work.iterdir()} != files or any(
        p.is_symlink() or not p.is_file() for p in work.iterdir()
    ):
        raise ValueError("Unexpected native worker bundle")
    sha = command("git", "rev-parse", "HEAD")
    child = os.environ["CHILD_ID"]
    identity = f"{os.environ['GITHUB_RUN_ID']} {sha} {child}"
    if (
        os.environ["GITHUB_EVENT_NAME"] != "merge_group"
        or os.environ["GITHUB_SHA"] != sha
        or not re.fullmatch(r"[1-9][0-9]*", child)
        or (work / "identity").read_text().strip() != identity
    ):
        raise ValueError("Native worker does not match the queue grant")
    tools = read_json(work / "test-inputs.json")["toolchain"]
    if tools != pinned_toolchain():
        raise ValueError("Unexpected native worker toolchain")
    target = inputs(sha, tools)
    for name in fingerprints:
        if read_json(work / name) != target:
            raise ValueError(f"Wrong native worker inputs: {name}")


def consume(work, wait_seconds):
    if os.environ["GITHUB_REF"] != "refs/heads/main":
        raise ValueError("Only main can consume a release archive")
    target = read_json(work / "inputs.json")
    version = git_bytes("show", "HEAD:ios/version.txt").decode().strip()
    if version != os.environ["IOS_VERSION"]:
        raise ValueError("Release version mismatch")
    manifest, ready = download_archive(work, Store(), target, wait_seconds)
    archive_file = work / "archive.tar.gz"
    extract_archive(archive_file, work)
    mapping = {
        "version": 1,
        "releaseTarget": command("git", "rev-parse", "HEAD"),
        "iosVersion": version,
        "archiveVersion": manifest["iosVersion"],
        "archiveInputSha256": target["archiveInputSha256"],
        "builderCommit": manifest["commitSha"],
        "builderRunId": manifest["runId"],
        "builderRunAttempt": manifest["buildAttempt"],
        "manifestKey": ready["manifestKey"],
        "manifestSha256": ready["manifestSha256"],
        "archiveSha256": manifest["archiveSha256"],
        "testEvidence": manifest["testEvidence"],
    }
    write_json(work / "release-mapping.json", mapping)
    mapping_key = f"okou-ios/releases/{mapping['releaseTarget']}/mapping.json"
    store = Store()
    if not store.put(mapping_key, work / "release-mapping.json"):
        existing = required_object(store, mapping_key, work / "existing-mapping.json")
        if existing != mapping:
            raise ValueError("Release target already maps to a different archive")
    print(json.dumps(mapping))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="operation", required=True)
    tools = sub.add_parser("toolchain")
    tools.add_argument("output", type=Path)
    capture = sub.add_parser("inputs")
    capture.add_argument("--toolchain", required=True, type=Path)
    capture.add_argument("--output", required=True, type=Path)
    select = sub.add_parser("release-target")
    select.add_argument("--base", required=True)
    release = sub.add_parser("release-only")
    release.add_argument("--base", required=True)
    release_pr = sub.add_parser("release-pr-tests")
    release_pr.add_argument("--base", required=True)
    resolve = sub.add_parser("resolve-tests")
    resolve.add_argument("--base", required=True)
    for operation, wait in (
        ("queue-receipt", None),
        ("release-receipt", None),
        ("verify-mini", None),
        ("publish", None),
        ("consume", 600),
    ):
        part = sub.add_parser(operation)
        part.add_argument("work", type=Path)
        if wait is not None:
            part.add_argument("--wait-seconds", type=int, default=wait)
    args = parser.parse_args()
    if args.operation == "toolchain":
        write_json(args.output, toolchain())
    elif args.operation == "inputs":
        subprocess.run(
            ["git", "diff", "--exit-code", "HEAD", "--", *INPUT_PATHS], check=True
        )
        if git_bytes("ls-files", "--others", "--exclude-standard", "--", *INPUT_PATHS):
            raise ValueError("Untracked promotion inputs are not allowed")
        write_json(args.output, inputs("HEAD", read_json(args.toolchain)))
    elif args.operation == "release-target":
        print(release_target(args.base))
    elif args.operation == "release-only":
        print(str(release_only(args.base)).lower())
    elif args.operation == "release-pr-tests":
        print(json.dumps(release_pr_tests(args.base)))
    elif args.operation == "queue-receipt":
        queue_receipt(args.work)
    elif args.operation == "resolve-tests":
        resolve_tests(args.base)
    elif args.operation == "verify-mini":
        verify_mini(args.work)
    elif args.operation == "release-receipt":
        release_receipt(args.work)
    elif args.operation == "publish":
        publish(args.work)
    else:
        consume(args.work, args.wait_seconds)


if __name__ == "__main__":
    main()
