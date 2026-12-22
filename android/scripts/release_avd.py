"""CI-only Quick Boot transfer. The seed contains one clean AVD, never the SDK or host ADB keys.

Both jobs use the same private OKOU_AVD_ROOT under RUNNER_TEMP for absolute SDK/AVD
paths. The workflow supplies a short-lived presigned GET URL; R2 returns the
inputs fingerprint and Last-Modified headers with the snapshot. Requires Linux,
GNU tar, zstd and curl. A restore miss leaves no ready marker.
"""

from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
import hashlib
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time


AVD_NAME = "okou-release-smoke-api35"
IMAGE = "system-images;android-35;google_apis;x86_64"
PROFILE = "pixel_2"
GPU = "swiftshader_indirect"
GMD_IMAGE = "system-images;android-35;default;x86_64"
GMD_PROFILE = "Pixel 2"
GMD_AVD_NAME = "dev35_default_x86_64_Pixel_2"
MAX_BYTES = 4 * 1024**3
MAX_EXPANDED = 16 * 1024**3
DAY = 86400
MAX_CLOCK_SKEW = 300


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


def parse_last_modified(value):
    if not value:
        return None
    text = value.strip()
    if not text:
        return None
    try:
        modified = parsedate_to_datetime(text)
    except (TypeError, ValueError):
        return None
    if modified is None or modified.tzinfo is None:
        return None
    return modified.astimezone(timezone.utc)


def parse_response_headers(path):
    raw = path.read_text(encoding="latin-1")
    blocks = [block for block in re.split(r"\r?\n\r?\n", raw) if block.strip()]
    if not blocks:
        return {}
    headers = {}
    for line in blocks[-1].splitlines()[1:]:
        if ":" in line:
            name, value = line.split(":", 1)
            headers[name.strip().lower()] = value.strip()
    return headers


def _pack_directory(root, home, snapshot_pb, inputs, label):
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
    (root / "avd-inputs").write_text(f"{inputs}\n", encoding="ascii")
    print(f"{label} packed {archive.stat().st_size} bytes")


def _restore_directory(root, request_path, expected_inputs, home, label, *, ready_value):
    start = time.monotonic()
    if not request_path.is_file():
        print(f"{label} has no download URL")
        return
    archive = root / "avd.tar.zst"
    headers_path = root / "avd.headers"
    home.parent.mkdir(exist_ok=True)
    home.mkdir()
    try:
        # Keep the signed URL out of argv, logs and the Gradle environment.
        with request_path.open("rb") as config:
            result = subprocess.run(
                ["curl", "-q", "--silent", "--proto", "=https", "--config", "-",
                 "--max-filesize", str(MAX_BYTES), "--max-time", "150",
                 "--dump-header", headers_path, "--write-out", "%{http_code}",
                 "-o", archive],
                stdin=config, capture_output=True, text=True, timeout=160,
            )
        if result.returncode:
            raise subprocess.CalledProcessError(result.returncode, ["curl"])
        status = result.stdout.strip()
        if status == "404":
            print(f"{label} snapshot miss")
            return
        if status != "200":
            raise ValueError(f"unexpected HTTP status: {status}")
        downloaded = time.monotonic()
        if archive.stat().st_size > MAX_BYTES:
            raise ValueError("oversized snapshot")
        headers = parse_response_headers(headers_path)
        inputs = headers.get("x-amz-meta-inputs", "")
        modified = parse_last_modified(headers.get("last-modified"))
        if not re.fullmatch("[a-f0-9]{64}", inputs) or inputs != expected_inputs or modified is None:
            print(f"{label} is incompatible or expired")
            return
        age = (datetime.now(timezone.utc) - modified).total_seconds()
        if not -MAX_CLOCK_SKEW <= age < 14 * DAY:
            print(f"{label} is incompatible or expired")
            return
        subprocess.run(
            ["tar", "--zstd", "--no-same-owner", "-xf", archive, "-C", home],
            check=True, timeout=90,
        )
        marker = ready_value(home)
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
        headers_path.unlink(missing_ok=True)
        if not (root / "ready").is_file():
            shutil.rmtree(home)


def pack(home):
    """Only the dedicated producer calls this, after the emulator exits."""
    root = home.parent
    snapshot_pb = home / f"{home.name}.avd/snapshots/default_boot/snapshot.pb"
    _pack_directory(root, home, snapshot_pb, fingerprint(root), "Release AVD")


def restore(root):
    _restore_directory(
        root, root.parent / "avd-url", fingerprint(root),
        device_home(root, AVD_NAME), "Release AVD",
        ready_value=lambda _home: AVD_NAME,
    )


def pack_gmd(root, sdk_runtime, *, versions_toml=None):
    """Only the dedicated clean GMD producer calls this, after pixel2Api35Setup exits."""
    home = gmd_home(root)
    if _gmd_snapshot_marker(home) is None:
        raise ValueError("incomplete Quick Boot snapshot")
    snapshot_pb = gmd_snapshot(home)
    inputs = gmd_fingerprint(root, sdk_runtime, sdk_runtime, versions_toml=versions_toml)
    _pack_directory(root, home, snapshot_pb, inputs, "Instrumentation AVD")


def restore_gmd(root, sdk_runtime, sdk_packages, *, versions_toml=None):
    inputs = gmd_fingerprint(root, sdk_runtime, sdk_packages, versions_toml=versions_toml)
    _restore_directory(
        root, root.parent / "gmd-avd-url", inputs,
        gmd_home(root), "Instrumentation AVD",
        ready_value=_gmd_snapshot_marker,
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
