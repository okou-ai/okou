"""Prepare both native agent helpers for a trusted release, or stage them in a Mac app.

Run from the repository root with one Rust target triple. CI supplies
RUNNER_TEMP and GITHUB_ENV. Local builds can point OKOU_AGENT_TOOLS at
an already prepared directory instead.
"""
import hashlib
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path

KANTUTANI = "da22bd754290410849bbcb25ae4c2d0b5903e17b"
CORE = "0.1.23"
DIGESTS = {
    "linux-x86_64": "c2779a183d8dae5183e08a3492b7fcb24e95d5da26386428365a884a9c02066d",
    "linux-aarch64": "7ea2d4a3ed1d5b8b93331f72666aabf6e219dc73c1791a84ab4ff4a6ef93483d",
    "macos-aarch64": "42627cb9328d181b80aaa82f64e4f404fd7df12f9f8c723269d7208d5ea76d09",
    "macos-x86_64": "e0fb56a1ed6209bfff082ad78344e2b5847fbe3122db55df355d5bbb4c2a8e33",
}
BINARIES = ("herdr-core", "kantutani")
NOTICES = ("LICENSE", "THIRD-PARTY-NOTICES", "kantutani-LICENSE")


def stage_agent_tools(app):
    folder = os.environ.get("OKOU_AGENT_TOOLS")
    if not folder:
        return
    helpers = app / "Contents/Helpers"
    notices = app / "Contents/Resources/AgentTools"
    notices.mkdir(parents=True, exist_ok=True)
    for name in BINARIES:
        shutil.copyfile(Path(folder) / name, helpers / name)
        (helpers / name).chmod(0o755)
    for name in NOTICES:
        shutil.copyfile(Path(folder) / name, notices / name)


def prepare(target, output):
    arch, _, system, *_ = target.split("-")
    platform = f"{'macos' if system == 'darwin' else system}-{arch}"
    expected = DIGESTS[platform]
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        repo = work / "kantutani"
        subprocess.run(["git", "init", "--quiet", repo], check=True, timeout=30)
        subprocess.run(
            ["git", "fetch", "--no-tags", "--depth=1",
             "https://github.com/okou-ai/kantutani.git", KANTUTANI],
            cwd=repo, check=True, timeout=90,
        )
        subprocess.run(
            ["git", "checkout", "--quiet", "--detach", KANTUTANI],
            cwd=repo, check=True, timeout=30,
        )
        # Stay at the Okou root so rustup selects the toolchain that owns the target.
        subprocess.run(
            ["cargo", "build", "--manifest-path", repo / "Cargo.toml",
             "--locked", "--release", "--target", target],
            check=True, timeout=600,
            env={k: os.environ[k] for k in ("PATH", "HOME", "CARGO_HOME", "RUSTUP_HOME",
                 "MACOSX_DEPLOYMENT_TARGET", "SDKROOT") if k in os.environ},
        )
        core = work / "core.tar.gz"
        subprocess.run(
            ["curl", "-fsSL", f"https://releases.herdr.dev/core/{CORE}/herdr-core-{platform}.tar.gz",
             "-o", core], check=True, timeout=90,
        )
        if hashlib.sha256(core.read_bytes()).hexdigest() != expected:
            raise ValueError(f"Unexpected Herdr Core checksum for {platform}")
        with tarfile.open(core) as archive:
            for name in ("herdr-core", "LICENSE", "THIRD-PARTY-NOTICES"):
                archive.extract(name, output, filter="data")
        shutil.copy2(repo / "target" / target / "release/kantutani", output / "kantutani")
        shutil.copyfile(repo / "LICENSE", output / "kantutani-LICENSE")


if __name__ == "__main__":
    directory = Path(tempfile.mkdtemp(dir=os.environ["RUNNER_TEMP"]))
    prepare(sys.argv[1], directory)
    with open(os.environ["GITHUB_ENV"], "a") as env:
        print(f"OKOU_AGENT_TOOLS={directory}", file=env)
