"""Build the unpacked Desktop extension and the Desktop and Web Store archives."""

import argparse
import base64
import hashlib
import json
import re
from pathlib import Path
from zipfile import ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parents[1]
ASSETS = (
    "worker.js", "driver.js", "enter.js", "agent-browser.js", "activity.js", "popup.html", "popup.js", "icon.png",
    "actions.js", "catalog.js", "pages.js", "files.js", "common.js",
    "panel.html", "panel.css", "panel.js", "offscreen.html", "offscreen.js",
)


def extension_id(key: str) -> str:
    # Chrome derives the ID from the public SubjectPublicKeyInfo in the manifest.
    digits = hashlib.sha256(base64.b64decode(key, validate=True)).hexdigest()[:32]
    return digits.translate(str.maketrans("0123456789abcdef", "abcdefghijklmnop"))


def public_key(development: bool) -> str:
    filename = "chrome-development.pub" if development else "chrome-production.pub"
    lines = (ROOT / "keys" / filename).read_text().splitlines()
    if (
        lines[0] != "-----BEGIN PUBLIC KEY-----"
        or lines[-1] != "-----END PUBLIC KEY-----"
    ):
        raise ValueError(f"Expected a Chrome extension public key in {filename}")
    return "".join(lines[1:-1])


def extension_files(development: bool) -> tuple[str, str, dict[str, bytes]]:
    version = json.loads((ROOT / "package.json").read_text())["version"]
    manifest = json.loads((ROOT / "manifest.json").read_text())
    if manifest["version"] != version:
        raise ValueError("package.json and manifest.json versions must match")
    if not re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}", version):
        raise ValueError(f"Expected a numeric X.Y.Z version, got {version}")
    parts = [int(part) for part in version.split(".")]
    if not any(parts) or max(parts) > 65535:
        raise ValueError(f"Invalid Chrome extension version: {version}")

    manifest["key"] = public_key(development)
    if development:
        manifest["name"] += " (Dev)"
    files = {"manifest.json": (json.dumps(manifest, indent=2) + "\n").encode()}
    for name in ASSETS:
        path = ROOT / "src" / name
        if not path.is_file() or path.is_symlink() or not path.stat().st_size:
            raise ValueError(f"Invalid extension asset: {name}")
        files[name] = path.read_bytes()
    return version, extension_id(manifest["key"]), files


def write_archive(path: Path, files: dict[str, bytes], *, web_store: bool) -> None:
    with ZipFile(path, "w") as output:
        for name in sorted(files):
            # Fixed timestamps keep reruns byte-identical across checkouts.
            entry = ZipInfo(name)
            data = files[name]
            if web_store:
                entry.external_attr = 0o100644 << 16
                if name == "manifest.json":
                    # Google signs the item and rejects the unpacked build's key.
                    manifest = json.loads(data)
                    del manifest["key"]
                    data = (json.dumps(manifest, indent=2) + "\n").encode()
            output.writestr(entry, data)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--unpacked", type=Path, help="Stage only the unpacked directory")
    mode.add_argument("--verify", type=Path, help="Verify an existing unpacked directory")
    parser.add_argument("--development", action="store_true", help="Use the Okou Dev origin")
    args = parser.parse_args()
    if args.development and not (args.unpacked or args.verify):
        parser.error("Development builds require --unpacked or --verify")

    version, origin, files = extension_files(args.development)
    dist = ROOT / "dist"
    directory = args.verify or args.unpacked or dist / "unpacked"
    if not args.verify:
        directory.mkdir(parents=True, exist_ok=True)
    if directory.is_symlink() or any(path.name not in files for path in directory.iterdir()):
        raise ValueError("Unexpected unpacked extension directory or contents")
    for name, data in files.items():
        path = directory / name
        if path.is_symlink():
            raise ValueError(f"Unexpected link in unpacked extension: {name}")
        if not args.verify:
            path.write_bytes(data)
        elif path.read_bytes() != data:
            raise ValueError(f"Invalid unpacked extension asset: {name}")

    if not (args.unpacked or args.verify):
        write_archive(dist / f"desktop-browser-extension-{version}.zip", files, web_store=False)
        write_archive(dist / f"okou-chrome-webstore-{version}.zip", files, web_store=True)
    print(origin)


if __name__ == "__main__":
    main()
