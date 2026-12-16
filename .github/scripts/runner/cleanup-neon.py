#!/usr/bin/env python3
"""Collect closed PR preview branches without touching active CI databases."""

import argparse
import json
import os
import re
import subprocess
from pathlib import Path

from pr_ci import GitHub


def cleanup(github, branch, dry_run):
    # A close event only authorizes its exact preview. Scheduled collection
    # independently checks each PR in the Neon inventory.
    if branch is not None:
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
        pull = event["pull_request"]
        if event["action"] != "closed" or branch != f"pr-{pull['number']}":
            raise ValueError("branch does not match PR closure")

    project = os.environ["NEON_PROJECT_ID"]
    inventory = subprocess.check_output(
        ["neonctl", "branches", "list", "--project-id", project, "--output", "json"]
    )
    branches = {}
    for item in json.loads(inventory):
        match = re.fullmatch(r"preview/pr-([1-9][0-9]*)", item["name"])
        if match and (branch is None or item["name"] == f"preview/{branch}"):
            branches[int(match[1])] = item["id"]

    closed = {
        n: pr for n, pr in github.pulls(list(branches)).items() if pr["state"] != "OPEN"
    }
    if not closed:
        return
    # A late approval can start another consumer while this job is queued.
    # Defer those branches to the next sweep, including on immediate cleanup.
    owners = github.owners(closed, {})
    for number, pr in closed.items():
        if owners[number]:
            print(
                f"Keeping PR #{number} for possible CI owners {sorted(owners[number])}"
            )
            continue
        if branch is not None and pr["closedAt"] != pull["closed_at"]:
            continue
        if github.pulls([number])[number] != pr:
            print(f"Keeping PR #{number} because its state changed")
            continue
        print(
            f"{'[DRY-RUN] Would delete' if dry_run else 'Deleting'} preview/pr-{number}"
        )
        if not dry_run:
            subprocess.run(
                [
                    "neonctl",
                    "branches",
                    "delete",
                    branches[number],
                    "--project-id",
                    project,
                ],
                check=True,
            )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    selection = parser.add_mutually_exclusive_group(required=True)
    selection.add_argument("--branch")
    selection.add_argument("--stale", action="store_true")
    args = parser.parse_args()
    cleanup(
        GitHub(os.environ["GITHUB_REPOSITORY"]),
        args.branch,
        os.environ.get("DRY_RUN", "false") == "true",
    )
