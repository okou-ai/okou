"""Run the Android cache CLI against a conditional, file-backed S3 fixture."""

import hashlib
import json
import os
from pathlib import Path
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

    def invoke(self, action, home, *, status=0, **extra):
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
        self.assertNotIn("private-diagnostic", result.stdout + result.stderr)
        if output.read_text().strip() == "published=true":
            self.checksum.write_text(trusted.read_text())
        return output.read_text().strip().removeprefix("refresh=")

    def seed(self):
        self.assertEqual(self.invoke("publish", self.home, REFRESH="missing"), "published=true")
        blob, = (self.root / "store/dependencies-dev/android-gradle-dependencies/v1/Linux-X64").rglob("*.tar.zst")
        self.assertEqual(self.checksum.read_text().strip(), hashlib.sha256(blob.read_bytes()).hexdigest())
        return blob

    def test_reuse_refresh_and_lost_race(self):
        self.assertEqual(self.invoke("restore", self.root / "first"), "missing")
        self.seed()
        restored = self.root / "restored"
        (restored / "wrapper/dists").mkdir(parents=True)
        (restored / "caches/modules-2").mkdir(parents=True)
        self.assertFalse(self.invoke("restore", restored))
        self.assertEqual({p.relative_to(restored) for p in restored.rglob("*") if p.is_file()},
                         {self.binary, self.library, self.metadata, Path("android-r2.sha256")})
        self.assertTrue(os.access(restored / self.binary, os.X_OK))
        newer = self.root / "newer"
        previous = self.invoke("restore", newer, GRADLE_INPUTS="next")
        self.assertTrue(previous)
        self.assertEqual((newer / self.library).read_text(), "seed")
        (newer / self.library).write_text("winner")
        self.invoke("publish", newer, GRADLE_INPUTS="next", REFRESH=previous)
        self.assertFalse(self.invoke("publish", self.home, REFRESH=previous))
        self.assertFalse(self.invoke("publish", self.home, REFRESH="missing"))
        self.assertFalse(self.invoke("restore", self.root / "final", GRADLE_INPUTS="next"))
        self.assertEqual((self.root / "final" / self.library).read_text(), "winner")
        self.wrapper.write_text("different distribution")
        self.assertEqual(self.invoke("restore", self.root / "different"), "missing")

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
        self.assertFalse(self.invoke("restore", cold, GITHUB_EVENT_NAME="pull_request"))
        self.assertFalse(self.invoke("restore", cold, GITHUB_JOB="build-test"))
        self.assertFalse((self.root / "download-size").exists())
        self.assertFalse(any(cold.iterdir()))
        etag = json.loads(blob.with_suffix(".json").read_text())["ETag"]
        self.assertEqual(self.invoke("restore", cold), etag)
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
