#!/usr/bin/env python3
"""Run the queue's native producers and SwiftLint together on one reserved Mac.

From the checkout root, pass the private Xcode and SwiftLint cache directories.
RUNNER_TEMP must be job-owned on the same volume, with toolchain.json captured
and IOS_TEST_DESTINATION already booted. Leave the unsigned archive, package
and lint inputs in RUNNER_TEMP. Only an isolated simulator failure can propagate exit 70.
"""

import hashlib
import json
import os
import re
import signal
import subprocess
import sys
import time
from pathlib import Path

LOCK = Path(
    "ios/Okou.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
)
ROOTS = ("okou-ios-ci", "okou-ios-promotion")
CACHES = ("SourcePackages", "DerivedData/CompilationCache.noindex")


def move_caches(source, destination, *, include_sources=True):
    for root in ROOTS:
        for entry in CACHES:
            if entry == "SourcePackages" and not include_sources:
                continue
            src = source / root / entry
            dst = destination / root / entry
            if src.resolve() != src or dst.resolve() != dst or not src.is_dir():
                raise ValueError(f"Unexpected cache path: {entry}")
            dst.parent.mkdir(parents=True, exist_ok=True)
            src.rename(dst)


def restore(cache, temp, key):
    # Claim the single slot for this job. Failed or interrupted builds leave no
    # reusable entry. The runner retires the previous directory with its temp.
    if not cache.exists():
        return False
    previous = temp / "previous-native-cache"
    cache.rename(previous)
    record = json.loads((previous / "source.json").read_text())
    commit = record["commit"]
    if key != record["key"] or not re.fullmatch(r"[0-9a-f]{40}", commit):
        return False
    # HEAD^ may still be in the queue. Only reuse a build already on the
    # protected main revision that dispatched this worker.
    main = os.environ.get("GITHUB_SHA", "")
    if (
        not re.fullmatch(r"[0-9a-f]{40}", main)
        or subprocess.run(
            ["git", "merge-base", "--is-ancestor", commit, main],
            check=False,
            stderr=subprocess.DEVNULL,
        ).returncode
    ):
        return False
    # SwiftPM records absolute paths to downloaded XCFrameworks and local
    # packages. Re-resolve from the pins after a move, even with the same lock.
    same_paths = record["checkout"] == str(Path.cwd()) and record["temp"] == str(temp)
    if same_paths:
        for root in ROOTS:
            subprocess.run(
                [
                    sys.executable,
                    "ios/scripts/prepare-package-sources.py",
                    "--check-cache",
                    LOCK,
                    previous / root,
                ],
                check=True,
            )
    move_caches(previous, temp, include_sources=same_paths)
    print("Restored local Xcode compilation caches", flush=True)
    return same_paths


def prepare_sources(temp, warm):
    # Both Xcode invocations use system Git and the same job-local mirrors.
    sources = subprocess.check_output(
        [sys.executable, "ios/scripts/prepare-package-sources.py", LOCK, temp],
        text=True,
    ).strip()
    os.environ.update(
        GIT_CONFIG_GLOBAL=str(temp / "package-sources.gitconfig"),
        IOS_PACKAGE_SOURCES_DIR=sources,
        IOS_SWIFTPM_CACHE_HIT=str(warm).lower(),
        IOS_BUILD_CACHE_ENABLED="true",
        IOS_ARCHIVE_CACHE_ENABLED="true",
        IOS_ARCHIVE_DIR=str(temp / "okou-ios-promotion"),
    )


def run_producers(temp, warm, lint_cache):
    """Complete all branches and preserve build failures over a lost simulator."""
    children = []

    def start(script, *args):
        proc = subprocess.Popen(
            ["bash", f"ios/scripts/{script}.sh", *args], process_group=0
        )
        children.append(proc)
        return proc

    try:
        # Start before installing the app's Git rewrites. SwiftLint has its own pins.
        lint = start("ci-swiftlint", lint_cache)
        prepare_sources(temp, warm)
        archive = start("build-archive")
        packages = start("ci-package-test")
        build = start("ci-test", "build")
        simulator = None
        if build.wait() == 0:
            simulator = start("ci-test", "run").wait()
        package_status = packages.wait()
        archive_status = archive.wait()
        lint_status = lint.wait()
        print(
            f"App build={build.returncode} packages={package_status} "
            f"archive={archive_status} simulator={simulator} lint={lint_status}",
            flush=True,
        )
        if build.returncode or package_status or archive_status or lint_status:
            return 1
        return simulator
    finally:
        for proc in children:
            if proc.poll() is None:
                try:
                    os.killpg(proc.pid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait()


def main(cache, lint_cache):
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))
    started = time.monotonic()
    temp = Path(os.environ["RUNNER_TEMP"]).resolve()
    tools = temp / "toolchain.json"
    archive = temp / "okou-ios-promotion"
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    if (
        commit != os.environ["QUEUE_SHA"]
        or cache.is_symlink()
        or lint_cache.is_symlink()
    ):
        raise ValueError("Unexpected queue checkout or cache directory")
    cache = cache.resolve()
    for root in ROOTS:
        (temp / root).mkdir()
    key = hashlib.sha256(tools.read_bytes() + LOCK.read_bytes()).hexdigest()
    warm = restore(cache, temp, key)
    print(f"Local SwiftPM checkouts restored: {warm}", flush=True)

    result = run_producers(temp, warm, lint_cache)
    if result:
        return result

    for output in (archive / "inputs.json", temp / "package-inputs.json"):
        subprocess.run(
            [
                sys.executable,
                "ios/scripts/archive-promotion.py",
                "inputs",
                "--toolchain",
                tools,
                "--output",
                output,
            ],
            check=True,
        )
    # The linter is built from protected main. Keep its verified tool across
    # unrelated lockfile changes, cold Xcode caches and failed queue builds.
    new_tool = temp / "next-swiftlint-cache"
    if new_tool.is_dir():
        lint_cache.parent.mkdir(parents=True, exist_ok=True)
        if lint_cache.exists():
            lint_cache.rename(temp / "previous-swiftlint-cache")
        new_tool.rename(lint_cache)

    # Keep only locked checkouts and Xcode's compiler cache. Never reuse build
    # products, Swift test scratch directories, test records or signed material.
    staged = temp / "next-native-cache"
    move_caches(temp, staged)
    record = {
        "key": key,
        "commit": commit,
        "checkout": str(Path.cwd()),
        "temp": str(temp),
    }
    (staged / "source.json").write_text(json.dumps(record))
    cache.parent.mkdir(parents=True, exist_ok=True)
    staged.rename(cache)
    print(f"iOS native build and tests: {time.monotonic() - started:.1f} seconds")
    return 0


if __name__ == "__main__":
    sys.exit(main(Path(sys.argv[1]), Path(sys.argv[2])))
