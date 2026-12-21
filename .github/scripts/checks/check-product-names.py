#!/usr/bin/env python3
"""Reject growth in references to the external Atom and Marketing products."""

import argparse
import os
import re
import subprocess
from collections import Counter
from pathlib import PurePosixPath

CHECK = ".github/scripts/checks/check-product-names.py"
TEST = ".github/scripts/tests/check-product-names-test.py"
MIGRATIONS = "turbo/packages/db/src/migrations/"
# One-way moves of persisted values. Once the old paths disappear from the
# base, the normal per-file rule is the only allowance left.
API = "turbo/apps/api/src/"
SERVICES = API + "signals/services/"
ANDROID_APP = "android/app/src/main/"
ANDROID_CONNECTORS = "android/feature/connectors/src/main/"
ANDROID_CONNECTOR_CATEGORY_RESOURCES = {
    "values": "Marketing",
    "values-b+zh+Hans": "营销",
    "values-b+zh+Hant": "行銷",
    "values-de": "Marketing",
    "values-es": "Marketing",
    "values-fr": "Marketing",
    "values-hi": "मार्केटिंग",
    "values-in": "Pemasaran",
    "values-it": "Marketing",
    "values-ja": "マーケティング",
    "values-ko": "마케팅",
    "values-pt": "Marketing",
}
PERSISTED_MOVES = {
    SERVICES + "invitation-observation.service.ts": (
        SERVICES + "marketing-invitation-observation.service.ts",
        b'const kind = "marketing-invitation-authority-observation";',
    ),
    SERVICES + "legacy-task-job-kinds.ts": (
        SERVICES + "marketing-reward-event-publication.ts",
        b'export const LEGACY_TASK_EVENT_JOB_KIND = "marketing-reward-source-event";',
    ),
    API + "lib/attribution-metadata.ts": (
        API + "lib/marketing-metadata.ts",
        b'        !key.startsWith("marketing_privacy_") &&',
    ),
    ANDROID_CONNECTORS + "kotlin/ai/okou/android/connectors/ConnectorsPage.kt": (
        ANDROID_APP + "kotlin/ai/okou/android/connectors/ConnectorsPage.kt",
        b'            "marketing-content-growth" -> R.string.connector_category_marketing',
    ),
    **{
        ANDROID_CONNECTORS + f"res/{locale}/connectors.xml": (
            ANDROID_APP + f"res/{locale}/connectors.xml",
            f'    <string name="connector_category_marketing">{label}</string>'.encode(),
        )
        for locale, label in ANDROID_CONNECTOR_CATEGORY_RESOURCES.items()
    },
}
LOCKFILES = {
    "pnpm-lock.yaml",
    "package-lock.json",
    "Cargo.lock",
    "uv.lock",
    "yarn.lock",
}
# Include source, contracts, SQL, deployment inputs, native projects, and CI.
SOURCE_SUFFIXES = {
    ".bash",
    ".bats",
    ".c",
    ".cc",
    ".cfg",
    ".cjs",
    ".conf",
    ".cpp",
    ".cs",
    ".css",
    ".cts",
    ".env",
    ".go",
    ".gradle",
    ".graphql",
    ".gql",
    ".h",
    ".hpp",
    ".html",
    ".ini",
    ".java",
    ".js",
    ".json",
    ".jsonc",
    ".jsx",
    ".kt",
    ".kts",
    ".m",
    ".mjs",
    ".mm",
    ".mts",
    ".pbxproj",
    ".php",
    ".plist",
    ".properties",
    ".proto",
    ".ps1",
    ".py",
    ".rb",
    ".rs",
    ".sh",
    ".sql",
    ".swift",
    ".tf",
    ".tfvars",
    ".toml",
    ".tpl",
    ".ts",
    ".tsx",
    ".xcconfig",
    ".xml",
    ".yaml",
    ".yml",
    ".zsh",
}
IDENTIFIER = re.compile(rb"[A-Za-z0-9_]+(?:[-./:][A-Za-z0-9_]+)*")
WORDS = re.compile(rb"[A-Z]+(?=[A-Z][a-z])|[A-Z]?[a-z]+|[A-Z]+")
BRANDS = {b"atom", b"marketing"}
# These are platform standards with the same words, independent of our products.
STANDARD_NAMES = re.compile(
    rb"\b(?:application/atom\+xml|https?://www\.w3\.org/2005/Atom)\b"
)
SQL_NAME = rb'(?:"[\w]+"|[\w]+)(?:\.(?:"[\w]+"|[\w]+))?'
DDL_OBJECT = rb"(?:TABLE|INDEX|VIEW|TYPE|SCHEMA|SEQUENCE|MATERIALIZED\s+VIEW)"
# Exact, single-object retirements can name their old source. A rename still
# introduces its destination, so pass that name through the ordinary check.
DROP = re.compile(
    rb"^\s*(?:DROP\s+"
    + DDL_OBJECT
    + rb"(?:\s+CONCURRENTLY)?|ALTER\s+TABLE\s+"
    + SQL_NAME
    + rb"\s+DROP\s+(?:COLUMN|CONSTRAINT))\s+(?:IF\s+EXISTS\s+)?"
    + SQL_NAME
    + rb"(?:\s+(?:CASCADE|RESTRICT))?\s*;",
    re.IGNORECASE | re.MULTILINE,
)
RENAME = re.compile(
    rb"^\s*ALTER\s+"
    + DDL_OBJECT
    + rb"\s+"
    + SQL_NAME
    + rb"\s+RENAME\s+(?:(?:COLUMN|CONSTRAINT)\s+"
    + SQL_NAME
    + rb"\s+)?TO\s+("
    + SQL_NAME
    + rb")\s*;",
    re.IGNORECASE | re.MULTILINE,
)


