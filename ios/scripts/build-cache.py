"""Transport iOS build caches between hosted macOS jobs and private R2.

Run restore or publish at the repo root with Python 3.11+, GNU tar and zstd.
setup-ios-build-cache supplies the identity, directories and RUNNER_TEMP.
Readers use short-lived curl configs. Main warmers use the AWS CLI directly.
Restore reports usable keys to GITHUB_OUTPUT and treats bad seeds as misses.
Publication fails unless R2 confirms the bytes before the Actions receipt changes.
"""

import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

TEMP = Path(os.environ["RUNNER_TEMP"])
TAR = shutil.which("gtar") or "tar"
MAX_BYTES = 4 * 1024**3
CACHE_ERRORS = (ValueError, OSError, subprocess.SubprocessError)


def receipt_path(name):
    return TEMP / f"ios-r2-{name}.json"


def read_receipt(name):
    try:
        entry = json.loads(receipt_path(name).read_text())
        if (
            isinstance(entry, dict)
            and entry.get("slot") in ("a", "b")
            and isinstance(entry.get("key"), str)
            and re.fullmatch(r"[a-z0-9-]{1,256}", entry["key"])
            and isinstance(entry.get("sha256"), str)
            and re.fullmatch(r"[a-f0-9]{64}", entry["sha256"])
            and isinstance(entry.get("size"), int)
            and 0 < entry["size"] <= MAX_BYTES
            and isinstance(entry.get("etag"), str)
        ):
            return entry
    except FileNotFoundError:
        return None
    except (ValueError, OSError) as error:
        print(f"::warning::Cannot read {name} receipt ({type(error).__name__})")
        return None
    print(f"::warning::Invalid {name} receipt")
    return None


def r2(operation, name, slot, *args):
    account = os.environ.get("R2_ACCOUNT_ID", "")
    bucket = os.environ.get("R2_BUCKET_NAME", "")
    if (
        os.environ["GITHUB_REF"] != "refs/heads/main"
        or not re.fullmatch("[a-f0-9]{32}", account)
        or not bucket.endswith("-dev")
        or not os.getenv("AWS_ACCESS_KEY_ID")
        or not os.getenv("AWS_SECRET_ACCESS_KEY")
    ):
        raise ValueError("Missing main cache configuration")
    result = subprocess.run(
        [
            "aws",
            "s3api",
            operation,
            "--region",
            "auto",
            "--output",
            "json",
            "--endpoint-url",
            f"https://{account}.r2.cloudflarestorage.com",
            "--bucket",
            bucket,
            "--key",
            f"ios-build-cache/v1/{name}/{slot}.tar.zst",
            "--cli-connect-timeout",
            "4",
            "--cli-read-timeout",
            "30",
            *args,
        ],
        env=dict(
            os.environ,
            AWS_MAX_ATTEMPTS="1",
            AWS_EC2_METADATA_DISABLED="true",
            AWS_REQUEST_CHECKSUM_CALCULATION="WHEN_REQUIRED",
            AWS_RESPONSE_CHECKSUM_VALIDATION="WHEN_REQUIRED",
        ),
        capture_output=True,
        check=True,
        timeout=15 if operation == "head-object" else 120,
    )
    metadata = json.loads(result.stdout)
    if not isinstance(metadata, dict) or not metadata.get("ETag"):
        raise ValueError("Missing object identity")
    return metadata


def check_object(name, entry):
    head = r2("head-object", name, entry["slot"])
    if head.get("ContentLength") != entry["size"] or head["ETag"] != entry["etag"]:
        raise ValueError("Unexpected R2 object")


def digest(path, algorithm):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, algorithm).digest()


def publish():
    name = os.environ["CACHE_NAME"]
    key = os.environ["CACHE_KEY"]
    source = Path(os.environ["CACHE_PATH"])
    if not source.is_dir() or source.is_symlink() or not any(source.iterdir()):
        raise ValueError("Missing build cache")
    # Writers for each target are serialized. Keep the published slot available
    # until both the replacement upload and its GitHub receipt have succeeded.
    previous = read_receipt(name)
    slot = "b" if previous and previous["slot"] == "a" else "a"
    with tempfile.TemporaryDirectory(dir=TEMP) as work:
        archive = Path(work) / "cache.tar.zst"
        subprocess.run(
            [TAR, "--zstd", "-cf", archive, "-C", source, "."], check=True, timeout=180
        )
        size = archive.stat().st_size
        if not 0 < size <= MAX_BYTES:
            raise ValueError("Unexpected archive size")
        checksum = base64.b64encode(digest(archive, "md5")).decode()
        result = r2(
            "put-object", name, slot, "--body", archive, "--content-md5", checksum
        )
        entry = {
            "key": key,
            "slot": slot,
            "size": size,
            "etag": result["ETag"],
            "sha256": digest(archive, "sha256").hex(),
        }
        check_object(name, entry)
        receipt_path(name).write_text(json.dumps(entry))
        print(f"Verified {name} upload ({size} bytes)")


