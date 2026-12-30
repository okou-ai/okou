#!/usr/bin/env python3
"""Stabilize CI-only Cargo and CLI package versions to a constant high semver.

Pure Python 3.11+ standard library (`python3 -I` safe). Shared across:
- `.github/scripts/runner/runner-binary-build/{context.sh,build.sh,guest-cache.py}`
- `.github/actions/build-runner-cli/action.yml` (opt-in `ci-stable-version: "true"`)
- `.github/workflows/crates.yml` (sccache-backed CI jobs)
- `.github/workflows/android.yml` and `.github/workflows/android-node.yml` (opt-in `ci_stable_version: true`)

Production release workflows and committed-artifact reproducibility checks must
keep real committed versions and must not invoke this script.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys
import tomllib

STABLE_CI_VERSION = "999.0.0"
RELEASE_VERSION_RE = re.compile(
    r"^(0|[1-9][0-9]{0,9})\.(0|[1-9][0-9]{0,9})\.(0|[1-9][0-9]{0,9})$"
)
CLI_PACKAGE_RELPATHS = (
    "apps/cli/package.json",
    "packages/pi-agent-runtime/package.json",
)
_TABLE_HEADER_RE = re.compile(r"^\s*\[(\[)?([^\]]+)\](?(1)\])\s*(?:#.*)?$")
_VERSION_ASSIGN_RE = re.compile(
    r'^(\s*version\s*=\s*")([^"]+)("\s*(?:#.*)?\r?\n?)$'
)
_LOCK_PACKAGE_HEADER_RE = re.compile(r"^\s*\[\[package\]\]\s*(?:#.*)?$")


def _validate_release_version(value: object, *, label: str) -> str:
    if not isinstance(value, str) or RELEASE_VERSION_RE.fullmatch(value) is None:
        raise ValueError(f"{label}: expected x.y.z release version, got {value!r}")
    return value


def resolve_workspace_member_patterns(workspace_toml_bytes: bytes) -> list[str]:
    parsed = tomllib.loads(workspace_toml_bytes.decode("utf-8"))
    workspace = parsed.get("workspace")
    if not isinstance(workspace, dict):
        raise ValueError("crates/Cargo.toml: missing [workspace] table")
    members = workspace.get("members")
    if not isinstance(members, list) or not members:
        raise ValueError("crates/Cargo.toml: workspace.members must be a non-empty list")
    patterns: list[str] = []
    for member in members:
        if (
            not isinstance(member, str)
            or not member
            or member.startswith("/")
            or "\\" in member
            or ".." in Path(member).parts
        ):
            raise ValueError(f"crates/Cargo.toml: invalid workspace member {member!r}")
        patterns.append(member)
    return patterns


def normalize_cargo_toml_bytes(raw: bytes, *, label: str) -> bytes:
    text = raw.decode("utf-8")
    parsed = tomllib.loads(text)
    package = parsed.get("package")
    if not isinstance(package, dict):
        raise ValueError(f"{label}: missing [package] table")
    pkg_name = package.get("name")
    if not isinstance(pkg_name, str) or not pkg_name:
        raise ValueError(f"{label}: missing [package].name")
    _validate_release_version(package.get("version"), label=f"{label} ({pkg_name})")

    updated_lines: list[str] = []
    in_package = False
    replaced = 0
    for line in text.splitlines(keepends=True):
        stripped = line.lstrip()
        if not stripped.startswith("#"):
            header = _TABLE_HEADER_RE.match(line)
            if header is not None:
                in_package = header.group(1) is None and header.group(2).strip() == "package"
            elif in_package:
                match = _VERSION_ASSIGN_RE.match(line)
                if match is not None:
                    line = f"{match.group(1)}{STABLE_CI_VERSION}{match.group(3)}"
                    replaced += 1
        updated_lines.append(line)

    if replaced != 1:
        raise ValueError(
            f"{label}: expected exactly 1 [package].version assignment, found {replaced}"
        )

    updated_text = "".join(updated_lines)
    reparsed = tomllib.loads(updated_text)
    expected = dict(parsed)
    expected["package"] = {**package, "version": STABLE_CI_VERSION}
    if reparsed != expected:
        raise ValueError(f"{label}: normalized Cargo.toml changed fields other than package.version")
    return updated_text.encode("utf-8")


def normalize_cargo_lock_bytes(
    raw: bytes, *, local_packages: set[str] | None = None
) -> bytes:
    text = raw.decode("utf-8")
    parsed = tomllib.loads(text)
    packages = parsed.get("package")
    if not isinstance(packages, list) or not packages:
        raise ValueError("Cargo.lock: missing [[package]] entries")

    actual_local_names: set[str] = set()
    for pkg in packages:
        if not isinstance(pkg, dict) or not isinstance(pkg.get("name"), str):
            raise ValueError("Cargo.lock: malformed [[package]] entry")
        if "source" not in pkg:
            name = pkg["name"]
            if name in actual_local_names:
                raise ValueError(f"Cargo.lock: duplicate local package {name!r}")
            _validate_release_version(pkg.get("version"), label=f"Cargo.lock ({name})")
            actual_local_names.add(name)

    if local_packages is not None and actual_local_names != local_packages:
        missing = sorted(local_packages - actual_local_names)
        extra = sorted(actual_local_names - local_packages)
        raise ValueError(
            f"Cargo.lock: local packages mismatch (missing={missing}, extra={extra})"
        )

    for pkg in packages:
        for dep in pkg.get("dependencies", []):
            if not isinstance(dep, str):
                raise ValueError(f"Cargo.lock: non-string dependency {dep!r}")
            parts = dep.split(" ", 2)
            if parts[0] in actual_local_names and len(parts) >= 2:
                # An external crate sharing a local crate name carries a parenthesized source.
                if len(parts) == 2 or not (
                    parts[2].startswith("(") and parts[2].endswith(")")
                ):
                    raise ValueError(
                        f"Cargo.lock: unsupported version-qualified local dependency {dep!r} "
                        f"in package {pkg['name']!r}"
                    )

    chunks: list[tuple[bool, list[str]]] = []
    for line in text.splitlines(keepends=True):
        stripped = line.lstrip()
        if not stripped.startswith("#") and _LOCK_PACKAGE_HEADER_RE.match(line) is not None:
            chunks.append((True, [line]))
        elif not stripped.startswith("#") and _TABLE_HEADER_RE.match(line) is not None:
            chunks.append((False, [line]))
        elif chunks:
            chunks[-1][1].append(line)
        else:
            chunks.append((False, [line]))

    package_block_count = sum(1 for is_pkg, _ in chunks if is_pkg)
    if package_block_count != len(packages):
        raise ValueError(
            f"Cargo.lock: parsed {len(packages)} packages but found {package_block_count} [[package]] blocks"
        )

    out_chunks: list[str] = []
    pkg_iter = iter(packages)
    for is_pkg, block_lines in chunks:
        if not is_pkg:
            out_chunks.append("".join(block_lines))
            continue

        orig_pkg = next(pkg_iter)
        if "source" in orig_pkg:
            out_chunks.append("".join(block_lines))
            continue

        block_parsed = tomllib.loads("".join(block_lines)).get("package")
        if (
            not isinstance(block_parsed, list)
            or len(block_parsed) != 1
            or block_parsed[0] != orig_pkg
        ):
            raise ValueError(f"Cargo.lock: block alignment error for {orig_pkg['name']!r}")

        rewritten: list[str] = []
        replaced = 0
        for line in block_lines:
            match = _VERSION_ASSIGN_RE.match(line)
            if match is not None:
                line = f"{match.group(1)}{STABLE_CI_VERSION}{match.group(3)}"
                replaced += 1
            rewritten.append(line)
        if replaced != 1:
            raise ValueError(
                f"Cargo.lock: expected 1 version line in local package {orig_pkg['name']!r}, "
                f"found {replaced}"
            )
        out_chunks.append("".join(rewritten))

    updated_text = "".join(out_chunks)
    reparsed = tomllib.loads(updated_text)
    expected_packages = [
        orig_pkg
        if "source" in orig_pkg
        else {**orig_pkg, "version": STABLE_CI_VERSION}
        for orig_pkg in packages
    ]
    expected = {**parsed, "package": expected_packages}
    if reparsed != expected:
        raise ValueError("Cargo.lock: normalized lockfile changed unexpected fields")
    return updated_text.encode("utf-8")


def normalize_package_json_bytes(raw: bytes, *, label: str) -> bytes:
    def reject_duplicate_version(pairs: list[tuple[str, object]]) -> dict[str, object]:
        obj: dict[str, object] = {}
        for key, value in pairs:
            if key == "version" and key in obj:
                raise ValueError(f"{label}: duplicate 'version' key")
            obj[key] = value
        return obj

    parsed = json.loads(raw.decode("utf-8"), object_pairs_hook=reject_duplicate_version)
    if not isinstance(parsed, dict):
        raise ValueError(f"{label}: expected JSON object")
    _validate_release_version(parsed.get("version"), label=label)

    updated = {**parsed, "version": STABLE_CI_VERSION}
    updated_text = json.dumps(updated, indent=2, ensure_ascii=False) + "\n"
    reparsed = json.loads(updated_text)
    if reparsed != updated:
        raise ValueError(f"{label}: normalized package.json round-trip mismatch")
    return updated_text.encode("utf-8")


def _require_safe_regular_file(root: Path, path: Path) -> Path:
    if root.is_symlink() or not root.is_dir():
        raise ValueError(f"Refusing non-directory or symlink root: {root}")
    resolved_root = root.resolve(strict=True)
    rel = path.relative_to(root)
    cursor = root
    for part in rel.parts:
        cursor = cursor / part
        if cursor.is_symlink():
            raise ValueError(f"Refusing symlink path: {cursor}")
    if not path.is_file():
        raise ValueError(f"Missing regular file: {path}")
    resolved_file = path.resolve(strict=True)
    if not resolved_file.is_relative_to(resolved_root):
        raise ValueError(f"Path escapes root {root}: {path}")
    return path


def stabilize_cargo_dir(crates_dir: Path) -> int:
    ws_manifest = _require_safe_regular_file(crates_dir, crates_dir / "Cargo.toml")
    patterns = resolve_workspace_member_patterns(ws_manifest.read_bytes())

    member_manifests: list[Path] = []
    seen_paths: set[Path] = set()
    for pattern in patterns:
        matched = False
        for candidate_dir in sorted(crates_dir.glob(pattern)):
            manifest = candidate_dir / "Cargo.toml"
            if not manifest.exists() and not manifest.is_symlink():
                continue
            _require_safe_regular_file(crates_dir, manifest)
            resolved = manifest.resolve(strict=True)
            if resolved in seen_paths:
                raise ValueError(f"Duplicate workspace member manifest: {manifest}")
            seen_paths.add(resolved)
            member_manifests.append(manifest)
            matched = True
        if not matched:
            raise ValueError(f"Workspace member matched no Cargo.toml: {pattern}")

    local_packages: set[str] = set()
    for manifest in member_manifests:
        raw = manifest.read_bytes()
        pkg_name = tomllib.loads(raw.decode("utf-8"))["package"]["name"]
        if pkg_name in local_packages:
            raise ValueError(f"Duplicate workspace package name: {pkg_name}")
        local_packages.add(pkg_name)
        normalized = normalize_cargo_toml_bytes(
            raw, label=str(manifest.relative_to(crates_dir))
        )
        if normalized != raw:
            manifest.write_bytes(normalized)

    lock_path = _require_safe_regular_file(crates_dir, crates_dir / "Cargo.lock")
    raw_lock = lock_path.read_bytes()
    normalized_lock = normalize_cargo_lock_bytes(
        raw_lock, local_packages=local_packages
    )
    if normalized_lock != raw_lock:
        lock_path.write_bytes(normalized_lock)
    return len(local_packages)


def stabilize_cli_dir(turbo_dir: Path) -> int:
    count = 0
    for relpath in CLI_PACKAGE_RELPATHS:
        pkg_path = _require_safe_regular_file(turbo_dir, turbo_dir / relpath)
        raw = pkg_path.read_bytes()
        normalized = normalize_package_json_bytes(raw, label=relpath)
        if normalized != raw:
            pkg_path.write_bytes(normalized)
        count += 1
    return count


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="mode", required=True)

    p_cargo = subparsers.add_parser(
        "cargo", help="Stabilize Cargo workspace member Cargo.toml files and Cargo.lock"
    )
    p_cargo.add_argument("crates_dir", nargs="?", type=Path, default=Path("crates"))

    p_cli = subparsers.add_parser(
        "cli", help="Stabilize CLI and pi-agent-runtime package.json versions"
    )
    p_cli.add_argument("turbo_dir", nargs="?", type=Path, default=Path("turbo"))

    args = parser.parse_args(argv)
    if args.mode == "cargo":
        count = stabilize_cargo_dir(args.crates_dir)
        print(
            f"Stabilized {count} Rust workspace packages and Cargo.lock to {STABLE_CI_VERSION}"
        )
        return 0
    if args.mode == "cli":
        count = stabilize_cli_dir(args.turbo_dir)
        print(
            f"Stabilized {count} CLI workspace package manifests to {STABLE_CI_VERSION}"
        )
        return 0
    parser.error(f"Unsupported mode: {args.mode}")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
