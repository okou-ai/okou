"""Exercise the actual GNU tar/zstd boundary without an SDK, network or credentials."""

import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

import release_avd


class ReleaseAvdTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.runner = Path(temporary.name)
        self.root = self.runner / "device"
        self.name = "okou-release-smoke-test"
        self.home = self.root / self.name
        self.receipt = self.runner / "avd-receipt"
        self.image = self.root.joinpath("sdk", *release_avd.IMAGE.split(";"))
        for package in (self.root / "sdk/emulator", self.image):
            package.mkdir(parents=True)
            (package / "source.properties").write_text("Pkg.Revision=1\n")
        snapshot = self.home / f"{self.name}.avd/snapshots/default_boot"
        snapshot.mkdir(parents=True)
        (snapshot / "snapshot.pb").write_bytes(b"snapshot")
        (snapshot / "ram.bin").write_bytes(b"memory")
        (self.home / "boot-id").write_text("test boot")
        (self.root / "adbkey").write_bytes(b"host only")
        (self.runner / "avd-url").write_text("fixture\n")
        curl = self.runner / "curl"
        curl.write_text("""#!/usr/bin/env python3
import pathlib, shutil, sys
assert sys.stdin.read() == 'fixture\\n'
pathlib.Path('requested').touch()
shutil.copyfile('remote', sys.argv[sys.argv.index('-o') + 1])
""")
        curl.chmod(0o755)

    def publish(self):
        release_avd.pack(self.home)
        (self.root / "avd.tar.zst").rename(self.runner / "remote")
        shutil.rmtree(self.home)
        (self.root / "adbkey").unlink()

    def restore(self):
        env = dict(os.environ, OKOU_AVD_ROOT=str(self.root), PATH=f"{self.runner}:{os.environ['PATH']}")
        subprocess.run([sys.executable, release_avd.__file__], cwd=self.runner, env=env, check=True, timeout=10)
        self.assertFalse((self.root / "avd.tar.zst").exists())
        return (self.root / "ready").is_file()

    def test_restore_only_device_and_request_renewal_before_expiry(self):
        self.publish()
        fields = self.receipt.read_text().split()
        fields[2] = str(int(time.time()) - 8 * 86400)
        self.receipt.write_text(" ".join(fields))
        self.assertTrue(self.restore())
        self.assertTrue((self.root / "refresh").exists())
        self.assertEqual((self.home / "boot-id").read_text(), "test boot")
        self.assertFalse(list(self.root.rglob("adbkey")))

    def test_untrusted_bytes_are_never_extracted(self):
        self.publish()
        with (self.runner / "remote").open("ab") as blob:
            blob.write(b"tampered")
        self.assertFalse(self.restore())
        self.assertTrue((self.runner / "requested").exists())
        self.assertFalse(self.home.exists())

    def test_changed_sdk_skips_transfer(self):
        self.publish()
        (self.image / "source.properties").write_text("Pkg.Revision=2\n")
        self.assertFalse(self.restore())
        self.assertFalse((self.runner / "requested").exists())

    def test_expired_snapshot_skips_transfer(self):
        self.publish()
        fields = self.receipt.read_text().split()
        fields[2] = str(int(time.time()) - 14 * 86400)
        self.receipt.write_text(" ".join(fields))
        self.assertFalse(self.restore())
        self.assertFalse((self.runner / "requested").exists())

    def test_seed_rejects_external_files(self):
        (self.home / "unexpected").symlink_to(self.root / "adbkey")
        with self.assertRaises(ValueError):
            release_avd.pack(self.home)
        self.assertFalse(self.receipt.exists())


if __name__ == "__main__":
    unittest.main()
