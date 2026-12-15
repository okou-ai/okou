"""Restore or publish content-addressed Android Gradle archives on Linux CI.

Run restore or publish at the checkout root with Python 3.11+, AWS CLI, GNU
tar and zstd. The workflow supplies R2_ACCOUNT_ID, R2_BUCKET_NAME, step-only
AWS credentials, RUNNER_OS, RUNNER_ARCH and the GRADLE_INPUTS fingerprint.
GRADLE_USER_HOME defaults to ~/.gradle. Archives are stored immutably by
content SHA-256 under android-gradle-dependencies/v2/<os>-<arch>/<wrapper>/
and expired by a 14-day R2 Object Lifecycle Rule. Restore writes refresh=true
and the restore-time inputs fingerprint to GITHUB_OUTPUT for a missing,
corrupt, incompatible or aging (>=7d) seed. Publish takes that GRADLE_INPUTS
value on main shard 0 and signals published=true only after upload. Both
commands log safe numeric phase timings without URLs, keys or credentials.
Configuration errors fail the step. Cache misses and transport failures leave
Gradle free to resolve dependencies online. Android validation also restores
an independent Build Cache. publish-build emits its SHA-256 for the main
gate, which saves the trusted pointers only after all checks succeed.
"""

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
CHECKSUM = HOME / "android-r2.sha256"
MODULES = Path("caches/modules-2")
DISTS = Path("wrapper/dists")
BUILD_CACHE = Path("caches/build-cache-1")
BUILD_KEYS = HOME / "android-build"
BUILD_JOBS = {"build": "debug", "build-test": "debug", "instrumentation": "debug", "release-smoke": "release"}
BUILD_ENTRY = re.compile(r"[a-f0-9]{32}")
MAX_BUILD_ARCHIVE = 256 * 1024**2
MAX_ARCHIVE = 1024**3
MAX_EXPANDED = 2 * MAX_ARCHIVE
MAX_SEED_AGE = timedelta(days=7)
SHA256_PATTERN = re.compile(r"[a-f0-9]{64}")
INPUTS_PATTERN = re.compile(r"[A-Za-z0-9._-]{1,128}")
HELPER_MS_PATTERN = re.compile(r"[0-9]{1,7}")
METRIC_ORDER = (
    "helper_ms",
    "transfer_ms",
    "archive_ms",
    "validate_ms",
    "sha256_ms",
    "extract_ms",
    "upload_ms",
    "total_ms",
    "bytes",
    "files",
)


def elapsed_ms(start):
    return max(0, round((time.monotonic() - start) * 1000))


def helper_fetch_ms():
    raw = os.getenv("GRADLE_CACHE_HELPER_FETCH_MS", "").strip()
    if HELPER_MS_PATTERN.fullmatch(raw):
        return int(raw)
    return None


def validate_inputs(inputs):
    if not INPUTS_PATTERN.fullmatch(inputs):
        raise ValueError("invalid inputs fingerprint")


def validate_checksum(checksum):
    if not SHA256_PATTERN.fullmatch(checksum):
        raise ValueError("invalid checksum")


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


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def transfer(operation, archive_sha256, *args, variant=None):
    validate_checksum(archive_sha256)
    account = os.environ["R2_ACCOUNT_ID"]
    wrapper = digest(Path("android/gradle/wrapper/gradle-wrapper.properties"))
    platform = f"{os.environ['RUNNER_OS']}-{os.environ['RUNNER_ARCH']}"
    namespace = f"build-v1/{variant}" if variant else "v2"
    key = f"android-gradle-dependencies/{namespace}/{platform}/{wrapper}/{archive_sha256}.tar.zst"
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


def read_archive(archive, stage=None, *, variant=None):
    # Apply the same checks before publishing a seed and on restore.
    # Only readers need a copy of the expanded files on disk.
    remaining = MAX_BUILD_ARCHIVE * 2 if variant else MAX_EXPANDED
    contents = set()
    files = 0
    with subprocess.Popen(["zstd", "-qdc", archive], stdout=subprocess.PIPE) as decoder:
        try:
            with tarfile.open(fileobj=decoder.stdout, mode="r|") as entries:
                for member in entries:
                    path = Path(member.name)
                    if member.isdir() and not variant:
                        continue
                    if (not member.isfile() or path.is_absolute() or ".." in path.parts
                            or member.size > remaining or path.name.endswith((".lock", ".lck"))
                            or path.name == "gc.properties"):
                        raise ValueError("invalid archive entry")
                    if variant:
                        if path.parent != BUILD_CACHE or not BUILD_ENTRY.fullmatch(path.name):
                            raise ValueError("unexpected build cache entry")
                        contents.add("build")
                    elif DISTS in path.parents:
                        contents.add("wrapper")
                    elif MODULES / "files-2.1" in path.parents:
                        contents.add("files")
                    elif (path.is_relative_to(MODULES) and len(path.parts) >= 4
                          and path.parts[2].startswith("metadata-")):
                        contents.add("metadata")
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
    if contents != ({"build"} if variant else {"wrapper", "files", "metadata"}):
        raise ValueError("incomplete archive")
    return files


