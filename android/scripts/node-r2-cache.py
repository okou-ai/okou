"""Shared Android Node JNI R2 cache helper for digest, probe, and direct restore.

Computes the exact node-jni-v1 input digest from GitHub Actions `SOURCES`
(`hashFiles(...)`) and `crates/Cargo.lock` non-dev workspace dependency closure
starting from `okou-node-android`, probes all three Android ABIs concurrently in
R2 during `detect`, and restores all three ABIs concurrently in downstream
Android CI jobs.

Pure Python 3 standard library (`python3 -I` safe). The `digest` subcommand has
zero external module imports so cross-revision callers (e.g. `android-capture`)
only need this single file from the trusted driver revision.
"""

from __future__ import annotations

import argparse
import collections
from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import tomllib

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
LIBRARY_NAME = "libokou_node_android.so"
NODE_PREFIX = "android-gradle-dependencies/node-jni-v1"
MAX_ARCHIVE_BYTES = 64 * 1024 * 1024  # 64 MiB per ABI, before decompression
SHA256_HEX_PATTERN = re.compile(r"[a-f0-9]{64}")
PROBE_TIMEOUT_SECONDS = 15.0
RESTORE_TIMEOUT_SECONDS = 30.0
ZSTD_TIMEOUT_SECONDS = 60
ELF_MAGIC = b"\x7fELF"


def _load_r2_cache_core():
    here = Path(__file__).resolve().parent
    sibling = here / "r2_cache_core.py"
    if sibling.is_file():
        core_path = sibling
    elif here.name == "scripts" and here.parent.name == "android":
        core_path = here.parents[1] / ".github/scripts/r2_cache_core.py"
    else:
        raise RuntimeError("missing sibling r2_cache_core.py")
    if not core_path.is_file():
        raise RuntimeError(f"missing shared R2 cache core: {core_path}")
    spec = importlib.util.spec_from_file_location("r2_cache_core", core_path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"unable to load shared R2 cache core: {core_path}")
    mod = importlib.util.module_from_spec(spec)
    sys.modules["r2_cache_core"] = mod
    spec.loader.exec_module(mod)
    return mod


def validate_sha256_hex(value: str, *, label: str) -> str:
    if not isinstance(value, str) or not SHA256_HEX_PATTERN.fullmatch(value):
        raise ValueError(f"{label} must be a 64-character lowercase hex SHA-256 digest")
    return value


def node_object_key(abi: str, digest: str) -> str:
    if abi not in ABIS:
        raise ValueError(f"Unsupported Android ABI: {abi!r}")
    validate_sha256_hex(digest, label="NODE_INPUTS")
    return f"{NODE_PREFIX}/{abi}-{digest}.so.zst"


