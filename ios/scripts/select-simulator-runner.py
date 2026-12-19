#!/usr/bin/env python3
"""Authorize one merge-group simulator worker, then verify its result.

Hosted Linux runs the selector from protected main. The Mac runs --guard
from its installed copy without a token and --wait with Actions read access.
An unacknowledged dispatch can never check out the candidate commit.
"""

import json
import os
import re
import subprocess
import sys
import time
from http.client import HTTPException
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener

REPO = "okou-ai/okou"
NAME = "sea-mini-1"
WORKER = "ios-simulator.yml"
TEST_STEP = "Build app and run isolated simulator tests"
NATIVE_STEP = "Collect unsigned archive and Swift package inputs"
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


def worker_parent(event):
    """Trust only the pinned dispatch on main and the actual parent run."""
    parent = event["inputs"]["parent"]
    head = event["inputs"]["commit"]
    base = os.environ["GITHUB_SHA"]
    directory = Path(__file__).resolve().parent
    if (
        os.environ["GITHUB_EVENT_NAME"] != "workflow_dispatch"
        or os.environ["GITHUB_REF"] != "refs/heads/main"
        or os.environ["GITHUB_ACTOR_ID"] != "41898282"
        or not re.fullmatch(r"[1-9][0-9]*", parent)
        or not re.fullmatch(SHA, head)
        or not re.fullmatch(SHA, base)
    ):
        return None
    worker_pin = (directory / "worker-blob").read_text().strip()
    if (
        not re.fullmatch(SHA, worker_pin)
        or github(f"contents/.github/workflows/{WORKER}?ref={base}", None)["sha"]
        != worker_pin
    ):
        return None
    run = github(f"actions/runs/{parent}", None)
    if (
        str(run["id"]) != parent
        or run["repository"]["full_name"] != REPO
        or run["head_repository"]["full_name"] != REPO
        or run["event"] != "merge_group"
        or run["path"] != ".github/workflows/ios.yml"
        or run["status"] != "in_progress"
        or run["run_attempt"] != 1
        or run["head_sha"] != head
    ):
        return None
    return base, head, "refs/heads/" + run["head_branch"], str(run["actor"]["id"])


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
    return (
        group["base_sha"],
        group["head_sha"],
        group["head_ref"],
        os.environ.get("GITHUB_ACTOR_ID"),
    )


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


def eligible(event, token):
    entry = queue_entry(event, token)
    if not entry:
        return False
    base, head, ref, actor = entry
    if not re.fullmatch(SHA, base) or not re.fullmatch(SHA, head):
        return False
    match = re.fullmatch(
        rf"refs/heads/gh-readonly-queue/main/pr-([1-9][0-9]*)-{base}", ref
    )
    if not match:
        return False
    number = int(match[1])
    if token is None:
        directory = Path(__file__).resolve().parent
        team = (directory / "member-ids").read_text().split()
        pin = (directory / "workflow-blob").read_text().strip()
    else:
        team = os.environ["IOS_SIMULATOR_TEAM_IDS"].split()
        pin = os.environ["IOS_SIMULATOR_WORKFLOW_BLOB"]
    # An outside collaborator may have write access to a same-repository branch.
    # GitHub supplies the actor ID independently of the candidate checkout.
    if actor not in team or not re.fullmatch(SHA, pin):
        return False
    # GitHub can use an earlier unmerged queue entry as the sole parent.
    if github("git/ref/heads/main", token)["object"]["sha"] != base:
        return False
    pr = github(f"pulls/{number}", token)
    if not (
        pr["number"] == number
        and pr["state"] == "open"
        and pr["draft"] is False
        and pr["base"]["ref"] == "main"
        and pr["base"]["repo"]["full_name"] == REPO
        and pr["head"]["repo"]["full_name"] == REPO
        and re.fullmatch(SHA, pr["head"]["sha"])
        and team_member(pr["user"], team, token)
        and no_blocking_reviews(number, token)
    ):
        return False
    commit = github(f"commits/{head}?per_page=100", token)
    if not (
        commit["sha"] == head
        and [p["sha"] for p in commit["parents"]] == [base]
        and 0 < len(commit["files"]) == pr["changed_files"] < 100
        and all(
            not path.startswith(
                (
                    ".github/",
                    "ios/scripts/",
                    "ios/Okou.xcodeproj/",
                    "ops/ios-simulator-runner/",
                )
            )
            for file in commit["files"]
            for path in (file["filename"], file.get("previous_filename", ""))
        )
    ):
        return False
    # Package manifests and Xcode configuration can run code during a build.
    # The installed guard independently checks both sides of every rename.
    native = (
        native_job()
        if token is not None
        else event["inputs"].get("native") in ("true", True)
    )
    if native and any(
        path.startswith("ios/Config/")
        or path.endswith((".xcconfig", ".gitattributes", ".gitmodules"))
        or re.fullmatch(r"Package(?:@swift-.*)?\.swift", Path(path).name)
        for file in commit["files"]
        for path in (file["filename"], file.get("previous_filename", ""))
    ):
        return False
    # Bind the current PR tip to the exact files that will run on the Mac.
    files = github(f"pulls/{number}/files?per_page=100", token)
    if file_identity(files) != file_identity(commit["files"]):
        return False
    workflow = github(f"contents/.github/workflows/ios.yml?ref={head}", token)
    return (
        workflow["sha"] == pin
        and github(f"pulls/{number}", token)["head"]["sha"] == pr["head"]["sha"]
    )


def job_for(child, base, token, timeout=4):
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
        or job["head_sha"] != base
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
    if not eligible(event, token):
        return None
    group = event["merge_group"]
    deadline = time.monotonic() + 20
    result = github(
        f"actions/workflows/{WORKER}/dispatches",
        token,
        post={
            "ref": "main",
            "inputs": {
                "parent": os.environ["GITHUB_RUN_ID"],
                "commit": group["head_sha"],
                **({"native": "true"} if native_job() else {}),
            },
        },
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
            job = job_for(child, group["base_sha"], token, timeout=min(4, remaining))
            if job and job["status"] == "in_progress" and time.monotonic() < deadline:
                return child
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
    name = f"ios-simulator-grant-{child}"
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
            "\t\t{ platform:iOS Simulator, OS:27.0, name:iPhone 18 Pro }\n"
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


def finish(event, token):
    child = os.environ["IOS_SIMULATOR_RUN"]
    if not re.fullmatch(r"[1-9][0-9]*", child):
        raise ValueError("Missing worker run")
    deadline = time.monotonic() + 26 * 60
    while time.monotonic() < deadline:
        job = job_for(child, event["merge_group"]["base_sha"], token)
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
        if not eligible(event, None):
            raise SystemExit("Rejected simulator job outside the trusted queue")
        return
    token = os.environ["GH_TOKEN"]
    if sys.argv[1:] == ["--wait"]:
        wait_for_grant(event, token)
        return
    if sys.argv[1:] == ["--finish"]:
        # Once a grant exists, errors must block publication.
        result = f"route={finish(event, token)}"
    elif len(sys.argv) == 1:
        try:
            child = offer(event, token)
        except READ_ERRORS as exc:
            print(f"Simulator was not authorized ({type(exc).__name__})")
            child = None
        result = f"child={child}" if child else "route=hosted"
    else:
        raise SystemExit(
            "Usage: select-simulator-runner.py [--guard|--wait|--finish|--destination-failure|--shutdown]"
        )
    print(f"Simulator {result}")
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(result, file=output)


if __name__ == "__main__":
    main()
