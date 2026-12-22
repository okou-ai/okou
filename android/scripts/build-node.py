"""Build the shared viewer/host library with the pinned Rust workspace and Android NDK."""

import argparse
import os
from pathlib import Path
import platform
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[2]
CRATES = ROOT / "crates"
LIBRARY = "libokou_node_android.so"
TARGETS = {
    "arm64-v8a": "aarch64-linux-android",
    "armeabi-v7a": "armv7-linux-androideabi",
    "x86_64": "x86_64-linux-android",
    "x86": "i686-linux-android",
}


def build(ndk: Path, output: Path, abi: str):
    host = platform.system().lower() + "-x86_64"
    tools = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin"
    target = TARGETS[abi]
    subprocess.run(["rustup", "target", "add", target], cwd=CRATES, check=True)
    triple = target.replace("armv7-", "armv7a-")
    compiler = tools / (triple + "28-clang" + (".cmd" if os.name == "nt" else ""))
    if not compiler.is_file():
        raise SystemExit(f"Missing NDK compiler: {compiler}")
    suffix = target.replace("-", "_")
    env = os.environ.copy()
    env.update({
        f"CC_{suffix}": str(compiler),
        f"AR_{suffix}": str(tools / "llvm-ar"),
        f"CARGO_TARGET_{suffix.upper()}_LINKER": str(compiler),
    })
    target_dir = Path(env.get("CARGO_TARGET_DIR", CRATES / "target")).resolve()
    subprocess.run(
        ["cargo", "rustc", "--locked", "--release", "--target", target,
         "--target-dir", str(target_dir), "--lib", "-p", "okou-node-android", "--",
         "-C", "link-arg=-Wl,-z,max-page-size=16384"],
        cwd=CRATES, env=env, check=True,
    )
    library = target_dir / target / "release" / LIBRARY
    headers = subprocess.check_output(
        [tools / "llvm-readelf", "-lW", library], text=True,
    )
    alignments = [int(line.split()[-1], 16) for line in headers.splitlines()
                  if line.lstrip().startswith("LOAD ")]
    if not alignments or min(alignments) < 16384:
        raise SystemExit(f"{abi} library is not 16 KiB aligned")
    (output / abi).mkdir(parents=True, exist_ok=True)
    shutil.copyfile(library, output / abi / LIBRARY)
    print(f"{abi}: {library.stat().st_size} bytes")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ndk", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("abis", nargs="+", choices=TARGETS)
    args = parser.parse_args()
    for architecture in args.abis:
        build(args.ndk.resolve(), args.output, architecture)
