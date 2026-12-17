#!/usr/bin/env python3
"""Check JVM class size using the JUnit XML in one or more test results directories."""

from collections import Counter
from pathlib import Path
import sys
from xml.parsers import expat


MAX_CASES = 20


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
