"""Package the unpacked extension with a stable origin for each Desktop app."""

import base64
import hashlib
import json
import plistlib
import shutil
from pathlib import Path

SOURCE = Path(__file__).resolve().parents[1] / "ChromeExtension"
ASSETS = (
    "worker.js", "driver.js", "activity.js", "popup.html", "popup.js", "icon.png",
    "actions.js", "catalog.js", "pages.js", "files.js", "common.js",
    "panel.html", "panel.css", "panel.js", "offscreen.html", "offscreen.js",
)
DIRECTORY = Path("Contents/Resources/ChromeExtension")


def extension_id(key: str) -> str:
    # Chrome derives the ID from the public SubjectPublicKeyInfo in the manifest.
    digits = hashlib.sha256(base64.b64decode(key, validate=True)).hexdigest()[:32]
    return digits.translate(str.maketrans("0123456789abcdef", "abcdefghijklmnop"))


def public_key(development: bool) -> str:
    filename = "chrome-development.pub" if development else "chrome-production.pub"
    lines = Path(__file__).with_name(filename).read_text().splitlines()
    if (
        lines[0] != "-----BEGIN PUBLIC KEY-----"
        or lines[-1] != "-----END PUBLIC KEY-----"
    ):
        raise ValueError(f"Expected a Chrome extension public key in {filename}")
    return "".join(lines[1:-1])


def stage_chrome_extension(app: Path, development: bool) -> None:
    directory = app / DIRECTORY
    directory.mkdir(parents=True)
    for name in ASSETS:
        shutil.copyfile(SOURCE / name, directory / name)
    manifest = json.loads((SOURCE / "manifest.json").read_text())
    manifest["key"] = public_key(development)
    if development:
        manifest["name"] += " (Dev)"
    (directory / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")

    plist = app / "Contents/Info.plist"
    info = plistlib.loads(plist.read_bytes())
    info["OkouChromeExtensionID"] = extension_id(manifest["key"])
    plist.write_bytes(plistlib.dumps(info))


def verify_chrome_extension(app: Path, development: bool, registered_id: str) -> None:
    directory = app / DIRECTORY
    manifest = json.loads((directory / "manifest.json").read_text())
    if (
        manifest["key"] != public_key(development)
        or extension_id(manifest["key"]) != registered_id
    ):
        raise ValueError("Bundled Chrome extension does not match the Desktop origin")
    for name in ASSETS:
        path = directory / name
        if not path.is_file() or path.is_symlink() or not path.stat().st_size:
            raise ValueError(f"Invalid bundled Chrome extension asset: {name}")
