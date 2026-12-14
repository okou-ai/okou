"""Run the Android cache CLI against a conditional, file-backed S3 fixture."""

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
import hashlib, json, os, pathlib, shutil, sys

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
    pathlib.Path("download-size").write_text(str(len(data)))
    print(meta.read_text())
elif args[2] == "put-object":
    if blob.exists():
        if "--if-match" not in args or option("--if-match") != json.loads(meta.read_text())["ETag"]:
            sys.exit("PreconditionFailed")
    elif option("--if-none-match") != "*":
        sys.exit("PreconditionFailed")
    blob.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(option("--body"), blob)
    metadata = dict(pair.split("=", 1) for pair in option("--metadata").split(","))
    etag = '"' + hashlib.md5(blob.read_bytes(), usedforsecurity=False).hexdigest() + '"'
    meta.write_text(json.dumps({"ETag": etag, "Metadata": metadata}))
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

    def run_cli(self, action, home, *, status=0, **extra):
        output = self.root / "outputs"
        output.write_text("")
        env = dict(PATH=f"{self.root}:{os.environ['PATH']}", GRADLE_USER_HOME=str(home),
                   RUNNER_OS="Linux", RUNNER_ARCH="X64", GITHUB_OUTPUT=str(output),
                   GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main",
                   GITHUB_JOB="instrumentation", SHARD_INDEX="0",
                   R2_ACCOUNT_ID="1" * 32, R2_BUCKET_NAME="dependencies-dev",
                   AWS_ACCESS_KEY_ID="id", AWS_SECRET_ACCESS_KEY="private-diagnostic", GRADLE_INPUTS="base")
        trusted = home / "android-r2.sha256"
        if action == "restore" and self.checksum.is_file():
            home.mkdir(parents=True, exist_ok=True)
            trusted.write_text(self.checksum.read_text())
        result = subprocess.run([sys.executable, "-I", SCRIPT, action], cwd=self.root,
                                env=env | extra, text=True, capture_output=True)
        self.assertEqual(result.returncode, status, result.stderr)
        combined = result.stdout + result.stderr
        for sensitive in ("private-diagnostic", "1" * 32, "dependencies-dev",
                          "r2.cloudflarestorage.com", "android-gradle-dependencies"):
            self.assertNotIn(sensitive, combined)
        outputs = dict(line.split("=", 1) for line in output.read_text().splitlines() if line)
        if outputs.get("published") == "true":
            self.checksum.write_text(trusted.read_text())
        return outputs, result.stdout.strip(), result.stderr.strip()

    def invoke(self, action, home, *, status=0, **extra):
        outputs, _, _ = self.run_cli(action, home, status=status, **extra)
        if "published" in outputs:
            return f"published={outputs['published']}"
        return outputs.get("refresh", "")

    def seed(self):
        self.assertEqual(self.invoke("publish", self.home, REFRESH="missing"), "published=true")
        blob, = (self.root / "store/dependencies-dev/android-gradle-dependencies/v1/Linux-X64").rglob("*.tar.zst")
        self.assertEqual(self.checksum.read_text().strip(), hashlib.sha256(blob.read_bytes()).hexdigest())
        return blob

    def test_reuse_refresh_and_lost_race(self):
        outputs, stdout, _ = self.run_cli("restore", self.root / "first")
        self.assertEqual(outputs, {"refresh": "missing", "inputs": "base"})
        self.assertRegex(stdout, r"^Android dependencies: no R2 seed \(transfer_ms=\d+ total_ms=\d+\)$")
        self.seed()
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
        newer = self.root / "newer"
        outputs, stdout, _ = self.run_cli("restore", newer, GRADLE_INPUTS="next")
        previous = outputs.get("refresh", "")
        self.assertTrue(previous)
        self.assertEqual(outputs.get("inputs"), "next")
        self.assertRegex(
            stdout,
            r"^Android dependencies: compatible R2 hit \(transfer_ms=\d+ sha256_ms=\d+ extract_ms=\d+ total_ms=\d+ bytes=\d+ files=3\)$",
        )
        self.assertEqual((newer / self.library).read_text(), "seed")
        (newer / self.library).write_text("winner")
        self.invoke("publish", newer, GRADLE_INPUTS=outputs["inputs"], REFRESH=previous)
        self.assertFalse(self.invoke("publish", self.home, REFRESH=previous))
        self.assertFalse(self.invoke("publish", self.home, REFRESH="missing"))
        outputs, stdout, _ = self.run_cli("restore", self.root / "final", GRADLE_INPUTS="next")
        self.assertEqual(outputs, {})
        self.assertTrue(stdout.startswith("Android dependencies: exact R2 hit ("))
        self.assertEqual((self.root / "final" / self.library).read_text(), "winner")
        self.wrapper.write_text("different distribution")
        self.assertEqual(self.invoke("restore", self.root / "different"), "missing")

    def test_preserved_restore_inputs_survives_generated_files_and_yields_exact_hit(self):
        # Seed with a drifted post-build metadata value, mirroring pre-fix main.
        self.invoke("publish", self.home, GRADLE_INPUTS="drifted-post-build", REFRESH="missing")
        writer_home = self.root / "writer"
        clean_inputs = "a" * 64
        outputs, stdout, _ = self.run_cli("restore", writer_home, GRADLE_INPUTS=clean_inputs)
        self.assertTrue(stdout.startswith("Android dependencies: compatible R2 hit ("))
        self.assertEqual(outputs["inputs"], clean_inputs)
        # Simulate Gradle creating ignored project files before publication.
        generated = self.root / "android/.gradle/9.9.3/fileHashes/fileHashes.bin"
        generated.parent.mkdir(parents=True)
        generated.write_text("generated-during-build")
        pub_outputs, pub_stdout, _ = self.run_cli(
            "publish", writer_home, GRADLE_INPUTS=outputs["inputs"], REFRESH=outputs["refresh"]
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
        self.assertEqual(changed_outputs["inputs"], changed_inputs)
        self.assertTrue(changed_outputs["refresh"])

    def test_invalid_inputs_rejected_without_output_or_upload(self):
        for bad in ("", "base\ninjected=1", "bad,comma", "bad=equals", "has space"):
            with self.subTest(inputs=bad):
                outputs, stdout, _ = self.run_cli("restore", self.root / "bad-restore", GRADLE_INPUTS=bad)
                self.assertEqual(outputs, {})
                self.assertIn("::warning::Android dependency cache restore skipped (ValueError;", stdout)
                outputs, stdout, _ = self.run_cli(
                    "publish", self.home, REFRESH="missing", GRADLE_INPUTS=bad
                )
                self.assertEqual(outputs, {})
                self.assertIn("::warning::Android dependency cache publish skipped (ValueError;", stdout)
        self.assertFalse((self.root / "aws-called").exists())

    def test_phase_timings_helper_ms_and_failure_diagnostics(self):
        blob = self.seed()
        meta = blob.with_suffix(".json")
        etag = json.loads(meta.read_text())["ETag"]
        archive_bytes = blob.stat().st_size

        # Restore with valid helper fetch timing includes helper_ms and adds it to total_ms.
        with_helper = self.root / "with-helper"
        outputs, stdout, _ = self.run_cli("restore", with_helper, GRADLE_CACHE_HELPER_FETCH_MS="420")
        self.assertEqual(outputs, {})
        self.assertNotIn(etag, stdout)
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
            "publish", self.home, REFRESH=etag, GRADLE_CACHE_HELPER_FETCH_MS="999"
        )
        self.assertEqual(pub_outputs, {"published": "true"})
        self.assertNotIn("helper_ms=", pub_stdout)

        # Checksum mismatch logs safe numeric timings without leaking ETag and emits refresh + inputs.
        new_etag = json.loads(meta.read_text())["ETag"]
        blob.write_bytes(blob.read_bytes() + b"tampered")
        bad_target = self.root / "bad-checksum"
        outputs, stdout, _ = self.run_cli("restore", bad_target, GRADLE_CACHE_HELPER_FETCH_MS="150")
        self.assertEqual(outputs, {"refresh": new_etag, "inputs": "base"})
        self.assertNotIn(new_etag, stdout)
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
                self.assertFalse(self.invoke("publish", self.home, status=1, REFRESH="missing", **settings))
                self.assertFalse((self.root / "aws-called").exists())

    def test_unusable_refresh_preserves_the_previous_seed(self):
        blob = self.seed()
        previous = json.loads(blob.with_suffix(".json").read_text())["ETag"]
        (self.home / self.library).write_text("replacement")
        link = self.home / self.library.with_name("alias.jar")
        link.symlink_to(self.library.name)
        self.assertFalse(self.invoke("publish", self.home, REFRESH=previous))
        link.unlink()
        # Only excluded gc.properties remains in the metadata directory.
        (self.home / self.metadata).unlink()
        self.assertFalse(self.invoke("publish", self.home, REFRESH=previous))
        reader = self.root / "reader"
        self.assertFalse(self.invoke("restore", reader, GITHUB_EVENT_NAME="pull_request"))
        self.assertEqual((reader / self.library).read_text(), "seed")

    def test_unavailable_cache_and_untrusted_writers(self):
        self.assertFalse(self.invoke("restore", self.root / "cold", DENY="1"))
        for settings in (dict(GITHUB_EVENT_NAME="pull_request"), dict(SHARD_INDEX="1"),
                         dict(GITHUB_REF="refs/heads/feature"), dict(DENY="1")):
            self.invoke("publish", self.home, REFRESH="missing", **settings)
        self.assertEqual(self.invoke("restore", self.root / "reader"), "missing")

    def test_missing_checksum_and_occupied_gradle_home(self):
        blob = self.seed()
        self.assertFalse(self.invoke("restore", self.home))
        self.assertEqual((self.home / self.library).read_text(), "seed")
        self.checksum.unlink()
        cold = self.root / "cold"
        outputs, stdout, _ = self.run_cli("restore", cold, GITHUB_EVENT_NAME="pull_request")
        self.assertEqual(outputs, {})
        self.assertRegex(stdout, r"^Android dependencies: no trusted checksum \(total_ms=\d+\)$")
        self.assertFalse(self.invoke("restore", cold, GITHUB_JOB="build-test"))
        self.assertFalse((self.root / "download-size").exists())
        self.assertFalse(any(cold.iterdir()))
        etag = json.loads(blob.with_suffix(".json").read_text())["ETag"]
        outputs, stdout, _ = self.run_cli("restore", cold)
        self.assertEqual(outputs, {"refresh": etag, "inputs": "base"})
        self.assertRegex(stdout, r"^Android dependencies: no trusted checksum \(transfer_ms=\d+ total_ms=\d+\)$")
        self.assertEqual((self.root / "download-size").read_text(), "1")
        self.assertFalse(any(cold.iterdir()))
        self.assertEqual(self.invoke("publish", self.home, REFRESH=etag), "published=true")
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
        self.assertEqual(self.invoke("restore", target), record["ETag"])
        self.assertEqual(list(target.iterdir()), [target / "android-r2.sha256"])
        for entry in ("gradle.properties", "wrapper/dists/link"):
            if entry.endswith("link"):
                (self.home / entry).symlink_to(self.root)
            subprocess.run(["tar", "--zstd", "-cf", blob, self.library, self.metadata, self.binary, entry],
                           cwd=self.home, check=True)
            self.checksum.write_text(hashlib.sha256(blob.read_bytes()).hexdigest())
            self.assertEqual(self.invoke("restore", target), record["ETag"])
            self.assertEqual(list(target.iterdir()), [target / "android-r2.sha256"])


if __name__ == "__main__":
    unittest.main()
