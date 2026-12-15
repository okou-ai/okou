#!/usr/bin/env python3
"""Reconcile closed-PR metal resources in bounded all-host locked batches.

Required: GH_TOKEN, GITHUB_REPOSITORY, GITHUB_RUN_ID, METAL_HOSTS, METAL_USER.
Optional: RUNNER_PR_NUMBERS (comma-separated selection), DRY_RUN=true.
The same command handles scheduled and close-event cleanup. Remote observations
and outcomes are JSON, diagnostics are stderr, and unresolved outcomes exit 1.
SIGINT/SIGTERM/SIGHUP retire owned commands and exit 128 + signal number.
"""

import argparse
import base64
import json
import os
import re
import select
import shlex
import signal
import subprocess
import sys
import threading
import time
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
# Keep authority snapshots fresh and bound how long any namespace is held.
BATCH_SIZE = 8
OWNER_PATHS = {
    ".github/workflows/turbo.yml",
    ".github/workflows/crates.yml",
    ".github/workflows/runner-image.yml",
}
ACTIVE_STATUSES = ("queued", "in_progress", "pending", "waiting", "requested")
# Repository run searches, including status filters, are capped by GitHub.
RUN_SEARCH_LIMIT = 1000
CHILDREN = set()
CANCELLED = threading.Event()


def run(args, *, input=None, timeout=120, env=None):
    # Own the entire process group: SSH and the established nested lock helpers
    # have children that must not survive cancellation of this controller.
    with subprocess.Popen(
        args,
        stdin=subprocess.PIPE if input is not None else subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=None,
        text=True,
        start_new_session=True,
        env=env,
    ) as process:
        CHILDREN.add(process.pid)
        try:
            if CANCELLED.is_set():
                raise SystemExit(143)
            output, _ = process.communicate(input, timeout=timeout)
        except BaseException:
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                # It already exited; communicate below still reaps it.
                pass
            try:
                process.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.communicate()
            raise
        finally:
            CHILDREN.discard(process.pid)
        if process.returncode:
            raise subprocess.CalledProcessError(process.returncode, Path(args[0]).name)
        return output


def gh(*args):
    return json.loads(run(["gh", "api", *args], timeout=90))


class GitHub:
    def __init__(self, repository):
        if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
            raise ValueError("invalid repository")
        self.repository = repository
        self.requests = 0
        self.associations = {}
        self.observed = defaultdict(dict)

    def query(self, *args):
        response = gh(*args)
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

    def owners(self, pulls, pending):
        # Record evidence for later batches too, but only recheck and
        # stabilize the PRs whose locks we hold and whose state we refreshed.
        candidates = pending | pulls

        def selected():
            return {number: self.observed[number].copy() for number in pulls}

        previous = selected()
        for sweep in range(4):
            active = set()
            for status in ACTIVE_STATUSES:
                for record in self.status_runs(status):
                    if record["path"] in OWNER_PATHS and record["event"] in {
                        "pull_request",
                        "merge_group",
                    }:
                        active.add(record["id"])
                        self.observe_run(candidates, record)
            missing = {run_id for ids in previous.values() for run_id in ids} - active
            for run_id in sorted(missing):
                record = self.query(
                    "--method",
                    "GET",
                    f"repos/{self.repository}/actions/runs/{run_id}",
                )
                if record["id"] != run_id:
                    raise RuntimeError(
                        "owner recheck returned a different run identity"
                    )
                if record["status"] in ACTIVE_STATUSES:
                    self.observe_run(candidates, record)
                elif record["status"] == "completed":
                    for number in pulls:
                        self.observed[number].pop(run_id, None)
                else:
                    raise RuntimeError(f"owner recheck has unknown status for {run_id}")
            owners = selected()
            # Always require two fresh sweeps, including after a lock restart.
            if sweep and previous == owners:
                return owners
            previous = owners
        raise RuntimeError("selected owner discovery did not stabilize")

    def head_pulls(self, record):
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
            and pull["head"]["sha"] == record["head_sha"]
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


