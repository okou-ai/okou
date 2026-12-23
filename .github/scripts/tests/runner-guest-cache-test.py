"""Exercise Guest reuse against the committed workspace and per-package Cargo fixture."""

import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

repo, work = map(Path, sys.argv[1:])
build = repo / ".github/scripts/runner/runner-binary-build"
inventory = json.loads((repo / "crates/runner/guest-binaries.json").read_bytes())
binaries = {guest["binary"] for guest in inventory}
target = "x86_64-unknown-linux-musl"
store = work / "r2"
log = work / "guest-cargo.log"
metadata = work / "guest-metadata.json"
output = work / "guest-target" / target / "release"
aws = work / "bin-per-package/aws"
aws.write_text("""#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
args = sys.argv
def arg(name):
    return args[args.index(name) + 1]
key = Path(os.environ["R2_BUCKET_NAME"]) / arg("--key")
meta = key.with_suffix(".json")
if args[2] == "get-object":
    if not key.exists():
        print(json.dumps({"Code": "NoSuchKey"}), file=sys.stderr)
        sys.exit(1)
    Path(args[-1]).write_bytes(key.read_bytes())
    print(meta.read_text())
elif args[2] == "put-object":
    key.parent.mkdir(parents=True, exist_ok=True)
    if key.exists() and "--if-none-match" in args and arg("--if-none-match") == "*":
        sys.exit(1)
    key.write_bytes(Path(arg("--body")).read_bytes())
    fields = dict(pair.split("=") for pair in arg("--metadata").split(","))
    meta.write_text(json.dumps({"Metadata": fields}))
else:
    raise AssertionError(args[2])
""")
aws.chmod(0o755)

env = dict(
    os.environ,
    TARGET_TRIPLE=target,
    RUNNER_BINARY_GIT_REVISION="HEAD",
    RUNNER_TEMP=str(work),
    GITHUB_OUTPUT=str(work / "guest-outputs"),
    R2_ACCOUNT_ID="fixture",
    R2_BUCKET_NAME=str(store),
)


def restore(*, arch=target, revision="HEAD"):
    Path(env["GITHUB_OUTPUT"]).write_text("")
    subprocess.run(
        [sys.executable, build / "guest-cache.py", "restore"],
        env={**env, "TARGET_TRIPLE": arch, "RUNNER_BINARY_GIT_REVISION": revision},
        check=True,
    )
    outputs = dict(
        line.split("=", 1)
        for line in Path(env["GITHUB_OUTPUT"]).read_text().splitlines()
    )
    directory = Path(outputs["directory"])
    hits = {p.name for p in directory.iterdir()}
    assert outputs["hits"] == f"{len(hits)}/{len(binaries)}"
    return directory, binaries - hits


def compile_and_publish(directory, missed):
    log.write_text("")
    subprocess.run(
        [build / "compile.sh"],
        env=dict(
            os.environ,
            TARGET_TRIPLE=target,
            CARGO_TARGET_DIR=str(work / "guest-target"),
            RUNNER_GUEST_CACHE_DIR=str(directory),
            RUNNER_BINARY_INPUT_DIGEST="0" * 64,
            RUNNER_BINARY_METADATA_PATH=str(metadata),
            FAKE_CARGO_LOG=str(log),
        ),
        check=True,
    )
    calls = [line.split()[-1] for line in log.read_text().splitlines()]
    assert calls == [g["package"] for g in inventory if g["binary"] in missed] + [
        "runner"
    ], calls
    assert json.loads(metadata.read_bytes())["guestSha256"] == {
        g["binary"]: hashlib.sha256((g["package"] + "\n").encode()).hexdigest()
        for g in inventory
    }
    subprocess.run(
        [sys.executable, build / "guest-cache.py", "publish"],
        env=dict(
            env,
            RUNNER_GUEST_CACHE_DIR=str(directory),
            COMPILED_RUNNER_PATH=str(output / "runner"),
            FRESH_METADATA_PATH=str(metadata),
        ),
        check=True,
    )


def change(path):
    with (repo / path).open("a") as source:
        source.write("\n")
    subprocess.run(
        ["git", "commit", "-qm", "change input", "--", path], cwd=repo, check=True
    )


cold, misses = restore()
assert misses == binaries
compile_and_publish(cold, misses)
objects = store / "runner-binaries" / target / "guests"
assert {p.parent.name for p in objects.glob("*/*.zst")} == binaries
assert restore(arch="aarch64-unknown-linux-musl")[1] == binaries

change("crates/runner/src/main.rs")
warm, misses = restore()
assert not misses
for name in binaries:
    (output / name).write_bytes(b"stale output")
compile_and_publish(warm, misses)

baseline = subprocess.check_output(
    ["git", "rev-parse", "HEAD"], cwd=repo, text=True
).strip()
change("crates/okou-node/src/main.rs")
partial, misses = restore()
assert misses == {"okou-node"}
assert not restore(revision=baseline)[1]
compile_and_publish(partial, misses)

# Changing shared inputs must invalidate all affected consumers, independently
# of a corresponding change in a Guest's own source.
change("crates/runner-rpc-proto/src/lib.rs")
shared, misses = restore()
assert {"guest-agent", "runner-rpc-client"} <= misses and "okou-node" not in misses
compile_and_publish(shared, misses)
change("crates/runner/scripts/build-template.sh")
assert restore()[1] == {"guest-agent"}
lock = repo / "crates/Cargo.lock"
entry = 'name = "okou-node"\nversion = "'
lock.write_text(lock.read_text().replace(entry, entry + "1"))
change("crates/Cargo.lock")
assert restore()[1] == {"guest-agent", "okou-node"}
change("crates/.cargo/config.toml")
assert restore()[1] == binaries

# A matching key alone cannot authorize embedding bytes. A conditional upload
# must leave the existing object untouched even when a rebuild succeeded.
env["RUNNER_BINARY_GIT_REVISION"] = baseline
corrupt = next((objects / "guest-init").glob("*.json"))
data = json.loads(corrupt.read_bytes())
data["Metadata"]["sha256"] = "0" * 64
corrupt.write_text(json.dumps(data))
bad_size = next((objects / "guest-write-file").glob("*.json"))
size_data = json.loads(bad_size.read_bytes())
size_data["Metadata"]["size"] = "1"
bad_size.write_text(json.dumps(size_data))
broken = next((objects / "codex-mock").glob("*.zst"))
broken.write_bytes(b"invalid zstd")
directory, misses = restore(revision=baseline)
assert misses == {"guest-init", "guest-write-file", "codex-mock"}
compile_and_publish(directory, misses)
assert broken.read_bytes() == b"invalid zstd"
