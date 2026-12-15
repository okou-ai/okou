#!/usr/bin/env python3
"""Build the native app; release promotion signs the identical CI artifact."""

import argparse
import hashlib
import json
import os
import plistlib
import re
import shutil
import stat
import subprocess
import tarfile
import tempfile
from pathlib import Path

from debug_symbols import verify_symbols

ROOT = Path(__file__).resolve().parents[1]
REPO_ROOT = ROOT.parent
AGENT_DESKTOP_VERSION = "1.4.0"
AGENT_DESKTOP_ARCHIVE = f"agent-desktop-v{AGENT_DESKTOP_VERSION}-aarch64-apple-darwin.tar.gz"
AGENT_DESKTOP_URL = (
    "https://github.com/vercel-labs/agent-desktop/releases/download/"
    f"v{AGENT_DESKTOP_VERSION}/{AGENT_DESKTOP_ARCHIVE}"
)
AGENT_DESKTOP_SHA256 = (
    "39f611c44c6e1b3619356bc081f535030b3e096df7e8a39994eb9667417a6fb2"
)
AGENT_DESKTOP_BINARIES = ("agent-desktop", "agent-desktop-macos-helper")
RIPGREP_VERSION = "14.1.1"
RIPGREP_ARCHIVE = f"ripgrep-{RIPGREP_VERSION}-aarch64-apple-darwin.tar.gz"
RIPGREP_URL = (
    "https://github.com/BurntSushi/ripgrep/releases/download/"
    f"{RIPGREP_VERSION}/{RIPGREP_ARCHIVE}"
)
RIPGREP_SHA256 = (
    "24ad76777745fbff131c8fbc466742b011f925bfa4fffa2ded6def23b5b937be"
)
BUNDLED_HELPER_BINARIES = (*AGENT_DESKTOP_BINARIES, "rg", "okou-node", "okou-screen")


def run(*args, **kwargs):
    subprocess.run([str(arg) for arg in args], check=True, **kwargs)


def verify_sha256(path, expected):
    with path.open("rb") as file:
        actual = hashlib.file_digest(file, "sha256").hexdigest()
    if actual != expected:
        raise ValueError(
            f"SHA-256 mismatch for {path}: expected {expected}, got {actual}"
        )


def resolve_agent_desktop_archive():
    override = os.environ.get("OKOU_AGENT_DESKTOP_ARCHIVE")
    if override:
        archive = Path(override)
        verify_sha256(archive, AGENT_DESKTOP_SHA256)
        return archive
    cache_dir = ROOT / ".cache"
    cache_dir.mkdir(parents=True, exist_ok=True)
    archive = cache_dir / AGENT_DESKTOP_ARCHIVE
    if archive.is_file():
        try:
            verify_sha256(archive, AGENT_DESKTOP_SHA256)
            return archive
        except ValueError:
            archive.unlink()
    temp = cache_dir / f"{AGENT_DESKTOP_ARCHIVE}.tmp.{os.getpid()}"
    try:
        run(
            "curl",
            "-fsSL",
            "--retry",
            "3",
            "--max-time",
            "120",
            "-A",
            "okou-desktop-build",
            "-o",
            temp,
            AGENT_DESKTOP_URL,
        )
        verify_sha256(temp, AGENT_DESKTOP_SHA256)
        temp.replace(archive)
    finally:
        temp.unlink(missing_ok=True)
    return archive


def stage_agent_desktop(app):
    archive_path = resolve_agent_desktop_archive()
    helpers_dir = app / "Contents/Helpers"
    helpers_dir.mkdir(parents=True, exist_ok=True)
    run("chmod", "755", helpers_dir)
    extracted = set()
    with tarfile.open(archive_path, "r:gz") as archive:
        for member in archive.getmembers():
            name = Path(member.name).name
            if member.name != name or name not in AGENT_DESKTOP_BINARIES:
                raise ValueError(f"Unexpected entry in {archive_path.name}: {member.name}")
            if not member.isfile():
                raise ValueError(f"Expected regular file in {archive_path.name}: {member.name}")
            source = archive.extractfile(member)
            if source is None:
                raise ValueError(f"Unable to read {member.name} from {archive_path.name}")
            destination = helpers_dir / name
            destination.unlink(missing_ok=True)
            with source, destination.open("wb") as target:
                shutil.copyfileobj(source, target)
            run("chmod", "755", destination)
            extracted.add(name)
    missing = set(AGENT_DESKTOP_BINARIES) - extracted
    if missing:
        raise ValueError(f"Missing binaries in {archive_path.name}: {sorted(missing)}")