class WorkerChannelClosed(RuntimeError):
    pass


class Session:
    """One SSH channel whose remote mutation worker owns the namespace locks."""

    def __init__(self, host, user, numbers, *, recovery_deadline=None):
        self.host = host
        self.numbers = numbers
        self.stopped = threading.Event()
        self.writer = threading.Lock()
        self.write_error = None
        source = base64.b64encode(
            (HERE / "cleanup-metal-resources.py").read_bytes()
        ).decode()
        code = shlex.quote(f'import base64;exec(base64.b64decode("{source}"))')
        command = [
            "ssh",
            f"{user}@{host}",
            "sudo",
            "python3",
            "-c",
            code,
            "session",
            *map(str, numbers),
        ]
        self.deadline = (
            time.monotonic() + 70 if recovery_deadline is None else recovery_deadline
        )
        for attempt in range(2 if recovery_deadline is None else 1):
            if time.monotonic() >= self.deadline:
                raise TimeoutError(f"lock readiness deadline exceeded on {host}")
            self.response_buffer = b""
            self.process = subprocess.Popen(
                command,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                text=True,
                bufsize=1,
                start_new_session=True,
            )
            CHILDREN.add(self.process.pid)
            try:
                if self.read(self.deadline - time.monotonic()) != {"ready": numbers}:
                    raise RuntimeError(f"invalid lock readiness from {host}")
            except WorkerChannelClosed:
                try:
                    can_retry = self.exited_255_before_deadline()
                finally:
                    self._close_process()
                if attempt or recovery_deadline is not None or not can_retry:
                    raise
                # No cleanup was sent. The replacement still has to acquire
                # the same flock, even if the first worker has yet to retire.
                print(
                    f"Retrying metal lock readiness on {host} after SSH exit 255",
                    file=sys.stderr,
                )
            except BaseException:
                self._close_process()
                raise
            else:
                break
        self.heartbeat = threading.Thread(target=self.keep_alive, daemon=True)
        self.heartbeat.start()

    def exited_255_before_deadline(self):
        # The wrapper closes stdout before finishing its diagnostics.
        try:
            status = self.process.wait(timeout=max(0, self.deadline - time.monotonic()))
        except subprocess.TimeoutExpired:
            return False
        return status == 255 and time.monotonic() < self.deadline

    def send(self, message):
        with self.writer:
            self.process.stdin.write(json.dumps(message) + "\n")
            self.process.stdin.flush()

    def read(self, timeout):
        # Readability means bytes, not a complete line. A buffered readline
        # could otherwise outlive the deadline on a stalled partial reply.
        deadline = time.monotonic() + timeout
        while b"\n" not in self.response_buffer:
            remaining = deadline - time.monotonic()
            if (
                remaining <= 0
                or not select.select([self.process.stdout], [], [], remaining)[0]
            ):
                raise TimeoutError(f"worker response deadline exceeded on {self.host}")
            chunk = os.read(self.process.stdout.fileno(), 65536)
            if not chunk:
                raise WorkerChannelClosed(f"worker channel closed on {self.host}")
            self.response_buffer += chunk
        line, _, self.response_buffer = self.response_buffer.partition(b"\n")
        return json.loads(line)

    def keep_alive(self):
        while not self.stopped.wait(10):
            try:
                self.send({"operation": "heartbeat"})
            except OSError as error:
                self.write_error = error
                return

    def require_active(self):
        # An idle worker sends no frames. Reject unexpected output as a
        # protocol failure, and classify a readable EOF as a lost channel.
        readable = select.select([self.process.stdout], [], [], 0)[0]
        if self.response_buffer or (
            readable and os.read(self.process.stdout.fileno(), 65536)
        ):
            raise RuntimeError(f"unexpected idle worker output on {self.host}")
        if readable or self.write_error is not None or self.process.poll() is not None:
            raise WorkerChannelClosed(
                f"namespace lock worker unavailable on {self.host}"
            )

    def cleanup(self, closed_at):
        self.require_active()
        self.send({"operation": "cleanup", "closedAt": closed_at})
        result = self.read(510)["results"]
        if set(result) != {str(number) for number in closed_at}:
            raise RuntimeError(f"worker omitted namespace results on {self.host}")
        return {int(number): outcome for number, outcome in result.items()}

    def close(self):
        try:
            self.send({"operation": "release"})
            if self.read(5) != {"released": True}:
                raise RuntimeError(f"lock release unconfirmed on {self.host}")
            self.stopped.set()
            self.heartbeat.join(timeout=1)
            try:
                self.process.stdin.close()
            except OSError:
                # Release was acknowledged; abort below retires the channel.
                pass
            if self.process.wait(timeout=5):
                raise RuntimeError(f"lock worker failed during release on {self.host}")
        finally:
            self.abort()

    def abort(self):
        self.stopped.set()
        heartbeat = getattr(self, "heartbeat", None)
        if heartbeat is not None:
            heartbeat.join(timeout=1)
        self._close_process()

    def _close_process(self):
        if self.process.poll() is None:
            try:
                os.killpg(self.process.pid, signal.SIGTERM)
            except ProcessLookupError:
                # It exited between poll and kill; wait below still reaps it.
                pass
            try:
                self.process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                os.killpg(self.process.pid, signal.SIGKILL)
                self.process.wait()
        for stream in (self.process.stdin, self.process.stdout):
            try:
                stream.close()
            except OSError:
                # The worker is reaped; preserve the original channel failure.
                pass
        CHILDREN.discard(self.process.pid)


