#!/usr/bin/env python3
"""Prepare an unsigned device archive and verify an exported IPA without compiling.

The archive is built once per native input and promoted under a later release
version. Preparation stamps that version and the build number into bundle
metadata only; compiled code, resources and symbols stay byte-identical.
"""

import argparse
import hashlib
import json
import os
import plistlib
import re
import shutil
import struct
from pathlib import Path
from zipfile import ZipFile

APP_ID = "ai.okou.ios"
APP_PATH = Path("Products/Applications/Okou.app")
EXTENSION_PATH = Path("PlugIns/OkouNotificationService.appex")
EXTENSION_ID = APP_ID + ".notifications"
WIDGETS_PATH = Path("PlugIns/OkouWidgets.appex")
WIDGETS_ID = APP_ID + ".widgets"
SHARE_PATH = Path("PlugIns/OkouShare.appex")
SHARE_ID = APP_ID + ".share"


def read_plist(path):
    with path.open("rb") as file:
        return plistlib.load(file)


def write_plist(path, value):
    with path.open("wb") as file:
        plistlib.dump(value, file)


def archive_version(archive):
    """Version the archive was compiled under, read from its own application."""
    if not archive.is_dir() or archive.is_symlink():
        raise ValueError("Expected a real xcarchive directory")
    version = read_plist(archive / APP_PATH / "Info.plist").get(
        "CFBundleShortVersionString"
    )
    if not isinstance(version, str) or not re.fullmatch(
        r"[0-9]+\.[0-9]+\.[0-9]+", version
    ):
        raise ValueError("Archive has no numeric release version")
    return version


def resource_bundle_plists(app, version):
    """Package resource bundles that inherited the application's build version."""
    return [
        path
        for path in sorted(app.rglob("*.bundle/Info.plist"))
        if read_plist(path).get("CFBundleShortVersionString") == version
    ]


def archive_privacy_manifests(app):
    manifests = {
        path.relative_to(app).as_posix(): read_plist(path)
        for path in app.rglob("PrivacyInfo.xcprivacy")
    }
    # All four executables statically link ChatData's preference migration and
    # file timestamp cache. An SDK's nested manifest cannot declare those uses.
    required = {
        ("NSPrivacyAccessedAPICategoryUserDefaults", "CA92.1"),
        ("NSPrivacyAccessedAPICategoryFileTimestamp", "C617.1"),
    }
    for bundle in (Path(), EXTENSION_PATH, WIDGETS_PATH, SHARE_PATH):
        name = (bundle / "PrivacyInfo.xcprivacy").as_posix()
        if name not in manifests:
            raise ValueError(f"Missing privacy manifest: {name}")
        declared = {
            (api["NSPrivacyAccessedAPIType"], reason)
            for api in manifests[name].get("NSPrivacyAccessedAPITypes", [])
            for reason in api["NSPrivacyAccessedAPITypeReasons"]
        }
        if missing := required - declared:
            raise ValueError(f"{name} is missing required API reasons: {sorted(missing)}")
    return manifests


