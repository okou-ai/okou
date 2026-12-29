"""Exercise Android test diagnostics and release payload verification."""

import gzip
import json
import os
from pathlib import Path
import runpy
import shlex
import signal
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock
import zipfile

SCRIPTS = Path(__file__).resolve().parent
DEX2OAT_LOG = (
    "12-24 10:00:02.000 100 100 I artd: Running dex2oat: "
    "--compiler-filter=verify --abort-on-hard-verifier-error "
    "--comments=app-name:ai.okou.android,app-version-name:0.36.0\n"
)


class ReleaseDiagnosticsTest(unittest.TestCase):
    def test_shared_transport_requires_one_arm64_library_and_jni_callbacks(self):
        check = runpy.run_path(str(SCRIPTS / "check-release-node.py"))["check_node"]
        with tempfile.TemporaryDirectory() as directory, mock.patch("subprocess.check_output") as dex:
            apk = Path(directory) / "release.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("lib/arm64-v8a/libsqliteJni.so", b"sqlite")
            with self.assertRaisesRegex(ValueError, "Unexpected native"):
                check(apk, "apkanalyzer")
            with zipfile.ZipFile(apk, "a") as archive:
                archive.writestr("lib/arm64-v8a/libokou_node_android.so", b"arm64")
            dex.return_value = ""
            with self.assertRaisesRegex(ValueError, "NodeCall.complete"):
                check(apk, "apkanalyzer")
            callbacks = [
                "complete(J[B)V",
                "initialize(Ljava/lang/Object;)V",
                "request(JJ)Ljava/lang/Object;",
                "begin([B)[B selectRange(JJ)I read()[B write([B)I cancel()V",
                "verifyCertificateChain(",
            ]
            dex.side_effect = callbacks[:3] + ["begin([B)[B read()[B write([B)I cancel()V"]
            with self.assertRaisesRegex(ValueError, "PhoneFileTransfer.selectRange"):
                check(apk, "apkanalyzer")
            dex.side_effect = callbacks[:3] + ["begin([B)[B selectRange(JJ)I read()[B write([B)I"]
            with self.assertRaisesRegex(ValueError, "PhoneFileTransfer.cancel"):
                check(apk, "apkanalyzer")
            dex.side_effect = callbacks
            check(apk, "apkanalyzer")
            with zipfile.ZipFile(apk, "a") as archive:
                archive.writestr("lib/arm64-v8a/libiroh_ffi.so", b"duplicate")
            with self.assertRaisesRegex(ValueError, "Unexpected native"):
                check(apk, "apkanalyzer")

    def test_retrofit_checks_payload_inside_suspend_continuation_and_direct_call(self):
        check = runpy.run_path(str(SCRIPTS / "check-release-api.py"))["check_signatures"]
        names = {
            "retrofit2.Response": "r",
            "retrofit2.Call": "call",
            "retrofit2.http.GET": "x",
            "retrofit2.http.HTTP": "y",
        }
        suspend = """
.method public abstract a(Lc;)Ljava/lang/Object;
    .annotation system Ldalvik/annotation/Signature;
        value = { "(Lc<", "-", "Lr<", "Ljava/util/List<Litem;>;", ">;>;)", "Ljava/lang/Object;" }
    .end annotation
    .annotation runtime Lx;
        value = "/api/items"
    .end annotation
.end method
"""
        binary = """
.method public abstract b()Lcall;
    .annotation system Ldalvik/annotation/Signature;
        value = { "()", "Lcall<", "Lbody;", ">;" }
    .end annotation
.end method
"""

        def with_payload(payload):
            return suspend.replace("Ljava/util/List<Litem;>;", payload) + binary

        check(suspend + binary, names)
        check(with_payload("Ljava/util/Map<Ljava/lang/String;Litem;>;"), names)
        for payload in (
            "Ljava/lang/Object;",
            "Ljava/util/List<Ljava/lang/Object;>;",
            "Ljava/util/List;",
            "Ljava/util/Map;",
            "Ljava/util/List<*>;",
            "Ljava/util/Map<Ljava/lang/String;*>;",
        ):
            with self.subTest(payload=payload), self.assertRaisesRegex(ValueError, "GET /api/items"):
                check(with_payload(payload), names)
        delete = suspend.replace("Lx;", "Ly;").replace(
            'value = "/api/items"', 'method = "DELETE"\n        path = "/api/items"'
        )
        with self.assertRaisesRegex(ValueError, "GET /api/items, DELETE /api/items"):
            check((suspend + delete).replace("Litem;", "Ljava/lang/Object;"), names)
        for broken in (binary.replace("Lbody;", "Ljava/lang/Object;"),
                       binary.replace("Ldalvik/annotation/Signature;", "Lother;")):
            with self.assertRaisesRegex(ValueError, r"b\("):
                check(suspend + broken, names)
        with self.assertRaisesRegex(ValueError, "No CanonicalApi methods"):
            check("", names)

    def test_retrofit_verifies_every_generated_domain_service_interface(self):
        module = runpy.run_path(str(SCRIPTS / "check-release-api.py"))
        main = module["main"]
        services = module["SERVICES"]
        self.assertEqual(
            services,
            (
                "ai.okou.android.api.generated.CanonicalApi",
                "ai.okou.android.api.generated.artifacts.ArtifactsApi",
                "ai.okou.android.api.generated.banking.BankingApi",
                "ai.okou.android.api.generated.browser.BrowserApi",
                "ai.okou.android.api.generated.connectors.ConnectorsApi",
                "ai.okou.android.api.generated.mail.MailApi",
                "ai.okou.android.api.generated.push.PushApi",
                "ai.okou.android.api.generated.remotedevices.RemoteDevicesApi",
                "ai.okou.android.api.generated.settings.SettingsApi",
                "ai.okou.android.api.generated.workflows.WorkflowsApi",
            ),
        )
        suspend = """
.method public abstract a(Lc;)Ljava/lang/Object;
    .annotation system Ldalvik/annotation/Signature;
        value = { "(Lc<", "-", "Lr<", "Litem;", ">;>;)", "Ljava/lang/Object;" }
    .end annotation
    .annotation runtime Lx;
        value = "/api/items"
    .end annotation
.end method
"""
        mapping_lines = [
            *(f"{service} -> a.{letter}:" for service, letter in zip(services, "abcdefghij", strict=True)),
            "retrofit2.Response -> r:",
            "retrofit2.Call -> call:",
            "retrofit2.http.GET -> x:",
        ]
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            mapping = root / "mapping.txt"
            mapping.write_text("\n".join(mapping_lines) + "\n", encoding="utf-8")
            inspected = []
            lock = threading.Lock()
            barrier = threading.Barrier(4)

            def fake_analyzer(argv, text):
                self.assertTrue(text)
                with lock:
                    inspected.append(argv[4])
                if argv[4] in ("a.a", "a.b", "a.c", "a.d"):
                    barrier.wait(timeout=5)
                return suspend

            with mock.patch.dict(os.environ, ANDROID_HOME=str(root)), \
                 mock.patch.object(subprocess, "check_output", side_effect=fake_analyzer):
                main(str(root / "app.apk"), str(mapping))
            self.assertEqual(sorted(inspected), ["a.a", "a.b", "a.c", "a.d", "a.e", "a.f", "a.g", "a.h", "a.i", "a.j"])

            # Fail closed when a generated service has an erased response type.
            def erased_artifacts(argv, text):
                if argv[4] == "a.b":
                    return suspend.replace("Litem;", "Ljava/lang/Object;")
                return suspend

            with mock.patch.dict(os.environ, ANDROID_HOME=str(root)), \
                 mock.patch.object(subprocess, "check_output", side_effect=erased_artifacts), \
                 self.assertRaisesRegex(ValueError, "ArtifactsApi: GET /api/items"):
                main(str(root / "app.apk"), str(mapping))

            # Fail closed when R8 removes a generated service from mapping.txt.
            mapping.write_text("\n".join(mapping_lines[:1] + mapping_lines[10:]) + "\n", encoding="utf-8")
            with mock.patch.dict(os.environ, ANDROID_HOME=str(root)), \
                 self.assertRaisesRegex(
                     ValueError,
                     "ArtifactsApi.*BankingApi.*BrowserApi.*ConnectorsApi.*MailApi.*PushApi.*RemoteDevicesApi.*SettingsApi.*WorkflowsApi",
                 ):
                main(str(root / "app.apk"), str(mapping))

    def test_retrofit_play_channel_checks_aab_dex_and_rejects_banking_api(self):
        module = runpy.run_path(str(SCRIPTS / "check-release-api.py"))
        main = module["main"]
        play_services = module["PLAY_SERVICES"]
        self.assertNotIn(module["BANKING_SERVICE"], play_services)
        self.assertEqual(len(play_services), len(module["SERVICES"]) - 1)
        suspend = """
.method public abstract a(Lc;)Ljava/lang/Object;
    .annotation system Ldalvik/annotation/Signature;
        value = { "(Lc<", "-", "Lr<", "Litem;", ">;>;)", "Ljava/lang/Object;" }
    .end annotation
    .annotation runtime Lx;
        value = "/api/items"
    .end annotation
.end method
"""
        mapping_lines = [
            *(f"{service} -> p.{letter}:" for service, letter in zip(play_services, "abcdefghi", strict=True)),
            "retrofit2.Response -> r:",
            "retrofit2.Call -> call:",
            "retrofit2.http.GET -> x:",
        ]
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            mapping = root / "play-mapping.txt"
            mapping.write_text("\n".join(mapping_lines) + "\n", encoding="utf-8")
            aab = root / "tested-app.aab"
            with zipfile.ZipFile(aab, "w") as archive:
                archive.writestr("base/dex/classes.dex", b"dex-1")
                archive.writestr("base/dex/classes2.dex", b"dex-2")
            inspected = []
            seen_dex = []
            lock = threading.Lock()

            def fake_analyzer(argv, text):
                self.assertTrue(text)
                with zipfile.ZipFile(argv[5]) as temp_apk:
                    entries = sorted(temp_apk.namelist())
                with lock:
                    inspected.append(argv[4])
                    seen_dex.append(entries)
                return suspend

            with mock.patch.dict(os.environ, ANDROID_HOME=str(root)), \
                 mock.patch.object(subprocess, "check_output", side_effect=fake_analyzer):
                main(str(aab), str(mapping), channel="play")
            self.assertEqual(sorted(inspected), [f"p.{letter}" for letter in "abcdefghi"])
            self.assertEqual(seen_dex[0], ["classes.dex", "classes2.dex"])

            # Fail closed if BankingApi leaks into the Play mapping.
            mapping.write_text(
                "\n".join(mapping_lines + [f"{module['BANKING_SERVICE']} -> p.z:"]) + "\n",
                encoding="utf-8",
            )
            with mock.patch.dict(os.environ, ANDROID_HOME=str(root)), \
                 self.assertRaisesRegex(ValueError, "Unexpected Play-excluded Retrofit service.*BankingApi"):
                main(str(aab), str(mapping), channel="play")

    def test_release_smoke_requires_app_owned_auth_surface(self):
        smoke = runpy.run_path(str(SCRIPTS / "release-smoke.py"))

        def surface(xml):
            return smoke["AUTH_HEADINGS"] & smoke["app_labels"](xml)

        self.assertTrue(surface('<hierarchy><node package="ai.okou.android" text="Couldn’t load your session or workspace"/></hierarchy>'))
        self.assertTrue(surface('<hierarchy><node package="ai.okou.android" text="Continue to Okou"/></hierarchy>'))
        self.assertFalse(surface('<hierarchy><node package="ai.okou.android" text="Okou"/></hierarchy>'))
        self.assertFalse(surface('<hierarchy><node package="com.android.launcher3" text="Continue to Okou"/></hierarchy>'))
        self.assertFalse(surface('<hierarchy><node package="ai.okou.android" text=""/></hierarchy>'))
        self.assertFalse(surface('<hierarchy>'))

    def test_platform_launch_timeout_still_requires_fresh_ui_on_each_launch(self):
        run_launch = runpy.run_path(str(SCRIPTS / "release-smoke.py"))["run_launch"]
        component = "ai.okou.android/.MainActivity"
        emulator = mock.Mock()
        emulator.poll.return_value = None

        def elapse(seconds):
            clock.return_value += seconds

        launches = 0
        screenshot = b"\x89PNG\r\n\x1a\nfixture"

        def device(*args, **options):
            nonlocal launches
            if args[:3] == ("shell", "am", "force-stop"):
                return subprocess.CompletedProcess(args, 0, "", "")
            if args[:3] == ("shell", "am", "start"):
                launches += 1
                output = (
                    f"Status: timeout\nLaunchState: UNKNOWN (-1)\nActivity: {component}\n"
                    f"WaitTime: {11542 if launches == 1 else 10200}\nComplete\n"
                )
                return subprocess.CompletedProcess(args, 0, output, "")
            if args[:1] == ("shell",) and "uiautomator dump" in args[1]:
                if launches == 2:
                    return subprocess.CompletedProcess(args, 1, "", "UI hierarchy unavailable")
                return subprocess.CompletedProcess(args, 0, "", "")
            if args[:2] == ("exec-out", "cat"):
                self.assertEqual(launches, 1)
                xml = '<hierarchy><node package="ai.okou.android" text="Continue to Okou"/></hierarchy>'
                return subprocess.CompletedProcess(args, 0, xml, "")
            self.assertEqual(options["timeout"], 5)
            if args[:2] == ("shell", "dumpsys"):
                raise subprocess.TimeoutExpired(args, 5)
            self.assertEqual(args, ("exec-out", "screencap", "-p"))
            self.assertFalse(options["text"])
            return subprocess.CompletedProcess(args, 0, screenshot, b"")

        with tempfile.TemporaryDirectory() as temporary, \
             mock.patch.object(time, "monotonic", return_value=0) as clock, \
             mock.patch.object(time, "sleep", side_effect=elapse):
            cold_start = Path(temporary) / "cold-start"
            relaunch = Path(temporary) / "relaunch"
            run_launch(device, emulator, cold_start, "cold start", (), component, "0.36.0", channel="play")
            with self.assertRaisesRegex(TimeoutError, "relaunch auth surface"):
                run_launch(device, emulator, relaunch, "relaunch", (), component, "0.36.0", channel="play")
            self.assertEqual(launches, 2)
            self.assertIn("WaitTime: 11542", (cold_start / "launcher.txt").read_text())
            self.assertIn("Continue to Okou", (cold_start / "ui.xml").read_text())
            outcome = json.loads((cold_start / "launch-outcome.json").read_text())
            self.assertEqual(outcome["observedSurface"], "signed-out")
            self.assertIn("WaitTime: 10200", (relaunch / "launcher.txt").read_text())
            self.assertIn("UI hierarchy unavailable", (relaunch / "ui-probe.txt").read_text())
            self.assertFalse((relaunch / "ui.xml").exists())
            self.assertEqual((relaunch / "screen.png").read_bytes(), screenshot)

    def test_launcher_errors_are_fatal_before_the_ui_probe(self):
        run_launch = runpy.run_path(str(SCRIPTS / "release-smoke.py"))["run_launch"]
        for code, output in ((255, "Status: timeout\n"), (0, "Error: Activity not started\n")):
            with self.subTest(code=code), tempfile.TemporaryDirectory() as temporary:
                def device(*args, **options):
                    if args[:3] == ("shell", "am", "start"):
                        return subprocess.CompletedProcess(args, code, output, "")
                    if args[:2] == ("exec-out", "screencap"):
                        return subprocess.CompletedProcess(args, 0, b"\x89PNG\r\n\x1a\nfixture", b"")
                    return subprocess.CompletedProcess(args, 0, "", "")

                evidence = Path(temporary) / "cold-start"
                with self.assertRaisesRegex(RuntimeError, "Launcher failed"):
                    run_launch(device, None, evidence, "cold start", (), "ai.okou.android/.MainActivity", "0.36.0")
                self.assertIn(output, (evidence / "launcher.txt").read_text())
                self.assertTrue((evidence / "screen.png").exists())

    def test_required_update_reports_the_recorded_floor_and_respects_the_expected_surface(self):
        run_launch = runpy.run_path(str(SCRIPTS / "release-smoke.py"))["run_launch"]
        version = "0.36.0"
        minimum = "0.37.2"
        component = "ai.okou.android/.MainActivity"
        hierarchy = """<hierarchy>
          <node package="ai.okou.android" text="Update Okou to continue"/>
          <node package="ai.okou.android" text="Installed"/>
          <node package="ai.okou.android" text="0.36.0"/>
          <node package="ai.okou.android" text="Available"/>
          <node package="ai.okou.android" text="0.40.0"/>
        </hierarchy>"""
        screenshot = b"\x89PNG\r\n\x1a\nfixture"

        def check_once(_emulator, check, description, _seconds):
            if not check():
                self.fail(f"Unexpected timeout waiting for {description}")

        def device(*args, **options):
            if args[:2] == ("exec-out", "cat"):
                output = hierarchy
            elif args[:4] == ("shell", "su", "0", "cat"):
                self.assertTrue(args[-1].endswith("/no_backup/updates/state.json"))
                output = json.dumps({"installedVersion": version, "blocked": True, "minimum": minimum})
            elif args[:3] == ("shell", "am", "start"):
                output = "Status: ok"
            elif args[:2] == ("exec-out", "screencap"):
                self.assertFalse(options["text"])
                return subprocess.CompletedProcess(args, 0, screenshot, b"")
            else:
                output = ""
            return subprocess.CompletedProcess(args, 0, output, "")

        run_launch.__globals__["wait_until"] = check_once
        with tempfile.TemporaryDirectory() as temporary:
            evidence = Path(temporary)
            unexpected = evidence / "cold-start"
            with self.assertRaisesRegex(RuntimeError, r"0\.36\.0.*minimum supported version: 0\.37\.2"):
                run_launch(device, None, unexpected, "cold start", (), component, version)
            self.assertEqual((unexpected / "screen.png").read_bytes(), screenshot)
            self.assertEqual((unexpected / "ui.xml").read_text(), hierarchy)
            expected = evidence / "required-update"
            run_launch(device, None, expected, "mandatory update", (), component, version, expected_minimum=minimum)
            for path, expected_surface in ((unexpected, "signed-out"), (expected, "mandatory-update")):
                self.assertEqual(json.loads((path / "launch-outcome.json").read_text()), {
                    "testedVersion": version,
                    "expectedSurface": expected_surface,
                    "observedSurface": "mandatory-update",
                    "minimumSupportedVersion": minimum,
                })

    def test_play_required_update_datastore_codec_and_launch_surface(self):
        import base64
        smoke = runpy.run_path(str(SCRIPTS / "release-smoke.py"))
        version = "0.213.2"
        encoded = smoke["encode_play_blocked_version"](version)
        self.assertEqual(smoke["decode_play_blocked_version"](encoded), version)
        self.assertIsNone(smoke["decode_play_blocked_version"](b"\xff\xff"))

        run_launch = smoke["run_launch"]
        hierarchy = f"""<hierarchy>
          <node package="ai.okou.android" text="Update Okou to continue"/>
          <node package="ai.okou.android" text="Installed"/>
          <node package="ai.okou.android" text="{version}"/>
        </hierarchy>"""

        def check_once(_emulator, check, description, _seconds):
            if not check():
                self.fail(f"Unexpected timeout waiting for {description}")

        def device(*args, **_options):
            if args[:2] == ("exec-out", "cat"):
                output = hierarchy
            elif args[:4] == ("shell", "su", "0", "base64"):
                self.assertTrue(args[-1].endswith("/no_backup/play-updates.preferences_pb"))
                output = base64.b64encode(encoded).decode("ascii") + "\n"
            elif args[:3] == ("shell", "am", "start"):
                output = "Status: ok"
            else:
                output = ""
            return subprocess.CompletedProcess(args, 0, output, "")

        run_launch.__globals__["wait_until"] = check_once
        with tempfile.TemporaryDirectory() as temporary:
            evidence = Path(temporary) / "required-update"
            run_launch(
                device, None, evidence, "mandatory update", (), "ai.okou.android/.MainActivity",
                version, expected_required=True, channel="play",
            )
            self.assertEqual(json.loads((evidence / "launch-outcome.json").read_text()), {
                "testedVersion": version,
                "expectedSurface": "mandatory-update",
                "observedSurface": "mandatory-update",
                "minimumSupportedVersion": None,
            })

    def test_verify_all_classes_enforces_abort_flag_restores_prop_and_fails_closed(self):
        smoke = runpy.run_path(str(SCRIPTS / "release-smoke.py"))
        verify = smoke["verify_all_classes"]
        expected_filters = smoke["ART_VERIFY_LOGCAT_FILTERS"]
        expected_timeout = smoke["LOGCAT_TIMEOUT"]
        self.assertEqual(expected_filters[-1], "*:S")
        self.assertIn("OkouReleaseSmoke:V", expected_filters)
        self.assertIn("artd:V", expected_filters)
        self.assertIn("dex2oat64:V", expected_filters)

        marker_line = "12-24 10:00:02.000 100 100 I OkouReleaseSmoke: {marker}\n"
        verified = marker_line + DEX2OAT_LOG
        rejection = "12-24 10:00:02.000 101 101 W dex2oat64: Verifier rejected class uz1: bad\n"
        vdex_command = DEX2OAT_LOG.replace("--compiler-filter", "--input-vdex-fd=13 --compiler-filter")
        stale = DEX2OAT_LOG + "".join(f"12-24 10:00:03.{i:03d} 100 100 I artd: noise-{i}\n" for i in range(80))
        missing_proof = "did not confirm --compiler-filter=verify"

        # In a pair, the first dump was interrupted and the second is the complete retry.
        for mode, reads, failure in (
            ("empty-prop", [verified], None),
            ("multi-prop", [verified], None),
            ("setprop-ignored", [], "Failed to apply"),
            ("compile-fail", [verified], "verification failed (exit 1)"),
            ("logcat-nonzero", [verified], "logcat failed (exit 1)"),
            ("logcat-timeout", [], "Timed out reading ART verification logcat"),
            ("missing-marker", [stale], "missing from logcat"),
            ("pre-marker-only", [DEX2OAT_LOG + marker_line], missing_proof),
            ("missing-flag-proof", [verified.replace("--abort-on-hard-verifier-error", "")], missing_proof),
            ("wrong-package-proof", [verified.replace("ai.okou.android", "com.other.app")], missing_proof),
            ("rejected", [verified + rejection], "ART verifier rejected"),
            ("reused-input-vdex", [marker_line + vdex_command], "reused an existing vdex"),
            ("pre-marker-rejection", [rejection + verified, verified], None),
            ("interrupted-rejection", [verified + rejection, verified], "ART verifier rejected"),
            ("interrupted-vdex", [verified + vdex_command, verified], "reused an existing vdex"),
            ("stale-retry", [verified, verified.format(marker="old")], "missing from logcat"),
            ("marker-only-retry", [verified, marker_line], missing_proof),
        ):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as temporary:
                artifacts = Path(temporary)
                initial_prop = "" if mode == "empty-prop" else "existing-flag --other"
                prop = initial_prop
                setprop_history = []
                marker_seen = []
                commands = []

                def device(*args, **options):
                    nonlocal prop
                    commands.append(args)
                    if args == ("shell", "getprop", "dalvik.vm.dex2oat-flags"):
                        return subprocess.CompletedProcess(args, 0, prop + "\n", "")
                    if args[:4] == ("shell", "su", "0", "setprop") and args[4] == "dalvik.vm.dex2oat-flags":
                        raw_arg = args[5]
                        setprop_history.append(raw_arg)
                        parsed = shlex.split(raw_arg)
                        self.assertEqual(len(parsed), 1, f"Expected single shell-quoted arg, got {raw_arg!r}")
                        if mode != "setprop-ignored":
                            prop = parsed[0]
                        return subprocess.CompletedProcess(args, 0, "", "")
                    if args == ("shell", "cmd", "package", "delete-dexopt", "ai.okou.android"):
                        return subprocess.CompletedProcess(args, 0, "Freed 655152 bytes\n", "")
                    if args == ("logcat", "-b", "main", "-b", "system", "-G", "2M"):
                        self.assertEqual(options.get("check"), False)
                        return subprocess.CompletedProcess(args, 0, "", "")
                    if args[:3] == ("shell", "log", "-t"):
                        marker_seen.append(args[4])
                        return subprocess.CompletedProcess(args, 0, "", "")
                    if args == ("shell", "cmd", "package", "compile", "-m", "verify", "-f", "ai.okou.android"):
                        if mode == "compile-fail":
                            return subprocess.CompletedProcess(args, 1, "Failure\n", "dex2oat exited 1\n")
                        return subprocess.CompletedProcess(args, 0, "Success\n", "")
                    raise AssertionError(f"Unexpected adb call: {args}")

                def logcat(*args, timeout):
                    self.assertEqual(args, ("-v", "threadtime", "-b", "main", "-b", "system", *expected_filters))
                    self.assertEqual(timeout, expected_timeout)
                    marker = marker_seen[-1]
                    if mode == "logcat-timeout":
                        raise subprocess.TimeoutExpired(
                            ["adb", "logcat", "-d", *args],
                            expected_timeout,
                            output=b"12-24 10:00:00.000 100 100 I artd: partial\n",
                            stderr=b"adb: logcat stalled\n",
                        )
                    output = reads[-1].format(marker=marker)
                    if mode == "logcat-nonzero":
                        return [subprocess.CompletedProcess(args, 1, output, "read: unexpected EOF!\n")]
                    dumps = []
                    if len(reads) == 2:
                        dumps.append(subprocess.CompletedProcess(args, 255, reads[0].format(marker=marker), ""))
                    dumps.append(subprocess.CompletedProcess(args, 0, output, ""))
                    return dumps

                if failure is None:
                    verify(device, logcat, artifacts)
                    report = (artifacts / "art-verify.txt").read_text(encoding="utf-8")
                    self.assertIn("--abort-on-hard-verifier-error", report)
                    self.assertIn("logcat resize exit: 0", report)
                    self.assertIn("logcat exit: 0", report)
                    delete_idx = commands.index(("shell", "cmd", "package", "delete-dexopt", "ai.okou.android"))
                    resize_idx = commands.index(("logcat", "-b", "main", "-b", "system", "-G", "2M"))
                    marker_idx = next(i for i, cmd in enumerate(commands) if cmd[:3] == ("shell", "log", "-t"))
                    compile_idx = commands.index(("shell", "cmd", "package", "compile", "-m", "verify", "-f", "ai.okou.android"))
                    self.assertLess(delete_idx, resize_idx)
                    self.assertLess(resize_idx, marker_idx)
                    self.assertLess(marker_idx, compile_idx)
                else:
                    with self.assertRaises(RuntimeError) as error_ctx:
                        verify(device, logcat, artifacts)
                    message = str(error_ctx.exception)
                    self.assertIn(failure, message)
                    if mode != "setprop-ignored":
                        report = (artifacts / "art-verify.txt").read_text(encoding="utf-8")
                        self.assertIn("Freed 655152 bytes", report)
                        self.assertIn("compile exit:", report)
                    if mode == "missing-marker":
                        self.assertIn("logcat exit: 0", report)
                        self.assertIn("logcat filtered lines: 81", report)
                        self.assertIn("lines omitted", report)
                        self.assertIn("noise-0", report)
                        self.assertIn("noise-79", report)
                        self.assertNotIn("noise-40", report)
                    elif mode == "logcat-nonzero":
                        self.assertIn("read: unexpected EOF!", message)
                        self.assertIn("logcat exit: 1", report)
                        self.assertIn("read: unexpected EOF!", report)
                    elif mode == "logcat-timeout":
                        self.assertIn(f"logcat exit: timeout after {expected_timeout}s", report)
                        self.assertIn("adb: logcat stalled", report)
                        self.assertIn("artd: partial", report)
                expected_target = f"{initial_prop} --abort-on-hard-verifier-error".strip()
                self.assertEqual(setprop_history[0], shlex.quote(expected_target))
                self.assertEqual(setprop_history[-1], shlex.quote(initial_prop))
                if mode != "setprop-ignored":
                    self.assertEqual(prop, initial_prop)

    def test_install_package_builds_and_installs_device_matched_play_splits(self):
        smoke = runpy.run_path(str(SCRIPTS / "release-smoke.py"))
        install = smoke["install_package"]
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            aab = root / "tested-app.aab"
            aab.write_bytes(b"aab")
            installed = []
            observed_pass_paths = []

            def device(*args, **_options):
                if args == ("shell", "getprop", "ro.product.cpu.abilist"):
                    return subprocess.CompletedProcess(args, 0, "x86_64,arm64-v8a\n", "")
                if args == ("shell", "getprop", "ro.build.version.sdk"):
                    return subprocess.CompletedProcess(args, 0, "35\n", "")
                if args == ("shell", "getprop", "ro.sf.lcd_density"):
                    return subprocess.CompletedProcess(args, 0, "420\n", "")
                if args == ("shell", "getprop", "persist.sys.locale"):
                    return subprocess.CompletedProcess(args, 0, "en-US\n", "")
                if args[0] == "install-multiple":
                    installed.extend(Path(p).name for p in args[1:])
                    return subprocess.CompletedProcess(args, 0, "Success\n", "")
                raise AssertionError(f"Unexpected adb call: {args}")

            def fake_bundletool(argv, **_options):
                self.assertEqual(argv[:4], ["java", "-jar", str(root / "bundletool.jar"), "build-apks"])
                out_arg = next(a for a in argv if a.startswith("--output="))
                spec_arg = next(a for a in argv if a.startswith("--device-spec="))
                ks_pass_arg = next(a for a in argv if a.startswith("--ks-pass="))
                key_pass_arg = next(a for a in argv if a.startswith("--key-pass="))
                self.assertTrue(ks_pass_arg.startswith("--ks-pass=file:"), ks_pass_arg)
                self.assertTrue(key_pass_arg.startswith("--key-pass=file:"), key_pass_arg)
                self.assertNotIn("secret", " ".join(argv))
                pass_file = Path(ks_pass_arg.removeprefix("--ks-pass=file:"))
                self.assertEqual(pass_file, Path(key_pass_arg.removeprefix("--key-pass=file:")))
                self.assertEqual(pass_file.stat().st_mode & 0o777, 0o600)
                self.assertEqual(pass_file.read_text(encoding="utf-8"), "secret\n")
                observed_pass_paths.append(pass_file)
                spec = json.loads(Path(spec_arg.split("=", 1)[1]).read_text())
                self.assertEqual(spec["supportedAbis"], ["x86_64", "arm64-v8a"])
                self.assertEqual(spec["screenDensity"], 420)
                self.assertEqual(spec["sdkVersion"], 35)
                with zipfile.ZipFile(out_arg.split("=", 1)[1], "w") as apks:
                    apks.writestr("splits/base-master.apk", b"base")
                    apks.writestr("splits/base-x86_64.apk", b"x86_64")
                    apks.writestr("splits/base-xxhdpi.apk", b"xxhdpi")
                return subprocess.CompletedProcess(argv, 0, "", "")

            with mock.patch.dict(os.environ, OKOU_RELEASE_KEYSTORE_PASSWORD="secret"), \
                 mock.patch.object(subprocess, "run", side_effect=fake_bundletool):
                install(
                    device, aab, root,
                    bundletool=root / "bundletool.jar",
                    keystore=root / "test.p12",
                    key_alias="release-test",
                )
            self.assertEqual(len(observed_pass_paths), 1)
            self.assertFalse(observed_pass_paths[0].exists())
            self.assertEqual(installed, ["base-master.apk", "base-x86_64.apk", "base-xxhdpi.apk"])
            splits_json = json.loads((root / "installed-splits.json").read_text())
            self.assertEqual([entry["name"] for entry in splits_json], installed)

    def test_release_smoke_leaves_a_competing_emulator_untouched(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            scripts = {
                "cmdline-tools/17093898/bin/avdmanager": "#!/bin/sh\nexit 0\n",
                "emulator/emulator": "#!/bin/sh\nexec sleep 60\n",
                "platform-tools/adb": '''#!/usr/bin/env python3
import os
from pathlib import Path
import sys

args = sys.argv[1:]
if args == ['devices']:
    print('List of devices attached')
elif args == ['devices', '-l']:
    print('List of devices attached\\nemulator-5580\\tdevice transport_id:41')
elif args[:3] == ['-t', '41', 'shell'] and args[3].startswith('getprop ro.boot.qemu.avd_name'):
    print('other-avd\\n1')
elif args == ['-s', 'emulator-5580', 'shell', 'getprop', 'sys.boot_completed']:
    print('1')
else:
    with (Path(os.environ['ANDROID_HOME']) / 'unexpected-adb').open('a') as log:
        print(' '.join(args), file=log)
    sys.exit(2)
''',
            }
            for filename, script in scripts.items():
                path = root / filename
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(script)
                path.chmod(0o755)

            result = subprocess.run(
                [sys.executable, str(SCRIPTS / "release-smoke.py"), str(root / "test.apk"), str(root), "0.36.0"],
                env=dict(os.environ, ANDROID_HOME=str(root)), capture_output=True, text=True, timeout=15,
            )
            unexpected = root / "unexpected-adb"
            self.assertFalse(unexpected.exists(), unexpected.read_text() if unexpected.exists() else "")
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("belongs to a different AVD", result.stderr)

    def test_release_smoke_stops_before_install_if_ipv6_isolation_fails(self):
        smoke = runpy.run_path(str(SCRIPTS / "release-smoke.py"))
        run = smoke["run"]
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            avd = root / "owned-avd"
            firewalls = []

            def command(argv, **_options):
                if argv[0].name == "avdmanager":
                    return subprocess.CompletedProcess(argv, 0, "", "")
                args = tuple(argv[1:])
                responses = {
                    ("devices",): "",
                    ("devices", "-l"): "emulator-5580\tdevice transport_id:41",
                }
                if args in responses:
                    return subprocess.CompletedProcess(argv, 0, responses[args], "")
                self.assertEqual(args[:2], ("-t", "41"))
                if args[2] == "shell" and args[3].startswith("getprop "):
                    return subprocess.CompletedProcess(argv, 0, "owned-avd\n1\nf2758ed9-e92a-428a-b842-3e88006fc801\n", "")
                if args[2:5] == ("shell", "su", "0"):
                    tool = args[5]
                    self.assertEqual(args[6:], ("-w", "5", "-I", "OUTPUT", "!", "-o", "lo", "-j", "REJECT"))
                    firewalls.append(tool)
                    if tool == "ip6tables":
                        return subprocess.CompletedProcess(argv, 1, "", "fixture IPv6 failure")
                    return subprocess.CompletedProcess(argv, 0, "", "")
                if args[2] == "logcat":
                    return subprocess.CompletedProcess(argv, 0, "", "")
                self.fail(f"Unexpected ADB command: {args}")

            with mock.patch.dict(os.environ, ANDROID_HOME=str(root)), \
                 mock.patch.object(subprocess, "run", side_effect=command), \
                 mock.patch.object(subprocess, "Popen") as emulator:
                emulator.return_value.poll.return_value = None
                with self.assertRaisesRegex(RuntimeError, "fixture IPv6 failure"):
                    run(root / "test.apk", root, avd, "0.36.0")
                emulator.return_value.terminate.assert_called_once()
            self.assertEqual(firewalls, ["iptables", "ip6tables"])
            self.assertFalse((root / "cold-start").exists())

    def test_interrupted_logcat_stays_on_the_original_boot_and_preserves_failures(self):
        run = runpy.run_path(str(SCRIPTS / "release-smoke.py"))["run"]
        real_run, real_popen = subprocess.run, subprocess.Popen
        boot_id = "f2758ed9-e92a-428a-b842-3e88006fc801"
        for fault, failure in (
            ("empty", None),
            ("partial", None),
            ("transport lost during probe", None),
            ("reboot", "boot ID changed"),
            ("disconnect again", "logcat failed"),
            ("app crash", "Release app crashed"),
            ("cleanup timeout", "crash buffer unavailable"),
        ):
            with self.subTest(fault=fault), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                (root / "boot-id").write_text(boot_id)
                dumps = []
                crash_dumps = []
                cleanup_dumps = []
                writes = []
                flags = marker = ""
                stale = fault == "transport lost during probe"

                def elapse(seconds):
                    clock.return_value += seconds

                def command(argv, **options):
                    nonlocal flags, marker, stale
                    args = argv[1:]
                    transport = "42" if dumps and not stale else "41"
                    if args == ["devices"]:
                        return subprocess.CompletedProcess(argv, 0, "", "")
                    if args == ["devices", "-l"]:
                        return subprocess.CompletedProcess(argv, 0, f"emulator-5580 device transport_id:{transport}\n", "")
                    self.assertEqual(args[:2], ["-t", transport])
                    args = args[2:]
                    output = ""
                    if args[0] == "shell" and args[1].startswith("getprop "):
                        if dumps and stale:
                            # The listed ID disappears before the shell starts. ADB waits for that ID.
                            stale = False
                            elapse(options["timeout"])
                            raise subprocess.TimeoutExpired(argv, options["timeout"])
                        current = "a2758ed9-e92a-428a-b842-3e88006fc801" if dumps and fault == "reboot" else boot_id
                        output = f"{root.name}\n1\n{current}\n"
                    elif args[:4] == ["shell", "cmd", "package", "list"]:
                        output = "package:android\n"
                    elif args[0] == "install":
                        writes.append("install")
                    elif args[:4] == ["shell", "su", "0", "setprop"]:
                        flags = shlex.split(args[-1])[0]
                    elif args[:2] == ["shell", "getprop"]:
                        output = flags
                    elif args[:2] == ["shell", "log"]:
                        marker = args[-1]
                    elif args[:4] == ["shell", "cmd", "package", "compile"]:
                        writes.append("compile")
                        output = "Success"
                    elif args[:2] == ["logcat", "-d"] and "artd:V" in args:
                        dumps.append(transport)
                        self.assertLessEqual(len(dumps), 2)
                        if len(dumps) == 1 and fault == "partial":
                            # Let subprocess decode a stream cut in the middle of a UTF-8 character.
                            script = (
                                "import sys\n"
                                "sys.stdout.buffer.write(b'old entry\\n' * 222 + b'\\xe6')\n"
                                "sys.exit(255)"
                            )
                            with mock.patch.object(subprocess, "Popen", real_popen):
                                return real_run([sys.executable, "-c", script], **options)
                        if len(dumps) == 1 or fault == "disconnect again":
                            return subprocess.CompletedProcess(argv, 255, "", "")
                        output = f"OkouReleaseSmoke: {marker}\n" + DEX2OAT_LOG
                    elif args == ["logcat", "-d", "-b", "crash"]:
                        crash_dumps.append(transport)
                        if fault == "app crash" and len(crash_dumps) == 1:
                            return subprocess.CompletedProcess(argv, 255, "Process: ai.okou.android, PID: 3412\n", "")
                        if fault == "cleanup timeout":
                            return subprocess.CompletedProcess(argv, 1, "", "crash buffer unavailable")
                    elif args[:2] == ["logcat", "-d"] and fault == "cleanup timeout":
                        cleanup_dumps.append(transport)
                        if len(cleanup_dumps) == 1:
                            return subprocess.CompletedProcess(argv, 255, "first diagnostic\n", "stream closed\n")
                        raise subprocess.TimeoutExpired(
                            argv, options["timeout"], output=b"partial dump\n", stderr=b"waiting for device\n",
                        )
                    elif args[:4] == ["shell", "cmd", "package", "resolve-activity"]:
                        output = "ai.okou.android/.MainActivity"
                    elif args[:3] == ["shell", "am", "start"]:
                        writes.append("launch")
                        output = "Status: ok"
                    elif args[:2] == ["exec-out", "cat"]:
                        update = (root / "required-update-fixture.json").exists()
                        labels = ["Update Okou to continue", "Installed", "0.36.0"] if update else ["Continue to Okou"]
                        nodes = "".join(f'<node package="ai.okou.android" text="{label}"/>' for label in labels)
                        output = f"<hierarchy>{nodes}</hierarchy>"
                    elif args[:4] == ["shell", "su", "0", "cat"]:
                        output = (root / "required-update-fixture.json").read_text()
                    return subprocess.CompletedProcess(argv, 0, output, "")

                with mock.patch.dict(os.environ, ANDROID_HOME=temp), \
                     mock.patch.object(time, "monotonic", return_value=0) as clock, \
                     mock.patch.object(time, "sleep", side_effect=elapse), \
                     mock.patch.object(subprocess, "run", side_effect=command), \
                     mock.patch.object(subprocess, "Popen") as emulator:
                    emulator.return_value.poll.return_value = None
                    if failure:
                        with self.assertRaisesRegex(RuntimeError, failure):
                            run(root / "test.apk", root, root, "0.36.0", resume=True)
                    else:
                        run(root / "test.apk", root, root, "0.36.0", resume=True)
                        self.assertTrue((root / "required-update/launch-outcome.json").exists())
                launches = 0 if fault in ("reboot", "disconnect again") else 3
                self.assertEqual(writes, ["install", "compile"] + ["launch"] * launches)
                self.assertEqual(dumps, ["41"] if fault == "reboot" else ["41", "42"])
                self.assertTrue((root / "art-verify.txt").exists())
                if fault == "app crash":
                    self.assertEqual(crash_dumps, ["42", "42"])
                    self.assertIn("Process: ai.okou.android, PID: 3412", (root / "release-smoke-logcat.log").read_text())
                if fault == "cleanup timeout":
                    self.assertEqual(crash_dumps, ["42"])
                    self.assertEqual(cleanup_dumps, ["42", "42"])
                    diagnostics = (root / "release-smoke-logcat.log").read_text()
                    self.assertIn("first diagnostic\nstream closed", diagnostics)
                    self.assertIn("partial dump\nwaiting for device", diagnostics)

    def test_quick_boot_discards_stale_devices_but_never_retries_an_install_failure(self):
        module = runpy.run_path(str(SCRIPTS / "release-smoke.py"))
        smoke = module["smoke"]
        boot_id = "f2758ed9-e92a-428a-b842-3e88006fc801"
        for fault, expected_boots, failure in (
            ("none", 1, "install failed"),
            ("different boot", 2, "install failed"),
            ("installed", 2, "install failed"),
            ("wakeup", 2, "install failed"),
            ("isolation", 1, "isolation failed"),
            ("both wakeups", 2, "Broken pipe"),
        ):
            with self.subTest(fault=fault), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                home = module["release_avd"].device_home(root)
                home.mkdir()
                (root / "ready").write_text("ready")
                (home / "boot-id").write_text("old" if fault == "different boot" else boot_id)
                boots = []
                installs = []

                def start(argv, **_options):
                    if boots:
                        self.assertTrue(boots[-1].terminate.called)
                        self.assertFalse(home.exists())
                        self.assertFalse((root / "ready").exists())
                    process = mock.Mock()
                    process.name = argv[argv.index("-avd") + 1]
                    process.poll.return_value = None
                    boots.append(process)
                    return process

                def command(argv, **_options):
                    if argv[0].name == "avdmanager" or argv[1:] == ["devices"]:
                        return subprocess.CompletedProcess(argv, 0, "", "")
                    if argv[1:] == ["devices", "-l"]:
                        return subprocess.CompletedProcess(argv, 0, "emulator-5580 device transport_id:41\n", "")
                    self.assertEqual(argv[1:3], ["-t", "41"])
                    args = argv[3:]
                    if args[0] == "install":
                        installs.append(boots[-1].name)
                        return subprocess.CompletedProcess(argv, 1, "", "install failed")
                    if args[:4] == ["shell", "su", "0", "ip6tables"] and fault == "isolation":
                        return subprocess.CompletedProcess(argv, 1, "", "isolation failed")
                    if args == ["shell", "input", "keyevent", "KEYCODE_WAKEUP"] and (
                        fault == "both wakeups" or (fault == "wakeup" and len(boots) == 1)
                    ):
                        return subprocess.CompletedProcess(
                            argv, 1, "", "Failure calling service input: Broken pipe (32)",
                        )
                    if args[0] == "shell" and args[1].startswith("getprop "):
                        result = f"{boots[-1].name}\n1\n{boot_id}\n"
                    elif args[0] == "logcat":
                        result = f"diagnostics from boot {len(boots)}\n"
                    elif args[:4] == ["shell", "cmd", "package", "list"]:
                        result = "package:android\n"
                        if fault == "installed":
                            result += "package:ai.okou.android\n"
                    else:
                        result = ""
                    return subprocess.CompletedProcess(argv, 0, result, "")

                with mock.patch.dict(os.environ, ANDROID_HOME=temp), \
                     mock.patch.object(subprocess, "run", side_effect=command), \
                     mock.patch.object(subprocess, "Popen", side_effect=start):
                    with self.assertRaisesRegex(RuntimeError, failure):
                        smoke(root / "test.apk", root, "0.36.0", root)
                self.assertEqual(len(boots), expected_boots)
                if failure == "install failed":
                    self.assertEqual(installs, [boots[-1].name])
                    self.assertEqual(installs[0] == home.name, fault == "none")
                else:
                    self.assertEqual(installs, [])
                if fault == "wakeup":
                    logs = (root / "release-smoke-logcat.log").read_text()
                    self.assertIn("diagnostics from boot 1", logs)
                    self.assertIn("diagnostics from boot 2", logs)
                self.assertTrue(boots[-1].terminate.called)

    def test_native_gate_rejects_incomplete_failed_and_skipped_results(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "test-result-exit-code.txt").write_text("0")
            command = [sys.executable, str(SCRIPTS / "check-native-results.py"), str(root), "2"]
            cases = (
                '<testcase classname="Native" name="one" time="1.2"/>'
                '<testcase classname="Native" name="two" time="2.3"/>'
            )
            report = root / "TEST-pixel2Api35.xml"
            report.write_text(f'<testsuites tests="2">{cases}</testsuites>')
            result = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("total 3.50s", result.stdout)
            for content in (f'<testsuites>{cases.replace("two", "one")}</testsuites>',
                            '<testsuites><testcase classname="Native" name="one" time="1.0"/></testsuites>',
                            '<testsuites><testcase classname="Native" name="one"/><testcase classname="Native" name="two" time="1.0"/></testsuites>',
                            '<testsuites><testcase classname="Native" name="one" time="-1"/><testcase classname="Native" name="two" time="1.0"/></testsuites>',
                            '<testsuites><testcase classname="Native" name="one" time="nan"/><testcase classname="Native" name="two" time="1.0"/></testsuites>',
                            f'<testsuites skipped="1">{cases}</testsuites>',
                            f'<testsuites>{cases}<failure>crashed</failure></testsuites>',
                            f'<!DOCTYPE testsuites [<!ENTITY x "expanded">]><testsuites>{cases}</testsuites>',
                            f'<!DOCTYPE testsuites SYSTEM "file:///etc/passwd"><testsuites>{cases}</testsuites>'):
                report.write_text(content)
                self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)

    def test_native_gate_warns_above_target_and_rejects_cases_over_duration_limit(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "test-result-exit-code.txt").write_text("0")
            report = root / "TEST-pixel2Api35.xml"
            command = [sys.executable, str(SCRIPTS / "check-native-results.py"), str(root), "2"]
            report.write_text(
                '<testsuite>'
                '<testcase classname="ai.okou.android.SlowTest" name="warm" time="24.5"/>'
                '<testcase classname="ai.okou.android.FastTest" name="fast" time="3.25"/>'
                '</testsuite>'
            )
            result = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("::warning::Native case ai.okou.android.SlowTest.warm took 24.50s", result.stdout)

            report.write_text(
                '<testsuite>'
                '<testcase classname="ai.okou.android.SlowTest" name="tooSlow" time="30.01"/>'
                '<testcase classname="ai.okou.android.FastTest" name="fast" time="3.25"/>'
                '</testsuite>'
            )
            failed = subprocess.run(command, capture_output=True, text=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertIn("30.0s limit", failed.stderr)
            self.assertIn("tooSlow=30.01s", failed.stderr)

            relaxed = [
                sys.executable,
                str(SCRIPTS / "check-native-results.py"),
                "--max-case-seconds",
                "35",
                str(root),
                "2",
            ]
            allowed = subprocess.run(relaxed, capture_output=True, text=True)
            self.assertEqual(allowed.returncode, 0, allowed.stderr)

    def test_native_gate_requires_all_shards_with_distinct_passing_cases(self):
        with tempfile.TemporaryDirectory() as temporary:
            shards = [Path(temporary) / f"shard-{index}" for index in range(3)]
            command = [sys.executable, str(SCRIPTS / "check-native-results.py"),
                       str(shards[0]), "3", str(shards[1]), str(shards[2])]
            for index, directory in enumerate(shards):
                directory.mkdir()
                (directory / "test-result-exit-code.txt").write_text("0")
                (directory / "TEST-pixel2Api35.xml").write_text(
                    f'<testsuite><testcase classname="Native" name="case{index}" time="1.0"/></testsuite>'
                )
            result = subprocess.run(command, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stderr)

            report = shards[2] / "TEST-pixel2Api35.xml"
            original = report.read_text()
            for content in ('<testsuite/>', original.replace("case2", "case1")):
                report.write_text(content)
                self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)
            report.unlink()
            self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)
            report.write_text(original)
            (shards[2] / "test-result-exit-code.txt").write_text("1")
            self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)

    def test_pairing_accepts_signatures_but_rejects_changed_payload_or_mapping(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            unsigned, signed, mapping, compressed, receipt = (
                root / name for name in ("unsigned.apk", "signed.apk", "mapping.txt", "map.gz", "identity.json")
            )
            with zipfile.ZipFile(unsigned, "w") as apk:
                apk.writestr("classes.dex", b"actual-dex")
                apk.writestr("META-INF/library.kotlin_module", b"runtime-metadata")
            signed.write_bytes(unsigned.read_bytes())
            with zipfile.ZipFile(signed, "a") as apk:
                apk.writestr("META-INF/TEST.RSA", b"signature")
            mapping.write_bytes(b"mapping")
            compressed.write_bytes(gzip.compress(mapping.read_bytes()))
            command = [sys.executable, str(SCRIPTS / "verify-release-pair.py"),
                       *map(str, (unsigned, compressed, signed, mapping, receipt))]
            result = subprocess.run(command, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("classes.dex", json.loads(receipt.read_text())["payload"])
            mapping.write_bytes(b"different-build-map")
            self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)
            mapping.write_bytes(b"mapping")
            with zipfile.ZipFile(signed, "a") as apk:
                apk.writestr("res/layout.xml", b"different-resource")
            self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)

    def test_runner_reports_blocking_system_ui_and_preserves_logs_and_exit_status(self):
        startup = (
            "12-12 11:18:47.809   541  1490 I am_anr  : [0,870,com.android.systemui,818462221,"
            "Process ProcessRecord{1e7678a 870:com.android.systemui/u0a123} failed to complete startup]\n"
        )
        dialog = (
            "12-12 11:22:06.916   541   654 I input_focus: [Focus entering 85470df "
            "Application Not Responding: com.android.systemui (server),reason=setFocusedWindow]\n"
        )
        recovered = (
            "12-12 11:22:26.112   541   654 I input_focus: [Focus entering 198d633 "
            "ai.okou.android.debug/ai.okou.android.MainActivity (server),reason=setFocusedWindow]\n"
        )
        start = "12-12 11:22:25.750  2376  2390 I TestRunner: started: launch(NativeTest)\n"
        failure = "12-12 11:22:39.148  2376  2390 E TestRunner: failed: launch(NativeTest)\n"
        blocked = startup + dialog + start + failure
        for outcome, streams, status in (
            ("blocked", [blocked], 7),
            ("reconnect", [blocked, ""], 7),
            ("separate-boots", [startup + dialog, start + failure], 7),
            ("healthy", [start + recovered], 0),
            ("app-anr", [blocked.replace("com.android.systemui", "ai.okou.android.debug")], 7),
            ("assertion", [start + failure], 7),
            ("unfocused", [startup + start + failure], 7),
            ("other-reason", [blocked.replace("failed to complete startup", "Input dispatching timed out")], 7),
            ("recovered", [startup + dialog + start + recovered + failure], 7),
            ("late", [start + startup + dialog + failure], 7),
            ("timeout", ["FATAL EXCEPTION: fixture obfuscated stack\n"], 124),
            ("cancel", ["FATAL EXCEPTION: fixture obfuscated stack\n"], 143),
        ):
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                for index, contents in enumerate(streams):
                    (root / f"logcat-{index}").write_text(contents)
                logs = root / "logs"
                logs.mkdir()
                # Only a failure in the current run should trigger a diagnostic.
                (logs / "emulator-5554.log").write_text(blocked)
                tools = root / "platform-tools"
                tools.mkdir()
                adb = tools / "adb"
                adb.write_text('''#!/usr/bin/env python3
import os
from pathlib import Path
import signal
import sys
import time
root = Path(os.environ['ANDROID_HOME'])
if sys.argv[1] == 'devices':
    print('List of devices attached\\nemulator-5554\\tdevice\\nphysical-phone\\tdevice')
else:
    assert sys.argv[1:3] == ['-s', 'emulator-5554']
    def stop(*_):
        (root / 'reader-stopped').touch()
        sys.exit(0)
    signal.signal(signal.SIGTERM, stop)
    stream, *remaining = sorted(root.glob('logcat-*'))
    print(stream.read_text(), end='', flush=True)
    if remaining:
        stream.unlink()
        sys.exit(0)
    (root / 'reader-ready').touch()
    while True:
        time.sleep(0.1)
''')
                adb.chmod(0o755)
                command = root / "command.py"
                command.write_text('''import os
from pathlib import Path
import sys
import time
root = Path(os.environ['ANDROID_HOME'])
while not (root / 'reader-ready').exists():
    time.sleep(0.01)
if sys.argv[1] not in ('timeout', 'cancel'):
    sys.exit(0 if sys.argv[1] == 'healthy' else 7)
while True:
    time.sleep(0.1)
''')
                runner = subprocess.Popen(
                    [sys.executable, str(SCRIPTS / "run-native-tests.py"),
                     "--timeout-seconds", "2" if outcome == "timeout" else "30",
                     str(logs), "--", sys.executable, str(command), outcome],
                    env=dict(os.environ, ANDROID_HOME=str(root)),
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                )
                try:
                    if outcome == "cancel":
                        deadline = time.monotonic() + 10
                        while not (root / "reader-ready").exists():
                            if time.monotonic() > deadline:
                                self.fail("logcat reader never started")
                            time.sleep(0.01)
                        runner.send_signal(signal.SIGTERM)
                    stdout, stderr = runner.communicate(timeout=15)
                    self.assertEqual(runner.returncode, status, (stdout, stderr))
                    self.assertEqual((logs / "emulator-5554.log").read_text(), blocked + "".join(streams))
                    expect_error = outcome in ("blocked", "reconnect")
                    self.assertEqual(stderr.count(b"::error"), int(expect_error), stderr)
                    if expect_error:
                        self.assertIn(b"System UI", stderr)
                        self.assertIn(b"emulator-5554.log", stderr)
                    self.assertTrue((root / "reader-stopped").exists())
                finally:
                    if runner.poll() is None:
                        runner.terminate()
                        try:
                            runner.communicate(timeout=15)
                        except subprocess.TimeoutExpired:
                            runner.kill()
                            runner.wait()

    def test_runner_reports_lost_instrumentation_and_separates_app_failures(self):
        startup = (
            "12-24 16:17:01.000   534  1490 I am_anr  : [0,870,com.android.systemui,818462221,"
            "Process ProcessRecord{1e7678a 870:com.android.systemui/u0a123} failed to complete startup]\n"
        )
        dialog = (
            "12-24 16:17:02.000   534   654 I input_focus: [Focus entering 85470df "
            "Application Not Responding: com.android.systemui (server),reason=setFocusedWindow]\n"
        )
        start = "12-24 16:17:40.946  2271  2290 I TestRunner: started: gallery(CaptureScenario)\n"
        failure = "12-24 16:17:45.000  2271  2290 E TestRunner: failed: gallery(CaptureScenario)\n"
        finished = "12-24 16:17:58.000  2271  2290 I TestRunner: finished: gallery(CaptureScenario)\n"
        start_second = "12-24 16:17:59.000  2271  2290 I TestRunner: started: paging(CaptureScenario)\n"
        other_died = "12-24 16:17:50.000   534   614 I am_proc_died: [0,1322,com.android.inputmethod.latin,0,7]\n"
        app_died = "12-24 16:17:50.000   534   614 I am_proc_died: [0,2271,ai.okou.android.debug,0,7]\n"
        app_crash = "12-24 16:17:50.000   534   614 I am_crash: [0,2271,ai.okou.android.debug,1,RuntimeException,boom]\n"
        app_anr = "12-24 16:17:50.000   534   614 I am_anr  : [0,2271,ai.okou.android.debug,1,Input dispatching timed out]\n"
        fatal_java = "12-24 16:17:50.000  2271  2290 E AndroidRuntime: FATAL EXCEPTION: main\n"
        fatal_native = "12-24 16:17:50.000  2271  2365 F libc    : Fatal signal 11 (SIGSEGV), code 1\n"
        for outcome, streams, expected_markers in (
            ("lost", [start], (b"Android instrumentation lost", b"gallery(CaptureScenario)")),
            ("lost-after-reconnect", [start, ""], (b"Android instrumentation lost", b"gallery(CaptureScenario)")),
            ("lost-with-unrelated-death", [start + other_died], (b"Android instrumentation lost", b"gallery(CaptureScenario)")),
            ("second-test-lost", [start + finished + start_second], (b"Android instrumentation lost", b"paging(CaptureScenario)")),
            ("system-ui-precedence", [startup + dialog + start + failure + start_second], (b"System UI",)),
            ("stale-preexisting-only", [""], ()),
            ("finished-then-teardown-fail", [start + finished], ()),
            ("later-stream-finished", [start, start + finished], ()),
            ("app-proc-died", [start + app_died], ()),
            ("app-crash", [start + app_crash], ()),
            ("app-anr", [start + app_anr], ()),
            ("fatal-java", [start + fatal_java], ()),
            ("fatal-native", [start + fatal_native], ()),
        ):
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                for index, contents in enumerate(streams):
                    (root / f"logcat-{index}").write_text(contents)
                logs = root / "logs"
                logs.mkdir()
                # Pre-existing logcat data before this run must never trigger a diagnostic.
                (logs / "emulator-5554.log").write_text(start)
                tools = root / "platform-tools"
                tools.mkdir()
                adb = tools / "adb"
                adb.write_text('''#!/usr/bin/env python3
import os
from pathlib import Path
import signal
import sys
import time
root = Path(os.environ['ANDROID_HOME'])
if sys.argv[1] == 'devices':
    print('List of devices attached\\nemulator-5554\\tdevice')
else:
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    stream, *remaining = sorted(root.glob('logcat-*'))
    print(stream.read_text(), end='', flush=True)
    if remaining:
        stream.unlink()
        sys.exit(0)
    (root / 'reader-ready').touch()
    while True:
        time.sleep(0.1)
''')
                adb.chmod(0o755)
                command = root / "command.py"
                command.write_text('''import os
from pathlib import Path
import sys
import time
root = Path(os.environ['ANDROID_HOME'])
while not (root / 'reader-ready').exists():
    time.sleep(0.01)
sys.exit(7)
''')
                result = subprocess.run(
                    [sys.executable, str(SCRIPTS / "run-native-tests.py"),
                     "--timeout-seconds", "30", str(logs), "--", sys.executable, str(command)],
                    env=dict(os.environ, ANDROID_HOME=str(root)),
                    capture_output=True, timeout=15,
                )
                self.assertEqual(result.returncode, 7, (result.stdout, result.stderr))
                self.assertEqual((logs / "emulator-5554.log").read_text(), start + "".join(streams))
                self.assertEqual(result.stderr.count(b"::error"), int(bool(expected_markers)), result.stderr)
                for marker in expected_markers:
                    self.assertIn(marker, result.stderr)
                if expected_markers:
                    self.assertIn(b"emulator-5554.log", result.stderr)


if __name__ == "__main__":
    unittest.main()