def resolve_ripgrep_archive():
    override = os.environ.get("OKOU_RIPGREP_ARCHIVE")
    if override:
        archive = Path(override)
        verify_sha256(archive, RIPGREP_SHA256)
        return archive
    cache_dir = ROOT / ".cache"
    cache_dir.mkdir(parents=True, exist_ok=True)
    archive = cache_dir / RIPGREP_ARCHIVE
    if archive.is_file():
        try:
            verify_sha256(archive, RIPGREP_SHA256)
            return archive
        except ValueError:
            archive.unlink()
    temp = cache_dir / f"{RIPGREP_ARCHIVE}.tmp.{os.getpid()}"
    try:
        run(
            "curl",
            "-fsSL",
            "--retry",
            "3",
            "--max-time",
            "120",
            "-A",
            "okou-desktop-build",
            "-o",
            temp,
            RIPGREP_URL,
        )
        verify_sha256(temp, RIPGREP_SHA256)
        temp.replace(archive)
    finally:
        temp.unlink(missing_ok=True)
    return archive


def stage_ripgrep(app):
    archive_path = resolve_ripgrep_archive()
    helpers_dir = app / "Contents/Helpers"
    helpers_dir.mkdir(parents=True, exist_ok=True)
    run("chmod", "755", helpers_dir)
    expected_member = f"ripgrep-{RIPGREP_VERSION}-aarch64-apple-darwin/rg"
    extracted = False
    with tarfile.open(archive_path, "r:gz") as archive:
        for member in archive.getmembers():
            if member.name != expected_member:
                continue
            if not member.isfile():
                raise ValueError(f"Expected regular file in {archive_path.name}: {member.name}")
            source = archive.extractfile(member)
            if source is None:
                raise ValueError(f"Unable to read {member.name} from {archive_path.name}")
            destination = helpers_dir / "rg"
            destination.unlink(missing_ok=True)
            with source, destination.open("wb") as target:
                shutil.copyfileobj(source, target)
            run("chmod", "755", destination)
            extracted = True
            break
    if not extracted:
        raise ValueError(f"Missing binary {expected_member} in {archive_path.name}")


def resolve_okou_node_binary():
    override = os.environ.get("OKOU_NODE_BINARY")
    if override:
        binary = Path(override)
        if not binary.is_file():
            raise ValueError(f"OKOU_NODE_BINARY does not exist: {binary}")
        return binary
    env = os.environ.copy()
    env.setdefault("MACOSX_DEPLOYMENT_TARGET", "14.0")
    run(
        "cargo",
        "build",
        "--release",
        "--locked",
        "--manifest-path",
        REPO_ROOT / "crates/Cargo.toml",
        "--target",
        "aarch64-apple-darwin",
        "-p",
        "okou-node",
        env=env,
    )
    binary = REPO_ROOT / "crates/target/aarch64-apple-darwin/release/okou-node"
    if not binary.is_file():
        raise ValueError(f"Built okou-node binary is missing: {binary}")
    return binary


def stage_okou_node(app):
    binary = resolve_okou_node_binary()
    helpers_dir = app / "Contents/Helpers"
    helpers_dir.mkdir(parents=True, exist_ok=True)
    run("chmod", "755", helpers_dir)
    destination = helpers_dir / "okou-node"
    destination.unlink(missing_ok=True)
    shutil.copyfile(binary, destination)
    run("chmod", "755", destination)


ELECTRON_VERSION = "45.7.0"
ELECTRON_ARCHIVE = f"electron-v{ELECTRON_VERSION}-darwin-arm64.zip"
ELECTRON_SHA256 = "6ccded869a1211225ae94258a0988429fe02aedbdafd979e09fb91c9445a01b3"
CHAT_APP = "Contents/Helpers/Okou Chat.app"