def validate_archive(archive, version):
    if not archive.is_dir() or archive.is_symlink():
        raise ValueError("Expected a real xcarchive directory")
    for path in archive.rglob("*"):
        if path.is_symlink() and (
            os.path.isabs(os.readlink(path))
            or not path.resolve().is_relative_to(archive.resolve())
        ):
            raise ValueError(
                "Archive symlink must be relative and stay inside the archive"
            )
    app = archive / APP_PATH
    applications = archive / "Products/Applications"
    if sorted(path.name for path in applications.iterdir()) != ["Okou.app"]:
        raise ValueError("Expected one Okou application")
    extension = app / EXTENSION_PATH
    widgets = app / WIDGETS_PATH
    if sorted(app.rglob("*.appex")) != sorted([extension, widgets, app / SHARE_PATH]) or list(
        app.rglob("*.app")
    ):
        raise ValueError("Unexpected application extension inventory")
    info = read_plist(app / "Info.plist")
    if info["CFBundleIdentifier"] != APP_ID:
        raise ValueError("Unexpected application identifier")
    if info["CFBundleShortVersionString"] != version:
        raise ValueError("Archive version does not match the release version")
    if info["CFBundleSupportedPlatforms"] != ["iPhoneOS"]:
        raise ValueError("A device archive is required, not a simulator build")
    if info["CFBundleExecutable"] != "Okou" or not (app / "Okou").is_file():
        raise ValueError("Expected the Okou executable")
    if (app / "_CodeSignature").exists() or (app / "embedded.mobileprovision").exists():
        raise ValueError("Expected an unsigned, unprovisioned archive")
    extension_info = read_plist(extension / "Info.plist")
    if (
        extension_info["CFBundleIdentifier"] != EXTENSION_ID
        or extension_info["CFBundleShortVersionString"] != version
        or extension_info["CFBundleVersion"] != info["CFBundleVersion"]
        or extension_info["CFBundleSupportedPlatforms"] != ["iPhoneOS"]
        or extension_info["CFBundleExecutable"] != "OkouNotificationService"
        or not (extension / "OkouNotificationService").is_file()
    ):
        raise ValueError("Extension and application release identity disagree")
    expected_extension = {
        "NSExtensionPointIdentifier": "com.apple.usernotifications.service",
        "NSExtensionPrincipalClass": "OkouNotificationService.NotificationServiceExtension",
    }
    if extension_info.get("NSExtension") != expected_extension:
        raise ValueError("Expected a notification service extension")
    if not info.get("SentryDSN") or extension_info.get("SentryDSN") != info["SentryDSN"]:
        raise ValueError("Release bundles must use the same nonempty Sentry DSN")
    for bundle_info in (info, extension_info):
        if (
            bundle_info.get("ClerkKeychainAccessGroup") != "C5UWSXYB67.ai.okou.ios"
            or bundle_info.get("NotificationAppGroup") != "group.ai.okou.ios"
        ):
            raise ValueError(
                "Unsigned runtime must declare the signed shared storage identities"
            )
    if (extension / "_CodeSignature").exists() or (
        extension / "embedded.mobileprovision"
    ).exists():
        raise ValueError("Expected an unsigned, unprovisioned extension")
    if not (archive / "dSYMs/OkouNotificationService.appex.dSYM").is_dir():
        raise ValueError("Release archive is missing extension symbols")
    validate_auxiliary(archive, widgets, info, version, "OkouWidgets", WIDGETS_ID, {
        "NSExtensionPointIdentifier": "com.apple.widgetkit-extension"
    })
    validate_auxiliary(archive, app / SHARE_PATH, info, version, "OkouShare", SHARE_ID, {
        "NSExtensionPointIdentifier": "com.apple.share-services",
        "NSExtensionPrincipalClass": "OkouShare.ShareViewController",
        "NSExtensionAttributes": {"NSExtensionActivationRule": {
            "NSExtensionActivationDictionaryVersion": 2,
            "NSExtensionActivationSupportsFileWithMaxCount": 10,
            "NSExtensionActivationSupportsImageWithMaxCount": 10,
            "NSExtensionActivationSupportsMovieWithMaxCount": 10,
            "NSExtensionActivationSupportsWebURLWithMaxCount": 1,
        }},
    })
    archive_info = read_plist(archive / "Info.plist")
    properties = archive_info["ApplicationProperties"]
    if properties["ApplicationPath"] != "Applications/Okou.app":
        raise ValueError("Unexpected archive application path")
    for key in ("CFBundleIdentifier", "CFBundleShortVersionString", "CFBundleVersion"):
        if properties[key] != info[key]:
            raise ValueError("Archive and application metadata disagree")
    if not (archive / "dSYMs/Okou.app.dSYM").is_dir():
        raise ValueError("Release archive is missing application symbols")
    return app, archive_privacy_manifests(app)


def validate_auxiliary(archive, bundle, info, version, name, identifier, expected):
    """Validate extensions that only need the App Group."""
    bundle_info = read_plist(bundle / "Info.plist")
    if (
        bundle_info["CFBundleIdentifier"] != identifier
        or bundle_info["CFBundleShortVersionString"] != version
        or bundle_info["CFBundleVersion"] != info["CFBundleVersion"]
        or bundle_info["CFBundleSupportedPlatforms"] != ["iPhoneOS"]
        or bundle_info["CFBundleExecutable"] != name
        or not (bundle / name).is_file()
    ):
        raise ValueError(f"{name} and application release identity disagree")
    if bundle_info.get("NSExtension") != expected:
        raise ValueError(f"Unexpected extension configuration for {name}")
    if (bundle / "_CodeSignature").exists() or (
        bundle / "embedded.mobileprovision"
    ).exists():
        raise ValueError("Expected an unsigned, unprovisioned auxiliary extension")
    if not (archive / f"dSYMs/{name}.appex.dSYM").is_dir():
        raise ValueError("Release archive is missing auxiliary extension symbols")


def file_digests(directory):
    return {
        str(path.relative_to(directory)): hashlib.sha256(path.read_bytes()).hexdigest()
        for path in directory.rglob("*")
        if path.is_file()
    }


