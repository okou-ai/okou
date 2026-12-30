#!/usr/bin/env python3
"""Replay the hosted selection and installed guard against the GitHub HTTP boundary."""

import hashlib
import importlib.util
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch
from urllib.request import HTTPSHandler

SCRIPT = Path(__file__).with_name("select-simulator-runner.py")
spec = importlib.util.spec_from_file_location("select_simulator", SCRIPT)
selector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(selector)

REPO = "okou-ai/okou"
BASE, HEAD = "a" * 40, "b" * 40
TIP, WORKFLOW = "c" * 40, "d" * 40
REF = f"refs/heads/gh-readonly-queue/main/pr-33-{BASE}"
MAIN = "git/ref/heads/main"
DISPATCH = "actions/workflows/ios-simulator.yml/dispatches"
JOBS = "actions/runs/76/attempts/1/jobs?per_page=100"
CANCEL = "actions/runs/76/cancel"
PARENT = "actions/runs/75"
GRANT = "actions/runs/75/artifacts?name=ios-simulator-grant-76"
WORKER = f"contents/.github/workflows/ios-simulator.yml?ref={BASE}"
REVIEWS = "pulls/33/reviews?per_page=100"
FILES = "pulls/33/files?per_page=100"
CONFIG = f"contents/.github/workflows/ios.yml?ref={HEAD}"
RELEASE_BOT = {"login": "github-actions[bot]", "id": 41898282, "type": "Bot"}
RELEASE_BRANCH = "release-please--branches--main"
MANIFEST = ".release-please-manifest.json"


class SelectionTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.event_file = Path(temp.name) / "event.json"
        self.output = Path(temp.name) / "output"
        self.proof = None
        self.team = Path(temp.name) / "member-ids"
        self.pin = Path(temp.name) / "workflow-blob"
        self.team.write_text("24 25\n")
        self.pin.write_text(WORKFLOW + "\n")
        self.worker_pin = Path(temp.name) / "worker-blob"
        self.worker_pin.write_text(TIP)
        self.env = {
            "GITHUB_REPOSITORY": REPO,
            "GITHUB_EVENT_NAME": "merge_group",
            "GITHUB_SHA": HEAD,
            "GITHUB_REF": REF,
            "GITHUB_RUN_ID": "75",
            "GITHUB_RUN_ATTEMPT": "1",
            "GITHUB_ACTOR_ID": "25",
            "GITHUB_EVENT_PATH": str(self.event_file),
            "GITHUB_OUTPUT": str(self.output),
            "GH_TOKEN": "read-ci",
            "IOS_SIMULATOR_MAIN_SHA": BASE,
            "IOS_SIMULATOR_RUNNER_ID": "21",
            "IOS_SIMULATOR_TEAM_IDS": "24 25",
            "IOS_SIMULATOR_WORKFLOW_BLOB": WORKFLOW,
            "IOS_SIMULATOR_RUN": "76",
        }
        self.group = {
            "head_sha": HEAD,
            "head_ref": REF,
            "base_sha": BASE,
            "base_ref": "refs/heads/main",
        }
        self.pr = {
            "number": 33,
            "user": {"login": "author", "id": 24, "type": "User"},
            "state": "open",
            "draft": False,
            "changed_files": 1,
            "base": {"ref": "main", "repo": {"full_name": REPO}},
            "head": {"repo": {"full_name": REPO}, "sha": TIP},
        }
        self.item = {
            "filename": "ios/App.swift",
            "status": "modified",
            "sha": "e" * 40,
        }
        self.commit = {
            "sha": HEAD,
            "parents": [{"sha": BASE}],
            "files": [self.item],
        }
        self.job = {
            "id": 90,
            "name": "build-test-mini",
            "head_sha": BASE,
            "run_id": 76,
            "run_attempt": 1,
            "status": "in_progress",
            "runner_id": 21,
            "runner_name": "sea-mini-1",
            "conclusion": None,
        }
        self.grant = {
            "name": "ios-simulator-grant-76",
            "expired": False,
            "workflow_run": {"id": 75, "head_sha": HEAD},
        }
        self.parent = {
            "id": 75,
            "repository": {"full_name": REPO},
            "head_repository": {"full_name": REPO},
            "event": "merge_group",
            "path": ".github/workflows/ios.yml",
            "status": "in_progress",
            "run_attempt": 1,
        }
        self.data = {
            MAIN: {"object": {"sha": BASE}},
            "pulls/33": self.pr,
            REVIEWS: [],
            FILES: [self.item.copy()],
            CONFIG: {"sha": WORKFLOW},
            "collaborators/author/permission": {
                "permission": "write",
                "user": {"id": 24},
            },
            f"commits/{HEAD}?per_page=100": self.commit,
            DISPATCH: {"workflow_run_id": 76},
            JOBS: {"total_count": 1, "jobs": [self.job]},
            CANCEL: 202,
            WORKER: {"sha": TIP},
            GRANT: {"total_count": 1, "artifacts": [self.grant]},
        }

    def evaluate(
        self,
        *,
        guard=False,
        updated_pr=None,
        mode=None,
        worker_env=None,
        lag=0,
        on_request=None,
    ):
        env = self.env.copy()
        dispatch = {"parent": "75", "commit": env["GITHUB_SHA"]}
        if env.get("GITHUB_JOB") == "select-native":
            dispatch["native"] = "true"
            if guard or mode == "--wait":
                if self.proof is not None:
                    dispatch["queue"] = self.proof
            else:
                self.proof = None
        event = {
            "action": "checks_requested",
            "repository": {"full_name": REPO},
            "merge_group": self.group,
        }
        if guard or mode == "--wait":
            mode = "--guard" if guard else mode
            event = {
                "repository": {"full_name": REPO},
                "inputs": dispatch,
            }
            self.data[PARENT] = {
                "actor": {"id": env.get("GITHUB_ACTOR_ID")},
                "head_sha": self.group["head_sha"],
                "head_branch": self.group["head_ref"].removeprefix("refs/heads/"),
                **self.parent,
            }
            env.update(
                GITHUB_EVENT_NAME="workflow_dispatch",
                GITHUB_SHA=env["IOS_SIMULATOR_MAIN_SHA"],
                GITHUB_RUN_ID="76",
                GITHUB_REF="refs/heads/main",
                GITHUB_ACTOR_ID="41898282",
            )
            env.update(GITHUB_JOB="build-test-mini")
            env.update(worker_env or {})
        self.event_file.write_text(json.dumps(event))
        self.seconds = 0

        def advance(seconds):
            self.seconds += seconds

        self.output.write_text("")
        with (
            patch.dict(os.environ, env, clear=True),
            # Git subprocesses need the real clock for their own wait loops.
            patch.object(selector, "time") as clock,
            patch.object(
                selector, "__file__", str(self.event_file.parent / SCRIPT.name)
            ),
            patch.object(sys, "argv", [str(SCRIPT)] + ([mode] if mode else [])),
            patch.object(HTTPSHandler, "https_open") as send,
            redirect_stdout(io.StringIO()) as logs,
        ):
            clock.monotonic.side_effect = lambda: self.seconds
            clock.sleep.side_effect = advance
            self.requests = []

            def reply(request):
                prefix = f"https://api.github.com/repos/{REPO}/"
                self.assertTrue(request.full_url.startswith(prefix))
                self.assertTrue(0 < request.timeout <= 10)
                key = request.full_url.removeprefix(prefix)
                if on_request:
                    on_request(key)
                if key.startswith(GRANT + "-") and key not in self.data:
                    self.data[key] = {"total_count": 0, "artifacts": []}
                self.assertIn(key, self.data)
                self.assertEqual(
                    request.get_method(), "POST" if key in (DISPATCH, CANCEL) else "GET"
                )
                if key == DISPATCH:
                    body = json.loads(request.data)
                    if "native" in dispatch:
                        self.proof = body["inputs"].pop("queue")
                    self.assertEqual(body, {"ref": "main", "inputs": dispatch})
                if key == JOBS:
                    advance(lag)
                headers = dict(request.header_items())
                if guard:
                    self.assertNotIn("Authorization", headers)
                    self.assertTrue(
                        key in (MAIN, PARENT)
                        or key.startswith(
                            (
                                "commits/",
                                "pulls/",
                                "contents/",
                                "actions/workflows/ios.yml/runs?",
                            )
                        )
                    )
                else:
                    expected = "read-ci"
                    self.assertEqual(headers["Authorization"], f"Bearer {expected}")
                value = self.data[key]
                if updated_pr and key == "pulls/33" and key in self.requests:
                    value = updated_pr
                self.requests.append(key)
                if isinstance(value, Exception):
                    raise value
                result = io.BytesIO(json.dumps(value).encode())
                result.status = result.code = value if isinstance(value, int) else 200
                result.msg = "test result"
                result.info = lambda: {"location": "https://example.org/redirect"}
                return result

            send.side_effect = reply
            selector.main()
            self.assertNotIn("read-ci", logs.getvalue())
        return self.output.read_text()

    def accept_native(self, **kwargs):
        output = self.evaluate(**kwargs)
        self.assertRegex(
            output,
            rf"^child=76\nworker_sha={self.job['head_sha']}\ngrant=ios-simulator-grant-76-[0-9a-f]{{64}}\n$",
        )
        name = output.split("grant=")[1].strip()
        self.grant["name"] = name
        self.data[f"{PARENT}/artifacts?name={name}"] = self.data[GRANT]
        self.assertIsNotNone(self.proof)

    def test_team_pr_without_reviews_uses_an_idle_mini(self):
        self.assertEqual(
            self.evaluate(),
            f"child=76\nworker_sha={BASE}\ngrant=ios-simulator-grant-76\n",
        )
        self.assertEqual(self.requests[-2:], [DISPATCH, JOBS])
        self.assertEqual(self.requests.count(DISPATCH), 1)
        self.assertEqual(self.evaluate(mode="--wait"), "")
        self.assertEqual(self.evaluate(guard=True), "")

    def git(self, *args):
        return subprocess.check_output(
            [
                "git",
                "-c",
                "core.hooksPath=/dev/null",
                "-c",
                "user.name=Test",
                "-c",
                "user.email=test@example.invalid",
                *args,
            ],
            cwd=self.repo,
            env={"PATH": os.defpath, "HOME": str(self.repo)},
            text=True,
        ).strip()

    def queue(self, *prior_paths, size=1, extra_paths=(), tamper=False, conflict=False):
        """Create real PR heads and single-parent squashes behind protected main."""
        self.repo = self.event_file.parent / "origin"
        self.repo.mkdir()
        self.enterContext(patch.object(selector, "ORIGIN", self.repo.as_uri()))
        self.git("init", "-q", "-b", "main")
        self.git("config", "uploadpack.allowFilter", "true")
        app = self.repo / self.item["filename"]
        app.parent.mkdir()
        app.write_text("original\n1\n2\n3\n4\nold\n")
        # A string adds one file. A tuple updates several existing files together.
        for change in prior_paths:
            if isinstance(change, tuple):
                for path in change:
                    target = self.repo / path
                    target.parent.mkdir(exist_ok=True, parents=True)
                    target.write_text("1.0.0\n")
        self.git("add", ".")
        self.git("commit", "-qm", "common ancestor")
        fork = self.git("rev-parse", "HEAD")
        app.write_text("upstream\n1\n2\n3\n4\nold\n")
        self.git("commit", "-qam", "main advanced")
        main = base = self.git("rev-parse", "HEAD")
        self.data[MAIN]["object"]["sha"] = self.job["head_sha"] = main
        self.data[WORKER.replace(BASE, main)] = self.data[WORKER]

        for number, change in enumerate(prior_paths, min(30, 33 - len(prior_paths))):
            self.git("checkout", "-q", "--detach", main)
            files = []
            for path in change if isinstance(change, tuple) else (change,):
                target = self.repo / path
                target.parent.mkdir(exist_ok=True, parents=True)
                status = "modified" if target.exists() else "added"
                target.write_text("1.0.1\n")
                files.append({"filename": path, "status": status})
            self.git("add", ".")
            self.git("commit", "-qm", "earlier PR")
            tip = self.git("rev-parse", "HEAD")
            self.git("update-ref", f"refs/pull/{number}/head", tip)
            self.git("checkout", "-q", "--detach", base)
            self.git("cherry-pick", "--no-commit", tip)
            self.git("commit", "-qm", "earlier squash")
            head = self.git("rev-parse", "HEAD")
            branch = f"gh-readonly-queue/main/pr-{number}-{base}"
            self.git("update-ref", f"refs/heads/{branch}", head)
            self.data[f"pulls/{number}"] = dict(
                self.pr,
                number=number,
                head=dict(self.pr["head"], sha=tip),
                changed_files=len(files),
            )
            self.data[f"pulls/{number}/reviews?per_page=100"] = []
            self.data[f"pulls/{number}/files?per_page=100"] = files
            run = dict(
                self.parent,
                head_branch=branch,
                head_sha=head,
                actor={"id": 25},
                status="completed",
                conclusion="success",
            )
            self.lookup = (
                f"actions/workflows/ios.yml/runs?event=merge_group&head_sha={head}"
            )
            self.data[self.lookup] = {"total_count": 1, "workflow_runs": [run]}
            base = head

        self.git("checkout", "-q", "--detach", fork)
        app.write_text(("conflict" if conflict else "original") + "\n1\n2\n3\n4\nnew\n")
        files = [self.item]
        sources = [f"ios/File{i}.swift" for i in range(1, size)]
        for name in (*sources, *extra_paths):
            target = self.repo / name
            target.parent.mkdir(exist_ok=True, parents=True)
            target.write_text("1.0.1\n")
            files.append({"filename": name})
        self.git("add", ".")
        self.git("commit", "-qm", "target PR")
        tip = self.git("rev-parse", "HEAD")
        self.git("update-ref", "refs/pull/33/head", tip)
        self.pr["head"]["sha"] = tip
        self.pr["changed_files"] = len(files)
        self.data[FILES] = files[:100]
        self.data[FILES + "&page=2"] = files[100:]
        # Upstream and the PR changed different lines of the same file.
        self.git("checkout", "-q", "--detach", base)
        self.git("checkout", tip, "--", "ios/", *extra_paths)
        app.write_text(
            "upstream\n1\n2\n3\n4\n" + ("tampered" if tamper else "new") + "\n"
        )
        self.git("commit", "-qam", "queue result")
        head = self.git("rev-parse", "HEAD")
        ref = f"refs/heads/gh-readonly-queue/main/pr-33-{base}"
        self.git("update-ref", ref, head)
        self.env.update(
            GITHUB_JOB="select-native",
            IOS_SIMULATOR_MAIN_SHA=main,
            GITHUB_SHA=head,
            GITHUB_REF=ref,
        )
        self.group.update(base_sha=base, head_sha=head, head_ref=ref)
        self.grant["workflow_run"]["head_sha"] = head
        self.data[CONFIG.replace(HEAD, head)] = self.data[CONFIG]

    def assert_unapproved_history_rejected(self):
        """Offer the real refs and paths even when the selector refused dispatch."""
        rows = []
        ref = self.group["head_ref"]
        while True:
            number, base = ref.split("-")[-2:]
            tip = self.git("rev-parse", f"refs/pull/{number}/head")
            paths = self.git(
                "diff", "--no-renames", "--name-only", base, ref
            ).splitlines()
            rows.append(
                {
                    "ref": ref,
                    "actor": "25",
                    "author": str(self.data[f"pulls/{number}"]["user"]["id"]),
                    "tip": tip,
                    "paths": hashlib.sha256(
                        json.dumps(sorted(paths), separators=(",", ":")).encode()
                    ).hexdigest(),
                }
            )
            if base == self.env["IOS_SIMULATOR_MAIN_SHA"]:
                break
            ref = self.git(
                "for-each-ref",
                "--format=%(refname)",
                "--points-at",
                base,
                "refs/heads/gh-readonly-queue",
            )
        self.proof = json.dumps(rows, separators=(",", ":"))
        with self.assertRaises(SystemExit):
            self.evaluate(guard=True)

    def test_two_verified_predecessors_and_a_paginated_clean_merge(self):
        self.queue("turbo/api.ts", "android/App.kt", size=155)
        self.accept_native()
        self.assertIn(FILES + "&page=2", self.requests)
        self.assertEqual(self.evaluate(guard=True), "")
        self.assertEqual(len(self.requests), 4)
        self.assertEqual(self.evaluate(mode="--wait"), "")
        self.native_success()
        self.assertEqual(self.evaluate(mode="--finish"), "route=mini\n")
        self.job["head_sha"] = self.group["base_sha"]
        with self.assertRaises(ValueError):
            self.evaluate(mode="--finish")
        with patch.dict(self.env, GITHUB_JOB="select-simulator"):
            self.assert_hosted_and_guard_rejected()

    def test_unrelated_ci_and_non_ios_predecessors_can_use_the_mini(self):
        self.queue(
            "crates/guest-agent/src/active_input.rs",
            ".github/workflows/turbo.yml",
            extra_paths=(
                ".github/scripts/release/resolve-production-rollback-target.sh",
                ".github/workflows/android.yml",
                ".github/actions/web-api-env/action.yml",
            ),
        )
        self.accept_native()
        self.assertEqual(self.evaluate(guard=True), "")
        with patch.dict(self.data["pulls/30"]["user"], type="Bot"):
            self.assert_hosted_and_guard_rejected()

    def test_preceding_ios_cache_action_stays_hosted(self):
        self.queue(".github/actions/setup-ios-build-cache/publish/action.yml")
        self.assert_hosted_and_guard_rejected()

    def release_queue(self, *paths):
        self.queue(paths)
        pr = self.data["pulls/30"]
        pr.update(user=RELEASE_BOT.copy(), commits=1)
        pr["head"]["ref"] = RELEASE_BRANCH
        tip = pr["head"]["sha"]
        commit = {
            "sha": tip,
            "author": RELEASE_BOT.copy(),
            "committer": {"login": "web-flow"},
            "commit": {
                "message": "chore: release main",
                "verification": {"verified": True, "reason": "valid"},
            },
        }
        self.data["pulls/30/commits?per_page=2"] = [commit]
        check = {
            "name": "ci-gate-security",
            "head_sha": tip,
            "app": {"slug": "github-actions", "id": 15368},
            "status": "completed",
            "conclusion": "success",
            "output": {"title": "Release PR validation passed"},
        }
        key = f"commits/{tip}/check-runs?check_name=ci-gate-security&per_page=2"
        self.data[key] = {"total_count": 1, "check_runs": [check]}
        return pr, commit, self.data[key]

    def test_verified_release_can_precede_a_team_build(self):
        pr, commit, page = self.release_queue(
            MANIFEST,
            "crates/Cargo.lock",
            "crates/runner/Cargo.toml",
            "crates/runner/CHANGELOG.md",
            "desktop/version.txt",
            "turbo/apps/api/package.json",
        )
        self.accept_native()
        self.assertEqual(self.evaluate(guard=True), "")
        run = self.data[self.lookup]["workflow_runs"][0]
        check = page["check_runs"][0]
        for obj, changes in (
            (run, {"actor": RELEASE_BOT}),
            (pr["user"], {"id": 99}),
            (pr["user"], {"login": "different[bot]"}),
            (pr["head"], {"ref": RELEASE_BRANCH + "-other"}),
            (pr["head"], {"repo": {"full_name": "other/repo"}}),
            (pr, {"commits": 2}),
            (commit, {"sha": HEAD}),
            (commit["author"], {"id": 99}),
            (commit["committer"], {"login": "other"}),
            (commit["commit"], {"message": "not a release"}),
            (commit["commit"]["verification"], {"verified": False}),
            (page, {"total_count": 0, "check_runs": []}),
            (page, {"total_count": 2, "check_runs": [check, check]}),
            (check, {"head_sha": HEAD}),
            (check, {"conclusion": "failure"}),
            (check["app"], {"id": 99}),
            (check["output"], {"title": "Some other check"}),
            (self.data, {"pulls/30/commits?per_page=2": []}),
            (
                self.data,
                {
                    "pulls/30/reviews?per_page=100": [
                        {"user": {"id": 27}, "state": "CHANGES_REQUESTED"}
                    ]
                },
            ),
            (self.data["pulls/30/files?per_page=100"][0], {"status": "renamed"}),
        ):
            with self.subTest(changes=changes), patch.dict(obj, changes):
                self.assert_hosted_and_guard_rejected()

    def test_release_with_an_ios_version_change_stays_hosted(self):
        self.release_queue(MANIFEST, "ios/Config/Shared.xcconfig")
        self.assert_hosted_and_guard_rejected()

    def test_release_with_unrelated_source_code_stays_hosted(self):
        self.release_queue(MANIFEST, "turbo/apps/api/src/server.ts")
        self.assert_hosted_and_guard_rejected()
        self.assert_unapproved_history_rejected()

    def test_release_without_a_manifest_update_stays_hosted(self):
        self.release_queue("desktop/version.txt")
        self.assert_hosted_and_guard_rejected()

    def test_release_bot_cannot_be_the_target(self):
        self.queue()
        self.pr.update(user=RELEASE_BOT, commits=1)
        self.pr["head"]["ref"] = RELEASE_BRANCH
        self.assert_hosted_and_guard_rejected()

    def test_shared_ios_release_workflow_on_a_later_page_stays_hosted(self):
        self.queue(size=100, extra_paths=(".github/workflows/release-please.yml",))
        self.assert_hosted_and_guard_rejected()

    def test_rejects_incomplete_duplicate_or_sensitive_later_pages(self):
        self.queue(size=101)
        for last in (
            [],
            [self.item],
            [{"filename": "ios/scripts/build.sh"}],
            [
                {
                    "filename": "ios/File100.swift",
                    "previous_filename": ".github/workflows/ios.yml",
                }
            ],
        ):
            with (
                self.subTest(last=last),
                patch.dict(self.data, {FILES + "&page=2": last}),
            ):
                self.assert_hosted_and_guard_rejected()
        with patch.dict(self.pr, changed_files=3001):
            self.assert_hosted_and_guard_rejected()

    def test_previous_entry_must_be_an_identifiable_team_queue_run(self):
        self.queue("turbo/a")
        self.accept_native()
        self.assertEqual(self.evaluate(guard=True), "")
        page = self.data[self.lookup]
        run = page["workflow_runs"][0]
        pr = self.data["pulls/30"]
        for obj, changes in (
            (page, {"total_count": 2}),
            (run, {"event": "push"}),
            (run, {"head_sha": BASE}),
            (run, {"conclusion": "failure"}),
            (run, {"actor": {"id": 72}}),
            (pr, {"user": dict(pr["user"], id=72)}),
            (pr, {"head": dict(pr["head"], repo={"full_name": "other/repo"})}),
            (pr, {"state": "closed"}),
            (
                self.data,
                {
                    "pulls/30/reviews?per_page=100": [
                        {"user": {"id": 27}, "state": "CHANGES_REQUESTED"}
                    ]
                },
            ),
            (
                self.data["pulls/30/files?per_page=100"][0],
                {"previous_filename": "ios/a"},
            ),
        ):
            with self.subTest(changes=changes), patch.dict(obj, changes):
                self.assert_hosted_and_guard_rejected()
        self.git("update-ref", "refs/pull/30/head", self.env["IOS_SIMULATOR_MAIN_SHA"])
        self.assert_hosted_and_guard_rejected()

    def test_live_refs_must_still_match_the_verified_history(self):
        self.queue()
        for ref in ("refs/heads/main", "refs/pull/33/head", self.group["head_ref"]):
            with self.subTest(ref=ref):
                original = self.git("rev-parse", ref)
                self.git("update-ref", ref, self.git("rev-parse", "main^"))
                self.assert_hosted_and_guard_rejected()
                self.git("update-ref", ref, original)

    def land(self, ref):
        main = self.git("rev-parse", ref)
        self.git("update-ref", "refs/heads/main", main)
        self.git("update-ref", "-d", ref)
        self.data[MAIN]["object"]["sha"] = main
        self.data[WORKER.replace(BASE, main)] = self.data[WORKER]
        return main

    def test_predecessor_merged_while_reading_its_pr(self):
        self.queue("ios/Other.swift")
        ref = "refs/heads/" + self.data[self.lookup]["workflow_runs"][0]["head_branch"]

        def merge(key):
            if key == "pulls/30":
                self.job["head_sha"] = self.land(ref)
                self.data[key]["state"] = "closed"

        self.accept_native(on_request=merge)
        self.assertEqual(len(json.loads(self.proof)), 1)
        worker = {"GITHUB_SHA": self.job["head_sha"]}
        self.assertEqual(self.evaluate(guard=True, worker_env=worker), "")
        self.assertEqual(self.evaluate(mode="--wait", worker_env=worker), "")
        self.native_success()
        with self.assertRaises(ValueError):
            self.evaluate(mode="--finish")
        self.env["IOS_SIMULATOR_MAIN_SHA"] = self.job["head_sha"]
        self.assertEqual(self.evaluate(mode="--finish"), "route=mini\n")

    def test_dispatch_can_resolve_a_verified_newer_main(self):
        self.queue("ios/Other.swift")
        ref = "refs/heads/" + self.data[self.lookup]["workflow_runs"][0]["head_branch"]

        def merge(key):
            if key == DISPATCH:
                self.job["head_sha"] = self.land(ref)

        self.accept_native(on_request=merge)
        self.assertEqual(len(json.loads(self.proof)), 2)
        worker = {"GITHUB_SHA": self.job["head_sha"]}
        self.assertEqual(self.evaluate(guard=True, worker_env=worker), "")
        self.assertEqual(self.evaluate(mode="--wait", worker_env=worker), "")
        with self.assertRaises(TimeoutError):
            self.evaluate(mode="--wait")

    def test_main_can_advance_during_pickup_but_pending_refs_must_match(self):
        self.queue("ios/First.swift", "ios/Second.swift")
        self.accept_native()
        _, pending, merged = json.loads(self.proof)
        self.land(merged["ref"])
        self.assertEqual(self.evaluate(guard=True), "")
        self.assertEqual(self.evaluate(mode="--wait"), "")
        self.git("update-ref", "-d", pending["ref"])
        with self.assertRaises(SystemExit):
            self.evaluate(guard=True)

    def test_a_new_policy_on_main_requires_a_fresh_selector(self):
        self.queue("ios/scripts/select-simulator-runner.py")
        self.land(
            "refs/heads/" + self.data[self.lookup]["workflow_runs"][0]["head_branch"]
        )
        self.assert_hosted_and_guard_rejected()

    def test_final_git_read_can_see_a_newer_main_than_the_api(self):
        self.queue("ios/Other.swift")
        run = self.data[self.lookup]["workflow_runs"][0]
        self.git("update-ref", "refs/heads/main", run["head_sha"])
        self.git("update-ref", "-d", "refs/heads/" + run["head_branch"])
        self.job["head_sha"] = run["head_sha"]
        self.accept_native()
        self.assertEqual(len(json.loads(self.proof)), 1)
        # A dispatched worker cannot substitute the queue target for main.
        with patch.dict(self.job, head_sha=self.group["head_sha"]):
            self.assertEqual(self.evaluate(), "route=hosted\n")
            self.assertEqual(self.requests[-1], CANCEL)

    def test_squash_can_omit_an_edit_already_present_in_its_base(self):
        self.queue("ios/Shared.swift", extra_paths=("ios/Shared.swift",))
        self.assertEqual(self.pr["changed_files"], 2)
        self.assertEqual(
            self.git("diff", "--name-only", "HEAD^", "HEAD"), "ios/App.swift"
        )
        self.accept_native()
        self.assertEqual(self.evaluate(guard=True), "")

    def test_rejects_an_unlisted_path_even_when_counts_match(self):
        self.queue(size=101)
        with patch.dict(self.data[FILES + "&page=2"][0], filename="ios/Other.swift"):
            self.assert_hosted_and_guard_rejected()

    def test_rejects_a_queue_commit_with_the_right_tree_but_wrong_parent(self):
        self.queue()
        head = self.git("commit-tree", "HEAD^{tree}", "-p", "main^", "-m", "wrong base")
        self.git("update-ref", self.group["head_ref"], head)
        self.env["GITHUB_SHA"] = self.group["head_sha"] = head
        self.data[CONFIG.replace(HEAD, head)] = self.data[CONFIG]
        self.assert_hosted_and_guard_rejected()
        self.assert_unapproved_history_rejected()

    def test_build_controls_are_protected_inside_an_allowed_directory(self):
        self.queue("turbo/Package.swift")
        self.assert_hosted_and_guard_rejected()

    def test_a_queue_changing_executable_lint_fixtures_stays_hosted(self):
        self.queue(extra_paths=("ios/Tools/SwiftLint/Tests/new_cases.py",))
        self.assert_hosted_and_guard_rejected()
        self.assert_unapproved_history_rejected()

    def test_five_predecessors_use_four_public_reads_and_one_bound_grant(self):
        self.queue("turbo/a", "android/b", "turbo/c", "docs/d", "crates/e")
        self.accept_native()
        self.assertEqual(len(json.loads(self.proof)), 6)
        self.assertEqual(self.evaluate(guard=True), "")
        self.assertCountEqual(
            self.requests,
            [
                MAIN,
                PARENT,
                WORKER.replace(BASE, self.env["IOS_SIMULATOR_MAIN_SHA"]),
                CONFIG.replace(HEAD, self.group["head_sha"]),
            ],
        )
        self.assertEqual(self.evaluate(mode="--wait"), "")
        with self.assertRaises(TimeoutError):
            self.evaluate(mode="--wait", worker_env={"GITHUB_SHA": BASE})
        # A still valid team ID cannot be substituted after the parent granted pickup.
        rows = json.loads(self.proof)
        rows[-1]["author"] = "25"
        self.proof = json.dumps(rows, separators=(",", ":"))
        self.assertEqual(self.evaluate(guard=True), "")
        with self.assertRaises(TimeoutError):
            self.evaluate(mode="--wait")

    def test_rejects_oversized_proof_before_dispatch_and_on_mac(self):
        self.queue(*(f"turbo/{i}" for i in range(17)))
        self.assert_hosted_and_guard_rejected()
        self.assert_unapproved_history_rejected()

    def test_native_guard_rejects_invalid_or_incomplete_queue_proof(self):
        self.queue("android/test.kt")
        self.accept_native()
        rows = json.loads(self.proof)
        for payload in (
            None,
            "",
            "bad",
            "[]",
            "{}",
            "0" * 4097,
            json.dumps(rows[:1], separators=(",", ":")),
            json.dumps(rows * 4, separators=(",", ":")),
        ):
            with self.subTest(payload=payload), self.assertRaises(SystemExit):
                self.proof = payload
                self.evaluate(guard=True)
        for index, change in (
            (0, {"actor": "24"}),
            (0, {"author": str(selector.ACTIONS_BOT_ID)}),
            (0, {"tip": "-bad-option"}),
            (0, {"tip": self.env["IOS_SIMULATOR_MAIN_SHA"]}),
            (0, {"paths": "0" * 64}),
            (0, {"extra": "unknown"}),
            (1, {"actor": "77"}),
            (1, {"author": "77"}),
            (1, {"tip": 42}),
            (1, {"ref": rows[0]["ref"]}),
            (1, {"ref": "refs/heads/main"}),
        ):
            with (
                self.subTest(change=change),
                patch.dict(rows[index], change),
                self.assertRaises(SystemExit),
            ):
                self.proof = json.dumps(rows, separators=(",", ":"))
                self.evaluate(guard=True)

    def test_native_guard_rechecks_refs_after_linux_approval(self):
        self.queue("turbo/a")
        self.accept_native()
        self.assertEqual(self.evaluate(guard=True), "")
        prior = json.loads(self.proof)[1]
        for ref in (
            "refs/heads/main",
            "refs/pull/33/head",
            self.group["head_ref"],
            prior["ref"],
            "refs/pull/30/head",
        ):
            with self.subTest(ref=ref):
                original = self.git("rev-parse", ref)
                self.git("update-ref", ref, self.git("rev-parse", "main^"))
                with self.assertRaises(SystemExit):
                    self.evaluate(guard=True)
                self.git("update-ref", ref, original)

    def test_trusted_ios_changes_can_share_a_long_queue(self):
        self.queue("ios/Extra.swift", *(f"turbo/{i}" for i in range(6)))
        self.accept_native()
        self.assertEqual(len(json.loads(self.proof)), 8)
        self.assertEqual(self.evaluate(guard=True), "")
        self.assertEqual(len(self.requests), 4)
        self.assertEqual(self.evaluate(mode="--wait"), "")

    def test_preceding_ios_build_script_is_still_protected(self):
        self.queue("ios/scripts/ci-test.sh")
        self.assert_hosted_and_guard_rejected()
        self.assert_unapproved_history_rejected()

    def test_rejects_different_contents_even_with_the_expected_paths(self):
        self.queue("android/b", tamper=True)
        self.assert_hosted_and_guard_rejected()
        self.assert_unapproved_history_rejected()

    def test_rejects_a_conflicted_merge_even_if_the_queue_resolved_it(self):
        self.queue(conflict=True)
        self.assert_hosted_and_guard_rejected()
        self.assert_unapproved_history_rejected()

    def test_native_dispatch_guard_and_recovery_use_the_same_grant(self):
        self.queue()
        self.accept_native()
        self.assertEqual(self.evaluate(guard=True), "")
        self.assertEqual(self.evaluate(mode="--wait"), "")
        self.job.update(status="queued", runner_id=None)
        self.assertEqual(self.evaluate(), "route=hosted\n")
        self.assertEqual(self.requests.count(DISPATCH), 1)
        self.assertEqual(self.requests[-1], CANCEL)

    def test_only_unrelated_ci_renames_can_use_the_simulator_worker(self):
        renamed = dict(
            self.item,
            filename=".github/workflows/turbo.yml",
            previous_filename=".github/workflows/api.yml",
            status="renamed",
        )
        self.pr["changed_files"] = 2
        self.commit["files"].append(renamed)
        self.data[FILES].append(renamed)
        self.assertEqual(
            self.evaluate(),
            f"child=76\nworker_sha={BASE}\ngrant=ios-simulator-grant-76\n",
        )
        self.assertEqual(self.evaluate(guard=True), "")
        for field in ("filename", "previous_filename"):
            for path in (
                "ios/Okou.xcodeproj/project.pbxproj",
                "ios/Tools/SwiftLint/build.py",
                "ops/ios-simulator-runner/job-started.sh",
                ".github/workflows/ios.yml",
                ".github/workflows/security.yml",
                ".GitHub/Workflows/iOS-Simulator.yml",
                ".github/workflows/ios-archive-cache-experiment.yml",
                ".github/actions/setup-ios-build-cache/action.yml",
                ".github/scripts/checks/changed-base-ref.sh",
                ".github/scripts/checks/read-ios-availability.mjs",
                "release-please-config.json",
            ):
                with (
                    self.subTest(path=path, field=field),
                    patch.dict(renamed, {field: path}),
                ):
                    self.assert_hosted_and_guard_rejected()

    def test_native_build_control_changes_stay_hosted_on_both_sides_of_rename(self):
        self.env["GITHUB_JOB"] = "select-native"
        for field in ("filename", "previous_filename"):
            for path in (
                "ios/Packages/ChatData/Package.swift",
                "ios/Packages/ChatData/Package@swift-6.0.swift",
                "ios/Config/Local.xcconfig",
                "ios/Okou/Okou.entitlements",
                "ios/version.txt",
                "ios/Scripts/tool.sh",
                "ios/.swiftlint-version",
                "ios/.swift-format",
                "ios/OkouTests/.SwiftLint.yml",
                "ios/Tools/SwiftLint/Rules/Example.swift",
                "ios/tools/swiftlint/Tests/rules.test.py",
                "ios/.tools",
                "ios/.tools/swiftlint/source/build.sh",
            ):
                with (
                    self.subTest(path=path, field=field),
                    patch.dict(self.item, {field: path}),
                    patch.dict(self.data[FILES][0], {field: path}),
                ):
                    self.assertEqual(self.evaluate(), "route=hosted\n")
                    self.assertNotIn(DISPATCH, self.requests)
                    with self.assertRaises(SystemExit):
                        self.evaluate(guard=True)

    def native_success(self):
        steps = [
            {"name": name, "conclusion": "success"}
            for name in (
                selector.DEVICE_STEP,
                selector.TEST_STEP,
                selector.NATIVE_STEP,
                selector.TRANSFER_STEP,
                selector.STOP_STEP,
            )
        ]
        self.job.update(status="completed", conclusion="success", steps=steps)
        return steps

    def test_native_success_requires_both_suites_receipt_transfer_and_cleanup(self):
        self.env["GITHUB_JOB"] = "select-native"
        steps = self.native_success()
        self.assertEqual(self.evaluate(mode="--finish"), "route=mini\n")
        for step in steps:
            with (
                self.subTest(step=step["name"]),
                patch.dict(step, conclusion="skipped"),
                self.assertRaises(RuntimeError),
            ):
                self.evaluate(mode="--finish")
        self.job["conclusion"] = "failure"
        for step in steps[1:4]:
            with (
                self.subTest(step=step["name"]),
                patch.dict(step, conclusion="failure"),
                self.assertRaises(RuntimeError),
            ):
                self.evaluate(mode="--finish")
        for step in steps:
            step["conclusion"] = "skipped"
        steps[0]["conclusion"] = "failure"
        self.assertEqual(self.evaluate(mode="--finish"), "route=hosted\n")

    def test_redirects_never_forward_a_token_or_allow_dispatch(self):
        for path in (REVIEWS, DISPATCH):
            with self.subTest(path=path), patch.dict(self.data, {path: 302}):
                self.assertEqual(self.evaluate(), "route=hosted\n")
                self.assertEqual(self.requests[-1], path)
                if path == REVIEWS:
                    with self.assertRaises(OSError):
                        self.evaluate(guard=True)

    def assert_hosted_and_guard_rejected(self, **kwargs):
        self.assertEqual(self.evaluate(**kwargs), "route=hosted\n")
        self.assertNotIn(DISPATCH, self.requests)
        with self.assertRaises(SystemExit):
            self.evaluate(guard=True, **kwargs)

    def test_single_parent_can_still_be_an_unmerged_queue_entry(self):
        # An earlier entry can be the parent without changing any of this PR's files.
        self.data[MAIN]["object"]["sha"] = "f" * 40
        self.assert_hosted_and_guard_rejected()

    def test_only_open_team_prs_triggered_by_team_members_qualify(self):
        for obj, change in [
            (self.pr, {"state": "closed"}),
            (self.pr, {"draft": True}),
            (self.env, {"GITHUB_ACTOR_ID": "77"}),
            (self.env, {"GITHUB_ACTOR_ID": ""}),
            (self.pr["user"], {"id": 77}),
            (self.pr["user"], {"type": "Bot"}),
        ]:
            with self.subTest(change=change), patch.dict(obj, change):
                self.assert_hosted_and_guard_rejected()
        del self.env["GITHUB_ACTOR_ID"]
        self.assert_hosted_and_guard_rejected()

    def test_author_can_trigger_their_own_queue_run(self):
        self.env["GITHUB_ACTOR_ID"] = str(self.pr["user"]["id"])
        self.assertEqual(
            self.evaluate(),
            f"child=76\nworker_sha={BASE}\ngrant=ios-simulator-grant-76\n",
        )
        self.assertEqual(self.evaluate(guard=True), "")

    def test_a_writer_outside_the_team_cannot_use_the_mini(self):
        self.pr["user"]["id"] = 77
        self.data["collaborators/author/permission"]["user"]["id"] = 77
        self.data[REVIEWS] = [{"user": {"id": 25}, "state": "APPROVED"}]
        self.assert_hosted_and_guard_rejected()

    def test_latest_effective_review_and_outstanding_change_requests(self):
        request = {"user": {"id": 94}, "state": "CHANGES_REQUESTED"}
        comment = {"state": "COMMENTED"}
        for reviews in (
            [request],
            [request, comment],
            [request, {"user": {"id": 25}, "state": "APPROVED"}],
            [dict(request, state="APPROVED"), request],
            [{"state": "UNKNOWN"}],
            [comment] * 100,
        ):
            with (
                self.subTest(reviews=reviews),
                patch.dict(self.data, {REVIEWS: reviews}),
            ):
                self.assert_hosted_and_guard_rejected()
        for reviews in (
            [comment],
            [{"state": "PENDING"}],
            [request, dict(request, state="DISMISSED")],
            [request, dict(request, state="APPROVED"), comment],
        ):
            with (
                self.subTest(reviews=reviews),
                patch.dict(self.data, {REVIEWS: reviews}),
            ):
                self.assertEqual(
                    self.evaluate(),
                    f"child=76\nworker_sha={BASE}\ngrant=ios-simulator-grant-76\n",
                )
                self.assertEqual(self.evaluate(guard=True), "")

    def test_changed_tree_tip_or_workflow_is_ineligible(self):
        for obj, change in [
            (self.pr, {"changed_files": 2}),
            (self.data, {FILES: []}),
            (self.data[FILES][0], {"sha": BASE}),
            (self.data[FILES][0], {"status": "removed"}),
            (self.data[FILES][0], {"previous_filename": "ios/Other.swift"}),
            (self.data[CONFIG], {"sha": HEAD}),
        ]:
            with self.subTest(change=change), patch.dict(obj, change):
                self.assert_hosted_and_guard_rejected()
        new_pr = dict(self.pr, head=dict(self.pr["head"], sha=BASE))
        self.assert_hosted_and_guard_rejected(updated_pr=new_pr)

    def test_local_policy_files_cannot_be_overridden_by_job_environment(self):
        for allowed in ("24", "25"):
            self.team.write_text(allowed)
            with self.assertRaises(SystemExit):
                self.evaluate(guard=True)
        self.team.write_text("24 25")
        self.pin.write_text(BASE)
        with self.assertRaises(SystemExit):
            self.evaluate(guard=True)
        self.pin.write_text(WORKFLOW)
        with patch.dict(self.env, {"IOS_SIMULATOR_TEAM_IDS": "", "GH_TOKEN": ""}):
            self.assertEqual(self.evaluate(guard=True), "")

    def test_policy_api_outage_stays_hosted_and_stops_an_assigned_job(self):
        for key in (MAIN, REVIEWS, FILES, CONFIG):
            with self.subTest(key=key), patch.dict(self.data, {key: 403}):
                self.assertEqual(self.evaluate(), "route=hosted\n")
                self.assertNotIn(DISPATCH, self.requests)
                with self.assertRaises(OSError):
                    self.evaluate(guard=True)

    def test_busy_offline_or_late_pickup_never_grants_the_worker(self):
        for state in ("waiting", "queued", "pending", "requested"):
            with self.subTest(state=state), patch.dict(self.job, {"status": state}):
                self.assertEqual(self.evaluate(), "route=hosted\n")
                self.assertEqual(self.seconds, 20)
                self.assertEqual(self.requests.count(DISPATCH), 1)
                self.assertEqual(self.requests.count(CANCEL), 1)
        # An in-progress response racing the 20s deadline cannot authorize checkout.
        self.assertEqual(self.evaluate(lag=20), "route=hosted\n")
        self.assertEqual(self.requests[-1], CANCEL)
        self.data[CANCEL] = TimeoutError()
        self.assertEqual(self.evaluate(lag=21), "route=hosted\n")
        self.assertEqual(self.requests.count(CANCEL), 1)
        self.data[GRANT] = {"total_count": 0, "artifacts": []}
        with self.assertRaises(TimeoutError):
            self.evaluate(mode="--wait")

    def test_grant_is_bound_to_one_live_parent_and_worker(self):
        for change in (
            {"name": "other"},
            {"expired": True},
            {"workflow_run": {"id": 74, "head_sha": HEAD}},
            {"workflow_run": {"id": 75, "head_sha": BASE}},
        ):
            with (
                self.subTest(change=change),
                patch.dict(self.grant, change),
                self.assertRaises(ValueError),
            ):
                self.evaluate(mode="--wait")

    def test_wrong_or_ambiguous_worker_never_receives_a_grant(self):
        for change in (
            {"runner_id": 99},
            {"runner_name": "other"},
            {"run_attempt": 2},
            {"head_sha": HEAD},
            {"run_id": 2},
            {"name": "other"},
        ):
            with self.subTest(change=change), patch.dict(self.job, change):
                self.assertEqual(self.evaluate(), "route=hosted\n")
                self.assertEqual(self.requests[-1], CANCEL)
        self.data[JOBS]["jobs"].append(dict(self.job, runner_id=99))
        self.assertEqual(self.evaluate(), "route=hosted\n")
        self.env["IOS_SIMULATOR_RUNNER_ID"] = "92"
        self.assertEqual(self.evaluate(), "route=hosted\n")
        self.assertEqual(self.requests, [])

    def test_installed_guard_authenticates_worker_and_parent(self):
        for change in (
            {"GITHUB_ACTOR_ID": "25"},
            {"GITHUB_EVENT_NAME": "merge_group"},
            {"GITHUB_REF": "refs/heads/topic"},
            {"GITHUB_RUN_ATTEMPT": "2"},
        ):
            with self.subTest(change=change), self.assertRaises(SystemExit):
                self.evaluate(guard=True, worker_env=change)
        for change in (
            {"path": ".github/workflows/other.yml"},
            {"id": 77},
            {"status": "completed"},
            {"event": "pull_request"},
            {"run_attempt": 2},
            {"head_repository": {"full_name": "fork/okou"}},
            {"head_branch": REF.replace("main", "other").removeprefix("refs/heads/")},
        ):
            with (
                self.subTest(change=change),
                patch.dict(self.parent, change),
                self.assertRaises(SystemExit),
            ):
                self.evaluate(guard=True)
        self.worker_pin.write_text(BASE)
        with self.assertRaises(SystemExit):
            self.evaluate(guard=True)

    def test_worker_requires_passed_test_or_an_explicit_pre_test_device_failure(self):
        def finish(result, boot, tests, source="success"):
            self.job.update(
                status="completed",
                conclusion=result,
                steps=[
                    {"name": selector.DEVICE_STEP, "conclusion": boot},
                    {"name": "Verify parent test products", "conclusion": source},
                    {"name": selector.TEST_STEP, "conclusion": tests},
                ],
            )
            return self.evaluate(mode="--finish")

        self.assertEqual(finish("success", "success", "success"), "route=mini\n")
        self.assertEqual(
            finish("failure", "failure", "skipped", "skipped"), "route=hosted\n"
        )
        for case in [
            ("failure", "success", "failure"),
            ("failure", "failure", "failure"),
            ("failure", "success", "skipped", "failure"),
            ("cancelled", "failure", "skipped"),
            ("timed_out", "success", "failure"),
            ("success", "success", "skipped"),
            ("failure", "success", "success"),
        ]:
            with self.subTest(case=case), self.assertRaises(RuntimeError):
                finish(*case)
            self.assertEqual(self.output.read_text(), "")
            self.assertNotIn(DISPATCH, self.requests)
        self.data[JOBS] = 403
        with self.assertRaises(OSError):
            self.evaluate(mode="--finish")

    def test_only_confirmed_runner_loss_can_recover_an_interruption(self):
        path = "check-runs/90/annotations?per_page=100"
        self.data[path] = [
            {"annotation_level": "failure", "message": "Unknown interruption"}
        ]
        self.job.update(
            status="completed",
            conclusion="failure",
            steps=[{"name": selector.TEST_STEP, "conclusion": "cancelled"}],
        )
        with self.assertRaises(RuntimeError):
            self.evaluate(mode="--finish")
        self.data[path][0]["message"] = (
            "The self-hosted runner: sea-mini-1 lost communication with the server."
        )
        self.assertEqual(self.evaluate(mode="--finish"), "route=hosted\n")
        self.job["steps"][0]["conclusion"] = "failure"
        with self.assertRaises(RuntimeError):
            self.evaluate(mode="--finish")
        self.assertNotIn(path, self.requests)

    def test_shutdown_is_bounded_and_never_targets_another_device(self):
        device = "12345678-1234-1234-1234-123456789ABC"
        with (
            patch.object(selector.subprocess, "check_output") as inventory,
            patch.object(selector.subprocess, "run") as stop,
        ):
            with self.assertRaises(ValueError):
                selector.shutdown("all")
            inventory.assert_not_called()
            inventory.return_value = b'{"devices":{"iOS":[{"udid":"other"}]}}'
            selector.shutdown(device)
            stop.assert_not_called()
            inventory.assert_called_once_with(
                ["xcrun", "simctl", "list", "devices", "booted", "--json"], timeout=15
            )
            inventory.return_value = json.dumps(
                {"devices": {"iOS": [{"udid": device}]}}
            )
            stop.side_effect = subprocess.TimeoutExpired("simctl", 45)
            with self.assertRaises(subprocess.TimeoutExpired):
                selector.shutdown(device)
            stop.assert_called_once_with(
                ["xcrun", "simctl", "shutdown", device], check=True, timeout=45
            )
            inventory.side_effect = subprocess.TimeoutExpired("simctl", 15)
            with self.assertRaises(subprocess.TimeoutExpired):
                selector.shutdown(device)
            self.assertEqual(stop.call_count, 1)

    def test_shutdown_failure_cannot_hide_a_test_or_evidence_failure(self):
        statuses = {
            selector.DEVICE_STEP: "success",
            selector.TEST_STEP: "success",
            "Transfer simulator inputs and evidence": "success",
            selector.STOP_STEP: "failure",
        }

        def finish():
            self.job.update(
                status="completed",
                conclusion="failure",
                steps=[{"name": k, "conclusion": v} for k, v in statuses.items()],
            )
            return self.evaluate(mode="--finish")

        self.assertEqual(finish(), "route=hosted\n")
        for change in (
            {selector.TEST_STEP: "failure"},
            {selector.TEST_STEP: "cancelled"},
            {"Transfer simulator inputs and evidence": "failure"},
            {"Transfer simulator inputs and evidence": "skipped"},
            {"Check Swift formatting and property lists": "failure"},
            {selector.STOP_STEP: "cancelled"},
        ):
            with self.subTest(change=change), patch.dict(statuses, change):
                with self.assertRaises(RuntimeError):
                    finish()
                self.assertEqual(self.output.read_text(), "")
        with patch.dict(
            statuses,
            {
                selector.DEVICE_STEP: "failure",
                selector.TEST_STEP: "skipped",
                "Transfer simulator inputs and evidence": "skipped",
            },
        ):
            self.assertEqual(finish(), "route=hosted\n")

    def test_only_confirmed_destination_loss_can_override_a_failed_test_command(self):
        device = {"name": selector.DEVICE_STEP, "conclusion": "success"}
        tests = {"name": selector.TEST_STEP, "conclusion": "failure"}
        proof = {"name": selector.DESTINATION_STEP, "conclusion": "success"}
        self.job.update(
            status="completed", conclusion="failure", steps=[device, tests, proof]
        )
        self.assertEqual(self.evaluate(mode="--finish"), "route=hosted\n")
        for change in (
            {"steps": [device, tests, dict(proof, conclusion="skipped")]},
            {"steps": [device, tests, dict(proof, conclusion="failure")]},
            {
                "steps": [
                    device,
                    tests,
                    proof,
                    {"name": "lint", "conclusion": "failure"},
                ]
            },
            {"conclusion": "cancelled"},
        ):
            with self.subTest(change=change), patch.dict(self.job, change):
                with self.assertRaises(RuntimeError):
                    self.evaluate(mode="--finish")
                self.assertEqual(self.output.read_text(), "")

    def test_destination_loss_requires_a_single_pre_test_xcode_result(self):
        # Use the Xcode 27.1 error format from run 50286086336 with the current
        # simulator destination. No tests started before the device vanished.
        message = (
            "Unable to find a device matching the provided destination specifier:\n"
            "\t\t{ platform:iOS Simulator, OS:27.2, name:iPhone 18 Pro }\n"
        )
        issue = {"message": {"_value": message}}
        issues = {"errorSummaries": {"_values": [issue]}}
        metrics = {
            "errorCount": {"_value": "1"},
            "testsCount": {"_value": "0"},
            "testsFailedCount": {"_value": "0"},
            "testsSkippedCount": {"_value": "0"},
        }
        result = {
            "status": {"_value": "failedToStart"},
            "metrics": metrics,
            "issues": issues,
        }
        build = {"status": {"_value": "succeeded"}}
        action = {"actionResult": result, "buildResult": build}
        record = {"actions": {"_values": [action]}}
        self.assertTrue(selector.destination_failure(record))
        for obj, change in (
            (record["actions"], {"_values": [action, action]}),
            (result, {"status": {"_value": "failed"}}),
            (result, {"testsRef": {}}),
            (build, {"status": {"_value": "failed"}}),
            (metrics, {"errorCount": {"_value": "2"}}),
            (metrics, {"testsCount": {}}),
            (metrics, {"testsCount": {"_value": "1"}}),
            (metrics, {"testsFailedCount": {"_value": "1"}}),
            (issues, {"testFailureSummaries": {"_values": [{}]}}),
            (issues, {"errorSummaries": {"_values": [issue, issue]}}),
            (issue, {"message": {"_value": "An app assertion failed"}}),
            (issue, {"message": {"_value": message.replace("27.2", "27.0")}}),
            (issue, {"message": {"_value": message.replace("27.2", "27.1")}}),
        ):
            with self.subTest(change=change), patch.dict(obj, change):
                self.assertFalse(selector.destination_failure(record))

    def test_job_visibility_lag_does_not_dispatch_twice(self):
        # Placeholder rows are normal immediately after a dispatch.
        for jobs in ([], [None]):
            with self.subTest(jobs=jobs), patch.dict(self.data[JOBS], {"jobs": jobs}):
                self.assertEqual(self.evaluate(), "route=hosted\n")
                self.assertEqual(self.seconds, 20)
                self.assertEqual(self.requests.count(DISPATCH), 1)
                self.assertEqual(self.requests.count(CANCEL), 1)

    def test_errors_and_absent_settings_never_send_candidate_to_self_hosted(self):
        for name in (
            "GH_TOKEN",
            "IOS_SIMULATOR_RUNNER_ID",
            "IOS_SIMULATOR_TEAM_IDS",
            "IOS_SIMULATOR_WORKFLOW_BLOB",
            "IOS_SIMULATOR_MAIN_SHA",
        ):
            with self.subTest(name=name), patch.dict(self.env, {name: ""}):
                self.assertEqual(self.evaluate(), "route=hosted\n")
        for response in [
            301,
            403,
            404,
            429,
            503,
            {},
            {"workflow_run_id": "abc"},
            TimeoutError("read-ci"),
        ]:
            with (
                self.subTest(response=response),
                patch.dict(self.data, {DISPATCH: response}),
            ):
                self.assertEqual(self.evaluate(), "route=hosted\n")

                self.assertEqual(self.requests.count(DISPATCH), 1)

    def test_alternate_queue_base_and_other_events_never_dispatch(self):
        for data, changes in [
            (self.env, {"GITHUB_EVENT_NAME": "pull_request"}),
            (self.group, {"base_ref": "refs/heads/other"}),
        ]:
            with self.subTest(changes=changes), patch.dict(data, changes):
                self.assertEqual(self.evaluate(), "route=hosted\n")
                self.assertNotIn(DISPATCH, self.requests)

    def test_both_layers_reject_untrusted_queue_entries(self):
        for data, changes in [
            (self.env, {"GITHUB_REPOSITORY": "fork/okou"}),
            (self.env, {"GITHUB_RUN_ATTEMPT": "2"}),
            (self.group, {"head_sha": "0" * 40}),
            (self.group, {"head_ref": "refs/heads/main"}),
            (self.pr, {"head": {"repo": {"full_name": "someone/fork"}}}),
            (self.commit, {"parents": [{"sha": "0" * 40}]}),
            (self.commit, {"files": [{"filename": "ios/scripts/ci-test.sh"}]}),
            (
                self.commit,
                {
                    "files": [
                        {
                            "filename": "other",
                            "previous_filename": ".github/workflows/ios.yml",
                        }
                    ]
                },
            ),
            (self.commit, {"files": self.commit["files"] * 100}),
        ]:
            with self.subTest(changes=changes), patch.dict(data, changes):
                self.assertEqual(self.evaluate(), "route=hosted\n")
                with self.assertRaises(SystemExit):
                    self.evaluate(guard=True)

    def test_hosted_selector_requires_current_write_access_for_the_author(self):
        for changes in [{"permission": "read"}, {"user": {"id": 99}}]:
            with (
                self.subTest(changes=changes),
                patch.dict(self.data["collaborators/author/permission"], changes),
            ):
                self.assertEqual(self.evaluate(), "route=hosted\n")
                self.assertNotIn(DISPATCH, self.requests)