def stage_chat(app, identifier):
    cache = ROOT / ".cache"
    cache.mkdir(exist_ok=True)
    archive = cache / ELECTRON_ARCHIVE
    if not archive.exists():
        url = (
            "https://github.com/electron/electron/releases/download/"
            f"v{ELECTRON_VERSION}/{ELECTRON_ARCHIVE}"
        )
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            download = Path(tmp) / ELECTRON_ARCHIVE
            run("curl", "-fsSL", "--retry", "3", "-o", download, url)
            verify_sha256(download, ELECTRON_SHA256)
            download.replace(archive)
    verify_sha256(archive, ELECTRON_SHA256)
    chat = app / CHAT_APP
    with tempfile.TemporaryDirectory(dir=cache) as tmp:
        run("ditto", "-x", "-k", archive, tmp)
        run("ditto", Path(tmp) / "Electron.app", chat)
        resources = chat / "Contents/Resources"
        for license_name in ("LICENSE", "LICENSES.chromium.html"):
            shutil.copyfile(Path(tmp) / license_name, resources / license_name)
    (resources / "default_app.asar").unlink()
    (resources / "app").mkdir()
    for name in ("package.json", "main.cjs", "preload.cjs", "policy.cjs"):
        shutil.copyfile(ROOT / "Chat" / name, resources / "app" / name)
    shutil.copyfile(ROOT / "Resources/icon.icns", resources / "electron.icns")
    for bundle in [chat, *(chat / "Contents/Frameworks").glob("*.app")]:
        info_path = bundle / "Contents/Info.plist"
        info = plistlib.loads(info_path.read_bytes())
        info["CFBundleIdentifier"] = identifier + ".chat" + info["CFBundleIdentifier"].removeprefix("com.github.Electron")
        if bundle == chat:
            info.update(
                CFBundleName="Okou Chat",
                CFBundleDisplayName="Okou Chat",
                LSUIElement=True,
                NSMicrophoneUsageDescription="Record voice messages when you use the microphone in chat.",
            )
            info.pop("CFBundleURLTypes", None)
        info_path.write_bytes(plistlib.dumps(info))


def build(version, development, output):
    key = os.environ.get("CLERK_PUBLISHABLE_KEY", "")
    platform = os.environ.get("OKOU_DESKTOP_PLATFORM_URL", "https://app.okou.ai")
    if not key.startswith("pk_test_" if development else "pk_live_"):
        raise ValueError("CLERK_PUBLISHABLE_KEY must match the selected environment")
    config = ROOT / "Resources/desktop-runtime-config.json"
    config.write_text(
        json.dumps(
            {"product": "okou", "platformUrl": platform, "clerkPublishableKey": key}
        )
        + "\n"
    )
    name = "Okou Dev" if development else "Okou"
    identifier = "ai.okou.desktop.dev" if development else "ai.okou.desktop"
    # Custom settings are consumed only by our target. Global PRODUCT_NAME
    # would also rename Swift package resource bundles on a clean build.
    try:
        run(
            "xcodebuild",
            "-project",
            ROOT / "Okou.xcodeproj",
            "-scheme",
            "Okou",
            "-configuration",
            "Release",
            "-destination",
            "generic/platform=macOS",
            "ARCHS=arm64",
            "-jobs",
            "4",
            "-derivedDataPath",
            ROOT / ".build-app",
            "-onlyUsePackageVersionsFromResolvedFile",
            "CODE_SIGNING_ALLOWED=NO",
            f"OKOU_PRODUCT_NAME={name}",
            f"OKOU_BUNDLE_IDENTIFIER={identifier}",
            f"OKOU_VERSION={version}",
        )
    finally:
        config.unlink(missing_ok=True)
    app = output / f"{name}-darwin-arm64" / f"{name}.app"
    if app.exists():
        shutil.rmtree(app)
    app.parent.mkdir(parents=True, exist_ok=True)
    run("ditto", ROOT / f".build-app/Build/Products/Release/{name}.app", app)
    # Executables in Contents/MacOS adopt the app's Info.plist, so bundled CLI
    # helpers live in Contents/Helpers and do not register as foreground apps.
    stage_agent_desktop(app)
    stage_ripgrep(app)
    stage_okou_node(app)
    stage_chat(app, identifier)
    run(
        "xcrun", "swiftc", "-swift-version", "5", "-O", "-parse-as-library",
        "-target", "arm64-apple-macos14.0",
        *sorted((ROOT / "ScreenHelper").glob("*.swift")),
        "-o", app / "Contents/Helpers/okou-screen",
    )
    symbols = app.parent / "dSYMs"
    if symbols.exists():
        shutil.rmtree(symbols)
    symbols.mkdir()
    app_dsym = ROOT / f".build-app/Build/Products/Release/{name}.app.dSYM"
    run("ditto", app_dsym, symbols / app_dsym.name)
    return app


