#!/usr/bin/env python3
"""Authorize one merge-group simulator worker, then verify its result.

Hosted Linux runs the selector from protected main. The Mac runs --guard
from its installed copy without a token and --wait with Actions read access.
An unacknowledged dispatch can never check out the candidate commit.
"""

import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import time
from http.client import HTTPException
from pathlib import Path
from typing import NamedTuple
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener

REPO = "okou-ai/okou"
ORIGIN = f"https://github.com/{REPO}.git"
MAX_QUEUE_BYTES = 4096
ACTIONS_BOT_ID = 41898282
ACTIONS_APP_ID = 15368
RELEASE_MANIFEST = ".release-please-manifest.json"
NAME = "sea-mini-1"
WORKER = "ios-simulator.yml"
TEST_STEP = "Build app and run isolated simulator tests"
NATIVE_STEP = "Collect SwiftLint and Swift package inputs"
TRANSFER_STEP = "Transfer simulator inputs and evidence"
DEVICE_STEP = "Reserve and boot the iOS simulator"
DESTINATION_STEP = "Confirm Xcode lost the destination before testing"
STOP_STEP = "Stop the reserved simulator"
READ_ERRORS = (OSError, HTTPException, KeyError, TypeError, ValueError, AttributeError)
SHA = r"[0-9a-f]{40}"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # A redirect must never receive the workflow token.
        return None


def github(path, token, *, post=None, timeout=4):
    request = Request(
        f"https://api.github.com/repos/{REPO}/{path}",
        data=None if post is None else json.dumps(post).encode(),
        headers={
            "X-GitHub-Api-Version": "2026-03-10",
            "Content-Type": "application/json",
            "User-Agent": "okou-ios-simulator-selector",
            "Accept": "application/vnd.github+json",
        },
    )
    if token:
        request.add_unredirected_header("Authorization", f"Bearer {token}")
    with build_opener(NoRedirect()).open(request, timeout=timeout) as response:
        if post is not None and response.status == 202:
            return None
        if response.status != 200:
            raise OSError(f"GitHub HTTP {response.status}")
        return json.load(response)


class QueueEntry(NamedTuple):
    number: int
    base: str
    head: str
    actor: str

    @property
    def ref(self):
        return f"refs/heads/gh-readonly-queue/main/pr-{self.number}-{self.base}"


class CheckedPR(NamedTuple):
    entry: QueueEntry
    tip: str
    author: str
    paths_digest: str


def digest(value):
    return hashlib.sha256(json.dumps(value, separators=(",", ":")).encode()).hexdigest()


def parse_entry(ref, head, actor):
    match = re.fullmatch(
        rf"refs/heads/gh-readonly-queue/main/pr-([1-9][0-9]*)-({SHA})", ref
    )
    if not match or not re.fullmatch(SHA, head):
        return None
    return QueueEntry(int(match[1]), match[2], head, actor)


def run_entry(run, head):
    if (
        run["repository"]["full_name"] != REPO
        or run["head_repository"]["full_name"] != REPO
        or run["event"] != "merge_group"
        or run["path"] != ".github/workflows/ios.yml"
        or run["run_attempt"] != 1
        or run["head_sha"] != head
    ):
        return None
    return parse_entry(
        "refs/heads/" + run["head_branch"], head, str(run["actor"]["id"])
    )


def worker_parent(event):
    """Trust only the pinned dispatch on main and the actual parent run."""
    parent = event["inputs"]["parent"]
    head = event["inputs"]["commit"]
    main = os.environ["GITHUB_SHA"]
    directory = Path(__file__).resolve().parent
    if (
        os.environ["GITHUB_EVENT_NAME"] != "workflow_dispatch"
        or os.environ["GITHUB_REF"] != "refs/heads/main"
        or os.environ["GITHUB_ACTOR_ID"] != str(ACTIONS_BOT_ID)
        or not re.fullmatch(r"[1-9][0-9]*", parent)
        or not re.fullmatch(SHA, head)
        or not re.fullmatch(SHA, main)
    ):
        return None
    worker_pin = (directory / "worker-blob").read_text().strip()
    if (
        not re.fullmatch(SHA, worker_pin)
        or github(f"contents/.github/workflows/{WORKER}?ref={main}", None)["sha"]
        != worker_pin
    ):
        return None
    run = github(f"actions/runs/{parent}", None)
    if str(run["id"]) != parent or run["status"] != "in_progress":
        return None
    return run_entry(run, head)


