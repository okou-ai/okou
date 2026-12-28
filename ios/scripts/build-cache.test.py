#!/usr/bin/env python3
"""Exercise Apple cache transport, identity and main-only warming against a local store."""

import ast
import json
import os
import shutil
import subprocess
import tempfile
import time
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


class R2CacheTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.env = os.environ | {
            "RUNNER_TEMP": temp.name,
            "GITHUB_OUTPUT": str(self.root / "output"),
            "GITHUB_REF": "refs/heads/main",
            "R2_ACCOUNT_ID": "a" * 32,
            "R2_BUCKET_NAME": "fixture-dev",
            "AWS_ACCESS_KEY_ID": "fixture-access",
            "AWS_SECRET_ACCESS_KEY": "fixture-secret",
            "PATH": f"{temp.name}:{os.environ['PATH']}",
            "IOS_CACHE_TARGET": "simulator",
            "SKIP_RESTORE_ON_HIT": "false",
            "DEPENDENCIES_KEY": "swiftpm-toolchain-lock",
            "DEPENDENCIES_PATH": str(self.root / "SourcePackages"),
            "COMPILATION_KEY": "compiler-toolchain-lock-source",
            "COMPILATION_PREFIX": "compiler-toolchain-",
            "COMPILATION_PATH": str(self.root / "DerivedData/CompilationCache.noindex"),
        }
        # Replace only the S3 boundary. The reader uses real curl with file URLs.
        aws = self.root / "aws"
        aws.write_text("""#!/usr/bin/env python3
import base64, hashlib, json, os, shutil, sys
from pathlib import Path

args = sys.argv
root = Path(os.environ["RUNNER_TEMP"]) / "bucket"
if args[1:3] == ["s3", "presign"]:
    print((root / args[3].split("/", 3)[3]).as_uri())
    sys.exit()
obj = root / args[args.index("--key") + 1]
if args[2] == "put-object":
    obj.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(args[args.index("--body") + 1], obj)
    if os.getenv("FAIL_AFTER_PUT"):
        sys.exit(os.environ["AWS_SECRET_ACCESS_KEY"])
    assert base64.b64encode(hashlib.md5(obj.read_bytes()).digest()).decode() == args[args.index("--content-md5") + 1]
elif args[2] == "get-object":
    (root / f"{obj.parent.name}.downloaded").touch()
    shutil.copyfile(obj, args[-1])
else:
    assert args[2] == "head-object"
print(json.dumps({"ContentLength": obj.stat().st_size, "ETag": hashlib.md5(obj.read_bytes()).hexdigest()}))
""")
        aws.chmod(0o755)

    def cache(self, operation, **env):
        return subprocess.run(
            ["python3", "-I", ROOT / "ios/scripts/build-cache.py", operation],
            env=self.env | env,
            text=True,
            capture_output=True,
            check=False,
        )

    def publish(self, kind, data="contents", **env):
        path = self.root / "build" / kind
        path.mkdir(parents=True, exist_ok=True)
        (path / "payload").write_text(data)
        return self.cache(
            "publish",
            CACHE_NAME=f"{self.env['IOS_CACHE_TARGET']}-{kind}",
            CACHE_KEY=self.env[f"{kind.upper()}_KEY"],
            CACHE_PATH=str(path),
            **env,
        )

    def seed(self, *kinds):
        for kind in kinds:
            result = self.publish(kind)
            self.assertEqual(result.returncode, 0, result.stderr)

    def authorize(self, job, workflow="ios"):
        steps = yaml(ROOT / f".github/workflows/{workflow}.yml")["jobs"][job]["steps"]
        subprocess.run(
            ["bash", "-c", steps[0]["run"]],
            env=self.env | {"GITHUB_JOB": job},
            check=True,
            capture_output=True,
        )
        self.env.update(
            GITHUB_REF="refs/pull/1/merge",
            AWS_ACCESS_KEY_ID="",
            AWS_SECRET_ACCESS_KEY="",
        )

    def restore(self, **env):
        output = Path(self.env["GITHUB_OUTPUT"])
        output.write_text("")
        result = self.cache("restore", **env)
        self.assertEqual(result.returncode, 0, result.stderr)
        return dict(line.split("=", 1) for line in output.read_text().splitlines())

    def test_desktop_release_restores_only_verified_exact_inputs(self):
        self.env.update(IOS_CACHE_TARGET="desktop")
        self.seed("compilation")
        self.authorize("deploy-desktop", "desktop")
        destination = self.root / "compiler"

        def restore(key):
            output = Path(self.env["GITHUB_OUTPUT"])
            output.write_text("")
            result = self.cache(
                "restore-exact",
                CACHE_NAME="desktop-compilation",
                CACHE_KEY=key,
                CACHE_PATH=str(destination),
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            return output.read_text().strip()

        self.assertEqual(restore("other-toolchain"), "publish=true")
        self.assertFalse(destination.exists())
        key = self.env["COMPILATION_KEY"]
        self.assertEqual(restore(key), "publish=false")
        self.assertEqual((destination / "payload").read_text(), "contents")
        destination.rename(self.root / "first")
        self.age("compilation", 8)
        self.assertEqual(restore(key), "publish=true")
        self.assertEqual((destination / "payload").read_text(), "contents")
        destination.rename(self.root / "second")
        archive = next(self.root.glob("bucket/**/desktop-compilation/*.zst"))
        archive.write_bytes(b"x" * archive.stat().st_size)
        self.assertEqual(restore(key), "publish=true")
        self.assertFalse(destination.exists())

    def test_pr_reads_locked_sources_and_a_compatible_compiler_without_credentials(
        self,
    ):
        self.seed("dependencies", "compilation")
        self.authorize("test-packages")
        hits = self.restore(COMPILATION_KEY="compiler-toolchain-new-source")
        self.assertEqual(hits["dependencies-hit"], "true")
        self.assertEqual(hits["compilation-hit"], "false")
        self.assertEqual(hits["compilation-matched-key"], self.env["COMPILATION_KEY"])
        for kind in ("DEPENDENCIES", "COMPILATION"):
            path = Path(self.env[f"{kind}_PATH"])
            self.assertEqual((path / "payload").read_text(), "contents")

    def test_mismatched_lock_and_toolchain_stay_cold(self):
        self.seed("dependencies", "compilation")
        hits = self.restore(
            DEPENDENCIES_KEY="swiftpm-toolchain-newlock",
            COMPILATION_PREFIX="compiler-other-",
            COMPILATION_KEY="compiler-other-lock-source",
        )
        self.assertEqual(hits["dependencies-hit"], "false")
        self.assertEqual(hits["compilation-matched-key"], "")
        for name in ("DEPENDENCIES_PATH", "COMPILATION_PATH"):
            self.assertFalse(Path(self.env[name]).exists())

    def test_warmer_skips_exact_downloads_and_recovers_an_evicted_object(self):
        self.seed("dependencies", "compilation")
        self.env["SKIP_RESTORE_ON_HIT"] = "true"
        self.assertEqual(self.restore()["skipped"], "true")
        for name in ("DEPENDENCIES_PATH", "COMPILATION_PATH"):
            self.assertFalse(Path(self.env[name]).exists())
        next(self.root.glob("bucket/**/simulator-compilation/*.zst")).unlink()
        hits = self.restore()
        self.assertEqual(hits["compilation-matched-key"], "")
        self.assertEqual(hits["dependencies-hit"], "true")
        self.assertTrue(Path(self.env["DEPENDENCIES_PATH"]).is_dir())

    def test_release_repairs_only_missing_sources(self):
        self.env["IOS_CACHE_TARGET"] = "archive"
        self.seed("compilation")
        hits = self.restore(SKIP_RESTORE_ON_HIT="true")
        self.assertEqual(hits["dependencies-hit"], "false")
        self.assertEqual(hits["compilation-hit"], "true")
        self.assertFalse(Path(self.env["COMPILATION_PATH"]).exists())

    def test_release_warmer_limits_inherited_history_before_download(self):
        self.env.update(IOS_CACHE_TARGET="archive", SKIP_RESTORE_ON_HIT="true")
        self.seed("dependencies", "compilation")
        receipt = self.root / "ios-r2-archive-compilation.json"
        entry = json.loads(receipt.read_text())
        # Advertise the transfer size without creating a large object. Observe
        # the GET itself so a failed download cannot masquerade as a size limit.
        entry["size"] = 768 * 1024**2 + 1
        receipt.write_text(json.dumps(entry))
        downloaded = self.root / "bucket/archive-compilation.downloaded"
        hits = self.restore(COMPILATION_KEY="compiler-toolchain-next")
        self.assertFalse(downloaded.exists())
        self.assertEqual(hits["compilation-matched-key"], "")
        self.assertEqual(hits["compilation-hit"], "false")
        self.assertEqual(hits["dependencies-hit"], "true")
        sources = Path(self.env["DEPENDENCIES_PATH"]) / "payload"
        self.assertEqual(sources.read_text(), "contents")
        self.assertEqual(json.loads(receipt.read_text()), entry)

        entry["size"] -= 1
        receipt.write_text(json.dumps(entry))
        self.restore(
            COMPILATION_KEY="compiler-toolchain-next",
            DEPENDENCIES_PATH=str(self.root / "next-sources"),
        )
        self.assertTrue(downloaded.exists())

    def test_staging_skips_oversized_history_only_when_seeding_a_new_key(self):
        self.env.update(IOS_CACHE_TARGET="staging", DEPENDENCIES_KEY="")
        self.seed("compilation")
        receipt = self.root / "ios-r2-staging-compilation.json"
        entry = json.loads(receipt.read_text())
        entry["size"] = 768 * 1024**2 + 1
        receipt.write_text(json.dumps(entry))
        downloaded = self.root / "bucket/staging-compilation.downloaded"
        next_key = "compiler-toolchain-next"

        hits = self.restore(SKIP_RESTORE_ON_HIT="true", COMPILATION_KEY=next_key)
        self.assertFalse(downloaded.exists())
        self.assertEqual(hits["compilation-hit"], "false")
        self.assertEqual(hits["compilation-matched-key"], "")
        self.assertEqual(json.loads(receipt.read_text()), entry)

        # Observe the GET before the fixture's synthetic size fails verification.
        self.restore(COMPILATION_KEY=next_key)
        self.assertTrue(downloaded.exists())
        downloaded.unlink()
        self.age("compilation", 8)
        self.restore(SKIP_RESTORE_ON_HIT="true")
        self.assertTrue(downloaded.exists())
        downloaded.unlink()
        entry["size"] -= 1
        receipt.write_text(json.dumps(entry))
        self.restore(SKIP_RESTORE_ON_HIT="true", COMPILATION_KEY=next_key)
        self.assertTrue(downloaded.exists())

    def age(self, kind, days):
        receipt = self.root / f"ios-r2-{self.env['IOS_CACHE_TARGET']}-{kind}.json"
        entry = json.loads(receipt.read_text())
        entry["uploaded"] = int(time.time()) - days * 86400
        receipt.write_text(json.dumps(entry))

    def test_warmer_renews_only_aging_exact_hits_without_rebuilding(self):
        self.env.update(IOS_CACHE_TARGET="archive", SKIP_RESTORE_ON_HIT="true")
        self.seed("dependencies", "compilation")
        self.age("dependencies", 6)
        self.age("compilation", 7)
        hits = self.restore()
        self.assertEqual(hits["skipped"], "false")
        self.assertEqual(hits["dependencies-hit"], "true")
        self.assertEqual(hits["dependencies-refresh"], "false")
        self.assertEqual(hits["compilation-hit"], "true")
        self.assertEqual(hits["compilation-refresh"], "true")
        self.assertFalse(Path(self.env["DEPENDENCIES_PATH"]).exists())
        result = self.cache(
            "publish",
            CACHE_NAME="archive-compilation",
            CACHE_KEY=self.env["COMPILATION_KEY"],
            CACHE_PATH=self.env["COMPILATION_PATH"],
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.restore()["skipped"], "true")
        self.age("dependencies", 10)
        hits = self.restore()
        self.assertEqual(hits["dependencies-refresh"], "true")
        self.assertEqual(hits["compilation-refresh"], "false")
        path = Path(self.env["DEPENDENCIES_PATH"]) / "payload"
        self.assertEqual(path.read_text(), "contents")

    def test_aging_seed_is_read_only_for_pr_and_must_pass_integrity_for_renewal(self):
        self.env.update(IOS_CACHE_TARGET="staging", DEPENDENCIES_KEY="")
        self.seed("compilation")
        self.age("compilation", 10)
        obj = next(self.root.glob("bucket/**/staging-compilation/*.zst"))
        original = obj.read_bytes()
        obj.write_bytes(b"x" * len(original))
        hits = self.restore(SKIP_RESTORE_ON_HIT="true")
        self.assertEqual(hits["compilation-hit"], "false")
        self.assertEqual(hits["compilation-refresh"], "false")
        self.assertFalse(Path(self.env["COMPILATION_PATH"]).exists())
        obj.write_bytes(original)
        self.authorize("build-preview")
        hits = self.restore()
        self.assertEqual(hits["compilation-hit"], "true")
        self.assertEqual(hits["compilation-refresh"], "false")

    def test_wrong_digest_leaves_no_partial_checkout(self):
        self.seed("dependencies", "compilation")
        obj = next(self.root.glob("bucket/**/simulator-dependencies/*.zst"))
        obj.write_bytes(b"x" * obj.stat().st_size)
        self.authorize("build-test")
        hits = self.restore()
        self.assertEqual(hits["dependencies-hit"], "false")
        self.assertFalse(Path(self.env["DEPENDENCIES_PATH"]).exists())
        self.assertEqual(hits["compilation-hit"], "true")

    def test_interrupted_replacement_keeps_the_last_published_slot_readable(self):
        self.env.update(IOS_CACHE_TARGET="staging", DEPENDENCIES_KEY="")
        self.seed("compilation")
        failed = self.publish("compilation", "new", FAIL_AFTER_PUT="yes")
        self.assertNotEqual(failed.returncode, 0)
        self.assertNotIn("fixture-secret", failed.stdout + failed.stderr)
        self.authorize("build-preview")
        self.assertEqual(self.restore()["compilation-hit"], "true")
        path = Path(self.env["COMPILATION_PATH"]) / "payload"
        self.assertEqual(path.read_text(), "contents")

    def test_only_main_can_publish_into_the_development_bucket(self):
        for env in (
            {"GITHUB_REF": "refs/pull/1/merge"},
            {"R2_BUCKET_NAME": "production"},
        ):
            with self.subTest(env=env):
                self.assertNotEqual(self.publish("compilation", **env).returncode, 0)
                self.assertFalse((self.root / "bucket").exists())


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
            "IOS_TEST_DESTINATION": "platform=iOS Simulator,name=iPhone 18 Pro,OS=27.2",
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

    def test_desktop_versions_reuse_dependencies_but_lock_changes_invalidate(self):
        desktop = self.repo / "desktop"
        shutil.copytree(self.repo / "ios/Okou.xcodeproj", desktop / "Okou.xcodeproj")
        lock = desktop / self.resolved.relative_to(self.repo / "ios")
        (desktop / "Package.swift").write_text("first package")
        (self.repo / "rust-toolchain.toml").write_text('[toolchain]\nchannel="1.90.0"')
        crates = self.repo / "crates"
        crates.mkdir()
        cargo = crates / "Cargo.lock"
        cargo.write_text('version = "1.0.0"\nchecksum = "abc"\n')
        jobs = yaml(ROOT / ".github/workflows/desktop.yml")["jobs"]
        self.env["RUSTUP_HOME"] = str(self.root / "rustup")

        def keys(job, **env):
            output = Path(self.env["GITHUB_OUTPUT"])
            output.write_text("")
            script = next(
                s["run"] for s in jobs[job]["steps"] if s.get("id") == "cache-keys"
            )
            subprocess.run(
                ["bash", "-c", script],
                cwd=self.repo,
                env=self.env | {"GITHUB_JOB": job} | env,
                check=True,
            )
            return dict(line.split("=", 1) for line in output.read_text().splitlines())

        initial = keys("package-macos")
        (desktop / "version.txt").write_text("1.2.3")
        cargo.write_text('version = "1.0.1"\nchecksum = "abc"\n')
        self.assertEqual(initial, keys("deploy-desktop"))
        self.assertEqual(initial["tests"], keys("test-native")["tests"])
        lock.write_text('{"pins": ["other revision"]}')
        changed = keys("package-macos")
        self.assertNotEqual(initial["xcode"], changed["xcode"])
        self.assertEqual(initial["tests"], changed["tests"])
        cargo.write_text('version = "1.0.1"\nchecksum = "xyz"\n')
        updated = keys("deploy-desktop", TEST_SDK="new-sdk")
        self.assertNotEqual(updated["crates"], changed["crates"])
        self.assertNotEqual(updated["xcode"], changed["xcode"])
        self.assertNotEqual(updated["tests"], changed["tests"])
        Path(initial["rust-path"]).mkdir(parents=True)
        self.assertNotIn("rust-path", keys("package-macos"))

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
            ("IOS_TEST_DESTINATION", "platform=iOS Simulator,name=iPad,OS=27.2"),
            (
                "IOS_TEST_DESTINATION",
                "platform=iOS Simulator,name=iPhone 18 Pro,OS=27.0",
            ),
        ):
            with self.subTest(input=key, value=value):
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

    def test_staging_mode_change_refreshes_the_seed_in_place(self):
        self.env["IOS_CACHE_TARGET"] = "staging"
        config = self.repo / "ios/Config/Staging.xcconfig"
        config.write_text('#include "Release.xcconfig"\n')
        self.commit()
        before = self.identity()
        config.write_text(config.read_text() + "SWIFT_COMPILATION_MODE = singlefile\n")
        self.commit()
        after = self.identity()
        self.assertNotEqual(before["compilation-key"], after["compilation-key"])
        self.assertEqual(before["compilation-prefix"], after["compilation-prefix"])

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
                ("fresh", "aging", "miss", ""), repeat=3
            ):
                missing = ("miss", "")
                prepare = dependencies in missing or compilation in missing
                needed = {
                    "compile-staging": staging in missing,
                    "save-staging": staging != "fresh",
                    "limit-compilation": compilation in missing,
                    "prepare": prepare,
                    "save-dependencies": dependencies != "fresh",
                    "compile": compilation in missing,
                    "save-compilation": compilation != "fresh",
                    "confirm": True,
                }
                for role, step in steps.items():
                    condition = (
                        step["if"]
                        .replace("inputs.build-log", "''")
                        .replace("!cancelled()", "True == True")
                    )
                    for phase in ("prepare", "compile"):
                        outcome = "success" if needed[phase] else "skipped"
                        condition = condition.replace(
                            f"steps.{phase}.outcome", repr(outcome)
                        )
                    for prefix, state in (
                        ("steps.cache.outputs.dependencies", dependencies),
                        ("steps.cache.outputs.compilation", compilation),
                        ("steps.staging-cache.outputs.compilation", staging),
                    ):
                        hit = str(state != "miss").lower() if state else ""
                        condition = condition.replace(
                            f"{prefix}-hit", repr(hit)
                        ).replace(
                            f"{prefix}-refresh", repr(str(state == "aging").lower())
                        )
                    self.assertEqual(compare_literals(condition), needed[role], role)

    def test_release_publication_failure_does_not_discard_valid_compilations(self):
        workflow = yaml(ROOT / ".github/workflows/ios-build-cache.yml")
        steps = {s["id"]: s for s in writer_steps(workflow, "warm-archive")}
        self.assertLess(
            list(steps).index("save-dependencies"), list(steps).index("compile")
        )
        self.assertFalse(steps["save-dependencies"].get("continue-on-error", False))
        for role in ("compile", "save-compilation"):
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
                    .replace("steps.cache.outputs.compilation-refresh", "'false'")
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
                check=False,
                cwd=self.repo,
                env=self.env
                | {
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

    def test_writers_and_readers_share_receipt_scope_and_identity(self):
        workflow = yaml(ROOT / ".github/workflows/ios-build-cache.yml")
        action = yaml(ROOT / ".github/actions/setup-ios-build-cache/publish/action.yml")
        save, verify = [s["with"] for s in action["runs"]["steps"] if "uses" in s]
        self.assertEqual(verify["path"], save["path"])
        self.assertEqual(verify["key"], save["key"])
        self.assertTrue(verify["lookup-only"])
        self.assertTrue(verify["fail-on-cache-miss"])
        steps = self.action["runs"]["steps"]
        reader = next(s["env"] for s in steps if s.get("id") == "restore")
        for job in ("warm", "warm-archive"):
            for step in writer_steps(workflow, job):
                if not step.get("id", "").startswith("save-"):
                    continue
                inputs = step["with"]
                source = "staging-cache" if step["id"] == "save-staging" else "cache"
                target, kind = inputs["name"].split("-")
                for field in ("key", "path"):
                    self.assertEqual(
                        inputs[field].replace(f"steps.{source}.", "steps.identity."),
                        reader[f"{kind}_{field}".upper()],
                    )
                receipt = save["path"].replace("${{ inputs.name }}", inputs["name"])
                key = save["key"].replace("${{ inputs.name }}", inputs["name"])
                self.assertTrue(
                    any(
                        s["with"]["path"].replace("${{ inputs.target }}", target)
                        == receipt
                        and key.startswith(
                            s["with"]["restore-keys"].replace(
                                "${{ inputs.target }}", target
                            )
                        )
                        for s in steps
                        if "uses" in s
                    )
                )

    def test_publication_requires_an_exact_receipt_even_if_the_lookup_exits_zero(self):
        action = yaml(ROOT / ".github/actions/setup-ios-build-cache/publish/action.yml")
        lookup, confirm = action["runs"]["steps"][-2:]
        self.assertTrue(lookup["with"]["lookup-only"])
        self.assertEqual(
            confirm["env"]["CACHE_HIT"],
            "${{ steps." + lookup["id"] + ".outputs.cache-hit }}",
        )
        for hit in ("true", "false", ""):
            with self.subTest(hit=hit):
                result = subprocess.run(
                    ["bash", "-e", "-o", "pipefail", "-c", confirm["run"]],
                    env=self.env | {"CACHE_HIT": hit},
                    check=False,
                )
                self.assertEqual(result.returncode == 0, hit == "true")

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
        source_workflow="iOS",
        source_branch="main",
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
                "SOURCE_WORKFLOW": source_workflow,
                "SOURCE_BRANCH": source_branch,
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
                    output,
                    f"simulator={str(outcome != 'skipped').lower()}\narchive=false\n",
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

    def test_mini_tests_refresh_the_parallel_producers_cache(self):
        result, output, _ = self.warm_decision(
            "workflow_run",
            [
                {"name": "build-test", "conclusion": "skipped", "runner_id": None},
                {"name": "build-test-mini", "conclusion": "success", "runner_id": 42},
            ],
            source_event="merge_group",
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(output, "simulator=true\narchive=false\n")

    def test_only_a_main_release_archive_without_a_usable_seed_requests_repair(self):
        workflow = yaml(ROOT / ".github/workflows/release-please.yml")
        job = workflow["jobs"]["build-archive"]
        request = next(
            s for s in job["steps"] if s.get("name") == "Request Release cache refill"
        )
        for dependencies, compiler, (workflow_name, source, branch) in product(
            ("true", ""),
            ("compatible-key", ""),
            (
                ("release-please", "push", "main"),
                ("iOS", "merge_group", "main"),
                ("iOS", "pull_request", "pr"),
                ("release-please", "push", "other"),
                ("iOS", "push", "main"),
            ),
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
                "workflow_run",
                jobs,
                source_event=source,
                source_workflow=workflow_name,
                source_branch=branch,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            repair = (workflow_name, source, branch) == (
                "release-please",
                "push",
                "main",
            ) and not (dependencies and compiler)
            self.assertEqual(
                output, f"simulator=false\narchive={str(repair).lower()}\n"
            )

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
