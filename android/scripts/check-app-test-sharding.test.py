#!/usr/bin/env python3
"""Unit tests for android/scripts/check-app-test-sharding.py."""

from __future__ import annotations

import importlib.util
from pathlib import Path
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("check-app-test-sharding.py").resolve()
SPEC = importlib.util.spec_from_file_location("check_app_test_sharding", SCRIPT)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


class CheckAppTestShardingTest(unittest.TestCase):
    def _make_app(self, root: Path, files: dict[str, str], weights: str = "") -> Path:
        app_dir = root / "app"
        (app_dir / "src/test/kotlin").mkdir(parents=True)
        (app_dir / "src/sharedTest/kotlin").mkdir(parents=True)
        for rel, content in files.items():
            target = app_dir / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8")
        (app_dir / "unit-test-shard-weights.properties").write_text(weights, encoding="utf-8")
        return app_dir

    def test_clean_leaf_tests_and_shared_support_pass(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._make_app(
                Path(tmp),
                {
                    "src/test/kotlin/ai/okou/android/TestHelpers.kt": (
                        "package ai.okou.android\n\n"
                        "internal fun sharedHelper() = 42\n"
                    ),
                    "src/test/kotlin/ai/okou/android/AlphaTest.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.Test\n\n"
                        "class AlphaTest {\n"
                        "    @Test fun ok() { sharedHelper() }\n"
                        "}\n"
                    ),
                    "src/test/kotlin/ai/okou/android/BetaTest.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.Test\n\n"
                        "class BetaTest {\n"
                        "    @Test fun ok() { sharedHelper() }\n"
                        "}\n"
                    ),
                },
                weights="ai/okou/android/AlphaTest.kt=12.5\n",
            )
            errors, summary = MOD.check_static(app_dir)
            self.assertEqual(errors, [])
            self.assertIn("2 *Test.kt files", summary)

    def test_detects_same_package_and_imported_cross_test_references(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._make_app(
                Path(tmp),
                {
                    "src/test/kotlin/ai/okou/android/OwnerTest.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.Test\n\n"
                        "internal fun sharedFn() = 1\n"
                        "internal class SharedFixture\n"
                        "class OwnerTest { @Test fun a() {} }\n"
                    ),
                    "src/test/kotlin/ai/okou/android/SamePkgCallerTest.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.Test\n\n"
                        "class SamePkgCallerTest { @Test fun b() { sharedFn() } }\n"
                    ),
                    "src/test/kotlin/ai/okou/android/other/ImportCallerTest.kt": (
                        "package ai.okou.android.other\n\n"
                        "import ai.okou.android.SharedFixture\n"
                        "import org.junit.Test\n\n"
                        "class ImportCallerTest { @Test fun c() { SharedFixture() } }\n"
                    ),
                    "src/test/kotlin/ai/okou/android/other/QualifiedCallerTest.kt": (
                        "package ai.okou.android.other\n\n"
                        "import org.junit.Test\n\n"
                        "class QualifiedCallerTest { @Test fun d() { ai.okou.android.SharedFixture() } }\n"
                    ),
                },
            )
            errors, _ = MOD.check_static(app_dir)
            joined = "\n".join(errors)
            self.assertIn("SamePkgCallerTest.kt", joined)
            self.assertIn("sharedFn", joined)
            self.assertIn("ImportCallerTest.kt", joined)
            self.assertIn("QualifiedCallerTest.kt", joined)
            self.assertIn("SharedFixture", joined)

    def test_ignores_private_declarations_and_comments_and_strings(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._make_app(
                Path(tmp),
                {
                    "src/test/kotlin/ai/okou/android/FirstTest.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.Test\n\n"
                        "private fun helper() = 1\n"
                        "internal fun exported() = 2\n"
                        "class FirstTest { @Test fun a() { helper(); exported() } }\n"
                    ),
                    "src/test/kotlin/ai/okou/android/SecondTest.kt": (
                        "@file:OptIn(ExperimentalCoroutinesApi::class)\n"
                        "package ai.okou.android\n\n"
                        "import org.junit.Test\n\n"
                        "private fun helper() = 3\n"
                        "// exported() in comment\n"
                        'val text = "exported() in string"\n'
                        'val snippet = """\n'
                        "package fake.pkg\n"
                        "import ai.okou.android.exported\n"
                        '"""\n'
                        "class SecondTest { @Test fun b() { helper() } }\n"
                    ),
                },
            )
            errors, _ = MOD.check_static(app_dir)
            self.assertEqual(errors, [])

    def test_rejects_test_annotations_in_helper_files_and_shared_test_names(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._make_app(
                Path(tmp),
                {
                    "src/test/kotlin/ai/okou/android/AbstractFixture.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.runner.RunWith\n\n"
                        "@RunWith(RobolectricTestRunner::class)\n"
                        "internal abstract class AbstractFixture\n"
                    ),
                    "src/test/kotlin/ai/okou/android/BadHelper.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.Test\n\n"
                        "class BadHelper { @Test fun oops() {} }\n"
                    ),
                    "src/test/kotlin/ai/okou/android/BadConcreteRunner.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.runner.RunWith\n\n"
                        "@RunWith(RobolectricTestRunner::class)\n"
                        "class BadConcreteRunner\n"
                    ),
                    "src/sharedTest/kotlin/ai/okou/android/BadSharedTest.kt": (
                        "package ai.okou.android\n\n"
                        "internal fun fixture() = 1\n"
                    ),
                    "src/test/kotlin/ai/okou/android/ValidTest.kt": (
                        "package ai.okou.android\n\n"
                        "import org.junit.Test\n\n"
                        "class ValidTest { @Test fun ok() {} }\n"
                    ),
                },
            )
            errors, _ = MOD.check_static(app_dir)
            joined = "\n".join(errors)
            self.assertNotIn("AbstractFixture.kt", joined)
            self.assertIn("BadHelper.kt", joined)
            self.assertIn("BadConcreteRunner.kt", joined)
            self.assertIn("BadSharedTest.kt", joined)

    def test_ignores_stale_weights_while_auditing_lpt_partitions(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._make_app(
                Path(tmp),
                {
                    "src/test/kotlin/ai/okou/android/ATest.kt": (
                        "package ai.okou.android\nimport org.junit.Test\nclass ATest { @Test fun a() {} }\n"
                    ),
                    "src/test/kotlin/ai/okou/android/BTest.kt": (
                        "package ai.okou.android\nimport org.junit.Test\nclass BTest { @Test fun b() {} }\n"
                    ),
                },
                weights=(
                    "ai/okou/android/ATest.kt=10.0\n"
                    "ai/okou/android/BTest.kt=5.0\n"
                    "ai/okou/android/MissingTest.kt=30.0\n"
                ),
            )
            errors, summary = MOD.check_static(app_dir)
            self.assertEqual(errors, [])
            self.assertIn("2 weighted files (1 stale ignored)", summary)
            self.assertIn("LPT est skew: 2s=2.00x", summary)

            shards, loads = MOD.assign_lpt_shards(
                ["ai/okou/android/ATest.kt", "ai/okou/android/BTest.kt"],
                {
                    "ai/okou/android/ATest.kt": 100,
                    "ai/okou/android/BTest.kt": 50,
                    "ai/okou/android/MissingTest.kt": 300,
                },
                shard_count=2,
            )
            self.assertEqual(shards, [["ai/okou/android/ATest.kt"], ["ai/okou/android/BTest.kt"]])
            self.assertEqual(loads, [100, 50])

    def test_rejects_unsorted_duplicate_and_malformed_weights(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._make_app(
                Path(tmp),
                {
                    "src/test/kotlin/ai/okou/android/ATest.kt": (
                        "package ai.okou.android\nimport org.junit.Test\nclass ATest { @Test fun a() {} }\n"
                    ),
                    "src/test/kotlin/ai/okou/android/BTest.kt": (
                        "package ai.okou.android\nimport org.junit.Test\nclass BTest { @Test fun b() {} }\n"
                    ),
                },
                weights=(
                    "ai/okou/android/BTest.kt=5.0\n"
                    "ai/okou/android/ATest.kt=10.0\n"
                    "ai/okou/android/MissingTest.kt=3.0\n"
                    "ai/okou/android/MissingTest.kt=4.0\n"
                    "ai/okou/android/TestHelper.kt=2.0\n"
                    "/ai/okou/android/LeadingSlashTest.kt=2.0\n"
                    "ai\\okou\\android\\BackslashTest.kt=2.0\n"
                    "ai/okou/android/InvalidPrecisionTest.kt=1.25\n"
                    "ai/okou/android/ZeroWeightTest.kt=0\n"
                ),
            )
            errors, _ = MOD.check_static(app_dir)
            joined = "\n".join(errors)
            self.assertIn("duplicate shard weight entry for ai/okou/android/MissingTest.kt", joined)
            self.assertIn("sorted alphabetically", joined)
            self.assertIn("invalid *Test.kt relative path 'ai/okou/android/TestHelper.kt'", joined)
            self.assertIn("invalid *Test.kt relative path '/ai/okou/android/LeadingSlashTest.kt'", joined)
            self.assertIn("BackslashTest.kt", joined)
            self.assertIn("InvalidPrecisionTest.kt", joined)
            self.assertIn("must be > 0", joined)

    def test_lpt_partition_balances_deterministically(self) -> None:
        paths = [f"ai/okou/android/T{i:02d}Test.kt" for i in range(12)]
        weights = {
            paths[0]: 100,
            paths[1]: 90,
            paths[2]: 80,
            paths[3]: 70,
            paths[4]: 60,
            paths[5]: 50,
        }
        shards, loads = MOD.assign_lpt_shards(paths, weights, shard_count=3)
        self.assertEqual(sorted(p for s in shards for p in s), sorted(paths))
        self.assertEqual(len(set(p for s in shards for p in s)), len(paths))
        # Total = 450 + 6*15 = 540 -> ideal 180 per shard
        self.assertLessEqual(max(loads) / min(loads), 1.15)

    def test_verify_junit_shards_success_and_error_cases(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app_dir = self._make_app(
                root,
                {
                    "src/test/kotlin/ai/okou/android/OneTest.kt": (
                        "package ai.okou.android\nimport org.junit.Test\n"
                        "class OneTest { @Test fun a() {} }\n"
                        "class OneExtraTest { @Test fun b() {} }\n"
                    ),
                    "src/test/kotlin/ai/okou/android/TwoTest.kt": (
                        "package ai.okou.android\nimport org.junit.Test\n"
                        "class TwoTest { @Test fun c() {} }\n"
                    ),
                },
            )
            s0 = root / "shard0"
            s1 = root / "shard1"
            s0.mkdir()
            s1.mkdir()
            (s0 / "TEST-one.xml").write_text(
                '<testsuite name="ai.okou.android.OneTest" tests="2" failures="0" errors="0" skipped="0">'
                '<testcase classname="ai.okou.android.OneTest" name="a" time="1.5"/>'
                '<testcase classname="ai.okou.android.OneExtraTest$Nested" name="b" time="2.0"/>'
                "</testsuite>",
                encoding="utf-8",
            )
            (s1 / "TEST-two.xml").write_text(
                '<testsuite name="ai.okou.android.TwoTest" tests="1" failures="0" errors="0" skipped="0">'
                '<testcase classname="ai.okou.android.TwoTest" name="c" time="3.5"/>'
                "</testsuite>",
                encoding="utf-8",
            )
            errors, summary = MOD.verify_junit_shards(app_dir, [s0, s1])
            self.assertEqual(errors, [])
            self.assertIn("All 3 :app JVM test classes (3 cases", summary)
            self.assertIn("skew 1.00x", summary)

            # Missing class
            errors_missing, _ = MOD.verify_junit_shards(app_dir, [s0])
            self.assertTrue(any("TwoTest" in e for e in errors_missing))

            # Duplicate class across shards
            (s1 / "TEST-dup.xml").write_text(
                '<testsuite name="ai.okou.android.OneTest" tests="1" failures="0" errors="0" skipped="0">'
                '<testcase classname="ai.okou.android.OneTest" name="a" time="0.5"/>'
                "</testsuite>",
                encoding="utf-8",
            )
            errors_dup, _ = MOD.verify_junit_shards(app_dir, [s0, s1])
            self.assertTrue(any("Duplicate JVM test class" in e for e in errors_dup))
            (s1 / "TEST-dup.xml").unlink()

            # Skipped test rejected
            (s1 / "TEST-two.xml").write_text(
                '<testsuite name="ai.okou.android.TwoTest" tests="1" failures="0" errors="0" skipped="1">'
                '<testcase classname="ai.okou.android.TwoTest" name="c" time="0.0"><skipped/></testcase>'
                "</testsuite>",
                encoding="utf-8",
            )
            errors_skip, _ = MOD.verify_junit_shards(app_dir, [s0, s1])
            self.assertTrue(any("skipped" in e for e in errors_skip))

            # DTD rejected
            (s1 / "TEST-two.xml").write_text(
                '<!DOCTYPE testsuite><testsuite name="ai.okou.android.TwoTest" tests="1">'
                '<testcase classname="ai.okou.android.TwoTest" name="c" time="0.1"/>'
                "</testsuite>",
                encoding="utf-8",
            )
            errors_dtd, _ = MOD.verify_junit_shards(app_dir, [s0, s1])
            self.assertTrue(any("DTD" in e for e in errors_dtd))

            # Malformed XML rejected cleanly
            (s1 / "TEST-two.xml").write_text("<testsuite><unclosed>", encoding="utf-8")
            errors_bad_xml, _ = MOD.verify_junit_shards(app_dir, [s0, s1])
            self.assertTrue(any("Malformed JVM JUnit report" in e for e in errors_bad_xml))

            # Missing classname/name rejected cleanly
            (s1 / "TEST-two.xml").write_text(
                '<testsuite name="ai.okou.android.TwoTest" tests="1">'
                '<testcase time="0.1"/>'
                "</testsuite>",
                encoding="utf-8",
            )
            errors_missing_attr, _ = MOD.verify_junit_shards(app_dir, [s0, s1])
            self.assertTrue(any("missing classname or name" in e for e in errors_missing_attr))


if __name__ == "__main__":
    unittest.main()
