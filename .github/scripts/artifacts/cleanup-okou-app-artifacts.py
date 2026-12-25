"""Expire unreferenced Web App and Desktop builds and Web App source maps in R2.

Run from the checkout with git access to origin, curl, AWS CLI v2, and the static
R2 environment from cleanup-app-artifacts.yml. Defaults to preview. Only the
scheduled main workflow may apply. An incomplete listing or delete fails the job.
"""

import argparse
import json
import os
import re
import subprocess
from datetime import UTC, datetime, timedelta
from tempfile import NamedTemporaryFile

METADATA = {"ready.json", "manifest.json"}
WEB_FILES = METADATA | {"dist.tar.gz"}
DESKTOP_FILES = METADATA | {"app.tar.gz", "okou-app.tar.gz", "okou-dsyms.tar.gz"}
BUILD_KEY = re.compile(r"((?:okou-app|okou-desktop)/[0-9a-f]{40})/(.*)", re.DOTALL)

# The per-file Web App publisher was retired in #23991. Bound this backfill
# to the original July objects even if a future publisher reuses their names.
LEGACY_START = datetime(2026, 7, 1, tzinfo=UTC)
LEGACY_END = datetime(2026, 7, 30, 8, 40, 1, tzinfo=UTC)
LEGACY_FILES = METADATA | {
    ".gitkeep",
    "index.html",
    "manifest.webmanifest",
    "mockServiceWorker.js",
    "robots.txt",
    "sw.js",
    "icons/icon-192.png",
    "icons/icon-512.png",
    "icons/icon-512-maskable.png",
    "onboarding/zero-avatar-face.svg",
    "onboarding/zero-avatar-hair.svg",
    "onboarding/zero-avatar-head.svg",
}
LEGACY_ASSET = re.compile(
    r"assets/[\w.-]+-[\w-]{8,}\.(?:js(?:\.map)?|css|ttf|woff2?)", re.ASCII
)
ASSETS = "okou-app/assets/"
# Match the hashed source maps published by publish-okou-app-assets.sh.
SOURCE_MAP = re.compile(r"[\w.-]+-[\w-]{8,}\.\w+\.map", re.ASCII)
HEX = "0123456789abcdef"
# Keep archive listings separate from the shared asset inventory.
PREFIXES = (
    [f"okou-app/{c}" for c in HEX if c != "a"]
    + [f"okou-app/a{c}" for c in HEX]
    + ["okou-desktop/"]
)
RELEASES = ("app-v", "app-worker-v", "desktop-v", "okou-desktop-v")


