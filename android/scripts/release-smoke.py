#!/usr/bin/env python3
"""Smoke-test a signed Release APK or Play AAB from the host on a disposable API 35 emulator."""

import argparse
import base64
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from xml.etree import ElementTree
import zipfile

import release_avd

PACKAGE = "ai.okou.android"
PORT = "5580"
SERIAL = f"emulator-{PORT}"
UI_DUMP = "/data/local/tmp/okou-release-smoke.xml"
APP_DATA = f"/data/user/0/{PACKAGE}"
UPDATE_STATE = "no_backup/updates/state.json"
PLAY_UPDATE_STATE = "no_backup/play-updates.preferences_pb"
PLAY_BLOCKED_VERSION_KEY = b"blocked-version"
ART_VERIFY_FLAG = "--abort-on-hard-verifier-error"
ART_VERIFY_LOG_TAG = "OkouReleaseSmoke"
LOGCAT_TIMEOUT = 30
ART_VERIFY_LOGCAT_SAMPLE_EDGE = 25
ART_VERIFY_LOGCAT_FILTERS = (
    f"{ART_VERIFY_LOG_TAG}:V",
    "artd:V",
    "dex2oat:V",
    "dex2oat32:V",
    "dex2oat64:V",
    "dex2oatd:V",
    "dex2oatd32:V",
    "dex2oatd64:V",
    "ArtService:I",
    "*:S",
)
VERIFIER_FAILURE_PATTERN = re.compile(
    r"Verifier rejected class |Had a hard failure verifying all classes",
)
AUTH_HEADINGS = {
    "Couldn’t load your session or workspace",
    "Continue to Okou",
}
REQUIRED_HEADING = "Update Okou to continue"


def _encode_varint(value):
    out = bytearray()
    while value >= 0x80:
        out.append((value & 0x7F) | 0x80)
        value >>= 7
    out.append(value)
    return bytes(out)


def _decode_varint(data, offset):
    value = 0
    shift = 0
    while offset < len(data):
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if (byte & 0x80) == 0:
            return value, offset
        shift += 7
        if shift > 63:
            raise ValueError("Invalid protobuf varint")
    raise ValueError("Truncated protobuf varint")


def _encode_length_delimited(field_number, payload):
    return _encode_varint((field_number << 3) | 2) + _encode_varint(len(payload)) + payload


def _iter_length_delimited_fields(data):
    offset = 0
    while offset < len(data):
        tag, offset = _decode_varint(data, offset)
        field_number = tag >> 3
        wire_type = tag & 0x7
        if wire_type == 0:
            _, offset = _decode_varint(data, offset)
        elif wire_type == 1:
            offset += 8
        elif wire_type == 2:
            length, offset = _decode_varint(data, offset)
            end = offset + length
            if end > len(data):
                raise ValueError("Truncated protobuf field")
            yield field_number, data[offset:end]
            offset = end
        elif wire_type == 5:
            offset += 4
        else:
            raise ValueError(f"Unsupported protobuf wire type: {wire_type}")


def encode_play_blocked_version(version):
    """Encode androidx.datastore.preferences.PreferencesProto.PreferenceMap for blocked-version."""
    value_msg = _encode_length_delimited(5, version.encode("utf-8"))
    entry_msg = (
        _encode_length_delimited(1, PLAY_BLOCKED_VERSION_KEY)
        + _encode_length_delimited(2, value_msg)
    )
    return _encode_length_delimited(1, entry_msg)


def decode_play_blocked_version(data):
    """Read PreferencesProto blocked-version string from play-updates.preferences_pb bytes."""
    try:
        for field_number, entry in _iter_length_delimited_fields(data):
            if field_number != 1:
                continue
            key = None
            value_payload = None
            for entry_field, payload in _iter_length_delimited_fields(entry):
                if entry_field == 1:
                    key = payload
                elif entry_field == 2:
                    value_payload = payload
            if key != PLAY_BLOCKED_VERSION_KEY or value_payload is None:
                continue
            for value_field, payload in _iter_length_delimited_fields(value_payload):
                if value_field == 5:
                    return payload.decode("utf-8")
    except (ValueError, UnicodeDecodeError):
        return None
    return None


def app_labels(output):
    try:
        root = ElementTree.fromstring(output)
    except ElementTree.ParseError:
        return set()
    return {
        node.get("text", "")
        for node in root.iter("node")
        if node.get("package") == PACKAGE
    }


