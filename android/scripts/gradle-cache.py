"""Restore or publish Android Gradle and Robolectric dependency archives on Linux CI.

Run restore, publish, or publish-test at the checkout root with Python 3.11+,
AWS CLI, GNU tar and zstd. The workflow supplies R2_ACCOUNT_ID, R2_BUCKET_NAME,
step-only AWS credentials, RUNNER_OS, RUNNER_ARCH and the GRADLE_INPUTS
fingerprint. GRADLE_USER_HOME defaults to ~/.gradle and OKOU_M2_REPOSITORY
defaults to ~/.m2/repository.

Archives are stored under the 14-day R2 Object Lifecycle prefix
android-gradle-dependencies/:
- dependencies-v2/<os>-<arch>/<wrapper>.tar.zst: shared Gradle Wrapper, Maven
  files/metadata, and pinned Gradle initialization outputs (published on main
  instrumentation shard 0).
- unit-test-v1/<os>-<arch>/<wrapper>.tar.zst: files-2.1 delta for JVM unit-test,
  checks, spotless, and lint dependencies, restored in parallel on
  app-jvm-tests, module-tests, feature-tests, and lint (published on main
  module-tests).
- robolectric-v1/<os>-<arch>/<robolectric-version>.tar.zst: preinstrumented
  Robolectric Android SDK JARs unpacked into ~/.m2/repository, restored in
  parallel on app-jvm-tests, module-tests, and feature-tests (published on main
  module-tests, with additive new-SDK updates from main feature-tests).

Both commands log safe numeric phase timings without URLs, keys or credentials.
Configuration errors fail the step. Restore misses let Gradle and Robolectric
resolve through the R2 Maven Central mirror or upstream.
"""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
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
import tomllib

HOME = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
M2_REPO = Path(os.environ.get("OKOU_M2_REPOSITORY", Path.home() / ".m2/repository"))
WRAPPER = Path("android/gradle/wrapper/gradle-wrapper.properties")
VERSION_CATALOG = Path("android/gradle/libs.versions.toml")
MODULES = Path("caches/modules-2")
FILES_2_1 = MODULES / "files-2.1"
DISTS = Path("wrapper/dists")
ROBOLECTRIC_ROOT = Path("org/robolectric/android-all-instrumented")
ROBOLECTRIC_ALLOWED_SUFFIXES = (".jar", ".jar.sha512", ".pom", ".pom.sha512")
DSL_ROOTS = (Path("kotlin-dsl/scripts"), Path("kotlin-dsl/accessors"))
TRANSFORM_KEY = re.compile(r"[0-9a-f]{32}")
CLASSPATH_MARKER = Path("transformed/.gradle-instrumented-classpath.marker")
TRANSFORM_FILES = {Path("metadata.bin"), Path("results.bin"), CLASSPATH_MARKER}
MAX_ARCHIVE = 1024**3
MAX_EXPANDED = 2 * MAX_ARCHIVE
MAX_SEED_AGE = timedelta(days=7)
INPUTS_PATTERN = re.compile(r"[A-Za-z0-9._-]{1,128}")
ROBOLECTRIC_VERSION_PATTERN = re.compile(r"[A-Za-z0-9._+-]{1,64}")
MAVEN_SEGMENT_PATTERN = re.compile(r"[A-Za-z0-9._+-]{1,255}")
HELPER_MS_PATTERN = re.compile(r"[0-9]{1,7}")
UNIT_TEST_SEED_JOBS = frozenset({"app-jvm-tests", "module-tests", "feature-tests", "lint"})
ROBOLECTRIC_SEED_JOBS = frozenset({"app-jvm-tests", "module-tests", "feature-tests"})
ROBOLECTRIC_SEED_WRITER_JOBS = frozenset({"module-tests", "feature-tests"})
BASE_FILES_MANIFEST = "android-gradle-base-files.json"
ROBOLECTRIC_MANIFEST = "android-robolectric-restored.json"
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


def platform_id():
    return f"{os.environ['RUNNER_OS']}-{os.environ['RUNNER_ARCH']}"


def wrapper_hash():
    with WRAPPER.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def dependencies_key():
    return f"android-gradle-dependencies/dependencies-v2/{platform_id()}/{wrapper_hash()}.tar.zst"