def compute_node_digest(crates_root: Path, sources_hash: str) -> str:
    validate_sha256_hex(sources_hash, label="SOURCES")
    resolved_root = crates_root.resolve()

    def load_toml(path: Path) -> dict:
        resolved = path.resolve()
        if not resolved.is_relative_to(resolved_root) or not resolved.is_file():
            raise ValueError(f"Unsafe or missing TOML path: {path}")
        with resolved.open("rb") as f:
            return tomllib.load(f)

    workspace = load_toml(resolved_root / "Cargo.toml")
    ws_section = workspace["workspace"]
    ws_deps = ws_section.get("dependencies", {})
    members = ws_section["members"]
    if not isinstance(members, list) or not members:
        raise ValueError("Workspace has no members")

    local_manifests: dict[str, dict] = {}
    for pattern in members:
        if not isinstance(pattern, str) or Path(pattern).is_absolute() or ".." in Path(pattern).parts:
            raise ValueError(f"Invalid workspace member pattern: {pattern!r}")
        matched = False
        for member_dir in sorted(resolved_root.glob(pattern)):
            manifest_path = member_dir / "Cargo.toml"
            if not manifest_path.exists():
                continue
            manifest = load_toml(manifest_path)
            pkg_name = manifest["package"]["name"]
            if pkg_name in local_manifests:
                raise ValueError(f"Duplicate workspace package: {pkg_name}")
            local_manifests[pkg_name] = manifest
            matched = True
        if not matched:
            raise ValueError(f"Workspace member matched no Cargo.toml: {pattern}")

    def non_dev_dep_names(manifest: dict) -> set[str]:
        tables = [
            manifest.get("dependencies", {}),
            manifest.get("build-dependencies", {}),
        ]
        for target_cfg in manifest.get("target", {}).values():
            if isinstance(target_cfg, dict):
                tables.append(target_cfg.get("dependencies", {}))
                tables.append(target_cfg.get("build-dependencies", {}))
        names: set[str] = set()
        for table in tables:
            for alias, spec in table.items():
                if isinstance(spec, dict) and "package" in spec:
                    names.add(spec["package"])
                elif isinstance(spec, dict) and spec.get("workspace") is True:
                    ws_spec = ws_deps[alias]
                    if isinstance(ws_spec, dict) and "package" in ws_spec:
                        names.add(ws_spec["package"])
                    else:
                        names.add(alias)
                else:
                    names.add(alias)
        return names

    lock = load_toml(resolved_root / "Cargo.lock")
    packages = lock["package"]
    by_name: dict[str, list[tuple[int, dict]]] = collections.defaultdict(list)
    for idx, pkg in enumerate(packages):
        by_name[pkg["name"]].append((idx, pkg))

    def resolve_dep(dep: str) -> list[tuple[int, dict]]:
        parts = dep.split(" ", 2)
        dname = parts[0]
        dver = parts[1] if len(parts) >= 2 else None
        dsrc = None
        if len(parts) == 3:
            if not (parts[2].startswith("(") and parts[2].endswith(")")):
                raise ValueError(f"Malformed lockfile dependency source: {dep!r}")
            dsrc = parts[2][1:-1]
        matches = [
            (idx, pkg)
            for idx, pkg in by_name.get(dname, [])
            if (dver is None or pkg["version"] == dver)
            and (dsrc is None or pkg.get("source") == dsrc)
        ]
        if not matches:
            raise ValueError(f"Unresolved lockfile dependency: {dep!r}")
        return matches

    roots = [
        (idx, pkg)
        for idx, pkg in by_name.get("okou-node-android", [])
        if "source" not in pkg
    ]
    if len(roots) != 1:
        raise ValueError(f"Expected 1 local okou-node-android package, found {len(roots)}")

    visited: dict[int, dict] = {}
    queue = collections.deque(roots)
    while queue:
        idx, pkg = queue.popleft()
        if idx in visited:
            continue
        is_local = "source" not in pkg
        deps = list(pkg.get("dependencies", []))
        if is_local:
            allowed = non_dev_dep_names(local_manifests[pkg["name"]])
            deps = [d for d in deps if d.split(" ", 1)[0] in allowed]
        entry = dict(pkg)
        if deps:
            entry["dependencies"] = sorted(deps)
        else:
            entry.pop("dependencies", None)
        visited[idx] = entry
        for dep in deps:
            for dep_idx, dep_pkg in resolve_dep(dep):
                if dep_idx not in visited:
                    queue.append((dep_idx, dep_pkg))

    closure = sorted(
        visited.values(),
        key=lambda p: (p["name"], p.get("version", ""), p.get("source", "")),
    )
    # Keep default json.dumps separators to match android-node.yml's existing node-jni-v1 keys.
    inputs = json.dumps(
        [
            sources_hash,
            lock.get("version"),
            lock.get("metadata"),
            closure,
        ],
        sort_keys=True,
    ).encode()
    return hashlib.sha256(inputs).hexdigest()


def client_from_env(*, timeout: float, endpoint_url: str | None = None):
    core = _load_r2_cache_core()
    return core.R2Client(
        os.environ.get("R2_BUCKET_NAME", ""),
        os.environ.get("R2_ACCOUNT_ID", ""),
        os.environ.get("AWS_ACCESS_KEY_ID", ""),
        os.environ.get("AWS_SECRET_ACCESS_KEY", ""),
        endpoint_url=endpoint_url,
        timeout=timeout,
        require_dev_bucket=True,
        label="Android Node R2 cache",
    )