def queue_entry(event, token):
    if (
        os.environ["GITHUB_REPOSITORY"] != REPO
        or os.environ["GITHUB_RUN_ATTEMPT"] != "1"
        or event["repository"]["full_name"] != REPO
    ):
        return None
    if token is None:
        return worker_parent(event)
    if (
        os.environ["GITHUB_EVENT_NAME"] != "merge_group"
        or event["action"] != "checks_requested"
    ):
        return None
    group = event["merge_group"]
    if (
        group["base_ref"] != "refs/heads/main"
        or os.environ["GITHUB_SHA"] != group["head_sha"]
        or os.environ["GITHUB_REF"] != group["head_ref"]
    ):
        return None
    entry = parse_entry(
        group["head_ref"], group["head_sha"], os.environ.get("GITHUB_ACTOR_ID")
    )
    return entry if entry and entry.base == group["base_sha"] else None


def predecessor(head, token):
    # The queue service supplies the PR number and actor, never a commit message.
    page = github(
        f"actions/workflows/ios.yml/runs?event=merge_group&head_sha={head}", token
    )
    if page["total_count"] != 1 or len(page["workflow_runs"]) != 1:
        return None
    run = page["workflow_runs"][0]
    if run["status"] not in ("queued", "in_progress") and not (
        run["status"] == "completed" and run["conclusion"] == "success"
    ):
        return None
    return run_entry(run, head)


def team_member(user, team, token):
    login = user["login"]
    if (
        user["type"] != "User"
        or str(user["id"]) not in team
        or not re.fullmatch(r"[a-zA-Z0-9-]+", login)
    ):
        return False
    if token is None:
        return True
    access = github(f"collaborators/{login}/permission", token)
    return access["user"]["id"] == user["id"] and access["permission"] in (
        "admin",
        "write",
    )


def no_blocking_reviews(number, token):
    """Unreviewed PRs qualify. Keep an outstanding request for changes hosted."""
    reviews = github(f"pulls/{number}/reviews?per_page=100", token)
    if not isinstance(reviews, list) or len(reviews) >= 100:
        return False
    latest = {}
    for review in reviews:
        if review["state"] in ("COMMENTED", "PENDING"):
            continue
        if review["state"] not in ("APPROVED", "CHANGES_REQUESTED", "DISMISSED"):
            return False
        latest[review["user"]["id"]] = review["state"]
    return "CHANGES_REQUESTED" not in latest.values()


def file_identity(files):
    return sorted(
        (f["filename"], f.get("previous_filename", ""), f["status"], f["sha"])
        for f in files
    )


def native_job():
    return os.environ.get("GITHUB_JOB") == "select-native"


def actions_bot(user):
    return (
        user["type"] == "Bot"
        and user["id"] == ACTIONS_BOT_ID
        and user["login"] == "github-actions[bot]"
    )


