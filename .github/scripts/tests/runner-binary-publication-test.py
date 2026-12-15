#!/usr/bin/env python3
"""Exercise publication recovery and cancellation through the transport command."""

import contextlib
import hashlib
import json
import os
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import unittest
from collections import Counter
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1] / "runner"
SECRET = "X-Amz-Signature=fixture-private-signature"
PYTHON_SHEBANG = (
    f"#!{sys.executable} -ISB\n"
    if " " not in sys.executable
    else "#!/usr/bin/env python3\n"
)
AWS = r"""import json, os, sys
root = os.environ["FIXTURE_ROOT"]
args = sys.argv[1:]
assert args.pop(0) == "s3api"
operation = args.pop(0)
options, positional = {}, []
while args:
    arg = args.pop(0)
    if arg.startswith("--"):
        options[arg] = args.pop(0)
    else:
        positional.append(arg)
assert os.environ["AWS_MAX_ATTEMPTS"] == "1"
assert os.environ["AWS_RETRY_MODE"] == "standard"
assert os.environ["AWS_CLI_ERROR_FORMAT"] == "json"
key = options["--key"]
stage = ("reference" if key.endswith(".json") else "binary") + "-" + operation.split("-")[0]
log = os.path.join(root, "requests")
if os.path.exists(log):
    with open(log) as handle:
        requests = [json.loads(line) for line in handle.read().splitlines()]
else:
    requests = []
attempt = sum(record["stage"] == stage for record in requests) + 1
with open(log, "a") as output:
    output.write(json.dumps({"stage": stage, "key": key, "attempt": attempt}) + "\n")
object_path = os.path.join(root, "store", key)
mode = os.environ["FIXTURE_MODE"]
failing = stage == os.environ.get("FIXTURE_STAGE", "binary-put")
failing = failing and (not mode.endswith("-once") or attempt == 1)
secret = "X-Amz-Signature=fixture-private-signature"
def error(code):
    print(json.dumps({"Code": code, "Message": "Read timeout on endpoint URL: " + secret}), file=sys.stderr)
    sys.exit(254)
def commit():
    os.makedirs(os.path.dirname(object_path), exist_ok=True)
    with open(options["--body"], "rb") as source:
        body = source.read()
    if failing and mode == "committed-corrupt":
        body = b"conflicting retained bytes"
    with open(object_path, "wb") as destination:
        destination.write(body)
if failing and mode == "budget-timeout":
    sys.exit(124)
if failing and mode in ("cancel", "hard-timeout-once"):
    import signal, time
    if mode == "cancel":
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        with open(os.path.join(root, "ready"), "w") as output:
            output.write(str(os.getpid()) + "\n")
    time.sleep(300)
if failing and mode.startswith("committed-"):
    commit()
    print("aws: [ERROR]: Read timeout on endpoint URL: " + secret, file=sys.stderr)
    sys.exit(255)
if failing and (mode.startswith("connect") or mode == "cancel-backoff"):
    print("aws: [ERROR]: Connect timeout on endpoint URL: " + secret, file=sys.stderr)
    sys.exit(255)
if failing and mode == "service-once":
    error("ServiceUnavailable")
if failing and mode == "read-once":
    with open(positional[0], "wb") as destination:
        destination.write(b"partial")
    print("aws: [ERROR]: Read timeout on endpoint URL: " + secret, file=sys.stderr)
    sys.exit(255)
if failing and mode == "authorization":
    error("AccessDenied")
if failing and mode == "unknown":
    error("Unrecognized")
if failing and mode == "signal":
    sys.exit(130)
if operation == "put-object":
    if "--if-none-match" in options and os.path.exists(object_path):
        error("PreconditionFailed")
    commit()
elif operation == "head-object":
    if not os.path.exists(object_path):
        error("404")
    print(json.dumps({"ContentLength": os.stat(object_path).st_size}))
elif operation == "get-object":
    if not os.path.exists(object_path):
        error("NoSuchKey")
    destination = positional[0]
    assert not os.path.exists(destination), "partial read was reused"
    with open(object_path, "rb") as source, open(destination, "wb") as target:
        target.write(source.read())
else:
    raise AssertionError(operation)
"""

SLEEP = """#!/bin/sh
set -eu
printf '%s\\n' "$1" >>"$FIXTURE_ROOT/backoff"
if [ "${FIXTURE_MODE:-}" = "cancel-backoff" ]; then
    trap '' TERM
    printf '%s\\n' "$$" >"$FIXTURE_ROOT/ready"
    exec "$REAL_SLEEP" 300
fi
"""

