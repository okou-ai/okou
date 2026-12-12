#!/usr/bin/env python3
"""Exercise locked source preparation with real Git repositories and clones."""

import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("prepare-package-sources.py")


class PackageSourceTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.origin = self.root / "dependency.git"
        self.origin.mkdir()
        self.git("init", "--quiet", "--initial-branch=main", str(self.origin))
        self.git("-C", str(self.origin), "config", "user.name", "Package Source Test")
        self.git(
            "-C", str(self.origin), "config", "user.email", "package@example.invalid"
        )
        self.git("-C", str(self.origin), "config", "commit.gpgsign", "false")
        self.commit("locked")
        self.revision = self.git("-C", str(self.origin), "rev-parse", "HEAD").strip()
        self.commit("newer")
        self.build = self.root / "build"
        self.build.mkdir()
        self.resolved = self.root / "Package.resolved"
        self.pins = [
            {
                "identity": "dependency",
                "location": self.origin.as_uri(),
                "state": {"revision": self.revision, "version": "1.0.0"},
            }
        ]

    def git(self, *args, env=None):
        return subprocess.check_output(["git", *args], text=True, env=env)

    def commit(self, content):
        (self.origin / "source").write_text(content)
        self.git("-C", str(self.origin), "add", "source")
        self.git("-C", str(self.origin), "commit", "--quiet", "-m", content)

    def prepare(self):
        self.resolved.write_text(json.dumps({"pins": self.pins}))
        return subprocess.run(
            ["python3", str(SCRIPT), str(self.resolved), str(self.build)],
            text=True,
            capture_output=True,
            check=False,
        )

    def receive(self, sources):
        target = self.root / "receiver"
        target.mkdir()
        result = subprocess.run(
            ["python3", str(SCRIPT), str(self.resolved), str(target), str(sources)],
            text=True,
            capture_output=True,
            check=False,
        )
        return target, result

    def test_system_git_clones_exact_locked_sources_without_the_upstream(self):
        before = json.dumps({"pins": self.pins})
        result = self.prepare()
        self.assertEqual(result.returncode, 0, result.stderr)
        received = self.root / "downloaded-sources"
        shutil.move(result.stdout.strip(), received)
        target, result = self.receive(received)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.resolved.read_text(), before)
        self.origin.rename(self.root / "offline")
        env = os.environ | {
            "GIT_CONFIG_COUNT": "1",
            "GIT_CONFIG_KEY_0": "include.path",
            "GIT_CONFIG_VALUE_0": str(target / "package-sources.gitconfig"),
        }
        for index, url in enumerate((self.origin.as_uri(), self.origin.as_uri()[:-4])):
            with self.subTest(url=url):
                clone = self.root / f"clone-{index}"
                self.git("clone", "--quiet", "--mirror", url, str(clone), env=env)
                self.assertEqual(
                    self.git("-C", str(clone), "rev-parse", "HEAD").strip(),
                    self.revision,
                )
                self.assertEqual(
                    self.git("-C", str(clone), "rev-list", "--count", "HEAD").strip(),
                    "1",
                )
                self.assertEqual(
                    self.git("-C", str(clone), "show", "1.0.0:source").strip(), "locked"
                )

    def test_restored_packages_require_the_entire_locked_graph(self):
        self.resolved.write_text(json.dumps({"pins": self.pins}))
        packages = self.build / "SourcePackages"
        checkout = packages / "checkouts/Dependency"
        checkout.parent.mkdir(parents=True)
        command = [
            "python3",
            str(SCRIPT),
            "--check-cache",
            str(self.resolved),
            str(self.build),
        ]
        self.git("clone", "-q", str(self.origin), str(checkout))
        (packages / "workspace-state.json").write_text("{}")
        self.assertEqual(subprocess.run(command, check=False).returncode, 1)
        self.git("-C", str(checkout), "checkout", "-q", self.revision)
        self.assertEqual(subprocess.run(command, check=False).returncode, 0)
        (checkout / "source").write_text("changed")
        self.assertEqual(subprocess.run(command, check=False).returncode, 1)
        self.git("-C", str(checkout), "restore", "source")
        self.pins.append(dict(self.pins[0], identity="missing"))
        self.resolved.write_text(json.dumps({"pins": self.pins}))
        self.assertEqual(subprocess.run(command, check=False).returncode, 1)

    def test_received_sources_must_match_every_locked_revision(self):
        result = self.prepare()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.pins[0]["state"]["revision"] = self.git(
            "-C", str(self.origin), "rev-parse", "HEAD"
        ).strip()
        self.resolved.write_text(json.dumps({"pins": self.pins}))
        target, result = self.receive(Path(result.stdout.strip()))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Prepared source revision differs", result.stderr)
        self.assertFalse((target / "package-sources.gitconfig").exists())

    def test_transient_fetch_failure_is_retried_in_a_clean_repository(self):
        self.resolved.write_text(json.dumps({"pins": self.pins}))
        offline = self.root / "offline"
        self.origin.rename(offline)
        with subprocess.Popen(
            ["python3", str(SCRIPT), str(self.resolved), str(self.build)],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        ) as process:
            stderr = ""
            # Restore the origin while the script waits after reporting the failure.
            while self.origin.as_uri() not in stderr and (
                line := process.stderr.readline()
            ):
                stderr += line
            offline.rename(self.origin)
            stderr += process.stderr.read()
            stdout = process.stdout.read()
        self.assertEqual(process.returncode, 0, stderr)
        repo = Path(stdout.strip()) / "0"
        self.assertEqual(
            self.git("--git-dir", str(repo), "show", "pinned:source").strip(), "locked"
        )
        self.assertEqual(
            self.git("--git-dir", str(repo), "rev-parse", "1.0.0").strip(),
            self.revision,
        )
        self.assertTrue((self.build / "package-sources.gitconfig").exists())

    def test_failed_fetch_does_not_publish_a_partial_source_configuration(self):
        self.pins[0]["state"]["revision"] = "0" * 40
        result = self.prepare()
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.build / "package-sources.gitconfig").exists())


if __name__ == "__main__":
    unittest.main()