def verified_release(pr, token):
    # The Actions account is shared by many workflows. Bind release-please's
    # validation to the current signed head, even after a branch refresh.
    if not (
        actions_bot(pr["user"])
        and pr["head"]["ref"] == "release-please--branches--main"
        and pr["commits"] == 1
    ):
        return False
    tip = pr["head"]["sha"]
    commits = github(f"pulls/{pr['number']}/commits?per_page=2", token)
    if not isinstance(commits, list) or len(commits) != 1:
        return False
    commit = commits[0]
    if not (
        commit["sha"] == tip
        and actions_bot(commit["author"])
        and commit["committer"]["login"] == "web-flow"
        and commit["commit"]["message"] == "chore: release main"
        and commit["commit"]["verification"]["verified"] is True
    ):
        return False
    page = github(
        f"commits/{tip}/check-runs?check_name=ci-gate-security&per_page=2", token
    )
    if page["total_count"] != 1 or len(page["check_runs"]) != 1:
        return False
    check = page["check_runs"][0]
    return (
        check["head_sha"] == tip
        and check["name"] == "ci-gate-security"
        and check["app"]["id"] == ACTIONS_APP_ID
        and check["app"]["slug"] == "github-actions"
        and check["status"] == "completed"
        and check["conclusion"] == "success"
        and check["output"]["title"] == "Release PR validation passed"
    )


def trusted_pr(entry, team, token, *, preceding=False):
    if entry.actor not in team or entry.actor == str(ACTIONS_BOT_ID):
        return None
    pr = github(f"pulls/{entry.number}", token)
    if not (
        pr["number"] == entry.number
        and pr["state"] == "open"
        and pr["draft"] is False
        and pr["base"]["ref"] == "main"
        and pr["base"]["repo"]["full_name"] == REPO
        and pr["head"]["repo"]["full_name"] == REPO
        and re.fullmatch(SHA, pr["head"]["sha"])
        and (
            team_member(pr["user"], team, token)
            or (preceding and verified_release(pr, token))
        )
        and no_blocking_reviews(entry.number, token)
    ):
        return None
    return pr


def allowed_path(path, *, native):
    # The worker checkout may use a case-insensitive volume.
    path = path.casefold()
    # The installed guard runs before checkout. Keep the shared CI inputs from
    # ci-changed.sh and archive-promotion.py in this trusted copy of the policy.
    if path in {
        ".github/workflows/ios.yml",
        ".github/workflows/release-please.yml",
        ".github/workflows/security.yml",
        ".github/scripts/checks/changed-base-ref.sh",
        ".github/scripts/checks/read-ios-availability.mjs",
        "release-please-config.json",
        "ios/tools/swiftlint/build.py",
    }:
        return False
    if path.startswith(
        (
            ".github/workflows/ios-",
            ".github/actions/setup-ios-build-cache/",
            "ios/scripts/",
            "ios/okou.xcodeproj/",
            "ops/ios-simulator-runner/",
        )
    ):
        return False
    if not native:
        return True
    if path in {
        "ios/.tools",
        "ios/.swiftlint-version",
        "ios/tools/swiftlint",
        "ios/version.txt",
    }:
        return False
    # The full worker compiles SwiftLint rules, executes their Python fixtures
    # and loads directory-specific configs on the persistent Mac.
    return not (
        path.startswith(("ios/config/", "ios/tools/swiftlint/", "ios/.tools/"))
        or (
            path.startswith("ios/")
            and (
                Path(path).name in {".swift-format", ".swiftlint.yml"}
                or path.endswith(".entitlements")
            )
        )
        or path.endswith((".xcconfig", ".gitattributes", ".gitmodules"))
        or re.fullmatch(r"package(?:@swift-.*)?\.swift", Path(path).name)
    )


def simulator_files(entry, pr, token):
    # Simulator-only mode keeps its original single-page, exact-blob checks.
    commit = github(f"commits/{entry.head}?per_page=100", token)
    return (
        commit["sha"] == entry.head
        and [p["sha"] for p in commit["parents"]] == [entry.base]
        and 0 < len(commit["files"]) == pr["changed_files"] < 100
        and all(
            allowed_path(path, native=False)
            for file in commit["files"]
            for path in (file["filename"], file.get("previous_filename", ""))
        )
        and file_identity(github(f"pulls/{entry.number}/files?per_page=100", token))
        == file_identity(commit["files"])
        and github(f"pulls/{entry.number}", token)["head"]["sha"] == pr["head"]["sha"]
    )