def prepare(source, destination, version, build_number):
    if not re.fullmatch(r"[1-9][0-9]{0,3}", build_number):
        raise ValueError("Build number must be an integer from 1 through 9999")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("Release version must be a numeric x.y.z version")
    if destination.exists() or destination.resolve().is_relative_to(source.resolve()):
        raise ValueError("Use a new destination outside the source archive")
    built = archive_version(source)
    validate_archive(source, built)
    before = file_digests(source)
    shutil.copytree(source, destination, symlinks=True)
    app = destination / APP_PATH
    # Release identity lives in these five files; both values are stamped together.
    identities = [
        destination / "Info.plist",
        app / "Info.plist",
        app / EXTENSION_PATH / "Info.plist",
        app / WIDGETS_PATH / "Info.plist",
        app / SHARE_PATH / "Info.plist",
    ]
    for path in identities:
        info = read_plist(path)
        properties = info["ApplicationProperties"] if path == identities[0] else info
        properties["CFBundleShortVersionString"] = version
        properties["CFBundleVersion"] = build_number
        write_plist(path, info)
    # Xcode gives package resource bundles the application's marketing version.
    bundles = resource_bundle_plists(app, built) if built != version else []
    for path in bundles:
        info = read_plist(path)
        info["CFBundleShortVersionString"] = version
        write_plist(path, info)
    validate_archive(destination, version)
    after = file_digests(destination)
    allowed = {str(path.relative_to(destination)) for path in identities + bundles}
    changed = {
        name
        for name in before.keys() | after.keys()
        if before.get(name) != after.get(name)
    }
    if changed - allowed or file_digests(source) != before:
        raise ValueError(
            "Preparing the archive changed compiled code, symbols, or its source"
        )
    print(
        json.dumps(
            {
                "archiveVersion": built,
                "version": version,
                "buildNumber": build_number,
                "changedFiles": sorted(changed),
            }
        )
    )


def macho_sections(data):
    """Fingerprint compiled sections, excluding the code signature in __LINKEDIT."""
    if data[:4] in (b"\xca\xfe\xba\xbe", b"\xca\xfe\xba\xbf"):
        wide = data[:4] == b"\xca\xfe\xba\xbf"
        count = struct.unpack_from(">I", data, 4)[0]
        if count == 0:
            raise ValueError("Universal Mach-O contains no slices")
        stride = 32 if wide else 20
        result = {}
        for index in range(count):
            offset = 8 + index * stride
            cpu, subtype = struct.unpack_from(">II", data, offset)
            start, size = struct.unpack_from(">QQ" if wide else ">II", data, offset + 8)
            sections = macho_sections(data[start : start + size])
            if sections is None:
                raise ValueError("Unsupported Mach-O slice")
            result[f"{cpu}:{subtype}"] = sections
        return result
    if data[:4] != b"\xcf\xfa\xed\xfe":
        return None
    cpu, subtype = struct.unpack_from("<II", data, 4)
    command_count = struct.unpack_from("<I", data, 16)[0]
    cursor = 32
    sections = {}
    for _ in range(command_count):
        command, size = struct.unpack_from("<II", data, cursor)
        if size < 8 or cursor + size > len(data):
            raise ValueError("Invalid Mach-O load command")
        if command == 0x19:  # LC_SEGMENT_64
            section_count = struct.unpack_from("<I", data, cursor + 64)[0]
            if 72 + section_count * 80 > size:
                raise ValueError("Invalid Mach-O section table")
            for index in range(section_count):
                section = cursor + 72 + index * 80
                name = data[section : section + 16].split(b"\0")[0].decode()
                segment = data[section + 16 : section + 32].split(b"\0")[0].decode()
                length = struct.unpack_from("<Q", data, section + 40)[0]
                start = struct.unpack_from("<I", data, section + 48)[0]
                kind = struct.unpack_from("<I", data, section + 64)[0] & 0xFF
                if segment == "__LINKEDIT" or kind in (1, 12, 18):  # Zero-fill sections
                    continue
                if start + length > len(data):
                    raise ValueError("Mach-O section escapes its file")
                sections[f"{segment}:{name}"] = hashlib.sha256(
                    data[start : start + length]
                ).hexdigest()
        cursor += size
    if "__TEXT:__text" not in sections:
        raise ValueError("Compiled executable has no text section")
    return {f"{cpu}:{subtype}": sections}


