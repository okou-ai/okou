#!/usr/bin/env python3
"""Exercise android/scripts/ci-reuse.py with real Git repos and a mocked gh boundary."""

import hashlib
import importlib.util
import inspect
import io
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile
import unittest
import unittest.mock
import urllib.parse

SCRIPT = Path(__file__).with_name("ci-reuse.py")
CI_CHANGED_SCRIPT = Path(__file__).with_name("ci-changed.sh")
REPO_ROOT = SCRIPT.resolve().parents[2]
ANDROID_WORKFLOW = REPO_ROOT / ".github/workflows/android.yml"
ANDROID_NODE_WORKFLOW = REPO_ROOT / ".github/workflows/android-node.yml"


def parse_workflow_jobs(path: Path) -> dict[str, dict]:
    """Extract job topology (needs, uses, if, matrix flag, step names) without PyYAML."""
    jobs: dict[str, dict] = {}
    anchors: dict[str, str | None] = {}
    in_jobs = False
    current_job: dict | None = None
    section: str | None = None
    in_strategy = False
    current_anchor: str | None = None
    block_scalar_indent: int | None = None
    capture_job_if = False

    def unquote(raw: str) -> str:
        val = raw.strip()
        if len(val) >= 2 and val[0] == val[-1] and val[0] in ("'", '"'):
            return val[1:-1]
        return val

    for raw_line in path.read_text(encoding="utf-8").splitlines():
        stripped = raw_line.strip()
        indent = len(raw_line) - len(raw_line.lstrip(" "))

        if block_scalar_indent is not None:
            if stripped == "" or indent > block_scalar_indent:
                if capture_job_if and current_job is not None and stripped:
                    current_job["if"] = (
                        f"{current_job['if']} {stripped}" if current_job["if"] else stripped
                    )
                continue
            block_scalar_indent = None
            capture_job_if = False

        if not stripped or stripped.startswith("#"):
            continue

        if indent == 0:
            in_jobs = stripped == "jobs:"
            current_job = None
            section = None
            in_strategy = False
            current_anchor = None
            continue

        if not in_jobs:
            continue

        if indent == 2 and stripped.endswith(":"):
            job_id = stripped[:-1].strip()
            current_job = {"needs": [], "uses": None, "if": None, "has_matrix": False, "steps": []}
            jobs[job_id] = current_job
            section = None
            in_strategy = False
            current_anchor = None
            continue

        if current_job is None:
            continue

        if indent == 4:
            section = None
            in_strategy = False
            current_anchor = None
            key, sep, rest = stripped.partition(":")
            if not sep:
                continue
            val = rest.strip()
            if val in ("|", "|-", "|+", ">", ">-", ">+"):
                block_scalar_indent = indent
                if key == "if":
                    capture_job_if = True
                    current_job["if"] = ""
                continue
            if key == "uses":
                current_job["uses"] = unquote(val)
            elif key == "if":
                current_job["if"] = unquote(val)
            elif key == "strategy":
                in_strategy = True
            elif key == "steps":
                section = "steps"
            elif key == "needs":
                if not val:
                    section = "needs"
                elif val.startswith("[") and val.endswith("]"):
                    current_job["needs"] = [
                        unquote(item) for item in val[1:-1].split(",") if item.strip()
                    ]
                else:
                    current_job["needs"] = [unquote(val)]
            continue

        if in_strategy and indent == 6 and stripped.startswith("matrix:"):
            current_job["has_matrix"] = True
            continue

        if section == "needs" and indent >= 6:
            if stripped.startswith("[") and stripped.endswith("]"):
                current_job["needs"].extend(
                    unquote(item) for item in stripped[1:-1].split(",") if item.strip()
                )
            elif stripped.startswith("- "):
                current_job["needs"].append(unquote(stripped[2:]))
            continue

        if section == "steps":
            if indent == 6 and stripped.startswith("- "):
                current_anchor = None
                item = stripped[2:].strip()
                if item.startswith("*"):
                    alias_name = item[1:].split()[0]
                    step_name = anchors.get(alias_name)
                    if step_name:
                        current_job["steps"].append(step_name)
                    continue
                if item.startswith("&"):
                    anchor_parts = item[1:].split(None, 1)
                    current_anchor = anchor_parts[0]
                    anchors.setdefault(current_anchor, None)
                    item = anchor_parts[1].strip() if len(anchor_parts) > 1 else ""
                if item:
                    key, sep, rest = item.partition(":")
                    if sep:
                        val = rest.strip()
                        if val in ("|", "|-", "|+", ">", ">-", ">+"):
                            block_scalar_indent = indent + 2
                        elif key == "name" and val:
                            step_name = unquote(val)
                            current_job["steps"].append(step_name)
                            if current_anchor is not None:
                                anchors[current_anchor] = step_name
            elif indent == 8:
                key, sep, rest = stripped.partition(":")
                if sep:
                    val = rest.strip()
                    if val in ("|", "|-", "|+", ">", ">-", ">+"):
                        block_scalar_indent = indent
                    elif key == "name" and val:
                        step_name = unquote(val)
                        current_job["steps"].append(step_name)
                        if current_anchor is not None:
                            anchors[current_anchor] = step_name
            elif re.match(r"^[^:]+:\s*[|>][+-]?\s*$", stripped):
                block_scalar_indent = indent

    return jobs


def _load_ci_reuse():
    spec = importlib.util.spec_from_file_location("ci_reuse_mod", SCRIPT)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


CI_REUSE = _load_ci_reuse()


def fake_gh_response(state: dict, route: str) -> bytes:
    if state.get("fail_all"):
        raise RuntimeError("Command failed (gh): simulated GitHub API outage")
    if route.startswith("repos/okou-ai/okou/actions/artifacts?"):
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(route).query)
        wanted = query["name"][0]
        artifacts = [a for a in state.get("artifacts", []) if a.get("name") == wanted]
        return json.dumps({"total_count": len(artifacts), "artifacts": artifacts}).encode("utf-8")
    if route.startswith("repos/okou-ai/okou/actions/artifacts/") and route.endswith("/zip"):
        artifact_id = route.split("/actions/artifacts/")[1].split("/")[0]
        return state["artifact_bytes"][artifact_id].encode("utf-8")
    if "/actions/runs/" in route and "/jobs?" in route:
        parts = route.split("/actions/runs/")[1].split("/")
        key = f"{parts[0]}:{parts[2]}"
        jobs = state["jobs"][key]
        return json.dumps([{"total_count": len(jobs), "jobs": jobs}]).encode("utf-8")
    if "/actions/runs/" in route and "/attempts/" in route:
        parts = route.split("/actions/runs/")[1].split("/")
        key = f"{parts[0]}:{parts[2]}"
        return json.dumps(state["runs"][key]).encode("utf-8")
    if route.startswith("repos/okou-ai/okou/commits/"):
        sha = route.split("/commits/")[1].split("?")[0]
        commit = state.get("commits", {}).get(
            sha,
            {
                "sha": sha,
                "author": {"login": "seven332"},
                "committer": {"login": "seven332"},
                "commit": {
                    "author": {"name": "You Liang", "email": "liangyou@okou.ai"},
                    "committer": {"name": "You Liang", "email": "liangyou@okou.ai"},
                },
            },
        )
        return json.dumps(commit).encode("utf-8")
    if route.startswith("repos/okou-ai/okou/compare/"):
        pair = route.split("/compare/")[1].split("?")[0]
        result = state.get("compares", {}).get(pair, {"status": "diverged", "behind_by": 1})
        return json.dumps(result).encode("utf-8")
    raise RuntimeError(f"unexpected gh api route: {route}")

