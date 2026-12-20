#!/usr/bin/env python3
"""Reconcile PR Hyperdrives even when the Neon preview is already gone."""

import argparse
import json
import os
import subprocess
from pathlib import Path

from pr_ci import GitHub

WORKER = ["node", str(Path(__file__).resolve().parents[1] / "api-worker-preview.cjs")]


def closed_preview(github, pr):
    return (
        pr["state"] in {"MERGED", "CLOSED"}
        and pr["closedAt"]
        and (pr["headRepository"] or {}).get("nameWithOwner") == github.repository
    )


def plan(github):
    configs = json.loads(subprocess.check_output([*WORKER, "list-previews"]))
    pulls = github.pulls([int(key) for key in configs])
    closed = {
        n: pr
        for n, pr in pulls.items()
        if closed_preview(github, pr)
    }
    if not closed:
        return []
    # Avoid even queuing a competing job in a live deployment's lock.
    owners = github.owners(closed, {})
    return [
        {"number": n, "closedAt": pr["closedAt"], "id": configs[str(n)]}
        for n, pr in closed.items()
        if not owners[n]
    ]


def cleanup(github, number):
    # The matrix job now holds the same lock as deploy and PR-close cleanup.
    pr = github.pulls([number])[number]
    if (
        not closed_preview(github, pr)
        or pr["closedAt"] != os.environ["EXPECTED_CLOSED_AT"]
        or github.owners({number: pr}, {})[number]
        or github.pulls([number])[number] != pr
    ):
        print(f"Keeping PR #{number} after checking closure and active CI")
        return
    if os.environ.get("DRY_RUN") != "false":
        print(f"[DRY-RUN] Would clean API Worker preview for PR #{number}")
        return
    if not os.environ.get("EXPECTED_HYPERDRIVE_ID"):
        raise ValueError("missing inventoried Hyperdrive ID")
    subprocess.run(
        [*WORKER, "cleanup"],
        env={**os.environ, "JOB_REF": f"pr-{number}"},
        check=True,
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    selection = parser.add_mutually_exclusive_group(required=True)
    selection.add_argument("--plan", action="store_true")
    selection.add_argument("--pr", type=int)
    args = parser.parse_args()
    github = GitHub(os.environ["GITHUB_REPOSITORY"])
    if args.plan:
        previews = plan(github)
        print(f"Found {len(previews)} idle closed PR previews")
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            print("previews=" + json.dumps(previews), file=output)
    else:
        cleanup(github, args.pr)