class HookTests(unittest.TestCase):
    def invoke(self, **changes):
        # Run the installed Bash policy with a fixture identity. Intercept its
        # final exec so no runner, Mac login, network access or checkout is needed.
        hook = SCRIPT.parents[2] / "ops/ios-simulator-runner/job-started.sh"
        env = {
            "HOME": "/Users/fixture",
            "RUNNER_NAME": "sea-mini-1",
            "GITHUB_REPOSITORY_ID": "1096175506",
            "GITHUB_REPOSITORY": REPO,
            "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_ACTOR_ID": "41898282",
            "GITHUB_JOB": "build-test-mini",
            "GITHUB_RUN_ATTEMPT": "1",
            "GITHUB_SHA": HEAD,
            "GITHUB_REF": "refs/heads/main",
            "GITHUB_WORKFLOW_REF": f"{REPO}/.github/workflows/ios-simulator.yml@refs/heads/main",
            "GITHUB_WORKFLOW_SHA": HEAD,
            "FIXTURE_UID": "501",
        }
        fixture = r"""
        id() {
            case "$1" in
                -u) echo "$FIXTURE_UID" ;;
                -un) echo fixture ;;
                *) exit 9 ;;
            esac
        }
        exec() { printf '%s\n' "$@"; }
        source "$1"
        """
        return subprocess.run(
            ["bash", "-c", fixture, "fixture", str(hook)],
            env=env | changes,
            text=True,
            capture_output=True,
            check=False,
        )

    def test_expected_job_only_reaches_installed_policy(self):
        result = self.invoke()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            result.stdout.splitlines(),
            [
                "/Users/fixture/.local/opt/okou-ios-ci/bin/python3",
                "-I",
                "/Users/fixture/actions-runner/hooks/ios-reviewed/select-simulator-runner.py",
                "--guard",
            ],
        )

    def test_rejects_other_jobs_before_checkout(self):
        for change in (
            {"GITHUB_EVENT_NAME": "pull_request"},
            {"GITHUB_EVENT_NAME": "pull_request_target"},
            {"GITHUB_EVENT_NAME": "merge_group"},
            {"GITHUB_ACTOR_ID": "25"},
            {"GITHUB_REF": "refs/heads/topic"},
            {"GITHUB_EVENT_NAME": "push"},
            {"GITHUB_JOB": "build-archive"},
            {"GITHUB_REPOSITORY_ID": "0"},
            {"GITHUB_REPOSITORY": "other/okou"},
            {"GITHUB_RUN_ATTEMPT": "2"},
            {"GITHUB_WORKFLOW_REF": f"{REPO}/.github/workflows/other.yml@{REF}"},
            {"GITHUB_WORKFLOW_SHA": BASE},
            {"RUNNER_NAME": "other"},
            {"FIXTURE_UID": "0"},
            {"HOME": "/Users/other"},
        ):
            with self.subTest(change=change):
                result = self.invoke(**change)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(result.stdout, "")


