#!/usr/bin/env python3
"""Exercise the promotion CLI with real Git/files and mocked R2/GitHub boundaries."""

import hashlib
import json
import os
import plistlib
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("archive-promotion.py")

AWS = """#!/usr/bin/env python3
import json, os, pathlib, shutil, sys
args = sys.argv[1:]
operation = args[1]
key = args[args.index('--key') + 1]
path = pathlib.Path(os.environ['STORE']) / key
if operation == 'get-object':
    if os.environ.get('DENY_STORE'):
        print('An error occurred (AccessDenied)', file=sys.stderr)
        sys.exit(1)
    if not path.is_file():
        print('An error occurred (NoSuchKey)', file=sys.stderr)
        sys.exit(1)
    shutil.copyfile(path, args[-1])
elif operation == 'put-object':
    assert args[args.index('--if-none-match') + 1] == '*'
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.exists():
        print('An error occurred (PreconditionFailed)', file=sys.stderr)
        sys.exit(1)
    shutil.copyfile(args[args.index('--body') + 1], path)
else:
    raise ValueError(operation)
print('{}')
"""

GH = """#!/usr/bin/env python3
import json, os, subprocess, sys, urllib.parse
assert sys.argv[1] == 'api'
route = sys.argv[2]
records = json.load(open(os.environ['GITHUB_RECORDS']))
if '/actions/artifacts/' in route:
    artifact = route.split('/artifacts/')[1].split('/')[0]
    sys.stdout.write(records[artifact]['upload'])
    sys.exit(0)
if '/actions/artifacts?' in route:
    query = urllib.parse.parse_qs(urllib.parse.urlsplit(route).query)
    print(json.dumps({'artifacts': [r['receipt'] for r in records.values()
        if 'receipt' in r and r['receipt']['name'] == query['name'][0]]}))
    sys.exit(0)
if '/compare/' in route:
    sha, main = route.split('/compare/')[1].split('?')[0].split('...')
    if main == 'main':
        main = os.environ['MERGED_MAIN']
    def ancestor(a, b):
        return subprocess.run(['git', 'merge-base', '--is-ancestor', a, b]).returncode == 0
    status = ('identical' if sha == main else 'ahead' if ancestor(sha, main)
              else 'behind' if ancestor(main, sha) else 'diverged')
    print(json.dumps({'status': status}))
    sys.exit(0)
if '/commits?' in route:
    query = urllib.parse.parse_qs(urllib.parse.urlsplit(route).query)
    shas = subprocess.check_output(['git', 'rev-list', '--max-count=' + query['per_page'][0],
        query['sha'][0], '--', query['path'][0]], text=True,
        cwd=os.environ.get('GITHUB_HISTORY_REPO')).splitlines()
    print(json.dumps([{'sha': sha} for sha in shas]))
    sys.exit(0)
if '/actions/workflows/ios.yml/runs?' in route:
    query = urllib.parse.parse_qs(urllib.parse.urlsplit(route).query)
    status = query.get('status', [None])[0]
    latest = [r if 'attempts' not in r else r['attempts'][max(r['attempts'], key=int)]
              for r in records.values()]
    print(json.dumps({'workflow_runs': [r['run'] for r in latest
        if r.get('run', {}).get('head_sha') == query['head_sha'][0]
        and status in (None, r['run'].get('conclusion'))]}))
    sys.exit(0)
run_id = route.split('/runs/')[1].split('/')[0]
record = records[run_id]
if '/artifacts?' in route:
    print(json.dumps({'artifacts': record.get('artifacts', [])}))
    sys.exit(0)
if 'attempts' in record:
    attempt = route.split('/attempts/')[1].split('/')[0]
    record = record['attempts'][attempt]
if '/jobs?' in route:
    print(json.dumps([{'jobs': record['jobs']}]))
    if 'nextJobs' in record:
        record['jobs'] = record.pop('nextJobs')
        with open(os.environ['GITHUB_RECORDS'], 'w') as output:
            json.dump(records, output)
else:
    print(json.dumps(record['run']))
"""


class PromotionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root / "repo"
        self.repo.mkdir()
        self.bin = self.root / "bin"
        self.bin.mkdir()
        for name, content in (("aws", AWS), ("gh", GH)):
            path = self.bin / name
            path.write_text(content)
            path.chmod(0o755)
        self.env = os.environ | {
            "PATH": f"{self.bin}:{os.environ['PATH']}",
            "GITHUB_REPOSITORY": "okou-ai/okou",
            "GITHUB_EVENT_NAME": "merge_group",
            "GITHUB_REF": "refs/heads/main",
            "GITHUB_RUN_ID": "123",
            "GITHUB_RUN_ATTEMPT": "1",
            "GITHUB_RECORDS": str(self.root / "github.json"),
            "R2_BUCKET_NAME": "private-test",
            "R2_ACCOUNT_ID": "account",
            "AWS_ACCESS_KEY_ID": "test-key",
            "AWS_SECRET_ACCESS_KEY": "test-secret",
            "STORE": str(self.root / "store"),
            "IOS_REUSED_TESTS": "",
            "IOS_SIMULATOR_ATTEMPT": "1",
            "IOS_PACKAGE_ATTEMPT": "1",
            "IOS_LINT_ATTEMPT": "1",
            "IOS_EXPECTED_XCODE": "Xcode 26.3\nBuild version 17C600",
            "IOS_EXPECTED_SDK_BUILD": "23C57",
            "IOS_TEST_DESTINATION": "iPhone 17 Pro,OS=26.2",
            "IOS_VERSION": "1.0.0",
        }
        self.git("init", "-q")
        self.git("config", "user.name", "Promotion Test")
        self.git("config", "user.email", "test@example.invalid")
        self.file("ios/App.swift", "let application = 1\n")
        self.file("ios/version.txt", "1.0.0\n")
        self.file(
            "ios/Config/Shared.xcconfig",
            "MARKETING_VERSION = 1.0.0 // x-release-please-version\nOTHER_SWIFT_FLAGS = -strict-concurrency=complete\n",
        )
        self.file("ios/Package.resolved", '{"pins": []}\n')
        self.file(".github/workflows/ios.yml", "trusted iOS workflow\n")
        self.file(
            "release-please-config.json",
            json.dumps(
                {
                    "packages": {
                        "ios": {"release-type": "simple"},
                        "turbo/apps/cli": {"release-type": "node"},
                        "crates/runner": {"release-type": "rust"},
                    }
                }
            ),
        )
        self.file(".release-please-manifest.json", '{"ios": "1.0.0"}\n')
        self.file(
            "turbo/apps/cli/package.json",
            '{"name": "cli", "version": "1.0.0", "scripts": {"build": "build"}}\n',
        )
        self.file(
            "crates/runner/Cargo.toml",
            '[package]\nname = "runner"\nversion = "1.0.0"\n',
        )
        self.file(
            "crates/Cargo.lock",
            'version = 4\n[[package]]\nname = "runner"\nversion = "1.0.0"\n',
        )
        self.commit()
        self.base = self.git("rev-parse", "HEAD")
        self.env["MERGE_GROUP_BASE_SHA"] = self.base
        self.env["MERGED_MAIN"] = self.base
        self.records = {}
        self.record()
        self.work = self.root / "work"
        self.work.mkdir()
        (self.root / "toolchain.json").write_text(
            json.dumps(
                {
                    "xcode": "Xcode 26.3\nBuild version 17C600",
                    "deviceSDK": "23C57",
                    "simulatorSDK": "23C57",
                    "architecture": "arm64",
                    "testDestination": "iPhone 17 Pro,OS=26.2",
                }
            )
        )
        self.capture()
        self.archive()

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repo, text=True).strip()

    def file(self, path, content):
        destination = self.repo / path
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(content)

    def commit(self):
        self.git("add", ".")
        self.git("commit", "-qm", "test change")

    def record(self):
        self.records[self.env["GITHUB_RUN_ID"]] = {
            "run": {
                "id": int(self.env["GITHUB_RUN_ID"]),
                "run_attempt": int(self.env["GITHUB_RUN_ATTEMPT"]),
                "status": "completed",
                "conclusion": "success",
                "html_url": f"https://github.com/okou-ai/okou/actions/runs/{self.env['GITHUB_RUN_ID']}",
                "head_sha": self.git("rev-parse", "HEAD"),
                "event": "merge_group",
                "path": ".github/workflows/ios.yml",
                "head_branch": "gh-readonly-queue/main/pr-1",
            },
            "jobs": [
                {
                    "name": "build-test",
                    "conclusion": "success",
                    "steps": [
                        {
                            "name": "Build app and run isolated simulator tests",
                            "conclusion": "success",
                        },
                    ],
                },
                {
                    "name": "test-packages",
                    "conclusion": "success",
                    "steps": [
                        {
                            "name": "Run isolated Swift package tests",
                            "conclusion": "success",
                        },
                    ],
                },
                {
                    "name": "swiftlint",
                    "conclusion": "success",
                    "steps": [
                        {"name": "Lint owned Swift sources", "conclusion": "success"}
                    ],
                },
                {
                    "name": "ci-gate-ios",
                    "conclusion": "success",
                    "steps": [
                        {
                            "name": "Save release check selection",
                            "conclusion": "success",
                        }
                    ],
                },
            ],
        }
        self.env["GITHUB_SHA"] = self.git("rev-parse", "HEAD")
        builder_id = int(self.env["GITHUB_RUN_ID"]) + 1000
        attempt = self.env["GITHUB_RUN_ATTEMPT"]
        sha = self.git("rev-parse", "HEAD")
        self.push_env = {
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_REF": "refs/heads/main",
            "GITHUB_RUN_ID": str(builder_id),
            "GITHUB_SHA": sha,
            "RELEASE_TARGET": sha,
            "IOS_ARCHIVE_ATTEMPT": attempt,
        }
        self.builder = {
            "run": {
                "id": builder_id,
                "run_attempt": int(attempt),
                "head_sha": sha,
                "event": "push",
                "path": ".github/workflows/release-please.yml",
                "head_branch": "main",
            },
            "jobs": [
                {
                    "name": "build-archive",
                    "conclusion": "success",
                    "steps": [
                        {
                            "name": "Build unsigned device Release archive",
                            "conclusion": "success",
                        },
                    ],
                },
            ],
        }
        attempts = self.records.setdefault(str(builder_id), {"attempts": {}})
        attempts["attempts"][attempt] = self.builder
        self.save_records()

    def save_records(self):
        Path(self.env["GITHUB_RECORDS"]).write_text(json.dumps(self.records))

    def resolve(self, error=None):
        return self.cli(
            "resolve-tests", "--base", self.env["MERGE_GROUP_BASE_SHA"], error=error
        )

    def select(self):
        self.cli("release-receipt", self.work)
        name = f"ios-release-checks-{self.env['GITHUB_RUN_ATTEMPT']}.json"
        raw = (self.work / name).read_bytes()
        run_id = self.env["GITHUB_RUN_ID"]
        record = self.records[run_id]
        record["upload"] = raw.decode()
        record["artifacts"] = [
            {
                "id": int(run_id),
                "name": name,
                "expired": False,
                "size_in_bytes": len(raw),
                "digest": "sha256:" + hashlib.sha256(raw).hexdigest(),
            }
        ]
        self.save_records()

    def publish(self, error=None):
        self.select()
        self.cli("publish", self.work, env=self.push_env, error=error)

    def cli(self, *args, error=None, env=None):
        result = subprocess.run(
            ["python3", str(SCRIPT), *map(str, args)],
            cwd=self.repo,
            env=self.env | (env or {}),
            text=True,
            capture_output=True,
            check=False,
        )
        if error is None:
            self.assertEqual(result.returncode, 0, result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn(error, result.stderr)
        return result.stdout.strip()

    def capture(self):
        self.cli(
            "inputs",
            "--toolchain",
            self.root / "toolchain.json",
            "--output",
            self.work / "inputs.json",
        )
        shutil.copyfile(self.work / "inputs.json", self.work / "test-inputs.json")
        shutil.copyfile(self.work / "inputs.json", self.work / "package-inputs.json")
        self.env["IOS_PACKAGE_INPUTS"] = (self.work / "inputs.json").read_text()
        self.env["IOS_SIMULATOR_INPUTS"] = self.env["IOS_PACKAGE_INPUTS"]
        return json.loads((self.work / "inputs.json").read_bytes())

    def archive(self):
        archive = self.work / "Original.xcarchive"
        archive.mkdir(exist_ok=True)
        app = archive / "Products/Applications/Okou.app"
        app.mkdir(parents=True, exist_ok=True)
        info = {
            "CFBundleIdentifier": "ai.okou.ios",
            "CFBundleShortVersionString": self.env["IOS_VERSION"],
            "CFBundleVersion": "1",
            "CFBundleSupportedPlatforms": ["iPhoneOS"],
            "CFBundleExecutable": "Okou",
        }
        (app / "Info.plist").write_bytes(plistlib.dumps(info))
        (app / "Okou").write_bytes(b"compiled-device-code")
        (archive / "dSYMs/Okou.app.dSYM").mkdir(parents=True, exist_ok=True)
        (archive / "Info.plist").write_bytes(
            plistlib.dumps(
                {
                    "ApplicationProperties": info
                    | {"ApplicationPath": "Applications/Okou.app"}
                }
            )
        )
        with tarfile.open(self.work / "archive.tar.gz", "w:gz") as output:
            output.add(archive, arcname="Original.xcarchive")
        (self.work / "archive-sha256.txt").write_text(
            hashlib.sha256((self.work / "archive.tar.gz").read_bytes()).hexdigest()
            + "\n"
        )

    def ready(self):
        inputs = json.loads((self.work / "inputs.json").read_bytes())
        return (
            Path(self.env["STORE"])
            / f"okou-ios/inputs/{inputs['archiveInputSha256']}/ready.json"
        )

    def consume_work(self):
        target = self.root / "consume"
        target.mkdir(exist_ok=True)
        shutil.copyfile(self.work / "inputs.json", target / "inputs.json")
        return target

    def release(self):
        self.file("ios/version.txt", "1.0.1\n")
        self.file(
            "ios/Config/Shared.xcconfig",
            "MARKETING_VERSION = 1.0.1 // x-release-please-version\nOTHER_SWIFT_FLAGS = -strict-concurrency=complete\n",
        )
        self.file(".release-please-manifest.json", '{"ios": "1.0.1"}\n')
        self.commit()
        self.env["IOS_VERSION"] = "1.0.1"

    def test_maps_different_main_and_builder_shas_without_rebuild(self):
        builder = self.git("rev-parse", "HEAD")
        self.publish()
        self.file("unrelated.txt", "a later main commit\n")
        self.commit()
        self.capture()
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        mapping = json.loads((target / "release-mapping.json").read_bytes())
        self.assertEqual(mapping["builderCommit"], builder)
        self.assertEqual(mapping["releaseTarget"], self.git("rev-parse", "HEAD"))
        self.assertNotEqual(mapping["builderCommit"], mapping["releaseTarget"])
        self.assertEqual(
            (
                target / "Original.xcarchive/Products/Applications/Okou.app/Okou"
            ).read_bytes(),
            b"compiled-device-code",
        )

    def test_binary_and_repeated_blobs_preserve_exact_input_fingerprints(self):
        for name in ("ios/data space\nfile.bin", "ios/copy.bin"):
            (self.repo / name).write_bytes(b"\x00\nblob 123\n\xff\n")
        self.file("ios/CHANGELOG.md", "excluded release notes\n")
        self.file("ios/README.md", "excluded ios readme\n")
        self.file("ios/Okou/Resources/Fonts/README.MD", "excluded nested font docs\n")
        self.file("ios/check.sh", "#!/bin/sh\nexit 0\n")
        (self.repo / "ios/check.sh").chmod(0o755)
        self.commit()
        actual = self.capture()
        sources = []
        entries = subprocess.check_output(
            ["git", "ls-tree", "-r", "-z", "HEAD"], cwd=self.repo
        )
        for entry in entries.split(b"\0"):
            if not entry:
                continue
            header, raw_path = entry.split(b"\t", 1)
            path = raw_path.decode()
            if (
                not (
                    path.startswith("ios/")
                    or path
                    in (".github/workflows/ios.yml", "release-please-config.json")
                )
                or (path.startswith("ios/") and path.lower().endswith(".md"))
            ):
                continue
            mode, _, oid = header.decode().split()
            data = subprocess.check_output(
                ["git", "cat-file", "blob", oid], cwd=self.repo
            )
            if path == "ios/version.txt":
                data = b"<release-version>\n"
            elif path == "ios/Config/Shared.xcconfig":
                data = data.replace(
                    b"MARKETING_VERSION = 1.0.0",
                    b"MARKETING_VERSION = <release-version>",
                )
            sources.append([path, mode, hashlib.sha256(data).hexdigest()])
        tools = json.loads((self.root / "toolchain.json").read_bytes())
        expected = (
            json.dumps([sources, tools], sort_keys=True, indent=2) + "\n"
        ).encode()
        for key in ("archiveInputSha256", "testInputSha256"):
            self.assertEqual(actual[key], hashlib.sha256(expected).hexdigest())

    def test_shallow_release_checkout_reuses_the_prior_archive_and_tests(self):
        builder = self.git("rev-parse", "HEAD")
        old = self.capture()
        self.ordinary_receipt()
        self.publish()
        for index in range(32):
            self.git("commit", "--allow-empty", "-qm", f"later main commit {index}")
        self.env["MERGE_GROUP_BASE_SHA"] = self.git("rev-parse", "HEAD")
        self.release()
        clone = self.root / "shallow-publisher"
        subprocess.run(
            ["git", "clone", "-q", "--depth=32", self.repo.as_uri(), str(clone)],
            check=True,
        )
        self.repo = clone
        self.assertEqual(self.git("rev-parse", "--is-shallow-repository"), "true")
        self.assertNotEqual(
            subprocess.run(
                ["git", "cat-file", "-e", f"{builder}^{{commit}}"],
                cwd=self.repo,
                capture_output=True,
                check=False,
            ).returncode,
            0,
        )
        # Only the release version changed, so neither identity moves.
        self.assertEqual(old, self.capture())
        self.assertEqual(json.loads(self.resolve())["commitSha"], builder)
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        mapping = json.loads((target / "release-mapping.json").read_bytes())
        self.assertEqual(mapping["builderCommit"], builder)
        self.assertEqual(mapping["builderRunId"], 1123)
        self.assertEqual(mapping["testEvidence"]["runId"], 123)
        self.assertEqual(mapping["archiveVersion"], "1.0.0")
        self.assertEqual(mapping["iosVersion"], "1.0.1")

    def ordinary_receipt(self):
        target = self.capture()
        self.env.update(
            GITHUB_SHA=self.git("rev-parse", "HEAD"),
            IOS_SIMULATOR_INPUTS=json.dumps(target),
            IOS_PACKAGE_INPUTS=json.dumps(target),
        )
        self.cli("queue-receipt", self.work)
        (receipt,) = self.work.glob("ios-queue-tests-*.json")
        record = self.records[self.env["GITHUB_RUN_ID"]]
        record["receipt"] = {
            "name": receipt.name,
            "expired": False,
            "workflow_run": {
                key: record["run"][key] for key in ("id", "head_sha", "head_branch")
            },
            "digest": "sha256:" + hashlib.sha256(receipt.read_bytes()).hexdigest(),
        }
        self.save_records()
        receipt.unlink()
        self.assertFalse(Path(self.env["STORE"]).exists())

    def release_from_receipt(self):
        self.ordinary_receipt()
        self.release()
        self.capture()
        self.env.update(GITHUB_RUN_ID="124", GITHUB_SHA=self.git("rev-parse", "HEAD"))
        self.record()
        self.env["IOS_REUSED_TESTS"] = self.resolve()
        self.assertEqual(json.loads(self.env["IOS_REUSED_TESTS"])["runId"], 123)
        for job in self.records["124"]["jobs"][:3]:
            job.update(conclusion="skipped", steps=[])
        self.save_records()
        self.archive()

    def test_release_keeps_the_ordinary_test_identity_through_publication(self):
        self.release_from_receipt()
        self.publish()
        self.records["123"]["receipt"]["expired"] = True
        self.records["124"]["artifacts"] = []
        self.save_records()
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        mapping = json.loads((target / "release-mapping.json").read_bytes())
        self.assertEqual(mapping["builderRunId"], 1124)
        self.assertEqual(mapping["archiveVersion"], "1.0.1")
        self.assertEqual(mapping["testEvidence"]["commitSha"], self.base)
        self.assertEqual(mapping["testEvidence"]["runId"], 123)
        self.assertEqual(mapping["testEvidence"]["runAttempt"], 1)

    def test_verified_full_worker_can_supply_prior_lint_and_both_suites(self):
        jobs = self.records["123"]["jobs"]
        for job in jobs[:3]:
            job.update(conclusion="skipped", steps=[])
        jobs.append(
            {
                "name": "build-native-mini",
                "conclusion": "success",
                "steps": [
                    {
                        "name": "Verify sea-mini-1 lint and both test suites",
                        "conclusion": "success",
                    }
                ],
            }
        )
        self.release_from_receipt()
        self.publish()
        self.assertTrue(self.ready().exists())

    def test_reuse_is_bound_to_the_actual_archive_sdk(self):
        self.release_from_receipt()
        tools = self.root / "toolchain.json"
        tools.write_text(
            json.dumps(json.loads(tools.read_bytes()) | {"deviceSDK": "new"})
        )
        self.capture()
        self.publish(error="Invalid reused release checks")
        self.assertFalse(self.ready().exists())

    def test_release_selection_rejects_another_commit_or_producer_attempt(self):
        self.cli(
            "release-receipt",
            self.work,
            env={"GITHUB_SHA": "a" * 40},
            error="release merge-group checkout",
        )
        for key in ("IOS_PACKAGE_ATTEMPT", "IOS_LINT_ATTEMPT", "IOS_SIMULATOR_ATTEMPT"):
            with self.subTest(key=key):
                self.cli(
                    "release-receipt",
                    self.work,
                    env={key: "2"},
                    error="Invalid producer attempt",
                )
        self.assertFalse(Path(self.env["STORE"]).exists())

    def test_ordinary_receipt_requires_matching_inputs_and_one_attempt(self):
        self.env.update(
            GITHUB_SHA=self.base,
            IOS_SIMULATOR_INPUTS=json.dumps(self.capture()),
            IOS_PACKAGE_INPUTS="{}",
        )
        self.cli("queue-receipt", self.work, error="Simulator and package test inputs differ")
        self.env["IOS_PACKAGE_INPUTS"] = self.env["IOS_SIMULATOR_INPUTS"]
        self.env["GITHUB_RUN_ATTEMPT"] = "2"
        self.cli("queue-receipt", self.work, error="first-attempt")
        self.assertFalse(list(self.work.glob("ios-queue-tests-*.json")))

    def test_unmerged_or_ineligible_receipts_keep_full_native_validation(self):
        self.ordinary_receipt()
        self.git("checkout", "-q", "--orphan", "other")
        self.git("commit", "-qm", "identical tree on an unrelated branch")
        unrelated = self.git("rev-parse", "HEAD")
        self.git("checkout", "-q", "--detach", self.base)
        self.release()
        self.capture()
        record = self.records["123"]
        for field, key, value in (
            (self.env, "MERGED_MAIN", unrelated),
            (record["run"], "event", "pull_request"),
            (record["run"], "path", ".github/workflows/other.yml"),
            (record["run"], "conclusion", None),
            (record["run"], "conclusion", "failure"),
            (record["run"], "run_attempt", 2),
            (record["receipt"], "expired", True),
        ):
            with self.subTest(key=key, value=value):
                previous, field[key] = field[key], value
                self.save_records()
                self.assertEqual(self.resolve(), "")
                field[key] = previous

    def test_pending_predecessor_selects_full_tests_without_waiting(self):
        self.ordinary_receipt()
        record = self.records["123"]
        record["run"].update(status="in_progress", conclusion=None)
        self.save_records()
        self.release()
        self.assertEqual(self.resolve(), "")

    def test_changed_toolchain_cannot_reuse_ordinary_tests(self):
        self.ordinary_receipt()
        self.release()
        for key in (
            "IOS_EXPECTED_XCODE",
            "IOS_EXPECTED_SDK_BUILD",
            "IOS_TEST_DESTINATION",
        ):
            with self.subTest(key=key):
                original = self.env[key]
                self.env[key] = "mismatched"
                self.assertEqual(self.resolve(), "")
                self.env[key] = original

    def test_corrupt_receipt_or_skipped_tests_cannot_authorize_reuse(self):
        self.ordinary_receipt()
        self.release()
        self.capture()
        record = self.records["123"]
        for job in record["jobs"][:3]:
            with self.subTest(job=job["name"]):
                job["steps"][0]["conclusion"] = "skipped"
                self.save_records()
                self.resolve(error="Builder did not pass")
                job["steps"][0]["conclusion"] = "success"
        record["receipt"]["digest"] = "sha256:" + "0" * 64
        self.save_records()
        self.resolve(error="receipt digest mismatch")

    def test_publisher_rechecks_all_three_original_steps_and_gate(self):
        self.release_from_receipt()
        for job in self.records["123"]["jobs"][:3] + self.records["124"]["jobs"][-1:]:
            with self.subTest(job=job["name"]):
                job["steps"][0]["conclusion"] = "skipped"
                self.publish(error="Builder did not pass")
                self.assertFalse(self.ready().exists())
                job["steps"][0]["conclusion"] = "success"
        self.records["123"]["run"]["conclusion"] = "failure"
        self.publish(error="Reused queue run did not succeed")
        self.assertFalse(self.ready().exists())

    def test_release_runs_tests_when_prior_group_has_no_receipt(self):
        self.release()
        # The PR can reference the ancestor's executed tests, but the queue
        # must supply evidence from the actual toolchain before the main build.
        self.assertTrue(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )
        self.capture()
        self.assertEqual(self.resolve(), "")
        self.assertFalse(self.ready().exists())
        self.env["GITHUB_RUN_ID"] = "124"
        self.record()
        self.archive()
        self.publish()
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        mapping = json.loads((target / "release-mapping.json").read_bytes())
        self.assertEqual(mapping["builderRunId"], 1124)
        self.assertEqual(mapping["testEvidence"]["runId"], 124)
        self.assertEqual(mapping["archiveVersion"], "1.0.1")

    def test_release_without_a_ready_archive_rebuilds_it_with_prior_tests(self):
        self.ordinary_receipt()
        self.publish()
        self.ready().unlink()
        self.release()
        self.capture()
        self.env["IOS_REUSED_TESTS"] = self.resolve()
        self.assertEqual(json.loads(self.env["IOS_REUSED_TESTS"])["runId"], 123)
        self.env["GITHUB_RUN_ID"] = "124"
        self.record()
        for job in self.records["124"]["jobs"][:3]:
            job.update(conclusion="skipped", steps=[])
        self.archive()
        self.publish()
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        mapping = json.loads((target / "release-mapping.json").read_bytes())
        self.assertEqual(mapping["builderRunId"], 1124)
        self.assertEqual(mapping["testEvidence"]["runId"], 123)
        self.assertEqual(mapping["archiveVersion"], "1.0.1")

    def test_unfinished_tests_do_not_exempt_a_release_from_native_validation(self):
        self.records["123"]["run"].update(status="in_progress", conclusion=None)
        self.save_records()
        self.release()
        self.capture()
        self.assertFalse(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )
        self.assertEqual(self.resolve(), "")

    def test_missing_test_evidence_runs_tests(self):
        self.release()
        self.capture()
        self.assertEqual(self.resolve(), "")

    def test_release_pr_reuses_actual_main_tests_without_a_toolchain_process(self):
        self.release()
        decision = json.loads(self.cli("release-pr-tests", "--base", self.base))
        self.assertTrue(decision["reuse"])
        self.assertEqual(decision["commitSha"], self.base)
        self.assertEqual(
            decision["runUrl"], self.records["123"]["run"]["html_url"] + "/attempts/1"
        )

    def test_release_reuse_survives_intervening_ios_markdown_only_commits(self):
        tested_sha = self.base
        self.ordinary_receipt()
        self.file("ios/README.md", "Updated iOS docs\n")
        self.file("ios/Okou/Resources/Fonts/README.MD", "Updated nested font docs\n")
        self.commit()
        self.base = self.git("rev-parse", "HEAD")
        self.env["MERGE_GROUP_BASE_SHA"] = self.base
        self.release()
        decision = json.loads(self.cli("release-pr-tests", "--base", self.base))
        self.assertTrue(decision["reuse"])
        self.assertEqual(decision["commitSha"], tested_sha)
        reused = json.loads(self.resolve())
        self.assertEqual(reused["commitSha"], tested_sha)
        self.assertEqual(reused["runId"], 123)

    def test_release_pr_requires_actual_app_and_package_success(self):
        self.release()
        self.records["123"]["jobs"][1]["conclusion"] = "cancelled"
        self.save_records()
        self.cli("release-pr-tests", "--base", self.base, error="Builder did not pass")

    def test_release_pr_requires_one_executed_simulator_producer(self):
        self.release()
        jobs = self.records["123"]["jobs"]
        hosted = jobs[0]
        jobs.append(dict(hosted, name="build-test-mini"))
        self.save_records()
        self.cli("release-pr-tests", "--base", self.base, error="Builder did not pass")
        jobs[0] = {"name": "build-test", "conclusion": "skipped"}
        self.save_records()
        self.assertTrue(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )
        jobs[-1]["conclusion"] = "failure"
        self.save_records()
        self.cli("release-pr-tests", "--base", self.base, error="Builder did not pass")

    def test_worker_receipt_is_required_on_the_mini_importer_only(self):
        self.release()
        jobs = self.records["123"]["jobs"]
        receipt = {
            "name": "Verify sea-mini-1 simulator test evidence",
            "conclusion": "success",
        }
        jobs[0]["steps"] = [receipt]
        self.save_records()
        self.cli("release-pr-tests", "--base", self.base, error="Builder did not pass")
        jobs[0]["name"] = "build-test-mini"
        self.save_records()
        self.assertTrue(json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"])
        receipt["conclusion"] = "failure"
        self.save_records()
        self.cli("release-pr-tests", "--base", self.base, error="Builder did not pass")

    def test_native_receipt_proves_tests_but_cannot_supply_a_release_archive(self):
        jobs = self.records["123"]["jobs"]
        for job in jobs:
            job["conclusion"] = "skipped"
        receipt = {
            "name": "Verify sea-mini-1 lint and both test suites",
            "conclusion": "success",
        }
        jobs.append(
            {"name": "build-native-mini", "conclusion": "success", "steps": [receipt]}
        )
        jobs[3]["conclusion"] = "success"
        self.publish(error="Builder did not pass Build app")
        self.builder["jobs"][0]["conclusion"] = "skipped"
        self.save_records()
        self.cli(
            "publish",
            self.work,
            env=self.push_env,
            error="Builder did not pass Build unsigned",
        )
        self.assertFalse(self.ready().exists())
        self.release()
        self.assertTrue(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )
        for job in (jobs[0], jobs[1]):
            job["conclusion"] = "success"
            self.save_records()
            self.cli(
                "release-pr-tests",
                "--base",
                self.base,
                error="Builder did not pass",
            )
            job["conclusion"] = "skipped"
        receipt["conclusion"] = "failure"
        self.save_records()
        self.cli("release-pr-tests", "--base", self.base, error="Builder did not pass")

    def test_mini_import_requires_bound_identity_clean_inputs_and_no_archive(self):
        self.env.update(
            CHILD_ID="124",
            GITHUB_SHA=self.base,
            IOS_TEST_DESTINATION="iPhone 17 Pro,OS=26.2",
            IOS_EXPECTED_XCODE="Xcode 26.3\nBuild version 17C600",
            IOS_EXPECTED_SDK_BUILD="23C57",
        )
        inputs = self.work / "inputs.json"
        self.work = self.root / "receipt"
        self.work.mkdir()
        for name in ("test-inputs.json", "package-inputs.json"):
            shutil.copyfile(inputs, self.work / name)
        identity = self.work / "identity"
        identity.write_text(f"123 {self.base} 124\n")
        self.cli("verify-mini", self.work, error="Unexpected native worker bundle")
        lint = self.work / "lint-inputs.json"
        shutil.copyfile(inputs, lint)
        self.cli("verify-mini", self.work)
        for key, value in (
            ("CHILD_ID", "222"),
            ("GITHUB_SHA", "a" * 40),
            ("GITHUB_RUN_ID", "999"),
            ("GITHUB_EVENT_NAME", "pull_request"),
        ):
            original = self.env[key]
            self.env[key] = value
            self.cli("verify-mini", self.work, error="does not match the queue grant")
            self.env[key] = original
        for key in (
            "IOS_EXPECTED_XCODE",
            "IOS_EXPECTED_SDK_BUILD",
            "IOS_TEST_DESTINATION",
        ):
            original = self.env[key]
            self.env[key] = "mismatched"
            self.cli(
                "verify-mini", self.work, error="Unexpected native worker toolchain"
            )
            self.env[key] = original
        for name in ("test-inputs.json", "package-inputs.json", "lint-inputs.json"):
            changed = json.loads(inputs.read_bytes()) | {"testInputSha256": "0" * 64}
            (self.work / name).write_text(json.dumps(changed))
            self.cli("verify-mini", self.work, error="Wrong native worker inputs")
            shutil.copyfile(inputs, self.work / name)
        for name in ("archive.tar.gz", "archive-sha256.txt", "inputs.json", "test-evidence.json"):
            extra = self.work / name
            extra.write_bytes(b"unexpected")
            self.cli("verify-mini", self.work, error="Unexpected native worker bundle")
            extra.unlink()

    def test_release_pr_does_not_treat_skipped_tests_as_execution(self):
        self.release()
        self.records["123"]["jobs"][0]["steps"][0]["conclusion"] = "skipped"
        self.save_records()
        self.assertFalse(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )

    def test_release_pr_missing_main_tests_keeps_native_validation(self):
        self.release()
        self.records.clear()
        self.save_records()
        self.assertFalse(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )

    def test_release_pr_skipped_native_job_is_not_test_evidence(self):
        self.release()
        self.records["123"]["jobs"][0] = {"name": "build-test", "conclusion": "skipped"}
        self.save_records()
        self.assertFalse(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )

    def test_release_pr_does_not_reuse_an_unmerged_queue_commit(self):
        self.file("unrelated.txt", "a different queue entry\n")
        self.commit()
        self.env["GITHUB_RUN_ID"] = "124"
        self.record()
        del self.records["123"]
        self.save_records()
        self.git("checkout", "-q", "--detach", self.base)
        self.release()
        self.assertFalse(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )

    def test_shallow_release_pr_finds_tests_before_unrelated_main_commits(self):
        for index in range(65):
            self.git("commit", "--allow-empty", "-qm", f"unrelated main {index}")
        base = self.git("rev-parse", "HEAD")
        self.release()
        source = self.repo
        clone = self.root / "shallow-release"
        subprocess.run(
            ["git", "clone", "-q", "--depth=8", source.as_uri(), str(clone)], check=True
        )
        self.env["GITHUB_HISTORY_REPO"] = str(source)
        self.repo = clone
        self.assertEqual(self.git("rev-parse", "--is-shallow-repository"), "true")
        decision = json.loads(self.cli("release-pr-tests", "--base", base))
        self.assertTrue(decision["reuse"])
        self.assertEqual(decision["commitSha"], self.base)

    def test_release_pr_mixed_changes_cannot_reuse_even_unchanged_native_sources(self):
        self.release()
        self.file("turbo/source.ts", "export const value = 2;\n")
        self.commit()
        self.assertFalse(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )

    def test_release_pr_source_changes_cannot_use_passing_main_tests(self):
        self.release()
        self.file("ios/App.swift", "let application = 2\n")
        self.commit()
        self.assertFalse(
            json.loads(self.cli("release-pr-tests", "--base", self.base))["reuse"]
        )

    def test_configured_json_allows_only_its_version_to_change(self):
        config = json.loads((self.repo / "release-please-config.json").read_text())
        config["packages"]["turbo/apps/cli"]["extra-files"] = [
            {"type": "json", "path": "manifest.json", "jsonpath": "$.version"}
        ]
        self.file("release-please-config.json", json.dumps(config))
        self.file(
            "turbo/apps/cli/manifest.json",
            '{"version":"1.0.0","permissions":["tabs"]}\n',
        )
        self.commit()
        base = self.git("rev-parse", "HEAD")
        self.env["GITHUB_RUN_ID"] = "124"
        self.env["MERGE_GROUP_BASE_SHA"] = base
        self.env["MERGED_MAIN"] = base
        self.record()
        self.ordinary_receipt()
        self.publish()
        self.file(
            "turbo/apps/cli/manifest.json",
            '{"version":"1.0.1","permissions":["tabs"]}\n',
        )
        self.commit()
        self.assertEqual(self.cli("release-only", "--base", base), "true")
        self.assertTrue(
            json.loads(self.cli("release-pr-tests", "--base", base))["reuse"]
        )
        self.capture()
        self.assertEqual(json.loads(self.resolve())["runId"], 124)
        self.file(
            "turbo/apps/cli/manifest.json",
            '{"version":"1.0.1","permissions":["tabs","storage"]}\n',
        )
        self.commit()
        self.assertEqual(self.cli("release-only", "--base", base), "false")
        self.capture()
        self.assertEqual(self.resolve(), "")

    def test_mixed_group_never_skips_even_with_matching_ios_evidence(self):
        self.ordinary_receipt()
        self.release()
        self.file("turbo/source.ts", "export const value = 1;\n")
        self.commit()
        self.capture()
        self.assertEqual(self.resolve(), "")

    def test_source_configuration_dependency_workflow_and_toolchain_invalidate_evidence(
        self,
    ):
        original = self.capture()
        for path, content in [
            ("ios/App.swift", "let application = 2\n"),
            ("ios/.swiftlint.yml", "strict: true\n"),
            ("ios/.swiftlint-version", "version=0.1.2\n"),
            ("ios/Tools/SwiftLint/Rules/Rule.swift", "let rule = 1\n"),
            ("ios/Config/Release.xcconfig", "SWIFT_OPTIMIZATION_LEVEL = -Osize\n"),
            ("ios/Package.resolved", '{"pins": ["new dependency"]}\n'),
            (".github/workflows/ios.yml", "changed native workflow\n"),
            (".github/workflows/ios-build-cache.yml", "changed cache workflow\n"),
            (
                ".github/actions/setup-ios-build-cache/action.yml",
                "changed cache setup\n",
            ),
            (".github/scripts/checks/changed-base-ref.sh", "changed base selection\n"),
            ("ios/scripts/build.sh", "changed compiler arguments\n"),
        ]:
            with self.subTest(path=path):
                self.git("reset", "--hard", self.base)
                self.file(path, content)
                self.commit()
                self.assertNotEqual(
                    original["testInputSha256"], self.capture()["testInputSha256"]
                )
        tools = json.loads((self.root / "toolchain.json").read_bytes())
        previous = self.capture()
        tools["deviceSDK"] = "new SDK build"
        (self.root / "toolchain.json").write_text(json.dumps(tools))
        self.assertNotEqual(
            previous["archiveInputSha256"], self.capture()["archiveInputSha256"]
        )

    def test_whole_group_metadata_allowlist_rejects_manifest_script_and_external_lock_changes(
        self,
    ):
        self.release()
        self.file(
            "turbo/apps/cli/package.json",
            '{"name": "cli", "version": "1.0.1", "scripts": {"build": "build"}}\n',
        )
        self.file(
            "crates/runner/Cargo.toml",
            '[package]\nname = "runner"\nversion = "1.0.1"\n',
        )
        self.file(
            "crates/Cargo.lock",
            'version = 4\n[[package]]\nname = "runner"\nversion = "1.0.1"\n',
        )
        self.commit()
        self.assertEqual(self.cli("release-only", "--base", self.base), "true")
        self.file(
            "turbo/apps/cli/package.json",
            '{"name": "cli", "version": "1.0.1", "scripts": {"build": "malicious"}}\n',
        )
        self.commit()
        self.assertEqual(self.cli("release-only", "--base", self.base), "false")
        self.git("reset", "--hard", self.base)
        self.file(
            "crates/Cargo.lock",
            'version = 4\n[[package]]\nname = "external"\nversion = "1.0.0"\nsource = "registry"\n',
        )
        self.commit()
        self.assertEqual(self.cli("release-only", "--base", self.base), "false")

    def test_release_target_in_batched_main_push_excludes_following_changes(self):
        self.git("commit", "--allow-empty", "-qm", "chore: release other packages")
        self.assertEqual(self.cli("release-target", "--base", self.base), "")
        self.file("ios/version.txt", "1.0.1\n")
        self.git("commit", "-qam", "chore: release main (#1)")
        target = self.git("rev-parse", "HEAD")
        self.assertEqual(self.cli("release-target", "--base", self.base), target)
        self.file("ios/App.swift", "let next = true\n")
        self.commit()
        self.assertEqual(self.cli("release-target", "--base", self.base), target)
        self.file("ios/version.txt", "1.0.2\n")
        self.git("commit", "-qam", "chore: release main (#2)")
        self.cli("release-target", "--base", self.base, error="ambiguous")
        self.cli("release-target", "--base", "HEAD", error="previous main SHA")

    def test_release_target_rejects_unexpected_version_changes(self):
        self.release()
        self.cli("release-target", "--base", self.base, error="Unexpected")

    def test_only_main_binds_the_successful_queue_selection(self):
        self.cli("publish", self.work, env=self.push_env, error="Missing successful")
        self.cli("publish", self.work, error="Expected a main push")
        self.cli(
            "release-receipt", self.work, env=self.push_env, error="release merge-group"
        )
        self.select()
        self.assertFalse(Path(self.env["STORE"]).exists())
        record = self.records["123"]
        artifact = record["artifacts"][0]
        for obj, key, value, error in (
            (record["run"], "conclusion", "cancelled", "Missing successful"),
            (record["run"], "head_sha", "a" * 40, "Missing successful"),
            (
                record["run"],
                "path",
                ".github/workflows/other.yml",
                "Missing successful",
            ),
            (artifact, "expired", True, "Missing successful"),
            (artifact, "name", "ios-release-checks-2.json", "Missing successful"),
            (artifact, "digest", "sha256:" + "0" * 64, "digest mismatch"),
            (artifact, "size_in_bytes", 4097, "selection size"),
        ):
            with self.subTest(key=key):
                original, obj[key] = obj[key], value
                self.save_records()
                self.cli("publish", self.work, env=self.push_env, error=error)
                self.assertFalse(self.ready().exists())
                obj[key] = original
        original = json.loads(record["upload"])
        for key, value in (("commitSha", "a" * 40), ("runId", 456), ("runAttempt", 2)):
            with self.subTest(key=key):
                raw = json.dumps(original | {key: value}).encode()
                record["upload"] = raw.decode()
                artifact["digest"] = "sha256:" + hashlib.sha256(raw).hexdigest()
                artifact["size_in_bytes"] = len(raw)
                self.save_records()
                self.cli(
                    "publish", self.work, env=self.push_env, error="selection identity"
                )
                self.assertFalse(self.ready().exists())
        self.publish()
        proof = (
            Path(self.env["STORE"])
            / "okou-ios/releases"
            / self.base
            / "validation.json"
        )
        self.assertEqual(json.loads(proof.read_bytes()), original)
        record["artifacts"] = []
        self.save_records()
        proof.write_text(json.dumps(original | {"commitSha": "1" * 40}))
        self.cli("publish", self.work, env=self.push_env, error="Release validation")
        proof.write_text(json.dumps(original))
        record["jobs"][1]["conclusion"] = "failure"
        self.save_records()
        self.cli("publish", self.work, env=self.push_env, error="did not pass")

    def test_post_merge_builder_and_checked_out_release_must_agree(self):
        self.select()
        for field, value in (
            ("event", "merge_group"),
            ("head_branch", "feature"),
            ("path", ".github/workflows/ios.yml"),
            ("head_sha", "1" * 40),
        ):
            self.record()
            self.builder["run"][field] = value
            self.save_records()
            self.cli(
                "publish", self.work, env=self.push_env, error="main release-please"
            )
        self.record()
        for field, value in (
            ("GITHUB_REF", "refs/heads/feature"),
            ("RELEASE_TARGET", "0" * 40),
        ):
            self.cli(
                "publish",
                self.work,
                env=self.push_env | {field: value},
                error="Expected a main push",
            )
        self.assertFalse(self.ready().exists())

    def test_batched_push_verifies_ancestry_and_retries_only_the_publisher(self):
        self.select()
        self.git("commit", "--allow-empty", "-qm", "later main commit")
        push = self.git("rev-parse", "HEAD")
        self.git("switch", "-q", "--detach", self.base)
        self.push_env.update(GITHUB_SHA=push, GITHUB_RUN_ATTEMPT="2")
        self.builder["run"]["head_sha"] = push
        self.save_records()
        self.cli(
            "publish",
            self.work,
            env=self.push_env | {"IOS_ARCHIVE_ATTEMPT": "3"},
            error="Invalid producer attempt",
        )
        self.cli("publish", self.work, env=self.push_env)
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        mapping = json.loads((target / "release-mapping.json").read_bytes())
        self.assertEqual(mapping["builderCommit"], self.base)
        self.assertEqual(mapping["builderRunAttempt"], 1)
        self.assertIn("/1123/2/manifest.json", mapping["manifestKey"])

    def test_gate_retry_keeps_successful_producers_from_a_failed_attempt(self):
        original = self.records["123"]
        original["run"]["conclusion"] = "failure"
        self.env["GITHUB_RUN_ATTEMPT"] = "2"
        self.record()
        retry = self.records["123"]
        retry["jobs"] = retry["jobs"][-1:]
        self.records["123"] = {"attempts": {"1": original, "2": retry}}
        self.publish()
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        evidence = json.loads((target / "release-mapping.json").read_bytes())[
            "testEvidence"
        ]
        self.assertEqual(evidence["runAttempt"], 2)
        self.assertEqual(evidence["packageAttempt"], 1)
        self.assertEqual(evidence["simulatorAttempt"], 1)
        self.assertEqual(evidence["lintAttempt"], 1)

    def test_failed_archive_retries_on_main_without_repeating_the_queue(self):
        self.select()
        self.builder["jobs"][0]["conclusion"] = "failure"
        self.save_records()
        self.cli("publish", self.work, env=self.push_env, error="did not pass")
        self.assertFalse(self.ready().exists())
        self.builder["jobs"][0]["conclusion"] = "success"
        self.builder["run"]["run_attempt"] = 2
        self.records["1123"]["attempts"] = {"2": self.builder}
        self.save_records()
        self.push_env.update(GITHUB_RUN_ATTEMPT="2", IOS_ARCHIVE_ATTEMPT="2")
        self.cli("publish", self.work, env=self.push_env)
        self.assertIn("/1123/2/manifest.json", self.ready().read_text())

    def test_archive_cannot_use_queue_proof_from_a_different_toolchain(self):
        self.select()
        tools = self.root / "toolchain.json"
        tools.write_text(
            json.dumps(json.loads(tools.read_bytes()) | {"xcode": "other"})
        )
        self.capture()
        self.cli(
            "publish", self.work, env=self.push_env, error="does not match these inputs"
        )
        self.assertFalse(self.ready().exists())

    def test_publication_waits_for_pending_builder_results(self):
        record = self.records["123"]
        record["nextJobs"] = json.loads(json.dumps(record["jobs"]))
        for job in record["jobs"]:
            job["status"] = "in_progress"
            job["conclusion"] = None
        self.save_records()
        self.publish()
        self.assertTrue(self.ready().is_file())
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        self.assertTrue(
            (
                target / "Original.xcarchive/Products/Applications/Okou.app/Okou"
            ).is_file()
        )

    def test_publication_waits_for_pending_step_results_on_completed_jobs(self):
        record = self.records["123"]
        record["nextJobs"] = json.loads(json.dumps(record["jobs"]))
        record["jobs"][0]["status"] = "completed"
        record["jobs"][0]["conclusion"] = "success"
        record["jobs"][0]["steps"][0]["status"] = "pending"
        record["jobs"][0]["steps"][0]["conclusion"] = None
        record["jobs"][1]["status"] = "completed"
        record["jobs"][1]["conclusion"] = "success"
        record["jobs"][1]["steps"][0]["status"] = "queued"
        record["jobs"][1]["steps"][0]["conclusion"] = None
        self.save_records()
        self.publish()
        self.assertTrue(self.ready().is_file())

    def test_pending_step_that_settles_to_skipped_cannot_publish(self):
        record = self.records["123"]
        record["nextJobs"] = json.loads(json.dumps(record["jobs"]))
        record["nextJobs"][0]["steps"][0]["conclusion"] = "skipped"
        record["jobs"][0]["status"] = "completed"
        record["jobs"][0]["conclusion"] = "success"
        record["jobs"][0]["steps"][0]["status"] = "in_progress"
        record["jobs"][0]["steps"][0]["conclusion"] = None
        self.save_records()
        self.publish(error="did not pass")
        self.assertFalse(self.ready().exists())

    def test_release_rerun_preserves_test_evidence_from_another_attempt(self):
        # A second archive publication can outlive its queue transfer. The
        # durable binding still refers to the successful original attempt.
        self.release()
        inputs = self.capture()
        self.record()
        self.archive()
        self.publish()
        self.records["123"]["artifacts"] = []
        self.records["1123"]["attempts"]["2"] = self.builder | {
            "run": self.builder["run"] | {"run_attempt": 2}
        }
        self.push_env.update(GITHUB_RUN_ATTEMPT="2", IOS_ARCHIVE_ATTEMPT="2")
        self.save_records()
        self.archive()
        self.cli("publish", self.work, env=self.push_env)
        manifest = json.loads(
            (
                Path(self.env["STORE"])
                / "okou-ios/archives"
                / inputs["archiveInputSha256"]
                / self.git("rev-parse", "HEAD")
                / "1123/2/manifest.json"
            ).read_bytes()
        )
        self.assertEqual(manifest["runAttempt"], 2)
        self.assertEqual(manifest["testEvidence"]["runAttempt"], 1)
        target = self.consume_work()
        self.cli("consume", target, "--wait-seconds", 0)
        mapping = json.loads((target / "release-mapping.json").read_bytes())
        # The first completed readiness marker remains authoritative.
        self.assertEqual(mapping["builderRunAttempt"], 1)
        self.assertEqual(mapping["testEvidence"]["runAttempt"], 1)

    def test_pending_builder_that_fails_cannot_publish(self):
        record = self.records["123"]
        record["nextJobs"] = json.loads(json.dumps(record["jobs"]))
        record["nextJobs"][1]["conclusion"] = "failure"
        for job in record["jobs"]:
            job["status"] = "in_progress"
            job["conclusion"] = None
        self.save_records()
        self.publish(error="did not pass")
        self.assertFalse(self.ready().exists())

    def test_failed_or_non_merge_group_tests_cannot_publish(self):
        self.records["123"]["jobs"][0]["steps"][0]["conclusion"] = "failure"
        self.save_records()
        self.publish(error="did not pass")
        self.assertFalse(self.ready().exists())
        self.records["123"]["run"]["event"] = "pull_request"
        self.save_records()
        self.publish(error="Missing successful")

    def test_failed_or_skipped_native_jobs_cannot_publish(self):
        for job_index in (0, 1, 2, 3):
            for conclusion in ("failure", "skipped", "cancelled"):
                with self.subTest(job_index=job_index, conclusion=conclusion):
                    self.record()
                    self.records["123"]["jobs"][job_index]["conclusion"] = conclusion
                    self.save_records()
                    self.publish(error="did not pass")
                    self.assertFalse(self.ready().exists())

    def test_archive_requires_both_successful_job_and_build_step_on_main(self):
        self.select()
        for conclusion in ("failure", "skipped", "cancelled"):
            for step in (True, False):
                with self.subTest(conclusion=conclusion, step=step):
                    self.record()
                    job = self.builder["jobs"][0]
                    (job["steps"][0] if step else job)["conclusion"] = conclusion
                    self.save_records()
                    self.cli(
                        "publish", self.work, env=self.push_env, error="did not pass"
                    )
                    self.assertFalse(self.ready().exists())

    def test_package_job_and_actual_test_step_are_required_for_evidence(self):
        for conclusion in ("failure", "skipped", "cancelled"):
            with self.subTest(conclusion=conclusion):
                self.record()
                self.records["123"]["jobs"][1]["steps"][0]["conclusion"] = conclusion
                self.save_records()
                self.publish(error="did not pass")
                self.assertFalse(self.ready().exists())
        self.record()
        self.records["123"]["jobs"].pop(1)
        self.save_records()
        self.publish(error="did not pass")
        self.assertFalse(self.ready().exists())

    def test_package_inputs_must_match_archive_and_simulator(self):
        target = self.capture()
        for field, mismatch in [
            ("testInputSha256", "0" * 64),
            ("toolchain", target["toolchain"] | {"xcode": "another Xcode build"}),
        ]:
            with self.subTest(field=field):
                self.env["IOS_PACKAGE_INPUTS"] = json.dumps(target | {field: mismatch})
                self.cli(
                    "release-receipt",
                    self.work,
                    error="Simulator and package test inputs differ",
                )
                self.assertFalse(self.ready().exists())
        self.env["IOS_PACKAGE_INPUTS"] = ""
        self.cli("release-receipt", self.work, error="JSONDecodeError")
        self.assertFalse(self.ready().exists())

    def test_native_jobs_must_observe_identical_source_and_toolchain_inputs(self):
        target = self.capture()
        for field, mismatch in [
            ("archiveInputSha256", "0" * 64),
            ("testInputSha256", "0" * 64),
            ("toolchain", target["toolchain"] | {"simulatorSDK": "another SDK build"}),
        ]:
            with self.subTest(field=field):
                self.env["IOS_SIMULATOR_INPUTS"] = json.dumps(target | {field: mismatch})
                self.cli(
                    "release-receipt",
                    self.work,
                    error="Simulator and package test inputs differ",
                )
                self.assertFalse(self.ready().exists())
        self.env["IOS_SIMULATOR_INPUTS"] = ""
        self.cli("release-receipt", self.work, error="JSONDecodeError")
        self.assertFalse(self.ready().exists())

    def test_bounded_checkout_still_classifies_the_whole_squashed_merge_group(self):
        # The live queue merges at most five entries. Preserve its complete base
        # ancestry while avoiding the repository's full history on macOS.
        self.file("ios/CHANGELOG.md", "Before the merge group\n")
        self.commit()
        for index in range(32):
            self.git("commit", "--allow-empty", "-qm", f"older main commit {index}")
        self.base = self.git("rev-parse", "HEAD")
        self.release()
        for index in range(4):
            self.file("ios/CHANGELOG.md", f"Release note {index}\n")
            self.commit()
        clone = self.root / "shallow-checkout"
        subprocess.run(
            ["git", "clone", "-q", "--depth=32", self.repo.as_uri(), str(clone)],
            check=True,
        )
        self.repo = clone
        self.git("config", "user.name", "Promotion Test")
        self.git("config", "user.email", "test@example.invalid")
        self.assertEqual(self.git("rev-parse", "--is-shallow-repository"), "true")
        self.assertEqual(self.cli("release-only", "--base", self.base), "true")
        self.file("ios/App.swift", "let application = 2\n")
        self.commit()
        self.assertEqual(self.cli("release-only", "--base", self.base), "false")

    def test_tampered_prior_test_evidence_cannot_publish(self):
        self.release_from_receipt()
        self.records["123"]["run"]["head_sha"] = "0" * 40
        self.publish(error="exact main merge-group")
        self.assertFalse(self.ready().exists())

    def test_prior_evidence_requires_successful_package_tests(self):
        self.ordinary_receipt()
        self.release()
        self.records["123"]["jobs"][1]["steps"][0]["conclusion"] = "skipped"
        self.save_records()
        self.resolve(error="did not pass")

    def test_missing_ready_and_access_denied_fail_without_rebuilding(self):
        self.cli(
            "consume",
            self.consume_work(),
            "--wait-seconds",
            0,
            error="no rebuild fallback",
        )
        self.env["DENY_STORE"] = "true"
        self.publish(error="AccessDenied")
        self.assertFalse(self.ready().exists())

    def test_checksum_and_missing_archive_fail_closed(self):
        self.publish()
        ready = json.loads(self.ready().read_bytes())
        manifest_path = Path(self.env["STORE"]) / ready["manifestKey"]
        archive_path = manifest_path.with_name("archive.tar.gz")
        archive_path.write_bytes(archive_path.read_bytes() + b"tampered")
        self.cli(
            "consume",
            self.consume_work(),
            "--wait-seconds",
            0,
            error="Archive checksum mismatch",
        )
        archive_path.unlink()
        self.cli(
            "consume",
            self.consume_work(),
            "--wait-seconds",
            0,
            error="Mapped archive is missing",
        )
        manifest_path.write_bytes(manifest_path.read_bytes() + b" ")
        self.cli(
            "consume",
            self.consume_work(),
            "--wait-seconds",
            0,
            error="Manifest checksum mismatch",
        )

    def test_ready_identity_and_path_traversal_are_rejected(self):
        self.publish()
        ready = json.loads(self.ready().read_bytes())
        manifest_path = Path(self.env["STORE"]) / ready["manifestKey"]
        archive_path = manifest_path.with_name("archive.tar.gz")
        with tarfile.open(archive_path, "w:gz") as archive:
            archive.add(self.repo / "ios/App.swift", arcname="../escaped.swift")
        manifest = json.loads(manifest_path.read_bytes())
        manifest["archiveSha256"] = hashlib.sha256(
            archive_path.read_bytes()
        ).hexdigest()
        manifest_path.write_text(json.dumps(manifest))
        ready["manifestSha256"] = hashlib.sha256(manifest_path.read_bytes()).hexdigest()
        self.ready().write_text(json.dumps(ready))
        self.cli(
            "consume",
            self.consume_work(),
            "--wait-seconds",
            0,
            error="Unexpected archive member path",
        )
        self.assertFalse((self.root / "escaped.swift").exists())
        ready["archiveInputSha256"] = "0" * 64
        self.ready().write_text(json.dumps(ready))
        self.cli(
            "consume",
            self.consume_work(),
            "--wait-seconds",
            0,
            error="Readiness identity mismatch",
        )

    def test_archive_links_cannot_overwrite_promotion_metadata(self):
        self.publish()
        ready = json.loads(self.ready().read_bytes())
        manifest_path = Path(self.env["STORE"]) / ready["manifestKey"]
        archive_path = manifest_path.with_name("archive.tar.gz")
        with tarfile.open(archive_path, "w:gz") as archive:
            archive.add(self.work / "Original.xcarchive", arcname="Original.xcarchive")
            link = tarfile.TarInfo(
                "Original.xcarchive/Products/Applications/Okou.app/escape"
            )
            link.type = tarfile.SYMTYPE
            link.linkname = "../../../../inputs.json"
            archive.addfile(link)
        manifest = json.loads(manifest_path.read_bytes())
        manifest["archiveSha256"] = hashlib.sha256(
            archive_path.read_bytes()
        ).hexdigest()
        manifest_path.write_text(json.dumps(manifest))
        ready["manifestSha256"] = hashlib.sha256(manifest_path.read_bytes()).hexdigest()
        self.ready().write_text(json.dumps(ready))
        target = self.consume_work()
        original_inputs = (target / "inputs.json").read_bytes()
        self.cli(
            "consume",
            target,
            "--wait-seconds",
            0,
            error="Archive link escapes the application archive",
        )
        self.assertEqual((target / "inputs.json").read_bytes(), original_inputs)
        self.assertFalse((target / "release-mapping.json").exists())

    def test_ready_is_immutable_when_another_builder_publishes_same_inputs(self):
        self.publish()
        first_ready = self.ready().read_bytes()
        self.env["GITHUB_RUN_ID"] = "124"
        self.record()
        self.publish()
        self.assertEqual(self.ready().read_bytes(), first_ready)
        self.cli("consume", self.consume_work(), "--wait-seconds", 0)

    def test_same_run_archive_transfer_must_match_the_native_checksum(self):
        archive = self.work / "archive.tar.gz"
        archive.write_bytes(archive.read_bytes() + b"transfer corruption")
        self.publish(error="Archive transfer checksum mismatch")
        self.assertFalse(self.ready().exists())

    def test_forged_matching_hash_cannot_hide_different_tested_source(self):
        self.file("ios/App.swift", "let application = 999\n")
        self.commit()
        self.env["GITHUB_RUN_ID"] = "125"
        self.record()
        changed = self.git("rev-parse", "HEAD")
        self.git("checkout", "-q", "--detach", self.base)
        self.env["GITHUB_RUN_ID"] = "123"
        self.release_from_receipt()
        evidence = json.loads(self.env["IOS_REUSED_TESTS"])
        self.env["IOS_REUSED_TESTS"] = json.dumps(
            evidence | {"commitSha": changed, "runId": 125}
        )
        self.env["MERGED_MAIN"] = changed
        self.publish(error="source/configuration/dependencies/toolchain mismatch")
        self.assertFalse(self.ready().exists())

    def test_corrupt_first_readiness_marker_cannot_be_accepted_by_a_later_publisher(
        self,
    ):
        self.publish()
        ready = json.loads(self.ready().read_bytes())
        ready["manifestSha256"] = "0" * 64
        self.ready().write_text(json.dumps(ready))
        self.env["GITHUB_RUN_ID"] = "124"
        self.record()
        self.publish(error="Manifest checksum mismatch")
        self.release()
        self.capture()
        self.cli(
            "consume", self.consume_work(), "--wait-seconds", 0,
            error="Manifest checksum mismatch",
        )

    def test_non_main_consumption_and_invalid_test_decision_fail_closed(self):
        self.env["GITHUB_REF"] = "refs/heads/untrusted"
        self.cli("consume", self.consume_work(), "--wait-seconds", 0, error="Only main")
        self.env["IOS_REUSED_TESTS"] = "unknown"
        self.cli("release-receipt", self.work, error="JSONDecodeError")
        self.release_from_receipt()
        self.file("turbo/app.ts", "const app = 1\n")
        self.commit()
        self.record()
        self.capture()
        self.publish(error="Invalid reused release checks")
        self.assertFalse(self.ready().exists())

    def test_mode_and_non_version_shared_configuration_changes_invalidate_inputs(self):
        original = self.capture()
        (self.repo / "ios/App.swift").chmod(0o755)
        self.commit()
        self.assertNotEqual(
            original["testInputSha256"], self.capture()["testInputSha256"]
        )
        self.git("reset", "--hard", self.base)
        self.release()
        with (self.repo / "ios/Config/Shared.xcconfig").open("a") as shared:
            shared.write("SWIFT_OPTIMIZATION_LEVEL = -Osize\n")
        self.commit()
        self.assertNotEqual(
            original["testInputSha256"], self.capture()["testInputSha256"]
        )
        self.assertEqual(self.cli("release-only", "--base", self.base), "false")

    def test_dirty_or_untracked_inputs_cannot_be_fingerprinted(self):
        self.file("ios/App.swift", "uncommitted input\n")
        self.cli(
            "inputs",
            "--toolchain",
            self.root / "toolchain.json",
            "--output",
            self.work / "inputs.json",
            error="returned non-zero",
        )
        self.git("reset", "--hard", self.base)
        self.file("ios/untracked.swift", "untracked input\n")
        self.cli(
            "inputs",
            "--toolchain",
            self.root / "toolchain.json",
            "--output",
            self.work / "inputs.json",
            error="Untracked promotion inputs",
        )


if __name__ == "__main__":
    unittest.main()
