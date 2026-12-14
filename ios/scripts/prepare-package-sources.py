#!/usr/bin/env python3
"""Fetch locked Git revisions into job-owned shallow sources for system Git.

Usage: prepare-package-sources.py Package.resolved BUILD_ROOT [PREPARED_SOURCES]
With --check-cache Package.resolved BUILD_ROOT, exit 0 only if every restored
checkout matches its pin. A miss requires normal locked package resolution.
Writes BUILD_ROOT/package-sources.gitconfig only after every fetch succeeds.
The caller includes that file in Git's runtime configuration for SwiftPM.
A failed or timed-out fetch is retried in a fresh repository; each retry is
reported on stderr, and the last attempt's error fails the script.
Prints the source directory for transfer to another job. Prepared sources are
checked against every locked revision before publishing a relocated config.
"""

import concurrent.futures
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

# All attempts for one package must finish inside the five-minute CI job.
FETCH_TIMEOUT_SECONDS = 60
# Seconds to wait before each retry; 0 ends the attempts.
FETCH_RETRY_DELAYS = (2, 4, 0)


def prepare(resolved, build_root, prepared_sources=None):
    pins = json.loads(resolved.read_text())["pins"]
    sources = prepared_sources or Path(
        tempfile.mkdtemp(prefix="package-sources-", dir=build_root)
    )

    def fetch(indexed_pin):
        index, pin = indexed_pin
        repo = sources / str(index)
        revision = pin["state"]["revision"]
        for attempt, delay in enumerate(FETCH_RETRY_DELAYS, start=1):
            subprocess.run(["git", "init", "--quiet", "--bare", str(repo)], check=True)
            try:
                subprocess.run(
                    [
                        "git",
                        "-C",
                        str(repo),
                        "fetch",
                        "--quiet",
                        "--depth=1",
                        "--no-tags",
                        "--",
                        pin["location"],
                        f"{revision}:refs/heads/pinned",
                    ],
                    check=True,
                    timeout=FETCH_TIMEOUT_SECONDS,
                )
                break
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
                if not delay:
                    raise
                reason = (
                    f"timed out after {FETCH_TIMEOUT_SECONDS}s"
                    if isinstance(error, subprocess.TimeoutExpired)
                    else f"exited with status {error.returncode}"
                )
                print(
                    f"Fetch attempt {attempt}/{len(FETCH_RETRY_DELAYS)} for "
                    f"{pin['location']} {reason}; retrying in {delay}s",
                    file=sys.stderr,
                )
            time.sleep(delay)
            # A killed fetch can leave lock files, so retry in a new repository.
            shutil.rmtree(repo)
        subprocess.run(
            ["git", "-C", str(repo), "symbolic-ref", "HEAD", "refs/heads/pinned"],
            check=True,
        )
        if version := pin["state"].get("version"):
            subprocess.run(
                [
                    "git",
                    "-C",
                    str(repo),
                    "update-ref",
                    f"refs/tags/{version}",
                    revision,
                ],
                check=True,
            )
        return pin["location"], repo.as_uri()

    if prepared_sources is None:
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            mirrors = list(pool.map(fetch, enumerate(pins)))
    else:
        mirrors = []
        for index, pin in enumerate(pins):
            repo = sources / str(index)
            revision = subprocess.check_output(
                ["git", "-C", str(repo), "rev-parse", "refs/heads/pinned"], text=True
            ).strip()
            if revision != pin["state"]["revision"]:
                raise ValueError(f"Prepared source revision differs: {pin['identity']}")
            mirrors.append((pin["location"], repo.as_uri()))
    config = sources / "gitconfig"
    config.touch()
    for original, mirror in mirrors:
        # SwiftPM normalizes an optional .git suffix before cloning.
        base = original.removesuffix(".git")
        for location in (base, base + ".git"):
            subprocess.run(
                [
                    "git",
                    "config",
                    "--file",
                    str(config),
                    "--add",
                    f"url.{mirror}.insteadOf",
                    location,
                ],
                check=True,
            )
    os.replace(config, build_root / "package-sources.gitconfig")
    return sources


def check_cache(resolved, build_root):
    packages = build_root / "SourcePackages"
    checkouts = packages / "checkouts"
    if not (packages / "workspace-state.json").is_file() or not checkouts.is_dir():
        return False
    expected = {
        pin["identity"].lower(): pin["state"]["revision"]
        for pin in json.loads(resolved.read_text())["pins"]
    }
    if not expected:
        return False
    for checkout in checkouts.iterdir():
        pin = expected.pop(checkout.name.lower(), None)
        if not pin or not (checkout / ".git").exists():
            return False
        git = ["git", "-C", str(checkout)]
        head = subprocess.run(
            [*git, "rev-parse", "--verify", "HEAD"],
            capture_output=True,
            text=True,
            check=False,
        )
        if head.returncode or head.stdout.strip() != pin:
            return False
        if subprocess.run(
            [*git, "diff", "--quiet", "HEAD", "--"], check=False
        ).returncode:
            return False
    return not expected


if __name__ == "__main__":
    if sys.argv[1] == "--check-cache":
        sys.exit(0 if check_cache(Path(sys.argv[2]), Path(sys.argv[3])) else 1)
    print(
        prepare(
            Path(sys.argv[1]),
            Path(sys.argv[2]).resolve(),
            Path(sys.argv[3]).resolve() if len(sys.argv) == 4 else None,
        )
    )
