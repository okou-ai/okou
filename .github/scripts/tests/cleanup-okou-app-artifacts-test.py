"""Run the build collector against a local git remote and a simulated R2 bucket."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from datetime import UTC, datetime, timedelta
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "artifacts/cleanup-okou-app-artifacts.py"
NOW = datetime.now(UTC)
OLD = (NOW - timedelta(days=7, minutes=5)).isoformat()
FRESH = (NOW - timedelta(days=7) + timedelta(minutes=5)).isoformat()
FILES = ["dist.tar.gz", "manifest.json", "ready.json"]
MAP = "okou-app/assets/index-AbCd1234.js.map"
JULY = "2026-07-25T12:00:00Z"

CURL = r"""import json, os, sys
sha = "b" * 40
fault = os.environ.get("FAULT")
if sys.argv[-1] == "https://app.okou.ai/":
    if fault != "no-serving-sha":
        print(f'<meta name="okou-app-git-commit-sha" content="{sha}">')
else:
    assert sys.argv[-1] == f"https://static.okou.io/okou-app/{sha}/manifest.json"
    print(json.dumps({
        "version": 1, "commitSha": "c" * 40 if fault == "wrong-manifest" else sha,
        "files": [] if fault == "empty-manifest" else [
            {"path": "assets/index-Serving0.js.map"},
            {"path": "assets/vendor-1-Reused00.js.map"},
        ],
    }))
"""

AWS = r"""import json, os, sys
from pathlib import Path

def option(flag, default=None):
    return sys.argv[sys.argv.index(flag) + 1] if flag in sys.argv else default

assert sys.argv[1] == "s3api" and option("--bucket") == "vm0-static-prod"
store = Path("bucket.json")
objects = json.loads(store.read_text())
mode = os.environ.get("FAULT")
if sys.argv[2] == "list-objects-v2":
    prefix = option("--prefix")
    assert prefix == "okou-app/assets/" or not "okou-app/assets/".startswith(prefix)
    start = option("--start-after", "")
    if start and mode == "republish":
        objects[start + "/ready.json"] = os.environ["FRESH"]
        store.write_text(json.dumps(objects))
    if start and mode == "republish-map":
        objects[os.environ["MAP"]] = os.environ["FRESH"]
        store.write_text(json.dumps(objects))
    after = option("--continuation-token", start)
    keys = sorted(k for k in objects if k.startswith(prefix) and k > after)
    page = keys[:int(os.environ["PAGE_SIZE"])]
    response = {"IsTruncated": len(keys) > len(page), "KeyCount": len(page)}
    if page:
        response["Contents"] = [
            {"Key": k, "ETag": "etag", "LastModified": objects[k], "Size": 10}
            for k in page
        ]
    if response["IsTruncated"] and mode != "missing-token":
        response["NextContinuationToken"] = page[-1]
    print(json.dumps(response))
elif sys.argv[2] == "delete-objects":
    payload = Path(option("--delete").removeprefix("file://"))
    items = json.loads(payload.read_text())["Objects"]
    assert 0 < len(items) <= 1000
    if mode == "partial":
        print(json.dumps({"Errors": [{"Key": items[0]["Key"], "Code": "AccessDenied"}]}))
        sys.exit()
    for item in items:
        key = item["Key"]
        if not key.endswith("/ready.json"):
            build = "/".join(key.split("/")[:2])
            assert build + "/ready.json" not in objects
        del objects[key]
        if mode == "rebuild" and key.endswith("/ready.json"):
            objects[key.rsplit("/", 1)[0] + "/dist.tar.gz"] = os.environ["FRESH"]
    store.write_text(json.dumps(objects))
    print(json.dumps({"Deleted": [] if mode == "lost-receipt" else items}))
else:
    sys.exit(2)
