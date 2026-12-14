#!/usr/bin/env python3
"""Exercise native cache identity and main-only warm routing without cache writes."""

import ast
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from itertools import product
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def yaml(path):
    return json.loads(subprocess.check_output(["yq", "-o=json", ".", str(path)]))


def writer_steps(workflow, job_name):
    steps = workflow["jobs"][job_name]["steps"]
    if job_name == "warm-archive":
        writer = next(s["uses"] for s in steps if s.get("uses", "").startswith("./"))
        return yaml(ROOT / writer / "action.yml")["runs"]["steps"]
    return steps


def compare_literals(expression):
    expression = expression.replace("&&", " and ").replace("||", " or ")
    comparison = ast.parse(expression, mode="eval").body
    if isinstance(comparison, ast.BoolOp):
        values = [compare_literals(ast.unparse(value)) for value in comparison.values]
        if isinstance(comparison.op, ast.And):
            return all(values)
        if isinstance(comparison.op, ast.Or):
            return any(values)
        raise ValueError("Unsupported cache-routing boolean operator")
    if not isinstance(comparison, ast.Compare) or len(comparison.ops) != 1:
        raise ValueError("Expected one literal cache-routing comparison")
    left = ast.literal_eval(comparison.left)
    right = ast.literal_eval(comparison.comparators[0])
    if isinstance(comparison.ops[0], ast.Eq):
        return left == right
    if isinstance(comparison.ops[0], ast.NotEq):
        return left != right
    raise ValueError("Unsupported cache-routing comparison")


class BuildCacheTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root / "repo"
        scripts = self.repo / "ios/scripts"
        scripts.mkdir(parents=True)
        shutil.copy2(ROOT / "ios/scripts/archive-promotion.py", scripts)
        self.resolved = (
            self.repo
            / "ios/Okou.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
        )
        self.resolved.parent.mkdir(parents=True)
        self.resolved.write_text('{"pins": []}\n')
        (self.repo / "ios/version.txt").write_text("0.1.0\n")
        config = self.repo / "ios/Config/Shared.xcconfig"
        config.parent.mkdir()
        config.write_text("MARKETING_VERSION = 0.1.0 // x-release-please-version\n")
        self.git("init", "-q")
        self.git("config", "user.name", "Cache Test")
        self.git("config", "user.email", "cache@example.invalid")
        self.commit()
        mock = self.root / "bin"
        mock.mkdir()
        for name in ("xcodebuild", "xcrun"):
            executable = mock / name
            executable.write_text(
                "#!/bin/sh\n"
                'if [ "${0##*/}" = xcodebuild ]; then\n'
                '  printf "Xcode 27.1\\nBuild version %s\\n" "${TEST_XCODE:-27A9275}"\n'
                "else\n"
                '  printf "%s-%s\\n" "$2" "${TEST_SDK:-SDK-build}"\n'
                "fi\n"
            )
            executable.chmod(0o755)
        self.env = os.environ | {
            "PATH": f"{mock}:{os.environ['PATH']}",
            "RUNNER_TEMP": str(self.root),
            "GITHUB_OUTPUT": str(self.root / "outputs"),
            "IOS_TEST_DESTINATION": "platform=iOS Simulator,name=iPhone 18 Pro,OS=27.0",
            "IOS_CACHE_TARGET": "simulator",
        }
        self.action = yaml(ROOT / ".github/actions/setup-ios-build-cache/action.yml")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repo, text=True).strip()

    def commit(self):
        self.git("add", ".")
        self.git("commit", "-qm", "fixture inputs")

    def identity(self):
        output = Path(self.env["GITHUB_OUTPUT"])
        output.write_text("")
        script = next(
            step["run"]
            for step in self.action["runs"]["steps"]
            if step.get("id") == "identity"
        )
        subprocess.run(
            ["bash", "-euo", "pipefail", "-c", script],
            cwd=self.repo,
            env=self.env,
            check=True,
        )
        return dict(line.split("=", 1) for line in output.read_text().splitlines())

    def test_cache_identity_tracks_sources_lock_and_actual_toolchain(self):
        initial = self.identity()
        (self.repo / "unrelated.txt").write_text("outside native inputs\n")
        self.commit()
        self.assertEqual(initial, self.identity())
        (self.repo / "ios/App.swift").write_text("let value = 1\n")
        self.commit()
        changed = self.identity()
        self.assertEqual(initial["dependencies-key"], changed["dependencies-key"])
        self.assertNotEqual(initial["compilation-key"], changed["compilation-key"])
        self.assertEqual(initial["compilation-prefix"], changed["compilation-prefix"])
        self.resolved.write_text('{"pins": ["changed revision"]}\n')
        self.commit()
        locked = self.identity()
        self.assertNotEqual(changed["dependencies-key"], locked["dependencies-key"])
        self.assertNotEqual(changed["compilation-key"], locked["compilation-key"])
        for key, value in (
            ("TEST_XCODE", "different-Xcode-build"),
            ("TEST_SDK", "different-SDK-build"),
            ("IOS_TEST_DESTINATION", "platform=iOS Simulator,name=iPad,OS=27.0"),
        ):
            with self.subTest(input=key):
                self.env[key] = value
                changed_toolchain = self.identity()
                self.assertNotEqual(
                    locked["dependencies-key"], changed_toolchain["dependencies-key"]
                )
                self.assertNotEqual(
                    locked["compilation-prefix"],
                    changed_toolchain["compilation-prefix"],
                )
                del self.env[key]

    def test_release_and_simulator_cache_namespaces_and_paths_are_isolated(self):
        simulator = self.identity()
        self.env["IOS_CACHE_TARGET"] = "archive"
        archive = self.identity()
        for key in ("dependencies-key", "compilation-key", "compilation-prefix"):
            self.assertNotEqual(simulator[key], archive[key])
        for key in ("dependencies-path", "compilation-path"):
            self.assertTrue(
                Path(archive[key]).is_relative_to(self.root / "okou-ios-promotion")
            )
            self.assertNotEqual(simulator[key], archive[key])
        self.assertEqual(simulator["toolchain-file"], archive["toolchain-file"])

    def test_staging_reuses_only_compiler_inputs_in_its_own_namespace(self):
        simulator = self.identity()
        self.env["IOS_CACHE_TARGET"] = "archive"
        archive = self.identity()
        self.env["IOS_CACHE_TARGET"] = "staging"
        seed = self.identity()
        for other in (simulator, archive):
            self.assertFalse(
                seed["compilation-key"].startswith(other["compilation-prefix"])
            )
        self.assertNotIn("dependencies-key", seed)
        self.assertEqual(seed["compilation-path"], archive["compilation-path"])
        for directory in (
            "OkouTests",
            "Packages/ChatData/Tests/DataTests",
            "Packages/ChatData/Sources/ChatDataTestSupport",
        ):
            tests = self.repo / "ios" / directory
            tests.mkdir(parents=True)
            (tests / "Test.swift").write_text("let value = 1")
        self.commit()
        self.assertEqual(self.identity()["compilation-key"], seed["compilation-key"])
        app = self.repo / "ios/Okou"
        app.mkdir()
        (app / "Source.swift").write_text("let value = 1")
        self.commit()
        changed = self.identity()
        self.assertNotEqual(changed["compilation-key"], seed["compilation-key"])
        self.assertEqual(changed["compilation-prefix"], seed["compilation-prefix"])
        self.resolved.write_text('{"pins": [{}]}')
        self.assertNotEqual(
            self.identity()["compilation-key"], changed["compilation-key"]
        )

    def test_previously_captured_job_toolchain_avoids_another_native_probe(self):
        initial = self.identity()
        self.env["IOS_CACHE_TOOLCHAIN_FILE"] = initial["toolchain-file"]
        mock = Path(self.env["PATH"].split(os.pathsep)[0])
        (mock / "xcodebuild").unlink()
        (mock / "xcrun").unlink()
        self.assertEqual(self.identity(), initial)
        self.env["IOS_CACHE_TOOLCHAIN_FILE"] = str(self.root / "missing.json")
        with self.assertRaises(subprocess.CalledProcessError):
            self.identity()

    def test_release_cache_reuses_version_changes_but_tracks_compiler_inputs(self):
        self.env["IOS_CACHE_TARGET"] = "archive"
        before = self.identity()
        (self.repo / "ios/version.txt").write_text("0.1.1\n")
        config = self.repo / "ios/Config/Shared.xcconfig"
        config.write_text("MARKETING_VERSION = 0.1.1 // x-release-please-version\n")
        self.commit()
        self.assertEqual(before, self.identity())
        (self.repo / "ios/App.swift").write_text("let value = 1\n")
        self.commit()
        source = self.identity()
        self.assertNotEqual(before["compilation-key"], source["compilation-key"])
        self.assertEqual(before["dependencies-key"], source["dependencies-key"])
        config.write_text(config.read_text() + "SWIFT_OPTIMIZATION_LEVEL = -Osize\n")
        self.commit()
        self.assertNotEqual(
            source["compilation-key"], self.identity()["compilation-key"]
        )

    def test_only_selected_main_jobs_can_write_caches(self):
        workflow = yaml(ROOT / ".github/workflows/ios-build-cache.yml")
        source = yaml(ROOT / ".github/workflows/ios.yml")
        self.assertIn(source["name"], workflow["on"]["workflow_run"]["workflows"])
        self.assertEqual(
            source["jobs"]["build-test"].get("name", "build-test"), "build-test"
        )
        for role, job in workflow["jobs"].items():
            for ref in (
                "refs/heads/main",
                "refs/pull/1/merge",
                "refs/heads/gh-readonly-queue/main/pr-1",
            ):
                for event in ("push", "workflow_dispatch", "workflow_run"):
                    for simulator, archive in product(("true", "false", ""), repeat=2):
                        condition = (
                            job["if"]
                            .replace("github.ref", repr(ref))
                            .replace("github.event_name", repr(event))
                            .replace("needs.detect.outputs.simulator", repr(simulator))
                            .replace("needs.detect.outputs.archive", repr(archive))
                        )
                        selected = {
                            "detect": True,
                            "dispatch": "true" in (simulator, archive)
                            and event == "workflow_run",
                            "warm": simulator == "true" and event != "workflow_run",
                            "warm-archive": archive == "true"
                            and event != "workflow_run",
                        }
                        self.assertEqual(
                            compare_literals(condition),
                            ref == "refs/heads/main" and selected[role],
                        )
        for role in ("warm", "warm-archive"):
            warm = workflow["jobs"][role]
            self.assertFalse(warm["concurrency"]["cancel-in-progress"])
            checkout = next(
                step
                for step in warm["steps"]
                if step.get("uses", "").startswith("actions/checkout@")
            )
            self.assertEqual(checkout["with"]["ref"], "${{ github.sha }}")
            self.assertFalse(checkout["with"]["persist-credentials"])

    def test_exact_hits_skip_only_the_work_already_cached(self):
        workflow = yaml(ROOT / ".github/workflows/ios-build-cache.yml")
        for job_name in ("warm", "warm-archive"):
            steps = {
                step["id"]: step
                for step in writer_steps(workflow, job_name)
                if "if" in step
            }
            for dependencies, compilation, staging in product(
                ("true", "false", ""), repeat=3
            ):
                prepare = dependencies != "true" or compilation != "true"
                needed = {
                    "compile-staging": staging != "true",
                    "save-staging": staging != "true",
                    "verify-staging": staging != "true",
                    "limit-compilation": compilation != "true",
                    "prepare": prepare,
                    "save-dependencies": dependencies != "true",
                    "verify-dependencies": dependencies != "true",
                    "compile": compilation != "true",
                    "save-compilation": compilation != "true",
                    "verify-compilation": compilation != "true",
                    "confirm": True,
                }
                for role, step in steps.items():
                    condition = (
                        step["if"]
                        .replace("inputs.build-log", "''")
                        .replace("!cancelled()", "True == True")
                        .replace("steps.prepare.outcome", "'success'")
                        .replace("steps.compile.outcome", "'success'")
                        .replace(
                            "steps.staging-cache.outputs.compilation-hit", repr(staging)
                        )
                        .replace(
                            "steps.cache.outputs.dependencies-hit",
                            repr(dependencies),
                        )
                        .replace(
                            "steps.cache.outputs.compilation-hit", repr(compilation)
                        )
                    )
                    self.assertEqual(compare_literals(condition), needed[role])

    def test_release_publication_failure_does_not_discard_valid_compilations(self):
        workflow = yaml(ROOT / ".github/workflows/ios-build-cache.yml")
        steps = {s["id"]: s for s in writer_steps(workflow, "warm-archive")}
        self.assertLess(
            list(steps).index("save-dependencies"), list(steps).index("compile")
        )
        self.assertFalse(steps["verify-dependencies"].get("continue-on-error", False))
        for role in ("compile", "save-compilation", "verify-compilation"):
            # Without a status check, Actions implicitly requires all prior steps
            # (including dependency publication) to have succeeded.
            condition = steps[role]["if"]
            self.assertIn("!cancelled()", condition)
            for prior in ("failure", "skipped", "success"):
                ready = (
                    condition.replace("!cancelled()", "True == True")
                    .replace("steps.prepare.outcome", repr(prior))
                    .replace("steps.compile.outcome", repr(prior))
                    .replace("steps.cache.outputs.compilation-hit", "''")
                    .replace("inputs.build-log", "''")
                )
                self.assertEqual(compare_literals(ready), prior == "success", role)

    def test_release_phases_preserve_the_original_lock_and_propagate_build_errors(self):
        work = self.root / "archive"
        xcodebuild = self.root / "bin/xcodebuild"
        xcodebuild.write_text(
            """#!/bin/bash
set -eu
case "${!#}" in
  -version) echo 'Xcode 27.1' ;;
  -resolvePackageDependencies)
    if [[ "$MUTATE" == true ]]; then
      echo 'changed by resolver' >> "$LOCK"
    fi
    ;;
  archive) exit 73 ;;
  *) exit 2 ;;
esac
"""
        )

        def build(*args, mutate="false"):
            return subprocess.run(
                ["bash", ROOT / "ios/scripts/build-archive.sh", *args],
                cwd=self.repo,
                env=self.env | {
                    "IOS_ARCHIVE_DIR": str(work),
                    "LOCK": str(self.resolved),
                    "MUTATE": mutate,
                },
                capture_output=True,
            ).returncode

        self.assertEqual(build("prepare", mutate="true"), 1)
        self.git("restore", ".")
        self.assertEqual(build("prepare"), 0)
        self.assertEqual(build("compile"), 73)
        self.resolved.write_text("changed after preparation\n")
        self.assertEqual(build("compile"), 1)
        self.assertEqual(build(), 73)

    def test_cache_lookups_skip_downloads_not_needed_by_the_selected_build(self):
        inputs = self.action["inputs"]
        self.assertEqual(inputs["skip-restore-on-hit"]["default"], "false")
        steps = {
            step["id"]: step for step in self.action["runs"]["steps"] if "id" in step
        }
        for role in ("dependencies", "compilation"):
            lookup = steps[f"lookup-{role}"]
            self.assertTrue(lookup["with"]["lookup-only"])
            self.assertNotIn("restore-keys", lookup["with"])
        options = ("true", "false")
        hits = ("true", "false", "")
        for target, skip, compiler, deps, compiled in product(
            ("simulator", "archive", "staging"), options, options, hits, hits
        ):
            want_sources = target != "staging"
            want_compiler = compiler == "true"
            prepare = want_sources and deps != "true"
            build = want_compiler and compiled != "true"
            values = {
                "inputs.target": target,
                "inputs.skip-restore-on-hit": skip,
                "inputs.restore-compilation": compiler,
                "steps.lookup-dependencies.outputs.cache-hit": deps,
                "steps.lookup-compilation.outputs.cache-hit": compiled,
            }
            for role, wanted in (
                ("dependencies", want_sources),
                ("compilation", want_compiler),
            ):
                condition = steps[role]["if"]
                for name, value in values.items():
                    condition = condition.replace(name, repr(value))
                restore = skip != "true" or build or (
                    prepare and (role == "dependencies" or target == "simulator")
                )
                self.assertEqual(compare_literals(condition), wanted and restore)

    def test_producer_and_restore_paths_and_keys_match(self):
        workflow = yaml(ROOT / ".github/workflows/ios-build-cache.yml")
        restores = {
            step["id"]: step
            for step in self.action["runs"]["steps"]
            if step.get("id") in ("dependencies", "compilation")
        }
        for job_name in ("warm", "warm-archive"):
            steps = writer_steps(workflow, job_name)
            roles = (
                ("dependencies", "compilation", "staging")
                if job_name == "warm"
                else ("dependencies", "compilation")
            )
            for role in roles:
                source = "staging-cache" if role == "staging" else "cache"
                restore = restores["compilation" if role == "staging" else role]
                save = next(
                    step
                    for step in steps
                    if step.get("id") == f"save-{role}"
                )
                self.assertEqual(
                    save["with"]["path"].replace(
                        f"steps.{source}.outputs.", "steps.identity.outputs."
                    ),
                    restore["with"]["path"],
                )
                self.assertEqual(
                    save["with"]["key"].replace(
                        f"steps.{source}.outputs.", "steps.identity.outputs."
                    ),
                    restore["with"]["key"],
                )
                verify = next(
                    step
                    for step in steps
                    if step.get("id") == f"verify-{role}"
                )
                self.assertEqual(verify["with"]["path"], save["with"]["path"])
                self.assertEqual(verify["with"]["key"], save["with"]["key"])
                self.assertTrue(verify["with"]["lookup-only"])
                self.assertTrue(verify["with"]["fail-on-cache-miss"])
                self.assertNotIn("restore-keys", verify["with"])

    def test_completion_dispatches_only_main_and_preserves_api_failure(self):
        workflow = yaml(ROOT / ".github/workflows/ios-build-cache.yml")
        dispatch = workflow["jobs"]["dispatch"]
        self.assertEqual(dispatch["permissions"], {"actions": "write"})
        request = self.root / "dispatch-request.json"
        gh = self.root / "bin/gh"
        gh.write_text(
            "#!/usr/bin/env python3\n"
            "import json, os, sys\n"
            "from pathlib import Path\n"
            "Path(os.environ['TEST_REQUEST']).write_text(json.dumps(sys.argv[1:]))\n"
            "sys.exit(int(os.environ['TEST_API_STATUS']))\n"
        )
        gh.chmod(0o755)
        for status in (0, 1):
            result = subprocess.run(
                ["bash", "-euo", "pipefail", "-c", dispatch["steps"][0]["run"]],
                cwd=self.repo,
                env=self.env
                | {
                    "GITHUB_REPOSITORY": "okou-ai/okou",
                    "SIMULATOR": "false",
                    "ARCHIVE": "true",
                    "TEST_REQUEST": str(request),
                    "TEST_API_STATUS": str(status),
                },
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(result.returncode, status, result.stderr)
            self.assertEqual(
                json.loads(request.read_text()),
                [
                    "api",
                    "--method",
                    "POST",
                    "repos/okou-ai/okou/actions/workflows/ios-build-cache.yml/dispatches",
                    "-f",
                    "ref=main",
                    "-f",
                    "inputs[simulator]=false",
                    "-f",
                    "inputs[archive]=true",
                ],
            )

    def warm_decision(
        self,
        event,
        jobs,
        source="okou-ai/okou",
        api_status=0,
        source_event="pull_request",
        simulator="true",
        archive="true",
    ):
        workflow = yaml(ROOT / ".github/workflows/ios-build-cache.yml")
        script = workflow["jobs"]["detect"]["steps"][0]["run"]
        response = self.root / "jobs.json"
        response.write_text(json.dumps({"jobs": jobs}))
        request = self.root / "request"
        output = Path(self.env["GITHUB_OUTPUT"])
        request.unlink(missing_ok=True)
        output.write_text("")
        gh = self.root / "bin/gh"
        gh.write_text(
            "#!/usr/bin/env python3\n"
            "import json, os, sys\n"
            "from pathlib import Path\n"
            "Path(os.environ['TEST_REQUEST']).write_text(json.dumps(sys.argv[1:]))\n"
            "if int(os.environ['TEST_API_STATUS']):\n"
            "    sys.exit(int(os.environ['TEST_API_STATUS']))\n"
            "print(Path(os.environ['TEST_RESPONSE']).read_text())\n"
        )
        gh.chmod(0o755)
        result = subprocess.run(
            ["bash", "-euo", "pipefail", "-c", script],
            cwd=self.repo,
            env=self.env
            | {
                "EVENT_NAME": event,
                "SOURCE_EVENT": source_event,
                "SIMULATOR": simulator,
                "ARCHIVE": archive,
                "SOURCE_REPOSITORY": source,
                "SOURCE_RUN_ID": "123",
                "GITHUB_REPOSITORY": "okou-ai/okou",
                "GH_TOKEN": "fixture",
                "TEST_REQUEST": str(request),
                "TEST_RESPONSE": str(response),
                "TEST_API_STATUS": str(api_status),
            },
            check=False,
            capture_output=True,
            text=True,
        )
        return result, output.read_text(), request.exists()

    def test_native_completion_heals_cache_but_skipped_jobs_and_forks_do_not(self):
        for outcome in ("success", "failure", "cancelled", "skipped"):
            with self.subTest(outcome=outcome):
                result, output, requested = self.warm_decision(
                    "workflow_run",
                    [
                        {
                            "name": "build-test",
                            "conclusion": outcome,
                            "runner_id": 1234,
                        }
                    ],
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(
                    output, f"simulator={str(outcome != 'skipped').lower()}\narchive=false\n"
                )
                self.assertTrue(requested)
        result, output, _ = self.warm_decision(
            "workflow_run", [{"name": "script-checks", "conclusion": "success"}]
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(output, "simulator=false\narchive=false\n")
        result, output, _ = self.warm_decision(
            "workflow_run",
            [
                {
                    "name": "build-test",
                    "conclusion": "cancelled",
                    "runner_id": None,
                }
            ],
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(output, "simulator=false\narchive=false\n")
        result, output, requested = self.warm_decision(
            "workflow_run",
            [{"name": "build-test", "conclusion": "success", "runner_id": 1234}],
            source="someone/fork",
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(output, "simulator=false\narchive=false\n")
        self.assertFalse(requested)

    def test_only_a_merge_queue_archive_without_a_usable_seed_requests_repair(self):
        workflow = yaml(ROOT / ".github/workflows/ios.yml")
        job = workflow["jobs"]["build-archive"]
        request = next(
            s for s in job["steps"] if s.get("name") == "Request Release cache refill"
        )
        for dependencies, compiler, source in product(
            ("true", ""), ("compatible-key", ""), ("merge_group", "pull_request")
        ):
            requested = compare_literals(
                request["if"]
                .replace("steps.cache.outputs.dependencies-hit", repr(dependencies))
                .replace("steps.cache.outputs.compilation-matched-key", repr(compiler))
            )
            marker = {
                "name": request["name"],
                "conclusion": "success" if requested else "skipped",
            }
            jobs = [
                {
                    "name": job.get("name", "build-archive"),
                    "runner_id": 1234,
                    "steps": [marker],
                }
            ]
            result, output, _ = self.warm_decision(
                "workflow_run", jobs, source_event=source
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            repair = source == "merge_group" and not (dependencies and compiler)
            self.assertEqual(output, f"simulator=false\narchive={str(repair).lower()}\n")

    def test_main_push_and_manual_dispatch_warm_without_reading_pr_jobs(self):
        for event in ("push", "workflow_dispatch"):
            result, output, requested = self.warm_decision(event, [])
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(output, "simulator=true\narchive=true\n")
            self.assertFalse(requested)
        result, output, requested = self.warm_decision(
            "workflow_dispatch", [], archive="false"
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(output, "simulator=true\narchive=false\n")
        self.assertFalse(requested)

    def test_failed_source_job_lookup_fails_instead_of_skipping_recovery(self):
        result, output, requested = self.warm_decision("workflow_run", [], api_status=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(output, "")
        self.assertTrue(requested)


if __name__ == "__main__":
    unittest.main()
