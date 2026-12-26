#!/usr/bin/env python3
"""Verify feature shard coverage, result directory listing, and --rerun-tests wiring in check.sh."""

from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


ANDROID_ROOT = Path(__file__).resolve().parent.parent
CHECK_SCRIPT = Path(__file__).with_name("check.sh")
SETTINGS_GRADLE = ANDROID_ROOT / "settings.gradle.kts"
FEATURE_INCLUDE_RE = re.compile(r'include\(":feature:([a-z0-9-]+)"\)')
RESULT_DIR_RE = re.compile(r"^feature/([a-z0-9-]+)/build/test-results/testDebugUnitTest$")


class CheckScriptTest(unittest.TestCase):
    def _result_dirs(self, shard: str) -> list[str]:
        res = subprocess.run(
            ["bash", str(CHECK_SCRIPT), "--ci-feature-test-result-dirs", shard],
            text=True,
            capture_output=True,
            check=True,
        )
        return [line for line in res.stdout.splitlines() if line]

    def _run_with_stub_gradle(self, *args: str) -> subprocess.CompletedProcess[str]:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            scripts = root / "scripts"
            scripts.mkdir()
            shutil.copy2(CHECK_SCRIPT, scripts / "check.sh")
            stub = scripts / "gradle.sh"
            stub.write_text("#!/usr/bin/env bash\nprintf '%s\\n' \"$@\"\n", encoding="utf-8")
            stub.chmod(0o755)
            return subprocess.run(
                ["bash", str(scripts / "check.sh"), *args],
                text=True,
                capture_output=True,
            )

    def test_feature_shards_partition_every_settings_feature_module(self) -> None:
        declared = sorted(FEATURE_INCLUDE_RE.findall(SETTINGS_GRADLE.read_text(encoding="utf-8")))
        self.assertTrue(declared, "expected at least one :feature:* module in settings.gradle.kts")

        shard_0_dirs = self._result_dirs("0")
        shard_1_dirs = self._result_dirs("1")
        self.assertTrue(shard_0_dirs)
        self.assertTrue(shard_1_dirs)

        shard_0 = [RESULT_DIR_RE.fullmatch(d).group(1) for d in shard_0_dirs]  # type: ignore[union-attr]
        shard_1 = [RESULT_DIR_RE.fullmatch(d).group(1) for d in shard_1_dirs]  # type: ignore[union-attr]
        self.assertEqual(len(shard_0), len(set(shard_0)), "duplicate modules in shard 0")
        self.assertEqual(len(shard_1), len(set(shard_1)), "duplicate modules in shard 1")
        self.assertEqual(set(shard_0) & set(shard_1), set(), "feature shards must be disjoint")
        self.assertEqual(sorted(shard_0 + shard_1), declared)

    def test_invalid_shard_arguments_fail_closed(self) -> None:
        for bad_args in (
            ("--ci-feature-test-result-dirs",),
            ("--ci-feature-test-result-dirs", ""),
            ("--ci-feature-test-result-dirs", "2"),
            ("--ci-feature-test-result-dirs", "0", "extra"),
            ("--ci-feature-tests", "--shard"),
            ("--ci-feature-tests", "--shard", ""),
            ("--ci-feature-tests", "--shard", "2"),
            ("--ci-feature-tests", "--shard", "invalid"),
        ):
            with self.subTest(args=bad_args):
                res = self._run_with_stub_gradle(*bad_args)
                self.assertNotEqual(res.returncode, 0)

    def test_ci_module_tests_rerun_tests_marks_only_test_tasks(self) -> None:
        cached = self._run_with_stub_gradle("--ci-module-tests", "--no-daemon")
        self.assertEqual(cached.returncode, 0, cached.stderr)
        cached_args = cached.stdout.splitlines()
        self.assertEqual(cached_args[0], "spotlessCheck")
        self.assertEqual(cached_args[-1], "--no-daemon")
        self.assertNotIn("--rerun", cached_args)

        rerun = self._run_with_stub_gradle("--ci-module-tests", "--rerun-tests", "--no-daemon")
        self.assertEqual(rerun.returncode, 0, rerun.stderr)
        rerun_args = rerun.stdout.splitlines()
        self.assertEqual(rerun_args[0], "spotlessCheck")
        self.assertNotEqual(rerun_args[1], "--rerun")
        self.assertEqual(rerun_args[-1], "--no-daemon")

        test_tasks = cached_args[1:-1]
        expected_rerun = ["spotlessCheck"]
        for task in test_tasks:
            expected_rerun.extend([task, "--rerun"])
        expected_rerun.append("--no-daemon")
        self.assertEqual(rerun_args, expected_rerun)

    def test_ci_feature_tests_shard_and_rerun_match_result_dirs(self) -> None:
        for shard in ("0", "1"):
            with self.subTest(shard=shard):
                dirs = self._result_dirs(shard)
                expected_tasks = [
                    f":feature:{RESULT_DIR_RE.fullmatch(d).group(1)}:testDebugUnitTest"  # type: ignore[union-attr]
                    for d in dirs
                ]
                cached = self._run_with_stub_gradle(
                    "--ci-feature-tests", "--shard", shard, "--no-daemon"
                )
                self.assertEqual(cached.returncode, 0, cached.stderr)
                self.assertEqual(cached.stdout.splitlines(), [*expected_tasks, "--no-daemon"])

                rerun = self._run_with_stub_gradle(
                    "--ci-feature-tests", "--shard", shard, "--rerun-tests", "--no-daemon"
                )
                self.assertEqual(rerun.returncode, 0, rerun.stderr)
                expected_rerun: list[str] = []
                for task in expected_tasks:
                    expected_rerun.extend([task, "--rerun"])
                expected_rerun.append("--no-daemon")
                self.assertEqual(rerun.stdout.splitlines(), expected_rerun)


if __name__ == "__main__":
    unittest.main()
