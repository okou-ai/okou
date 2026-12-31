#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SOURCE_ROOT="$(cd "${SCRIPT_DIR}/../../../.." && pwd)"

fail() {
  echo "runner binary context: $1" >&2
  exit 1
}

emit_inventory() {
  local mode=$1 repo_root=$2 revision=$3

  git -C "$repo_root" rev-parse --verify "${revision}^{commit}" >/dev/null ||
    fail "invalid committed revision: ${revision}"

  python3 -IB - "$mode" "$repo_root" "$revision" "${SCRIPT_DIR}/stabilize-ci-versions.py" <<'PY'
from fnmatch import fnmatchcase
import hashlib
import importlib.util
import re
import subprocess
import sys
import tomllib

mode_arg, repo_root, revision, stabilizer_path = sys.argv[1:5]
if mode_arg not in ("raw", "normalized"):
    sys.stderr.write(f"runner binary context: unsupported inventory mode: {mode_arg}\n")
    sys.exit(2)

required_paths = (
    b".github/scripts/runner/runner-binary-build/build.sh",
    b".github/scripts/runner/runner-binary-build/compile.sh",
    b".github/scripts/runner/runner-binary-build/context.sh",
    b".github/scripts/runner/runner-binary-build/contract.env",
    b".github/scripts/runner/runner-binary-build/digest.sh",
    b".github/scripts/runner/runner-binary-build/stabilize-ci-versions.py",
    b"crates/Cargo.lock",
    b"crates/Cargo.toml",
)
excluded_re = re.compile(
    rb"^crates/.*/tests/|^crates/[^/]+/(?:benches|examples)/|^crates/(?:.*/)?(?:CHANGELOG|README)\.md$"
)
allowed_modes = {b"100644", b"100755"}


def fail(message: str) -> None:
    sys.stderr.write(f"runner binary context: {message}\n")
    sys.exit(1)


def is_safe_git_path(path: bytes) -> bool:
    if not path or path.startswith(b"/") or path.endswith(b"/"):
        return False
    wrapped = b"/" + path + b"/"
    return b"//" not in wrapped and b"/./" not in wrapped and b"/../" not in wrapped


def read_git_blobs(oids: list[bytes]) -> dict[bytes, bytes]:
    if not oids:
        return {}
    unique_oids = list(dict.fromkeys(oids))
    proc = subprocess.run(
        ["git", "-C", repo_root, "cat-file", "--batch"],
        input=b"\n".join(unique_oids) + b"\n",
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=False,
    )
    if proc.returncode != 0:
        fail(f"git cat-file --batch failed: {proc.stderr.decode('utf-8', 'replace').strip()}")
    stream = memoryview(proc.stdout)
    pos = 0
    blobs: dict[bytes, bytes] = {}
    for oid in unique_oids:
        nl = proc.stdout.find(b"\n", pos)
        if nl == -1:
            fail(f"truncated git cat-file header for {oid.decode('ascii', 'replace')}")
        header = bytes(stream[pos:nl]).split(b" ")
        pos = nl + 1
        if len(header) != 3 or header[1] != b"blob":
            fail(f"unexpected git cat-file header for {oid.decode('ascii', 'replace')}")
        size = int(header[2])
        end = pos + size
        if end >= len(stream) or proc.stdout[end : end + 1] != b"\n":
            fail(f"truncated git cat-file payload for {oid.decode('ascii', 'replace')}")
        blobs[oid] = bytes(stream[pos:end])
        pos = end + 1
    if pos != len(stream):
        fail("trailing bytes in git cat-file --batch output")
    return blobs


proc = subprocess.run(
    [
        "git",
        "-C",
        repo_root,
        "ls-tree",
        "--full-tree",
        "-r",
        "-z",
        revision,
        "--",
        ".github/scripts/runner/runner-binary-build",
        "crates",
        "rust-toolchain.toml",
    ],
    stdout=subprocess.PIPE,
    check=False,
)
if proc.returncode != 0:
    sys.exit(proc.returncode)

entries: list[tuple[bytes, bytes, bytes, bytes]] = []
by_path: dict[bytes, tuple[bytes, bytes]] = {}
raw = proc.stdout
if raw:
    records = raw.split(b"\0")
    if records and records[-1] == b"":
        records.pop()
    for record in records:
        if b"\t" not in record:
            fail("malformed Git tree entry")
        metadata, path = record.split(b"\t", 1)
        fields = metadata.split(b" ")
        if len(fields) != 3 or not all(fields):
            fail(f"malformed Git tree metadata for {path.decode('utf-8', 'replace')}")
        mode, obj_type, obj_id = fields

        # Complete tests/benches/examples directory segments and non-compiled
        # crate documentation are audited conventions outside production builds.
        # Test-named files remain included.
        if excluded_re.match(path):
            continue
        if not is_safe_git_path(path):
            fail(f"unsafe included path: {path.decode('utf-8', 'replace')}")
        if obj_type != b"blob":
            fail(
                f"unsupported included Git object {obj_type.decode('utf-8', 'replace')}: "
                f"{path.decode('utf-8', 'replace')}"
            )
        if mode not in allowed_modes:
            fail(
                f"unsupported included Git mode {mode.decode('utf-8', 'replace')}: "
                f"{path.decode('utf-8', 'replace')}"
            )

        entries.append((record, mode, obj_id, path))
        by_path[path] = (mode, obj_id)

for required_path in required_paths:
    if required_path not in by_path:
        fail(
            "required context path is not a tracked regular file: "
            f"{required_path.decode('utf-8', 'replace')}"
        )

normalized_hashes: dict[bytes, bytes] = {}
if mode_arg == "normalized":
    spec = importlib.util.spec_from_file_location("stabilize_ci_versions", stabilizer_path)
    if spec is None or spec.loader is None:
        fail(f"unable to load stabilizer module: {stabilizer_path}")
    stabilizer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(stabilizer)

    ws_oid = by_path[b"crates/Cargo.toml"][1]
    ws_bytes = read_git_blobs([ws_oid])[ws_oid]
    try:
        patterns = stabilizer.resolve_workspace_member_patterns(ws_bytes)
    except ValueError as exc:
        fail(str(exc))

    member_manifest_paths: list[bytes] = []
    seen_members: set[bytes] = set()
    candidate_manifests = sorted(
        path.decode("utf-8")
        for path in by_path
        if path.startswith(b"crates/") and path.endswith(b"/Cargo.toml")
    )
    def match_member_pattern(rel_dir: str, pattern: str) -> bool:
        rel_parts = rel_dir.split("/")
        pat_parts = pattern.split("/")
        if len(rel_parts) != len(pat_parts):
            return False
        return all(
            fnmatchcase(part, pat) for part, pat in zip(rel_parts, pat_parts, strict=True)
        )

    for pattern in patterns:
        matched = False
        for rel_manifest in candidate_manifests:
            rel_dir = rel_manifest[len("crates/") : -len("/Cargo.toml")]
            if match_member_pattern(rel_dir, pattern):
                path_bytes = rel_manifest.encode("utf-8")
                if path_bytes in seen_members:
                    fail(f"duplicate workspace member manifest: {rel_manifest}")
                seen_members.add(path_bytes)
                member_manifest_paths.append(path_bytes)
                matched = True
        if not matched:
            fail(f"workspace member matched no Cargo.toml: {pattern}")

    oids_to_read = [by_path[p][1] for p in member_manifest_paths] + [
        by_path[b"crates/Cargo.lock"][1]
    ]
    blobs = read_git_blobs(oids_to_read)

    local_packages: set[str] = set()
    for path_bytes in member_manifest_paths:
        raw_manifest = blobs[by_path[path_bytes][1]]
        label = path_bytes.decode("utf-8")
        try:
            pkg_name = tomllib.loads(raw_manifest.decode("utf-8"))["package"]["name"]
            if pkg_name in local_packages:
                raise ValueError(f"duplicate workspace package name: {pkg_name}")
            local_packages.add(pkg_name)
            norm_manifest = stabilizer.normalize_cargo_toml_bytes(
                raw_manifest, label=label
            )
        except (KeyError, UnicodeDecodeError, ValueError, tomllib.TOMLDecodeError) as exc:
            fail(str(exc))
        normalized_hashes[path_bytes] = (
            hashlib.sha256(norm_manifest).hexdigest().encode("ascii")
        )

    raw_lock = blobs[by_path[b"crates/Cargo.lock"][1]]
    try:
        norm_lock = stabilizer.normalize_cargo_lock_bytes(
            raw_lock, local_packages=local_packages
        )
    except (UnicodeDecodeError, ValueError, tomllib.TOMLDecodeError) as exc:
        fail(str(exc))
    normalized_hashes[b"crates/Cargo.lock"] = (
        hashlib.sha256(norm_lock).hexdigest().encode("ascii")
    )

out = bytearray()
for record, mode, _obj_id, path in entries:
    norm_digest = normalized_hashes.get(path)
    if norm_digest is not None:
        out.extend(mode + b" normalized-sha256 " + norm_digest + b"\t" + path)
    else:
        out.extend(record)
    out.append(0)

sys.stdout.buffer.write(out)
PY
}

validate_workspace() {
  local crates_dir="${1}/crates"
  if ! (
    cd "$crates_dir"
    cargo metadata --locked --no-deps --format-version 1 >/dev/null
  ); then
    fail "Cargo cannot load the materialized workspace"
  fi
}

case "${1:-}" in
  inventory)
    repo_root="${2:-$(git -C "$SCRIPT_DIR" rev-parse --show-toplevel)}"
    emit_inventory raw "$repo_root" "${3:-HEAD}"
    ;;
  normalized-inventory)
    repo_root="${2:-$(git -C "$SCRIPT_DIR" rev-parse --show-toplevel)}"
    emit_inventory normalized "$repo_root" "${3:-HEAD}"
    ;;
  validate-workspace)
    validate_workspace "${2:-$SOURCE_ROOT}"
    ;;
  *)
    echo "usage: context.sh inventory|normalized-inventory [repo-root] [revision] | validate-workspace [source-root]" >&2
    exit 2
    ;;
esac
