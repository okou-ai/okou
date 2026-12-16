"""Run the Android cache CLI against a content-addressed, file-backed S3 fixture."""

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
TASK = Path("caches/build-cache-1") / ("a" * 32)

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
        self.wrapper.write_text("gradle-9.9.3")
        self.home = self.root / "seed"
        self.checksum = self.root / "main-checksum"
        self.binary = Path("wrapper/dists/gradle/bin/gradle")
        self.library = Path("caches/modules-2/files-2.1/lib.jar")
        self.metadata = Path("caches/modules-2/metadata-2.107/cache.bin")
        for path in [self.binary, self.library, self.metadata, self.library.with_suffix(".lock"),
                     self.binary.with_suffix(".lck"), self.metadata.with_name("gc.properties"),
                     Path("gradle.properties"), Path("caches/build-cache-1/output")]:
            (self.home / path).parent.mkdir(parents=True, exist_ok=True)
            (self.home / path).write_text("seed")
        (self.home / self.binary).chmod(0o755)

    def run_cli(self, action, home, *, status=0, save_checksum=True, **extra):
        output = self.root / "outputs"
        output.write_text("")
        env = dict(PATH=f"{self.root}:{os.environ['PATH']}", GRADLE_USER_HOME=str(home),
                   RUNNER_OS="Linux", RUNNER_ARCH="X64", GITHUB_OUTPUT=str(output),
                   GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main",
                   GITHUB_JOB="instrumentation", SHARD_INDEX="0",
                   R2_ACCOUNT_ID="1" * 32, R2_BUCKET_NAME="dependencies-dev",
                   AWS_ACCESS_KEY_ID="id", AWS_SECRET_ACCESS_KEY="private-diagnostic", GRADLE_INPUTS="base")
        trusted = home / "android-r2.sha256"
        if action == "restore" and self.checksum.is_file() and not trusted.exists():
            home.mkdir(parents=True, exist_ok=True)
            trusted.write_bytes(self.checksum.read_bytes())
        result = subprocess.run([sys.executable, "-I", SCRIPT, action], cwd=self.root,
                                env=env | extra, text=True, capture_output=True)
        self.assertEqual(result.returncode, status, result.stderr)
        combined = result.stdout + result.stderr
        for sensitive in ("private-diagnostic", "1" * 32, "dependencies-dev",
                          "r2.cloudflarestorage.com", "android-gradle-dependencies"):
            self.assertNotIn(sensitive, combined)
        outputs = dict(line.split("=", 1) for line in output.read_text().splitlines() if line)
        if save_checksum and outputs.get("published") == "true":
            self.checksum.write_text(trusted.read_text())
        return outputs, result.stdout.strip(), result.stderr.strip()

    def invoke(self, action, home, *, status=0, save_checksum=True, **extra):
        outputs, _, _ = self.run_cli(action, home, status=status, save_checksum=save_checksum, **extra)
        if "published" in outputs:
            return f"published={outputs['published']}"
        return outputs.get("refresh", "")

    def seed_path(self, sha256):
        wrapper = hashlib.sha256(self.wrapper.read_bytes()).hexdigest()
        return (self.root / "store/dependencies-dev/android-gradle-dependencies/dependencies-v2/Linux-X64"
                / wrapper / f"{sha256}.tar.zst")

    def seed(self):
        self.assertEqual(self.invoke("publish", self.home), "published=true")
        sha256 = self.checksum.read_text().strip()
        blob = self.seed_path(sha256)
        self.assertTrue(blob.is_file())
        self.assertEqual(sha256, hashlib.sha256(blob.read_bytes()).hexdigest())
        return blob

    def build_seed(self, job="build", content="compiled"):
        (self.home / TASK).write_text(content)
        (self.home / TASK.with_name("build-cache-1.lock")).touch()
        outputs, log, _ = self.run_cli("publish-build", self.home, GITHUB_JOB=job,
                                       SHARD_INDEX="0" if job in ("build-test", "instrumentation") else "",
                                       OKOU_ANDROID_CI_BUILD_CACHE="true")
        self.assertIn("files=1", log)
        checksum = outputs["sha256"]
        blob, = (self.root / "store").rglob(checksum + ".tar.zst")
        self.assertEqual(hashlib.sha256(blob.read_bytes()).hexdigest(), checksum)
        return blob

    def build_snapshots(self):
        return {
            "debug": self.build_seed(),
            "unit-test": self.build_seed("build-test", "unit"),
            "android-test": self.build_seed("instrumentation", "device"),
            "release": self.build_seed("release-smoke", "optimized"),
        }

    def restore_build(self, target, job, snapshots, **extra):
        pointers = target / "android-build"
        pointers.mkdir(parents=True, exist_ok=True)
        for name, blob in snapshots.items():
            (pointers / f"{name}.sha256").write_text(blob.name.split(".")[0])
        env = dict(OKOU_ANDROID_CI_BUILD_CACHE="true", GITHUB_JOB=job, GITHUB_EVENT_NAME="pull_request")
        return self.run_cli("restore", target, **(env | extra))

    def test_build_cache_variant_selection_and_independent_failures(self):
        snapshots = self.build_snapshots()
        for variant, blob in snapshots.items():
            self.assertIn(f"/build-v1/{variant}/Linux-X64/", blob.as_posix())
        for job, expected in [("build", "compiled"), ("build-test", "unit"),
                              ("instrumentation", "device"), ("release-smoke", "optimized")]:
            target = self.root / job
            outputs, log, _ = self.restore_build(target, job, snapshots)
            self.assertEqual(outputs, {})
            self.assertIn("R2 hit (transfer_ms=", log)
            self.assertEqual(list((target / TASK.parent).iterdir()), [target / TASK])
            self.assertEqual((target / TASK).read_text(), expected)

        dependencies = self.seed()
        snapshots["debug"].write_bytes(b"corrupt")
        target = self.root / "bad-task"
        outputs, log, _ = self.restore_build(target, "build", snapshots)
        self.assertEqual(outputs, {})
        self.assertIn("Android build cache restore_build skipped", log)
        self.assertFalse((target / TASK.parent).exists())
        self.assertEqual((target / self.library).read_text(), "seed")

        dependencies.write_bytes(b"corrupt")
        target = self.root / "bad-dependencies"
        outputs, _, _ = self.restore_build(target, "release-smoke", snapshots,
                                            GITHUB_EVENT_NAME="merge_group")
        self.assertEqual(outputs["refresh"], "true")
        self.assertFalse((target / self.library).exists())
        self.assertEqual((target / TASK).read_text(), "optimized")

    def test_only_clean_main_producers_can_publish_build_cache(self):
        (self.home / TASK).write_text("compiled")
        for settings in (dict(GITHUB_EVENT_NAME="pull_request"), dict(GITHUB_EVENT_NAME="merge_group"),
                         dict(GITHUB_EVENT_NAME="workflow_dispatch"), dict(GITHUB_REF="refs/heads/topic"),
                         dict(GITHUB_JOB="instrumentation", SHARD_INDEX="1"),
                         dict(GITHUB_JOB="build-test", SHARD_INDEX="2"),
                         dict(GITHUB_JOB="build-test", SHARD_INDEX=""),
                         dict(GITHUB_JOB="instrumentation", GITHUB_EVENT_NAME="pull_request"),
                         dict(GITHUB_JOB="build-test", GITHUB_EVENT_NAME="merge_group"),
                         dict(OKOU_ANDROID_CI_BUILD_CACHE="")):
            defaults = dict(OKOU_ANDROID_CI_BUILD_CACHE="true", GITHUB_JOB="build")
            outputs, _, _ = self.run_cli("publish-build", self.home, **(defaults | settings))
            self.assertEqual(outputs, {})
        self.assertFalse((self.root / "aws-called").exists())
        outputs, _, _ = self.run_cli("publish-build", self.home, GITHUB_JOB="build",
                                      OKOU_ANDROID_CI_BUILD_CACHE="true", DENY="1")
        self.assertEqual(outputs, {})
        snapshots = self.build_snapshots()
        for job in ("build", "release-smoke", "build-test", "instrumentation"):
            target = self.root / job
            self.restore_build(target, job, snapshots, GITHUB_EVENT_NAME="push")
            self.assertFalse((target / TASK.parent).exists())
        for job, expected in [("build-test", "unit"), ("instrumentation", "device")]:
            target = self.root / f"{job}-reader"
            self.restore_build(target, job, snapshots, GITHUB_EVENT_NAME="push", SHARD_INDEX="1")
            self.assertEqual((target / TASK).read_text(), expected)

    def test_incompatible_expired_or_unsafe_build_cache_is_a_miss(self):
        debug = self.build_seed()
        meta = debug.with_suffix(".json")
        valid = meta.read_text()
        for case, options in [("wrong-platform", dict(RUNNER_ARCH="ARM64")),
                              ("signed", dict(OKOU_ANDROID_CI_BUILD_CACHE="")),
                              ("unavailable", dict(DENY="1")), ("wrong-variant", {}), ("expired", {})]:
            target = self.root / case
            if case == "expired":
                meta.write_text(json.dumps({"LastModified": "2000-01-01T00:00:00Z"}))
            job = "release-smoke" if case == "wrong-variant" else "build"
            self.restore_build(target, job, {"debug": debug, "release": debug}, **options)
            self.assertFalse((target / TASK.parent).exists())

        # Even a matching checksum must not admit links, unexpected paths or partial extraction.
        link = TASK.with_name("b" * 32)
        (self.home / link).symlink_to(self.root)
        for invalid in [link, self.library, TASK.with_name("gc.properties")]:
            if invalid.name == "gc.properties":
                (self.home / invalid).touch()
            archive = self.root / "invalid.tar.zst"
            subprocess.run(["tar", "--zstd", "-cf", archive, TASK, invalid], cwd=self.home, check=True)
            blob = debug.with_name(hashlib.sha256(archive.read_bytes()).hexdigest() + ".tar.zst")
            archive.rename(blob)
            blob.with_suffix(".json").write_text(valid)
            target = self.root / blob.stem
            self.restore_build(target, "build", {"debug": blob})
            self.assertFalse((target / TASK.parent).exists())
            self.assertFalse((target / self.library).exists())

    def test_reuse_refresh_and_concurrent_readers(self):
        outputs, stdout, _ = self.run_cli("restore", self.root / "first")
        self.assertEqual(outputs, {"refresh": "true", "inputs": "base"})
        self.assertRegex(stdout, r"^Android dependencies: no trusted checksum \(total_ms=\d+\)$")
        self.assertFalse((self.root / "aws-called").exists())

        first_blob = self.seed()
        first_sha = self.checksum.read_text().strip()

        restored = self.root / "restored"
        (restored / "wrapper/dists").mkdir(parents=True)
        (restored / "caches/modules-2").mkdir(parents=True)
        outputs, stdout, _ = self.run_cli("restore", restored)
        self.assertEqual(outputs, {})
        self.assertRegex(
            stdout,
            r"^Android dependencies: exact R2 hit \(transfer_ms=\d+ sha256_ms=\d+ extract_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
        )
        self.assertEqual({p.relative_to(restored) for p in restored.rglob("*") if p.is_file()},
                         {self.binary, self.library, self.metadata, Path("android-r2.sha256")})
        self.assertTrue(os.access(restored / self.binary, os.X_OK))

        # A concurrent reader captures the previous checksum before a newer seed is published.
        in_flight = self.root / "in-flight"
        in_flight.mkdir()
        (in_flight / "android-r2.sha256").write_text(first_sha + "\n")

        newer = self.root / "newer"
        outputs, stdout, _ = self.run_cli("restore", newer, GRADLE_INPUTS="next")
        self.assertEqual(outputs, {"refresh": "true", "inputs": "next"})
        self.assertRegex(
            stdout,
            r"^Android dependencies: compatible R2 hit \(transfer_ms=\d+ sha256_ms=\d+ extract_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
        )
        self.assertEqual((newer / self.library).read_text(), "seed")
        (newer / self.library).write_text("winner")
        self.assertEqual(self.invoke("publish", newer, GRADLE_INPUTS=outputs["inputs"]), "published=true")
        second_sha = self.checksum.read_text().strip()
        self.assertNotEqual(second_sha, first_sha)
        self.assertTrue(first_blob.is_file())
        self.assertTrue(self.seed_path(second_sha).is_file())

        # The in-flight reader still downloads the intact immutable object for first_sha.
        outputs, stdout, _ = self.run_cli("restore", in_flight, GITHUB_EVENT_NAME="pull_request", GRADLE_INPUTS="base")
        self.assertEqual(outputs, {})
        self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit ("))
        self.assertEqual((in_flight / self.library).read_text(), "seed")

        # Readers seeing the updated checksum get the newer seed.
        outputs, stdout, _ = self.run_cli("restore", self.root / "final", GRADLE_INPUTS="next")
        self.assertEqual(outputs, {})
        self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit ("))
        self.assertEqual((self.root / "final" / self.library).read_text(), "winner")

        # A failed actions/cache/save after upload leaves the previous pointer valid.
        (newer / self.library).write_text("unsaved-pointer")
        self.assertEqual(
            self.invoke("publish", newer, GRADLE_INPUTS="third", save_checksum=False),
            "published=true",
        )
        after_failed_save = self.root / "after-failed-save"
        outputs, stdout, _ = self.run_cli("restore", after_failed_save, GITHUB_EVENT_NAME="pull_request", GRADLE_INPUTS="next")
        self.assertEqual(outputs, {})
        self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit ("))
        self.assertEqual((after_failed_save / self.library).read_text(), "winner")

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
                    r"^Android dependencies: aging R2 hit \(transfer_ms=\d+ sha256_ms=\d+ extract_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
                )
                self.assertEqual((target / self.library).read_text(), "seed")

        # Republishing after an aging hit refreshes LastModified so the next restore is an exact hit.
        self.assertEqual(self.invoke("publish", self.home), "published=true")
        renewed = self.root / "renewed"
        outputs, stdout, _ = self.run_cli("restore", renewed)
        self.assertEqual(outputs, {})
        self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit ("))

    def test_preserved_restore_inputs_survives_generated_files_and_yields_exact_hit(self):
        # Seed with a drifted post-build metadata value, mirroring pre-fix main.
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
        self.assertEqual(pub_outputs, {"published": "true"})
        self.assertRegex(
            pub_stdout,
            r"^Android dependencies: published R2 seed \(archive_ms=\d+ validate_ms=\d+ sha256_ms=\d+ upload_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
        )
        # An unchanged clean checkout now observes an exact hit and skips refresh.
        next_clean = self.root / "clean-reader"
        next_outputs, next_stdout, _ = self.run_cli("restore", next_clean, GRADLE_INPUTS=clean_inputs)
        self.assertEqual(next_outputs, {})
        self.assertTrue(next_stdout.startswith("Android dependencies: exact R2 hit ("))
        # A real tracked dependency change still triggers compatible hit and refresh.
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
            r"Android dependencies: exact R2 hit \(helper_ms=(\d+) transfer_ms=(\d+) sha256_ms=(\d+) "
            r"extract_ms=(\d+) total_ms=(\d+) bytes=(\d+) files=(\d+)\)",
            stdout,
        )
        self.assertIsNotNone(match, stdout)
        self.assertEqual(int(match.group(1)), 420)
        self.assertGreaterEqual(int(match.group(5)), 420)
        self.assertEqual(int(match.group(6)), archive_bytes)
        self.assertEqual(int(match.group(7)), 3)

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
        self.assertEqual(pub_outputs, {"published": "true"})
        self.assertNotIn("helper_ms=", pub_stdout)

        # Checksum mismatch logs safe numeric timings and emits refresh=true + inputs.
        blob = self.seed_path(self.checksum.read_text().strip())
        blob.write_bytes(blob.read_bytes() + b"tampered")
        bad_target = self.root / "bad-checksum"
        outputs, stdout, _ = self.run_cli("restore", bad_target, GRADLE_CACHE_HELPER_FETCH_MS="150")
        self.assertEqual(outputs, {"refresh": "true", "inputs": "base"})
        self.assertRegex(
            stdout,
            r"^::warning::Android dependency cache restore skipped "
            r"\(ValueError; helper_ms=150 transfer_ms=\d+ sha256_ms=\d+ total_ms=\d+ bytes=\d+\)$",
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
        # Only excluded gc.properties remains in the metadata directory.
        (self.home / self.metadata).unlink()
        self.assertFalse(self.invoke("publish", self.home))
        reader = self.root / "reader"
        self.assertFalse(self.invoke("restore", reader, GITHUB_EVENT_NAME="pull_request"))
        self.assertEqual((reader / self.library).read_text(), "seed")

    def test_unavailable_cache_and_untrusted_writers(self):
        self.checksum.write_text("0" * 64 + "\n")
        self.assertFalse(self.invoke("restore", self.root / "cold", DENY="1"))
        for settings in (dict(GITHUB_EVENT_NAME="pull_request"), dict(SHARD_INDEX="1"),
                         dict(GITHUB_REF="refs/heads/feature"), dict(DENY="1")):
            self.assertFalse(self.invoke("publish", self.home, **settings))
        self.assertFalse((self.root / "store").exists())
        self.assertEqual(self.invoke("restore", self.root / "reader"), "true")

    def test_missing_or_malformed_checksum_and_occupied_gradle_home(self):
        self.seed()
        self.assertFalse(self.invoke("restore", self.home))
        self.assertEqual((self.home / self.library).read_text(), "seed")
        self.checksum.unlink()
        (self.root / "aws-called").unlink()
        cold = self.root / "cold"
        outputs, stdout, _ = self.run_cli("restore", cold, GITHUB_EVENT_NAME="pull_request")
        self.assertEqual(outputs, {})
        self.assertRegex(stdout, r"^Android dependencies: no trusted checksum \(total_ms=\d+\)$")
        self.assertFalse(self.invoke("restore", cold, GITHUB_JOB="build-test"))
        self.assertFalse((self.root / "aws-called").exists())
        self.assertFalse(any(cold.iterdir()))

        # Without a trusted checksum, the writer schedules a refresh without contacting R2.
        outputs, stdout, _ = self.run_cli("restore", cold)
        self.assertEqual(outputs, {"refresh": "true", "inputs": "base"})
        self.assertRegex(stdout, r"^Android dependencies: no trusted checksum \(total_ms=\d+\)$")
        self.assertFalse((self.root / "aws-called").exists())
        self.assertFalse(any(cold.iterdir()))

        # Malformed trusted checksums fail closed before contacting R2 and schedule refresh.
        for label, raw in [
            ("path-traversal", b"../escape\n"),
            ("short-hex", b"abc123\n"),
            ("uppercase-hex", b"A" * 64 + b"\n"),
            ("non-ascii", b"\xff\xfe" + b"0" * 62),
        ]:
            with self.subTest(case=label):
                self.checksum.write_bytes(raw)
                malformed = self.root / f"malformed-{label}"
                outputs, stdout, _ = self.run_cli("restore", malformed)
                self.assertEqual(outputs, {"refresh": "true", "inputs": "base"})
                self.assertIn("::warning::Android dependency cache restore skipped (ValueError;", stdout)
                self.assertFalse((self.root / "aws-called").exists())

        self.checksum.unlink()
        self.assertEqual(self.invoke("publish", self.home), "published=true")
        self.assertFalse(self.invoke("restore", cold, GITHUB_EVENT_NAME="pull_request"))
        self.assertTrue((cold / self.library).is_file())

    def test_bad_digest_or_invalid_contents_never_reach_gradle(self):
        blob = self.seed()
        target = self.root / "target"
        meta = blob.with_suffix(".json")
        record = json.loads(meta.read_text())
        # Replacing an object and its R2 metadata cannot replace main's checksum.
        blob.write_bytes(blob.read_bytes() + b"changed")
        record["Metadata"]["sha256"] = hashlib.sha256(blob.read_bytes()).hexdigest()
        meta.write_text(json.dumps(record))
        self.assertEqual(self.invoke("restore", target), "true")
        self.assertEqual(list(target.iterdir()), [target / "android-r2.sha256"])

        for entry in ("gradle.properties", "wrapper/dists/link"):
            if entry.endswith("link"):
                (self.home / entry).symlink_to(self.root)
            bad_archive = self.root / "bad.tar.zst"
            subprocess.run(["tar", "--zstd", "-cf", bad_archive, self.library, self.metadata, self.binary, entry],
                           cwd=self.home, check=True)
            bad_sha = hashlib.sha256(bad_archive.read_bytes()).hexdigest()
            bad_blob = self.seed_path(bad_sha)
            bad_blob.write_bytes(bad_archive.read_bytes())
            bad_blob.with_suffix(".json").write_text(json.dumps({
                "LastModified": datetime.now(timezone.utc).isoformat(),
                "Metadata": {"inputs": "base"},
            }))
            self.checksum.write_text(bad_sha + "\n")
            case_target = self.root / f"target-{bad_sha[:8]}"
            self.assertEqual(self.invoke("restore", case_target), "true")
            self.assertEqual(list(case_target.iterdir()), [case_target / "android-r2.sha256"])


if __name__ == "__main__":
    unittest.main()
