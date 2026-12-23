"""Restore or publish Android Gradle dependency archives on Linux CI.

Run restore or publish at the checkout root with Python 3.11+, AWS CLI, GNU
tar and zstd. The workflow supplies R2_ACCOUNT_ID, R2_BUCKET_NAME, step-only
AWS credentials, RUNNER_OS, RUNNER_ARCH and the GRADLE_INPUTS fingerprint.
GRADLE_USER_HOME defaults to ~/.gradle. Archives are stored under
android-gradle-dependencies/dependencies-v2/<os>-<arch>/<wrapper>.tar.zst and
expired by a 14-day R2 Object Lifecycle Rule. Restore writes refresh=true and
the restore-time inputs fingerprint to GITHUB_OUTPUT for a missing, corrupt,
incompatible or aging (>=7d) seed. Publish takes that GRADLE_INPUTS value on
main shard 0 and uploads the validated archive. Both commands log safe numeric
phase timings without URLs, keys or credentials. Configuration errors fail the
step. Restore misses let Gradle resolve locally.
"""

from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time

HOME = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
WRAPPER = Path("android/gradle/wrapper/gradle-wrapper.properties")
MODULES = Path("caches/modules-2")
DISTS = Path("wrapper/dists")
DSL_ROOTS = (Path("kotlin-dsl/scripts"), Path("kotlin-dsl/accessors"))
TRANSFORM_KEY = re.compile(r"[0-9a-f]{32}")
CLASSPATH_MARKER = Path("transformed/.gradle-instrumented-classpath.marker")
TRANSFORM_FILES = {Path("metadata.bin"), Path("results.bin"), CLASSPATH_MARKER}
MAX_ARCHIVE = 1024**3
MAX_EXPANDED = 2 * MAX_ARCHIVE
MAX_SEED_AGE = timedelta(days=7)
INPUTS_PATTERN = re.compile(r"[A-Za-z0-9._-]{1,128}")
HELPER_MS_PATTERN = re.compile(r"[0-9]{1,7}")
METRIC_ORDER = (
    "helper_ms",
    "transfer_ms",
    "archive_ms",
    "validate_ms",
    "extract_ms",
    "upload_ms",
    "total_ms",
    "bytes",
    "files",
)


def elapsed_ms(start):
    return max(0, round((time.monotonic() - start) * 1000))


@contextmanager
def timed(metrics, key):
    start = time.monotonic()
    try:
        yield
    finally:
        metrics[key] = elapsed_ms(start)


def helper_fetch_ms():
    raw = os.getenv("GRADLE_CACHE_HELPER_FETCH_MS", "").strip()
    if HELPER_MS_PATTERN.fullmatch(raw):
        return int(raw)
    return None


def validate_inputs(inputs):
    if not INPUTS_PATTERN.fullmatch(inputs):
        raise ValueError("invalid inputs fingerprint")


def parse_last_modified(value):
    if not isinstance(value, str):
        return None
    text = value.strip()
    if not text:
        return None
    try:
        modified = datetime.fromisoformat(text)
    except ValueError:
        try:
            modified = parsedate_to_datetime(text)
        except (TypeError, ValueError):
            return None
    if modified is None or modified.tzinfo is None:
        return None
    return modified.astimezone(timezone.utc)


def seed_needs_age_refresh(result):
    modified = parse_last_modified(result.get("LastModified"))
    if modified is None:
        return True
    return datetime.now(timezone.utc) - modified >= MAX_SEED_AGE


def format_metrics(metrics, start, helper_ms=None):
    ordered = {}
    if helper_ms is not None:
        ordered["helper_ms"] = helper_ms
    for key in METRIC_ORDER:
        if key in metrics and key not in ("helper_ms", "total_ms"):
            ordered[key] = int(metrics[key])
    ordered["total_ms"] = (helper_ms or 0) + elapsed_ms(start)
    return " ".join(f"{key}={ordered[key]}" for key in METRIC_ORDER if key in ordered)


