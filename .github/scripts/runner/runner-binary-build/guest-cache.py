"""Restore or publish independent Guest binaries for the Runner Image compile job."""

import argparse
import hashlib
import importlib.util
import json
import os
import re
import resource
import subprocess
import sys
import tempfile
import time
import tomllib
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

BUILD = Path(__file__).resolve().parent
ROOT = BUILD.parents[3]
MAX_RAW = 128 * 1024 * 1024
MAX_COMPRESSED = 64 * 1024 * 1024


def reachable_packages(packages, root):
    # Keep the full locked closure, including optional, dev and other-platform
    # edges. Cargo qualifies dependencies by version when several are locked.
    pending = [root]
    locked = {}
    while pending:
        dependency = pending.pop()
        if dependency in locked:
            continue
        if dependency not in packages:
            raise ValueError(f"missing locked package {dependency}")
        locked[dependency] = packages[dependency]
        for package in packages[dependency]:
            pending.extend(package.get("dependencies", []))
    return locked


def _load_stabilizer():
    stabilizer_path = BUILD / "stabilize-ci-versions.py"
    spec = importlib.util.spec_from_file_location("stabilize_ci_versions", stabilizer_path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"unable to load stabilizer module: {stabilizer_path}")
    module = importlib.util.module_from_spec(spec)
    prev_dont_write = sys.dont_write_bytecode
    sys.dont_write_bytecode = True
    try:
        spec.loader.exec_module(module)
    finally:
        sys.dont_write_bytecode = prev_dont_write
    return module


def guest_keys(target):
    # Use the same version-stabilized inventory as digest.sh, including modes and paths.
    revision = os.environ["RUNNER_BINARY_GIT_REVISION"]
    stabilizer = _load_stabilizer()
    inventory = subprocess.check_output(
        [BUILD / "context.sh", "normalized-inventory", ROOT, revision]
    )
    files = {}
    for record in inventory.rstrip(b"\0").split(b"\0"):
        identity, path = record.split(b"\t", 1)
        files[os.fsdecode(path)] = identity.decode()

    def blob(path):
        if path not in files:
            raise ValueError(f"missing inventory path {path}")
        return subprocess.check_output(
            ["git", "cat-file", "blob", f"{revision}:{path}"], cwd=ROOT
        )

    normalized_lock = stabilizer.normalize_cargo_lock_bytes(blob("crates/Cargo.lock"))
    packages = defaultdict(list)
    for package in tomllib.loads(normalized_lock.decode())["package"]:
        packages[package["name"]].append(package)
        versioned = f"{package['name']} {package['version']}"
        packages[versioned].append(package)
        if "source" in package:
            packages[f"{versioned} ({package['source']})"].append(package)

    common = {
        path: identity
        for path, identity in files.items()
        if not path.startswith("crates/")
        or path == "crates/Cargo.toml"
        or path.startswith("crates/.cargo/")
    }
    settings = {
        name: value
        for name, value in os.environ.items()
        if name in ("RUSTFLAGS", "CARGO_ENCODED_RUSTFLAGS", "CARGO_BUILD_RUSTFLAGS")
        or name.startswith(
            ("CARGO_PROFILE_", "CARGO_TARGET_" + target.upper().replace("-", "_") + "_")
        )
    }
    keys = {}
    for guest in json.loads(blob("crates/runner/guest-binaries.json")):
        binary, root = guest["binary"], guest["package"]
        if not re.fullmatch(r"[a-zA-Z0-9_-]+", binary) or binary in keys:
            raise ValueError("invalid or duplicate Guest binary")
        locked = reachable_packages(packages, root)
        local = {
            pkg["name"]
            for records in locked.values()
            for pkg in records
            if "source" not in pkg
        }
        if root not in local:
            raise ValueError(f"expected a local Guest package for {binary}")
        for name in local:
            if f"crates/{name}/Cargo.toml" not in files:
                raise ValueError(f"missing source directory for {name}")
        prefixes = tuple(f"crates/{name}/" for name in local)
        sources = {
            path: oid for path, oid in files.items() if path.startswith(prefixes)
        }
        # guest-agent/build.rs reads the bundled agent versions across crate boundaries.
        if "guest-agent" in local:
            template = "crates/runner/scripts/build-template.sh"
            sources[template] = files[template]

        inputs = [
            target,
            os.environ["RUNNER_BINARY_ACTUAL_TOOLCHAIN_IMAGE"],
            settings,
            root,
            binary,
            common,
            locked,
            sources,
        ]
        digest = hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()
        keys[binary] = f"runner-binaries/{target}/guests/{binary}/{digest}.zst"
    return keys