def read_inventory(host, user, numbers):
    # Only validated host/user and positive integers enter SSH's
    # command argument. The trusted executor is streamed over stdin, not staged
    # into a mutable PR-owned directory on the host.
    args = [
        "ssh",
        f"{user}@{host}",
        "sudo",
        "python3",
        "-",
        "inventory",
        *map(str, numbers),
    ]
    source = (HERE / "cleanup-metal-resources.py").read_text()
    timeout = 180
    deadline = time.monotonic() + timeout
    try:
        output = run(args, input=source, timeout=timeout)
    except subprocess.CalledProcessError as error:
        remaining = deadline - time.monotonic()
        if error.returncode != 255 or remaining <= 0:
            raise
        print(f"Retrying metal inventory on {host} after SSH exit 255", file=sys.stderr)
        output = run(args, input=source, timeout=remaining)
    result = json.loads(output)
    if not isinstance(result, dict) or any(
        not key.isdigit() or int(key) <= 0 for key in result
    ):
        raise RuntimeError("invalid remote resource result")
    return {int(key): value for key, value in result.items()}


def inventory_hosts(hosts, user, numbers):
    results = {}
    with ThreadPoolExecutor(max_workers=min(len(hosts), 2)) as pool:
        futures = {
            host: pool.submit(read_inventory, host, user, numbers) for host in hosts
        }
        for host, future in futures.items():
            try:
                results[host] = future.result()
            except (
                OSError,
                ValueError,
                RuntimeError,
                subprocess.SubprocessError,
            ) as error:
                print(
                    f"::error::Metal inventory unverified on {host}: {error}",
                    file=sys.stderr,
                )
                results[host] = None
    return results