def unit_test_key():
    return f"android-gradle-dependencies/unit-test-v1/{platform_id()}/{wrapper_hash()}.tar.zst"


def robolectric_version():
    if VERSION_CATALOG.is_symlink() or not VERSION_CATALOG.is_file():
        return None
    try:
        data = tomllib.loads(VERSION_CATALOG.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, tomllib.TOMLDecodeError):
        return None
    versions = data.get("versions") if isinstance(data.get("versions"), dict) else {}
    libraries = data.get("libraries") if isinstance(data.get("libraries"), dict) else {}
    version = None
    lib = libraries.get("robolectric")
    if isinstance(lib, dict):
        ver = lib.get("version")
        if isinstance(ver, str):
            version = ver
        elif isinstance(ver, dict) and isinstance(ver.get("ref"), str):
            version = versions.get(ver["ref"])
    elif isinstance(lib, str) and lib.count(":") == 2:
        version = lib.rsplit(":", 1)[-1]
    if version is None:
        version = versions.get("robolectric")
    if isinstance(version, str) and ROBOLECTRIC_VERSION_PATTERN.fullmatch(version):
        return version
    return None


def robolectric_key(version):
    return f"android-gradle-dependencies/robolectric-v1/{platform_id()}/{version}.tar.zst"


def transfer(operation, *args, key=None):
    account = os.environ["R2_ACCOUNT_ID"]
    object_key = key if key is not None else dependencies_key()
    result = subprocess.run(
        ["aws", "s3api", operation, "--region", "auto", "--output", "json",
         "--endpoint-url", f"https://{account}.r2.cloudflarestorage.com",
         "--bucket", os.environ["R2_BUCKET_NAME"], "--key", object_key,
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


def stream_archive(archive, validate_member, stage=None):
    # Apply the same checks before publishing a seed and on restore.
    # Only readers need a copy of the expanded files on disk.
    remaining = MAX_EXPANDED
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
                    validate_member(path)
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
    return files


def read_archive(archive, cache, stage=None):
    contents = set()
    transforms = {}

    def check(path):
        if DISTS in path.parents:
            contents.add("wrapper")
        elif FILES_2_1 in path.parents:
            contents.add("files")
        elif (path.is_relative_to(MODULES) and len(path.parts) >= 4
              and path.parts[2].startswith("metadata-")):
            contents.add("metadata")
        elif cache and cache in path.parents:
            validate_initialization_entry(path.relative_to(cache), transforms)
        else:
            raise ValueError("unexpected cache path")

    files = stream_archive(archive, check, stage)
    if any(seen != TRANSFORM_FILES for seen in transforms.values()):
        raise ValueError("incomplete classpath transform")
    if contents != {"wrapper", "files", "metadata"}:
        raise ValueError("incomplete archive")
    return files


def read_unit_test_archive(archive, stage=None):
    def check(path):
        if FILES_2_1 not in path.parents:
            raise ValueError("unexpected unit-test cache path")

    files = stream_archive(archive, check, stage)
    if files == 0:
        raise ValueError("incomplete unit-test archive")
    return files


def is_valid_robolectric_path(path):
    parts = path.parts
    if len(parts) != 5 or parts[:3] != ROBOLECTRIC_ROOT.parts:
        return False
    version_seg, filename = parts[3], parts[4]
    if version_seg in (".", "..") or not MAVEN_SEGMENT_PATTERN.fullmatch(version_seg):
        return False
    if filename in (".", "..") or not MAVEN_SEGMENT_PATTERN.fullmatch(filename):
        return False
    return filename.endswith(ROBOLECTRIC_ALLOWED_SUFFIXES)


def read_robolectric_archive(archive, stage=None):
    has_jar = False

    def check(path):
        nonlocal has_jar
        if not is_valid_robolectric_path(path):
            raise ValueError("unexpected robolectric cache path")
        if path.name.endswith(".jar"):
            has_jar = True

    files = stream_archive(archive, check, stage)
    if not has_jar:
        raise ValueError("incomplete robolectric archive")
    return files


def install_base(stage, cache, *, restore_init):
    roots = [MODULES, DISTS]
    if restore_init and cache and (stage / cache).exists() and not (HOME / cache).exists():
        roots.append(cache)
    for root in roots:
        (HOME / root).parent.mkdir(parents=True, exist_ok=True)
    for root in roots:
        (stage / root).rename(HOME / root)


def merge_staged_files(stage_root, dest_root):
    if not stage_root.is_dir():
        return
    for src in stage_root.rglob("*"):
        if src.is_dir():
            continue
        rel = src.relative_to(stage_root)
        dst = dest_root / rel
        if os.path.lexists(dst):
            continue
        dst.parent.mkdir(parents=True, exist_ok=True)
        src.rename(dst)


def write_github_outputs(**pairs):
    output_path = os.environ.get("GITHUB_OUTPUT")
    if not output_path:
        return
    with open(output_path, "a", encoding="utf-8") as output:
        for key, value in pairs.items():
            print(f"{key}={value}", file=output)


def request_refresh(inputs):
    write_github_outputs(refresh="true", inputs=inputs)


def is_writer():
    return (
        os.getenv("GITHUB_EVENT_NAME") == "push"
        and os.getenv("GITHUB_REF") == "refs/heads/main"
        and os.getenv("GITHUB_JOB") == "instrumentation"
        and os.getenv("SHARD_INDEX") == "0"
    )


def is_test_seed_writer():
    return (
        os.getenv("GITHUB_EVENT_NAME") == "push"
        and os.getenv("GITHUB_REF") == "refs/heads/main"
        and os.getenv("GITHUB_JOB") == "module-tests"
    )


def is_robolectric_seed_writer():
    return (
        os.getenv("GITHUB_EVENT_NAME") == "push"
        and os.getenv("GITHUB_REF") == "refs/heads/main"
        and os.getenv("GITHUB_JOB") in ROBOLECTRIC_SEED_WRITER_JOBS
    )


def restores_unit_test_seed():
    return os.getenv("GITHUB_JOB") in UNIT_TEST_SEED_JOBS


def restores_robolectric_seed():
    return os.getenv("GITHUB_JOB") in ROBOLECTRIC_SEED_JOBS


def state_dir():
    raw = os.getenv("RUNNER_TEMP", "").strip()
    return Path(raw) if raw else None


def write_manifest(name, items):
    directory = state_dir()
    if directory is None:
        return False
    try:
        directory.mkdir(parents=True, exist_ok=True)
        target = directory / name
        tmp = directory / f".{name}.{os.getpid()}.tmp"
        tmp.unlink(missing_ok=True)
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        moved = False
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as out:
                json.dump(sorted(items), out)
            os.replace(tmp, target)
            moved = True
        finally:
            if not moved:
                tmp.unlink(missing_ok=True)
    except OSError:
        return False
    return True


def read_manifest(name):
    directory = state_dir()
    if directory is None:
        return None
    target = directory / name
    if target.is_symlink() or not target.is_file():
        return None
    data = json.loads(target.read_text(encoding="utf-8"))
    if not isinstance(data, list) or not all(isinstance(x, str) for x in data):
        raise ValueError("invalid manifest")
    return set(data)


def list_relative_files(root):
    if not root.is_dir():
        return []
    return [
        p.relative_to(root).as_posix()
        for p in root.rglob("*")
        if not p.is_symlink() and p.is_file()
    ]


def list_robolectric_jars(root):
    if not root.is_dir():
        return set()
    return {
        p.relative_to(root).as_posix()
        for p in root.rglob("*.jar")
        if not p.is_symlink() and p.is_file()
    }


def classify_hit(result, expected_inputs):
    if result.get("Metadata", {}).get("inputs") != expected_inputs:
        return "compatible"
    if seed_needs_age_refresh(result):
        return "aging"
    return "exact"


def download(archive, metrics, *, key=None):
    with timed(metrics, "transfer_ms"):
        result = transfer("get-object", "--range", f"bytes=0-{MAX_ARCHIVE}", archive, key=key)
    if result is None:
        return None
    metrics["bytes"] = archive.stat().st_size
    if metrics["bytes"] > MAX_ARCHIVE:
        raise ValueError("invalid archive")
    return result


def fetch_and_stage_base(temp_dir, inputs):
    start = time.monotonic()
    metrics = {}
    stage = temp_dir / "stage"
    archive = temp_dir / "cache.tar.zst"
    cache = None
    try:
        cache = initialization_cache()
        result = download(archive, metrics, key=dependencies_key())
        if result is None:
            return {"hit": None, "metrics": metrics, "start": start, "cache": cache, "stage": stage, "error": None}
        hit = classify_hit(result, inputs)
        with timed(metrics, "extract_ms"):
            metrics["files"] = read_archive(archive, cache, stage)
        return {"hit": hit, "metrics": metrics, "start": start, "cache": cache, "stage": stage, "error": None}
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        return {"hit": None, "metrics": metrics, "start": start, "cache": cache, "stage": stage, "error": error}


def fetch_and_stage_unit_test(temp_dir, inputs):
    start = time.monotonic()
    metrics = {}
    stage = temp_dir / "stage"
    archive = temp_dir / "unit-test.tar.zst"
    try:
        result = download(archive, metrics, key=unit_test_key())
        if result is None:
            return {"hit": None, "metrics": metrics, "start": start, "stage": stage, "error": None, "extracted": False}
        hit = classify_hit(result, inputs)
        # Skip unpacking a stale unit-test overlay on the main module-tests publisher so
        # obsolete dependency versions do not accumulate in the refreshed delta.
        if is_test_seed_writer() and hit != "exact":
            return {"hit": hit, "metrics": metrics, "start": start, "stage": stage, "error": None, "extracted": False}
        with timed(metrics, "extract_ms"):
            metrics["files"] = read_unit_test_archive(archive, stage)
        return {"hit": hit, "metrics": metrics, "start": start, "stage": stage, "error": None, "extracted": True}
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        return {"hit": None, "metrics": metrics, "start": start, "stage": stage, "error": error, "extracted": False}


def fetch_and_stage_robolectric(temp_dir, version):
    start = time.monotonic()
    metrics = {}
    stage = temp_dir / "stage"
    archive = temp_dir / "robolectric.tar.zst"
    try:
        result = download(archive, metrics, key=robolectric_key(version))
        if result is None:
            return {"hit": None, "metrics": metrics, "start": start, "stage": stage, "error": None}
        hit = classify_hit(result, version)
        with timed(metrics, "extract_ms"):
            metrics["files"] = read_robolectric_archive(archive, stage)
        return {"hit": hit, "metrics": metrics, "start": start, "stage": stage, "error": None}
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        return {"hit": None, "metrics": metrics, "start": start, "stage": stage, "error": error}


def run_restore(inputs):
    overall_start = time.monotonic()
    helper_ms = helper_fetch_ms()
    try:
        validate_inputs(inputs)
        HOME.mkdir(parents=True, exist_ok=True)
        for root in (HOME / MODULES, HOME / DISTS):
            if root.exists() and any(root.iterdir()):
                raise ValueError("occupied cache directory")
    except (OSError, ValueError) as error:
        summary = format_metrics({}, overall_start, helper_ms)
        print(f"::warning::Android dependency cache restore skipped ({type(error).__name__}; {summary})")
        return

    want_unit_test = restores_unit_test_seed()
    robo_ver = robolectric_version() if restores_robolectric_seed() else None
    want_robolectric = False
    robolectric_precheck_error = None
    if robo_ver is not None:
        try:
            robo_dest = M2_REPO / ROBOLECTRIC_ROOT
            if robo_dest.exists() and (not robo_dest.is_dir() or any(robo_dest.iterdir())):
                raise ValueError("occupied robolectric cache directory")
            M2_REPO.mkdir(parents=True, exist_ok=True)
            want_robolectric = True
        except (OSError, ValueError) as error:
            robolectric_precheck_error = error

    with ExitStack() as stack:
        base_temp = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=HOME)))
        unit_temp = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=HOME))) if want_unit_test else None
        robo_temp = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=M2_REPO))) if want_robolectric else None

        tasks = [("base", fetch_and_stage_base, (base_temp, inputs))]
        if want_unit_test and unit_temp is not None:
            tasks.append(("unit_test", fetch_and_stage_unit_test, (unit_temp, inputs)))
        if want_robolectric and robo_temp is not None:
            tasks.append(("robolectric", fetch_and_stage_robolectric, (robo_temp, robo_ver)))

        results = {}
        if len(tasks) == 1:
            name, fn, args = tasks[0]
            results[name] = fn(*args)
        else:
            with ThreadPoolExecutor(max_workers=len(tasks)) as pool:
                futures = {name: pool.submit(fn, *args) for name, fn, args in tasks}
                for name, future in futures.items():
                    results[name] = future.result()

        # 1. Install dependencies-v2 base archive.
        base_res = results["base"]
        base_manifest_written = False
        if base_res["error"] is not None:
            error = base_res["error"]
            if isinstance(error, (ValueError, tarfile.TarError)):
                request_refresh(inputs)
            summary = format_metrics(base_res["metrics"], base_res["start"], helper_ms)
            print(f"::warning::Android dependency cache restore skipped ({type(error).__name__}; {summary})")
        elif base_res["hit"] is None:
            request_refresh(inputs)
            summary = format_metrics(base_res["metrics"], base_res["start"], helper_ms)
            print(f"Android dependencies: no R2 seed ({summary})")
        else:
            hit = base_res["hit"]
            try:
                # Rebuild the publisher's initialization outputs on refresh so obsolete
                # plugin versions do not accumulate in the next seed.
                install_base(base_res["stage"], base_res["cache"], restore_init=hit == "exact" or not is_writer())
            except (OSError, ValueError) as error:
                summary = format_metrics(base_res["metrics"], base_res["start"], helper_ms)
                print(f"::warning::Android dependency cache restore skipped ({type(error).__name__}; {summary})")
            else:
                if hit != "exact":
                    request_refresh(inputs)
                if is_test_seed_writer():
                    base_manifest_written = write_manifest(
                        BASE_FILES_MANIFEST, list_relative_files(HOME / FILES_2_1)
                    )
                summary = format_metrics(base_res["metrics"], base_res["start"], helper_ms)
                print(f"Android dependencies: {hit} R2 hit ({summary})")

        # 2. Install unit-test-v1 files-2.1 overlay (non-overwriting merge).
        if want_unit_test:
            unit_res = results["unit_test"]
            if unit_res["error"] is not None:
                error = unit_res["error"]
                if isinstance(error, (ValueError, tarfile.TarError)) and is_test_seed_writer() and base_manifest_written:
                    write_github_outputs(**{"test-refresh": "true", "test-inputs": inputs})
                summary = format_metrics(unit_res["metrics"], unit_res["start"])
                print(f"::warning::Android unit-test dependency cache restore skipped ({type(error).__name__}; {summary})")
            elif unit_res["hit"] is None:
                if is_test_seed_writer() and base_manifest_written:
                    write_github_outputs(**{"test-refresh": "true", "test-inputs": inputs})
                summary = format_metrics(unit_res["metrics"], unit_res["start"])
                print(f"Android unit-test dependencies: no R2 seed ({summary})")
            else:
                hit = unit_res["hit"]
                if not unit_res["extracted"]:
                    if is_test_seed_writer() and base_manifest_written:
                        write_github_outputs(**{"test-refresh": "true", "test-inputs": inputs})
                    summary = format_metrics(unit_res["metrics"], unit_res["start"])
                    print(f"Android unit-test dependencies: {hit} R2 seed skipped for refresh ({summary})")
                else:
                    try:
                        merge_staged_files(unit_res["stage"] / FILES_2_1, HOME / FILES_2_1)
                    except (OSError, ValueError) as error:
                        summary = format_metrics(unit_res["metrics"], unit_res["start"])
                        print(f"::warning::Android unit-test dependency cache restore skipped ({type(error).__name__}; {summary})")
                    else:
                        summary = format_metrics(unit_res["metrics"], unit_res["start"])
                        print(f"Android unit-test dependencies: {hit} R2 hit ({summary})")

        # 3. Install robolectric-v1 preinstrumented SDK JARs into ~/.m2/repository.
        if robolectric_precheck_error is not None:
            summary = format_metrics({}, overall_start)
            print(
                "::warning::Android Robolectric cache restore skipped "
                f"({type(robolectric_precheck_error).__name__}; {summary})"
            )
        elif want_robolectric:
            robo_res = results["robolectric"]
            if robo_res["error"] is not None:
                error = robo_res["error"]
                if isinstance(error, (ValueError, tarfile.TarError)) and is_test_seed_writer():
                    write_github_outputs(**{"robolectric-refresh": "true"})
                summary = format_metrics(robo_res["metrics"], robo_res["start"])
                print(f"::warning::Android Robolectric cache restore skipped ({type(error).__name__}; {summary})")
            elif robo_res["hit"] is None:
                if is_test_seed_writer():
                    write_github_outputs(**{"robolectric-refresh": "true"})
                summary = format_metrics(robo_res["metrics"], robo_res["start"])
                print(f"Android Robolectric SDKs: no R2 seed ({summary})")
            else:
                hit = robo_res["hit"]
                staged_root = robo_res["stage"] / ROBOLECTRIC_ROOT
                staged_jars = list_robolectric_jars(staged_root)
                try:
                    merge_staged_files(staged_root, M2_REPO / ROBOLECTRIC_ROOT)
                except (OSError, ValueError) as error:
                    summary = format_metrics(robo_res["metrics"], robo_res["start"])
                    print(f"::warning::Android Robolectric cache restore skipped ({type(error).__name__}; {summary})")
                else:
                    if hit != "exact" and is_test_seed_writer():
                        write_github_outputs(**{"robolectric-refresh": "true"})
                    if is_robolectric_seed_writer():
                        write_manifest(ROBOLECTRIC_MANIFEST, staged_jars)
                    summary = format_metrics(robo_res["metrics"], robo_res["start"])
                    print(f"Android Robolectric SDKs: {hit} R2 hit ({summary})")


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
        transfer("put-object", "--body", archive, "--metadata", f"inputs={inputs}", key=dependencies_key())


