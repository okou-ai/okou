"""Resolve active PR and merge-group consumers of shared preview resources."""

import json
import re
import subprocess
from collections import defaultdict

OWNER_PATHS = {
    ".github/workflows/turbo.yml",
    ".github/workflows/crates.yml",
    ".github/workflows/runner-image.yml",
}
ACTIVE_STATUSES = ("queued", "in_progress", "pending", "waiting", "requested")
# Repository run searches, including status filters, are capped by GitHub.
RUN_SEARCH_LIMIT = 1000


class GitHub:
    def __init__(self, repository, run=subprocess.check_output):
        if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
            raise ValueError("invalid repository")
        self.repository = repository
        self.run = run
        self.requests = 0
        self.associations = {}
        self.observed = defaultdict(dict)

    def query(self, *args):
        response = json.loads(self.run(["gh", "api", *args], timeout=90))
        self.requests += len(response) if "--slurp" in args else 1
        return response

    def pulls(self, numbers):
        owner, repository = self.repository.split("/")
        result = {}
        for offset in range(0, len(numbers), 50):
            selected = numbers[offset : offset + 50]
            fields = " ".join(
                f"p{number}:pullRequest(number:{number}){{number state createdAt closedAt headRefName headRefOid headRepository{{nameWithOwner}}}}"
                for number in selected
            )
            query = (
                f'query{{repository(owner:"{owner}",name:"{repository}"){{{fields}}}}}'
            )
            response = self.query("graphql", "-f", "query=" + query)
            if response.get("errors"):
                raise RuntimeError("GitHub PR-state query returned errors")
            pulls = response["data"]["repository"]
            for number in selected:
                pull = pulls[f"p{number}"]
                if (
                    pull is None
                    or pull["number"] != number
                    or pull["state"] not in {"OPEN", "CLOSED", "MERGED"}
                ):
                    raise RuntimeError(f"cannot resolve PR #{number}")
                result[number] = pull
        return result

    def status_runs(self, status):
        pages = self.query(
            "--method",
            "GET",
            f"repos/{self.repository}/actions/runs",
            "-f",
            f"status={status}",
            "-f",
            "per_page=100",
            "--paginate",
            "--slurp",
        )
        if not pages:
            raise RuntimeError(f"owner discovery returned no page for {status}")
        records = [record for page in pages for record in page["workflow_runs"]]
        reported = max(page["total_count"] for page in pages)
        if reported >= RUN_SEARCH_LIMIT or len(records) >= RUN_SEARCH_LIMIT:
            raise RuntimeError(
                f"owner discovery coverage unverified for {status}: "
                f"{len(records)} returned, {reported} reported; "
                f"GitHub search limit {RUN_SEARCH_LIMIT} reached"
            )
        # Counts can drift even within one page. They cannot establish absence;
        # owners() reconciles known run IDs and stabilizes selected PR owners.
        return records

    def run_by_id(self, run_id):
        record = self.query(
            "--method", "GET", f"repos/{self.repository}/actions/runs/{run_id}"
        )
        if record["id"] != run_id:
            raise RuntimeError("owner recheck returned a different run identity")
        if record["status"] not in (*ACTIVE_STATUSES, "completed"):
            raise RuntimeError(f"owner recheck has unknown status for {run_id}")
        return record

    def owners(self, pulls, pending, *, all_pr_ci=False):
        # Metal cleanup records evidence for later batches, but only rechecks
        # and stabilizes the current selection.
        candidates = pending | pulls

        def selected():
            return {number: self.observed[number].copy() for number in pulls}

        previous = selected()
        for sweep in range(4):
            active = set()
            for status in ACTIVE_STATUSES:
                for record in self.status_runs(status):
                    # An abandoned PR can also stop checks that use no preview.
                    # Merged and scheduled cleanup wait only for actual consumers.
                    if record["event"] not in {"pull_request", "merge_group"}:
                        continue
                    if record["path"] not in OWNER_PATHS and not (
                        all_pr_ci
                        and record["event"] == "pull_request"
                        and any(
                            pr["headRefName"] == record["head_branch"]
                            for pr in pulls.values()
                        )
                    ):
                        continue
                    active.add(record["id"])
                    self.observe_run(candidates, record)
            missing = {run_id for ids in previous.values() for run_id in ids} - active
            for run_id in sorted(missing):
                record = self.run_by_id(run_id)
                if record["status"] in ACTIVE_STATUSES:
                    self.observe_run(candidates, record)
                else:
                    for number in pulls:
                        self.observed[number].pop(run_id, None)
            owners = selected()
            # Always require two fresh sweeps, including after a lock restart.
            if sweep and previous == owners:
                return owners
            previous = owners
        raise RuntimeError("selected owner discovery did not stabilize")

    def head_pulls(self, record, *, match_sha=True):
        repository = record.get("head_repository")
        branch = record["head_branch"]
        if not repository or not branch:
            return set()
        source = repository["full_name"]
        owner = source.split("/", 1)[0]
        pages = self.query(
            "--method",
            "GET",
            f"repos/{self.repository}/pulls",
            "-f",
            "state=all",
            "-f",
            f"head={owner}:{branch}",
            "-f",
            "per_page=100",
            "--paginate",
            "--slurp",
        )
        # An unmerged close can remove both Actions and commit associations.
        # Search beyond this batch and exclude other uses of the same branch.
        return {
            pull["number"]
            for page in pages
            for pull in page
            if (pull["head"]["repo"] or {}).get("full_name") == source
            and pull["head"]["ref"] == branch
            and (not match_sha or pull["head"]["sha"] == record["head_sha"])
            and pull["created_at"] <= record["created_at"]
            and (pull["closed_at"] is None or record["created_at"] <= pull["closed_at"])
        }

    def recover_run_pulls(self, record):
        sha = record["head_sha"]
        if not re.fullmatch(r"[0-9a-f]{40}", sha):
            raise RuntimeError("invalid owner commit identity")
        key = record["id"], sha
        if key in self.associations:
            return self.associations[key]
        associated = self.head_pulls(record)
        matched_head = bool(associated)
        if not associated:
            # Older runs can outlive their head after a force push or rename.
            pages = self.query(
                "--method",
                "GET",
                f"repos/{self.repository}/commits/{sha}/pulls",
                "-f",
                "per_page=100",
                "--paginate",
                "--slurp",
            )
            associated = {pull["number"] for page in pages for pull in page}
        if associated:
            self.associations[key] = associated, matched_head
        return associated, matched_head

    def observe_run(self, pulls, record):
        # Merge observations by PR and run ID. A later page or status may
        # confirm an association but must not erase earlier evidence.
        if record["event"] == "merge_group":
            match = re.search(r"(?:^|/)pr-([1-9][0-9]*)-", record["head_branch"])
            if match is None:
                raise RuntimeError("merge-group owner has no exact PR identity")
            number = int(match[1])
            if number in pulls:
                self.observed[number][record["id"]] = True
            return

        associated = {pull["number"] for pull in record["pull_requests"]}
        branch_known = bool(associated)
        if not associated:
            associated, branch_known = self.recover_run_pulls(record)
        source = (record.get("head_repository") or {}).get("full_name")
        for number, pull in pulls.items():
            # Actions can list only the PR currently using a branch, even
            # when that PR was opened after this run was created.
            if record["created_at"] < pull["createdAt"]:
                continue
            if number in associated:
                self.observed[number][record["id"]] = True
                continue
            same_branch = record["head_branch"] == pull["headRefName"]
            # Commit membership alone cannot exclude a renamed owner.
            if branch_known and not same_branch:
                continue
            repo = (pull["headRepository"] or {}).get("nameWithOwner")
            if source and repo and source != repo:
                continue
            during_lifetime = (
                pull["closedAt"] is None or record["created_at"] <= pull["closedAt"]
            )
            if (
                during_lifetime
                and same_branch
                and source
                and source == repo
                and pull["headRefOid"] == record["head_sha"]
            ):
                self.observed[number][record["id"]] = True
            elif during_lifetime or (same_branch and not associated):
                self.observed[number].setdefault(record["id"], False)
