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
        self.lint_cache = self.root / "lint-cache"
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
        # Use the locked local Git dependency as the SwiftLint upstream too.
        extension = self.package / "Source/SwiftLintExtraRules"
        extension.mkdir(parents=True)
        (extension / "Exports.swift").touch()
        (self.package / "LICENSE").write_text("test license")
        self.git("add", ".", cwd=self.package)
        self.git("commit", "-qm", "dependency", cwd=self.package)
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
        for name in (
            "prepare-package-sources.py",
            "archive-promotion.py",
            "ci-swiftlint.sh",
            "install-swiftlint.sh",
        ):
            shutil.copy(SCRIPTS / name, scripts)
        # Rendezvous before each simulated compiler can finish. A serialized
        # orchestration will time out instead of silently passing this test.
        rendezvous = """
set -euo pipefail
touch "$RUNNER_TEMP/$stage"
for i in {1..100}; do
  if [[ -f "$RUNNER_TEMP/app" && -f "$RUNNER_TEMP/archive" && -f "$RUNNER_TEMP/pkg" && -f "$RUNNER_TEMP/lint" ]]; then
    break
  fi
  sleep .02
done
test -f "$RUNNER_TEMP/app" && test -f "$RUNNER_TEMP/archive" && test -f "$RUNNER_TEMP/pkg" && test -f "$RUNNER_TEMP/lint" || exit 9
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
        self.lint_fixture(pin["state"]["revision"], rendezvous)
        self.git("add", ".")
        self.commit("initial")
        self.env["GITHUB_SHA"] = self.env["QUEUE_SHA"]

    def lint_fixture(self, revision, rendezvous):
        """Run the real installer and lint lane with local compiler and check commands."""
        ios = self.repo / "ios"
        (ios / ".swiftlint-version").write_text(f"version=1.0.0\nrevision={revision}\n")
        tool = ios / "Tools/SwiftLint"
        (tool / "Rules").mkdir(parents=True)
        (tool / "Tests").mkdir()
        shutil.copy(SCRIPTS.parent / "Tools/SwiftLint/build.py", tool)
        self.rule = tool / "Rules/Test.swift"
        self.rule.write_text("// custom rule\n")
        (tool / "Tests/rules.test.py").write_text(
            "import os, sys\nsys.exit(int(os.environ.get('RULE_STATUS', 0)))\n"
        )
        (ios / "scripts/test-lint.sh").write_text('exit "${SCOPE_STATUS:-0}"\n')
        (ios / "scripts/lint.sh").write_text('exit "${LINT_STATUS:-0}"\n')
        tools = self.root / "bin"
        tools.mkdir()
        self.env.update(
            PATH=f"{tools}:{self.env['PATH']}",
            GIT_ALLOW_PROTOCOL="file",
            GIT_CONFIG_COUNT="1",
            GIT_CONFIG_KEY_0=f"url.{self.package.as_uri()}.insteadOf",
            GIT_CONFIG_VALUE_0="https://github.com/realm/SwiftLint.git",
        )
        for name, command in {
            "swiftlint": "echo 1.0.0\n",
            "swift": """set -eu
if [[ $1 == --version ]]; then echo 'test swift'
elif [[ $* == *--show-bin-path* ]]; then dirname "$0"
else touch "$RUNNER_TEMP/compiled"
fi
""",
            "xcrun": "stage=lint\n" + rendezvous + 'exit "${FORMAT_STATUS:-0}"\n',
        }.items():
            path = tools / name
            path.write_text("#!/bin/bash\n" + command)
            path.chmod(0o755)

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
            [
                sys.executable,
                "-I",
                SCRIPTS / "ci-native.py",
                self.cache,
                self.lint_cache,
            ],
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
        self.assertTrue((self.root / "first/compiled").exists())
        self.assertFalse(list(self.cache.rglob("Build")))
        self.commit("change")
        (self.root / "first").rename(self.root / "finished")
        self.assertIn("restored: True", self.trial("first"))
        work = self.root / "first"
        self.assertFalse((work / "compiled").exists())
        receipt = work / "okou-ios-promotion/inputs.json"
        self.assertEqual(receipt.read_bytes(), (work / "lint-inputs.json").read_bytes())
        self.assertEqual(
            receipt.read_bytes(), (work / "package-inputs.json").read_bytes()
        )
        self.assertIn("restored: False", self.trial("unmerged"))
        self.commit("new toolchain")
        self.assertIn("restored: False", self.trial("other", tools="different"))
        self.assertTrue((self.root / "other/compiled").exists())

    def test_changed_lint_rules_rebuild_the_tool_even_with_a_warm_compiler(self):
        self.trial("base")
        self.rule.write_text("// new rule\n")
        self.commit("new lint rule")
        self.commit("queued after rule change")
        self.assertIn("Restored local Xcode compilation caches", self.trial("next"))
        self.assertTrue((self.root / "next/compiled").exists())

    def test_queue_rule_changes_cannot_build_or_publish_a_matching_tool(self):
        self.rule.write_text("// not on main\n")
        self.commit("queued rule")
        self.assertIn("does not match", self.trial("untrusted", 1))
        self.assertFalse((self.root / "untrusted/lint-inputs.json").exists())
        self.assertFalse(self.lint_cache.exists())

    def test_corrupt_lint_binary_cannot_run_or_publish_evidence(self):
        self.trial("base")
        self.commit("next")
        (binary,) = self.lint_cache.glob("*/swiftlint")
        binary.write_text('#!/bin/bash\ntouch "$RUNNER_TEMP/executed"\necho 1.0.0\n')
        self.assertIn("does not match", self.trial("corrupt", 1))
        self.assertFalse((self.root / "corrupt/executed").exists())
        self.assertFalse((self.root / "corrupt/lint-inputs.json").exists())
        self.assertFalse(self.cache.exists())

    def test_a_preceding_unmerged_pr_cannot_seed_the_next_build(self):
        main = self.env["QUEUE_SHA"]
        self.commit("queued")
        self.trial("first")
        (self.root / "first").rename(self.root / "finished")
        self.commit("next in queue")
        output = self.trial("first", GITHUB_SHA=main)
        self.assertNotIn("Restored local Xcode compilation caches", output)
        # The compiler cache is cold but the pinned tool came from main.
        self.assertFalse((self.root / "first/compiled").exists())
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
        for failure in ("FORMAT_STATUS", "RULE_STATUS", "SCOPE_STATUS", "LINT_STATUS"):
            with self.subTest(failure=failure):
                self.trial(failure, 1, SIM_STATUS="70", **{failure: "70"})
                self.assertFalse((self.root / failure / "lint-inputs.json").exists())
                self.assertFalse(self.cache.exists())
                self.assertFalse(self.lint_cache.exists())
        for failure in ("PACKAGE_STATUS", "ARCHIVE_STATUS", "BUILD_STATUS"):
            with self.subTest(failure=failure):
                self.trial(failure, 1, SIM_STATUS="70", **{failure: "70"})
                self.assertFalse(self.cache.exists())
                self.assertFalse(self.lint_cache.exists())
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
                if len(pids) == 4:
                    break
                time.sleep(0.05)
        finally:
            proc.terminate()
            output, _ = proc.communicate(timeout=10)
        self.assertEqual(len(pids), 4, output)
        self.assertNotEqual(proc.returncode, 0)
        self.assertFalse(self.cache.exists())
        for pid in pids:
            with self.assertRaises(ProcessLookupError):
                os.kill(int(pid.read_text()), 0)


if __name__ == "__main__":
    unittest.main()