def tracked_source(path):
    file = PurePosixPath(path)
    if path in {CHECK, TEST} or file.name in LOCKFILES:
        return False
    if path.startswith(MIGRATIONS + "meta/"):
        return False  # Generated copies of schema and migration SQL.
    return (
        file.suffix.lower() in SOURCE_SUFFIXES
        or not file.suffix
        or file.name.startswith((".env", "Dockerfile"))
    )


def names(data):
    lowered = data.lower()
    if b"atom" not in lowered and b"marketing" not in lowered:
        return Counter()
    found = Counter()
    for token in IDENTIFIER.findall(STANDARD_NAMES.sub(b" ", data)):
        if any(word.lower() in BRANDS for word in WORDS.findall(token)):
            found[token] += 1
    return found


def git(*args):
    return subprocess.check_output(["git", *args])


def inventory(blob, path):
    data = git("cat-file", "blob", blob)
    if b"\0" in data:
        return Counter()
    if path.endswith((".pbxproj", ".xcconfig")):
        data = re.sub(rb"\bMARKETING_VERSION\b", b"", data)
    if PurePosixPath(path).name == "Info.plist":
        data = data.replace(b"$(MARKETING_VERSION)", b"")
    if path.startswith(MIGRATIONS) and path.endswith(".sql"):
        data = RENAME.sub(rb"\1", DROP.sub(b"", data))
    return names(data)


def violations(base, head):
    # Keep adds and deletes separate. Never infer moves from similarity.
    fields = git(
        "diff",
        "--raw",
        "-z",
        "--no-abbrev",
        "--no-renames",
        "--diff-filter=ADMT",
        base,
        head,
        "--",
    ).split(b"\0")[:-1]
    changes = {
        os.fsdecode(path): header.removeprefix(b":").split()
        for header, path in zip(fields[::2], fields[1::2], strict=True)
    }
    deleted = {
        path: blob
        for path, (mode, _, blob, _, status) in changes.items()
        if status == b"D" and mode.startswith(b"100")
    }
    for path, (old_mode, new_mode, old_blob, new_blob, status) in changes.items():
        if not tracked_source(path) or not new_mode.startswith(b"100"):
            continue
        after = inventory(new_blob, path)
        if old_mode.startswith(b"100"):
            after -= inventory(old_blob, path)
        elif not path.startswith(MIGRATIONS):
            after.update(names(os.fsencode(path)))
            if status == b"A" and path in PERSISTED_MOVES:
                source, line = PERSISTED_MOVES[path]
                if (
                    source in deleted
                    and line in git("cat-file", "blob", deleted[source]).splitlines()
                    and line in git("cat-file", "blob", new_blob).splitlines()
                ):
                    after -= names(line)
        for token, count in sorted(after.items()):
            yield f"{path}: +{count} {os.fsdecode(token)}"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base")
    parser.add_argument("head", nargs="?", default="HEAD")
    args = parser.parse_args()
    problems = list(violations(args.base, args.head))
    if problems:
        raise SystemExit(
            "Use product-neutral names for new App dependencies:\n"
            + "\n".join(problems)
        )
