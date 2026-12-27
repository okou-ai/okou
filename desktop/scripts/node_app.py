"""Package the standalone macOS service with the same helpers as Desktop."""
import argparse
import plistlib
import shutil
import tempfile
import tomllib
import uuid
from pathlib import Path

from agent_tools import stage_agent_tools
from build import REPO_ROOT, build_screen, notarize, run, stage_agent_desktop


def package(target, archive, identity):
    arch = target.split("-")[0]
    binary = REPO_ROOT / "crates/target" / target / "release/okou-node"
    manifest = REPO_ROOT / "crates/okou-node/Cargo.toml"
    version = tomllib.loads(manifest.read_text())["package"]["version"]
    with tempfile.TemporaryDirectory() as temp:
        app = Path(temp) / "Okou Node.app"
        contents = app / "Contents"
        (contents / "MacOS").mkdir(parents=True)
        shutil.copy2(binary, contents / "MacOS/okou-node")
        info = {
            "CFBundleName": "Okou Node",
            "CFBundleIdentifier": "ai.okou.node",
            "CFBundleExecutable": "okou-node",
            "CFBundlePackageType": "APPL",
            "CFBundleVersion": version,
            "CFBundleShortVersionString": version,
            "LSMinimumSystemVersion": "14.0",
            "LSUIElement": True,
            "NSAccessibilityUsageDescription": "Control desktop applications for authorized sessions.",
            "NSScreenCaptureUsageDescription": "Share the logged-in desktop with authorized sessions.",
        }
        # An ad hoc signature is tied to one build. Never let a preview
        # occupy the release app's privacy grants or another preview's.
        if identity == "-":
            info["CFBundleIdentifier"] = f"ai.okou.node.preview.{uuid.uuid4().hex}"
            info["CFBundleDisplayName"] = "Okou Node Preview"
        (contents / "Info.plist").write_bytes(plistlib.dumps(info))
        stage_agent_desktop(app, arch)
        stage_agent_tools(app)
        build_screen(app, "arm64" if arch == "aarch64" else arch)
        signing = ["codesign", "--force", "--sign", identity, "--options", "runtime"]
        if identity != "-":
            signing.append("--timestamp")
        for helper in sorted((contents / "Helpers").iterdir()):
            run(*signing, helper)
        run(*signing, app)
        run("codesign", "--verify", "--deep", "--strict", app)
        zip_app = ["ditto", "-c", "-k", "--keepParent", app]
        if identity != "-":
            submission = Path(temp) / "submission.zip"
            run(*zip_app, submission)
            notarize(submission, None)
            run("xcrun", "stapler", "staple", app)
            run("xcrun", "stapler", "validate", app)
        run(*zip_app, archive)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("target", choices=["aarch64-apple-darwin", "x86_64-apple-darwin"])
    parser.add_argument("archive", type=Path)
    parser.add_argument("--sign", required=True)
    args = parser.parse_args()
    package(args.target, args.archive, args.sign)
