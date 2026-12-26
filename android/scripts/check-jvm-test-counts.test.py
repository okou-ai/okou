#!/usr/bin/env python3
"""Exercise the JVM class size check against Gradle-style JUnit reports."""

from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from xml.etree import ElementTree


CHECK = Path(__file__).with_name("check-jvm-test-counts.py")


class JvmTestCountsTest(unittest.TestCase):
    def write_reports(self, directory, counts):
        for class_name, count in counts.items():
            report = ElementTree.Element("testsuite", name=class_name, tests=str(count))
            for index in range(count):
                ElementTree.SubElement(
                    report, "testcase", classname=class_name, name=f"case[{index}]"
                )
            ElementTree.ElementTree(report).write(Path(directory) / f"TEST-{class_name}.xml")

    def check_counts(self, *directory_counts):
        with tempfile.TemporaryDirectory() as root:
            directories = []
            for index, counts in enumerate(directory_counts):
                directory = Path(root) / f"module-{index}"
                directory.mkdir()
                self.write_reports(directory, counts)
                directories.append(str(directory))
            return subprocess.run([sys.executable, CHECK, *directories], capture_output=True, text=True)

    def test_counts_nested_classes_and_parameterized_invocations_together(self):
        at_limit = self.check_counts({"app.RouteTest": 12, "app.RouteTest$Nested": 8})
        self.assertEqual(at_limit.returncode, 0, at_limit.stderr)

        over_limit = self.check_counts({"app.RouteTest": 12, "app.RouteTest$Nested": 9})
        self.assertNotEqual(over_limit.returncode, 0)
        self.assertIn("app.RouteTest has 21 JVM test cases (limit 20)", over_limit.stderr)

    def test_independent_top_level_classes_each_get_the_full_limit(self):
        result = self.check_counts({"app.DirectoryTest": 20, "app.RouteTest": 20})
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_missing_cases_fail_the_check(self):
        result = self.check_counts({})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("No JVM JUnit cases found", result.stderr)

    def test_multiple_module_directories_are_checked_independently_and_together(self):
        passing = self.check_counts({"app.RouteTest": 20}, {"core.DatabaseTest": 18})
        self.assertEqual(passing.returncode, 0, passing.stderr)

        over_in_second = self.check_counts({"app.RouteTest": 10}, {"core.DatabaseTest": 21})
        self.assertNotEqual(over_in_second.returncode, 0)
        self.assertIn("core.DatabaseTest has 21 JVM test cases (limit 20)", over_in_second.stderr)

        empty_second = self.check_counts({"app.RouteTest": 10}, {})
        self.assertNotEqual(empty_second.returncode, 0)
        self.assertIn("No JVM JUnit cases found", empty_second.stderr)
        self.assertIn("module-1", empty_second.stderr)

        split_across_dirs = self.check_counts(
            {"app.RouteTest": 12}, {"app.RouteTest$Nested": 9}
        )
        self.assertNotEqual(split_across_dirs.returncode, 0)
        self.assertIn("app.RouteTest has 21 JVM test cases (limit 20)", split_across_dirs.stderr)

    def test_missing_cli_arguments_fail_with_usage(self):
        result = subprocess.run([sys.executable, CHECK], capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Usage:", result.stderr)

    def test_reports_with_document_types_fail_the_check(self):
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "TEST-app.RouteTest.xml").write_text(
                '<!DOCTYPE testsuite [<!ENTITY suite "app.RouteTest">]>'
                '<testsuite><testcase classname="&suite;" name="case"/></testsuite>'
            )
            result = subprocess.run([sys.executable, CHECK, directory], capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("must not contain a DTD", result.stderr)


if __name__ == "__main__":
    unittest.main()