def verify_export(source, ipa, version, build_number):
    app, privacy_manifests = validate_archive(source, archive_version(source))
    if macho_sections((app / "Okou").read_bytes()) is None:
        raise ValueError("Application executable is not a supported Mach-O binary")
    with ZipFile(ipa) as package:
        names = package.namelist()
        if len(names) != len(set(names)):
            raise ValueError("IPA contains duplicate paths")
        app_prefix = "Payload/Okou.app/"
        exported_manifests = {
            name.removeprefix(app_prefix): plistlib.loads(package.read(name))
            for name in names
            if name.startswith(app_prefix) and name.endswith("/PrivacyInfo.xcprivacy")
        }
        # Canonical plist encoding preserves types (unlike Python's False == 0).
        if plistlib.dumps(exported_manifests) != plistlib.dumps(privacy_manifests):
            raise ValueError("Export changed the bundled privacy manifests")
        info = plistlib.loads(package.read("Payload/Okou.app/Info.plist"))
        if (
            info["CFBundleIdentifier"] != APP_ID
            or info["CFBundleShortVersionString"] != version
            or info["CFBundleVersion"] != build_number
        ):
            raise ValueError("Exported IPA has the wrong release identity")
        if "Payload/Okou.app/embedded.mobileprovision" not in names:
            raise ValueError("Exported IPA has no provisioning profile")
        if "Payload/Okou.app/_CodeSignature/CodeResources" not in names:
            raise ValueError("Exported IPA is not signed")
        extension_prefix = "Payload/Okou.app/" + str(EXTENSION_PATH)
        extension_plist = extension_prefix + "/Info.plist"
        widgets_prefix = "Payload/Okou.app/" + str(WIDGETS_PATH)
        widgets_plist = widgets_prefix + "/Info.plist"
        share_prefix = "Payload/Okou.app/" + str(SHARE_PATH)
        share_plist = share_prefix + "/Info.plist"
        if sorted(
            name for name in names if name.endswith(".appex/Info.plist")
        ) != sorted([extension_plist, widgets_plist, share_plist]):
            raise ValueError("Exported IPA has the wrong extension inventory")
        extension_info = plistlib.loads(package.read(extension_plist))
        if (
            extension_info["CFBundleIdentifier"] != EXTENSION_ID
            or extension_info["CFBundleShortVersionString"] != version
            or extension_info["CFBundleVersion"] != build_number
        ):
            raise ValueError("Exported extension has the wrong release identity")
        widgets_info = plistlib.loads(package.read(widgets_plist))
        if (
            widgets_info["CFBundleIdentifier"] != WIDGETS_ID
            or widgets_info["CFBundleShortVersionString"] != version
            or widgets_info["CFBundleVersion"] != build_number
        ):
            raise ValueError("Exported widget extension has the wrong release identity")
        share_info = plistlib.loads(package.read(share_plist))
        if (
            share_info["CFBundleIdentifier"] != SHARE_ID
            or share_info["CFBundleShortVersionString"] != version
            or share_info["CFBundleVersion"] != build_number
        ):
            raise ValueError("Exported share extension has the wrong release identity")
        for prefix in (extension_prefix, widgets_prefix, share_prefix):
            for required in (
                "embedded.mobileprovision",
                "_CodeSignature/CodeResources",
            ):
                if prefix + "/" + required not in names:
                    raise ValueError(
                        "Exported extension has no provisioning profile or signature"
                    )
        for bundle_info in (info, extension_info):
            if (
                bundle_info.get("ClerkKeychainAccessGroup") != "C5UWSXYB67.ai.okou.ios"
                or bundle_info.get("NotificationAppGroup") != "group.ai.okou.ios"
            ):
                raise ValueError(
                    "Exported runtime has the wrong shared storage identities"
                )
        count = 0
        for path in app.rglob("*"):
            if not path.is_file():
                continue
            original = macho_sections(path.read_bytes())
            if original is not None:
                exported = package.read(
                    "Payload/Okou.app/" + str(path.relative_to(app))
                )
                if macho_sections(exported) != original:
                    raise ValueError("Export changed compiled Mach-O sections")
                count += 1
        if count == 0:
            raise ValueError("Archive contains no compiled Mach-O code")
    print(json.dumps({"buildNumber": build_number, "verifiedMachOFiles": count}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)
    for name in ("prepare", "verify-export"):
        command = subparsers.add_parser(name)
        command.add_argument("source", type=Path)
        command.add_argument("output", type=Path)
        command.add_argument("--version", required=True)
        command.add_argument("--build-number", required=True)
    validate = subparsers.add_parser("validate")
    validate.add_argument("source", type=Path)
    validate.add_argument("--version", required=True)
    args = parser.parse_args()
    if args.command == "validate":
        validate_archive(args.source, args.version)
    elif args.command == "prepare":
        prepare(args.source, args.output, args.version, args.build_number)
    else:
        verify_export(args.source, args.output, args.version, args.build_number)


if __name__ == "__main__":
    main()