def probe_r2(
    client,
    digest: str,
    *,
    abis: tuple[str, ...] = ABIS,
    max_archive_bytes: int = MAX_ARCHIVE_BYTES,
) -> tuple[bool, dict[str, str], dict[str, int]]:
    core = _load_r2_cache_core()
    validate_sha256_hex(digest, label="NODE_INPUTS")

    def check_abi(abi: str) -> tuple[str, str, int | None]:
        key = node_object_key(abi, digest)
        try:
            status, headers = client.head_object(key)
        except (http.client.HTTPException, OSError, ValueError) as exc:
            return abi, f"error:{type(exc).__name__}", None
        if status == 404:
            return abi, "miss", None
        if status != 200:
            return abi, f"http_{status}", None
        try:
            size = core.parse_content_length(headers)
        except http.client.HTTPException:
            return abi, "invalid_content_length", None
        if size is None or size <= 0:
            return abi, "invalid_content_length", None
        if size > max_archive_bytes:
            return abi, "oversized", None
        return abi, "hit", size

    statuses: dict[str, str] = {}
    sizes: dict[str, int] = {}
    with ThreadPoolExecutor(max_workers=len(abis)) as executor:
        for abi, state, size in executor.map(check_abi, abis):
            statuses[abi] = state
            if size is not None:
                sizes[abi] = size
    all_hit = all(statuses[abi] == "hit" for abi in abis)
    return all_hit, statuses, sizes


def restore_r2(
    client,
    digest: str,
    output_dir: Path,
    *,
    abis: tuple[str, ...] = ABIS,
    max_archive_bytes: int = MAX_ARCHIVE_BYTES,
) -> dict[str, int]:
    validate_sha256_hex(digest, label="NODE_INPUTS")
    if output_dir.is_symlink():
        raise ValueError(f"Refusing to restore into symlinked directory: {output_dir}")
    output_dir.mkdir(parents=True, exist_ok=True)
    resolved_out = output_dir.resolve(strict=True)

    def restore_abi(abi: str) -> tuple[str, int]:
        key = node_object_key(abi, digest)
        status, _, data = client.get_object(key, max_bytes=max_archive_bytes)
        if status != 200:
            raise RuntimeError(f"R2 GET failed for {abi}: HTTP {status}")
        if not data or len(data) > max_archive_bytes:
            raise RuntimeError(f"R2 archive size invalid for {abi}: {len(data)} bytes")

        abi_dir = output_dir / abi
        if abi_dir.is_symlink():
            raise ValueError(f"Refusing to restore into symlinked ABI directory: {abi_dir}")
        abi_dir.mkdir(parents=True, exist_ok=True)
        if not abi_dir.resolve(strict=True).is_relative_to(resolved_out):
            raise ValueError(f"ABI directory escapes output root: {abi_dir}")

        target = abi_dir / LIBRARY_NAME
        if target.is_symlink():
            raise ValueError(f"Refusing to overwrite symlink: {target}")

        archive_path: Path | None = None
        tmp_so_path: Path | None = None
        try:
            with tempfile.NamedTemporaryFile(
                dir=abi_dir, prefix=".node-jni-", suffix=".so.zst", delete=False
            ) as tmp_archive:
                tmp_archive.write(data)
                archive_path = Path(tmp_archive.name)
            with tempfile.NamedTemporaryFile(
                dir=abi_dir, prefix=".node-jni-", suffix=".so.tmp", delete=False
            ) as tmp_so:
                tmp_so_path = Path(tmp_so.name)
            proc = subprocess.run(
                ["zstd", "-qdf", str(archive_path), "-o", str(tmp_so_path)],
                capture_output=True,
                text=True,
                timeout=ZSTD_TIMEOUT_SECONDS,
            )
            if proc.returncode != 0:
                raise RuntimeError(f"zstd decompression failed for {abi} (exit {proc.returncode})")
            size = tmp_so_path.stat().st_size
            if size < len(ELF_MAGIC):
                raise RuntimeError(f"Restored native library for {abi} is empty or truncated")
            with tmp_so_path.open("rb") as lib_file:
                magic = lib_file.read(len(ELF_MAGIC))
            if magic != ELF_MAGIC:
                raise RuntimeError(f"Restored native library for {abi} is not a valid ELF binary")
            os.chmod(tmp_so_path, 0o644)
            os.replace(tmp_so_path, target)
            tmp_so_path = None
            return abi, size
        finally:
            if archive_path is not None:
                archive_path.unlink(missing_ok=True)
            if tmp_so_path is not None:
                tmp_so_path.unlink(missing_ok=True)

    restored: dict[str, int] = {}
    with ThreadPoolExecutor(max_workers=len(abis)) as executor:
        futures = [executor.submit(restore_abi, abi) for abi in abis]
        errors: list[Exception] = []
        for future in futures:
            try:
                abi, size = future.result()
                restored[abi] = size
            except Exception as exc:  # noqa: BLE001
                errors.append(exc)
    if errors:
        for abi in abis:
            abi_dir = output_dir / abi
            target = abi_dir / LIBRARY_NAME
            if not abi_dir.is_symlink() and not target.is_symlink():
                target.unlink(missing_ok=True)
        raise errors[0]
    return restored