def unpack(archive, stage, variant):
    files = read_archive(archive, stage, variant=variant)
    roots = (BUILD_CACHE,) if variant else (MODULES, DISTS)
    for root in roots:
        (HOME / root).parent.mkdir(parents=True, exist_ok=True)
    for root in roots:
        (stage / root).rename(HOME / root)
    return files


def request_refresh(inputs):
    validate_inputs(inputs)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print("refresh=true", file=output)
        print(f"inputs={inputs}", file=output)


def main_push():
    return os.getenv("GITHUB_EVENT_NAME") == "push" and os.getenv("GITHUB_REF") == "refs/heads/main"


def is_writer():
    return main_push() and os.getenv("GITHUB_JOB") == "instrumentation" and os.getenv("SHARD_INDEX") == "0"


def build_writer():
    return main_push() and os.getenv("GITHUB_JOB") in ("build", "release-smoke")


def download(archive, expected, metrics, variant=None):
    limit = MAX_BUILD_ARCHIVE if variant else MAX_ARCHIVE
    phase = time.monotonic()
    try:
        result = transfer("get-object", expected, "--range", f"bytes=0-{limit}", archive, variant=variant)
    finally:
        metrics["transfer_ms"] = elapsed_ms(phase)
    if result is None:
        return None
    metrics["bytes"] = archive.stat().st_size
    if metrics["bytes"] > limit:
        raise ValueError("invalid archive")
    phase = time.monotonic()
    try:
        actual = digest(archive)
    finally:
        metrics["sha256_ms"] = elapsed_ms(phase)
    if actual != expected:
        raise ValueError("invalid archive")
    if variant:
        modified = parse_last_modified(result.get("LastModified"))
        if modified is None or datetime.now(timezone.utc) - modified >= timedelta(days=14):
            return None
    phase = time.monotonic()
    try:
        metrics["files"] = unpack(archive, archive.parent, variant)
    finally:
        metrics["extract_ms"] = elapsed_ms(phase)
    return result


def restore(archive, inputs, metrics, start, helper_ms):
    # R2 credentials are shared with other CI clients. The trusted hash comes
    # from main's branch-scoped Actions cache, independent of the object.
    validate_inputs(inputs)
    for root in (HOME / MODULES, HOME / DISTS):
        if root.exists() and any(root.iterdir()):
            raise ValueError("occupied cache directory")
    try:
        expected = CHECKSUM.read_text(encoding="ascii").strip() if CHECKSUM.is_file() else ""
    except UnicodeDecodeError:
        request_refresh(inputs)
        raise ValueError("invalid checksum") from None
    if not expected:
        if is_writer():
            request_refresh(inputs)
        print(f"Android dependencies: no trusted checksum ({format_metrics(metrics, start, helper_ms)})")
        return
    if not SHA256_PATTERN.fullmatch(expected):
        request_refresh(inputs)
        raise ValueError("invalid checksum")
    try:
        result = download(archive, expected, metrics)
    except (ValueError, tarfile.TarError):
        request_refresh(inputs)
        raise
    if result is None:
        request_refresh(inputs)
        print(f"Android dependencies: no R2 seed ({format_metrics(metrics, start, helper_ms)})")
    elif result.get("Metadata", {}).get("inputs") != inputs:
        request_refresh(inputs)
        print(f"Android dependencies: compatible R2 hit ({format_metrics(metrics, start, helper_ms)})")
    elif seed_needs_age_refresh(result):
        request_refresh(inputs)
        print(f"Android dependencies: aging R2 hit ({format_metrics(metrics, start, helper_ms)})")
    else:
        print(f"Android dependencies: exact R2 hit ({format_metrics(metrics, start, helper_ms)})")