FAKE_GH = (
    "#!/usr/bin/env python3\n"
    "import json, os, sys, time, urllib.parse\n\n"
    + inspect.getsource(fake_gh_response)
    + """
assert sys.argv[1] == "api", sys.argv
with open(os.environ["FAKE_GH_STATE"], "r", encoding="utf-8") as fh:
    state = json.load(fh)
if state.get("sleep_seconds"):
    time.sleep(float(state["sleep_seconds"]))
try:
    sys.stdout.buffer.write(fake_gh_response(state, sys.argv[2]))
except Exception as exc:
    print(str(exc), file=sys.stderr)
    sys.exit(1)
"""
)


def parse_kv(stdout: str) -> dict[str, str]:
    result = {}
    for line in stdout.splitlines():
        key, value = line.split("=", 1)
        result[key] = value
    return result


def make_step(name: str, conclusion: str = "success", status: str = "completed") -> dict:
    return {"name": name, "status": status, "conclusion": conclusion}


def make_full_jobs(*, include_shallow: bool = False, node_r2_hit: bool = False) -> list[dict]:
    module_steps = [
        make_step("Run Spotless and module tests"),
        make_step("Check core JVM test class size"),
    ]
    if include_shallow:
        module_steps.append(make_step("Verify dependency discovery with shallow history"))
    else:
        module_steps.append(
            make_step("Verify dependency discovery with shallow history", conclusion="skipped")
        )
    detect_steps = [
        make_step("Verify generated Android palette"),
        make_step("Select Android checks"),
        make_step("Verify Android CI scripts"),
        make_step("Validate Gradle Wrapper"),
    ]
    if node_r2_hit:
        detect_steps.append(make_step("Probe prebuilt native libraries in R2"))
        native_consumer_step = make_step("Restore prebuilt native libraries from R2")
    else:
        native_consumer_step = make_step("Fetch native libraries built for this run")
    jobs = [
        {
            "name": "detect",
            "status": "completed",
            "conclusion": "success",
            "steps": detect_steps,
        },
        {
            "name": "module-tests",
            "status": "completed",
            "conclusion": "success",
            "steps": module_steps,
        },
        {
            "name": "lint",
            "status": "completed",
            "conclusion": "success",
            "steps": [make_step("Run source checks and Debug lint")],
        },
        {
            "name": "release-smoke-apk",
            "status": "completed",
            "conclusion": "success",
            "steps": [native_consumer_step, make_step("Smoke-test the optimized Release APK")],
        },
        {
            "name": "release-smoke-aab",
            "status": "completed",
            "conclusion": "success",
            "steps": [native_consumer_step, make_step("Smoke-test the optimized Play AAB")],
        },
        {
            "name": "ci-gate-android",
            "status": "completed",
            "conclusion": "success",
            "steps": [
                make_step("Validate CI results"),
                make_step("Verify complete Debug JVM coverage"),
                make_step("Verify complete Debug device coverage"),
            ],
        },
    ]
    for shard in range(3):
        jobs.append(
            {
                "name": f"feature-tests ({shard})",
                "status": "completed",
                "conclusion": "success",
                "steps": [
                    make_step("Run feature module tests"),
                    make_step("Check feature JVM test class size"),
                ],
            }
        )
    for shard in range(10):
        jobs.append(
            {
                "name": f"app-jvm-tests ({shard})",
                "status": "completed",
                "conclusion": "success",
                "steps": [
                    make_step("Run Debug JVM test shard"),
                    make_step("Check JVM test class size"),
                ],
            }
        )
    if node_r2_hit:
        jobs.append(
            {
                "name": "node",
                "status": "completed",
                "conclusion": "skipped",
                "steps": [],
            }
        )
    else:
        for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
            jobs.append(
                {
                    "name": f"node / build ({abi})",
                    "status": "completed",
                    "conclusion": "success",
                    "steps": [make_step("Validate immutable source")],
                }
            )
    for shard in range(3):
        jobs.append(
            {
                "name": f"instrumentation ({shard})",
                "status": "completed",
                "conclusion": "success",
                "steps": [native_consumer_step, make_step("Run Debug device test shard")],
            }
        )
    return jobs


def make_skipped_build_jobs() -> list[dict]:
    jobs = make_full_jobs()
    for job in jobs:
        if job["name"] == "detect":
            continue
        if job["name"] == "ci-gate-android":
            job["steps"] = [
                make_step("Validate CI results"),
                make_step("Verify complete Debug JVM coverage", conclusion="skipped"),
                make_step("Verify complete Debug device coverage", conclusion="skipped"),
            ]
            continue
        job["conclusion"] = "skipped"
        job["steps"] = []
    return jobs


