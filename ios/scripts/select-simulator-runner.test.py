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

SCRIPT = Path(__file__).with_name("select-simulator-runner.py")
spec = importlib.util.spec_from_file_location("select_simulator", SCRIPT)
selector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(selector)

REPO = "okou-ai/okou"
BASE, HEAD = "a" * 40, "b" * 40
REF = f"refs/heads/gh-readonly-queue/main/pr-33-{BASE}"
INVENTORY = "actions/runners?per_page=100"
RUNS = "actions/workflows/ios.yml/runs?event=merge_group&status=in_progress&per_page=10"


class SelectionTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.event_file = Path(temp.name) / "event.json"
        self.output = Path(temp.name) / "output"
        self.env = {
            "GITHUB_REPOSITORY": REPO,
            "GITHUB_EVENT_NAME": "merge_group",
            "GITHUB_SHA": HEAD,
            "GITHUB_REF": REF,
            "GITHUB_RUN_ID": "75",
            "GITHUB_RUN_ATTEMPT": "1",
            "GITHUB_EVENT_PATH": str(self.event_file),
            "GITHUB_OUTPUT": str(self.output),
            "GH_TOKEN": "read-ci",
            "IOS_SIMULATOR_RUNNER_ID": "40",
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
            "user": {"login": "reviewer", "id": 24},
            "base": {"ref": "main", "repo": {"full_name": REPO}},
            "head": {"repo": {"full_name": REPO}},
        }
        self.commit = {
            "sha": HEAD,
            "parents": [{"sha": BASE}],
            "files": [{"filename": "ios/App.swift"}],
        }
        self.runner = {
            "id": 40,
            "name": "sea-mini-1-ios",
            "os": "macOS",
            "status": "online",
            "busy": False,
            "labels": [{"name": "okou-ios-simulator-sea-mini-1"}],
        }
        self.data = {
            "pulls/33": self.pr,
            "collaborators/reviewer/permission": {
                "permission": "write",
                "user": {"id": 24},
            },
            f"commits/{HEAD}?per_page=100": self.commit,
            RUNS: {"total_count": 1, "workflow_runs": [{"id": 75}]},
            INVENTORY: {"total_count": 1, "runners": [self.runner]},
        }

    def evaluate(self, *, guard=False):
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
            patch.object(sys, "argv", [str(SCRIPT)] + (["--guard"] if guard else [])),
            patch.object(selector.http.client, "HTTPSConnection") as connect,
            redirect_stdout(io.StringIO()) as logs,
        ):
            connection = connect.return_value

            def reply():
                method, path = connection.request.call_args.args
                self.assertEqual(method, "GET")
                self.assertTrue(path.startswith(f"/repos/{REPO}/"))
                key = path.removeprefix(f"/repos/{REPO}/")
                self.assertIn(key, self.data)
                headers = connection.request.call_args.kwargs["headers"]
                if guard:
                    self.assertNotIn("Authorization", headers)
                    self.assertTrue(key.startswith(("commits/", "pulls/")))
                else:
                    expected = "read-inventory" if key == INVENTORY else "read-ci"
                    self.assertEqual(headers["Authorization"], f"Bearer {expected}")
                value = self.data[key]
                if isinstance(value, Exception):
                    raise value
                result = io.BytesIO(json.dumps(value).encode())
                result.status = value if isinstance(value, int) else 200
                return result

            connection.getresponse.side_effect = reply
            selector.main()
            self.assertNotIn("read-inventory", logs.getvalue())
            self.assertNotIn("read-ci", logs.getvalue())
        return self.output.read_text()

    def test_clean_idle_first_attempt_and_local_guard(self):
        self.assertEqual(self.evaluate(), "mini=true\n")
        self.assertEqual(self.evaluate(guard=True), "")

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
            {"id": 21},
            {"name": "sea-mini-1"},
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

    def test_errors_and_absent_settings_never_send_candidate_to_self_hosted(self):
        for name in (
            "GH_TOKEN",
            "IOS_SIMULATOR_RUNNER_ID",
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

    def test_hosted_selector_requires_write_access_for_the_actual_pr_author(self):
        for changes in [{"permission": "read"}, {"user": {"id": 99}}]:
            with patch.dict(self.data["collaborators/reviewer/permission"], changes):
                self.assertEqual(self.evaluate(), "mini=false\n")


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