def isolate_network(device):
    # The SDK setup app can re-enable Wi-Fi after airplane mode and svc wifi disable.
    # Block guest IP egress independently of the radios. ADB uses the emulator transport.
    for tool in ("iptables", "ip6tables"):
        device("shell", "su", "0", tool, "-w", "5", "-I", "OUTPUT", "!", "-o", "lo", "-j", "REJECT")


def read_device_spec(device):
    abilist = device("shell", "getprop", "ro.product.cpu.abilist").stdout.strip()
    abis = [abi.strip() for abi in abilist.split(",") if abi.strip()]
    if not abis:
        raise RuntimeError("Missing device ABI list from ro.product.cpu.abilist")
    sdk_raw = device("shell", "getprop", "ro.build.version.sdk").stdout.strip()
    if not sdk_raw.isdigit():
        raise RuntimeError(f"Invalid device SDK version: {sdk_raw!r}")
    density_raw = device("shell", "getprop", "ro.sf.lcd_density").stdout.strip()
    if not density_raw.isdigit():
        wm_density = device("shell", "wm", "density").stdout
        match = re.search(r"Physical density:\s*(\d+)", wm_density)
        if match is None:
            raise RuntimeError(f"Could not determine device screen density: {density_raw!r} / {wm_density!r}")
        density_raw = match[1]
    locale = (
        device("shell", "getprop", "persist.sys.locale").stdout.strip()
        or device("shell", "getprop", "ro.product.locale").stdout.strip()
        or "en-US"
    )
    return {
        "supportedAbis": abis,
        "supportedLocales": [locale],
        "screenDensity": int(density_raw),
        "sdkVersion": int(sdk_raw),
    }