def release_metadata(path):
    if path in {
        RELEASE_MANIFEST,
        "crates/Cargo.lock",
        "turbo/apps/browser-extension/manifest.json",
    }:
        return True
    return (
        re.fullmatch(
            r"crates/[^/]+/(?:Cargo\.toml|CHANGELOG\.md)"
            r"|turbo/(?:apps|packages)/[^/]+/(?:package\.json|CHANGELOG\.md)"
            r"|(?:android|desktop)/(?:version\.txt|CHANGELOG\.md)",
            path,
        )
        is not None
    )


def native_paths(pr, token):
    # GitHub caps this endpoint at 3,000 files. Never infer safety from a prefix.
    count = pr["changed_files"]
    if not 0 < count <= 3000:
        return None
    names = set()
    paths = set()
    release = pr["user"]["type"] == "Bot"
    for offset in range(0, count, 100):
        url = f"pulls/{pr['number']}/files?per_page=100"
        if offset:
            url += f"&page={offset // 100 + 1}"
        files = github(url, token)
        if not isinstance(files, list) or len(files) != min(100, count - offset):
            return None
        for file in files:
            name = file["filename"]
            if release and (
                file["status"] != "modified"
                or "previous_filename" in file
                or not release_metadata(name)
            ):
                return None
            if name in names:
                return None
            names.add(name)
            paths.add(name)
            if "previous_filename" in file:
                paths.add(file["previous_filename"])
    if release and RELEASE_MANIFEST not in paths:
        return None
    if all(allowed_path(p, native=True) for p in paths):
        return paths
    return None


def pending_chain(chain, main):
    """The target stays live only if main is still an exact base in its chain."""
    for index, item in enumerate(chain):
        if item.entry.base == main:
            return chain[: index + 1]
    return []


def native_chain(entry, main, team, token):
    """Walk the actual queue, newest first, within the worker's proof budget."""
    chain = []
    while entry:
        if any(item.entry.number == entry.number for item in chain):
            return None
        preceding = bool(chain)
        pr = trusted_pr(entry, team, token, preceding=preceding)
        if not pr or not (paths := native_paths(pr, token)):
            break
        chain.append(
            CheckedPR(
                entry, pr["head"]["sha"], str(pr["user"]["id"]), digest(sorted(paths))
            )
        )
        if len(encode_queue(chain)) > MAX_QUEUE_BYTES:
            return None
        if entry.base == main:
            return chain
        entry = predecessor(entry.base, token)
    # A predecessor may have closed while Linux read the earlier PRs.
    if chain:
        return pending_chain(
            chain, github("git/ref/heads/main", token)["object"]["sha"]
        )
    return None


def encode_queue(chain):
    # The parent run fixes the first head. Each base fixes the next head.
    return json.dumps(
        [
            {
                "ref": entry.ref,
                "actor": entry.actor,
                "author": author,
                "tip": tip,
                "paths": paths,
            }
            for entry, tip, author, paths in chain
        ],
        separators=(",", ":"),
    )


def worker_chain(parent, main, team, payload):
    """Treat dispatch inputs as untrusted, even from the Actions bot."""
    if not isinstance(payload, str) or not 0 < len(payload) <= MAX_QUEUE_BYTES:
        return None
    try:
        rows = json.loads(payload)
    except (ValueError, RecursionError):
        return None
    if not isinstance(rows, list) or not rows:
        return None
    head = parent.head
    chain = []
    for row in rows:
        fields = {"ref", "actor", "author", "tip", "paths"}
        if not isinstance(row, dict) or set(row) != fields:
            return None
        if not all(isinstance(value, str) for value in row.values()):
            return None
        entry = parse_entry(row["ref"], head, row["actor"])
        author = row["author"]
        release = author == str(ACTIONS_BOT_ID)
        if (
            not entry
            or (not chain and entry != parent)
            or any(item.entry.number == entry.number for item in chain)
            or entry.actor not in team
            or entry.actor == str(ACTIONS_BOT_ID)
            or (release and not chain)
            or (not release and author not in team)
            or not re.fullmatch(SHA, row["tip"])
            or not re.fullmatch(r"[0-9a-f]{64}", row["paths"])
        ):
            return None
        chain.append(CheckedPR(entry, row["tip"], author, row["paths"]))
        head = entry.base
    if encode_queue(chain) != payload:
        return None
    return pending_chain(chain, main)


