#!/usr/bin/env python3
"""Run the native coordinator with real Git inputs and controllable build processes."""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
LOCK = "ios/Okou.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"


class NativeTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.repo = self.root / "app"
        self.cache = self.root / "private-cache"
        self.package = self.root / "example"
        self.repo.mkdir()
        self.package.mkdir()
        self.env = os.environ | {
            "GIT_CONFIG_GLOBAL": str(self.root / "local-config"),
            "GIT_AUTHOR_NAME": "CI test",
            "GIT_AUTHOR_EMAIL": "ci@example.invalid",
            "GIT_COMMITTER_NAME": "CI test",
            "GIT_COMMITTER_EMAIL": "ci@example.invalid",
            "EXAMPLE": str(self.package),
        }
        for repo in (self.repo, self.package):
            self.git("init", "-q", cwd=repo)
        self.git("commit", "--allow-empty", "-qm", "dependency", cwd=self.package)
        pin = {
            "identity": "example",
            "location": self.package.as_uri(),
            "state": {"revision": self.git("rev-parse", "HEAD", cwd=self.package)},
        }
        lock = self.repo / LOCK
        lock.parent.mkdir(parents=True)
        lock.write_text(json.dumps({"pins": [pin]}))
        (self.repo / "ios/version.txt").write_text("1.2.3\n")
        scripts = self.repo / "ios/scripts"
        scripts.mkdir()
        for name in ("prepare-package-sources.py", "archive-promotion.py"):
            shutil.copy(SCRIPTS / name, scripts)
        # Rendezvous before each simulated compiler can finish. A serialized
        # orchestration will time out instead of silently passing this test.
        rendezvous = """
set -euo pipefail
touch "$RUNNER_TEMP/$stage"
for i in {1..100}; do
  if [[ -f "$RUNNER_TEMP/app" && -f "$RUNNER_TEMP/archive" && -f "$RUNNER_TEMP/pkg" ]]; then
    break
  fi
  sleep .02
done
test -f "$RUNNER_TEMP/app" && test -f "$RUNNER_TEMP/archive" && test -f "$RUNNER_TEMP/pkg" || exit 9
if [[ -n "${BLOCK:-}" ]]; then
  echo "$$" > "$RUNNER_TEMP/$stage.pid"
  exec sleep 20
fi
"""
        build = """
test -s "$GIT_CONFIG_GLOBAL"
test -d "$IOS_PACKAGE_SOURCES_DIR/0"
test ! -e "$build/DerivedData/Build"
if [[ "$IOS_SWIFTPM_CACHE_HIT" == true ]]; then
  test -f "$build/DerivedData/CompilationCache.noindex/seed"
else
  mkdir -p "$build/SourcePackages/checkouts" "$build/DerivedData/CompilationCache.noindex"
  git clone -q "$EXAMPLE" "$build/SourcePackages/checkouts/example"
  echo '{}' > "$build/SourcePackages/workspace-state.json"
fi
touch "$build/DerivedData/CompilationCache.noindex/seed"
mkdir "$build/DerivedData/Build"
"""
        (scripts / "ci-test.sh").write_text(
            'if [[ $1 == run ]]; then test -d "$RUNNER_TEMP/okou-ios-ci/DerivedData/Build" '
            '|| exit 9; exit "${SIM_STATUS:-0}"; fi\n'
            "stage=app\nbuild=$RUNNER_TEMP/okou-ios-ci\n"
            + rendezvous
            + build
            + 'exit "${BUILD_STATUS:-0}"\n'
        )
        (scripts / "build-archive.sh").write_text(
            "stage=archive\nbuild=$IOS_ARCHIVE_DIR\n"
            + rendezvous
            + build
            + 'exit "${ARCHIVE_STATUS:-0}"\n'
        )
        (scripts / "ci-package-test.sh").write_text(
            "stage=pkg\n" + rendezvous + 'exit "${PACKAGE_STATUS:-0}"\n'
        )
        self.git("add", ".")
        self.commit("initial")

    def git(self, *args, cwd=None):
        return subprocess.check_output(
            ["git", *args], cwd=cwd or self.repo, env=self.env, text=True
        ).strip()

    def commit(self, subject):
        self.git("commit", "-qam", subject, "--allow-empty")
        self.env["GITHUB_SHA"] = self.env.get("QUEUE_SHA", "")
        self.env["QUEUE_SHA"] = self.git("rev-parse", "HEAD")

    def launch(self, name, tools="test", **settings):
        temp = self.root / name
        temp.mkdir()
        (temp / "toolchain.json").write_text(json.dumps({"xcode": tools}))
        return subprocess.Popen(
            [sys.executable, "-I", SCRIPTS / "ci-native.py", self.cache],
            cwd=self.repo,
            env=self.env | {"RUNNER_TEMP": str(temp)} | settings,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )

    def trial(self, name, code=0, **settings):
        proc = self.launch(name, **settings)
        output, _ = proc.communicate(timeout=20)
        self.assertEqual(proc.returncode, code, output)
        return output

    def test_only_caches_from_a_merged_ancestor_reach_fresh_build_roots(self):
        self.assertIn("restored: False", self.trial("first"))
        self.assertFalse(list(self.cache.rglob("Build")))
        self.commit("change")
        (self.root / "first").rename(self.root / "finished")
        self.assertIn("restored: True", self.trial("first"))
        work = self.root / "first"
        receipt = work / "okou-ios-promotion/inputs.json"
        self.assertEqual(
            receipt.read_bytes(), (work / "package-inputs.json").read_bytes()
        )
        self.assertIn("restored: False", self.trial("unmerged"))
        self.commit("new toolchain")
        self.assertIn("restored: False", self.trial("other", tools="different"))

    def test_a_preceding_unmerged_pr_cannot_seed_the_next_build(self):
        main = self.env["QUEUE_SHA"]
        self.commit("queued")
        self.trial("first")
        (self.root / "first").rename(self.root / "finished")
        self.commit("next in queue")
        output = self.trial("first", GITHUB_SHA=main)
        self.assertNotIn("Restored local Xcode compilation caches", output)
        self.assertIn("restored: False", output)

    def test_moving_to_another_temp_root_re_resolves_absolute_binary_paths(self):
        self.trial("first")
        self.commit("next")
        output = self.trial("moved")
        self.assertIn("Restored local Xcode compilation caches", output)
        self.assertIn("checkouts restored: False", output)
        self.assertTrue(
            (
                self.root / "moved/previous-native-cache/okou-ios-ci/SourcePackages"
            ).is_dir()
        )

    def test_failures_never_seed_a_cache_or_mask_a_bad_build_as_infrastructure(self):
        for failure in ("PACKAGE_STATUS", "ARCHIVE_STATUS", "BUILD_STATUS"):
            with self.subTest(failure=failure):
                self.trial(failure, 1, SIM_STATUS="70", **{failure: "70"})
                self.assertFalse(self.cache.exists())
        self.trial("lost-device", 70, SIM_STATUS="70")
        self.trial("assertion", 65, SIM_STATUS="65")
        self.assertFalse(self.cache.exists())

    def test_mismatched_checkout_never_runs_a_producer(self):
        self.trial("wrong", 1, QUEUE_SHA="0" * 40)
        self.assertFalse((self.root / "wrong/app").exists())

    def test_cancellation_reaps_all_build_processes(self):
        proc = self.launch("cancel", BLOCK="1")
        try:
            for _ in range(100):
                pids = list((self.root / "cancel").glob("*.pid"))
                if len(pids) == 3:
                    break
                time.sleep(0.05)
        finally:
            proc.terminate()
            output, _ = proc.communicate(timeout=10)
        self.assertEqual(len(pids), 3, output)
        self.assertNotEqual(proc.returncode, 0)
        self.assertFalse(self.cache.exists())
        for pid in pids:
            with self.assertRaises(ProcessLookupError):
                os.kill(int(pid.read_text()), 0)


if __name__ == "__main__":
    unittest.main()