def publish(archive, inputs, metrics):
    if not is_writer():
        raise ValueError("unauthorized publisher")
    validate_inputs(inputs)
    roots = [DISTS, FILES_2_1, *[p.relative_to(HOME) for p in (HOME / MODULES).glob("metadata-*")]]
    if len(roots) < 3 or not all((HOME / p).is_dir() for p in roots):
        raise ValueError("incomplete cache")
    upload(archive, roots, inputs, metrics)
    return "Android dependencies: published R2 seed"


def publish_unit_test_seed(inputs):
    start = time.monotonic()
    metrics = {}
    try:
        validate_inputs(inputs)
        base_files = read_manifest(BASE_FILES_MANIFEST)
        if base_files is None:
            raise ValueError("missing base dependency manifest")
        files_root = HOME / FILES_2_1
        if not files_root.is_dir():
            raise ValueError("incomplete unit-test cache")
        delta_paths = []
        for entry in files_root.rglob("*"):
            if not entry.is_symlink() and entry.is_dir():
                continue
            if entry.name.endswith((".lock", ".lck")) or entry.name == "gc.properties":
                continue
            rel_in_files = entry.relative_to(files_root).as_posix()
            if rel_in_files not in base_files:
                delta_paths.append(entry.relative_to(HOME).as_posix())
        if not delta_paths:
            summary = format_metrics(metrics, start)
            print(f"Android unit-test dependencies: no delta to publish ({summary})")
            return
        delta_paths.sort()
        with tempfile.TemporaryDirectory(dir=HOME) as temp:
            temp_dir = Path(temp)
            file_list = temp_dir / "delta-files.lst"
            file_list.write_bytes(b"\0".join(p.encode("utf-8") for p in delta_paths))
            archive = temp_dir / "unit-test.tar.zst"
            with timed(metrics, "archive_ms"):
                subprocess.run(
                    ["tar", "--zstd", "--hard-dereference", "--no-recursion",
                     "--null", "--files-from", file_list, "-cf", archive],
                    cwd=HOME, check=True, timeout=45,
                )
            metrics["bytes"] = archive.stat().st_size
            if metrics["bytes"] > MAX_ARCHIVE:
                raise ValueError("archive too large")
            with timed(metrics, "validate_ms"):
                metrics["files"] = read_unit_test_archive(archive)
            with timed(metrics, "upload_ms"):
                transfer(
                    "put-object", "--body", archive, "--metadata", f"inputs={inputs}",
                    key=unit_test_key(),
                )
        summary = format_metrics(metrics, start)
        print(f"Android unit-test dependencies: published R2 seed ({summary})")
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        summary = format_metrics(metrics, start)
        print(f"::warning::Android unit-test dependency cache publish skipped ({type(error).__name__}; {summary})")