class GitRepoFixture:
    def __init__(self, root: Path):
        self.root = root
        self.root.mkdir(parents=True, exist_ok=True)
        self.git("init", "--quiet", "--initial-branch=main")
        self.git("config", "user.name", "Android CI Test")
        self.git("config", "user.email", "android-ci@example.invalid")

    def git(self, *args: str) -> str:
        return subprocess.check_output(["git", *args], cwd=self.root, text=True).strip()

    def write(self, relpath: str, content: str, *, executable: bool = False) -> None:
        target = self.root / relpath
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        mode = 0o755 if executable else 0o644
        target.chmod(mode)

    def commit(self, message: str = "fixture") -> str:
        self.git("add", "--all")
        self.git("-c", "commit.gpgsign=false", "commit", "--quiet", "-m", message)
        return self.git("rev-parse", "HEAD")

    def seed_android_baseline(self) -> str:
        files = {
            "android/version.txt": "0.195.0\n",
            "android/app/App.kt": "class App\n",
            "android/scripts/ci-reuse.py": "# reuse\n",
            "android/README.md": "# Android\n",
            ".node-version": "22.23.4\n",
            "rust-toolchain.toml": "[toolchain]\nchannel = \"1.85.0\"\n",
            "crates/.cargo/config.toml": "[alias]\n",
            "crates/Cargo.toml": "[workspace]\n",
            "crates/Cargo.lock": "version = 4\n",
            "crates/okou-node-android/src/lib.rs": "pub fn init() {}\n",
            "crates/okou-node/src/lib.rs": "pub fn run() {}\n",
            "crates/okou-node/build.rs": "fn main() {}\n",
            "crates/okou-node/Cargo.toml": "[package]\nname = \"okou-node\"\n",
            "crates/ably-subscriber/src/lib.rs": "pub fn sub() {}\n",
            "crates/ably-subscriber/build.rs": "fn main() {}\n",
            "crates/ably-subscriber/Cargo.toml": "[package]\nname = \"ably-subscriber\"\n",
            ".github/workflows/android.yml": "name: Android\n",
            ".github/workflows/android-node.yml": "name: Android Node\n",
            ".github/workflows/android-release-apk.yml": "name: Android Release APK\n",
            ".github/actions/detect-release/action.yml": "name: Detect release-please\n",
            ".github/actions/setup-r2-sccache/action.yml": "name: Setup R2 sccache\n",
            ".github/actions/validate-android-wrapper/action.yml": "name: Validate wrapper\n",
            ".github/scripts/artifacts/sign-okou-android-apk.sh": "#!/usr/bin/env bash\n",
            ".github/scripts/artifacts/build-okou-android-aab.sh": "#!/usr/bin/env bash\n",
            ".github/scripts/artifacts/sign-okou-ios.sh": "#!/usr/bin/env bash\n",
            ".github/scripts/download-verified.sh": "#!/usr/bin/env bash\n",
            ".github/scripts/r2_cache_core.py": "# r2\n",
            ".github/scripts/runner/runner-binary-build/stabilize-ci-versions.py": "# stabilize\n",
            ".github/scripts/report-sccache-stats.sh": "#!/usr/bin/env bash\n",
            ".github/scripts/checks/changed-base-ref.sh": "#!/usr/bin/env bash\n",
            ".github/scripts/checks/android_launcher.py": "# launcher\n",
            "ios/Okou/Resources/Fonts/Geist.ttf": "font-bytes\n",
            "ios/Okou/Resources/Fonts/README.md": "# Fonts\n",
            "turbo/packages/api-contracts/src/validators/fixtures/android.json": "{}\n",
            "web/index.ts": "export const x = 1;\n",
        }
        for relpath, content in files.items():
            self.write(relpath, content)
        return self.commit("seed android baseline")


class CiReuseHashTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.repo = GitRepoFixture(Path(self.temp.name) / "repo")
        self.base = self.repo.seed_android_baseline()

    def hash_tree(self, commit: str = "HEAD", check: bool = True):
        result = subprocess.run(
            ["python3", "-I", str(SCRIPT), "hash", "--commit", commit],
            cwd=self.repo.root,
            text=True,
            capture_output=True,
            check=False,
        )
        if check:
            self.assertEqual(result.returncode, 0, result.stderr)
        return result

    def test_excluded_and_unrelated_files_keep_identical_hash(self):
        baseline_hash = self.hash_tree().stdout.strip()
        self.assertEqual(len(baseline_hash), 64)

        for relpath in (
            ".node-version",
            "web/index.ts",
            "android/README.md",
            "android/nested/NOTES.MD",
            "ios/Okou/Resources/Fonts/README.md",
            ".github/scripts/artifacts/sign-okou-ios.sh",
            "docs/testing.md",
        ):
            with self.subTest(excluded=relpath):
                before = self.repo.git("rev-parse", "HEAD")
                self.repo.write(relpath, f"updated-{relpath}\n")
                self.repo.commit(f"update {relpath}")
                self.assertEqual(self.hash_tree().stdout.strip(), baseline_hash)
                changed = subprocess.check_output(
                    ["bash", str(CI_CHANGED_SCRIPT)],
                    cwd=self.repo.root,
                    env=os.environ | {"EVENT_NAME": "merge_group", "MERGE_GROUP_BASE_SHA": before},
                    text=True,
                )
                self.assertEqual(parse_kv(changed)["needed"], "false")

    def test_every_watched_input_and_mode_change_alters_hash(self):
        watched_ci_changed = (
            "android/app/App.kt",
            "rust-toolchain.toml",
            "crates/Cargo.toml",
            "crates/Cargo.lock",
            "crates/okou-node-android/src/lib.rs",
            "crates/okou-node/src/lib.rs",
            "crates/okou-node/build.rs",
            "crates/okou-node/Cargo.toml",
            "crates/ably-subscriber/src/lib.rs",
            "crates/ably-subscriber/build.rs",
            "crates/ably-subscriber/Cargo.toml",
            ".github/workflows/android.yml",
            ".github/workflows/android-node.yml",
            ".github/workflows/android-release-apk.yml",
            ".github/actions/validate-android-wrapper/action.yml",
            ".github/scripts/artifacts/sign-okou-android-apk.sh",
            ".github/scripts/artifacts/build-okou-android-aab.sh",
            ".github/scripts/download-verified.sh",
            ".github/scripts/r2_cache_core.py",
            ".github/scripts/runner/runner-binary-build/stabilize-ci-versions.py",
            ".github/scripts/checks/changed-base-ref.sh",
            ".github/scripts/checks/android_launcher.py",
            "ios/Okou/Resources/Fonts/Geist.ttf",
            "turbo/packages/api-contracts/src/validators/fixtures/android.json",
        )
        extra_workflow_inputs = (
            "crates/.cargo/config.toml",
            ".github/actions/detect-release/action.yml",
            ".github/actions/setup-r2-sccache/action.yml",
            ".github/scripts/report-sccache-stats.sh",
        )

        prev_hash = self.hash_tree().stdout.strip()
        old_cwd = os.getcwd()
        try:
            os.chdir(self.repo.root)
            for relpath in (*watched_ci_changed, *extra_workflow_inputs):
                with self.subTest(watched=relpath):
                    before = self.repo.git("rev-parse", "HEAD")
                    current_text = (self.repo.root / relpath).read_text(encoding="utf-8")
                    self.repo.write(relpath, current_text + "x")
                    self.repo.commit(f"byte edit {relpath}")
                    after_hash = CI_REUSE.compute_input_tree_hash("HEAD")
                    self.assertNotEqual(after_hash, prev_hash)
                    prev_hash = after_hash
                    if relpath in watched_ci_changed:
                        changed = subprocess.check_output(
                            ["bash", str(CI_CHANGED_SCRIPT)],
                            cwd=self.repo.root,
                            env=os.environ
                            | {"EVENT_NAME": "merge_group", "MERGE_GROUP_BASE_SHA": before},
                            text=True,
                        )
                        self.assertEqual(parse_kv(changed)["needed"], "true")
        finally:
            os.chdir(old_cwd)

        # File mode change (100644 -> 100755) must also change the hash.
        before_mode_hash = prev_hash
        target = self.repo.root / "android/scripts/ci-reuse.py"
        target.chmod(target.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
        self.repo.commit("chmod +x")
        self.assertNotEqual(self.hash_tree().stdout.strip(), before_mode_hash)

    def test_rejects_symlink_and_missing_anchor(self):
        os.symlink("../web/index.ts", self.repo.root / "android/bad-link.kt")
        self.repo.commit("add symlink")
        symlink_result = self.hash_tree(check=False)
        self.assertNotEqual(symlink_result.returncode, 0)
        self.assertIn("Unsupported Android input entry", symlink_result.stderr)

        (self.repo.root / "android/bad-link.kt").unlink()
        (self.repo.root / "android/version.txt").unlink()
        self.repo.commit("remove anchor")
        anchor_result = self.hash_tree(check=False)
        self.assertNotEqual(anchor_result.returncode, 0)
        self.assertIn("Missing required Android input anchors", anchor_result.stderr)

    def test_workflow_job_and_step_contract_matches_android_yml(self):
        android_jobs = parse_workflow_jobs(ANDROID_WORKFLOW)
        node_jobs = parse_workflow_jobs(ANDROID_NODE_WORKFLOW)

        gate = android_jobs["ci-gate-android"]
        expected_gated_jobs = (
            (set(CI_REUSE.REQUIRED_SINGLETON_JOBS) - {"ci-gate-android"})
            | {prefix.removesuffix(" (") for prefix in CI_REUSE.REQUIRED_MATRIX_FAMILIES}
            | {"node"}
        )
        self.assertEqual(set(gate["needs"]), expected_gated_jobs)

        for job_name, required_steps in CI_REUSE.REQUIRED_SINGLETON_JOBS.items():
            with self.subTest(singleton_job=job_name):
                self.assertIn(job_name, android_jobs)
                self.assertFalse(android_jobs[job_name]["has_matrix"])
                for step_name in required_steps:
                    self.assertIn(step_name, android_jobs[job_name]["steps"])

        for prefix, required_steps in CI_REUSE.REQUIRED_MATRIX_FAMILIES.items():
            self.assertTrue(prefix.endswith(" ("), prefix)
            job_name = prefix.removesuffix(" (")
            with self.subTest(matrix_job=job_name):
                self.assertIn(job_name, android_jobs)
                self.assertTrue(android_jobs[job_name]["has_matrix"])
                for step_name in required_steps:
                    self.assertIn(step_name, android_jobs[job_name]["steps"])

        self.assertIn(CI_REUSE.SHALLOW_DISCOVERY_STEP, android_jobs["module-tests"]["steps"])
        for worker in sorted(expected_gated_jobs - {"detect", "node"}):
            with self.subTest(gradle_worker=worker):
                self.assertIn("detect", android_jobs[worker]["needs"])
        self.assertIn(CI_REUSE.NODE_PROBE_STEP, android_jobs["detect"]["steps"])
        for consumer in ("release-smoke-apk", "release-smoke-aab", "instrumentation"):
            with self.subTest(native_consumer=consumer):
                self.assertIn(CI_REUSE.NODE_FETCH_STEP, android_jobs[consumer]["steps"])
                self.assertIn(CI_REUSE.NODE_R2_RESTORE_STEP, android_jobs[consumer]["steps"])

        self.assertEqual(android_jobs["node"]["uses"], "./.github/workflows/android-node.yml")
        self.assertFalse(android_jobs["node"]["has_matrix"])
        self.assertTrue(node_jobs["build"]["has_matrix"])
        for step_name in CI_REUSE.NODE_MATRIX_STEPS:
            self.assertIn(step_name, node_jobs["build"]["steps"])

        # Every job with node as a transitive ancestor must declare !cancelled() or always();
        # otherwise GitHub's implicit success() skips it whenever node is skipped on R2 hits.
        def depends_on_node(job_id: str) -> bool:
            seen: set[str] = set()
            stack = list(android_jobs[job_id]["needs"])
            while stack:
                dep = stack.pop()
                if dep == "node":
                    return True
                if dep not in seen and dep in android_jobs:
                    seen.add(dep)
                    stack.extend(android_jobs[dep]["needs"])
            return False

        for job_id, job in android_jobs.items():
            if depends_on_node(job_id):
                with self.subTest(node_dependent_job=job_id):
                    condition = job["if"] or ""
                    self.assertTrue(
                        "!cancelled()" in condition or "always()" in condition,
                        f"{job_id} transitively depends on node without !cancelled()/always(): {condition!r}",
                    )

        release_avd = android_jobs["release-avd"]
        self.assertEqual(release_avd["needs"], ["release-smoke-apk", "release-smoke-aab"])
        self.assertEqual(
            release_avd["if"],
            "!cancelled() && github.event_name == 'push' && github.ref == 'refs/heads/main' && "
            "needs.release-smoke-apk.result == 'success' && needs.release-smoke-aab.result == 'success' && "
            "(needs.release-smoke-apk.outputs.refresh-avd == 'true' || "
            "needs.release-smoke-aab.outputs.refresh-avd == 'true')",
        )

        instrumentation_avd = android_jobs["instrumentation-avd"]
        self.assertEqual(instrumentation_avd["needs"], ["detect", "instrumentation"])
        self.assertEqual(
            instrumentation_avd["if"],
            "!cancelled() && github.event_name == 'push' && github.ref == 'refs/heads/main' && "
            "needs.instrumentation.result == 'success' && "
            "needs.instrumentation.outputs.refresh-avd == 'true'",
        )


class CiReuseResolveTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.root = Path(cls.temp.name)

        # Bare origin remote configured like GitHub (supports --filter=blob:none + SHA fetch).
        cls.origin = cls.root / "origin.git"
        subprocess.check_call(["git", "init", "--quiet", "--bare", str(cls.origin)])
        subprocess.check_call(
            ["git", "-C", str(cls.origin), "config", "uploadpack.allowFilter", "true"]
        )
        subprocess.check_call(
            ["git", "-C", str(cls.origin), "config", "uploadpack.allowAnySHA1InWant", "true"]
        )

        # Authoring repo to build realistic main / PR / PR-merge / merge_group histories.
        cls.author = GitRepoFixture(cls.root / "author")
        cls.author.git("remote", "add", "origin", str(cls.origin))
        cls.main_0 = cls.author.seed_android_baseline()

        # PR branch changes Android code.
        cls.author.git("checkout", "--quiet", "-b", "feat/android-change", cls.main_0)
        cls.author.write("android/app/App.kt", "class App { fun v() = 2 }\n")
        cls.pr_head = cls.author.commit("feat(android): update app")

        # Synthetic 2-parent PR merge commit (refs/pull/42/merge) merging pr_head into main_0.
        cls.author.git("checkout", "--quiet", "--detach", cls.main_0)
        cls.author.git(
            "-c",
            "commit.gpgsign=false",
            "merge",
            "--quiet",
            "--no-ff",
            "-m",
            "Merge PR #42",
            cls.pr_head,
        )
        cls.pr_merge = cls.author.git("rev-parse", "HEAD")

        # Earlier MQ commit with identical Android tree on main_0.
        cls.author.git("checkout", "--quiet", "-b", "mq-prev", cls.main_0)
        cls.author.write("android/app/App.kt", "class App { fun v() = 2 }\n")
        cls.prev_mq = cls.author.commit("prev mq entry")

        # Diverged PR merge commit with a 1-byte Android difference.
        cls.author.git("checkout", "--quiet", "-b", "feat/other-android", cls.main_0)
        cls.author.write("android/app/App.kt", "class App { fun v() = 3 }\n")
        cls.other_pr_head = cls.author.commit("other android change")
        cls.author.git("checkout", "--quiet", "--detach", cls.main_0)
        cls.author.git(
            "-c",
            "commit.gpgsign=false",
            "merge",
            "--quiet",
            "--no-ff",
            "-m",
            "Merge other PR",
            cls.other_pr_head,
        )
        cls.other_pr_merge = cls.author.git("rev-parse", "HEAD")

        # Merge commit whose first parent is NOT on main.
        cls.author.git("checkout", "--quiet", "-b", "side-base", cls.main_0)
        cls.author.write("web/side.ts", "side\n")
        cls.side_base = cls.author.commit("off-main base")
        cls.author.git(
            "-c",
            "commit.gpgsign=false",
            "merge",
            "--quiet",
            "--no-ff",
            "-m",
            "Merge into side base",
            cls.pr_head,
        )
        cls.off_main_merge = cls.author.git("rev-parse", "HEAD")

        # Merge commit with non-UTF-8 author metadata bytes in header (valid Git commit).
        pr_tree = cls.author.git("rev-parse", f"{cls.pr_merge}^{{tree}}")
        latin1_env = {
            k: v
            for k, v in os.environ.items()
            if k not in ("GIT_AUTHOR_NAME", "GIT_COMMITTER_NAME")
        }
        latin1_env_bytes = {k.encode(): v.encode() for k, v in latin1_env.items()}
        latin1_env_bytes[b"GIT_AUTHOR_NAME"] = b"Jos\xe9"
        latin1_env_bytes[b"GIT_COMMITTER_NAME"] = b"Jos\xe9"
        cls.latin1_pr_merge = subprocess.check_output(
            [
                "git",
                "-c",
                "i18n.commitEncoding=ISO-8859-1",
                "commit-tree",
                pr_tree,
                "-p",
                cls.main_0,
                "-p",
                cls.pr_head,
                "-m",
                "Merge PR #42 with non-UTF-8 author",
            ],
            cwd=cls.author.root,
            env=latin1_env_bytes,
            text=True,
        ).strip()

        # Unrelated Web commit lands on main after the PR ran.
        cls.author.git("checkout", "--quiet", "main")
        cls.author.write("web/index.ts", "export const x = 2;\n")
        cls.main_1 = cls.author.commit("feat(web): unrelated change")

        # Merge-group commit on top of main_1 with the exact same Android change.
        cls.author.git("checkout", "--quiet", "-b", "mq-entry", cls.main_1)
        cls.author.write("android/app/App.kt", "class App { fun v() = 2 }\n")
        cls.mq_head = cls.author.commit("feat(android): update app (#42)")

        # Push all commits to bare origin so shallow sparse checkouts can blobless-fetch them.
        cls.author.git(
            "push",
            "--quiet",
            "origin",
            "main",
            "feat/android-change",
            "mq-prev",
            "mq-entry",
            f"{cls.pr_merge}:refs/pull/42/merge",
            f"{cls.latin1_pr_merge}:refs/pull/45/merge",
            f"{cls.other_pr_merge}:refs/pull/43/merge",
            f"{cls.off_main_merge}:refs/pull/44/merge",
        )

        cls.checkout = cls._make_sparse_checkout(cls.root / "checkout")
        cls.target_hash = subprocess.check_output(
            ["python3", "-I", str(SCRIPT), "hash"],
            cwd=cls.checkout,
            text=True,
        ).strip()

        cls.bin_dir = cls.root / "bin"
        cls.bin_dir.mkdir()
        gh_path = cls.bin_dir / "gh"
        gh_path.write_text(FAKE_GH, encoding="utf-8")
        gh_path.chmod(0o755)
        cls.state_file = cls.root / "gh-state.json"

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    @classmethod
    def _make_sparse_checkout(cls, destination: Path) -> Path:
        subprocess.check_call(
            [
                "git",
                "clone",
                "--quiet",
                "--depth=2",
                "--branch",
                "mq-entry",
                "--no-checkout",
                f"file://{cls.origin}",
                str(destination),
            ]
        )
        subprocess.check_call(
            ["git", "-C", str(destination), "sparse-checkout", "init", "--cone"]
        )
        subprocess.check_call(
            ["git", "-C", str(destination), "sparse-checkout", "set", "android/scripts"]
        )
        subprocess.check_call(["git", "-C", str(destination), "checkout", "--quiet", "HEAD"])
        return destination

    def write_receipt_bytes(
        self,
        *,
        commit_sha: str,
        event: str,
        run_id: int,
        run_attempt: int = 1,
        repo: str = "okou-ai/okou",
        tree_hash: str | None = None,
    ) -> tuple[str, bytes]:
        payload = {
            "version": 1,
            "repository": repo,
            "event": event,
            "commitSha": commit_sha,
            "runId": run_id,
            "runAttempt": run_attempt,
            "inputTreeSha256": tree_hash or self.target_hash,
        }
        raw = (
            json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
            + "\n"
        ).encode("utf-8")
        name = f"android-ci-receipt-{payload['inputTreeSha256']}.json"
        return name, raw

    def register_candidate(
        self,
        state: dict,
        *,
        artifact_id: int,
        run_id: int,
        run_attempt: int = 1,
        event: str = "pull_request",
        commit_sha: str | None = None,
        run_head_sha: str | None = None,
        head_branch: str = "feat/android-change",
        head_repo: str = "okou-ai/okou",
        head_repo_id: int = 1001,
        actor: str = "seven332",
        triggering_actor: str = "seven332",
        workflow_path: str = ".github/workflows/android.yml",
        conclusion: str = "success",
        created_at: str = "2026-12-26T02:40:00Z",
        pull_requests: list | None = None,
        jobs: list | None = None,
        raw_override: bytes | None = None,
        digest_override: str | None = None,
        size_override: int | None = None,
    ) -> None:
        commit_sha = commit_sha or (self.pr_merge if event == "pull_request" else self.mq_head)
        run_head_sha = run_head_sha or (self.pr_head if event == "pull_request" else commit_sha)
        name, raw = self.write_receipt_bytes(
            commit_sha=commit_sha,
            event=event,
            run_id=run_id,
            run_attempt=run_attempt,
        )
        if raw_override is not None:
            raw = raw_override
        digest = digest_override or ("sha256:" + hashlib.sha256(raw).hexdigest())
        size = size_override if size_override is not None else len(raw)

        state.setdefault("artifacts", []).append(
            {
                "id": artifact_id,
                "name": name,
                "expired": False,
                "size_in_bytes": size,
                "digest": digest,
                "created_at": created_at,
                "workflow_run": {
                    "id": run_id,
                    "repository_id": 1001,
                    "head_repository_id": head_repo_id,
                    "head_branch": head_branch,
                    "head_sha": run_head_sha,
                },
            }
        )
        state.setdefault("artifact_bytes", {})[str(artifact_id)] = raw.decode("utf-8")
        if pull_requests is None and event == "pull_request":
            pull_requests = [
                {
                    "number": 42,
                    "base": {"ref": "main", "repo": {"id": 1001}},
                    "head": {"ref": head_branch, "sha": run_head_sha, "repo": {"id": head_repo_id}},
                }
            ]
        state.setdefault("runs", {})[f"{run_id}:{run_attempt}"] = {
            "id": run_id,
            "run_attempt": run_attempt,
            "path": workflow_path,
            "event": event,
            "status": "completed",
            "conclusion": conclusion,
            "head_branch": head_branch,
            "head_sha": run_head_sha,
            "repository": {"id": 1001, "full_name": "okou-ai/okou"},
            "head_repository": {"id": head_repo_id, "full_name": head_repo},
            "actor": {"login": actor},
            "triggering_actor": {"login": triggering_actor},
            "pull_requests": pull_requests or [],
        }
        state.setdefault("jobs", {})[f"{run_id}:{run_attempt}"] = (
            jobs if jobs is not None else make_full_jobs()
        )
        state.setdefault("compares", {})[f"{self.main_0}...{self.main_1}"] = {
            "status": "ahead",
            "behind_by": 0,
        }

    def run_resolve(
        self,
        state: dict,
        *,
        event: str = "merge_group",
        shallow: str = "false",
        base_sha: str | None = None,
        cwd: Path | None = None,
    ) -> subprocess.CompletedProcess[str]:
        self.state_file.write_text(json.dumps(state), encoding="utf-8")
        workdir = cwd or self.checkout
        head_sha = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=workdir, text=True
        ).strip()
        env = os.environ | {
            "PATH": f"{self.bin_dir}:{os.environ['PATH']}",
            "FAKE_GH_STATE": str(self.state_file),
            "GITHUB_REPOSITORY": "okou-ai/okou",
            "GITHUB_EVENT_NAME": event,
            "GITHUB_SHA": head_sha,
            "GITHUB_RUN_ID": "999999",
            "SHALLOW_DISCOVERY": shallow,
        }
        return subprocess.run(
            ["python3", "-I", str(SCRIPT), "resolve", "--base", base_sha or self.main_1],
            cwd=workdir,
            env=env,
            text=True,
            capture_output=True,
            check=False,
        )

    def run_resolve_in_process(
        self,
        state: dict,
        *,
        event: str = "merge_group",
        shallow: str = "false",
        base_sha: str | None = None,
        cwd: Path | None = None,
    ) -> tuple[int, str, str]:
        workdir = cwd or self.checkout
        head_sha = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=workdir, text=True
        ).strip()
        env = {
            "GITHUB_REPOSITORY": "okou-ai/okou",
            "GITHUB_EVENT_NAME": event,
            "GITHUB_SHA": head_sha,
            "GITHUB_RUN_ID": "999999",
            "SHALLOW_DISCOVERY": shallow,
        }
        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        old_cwd = os.getcwd()
        try:
            os.chdir(workdir)
            with (
                unittest.mock.patch.dict(os.environ, env, clear=False),
                unittest.mock.patch.object(
                    CI_REUSE,
                    "gh_bytes",
                    side_effect=lambda route, *extra, deadline=None: fake_gh_response(state, route),
                ),
                unittest.mock.patch("sys.stdout", stdout_buf),
                unittest.mock.patch("sys.stderr", stderr_buf),
            ):
                rc = CI_REUSE.main(["resolve", "--base", base_sha or self.main_1])
        finally:
            os.chdir(old_cwd)
        return rc, stdout_buf.getvalue(), stderr_buf.getvalue()

    def test_write_receipt_contract_and_guards(self):
        out_dir = self.root / "receipt-out"
        out_dir.mkdir()
        env = os.environ | {
            "GITHUB_REPOSITORY": "okou-ai/okou",
            "GITHUB_EVENT_NAME": "pull_request",
            "GITHUB_SHA": self.mq_head,
            "GITHUB_RUN_ID": "555",
            "GITHUB_RUN_ATTEMPT": "2",
        }
        res = subprocess.run(
            ["python3", "-I", str(SCRIPT), "write-receipt", "--output-dir", str(out_dir)],
            cwd=self.checkout,
            env=env,
            text=True,
            capture_output=True,
            check=False,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        outputs = parse_kv(res.stdout)
        self.assertEqual(outputs["input-tree-sha256"], self.target_hash)
        self.assertEqual(outputs["artifact-name"], f"android-ci-receipt-{self.target_hash}.json")
        receipt = json.loads(Path(outputs["artifact-path"]).read_text(encoding="utf-8"))
        self.assertEqual(
            receipt,
            {
                "version": 1,
                "repository": "okou-ai/okou",
                "event": "pull_request",
                "commitSha": self.mq_head,
                "runId": 555,
                "runAttempt": 2,
                "inputTreeSha256": self.target_hash,
            },
        )

        # Reject push and mismatched GITHUB_SHA.
        for bad_env in (
            env | {"GITHUB_EVENT_NAME": "push"},
            env | {"GITHUB_EVENT_NAME": "workflow_dispatch"},
            env | {"GITHUB_SHA": self.main_0},
        ):
            bad = subprocess.run(
                ["python3", "-I", str(SCRIPT), "write-receipt", "--output-dir", str(out_dir)],
                cwd=self.checkout,
                env=bad_env,
                text=True,
                capture_output=True,
                check=False,
            )
            self.assertNotEqual(bad.returncode, 0)

    def test_reuses_verified_pull_request_run_in_sparse_shallow_checkout(self):
        # Fresh sparse shallow checkout proves blobless fetch, raw commit parent parsing,
        # and zero unbounded lazy promisor fetches across multiple candidates and older bases.
        with tempfile.TemporaryDirectory() as fresh_dir:
            fresh_checkout = self._make_sparse_checkout(Path(fresh_dir) / "checkout")
            self.assertFalse((fresh_checkout / "android/app/App.kt").exists())

            def local_commit_stdout(sha: str) -> str:
                # Git 2.43 exits 128 on missing tips while Git 2.44+ exits 0 with empty stdout;
                # in both versions stdout prints the SHA iff the commit is locally present.
                probe = subprocess.run(
                    [
                        "git",
                        "-C",
                        str(fresh_checkout),
                        "rev-list",
                        "--max-count=1",
                        "--missing=allow-promisor",
                        sha,
                    ],
                    text=True,
                    capture_output=True,
                    check=False,
                )
                return probe.stdout.strip()

            self.assertEqual(local_commit_stdout(self.main_0), "")
            state: dict = {}
            # Newer candidate fetches other_pr_merge (making origin a promisor remote) before
            # failing tree verification; the second candidate must still fetch pr_merge with
            # --depth=1 and verify main_0 via compare API without lazily fetching main_0.
            self.register_candidate(
                state,
                artifact_id=100,
                run_id=5000,
                event="pull_request",
                commit_sha=self.other_pr_merge,
                run_head_sha=self.other_pr_head,
                created_at="2026-12-26T02:45:00Z",
            )
            self.register_candidate(
                state,
                artifact_id=10,
                run_id=5001,
                event="pull_request",
                created_at="2026-12-26T02:40:00Z",
            )
            res = self.run_resolve(state, cwd=fresh_checkout)
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertEqual(
                parse_kv(res.stdout),
                {
                    "reused-ci": "true",
                    "reused-run-id": "5001",
                    "reused-sha": self.pr_merge,
                },
            )
            promisor = subprocess.check_output(
                ["git", "-C", str(fresh_checkout), "config", "--get", "remote.origin.promisor"],
                text=True,
            ).strip()
            self.assertEqual(promisor, "true")
            self.assertEqual(local_commit_stdout(self.pr_merge), self.pr_merge)
            self.assertEqual(local_commit_stdout(self.main_0), "")

    def test_reuses_verified_merge_group_run_with_shallow_discovery(self):
        for node_r2_hit in (False, True):
            with self.subTest(node_r2_hit=node_r2_hit):
                state: dict = {}
                self.register_candidate(
                    state,
                    artifact_id=11,
                    run_id=5002,
                    event="merge_group",
                    commit_sha=self.prev_mq,
                    run_head_sha=self.prev_mq,
                    head_branch=f"gh-readonly-queue/main/pr-42-{self.main_0}",
                    jobs=make_full_jobs(include_shallow=True, node_r2_hit=node_r2_hit),
                )
                res = self.run_resolve(state, shallow="true")
                self.assertEqual(res.returncode, 0, res.stderr)
                self.assertEqual(
                    parse_kv(res.stdout),
                    {
                        "reused-ci": "true",
                        "reused-run-id": "5002",
                        "reused-sha": self.prev_mq,
                    },
                )

    def test_reuses_pr_run_after_live_pr_head_advances_and_with_non_utf8_commit_header(self):
        # GitHub mutates run.pull_requests[].head.sha to the PR's current live head when
        # newer commits are pushed; provenance must still trust immutable run.head_sha + parents.
        # Also verify non-UTF-8 commit author bytes in the raw commit header do not break parsing.
        state: dict = {}
        self.register_candidate(
            state,
            artifact_id=12,
            run_id=5003,
            event="pull_request",
            commit_sha=self.latin1_pr_merge,
            run_head_sha=self.pr_head,
            pull_requests=[
                {
                    "number": 42,
                    "base": {"ref": "main", "repo": {"id": 1001}},
                    "head": {
                        "ref": "feat/android-change",
                        "sha": "f" * 40,
                        "repo": {"id": 1001},
                    },
                }
            ],
        )
        rc, stdout, stderr = self.run_resolve_in_process(state)
        self.assertEqual(rc, 0, stderr)
        self.assertEqual(
            parse_kv(stdout),
            {
                "reused-ci": "true",
                "reused-run-id": "5003",
                "reused-sha": self.latin1_pr_merge,
            },
        )

    def test_rejects_untrusted_bypassed_incomplete_mismatched_and_failing_candidates(self):
        failed_shard_jobs = make_full_jobs()
        for job in failed_shard_jobs:
            if job["name"] == "app-jvm-tests (3)":
                job["conclusion"] = "skipped"

        failed_feature_shard_jobs = make_full_jobs()
        for job in failed_feature_shard_jobs:
            if job["name"] == "feature-tests (1)":
                job["conclusion"] = "skipped"

        missing_node_r2_restore_jobs = make_full_jobs(node_r2_hit=True)
        for job in missing_node_r2_restore_jobs:
            if job["name"] == "release-smoke-aab":
                job["steps"] = [make_step("Smoke-test the optimized Play AAB")]

        missing_jvm_coverage_jobs = make_full_jobs()
        for job in missing_jvm_coverage_jobs:
            if job["name"] == "ci-gate-android":
                job["steps"] = [
                    make_step("Validate CI results"),
                    make_step("Verify complete Debug JVM coverage", conclusion="skipped"),
                    make_step("Verify complete Debug device coverage"),
                ]

        missing_node_fetch_jobs = make_full_jobs(node_r2_hit=False)
        for job in missing_node_fetch_jobs:
            if job["name"] == "instrumentation (1)":
                job["steps"] = [make_step("Run Debug device test shard")]

        cases = [
            ("fork-repo", {"head_repo": "attacker/okou", "head_repo_id": 2002}, "false", None),
            ("dependabot-actor", {"actor": "dependabot[bot]"}, "false", None),
            ("dependabot-trigger", {"triggering_actor": "dependabot[bot]"}, "false", None),
            ("dependabot-branch", {"head_branch": "dependabot/gradle/foo"}, "false", None),
            (
                "dependabot-commit-author",
                {},
                "false",
                lambda st: st.setdefault("commits", {}).__setitem__(
                    self.pr_head,
                    {
                        "sha": self.pr_head,
                        "author": {"login": "dependabot[bot]"},
                        "committer": {"login": "web-flow"},
                        "commit": {
                            "author": {"name": "dependabot[bot]", "email": "dep@users.noreply.github.com"},
                            "committer": {"name": "GitHub", "email": "noreply@github.com"},
                        },
                    },
                ),
            ),
            ("bypass-or-reused-run", {"jobs": make_skipped_build_jobs()}, "false", None),
            ("missing-jvm-coverage-step", {"jobs": missing_jvm_coverage_jobs}, "false", None),
            ("missing-node-r2-restore", {"jobs": missing_node_r2_restore_jobs}, "false", None),
            ("missing-node-fetch-step", {"jobs": missing_node_fetch_jobs}, "false", None),
            ("wrong-workflow", {"workflow_path": ".github/workflows/other.yml"}, "false", None),
            ("failed-run", {"conclusion": "failure"}, "false", None),
            ("skipped-shard", {"jobs": failed_shard_jobs}, "false", None),
            ("skipped-feature-shard", {"jobs": failed_feature_shard_jobs}, "false", None),
            ("missing-shallow-step", {"jobs": make_full_jobs(include_shallow=False)}, "true", None),
            ("digest-tamper", {"digest_override": "sha256:" + "0" * 64}, "false", None),
            ("oversized-receipt", {"size_override": 8192}, "false", None),
            ("malformed-json", {"raw_override": b"not-json"}, "false", None),
            (
                "tree-1byte-diff",
                {"commit_sha": self.other_pr_merge, "run_head_sha": self.other_pr_head},
                "false",
                None,
            ),
            (
                "non-merge-pr-commit",
                {"commit_sha": self.pr_head, "run_head_sha": self.pr_head},
                "false",
                None,
            ),
            (
                "off-main-pr-base",
                {"commit_sha": self.off_main_merge, "run_head_sha": self.pr_head},
                "false",
                lambda st: st["compares"].__setitem__(
                    f"{self.side_base}...{self.main_1}", {"status": "diverged", "behind_by": 1}
                ),
            ),
            (
                "non-main-pr-target",
                {
                    "pull_requests": [
                        {
                            "number": 42,
                            "base": {"ref": "release-v1", "repo": {"id": 1001}},
                            "head": {
                                "ref": "feat/android-change",
                                "sha": self.pr_head,
                                "repo": {"id": 1001},
                            },
                        }
                    ]
                },
                "false",
                None,
            ),
            (
                "mismatched-pr-head-branch",
                {
                    "pull_requests": [
                        {
                            "number": 42,
                            "base": {"ref": "main", "repo": {"id": 1001}},
                            "head": {
                                "ref": "feat/other-branch",
                                "sha": self.pr_head,
                                "repo": {"id": 1001},
                            },
                        }
                    ]
                },
                "false",
                None,
            ),
            (
                "deleted-fork-null-pr-repo",
                {
                    "pull_requests": [
                        {
                            "number": 42,
                            "base": {"ref": "main", "repo": {"id": 1001}},
                            "head": {
                                "ref": "feat/android-change",
                                "sha": self.pr_head,
                                "repo": None,
                            },
                        }
                    ]
                },
                "false",
                None,
            ),
            (
                "null-run-repo-id-with-null-pr-repo",
                {
                    "pull_requests": [
                        {
                            "number": 42,
                            "base": {"ref": "main", "repo": {"id": 1001}},
                            "head": {
                                "ref": "feat/android-change",
                                "sha": self.pr_head,
                                "repo": None,
                            },
                        }
                    ]
                },
                "false",
                lambda st: st["runs"]["6001:1"]["repository"].__setitem__("id", None),
            ),
            ("api-outage", {}, "false", lambda st: st.__setitem__("fail_all", True)),
        ]

        for name, conclusion in (
            ("Verify Android CI scripts", "skipped"),
            ("Probe prebuilt native libraries in R2", "skipped"),
            ("Validate Gradle Wrapper", None),
            ("Validate Gradle Wrapper", "skipped"),
            ("Validate Gradle Wrapper", "failure"),
        ):
            jobs = make_full_jobs(node_r2_hit=True)
            steps = next(job["steps"] for job in jobs if job["name"] == "detect")
            step = next(step for step in steps if step["name"] == name)
            if conclusion is None:
                steps.remove(step)
            else:
                step["conclusion"] = conclusion
            cases.append((f"{name} {conclusion}", {"jobs": jobs}, "false", None))

        for label, kwargs, shallow, mutator in cases:
            with self.subTest(case=label):
                state: dict = {}
                self.register_candidate(state, artifact_id=20, run_id=6001, **kwargs)
                if mutator is not None:
                    mutator(state)
                rc, stdout, stderr = self.run_resolve_in_process(state, shallow=shallow)
                self.assertEqual(rc, 0, stderr)
                self.assertEqual(
                    parse_kv(stdout),
                    {"reused-ci": "false", "reused-run-id": "", "reused-sha": ""},
                )

        # Non-merge_group events never reuse.
        for event in ("pull_request", "push", "workflow_dispatch"):
            with self.subTest(event=event):
                state = {}
                self.register_candidate(state, artifact_id=21, run_id=6002)
                rc, stdout, stderr = self.run_resolve_in_process(state, event=event)
                self.assertEqual(rc, 0, stderr)
                self.assertEqual(parse_kv(stdout)["reused-ci"], "false")

    def test_skips_untrusted_newer_candidate_and_accepts_verified_older_candidate(self):
        state: dict = {}
        # Newer candidate was bypassed (all build jobs skipped).
        self.register_candidate(
            state,
            artifact_id=31,
            run_id=7002,
            created_at="2026-12-26T02:50:00Z",
            jobs=make_skipped_build_jobs(),
        )
        # Older candidate actually ran and passed full suite.
        self.register_candidate(
            state,
            artifact_id=30,
            run_id=7001,
            created_at="2026-12-26T02:40:00Z",
            jobs=make_full_jobs(),
        )
        res = self.run_resolve(state)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertEqual(
            parse_kv(res.stdout),
            {
                "reused-ci": "true",
                "reused-run-id": "7001",
                "reused-sha": self.pr_merge,
            },
        )

    def test_api_timeout_falls_back_cleanly_to_full_checks(self):
        state: dict = {"sleep_seconds": 1.0}
        self.register_candidate(state, artifact_id=40, run_id=8001)
        self.state_file.write_text(json.dumps(state), encoding="utf-8")

        env = {
            "PATH": f"{self.bin_dir}:{os.environ['PATH']}",
            "FAKE_GH_STATE": str(self.state_file),
            "GITHUB_REPOSITORY": "okou-ai/okou",
            "GITHUB_EVENT_NAME": "merge_group",
            "GITHUB_SHA": self.mq_head,
            "GITHUB_RUN_ID": "999999",
            "SHALLOW_DISCOVERY": "false",
        }
        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        old_cwd = os.getcwd()
        try:
            os.chdir(self.checkout)
            with (
                unittest.mock.patch.dict(os.environ, env, clear=False),
                unittest.mock.patch.object(CI_REUSE, "COMMAND_TIMEOUT_SECONDS", 0.1),
                unittest.mock.patch.object(CI_REUSE, "BUDGET_SECONDS", 0.2),
                unittest.mock.patch("sys.stdout", stdout_buf),
                unittest.mock.patch("sys.stderr", stderr_buf),
            ):
                rc = CI_REUSE.main(["resolve", "--base", self.main_1])
        finally:
            os.chdir(old_cwd)
        self.assertEqual(rc, 0)
        self.assertEqual(
            parse_kv(stdout_buf.getvalue()),
            {"reused-ci": "false", "reused-run-id": "", "reused-sha": ""},
        )
        self.assertIn("timed out", stderr_buf.getvalue().lower())


if __name__ == "__main__":
    unittest.main()