def changed_paths(git, before, after):
    diff = git(
        "diff-tree",
        "-r",
        "--no-commit-id",
        "--no-renames",
        "--name-only",
        "-z",
        before,
        after,
    )
    return set(diff.split("\0")[:-1])


def matches_squash(git, item, preceding):
    entry, tip, author, paths_digest = item
    base, head = entry.base, entry.head
    if git("rev-list", "--parents", "-n1", head).split() != [head, base]:
        return False
    # A previous squash may already contain some of this PR's edits. Bind the
    # file receipt to the PR and verify the complete resulting tree below.
    release = author == str(ACTIONS_BOT_ID)
    for before, after, source in (
        (git("merge-base", base, tip).strip(), tip, True),
        (base, head, False),
    ):
        paths = changed_paths(git, before, after)
        if (source or release) and (not paths or digest(sorted(paths)) != paths_digest):
            return False
        if not all(allowed_path(path, native=True) for path in paths):
            return False
        # A lowercase diff filter excludes modifications. Release metadata
        # must already exist on both sides of the squash.
        if release and (
            not preceding
            or RELEASE_MANIFEST not in paths
            or not all(release_metadata(path) for path in paths)
            or git(
                "diff-tree",
                "-r",
                "--no-commit-id",
                "--no-renames",
                "--diff-filter=m",
                "--name-only",
                before,
                after,
            )
        ):
            return False
    return git("merge-tree", "--write-tree", base, tip) == git(
        "rev-parse", f"{head}^{{tree}}"
    )


def verify_squashes(policy, chain):
    """Rebuild the squashes and return only entries still awaiting merge."""
    deadline = time.monotonic() + 30
    with tempfile.TemporaryDirectory() as directory:

        def git(*args):
            return subprocess.run(
                [
                    "git",
                    "-c",
                    "core.hooksPath=/dev/null",
                    "-c",
                    "http.followRedirects=false",
                    *args,
                ],
                cwd=directory,
                env={
                    "PATH": os.defpath,
                    "HOME": directory,
                    "GIT_CONFIG_NOSYSTEM": "1",
                    "GIT_CONFIG_GLOBAL": "/dev/null",
                    "GIT_TERMINAL_PROMPT": "0",
                },
                stdin=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                timeout=deadline - time.monotonic(),
                check=True,
            ).stdout.decode()

        main = chain[-1].entry.base
        refs = {"refs/heads/main": main}
        for entry, tip, _, _ in chain:
            refs[entry.ref] = entry.head
            refs[f"refs/pull/{entry.number}/head"] = tip
        git("init", "--bare", "--template=", "-q")
        git("remote", "add", "origin", ORIGIN)
        git(
            "fetch",
            "-q",
            "--no-tags",
            "--no-recurse-submodules",
            "--depth=128",
            "--filter=blob:none",
            "origin",
            *dict.fromkeys([policy, *refs.values()]),
        )
        if policy != main:
            # The checked-out policy must still govern this newer main.
            git("merge-base", "--is-ancestor", policy, main)
            if not all(
                allowed_path(p, native=True) for p in changed_paths(git, policy, main)
            ):
                return None
        for item in reversed(chain):
            if not matches_squash(git, item, preceding=item != chain[0]):
                return None
        # Read all refs together. Only entries that landed on main may disappear.
        lines = git("ls-remote", "--refs", "origin", *refs).splitlines()
        live = {ref: sha for sha, ref in (line.split("\t") for line in lines)}
        pending = pending_chain(chain, live.get("refs/heads/main"))
        for entry, tip, _, _ in pending:
            if (
                live.get(entry.ref) != entry.head
                or live.get(f"refs/pull/{entry.number}/head") != tip
            ):
                return None
        return pending


