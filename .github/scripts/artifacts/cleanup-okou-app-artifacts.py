"""Expire untagged Web App archives in the static R2 bucket.

Run from the checkout with git access to origin, AWS CLI v2, and the static
R2 environment from cleanup-app-artifacts.yml. Defaults to preview. Only the
scheduled main workflow may apply. An incomplete listing or delete fails the job.
"""

import argparse
import json
import os
import re
import subprocess
from datetime import UTC, datetime, timedelta

FILES = {"ready.json", "manifest.json", "dist.tar.gz"}
HEX = "0123456789abcdef"
# Split 'a' one digit deeper so no list ever traverses okou-app/assets/.
PREFIXES = [f"okou-app/{c}" for c in HEX if c != "a"] + [f"okou-app/a{c}" for c in HEX]
RELEASES = ("refs/tags/app-v", "refs/tags/app-worker-v")


def protected_commits():
    # ls-remote includes the peeled commit for annotated tags as well.
    output = subprocess.check_output(
        [
            "git",
            "ls-remote",
            "--exit-code",
            "origin",
            "refs/heads/main",
            "refs/pull/*/merge",
            "refs/heads/gh-readonly-queue/main/*",
            *(prefix + "*" for prefix in RELEASES),
        ],
        text=True,
        timeout=90,
    )
    refs = {}
    for line in output.splitlines():
        sha, ref = line.split("\t")
        if not re.fullmatch("[0-9a-f]{40}", sha):
            raise ValueError("Invalid git ref identity")
        refs[ref] = sha
    if "refs/heads/main" not in refs or not all(
        any(ref.startswith(prefix) for ref in refs) for prefix in RELEASES
    ):
        raise RuntimeError("Missing main or App release refs, refusing cleanup")
    return set(refs.values())


def s3(operation, *args):
    account = os.environ["R2_ACCOUNT_ID"]
    result = subprocess.run(
        [
            "aws",
            "s3api",
            operation,
            "--bucket",
            os.environ["R2_BUCKET_NAME"],
            "--endpoint-url",
            f"https://{account}.r2.cloudflarestorage.com",
            "--output",
            "json",
            "--no-cli-pager",
            *args,
        ],
        env=dict(
            os.environ,
            AWS_MAX_ATTEMPTS="1",
            AWS_RETRY_MODE="standard",
            AWS_REQUEST_CHECKSUM_CALCULATION="WHEN_REQUIRED",
        ),
        capture_output=True,
        check=False,
        timeout=90,
    )
    if result.returncode:
        raise RuntimeError(f"R2 {operation} failed (exit {result.returncode})")
    return json.loads(result.stdout)


def objects(prefix, first=None, last=None):
    cursor = ["--start-after", f"okou-app/{first}"] if first else []
    seen = set()
    while True:
        page = s3("list-objects-v2", "--prefix", prefix, "--no-paginate", *cursor)
        rows = page.get("Contents", [])
        if page["KeyCount"] != len(rows) or type(page["IsTruncated"]) is not bool:
            raise RuntimeError("Incomplete R2 inventory")
        for row in rows:
            key = row["Key"]
            if not key.startswith(prefix):
                raise RuntimeError("R2 returned an object outside the requested prefix")
            if last and key.split("/", 2)[1] > last:
                return
            yield row
        if not page["IsTruncated"]:
            return
        token = page.get("NextContinuationToken")
        if not token or token in seen:
            raise RuntimeError("Invalid R2 inventory cursor")
        seen.add(token)
        cursor = ["--continuation-token", token]


def expired(rows, cutoff):
    builds = {}
    for row in rows:
        match = re.fullmatch(r"okou-app/([0-9a-f]{40})/(.*)", row["Key"], re.DOTALL)
        if not match:
            continue
        sha, name = match.groups()
        modified = datetime.fromisoformat(row["LastModified"])
        # A single fresh file or an unfamiliar layout protects the entire build,
        # even when the listing splits its files across pages.
        if name not in FILES or modified >= cutoff:
            builds[sha] = None
        elif (build := builds.setdefault(sha, {})) is not None:
            build[name] = (modified, row["ETag"], row["Size"])
    return {sha: build for sha, build in builds.items() if build}


def delete(keys):
    if not keys:
        return
    body = {"Objects": [{"Key": key} for key in keys], "Quiet": False}
    response = s3("delete-objects", "--delete", json.dumps(body))
    confirmed = {item["Key"] for item in response.get("Deleted", [])}
    if response.get("Errors") or confirmed != set(keys):
        raise RuntimeError("R2 did not confirm all deletions, stopping cleanup")


def remove_batch(prefix, batch, cutoff):
    # A large first sweep can span new tags, previews and rebuilds.
    protected = protected_commits()
    current = expired(objects(prefix, min(batch), max(batch)), cutoff)
    stable = {
        sha: files
        for sha, files in batch.items()
        if sha not in protected and current.get(sha) == files
    }
    markers = [
        f"okou-app/{sha}/ready.json"
        for sha, files in stable.items()
        if "ready.json" in files
    ]
    if markers:
        # Stop advertising availability before touching any payloads. A build
        # may start publishing again as soon as its marker disappears.
        delete(markers)
        remaining = expired(objects(prefix, min(stable), max(stable)), cutoff)
        for sha, files in stable.items():
            expected = {
                name: item for name, item in files.items() if name != "ready.json"
            }
            if remaining.get(sha, {}) != expected:
                raise RuntimeError(
                    "App archive changed after marker removal, stopping cleanup"
                )
    delete(
        [
            f"okou-app/{sha}/{name}"
            for sha, files in stable.items()
            for name in files
            if name != "ready.json"
        ]
    )
    return stable


def cleanup(apply):
    if os.environ["R2_BUCKET_NAME"] != "vm0-static-prod" or not re.fullmatch(
        "[0-9a-f]{32}", os.environ["R2_ACCOUNT_ID"]
    ):
        raise ValueError(
            "Expected the production static R2 bucket and a valid account ID"
        )
    if apply and (
        os.environ.get("GITHUB_REPOSITORY") != "okou-ai/okou"
        or os.environ.get("GITHUB_REF") != "refs/heads/main"
        or os.environ.get("GITHUB_EVENT_NAME") != "schedule"
    ):
        raise RuntimeError("Only scheduled cleanup on main may delete archives")

    cutoff = datetime.now(UTC) - timedelta(days=7)
    inventory = {prefix: expired(objects(prefix), cutoff) for prefix in PREFIXES}
    protected = protected_commits()
    print(
        f"Cutoff {cutoff.isoformat()}, {len(protected)} protected commits", flush=True
    )
    count = files = size = changed = 0
    for prefix, builds in inventory.items():
        candidates = sorted(builds.keys() - protected)
        if candidates:
            print(
                f"{prefix}…: {len(candidates)} candidates, first {candidates[0]}",
                flush=True,
            )
        # At most 500 markers followed by 1,000 payloads per batch.
        for offset in range(0, len(candidates), 500):
            batch = {sha: builds[sha] for sha in candidates[offset : offset + 500]}
            if apply:
                stable = remove_batch(prefix, batch, cutoff)
                changed += len(batch) - len(stable)
                batch = stable
            count += len(batch)
            for build in batch.values():
                files += len(build)
                size += sum(length for _, _, length in build.values())
    print(
        f"{'Deleted' if apply else 'Would delete'} {count} builds, {files} objects, "
        f"{size} bytes. Skipped {changed} changed builds."
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--dry-run", action="store_true")
    mode.add_argument("--apply", action="store_true")
    cleanup(parser.parse_args().apply)
