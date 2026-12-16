"""Exercise the actual GNU tar/zstd boundary without an SDK, network or credentials."""

import os
from pathlib import Path
import select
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

    def restore_env(self):
        return dict(os.environ, OKOU_AVD_ROOT=str(self.root), PATH=f"{self.runner}:{os.environ['PATH']}")

    def restore(self):
        subprocess.run([sys.executable, release_avd.__file__], cwd=self.runner, env=self.restore_env(),
                       check=True, timeout=10)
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
        # Cleanup also removes partial output. Observe the extraction boundary directly.
        tar = self.runner / "tar"
        tar.write_text("#!/bin/sh\ntouch unpacked\n")
        tar.chmod(0o755)
        with (self.runner / "remote").open("ab") as blob:
            blob.write(b"tampered")
        self.assertFalse(self.restore())
        self.assertTrue((self.runner / "requested").exists())
        self.assertFalse((self.runner / "unpacked").exists())
        self.assertFalse(self.home.exists())

    def test_restore_does_not_reclaim_an_existing_directory(self):
        self.publish()
        self.home.mkdir()
        other = self.home / "owned-elsewhere"
        other.touch()
        self.assertFalse(self.restore())
        self.assertTrue(other.exists())

    def test_restore_deadline_stops_extraction_and_reclaims_the_partial_device(self):
        self.publish()
        tar = self.runner / "tar"
        tar.write_text("""#!/usr/bin/env python3
from pathlib import Path
import sys
(Path(sys.argv[sys.argv.index("-C") + 1]) / "partial").touch()
print("extracting", flush=True)
sys.stdin.read()
""")
        tar.chmod(0o755)
        with subprocess.Popen([sys.executable, release_avd.__file__], cwd=self.runner, env=self.restore_env(),
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as helper:
            try:
                self.assertTrue(select.select([helper.stdout], [], [], 5)[0])
                self.assertEqual(helper.stdout.readline(), "extracting\n")
                # timeout --foreground signals only the helper. A surviving tar keeps stdout open.
                helper.terminate()
                helper.wait(timeout=5)
                self.assertTrue(select.select([helper.stdout], [], [], 5)[0], "tar still running")
                self.assertEqual(helper.stdout.readline(), "")
                self.assertEqual(helper.returncode, 143)
            finally:
                if helper.poll() is None:
                    helper.kill()
        self.assertFalse((self.root / "ready").exists())
        self.assertFalse((self.root / "avd.tar.zst").exists())
        self.assertFalse(self.home.exists())
        self.assertTrue(self.image.exists())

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
