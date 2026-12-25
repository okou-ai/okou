#!/usr/bin/env python3
"""Run Gradle with a deadline, streaming managed-emulator logcat before teardown.

Usage: run-native-tests.py OUTPUT_DIRECTORY -- COMMAND [ARG...]
Requires ANDROID_HOME and an isolated emulator host. Only emulator-* devices are
observed. Gradle owns device provisioning/teardown; this wrapper owns its command
process group and read-only logcat children. Exit 124 means the 15-minute command
deadline expired; other failures/signals retain their exit status.
On failure, report a System UI startup dialog that held focus into a failing test,
or silent instrumentation loss when a started test ended without a terminal
TestRunner event or recorded app crash/ANR for that test process.
"""

import argparse
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time


EVENT = re.compile(
    r"^\d\d-\d\d [\d:.]+\s+(\d+)\s+\d+ ([IEF]) "
    r"(am_anr|am_crash|am_proc_died|input_focus|TestRunner|AndroidRuntime|libc)\s*: (.*)"
)


def system_ui_blocked_tests(log, remaining):
    startup_anr = focused = started = False
    while remaining > 0 and (line := log.readline(remaining)):
        remaining -= len(line)
        event = EVENT.match(line.decode("utf-8", errors="replace"))
        if not event:
            continue
        _pid, level, tag, message = event.groups()
        if level not in ("I", "E"):
            continue
        if tag == "am_anr" and re.match(r"\[\d+,\d+,com\.android\.systemui,", message):
            startup_anr = message.endswith(" failed to complete startup]")
            focused = False
        elif tag == "input_focus" and message.startswith(("[Focus entering ", "[Focus leaving ")):
            if started:
                return False  # Focus did not stay on the dialog through the failure.
            focused = startup_anr and re.match(
                r"\[Focus entering \S+ Application Not Responding: com\.android\.systemui \(server\),",
                message,
            ) is not None
        elif tag == "TestRunner" and message.startswith("started: "):
            if not focused:
                return False
            started = True
        elif tag == "TestRunner" and message.startswith("failed: "):
            return started and focused
    return False


def lost_instrumentation_test(log, remaining):
    active_test = test_pid = None
    app_failure = saw_test = False
    while remaining > 0 and (line := log.readline(remaining)):
        remaining -= len(line)
        event = EVENT.match(line.decode("utf-8", errors="replace"))
        if not event:
            continue
        pid, level, tag, message = event.groups()
        if tag == "TestRunner" and level in ("I", "E"):
            if message.startswith("started: "):
                name = message.removeprefix("started: ").strip()
                if name:
                    active_test = name
                    test_pid = pid
                    app_failure = False
                    saw_test = True
            elif message.startswith(("finished: ", "failed: ", "run finished:")):
                active_test = test_pid = None
                app_failure = False
        elif active_test is not None and not app_failure:
            if tag in ("am_crash", "am_anr", "am_proc_died") and level == "I":
                if re.match(rf"\[\d+,{test_pid},", message):
                    app_failure = True
            elif pid == test_pid and (
                (tag == "AndroidRuntime" and level == "E" and message.startswith("FATAL EXCEPTION:"))
                or (tag == "libc" and level == "F" and message.startswith("Fatal signal "))
            ):
                app_failure = True
    if active_test is not None and not app_failure:
        return ("lost", active_test)
    if saw_test:
        return ("terminated", None)
    return None