def authorized_inputs(event, token):
    entry = queue_entry(event, token)
    if not entry:
        return None
    if token is None:
        directory = Path(__file__).resolve().parent
        team = (directory / "member-ids").read_text().split()
        pin = (directory / "workflow-blob").read_text().strip()
        main = os.environ["GITHUB_SHA"]
        inputs = event["inputs"]
        native = inputs.get("native") in ("true", True)
    else:
        team = os.environ["IOS_SIMULATOR_TEAM_IDS"].split()
        pin = os.environ["IOS_SIMULATOR_WORKFLOW_BLOB"]
        main = os.environ["IOS_SIMULATOR_MAIN_SHA"]
        native = native_job()
        inputs = {"parent": os.environ["GITHUB_RUN_ID"], "commit": entry.head}
    if not re.fullmatch(SHA, main) or not re.fullmatch(SHA, pin):
        return None
    live = github("git/ref/heads/main", token)["object"]["sha"]
    if (
        not re.fullmatch(SHA, live)
        or github(f"contents/.github/workflows/ios.yml?ref={entry.head}", token)["sha"]
        != pin
    ):
        return None
    if not native:
        if live != main or entry.base != main or inputs.get("queue"):
            return None
        pr = trusted_pr(entry, team, token)
        return (inputs, {main}) if pr and simulator_files(entry, pr, token) else None

    if token is None:
        chain = worker_chain(entry, main, team, inputs.get("queue"))
        if chain:
            chain = pending_chain(chain, live)
    else:
        chain = native_chain(entry, live, team, token)
    if not chain:
        return None
    try:
        chain = verify_squashes(main, chain)
        if not chain:
            return None
    except (OSError, subprocess.SubprocessError) as exc:
        print(f"Could not verify queue trees ({type(exc).__name__})")
        return None
    print(f"Verified {len(chain)} queue entries against main {chain[-1].entry.base}")
    if token is not None:
        inputs.update(native="true", queue=encode_queue(chain))
    return inputs, {item.entry.base for item in chain}


def grant_name(child, main, inputs):
    # Only the acknowledged child can use the exact decision published by
    # its pinned parent. A dispatch payload alone never authorizes checkout.
    name = f"ios-simulator-grant-{child}"
    if inputs.get("native") in ("true", True):
        binding = digest([main, inputs["parent"], inputs["commit"], inputs["queue"]])
        name += f"-{binding}"
    return name


def job_for(child, verified_bases, token, timeout=4):
    try:
        page = github(
            f"actions/runs/{child}/attempts/1/jobs?per_page=100", token, timeout=timeout
        )
    except HTTPError as exc:
        # A newly dispatched attempt may not be visible to the Jobs API yet.
        if exc.code == 404 or 500 <= exc.code < 600:
            return None
        raise
    if not page["jobs"] or page["jobs"] == [None]:
        return None
    (job,) = page["jobs"]
    if (
        page["total_count"] != 1
        or job["name"] != "build-test-mini"
        or str(job["run_id"]) != child
        or job["run_attempt"] != 1
        or job["head_sha"] not in verified_bases
    ):
        raise ValueError("Unexpected worker job")
    if job["status"] in ("queued", "waiting", "pending", "requested"):
        return None
    if job["status"] == "in_progress" and not job["runner_id"]:
        return None
    if job["runner_id"] != 21 or job["runner_name"] != NAME:
        raise ValueError("Unexpected worker registration")
    return job