def _write_github_output(values: dict[str, str]) -> None:
    out_path = os.environ.get("GITHUB_OUTPUT", "").strip()
    lines = "".join(f"{key}={val}\n" for key, val in values.items())
    if out_path:
        with Path(out_path).open("a", encoding="ascii") as out:
            out.write(lines)
    else:
        sys.stdout.write(lines)


def _cmd_digest(args: argparse.Namespace) -> int:
    digest = compute_node_digest(args.crates_dir, os.environ.get("SOURCES", ""))
    print(f"digest={digest}")
    return 0


def _cmd_probe(args: argparse.Namespace) -> int:
    start = time.monotonic()
    digest = compute_node_digest(args.crates_dir, os.environ.get("SOURCES", ""))
    client = client_from_env(timeout=PROBE_TIMEOUT_SECONDS)
    try:
        all_hit, statuses, sizes = probe_r2(client, digest)
    finally:
        client.close()
    elapsed_ms = max(0, round((time.monotonic() - start) * 1000))
    if all_hit:
        total_bytes = sum(sizes.values())
        print(
            f"Android Node R2 cache: hit (digest={digest[:12]}, abis={len(ABIS)}, "
            f"compressed_bytes={total_bytes}, elapsed_ms={elapsed_ms})"
        )
        _write_github_output({"r2-hit": "true", "inputs": digest})
        return 0
    non_miss = {abi: st for abi, st in statuses.items() if st not in ("hit", "miss")}
    summary = ", ".join(f"{abi}={statuses[abi]}" for abi in ABIS)
    if non_miss:
        print(
            f"::warning::Android Node R2 cache probe unavailable ({summary}, elapsed_ms={elapsed_ms}); "
            "falling back to android-node workflow"
        )
    else:
        print(
            f"Android Node R2 cache: miss ({summary}, digest={digest[:12]}, elapsed_ms={elapsed_ms}); "
            "running android-node workflow"
        )
    _write_github_output({"r2-hit": "false", "inputs": ""})
    return 0


def _cmd_restore(args: argparse.Namespace) -> int:
    start = time.monotonic()
    digest = validate_sha256_hex(os.environ.get("NODE_INPUTS", ""), label="NODE_INPUTS")
    client = client_from_env(timeout=RESTORE_TIMEOUT_SECONDS)
    try:
        restored = restore_r2(client, digest, args.output_dir)
    finally:
        client.close()
    elapsed_ms = max(0, round((time.monotonic() - start) * 1000))
    details = ", ".join(f"{abi}={restored[abi]}" for abi in ABIS)
    print(
        f"Android Node R2 cache: restored {len(restored)} ABIs in {elapsed_ms}ms "
        f"(digest={digest[:12]}, bytes: {details})"
    )
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)

    p_digest = subparsers.add_parser("digest", help="Compute the node-jni-v1 input digest")
    p_digest.add_argument("--crates-dir", type=Path, default=Path("crates"))
    p_digest.set_defaults(func=_cmd_digest)

    p_probe = subparsers.add_parser("probe", help="Probe all 3 Android ABIs in R2")
    p_probe.add_argument("--crates-dir", type=Path, default=Path("crates"))
    p_probe.set_defaults(func=_cmd_probe)

    p_restore = subparsers.add_parser("restore", help="Restore all 3 Android ABIs from R2")
    p_restore.add_argument("output_dir", type=Path)
    p_restore.set_defaults(func=_cmd_restore)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
