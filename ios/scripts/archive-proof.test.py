#!/usr/bin/env python3
"""Exercise archive proof commands against real temporary archives and IPA files."""

import hashlib
import json
import os
import plistlib
import struct
import subprocess
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

SCRIPT = Path(__file__).with_name("archive-proof.py")
VERSION = "1.2.3"
APP_PATH = Path("Products/Applications/Okou.app")


def write_plist(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(plistlib.dumps(value))


def compiled_executable(code=b"compiled app code"):
    # One 64-bit Mach-O section followed by bytes reserved for signing.
    header = struct.pack("<8I", 0xFEEDFACF, 0x100000C, 0, 2, 1, 152, 0, 0)
    segment = struct.pack(
        "<II16s4Q4I", 0x19, 152, b"__TEXT", 0, 4096, 0, 184 + len(code), 7, 5, 1, 0
    )
    section = struct.pack(
        "<16s16s2Q8I", b"__text", b"__TEXT", 184, len(code), 184, 0, 0, 0, 0, 0, 0, 0
    )
    return header + segment + section + code + b"signature placeholder"


class ArchiveProofTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.work = Path(self.directory.name)
        self.source = self.work / "Original.xcarchive"
        self.destination = self.work / "Prepared.xcarchive"
        self.app = self.source / APP_PATH
        self.info = {
            "CFBundleIdentifier": "ai.okou.ios",
            "CFBundleShortVersionString": VERSION,
            "CFBundleVersion": "1",
            "CFBundleExecutable": "Okou",
            "CFBundleSupportedPlatforms": ["iPhoneOS"],
            "ClerkKeychainAccessGroup": "C5UWSXYB67.ai.okou.ios",
            "NotificationAppGroup": "group.ai.okou.ios",
            "SentryDSN": "https://public@o1.ingest.us.sentry.io/42",
        }
        write_plist(self.app / "Info.plist", self.info)
        write_plist(
            self.source / "Info.plist",
            {
                "ApplicationProperties": {
                    "ApplicationPath": "Applications/Okou.app",
                    **{
                        key: self.info[key]
                        for key in (
                            "CFBundleIdentifier",
                            "CFBundleShortVersionString",
                            "CFBundleVersion",
                        )
                    },
                }
            },
        )
        (self.app / "Okou").write_bytes(compiled_executable())
        symbols = self.source / "dSYMs/Okou.app.dSYM/Contents/Resources/DWARF/Okou"
        symbols.parent.mkdir(parents=True)
        symbols.write_bytes(b"original symbols")
        (self.app / "resource.txt").write_bytes(b"original resource")

        self.extension = self.app / "PlugIns/OkouNotificationService.appex"
        self.extension_info = {
            **self.info,
            "CFBundleIdentifier": "ai.okou.ios.notifications",
            "CFBundleExecutable": "OkouNotificationService",
            "NSExtension": {
                "NSExtensionPointIdentifier": "com.apple.usernotifications.service",
                "NSExtensionPrincipalClass": "OkouNotificationService.NotificationServiceExtension",
            },
        }
        write_plist(self.extension / "Info.plist", self.extension_info)
        (self.extension / "OkouNotificationService").write_bytes(
            compiled_executable(b"compiled extension code")
        )
        symbols = (
            self.source
            / "dSYMs/OkouNotificationService.appex.dSYM/Contents/Resources/DWARF/OkouNotificationService"
        )
        symbols.parent.mkdir(parents=True)
        symbols.write_bytes(b"extension symbols")

        self.widgets = self.app / "PlugIns/OkouWidgets.appex"
        self.widgets_info = {
            "CFBundleIdentifier": "ai.okou.ios.widgets",
            "CFBundleShortVersionString": VERSION,
            "CFBundleVersion": "1",
            "CFBundleExecutable": "OkouWidgets",
            "CFBundleSupportedPlatforms": ["iPhoneOS"],
            "NSExtension": {
                "NSExtensionPointIdentifier": "com.apple.widgetkit-extension"
            },
        }
        write_plist(self.widgets / "Info.plist", self.widgets_info)
        (self.widgets / "OkouWidgets").write_bytes(
            compiled_executable(b"compiled widgets code")
        )
        symbols = (
            self.source
            / "dSYMs/OkouWidgets.appex.dSYM/Contents/Resources/DWARF/OkouWidgets"
        )
        symbols.parent.mkdir(parents=True)
        symbols.write_bytes(b"widgets symbols")
        self.share = self.app / "PlugIns/OkouShare.appex"
        share_plist = plistlib.loads((SCRIPT.parents[1] / "Share/Info.plist").read_bytes())
        self.share_info = {
            "CFBundleIdentifier": "ai.okou.ios.share",
            "CFBundleShortVersionString": VERSION,
            "CFBundleVersion": "1",
            "CFBundleExecutable": "OkouShare",
            "CFBundleSupportedPlatforms": ["iPhoneOS"],
            "NSExtension": {
                "NSExtensionPointIdentifier": "com.apple.share-services",
                "NSExtensionPrincipalClass": "OkouShare.ShareViewController",
                "NSExtensionAttributes": share_plist["NSExtension"]["NSExtensionAttributes"],
            },
        }
        write_plist(self.share / "Info.plist", self.share_info)
        (self.share / "OkouShare").write_bytes(
            compiled_executable(b"compiled share code")
        )
        symbols = (
            self.source
            / "dSYMs/OkouShare.appex.dSYM/Contents/Resources/DWARF/OkouShare"
        )
        symbols.parent.mkdir(parents=True)
        symbols.write_bytes(b"share symbols")
        privacy = {
            "NSPrivacyAccessedAPITypes": [
                {
                    "NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategory" + category,
                    "NSPrivacyAccessedAPITypeReasons": [reason],
                }
                for category, reason in (("UserDefaults", "CA92.1"), ("FileTimestamp", "C617.1"))
            ]
        }
        for bundle in (self.app, self.extension, self.widgets, self.share):
            write_plist(bundle / "PrivacyInfo.xcprivacy", privacy)
        self.sdk_privacy = self.app / "ExampleSDK.bundle/PrivacyInfo.xcprivacy"
        write_plist(self.sdk_privacy, {"NSPrivacyTracking": False})

    def invoke(
        self, command, output=None, build_number="42", success=True, version=VERSION
    ):
        result = subprocess.run(
            [
                "python3",
                str(SCRIPT),
                command,
                str(self.source),
                str(output or self.destination),
                "--version",
                version,
                "--build-number",
                build_number,
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        if success:
            self.assertEqual(result.returncode, 0, result.stderr)
            return json.loads(result.stdout)
        self.assertNotEqual(result.returncode, 0)
        return result.stderr

    def digests(self, directory):
        return {
            str(path.relative_to(directory)): hashlib.sha256(
                path.read_bytes()
            ).hexdigest()
            for path in directory.rglob("*")
            if path.is_file()
        }

    def package(
        self,
        executable=None,
        build_number="42",
        signed=True,
        extension_executable=None,
        widgets_info=None,
        widgets_signed=True,
        share_signed=True,
        share_info=None,
        version=VERSION,
        omit_privacy=None,
    ):
        ipa = self.work / "Okou.ipa"
        release = {"CFBundleShortVersionString": version, "CFBundleVersion": build_number}
        info = {**self.info, **release}
        with ZipFile(ipa, "w") as package:
            package.writestr("Payload/Okou.app/Info.plist", plistlib.dumps(info))
            package.writestr(
                "Payload/Okou.app/Okou", executable or (self.app / "Okou").read_bytes()
            )
            if signed:
                package.writestr(
                    "Payload/Okou.app/embedded.mobileprovision", b"profile placeholder"
                )
                package.writestr(
                    "Payload/Okou.app/_CodeSignature/CodeResources",
                    b"signature placeholder",
                )
            prefix = "Payload/Okou.app/PlugIns/OkouNotificationService.appex/"
            package.writestr(
                prefix + "Info.plist",
                plistlib.dumps({**self.extension_info, **release}),
            )
            package.writestr(
                prefix + "OkouNotificationService",
                extension_executable
                or (self.extension / "OkouNotificationService").read_bytes(),
            )
            if signed:
                package.writestr(
                    prefix + "embedded.mobileprovision", b"extension profile"
                )
                package.writestr(
                    prefix + "_CodeSignature/CodeResources", b"extension signature"
                )
            prefix = "Payload/Okou.app/PlugIns/OkouWidgets.appex/"
            package.writestr(
                prefix + "Info.plist",
                plistlib.dumps(
                    widgets_info or {**self.widgets_info, **release}
                ),
            )
            package.writestr(
                prefix + "OkouWidgets", (self.widgets / "OkouWidgets").read_bytes()
            )
            if signed and widgets_signed:
                package.writestr(prefix + "embedded.mobileprovision", b"widgets profile")
                package.writestr(
                    prefix + "_CodeSignature/CodeResources", b"widgets signature"
                )
            prefix = "Payload/Okou.app/PlugIns/OkouShare.appex/"
            package.writestr(
                prefix + "Info.plist",
                plistlib.dumps(
                    share_info or {**self.share_info, **release}
                ),
            )
            package.writestr(
                prefix + "OkouShare", (self.share / "OkouShare").read_bytes()
            )
            if signed and share_signed:
                package.writestr(prefix + "embedded.mobileprovision", b"share profile")
                package.writestr(
                    prefix + "_CodeSignature/CodeResources", b"share signature"
                )
            for path in self.app.rglob("PrivacyInfo.xcprivacy"):
                if path != omit_privacy:
                    value = plistlib.loads(path.read_bytes())
                    package.writestr(
                        "Payload/Okou.app/" + str(path.relative_to(self.app)),
                        plistlib.dumps(value, fmt=plistlib.FMT_BINARY),
                    )
        return ipa

    def test_sdk_manifest_cannot_replace_a_missing_first_party_manifest(self):
        (self.extension / "PrivacyInfo.xcprivacy").unlink()
        self.assertIn(
            "Missing privacy manifest: PlugIns/OkouNotificationService.appex/PrivacyInfo.xcprivacy",
            self.invoke("prepare", success=False),
        )

    def test_archive_requires_reasons_for_code_linked_into_widget(self):
        write_plist(self.widgets / "PrivacyInfo.xcprivacy", {"NSPrivacyAccessedAPITypes": []})
        self.assertIn("missing required API reasons", self.invoke("prepare", success=False))

    def test_export_preserves_sdk_privacy_declarations(self):
        ipa = self.package(omit_privacy=self.sdk_privacy)
        self.assertIn("privacy manifests", self.invoke("verify-export", ipa, success=False))
        with ZipFile(ipa, "a") as package:
            package.writestr(
                "Payload/Okou.app/ExampleSDK.bundle/PrivacyInfo.xcprivacy",
                plistlib.dumps({"NSPrivacyTracking": True}),
            )
        self.assertIn("privacy manifests", self.invoke("verify-export", ipa, success=False))

    def test_prepare_changes_only_bundle_build_numbers_and_preserves_source(self):
        original = self.digests(self.source)
        result = self.invoke("prepare")
        self.assertEqual(result["buildNumber"], "42")
        self.assertEqual(self.digests(self.source), original)
        copied = self.digests(self.destination)
        for name, digest in original.items():
            if name not in (
                "Info.plist",
                str(APP_PATH / "Info.plist"),
                str(APP_PATH / "PlugIns/OkouNotificationService.appex/Info.plist"),
                str(APP_PATH / "PlugIns/OkouWidgets.appex/Info.plist"),
                str(APP_PATH / "PlugIns/OkouShare.appex/Info.plist"),
            ):
                self.assertEqual(copied[name], digest)
        app_info = plistlib.loads(
            (self.destination / APP_PATH / "Info.plist").read_bytes()
        )
        archive_info = plistlib.loads((self.destination / "Info.plist").read_bytes())
        extension_info = plistlib.loads(
            (
                self.destination
                / APP_PATH
                / "PlugIns/OkouNotificationService.appex/Info.plist"
            ).read_bytes()
        )
        self.assertEqual(extension_info["CFBundleVersion"], "42")
        widgets_info = plistlib.loads(
            (self.destination / APP_PATH / "PlugIns/OkouWidgets.appex/Info.plist")
            .read_bytes()
        )
        self.assertEqual(widgets_info["CFBundleVersion"], "42")
        self.assertEqual(app_info["CFBundleVersion"], "42")
        self.assertEqual(archive_info["ApplicationProperties"]["CFBundleVersion"], "42")

    def test_prepare_stamps_a_later_release_version_without_touching_code(self):
        # Release metadata reuses the archive compiled before the version bump.
        package_bundle = self.app / "Package_Resources.bundle/Info.plist"
        nested_bundle = self.extension / "Package_Resources.bundle/Info.plist"
        vendor_bundle = self.app / "Vendor.bundle/Info.plist"
        symbols = self.source / "dSYMs/Okou.app.dSYM/Contents/Info.plist"
        for path in (package_bundle, nested_bundle, symbols):
            write_plist(
                path, {"CFBundleShortVersionString": VERSION, "CFBundleVersion": "1"}
            )
        write_plist(vendor_bundle, {"CFBundleShortVersionString": "9.9.9"})
        original = self.digests(self.source)
        result = self.invoke("prepare", version="1.3.0")
        self.assertEqual(result["archiveVersion"], VERSION)
        self.assertEqual(self.digests(self.source), original)
        stamped = {
            "Info.plist",
            str(APP_PATH / "Info.plist"),
            str(APP_PATH / "PlugIns/OkouNotificationService.appex/Info.plist"),
            str(APP_PATH / "PlugIns/OkouWidgets.appex/Info.plist"),
            str(APP_PATH / "PlugIns/OkouShare.appex/Info.plist"),
            str(package_bundle.relative_to(self.source)),
            str(nested_bundle.relative_to(self.source)),
        }
        self.assertEqual(set(result["changedFiles"]), stamped)
        copied = self.digests(self.destination)
        # Compiled code, resources, symbols and unrelated bundles are untouched.
        self.assertEqual(
            {name: digest for name, digest in copied.items() if name not in stamped},
            {name: digest for name, digest in original.items() if name not in stamped},
        )
        for name in sorted(stamped - {"Info.plist"}):
            info = plistlib.loads((self.destination / name).read_bytes())
            self.assertEqual(info["CFBundleShortVersionString"], "1.3.0", name)
            # Only release identity bundles carry the build number.
            self.assertEqual(
                info["CFBundleVersion"], "1" if ".bundle/" in name else "42", name
            )
        properties = plistlib.loads((self.destination / "Info.plist").read_bytes())[
            "ApplicationProperties"
        ]
        self.assertEqual(properties["CFBundleShortVersionString"], "1.3.0")
        self.assertEqual(properties["CFBundleVersion"], "42")
        # The export is checked against the release, the source against its own build.
        self.invoke("verify-export", self.package(version="1.3.0"), version="1.3.0")
        self.assertIn(
            "wrong release identity",
            self.invoke("verify-export", self.package(), version="1.3.0", success=False),
        )
        self.assertIn(
            "numeric x.y.z",
            self.invoke(
                "prepare", self.work / "Invalid.xcarchive", version="1.3", success=False
            ),
        )

    def test_prepare_requires_shared_crash_reporting_configuration(self):
        for dsn in ("", "https://public@o1.ingest.us.sentry.io/99"):
            with self.subTest(dsn=dsn):
                write_plist(
                    self.extension / "Info.plist",
                    {**self.extension_info, "SentryDSN": dsn},
                )
                self.assertIn("Sentry DSN", self.invoke("prepare", success=False))
                self.assertFalse(self.destination.exists())

    def test_prepare_rejects_teamless_runtime_keychain_identity(self):
        write_plist(
            self.app / "Info.plist",
            {**self.info, "ClerkKeychainAccessGroup": "ai.okou.ios"},
        )
        self.assertIn(
            "signed shared storage identities", self.invoke("prepare", success=False)
        )

    def test_prepare_rejects_invalid_number_and_overwrite(self):
        for number in ("0", "10000", "1.2", "0001"):
            with self.subTest(number=number):
                self.invoke("prepare", build_number=number, success=False)
                self.assertFalse(self.destination.exists())
        self.destination.mkdir()
        self.assertIn("new destination", self.invoke("prepare", success=False))

    def test_prepare_rejects_simulator_and_wrong_release(self):
        for changes in (
            {"CFBundleSupportedPlatforms": ["iPhoneSimulator"]},
            {"CFBundleShortVersionString": "9.0.0"},
            {"CFBundleIdentifier": "unrelated.app"},
        ):
            with self.subTest(changes=changes):
                write_plist(self.app / "Info.plist", {**self.info, **changes})
                self.invoke("prepare", success=False)
                self.assertFalse(self.destination.exists())

    def test_prepare_rejects_inconsistent_archive_metadata(self):
        archive_info = plistlib.loads((self.source / "Info.plist").read_bytes())
        archive_info["ApplicationProperties"]["CFBundleVersion"] = "2"
        write_plist(self.source / "Info.plist", archive_info)
        self.assertIn("metadata disagree", self.invoke("prepare", success=False))

    def test_prepare_rejects_nested_app_and_escaping_symlink(self):
        extension = self.app / "PlugIns/Extension.appex"
        extension.mkdir(parents=True)
        self.assertIn("extension inventory", self.invoke("prepare", success=False))
        extension.rmdir()
        outside = self.work / "outside"
        outside.write_bytes(b"must not be changed")
        (self.app / "escape").symlink_to(outside)
        self.assertIn("symlink", self.invoke("prepare", success=False))
        self.assertEqual(outside.read_bytes(), b"must not be changed")

    def test_prepare_requires_the_widget_extension(self):
        for path in sorted(self.widgets.rglob("*"), reverse=True):
            path.unlink() if path.is_file() else path.rmdir()
        self.widgets.rmdir()
        self.assertIn("extension inventory", self.invoke("prepare", success=False))

    def test_prepare_rejects_a_widget_extension_of_another_release(self):
        for changes in (
            {"CFBundleIdentifier": "ai.okou.ios.other"},
            {"CFBundleVersion": "2"},
            {"CFBundleSupportedPlatforms": ["iPhoneSimulator"]},
            {"NSExtension": {"NSExtensionPointIdentifier": "com.apple.share-services"}},
        ):
            with self.subTest(changes=changes):
                write_plist(self.widgets / "Info.plist", {**self.widgets_info, **changes})
                self.invoke("prepare", success=False)
                self.assertFalse(self.destination.exists())

    def test_prepare_requires_single_web_link_sharing(self):
        attributes = self.share_info["NSExtension"]["NSExtensionAttributes"]
        rules = attributes["NSExtensionActivationRule"]
        key = "NSExtensionActivationSupportsWebURLWithMaxCount"
        for count in (None, 2):
            with self.subTest(count=count):
                if count is None:
                    del rules[key]
                else:
                    rules[key] = count
                write_plist(self.share / "Info.plist", self.share_info)
                self.assertIn(
                    "Unexpected extension configuration for OkouShare",
                    self.invoke("prepare", success=False),
                )

    def test_export_rejects_unsigned_or_mismatched_widget_extension(self):
        self.assertIn(
            "provisioning profile",
            self.invoke(
                "verify-export", self.package(widgets_signed=False), success=False
            ),
        )
        ipa = self.package(widgets_info={**self.widgets_info, "CFBundleVersion": "1"})
        self.assertIn("release identity", self.invoke("verify-export", ipa, success=False))

    def test_export_rejects_unsigned_or_mismatched_share_extension(self):
        self.assertIn(
            "provisioning profile",
            self.invoke(
                "verify-export", self.package(share_signed=False), success=False
            ),
        )
        ipa = self.package(share_info={**self.share_info, "CFBundleVersion": "1"})
        self.assertIn("release identity", self.invoke("verify-export", ipa, success=False))

    def test_export_allows_signing_bytes_but_not_recompiled_sections(self):
        executable = (self.app / "Okou").read_bytes() + b"new code signature"
        result = self.invoke("verify-export", self.package(executable))
        self.assertEqual(result["verifiedMachOFiles"], 4)
        ipa = self.package(compiled_executable(b"changed app code!"))
        self.assertIn(
            "compiled Mach-O", self.invoke("verify-export", ipa, success=False)
        )

    def test_export_rejects_recompiled_extension_code(self):
        ipa = self.package(
            extension_executable=compiled_executable(b"different extension code")
        )
        self.assertIn(
            "compiled Mach-O", self.invoke("verify-export", ipa, success=False)
        )

    def test_export_rejects_wrong_build_and_missing_signature(self):
        self.assertIn(
            "release identity",
            self.invoke("verify-export", self.package(build_number="1"), success=False),
        )
        self.assertIn(
            "provisioning profile",
            self.invoke("verify-export", self.package(signed=False), success=False),
        )

    def test_export_verifies_universal_binary_slices(self):
        slice_data = (self.app / "Okou").read_bytes()
        universal = (
            struct.pack(">7I", 0xCAFEBABE, 1, 0x100000C, 0, 28, len(slice_data), 0)
            + slice_data
        )
        (self.app / "Okou").write_bytes(universal)
        self.invoke("verify-export", self.package(universal))
        changed = bytearray(universal)
        changed[28 + 184] ^= 1
        self.assertIn(
            "compiled Mach-O",
            self.invoke("verify-export", self.package(changed), success=False),
        )

    def test_proof_mode_rejects_bad_archive_before_using_credentials(self):
        root = SCRIPT.parents[2]
        result = subprocess.run(
            [
                "bash",
                str(root / "ios/scripts/release-testflight.sh"),
                "--verify-archive",
                str(self.work / "missing"),
            ],
            cwd=root,
            env={
                **os.environ,
                "RUNNER_TEMP": str(self.work),
                "IOS_VERSION": (root / "ios/version.txt").read_text().strip(),
                "IOS_BUILD_NUMBER": "42",
                "IOS_DISTRIBUTION_P12_BASE64": "not-a-certificate",
                "IOS_DISTRIBUTION_P12_PASSWORD": "not-a-password",
                "IOS_PROVISIONING_PROFILE_BASE64": "not-a-profile",
                "IOS_NOTIFICATION_EXTENSION_PROFILE_BASE64": "not-an-extension-profile",
                "IOS_WIDGETS_EXTENSION_PROFILE_BASE64": "not-a-widgets-profile",
                "IOS_SHARE_EXTENSION_PROFILE_BASE64": "not-a-share-profile",
            },
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("xcarchive directory", result.stderr)
        self.assertNotIn("base64", result.stderr)


if __name__ == "__main__":
    unittest.main()
