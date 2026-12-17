#!/usr/bin/env python3
"""Exercise the public capture command with real Git/files/processes and fixture device output."""

import base64
import hashlib
import json
import os
from pathlib import Path
import select
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib


COMMAND = Path(__file__).with_name("capture.py")
VIDEO = COMMAND.parents[1] / "app/src/androidTest/assets/media/landscape.mp4"


def pixel_png(rgba=b"\xff\x00\x00\xff"):
    def chunk(kind, payload):
        return (struct.pack(">I", len(payload)) + kind + payload
                + struct.pack(">I", zlib.crc32(kind + payload)))
    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 6, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(b"\x00" + rgba))
            + chunk(b"IEND", b""))


def image_metadata(payload):
    return {"width": 1, "height": 1, "sha256": hashlib.sha256(payload).hexdigest()}


def video_metadata(payload):
    return {"width": 320, "height": 180, "frames": 30, "durationMs": 3000,
            "sha256": hashlib.sha256(payload).hexdigest()}


class CaptureCommandTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        scripts = self.root / "android/scripts"
        scripts.mkdir(parents=True)
        shutil.copyfile(COMMAND, scripts / COMMAND.name)
        self.recipe = self.root / "android/capture/pr-fixture/run.sh"
        self.recipe.parent.mkdir(parents=True)
        (self.recipe.parent / "src").mkdir()
        (self.root / ".gitignore").write_text("/android/build/\n/android/app/build/\n")
        self.git("init", "-q")
        self.git("config", "user.email", "fixture@example.test")
        self.git("config", "user.name", "Fixture")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True).strip()

    def commit(self, recipe):
        self.recipe.write_text("#!/usr/bin/env bash\nset -euo pipefail\n" + recipe)
        self.git("add", ".")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")

    def invoke(self, commit, script="android/capture/pr-fixture/run.sh"):
        return subprocess.run([sys.executable, "android/scripts/capture.py", "run",
                               "--commit", commit, "--driver", commit, "--script", script],
                              cwd=self.root, text=True, capture_output=True, timeout=10)

    def device_output(self, name, payload, metadata, run_expression="os.environ['OKOU_CAPTURE_RUN_ID']"):
        encoded = base64.b64encode(payload).decode()
        return f"""python3 - <<'PY'
import base64,json,os
from pathlib import Path
p=Path('android/app/build/outputs/managed_device_android_test_additional_output/device/{name}')
p.parent.mkdir(parents=True,exist_ok=True)
p.write_bytes(base64.b64decode('{encoded}'))
p.with_name(p.name+'.json').write_text(json.dumps({{'runId':{run_expression},'api':35,**{metadata!r}}}))
PY
"""

    def capture_recipe(self, payload=None, run_expression="os.environ['OKOU_CAPTURE_RUN_ID']",
                       required="shot.png"):
        if payload is None:
            payload = pixel_png()
        image = self.device_output("shot.png", payload, image_metadata(payload), run_expression)
        return image + f"python3 android/scripts/capture.py collect {required}\n"

    def test_video_only_and_mixed_bundles_publish_the_device_clip_and_player(self):
        video = VIDEO.read_bytes()
        metadata = video_metadata(video)
        for mixed in (False, True):
            recipe = self.device_output("flow.mp4", video, metadata)
            recipe += (self.capture_recipe(required="flow.mp4 shot.png") if mixed
                       else "python3 android/scripts/capture.py collect flow.mp4\n")
            result = self.invoke(self.commit(recipe))
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            output = self.root / "android/build/capture"
            bundle = json.loads((output / "captures.json").read_text())
            self.assertEqual(int(mixed), len(bundle["images"]))
            clip, = bundle["videos"]
            self.assertEqual("videos/flow.mp4", clip["file"])
            self.assertEqual(video, (output / clip["file"]).read_bytes())
            self.assertEqual(metadata["sha256"], clip["device"]["sha256"])
            self.assertEqual(3000, clip["device"]["durationMs"])
            index = (output / "index.html").read_text()
            self.assertIn('<video controls', index)
            self.assertIn('src="videos/flow.mp4"', index)
            if mixed:
                self.assertLess(index.index("videos/flow.mp4"), index.index("images/shot.png"))

    def test_scaled_clip_publishes_both_versions_alongside_an_ordinary_clip_and_still(self):
        original = VIDEO.read_bytes()
        # Test Storage supplies the timing. A free atom distinguishes the two device files.
        playback = original + struct.pack(">I4s", 8, b"free")
        scale = 2.500001
        recipe = self.device_output("flow.mp4", original,
                                    {**video_metadata(original), "animationDurationScale": scale})
        recipe += self.device_output("flow.mp4.playback", playback,
                                     {**video_metadata(playback), "playbackSpeed": scale,
                                      "durationMs": 1200})
        recipe += self.device_output(f"flow-{scale}x.mp4", original,
                                     {**video_metadata(original), "animationDurationScale": 1})
        recipe += self.capture_recipe(required=f"flow.mp4 shot.png flow-{scale}x.mp4")
        result = self.invoke(self.commit(recipe))
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        output = self.root / "android/build/capture"
        bundle = json.loads((output / "captures.json").read_text())
        scaled, ordinary = bundle["videos"]
        fast = scaled["playback"]
        self.assertEqual(f"playback/flow-{scale}x.mp4", fast["file"])
        self.assertEqual(playback, (output / fast["file"]).read_bytes())
        self.assertEqual(1200, fast["device"]["durationMs"])
        for clip in (scaled, ordinary):
            self.assertEqual(original, (output / clip["file"]).read_bytes())
        self.assertNotIn("playback", ordinary)
        index = (output / "index.html").read_text()
        self.assertIn(f"{scale}× animator duration", index)
        self.assertIn(f"{scale}× playback", index)
        self.assertIn(f'src="{fast["file"]}"', index)
        self.assertLess(index.index(fast["file"]), index.index("images/shot.png"))

    def test_scaled_clip_requires_matching_current_playback_through_final_verification(self):
        video = VIDEO.read_bytes()
        original = self.device_output("flow.mp4", video,
                                      {**video_metadata(video), "animationDurationScale": 10})
        timing = {**video_metadata(video), "playbackSpeed": 10, "durationMs": 300}
        collect = "python3 android/scripts/capture.py collect flow.mp4\n"

        def companion(**changes):
            return self.device_output("flow.mp4.playback", video, {**timing, **changes})

        for recipe, message in (
            (collect, "flow.mp4.playback"),
            (companion(runId="old") + collect, "device metadata"),
            (companion(frames=29) + collect, "Playback differs"),
            (companion(durationMs=3000) + collect, "Playback differs"),
            (companion(playbackSpeed=5) + collect, "Playback differs"),
            (companion() + collect + "echo changed >> android/build/capture/playback/flow-10x.mp4\n",
             "device output"),
        ):
            with self.subTest(message=message):
                result = self.invoke(self.commit(original + recipe))
                self.assertNotEqual(0, result.returncode)
                self.assertIn(message, result.stdout + result.stderr)

    def test_rejects_stale_incomplete_and_modified_recordings(self):
        video = VIDEO.read_bytes()
        metadata = video_metadata(video)
        collect = "python3 android/scripts/capture.py collect flow.mp4\n"
        for recipe, message in (
            (self.device_output("flow.mp4", video, metadata, "'old'") + collect, "current capture"),
            (self.device_output("flow.mp4", video[:-8], metadata) + collect, "device output"),
            (self.device_output("flow.mp4", b"bad", video_metadata(b"bad")) + collect, "Invalid MP4"),
            (self.device_output("flow.mp4", video, {**metadata, "frames": 0}) + collect, "frames"),
            (self.device_output("flow.mp4", video, metadata) + collect +
             "echo changed >> android/build/capture/videos/flow.mp4\n", "device output"),
            (self.capture_recipe(required="shot.png missing.mp4"), "missing.mp4"),
        ):
            with self.subTest(message=message):
                result = self.invoke(self.commit(recipe))
                self.assertNotEqual(0, result.returncode)
                self.assertIn(message, result.stdout + result.stderr)

    def test_video_declarations_must_be_distinct_safe_basenames(self):
        for names in ("../flow.mp4", "clip.mov", "flow.mp4 flow.mp4"):
            result = self.invoke(self.commit(f"python3 android/scripts/capture.py collect {names}\n"))
            self.assertNotEqual(0, result.returncode)
            self.assertIn("basenames", result.stdout)

    def test_collects_declared_current_images_with_exact_source_and_index(self):
        commit = self.commit(self.capture_recipe())
        result = self.invoke(commit)
        self.assertEqual(0, result.returncode, result.stderr)
        output = self.root / "android/build/capture"
        run = json.loads((output / "run.json").read_text())
        self.assertEqual((commit, "success"), (run["commitSha"], run["status"]))
        bundle = json.loads((output / "captures.json").read_text())
        self.assertEqual([], bundle["videos"])
        image, = bundle["images"]
        self.assertEqual("images/shot.png", image["file"])
        self.assertEqual(pixel_png(), (output / image["file"]).read_bytes())
        self.assertEqual(hashlib.sha256(pixel_png()).hexdigest(), image["device"]["sha256"])
        self.assertIn('src="images/shot.png"', (output / "index.html").read_text())

    def test_rejects_wrong_commit_dirty_source_and_escaped_or_missing_recipe(self):
        commit = self.commit("exit 0\n")
        self.assertNotEqual(0, self.invoke("0" * 40).returncode)
        for path in ("../outside.sh", "/tmp/outside.sh", "android/capture/missing.sh"):
            self.assertNotEqual(0, self.invoke(commit, path).returncode)
        (self.root / "uncommitted").write_text("not in target commit")
        self.assertIn("clean checkout", self.invoke(commit).stderr)

    def test_symlink_cannot_select_a_recipe_outside_the_capture_directory(self):
        self.commit("exit 0\n")
        outside = self.root / "outside.sh"
        outside.write_text("exit 0\n")
        link = self.recipe.parent / "escape.sh"
        link.symlink_to(outside)
        self.git("add", ".")
        self.git("commit", "-qm", "escaped recipe")
        result = self.invoke(self.git("rev-parse", "HEAD"), str(link.relative_to(self.root)))
        self.assertIn("Path must be inside", result.stderr)

    def test_ignored_recipe_cannot_claim_the_checked_out_commit(self):
        self.commit(self.capture_recipe())
        ignored = self.recipe.with_name("uncommitted.local.sh")
        ignore = self.root / ".gitignore"
        ignore.write_text(ignore.read_text() + "*.local.sh\n")
        self.git("add", ".gitignore")
        self.git("commit", "-qm", "ignore local recipes")
        ignored.write_text("#!/usr/bin/env bash\nset -euo pipefail\n" + self.capture_recipe())
        self.assertEqual("", self.git("status", "--porcelain"))
        alias = self.recipe.with_name("alias.local.sh")
        alias.symlink_to(self.recipe.name)
        for path in (ignored, alias):
            with self.subTest(path=path.name):
                result = self.invoke(self.git("rev-parse", "HEAD"), str(path.relative_to(self.root)))
                self.assertNotEqual(0, result.returncode)
                self.assertIn("Recipe must match a file stored in the requested commit", result.stderr)

    def test_recipe_failure_retains_exit_status_and_log(self):
        commit = self.commit("echo capture-failed\nexit 7\n")
        result = self.invoke(commit)
        self.assertEqual(7, result.returncode)
        output = self.root / "android/build/capture"
        self.assertEqual("failed", json.loads((output / "run.json").read_text())["status"])
        self.assertIn("capture-failed", (output / "recipe.log").read_text())

    def test_empty_success_and_missing_expected_image_cannot_pass(self):
        commit = self.commit("exit 0\n")
        self.assertNotEqual(0, self.invoke(commit).returncode)
        commit = self.commit("python3 android/scripts/capture.py collect missing.png\n")
        self.assertIn("current capture", self.invoke(commit).stdout)

    def test_stale_and_truncated_device_outputs_cannot_pass(self):
        commit = self.commit(self.capture_recipe(run_expression="'earlier-run'"))
        self.assertNotEqual(0, self.invoke(commit).returncode)
        commit = self.commit(self.capture_recipe(payload=pixel_png()[:-4]))
        self.assertNotEqual(0, self.invoke(commit).returncode)

    def test_rejects_a_different_valid_png_with_the_same_dimensions(self):
        replacement = pixel_png(b"\x00\xff\x00\xff")
        recipe = self.device_output("shot.png", replacement, image_metadata(pixel_png()))
        result = self.invoke(self.commit(recipe + "python3 android/scripts/capture.py collect shot.png\n"))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("device output", result.stdout)

    def test_bundle_device_metadata_cannot_be_replaced_with_an_earlier_run(self):
        recipe = self.capture_recipe() + """python3 - <<'PY'
import json
from pathlib import Path
p=Path('android/build/capture/captures.json')
bundle=json.loads(p.read_text())
bundle['images'][0]['device']['runId']='earlier-run'
p.write_text(json.dumps(bundle))
PY
"""
        commit = self.commit(recipe)
        self.assertNotEqual(0, self.invoke(commit).returncode)
        record = json.loads((self.root / "android/build/capture/run.json").read_text())
        self.assertEqual("failed", record["status"])
        self.assertIn("device metadata", record["error"])

    def test_cancelling_capture_reaps_native_workers_and_retains_diagnostics(self):
        # Use the real adapter and native runner, including their separate process sessions.
        for script in ("run-capture-scenario.sh", "run-native-tests.py"):
            shutil.copyfile(COMMAND.with_name(script), self.root / "android/scripts" / script)
        adb = self.root / "sdk/platform-tools/adb"
        adb.parent.mkdir(parents=True)
        adb.write_text("""#!/usr/bin/env bash
set -euo pipefail
if [[ $1 == devices ]]; then
    printf 'emulator-5554\\tdevice\\n'
else
    echo "device log before cancellation"
    echo "$$" > reader-pid
    exec python3 -c 'import signal; signal.alarm(15); signal.pause()'
fi
""")
        adb.chmod(0o755)
        gradle = self.root / "android/gradlew"
        gradle.write_text("""#!/usr/bin/env python3
import os, signal
signal.alarm(15)
signal.signal(signal.SIGTERM, signal.SIG_IGN)
with open("reader-pid") as reader:
    print(os.environ["RECIPE_PID"], os.getpid(), reader.read().strip(), flush=True)
signal.pause()
""")
        gradle.chmod(0o755)
        # A log pipeline can close the recipe's stdout while the runner is still cleaning up.
        commit = self.commit(
            'export RECIPE_PID=$BASHPID ANDROID_HOME="$PWD/sdk"\n'
            'mkfifo android/reader-pid\n'
            'bash android/scripts/run-capture-scenario.sh "$(dirname "$0")" flow.mp4 '
            '2>&1 | tee "$OKOU_CAPTURE_OUTPUT_DIR/build.log"\n')
        process = subprocess.Popen(
            [sys.executable, "android/scripts/capture.py", "run", "--commit", commit,
             "--driver", commit, "--script", "android/capture/pr-fixture/run.sh"],
            cwd=self.root, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            self.assertTrue(select.select([process.stdout], [], [], 10)[0], "Workers never started")
            recipe_pid, gradle_pid, reader_pid = map(int, process.stdout.readline().split())
            process.send_signal(signal.SIGTERM)
            process.communicate(timeout=10)
            self.assertNotEqual(0, process.returncode)
            for pid in (recipe_pid, gradle_pid, reader_pid):
                with self.assertRaises(ProcessLookupError):
                    os.kill(pid, 0)
            output = self.root / "android/build/capture"
            self.assertEqual("failed", json.loads((output / "run.json").read_text())["status"])
            self.assertEqual("device log before cancellation\n",
                             (output / "logcat/emulator-5554.log").read_text())
        finally:
            if process.poll() is None:
                process.kill()
                process.communicate(timeout=10)


if __name__ == "__main__":
    unittest.main()
