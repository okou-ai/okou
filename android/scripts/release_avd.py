"""CI-only Quick Boot transfer. The seed contains one clean AVD, never the SDK or host ADB keys.

Both jobs use the same private OKOU_AVD_ROOT under RUNNER_TEMP for absolute SDK/AVD
paths. The workflow supplies an independently trusted receipt and a short-lived GET.
Requires Linux, GNU tar, zstd and curl. A restore miss leaves no ready marker.
"""

import hashlib
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time


IMAGE = "system-images;android-35;google_apis;x86_64"
PROFILE = "pixel_2"
GPU = "swiftshader_indirect"
GMD_IMAGE = "system-images;android-35;default;x86_64"
GMD_PROFILE = "Pixel 2"
GMD_AVD_NAME = "dev35_default_x86_64_Pixel_2"
MAX_BYTES = 4 * 1024**3
MAX_EXPANDED = 16 * 1024**3
DAY = 86400


def terminate(signum, _frame):
    # timeout --foreground signals only Python. Unwind subprocess.run and
    # cleanup handlers so the child exits before the cold path can proceed.
    raise SystemExit(128 + signum)


def device_home(root, name):
    # Only a disposable device below this job's root may be removed on failure.
    if not re.fullmatch("okou-release-smoke-[a-z0-9_]+", name):
        raise ValueError("invalid AVD name")
    return root / name


def gmd_home(root):
    return root / "avd" / "gradle-managed"


def gmd_snapshot(home):
    return home / f"{GMD_AVD_NAME}.avd/snapshots/default_boot/snapshot.pb"


def _gmd_snapshot_marker(home):
    # Quick Boot rewrites the load count in snapshot.pb even on a warm hit.
    # It opens ram.bin read-only on load and writes it on every snapshot save.
    snapshot = gmd_snapshot(home)
    ram = snapshot.with_name("ram.bin")
    if not snapshot.is_file() or not snapshot.stat().st_size or not ram.is_file():
        return None
    info = ram.stat()
    if not info.st_size:
        return None
    return f"{info.st_ino}:{info.st_size}:{info.st_mtime_ns}"


def gmd_agp_version(versions_toml=None):
    catalog = Path(versions_toml) if versions_toml else Path(__file__).resolve().parents[1] / "gradle/libs.versions.toml"
    match = re.search(r'(?m)^agp\s*=\s*"([^"]+)"\s*$', catalog.read_text(encoding="utf-8"))
    if not match:
        raise ValueError(f"missing agp version in {catalog}")
    return match.group(1)


def _package_fingerprint(seed, sdk_packages, image):
    key = hashlib.sha256(seed.encode())
    for package in (sdk_packages / "emulator", sdk_packages.joinpath(*image.split(";"))):
        key.update((package / "source.properties").read_bytes())
    return key.hexdigest()


def fingerprint(root):
    return _package_fingerprint(f"{root}:{IMAGE}:{PROFILE}:{GPU}", root / "sdk", IMAGE)


def gmd_fingerprint(root, sdk_runtime, sdk_packages, *, versions_toml=None):
    agp = gmd_agp_version(versions_toml)
    seed = f"{Path(sdk_runtime)}:{Path(root)}:{GMD_IMAGE}:{GMD_PROFILE}:{GPU}:{agp}"
    return _package_fingerprint(seed, Path(sdk_packages), GMD_IMAGE)


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def _pack_directory(root, home, snapshot_pb, receipt_path, inputs, name, label):
    if not snapshot_pb.stat().st_size:
        raise ValueError("missing Quick Boot metadata")
    size = 0
    for entry in home.rglob("*"):
        if entry.is_symlink() or not (entry.is_dir() or entry.is_file()):
            raise ValueError(f"unexpected AVD file type: {entry.name}")
        size += entry.stat().st_size
    if size > MAX_EXPANDED:
        raise ValueError("oversized AVD")
    # The userdata partition is sparse. Preserve holes across runners.
    archive = root / "avd.tar.zst"
    subprocess.run(
        ["tar", "--sparse", "--hard-dereference", "-I", "zstd -1", "--exclude=*.lock",
         "-cf", archive, "-C", home, "."], check=True, timeout=180,
    )
    if archive.stat().st_size > MAX_BYTES:
        raise ValueError("oversized snapshot")
    receipt = f"{digest(archive)} {inputs} {int(time.time())} {name}\n"
    receipt_path.write_text(receipt, encoding="ascii")
    print(f"{label} packed {archive.stat().st_size} bytes")


