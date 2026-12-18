#!/usr/bin/env python3
"""Replay the hosted selection and installed guard against the GitHub HTTP boundary."""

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
INVENTORY = "actions/runners?per_page=100"
REVIEWS = "pulls/33/reviews?per_page=100"
FILES = "pulls/33/files?per_page=100"
CONFIG = f"contents/.github/workflows/ios.yml?ref={HEAD}"
RUNS = "actions/workflows/ios.yml/runs?event=merge_group&status=in_progress&per_page=10"


class SelectionTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.event_file = Path(temp.name) / "event.json"
        self.output = Path(temp.name) / "output"
        self.team = Path(temp.name) / "member-ids"
        self.pin = Path(temp.name) / "workflow-blob"
        self.team.write_text("24 25\n")
        self.pin.write_text(WORKFLOW + "\n")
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
            "IOS_SIMULATOR_RUNNER_ID": "21",
            "IOS_SIMULATOR_TEAM_IDS": "24 25",
            "IOS_SIMULATOR_WORKFLOW_BLOB": WORKFLOW,
            "IOS_SIMULATOR_RUNNER_READ_TOKEN": "read-inventory",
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
        self.runner = {
            "id": 21,
            "name": "sea-mini-1",
            "os": "macOS",
            "status": "online",
            "busy": False,
            "labels": [
                {"name": name}
                for name in ("self-hosted", "macOS", "ARM64", "sea-mini-1")
            ],
        }
        self.data = {
            "pulls/33": self.pr,
            REVIEWS: [],
            FILES: [self.item.copy()],
            CONFIG: {"sha": WORKFLOW},
            "collaborators/author/permission": {
                "permission": "write",
                "user": {"id": 24},
            },
            f"commits/{HEAD}?per_page=100": self.commit,
            RUNS: {"total_count": 1, "workflow_runs": [{"id": 75}]},
            INVENTORY: {"total_count": 1, "runners": [self.runner]},
        }

    def evaluate(self, *, guard=False, updated_pr=None):
        self.event_file.write_text(
            json.dumps(
                {
                    "action": "checks_requested",
                    "repository": {"full_name": REPO},
                    "merge_group": self.group,
                }
            )
        )
        self.output.write_text("")
        with (
            patch.dict(os.environ, self.env, clear=True),
            patch.object(
                selector, "__file__", str(self.event_file.parent / SCRIPT.name)
            ),
            patch.object(sys, "argv", [str(SCRIPT)] + (["--guard"] if guard else [])),
            patch.object(HTTPSHandler, "https_open") as send,
            redirect_stdout(io.StringIO()) as logs,
        ):
            self.requests = []

            def reply(request):
                self.assertEqual(request.get_method(), "GET")
                prefix = f"https://api.github.com/repos/{REPO}/"
                self.assertTrue(request.full_url.startswith(prefix))
                self.assertEqual(request.timeout, 4)
                key = request.full_url.removeprefix(prefix)
                self.assertIn(key, self.data)
                headers = dict(request.header_items())
                if guard:
                    self.assertNotIn("Authorization", headers)
                    self.assertTrue(key.startswith(("commits/", "pulls/", "contents/")))
                else:
                    expected = "read-inventory" if key == INVENTORY else "read-ci"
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
            self.assertNotIn("read-inventory", logs.getvalue())
            self.assertNotIn("read-ci", logs.getvalue())
        return self.output.read_text()

    def test_team_pr_without_reviews_uses_an_idle_mini(self):
        self.assertEqual(self.evaluate(), "mini=true\n")
        self.assertEqual(self.requests[-1], INVENTORY)
        self.assertEqual(self.evaluate(guard=True), "")

    def test_redirects_never_forward_a_token_or_allow_dispatch(self):
        for path in (REVIEWS, INVENTORY):
            with self.subTest(path=path), patch.dict(self.data, {path: 302}):
                self.assertEqual(self.evaluate(), "mini=false\n")
                self.assertEqual(self.requests[-1], path)
                if path == REVIEWS:
                    with self.assertRaises(OSError):
                        self.evaluate(guard=True)

    def assert_hosted_and_guard_rejected(self, **kwargs):
        self.assertEqual(self.evaluate(**kwargs), "mini=false\n")
        self.assertNotIn(INVENTORY, self.requests)
        with self.assertRaises(SystemExit):
            self.evaluate(guard=True, **kwargs)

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
        self.assertEqual(self.evaluate(), "mini=true\n")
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
                self.assertEqual(self.evaluate(), "mini=true\n")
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

    def test_review_api_outage_stays_hosted_and_stops_an_assigned_job(self):
        for key in (REVIEWS, FILES, CONFIG):
            with self.subTest(key=key), patch.dict(self.data, {key: 403}):
                self.assertEqual(self.evaluate(), "mini=false\n")
                self.assertNotIn(INVENTORY, self.requests)
                with self.assertRaises(OSError):
                    self.evaluate(guard=True)

    def test_busy_offline_or_unknown_state_preserves_hosted_validation(self):
        for status, busy in [
            ("online", True),
            ("offline", False),
            ("offline", True),
            ("unknown", False),
            ("online", None),
            ("online", "false"),
        ]:
            with self.subTest(status=status, busy=busy):
                self.runner.update(status=status, busy=busy)
                self.assertEqual(self.evaluate(), "mini=false\n")

    def test_wrong_runner_registration_or_ambiguous_label(self):
        for changes in (
            {"id": 99},
            {"name": "sea-mini-1-ios"},
            {"os": "Linux"},
            {"labels": []},
            {"labels": self.runner["labels"] + [{"name": "self-hosted"}]},
        ):
            with self.subTest(changes=changes), patch.dict(self.runner, changes):
                self.assertEqual(self.evaluate(), "mini=false\n")
        self.data[INVENTORY]["total_count"] = 2
        self.assertEqual(self.evaluate(), "mini=false\n")
        self.data[INVENTORY]["runners"].append(dict(self.runner, id=99))
        self.assertEqual(self.evaluate(), "mini=false\n")

    def test_same_label_on_a_replacement_registration_needs_review(self):
        self.env["IOS_SIMULATOR_RUNNER_ID"] = "92"
        self.runner["id"] = 92
        self.assertEqual(self.evaluate(), "mini=false\n")

    def test_errors_and_absent_settings_never_send_candidate_to_self_hosted(self):
        for name in (
            "GH_TOKEN",
            "IOS_SIMULATOR_RUNNER_ID",
            "IOS_SIMULATOR_TEAM_IDS",
            "IOS_SIMULATOR_WORKFLOW_BLOB",
            "IOS_SIMULATOR_RUNNER_READ_TOKEN",
        ):
            with self.subTest(name=name), patch.dict(self.env, {name: ""}):
                self.assertEqual(self.evaluate(), "mini=false\n")
        for response in [
            301,
            403,
            404,
            429,
            503,
            {},
            {"total_count": 1, "runners": [None]},
            TimeoutError("read-inventory"),
        ]:
            with (
                self.subTest(response=response),
                patch.dict(self.data, {INVENTORY: response}),
            ):
                self.assertEqual(self.evaluate(), "mini=false\n")

    def test_earlier_outstanding_dispatch_takes_precedence(self):
        self.data[RUNS]["workflow_runs"] = [{"id": 70}]
        queued = {"name": "build-test-mini", "conclusion": None}
        self.data["actions/runs/70/jobs?per_page=100"] = {
            "total_count": 1,
            "jobs": [queued],
        }
        self.assertEqual(self.evaluate(), "mini=false\n")
        queued["conclusion"] = "success"
        self.assertEqual(self.evaluate(), "mini=true\n")

    def test_both_layers_reject_untrusted_queue_entries(self):
        for data, changes in [
            (self.env, {"GITHUB_EVENT_NAME": "pull_request"}),
            (self.env, {"GITHUB_REPOSITORY": "fork/okou"}),
            (self.env, {"GITHUB_RUN_ATTEMPT": "2"}),
            (self.group, {"base_ref": "refs/heads/other"}),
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
                self.assertEqual(self.evaluate(), "mini=false\n")
                with self.assertRaises(SystemExit):
                    self.evaluate(guard=True)

    def test_hosted_selector_requires_current_write_access_for_the_author(self):
        for changes in [{"permission": "read"}, {"user": {"id": 99}}]:
            with (
                self.subTest(changes=changes),
                patch.dict(self.data["collaborators/author/permission"], changes),
            ):
                self.assertEqual(self.evaluate(), "mini=false\n")
                self.assertNotIn(INVENTORY, self.requests)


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
            "GITHUB_EVENT_NAME": "merge_group",
            "GITHUB_JOB": "build-test-mini",
            "GITHUB_RUN_ATTEMPT": "1",
            "GITHUB_SHA": HEAD,
            "GITHUB_REF": REF,
            "GITHUB_WORKFLOW_REF": f"{REPO}/.github/workflows/ios.yml@{REF}",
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
            {"GITHUB_EVENT_NAME": "workflow_dispatch"},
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
    def test_mini_has_the_same_test_step_without_storage_or_signing_credentials(self):
        path = SCRIPT.parents[2] / ".github/workflows/ios.yml"
        jobs = json.loads(
            subprocess.check_output(["yq", "-o=json", ".jobs", str(path)])
        )
        hosted, mini = jobs["build-test"], jobs["build-test-mini"]
        self.assertEqual(hosted["runs-on"], "xcode-27")
        self.assertIn(selector.LABEL, mini["runs-on"])
        self.assertEqual(jobs["select-simulator"]["runs-on"], "ubuntu-latest")
        self.assertEqual(
            jobs["select-simulator"]["steps"][0]["with"]["ref"],
            "${{ github.event.merge_group.base_sha }}",
        )
        self.assertNotIn("secrets.", json.dumps(mini))
        (checkout,) = [
            s
            for s in mini["steps"]
            if s.get("uses", "").startswith("actions/checkout@")
        ]
        self.assertFalse(checkout["with"]["persist-credentials"])

        def named(job, name):
            return [s for s in job["steps"] if s.get("name") == name]

        for name in (
            "Check Swift formatting and property lists",
            "Build app and run isolated simulator tests",
            "Transfer simulator inputs and evidence",
        ):
            self.assertEqual(len(named(hosted, name)), 1)
            self.assertEqual(named(mini, name), named(hosted, name))


if __name__ == "__main__":
    unittest.main()
