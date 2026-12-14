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

args = sys.argv
def option(name):
    return args[args.index(name) + 1]

blob = pathlib.Path("store", option("--bucket"), option("--key"))
meta = blob.with_suffix(".json")
if os.getenv("DENY"):
    sys.exit("AccessDenied private-diagnostic")
if args[2] == "get-object":
    if not blob.exists():
        sys.exit("NoSuchKey")
    shutil.copyfile(blob, args[-1])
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
        self.binary = Path("wrapper/dists/gradle/bin/gradle")
        self.library = Path("caches/modules-2/files-2.1/lib.jar")
        self.metadata = Path("caches/modules-2/metadata-2.107/cache.bin")
        for path in [self.binary, self.library, self.metadata, self.library.with_suffix(".lock"),
                     self.binary.with_suffix(".lck"), self.metadata.with_name("gc.properties"),
                     Path("gradle.properties"), Path("caches/build-cache-1/output")]:
            (self.home / path).parent.mkdir(parents=True, exist_ok=True)
            (self.home / path).write_text("seed")
        (self.home / self.binary).chmod(0o755)

    def invoke(self, action, home, **extra):
        output = self.root / "outputs"
        output.write_text("")
        env = dict(PATH=f"{self.root}:{os.environ['PATH']}", GRADLE_USER_HOME=str(home),
                   RUNNER_OS="Linux", RUNNER_ARCH="X64", GITHUB_OUTPUT=str(output),
                   GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main", SHARD_INDEX="0",
                   R2_ACCOUNT_ID="1" * 32, ANDROID_GRADLE_R2_BUCKET="dependencies",
                   AWS_ACCESS_KEY_ID="id", AWS_SECRET_ACCESS_KEY="private-diagnostic", GRADLE_INPUTS="base")
        result = subprocess.run([sys.executable, "-I", SCRIPT, action], cwd=self.root,
                                env=env | extra, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("private-diagnostic", result.stdout + result.stderr)
        return output.read_text().strip().removeprefix("refresh=")

    def seed(self):
        self.invoke("publish", self.home, REFRESH="missing")
        blob, = (self.root / "store/dependencies").rglob("*.tar.zst")
        return blob

    def test_reuse_refresh_and_lost_race(self):
        self.assertEqual(self.invoke("restore", self.root / "first"), "missing")
        self.seed()
        restored = self.root / "restored"
        self.assertFalse(self.invoke("restore", restored))
        self.assertEqual({p.relative_to(restored) for p in restored.rglob("*") if p.is_file()},
                         {self.binary, self.library, self.metadata})
        self.assertTrue(os.access(restored / self.binary, os.X_OK))
        newer = self.root / "newer"
        previous = self.invoke("restore", newer, GRADLE_INPUTS="next")
        self.assertTrue(previous)
        self.assertEqual((newer / self.library).read_text(), "seed")
        (newer / self.library).write_text("winner")
        self.invoke("publish", newer, GRADLE_INPUTS="next", REFRESH=previous)
        self.invoke("publish", self.home, REFRESH=previous)
        self.invoke("publish", self.home, REFRESH="missing")
        self.assertFalse(self.invoke("restore", self.root / "final", GRADLE_INPUTS="next"))
        self.assertEqual((self.root / "final" / self.library).read_text(), "winner")
        self.wrapper.write_text("different distribution")
        self.assertEqual(self.invoke("restore", self.root / "different"), "missing")

    def test_unavailable_cache_and_untrusted_writers(self):
        for settings in (dict(AWS_SECRET_ACCESS_KEY=""), dict(DENY="1")):
            self.assertFalse(self.invoke("restore", self.root / "cold", **settings))
        for settings in (dict(GITHUB_EVENT_NAME="pull_request"), dict(SHARD_INDEX="1"),
                         dict(GITHUB_REF="refs/heads/feature"), dict(DENY="1")):
            self.invoke("publish", self.home, REFRESH="missing", **settings)
        self.assertEqual(self.invoke("restore", self.root / "reader"), "missing")

    def test_bad_digest_or_invalid_contents_never_reach_gradle(self):
        blob = self.seed()
        target = self.root / "target"
        meta = blob.with_suffix(".json")
        record = json.loads(meta.read_text())
        record["Metadata"]["sha256"] = "wrong"
        meta.write_text(json.dumps(record))
        self.assertEqual(self.invoke("restore", target), record["ETag"])
        self.assertFalse(any(target.iterdir()))
        for entry in ("gradle.properties", "wrapper/dists/link"):
            if entry.endswith("link"):
                (self.home / entry).symlink_to(self.root)
            subprocess.run(["tar", "--zstd", "-cf", blob, self.library, self.metadata, self.binary, entry],
                           cwd=self.home, check=True)
            record["Metadata"]["sha256"] = hashlib.sha256(blob.read_bytes()).hexdigest()
            meta.write_text(json.dumps(record))
            self.assertEqual(self.invoke("restore", target), record["ETag"])
            self.assertFalse(any(target.iterdir()))


if __name__ == "__main__":
    unittest.main()
