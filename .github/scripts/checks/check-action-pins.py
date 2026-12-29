#!/usr/bin/env python3
"""Require every external action to use its approved repository-wide SHA."""

import json
from pathlib import Path
import re
import subprocess
import sys

# Upgrade this allowlist and every workflow/composite reference in the same PR.
# Action subpaths are explicit so a new action needs approval, even in a known repo.
APPROVED_ACTIONS = {
    "actions/attest-build-provenance": "4d101475d8b20a2381f78447822ac1eab6504dd8",  # v4.2.2
    "actions/cache": "55cc8345863c7cc4c66a329aec7e433d2d1c52a9",  # v6.1.0
    "actions/cache/restore": "55cc8345863c7cc4c66a329aec7e433d2d1c52a9",  # v6.1.0
    "actions/cache/save": "55cc8345863c7cc4c66a329aec7e433d2d1c52a9",  # v6.1.0
    "actions/checkout": "3d3c42e5aac5ba805825da76410c181273ba90b1",  # v7.0.1
    "actions/create-github-app-token": "acaece7d8da19e4b5d04e168913c70a76932682e",  # v3.5.0
    "actions/download-artifact": "9000827ccba6bdab643e8b6fd33ac0654aef8333",  # v8.0.2
    "actions/github-script": "3a2844b7e9c422d3c10d287c895573f7108da1b3",  # v9.0.0
    "actions/setup-node": "8fccf151e3ba8038c300f83b40c8fd1e94f9c5ce",  # v7.2.0
    "actions/setup-java": "d1374f8ac74474200d16ef8ecee22c7ae7a51880",  # v6.3.0
    "actions/setup-python": "6d4fd22b20465ccc0f7354476588e8df7c9ca0e0",  # v7
    "actions/upload-artifact": "cf430e030ddbb5b0abf93d22962f4752f3646cd9",  # v7.0.2
    "astral-sh/setup-uv": "36300bab3f61b84e19f32b6bd26b7897f3c7e951",  # v10.4.2
    "bobheadxi/deployments": "648679e8e4915b27893bd7dbc35cb504dc915bc8",  # v1
    "docker/build-push-action": "c3c9e263c25d99ce0380d002d59b67737d91b0dc",  # v7.4.0
    "docker/login-action": "8aa5831fb8d48d8f76594c7ddde61ae58019f550",  # v4.8.0
    "docker/setup-buildx-action": "f87e5991a6d7451dcb8d9637bfbc97413f497069",  # v4.4.1
    "dopplerhq/secrets-fetch-action": "b2b4eeeab4991d60546bcba16f46a189eda9e764",  # v2.0.1
    "github/codeql-action/analyze": "536ab0cf61cdc964bbc218ac93b5274e7c297b2c",  # v4.39.7
    "github/codeql-action/init": "536ab0cf61cdc964bbc218ac93b5274e7c297b2c",  # v4.39.7
    "github/codeql-action/upload-sarif": "536ab0cf61cdc964bbc218ac93b5274e7c297b2c",  # v4.39.7
    "google-github-actions/auth": "9f7340860df7cdfaba9f643d21e26ff0024a5e77",  # v3.1.0
    "gradle/actions/setup-gradle": "e8fca55a592a1b6a1217db26eec54c8faaf5aceb",  # v6.5.0
    "gradle/actions/wrapper-validation": "e8fca55a592a1b6a1217db26eec54c8faaf5aceb",  # v6.5.0
    "marocchino/sticky-pull-request-comment": "c3e6139e1aa911ef0265c0fbefdcf036f68acdfe",  # v4.0.2
    "okou-ai/release-please-action": "9d88edc37d41b22dcc46ab3fb56f19aec0e8b3d2",  # v5.0.0-okou
    "pnpm/action-setup": "73e46992e05b19abd31f2f3c20e0e7370d762115",  # v6.1.1
    "slackapi/slack-github-action": "0bc3581177d9a0f8d555e07689384b376528e8fa",  # v4.1.0
    "taiki-e/install-action": "4fead11d320dd82fe0017341561c0da863a5896b",  # v2.91.7
}
SHA_PATTERN = re.compile(r"[0-9a-f]{40}")


def action_id(value):
    parts = value.split("/")
    return "/".join([part.lower() for part in parts[:2]] + parts[2:])


def references(document):
    def steps(items, location):
        for index, step in enumerate(items):
            step_location = f"{location}[{index}]"
            if "uses" in step:
                yield step["uses"], step_location, "./.github/actions/"
            yield from steps(step.get("parallel", []), f"{step_location}.parallel")

    for job_id, job in document.get("jobs", {}).items():
        if "uses" in job:
            yield job["uses"], f"jobs.{job_id}", "./.github/workflows/"
        yield from steps(job.get("steps", []), f"jobs.{job_id}.steps")
    yield from steps(document.get("runs", {}).get("steps", []), "runs.steps")


def check(root):
    errors = []
    repository_shas = {}
    for action, sha in APPROVED_ACTIONS.items():
        if action_id(action) != action or not SHA_PATTERN.fullmatch(sha):
            errors.append(f"invalid allowlist entry: {action}@{sha}")
        repository = "/".join(action.split("/")[:2])
        previous = repository_shas.setdefault(repository, sha)
        if previous != sha:
            errors.append(f"allowlist uses multiple SHAs for {repository}")

    workflows = root / ".github/workflows"
    files = sorted([*workflows.glob("*.yml"), *workflows.glob("*.yaml")])
    if not files:
        errors.append(f"no workflow files found in {workflows}")
    actions = root / ".github/actions"
    files += sorted([*actions.rglob("action.yml"), *actions.rglob("action.yaml")])
    external_count = 0
    for path in files:
        result = subprocess.run(
            ["yq", "-o=json", ".", str(path)], capture_output=True, text=True
        )
        if result.returncode:
            errors.append(f"{path.relative_to(root)}: cannot parse YAML: {result.stderr.strip()}")
            continue
        document = json.loads(result.stdout)
        for value, location, local_prefix in references(document):
            source = f"{path.relative_to(root)}:{location}.uses"
            if not isinstance(value, str):
                errors.append(f"{source}: action reference must be a string")
                continue
            if value.startswith(local_prefix) and ".." not in value.split("/") and "@" not in value:
                continue
            action, separator, sha = value.rpartition("@")
            if not separator or not SHA_PATTERN.fullmatch(sha):
                errors.append(f"{source}: must use a full 40-character commit SHA: {value}")
                continue
            external_count += 1
            approved = APPROVED_ACTIONS.get(action_id(action))
            if approved is None:
                errors.append(f"{source}: action is not in the allowlist: {action}")
            elif sha != approved:
                errors.append(f"{source}: {action} must use {approved}, got {sha}")
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print(f"check-action-pins: {external_count} external references in {len(files)} files passed")
    return 0


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: check-action-pins.py <repository-root>")
    sys.exit(check(Path(sys.argv[1]).resolve()))