def offer(event, token):
    """Dispatch once. No child is authorized until a separate grant is uploaded."""
    if os.environ.get("IOS_SIMULATOR_RUNNER_ID") != "21" or not token:
        return None
    authorization = authorized_inputs(event, token)
    if not authorization:
        return None
    inputs, verified_bases = authorization
    deadline = time.monotonic() + 20
    result = github(
        f"actions/workflows/{WORKER}/dispatches",
        token,
        post={"ref": "main", "inputs": inputs},
        timeout=10,
    )
    child = str(result["workflow_run_id"])
    if not re.fullmatch(r"[1-9][0-9]*", child):
        raise ValueError("Invalid dispatch receipt")
    print(
        f"Simulator worker: https://github.com/{REPO}/actions/runs/{child}", flush=True
    )
    try:
        while (remaining := deadline - time.monotonic()) > 0:
            job = job_for(child, verified_bases, token, timeout=min(4, remaining))
            if job and job["status"] == "in_progress" and time.monotonic() < deadline:
                # Dispatch resolves main on GitHub. Bind pickup and finish to
                # this worker even if a predecessor landed in the meantime.
                main = job["head_sha"]
                return child, main, grant_name(child, main, inputs)
            if job and job["status"] == "completed":
                break
            time.sleep(max(0, min(2, deadline - time.monotonic())))
    except READ_ERRORS as exc:
        print(f"Unconfirmed pickup ({type(exc).__name__})")
    # Cancellation is best effort. Even a racing late pickup has no grant.
    print("No verified pickup within 20s. Withholding the simulator grant.")
    github(f"actions/runs/{child}/cancel", token, post={})
    return None


def wait_for_grant(event, token):
    """Only the exact worker run acknowledged by the parent can check out a PR."""
    parent = event["inputs"]["parent"]
    child = os.environ["GITHUB_RUN_ID"]
    if not token or not all(re.fullmatch(r"[1-9][0-9]*", n) for n in (parent, child)):
        raise ValueError("Invalid worker context")
    name = grant_name(child, os.environ["GITHUB_SHA"], event["inputs"])
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        page = github(f"actions/runs/{parent}/artifacts?name={name}", token)
        if page["artifacts"]:
            (grant,) = page["artifacts"]
            origin = grant["workflow_run"]
            if (
                page["total_count"] == 1
                and grant["name"] == name
                and grant["expired"] is False
                and str(origin["id"]) == parent
                and origin["head_sha"] == event["inputs"]["commit"]
            ):
                return
            raise ValueError("Grant does not match this job")
        time.sleep(2)
    raise TimeoutError("No simulator grant from the merge group")


def disconnected(job, token):
    """Require a GitHub runner-loss annotation, never a substring in a test log."""
    annotations = github(f"check-runs/{int(job['id'])}/annotations?per_page=100", token)
    return any(
        item["annotation_level"] == "failure"
        and item["message"].startswith(
            (
                f"The self-hosted runner: {NAME} lost communication with the server.",
                f"The runner: {NAME} lost communication with the server.",
            )
        )
        for item in annotations
    )


def destination_failure(record):
    """Require Xcode's structured pre-test result. Exit 70 alone is ambiguous."""
    actions = record["actions"]["_values"]
    if len(actions) != 1:
        return False
    action = actions[0]
    result = action["actionResult"]
    issues = result["issues"]
    errors = issues["errorSummaries"]["_values"]
    return (
        action["buildResult"]["status"]["_value"] == "succeeded"
        and result["status"]["_value"] == "failedToStart"
        and "testsRef" not in result
        and not issues.get("testFailureSummaries", {}).get("_values")
        and result["metrics"]["errorCount"]["_value"] == "1"
        and all(
            result["metrics"].get(key, {}).get("_value") == "0"
            for key in ("testsCount", "testsFailedCount", "testsSkippedCount")
        )
        and len(errors) == 1
        and errors[0]["message"]["_value"].startswith(
            "Unable to find a device matching the provided destination specifier:\n"
            "\t\t{ platform:iOS Simulator, OS:27.2, name:iPhone 18 Pro }\n"
        )
    )


def shutdown(device):
    """Bound both CoreSimulator calls and stop only the reserved device."""
    if not re.fullmatch(
        r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", device
    ):
        raise ValueError("Invalid simulator UDID")
    devices = subprocess.check_output(
        ["xcrun", "simctl", "list", "devices", "booted", "--json"], timeout=15
    )
    if any(
        entry["udid"] == device
        for group in json.loads(devices)["devices"].values()
        for entry in group
    ):
        subprocess.run(["xcrun", "simctl", "shutdown", device], check=True, timeout=45)


