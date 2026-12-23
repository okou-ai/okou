"""Exercise the release archives and the unpacked build used by Desktop."""

import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]


class PackageTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        for directory in ("src", "keys", "scripts"):
            shutil.copytree(ROOT / directory, self.root / directory)
        for name in ("package.json", "manifest.json"):
            shutil.copyfile(ROOT / name, self.root / name)

    def build(self, *args):
        return subprocess.run(
            [sys.executable, "scripts/build.py", *args],
            cwd=self.root, capture_output=True, text=True, check=True,
        ).stdout.strip()

    def test_release_matches_desktop(self):
        version = json.loads((self.root / "package.json").read_text())["version"]
        directory = self.root / "ChromeExtension"
        self.assertEqual(self.build("--unpacked", directory), "poamihhgpdaecnbkadnjdbnnbbcjbjbc")
        self.build()
        archive = self.root / "dist" / f"desktop-browser-extension-{version}.zip"
        expected = {path.name: path.read_bytes() for path in directory.iterdir()}
        self.assertEqual(set(expected), {"manifest.json"} | {p.name for p in (ROOT / "src").iterdir()})
        with ZipFile(archive) as package:
            self.assertCountEqual(package.namelist(), expected.keys())
            for name, data in expected.items():
                self.assertEqual(package.read(name), data)
        manifest = json.loads(expected["manifest.json"])
        self.assertEqual(manifest["version"], version)
        self.assertEqual(manifest["name"], "Okou Chrome Extension")
        first = archive.read_bytes()
        self.build()
        self.assertEqual(archive.read_bytes(), first)

    def test_web_store_archive_only_removes_the_bundled_key(self):
        version = json.loads((self.root / "package.json").read_text())["version"]
        self.build()
        dist = self.root / "dist"
        archive = dist / f"okou-chrome-webstore-{version}.zip"
        with ZipFile(archive) as store, ZipFile(dist / f"desktop-browser-extension-{version}.zip") as desktop:
            self.assertCountEqual(store.namelist(), desktop.namelist())
            for name in desktop.namelist():
                if name == "manifest.json":
                    expected = json.loads(desktop.read(name))
                    self.assertTrue(expected.pop("key"))
                    self.assertEqual(json.loads(store.read(name)), expected)
                else:
                    self.assertEqual(store.read(name), desktop.read(name))
        first = archive.read_bytes()
        self.build()
        self.assertEqual(archive.read_bytes(), first)

    def test_development_origin_and_verification(self):
        directory = self.root / "ChromeExtension"
        origin = self.build("--development", "--unpacked", directory)
        self.assertEqual(origin, "hhgdkphkgelbkkpkmhipademihjdgfcd")
        manifest = json.loads((directory / "manifest.json").read_bytes())
        self.assertEqual(manifest["name"], "Okou Chrome Extension (Dev)")
        self.assertEqual(self.build("--development", "--verify", directory), origin)
        with self.assertRaises(subprocess.CalledProcessError):
            self.build("--verify", directory)
        (directory / "worker.js").write_text("changed")
        with self.assertRaises(subprocess.CalledProcessError):
            self.build("--development", "--verify", directory)

    def test_rejects_invalid_chrome_versions(self):
        for version in ("1.0.0-beta", "0.01.2", "0.0.0", "1.0.65536"):
            with self.subTest(version=version):
                for name in ("package.json", "manifest.json"):
                    path = self.root / name
                    content = json.loads(path.read_text())
                    content["version"] = version
                    path.write_text(json.dumps(content))
                with self.assertRaises(subprocess.CalledProcessError) as error:
                    self.build()
                self.assertIn("version", error.exception.stderr)

    def test_rejects_version_drift(self):
        manifest = self.root / "manifest.json"
        content = json.loads(manifest.read_bytes())
        content["version"] = "12.34.56"
        manifest.write_text(json.dumps(content))
        with self.assertRaises(subprocess.CalledProcessError) as error:
            self.build()
        self.assertIn("versions must match", error.exception.stderr)


if __name__ == "__main__":
    unittest.main()
