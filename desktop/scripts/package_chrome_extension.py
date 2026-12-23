"""Stage the Desktop browser extension and register its Native Messaging origin."""

import plistlib
import subprocess
import sys
from pathlib import Path

BUILDER = Path(__file__).resolve().parents[2] / "turbo/apps/desktop-browser-extension/scripts/build.py"
DIRECTORY = Path("Contents/Resources/ChromeExtension")


def run_builder(app: Path, development: bool, mode: str) -> str:
    command = [sys.executable, str(BUILDER), mode, str(app / DIRECTORY)]
    if development:
        command.append("--development")
    return subprocess.check_output(command, text=True).strip()


def stage_chrome_extension(app: Path, development: bool) -> None:
    extension_id = run_builder(app, development, "--unpacked")
    plist = app / "Contents/Info.plist"
    info = plistlib.loads(plist.read_bytes())
    info["OkouChromeExtensionID"] = extension_id
    plist.write_bytes(plistlib.dumps(info))


def verify_chrome_extension(app: Path, development: bool, registered_id: str) -> None:
    if run_builder(app, development, "--verify") != registered_id:
        raise ValueError("Bundled Chrome extension does not match the Desktop origin")