def upload(archive, roots, inputs, metrics, variant=None):
    phase = time.monotonic()
    try:
        subprocess.run(
            ["tar", "--zstd", "--hard-dereference", "--exclude=*.lck", "--exclude=*.lock",
             "--exclude=gc.properties", "-cf", archive, *roots],
            cwd=HOME, check=True, timeout=45,
        )
    finally:
        metrics["archive_ms"] = elapsed_ms(phase)
    size = archive.stat().st_size
    metrics["bytes"] = size
    if size > (MAX_BUILD_ARCHIVE if variant else MAX_ARCHIVE):
        raise ValueError("archive too large")
    phase = time.monotonic()
    try:
        metrics["files"] = read_archive(archive, variant=variant)
    finally:
        metrics["validate_ms"] = elapsed_ms(phase)
    phase = time.monotonic()
    try:
        checksum = digest(archive)
    finally:
        metrics["sha256_ms"] = elapsed_ms(phase)
    phase = time.monotonic()
    try:
        transfer("put-object", checksum, "--body", archive, "--metadata", f"inputs={inputs}", variant=variant)
    finally:
        metrics["upload_ms"] = elapsed_ms(phase)
    return checksum


def publish(archive, inputs, metrics, start, helper_ms=None):
    if not is_writer():
        raise ValueError("unauthorized publisher")
    validate_inputs(inputs)
    roots = [DISTS, MODULES / "files-2.1", *[p.relative_to(HOME) for p in (HOME / MODULES).glob("metadata-*")]]
    if len(roots) < 3 or not all((HOME / p).is_dir() for p in roots):
        raise ValueError("incomplete cache")
    checksum = upload(archive, roots, inputs, metrics)
    CHECKSUM.write_text(checksum + "\n", encoding="ascii")
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print("published=true", file=output)
    print(f"Android dependencies: published R2 seed ({format_metrics(metrics, start)})")


def restore_build(archive, variant, metrics, start, helper_ms=None):
    if build_writer():
        return  # A producer never republishes a previous snapshot.
    pointer = BUILD_KEYS / f"{variant}.sha256"
    if not pointer.is_file():
        return
    expected = pointer.read_text(encoding="ascii").strip()
    validate_checksum(expected)
    result = download(archive, expected, metrics, variant)
    status = "R2 hit" if result else "no R2 seed"
    print(f"Android Build Cache: {variant} {status} ({format_metrics(metrics, start)})")


def publish_build(archive, variant, metrics, start, helper_ms=None):
    if not build_writer() or not variant:
        raise ValueError("unauthorized publisher")
    entries = [BUILD_CACHE / p.name for p in (HOME / BUILD_CACHE).iterdir() if BUILD_ENTRY.fullmatch(p.name)]
    if not entries:
        raise ValueError("empty build cache")
    checksum = upload(archive, entries, variant, metrics, variant)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print(f"sha256={checksum}", file=output)
    print(f"Android Build Cache: {variant} published ({format_metrics(metrics, start)})")


def run(operation, value):
    start = time.monotonic()
    helper_ms = helper_fetch_ms() if operation is restore else None
    metrics = {}
    try:
        HOME.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=HOME) as temp:
            operation(Path(temp) / "cache.tar.zst", value, metrics, start, helper_ms)
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        # AWS and archive errors can contain private request or entry data.
        summary = format_metrics(metrics, start, helper_ms)
        name = "dependency" if operation in (restore, publish) else "build"
        print(f"::warning::Android {name} cache {operation.__name__} skipped ({type(error).__name__}; {summary})")


if __name__ == "__main__":
    # Both repository and production define the same user-storage settings.
    # Reject a production override before any read or write, even on a miss.
    if not os.getenv("R2_BUCKET_NAME", "").endswith("-dev"):
        sys.exit("Android cache requires the repository development bucket (-dev)")
    if not re.fullmatch("[a-f0-9]{32}", os.getenv("R2_ACCOUNT_ID", "")):
        sys.exit("Android cache requires a valid R2 account")
    if not os.getenv("AWS_ACCESS_KEY_ID") or not os.getenv("AWS_SECRET_ACCESS_KEY"):
        sys.exit("Android cache requires repository R2 credentials")
    variant = BUILD_JOBS.get(os.getenv("GITHUB_JOB")) if os.getenv("OKOU_ANDROID_CI_BUILD_CACHE") else None
    if sys.argv[1] == "publish-build":
        run(publish_build, variant)
    else:
        operation = {"restore": restore, "publish": publish}[sys.argv[1]]
        run(operation, os.getenv("GRADLE_INPUTS", ""))
        if operation is restore and variant:
            run(restore_build, variant)
