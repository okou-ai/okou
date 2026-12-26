#!/usr/bin/env python3
"""Check JVM class size and flag slow cases in Gradle JUnit reports."""

from collections import Counter
from pathlib import Path
import sys
from xml.parsers import expat


MAX_CASES = 20
TARGET_CASE_SECONDS = 5


def warn_if_slow(attributes):
    # A cold Robolectric sandbox can dominate the first case. Timing is advisory.
    try:
        seconds = float(attributes.get("time", 0))
    except ValueError:
        return
    if seconds > TARGET_CASE_SECONDS:
        case = ".".join(attributes[key] for key in ("classname", "name") if key in attributes)
        # Parameterized display names are data in a GitHub Actions command.
        case = case.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::warning::JVM case {case} took {seconds}s (target <= {TARGET_CASE_SECONDS}s)")


def violations(*directories):
    if not directories:
        raise ValueError("At least one JVM JUnit results directory is required")

    errors = []
    counts = Counter()

    def reject_doctype(*_):
        raise ValueError("JVM JUnit reports must not contain a DTD")

    for directory in directories:
        directory_path = Path(directory)
        directory_cases = 0

        def count_case(name, attributes):
            nonlocal directory_cases
            if name == "testcase":
                # Match the top-level class boundary used by the Gradle shard filter.
                class_name = attributes["classname"].split("$", 1)[0]
                counts[class_name] += 1
                directory_cases += 1
                warn_if_slow(attributes)

        for report in sorted(directory_path.glob("TEST-*.xml")):
            parser = expat.ParserCreate()
            parser.StartElementHandler = count_case
            parser.StartDoctypeDeclHandler = reject_doctype
            with report.open("rb") as stream:
                parser.ParseFile(stream)

        if directory_cases == 0:
            errors.append(f"No JVM JUnit cases found in {directory_path}")

    for class_name, count in sorted(counts.items()):
        if count > MAX_CASES:
            errors.append(
                f"{class_name} has {count} JVM test cases (limit {MAX_CASES}). "
                f"Split independent behaviors into top-level classes of at most {MAX_CASES} cases."
            )
    return errors


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(
            "Usage: check-jvm-test-counts.py <junit-results-dir> [<junit-results-dir> ...]"
        )
    errors = violations(*(Path(arg) for arg in sys.argv[1:]))
    if errors:
        sys.exit("\n".join(errors))