def maintain_hosts(hosts, user):
    source = (HERE / "cleanup-metal-resources.py").read_text()
    locks_ok = staging_ok = True
    with ThreadPoolExecutor(max_workers=min(len(hosts), 2)) as pool:
        futures = {
            host: pool.submit(
                run,
                ["ssh", f"{user}@{host}", "sudo", "python3", "-", "maintain-host"],
                input=source,
                timeout=180,
            )
            for host in hosts
        }
        for host, future in futures.items():
            try:
                report = json.loads(future.result())
                capacity = report["capacity_bytes"]
                available = report["available_bytes"]
                expired = report["expired"]
                staging_removed = report["staging_dirs_removed"]
                if (
                    any(
                        type(value) is not int
                        for value in (capacity, available, expired)
                    )
                    or not 0 <= available <= capacity
                    or capacity <= 0
                    or expired < 0
                    or (
                        staging_removed is not None
                        and (type(staging_removed) is not int or staging_removed < 0)
                    )
                ):
                    raise ValueError("invalid metal lock maintenance result")
            except (
                OSError,
                TypeError,
                ValueError,
                KeyError,
                subprocess.SubprocessError,
            ) as error:
                print(
                    f"::error::Metal host maintenance unverified on {host}: {error}",
                    file=sys.stderr,
                )
                locks_ok = False
                continue
            print(
                f"Metal locks on {host}: {available}/{capacity} bytes available, "
                f"{expired} expired records retired",
                file=sys.stderr,
            )
            if available * 5 < capacity:
                print(
                    f"::warning::Metal lock storage below 20% free on {host}",
                    file=sys.stderr,
                )
            if staging_removed is None:
                staging_ok = False
                print(
                    f"::error::Staging Runner cleanup unverified on {host}",
                    file=sys.stderr,
                )
            else:
                print(
                    f"Metal staging on {host}: {staging_removed} retired directories removed",
                    file=sys.stderr,
                )
    return locks_ok, staging_ok


