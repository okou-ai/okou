"""Restore or publish the shared Android dependency archive on Linux CI.

Run restore or publish at the checkout root with Python 3.11+, AWS CLI, GNU
tar and zstd. The workflow supplies R2_ACCOUNT_ID, R2_BUCKET_NAME, step-only
AWS credentials, RUNNER_OS, RUNNER_ARCH and the GRADLE_INPUTS fingerprint.
GRADLE_USER_HOME defaults to ~/.gradle. Restore writes a refresh condition to
GITHUB_OUTPUT for a missing, stale or corrupt seed. Publish takes that
REFRESH value on main shard 0 and signals published=true only after upload.
Configuration errors fail the step. Cache misses and transport failures
leave Gradle free to resolve dependencies online.
"""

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

HOME = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
CHECKSUM = HOME / "android-r2.sha256"
MODULES = Path("caches/modules-2")
DISTS = Path("wrapper/dists")
MAX_ARCHIVE = 1024**3
MAX_EXPANDED = 2 * MAX_ARCHIVE


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def transfer(operation, *args):
    account = os.environ["R2_ACCOUNT_ID"]
    wrapper = digest(Path("android/gradle/wrapper/gradle-wrapper.properties"))
    platform = f"{os.environ['RUNNER_OS']}-{os.environ['RUNNER_ARCH']}"
    key = f"android-gradle-dependencies/v1/{platform}/{wrapper}/dependencies.tar.zst"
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


def read_archive(archive, stage=None):
    # Apply the same checks before replacing a working seed and on restore.
    # Only readers need a copy of the expanded files on disk.
    remaining = MAX_EXPANDED
    contents = set()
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
                    else:
                        raise ValueError("unexpected cache path")
                    remaining -= member.size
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
    if contents != {"wrapper", "files", "metadata"}:
        raise ValueError("incomplete archive")


def unpack(archive, stage):
    read_archive(archive, stage)
    for root in (MODULES, DISTS):
        (HOME / root).parent.mkdir(parents=True, exist_ok=True)
    for root in (MODULES, DISTS):
        (stage / root).rename(HOME / root)


def refresh_if(etag):
    if etag != "missing" and not re.fullmatch('"[a-f0-9]{32}"', etag):
        raise ValueError("invalid entity tag")
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print(f"refresh={etag}", file=output)


def is_writer():
    return (os.getenv("GITHUB_EVENT_NAME") == "push" and os.getenv("GITHUB_REF") == "refs/heads/main"
            and os.getenv("GITHUB_JOB") == "instrumentation" and os.getenv("SHARD_INDEX") == "0")


def restore(archive, inputs):
    # R2 credentials are shared with other CI clients. The trusted hash comes
    # from main's branch-scoped Actions cache, independent of the object.
    for root in (HOME / MODULES, HOME / DISTS):
        if root.exists() and any(root.iterdir()):
            raise ValueError("occupied cache directory")
    expected = CHECKSUM.read_text().strip() if CHECKSUM.is_file() else None
    if not expected and not is_writer():
        print("Android dependencies: no trusted checksum")
        return
    # Without a checksum the writer needs only the ETag for a conditional refresh.
    result = transfer("get-object", "--range", f"bytes=0-{MAX_ARCHIVE if expected else 0}", archive)
    if result is None:
        refresh_if("missing")
        print("Android dependencies: no R2 seed")
        return
    if not expected:
        refresh_if(result["ETag"])
        print("Android dependencies: no trusted checksum")
        return
    try:
        if archive.stat().st_size > MAX_ARCHIVE or digest(archive) != expected:
            raise ValueError("invalid archive")
        unpack(archive, archive.parent)
    except (ValueError, tarfile.TarError):
        refresh_if(result["ETag"])
        raise
    if result.get("Metadata", {}).get("inputs") != inputs:
        refresh_if(result["ETag"])
        print("Android dependencies: compatible R2 hit")
    else:
        print("Android dependencies: exact R2 hit")


def publish(archive, inputs):
    if not is_writer():
        raise ValueError("unauthorized publisher")
    previous = os.environ["REFRESH"]
    condition = ("--if-none-match", "*") if previous == "missing" else ("--if-match", previous)
    roots = [DISTS, MODULES / "files-2.1", *[p.relative_to(HOME) for p in (HOME / MODULES).glob("metadata-*")]]
    if len(roots) < 3 or not all((HOME / p).is_dir() for p in roots):
        raise ValueError("incomplete cache")
    subprocess.run(
        ["tar", "--zstd", "--hard-dereference", "--exclude=*.lck", "--exclude=*.lock",
         "--exclude=gc.properties", "-cf", archive, *roots],
        cwd=HOME, check=True, timeout=45,
    )
    if archive.stat().st_size > MAX_ARCHIVE:
        raise ValueError("archive too large")
    read_archive(archive)
    checksum = digest(archive)
    transfer("put-object", *condition, "--body", archive, "--metadata", f"inputs={inputs}")
    CHECKSUM.write_text(checksum + "\n", encoding="ascii")
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print("published=true", file=output)
    print("Android dependencies: published R2 seed")


if __name__ == "__main__":
    operation = {"restore": restore, "publish": publish}[sys.argv[1]]
    # Both repository and production define the same user-storage settings.
    # Reject a production override before any read or write, even on a miss.
    if not os.getenv("R2_BUCKET_NAME", "").endswith("-dev"):
        sys.exit("Android cache requires the repository development bucket (-dev)")
    if not re.fullmatch("[a-f0-9]{32}", os.getenv("R2_ACCOUNT_ID", "")):
        sys.exit("Android cache requires a valid R2 account")
    if not os.getenv("AWS_ACCESS_KEY_ID") or not os.getenv("AWS_SECRET_ACCESS_KEY"):
        sys.exit("Android cache requires repository R2 credentials")
    try:
        HOME.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=HOME) as temp:
            operation(Path(temp) / "cache.tar.zst", os.environ["GRADLE_INPUTS"])
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        # AWS and archive errors can contain private request or entry data.
        print(f"::warning::Android dependency cache {operation.__name__} skipped ({type(error).__name__})")