def publish_robolectric_seed(force_refresh):
    start = time.monotonic()
    metrics = {}
    try:
        version = robolectric_version()
        if version is None:
            return False
        robo_dir = M2_REPO / ROBOLECTRIC_ROOT
        if not robo_dir.is_dir():
            return False
        current_jars = list_robolectric_jars(robo_dir)
        if not current_jars:
            return False
        restored_jars = read_manifest(ROBOLECTRIC_MANIFEST)
        has_new_jars = restored_jars is not None and bool(current_jars - restored_jars)
        if not force_refresh and not has_new_jars:
            return False
        with tempfile.TemporaryDirectory(dir=M2_REPO) as temp:
            archive = Path(temp) / "robolectric.tar.zst"
            with timed(metrics, "archive_ms"):
                subprocess.run(
                    ["tar", "--zstd", "--hard-dereference", "--exclude=*.lck", "--exclude=*.lock",
                     "--exclude=.robolectric-download-lock", "-cf", archive, ROBOLECTRIC_ROOT],
                    cwd=M2_REPO, check=True, timeout=45,
                )
            metrics["bytes"] = archive.stat().st_size
            if metrics["bytes"] > MAX_ARCHIVE:
                raise ValueError("archive too large")
            with timed(metrics, "validate_ms"):
                metrics["files"] = read_robolectric_archive(archive)
            with timed(metrics, "upload_ms"):
                transfer(
                    "put-object", "--body", archive, "--metadata", f"inputs={version}",
                    key=robolectric_key(version),
                )
        summary = format_metrics(metrics, start)
        print(f"Android Robolectric SDKs: published R2 seed ({summary})")
        return True
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        summary = format_metrics(metrics, start)
        print(f"::warning::Android Robolectric cache publish skipped ({type(error).__name__}; {summary})")
        return True