def reconcile_batch(github, hosts, user, numbers, pending):
    sessions = {}
    decisions = {}
    errors = []
    started = time.monotonic()
    pages_before = github.requests
    try:
        recovery_deadline = None
        attempt_started = started
        while True:
            # All hosts must hold the locks before reading fresh authority.
            for host in hosts:
                sessions[host] = Session(
                    host, user, numbers, recovery_deadline=recovery_deadline
                )
            locked = time.monotonic()
            pulls = github.pulls(numbers)
            state_finished = time.monotonic()
            owners = github.owners(pulls, pending)
            owners_finished = time.monotonic()
            # A scheduled sweep is not cancelled by a reopen event. Refresh
            # PR state after owner discovery, at the mutation boundary.
            pulls = github.pulls(numbers)
            authorized = time.monotonic()
            selected = []
            for number in numbers:
                unresolved = sorted(
                    run_id
                    for run_id, confirmed in owners[number].items()
                    if not confirmed
                )
                if pulls[number]["state"] == "OPEN":
                    decisions[number] = {"outcome": "skipped_open"}
                elif unresolved:
                    decisions[number] = {
                        "outcome": "unverified",
                        "lifecycle_error": "; ".join(
                            f"owner association unresolved for run {run_id}, PR #{number}"
                            for run_id in unresolved
                        ),
                    }
                elif owners[number]:
                    decisions[number] = {
                        "outcome": "deferred_owner",
                        "runs": sorted(owners[number]),
                    }
                else:
                    selected.append(number)
            if not selected:
                break
            try:
                for session in sessions.values():
                    session.require_active()
            except WorkerChannelClosed:
                if (
                    recovery_deadline is not None
                    or not session.exited_255_before_deadline()
                ):
                    raise
                recovery_deadline = session.deadline
                print(
                    f"Restarting metal cleanup preparation after SSH exit 255 on {session.host}",
                    file=sys.stderr,
                )
                # No cleanup has been dispatched. Retire the entire set so
                # reacquisition cannot invert the original host lock order.
                for host in reversed(list(sessions)):
                    previous = sessions[host]
                    if previous is session:
                        previous.abort()
                    else:
                        try:
                            previous.close()
                        except (
                            OSError,
                            ValueError,
                            RuntimeError,
                            subprocess.SubprocessError,
                        ) as error:
                            # Close retires the local channel even without a
                            # receipt. Reacquisition verifies lock availability.
                            print(
                                f"Metal lock release before restart unconfirmed on {host}: {error}",
                                file=sys.stderr,
                            )
                    del sessions[host]
                decisions.clear()
                attempt_started = time.monotonic()
            else:
                break
        if selected:
            with ThreadPoolExecutor(max_workers=min(len(hosts), 2)) as pool:
                futures = {
                    host: pool.submit(
                        session.cleanup,
                        {number: pulls[number]["closedAt"] for number in selected},
                    )
                    for host, session in sessions.items()
                }
                for host, future in futures.items():
                    try:
                        result = future.result()
                    except (
                        OSError,
                        ValueError,
                        KeyError,
                        RuntimeError,
                        subprocess.SubprocessError,
                    ) as error:
                        errors.append(f"{host}: {error}")
                        result = {
                            number: {"outcome": "unverified", "error": str(error)}
                            for number in selected
                        }
                    for number in selected:
                        outcome = result[number]
                        if outcome["outcome"] not in {
                            "cleaned",
                            "already_absent",
                            "failed",
                            "unverified",
                        }:
                            raise RuntimeError("invalid cleanup outcome")
                        decisions.setdefault(number, {"hosts": {}})["hosts"][host] = (
                            outcome
                        )
        print(
            json.dumps(
                {
                    "batch": numbers,
                    "discarded_preparation_seconds": round(
                        attempt_started - started, 3
                    ),
                    "lock_seconds": round(locked - attempt_started, 3),
                    "pr_state_seconds": round(state_finished - locked, 3),
                    "owner_seconds": round(owners_finished - state_finished, 3),
                    "authorization_seconds": round(authorized - owners_finished, 3),
                    "cleanup_seconds": round(time.monotonic() - authorized, 3),
                    "github_response_pages": github.requests - pages_before,
                }
            ),
            file=sys.stderr,
        )
    except (
        OSError,
        ValueError,
        KeyError,
        RuntimeError,
        subprocess.SubprocessError,
    ) as error:
        errors.append(str(error))
    finally:
        for host, session in reversed(list(sessions.items())):
            try:
                session.close()
            except (
                OSError,
                ValueError,
                KeyError,
                RuntimeError,
                subprocess.SubprocessError,
            ) as error:
                errors.append(f"{host} release: {error}")
    if errors:
        return {
            number: {
                "outcome": "unverified",
                "lifecycle_error": "; ".join(errors),
                "resource_result": decisions.get(number),
            }
            for number in numbers
        }
    return decisions


