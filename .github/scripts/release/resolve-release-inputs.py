"""Emit deployment inputs for the complete release at HEAD or exit nonzero.

Run from the release checkout with its first parent available, Python 3.11+,
git and gh. Requires GH_TOKEN, GITHUB_REPOSITORY, GITHUB_OUTPUT and the creation
job's JSON arrays PATHS_RELEASED and RELEASE_SHAS.
"""

import json
import os
import re
import subprocess
import tomllib
from pathlib import Path

MANIFEST = ".release-please-manifest.json"


def component(path, config):
    if "component" in config:
        return config["component"]
    if config["release-type"] == "node":
        name = json.loads((Path(path) / "package.json").read_text())["name"]
        return name.split("/")[-1]
    if config["release-type"] == "rust":
        with (Path(path) / "Cargo.toml").open("rb") as cargo:
            return tomllib.load(cargo)["package"]["name"]
    raise SystemExit(f"Missing release component for {path}")


def expected_releases():
    previous = json.loads(subprocess.check_output(["git", "show", f"HEAD^:{MANIFEST}"]))
    versions = json.loads(Path(MANIFEST).read_text())
    packages = json.loads(Path("release-please-config.json").read_text())["packages"]
    releases = {}
    for path, version in versions.items():
        if previous.get(path) == version:
            continue
        tag = f"{component(path, packages[path])}-v{version}"
        if not re.fullmatch(r"[\w./-]+", path) or not re.fullmatch(r"[\w.-]+-v[0-9][\w.+-]*", tag):
            raise SystemExit(f"Invalid release path or tag: {path} {tag}")
        releases[path] = (version, tag)
    return releases


def verify_publication(tags, target):
    owner, repo = os.environ["GITHUB_REPOSITORY"].split("/")
    fields = "\n".join(
        f"r{i}: release(tagName: {json.dumps(tag)}) "
        "{ isDraft publishedAt tag { name } tagCommit { oid } }"
        for i, tag in enumerate(tags)
    )
    query = f"""
        query($owner: String!, $repo: String!) {{
          repository(owner: $owner, name: $repo) {{ {fields} }}
        }}
    """
    response = subprocess.check_output(
        [
            "gh",
            "api",
            "graphql",
            "-f",
            f"query={query}",
            "-f",
            f"owner={owner}",
            "-f",
            f"repo={repo}",
        ]
    )
    published = json.loads(response)["data"]["repository"]
    for i, tag in enumerate(tags):
        release = published[f"r{i}"]
        if not release or release["isDraft"] or not release["publishedAt"]:
            raise SystemExit(f"Missing published GitHub release for {tag}")
        if release["tag"] != {"name": tag} or release["tagCommit"] != {"oid": target}:
            raise SystemExit(f"Release tag {tag} does not point to {target}")


def main():
    target = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    created = json.loads(os.environ["PATHS_RELEASED"])
    shas = [sha for sha in json.loads(os.environ["RELEASE_SHAS"]) if sha not in (None, "")]
    if not created or len(shas) != len(created) or set(shas) != {target}:
        raise SystemExit(f"Expected all newly created releases to target {target}, got {shas}")

    # A retry only reports newly created releases. Earlier successes are still
    # required for this commit's promotions and rollback dashboard.
    releases = expected_releases()
    unexpected = set(created) - releases.keys()
    if unexpected:
        raise SystemExit(f"Created releases outside the manifest changes: {sorted(unexpected)}")

    # Desktop promotion publishes this additional distribution release later.
    tags = [tag for _, tag in releases.values()]
    dashboard_tags = tags.copy()
    if "desktop" in releases:
        dashboard_tags.append(f"okou-desktop-v{releases['desktop'][0]}")
    if len(set(dashboard_tags)) != len(dashboard_tags):
        raise SystemExit(f"Duplicate release tags: {dashboard_tags}")
    verify_publication(tags, target)

    with Path(os.environ["GITHUB_OUTPUT"]).open("a") as output:
        print("releases_created=true", file=output)
        print(f"release_target={target}", file=output)
        print(f"release_tags={json.dumps(dashboard_tags)}", file=output)
        for path, (version, tag) in releases.items():
            print(f"{path}--release_created=true", file=output)
            print(f"{path}--version={version}", file=output)
            print(f"{path}--tag_name={tag}", file=output)


if __name__ == "__main__":
    main()