def transfer(operation, *args):
    account = os.environ["R2_ACCOUNT_ID"]
    with WRAPPER.open("rb") as source:
        wrapper = hashlib.file_digest(source, "sha256").hexdigest()
    platform = f"{os.environ['RUNNER_OS']}-{os.environ['RUNNER_ARCH']}"
    key = f"android-gradle-dependencies/dependencies-v2/{platform}/{wrapper}.tar.zst"
    result = subprocess.run(
        ["aws", "s3api", operation, "--region", "auto", "--output", "json",
         "--endpoint-url", f"https://{account}.r2.cloudflarestorage.com",
         "--bucket", os.environ["R2_BUCKET_NAME"], "--key", key,
         "--cli-connect-timeout", "4", "--cli-read-timeout", "15", *args],
        env=dict(os.environ, AWS_MAX_ATTEMPTS="1", AWS_EC2_METADATA_DISABLED="true",
                 AWS_REQUEST_CHECKSUM_CALCULATION="WHEN_REQUIRED",
                 AWS_RESPONSE_CHECKSUM_VALIDATION="WHEN_REQUIRED"),
        capture_output=True, timeout=45,
    )
    if operation == "get-object" and result.returncode and b"(NoSuchKey)" in result.stderr:
        return None
    result.check_returncode()
    return json.loads(result.stdout)


def initialization_cache():
    match = re.search(rb"(?m)^distributionUrl=.*/gradle-([0-9]+(?:\.[0-9]+)+)-(?:bin|all)\.zip\s*$",
                      WRAPPER.read_bytes())
    return Path("caches") / match[1].decode("ascii") if match else None


def initialization_roots(cache):
    for root in DSL_ROOTS:
        if (HOME / cache / root).is_dir():
            yield cache / root
    # Other transforms include project-specific snapshots and empty outputs.
    for directory in (HOME / cache / "transforms").glob("*"):
        if TRANSFORM_KEY.fullmatch(directory.name) and (directory / CLASSPATH_MARKER).is_file():
            yield directory.relative_to(HOME)


def validate_initialization_entry(path, transforms):
    if any(root in path.parents for root in DSL_ROOTS):
        return
    parts = path.parts
    if len(parts) < 3 or parts[0] != "transforms" or not TRANSFORM_KEY.fullmatch(parts[1]):
        raise ValueError("unexpected initialization path")
    entry = Path(*parts[2:])
    seen = transforms.setdefault(parts[1], set())
    if entry in TRANSFORM_FILES:
        seen.add(entry)
    elif Path("transformed") not in entry.parents:
        raise ValueError("unexpected transform file")


def read_archive(archive, cache, stage=None):
    # Apply the same checks before publishing a seed and on restore.
    # Only readers need a copy of the expanded files on disk.
    remaining = MAX_EXPANDED
    contents = set()
    transforms = {}
    files = 0
    with subprocess.Popen(["zstd", "-qdc", archive], stdout=subprocess.PIPE) as decoder:
        try:
            with tarfile.open(fileobj=decoder.stdout, mode="r|") as entries:
                for member in entries:
                    path = Path(member.name)
                    if member.isdir():
                        continue
                    if (not member.isfile() or path.is_absolute() or ".." in path.parts
                            or member.size > remaining or path.name.endswith((".lock", ".lck"))
                            or path.name == "gc.properties"):
                        raise ValueError("invalid archive entry")
                    if DISTS in path.parents:
                        contents.add("wrapper")
                    elif MODULES / "files-2.1" in path.parents:
                        contents.add("files")
                    elif (path.is_relative_to(MODULES) and len(path.parts) >= 4
                          and path.parts[2].startswith("metadata-")):
                        contents.add("metadata")
                    elif cache and cache in path.parents:
                        validate_initialization_entry(path.relative_to(cache), transforms)
                    else:
                        raise ValueError("unexpected cache path")
                    remaining -= member.size
                    files += 1
                    if stage is None:
                        continue
                    target = stage / path
                    target.parent.mkdir(parents=True, exist_ok=True)
                    with entries.extractfile(member) as source, target.open("xb") as output:
                        shutil.copyfileobj(source, output)
                    if member.mode & 0o111:
                        target.chmod(0o755)
            # Consume tar padding so zstd also verifies its frame checksum.
            if decoder.stdout.read(10241).strip(b"\0") or decoder.stdout.read(1) or decoder.wait():
                raise ValueError("invalid compressed archive")
        finally:
            decoder.stdout.close()
    if any(seen != TRANSFORM_FILES for seen in transforms.values()):
        raise ValueError("incomplete classpath transform")
    if contents != {"wrapper", "files", "metadata"}:
        raise ValueError("incomplete archive")
    return files


def unpack(archive, stage, *, restore_init):
    cache = initialization_cache()
    files = read_archive(archive, cache, stage)
    roots = [MODULES, DISTS]
    if restore_init and cache and (stage / cache).exists() and not (HOME / cache).exists():
        roots.append(cache)
    for root in roots:
        (HOME / root).parent.mkdir(parents=True, exist_ok=True)
    for root in roots:
        (stage / root).rename(HOME / root)
    return files