def report_device_failure(serial, path, starts):
    try:
        with open(path, "rb") as log:
            # A reconnect can replay a boot or return no data during teardown.
            # Require all evidence in one stream and report it only once.
            file_end = log.seek(0, os.SEEK_END)
            end = file_end
            for start in reversed(starts):
                log.seek(start)
                if system_ui_blocked_tests(log, end - start):
                    print(
                        "::error title=Android infrastructure failure::System UI failed to start "
                        f"on {serial}. Its ANR dialog held focus from before tests through a "
                        f"test failure. See {serial}.log and the original test report.",
                        file=sys.stderr,
                    )
                    return
                end = start
            end = file_end
            for start in reversed(starts):
                log.seek(start)
                outcome = lost_instrumentation_test(log, end - start)
                if outcome is not None:
                    status, test_name = outcome
                    if status == "lost":
                        print(
                            "::error title=Android instrumentation lost::Instrumentation stopped "
                            f"on {serial} during {test_name} without a terminal TestRunner event "
                            "or recorded app crash/ANR. This points to an emulator or ADB failure "
                            f"rather than a test assertion. See {serial}.log and the original "
                            "test report.",
                            file=sys.stderr,
                        )
                    return
                end = start
    except OSError as error:
        print(f"Could not inspect {serial} logcat: {error}", file=sys.stderr)


def stop(*processes, timeout=30):
    for process in processes:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            # Exiting before termination is normal; wait below still reaps the child.
            pass
    deadline = time.monotonic() + timeout
    for process in processes:
        try:
            process.wait(timeout=max(0, deadline - time.monotonic()))
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                # The child may exit between the wait deadline and this signal.
                pass
            process.wait()


def run(output, command, timeout=900):
    output.mkdir(parents=True, exist_ok=True)
    adb = str(Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb")
    cancelled = 0

    def cancel(signum, _frame):
        nonlocal cancelled
        cancelled = 128 + signum

    previous = {sig: signal.signal(sig, cancel) for sig in (signal.SIGINT, signal.SIGTERM)}
    readers = {}
    log_starts = {}
    child = None
    deadline = time.monotonic() + timeout
    try:
        with (output / "adb.log").open("wb") as diagnostics:
            child = subprocess.Popen(command, start_new_session=True)
            while child.poll() is None and not cancelled:
                if time.monotonic() >= deadline:
                    print(f"Native test command exceeded its {timeout}-second deadline", flush=True)
                    return 124
                devices = subprocess.run(
                    [adb, "devices"], stdout=subprocess.PIPE, stderr=diagnostics,
                    timeout=10, check=True, text=True,
                )
                for line in devices.stdout.splitlines():
                    parts = line.split()
                    if len(parts) == 2 and parts[0].startswith("emulator-") and parts[1] == "device":
                        serial = parts[0]
                        if serial not in readers or readers[serial][0].poll() is not None:
                            if serial in readers:
                                stop(readers[serial][0])
                                readers[serial][1].close()
                            # Managed provisioning can reboot/reconnect a device.
                            # Keep earlier evidence when its logcat stream ends.
                            stream = (output / f"{serial}.log").open("ab")
                            try:
                                log_starts.setdefault(serial, []).append(stream.tell())
                                reader = subprocess.Popen(
                                    [adb, "-s", serial, "logcat", "-b", "all", "-v", "threadtime"],
                                    stdout=stream, stderr=diagnostics, start_new_session=True,
                                )
                            except BaseException:
                                stream.close()
                                raise
                            readers[serial] = (reader, stream)
                # Polling device availability is independent of test synchronization.
                try:
                    child.wait(timeout=1)
                except subprocess.TimeoutExpired:
                    # The command is still running; continue device/logcat discovery.
                    pass
    finally:
        # On cancellation, reap all sessions within the capture runner's 10-second grace period.
        workers = [reader for reader, _ in readers.values()]
        if child is not None:
            workers.append(child)
        stop(*workers, timeout=5 if cancelled else 30)
        for _, stream in readers.values():
            stream.close()
        for sig, handler in previous.items():
            signal.signal(sig, handler)

    if not cancelled and child.returncode > 0:
        for serial, (_, stream) in readers.items():
            report_device_failure(serial, stream.name, log_starts[serial])
    return cancelled or (child.returncode if child.returncode >= 0 else 128 - child.returncode)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout-seconds", type=int, default=900)
    parser.add_argument("output", type=Path)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if not args.command:
        parser.error("a command after -- is required")
    raise SystemExit(run(args.output, args.command, args.timeout_seconds))
