"""Compare the two packaged remote commands on a host sharing this filesystem.

Run at the repo root. See the okou-node README for setup and measurement scope.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tempfile
import time

BASE = "fd376ec3b287d90c28f6050c45b44f3b48f80d2f"
UPDATE = "9d30f9b248c0920ffd737f11aae7b83d26cb6a7b"
ARCHIVE = "4a1a54badbca5b3a287336c316c9e9082c4b4d97"
METADATA = "turbo/packages/db/src/migrations/meta/"


def emit(**fields):
    print(json.dumps(fields), flush=True)


def manifest(revision, sample):
    prefix = "crates/okou-node/" if sample == "archive" else ""
    rows = subprocess.check_output(["git", "ls-tree", "-rz", revision])
    files = {}
    for row in rows.split(b"\0")[:-1]:
        info, name = row.decode().split("\t", 1)
        mode, _, oid = info.split()
        if mode not in {"100644", "100755"} or not name.startswith(prefix):
            continue
        if sample == "small" and name.startswith(METADATA):
            continue
        files[name.removeprefix(prefix)] = (oid, int(mode, 8) & 0o777)
    return files


def materialize(root, revision, files, whole):
    # Read blobs without smudging or checking out a different branch.
    seconds = int(subprocess.check_output(["git", "show", "-s", "--format=%ct", revision]))
    stamp = seconds * 10**9 + (0 if whole else 123_456_789)
    with subprocess.Popen(["git", "cat-file", "--batch"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as git:
        for name, (oid, mode) in files.items():
            git.stdin.write(f"{oid}\n".encode())
            git.stdin.flush()
            _, kind, length = git.stdout.readline().split()
            data = git.stdout.read(int(length))
            if kind != b"blob" or git.stdout.read(1) != b"\n":
                raise RuntimeError(f"Invalid Git object for {name}")
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            path.chmod(mode)
            os.utime(path, ns=(stamp, stamp))
            if path.stat().st_mtime_ns != stamp:
                raise RuntimeError(f"Source cannot preserve the requested timestamp on {path}")
        git.stdin.close()
        if git.wait():
            raise RuntimeError("git cat-file failed")


def snapshot(root):
    result = {}
    for path in root.rglob("*"):
        if path.is_symlink():
            raise ValueError(f"Unexpected link {path}")
        key = path.relative_to(root)
        if path.is_dir():
            result[key] = None
        else:
            st = path.stat()
            with path.open("rb") as content:
                digest = hashlib.file_digest(content, "sha256").digest()
            result[key] = (st.st_size, st.st_mtime_ns, st.st_mode & 0o111, digest)
    return result


def rsync_stats(output):
    def count(label):
        return int(re.search(rf"^{label}: ([\d,]+)", output, re.M)[1].replace(",", ""))

    data = count("Literal data")
    wire = count("Total bytes sent") + count("Total bytes received")
    return dict(bytes=data, controlBytes=wire - data,
                copied=count("Number of regular files transferred"))


def transfer(args, engine, direction, src, dst, env):
    native = engine == "native"
    command = [args.cli, "remote"]
    if native:
        command.append("__fs")
    command.extend([direction, str(src) if native else f"{src}/", str(dst),
                    "--connection-id", args.connection_id, "--reason", "Git tree benchmark"])
    if native:
        command.append("--stats")
    # wait4 includes the packaged CLI and its foreground descendants only.
    with tempfile.TemporaryFile() as output:
        start = time.monotonic_ns()
        with subprocess.Popen(command, stdout=output, env=env) as proc:
            _, status, usage = os.wait4(proc.pid, 0)
            proc.returncode = os.waitstatus_to_exitcode(status)
            if proc.returncode:
                raise subprocess.CalledProcessError(proc.returncode, command)
        elapsed = time.monotonic_ns() - start
        output.seek(0)
        raw = output.read().decode()
    metrics = json.loads(raw) if native else rsync_stats(raw)
    if native:
        metrics["copied"] = metrics["files"] - metrics["skipped"]
    return dict(metrics, wallMs=round(elapsed / 1e6, 2),
                cpuMs=round((usage.ru_utime + usage.ru_stime) * 1000, 2),
                maxRssKiB=usage.ru_maxrss)


def benchmark(args, scratch):
    archive = args.sample == "archive"
    base = ARCHIVE if archive else BASE
    original = manifest(base, args.sample)
    final = original if archive else manifest(UPDATE, args.sample)
    changes = {name: item for name, item in final.items() if original.get(name) != item}
    emit(sample=args.sample, base=base, update=None if archive else UPDATE,
         files=len(original), changed=len(changes), added=len(final.keys() - original.keys()),
         finalFiles=len(final),
         precision="seconds" if archive else "nanoseconds")
    engines = ["native", "rsync"]
    if archive:
        engines.append("checksum")
    # Add diagnostics only to the local rsync client started by the CLI.
    rsync = shutil.which("rsync")
    if not rsync:
        raise FileNotFoundError("rsync is required")
    shim = scratch / "rsync"
    env = dict(os.environ, PATH=f"{scratch}:{os.environ['PATH']}", LC_ALL="C")

    def configure(engine):
        flags = " --checksum" if engine == "checksum" else ""
        shim.write_text(f'#!/bin/sh\nexec {shlex.quote(rsync)} --stats{flags} "$@"\n')
        shim.chmod(0o700)

    # Warm both Control sessions and check the shared filesystem before copying Git data.
    seed = scratch / "seed"
    seed.mkdir()
    (seed / "warm").write_bytes(os.urandom(16))
    for engine in engines:
        configure(engine)
        warm = scratch / f"warm-{engine}"
        transfer(args, engine, "download", seed, warm, env)
        if snapshot(warm) != snapshot(seed):
            raise RuntimeError("The benchmark needs a host sharing the local filesystem")

    for run in range(args.runs):
        for index, direction in enumerate(args.directions):
            order = engines if (run + index) % 2 == 0 else reversed(engines)
            for engine in order:
                configure(engine)
                with tempfile.TemporaryDirectory(dir=args.source_dir) as source, \
                        tempfile.TemporaryDirectory(dir=scratch) as target:
                    src, dst = Path(source), Path(target) / "copy"
                    materialize(src, base, original, archive)
                    setup = ["fresh"] if archive else ["fresh", "update"]
                    for step_index, step in enumerate(setup + ["repeat"] * args.repeats):
                        if step == "update":
                            materialize(src, UPDATE, changes, False)
                        expected = snapshot(src)
                        result = transfer(args, engine, direction, src, dst, env)
                        if snapshot(dst) != expected:
                            raise RuntimeError(f"Tree mismatch: {engine} {direction} {step}")
                        if step == "repeat" and (result["bytes"] or result["copied"]):
                            raise RuntimeError("Unchanged files transferred")
                        size = sum(entry[0] for entry in expected.values() if entry)
                        emit(engine=engine, direction=direction, step=step, run=run,
                             repeat=step_index - len(setup) + 1 if step == "repeat" else None,
                             treeBytes=size, **result)
                    if archive and engine == "native":
                        # The pinned archive's install.sh is 8,288 bytes.
                        path = src / "install.sh"
                        stamp = path.stat().st_mtime_ns
                        content = path.read_bytes()
                        path.write_bytes(bytes([content[0] ^ 1]) + content[1:])
                        os.utime(path, ns=(stamp, stamp))
                        result = transfer(args, engine, direction, src, dst, env)
                        if result["bytes"] != len(content) or snapshot(dst) != snapshot(src):
                            raise RuntimeError("Missed same-stamp change")
                        emit(engine=engine, direction=direction, step="same-stamp", run=run,
                             edited=path.name, **result)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--connection-id", required=True)
    parser.add_argument("--cli", default="okou")
    parser.add_argument("--sample", choices=["small", "full", "archive"], required=True)
    parser.add_argument("--runs", type=int, default=1)
    parser.add_argument("--repeats", type=int, default=1,
                        help="Unchanged transfers per destination after the initial copy and update")
    parser.add_argument("--directions", nargs="+", choices=["upload", "download"],
                        default=["upload", "download"])
    parser.add_argument("--source-dir", type=os.path.abspath)
    options = parser.parse_args()
    if options.runs < 1 or options.repeats < 1:
        parser.error("--runs and --repeats must be positive")
    with tempfile.TemporaryDirectory() as work:
        benchmark(options, Path(work))
