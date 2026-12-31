"""Exercise release resolution with real commits and an isolated GitHub API."""

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

GITHUB = Path(__file__).resolve().parents[2]
RESOLVE = GITHUB / "scripts/release/resolve-release-inputs.py"
WORKFLOW = GITHUB / "workflows/release-please.yml"
MANIFEST = ".release-please-manifest.json"


class ReleaseInputsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.git("init", "-q")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.test")

        packages = {
            "turbo/apps/api": {"release-type": "node"},
            "turbo/apps/platform": {"release-type": "node"},
            "desktop": {"release-type": "simple", "component": "desktop"},
            "crates/runner": {"release-type": "rust", "component": "runner-rs"},
            "crates/runner-storage": {"release-type": "rust"},
            "android": {"release-type": "simple", "component": "android"},
        }
        self.write("release-please-config.json", {"packages": packages})
        self.write("turbo/apps/platform/package.json", {"name": "@okouai/app"})
        self.write("turbo/apps/api/package.json", {"name": "@okouai/api"})
        self.write("crates/runner-storage/Cargo.toml", '[package]\nname = "runner-storage"')
        versions = dict.fromkeys(packages, "1.0.0")
        self.write(MANIFEST, versions)
        self.base = self.commit("initial")

        self.changed = [path for path in packages if path != "android"]
        versions.update(dict.fromkeys(self.changed, "1.0.1"))
        self.write(MANIFEST, versions)
        self.target = self.commit("chore: release main")
        self.published = {
            tag: {
                "isDraft": False,
                "publishedAt": "2026-12-31T03:12:44Z",
                "tag": {"name": tag},
                "tagCommit": {"oid": self.target},
            }
            for tag in (
                "api-v1.0.1",
                "app-v1.0.1",
                "desktop-v1.0.1",
                "runner-rs-v1.0.1",
                "runner-storage-v1.0.1",
            )
        }
        self.write(
            "gh",
            r"""#!/usr/bin/env python3
import json, os, re, sys
published = json.loads(os.environ["RELEASES"])
query = next(arg for arg in sys.argv if arg.startswith("query="))
requested = re.findall(r'(\w+):\s*release\(tagName:\s*"([^"]+)"\)', query)
print(json.dumps({"data": {"repository": {alias: published.get(tag) for alias, tag in requested}}}))
""",
        )
        (self.root / "gh").chmod(0o755)

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True).strip()

    def write(self, name, value):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value if isinstance(value, str) else json.dumps(value))

    def commit(self, message):
        self.git("add", ".")
        self.git("commit", "-qm", message)
        return self.git("rev-parse", "HEAD")

    def resolve(self, created, *, shas=None, success=True):
        output = self.root / "outputs"
        output.write_text("")
        result = subprocess.run(
            ["python3", RESOLVE],
            cwd=self.root,
            env={
                "PATH": f"{self.root}:{os.environ['PATH']}",
                "GITHUB_REPOSITORY": "owner/repo",
                "GITHUB_OUTPUT": str(output),
                "RELEASES": json.dumps(self.published),
                "PATHS_RELEASED": json.dumps(created),
                "RELEASE_SHAS": json.dumps(
                    shas if shas is not None else [None, "", *[self.target] * len(created)]
                ),
            },
            text=True,
            capture_output=True,
            check=False,
        )
        if not success:
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(output.read_text(), "")
            return result.stderr
        self.assertEqual(result.returncode, 0, result.stderr)
        return dict(line.split("=", 1) for line in output.read_text().splitlines())

    def test_retry_recovers_the_entire_release_before_the_push_head(self):
        self.git("commit", "--allow-empty", "-qm", "fix: later merge")
        head = self.git("rev-parse", "HEAD")
        self.write(
            "push.json",
            {
                "commits": [
                    {"id": self.target, "message": "chore: release main (#1)"},
                    {"id": head, "message": "fix: later merge"},
                ]
            },
        )
        detect = subprocess.check_output(
            [
                "yq",
                "-r",
                '.jobs.detect-release-commit.steps[] | select(.id == "detect").run',
                WORKFLOW,
            ],
            text=True,
        )
        subprocess.run(
            ["bash", "-c", detect],
            cwd=self.root,
            check=True,
            env={"GITHUB_EVENT_PATH": "push.json", "GITHUB_OUTPUT": "target"},
        )
        target = (self.root / "target").read_text().strip().removeprefix("target=")
        self.assertEqual(target, self.target)
        self.git("checkout", "--quiet", target)

        first = self.resolve(self.changed)
        retry = self.resolve(["crates/runner-storage"])
        self.assertEqual(first, retry)
        self.assertEqual(retry["release_target"], self.target)
        self.assertEqual(retry["releases_created"], "true")
        self.assertEqual(retry["turbo/apps/api--release_created"], "true")
        self.assertEqual(retry["turbo/apps/platform--tag_name"], "app-v1.0.1")
        self.assertEqual(retry["crates/runner--version"], "1.0.1")
        self.assertNotIn("android--release_created", retry)
        self.assertCountEqual(
            json.loads(retry["release_tags"]), [*self.published, "okou-desktop-v1.0.1"]
        )

    def test_unverified_earlier_release_blocks_all_outputs(self):
        tag = "api-v1.0.1"
        published = self.published[tag]
        for release in (
            None,
            {**published, "isDraft": True},
            {**published, "tag": None},
            {**published, "tagCommit": {"oid": self.base}},
        ):
            with self.subTest(release=release):
                self.published[tag] = release
                self.assertIn(tag, self.resolve(["crates/runner-storage"], success=False))

    def test_creation_results_must_belong_to_the_release_commit(self):
        self.resolve(["desktop", "crates/runner"], shas=[self.target, self.base], success=False)
        self.resolve(["android"], success=False)


if __name__ == "__main__":
    unittest.main()
