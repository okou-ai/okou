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
        self.home = self.root / "seed"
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


if __name__ == "__main__":
    unittest.main()