def run_publish(inputs):
    start = time.monotonic()
    metrics = {}
    try:
        HOME.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=HOME) as temp:
            status = publish(Path(temp) / "cache.tar.zst", inputs, metrics)
            print(f"{status} ({format_metrics(metrics, start)})")
    except (OSError, KeyError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        # AWS and archive errors can contain private request or entry data.
        summary = format_metrics(metrics, start)
        print(f"::warning::Android dependency cache publish skipped ({type(error).__name__}; {summary})")


def run_publish_test(inputs):
    start = time.monotonic()
    if not is_robolectric_seed_writer():
        summary = format_metrics({}, start)
        print(f"::warning::Android unit-test dependency cache publish skipped (ValueError; {summary})")
        return
    did_work = False
    if is_test_seed_writer() and os.getenv("GRADLE_TEST_REFRESH") == "true":
        publish_unit_test_seed(inputs)
        did_work = True
    if publish_robolectric_seed(is_test_seed_writer() and os.getenv("ROBOLECTRIC_REFRESH") == "true"):
        did_work = True
    if not did_work:
        summary = format_metrics({}, start)
        print(f"Android unit-test dependencies: seeds up to date ({summary})")


if __name__ == "__main__":
    # Both repository and production define the same user-storage settings.
    # Reject a production override before any read or write, even on a miss.
    if not os.getenv("R2_BUCKET_NAME", "").endswith("-dev"):
        sys.exit("Android cache requires the repository development bucket (-dev)")
    if not re.fullmatch("[a-f0-9]{32}", os.getenv("R2_ACCOUNT_ID", "")):
        sys.exit("Android cache requires a valid R2 account")
    if not os.getenv("AWS_ACCESS_KEY_ID") or not os.getenv("AWS_SECRET_ACCESS_KEY"):
        sys.exit("Android cache requires repository R2 credentials")
    action = {"restore": run_restore, "publish": run_publish, "publish-test": run_publish_test}[sys.argv[1]]
    action(os.getenv("GRADLE_INPUTS", ""))