def sign(app, identity):
    production = identity != "-"
    plist = app / "Contents/Info.plist"
    info = plistlib.loads(plist.read_bytes())
    info["OkouUpdatesEnabled"] = (
        production and info["CFBundleIdentifier"] == "ai.okou.desktop"
    )
    if os.environ.get("SENTRY_DSN_DESKTOP"):
        info["OkouSentryDSN"] = os.environ["SENTRY_DSN_DESKTOP"]
    plist.write_bytes(plistlib.dumps(info))
    common = ["codesign", "--force", "--sign", identity]
    if production:
        common += ["--timestamp", "--options", "runtime"]
    # Sign inside out, including Sparkle's installer, downloader, and XPC services.
    nested = []
    for path in (app / "Contents").rglob("*"):
        if path.is_symlink() or not path.is_file():
            continue
        with path.open("rb") as file:
            magic = file.read(4)
        if magic in (
            b"\xcf\xfa\xed\xfe",
            b"\xce\xfa\xed\xfe",
            b"\xca\xfe\xba\xbe",
            b"\xca\xfe\xba\xbf",
        ):
            nested.append(path)
    for path in sorted(nested, key=lambda p: len(p.parts), reverse=True):
        run(*common, path)
    bundles = [
        p
        for p in (app / "Contents").rglob("*")
        if p.is_dir()
        and not p.is_symlink()
        and p.suffix in (".framework", ".app", ".xpc")
    ]
    for path in sorted(bundles, key=lambda p: len(p.parts), reverse=True):
        if path.suffix == ".app" and path.is_relative_to(app / CHAT_APP):
            run(*common, "--entitlements", ROOT / "Chat/Entitlements.plist", path)
        else:
            run(*common, path)
    run(*common, "--entitlements", ROOT / "Resources/Entitlements.plist", app)
    run("codesign", "--verify", "--deep", "--strict", app)


def verify(app, version, development):
    info = plistlib.loads((app / "Contents/Info.plist").read_bytes())
    identifier = "ai.okou.desktop.dev" if development else "ai.okou.desktop"
    name = "Okou Dev" if development else "Okou"
    assert info["CFBundleIdentifier"] == identifier
    assert info["CFBundleName"] == name
    assert info["CFBundleDisplayName"] == name
    assert info["CFBundleExecutable"] == name
    assert info["CFBundleURLTypes"][0]["CFBundleURLSchemes"] == [identifier]
    assert info["LSMinimumSystemVersion"] == "14.0"
    assert info["CFBundleShortVersionString"] == version
    assert info["CFBundleVersion"] == version
    chat = app / CHAT_APP / "Contents"
    assert (chat / "Resources/app/main.cjs").is_file()
    assert (chat / "Frameworks/Electron Framework.framework/Electron Framework").is_file()
    run("lipo", chat / "MacOS/Electron", "-verify_arch", "arm64")
    assert (app / "Contents/Resources/Clerk_ClerkKit.bundle").is_dir()
    config = json.loads(
        (app / "Contents/Resources/desktop-runtime-config.json").read_text()
    )
    assert config["product"] == "okou"
    assert config["clerkPublishableKey"].startswith(
        "pk_test_" if development else "pk_live_"
    )
    if not development:
        assert config["platformUrl"] == "https://app.okou.ai"
        assert info.get("OkouSentryDSN"), "Production Desktop requires its Sentry DSN"
    assert [p.name for p in (app / "Contents/MacOS").iterdir()] == [name]
    for helper_name in BUNDLED_HELPER_BINARIES:
        helper_path = app / "Contents/Helpers" / helper_name
        assert helper_path.is_file() and not helper_path.is_symlink(), helper_path
        mode = stat.S_IMODE(helper_path.stat().st_mode)
        assert mode & 0o111, f"Helper is not executable: {helper_path}"
        assert (mode & 0o022) == 0, f"Helper must not be group/world writable: {helper_path}"
    for executable in (
        app / "Contents/MacOS" / name,
        *(app / "Contents/Helpers" / helper_name for helper_name in BUNDLED_HELPER_BINARIES),
    ):
        run("lipo", executable, "-verify_arch", "arm64")
    run(app / "Contents/MacOS" / info["CFBundleExecutable"], "--smoke-test", timeout=30)