"""


def archive(sha, modified=OLD):
    return {f"okou-app/{sha}/{name}": modified for name in FILES}


def desktop(sha, *packages):
    return {
        f"okou-desktop/{sha}/{name}": OLD
        for name in (*packages, "manifest.json", "ready.json")
    }


def legacy_web(sha):
    return {
        f"okou-app/{sha}/{name}": JULY
        for name in (
            "index.html",
            "manifest.json",
            "ready.json",
            "icons/icon-512.png",
            "assets/main-AbCd1234.js",
            "assets/main-AbCd1234.js.map",
        )
    }


class CleanupTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.store = self.root / "bucket.json"
        self.env = {
            "HOME": temp.name,
            "PATH": temp.name + os.pathsep + os.environ["PATH"],
            "GITHUB_REPOSITORY": "okou-ai/okou",
            "GITHUB_REF": "refs/heads/main",
            "GITHUB_EVENT_NAME": "schedule",
            "R2_BUCKET_NAME": "vm0-static-prod",
            "R2_ACCOUNT_ID": "a" * 32,
            "PAGE_SIZE": "1000",
            "FRESH": FRESH,
            "MAP": MAP,
        }
        aws = self.root / "aws"
        aws.write_text(f"#!{sys.executable} -ISB\n" + AWS)
        aws.chmod(0o700)
        curl = self.root / "curl"
        curl.write_text(f"#!{sys.executable} -ISB\n" + CURL)
        curl.chmod(0o700)
        self.git("init", "-q", "-b", "main")
        self.git("remote", "add", "origin", ".")
        self.protected = {}
        for ref in (
            "refs/tags/app-v1.0.0",
            "refs/tags/app-worker-v2.0.0",
            "refs/tags/desktop-v1.0.0",
            "refs/tags/okou-desktop-v2.0.0",
            "refs/heads/feature",
            "refs/pull/123/merge",
            "refs/heads/gh-readonly-queue/main/pr-25",
            "refs/heads/main",
        ):
            self.git("commit", "-qm", ref, "--allow-empty")
            if ref in ("refs/tags/app-v1.0.0", "refs/tags/okou-desktop-v2.0.0"):
                self.git("tag", "-a", ref.removeprefix("refs/tags/"), "-m", "Release")
            else:
                self.git("update-ref", ref, "HEAD")
            self.protected.update(archive(self.git("rev-parse", "HEAD")))

    def git(self, *args):
        return subprocess.check_output(
            ["git", "-c", "user.name=CI", "-c", "user.email=ci@example.com", *args],
            cwd=self.root,
            env=self.env,
            text=True,
        ).strip()

    def collect(self, objects, *args, success=True, **env):
        self.store.write_text(json.dumps(objects))
        result = subprocess.run(
            [sys.executable, str(SCRIPT), *args],
            cwd=self.root,
            env={**self.env, **env},
            capture_output=True,
            text=True,
            check=False,
            timeout=30,
        )
        self.assertEqual(
            result.returncode == 0, success, result.stderr or result.stdout
        )
        self.output = result.stdout
        return json.loads(self.store.read_text())

    def test_archive_boundaries_across_pages(self):
        keep = {
            **self.protected,
            **archive("b" * 40, FRESH),
            **archive("1" * 40),
            "okou-app/" + "1" * 40 + "/ready.json": FRESH,
            **archive("2" * 40),
            "okou-app/" + "2" * 40 + "/extra": OLD,
            "okou-app/assets/old.js": OLD,
            "okou-app/abc/ready.json": OLD,
            "okou-desktop/" + "c" * 40 + "/dist.tar.gz": OLD,
        }
        old = {**archive("a" * 40), "okou-app/" + "f" * 40 + "/dist.tar.gz": OLD}
        self.assertEqual(self.collect(keep | old, "--apply", PAGE_SIZE="2"), keep)

    def test_manual_preview_and_scope_guards(self):
        old = (
            archive("a" * 40)
            | legacy_web("b" * 40)
            | desktop("c" * 40, "okou-app.tar.gz", "okou-dsyms.tar.gz")
            | {MAP: OLD}
        )
        self.assertEqual(self.collect(old), old)
        self.assertEqual(
            self.collect(old, "--dry-run", GITHUB_EVENT_NAME="workflow_dispatch"), old
        )
        self.assertIn("Would delete 1 standalone source map, 10 bytes", self.output)
        self.assertIn("1 Desktop build, 4 objects, 40 bytes", self.output)
        self.assertIn("1 July Web App build, 6 objects, 60 bytes", self.output)
        for override in (
            {"GITHUB_EVENT_NAME": "workflow_dispatch"},
            {"GITHUB_REF": "refs/heads/feature"},
            {"R2_BUCKET_NAME": "other"},
        ):
            self.assertEqual(
                self.collect(old, "--apply", success=False, **override), old
            )

    def test_incomplete_inventory_and_missing_release_refs(self):
        old = archive("0" * 40) | desktop("f" * 40, "app.tar.gz") | {MAP: OLD}
        self.assertEqual(
            self.collect(
                old, "--apply", success=False, PAGE_SIZE="2", FAULT="missing-token"
            ),
            old,
        )
        for tag in ("app-worker-v2.0.0", "desktop-v1.0.0", "okou-desktop-v2.0.0"):
            self.git("tag", "-d", tag)
            self.assertEqual(self.collect(old, "--apply", success=False), old)
            self.git("tag", tag)

    def test_desktop_archives_protect_releases_branches_and_unknown_files(self):
        keep = {
            **desktop("1" * 40, "okou-app.tar.gz", "okou-dsyms.tar.gz"),
            "okou-desktop/" + "1" * 40 + "/okou-dsyms.tar.gz": FRESH,
            **desktop("2" * 40, "okou-app.tar.gz", "custom.dmg"),
            **desktop("v1.2.3", "okou-app.tar.gz"),
            "desktop-updates/okou/manifest.json": OLD,
            "okou-cli/" + "3" * 40 + "/package.tgz": OLD,
            "okou-www/" + "3" * 40 + "/artifact.tar.gz": OLD,
            "okou-ios/archives/" + "3" * 40 + "/archive.tar.gz": OLD,
        }
        for ref in ("desktop-v1.0.0", "okou-desktop-v2.0.0", "feature"):
            sha = self.git("rev-parse", ref + "^{commit}")
            keep.update(desktop(sha, "okou-app.tar.gz", "okou-dsyms.tar.gz"))
        old = {
            **desktop("3" * 40, "okou-app.tar.gz", "okou-dsyms.tar.gz"),
            **desktop("4" * 40, "app.tar.gz", "okou-app.tar.gz"),
            **desktop("5" * 40, "app.tar.gz"),
            **desktop("6" * 40, "okou-app.tar.gz"),
        }
        self.assertEqual(self.collect(keep | old, "--apply", PAGE_SIZE="3"), keep)

    def test_july_cleanup_is_limited_to_recognized_retired_trees(self):
        keep = {
            **legacy_web(self.git("rev-parse", "app-v1.0.0^{commit}")),
            **legacy_web("1" * 40),
            "okou-app/" + "1" * 40 + "/dist.tar.gz": JULY,
            **legacy_web("2" * 40),
            "okou-app/" + "2" * 40 + "/assets/nested/file-AbCd1234.js": JULY,
            **legacy_web("3" * 40),
            "okou-app/" + "3" * 40 + "/sw.js": "2026-07-30T08:40:01Z",
            **legacy_web("4" * 40),
            "okou-app/" + "4" * 40 + "/assets/main-AbCd1234.js": FRESH,
            "okou-app/" + "5" * 40 + "/assets/main-AbCd1234.js": JULY,
            "okou-app/assets/main-AbCd1234.js": JULY,
        }
        old = legacy_web("6" * 40)
        self.assertEqual(self.collect(keep | old, "--apply", PAGE_SIZE="3"), keep)

    def test_large_legacy_trees_resume_after_lost_marker_and_payload_receipts(self):
        old = {}
        for sha in ("a" * 40, "a" * 39 + "b"):
            old.update(legacy_web(sha))
            for index in range(540):
                old[f"okou-app/{sha}/assets/chunk-{index:08d}.js"] = JULY
        state = self.collect(old, "--apply", success=False, FAULT="lost-receipt")
        self.assertEqual(
            state, {k: v for k, v in old.items() if not k.endswith("/ready.json")}
        )
        state = self.collect(state, "--apply", success=False, FAULT="lost-receipt")
        self.assertEqual(self.collect(state, "--apply"), {})

    def test_only_expired_hashed_maps_are_removed_from_shared_assets(self):
        keep = {
            **self.protected,
            "okou-app/assets/index-AbCd1234.js": OLD,
            "okou-app/assets/style-AbCd1234.css": OLD,
            "okou-app/assets/font-AbCd1234.woff2": OLD,
            "okou-app/assets/recent-AbCd1234.js.map": FRESH,
            "okou-app/assets/runtime.js.map": OLD,
            "okou-app/assets/vendor-short.js.map": OLD,
            "okou-app/assets/index-AbCd1234.js.map.gz": OLD,
            "okou-app/assets/nested/index-AbCd1234.js.map": OLD,
            "okou-desktop/assets/index-AbCd1234.js.map": OLD,
        }
        old = {MAP: OLD, "okou-app/assets/vendor-1-Ab_C-123.css.map": OLD}
        self.assertEqual(self.collect(keep | old, "--apply", PAGE_SIZE="2"), keep)

    def test_map_inventory_failure_prevents_archive_deletions(self):
        old = {
            "okou-app/" + "0" * 40 + "/dist.tar.gz": OLD,
            MAP: OLD,
            "okou-app/assets/other.js": OLD,
        }
        self.assertEqual(
            self.collect(
                old, "--apply", PAGE_SIZE="1", FAULT="missing-token", success=False
            ),
            old,
        )

    def test_serving_build_keeps_reused_maps_past_the_cutoff(self):
        serving = {
            "okou-app/assets/index-Serving0.js.map": OLD,
            "okou-app/assets/vendor-1-Reused00.js.map": OLD,
        }
        objects = serving | {MAP: OLD}
        self.assertEqual(self.collect(objects, "--dry-run"), objects)
        self.assertIn("Would delete 1 standalone source map, 10 bytes", self.output)
        self.assertEqual(self.collect(objects, "--apply", PAGE_SIZE="1"), serving)

    def test_unknown_serving_build_prevents_cleanup(self):
        objects = archive("0" * 40) | {MAP: OLD}
        for fault in ("no-serving-sha", "wrong-manifest", "empty-manifest"):
            with self.subTest(fault=fault):
                self.assertEqual(
                    self.collect(objects, "--apply", FAULT=fault, success=False),
                    objects,
                )

    def test_republished_map_survives_page_recheck(self):
        first = {"okou-app/assets/a-AbCd1234.js.map": OLD}
        self.assertEqual(
            self.collect(
                first | {MAP: OLD}, "--apply", PAGE_SIZE="1", FAULT="republish-map"
            ),
            {MAP: FRESH},
        )

    def test_changed_build_is_retained(self):
        old = archive("e" * 40)
        state = self.collect(old, "--apply", FAULT="republish")
        self.assertEqual(state, {**old, "okou-app/" + "e" * 40 + "/ready.json": FRESH})

    def test_rebuild_after_marker_deletion_keeps_new_payload(self):
        sha = "9" * 40
        state = self.collect(archive(sha), "--apply", FAULT="rebuild", success=False)
        self.assertEqual(
            state,
            {
                f"okou-app/{sha}/dist.tar.gz": FRESH,
                f"okou-app/{sha}/manifest.json": OLD,
            },
        )

    def test_unconfirmed_marker_deletion_stops_before_payloads(self):
        old = archive("c" * 40)
        self.assertEqual(
            self.collect(old, "--apply", success=False, FAULT="partial"), old
        )
        state = self.collect(old, "--apply", success=False, FAULT="lost-receipt")
        self.assertEqual(
            state, {k: v for k, v in old.items() if not k.endswith("/ready.json")}
        )
        self.assertEqual(self.collect(state, "--apply"), {})

    def test_multiple_batches(self):
        old = {
            f"okou-app/assets/{'a' * 120}-{index:08d}.js.map": OLD
            for index in range(1001)
        }
        for index in range(501):
            old.update(archive(f"{index:040x}"))
        self.assertEqual(self.collect(old, "--apply"), {})


if __name__ == "__main__":
    unittest.main()