def install_package(device, package, artifacts, *, bundletool=None, keystore=None, key_alias=None):
    if package.suffix != ".aab":
        device("install", str(package), timeout=90)
        return
    if not bundletool or not keystore or not key_alias:
        raise RuntimeError("Installing an AAB requires --bundletool, --keystore, and --key-alias")
    password = os.environ.get("OKOU_RELEASE_KEYSTORE_PASSWORD")
    if not password:
        raise RuntimeError("OKOU_RELEASE_KEYSTORE_PASSWORD is required to build Play split APKs")

    spec = read_device_spec(device)
    (artifacts / "device-spec.json").write_text(json.dumps(spec, indent=2) + "\n", encoding="utf-8")
    with tempfile.TemporaryDirectory(prefix="okou-bundletool-") as directory:
        work = Path(directory)
        spec_path = work / "device-spec.json"
        spec_path.write_text(json.dumps(spec), encoding="utf-8")
        pass_path = work / "ks-pass.txt"
        fd = os.open(pass_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            stream.write(password + "\n")
        apks_path = work / "app.apks"
        result = subprocess.run(
            [
                "java", "-jar", str(bundletool), "build-apks",
                f"--bundle={package}",
                f"--output={apks_path}",
                f"--device-spec={spec_path}",
                f"--ks={keystore}",
                f"--ks-pass=file:{pass_path}",
                f"--ks-key-alias={key_alias}",
                f"--key-pass=file:{pass_path}",
            ],
            capture_output=True, text=True, timeout=180,
        )
        if result.returncode:
            raise RuntimeError(f"bundletool build-apks failed: {result.stdout}{result.stderr}")
        splits_dir = work / "splits"
        splits_dir.mkdir()
        split_paths = []
        split_meta = []
        with zipfile.ZipFile(apks_path) as archive:
            names = sorted(
                name for name in archive.namelist()
                if name.startswith("splits/") and name.endswith(".apk")
            )
            names.sort(key=lambda name: (0 if name == "splits/base-master.apk" else 1, name))
            for name in names:
                data = archive.read(name)
                dest = splits_dir / Path(name).name
                dest.write_bytes(data)
                split_paths.append(dest)
                split_meta.append({"name": dest.name, "bytes": len(data)})
        if "splits/base-master.apk" not in names or len(split_paths) < 2:
            raise RuntimeError(f"Expected base-master.apk and device split APKs, got: {names}")
        (artifacts / "installed-splits.json").write_text(
            json.dumps(split_meta, indent=2) + "\n", encoding="utf-8"
        )
        device("install-multiple", *[str(path) for path in split_paths], timeout=90)


def _coerce_output(value):
    if value is None:
        return ""
    if isinstance(value, bytes):
        return value.decode("utf-8", errors="replace")
    return value


def _bounded_log_sample(lines, edge=ART_VERIFY_LOGCAT_SAMPLE_EDGE):
    if len(lines) <= edge * 2:
        return lines
    omitted = len(lines) - edge * 2
    return [*lines[:edge], f"... ({omitted} lines omitted) ...", *lines[-edge:]]


def _append_output_section(parts, heading, text):
    parts.append(f"{heading}:\n{text}")
    if text and not text.endswith("\n"):
        parts.append("\n")


def art_log_lines(lines, marker):
    for index in range(len(lines) - 1, -1, -1):
        if marker in lines[index]:
            return [
                line for line in lines[index + 1:]
                if (
                    "dex2oat" in line
                    or "artd" in line
                    or "Verifier rejected" in line
                    or VERIFIER_FAILURE_PATTERN.search(line)
                )
            ]
    return None


def check_art_commands(lines):
    package_comment = re.compile(rf"app-name:{re.escape(PACKAGE)}(?:,|\s|$)")
    commands = []
    for line in lines:
        if VERIFIER_FAILURE_PATTERN.search(line):
            raise RuntimeError("ART verifier rejected package classes: " + line)
        if "Running dex2oat:" in line and package_comment.search(line):
            if "--input-vdex" in line:
                raise RuntimeError(
                    f"Full-package ART verification reused an existing vdex (--input-vdex) for {PACKAGE}"
                )
            commands.append(line)
    return commands


def verify_all_classes(device, logcat, artifacts):
    """Run ART MethodVerifier across 100% of package classes via artd/dex2oat."""
    previous = device("shell", "getprop", "dalvik.vm.dex2oat-flags").stdout.strip()
    tokens = previous.split()
    target = previous if ART_VERIFY_FLAG in tokens else f"{previous} {ART_VERIFY_FLAG}".strip()
    marker = f"art-verify-start-{time.time_ns()}"
    device("shell", "su", "0", "setprop", "dalvik.vm.dex2oat-flags", shlex.quote(target))
    try:
        applied = device("shell", "getprop", "dalvik.vm.dex2oat-flags").stdout.strip()
        if applied != target:
            raise RuntimeError(
                f"Failed to apply dalvik.vm.dex2oat-flags={target!r} (observed {applied!r})"
            )
        # Discard install-time odex/vdex created before ART_VERIFY_FLAG was set;
        # otherwise artd passes --input-vdex-fd and dex2oat's FastVerify skips
        # re-verifying classes without triggering --abort-on-hard-verifier-error.
        delete_result = device("shell", "cmd", "package", "delete-dexopt", PACKAGE)
        # Match the emulator's async 2M logcat resize before writing the marker so a
        # cold-boot 256 KiB main ring buffer cannot wrap and evict it during compile.
        resize_result = device("logcat", "-b", "main", "-b", "system", "-G", "2M", check=False)
        device("shell", "log", "-t", ART_VERIFY_LOG_TAG, marker)
        result = device(
            "shell", "cmd", "package", "compile", "-m", "verify", "-f", PACKAGE,
            check=False, timeout=180,
        )
    finally:
        device("shell", "su", "0", "setprop", "dalvik.vm.dex2oat-flags", shlex.quote(previous), check=False)

    logcat_timed_out = False
    logcat_returncode = None
    try:
        dumps = logcat(
            "-v", "threadtime", "-b", "main", "-b", "system", *ART_VERIFY_LOGCAT_FILTERS,
            timeout=LOGCAT_TIMEOUT,
        )
        logcat_result = dumps[-1]
        logcat_returncode = logcat_result.returncode
        logcat_stdout = _coerce_output(logcat_result.stdout)
        logcat_stderr = _coerce_output(logcat_result.stderr)
    except subprocess.TimeoutExpired as error:
        logcat_timed_out = True
        logcat_stdout = _coerce_output(error.stdout)
        logcat_stderr = _coerce_output(error.stderr)

    all_lines = logcat_stdout.splitlines()
    dex2oat_lines = art_log_lines(all_lines, marker)
    logcat_status = (
        f"timeout after {LOGCAT_TIMEOUT}s"
        if logcat_timed_out
        else str(logcat_returncode)
    )
    report_parts = []
    _append_output_section(report_parts, "delete-dexopt stdout", delete_result.stdout)
    _append_output_section(report_parts, "delete-dexopt stderr", delete_result.stderr)
    report_parts.append(f"logcat resize exit: {resize_result.returncode}\n")
    resize_stderr = _coerce_output(resize_result.stderr)
    if resize_stderr:
        _append_output_section(report_parts, "logcat resize stderr", resize_stderr)
    report_parts.append(f"compile exit: {result.returncode}\n")
    _append_output_section(report_parts, "stdout", result.stdout)
    _append_output_section(report_parts, "stderr", result.stderr)
    report_parts.append(f"logcat exit: {logcat_status}\n")
    report_parts.append(f"logcat filtered lines: {len(all_lines)}\n")
    if logcat_stderr:
        _append_output_section(report_parts, "logcat stderr", logcat_stderr)
    if dex2oat_lines is not None:
        report_parts.append(
            f"\ndex2oat/artd logcat ({len(dex2oat_lines)} lines):\n"
            + "\n".join(dex2oat_lines)
            + ("\n" if dex2oat_lines else "")
        )
    else:
        sample = _bounded_log_sample(all_lines)
        report_parts.append(
            f"\nmarker {marker!r} missing; filtered logcat sample ({len(sample)} of {len(all_lines)} lines):\n"
            + "\n".join(sample)
            + ("\n" if sample else "")
        )
    (artifacts / "art-verify.txt").write_text("".join(report_parts), encoding="utf-8")

    if logcat_timed_out:
        raise RuntimeError(
            f"Timed out reading ART verification logcat after {LOGCAT_TIMEOUT}s "
            f"({len(all_lines)} filtered lines)"
        )
    if logcat_returncode != 0:
        detail = logcat_stderr.strip() or f"{len(all_lines)} filtered lines"
        raise RuntimeError(
            f"ART verification logcat failed (exit {logcat_returncode}): {detail}"
        )
    if dex2oat_lines is None:
        raise RuntimeError(
            f"Full-package ART verification marker {marker!r} missing from logcat "
            f"({len(all_lines)} filtered lines)"
        )
    # The ring buffers can change between reads. A partial dump can disprove
    # verification, but only the successful dump may supply the required proof.
    for interrupted in dumps[:-1]:
        check_art_commands(art_log_lines(interrupted.stdout.splitlines(), marker) or ())
    running_lines = check_art_commands(dex2oat_lines)
    if result.returncode != 0 or "Success" not in result.stdout:
        raise RuntimeError(
            f"Full-package ART verification failed (exit {result.returncode}): "
            f"{result.stdout.strip()} {result.stderr.strip()}".strip()
        )
    if not any(
        "--compiler-filter=verify" in line and ART_VERIFY_FLAG in line
        for line in running_lines
    ):
        raise RuntimeError(
            f"Full-package ART verification did not confirm --compiler-filter=verify and "
            f"{ART_VERIFY_FLAG} for {PACKAGE} in artd logcat"
        )
    print("Release smoke passed: full-package ART class verification", flush=True)


def seed_required_update(device, version, artifacts, *, channel="apk"):
    device("shell", "am", "force-stop", PACKAGE)
    if channel == "play":
        encoded = base64.b64encode(encode_play_blocked_version(version)).decode("ascii")
        command = (
            f"cd {APP_DATA} && umask 077 && mkdir -p no_backup && "
            f"printf '%s' {shlex.quote(encoded)} | base64 -d > {PLAY_UPDATE_STATE} && "
            f'chown "$(stat -c %u:%g .)" no_backup {PLAY_UPDATE_STATE} && '
            f"restorecon -F no_backup {PLAY_UPDATE_STATE}"
        )
        device("shell", "su", "0", "sh", "-c", shlex.quote(command))
        (artifacts / "required-update-fixture.json").write_text(
            json.dumps({"channel": "play", "blockedVersion": version}) + "\n", encoding="utf-8"
        )
        return None
    major, minor, patch = version.split(".")
    minimum = f"{major}.{minor}.{int(patch) + 1}"
    record = json.dumps({"installedVersion": version, "blocked": True, "minimum": minimum})
    # Write the same state FileUpdateStore would restore after an upgrade-required response.
    command = (
        f"cd {APP_DATA} && umask 077 && mkdir -p no_backup/updates && "
        f"printf '%s\\n' {shlex.quote(record)} > {UPDATE_STATE} && "
        f'chown "$(stat -c %u:%g .)" no_backup no_backup/updates {UPDATE_STATE} && '
        f"restorecon -F no_backup no_backup/updates {UPDATE_STATE}"
    )
    device("shell", "su", "0", "sh", "-c", shlex.quote(command))
    (artifacts / "required-update-fixture.json").write_text(record + "\n")
    return minimum


def blocked_minimum(device, version):
    try:
        result = device("shell", "su", "0", "cat", f"{APP_DATA}/{UPDATE_STATE}", check=False, timeout=5)
        if result.returncode:
            return None
        record = json.loads(result.stdout)
    except (subprocess.TimeoutExpired, json.JSONDecodeError):
        return None
    if (
        not isinstance(record, dict)
        or record.get("installedVersion") != version
        or record.get("blocked") is not True
    ):
        return None
    minimum = record.get("minimum")
    if isinstance(minimum, str) and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", minimum):
        return minimum
    return None


def play_blocked_version(device):
    try:
        result = device(
            "shell", "su", "0", "base64", f"{APP_DATA}/{PLAY_UPDATE_STATE}", check=False, timeout=5,
        )
        if result.returncode:
            return None
        raw = base64.b64decode(result.stdout.strip(), validate=True)
    except (subprocess.TimeoutExpired, ValueError):
        return None
    return decode_play_blocked_version(raw)


def wait_until(emulator, check, description, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if emulator.poll() is not None:
            raise RuntimeError("Emulator exited before " + description)
        try:
            if check():
                return
        except subprocess.TimeoutExpired:
            # Device commands can time out during boot or UI transitions.
            # Keep polling until the readiness deadline.
            pass
        time.sleep(1)
    raise TimeoutError("Timed out waiting for " + description)


def run_launch(
    device,
    emulator,
    evidence,
    description,
    launcher,
    component,
    version,
    *,
    expected_minimum=None,
    expected_required=False,
    channel="apk",
):
    evidence.mkdir()
    expect_mandatory = expected_required or expected_minimum is not None
    artifact_label = "Play AAB" if channel == "play" else "Release APK"

    def record_surface(surface, minimum=None):
        (evidence / "launch-outcome.json").write_text(json.dumps({
            "testedVersion": version,
            "expectedSurface": "mandatory-update" if expect_mandatory else "signed-out",
            "observedSurface": surface,
            "minimumSupportedVersion": minimum,
        }, indent=2) + "\n")

    def observe(report, label, *args, timeout=15):
        try:
            result = device(*args, check=False, timeout=timeout)
        except subprocess.TimeoutExpired as error:
            report.write(f"{label} timed out after {timeout}s\n")
            for output in (error.stdout, error.stderr):
                if output:
                    report.write(output.decode(errors="replace"))
            raise
        report.write(f"{label} exit: {result.returncode}\n{result.stdout}{result.stderr}")
        return result

    def expected_surface():
        with (evidence / "ui-probe.txt").open("w") as probe:
            dumped = observe(probe, "uiautomator", "shell", f"rm -f {UI_DUMP} && uiautomator dump {UI_DUMP}")
            if dumped.returncode:
                return False
            output = observe(probe, "hierarchy read", "exec-out", "cat", UI_DUMP)
        if output.returncode:
            return False
        (evidence / "ui.xml").write_text(output.stdout)
        labels = app_labels(output.stdout)
        if REQUIRED_HEADING in labels:
            if channel == "play":
                blocked = play_blocked_version(device)
                record_surface("mandatory-update", None)
                if not expect_mandatory:
                    raise RuntimeError(
                        f"{description}: {artifact_label} {version} is blocked by mandatory update "
                        f"(recorded blocked version: {blocked or 'unavailable'})"
                    )
                if blocked != version or not {"Installed", version} <= labels or AUTH_HEADINGS & labels:
                    raise RuntimeError(
                        f"{artifact_label} {version} did not show the expected mandatory-update surface "
                        f"(recorded blocked version: {blocked or 'unavailable'})"
                    )
                return True
            minimum = blocked_minimum(device, version)
            record_surface("mandatory-update", minimum)
            if not expect_mandatory:
                raise RuntimeError(
                    f"{description}: {artifact_label} {version} is blocked by mandatory update "
                    f"(minimum supported version: {minimum or 'unavailable'})"
                )
            if minimum != expected_minimum or not {"Installed", version} <= labels or AUTH_HEADINGS & labels:
                raise RuntimeError(
                    f"{artifact_label} {version} did not show the expected mandatory-update surface "
                    f"(expected minimum {expected_minimum}, recorded {minimum or 'unavailable'})"
                )
            return True
        # Workspace screens also show the app name. Require the authentication heading.
        if not expect_mandatory and AUTH_HEADINGS & labels:
            record_surface("signed-out")
            return True
        return False

    try:
        device("shell", "am", "force-stop", PACKAGE)
        with (evidence / "launcher.txt").open("w") as report:
            started = observe(
                report, "am start", "shell", "am", "start", "-W", *launcher,
                "-n", shlex.quote(component), timeout=45,
            )
        status = re.search(r"^Status: (ok|timeout)$", started.stdout, re.MULTILINE)
        if started.returncode or not status:
            raise RuntimeError(f"Launcher failed: {started.stdout} {started.stderr}")
        surface = "mandatory-update surface" if expect_mandatory else "auth surface"
        if status[1] == "timeout":
            print(f"::warning::{description}: Android's launch wait expired. Checking the {surface}.", flush=True)
        wait_until(emulator, expected_surface, f"{description} {surface}", 45)
    except Exception:
        for filename, args, binary in (
            ("foreground.txt", ("shell", "dumpsys", "activity", "activities"), False),
            ("screen.png", ("exec-out", "screencap", "-p"), True),
        ):
            try:
                result = device(*args, check=False, timeout=5, text=not binary)
                if binary:
                    if result.returncode == 0 and result.stdout.startswith(b"\x89PNG\r\n\x1a\n"):
                        (evidence / filename).write_bytes(result.stdout)
                    else:
                        print(f"Could not capture {filename}: adb exit {result.returncode}", file=sys.stderr)
                else:
                    (evidence / filename).write_text(
                        f"dumpsys exit: {result.returncode}\n{result.stdout}{result.stderr}"
                    )
            except (OSError, UnicodeError, subprocess.TimeoutExpired) as error:
                print(f"Could not capture {filename}: {error}", file=sys.stderr)
        raise
    print(f"Release smoke passed: {description}", flush=True)


class SnapshotUnavailable(Exception):
    """Only a pre-install resume failure may start a fresh device."""


def check_clean_device(device):
    packages = device("shell", "cmd", "package", "list", "packages", "-u").stdout.splitlines()
    if "package:android" not in packages or f"package:{PACKAGE}" in packages:
        raise RuntimeError("Expected a ready device without Okou")


def save_logcat(artifacts, mode, dump):
    status = "timeout" if isinstance(dump, subprocess.TimeoutExpired) else f"exit {dump.returncode}"
    try:
        with (artifacts / "release-smoke-logcat.log").open("a") as logcat:
            logcat.write(f"--- {mode}, {status} ---\n{_coerce_output(dump.stdout)}{_coerce_output(dump.stderr)}\n")
    except OSError as error:
        print(f"Could not save emulator logcat: {error}", file=sys.stderr)


def run(
    apk,
    artifacts,
    avd_home,
    version,
    *,
    seed=False,
    resume=False,
    channel="apk",
    bundletool=None,
    keystore=None,
    key_alias=None,
):
    sdk = Path(os.environ["ANDROID_HOME"])
    adb = sdk / "platform-tools" / "adb"

    def adb_command(*args, check=True, timeout=15, text=True, errors=None):
        result = subprocess.run(
            [adb, *args], capture_output=True, text=text, errors=errors, timeout=timeout,
        )
        if check and result.returncode:
            raise RuntimeError(f"adb {' '.join(args)} failed: {result.stdout}{result.stderr}")
        return result

    devices = adb_command("devices").stdout
    if any(line.split()[:1] == [SERIAL] for line in devices.splitlines()):
        raise RuntimeError(f"{SERIAL} is already in use")

    avd_name = avd_home.name
    manager = sdk / "cmdline-tools" / "17093898" / "bin" / "avdmanager"
    environment = dict(os.environ, ANDROID_AVD_HOME=str(avd_home))
    if not resume:
        subprocess.run(
            [manager, "create", "avd", "-n", avd_name, "-k", release_avd.IMAGE, "-d", release_avd.PROFILE],
            input="no\n", text=True, env=environment, check=True, timeout=60,
        )

    transport = None
    boot_id = None

    def booted(*, timeout=15):
        nonlocal transport, boot_id
        devices = adb_command("devices", "-l", timeout=timeout).stdout
        candidate = re.search(
            rf"^{SERIAL}[ \t]+device\b[^\n]*\btransport_id:(\d+)\b", devices, re.MULTILINE,
        )
        if candidate is None:
            return False
        result = adb_command(
            "-t", candidate[1], "shell",
            "getprop ro.boot.qemu.avd_name && getprop sys.boot_completed && cat /proc/sys/kernel/random/boot_id",
            check=False, timeout=timeout,
        )
        properties = result.stdout.splitlines()
        if result.returncode or not properties or not properties[0]:
            return False
        if properties[0] != avd_name:
            raise RuntimeError(f"{SERIAL} belongs to a different AVD")
        if len(properties) != 3 or properties[1] != "1":
            return False
        if not re.fullmatch("[0-9a-f-]{36}", properties[2]):
            raise RuntimeError("Missing Android boot ID")
        if boot_id is not None and properties[2] != boot_id:
            raise RuntimeError("Android boot ID changed")
        if emulator.poll() is not None:
            raise RuntimeError("Emulator exited during ADB probe")
        boot_id = properties[2]
        transport = candidate[1]
        return True

    def device(*args, **options):
        return adb_command("-t", transport, *args, **options)

    def logcat(*args, timeout=15, save_on_success=False):
        """Return each read separately so a retry cannot hide an observed failure."""
        nonlocal transport
        dumps = []
        for attempt in range(2):
            try:
                result = device("logcat", "-d", *args, check=False, errors="replace", timeout=timeout)
            except subprocess.TimeoutExpired as error:
                save_logcat(artifacts, mode, error)
                raise
            if save_on_success or result.returncode:
                save_logcat(artifacts, mode, result)
            dumps.append(result)
            # ADB returns 255 when the shell stream ends without an exit status.
            if result.returncode != 255:
                break
            print(
                f"logcat exit 255 on transport {transport} after {len(result.stdout.splitlines())} lines",
                file=log, flush=True,
            )
            transport = None
            if attempt == 1:
                break
            try:
                # A listed transport can vanish before the shell starts. Leave time to list again.
                wait_until(emulator, lambda: booted(timeout=2), "ADB reconnect", 5)
            except (OSError, RuntimeError) as error:
                message = f"Could not reconnect to {SERIAL}: {error}"
                print(message, file=log, flush=True)
                result.stderr += message + "\n"
                break
            print(f"Retrying logcat on transport {transport}", file=log, flush=True)
        return dumps

    snapshot = "-no-snapshot-load" if seed else "-no-snapshot-save" if resume else "-no-snapshot"
    mode = "Quick Boot" if resume else "cold boot"
    started = time.monotonic()
    with (artifacts / "release-smoke-emulator.log").open("a") as log:
        emulator = subprocess.Popen(
            [sdk / "emulator" / "emulator", "-avd", avd_name, "-port", PORT,
             "-no-window", "-no-audio", snapshot, "-gpu", release_avd.GPU],
            env=environment, stdout=log, stderr=subprocess.STDOUT,
        )
        try:
            if resume:
                try:
                    wait_until(emulator, booted, "Quick Boot", 45)
                    # A snapshot load can silently fall back to a full Android boot.
                    check_clean_device(device)
                    if boot_id != (avd_home / "boot-id").read_text():
                        raise RuntimeError("Android boot ID changed")
                except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
                    raise SnapshotUnavailable(str(error)) from error
            else:
                wait_until(emulator, booted, "Android boot", 180)
            print(f"Release emulator {mode} ready in {time.monotonic() - started:.1f}s", flush=True)
            if seed:
                check_clean_device(device)
                (avd_home / "boot-id").write_text(boot_id)
                # Saving is asynchronous. Do not pack a partially written snapshot.
                device("emu", "kill")
                if emulator.wait(timeout=120):
                    raise RuntimeError("Emulator failed to save Quick Boot")
                return
            isolate_network(device)
            # A restored framework can restart after the package service answered.
            try:
                device("shell", "input", "keyevent", "KEYCODE_WAKEUP")
            except (RuntimeError, subprocess.TimeoutExpired) as error:
                if not resume:
                    raise
                raise SnapshotUnavailable(str(error)) from error
            device("shell", "wm", "dismiss-keyguard")
            device("shell", "cmd", "connectivity", "airplane-mode", "enable")
            device("shell", "svc", "wifi", "disable")
            install_package(
                device, apk, artifacts,
                bundletool=bundletool, keystore=keystore, key_alias=key_alias,
            )
            verify_all_classes(device, logcat, artifacts)
            launcher = ("-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER")
            component = device(
                "shell", "cmd", "package", "resolve-activity", "--components", *launcher, "-p", PACKAGE,
            ).stdout.strip()
            if not component.startswith(f"{PACKAGE}/"):
                raise RuntimeError(f"No launcher activity for {PACKAGE}: {component}")
            run_launch(
                device, emulator, artifacts / "cold-start", "cold start", launcher, component, version,
                channel=channel,
            )
            run_launch(
                device, emulator, artifacts / "relaunch", "relaunch after process stop", launcher, component, version,
                channel=channel,
            )
            minimum = seed_required_update(device, version, artifacts, channel=channel)
            run_launch(
                device, emulator, artifacts / "required-update", "mandatory update", launcher, component, version,
                expected_minimum=minimum, expected_required=True, channel=channel,
            )
            crashes = logcat("-b", "crash")
            if any(f"Process: {PACKAGE}, PID:" in dump.stdout for dump in crashes):
                raise RuntimeError("Release app crashed during startup smoke")
            if crashes[-1].returncode:
                raise RuntimeError(f"adb logcat failed (exit {crashes[-1].returncode}): {crashes[-1].stderr}")
        finally:
            try:
                if transport is not None and not seed:
                    logcat(
                        "-v", "threadtime", "-b", "main", "-b", "system", "-b", "crash",
                        timeout=LOGCAT_TIMEOUT, save_on_success=True,
                    )
            except (OSError, subprocess.TimeoutExpired) as error:
                print(f"Could not collect emulator logcat: {error}", file=sys.stderr)
            finally:
                if emulator.poll() is None:
                    emulator.terminate()
                    try:
                        emulator.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        emulator.kill()
                        emulator.wait()


def smoke(
    apk,
    artifacts,
    version,
    root,
    *,
    channel="apk",
    bundletool=None,
    keystore=None,
    key_alias=None,
):
    restored = False
    if root and (root / "ready").is_file():
        home = release_avd.device_home(root)
        try:
            run(
                apk, artifacts, home, version, resume=True,
                channel=channel, bundletool=bundletool, keystore=keystore, key_alias=key_alias,
            )
            restored = True
        except SnapshotUnavailable as error:
            print(f"::warning::Quick Boot unavailable, using a fresh AVD ({error})", flush=True)
            # The owned emulator has stopped. Reclaim its disk before creating another AVD.
            (root / "ready").unlink()
            shutil.rmtree(home)
    if not restored:
        with tempfile.TemporaryDirectory(prefix="okou-release-smoke-") as temporary:
            run(
                apk, artifacts, Path(temporary), version,
                channel=channel, bundletool=bundletool, keystore=keystore, key_alias=key_alias,
            )
    if root and (not restored or (root / "refresh").exists()):
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            print("refresh-avd=true", file=output)


def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--save-quick-boot", action="store_true")
    parser.add_argument("--channel", choices=("apk", "play"), default="apk")
    parser.add_argument("--bundletool", type=Path)
    parser.add_argument("--keystore", type=Path)
    parser.add_argument("--key-alias")
    parser.add_argument("package", nargs="?", type=Path)
    parser.add_argument("artifacts", nargs="?", type=Path)
    parser.add_argument("version", nargs="?")
    args = parser.parse_args(argv)
    if args.save_quick_boot:
        if any(v is not None for v in (args.package, args.artifacts, args.version)):
            parser.error("--save-quick-boot does not accept positional arguments")
    elif any(v is None for v in (args.package, args.artifacts, args.version)):
        parser.error("PACKAGE, ARTIFACTS, and VERSION are required")
    return args


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, release_avd.terminate)
    root = Path(os.environ["OKOU_AVD_ROOT"]) if "OKOU_AVD_ROOT" in os.environ else None
    parsed = parse_args(sys.argv[1:])
    if parsed.save_quick_boot:
        if not root:
            raise SystemExit("OKOU_AVD_ROOT is required with --save-quick-boot")
        home = release_avd.device_home(root)
        home.mkdir(parents=True)
        run(None, root, home, None, seed=True)
        release_avd.pack(root)
    else:
        smoke(
            parsed.package,
            parsed.artifacts,
            parsed.version,
            root,
            channel=parsed.channel,
            bundletool=parsed.bundletool,
            keystore=parsed.keystore,
            key_alias=parsed.key_alias,
        )
