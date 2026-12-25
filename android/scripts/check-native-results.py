#!/usr/bin/env python3
"""Verify a complete native suite from [--max-case-seconds SECONDS] DIRECTORY EXPECTED_CASES [DIRECTORY ...]."""

import math
from pathlib import Path
import sys
from xml.parsers import expat


TARGET_CASE_SECONDS = 20.0
DEFAULT_MAX_CASE_SECONDS = 30.0


def parse_case_time(attributes, identity, directory):
    raw = attributes.get("time")
    if raw is None:
        raise ValueError(f"Native case {identity} is missing a time attribute in {directory}")
    try:
        duration = float(raw)
    except ValueError as exc:
        raise ValueError(
            f"Native case {identity} has non-numeric time {raw!r} in {directory}"
        ) from exc
    if not math.isfinite(duration) or duration < 0:
        raise ValueError(f"Native case {identity} has invalid time {raw!r} in {directory}")
    return duration


def read_cases(directory):
    if (directory / "test-result-exit-code.txt").read_text().strip() != "0":
        raise ValueError(f"Native test runner did not exit successfully in {directory}")
    cases = {}

    def element(name, attributes):
        if name == "testcase":
            identity = (attributes["classname"], attributes["name"])
            if identity in cases:
                raise ValueError(f"Duplicate native case {identity} in {directory}")
            cases[identity] = parse_case_time(attributes, identity, directory)
        if name in {"failure", "error", "skipped"}:
            raise ValueError("Native results contain a failure, error or skipped test")
        if name in {"testsuites", "testsuite"}:
            if any(int(attributes.get(key, "0")) for key in ("failures", "errors", "skipped")):
                raise ValueError("Native suite summary reports unsuccessful tests")

    def reject_declaration(*_):
        raise ValueError("Native JUnit reports must not contain DTDs or entities")

    parser = expat.ParserCreate()
    parser.StartElementHandler = element
    # Reject DTDs before processing any internal/external entity declarations.
    # Event parsing also avoids building a DOM for an oversized report.
    parser.StartDoctypeDeclHandler = reject_declaration
    parser.EntityDeclHandler = reject_declaration
    parser.ExternalEntityRefHandler = reject_declaration
    with (directory / "TEST-pixel2Api35.xml").open("rb") as report:
        parser.ParseFile(report)
    if not cases:
        raise ValueError(f"No native cases ran in {directory}")
    return cases


def check(directories, expected, max_case_seconds=DEFAULT_MAX_CASE_SECONDS):
    if not math.isfinite(max_case_seconds) or max_case_seconds <= 0:
        raise ValueError(f"Invalid max_case_seconds: {max_case_seconds}")
    all_cases = {}
    for directory in directories:
        cases = read_cases(directory)
        duplicates = sorted(set(all_cases) & set(cases))
        if duplicates:
            raise ValueError(f"Duplicate native cases across shards: {duplicates}")
        all_cases.update(cases)
    if len(all_cases) != expected:
        raise ValueError(f"Expected {expected} distinct native cases, received {len(all_cases)}")

    ordered = sorted(all_cases.items(), key=lambda item: (-item[1], item[0]))
    over_limit = [
        (identity, duration) for identity, duration in ordered if duration > max_case_seconds
    ]
    if over_limit:
        details = ", ".join(
            f"{cls}.{name}={duration:.2f}s" for (cls, name), duration in over_limit
        )
        raise ValueError(
            f"Native case duration exceeded {max_case_seconds:.1f}s limit: {details}"
        )

    for (cls, name), duration in ordered:
        if duration > TARGET_CASE_SECONDS:
            print(
                f"::warning::Native case {cls}.{name} took {duration:.2f}s "
                f"(documented target <= {TARGET_CASE_SECONDS:.0f}s)"
            )

    total = sum(all_cases.values())
    slowest = ", ".join(
        f"{cls.rsplit('.', 1)[-1]}.{name}={duration:.2f}s"
        for (cls, name), duration in ordered[:3]
    )
    print(f"All {expected} native cases passed (total {total:.2f}s; slowest: {slowest})")


def parse_args(argv):
    args = list(argv)
    max_case_seconds = DEFAULT_MAX_CASE_SECONDS
    if len(args) >= 2 and args[0] == "--max-case-seconds":
        max_case_seconds = float(args[1])
        args = args[2:]
    if len(args) < 2:
        raise ValueError(
            "Usage: check-native-results.py [--max-case-seconds SECONDS] "
            "DIRECTORY EXPECTED_CASES [DIRECTORY ...]"
        )
    directories = [Path(directory) for directory in [args[0], *args[2:]]]
    expected = int(args[1])
    return directories, expected, max_case_seconds


if __name__ == "__main__":
    directories, expected, max_case_seconds = parse_args(sys.argv[1:])
    check(directories, expected, max_case_seconds=max_case_seconds)