class WorkflowTests(unittest.TestCase):
    def jobs(self, name):
        path = SCRIPT.parents[2] / ".github/workflows" / name
        return json.loads(
            subprocess.check_output(["yq", "-o=json", ".jobs", str(path)])
        )

    def test_release_validation_precedes_the_main_archive_and_signing(self):
        parent = self.jobs("ios.yml")
        for name in ("build-archive", "publish-archive"):
            self.assertNotIn(name, parent)
            self.assertNotIn(name, parent["ci-gate-ios"]["needs"])
        self.assertNotIn("publish-tests", parent)
        gate = parent["ci-gate-ios"]
        for job in (
            "build-native-mini",
            "build-test-mini",
            "swiftlint",
            "build-test",
            "test-packages",
        ):
            self.assertIn(job, gate["needs"])
        for job in ("swiftlint", "test-packages", "prepare-package-sources"):
            self.assertIn("needs.detect.outputs.reused-tests == ''", parent[job]["if"])
        self.assertIn(
            "needs.prepare-package-sources.result == 'success'",
            parent["build-test"]["if"],
        )
        self.assertIn("resolve-tests --base", parent["detect"]["steps"][-1]["run"])
        self.assertNotIn("secrets.", json.dumps(parent["detect"]))
        selection, upload = gate["steps"][-2:]
        self.assertEqual(selection["if"], "needs.detect.outputs.release == 'true'")
        self.assertIn("release-receipt", selection["run"])
        self.assertEqual(
            selection["env"]["IOS_REUSED_TESTS"],
            "${{ needs.detect.outputs.reused-tests }}",
        )
        for job in ("swiftlint", "test-packages", "build-test"):
            self.assertIn(
                f"needs.{job}.outputs.producer-attempt", json.dumps(selection)
            )
        self.assertEqual(upload["name"], "Save release check selection")
        self.assertEqual(upload["if"], "steps.release.outcome == 'success'")
        self.assertFalse(upload["with"]["archive"])
        self.assertNotIn("R2_STATIC_SECRET_ACCESS_KEY", json.dumps(parent))
        release = self.jobs("release-please.yml")
        select = release["select-ios-archive"]
        self.assertEqual(select["needs"], "detect-release-commit")
        self.assertIn(
            "needs.detect-release-commit.outputs.release == 'true'", select["if"]
        )
        archive = release["build-archive"]
        self.assertEqual(archive["needs"], "select-ios-archive")
        self.assertEqual(archive["if"], "needs.select-ios-archive.outputs.target != ''")
        self.assertEqual(archive["permissions"], {"contents": "read"})
        self.assertEqual(
            archive["steps"][1]["with"]["ref"],
            "${{ needs.select-ios-archive.outputs.target }}",
        )
        self.assertFalse(archive["steps"][1]["with"]["persist-credentials"])
        self.assertNotIn("R2_STATIC", json.dumps(archive))
        publish_archive = release["publish-archive"]
        self.assertCountEqual(
            publish_archive["needs"],
            ["select-ios-archive", "build-archive", "release-please"],
        )
        self.assertIn(
            "needs.release-please.outputs.ios_release_created == 'true'",
            publish_archive["if"],
        )
        self.assertCountEqual(
            release["publish-ios-testflight"]["needs"],
            ["release-please", "publish-archive"],
        )
        self.assertNotIn("build-archive", release["builds-complete"]["needs"])
        self.assertNotIn("publish-archive", release["builds-complete"]["needs"])
        self.assertIn(
            "needs.publish-archive.result == 'success'",
            release["publish-ios-testflight"]["if"],
        )
        self.assertCountEqual(
            release["notify-ios-archive-failure"]["needs"],
            ["select-ios-archive", "build-archive"],
        )
        guard = publish_archive["steps"][0]["run"]
        for selected, built in (
            (HEAD, "success"),
            (BASE, "success"),
            ("", "skipped"),
            (HEAD, "failure"),
        ):
            result = subprocess.run(
                ["bash", "-euo", "pipefail", "-c", guard],
                env=os.environ
                | {"RELEASE_TARGET": HEAD, "SELECTED": selected, "BUILT": built},
                capture_output=True,
                check=False,
            )
            self.assertEqual(
                result.returncode == 0, selected == HEAD and built == "success"
            )

    def test_only_protected_main_controls_the_worker_and_plain_hosted_fallback(self):
        parent = self.jobs("ios.yml")
        controller = parent["select-simulator"]
        hosted = parent["build-test"]
        receiver = parent["build-test-mini"]
        worker = self.jobs(selector.WORKER)["build-test-mini"]
        self.assertEqual(hosted["runs-on"], "xcode-27")
        self.assertEqual(controller["runs-on"], "ubuntu-latest")
        self.assertEqual(
            controller["steps"][2]["with"]["name"], "${{ steps.offer.outputs.grant }}"
        )
        self.assertEqual(controller["steps"][0]["with"]["ref"], "refs/heads/main")
        self.assertIn("github.run_attempt == 1", controller["if"])
        self.assertEqual(
            controller["steps"][1]["env"]["IOS_SIMULATOR_MAIN_SHA"],
            "${{ steps.base.outcome == 'success' && steps.base.outputs.commit || '' }}",
        )
        self.assertEqual(
            controller["steps"][3]["env"]["IOS_SIMULATOR_MAIN_SHA"],
            "${{ steps.offer.outputs.worker_sha }}",
        )
        self.assertIn("needs.select-simulator.outputs.route == 'hosted'", hosted["if"])
        # A route check alone would implicitly require success() for skipped dependencies.
        self.assertEqual(
            " ".join(receiver["if"].split()),
            "!cancelled() && needs.select-simulator.result == 'success' && "
            "needs.select-simulator.outputs.route == 'mini'",
        )
        native = parent["select-native"]
        self.assertEqual(native["steps"], controller["steps"])
        self.assertIn("vars.IOS_MINI_NATIVE == 'true'", native["if"])
        self.assertIn("vars.IOS_MINI_NATIVE != 'true'", controller["if"])
        self.assertEqual(native["needs"], "detect")
        for name in (
            "swiftlint",
            "test-packages",
            "prepare-package-sources",
        ):
            self.assertIn("select-native", parent[name]["needs"])
            self.assertIn("needs.select-native.result == 'skipped'", parent[name]["if"])
            self.assertIn(
                "needs.select-native.outputs.route == 'hosted'", parent[name]["if"]
            )
        importer = parent["build-native-mini"]
        self.assertIn("needs.select-native.outputs.route == 'mini'", importer["if"])
        self.assertEqual(
            importer["steps"][1]["with"]["run-id"],
            "${{ needs.select-native.outputs.child }}",
        )
        self.assertIn("verify-mini", importer["steps"][2]["run"])
        self.assertNotIn("secrets.", json.dumps([native, importer]))
        for choice in (native, controller):
            self.assertIn("needs.detect.outputs.release == 'false'", choice["if"])
        self.assertIn("build-native-mini", parent["ci-gate-ios"]["needs"])
        self.assertIn("sea-mini-1", worker["runs-on"])
        self.assertIn("github.actor_id == '41898282'", worker["if"])
        self.assertIn("github.ref == 'refs/heads/main'", worker["if"])
        self.assertNotIn("secrets.", json.dumps([controller, worker, receiver]))
        self.assertIn("--wait", worker["steps"][0]["run"])
        self.assertEqual(worker["steps"][1]["name"], selector.DEVICE_STEP)
        checkout = worker["steps"][2]
        self.assertFalse(checkout["with"]["persist-credentials"])
        self.assertEqual(checkout["with"]["ref"], "${{ inputs.commit }}")

        def named(job, name):
            (step,) = [s for s in job["steps"] if s.get("name") == name]
            return step

        fmt = "Check Swift formatting and property lists"
        self.assertEqual(named(hosted, fmt), named(worker, fmt))
        self.assertIn(
            "bash ios/scripts/ci-test.sh run", named(hosted, selector.TEST_STEP)["run"]
        )
        tests = named(worker, selector.TEST_STEP)
        self.assertIn("bash ios/scripts/ci-test.sh run", tests["run"])
        self.assertIn('exit "$status"', tests["run"])
        self.assertIn("ios/scripts/ci-native.py", tests["run"])
        self.assertEqual(named(worker, selector.NATIVE_STEP)["if"], "inputs.native")
        self.assertNotIn("continue-on-error", tests)
        proof = named(worker, selector.DESTINATION_STEP)
        self.assertIn("steps.tests.outputs.exit_code == '70'", proof["if"])
        self.assertIn("xcresulttool get object", proof["run"])
        self.assertIn("--destination-failure", proof["run"])
        stop = named(worker, selector.STOP_STEP)
        self.assertIn("--shutdown", stop["run"])
        self.assertIn("always()", stop["if"])
        self.assertEqual(stop["timeout-minutes"], 2)
        self.assertEqual(stop["env"]["DEVICE"], "${{ steps.device.outputs.id }}")
        self.assertIn(
            "actions/upload-artifact@",
            named(worker, "Transfer simulator inputs and evidence")["uses"],
        )
        self.assertEqual(
            receiver["steps"][0]["with"]["run-id"],
            "${{ needs.select-simulator.outputs.child }}",
        )


if __name__ == "__main__":
    unittest.main()
