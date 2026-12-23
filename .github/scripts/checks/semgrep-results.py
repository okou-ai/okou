#!/usr/bin/env python3

import argparse
import json
import sys
from pathlib import Path

from android_launcher import reviewed_launcher


def reviewed_json_finding(launcher, result):
    return launcher is not None and launcher.covers(
        result.get("check_id"),
        result.get("path"),
        result.get("start", {}).get("line"),
        result.get("end", {}).get("line"),
    )


def suppressed_sarif_finding(result):
    # Semgrep emits an inSource suppression without a status for nosemgrep.
    return any(
        suppression.get("status") == "accepted"
        or ("status" not in suppression and suppression.get("kind") == "inSource")
        for suppression in result.get("suppressions", [])
    )


def reviewed_sarif_finding(launcher, result):
    locations = result.get("locations", [])
    if launcher is None or len(locations) != 1:
        return False
    location = locations[0].get("physicalLocation", {})
    region = location.get("region", {})
    return launcher.covers(
        result.get("ruleId"),
        location.get("artifactLocation", {}).get("uri"),
        region.get("startLine"),
        region.get("endLine"),
    )


def load_json(path):
    with Path(path).open() as source:
        return json.load(source)


def count_findings(results):
    counts = {}
    for result in results.get("results", []):
        rule_id = result["check_id"]
        counts[rule_id] = counts.get(rule_id, 0) + 1
    return counts


def check_findings(mode, baseline_path, results_path):
    baseline = load_json(baseline_path)
    launcher = reviewed_launcher(Path.cwd())
    results = load_json(results_path).get("results", [])
    unreviewed = [result for result in results if not reviewed_json_finding(launcher, result)]
    current = count_findings({"results": unreviewed})
    print(f"Reviewed Android launcher audit findings: {len(results) - len(unreviewed)}")

    errors = []
    for rule_id, count in sorted(current.items()):
        allowed = baseline.get(rule_id, 0) if mode == "full" else 0
        if count <= allowed:
            continue

        if mode == "diff" or allowed == 0:
            errors.append(f"NEW rule {rule_id}: {count} finding(s)")
        else:
            errors.append(
                f"REGRESSION {rule_id}: {count} (baseline: {allowed})"
            )

    print(f"Semgrep: {len(current)} rules, {sum(current.values())} total findings")
    for rule_id, count in sorted(current.items()):
        allowed = baseline.get(rule_id, 0) if mode == "full" else 0
        status = "OK" if count <= allowed else "FAIL"
        print(f"  [{status}] {rule_id}: {count} (allowed: {allowed})")

    if errors:
        print(f"\n{len(errors)} regression(s) found:")
        for error in errors:
            print(f"  - {error}")
        return 1

    if mode == "diff":
        print("\nNo new findings in changed code.")
    else:
        print("\nNo regressions. All findings within baseline.")
    return 0


def filter_sarif(mode, baseline_path, input_path, output_path):
    baseline = load_json(baseline_path)
    sarif = load_json(input_path)
    launcher = reviewed_launcher(Path.cwd())

    total_results = 0
    uploaded_results = 0
    suppressed_results = 0
    reviewed_results = 0
    for run in sarif.get("runs", []):
        results = run.get("results", [])
        total_results += len(results)
        filtered = []
        seen = {}
        for result in results:
            if suppressed_sarif_finding(result):
                suppressed_results += 1
                continue
            if reviewed_sarif_finding(launcher, result):
                reviewed_results += 1
                continue
            if mode == "full":
                rule_id = result.get("ruleId")
                seen[rule_id] = seen.get(rule_id, 0) + 1
                if seen[rule_id] <= baseline.get(rule_id, 0):
                    continue
            filtered.append(result)

        uploaded_results += len(filtered)
        run["results"] = filtered

    with Path(output_path).open("w") as destination:
        json.dump(sarif, destination)

    print(f"Suppressed Semgrep SARIF results: {suppressed_results}")
    print(f"Reviewed Android launcher audit findings: {reviewed_results}")
    if mode == "diff":
        print(
            "Semgrep SARIF upload includes "
            f"{uploaded_results}/{total_results} new result(s)"
        )
    else:
        print(
            "Semgrep SARIF upload filtered: "
            f"{uploaded_results}/{total_results} result(s) exceed baseline"
        )


def parse_args():
    parser = argparse.ArgumentParser()
    subparsers = parser.add_subparsers(dest="command", required=True)

    check_parser = subparsers.add_parser("check")
    check_parser.add_argument("mode", choices=("diff", "full"))
    check_parser.add_argument("baseline")
    check_parser.add_argument("results")

    filter_parser = subparsers.add_parser("filter")
    filter_parser.add_argument("mode", choices=("diff", "full"))
    filter_parser.add_argument("baseline")
    filter_parser.add_argument("input")
    filter_parser.add_argument("output")

    return parser.parse_args()


def main():
    args = parse_args()
    if args.command == "check":
        return check_findings(args.mode, args.baseline, args.results)

    filter_sarif(args.mode, args.baseline, args.input, args.output)
    return 0


if __name__ == "__main__":
    sys.exit(main())