def _restore_directory(root, receipt_path, request_path, expected_inputs, resolve_home, label, *,
                       ready_value=None):
    start = time.monotonic()
    if not request_path.is_file():
        print(f"{label} has no trusted download")
        return
    expected, inputs, created, name = receipt_path.read_text(encoding="ascii").split()
    age = time.time() - int(created)
    if (not re.fullmatch("[a-f0-9]{64}", expected) or inputs != expected_inputs
            or not 0 <= age < 14 * DAY):
        print(f"{label} is incompatible or expired")
        return
    archive = root / "avd.tar.zst"
    home = resolve_home(name)
    home.parent.mkdir(exist_ok=True)
    home.mkdir()
    try:
        # Keep the signed URL out of argv, logs and the Gradle environment.
        with request_path.open("rb") as config:
            subprocess.run(
                ["curl", "-q", "--silent", "--fail", "--proto", "=https", "--config", "-",
                 "--max-filesize", str(MAX_BYTES), "--max-time", "150", "-o", archive],
                stdin=config, check=True, timeout=160,
            )
        downloaded = time.monotonic()
        if archive.stat().st_size > MAX_BYTES or digest(archive) != expected:
            raise ValueError("bad AVD digest")
        # Only extract the exact bytes checked and packed by the main producer.
        subprocess.run(
            ["tar", "--zstd", "--no-same-owner", "-xf", archive, "-C", home],
            check=True, timeout=90,
        )
        marker = ready_value(home) if ready_value else name
        if marker is None:
            raise ValueError("incomplete Quick Boot snapshot")
        print(f"{label} restored {archive.stat().st_size} bytes in {time.monotonic() - start:.1f}s "
              f"(download {downloaded - start:.1f}s)")
        if age >= 7 * DAY:
            (root / "refresh").touch()
        # A timeout or disk error must never expose a partial name to callers.
        staged = root / "ready.tmp"
        staged.write_text(marker, encoding="ascii")
        staged.rename(root / "ready")
    finally:
        archive.unlink(missing_ok=True)
        if not (root / "ready").is_file():
            shutil.rmtree(home)


def pack(home):
    """Only the dedicated producer calls this, after the emulator exits."""
    root = home.parent
    snapshot_pb = home / f"{home.name}.avd/snapshots/default_boot/snapshot.pb"
    _pack_directory(
        root, home, snapshot_pb, root.parent / "avd-receipt",
        fingerprint(root), home.name, "Release AVD",
    )


def restore(root):
    _restore_directory(
        root, root.parent / "avd-receipt", root.parent / "avd-url",
        fingerprint(root), lambda name: device_home(root, name), "Release AVD",
    )


def pack_gmd(root, sdk_runtime, *, versions_toml=None):
    """Only the dedicated clean GMD producer calls this, after pixel2Api35Setup exits."""
    home = gmd_home(root)
    if _gmd_snapshot_marker(home) is None:
        raise ValueError("incomplete Quick Boot snapshot")
    snapshot_pb = gmd_snapshot(home)
    inputs = gmd_fingerprint(root, sdk_runtime, sdk_runtime, versions_toml=versions_toml)
    _pack_directory(
        root, home, snapshot_pb, root.parent / "gmd-avd-receipt",
        inputs, GMD_AVD_NAME, "Instrumentation AVD",
    )


def restore_gmd(root, sdk_runtime, sdk_packages, *, versions_toml=None):
    inputs = gmd_fingerprint(root, sdk_runtime, sdk_packages, versions_toml=versions_toml)

    def resolve_home(name):
        if name != GMD_AVD_NAME:
            raise ValueError("invalid GMD AVD name")
        return gmd_home(root)

    _restore_directory(
        root, root.parent / "gmd-avd-receipt", root.parent / "gmd-avd-url",
        inputs, resolve_home, "Instrumentation AVD", ready_value=_gmd_snapshot_marker,
    )


def check_gmd_refresh(root, output_path=None):
    ready = root / "ready"
    marker = _gmd_snapshot_marker(gmd_home(root))
    if marker is None:
        print("::warning::Instrumentation AVD snapshot missing or incomplete")
        needs_refresh = True
    elif not ready.is_file():
        print("Instrumentation AVD snapshot miss")
        needs_refresh = True
    elif (root / "refresh").exists():
        print("Instrumentation AVD snapshot age refresh")
        needs_refresh = True
    elif marker != ready.read_text(encoding="ascii").strip():
        print("Instrumentation AVD snapshot regenerated")
        needs_refresh = True
    else:
        print("Instrumentation AVD snapshot hit")
        needs_refresh = False
    if needs_refresh and output_path is not None:
        with Path(output_path).open("a", encoding="ascii") as output:
            print("refresh-avd=true", file=output)
    return needs_refresh


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    args = sys.argv[1:]
    if not args:
        try:
            restore(Path(os.environ["OKOU_AVD_ROOT"]))
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            print(f"::warning::Release AVD restore skipped ({type(error).__name__})")
    elif args == ["--restore-gmd"]:
        try:
            root = Path(os.environ["OKOU_AVD_ROOT"])
            restore_gmd(root, Path(os.environ["ANDROID_HOME"]), root / "sdk")
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            print(f"::warning::Instrumentation AVD restore skipped ({type(error).__name__})")
    elif args == ["--pack-gmd"]:
        pack_gmd(Path(os.environ["OKOU_AVD_ROOT"]), Path(os.environ["ANDROID_HOME"]))
    elif args == ["--check-gmd-refresh"]:
        out = os.environ.get("GITHUB_OUTPUT")
        check_gmd_refresh(Path(os.environ["OKOU_AVD_ROOT"]), Path(out) if out else None)
    else:
        raise SystemExit(
            "Usage: release_avd.py [--restore-gmd | --pack-gmd | --check-gmd-refresh]"
        )
