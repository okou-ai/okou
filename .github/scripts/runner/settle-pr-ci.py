#!/usr/bin/env python3
"""Release close cleanup only after the PR's active CI has finished."""

import json
import os
import subprocess
import time
from pathlib import Path

from pr_ci import GitHub


def can_cancel(github, pull, run):
    # Evidence sufficient to *retain* resources can be ambiguous. Cancellation
    # also requires exclusive use of the source branch during this run. Another
    # PR sharing it may already have moved on to a different SHA.
    number = pull["number"]
    source = (pull["headRepository"] or {}).get("nameWithOwner")
    return (
        pull["state"] == "CLOSED"
        and run["event"] == "pull_request"
        and source
        and (run["head_repository"] or {}).get("full_name") == source
        and run["head_branch"] == pull["headRefName"]
        and run["head_sha"] == pull["headRefOid"]
        and pull["createdAt"] <= run["created_at"] <= pull["closedAt"]
        and all(pr["number"] == number for pr in run["pull_requests"])
        and github.head_pulls(run, match_sha=False) == {number}
    )


def cancel(repository, run_id):
    print(f"Requesting cancellation of PR run {run_id}", flush=True)
    result = subprocess.run(
        [
            "gh",
            "api",
            "--method",
            "POST",
            "--include",
            f"repos/{repository}/actions/runs/{run_id}/cancel",
        ],
        check=False,
        stdout=subprocess.PIPE,
        text=True,
        timeout=30,
    )
    # A conflict can race another cancellation or completion. Only an
    # observed terminal state releases the resources in either case.
    status = result.stdout.partition("\n")[0].split()
    if len(status) < 2 or status[1] not in {"202", "409"}:
        raise RuntimeError(f"Could not request cancellation of run {run_id}")
    if status[1] == "202":
        result.check_returncode()


def settle(github, event):
    number = event["number"]
    state = "MERGED" if event["merged"] else "CLOSED"

    def current():
        pull = github.pulls([number])[number]
        if (
            pull["state"] == state
            and pull["closedAt"] == event["closed_at"]
            and pull["headRefOid"] == event["head"]["sha"]
        ):
            return pull
        print(f"PR #{number} no longer matches this close event")
        return None

    # The job timeout bounds the wait. Poll known IDs rather than repeatedly
    # scanning the entire repository, then discover again for late arrivals.
    requested = set()
    while pull := current():
        owners = github.owners({number: pull}, {}, all_pr_ci=state == "CLOSED")[number]
        if not owners:
            return current() is not None
        active = []
        for run_id, confirmed in owners.items():
            run = github.run_by_id(run_id)
            if run["status"] == "completed":
                continue
            active.append(run_id)
            if confirmed and run_id not in requested and can_cancel(github, pull, run):
                if current() != pull:
                    return False
                cancel(github.repository, run_id)
                requested.add(run_id)

        while active:
            print(f"Waiting for PR #{number} CI runs {active}", flush=True)
            active = [
                run_id
                for run_id in active
                if github.run_by_id(run_id)["status"] != "completed"
            ]
            if active:
                time.sleep(10)
                if not current():
                    return False
    return False


if __name__ == "__main__":
    payload = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    if (
        os.environ["GITHUB_EVENT_NAME"] != "pull_request_target"
        or payload["action"] != "closed"
    ):
        raise SystemExit("Expected a pull request close event")
    if settle(GitHub(os.environ["GITHUB_REPOSITORY"]), payload["pull_request"]):
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            print("ready=true", file=output)