def outcome(job, token):
    """Allow one hosted run for verified infrastructure failures only."""
    steps = {step["name"]: step["conclusion"] for step in job["steps"]}
    if len(steps) != len(job["steps"]):
        raise ValueError("Ambiguous worker steps")
    if job["conclusion"] == "success" and steps.get(TEST_STEP) == "success":
        if native_job() and any(
            steps.get(name) != "success"
            for name in (DEVICE_STEP, NATIVE_STEP, TRANSFER_STEP, STOP_STEP)
        ):
            raise RuntimeError("Missing native worker evidence")
        return "mini"
    if job["conclusion"] == "failure":
        failures = {name for name, value in steps.items() if value == "failure"}
        if all(value in ("success", "skipped", "failure") for value in steps.values()):
            if (
                DEVICE_STEP in failures
                and failures <= {DEVICE_STEP, STOP_STEP}
                and steps.get(TEST_STEP) == "skipped"
            ):
                return "hosted"
            if (
                TEST_STEP in failures
                and failures <= {TEST_STEP, STOP_STEP}
                and steps.get(DEVICE_STEP) == "success"
                and steps.get(DESTINATION_STEP) == "success"
            ):
                return "hosted"
            if (
                failures == {STOP_STEP}
                and steps.get(TEST_STEP) == "success"
                and steps.get(TRANSFER_STEP) == "success"
            ):
                return "hosted"
    # A definite test failure takes precedence over a simultaneous runner outage.
    if (
        job["conclusion"] == "failure"
        and "failure" not in steps.values()
        and steps.get(TEST_STEP) in ("skipped", "cancelled", None)
        and disconnected(job, token)
    ):
        return "hosted"
    raise RuntimeError("Worker failed without a verified infrastructure failure")


def finish(token):
    child = os.environ["IOS_SIMULATOR_RUN"]
    if not re.fullmatch(r"[1-9][0-9]*", child):
        raise ValueError("Missing worker run")
    deadline = time.monotonic() + 26 * 60
    while time.monotonic() < deadline:
        job = job_for(child, {os.environ["IOS_SIMULATOR_MAIN_SHA"]}, token)
        if job and job["status"] == "completed":
            return outcome(job, token)
        time.sleep(5)
    raise TimeoutError("Worker deadline exceeded after pickup")


def main():
    if sys.argv[1:] == ["--shutdown"]:
        shutdown(os.environ["DEVICE"])
        return
    if sys.argv[1:] == ["--destination-failure"]:
        if not destination_failure(json.load(sys.stdin)):
            raise SystemExit("Could not confirm a missing simulator before test start")
        print("Xcode failed to start tests on the configured simulator")
        return
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_bytes())
    if sys.argv[1:] == ["--guard"]:
        if not authorized_inputs(event, None):
            raise SystemExit("Rejected simulator job outside the trusted queue")
        return
    token = os.environ["GH_TOKEN"]
    if sys.argv[1:] == ["--wait"]:
        wait_for_grant(event, token)
        return
    if sys.argv[1:] == ["--finish"]:
        # Once a grant exists, errors must block publication.
        result = f"route={finish(token)}"
    elif len(sys.argv) == 1:
        try:
            pickup = offer(event, token)
        except READ_ERRORS as exc:
            print(f"Simulator was not authorized ({type(exc).__name__})")
            pickup = None
        if pickup:
            child, worker_sha, grant = pickup
            result = f"child={child}\nworker_sha={worker_sha}\ngrant={grant}"
        else:
            result = "route=hosted"
    else:
        raise SystemExit(
            "Usage: select-simulator-runner.py [--guard|--wait|--finish|--destination-failure|--shutdown]"
        )
    print(f"Simulator {result}")
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(result, file=output)


if __name__ == "__main__":
    main()