def summarize(decisions):
    counts = Counter()
    for number, decision in sorted(decisions.items()):
        if "hosts" in decision:
            outcomes = {host["outcome"] for host in decision["hosts"].values()}
            outcome = next(
                status
                for status in ("unverified", "failed", "cleaned", "already_absent")
                if status in outcomes
            )
        else:
            outcome = decision["outcome"]
        counts[outcome] += 1
        print(
            json.dumps(
                {"pr": number, "outcome": outcome, **decision}, separators=(",", ":")
            )
        )
    print("=== Metal Resource Cleanup Summary ===")
    print(json.dumps(dict(counts), sort_keys=True))
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as handle:
            handle.write(
                "### Metal resource cleanup\n\n| Outcome | Namespaces |\n| --- | ---: |\n"
            )
            for outcome, count in sorted(counts.items()):
                handle.write(f"| {outcome} | {count} |\n")
    return bool(counts["failed"] or counts["unverified"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--maintain-hosts",
        action="store_true",
        help="maintain lock storage and reclaim retired staging directories before a full sweep",
    )
    args = parser.parse_args()
    for name in (
        "GH_TOKEN",
        "GITHUB_REPOSITORY",
        "GITHUB_RUN_ID",
        "METAL_HOSTS",
        "METAL_USER",
    ):
        if not os.environ.get(name):
            parser.error(f"missing {name}")
    if not os.environ["GITHUB_RUN_ID"].isdigit():
        parser.error("invalid workflow run ID")
    hosts = sorted(
        {host.strip() for host in os.environ["METAL_HOSTS"].split(",") if host.strip()}
    )
    user = os.environ["METAL_USER"]
    if (
        not hosts
        or any(not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]*", host) for host in hosts)
        or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_-]*", user)
    ):
        parser.error("invalid metal host or user")
    github = GitHub(os.environ["GITHUB_REPOSITORY"])
    requested = os.environ.get("RUNNER_PR_NUMBERS", "")
    if requested and any(
        not re.fullmatch(r"[1-9][0-9]*", value.strip())
        for value in requested.split(",")
    ):
        parser.error("RUNNER_PR_NUMBERS must be comma-separated positive PR numbers")
    selection = {int(value) for value in requested.split(",")} if requested else None
    dry_run = os.environ.get("DRY_RUN", "false") == "true"
    staging_ok = True
    if args.maintain_hosts and selection is None and not dry_run:
        locks_ok, staging_ok = maintain_hosts(hosts, user)
        if not locks_ok:
            return 1
    started = time.monotonic()
    inventory = inventory_hosts(hosts, user, sorted(selection) if selection else [])
    print(
        f"Metal inventory: {time.monotonic() - started:.2f}s, {len(hosts)} configured hosts",
        file=sys.stderr,
    )
    incomplete = any(value is None for value in inventory.values())
    # A close event names the PR before its first claim may have created any
    # resources. Reconcile explicit selections even when inventory is empty.
    numbers = sorted(
        selection
        if selection is not None
        else {
            number
            for resources in inventory.values()
            if resources is not None
            for number in resources
        }
    )
    pulls = github.pulls(numbers)
    numbers = [number for number in numbers if pulls[number]["state"] != "OPEN"]
    if dry_run:
        print(
            json.dumps(
                {
                    "dry_run": True,
                    "candidates": numbers,
                    "incomplete_inventory": incomplete,
                }
            )
        )
        return int(incomplete)
    if incomplete:
        summarize(
            {
                number: {
                    "outcome": "unverified",
                    "error": "all-host inventory incomplete",
                }
                for number in numbers
            }
        )
        return 1
    decisions = {}
    pending = {number: pulls[number] for number in numbers}
    for offset in range(0, len(numbers), BATCH_SIZE):
        batch = numbers[offset : offset + BATCH_SIZE]
        for number in batch:
            del pending[number]
        # Includes all-host readiness/authorization and the 480s host operation.
        signal.alarm(720)
        try:
            decisions.update(reconcile_batch(github, hosts, user, batch, pending))
        finally:
            signal.alarm(0)
    return int(summarize(decisions) or not staging_ok)


if __name__ == "__main__":

    def terminate(signum, _frame):
        CANCELLED.set()
        for pid in list(CHILDREN):
            try:
                os.killpg(pid, signal.SIGTERM)
            except ProcessLookupError:
                # A child may exit between the registry snapshot and signal.
                pass
        raise SystemExit(128 + signum)

    def batch_deadline(_signum, _frame):
        for pid in list(CHILDREN):
            try:
                os.killpg(pid, signal.SIGTERM)
            except ProcessLookupError:
                # A child may exit between the registry snapshot and signal.
                pass
        raise TimeoutError("cleanup batch deadline exceeded")

    signal.signal(signal.SIGALRM, batch_deadline)
    signal.signal(signal.SIGINT, terminate)
    signal.signal(signal.SIGTERM, terminate)
    signal.signal(signal.SIGHUP, terminate)
    try:
        sys.exit(main())
    except (
        OSError,
        ValueError,
        KeyError,
        RuntimeError,
        subprocess.SubprocessError,
    ) as error:
        print(f"::error::Metal cleanup unverified: {error}", file=sys.stderr)
        sys.exit(1)