def request_refresh(inputs):
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print("refresh=true", file=output)
        print(f"inputs={inputs}", file=output)


def is_writer():
    return (
        os.getenv("GITHUB_EVENT_NAME") == "push"
        and os.getenv("GITHUB_REF") == "refs/heads/main"
        and os.getenv("GITHUB_JOB") == "instrumentation"
        and os.getenv("SHARD_INDEX") == "0"
    )


def download(archive, metrics):
    with timed(metrics, "transfer_ms"):
        result = transfer("get-object", "--range", f"bytes=0-{MAX_ARCHIVE}", archive)
    if result is None:
        return None
    metrics["bytes"] = archive.stat().st_size
    if metrics["bytes"] > MAX_ARCHIVE:
        raise ValueError("invalid archive")
    return result


def restore(archive, inputs, metrics):
    validate_inputs(inputs)
    for root in (HOME / MODULES, HOME / DISTS):
        if root.exists() and any(root.iterdir()):
            raise ValueError("occupied cache directory")
    try:
        result = download(archive, metrics)
        if result is None:
            request_refresh(inputs)
            return "Android dependencies: no R2 seed"
        if result.get("Metadata", {}).get("inputs") != inputs:
            hit = "compatible"
        elif seed_needs_age_refresh(result):
            hit = "aging"
        else:
            hit = "exact"
        # Rebuild the publisher's initialization outputs on refresh so obsolete
        # plugin versions do not accumulate in the next seed.
        with timed(metrics, "extract_ms"):
            metrics["files"] = unpack(archive, archive.parent, restore_init=hit == "exact" or not is_writer())
    except (ValueError, tarfile.TarError):
        request_refresh(inputs)
        raise
    if hit != "exact":
        request_refresh(inputs)
    return f"Android dependencies: {hit} R2 hit"


def upload(archive, roots, inputs, metrics):
    cache = initialization_cache()
    with timed(metrics, "archive_ms"):
        if cache:
            roots.extend(initialization_roots(cache))
        subprocess.run(
            ["tar", "--zstd", "--hard-dereference", "--exclude=*.lck", "--exclude=*.lock",
             "--exclude=gc.properties", "-cf", archive, *roots],
            cwd=HOME, check=True, timeout=45,
        )
    metrics["bytes"] = archive.stat().st_size
    if metrics["bytes"] > MAX_ARCHIVE:
        raise ValueError("archive too large")
    with timed(metrics, "validate_ms"):
        metrics["files"] = read_archive(archive, cache)
    with timed(metrics, "upload_ms"):
        transfer("put-object", "--body", archive, "--metadata", f"inputs={inputs}")


def publish(archive, inputs, metrics):
    if not is_writer():
        raise ValueError("unauthorized publisher")
    validate_inputs(inputs)
    roots = [DISTS, MODULES / "files-2.1", *[p.relative_to(HOME) for p in (HOME / MODULES).glob("metadata-*")]]
    if len(roots) < 3 or not all((HOME / p).is_dir() for p in roots):
        raise ValueError("incomplete cache")
    upload(archive, roots, inputs, metrics)
    return "Android dependencies: published R2 seed"


def run(operation, inputs):
    start = time.monotonic()
    helper_ms = helper_fetch_ms() if operation is restore else None
    metrics = {}
    try:
        HOME.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=HOME) as temp:
            status = operation(Path(temp) / "cache.tar.zst", inputs, metrics)
            print(f"{status} ({format_metrics(metrics, start, helper_ms)})")
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        # AWS and archive errors can contain private request or entry data.
        summary = format_metrics(metrics, start, helper_ms)
        print(f"::warning::Android dependency cache {operation.__name__} skipped ({type(error).__name__}; {summary})")


if __name__ == "__main__":
    # Both repository and production define the same user-storage settings.
    # Reject a production override before any read or write, even on a miss.
    if not os.getenv("R2_BUCKET_NAME", "").endswith("-dev"):
        sys.exit("Android cache requires the repository development bucket (-dev)")
    if not re.fullmatch("[a-f0-9]{32}", os.getenv("R2_ACCOUNT_ID", "")):
        sys.exit("Android cache requires a valid R2 account")
    if not os.getenv("AWS_ACCESS_KEY_ID") or not os.getenv("AWS_SECRET_ACCESS_KEY"):
        sys.exit("Android cache requires repository R2 credentials")
    operation = {"restore": restore, "publish": publish}[sys.argv[1]]
    run(operation, os.getenv("GRADLE_INPUTS", ""))
