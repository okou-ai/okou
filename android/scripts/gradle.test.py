"""Verify Android Gradle wrapper adaptive heap sizing, overrides, and daemon reuse."""

import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("gradle.sh")
GIB = 1024 * 1024 * 1024


def expected_linux_heap() -> str:
    mem_kb = None
    for line in Path("/proc/meminfo").read_text().splitlines():
        if line.startswith("MemTotal:"):
            mem_kb = int(line.split()[1])
            break
    assert mem_kb is not None
    mem_bytes = mem_kb * 1024

    def clamp_walk(current: int, base: Path, relpath: str, filename: str) -> int:
        directory = base
        if relpath.startswith("/"):
            stripped = relpath.rstrip("/")
            if stripped:
                directory = Path(f"{base}{stripped}")
        while True:
            limit_file = directory / filename
            if limit_file.is_file():
                try:
                    raw = limit_file.read_text().strip()
                except OSError:
                    raw = ""
                if raw.isdigit() and 1 <= len(raw) <= 18:
                    value = int(raw)
                    if 0 < value < current:
                        current = value
            if directory == base or base not in directory.parents:
                break
            directory = directory.parent
        return current

    cgroup_file = Path("/proc/self/cgroup")
    if cgroup_file.is_file():
        for line in cgroup_file.read_text().splitlines():
            parts = line.split(":", 2)
            if len(parts) != 3:
                continue
            cg_id, controllers, relpath = parts
            if cg_id == "0" and controllers == "":
                mem_bytes = clamp_walk(mem_bytes, Path("/sys/fs/cgroup"), relpath, "memory.max")
            elif "memory" in controllers.split(","):
                mem_bytes = clamp_walk(
                    mem_bytes, Path("/sys/fs/cgroup/memory"), relpath, "memory.limit_in_bytes"
                )

    if mem_bytes < 6 * GIB:
        return "2304m"
    if mem_bytes < 12 * GIB:
        return "3072m"
    return "4g"


class GradleWrapperTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.workspace = Path(self.temp.name)
        self.android = self.workspace / "android"
        self.scripts = self.android / "scripts"
        self.scripts.mkdir(parents=True)
        self.script = self.scripts / "gradle.sh"
        shutil.copyfile(SCRIPT, self.script)
        self.gradlew = self.android / "gradlew"
        self.gradlew.write_text(
            "#!/usr/bin/env bash\n"
            'printf "PWD=%s\\n" "$PWD"\n'
            'printf "ANDROID_HOME=%s\\n" "${ANDROID_HOME:-}"\n'
            'for arg in "$@"; do\n'
            '  printf "ARG=%s\\n" "$arg"\n'
            "done\n"
        )
        self.gradlew.chmod(0o755)
        self.fake_bin = self.workspace / "bin"
        self.fake_bin.mkdir()

    def base_env(self, *, use_fake_bin: bool = False, extra: dict[str, str] | None = None) -> dict[str, str]:
        env = dict(os.environ)
        for key in ("GRADLE_OPTS", "JAVA_OPTS", "OKOU_ANDROID_GRADLE_HEAP", "ANDROID_HOME"):
            env.pop(key, None)
        if use_fake_bin:
            env["PATH"] = f"{self.fake_bin}{os.pathsep}{env.get('PATH', '')}"
        if extra:
            env.update(extra)
        return env

    def write_stub(self, name: str, body: str) -> None:
        stub = self.fake_bin / name
        stub.write_text(body)
        stub.chmod(0o755)

    def run_wrapper(
        self,
        args: list[str],
        *,
        cwd: Path | None = None,
        use_fake_bin: bool = False,
        extra_env: dict[str, str] | None = None,
    ) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["bash", str(self.script), *args],
            cwd=cwd or self.workspace,
            env=self.base_env(use_fake_bin=use_fake_bin, extra=extra_env),
            text=True,
            capture_output=True,
        )

    def parse_output(self, stdout: str) -> tuple[str, str, list[str]]:
        lines = stdout.splitlines()
        pwd = lines[0].removeprefix("PWD=")
        android_home = lines[1].removeprefix("ANDROID_HOME=")
        args = [line.removeprefix("ARG=") for line in lines[2:]]
        return pwd, android_home, args

    @unittest.skipUnless(platform.system() == "Linux", "Linux host memory detection check")
    def test_linux_host_detection_matches_effective_memory_and_reuses_daemon(self):
        expected = expected_linux_heap()
        xdg_home = str(self.workspace / "xdg-data")
        result = self.run_wrapper(
            [":app:lintDebug"],
            cwd=self.workspace,
            extra_env={"XDG_DATA_HOME": xdg_home},
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        pwd, android_home, args = self.parse_output(result.stdout)
        self.assertEqual(Path(pwd).resolve(), self.android.resolve())
        self.assertEqual(android_home, f"{xdg_home}/android-sdk")
        self.assertEqual(
            args,
            [f"-Dorg.gradle.jvmargs=-Xmx{expected} -Dfile.encoding=UTF-8", ":app:lintDebug"],
        )
        self.assertNotIn("--no-daemon", args)

    def test_memory_tier_boundaries_via_darwin_sysctl(self):
        self.write_stub("uname", "#!/usr/bin/env bash\nprintf 'Darwin\\n'\n")
        cases = [
            (4 * GIB, "2304m"),
            (6 * GIB - 1, "2304m"),
            (6 * GIB, "3072m"),
            (8 * GIB, "3072m"),
            (12 * GIB - 1, "3072m"),
            (12 * GIB, "4g"),
            (32 * GIB, "4g"),
        ]
        for mem_bytes, expected_heap in cases:
            with self.subTest(mem_bytes=mem_bytes, expected_heap=expected_heap):
                self.write_stub(
                    "sysctl",
                    f"#!/usr/bin/env bash\n"
                    f'if [[ "$1" == "-n" && "$2" == "hw.memsize" ]]; then\n'
                    f"  printf '%s\\n' '{mem_bytes}'\n"
                    f"  exit 0\n"
                    f"fi\n"
                    f"exit 1\n",
                )
                result = self.run_wrapper(["spotlessCheck"], use_fake_bin=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                _, _, args = self.parse_output(result.stdout)
                self.assertEqual(
                    args,
                    [f"-Dorg.gradle.jvmargs=-Xmx{expected_heap} -Dfile.encoding=UTF-8", "spotlessCheck"],
                )

    def test_darwin_sysctl_failure_and_non_numeric_output_fail_fast(self):
        self.write_stub("uname", "#!/usr/bin/env bash\nprintf 'Darwin\\n'\n")
        self.write_stub("sysctl", "#!/usr/bin/env bash\nexit 1\n")
        failed = self.run_wrapper(["spotlessCheck"], use_fake_bin=True)
        self.assertEqual(failed.returncode, 2)
        self.assertIn("sysctl -n hw.memsize", failed.stderr)

        self.write_stub("sysctl", "#!/usr/bin/env bash\nprintf 'unknown\\n'\n")
        invalid = self.run_wrapper(["spotlessCheck"], use_fake_bin=True)
        self.assertEqual(invalid.returncode, 2)
        self.assertIn("Cannot parse macOS memory size", invalid.stderr)

    def test_unsupported_os_fails_fast(self):
        self.write_stub("uname", "#!/usr/bin/env bash\nprintf 'MINGW64_NT-10.0\\n'\n")
        result = self.run_wrapper(["spotlessCheck"], use_fake_bin=True)
        self.assertEqual(result.returncode, 2)
        self.assertIn("Unsupported OS", result.stderr)
        self.assertIn("./gradlew", result.stderr)

    def test_heap_override_valid_and_overrides_gradle_opts_and_detected_memory(self):
        self.write_stub("uname", "#!/usr/bin/env bash\nprintf 'Darwin\\n'\n")
        self.write_stub("sysctl", f"#!/usr/bin/env bash\nprintf '{32 * GIB}\\n'\n")
        for heap in ("2560m", "3g", "4096M"):
            with self.subTest(heap=heap):
                result = self.run_wrapper(
                    [":app:testDebugUnitTest"],
                    use_fake_bin=True,
                    extra_env={
                        "OKOU_ANDROID_GRADLE_HEAP": heap,
                        "GRADLE_OPTS": "-Dorg.gradle.jvmargs='-Xmx4g -Dfile.encoding=UTF-8'",
                    },
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                _, _, args = self.parse_output(result.stdout)
                self.assertEqual(
                    args,
                    [f"-Dorg.gradle.jvmargs=-Xmx{heap} -Dfile.encoding=UTF-8", ":app:testDebugUnitTest"],
                )

    def test_invalid_or_empty_heap_override_fails_fast_even_with_cli_or_env_jvmargs(self):
        for bad in ("", "0m", "2560", "2.5g", "-1g", "bad", "2g "):
            with self.subTest(bad=bad):
                result = self.run_wrapper(
                    ["-Dorg.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8", "spotlessCheck"],
                    extra_env={
                        "OKOU_ANDROID_GRADLE_HEAP": bad,
                        "GRADLE_OPTS": "-Dorg.gradle.jvmargs='-Xmx4g -Dfile.encoding=UTF-8'",
                    },
                )
                self.assertEqual(result.returncode, 2)
                self.assertIn("Invalid OKOU_ANDROID_GRADLE_HEAP", result.stderr)

    def test_explicit_cli_jvmargs_wins_over_heap_env_and_detection(self):
        self.write_stub("uname", "#!/usr/bin/env bash\nprintf 'Darwin\\n'\n")
        self.write_stub("sysctl", f"#!/usr/bin/env bash\nprintf '{32 * GIB}\\n'\n")
        result = self.run_wrapper(
            ["-Dorg.gradle.jvmargs=-Xmx3584m -Dfile.encoding=UTF-8", "spotlessCheck"],
            use_fake_bin=True,
            extra_env={"OKOU_ANDROID_GRADLE_HEAP": "2560m"},
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        _, _, args = self.parse_output(result.stdout)
        self.assertEqual(
            args,
            ["-Dorg.gradle.jvmargs=-Xmx3584m -Dfile.encoding=UTF-8", "spotlessCheck"],
        )

    def test_gradle_opts_and_java_opts_jvmargs_preserved_without_duplicate(self):
        self.write_stub("uname", "#!/usr/bin/env bash\nprintf 'Darwin\\n'\n")
        self.write_stub("sysctl", f"#!/usr/bin/env bash\nprintf '{4 * GIB}\\n'\n")
        for env_key, value in (
            ("GRADLE_OPTS", "-Dorg.gradle.jvmargs='-Xmx4g -Dfile.encoding=UTF-8'"),
            (
                "GRADLE_OPTS",
                "-Dorg.gradle.jvmargs='-Xmx6g -Dfile.encoding=UTF-8' "
                "-Dorg.gradle.parallel=true -Dorg.gradle.workers.max=4",
            ),
            ("GRADLE_OPTS", "-Xmx512m -Dorg.gradle.jvmargs=-Xmx3g"),
            ("JAVA_OPTS", '"-Dorg.gradle.jvmargs=-Xmx3g"'),
        ):
            with self.subTest(env_key=env_key, value=value):
                result = self.run_wrapper(
                    ["spotlessCheck"],
                    use_fake_bin=True,
                    extra_env={env_key: value},
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                _, _, args = self.parse_output(result.stdout)
                self.assertEqual(args, ["spotlessCheck"])

        # Unrelated properties or non-dot characters must not suppress adaptive sizing.
        for unrelated in (
            "-Dorg.gradle.jvmargs.extra=1",
            "-DorgXgradleYjvmargs=-Xmx4g",
        ):
            with self.subTest(unrelated=unrelated):
                result = self.run_wrapper(
                    ["spotlessCheck"],
                    use_fake_bin=True,
                    extra_env={"GRADLE_OPTS": unrelated},
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                _, _, args = self.parse_output(result.stdout)
                self.assertEqual(
                    args,
                    ["-Dorg.gradle.jvmargs=-Xmx2304m -Dfile.encoding=UTF-8", "spotlessCheck"],
                )

    def test_explicit_no_daemon_android_home_and_zero_args(self):
        self.write_stub("uname", "#!/usr/bin/env bash\nprintf 'Darwin\\n'\n")
        self.write_stub("sysctl", f"#!/usr/bin/env bash\nprintf '{8 * GIB}\\n'\n")
        custom_sdk = str(self.workspace / "custom-sdk")
        result = self.run_wrapper(
            ["--no-daemon", ":app:lintDebug"],
            use_fake_bin=True,
            extra_env={"ANDROID_HOME": custom_sdk},
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        _, android_home, args = self.parse_output(result.stdout)
        self.assertEqual(android_home, custom_sdk)
        self.assertEqual(
            args,
            ["-Dorg.gradle.jvmargs=-Xmx3072m -Dfile.encoding=UTF-8", "--no-daemon", ":app:lintDebug"],
        )

        zero_args = self.run_wrapper([], use_fake_bin=True)
        self.assertEqual(zero_args.returncode, 0, zero_args.stderr)
        _, _, parsed = self.parse_output(zero_args.stdout)
        self.assertEqual(parsed, ["-Dorg.gradle.jvmargs=-Xmx3072m -Dfile.encoding=UTF-8"])

    def test_low_memory_tier_matches_gradle_properties_baseline(self):
        properties_file = Path(__file__).resolve().parents[1] / "gradle.properties"
        baseline = None
        for line in properties_file.read_text().splitlines():
            if line.startswith("org.gradle.jvmargs="):
                baseline = line.removeprefix("org.gradle.jvmargs=").strip()
                break
        self.assertIsNotNone(baseline)
        self.write_stub("uname", "#!/usr/bin/env bash\nprintf 'Darwin\\n'\n")
        self.write_stub("sysctl", f"#!/usr/bin/env bash\nprintf '{4 * GIB}\\n'\n")
        result = self.run_wrapper(["spotlessCheck"], use_fake_bin=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        _, _, args = self.parse_output(result.stdout)
        self.assertEqual(args, [f"-Dorg.gradle.jvmargs={baseline}", "spotlessCheck"])


if __name__ == "__main__":
    unittest.main()