def protected_commits():
    # ls-remote includes the peeled commit for annotated tags as well.
    output = subprocess.check_output(
        [
            "git",
            "ls-remote",
            "--exit-code",
            "origin",
            "refs/heads/*",
            "refs/pull/*/merge",
            "refs/tags/*",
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
        any(ref.startswith("refs/tags/" + prefix) for ref in refs)
        for prefix in RELEASES
    ):
        raise RuntimeError("Missing main or release refs, refusing cleanup")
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


def pages(prefix, start_after=None):
    cursor = ["--start-after", start_after] if start_after else []
    seen = set()
    while True:
        page = s3("list-objects-v2", "--prefix", prefix, "--no-paginate", *cursor)
        rows = page.get("Contents", [])
        if (
            page["KeyCount"] != len(rows)
            or len(rows) > 1000
            or type(page["IsTruncated"]) is not bool
        ):
            raise RuntimeError("Incomplete R2 inventory")
        if any(not row["Key"].startswith(prefix) for row in rows):
            raise RuntimeError("R2 returned an object outside the requested prefix")
        token = page.get("NextContinuationToken")
        if page["IsTruncated"] and (not token or token in seen):
            raise RuntimeError("Invalid R2 inventory cursor")
        yield rows
        if not page["IsTruncated"]:
            return
        seen.add(token)
        cursor = ["--continuation-token", token]


def identity(row):
    return datetime.fromisoformat(row["LastModified"]), row["ETag"], row["Size"]


def inventory_builds(prefix, first=None, last=None):
    # Keep every file for each commit, including unknown and recent files.
    # A directory can span multiple pages.
    builds = {}
    for rows in pages(prefix, first):
        for row in rows:
            match = BUILD_KEY.fullmatch(row["Key"])
            if not match:
                continue
            path, name = match.groups()
            if last and path > last:
                return builds
            builds.setdefault(path, {})[name] = identity(row)
    return builds


def eligible(path, files, cutoff):
    if any(modified >= cutoff for modified, _, _ in files.values()):
        return False
    if path.startswith("okou-desktop/"):
        return files.keys() <= DESKTOP_FILES
    if files.keys() <= WEB_FILES:
        return True
    # Require the retired layout. Mixed archive/tree builds and unknown
    # paths stay intact. A previous sweep may already have withdrawn ready.json.
    return (
        {"index.html", "manifest.json"} <= files.keys()
        and any(name.startswith("assets/") for name in files)
        and all(
            LEGACY_START <= modified < LEGACY_END
            and (name in LEGACY_FILES or LEGACY_ASSET.fullmatch(name))
            for name, (modified, _, _) in files.items()
        )
    )


def delete(keys):
    for offset in range(0, len(keys), 1000):
        delete_page(keys[offset : offset + 1000])


def delete_page(keys):
    body = {"Objects": [{"Key": key} for key in keys], "Quiet": False}
    # A page of long asset names can exceed the Linux argument length limit.
    with NamedTemporaryFile(mode="w", encoding="utf-8") as payload:
        json.dump(body, payload)
        payload.flush()
        response = s3("delete-objects", "--delete", f"file://{payload.name}")
    confirmed = {item["Key"] for item in response.get("Deleted", [])}
    if response.get("Errors") or confirmed != set(keys):
        raise RuntimeError("R2 did not confirm all deletions, stopping cleanup")


def source_map_batches(cutoff):
    after = None
    for rows in pages(ASSETS):
        batch = {}
        for row in rows:
            key = row["Key"]
            if SOURCE_MAP.fullmatch(key.removeprefix(ASSETS)):
                version = identity(row)
                if version[0] < cutoff:
                    batch[key] = version
        if batch:
            yield after, batch
        if rows:
            after = rows[-1]["Key"]


def serving_source_maps():
    # Conditional uploads do not refresh LastModified when a release reuses
    # a chunk. The serving shell identifies its build even after a rollback.
    def fetch(url):
        return subprocess.check_output(
            ["curl", "-qfsS", "--max-time", "20", "--max-filesize", "2097152", url],
            text=True,
            timeout=25,
        )

    commits = re.findall(
        r'<meta name="okou-app-git-commit-sha" content="([0-9a-f]{40})"',
        fetch("https://app.okou.ai/"),
    )
    if len(commits) != 1:
        raise RuntimeError("Unknown serving App build, refusing map cleanup")
    sha = commits[0]
    manifest = json.loads(fetch(f"https://static.okou.io/okou-app/{sha}/manifest.json"))
    if manifest["version"] != 1 or manifest["commitSha"] != sha:
        raise RuntimeError("Serving App manifest mismatch, refusing map cleanup")
    maps = {
        "okou-app/" + item["path"]
        for item in manifest["files"]
        if item["path"].endswith(".js.map")
    }
    if not any(key.startswith(ASSETS + "index-") for key in maps):
        raise RuntimeError("Serving App has no entry source map, refusing map cleanup")
    return maps


def cleanup_source_maps(batches, apply):
    serving = serving_source_maps() if batches else set()
    count = size = skipped = 0
    for after, batch in batches:
        for key in serving.intersection(batch):
            del batch[key]
            skipped += 1
        if not batch:
            continue
        if apply:
            # Re-read just this page. New keys can move candidates off the page.
            # Leave those and any changed objects for the next daily inventory.
            stable = [
                row["Key"]
                for row in next(pages(ASSETS, after))
                if row["Key"] in batch and identity(row) == batch[row["Key"]]
            ]
            delete(stable)
            skipped += len(batch) - len(stable)
        else:
            stable = list(batch)
        count += len(stable)
        size += sum(batch[key][2] for key in stable)
    noun = "source map" if count == 1 else "source maps"
    print(
        f"{'Deleted' if apply else 'Would delete'} {count} standalone {noun}, "
        f"{size} bytes. Skipped {skipped} serving, changed or displaced maps."
    )


def remove_batch(prefix, batch):
    # A large first sweep can span new tags, previews and rebuilds.
    protected = protected_commits()
    current = inventory_builds(prefix, min(batch), max(batch))
    stable = {
        path: files
        for path, files in batch.items()
        if path.split("/")[1] not in protected and current.get(path) == files
    }
    markers = [
        f"{path}/ready.json" for path, files in stable.items() if "ready.json" in files
    ]
    if markers:
        # Stop advertising availability before touching any payloads. A build
        # may start publishing again as soon as its marker disappears.
        delete(markers)
        remaining = inventory_builds(prefix, min(stable), max(stable))
        for path, files in stable.items():
            expected = {
                name: item for name, item in files.items() if name != "ready.json"
            }
            if remaining.get(path, {}) != expected:
                raise RuntimeError(
                    "Build changed after marker removal, stopping cleanup"
                )
    # Keep each tree together when it fits, so a stopped sweep leaves the
    # next tree's identifying files intact for the next inventory.
    pending = []
    for path, files in stable.items():
        keys = [f"{path}/{name}" for name in files if name != "ready.json"]
        if len(pending) + len(keys) > 1000:
            delete(pending)
            pending = []
        pending.extend(keys)
    delete(pending)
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
        raise RuntimeError("Only scheduled cleanup on main may delete objects")

    cutoff = datetime.now(UTC) - timedelta(days=7)
    inventory = {}
    for prefix in PREFIXES:
        inventory[prefix] = {
            path: files
            for path, files in inventory_builds(prefix).items()
            if eligible(path, files, cutoff)
        }
    map_batches = list(source_map_batches(cutoff))
    protected = protected_commits()
    print(
        f"Cutoff {cutoff.isoformat()}, {len(protected)} protected commits", flush=True
    )
    cleanup_source_maps(map_batches, apply)
    selected = {"Web App": [], "July Web App": [], "Desktop": []}
    changed = 0
    for prefix, builds in inventory.items():
        candidates = sorted(p for p in builds if p.split("/")[1] not in protected)
        if candidates:
            print(
                f"{prefix}…: {len(candidates)} candidates, first {candidates[0]}",
                flush=True,
            )
        # Recheck up to 500 builds together, then split large payload lists.
        for offset in range(0, len(candidates), 500):
            batch = {path: builds[path] for path in candidates[offset : offset + 500]}
            if apply:
                stable = remove_batch(prefix, batch)
                changed += len(batch) - len(stable)
                batch = stable
            for path, files in batch.items():
                if path.startswith("okou-desktop/"):
                    selected["Desktop"].append(files)
                elif "index.html" in files:
                    selected["July Web App"].append(files)
                else:
                    selected["Web App"].append(files)
    for kind, groups in selected.items():
        count = sum(len(files) for files in groups)
        size = sum(length for files in groups for _, _, length in files.values())
        noun = "build" if len(groups) == 1 else "builds"
        print(
            f"{'Deleted' if apply else 'Would delete'} {len(groups)} {kind} {noun}, "
            f"{count} objects, {size} bytes."
        )
    print(f"Skipped {changed} changed or newly protected builds.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--dry-run", action="store_true")
    mode.add_argument("--apply", action="store_true")
    cleanup(parser.parse_args().apply)
