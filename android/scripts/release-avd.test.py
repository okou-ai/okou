"""Exercise the actual GNU tar/zstd boundary without an SDK, network or credentials."""

from datetime import datetime, timedelta, timezone
from email.utils import format_datetime
import json
import os
from pathlib import Path
import select
import shutil
import subprocess
import sys
import tempfile
import unittest

import release_avd


def write_curl_stub(runner):
    curl = runner / "curl"
    curl.write_text(f"""#!/usr/bin/env python3
import json, pathlib, shutil, sys
assert sys.stdin.read() == 'fixture\\n'
pathlib.Path({str(runner / 'requested')!r}).touch()
args = sys.argv
headers_out = pathlib.Path(args[args.index('--dump-header') + 1])
body_out = pathlib.Path(args[args.index('-o') + 1])
meta = json.loads(pathlib.Path({str(runner / 'remote-meta.json')!r}).read_text())
status = str(meta.get('status', '200'))
prefix = meta.get('prefix_headers', '')
lines = [f'HTTP/2 {{status}}']
for k, v in meta.get('headers', {{}}).items():
    lines.append(f'{{k}}: {{v}}')
headers_out.write_text(prefix + '\\r\\n'.join(lines) + '\\r\\n\\r\\n', encoding='latin-1')
if status == '200':
    shutil.copyfile({str(runner / 'remote')!r}, body_out)
else:
    body_out.write_bytes(b'<Error><Code>NoSuchKey</Code></Error>')
sys.stdout.write(status)
""")
    curl.chmod(0o755)


class ReleaseAvdTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.runner = Path(temporary.name)
        self.root = self.runner / "device"
        self.name = release_avd.AVD_NAME
        self.home = self.root / self.name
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
        write_curl_stub(self.runner)

    def write_remote_meta(self, *, status="200", inputs=None, modified=None, raw_headers=None, prefix_headers=""):
        headers = dict(raw_headers) if raw_headers is not None else {}
        if inputs is not None:
            headers["x-amz-meta-inputs"] = inputs
        if modified is not None:
            headers["last-modified"] = format_datetime(modified, usegmt=True)
        (self.runner / "remote-meta.json").write_text(
            json.dumps({"status": status, "headers": headers, "prefix_headers": prefix_headers}), encoding="utf-8",
        )

    def publish(self, *, age_days=0):
        release_avd.pack(self.home)
        inputs = (self.root / "avd-inputs").read_text(encoding="ascii").strip()
        (self.root / "avd.tar.zst").rename(self.runner / "remote")
        (self.root / "avd-inputs").unlink()
        self.write_remote_meta(
            inputs=inputs,
            modified=datetime.now(timezone.utc) - timedelta(days=age_days),
        )
        shutil.rmtree(self.home)
        (self.root / "adbkey").unlink()

    def restore_env(self):
        return dict(os.environ, OKOU_AVD_ROOT=str(self.root), PATH=f"{self.runner}:{os.environ['PATH']}")

    def restore(self):
        result = subprocess.run([sys.executable, release_avd.__file__], cwd=self.runner, env=self.restore_env(),
                                capture_output=True, text=True, check=True, timeout=10)
        self.assertFalse((self.root / "avd.tar.zst").exists())
        self.assertFalse((self.root / "avd.headers").exists())
        return (self.root / "ready").is_file(), result.stdout

    def test_restore_only_device_and_request_renewal_before_expiry(self):
        self.publish(age_days=8)
        ready, stdout = self.restore()
        self.assertTrue(ready, stdout)
        self.assertEqual((self.root / "ready").read_text(), self.name)
        self.assertTrue((self.root / "refresh").exists())
        self.assertEqual((self.home / "boot-id").read_text(), "test boot")
        self.assertFalse(list(self.root.rglob("adbkey")))

    def test_missing_object_404_is_clean_miss(self):
        shutil.rmtree(self.home)
        self.write_remote_meta(status="404")
        ready, stdout = self.restore()
        self.assertFalse(ready)
        self.assertIn("Release AVD snapshot miss", stdout)
        self.assertNotIn("::warning::", stdout)
        self.assertFalse(self.home.exists())

    def test_non_404_http_error_warns_and_cleans_up(self):
        shutil.rmtree(self.home)
        self.write_remote_meta(status="503")
        ready, stdout = self.restore()
        self.assertFalse(ready)
        self.assertIn("::warning::Release AVD restore skipped (ValueError)", stdout)
        self.assertFalse(self.home.exists())

    def test_invalid_headers_skip_extraction_and_100_continue_succeeds(self):
        self.publish()
        valid_inputs = release_avd.fingerprint(self.root)
        now = datetime.now(timezone.utc)
        tar = self.runner / "tar"
        tar.write_text("#!/bin/sh\ntouch unpacked\n")
        tar.chmod(0o755)
        for label, meta_kwargs in [
            ("missing-inputs", dict(modified=now)),
            ("missing-last-modified", dict(inputs=valid_inputs)),
            ("malformed-last-modified", dict(raw_headers={"x-amz-meta-inputs": valid_inputs, "last-modified": "not-a-date"})),
            ("future-last-modified", dict(inputs=valid_inputs, modified=now + timedelta(hours=1))),
        ]:
            with self.subTest(case=label):
                self.write_remote_meta(**meta_kwargs)
                ready, stdout = self.restore()
                self.assertFalse(ready)
                self.assertIn("incompatible or expired", stdout)
                self.assertFalse((self.runner / "unpacked").exists())
                self.assertFalse(self.home.exists())
        tar.unlink()
        self.write_remote_meta(
            inputs=valid_inputs,
            modified=now,
            prefix_headers="HTTP/1.1 100 Continue\r\n\r\n",
        )
        ready, stdout = self.restore()
        self.assertTrue(ready, stdout)
        self.assertEqual((self.home / "boot-id").read_text(), "test boot")

    def test_corrupt_archive_cleans_up_without_ready(self):
        self.publish()
        (self.runner / "remote").write_bytes(b"corrupt-zstd-stream")
        ready, stdout = self.restore()
        self.assertFalse(ready)
        self.assertIn("::warning::Release AVD restore skipped", stdout)
        self.assertFalse(self.home.exists())

    def test_restore_does_not_reclaim_an_existing_directory(self):
        self.publish()
        self.home.mkdir()
        other = self.home / "owned-elsewhere"
        other.touch()
        ready, _ = self.restore()
        self.assertFalse(ready)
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
        self.assertFalse((self.root / "avd.headers").exists())
        self.assertFalse(self.home.exists())
        self.assertTrue(self.image.exists())

    def test_changed_sdk_skips_extraction(self):
        self.publish()
        tar = self.runner / "tar"
        tar.write_text("#!/bin/sh\ntouch unpacked\n")
        tar.chmod(0o755)
        (self.image / "source.properties").write_text("Pkg.Revision=2\n")
        ready, stdout = self.restore()
        self.assertFalse(ready)
        self.assertIn("incompatible or expired", stdout)
        self.assertFalse((self.runner / "unpacked").exists())
        self.assertFalse(self.home.exists())

    def test_expired_snapshot_skips_extraction(self):
        self.publish(age_days=14)
        tar = self.runner / "tar"
        tar.write_text("#!/bin/sh\ntouch unpacked\n")
        tar.chmod(0o755)
        ready, stdout = self.restore()
        self.assertFalse(ready)
        self.assertIn("incompatible or expired", stdout)
        self.assertFalse((self.runner / "unpacked").exists())
        self.assertFalse(self.home.exists())

    def test_seed_rejects_external_files(self):
        (self.home / "unexpected").symlink_to(self.root / "adbkey")
        with self.assertRaises(ValueError):
            release_avd.pack(self.home)
        self.assertFalse((self.root / "avd-inputs").exists())


class GmdAvdTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.runner = Path(temporary.name)
        self.root = self.runner / "gmd"
        self.runtime_sdk = self.runner / "runtime-sdk"
        self.staging_sdk = self.root / "sdk"
        self.home = release_avd.gmd_home(self.root)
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
        write_curl_stub(self.runner)

    def write_remote_meta(self, *, status="200", inputs=None, modified=None, raw_headers=None, prefix_headers=""):
        headers = dict(raw_headers) if raw_headers is not None else {}
        if inputs is not None:
            headers["x-amz-meta-inputs"] = inputs
        if modified is not None:
            headers["last-modified"] = format_datetime(modified, usegmt=True)
        (self.runner / "remote-meta.json").write_text(
            json.dumps({"status": status, "headers": headers, "prefix_headers": prefix_headers}), encoding="utf-8",
        )

    def publish(self, *, age_days=0):
        release_avd.pack_gmd(self.root, self.runtime_sdk, versions_toml=self.versions)
        inputs = (self.root / "avd-inputs").read_text(encoding="ascii").strip()
        (self.root / "avd.tar.zst").rename(self.runner / "remote")
        (self.root / "avd-inputs").unlink()
        self.write_remote_meta(
            inputs=inputs,
            modified=datetime.now(timezone.utc) - timedelta(days=age_days),
        )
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
        self.assertFalse((self.root / "avd.headers").exists())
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
        self.publish(age_days=8)
        self.assertTrue(self.restore())
        self.assertTrue((self.root / "refresh").exists())
        self.assertTrue(release_avd.check_gmd_refresh(self.root))

    def test_missing_restore_requests_refresh(self):
        shutil.rmtree(self.home)
        self.write_remote_meta(status="404")
        self.assertFalse(self.restore())
        self.assertFalse(self.home.exists())
        (self.runner / "gmd-avd-url").unlink()
        self.assertFalse(self.restore())
        self.assertTrue(release_avd.check_gmd_refresh(self.root))
        snapshot = release_avd.gmd_snapshot(self.home)
        snapshot.parent.mkdir(parents=True)
        snapshot.write_bytes(b"cold-setup-snapshot")
        self.ram.write_bytes(b"memory")
        self.assertTrue(release_avd.check_gmd_refresh(self.root))

    def test_changed_agp_or_sdk_skips_extraction(self):
        self.assertEqual(
            release_avd.gmd_fingerprint(
                f"{self.root}/", f"{self.runtime_sdk}/", self.staging_sdk, versions_toml=self.versions,
            ),
            release_avd.gmd_fingerprint(
                self.root, self.runtime_sdk, self.staging_sdk, versions_toml=self.versions,
            ),
        )
        self.publish()
        tar = self.runner / "tar"
        tar.write_text("#!/bin/sh\ntouch unpacked\n")
        tar.chmod(0o755)
        self.versions.write_text('agp = "9.6.0"\n', encoding="utf-8")
        self.assertFalse(self.restore())
        self.assertFalse((self.runner / "unpacked").exists())
        self.assertFalse(self.home.exists())

        self.versions.write_text('agp = "9.5.3"\n', encoding="utf-8")
        (self.staging_sdk / "emulator/source.properties").write_text("Pkg.Revision=2\n")
        self.assertFalse(self.restore())
        self.assertFalse((self.runner / "unpacked").exists())
        self.assertFalse(self.home.exists())

    def test_corrupt_archive_cleans_up_without_ready(self):
        self.publish()
        (self.runner / "remote").write_bytes(b"corrupt-zstd-stream")
        with self.assertRaises(subprocess.CalledProcessError):
            self.restore()
        self.assertFalse((self.root / "ready").exists())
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
        self.assertFalse((self.root / "avd-inputs").exists())

    def test_producer_rejects_empty_ram(self):
        self.ram.write_bytes(b"")
        with self.assertRaises(ValueError):
            release_avd.pack_gmd(self.root, self.runtime_sdk, versions_toml=self.versions)
        self.assertFalse((self.root / "avd-inputs").exists())

    def test_restore_gmd_cli_deadline_stops_extraction_and_reclaims_partial_device(self):
        release_avd.pack_gmd(self.root, self.runtime_sdk)
        inputs = (self.root / "avd-inputs").read_text(encoding="ascii").strip()
        (self.root / "avd.tar.zst").rename(self.runner / "remote")
        (self.root / "avd-inputs").unlink()
        self.write_remote_meta(inputs=inputs, modified=datetime.now(timezone.utc))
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
        self.assertFalse((self.root / "avd.headers").exists())
        self.assertFalse(self.home.exists())
        self.assertTrue(self.staging_sdk.exists())


if __name__ == "__main__":
    unittest.main()
