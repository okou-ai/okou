"""Run the Android cache CLI against a file-backed S3 fixture."""

from datetime import datetime, timedelta, timezone
from email.utils import format_datetime
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("gradle-cache.py").resolve()

AWS = r'''#!/usr/bin/env python3
from datetime import datetime, timezone
import json, os, pathlib, shutil, sys

pathlib.Path("aws-called").touch()
args = sys.argv
def option(name):
    return args[args.index(name) + 1]

blob = pathlib.Path("store", option("--bucket"), option("--key"))
meta = blob.with_suffix(".json")
if os.getenv("DENY"):
    sys.exit("AccessDenied private-diagnostic")
if args[2] == "get-object":
    if not blob.exists():
        sys.exit("An error occurred (NoSuchKey) when calling the GetObject operation")
    end = int(option("--range").removeprefix("bytes=0-"))
    data = blob.read_bytes()[:end + 1]
    pathlib.Path(args[-1]).write_bytes(data)
    print(meta.read_text())
elif args[2] == "put-object":
    blob.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(option("--body"), blob)
    metadata = dict(pair.split("=", 1) for pair in option("--metadata").split(","))
    last_modified = datetime.now(timezone.utc).isoformat()
    meta.write_text(json.dumps({"LastModified": last_modified, "Metadata": metadata}))
    print("{}")
'''


class CacheTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        aws = self.root / "aws"
        aws.write_text(AWS)
        aws.chmod(0o755)
        self.wrapper = self.root / "android/gradle/wrapper/gradle-wrapper.properties"
        self.wrapper.parent.mkdir(parents=True)
        self.wrapper.write_text("distributionUrl=https\\://services.gradle.org/distributions/gradle-9.9.3-bin.zip\n")
        self.catalog = self.root / "android/gradle/libs.versions.toml"
        self.catalog.write_text(
            '[versions]\nrobolectric = "4.18.1"\n\n'
            '[libraries]\nrobolectric = { module = "org.robolectric:robolectric", version.ref = "robolectric" }\n'
        )
        self.home = self.root / "seed"
        self.m2 = self.root / "m2"
        self.runner_temp = self.root / "runner-temp"
        self.cache = Path("caches/9.9.3")
        self.transform = self.cache / "transforms" / ("a" * 32)
        self.binary = Path("wrapper/dists/gradle/bin/gradle")
        self.library = Path("caches/modules-2/files-2.1/lib.jar")
        self.metadata = Path("caches/modules-2/metadata-2.107/cache.bin")
        self.write_files(self.home, [
            self.binary, self.library, self.metadata, self.library.with_suffix(".lock"),
            self.binary.with_suffix(".lck"), self.metadata.with_name("gc.properties"),
            Path("gradle.properties"), Path("caches/build-cache-1/output"),
        ])
        (self.home / self.binary).chmod(0o755)

    def write_files(self, home, paths):
        for path in paths:
            (home / path).parent.mkdir(parents=True, exist_ok=True)
            (home / path).write_text("seed")

    def run_cli(self, action, home, *, status=0, **extra):
        output = self.root / "outputs"
        output.write_text("")
        env = dict(PATH=f"{self.root}:{os.environ['PATH']}", GRADLE_USER_HOME=str(home),
                   OKOU_M2_REPOSITORY=str(self.m2), RUNNER_TEMP=str(self.runner_temp),
                   RUNNER_OS="Linux", RUNNER_ARCH="X64", GITHUB_OUTPUT=str(output),
                   GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main",
                   GITHUB_JOB="instrumentation", SHARD_INDEX="0",
                   R2_ACCOUNT_ID="1" * 32, R2_BUCKET_NAME="dependencies-dev",
                   AWS_ACCESS_KEY_ID="id", AWS_SECRET_ACCESS_KEY="private-diagnostic", GRADLE_INPUTS="base")
        result = subprocess.run([sys.executable, "-I", SCRIPT, action], cwd=self.root,
                                env=env | extra, text=True, capture_output=True)
        self.assertEqual(result.returncode, status, result.stderr)
        combined = result.stdout + result.stderr
        for sensitive in ("private-diagnostic", "1" * 32, "dependencies-dev",
                          "r2.cloudflarestorage.com", "android-gradle-dependencies"):
            self.assertNotIn(sensitive, combined)
        outputs = dict(line.split("=", 1) for line in output.read_text().splitlines() if line)
        return outputs, result.stdout.strip(), result.stderr.strip()

    def invoke(self, action, home, *, status=0, **extra):
        outputs, stdout, _ = self.run_cli(action, home, status=status, **extra)
        if action == "publish":
            return stdout.startswith("Android dependencies: published R2 seed (")
        return outputs.get("refresh", "")

    def seed_path(self):
        wrapper = hashlib.sha256(self.wrapper.read_bytes()).hexdigest()
        return (self.root / "store/dependencies-dev/android-gradle-dependencies/dependencies-v2/Linux-X64"
                / f"{wrapper}.tar.zst")

    def unit_test_seed_path(self):
        wrapper = hashlib.sha256(self.wrapper.read_bytes()).hexdigest()
        return (self.root / "store/dependencies-dev/android-gradle-dependencies/unit-test-v1/Linux-X64"
                / f"{wrapper}.tar.zst")

    def robolectric_seed_path(self, version="4.18.1"):
        return (self.root / "store/dependencies-dev/android-gradle-dependencies/robolectric-v1/Linux-X64"
                / f"{version}.tar.zst")

    def seed(self):
        self.assertTrue(self.invoke("publish", self.home))
        blob = self.seed_path()
        self.assertTrue(blob.is_file())
        return blob

    def test_initialization_outputs_are_scoped_to_wrapper_and_classpath(self):
        included = {
            self.cache / "kotlin-dsl/scripts/key/classes/Script.class",
            self.cache / "kotlin-dsl/accessors/key/classes/Accessor.class",
            self.transform / "metadata.bin",
            self.transform / "results.bin",
            self.transform / "transformed/.gradle-instrumented-classpath.marker",
            self.transform / "transformed/instrumented/plugin.jar",
        }
        self.write_files(self.home, included | {
            self.cache / "kotlin-dsl/scripts/.internal/locks/cache.lock",
            self.cache / "fileHashes/fileHashes.bin",
            self.cache / "transforms" / ("b" * 32) / "transformed/snapshot.bin",
            Path("caches/9.8.0/kotlin-dsl/scripts/old/Script.class"),
        })
        self.seed()
        for event, inputs, refresh in [("push", "base", ""), ("merge_group", "next", "true")]:
            target = self.root / event
            self.assertEqual(self.invoke("restore", target, GITHUB_EVENT_NAME=event, GRADLE_INPUTS=inputs), refresh)
            self.assertEqual({p.relative_to(target) for p in target.rglob("*") if p.is_file()},
                             included | {self.binary, self.library, self.metadata})

        occupied = self.root / "occupied"
        self.write_files(occupied, [self.cache / "local.bin"])
        self.assertFalse(self.invoke("restore", occupied))
        self.assertEqual((occupied / self.cache / "local.bin").read_text(), "seed")
        self.assertFalse((occupied / self.transform).exists())
        self.assertTrue((occupied / self.library).exists())

    def test_refresh_rebuilds_initialization_outputs_without_stale_transforms(self):
        files = ["metadata.bin", "results.bin", "transformed/.gradle-instrumented-classpath.marker"]
        self.write_files(self.home, [self.transform / file for file in files])
        blob = self.seed()
        writer = self.root / "writer"
        self.assertEqual(self.invoke("restore", writer, GRADLE_INPUTS="next"), "true")
        self.assertTrue((writer / self.library).is_file())
        self.assertFalse((writer / self.cache).exists())

        blob.with_suffix(".json").write_text(json.dumps({"Metadata": {"inputs": "base"}}))
        aging = self.root / "aging"
        self.assertEqual(self.invoke("restore", aging), "true")
        self.assertTrue((aging / self.library).is_file())
        self.assertFalse((aging / self.cache).exists())

        fresh = self.cache / "transforms" / ("c" * 32)
        self.write_files(writer, [fresh / file for file in files])
        self.assertTrue(self.invoke("publish", writer, GRADLE_INPUTS="next"))
        reader = self.root / "reader"
        self.assertFalse(self.invoke("restore", reader, GRADLE_INPUTS="next"))
        self.assertTrue((reader / fresh / "results.bin").is_file())
        self.assertFalse((reader / self.transform).exists())

    def test_reuse_refresh_and_wrapper_scoping(self):
        outputs, stdout, _ = self.run_cli("restore", self.root / "first")
        self.assertEqual(outputs, {"refresh": "true", "inputs": "base"})
        self.assertRegex(stdout, r"^Android dependencies: no R2 seed \(transfer_ms=\d+ total_ms=\d+\)$")

        self.seed()

        restored = self.root / "restored"
        (restored / "wrapper/dists").mkdir(parents=True)
        (restored / "caches/modules-2").mkdir(parents=True)
        outputs, stdout, _ = self.run_cli("restore", restored)
        self.assertEqual(outputs, {})
        self.assertRegex(
            stdout,
            r"^Android dependencies: exact R2 hit \(transfer_ms=\d+ extract_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
        )
        self.assertEqual({p.relative_to(restored) for p in restored.rglob("*") if p.is_file()},
                         {self.binary, self.library, self.metadata})
        self.assertTrue(os.access(restored / self.binary, os.X_OK))

        newer = self.root / "newer"
        outputs, stdout, _ = self.run_cli("restore", newer, GRADLE_INPUTS="next")
        self.assertEqual(outputs, {"refresh": "true", "inputs": "next"})
        self.assertRegex(
            stdout,
            r"^Android dependencies: compatible R2 hit \(transfer_ms=\d+ extract_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
        )
        self.assertEqual((newer / self.library).read_text(), "seed")
        (newer / self.library).write_text("winner")
        self.assertTrue(self.invoke("publish", newer, GRADLE_INPUTS=outputs["inputs"]))

        outputs, stdout, _ = self.run_cli("restore", self.root / "final", GRADLE_INPUTS="next")
        self.assertEqual(outputs, {})
        self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit ("))
        self.assertEqual((self.root / "final" / self.library).read_text(), "winner")

        # Wrapper change scopes R2 keys independently and misses cleanly.
        self.wrapper.write_text("different distribution")
        outputs, stdout, _ = self.run_cli("restore", self.root / "different")
        self.assertEqual(outputs, {"refresh": "true", "inputs": "base"})
        self.assertRegex(stdout, r"^Android dependencies: no R2 seed \(transfer_ms=\d+ total_ms=\d+\)$")

    def test_proactive_age_refresh_before_lifecycle_expiry(self):
        blob = self.seed()
        meta = blob.with_suffix(".json")
        now = datetime.now(timezone.utc)

        for label, last_modified in [
            ("fresh-iso", (now - timedelta(days=6, hours=23)).isoformat()),
            ("fresh-iso-z", (now - timedelta(days=3)).strftime("%Y-%m-%dT%H:%M:%SZ")),
            ("fresh-rfc1123", format_datetime(now - timedelta(days=1), usegmt=True)),
        ]:
            with self.subTest(case=label):
                meta.write_text(json.dumps({"LastModified": last_modified, "Metadata": {"inputs": "base"}}))
                target = self.root / label
                outputs, stdout, _ = self.run_cli("restore", target)
                self.assertEqual(outputs, {})
                self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit ("))
                self.assertEqual((target / self.library).read_text(), "seed")

        for label, record in [
            ("aging-iso", {"LastModified": (now - timedelta(days=7, minutes=1)).isoformat(), "Metadata": {"inputs": "base"}}),
            ("aging-rfc1123", {"LastModified": format_datetime(now - timedelta(days=8), usegmt=True), "Metadata": {"inputs": "base"}}),
            ("missing-last-modified", {"Metadata": {"inputs": "base"}}),
            ("invalid-last-modified", {"LastModified": "not-a-timestamp", "Metadata": {"inputs": "base"}}),
            ("naive-last-modified", {"LastModified": "2026-12-14T10:00:00", "Metadata": {"inputs": "base"}}),
        ]:
            with self.subTest(case=label):
                meta.write_text(json.dumps(record))
                target = self.root / label
                outputs, stdout, _ = self.run_cli("restore", target)
                self.assertEqual(outputs, {"refresh": "true", "inputs": "base"})
                self.assertRegex(
                    stdout,
                    r"^Android dependencies: aging R2 hit \(transfer_ms=\d+ extract_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
                )
                self.assertEqual((target / self.library).read_text(), "seed")

        # Republishing after an aging hit refreshes LastModified so the next restore is an exact hit.
        self.assertTrue(self.invoke("publish", self.home))
        renewed = self.root / "renewed"
        outputs, stdout, _ = self.run_cli("restore", renewed)
        self.assertEqual(outputs, {})
        self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit ("))

    def test_preserved_restore_inputs_survives_generated_files_and_yields_exact_hit(self):
        self.invoke("publish", self.home, GRADLE_INPUTS="drifted-post-build")
        writer_home = self.root / "writer"
        clean_inputs = "a" * 64
        outputs, stdout, _ = self.run_cli("restore", writer_home, GRADLE_INPUTS=clean_inputs)
        self.assertTrue(stdout.startswith("Android dependencies: compatible R2 hit ("))
        self.assertEqual(outputs, {"refresh": "true", "inputs": clean_inputs})
        # Simulate Gradle creating ignored project files before publication.
        generated = self.root / "android/.gradle/9.9.3/fileHashes/fileHashes.bin"
        generated.parent.mkdir(parents=True)
        generated.write_text("generated-during-build")
        pub_outputs, pub_stdout, _ = self.run_cli(
            "publish", writer_home, GRADLE_INPUTS=outputs["inputs"]
        )
        self.assertEqual(pub_outputs, {})
        self.assertRegex(
            pub_stdout,
            r"^Android dependencies: published R2 seed \(archive_ms=\d+ validate_ms=\d+ upload_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
        )
        next_clean = self.root / "clean-reader"
        next_outputs, next_stdout, _ = self.run_cli("restore", next_clean, GRADLE_INPUTS=clean_inputs)
        self.assertEqual(next_outputs, {})
        self.assertTrue(next_stdout.startswith("Android dependencies: exact R2 hit ("))
        changed_inputs = "b" * 64
        changed_home = self.root / "changed-reader"
        changed_outputs, changed_stdout, _ = self.run_cli("restore", changed_home, GRADLE_INPUTS=changed_inputs)
        self.assertTrue(changed_stdout.startswith("Android dependencies: compatible R2 hit ("))
        self.assertEqual(changed_outputs, {"refresh": "true", "inputs": changed_inputs})

    def test_invalid_inputs_rejected_without_output_or_upload(self):
        for bad in ("", "base\ninjected=1", "bad,comma", "bad=equals", "has space"):
            with self.subTest(inputs=bad):
                outputs, stdout, _ = self.run_cli("restore", self.root / "bad-restore", GRADLE_INPUTS=bad)
                self.assertEqual(outputs, {})
                self.assertIn("::warning::Android dependency cache restore skipped (ValueError;", stdout)
                outputs, stdout, _ = self.run_cli("publish", self.home, GRADLE_INPUTS=bad)
                self.assertEqual(outputs, {})
                self.assertIn("::warning::Android dependency cache publish skipped (ValueError;", stdout)
        self.assertFalse((self.root / "aws-called").exists())

    def test_phase_timings_helper_ms_and_failure_diagnostics(self):
        blob = self.seed()
        archive_bytes = blob.stat().st_size

        # Restore with valid helper fetch timing includes helper_ms and adds it to total_ms.
        with_helper = self.root / "with-helper"
        outputs, stdout, _ = self.run_cli("restore", with_helper, GRADLE_CACHE_HELPER_FETCH_MS="420")
        self.assertEqual(outputs, {})
        match = re.fullmatch(
            r"Android dependencies: exact R2 hit \(helper_ms=(\d+) transfer_ms=(\d+) "
            r"extract_ms=(\d+) total_ms=(\d+) bytes=(\d+) files=(\d+)\)",
            stdout,
        )
        self.assertIsNotNone(match, stdout)
        self.assertEqual(int(match.group(1)), 420)
        self.assertGreaterEqual(int(match.group(4)), 420)
        self.assertEqual(int(match.group(5)), archive_bytes)
        self.assertEqual(int(match.group(6)), 3)

        # Malformed optional helper timing must not abort a valid cache restore.
        bad_helper = self.root / "bad-helper"
        outputs, stdout, _ = self.run_cli("restore", bad_helper, GRADLE_CACHE_HELPER_FETCH_MS="not-a-number")
        self.assertEqual(outputs, {})
        self.assertNotIn("helper_ms=", stdout)
        self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit (transfer_ms="))

        # Publish ignores GRADLE_CACHE_HELPER_FETCH_MS.
        pub_outputs, pub_stdout, _ = self.run_cli(
            "publish", self.home, GRADLE_CACHE_HELPER_FETCH_MS="999"
        )
        self.assertEqual(pub_outputs, {})
        self.assertTrue(pub_stdout.startswith("Android dependencies: published R2 seed ("))
        self.assertNotIn("helper_ms=", pub_stdout)

        # Corrupt archive logs safe numeric timings and emits refresh=true + inputs.
        blob.write_bytes(b"corrupt-archive")
        bad_target = self.root / "bad-archive"
        outputs, stdout, _ = self.run_cli("restore", bad_target, GRADLE_CACHE_HELPER_FETCH_MS="150")
        self.assertEqual(outputs, {"refresh": "true", "inputs": "base"})
        self.assertRegex(
            stdout,
            r"^::warning::Android dependency cache restore skipped "
            r"\((ValueError|ReadError); helper_ms=150 transfer_ms=\d+ extract_ms=\d+ total_ms=\d+ bytes=\d+\)$",
        )

    def test_require_development_configuration_before_any_transfer(self):
        for settings in (dict(R2_BUCKET_NAME="dependencies-prod"), dict(R2_BUCKET_NAME=""),
                         dict(R2_ACCOUNT_ID=""), dict(AWS_ACCESS_KEY_ID=""),
                         dict(AWS_SECRET_ACCESS_KEY="")):
            with self.subTest(field=next(iter(settings))):
                self.assertFalse(self.invoke("restore", self.root / "cold", status=1, **settings))
                self.assertFalse(self.invoke("publish", self.home, status=1, **settings))
                self.assertFalse((self.root / "aws-called").exists())

    def test_unusable_refresh_preserves_the_previous_seed(self):
        self.seed()
        (self.home / self.library).write_text("replacement")
        link = self.home / self.library.with_name("alias.jar")
        link.symlink_to(self.library.name)
        self.assertFalse(self.invoke("publish", self.home))
        link.unlink()
        marker = self.transform / "transformed/.gradle-instrumented-classpath.marker"
        self.write_files(self.home, [marker])
        self.assertFalse(self.invoke("publish", self.home))
        (self.home / marker).unlink()
        # Only excluded gc.properties remains in the metadata directory.
        (self.home / self.metadata).unlink()
        self.assertFalse(self.invoke("publish", self.home))
        reader = self.root / "reader"
        self.assertFalse(self.invoke("restore", reader, GITHUB_EVENT_NAME="pull_request"))
        self.assertEqual((reader / self.library).read_text(), "seed")

    def test_unavailable_cache_and_untrusted_writers(self):
        self.assertFalse(self.invoke("restore", self.root / "cold", DENY="1"))
        for settings in (dict(GITHUB_EVENT_NAME="pull_request"), dict(GITHUB_EVENT_NAME="merge_group"),
                         dict(SHARD_INDEX="1"),
                         dict(GITHUB_REF="refs/heads/feature"), dict(DENY="1")):
            self.assertFalse(self.invoke("publish", self.home, **settings))
        self.assertFalse((self.root / "store").exists())
        self.assertEqual(self.invoke("restore", self.root / "reader"), "true")

    def test_occupied_gradle_home_and_invalid_contents_never_reach_gradle(self):
        self.seed()
        (self.root / "aws-called").unlink()
        self.assertFalse(self.invoke("restore", self.home))
        self.assertFalse((self.root / "aws-called").exists())
        self.assertEqual((self.home / self.library).read_text(), "seed")

        (self.home / "wrapper/dists/link").symlink_to(self.root)
        self.write_files(self.home, [self.transform / "metadata.bin", self.transform / "results.bin",
                                     self.cache / "fileHashes/fileHashes.bin",
                                     Path("caches/9.8.0/kotlin-dsl/scripts/old/Script.class")])
        for entry in ("gradle.properties", "wrapper/dists/link", str(self.transform),
                      "caches/9.9.3/fileHashes", "caches/9.8.0/kotlin-dsl"):
            bad_archive = self.root / "bad.tar.zst"
            subprocess.run(["tar", "--zstd", "-cf", bad_archive, self.library, self.metadata, self.binary, entry],
                           cwd=self.home, check=True)
            bad_blob = self.seed_path()
            bad_blob.write_bytes(bad_archive.read_bytes())
            bad_blob.with_suffix(".json").write_text(json.dumps({
                "LastModified": datetime.now(timezone.utc).isoformat(),
                "Metadata": {"inputs": "base"},
            }))
            case_target = self.root / f"target-{entry.replace('/', '-')}"
            self.assertEqual(self.invoke("restore", case_target), "true")
            self.assertEqual(list(case_target.iterdir()), [])

    def test_unit_test_and_robolectric_seeds_lifecycle_and_job_scoping(self):
        self.seed()

        # Cold main feature-tests restore does not schedule or race initial seed publication.
        cold_feat_home = self.root / "main-feature-tests-cold"
        cold_feat_m2 = self.root / "main-feature-m2-cold"
        cold_feat_tmp = self.root / "main-feature-tmp-cold"
        cold_feat_out, _, _ = self.run_cli(
            "restore", cold_feat_home, GITHUB_JOB="feature-tests",
            OKOU_M2_REPOSITORY=str(cold_feat_m2), RUNNER_TEMP=str(cold_feat_tmp),
        )
        self.assertEqual(cold_feat_out, {})
        self.write_files(
            cold_feat_m2,
            [Path("org/robolectric/android-all-instrumented/12.1-robolectric-8229987-i7/android-all-instrumented-12.1-robolectric-8229987-i7.jar")],
        )
        (self.root / "aws-called").unlink(missing_ok=True)
        _, cold_feat_pub, _ = self.run_cli(
            "publish-test", cold_feat_home, GITHUB_JOB="feature-tests",
            OKOU_M2_REPOSITORY=str(cold_feat_m2), RUNNER_TEMP=str(cold_feat_tmp),
            GRADLE_INPUTS="base", GRADLE_TEST_REFRESH="true", ROBOLECTRIC_REFRESH="true",
        )
        self.assertIn("Android unit-test dependencies: seeds up to date (", cold_feat_pub)
        self.assertFalse((self.root / "aws-called").exists())

        # First main module-tests restore hits dependencies-v2 and schedules both overlays.
        module_home = self.root / "main-module-tests-1"
        module_m2 = self.root / "main-m2-1"
        module_tmp = self.root / "main-tmp-1"
        outputs, stdout, _ = self.run_cli(
            "restore", module_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(module_m2),
            RUNNER_TEMP=str(module_tmp),
        )
        self.assertEqual(outputs, {
            "test-refresh": "true",
            "test-inputs": "base",
            "robolectric-refresh": "true",
        })
        self.assertIn("Android dependencies: exact R2 hit (", stdout)
        self.assertIn("Android unit-test dependencies: no R2 seed (", stdout)
        self.assertIn("Android Robolectric SDKs: no R2 seed (", stdout)

        # Simulate check.sh --ci-module-tests resolving unit-test Gradle deps and Robolectric SDK 35.
        unit_jar = Path("caches/modules-2/files-2.1/org.robolectric/nativeruntime-dist-compat/1.0.20/aaaa/nativeruntime-dist-compat-1.0.20.jar")
        self.write_files(module_home, [unit_jar, unit_jar.with_suffix(".lock")])
        sdk35_dir = Path("org/robolectric/android-all-instrumented/15-robolectric-14663667-2-i7")
        sdk35_files = [
            sdk35_dir / "android-all-instrumented-15-robolectric-14663667-2-i7.jar",
            sdk35_dir / "android-all-instrumented-15-robolectric-14663667-2-i7.jar.sha512",
            sdk35_dir / "android-all-instrumented-15-robolectric-14663667-2-i7.pom",
            sdk35_dir / "android-all-instrumented-15-robolectric-14663667-2-i7.pom.sha512",
        ]
        self.write_files(module_m2, sdk35_files + [Path(".robolectric-download-lock")])

        pub_out, pub_stdout, _ = self.run_cli(
            "publish-test", module_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(module_m2),
            RUNNER_TEMP=str(module_tmp), GRADLE_INPUTS=outputs["test-inputs"],
            GRADLE_TEST_REFRESH=outputs["test-refresh"],
            ROBOLECTRIC_REFRESH=outputs["robolectric-refresh"],
        )
        self.assertEqual(pub_out, {})
        self.assertIn("Android unit-test dependencies: published R2 seed (", pub_stdout)
        self.assertIn("files=1)", pub_stdout)
        self.assertIn("Android Robolectric SDKs: published R2 seed (", pub_stdout)
        self.assertIn("files=4)", pub_stdout)
        self.assertTrue(self.unit_test_seed_path().is_file())
        self.assertTrue(self.robolectric_seed_path("4.18.1").is_file())

        # Job-scoped parallel restore:
        # - app-jvm-tests, module-tests & feature-tests get all three seeds
        # - lint gets dependencies-v2 + unit-test-v1 only (no Robolectric SDKs)
        # - release-smoke-apk, release-smoke-aab & instrumentation get dependencies-v2 only
        for job, wants_unit, wants_robo in [
            ("app-jvm-tests", True, True),
            ("module-tests", True, True),
            ("feature-tests", True, True),
            ("lint", True, False),
            ("release-smoke-aab", False, False),
            ("release-smoke-apk", False, False),
            ("instrumentation", False, False),
        ]:
            with self.subTest(job=job):
                target_home = self.root / f"job-{job}-home"
                target_m2 = self.root / f"job-{job}-m2"
                target_tmp = self.root / f"job-{job}-tmp"
                out, text, _ = self.run_cli(
                    "restore", target_home, GITHUB_EVENT_NAME="pull_request", GITHUB_JOB=job,
                    OKOU_M2_REPOSITORY=str(target_m2), RUNNER_TEMP=str(target_tmp),
                )
                self.assertEqual(out, {})
                self.assertTrue((target_home / self.library).is_file())
                self.assertEqual((target_home / unit_jar).is_file(), wants_unit)
                self.assertEqual((target_m2 / sdk35_files[0]).is_file(), wants_robo)
                self.assertEqual("Android unit-test dependencies: exact R2 hit (" in text, wants_unit)
                self.assertEqual("Android Robolectric SDKs: exact R2 hit (" in text, wants_robo)

        # Steady-state main module-tests with no changes skips publish-test without touching AWS.
        steady_home = self.root / "main-module-tests-steady"
        steady_m2 = self.root / "main-m2-steady"
        steady_tmp = self.root / "main-tmp-steady"
        steady_out, _, _ = self.run_cli(
            "restore", steady_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(steady_m2),
            RUNNER_TEMP=str(steady_tmp),
        )
        self.assertEqual(steady_out, {})
        (self.root / "aws-called").unlink(missing_ok=True)
        _, noop_stdout, _ = self.run_cli(
            "publish-test", steady_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(steady_m2),
            RUNNER_TEMP=str(steady_tmp), GRADLE_INPUTS="", GRADLE_TEST_REFRESH="",
            ROBOLECTRIC_REFRESH="",
        )
        self.assertIn("Android unit-test dependencies: seeds up to date (", noop_stdout)
        self.assertFalse((self.root / "aws-called").exists())

        # Adding a new Robolectric SDK JAR during main feature-tests auto-republishes
        # robolectric-v1 with both restored and newly resolved JARs, while ignoring
        # unit-test refresh flags and skipping AWS when no new JARs appear.
        feat_home = self.root / "main-feature-tests-steady"
        feat_m2 = self.root / "main-feature-m2-steady"
        feat_tmp = self.root / "main-feature-tmp-steady"
        feat_out, _, _ = self.run_cli(
            "restore", feat_home, GITHUB_JOB="feature-tests",
            OKOU_M2_REPOSITORY=str(feat_m2), RUNNER_TEMP=str(feat_tmp),
        )
        self.assertEqual(feat_out, {})
        (self.root / "aws-called").unlink(missing_ok=True)
        _, feat_noop, _ = self.run_cli(
            "publish-test", feat_home, GITHUB_JOB="feature-tests",
            OKOU_M2_REPOSITORY=str(feat_m2), RUNNER_TEMP=str(feat_tmp),
            GRADLE_INPUTS="base", GRADLE_TEST_REFRESH="true", ROBOLECTRIC_REFRESH="true",
        )
        self.assertIn("Android unit-test dependencies: seeds up to date (", feat_noop)
        self.assertFalse((self.root / "aws-called").exists())

        sdk32_jar = Path("org/robolectric/android-all-instrumented/12.1-robolectric-8229987-i7/android-all-instrumented-12.1-robolectric-8229987-i7.jar")
        self.write_files(feat_m2, [sdk32_jar])
        unit_seed_before = self.unit_test_seed_path().read_bytes()
        _, feat_auto, _ = self.run_cli(
            "publish-test", feat_home, GITHUB_JOB="feature-tests",
            OKOU_M2_REPOSITORY=str(feat_m2), RUNNER_TEMP=str(feat_tmp),
            GRADLE_INPUTS="base", GRADLE_TEST_REFRESH="true", ROBOLECTRIC_REFRESH="true",
        )
        self.assertIn("Android Robolectric SDKs: published R2 seed (", feat_auto)
        self.assertIn("files=5)", feat_auto)
        self.assertNotIn("Android unit-test dependencies: published", feat_auto)
        self.assertEqual(self.unit_test_seed_path().read_bytes(), unit_seed_before)

        # Adding another new Robolectric SDK JAR during main module-tests also auto-republishes.
        sdk28_jar = Path("org/robolectric/android-all-instrumented/9-robolectric-4913185-2-i7/android-all-instrumented-9-robolectric-4913185-2-i7.jar")
        steady2_home = self.root / "main-module-tests-steady2"
        steady2_m2 = self.root / "main-m2-steady2"
        steady2_tmp = self.root / "main-tmp-steady2"
        self.run_cli(
            "restore", steady2_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(steady2_m2),
            RUNNER_TEMP=str(steady2_tmp),
        )
        self.write_files(steady2_m2, [sdk28_jar])
        _, auto_stdout, _ = self.run_cli(
            "publish-test", steady2_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(steady2_m2),
            RUNNER_TEMP=str(steady2_tmp), GRADLE_INPUTS="", GRADLE_TEST_REFRESH="",
            ROBOLECTRIC_REFRESH="",
        )
        self.assertIn("Android Robolectric SDKs: published R2 seed (", auto_stdout)
        self.assertIn("files=6)", auto_stdout)
        check_m2 = self.root / "check-sdk32-m2"
        self.run_cli(
            "restore", self.root / "check-sdk32-home", GITHUB_EVENT_NAME="pull_request",
            GITHUB_JOB="app-jvm-tests", OKOU_M2_REPOSITORY=str(check_m2),
        )
        self.assertTrue((check_m2 / sdk35_files[0]).is_file())
        self.assertTrue((check_m2 / sdk32_jar).is_file())
        self.assertTrue((check_m2 / sdk28_jar).is_file())

    def test_unit_test_refresh_rebuilds_clean_delta_and_guards_cold_base(self):
        self.seed()
        stale_jar = Path("caches/modules-2/files-2.1/org.example/stale/1.0/1111/stale-1.0.jar")
        fresh_jar = Path("caches/modules-2/files-2.1/org.example/fresh/2.0/2222/fresh-2.0.jar")

        # Populate initial unit-test-v1 with stale_jar.
        b1_home, b1_m2, b1_tmp = self.root / "b1", self.root / "b1-m2", self.root / "b1-tmp"
        out1, _, _ = self.run_cli(
            "restore", b1_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(b1_m2),
            RUNNER_TEMP=str(b1_tmp),
        )
        self.write_files(b1_home, [stale_jar])
        self.run_cli(
            "publish-test", b1_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(b1_m2),
            RUNNER_TEMP=str(b1_tmp), GRADLE_INPUTS=out1["test-inputs"],
            GRADLE_TEST_REFRESH=out1["test-refresh"],
        )

        # On inputs change: PR reader reuses compatible unit-test-v1, while main module-tests skips
        # unpacking the stale overlay so obsolete unit-test JARs do not accumulate.
        pr_home = self.root / "pr-compat"
        self.run_cli(
            "restore", pr_home, GITHUB_EVENT_NAME="pull_request", GITHUB_JOB="app-jvm-tests",
            GRADLE_INPUTS="next", OKOU_M2_REPOSITORY=str(self.root / "pr-m2"),
        )
        self.assertTrue((pr_home / stale_jar).is_file())

        b2_home, b2_m2, b2_tmp = self.root / "b2", self.root / "b2-m2", self.root / "b2-tmp"
        out2, b2_stdout, _ = self.run_cli(
            "restore", b2_home, GITHUB_JOB="module-tests", GRADLE_INPUTS="next",
            OKOU_M2_REPOSITORY=str(b2_m2), RUNNER_TEMP=str(b2_tmp),
        )
        self.assertEqual(out2.get("test-refresh"), "true")
        self.assertEqual(out2.get("test-inputs"), "next")
        self.assertIn("Android unit-test dependencies: compatible R2 seed skipped for refresh (", b2_stdout)
        self.assertFalse((b2_home / stale_jar).exists())
        self.write_files(b2_home, [fresh_jar])
        self.run_cli(
            "publish-test", b2_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(b2_m2),
            RUNNER_TEMP=str(b2_tmp), GRADLE_INPUTS=out2["test-inputs"],
            GRADLE_TEST_REFRESH=out2["test-refresh"],
        )

        reader = self.root / "after-refresh"
        self.run_cli(
            "restore", reader, GITHUB_EVENT_NAME="pull_request", GITHUB_JOB="lint",
            GRADLE_INPUTS="next", OKOU_M2_REPOSITORY=str(self.root / "after-m2"),
        )
        self.assertTrue((reader / fresh_jar).is_file())
        self.assertFalse((reader / stale_jar).exists())

        # Cold wrapper change (dependencies-v2 miss) must not schedule unit-test-v1 publish
        # without a base manifest, while robolectric-v1 (version-scoped) still restores.
        sdk_jar = Path("org/robolectric/android-all-instrumented/15-robolectric-14663667-2-i7/android-all-instrumented-15-robolectric-14663667-2-i7.jar")
        self.write_files(b2_m2, [sdk_jar])
        self.run_cli(
            "publish-test", b2_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(b2_m2),
            RUNNER_TEMP=str(b2_tmp), ROBOLECTRIC_REFRESH="true",
        )
        self.wrapper.write_text("distributionUrl=https\\://services.gradle.org/distributions/gradle-9.10.0-bin.zip\n")
        cold_home, cold_m2, cold_tmp = self.root / "cold-wrap", self.root / "cold-m2", self.root / "cold-tmp"
        cold_out, _, _ = self.run_cli(
            "restore", cold_home, GITHUB_JOB="module-tests", GRADLE_INPUTS="next",
            OKOU_M2_REPOSITORY=str(cold_m2), RUNNER_TEMP=str(cold_tmp),
        )
        self.assertEqual(cold_out.get("refresh"), "true")
        self.assertNotIn("test-refresh", cold_out)
        self.assertTrue((cold_m2 / sdk_jar).is_file())

        # Bumping robolectric version scopes robolectric-v1 cleanly to the new version key.
        self.catalog.write_text('[versions]\nrobolectric = "4.19.0"\n')
        bump_m2 = self.root / "bump-m2"
        bump_out, bump_stdout, _ = self.run_cli(
            "restore", self.root / "bump-home", GITHUB_JOB="module-tests", GRADLE_INPUTS="next",
            OKOU_M2_REPOSITORY=str(bump_m2), RUNNER_TEMP=str(self.root / "bump-tmp"),
        )
        self.assertEqual(bump_out.get("robolectric-refresh"), "true")
        self.assertIn("Android Robolectric SDKs: no R2 seed (", bump_stdout)
        self.assertFalse((bump_m2 / sdk_jar).exists())

    def test_publish_test_security_validation_and_occupied_m2(self):
        self.seed()
        # Unauthorized callers must never write test seeds.
        (self.root / "aws-called").unlink(missing_ok=True)
        for settings in (
            dict(GITHUB_EVENT_NAME="pull_request", GITHUB_JOB="module-tests"),
            dict(GITHUB_EVENT_NAME="merge_group", GITHUB_JOB="module-tests"),
            dict(GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/feature", GITHUB_JOB="module-tests"),
            dict(GITHUB_EVENT_NAME="pull_request", GITHUB_JOB="feature-tests"),
            dict(GITHUB_EVENT_NAME="merge_group", GITHUB_JOB="feature-tests"),
            dict(GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/feature", GITHUB_JOB="feature-tests"),
            dict(GITHUB_EVENT_NAME="push", GITHUB_JOB="app-jvm-tests"),
            dict(GITHUB_EVENT_NAME="push", GITHUB_JOB="instrumentation"),
        ):
            _, stdout, _ = self.run_cli(
                "publish-test", self.home, GRADLE_TEST_REFRESH="true",
                ROBOLECTRIC_REFRESH="true", **settings,
            )
            self.assertIn("Android unit-test dependency cache publish skipped (ValueError;", stdout)
        self.assertFalse((self.root / "aws-called").exists())

        # Publish valid robolectric-v1, then verify invalid archive and occupied M2_REPO handling.
        sdk_jar = Path("org/robolectric/android-all-instrumented/15-robolectric-14663667-2-i7/android-all-instrumented-15-robolectric-14663667-2-i7.jar")
        valid_m2 = self.root / "valid-m2"
        self.write_files(valid_m2, [sdk_jar])
        self.run_cli(
            "publish-test", self.home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(valid_m2),
            ROBOLECTRIC_REFRESH="true",
        )
        self.assertTrue(self.robolectric_seed_path("4.18.1").is_file())

        # Transient R2 error during restore must not write ROBOLECTRIC_MANIFEST or trigger
        # an unnecessary robolectric-v1 republish during publish-test.
        err_home, err_m2, err_tmp = self.root / "err-home", self.root / "err-m2", self.root / "err-tmp"
        err_out, err_stdout, _ = self.run_cli(
            "restore", err_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(err_m2),
            RUNNER_TEMP=str(err_tmp), DENY="1",
        )
        self.assertEqual(err_out, {})
        self.assertIn("Android Robolectric cache restore skipped (CalledProcessError;", err_stdout)
        self.write_files(err_m2, [sdk_jar])
        (self.root / "aws-called").unlink(missing_ok=True)
        _, err_pub_stdout, _ = self.run_cli(
            "publish-test", err_home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(err_m2),
            RUNNER_TEMP=str(err_tmp), GRADLE_INPUTS="", GRADLE_TEST_REFRESH="",
            ROBOLECTRIC_REFRESH="",
        )
        self.assertIn("Android unit-test dependencies: seeds up to date (", err_pub_stdout)
        self.assertFalse((self.root / "aws-called").exists())

        # Symlink inside M2_REPO fails validation before upload and preserves prior seed.
        bad_m2 = self.root / "bad-m2"
        self.write_files(bad_m2, [sdk_jar])
        (bad_m2 / sdk_jar.with_name("bad.jar")).symlink_to(self.root)
        _, bad_pub, _ = self.run_cli(
            "publish-test", self.home, GITHUB_JOB="module-tests", OKOU_M2_REPOSITORY=str(bad_m2),
            ROBOLECTRIC_REFRESH="true",
        )
        self.assertIn("Android Robolectric cache publish skipped (ValueError;", bad_pub)

        # Occupied M2_REPO preserves existing file and still restores Gradle dependencies-v2.
        occ_home = self.root / "occ-m2-home"
        occ_m2 = self.root / "occ-m2"
        self.write_files(occ_m2, [sdk_jar])
        (occ_m2 / sdk_jar).write_text("existing-local")
        _, occ_stdout, _ = self.run_cli(
            "restore", occ_home, GITHUB_EVENT_NAME="pull_request", GITHUB_JOB="app-jvm-tests",
            OKOU_M2_REPOSITORY=str(occ_m2),
        )
        self.assertIn("Android dependencies: exact R2 hit (", occ_stdout)
        self.assertIn("Android Robolectric cache restore skipped (ValueError;", occ_stdout)
        self.assertEqual((occ_m2 / sdk_jar).read_text(), "existing-local")

        # Tampered unit-test-v1 containing metadata outside files-2.1 is rejected on restore.
        # First verify non-overwriting merge: an overlapping files-2.1 entry in unit-test-v1
        # never clobbers dependencies-v2's file.
        overlap_src = self.root / "overlap-src"
        self.write_files(overlap_src, [self.library])
        (overlap_src / self.library).write_text("overlay-copy")
        overlap_extra = Path("caches/modules-2/files-2.1/org.example/extra/1.0/9999/extra-1.0.jar")
        self.write_files(overlap_src, [overlap_extra])
        overlap_arc = self.root / "overlap-unit.tar.zst"
        subprocess.run(
            ["tar", "--zstd", "-cf", overlap_arc, self.library, overlap_extra],
            cwd=overlap_src, check=True,
        )
        unit_blob = self.unit_test_seed_path()
        unit_blob.parent.mkdir(parents=True, exist_ok=True)
        unit_blob.write_bytes(overlap_arc.read_bytes())
        unit_blob.with_suffix(".json").write_text(json.dumps({
            "LastModified": datetime.now(timezone.utc).isoformat(),
            "Metadata": {"inputs": "base"},
        }))
        overlap_home = self.root / "overlap-home"
        self.run_cli("restore", overlap_home, GITHUB_EVENT_NAME="pull_request", GITHUB_JOB="lint")
        self.assertEqual((overlap_home / self.library).read_text(), "seed")
        self.assertTrue((overlap_home / overlap_extra).is_file())

        bad_unit = self.root / "bad-unit.tar.zst"
        subprocess.run(
            ["tar", "--zstd", "-cf", bad_unit, self.metadata], cwd=self.home, check=True,
        )
        unit_blob.write_bytes(bad_unit.read_bytes())
        tampered_home = self.root / "tampered-unit-home"
        _, tampered_out, _ = self.run_cli(
            "restore", tampered_home, GITHUB_EVENT_NAME="pull_request", GITHUB_JOB="lint",
        )
        self.assertIn("Android dependencies: exact R2 hit (", tampered_out)
        self.assertIn("Android unit-test dependency cache restore skipped (ValueError;", tampered_out)

        # Tampered robolectric-v1 with disallowed file path is rejected before reaching M2_REPO.
        bad_robo_src = self.root / "bad-robo-src"
        self.write_files(bad_robo_src, [sdk_jar, Path("org/robolectric/evil/1.0/evil.jar")])
        bad_robo = self.root / "bad-robo.tar.zst"
        subprocess.run(
            ["tar", "--zstd", "-cf", bad_robo, "org/robolectric"], cwd=bad_robo_src, check=True,
        )
        robo_blob = self.robolectric_seed_path("4.18.1")
        robo_blob.write_bytes(bad_robo.read_bytes())
        tampered_m2 = self.root / "tampered-m2"
        _, tampered_robo_out, _ = self.run_cli(
            "restore", self.root / "tampered-robo-home", GITHUB_EVENT_NAME="pull_request",
            GITHUB_JOB="app-jvm-tests", OKOU_M2_REPOSITORY=str(tampered_m2),
        )
        self.assertIn("Android Robolectric cache restore skipped (ValueError;", tampered_robo_out)
        self.assertFalse((tampered_m2 / "org/robolectric/evil/1.0/evil.jar").exists())
        self.assertFalse((tampered_m2 / sdk_jar).exists())


if __name__ == "__main__":
    unittest.main()
