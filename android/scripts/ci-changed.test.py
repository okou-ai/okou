"""Exercise change selection through real Git histories, including the whole merge group."""

import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("ci-changed.sh")


class ChangeSelectionTest(unittest.TestCase):
    def test_native_shared_and_renamed_inputs(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)

            def git(*args):
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()

            def write(path):
                target = root / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text("input")

            def commit():
                git("add", "--all")
                git("-c", "commit.gpgsign=false", "commit", "--quiet", "-m", "fixture")
                return git("rev-parse", "HEAD")

            def detect(base, event="merge_group", check=True):
                env = dict(os.environ, EVENT_NAME=event, MERGE_GROUP_BASE_SHA=base, PUSH_BEFORE_SHA=base)
                result = subprocess.run(["bash", str(SCRIPT)], cwd=root, env=env, text=True, capture_output=True)
                if check:
                    self.assertEqual(result.returncode, 0, result.stderr)
                return result

            def expect(base, needed, shallow="false", event="merge_group", play=None):
                self.assertEqual(
                    detect(base, event).stdout.splitlines(),
                    [f"needed={needed}", f"shallow-discovery={shallow}", f"play-needed={play or shallow}"],
                )

            git("init", "--quiet", "--initial-branch=main")
            git("config", "user.name", "Android CI Test")
            git("config", "user.email", "android-ci@example.invalid")
            write("unrelated.txt")
            base = commit()
            expect(base, "false")
            write("android/app/source.kt")
            first = commit()
            write("other.txt")
            commit()
            expect(base, "true")
            expect(first, "false")
            expect(base, "true", event="push")
            git("mv", "android/app/source.kt", "moved.kt")
            commit()
            expect(first, "true")
            for path in (
                "turbo/packages/ui/src/styles/globals.css",
                "turbo/apps/platform/src/views/css/index.css",
                "turbo/packages/api-contracts/src/contracts/billing.ts",
                "turbo/packages/api-contracts/src/validators/billing.ts",
                ".github/workflows/release-please.yml",
                ".github/scripts/checks/semgrep-results.py",
                ".github/scripts/release/publish-android-update.py",
                "docs/testing.md",
            ):
                with self.subTest(excluded=path):
                    current = git("rev-parse", "HEAD")
                    write(path)
                    commit()
                    expect(current, "false")
            for path in (
                "android/core/database/src/main/kotlin/Db.kt",
                "rust-toolchain.toml",
                "crates/Cargo.lock",
                "crates/Cargo.toml",
                "crates/okou-node-android/src/lib.rs",
                "crates/okou-node/src/node/iroh/endpoint.rs",
                "crates/ably-subscriber/src/connection/transport.rs",
                ".github/workflows/android-node.yml",
                ".node-version",
                "docs/android/android-development.md",
                "docs/docs.md",
                "mobile/design/principles.md",
                ".github/scripts/artifacts/sign-okou-android-apk.sh",
                ".github/scripts/checks/android_launcher.py",
                "turbo/packages/api-contracts/src/validators/fixtures/android-versions.json",
            ):
                with self.subTest(included=path):
                    current = git("rev-parse", "HEAD")
                    write(path)
                    commit()
                    expect(current, "true")
            for path in (
                ".github/workflows/android-release-apk.yml",
                ".github/scripts/artifacts/build-okou-android-aab.sh",
                ".github/scripts/artifacts/sign-okou-android-aab.sh",
                "android/app/src/play/kotlin/AppUpdateHost.kt",
                "android/app/src/apk/kotlin/AppUpdateHost.kt",
                "android/app/src/testPlay/kotlin/PlayConversationTest.kt",
                "android/app/src/main/kotlin/ai/okou/android/chat/ConversationUrlScanner.kt",
                "android/app/src/main/kotlin/ai/okou/android/chat/HistoryProjection.kt",
                "android/core/markdown/src/main/kotlin/ai/okou/android/chat/MarkdownDocument.kt",
                "android/core/network/src/main/kotlin/ai/okou/android/chat/TrustedPlatformUrls.kt",
                "android/feature/remote-devices/src/main/kotlin/ComputersCatalogBody.kt",
                "android/app/src/main/AndroidManifest.xml",
                "android/app/src/main/kotlin/ai/okou/android/MainActivity.kt",
                "android/app/src/main/kotlin/ai/okou/android/OkouApplication.kt",
                "android/app/src/main/kotlin/ai/okou/android/AppUpdateControls.kt",
                "android/feature/updates/src/main/AndroidManifest.xml",
                "android/feature/play-updates/src/main/kotlin/PlayUpdates.kt",
                "android/core/ui/src/main/kotlin/ai/okou/android/RequiredUpdateLayout.kt",
                "android/scripts/check-auth-manifest.py",
            ):
                with self.subTest(play=path):
                    current = git("rev-parse", "HEAD")
                    write(path)
                    commit()
                    expect(current, "true", play="true")
            for path in (
                "android/settings.gradle.kts", "android/app/build.gradle.kts",
                "android/app/gradle.properties", "android/core/api/build.gradle.kts",
                "android/core/api/gradle.properties", "android/gradle/libs.versions.toml",
                "android/gradle/wrapper/gradle-wrapper.jar", "android/gradlew",
                "android/version.txt", "android/ndk-version.txt", "android/scripts/version-code.sh",
                "android/scripts/ci-changed.sh", ".github/workflows/android.yml",
                ".github/scripts/checks/changed-base-ref.sh",
            ):
                with self.subTest(path=path):
                    current = git("rev-parse", "HEAD")
                    write(path)
                    commit()
                    expect(current, "true", "true")
                    expect(current, "true", "true", event="push")
            current = git("rev-parse", "HEAD")
            git("mv", "android/settings.gradle.kts", "renamed.txt")
            commit()
            expect(current, "true", "true")
            expect(base, "true", "true", event="workflow_dispatch")
            self.assertNotEqual(detect(base, "unsupported", check=False).returncode, 0)

            current = git("rev-parse", "HEAD")
            shared_font = "ios/Okou/Resources/Fonts/Fixture.ttf"
            write(shared_font)
            commit()
            git("sparse-checkout", "set", "--cone",
                ".github/actions/detect-release", ".github/scripts/checks", "android/scripts")
            self.assertFalse((root / shared_font).exists())
            expect(current, "true")


if __name__ == "__main__":
    unittest.main()
