#!/usr/bin/env python3
"""Select one simulator host before scheduling. Only positive evidence opts in.

Called on hosted Linux from the queue base with the event file, GITHUB_OUTPUT,
a read-only GH_TOKEN and a separate repository runner inventory token. Never
accept a runner label, repository or API host from the candidate changes.
"""

import json
import os
import re
import sys
from http.client import HTTPException
from pathlib import Path
from urllib.request import HTTPRedirectHandler, Request, build_opener

REPO = "okou-ai/okou"
NAME = "sea-mini-1"
LABEL = "sea-mini-1"
SHA = r"[0-9a-f]{40}"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # A redirect must never receive a repository or inventory token.
        return None


def github(path, token):
    request = Request(
        f"https://api.github.com/repos/{REPO}/{path}",
        headers={
            "User-Agent": "okou-ios-simulator-selector",
            "Accept": "application/vnd.github+json",
        },
    )
    if token:
        request.add_unredirected_header("Authorization", f"Bearer {token}")
    with build_opener(NoRedirect()).open(request, timeout=4) as response:
        if response.status != 200:
            raise OSError(f"GitHub HTTP {response.status}")
        return json.load(response)


def queue_pr(event):
    """One squash on main. A stack can contain entries from different authors."""
    group = event["merge_group"]
    base, head = group["base_sha"], group["head_sha"]
    if (
        os.environ["GITHUB_REPOSITORY"] != REPO
        or os.environ["GITHUB_EVENT_NAME"] != "merge_group"
        or os.environ["GITHUB_RUN_ATTEMPT"] != "1"
        or event["action"] != "checks_requested"
        or event["repository"]["full_name"] != REPO
        or group["base_ref"] != "refs/heads/main"
        or not re.fullmatch(SHA, base)
        or not re.fullmatch(SHA, head)
        or os.environ["GITHUB_SHA"] != head
        or os.environ["GITHUB_REF"] != group["head_ref"]
    ):
        return None
    match = re.fullmatch(
        rf"refs/heads/gh-readonly-queue/main/pr-([1-9][0-9]*)-{base}",
        group["head_ref"],
    )
    return int(match[1]) if match else None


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


def eligible(event, token):
    number = queue_pr(event)
    if not number:
        return False
    if token is None:
        directory = Path(__file__).resolve().parent
        team = (directory / "member-ids").read_text().split()
        pin = (directory / "workflow-blob").read_text().strip()
    else:
        team = os.environ["IOS_SIMULATOR_TEAM_IDS"].split()
        pin = os.environ["IOS_SIMULATOR_WORKFLOW_BLOB"]
    # An outside collaborator may have write access to a same-repository branch.
    # GitHub supplies the actor ID independently of the candidate checkout.
    if os.environ.get("GITHUB_ACTOR_ID") not in team or not re.fullmatch(SHA, pin):
        return False
    group = event["merge_group"]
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
    commit = github(f"commits/{group['head_sha']}?per_page=100", token)
    if not (
        commit["sha"] == group["head_sha"]
        and [p["sha"] for p in commit["parents"]] == [group["base_sha"]]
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
    # Bind the current PR tip to the exact files that will run on the Mac.
    files = github(f"pulls/{number}/files?per_page=100", token)
    if file_identity(files) != file_identity(commit["files"]):
        return False
    workflow = github(
        f"contents/.github/workflows/ios.yml?ref={group['head_sha']}", token
    )
    return (
        workflow["sha"] == pin
        and github(f"pulls/{number}", token)["head"]["sha"] == pr["head"]["sha"]
    )


def earlier_dispatch(token):
    # Two groups can check capacity before the first job changes busy to true.
    # Yield to a lower run ID while its simulator selection is pending.
    listing = github(
        "actions/workflows/ios.yml/runs?event=merge_group&status=in_progress&per_page=10",
        token,
    )
    if listing["total_count"] != len(listing["workflow_runs"]):
        return True
    earlier = [
        run["id"]
        for run in listing["workflow_runs"]
        if run["id"] < int(os.environ["GITHUB_RUN_ID"])
    ]
    if len(earlier) > 3:
        return True
    for run_id in earlier:
        page = github(f"actions/runs/{run_id}/jobs?per_page=100", token)
        if page["total_count"] != len(page["jobs"]) or not all(page["jobs"]):
            return True
        states = {j["name"]: j["conclusion"] for j in page["jobs"]}
        if states.get("select-simulator") != "skipped" and (
            states.get("build-test-mini") is None
            and states.get("ci-gate-ios") != "success"
        ):
            return True
    return False


def choose():
    runner_id = os.environ.get("IOS_SIMULATOR_RUNNER_ID", "")
    token = os.environ.get("IOS_SIMULATOR_RUNNER_READ_TOKEN")
    if not re.fullmatch(r"[1-9][0-9]*", runner_id) or not token:
        return "disabled"
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_bytes())
    read_token = os.environ["GH_TOKEN"]
    if not read_token:
        return "missing read token"
    if not eligible(event, read_token):
        return "ineligible"
    if earlier_dispatch(read_token):
        return "earlier dispatch"
    # Check the label across all registrants, not just one ID. Any duplicate
    # could cause GitHub to deliver the job to a different machine.
    inventory = github("actions/runners?per_page=100", token)
    runners = inventory["runners"]
    if len(runners) != inventory["total_count"]:
        return "incomplete inventory"
    matches = [
        r for r in runners if any(t["name"].lower() == LABEL for t in r["labels"])
    ]
    if len(matches) != 1:
        return "missing or ambiguous label"
    runner = matches[0]
    if (
        runner["id"] != int(runner_id)
        or runner["name"] != NAME
        or runner["os"] != "macOS"
        or {t["name"].lower() for t in runner["labels"]}
        != {"self-hosted", "macos", "arm64", LABEL}
        or len(runner["labels"]) != 4
        or runner["id"] != 21
    ):
        return "runner mismatch"
    if runner["status"] != "online":
        return "offline"
    if runner["busy"] is not False:
        return "busy"
    return "available"


def main():
    if sys.argv[1:] == ["--guard"]:
        # The hook has no API token. A failed independent public lookup must
        # reject the job before checkout, never authorize a hosted retry.
        if not eligible(
            json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_bytes()), None
        ):
            raise SystemExit("Rejected simulator job outside the trusted queue")
        return
    if sys.argv[1:]:
        raise SystemExit("Usage: select-simulator-runner.py [--guard]")
    try:
        reason = choose()
    except (
        OSError,
        HTTPException,
        KeyError,
        TypeError,
        ValueError,
        AttributeError,
    ) as exc:
        # Inventory is optional. Never print a token, response body or untrusted field.
        reason = f"availability unknown ({type(exc).__name__})"
    mini = reason == "available"
    print(f"Simulator route: {NAME if mini else 'xcode-27'} ({reason})")
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(f"mini={str(mini).lower()}", file=output)


if __name__ == "__main__":
    main()
