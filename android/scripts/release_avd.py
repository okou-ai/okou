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
import time


IMAGE = "system-images;android-35;google_apis;x86_64"
PROFILE = "pixel_2"
GPU = "swiftshader_indirect"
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


def fingerprint(root):
    sdk = root / "sdk"
    key = hashlib.sha256(f"{root}:{IMAGE}:{PROFILE}:{GPU}".encode())
    for package in (sdk / "emulator", sdk.joinpath(*IMAGE.split(";"))):
        key.update((package / "source.properties").read_bytes())
    return key.hexdigest()


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def pack(home):
    """Only the dedicated producer calls this, after the emulator exits."""
    root = home.parent
    snapshot = home / f"{home.name}.avd/snapshots/default_boot"
    if not (snapshot / "snapshot.pb").stat().st_size:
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
    receipt = f"{digest(archive)} {fingerprint(root)} {int(time.time())} {home.name}\n"
    (root.parent / "avd-receipt").write_text(receipt, encoding="ascii")
    print(f"Release AVD packed {archive.stat().st_size} bytes")


def restore(root):
    start = time.monotonic()
    receipt = root.parent / "avd-receipt"
    request = root.parent / "avd-url"
    if not request.is_file():
        print("Release AVD has no trusted download")
        return
    expected, inputs, created, name = receipt.read_text(encoding="ascii").split()
    age = time.time() - int(created)
    if (not re.fullmatch("[a-f0-9]{64}", expected) or inputs != fingerprint(root)
            or not 0 <= age < 14 * DAY):
        print("Release AVD is incompatible or expired")
        return
    archive = root / "avd.tar.zst"
    home = device_home(root, name)
    home.mkdir()
    try:
        # Keep the signed URL out of argv, logs and the Gradle environment.
        with request.open("rb") as config:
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
        print(f"Release AVD restored {archive.stat().st_size} bytes in {time.monotonic() - start:.1f}s "
              f"(download {downloaded - start:.1f}s)")
        if age >= 7 * DAY:
            (root / "refresh").touch()
        # A timeout or disk error must never expose a partial name to smoke.
        staged = root / "ready.tmp"
        staged.write_text(name, encoding="ascii")
        staged.rename(root / "ready")
    finally:
        archive.unlink(missing_ok=True)
        if not (root / "ready").is_file():
            shutil.rmtree(home)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    try:
        restore(Path(os.environ["OKOU_AVD_ROOT"]))
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"::warning::Release AVD restore skipped ({type(error).__name__})")
