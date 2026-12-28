#!/usr/bin/env python3
"""Exercise release presence with real release PR and merge-group histories."""

import json
import subprocess
import tempfile
import unittest
from pathlib import Path

CHECK = Path(__file__).resolve().parents[1] / "checks/check-release-please-component-releases.sh"
MANIFEST = ".release-please-manifest.json"


class ReleasePresenceTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.git("init", "-q")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.test")
        self.write("Cargo.toml", '[workspace]\nmembers = ["tool", "service"]\nresolver = "2"')
        for name in ("tool", "service"):
            manifest = f'[package]\nname = "{name}"\nversion = "1.0.0"\nedition = "2021"\n'
            if name == "service":
                manifest += '[dependencies]\ntool = { path = "../tool" }\n'
            self.write(f"{name}/Cargo.toml", manifest)
            self.write(f"{name}/src/lib.rs", "")
        subprocess.run(["cargo", "generate-lockfile", "--offline"], cwd=self.root, check=True)
        config = {
            "packages": {
                "tool": {"release-type": "rust"},
                "service": {"release-type": "rust"},
                "android": {"release-type": "simple"},
            },
            "plugins": [
                {"type": "cargo-workspace"},
                {
                    "type": "release-dependencies",
                    "rules": [
                        {"source": "tool", "dependent": "android", "minimumBump": "minor"}
                    ],
                },
            ],
        }
        self.write("release-please-config.json", json.dumps(config))
        self.versions = dict.fromkeys(config["packages"], "1.0.0")
        self.write(MANIFEST, json.dumps(self.versions))
        self.base = self.commit()

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True).strip()

    def write(self, name, content):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)

    def commit(self):
        self.git("add", ".")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")

    def check_release(self, changed=None, **bumps):
        manifest = json.dumps(self.versions | bumps)
        self.write(MANIFEST, manifest)
        release = self.commit()
        self.git("switch", "-q", "--detach", self.base)
        base = self.base
        if changed:
            self.write(changed, "# changed\n")
            base = self.commit()
        self.write(MANIFEST, manifest)
        head = self.commit()
        return subprocess.run(
            [CHECK, base, head, release], cwd=self.root, text=True, capture_output=True
        )

    def test_script_change_requires_the_shipped_dependency_itself(self):
        result = self.check_release("tool/scripts/prepare.py", service="1.0.1", android="1.1.0")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("tool", result.stderr)

    def test_build_script_change_still_requires_workspace_consumers(self):
        result = self.check_release("tool/build.rs", tool="1.0.1", android="1.1.0")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("service", result.stderr)

    def test_source_release_requires_its_dependent_without_intervening_changes(self):
        result = self.check_release(tool="1.0.1")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("android", result.stderr)

    def test_smaller_than_configured_bump_is_insufficient(self):
        result = self.check_release(tool="1.0.1", android="1.0.1")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("android", result.stderr)

    def test_release_covers_both_workspace_and_distribution(self):
        result = self.check_release(
            "tool/scripts/prepare.py", tool="1.0.1", service="1.0.1", android="1.1.0"
        )
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_unrelated_nested_scripts_allow_independent_release(self):
        result = self.check_release("tool/tests/scripts/fixture.py", android="1.0.1")
        self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == "__main__":
    unittest.main()