def download(name, entry, destination):
    with tempfile.TemporaryDirectory(dir=TEMP) as work:
        archive = Path(work) / "cache.tar.zst"
        slot = entry["slot"]
        if os.environ["GITHUB_REF"] == "refs/heads/main" and os.getenv(
            "AWS_ACCESS_KEY_ID"
        ):
            r2(
                "get-object",
                name,
                slot,
                "--range",
                f"bytes=0-{entry['size'] - 1}",
                "--if-match",
                entry["etag"],
                archive,
            )
        else:
            config = TEMP / f"ios-r2-{name}-{slot}.curl"
            subprocess.run(
                [
                    "curl",
                    "-q",
                    "--silent",
                    "--fail",
                    "--connect-timeout",
                    "4",
                    "--max-time",
                    "120",
                    "--max-filesize",
                    str(entry["size"]),
                    "--config",
                    config,
                    "--output",
                    archive,
                ],
                check=True,
                timeout=125,
            )
        if (
            archive.stat().st_size != entry["size"]
            or digest(archive, "sha256").hex() != entry["sha256"]
        ):
            raise ValueError("Cache digest mismatch")
        # Only extract the exact archive that main attested in GitHub. Preserve
        # SwiftPM checkout links and executable modes like the original tar cache.
        stage = Path(work) / "files"
        stage.mkdir()
        subprocess.run(
            [TAR, "--zstd", "-xf", archive, "-C", stage], check=True, timeout=180
        )
        destination.parent.mkdir(parents=True, exist_ok=True)
        stage.rename(destination)


def restore():
    target = os.environ["IOS_CACHE_TARGET"]
    dependencies = os.getenv("DEPENDENCIES_KEY", "")
    compilation = os.environ["COMPILATION_KEY"]
    prefix = os.environ["COMPILATION_PREFIX"]
    sources = read_receipt(f"{target}-dependencies") if dependencies else None
    compiler = read_receipt(f"{target}-compilation")
    if sources and sources["key"] != dependencies:
        sources = None
    if compiler and not compiler["key"].startswith(prefix):
        compiler = None

    # Warmer probes use the ETag and size to detect evicted or replaced slots.
    # Release can repair missing sources without downloading a warm compiler.
    def exact_object(kind, entry, key):
        if not entry or entry["key"] != key:
            return False
        try:
            check_object(f"{target}-{kind}", entry)
            return True
        except CACHE_ERRORS:
            return False

    warm_compiler = os.environ["SKIP_RESTORE_ON_HIT"] == "true" and exact_object(
        "compilation", compiler, compilation
    )
    skip = warm_compiler and (
        not dependencies or exact_object("dependencies", sources, dependencies)
    )

    def restore_one(kind, entry, path):
        if not entry:
            return ""
        if not skip and not (
            kind == "compilation" and target == "archive" and warm_compiler
        ):
            try:
                download(f"{target}-{kind}", entry, Path(path))
            except CACHE_ERRORS as error:
                print(
                    f"::warning::Skipping {target} {kind} cache ({type(error).__name__})"
                )
                return ""
        return entry["key"]

    source_key = restore_one("dependencies", sources, os.getenv("DEPENDENCIES_PATH"))
    compiler_key = restore_one("compilation", compiler, os.environ["COMPILATION_PATH"])
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(f"dependencies-hit={str(bool(source_key)).lower()}", file=output)
        print(
            f"compilation-hit={str(compiler_key == compilation).lower()}", file=output
        )
        print(f"compilation-matched-key={compiler_key}", file=output)
        print(f"skipped={str(skip).lower()}", file=output)


if __name__ == "__main__":
    if sys.argv[1:] == ["restore"]:
        restore()
    elif sys.argv[1:] == ["publish"]:
        try:
            publish()
        except CACHE_ERRORS as error:
            sys.exit(f"Failed to publish iOS cache ({type(error).__name__})")
    else:
        sys.exit("usage: build-cache.py restore|publish")