def aws(operation, key, *args):
    # Cache operations are optional and never replay a PUT after a lost response.
    account = os.environ["R2_ACCOUNT_ID"]
    return subprocess.run(
        [
            "aws",
            "s3api",
            operation,
            "--key",
            key,
            "--endpoint-url",
            f"https://{account}.r2.cloudflarestorage.com",
            "--bucket",
            os.environ["R2_BUCKET_NAME"],
            "--output",
            "json",
            *args,
        ],
        check=False,
        env={
            **os.environ,
            "AWS_MAX_ATTEMPTS": "1",
            "AWS_PAGER": "",
            "AWS_CLI_ERROR_FORMAT": "json",
        },
        capture_output=True,
        timeout=15,
    )


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def restore(key, compressed, destination):
    response = aws(
        "get-object", key, "--range", f"bytes=0-{MAX_COMPRESSED}", compressed
    )
    if response.returncode:
        try:
            error = json.loads(response.stderr)
            code = error.get("Error", error).get("Code")
        except (ValueError, AttributeError):
            code = None
        return "miss" if code in ("NoSuchKey", "NotFound", "404") else "get-failed"
    try:
        metadata = json.loads(response.stdout)["Metadata"]
        size = int(metadata["size"])
        expected = metadata["sha256"]
    except (ValueError, KeyError, TypeError):
        return "invalid-metadata"
    if not 0 < size <= MAX_RAW or compressed.stat().st_size > MAX_COMPRESSED:
        return "invalid-size"
    raw = compressed.with_suffix(".raw")
    subprocess.run(
        ["zstd", "-qd", compressed, "-o", raw],
        check=True,
        timeout=10,
        stderr=subprocess.DEVNULL,
    )
    if raw.stat().st_size != size or sha256(raw) != expected:
        return "invalid-content"
    raw.replace(destination)
    return "hit"


def publish(key, compressed, source, expected):
    size = source.stat().st_size
    if not 0 < size <= MAX_RAW or sha256(source) != expected:
        raise ValueError(f"Guest output changed before publication: {source.name}")
    subprocess.run(
        ["zstd", "-q", "-1", source, "-o", compressed], check=True, timeout=10
    )
    if compressed.stat().st_size > MAX_COMPRESSED:
        return "too-large"
    result = aws(
        "put-object",
        key,
        "--if-none-match",
        "*",
        "--body",
        compressed,
        "--metadata",
        f"sha256={expected},size={size}",
        "--content-type",
        "application/zstd",
    )
    return "uploaded" if result.returncode == 0 else "not-stored"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=["restore", "publish"])
    args = parser.parse_args()
    target = os.environ["TARGET_TRIPLE"]
    if target not in ("x86_64-unknown-linux-musl", "aarch64-unknown-linux-musl"):
        parser.error("unsupported Guest target")
    started = time.monotonic()
    keys = guest_keys(target)
    # Bound file output even when a small zstd frame expands beyond its metadata.
    resource.setrlimit(resource.RLIMIT_FSIZE, (MAX_RAW, MAX_RAW))
    if args.operation == "restore":
        directory = Path(
            tempfile.mkdtemp(prefix="runner-guests-", dir=os.environ["RUNNER_TEMP"])
        )
    else:
        directory = Path(os.environ["RUNNER_GUEST_CACHE_DIR"])
        built = Path(os.environ["COMPILED_RUNNER_PATH"]).parent
        hashes = json.loads(Path(os.environ["FRESH_METADATA_PATH"]).read_bytes())[
            "guestSha256"
        ]
        keys = {
            name: key for name, key in keys.items() if not (directory / name).exists()
        }

    def transfer(name):
        with tempfile.TemporaryDirectory(dir=directory) as temp:
            compressed = Path(temp) / "guest.zst"
            try:
                if args.operation == "restore":
                    return restore(keys[name], compressed, directory / name)
                return publish(keys[name], compressed, built / name, hashes[name])
            except subprocess.TimeoutExpired:
                return "timeout"
            except subprocess.CalledProcessError:
                return "zstd-error"

    with ThreadPoolExecutor(max_workers=6) as pool:
        results = dict(zip(keys, pool.map(transfer, keys), strict=True))
    for name, result in results.items():
        print(f"Guest cache {target} {name}: {result}")
    count = sum(value in ("hit", "uploaded") for value in results.values())
    print(
        f"Guest cache {args.operation}: {count}/{len(keys)} in {time.monotonic() - started:.2f}s"
    )
    if args.operation == "restore":
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            print(f"directory={directory}", file=output)
            print(f"hits={count}/{len(keys)}", file=output)


if __name__ == "__main__":
    main()