TIMEOUT = """#!/bin/sh
set -eu
has_aws=0
for arg in "$@"; do
    if [ "$arg" = "aws" ]; then
        has_aws=1
        break
    fi
done
if [ "$has_aws" -eq 1 ]; then
    printf '["%s","%s"]\\n' "$1" "$2" >>"$FIXTURE_ROOT/deadlines"
    if [ "${FIXTURE_MODE:-}" = "hard-timeout-once" ] && [ ! -e "$FIXTURE_ROOT/shortened" ]; then
        : >"$FIXTURE_ROOT/shortened"
        first=$1
        shift 2
        exec "$REAL_TIMEOUT" "$first" 1s "$@"
    fi
fi
exec "$REAL_TIMEOUT" "$@"
"""

COMPRESSOR = """#!/bin/sh
set -eu
trap '' TERM
printf '%s\\n' "$$" >"$FIXTURE_ROOT/ready"
exec "$REAL_SLEEP" 300
"""


class PublicationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.real_timeout = shutil.which("timeout")
        cls.real_sleep = shutil.which("sleep")
        assert cls.real_timeout and cls.real_sleep
        toolchain, *guests = subprocess.check_output(
            [
                "bash",
                "-c",
                (
                    'source "$1/runner-binary-build/contract.env"; '
                    'source "$1/runner-guest-binaries.sh"; runner_guest_binaries_load; '
                    'printf "%s\\n" "$RUNNER_BINARY_TOOLCHAIN_IMAGE" "${RUNNER_GUEST_BINARIES[@]}"'
                ),
                "fixture",
                str(SCRIPTS),
            ],
            text=True,
        ).splitlines()
        cls.toolchain = toolchain
        cls.guests = guests

    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="runner-publication-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        fixture_bin = self.root / "bin"
        fixture_bin.mkdir()
        for name, source in (
            ("aws", PYTHON_SHEBANG + AWS),
            ("sleep", SLEEP),
            ("timeout", TIMEOUT),
        ):
            path = fixture_bin / name
            path.write_text(source)
            path.chmod(0o755)
        self.env = {
            **os.environ,
            "PATH": f"{fixture_bin}:{os.environ['PATH']}",
            "FIXTURE_ROOT": str(self.root),
            "FIXTURE_MODE": "success",
            "REAL_TIMEOUT": self.real_timeout,
            "REAL_SLEEP": self.real_sleep,
            "EXPECTED_TARGET": "aarch64-unknown-linux-musl",
            "EXPECTED_BINARY_INPUT_DIGEST": "a" * 64,
            "R2_ACCOUNT_ID": "fixture-account",
            "R2_BUCKET_NAME": "fixture-bucket",
            "AWS_ACCESS_KEY_ID": "fixture-access",
            "AWS_SECRET_ACCESS_KEY": SECRET,
            "REPO": "okou-ai/okou",
            "CURRENT_RUN_ID": "100",
            "PRODUCER_RUN_ATTEMPT": "1",
            "PRODUCER_EVENT": "pull_request",
            "PRODUCER_HEAD_SHA": "b" * 40,
            "PRODUCER_PR_NUMBER": "1",
            "GITHUB_OUTPUT": "",
            "RUNNER_TEMP": str(self.root),
            "RUNNER_PATH": str(self.root / "runner"),
            "FRESH_METADATA_PATH": str(self.root / "metadata.json"),
            "OUTPUT_DIR": str(self.root / "output"),
        }
        self.env.pop("RUNNER_BINARY_PUBLICATION_DEADLINE", None)
        self.binary = b"complete runner publication fixture\n"
        (self.root / "runner").write_bytes(self.binary)
        (self.root / "metadata.json").write_text(
            json.dumps(
                {
                    "schemaVersion": 1,
                    "target": self.env["EXPECTED_TARGET"],
                    "binaryInputDigest": "a" * 64,
                    "toolchainImage": self.toolchain,
                    "runnerSha256": hashlib.sha256(self.binary).hexdigest(),
                    "runnerSizeBytes": len(self.binary),
                    "guestSha256": {guest: "c" * 64 for guest in self.guests},
                }
            )
        )
        self.command = ["bash", str(SCRIPTS / "runner-binary-transport.sh"), "publish"]

    def requests(self, stage=None):
        path = self.root / "requests"
        records = (
            [json.loads(line) for line in path.read_text().splitlines()]
            if path.exists()
            else []
        )
        return [
            record for record in records if stage is None or record["stage"] == stage
        ]

    def request_limits(self):
        return [
            json.loads(line)[1]
            for line in (self.root / "deadlines").read_text().splitlines()
        ]

    def reference(self):
        return self.root / "store/runner-binaries/transports/100" / ("a" * 64 + ".json")

    def assert_clean(self):
        self.assertEqual(list(self.root.glob("runner-binary-transport.*")), [])
        self.assertEqual(list(self.root.glob("runner-binary-publish.*")), [])

    def publication_progress(self):
        # Report only fixture counts and stage names, never stderr or secrets.
        records = self.requests()
        stages = dict(sorted(Counter(record["stage"] for record in records).items()))
        backoff = self.root / "backoff"
        backoffs = backoff.read_bytes().count(b"\n") if backoff.exists() else 0
        return f"requests={len(records)}, stages={stages}, backoffs={backoffs}"

    def run_publication(self, mode, stage="binary-put", success=True, **extra):
        with subprocess.Popen(
            self.command,
            env={**self.env, "FIXTURE_MODE": mode, "FIXTURE_STAGE": stage, **extra},
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            start_new_session=True,
        ) as process:
            try:
                stdout, stderr = process.communicate(timeout=12)
            except subprocess.TimeoutExpired:
                progress = self.publication_progress()
                # Let the transport script retire its supervised timeout group first.
                process.terminate()
                try:
                    process.communicate(timeout=3)
                except subprocess.TimeoutExpired:
                    with contextlib.suppress(ProcessLookupError):
                        os.killpg(process.pid, signal.SIGKILL)
                    process.communicate()
                self.fail(
                    f"publication timed out after 12s ({mode}/{stage}): {progress}"
                )
            result = subprocess.CompletedProcess(
                self.command, process.returncode, stdout, stderr
            )
        self.assertEqual(result.returncode == 0, success, result.stdout + result.stderr)
        self.assertNotIn(SECRET, result.stdout + result.stderr)
        if success:
            manifest = self.root / "output/manifest.json"
            self.assertEqual(manifest.read_bytes(), self.reference().read_bytes())
            identity = json.loads(manifest.read_text())
            retained = self.root / "store" / identity["object"]["key"]
            self.assertEqual(
                subprocess.check_output(["zstd", "-q", "-d", "-c", str(retained)]),
                self.binary,
            )
        else:
            self.assertFalse((self.root / "output").exists())
        self.assert_clean()
        return result

    def test_connection_timeout_retries_before_any_read(self):
        result = self.run_publication("connect-once")
        self.assertIn("category=connect-timeout", result.stderr)
        self.assertEqual(
            [record["stage"] for record in self.requests()][:3],
            ["binary-put", "binary-put", "binary-head"],
        )
        self.assertEqual((self.root / "backoff").read_text().splitlines(), ["1"])

    def test_persistent_connection_timeout_exhausts_without_readiness(self):
        self.run_publication("connect", success=False)
        self.assertEqual(len(self.requests("binary-put")), 3)
        self.assertFalse(self.reference().exists())
        self.assertEqual((self.root / "backoff").read_text().splitlines(), ["1", "2"])

    def test_reference_connection_timeout_retries_after_binary_verification(self):
        self.run_publication("connect-once", "reference-put")
        self.assertEqual(len(self.requests("binary-put")), 1)
        self.assertEqual(len(self.requests("reference-put")), 2)

    def test_service_failure_checks_identity_before_retry(self):
        self.run_publication("service-once")
        self.assertEqual(
            [record["stage"] for record in self.requests()][:3],
            ["binary-put", "binary-head", "binary-put"],
        )

    def test_partial_verification_read_restarts(self):
        result = self.run_publication("read-once", "binary-get")
        self.assertIn("category=read-timeout", result.stderr)
        self.assertEqual(len(self.requests("binary-put")), 1)
        self.assertEqual(len(self.requests("binary-get")), 2)

    def test_committed_binary_with_lost_response_is_not_replayed(self):
        self.run_publication("committed-timeout")
        self.assertEqual(len(self.requests("binary-put")), 1)
        self.assertEqual(len(self.requests("binary-get")), 1)

    def test_committed_reference_with_lost_response_is_verified(self):
        self.run_publication("committed-timeout", "reference-put")
        self.assertEqual(len(self.requests("reference-put")), 1)
        self.assertEqual(len(self.requests("reference-get")), 1)

    def test_ambiguous_corrupt_binary_cannot_publish_readiness(self):
        self.run_publication("committed-corrupt", success=False)
        self.assertEqual(len(self.requests("binary-put")), 1)
        self.assertFalse(self.reference().exists())

    def test_conflicting_reference_is_not_overwritten_after_ambiguous_write(self):
        self.run_publication("committed-corrupt", "reference-put", success=False)
        self.assertEqual(len(self.requests("reference-put")), 1)
        self.assertEqual(self.reference().read_bytes(), b"conflicting retained bytes")

    def test_permanent_or_signal_errors_are_not_retried(self):
        for mode in ("authorization", "unknown", "signal"):
            with self.subTest(mode=mode):
                (self.root / "requests").unlink(missing_ok=True)
                self.run_publication(mode, success=False)
                self.assertEqual(len(self.requests()), 1)
                self.assertFalse(self.reference().exists())

    def test_hard_request_timeout_recovers_with_a_new_request(self):
        result = self.run_publication("hard-timeout-once")
        self.assertIn("category=timeout", result.stderr)
        self.assertEqual(len(self.requests("binary-put")), 2)
        self.assertTrue(all(int(limit[:-1]) <= 60 for limit in self.request_limits()))

    def test_shared_publication_deadline_stops_retry_and_cleans_up(self):
        # Give the PUT 30s plus the 5s cleanup reserve. Consume the 30s only
        # when AWS records the request, independent of publisher startup.
        clock = self.root / "bin/date"
        clock.write_text(
            """#!/bin/sh
set -eu
[ "$1" = +%s ]
if [ -s "$FIXTURE_ROOT/requests" ]; then echo 1030; else echo 1000; fi
"""
        )
        clock.chmod(0o755)
        result = self.run_publication(
            "budget-timeout", success=False, RUNNER_BINARY_PUBLICATION_DEADLINE="1035"
        )
        self.assertEqual(
            [record["stage"] for record in self.requests()],
            ["binary-put"],
            f"Expected one upload before budget exhaustion: {self.publication_progress()}",
        )
        self.assertEqual(self.request_limits(), ["30s"])
        self.assertIn("category=budget", result.stderr)
        self.assertFalse((self.root / "backoff").exists())
        self.assertFalse(self.reference().exists())

    def test_cancellation_retires_requests_and_backoff(self):
        for stage, mode in (
            ("compress", "cancel"),
            ("binary-put", "cancel"),
            ("reference-put", "cancel"),
            ("binary-put", "cancel-backoff"),
        ):
            with self.subTest(stage=stage):
                # Each subcase owns a fresh store and request log.
                shutil.rmtree(self.root / "store", ignore_errors=True)
                (self.root / "requests").unlink(missing_ok=True)
                compressor = self.root / "bin/zstd"
                if stage == "compress":
                    compressor.write_text(COMPRESSOR)
                    compressor.chmod(0o755)
                ready = self.root / "ready"
                os.mkfifo(ready)
                descriptor = os.open(ready, os.O_RDONLY | os.O_NONBLOCK)
                child_descriptor = None
                process = subprocess.Popen(
                    self.command,
                    env={**self.env, "FIXTURE_MODE": mode, "FIXTURE_STAGE": stage},
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                    start_new_session=True,
                )
                child_group = None
                try:
                    self.assertTrue(
                        select.select([descriptor], [], [], 5)[0],
                        "fixture did not become ready",
                    )
                    child = int(os.read(descriptor, 100).strip())
                    child_group = os.getpgid(child)
                    child_descriptor = os.pidfd_open(child)
                    process.terminate()
                    stdout, stderr = process.communicate(timeout=8)
                    self.assertNotEqual(process.returncode, 0)
                    self.assertNotIn(SECRET, stdout + stderr)
                    self.assertTrue(
                        select.select([child_descriptor], [], [], 3)[0],
                        "owned child survived cancellation",
                    )
                    self.assertFalse(self.reference().exists())
                    self.assertFalse((self.root / "output").exists())
                    self.assert_clean()
                finally:
                    for group in (child_group, process.pid):
                        if group is not None:
                            try:
                                os.killpg(group, signal.SIGKILL)
                            except ProcessLookupError:
                                # Normal cancellation may already have retired
                                # this fixture's process group.
                                pass
                    if process.poll() is None:
                        process.communicate()
                    if child_descriptor is not None:
                        os.close(child_descriptor)
                    os.close(descriptor)
                    ready.unlink()
                    compressor.unlink(missing_ok=True)


if __name__ == "__main__":
    unittest.main()
