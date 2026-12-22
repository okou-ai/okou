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
        curl.write_text(f"""#!/usr/bin/env python3
import pathlib, shutil, sys
assert sys.stdin.read() == 'fixture\\n'
pathlib.Path({str(self.runner / 'requested')!r}).touch()
shutil.copyfile({str(self.runner / 'remote')!r}, sys.argv[sys.argv.index('-o') + 1])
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


class GmdAvdTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.runner = Path(temporary.name)
        self.root = self.runner / "gmd"
        self.runtime_sdk = self.runner / "runtime-sdk"
        self.staging_sdk = self.root / "sdk"
        self.home = release_avd.gmd_home(self.root)
        self.receipt = self.runner / "gmd-avd-receipt"
        self.versions = self.runner / "libs.versions.toml"
        self.versions.write_text('agp = "9.5.3"\n', encoding="utf-8")
        for sdk in (self.runtime_sdk, self.staging_sdk):
            for package in (sdk / "emulator", sdk.joinpath(*release_avd.GMD_IMAGE.split(";"))):
                package.mkdir(parents=True)
                (package / "source.properties").write_text("Pkg.Revision=1\n")
        snapshot = release_avd.gmd_snapshot(self.home)
        snapshot.parent.mkdir(parents=True)
        snapshot.write_bytes(b"gmd-snapshot")
        self.ram = snapshot.with_name("ram.bin")
        self.ram.write_bytes(b"memory")
        (self.home / f"{release_avd.GMD_AVD_NAME}.ini").write_text("path=fixture\n")
        (self.root / "adbkey").write_bytes(b"host only")
        (self.runner / "gmd-avd-url").write_text("fixture\n")
        curl = self.runner / "curl"
        curl.write_text(f"""#!/usr/bin/env python3
import pathlib, shutil, sys
assert sys.stdin.read() == 'fixture\\n'
pathlib.Path({str(self.runner / 'requested')!r}).touch()
shutil.copyfile({str(self.runner / 'remote')!r}, sys.argv[sys.argv.index('-o') + 1])
""")
        curl.chmod(0o755)

    def publish(self):
        release_avd.pack_gmd(self.root, self.runtime_sdk, versions_toml=self.versions)
        (self.root / "avd.tar.zst").rename(self.runner / "remote")
        shutil.rmtree(self.home)
        (self.root / "adbkey").unlink()

    def restore(self):
        orig_path = os.environ["PATH"]
        os.environ["PATH"] = f"{self.runner}:{orig_path}"
        try:
            release_avd.restore_gmd(
                self.root, self.runtime_sdk, self.staging_sdk, versions_toml=self.versions,
            )
        finally:
            os.environ["PATH"] = orig_path
        self.assertFalse((self.root / "avd.tar.zst").exists())
        return (self.root / "ready").is_file()

    def test_warm_boot_updates_metadata_without_requesting_refresh(self):
        self.publish()
        self.assertTrue(self.restore())
        out = self.runner / "github-output"
        # Quick Boot writes the successful load count back to snapshot.pb.
        release_avd.gmd_snapshot(self.home).write_bytes(b"updated-metadata")
        self.assertFalse(release_avd.check_gmd_refresh(self.root, out))
        self.assertFalse(out.exists())
        self.assertFalse(list(self.root.rglob("adbkey")))

    def test_same_size_ram_rewrite_requests_refresh(self):
        os.utime(self.ram, (100, 100))
        self.publish()
        self.assertTrue(self.restore())
        self.ram.write_bytes(b"newram")
        out = self.runner / "github-output"
        self.assertTrue(release_avd.check_gmd_refresh(self.root, out))
        self.assertEqual(out.read_text(), "refresh-avd=true\n")

    def test_replaced_ram_with_preserved_timestamp_requests_refresh(self):
        self.publish()
        self.assertTrue(self.restore())
        replacement = self.runner / "replacement"
        shutil.copy2(self.ram, replacement)
        replacement.replace(self.ram)
        self.assertTrue(release_avd.check_gmd_refresh(self.root))

    def test_incomplete_restored_snapshot_requests_refresh(self):
        self.publish()
        self.assertTrue(self.restore())
        for path in (release_avd.gmd_snapshot(self.home), self.ram):
            with self.subTest(file=path.name):
                original = path.read_bytes()
                path.write_bytes(b"")
                self.assertTrue(release_avd.check_gmd_refresh(self.root))
                path.unlink()
                self.assertTrue(release_avd.check_gmd_refresh(self.root))
                path.write_bytes(original)

    def test_renewal_requested_after_seven_days(self):
        self.publish()
        fields = self.receipt.read_text().split()
        fields[2] = str(int(time.time()) - 8 * 86400)
        self.receipt.write_text(" ".join(fields))
        self.assertTrue(self.restore())
        self.assertTrue((self.root / "refresh").exists())
        self.assertTrue(release_avd.check_gmd_refresh(self.root))

    def test_missing_restore_requests_refresh(self):
        (self.runner / "gmd-avd-url").unlink()
        self.assertFalse(self.restore())
        self.assertTrue(release_avd.check_gmd_refresh(self.root))
        release_avd.gmd_snapshot(self.home).unlink()
        self.assertTrue(release_avd.check_gmd_refresh(self.root))

    def test_changed_agp_or_sdk_skips_transfer(self):
        self.assertEqual(
            release_avd.gmd_fingerprint(
                f"{self.root}/", f"{self.runtime_sdk}/", self.staging_sdk, versions_toml=self.versions,
            ),
            release_avd.gmd_fingerprint(
                self.root, self.runtime_sdk, self.staging_sdk, versions_toml=self.versions,
            ),
        )
        self.publish()
        self.versions.write_text('agp = "9.6.0"\n', encoding="utf-8")
        self.assertFalse(self.restore())
        self.assertFalse((self.runner / "requested").exists())

        self.versions.write_text('agp = "9.5.3"\n', encoding="utf-8")
        (self.staging_sdk / "emulator/source.properties").write_text("Pkg.Revision=2\n")
        self.assertFalse(self.restore())
        self.assertFalse((self.runner / "requested").exists())

    def test_untrusted_bytes_are_never_extracted(self):
        self.publish()
        tar = self.runner / "tar"
        tar.write_text("#!/bin/sh\ntouch unpacked\n")
        tar.chmod(0o755)
        with (self.runner / "remote").open("ab") as blob:
            blob.write(b"tampered")
        with self.assertRaises(ValueError):
            self.restore()
        self.assertTrue((self.runner / "requested").exists())
        self.assertFalse((self.runner / "unpacked").exists())
        self.assertFalse(self.home.exists())

    def test_restore_does_not_reclaim_existing_directory(self):
        self.publish()
        self.home.mkdir(parents=True)
        other = self.home / "owned-elsewhere"
        other.touch()
        with self.assertRaises(FileExistsError):
            self.restore()
        self.assertTrue(other.exists())

    def test_pack_gmd_rejects_symlinks(self):
        (self.home / "unexpected").symlink_to(self.root / "adbkey")
        with self.assertRaises(ValueError):
            release_avd.pack_gmd(self.root, self.runtime_sdk, versions_toml=self.versions)
        self.assertFalse(self.receipt.exists())

    def test_producer_rejects_empty_ram(self):
        self.ram.write_bytes(b"")
        with self.assertRaises(ValueError):
            release_avd.pack_gmd(self.root, self.runtime_sdk, versions_toml=self.versions)
        self.assertFalse(self.receipt.exists())

    def test_restore_gmd_cli_deadline_stops_extraction_and_reclaims_partial_device(self):
        release_avd.pack_gmd(self.root, self.runtime_sdk)
        (self.root / "avd.tar.zst").rename(self.runner / "remote")
        shutil.rmtree(self.home)
        tar = self.runner / "tar"
        tar.write_text("""#!/usr/bin/env python3
from pathlib import Path
import sys
(Path(sys.argv[sys.argv.index("-C") + 1]) / "partial").touch()
print("extracting", flush=True)
sys.stdin.read()
""")
        tar.chmod(0o755)
        env = dict(
            os.environ,
            OKOU_AVD_ROOT=str(self.root),
            ANDROID_HOME=str(self.runtime_sdk),
            PATH=f"{self.runner}:{os.environ['PATH']}",
        )
        with subprocess.Popen(
            [sys.executable, release_avd.__file__, "--restore-gmd"],
            cwd=self.runner, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
        ) as helper:
            try:
                self.assertTrue(select.select([helper.stdout], [], [], 5)[0])
                self.assertEqual(helper.stdout.readline(), "extracting\n")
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
        self.assertTrue(self.staging_sdk.exists())


if __name__ == "__main__":
    unittest.main()