def notarize(artifact, profile):
    if profile:
        credentials = ["--keychain-profile", profile]
    else:
        credentials = [
            "--key",
            os.environ["OKOU_DESKTOP_NOTARIZE_API_KEY_PATH"],
            "--key-id",
            os.environ["OKOU_DESKTOP_NOTARIZE_API_KEY_ID"],
            "--issuer",
            os.environ["OKOU_DESKTOP_NOTARIZE_API_ISSUER"],
        ]
    # Keep the same submission after transport failures; never hide an Apple rejection.
    result = subprocess.check_output(
        [
            "xcrun",
            "notarytool",
            "submit",
            str(artifact),
            *credentials,
            "--output-format",
            "json",
        ],
        text=True,
    )
    submission = json.loads(result)["id"]
    print(f"Notarization submission: {submission}", flush=True)
    for attempt in range(3):
        waited = subprocess.run(
            [
                "xcrun",
                "notarytool",
                "wait",
                submission,
                *credentials,
                "--output-format",
                "json",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        if waited.returncode == 0:
            status = json.loads(waited.stdout)["status"]
            if status != "Accepted":
                run("xcrun", "notarytool", "log", submission, *credentials)
                raise RuntimeError(f"Apple notarization: {status}")
            return
        print(waited.stderr, flush=True)
    raise RuntimeError(f"Notarization did not complete: {submission}")


def package(app, identity, profile, should_notarize, output, package_format):
    info = plistlib.loads((app / "Contents/Info.plist").read_bytes())
    name, version = info["CFBundleName"], info["CFBundleShortVersionString"]
    output.mkdir(parents=True, exist_ok=True)
    archive = output / f"{name}-darwin-arm64-{version}.zip"
    dmg = archive.with_suffix(".dmg")
    archive.unlink(missing_ok=True)
    run("ditto", "-c", "-k", "--sequesterRsrc", "--keepParent", app, archive)
    if should_notarize:
        notarize(archive, profile)
        run("xcrun", "stapler", "staple", app)
        run("ditto", "-c", "-k", "--sequesterRsrc", "--keepParent", app, archive)
    if package_format == "zip":
        print(archive)
        return
    with tempfile.TemporaryDirectory(prefix="okou-dmg-") as staging:
        run("ditto", app, Path(staging) / app.name)
        (Path(staging) / "Applications").symlink_to("/Applications")
        run(
            "hdiutil",
            "create",
            "-ov",
            "-format",
            "UDZO",
            "-volname",
            name,
            "-srcfolder",
            staging,
            dmg,
        )
    if identity != "-":
        run("codesign", "--force", "--sign", identity, "--timestamp", dmg)
    if should_notarize:
        notarize(dmg, profile)
        run("xcrun", "stapler", "staple", dmg)
        run("xcrun", "stapler", "validate", app)
        run("xcrun", "stapler", "validate", dmg)
        run("spctl", "--assess", "--type", "execute", app)
    run("hdiutil", "verify", dmg)
    print(archive, dmg, sep="\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--app",
        type=Path,
        help="Promote an existing canonical artifact without rebuilding",
    )
    parser.add_argument("--version", default=(ROOT / "version.txt").read_text().strip())
    parser.add_argument("--output", type=Path, default=ROOT / "out")
    parser.add_argument("--development", action="store_true")
    parser.add_argument("--sign", default="-", metavar="IDENTITY")
    parser.add_argument("--notarize", action="store_true")
    parser.add_argument("--notary-profile")
    parser.add_argument(
        "--package",
        nargs="?",
        choices=("zip", "all"),
        const="all",
        help="Create ZIP only, or ZIP and DMG (default when no format is specified)",
    )
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    if not re.fullmatch(r"\d+\.\d+\.\d+", args.version):
        parser.error("Version must be a numeric major.minor.patch")
    if args.notarize and (args.sign == "-" or args.package != "all"):
        parser.error("Notarization requires Developer ID signing and --package [all]")
    output = args.output.resolve()
    app = (
        args.app.resolve()
        if args.app
        else build(args.version, args.development, output)
    )
    if not args.verify_only:
        # Promotion must use the symbols from the canonical build, never
        # regenerate them after signing or rebuild the release binaries.
        verify_symbols(app, app.parent / "dSYMs")
        sign(app, args.sign)
        verify_symbols(app, app.parent / "dSYMs")
    verify(app, args.version, args.development)
    if args.package:
        package(
            app, args.sign, args.notary_profile, args.notarize, output, args.package
        )
    print(app)


if __name__ == "__main__":
    main()
