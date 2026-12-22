"""Unit tests for android/scripts/r2-ci-cache.py."""

from datetime import datetime, timezone
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest

SCRIPT = Path(__file__).with_name("r2-ci-cache.py").resolve()
SPEC = importlib.util.spec_from_file_location("r2_ci_cache", SCRIPT)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)

ACCOUNT = "0123456789abcdef0123456789abcdef"
BUCKET = "vm0-user-storages-dev"
ACCESS_KEY = "test-access-key"
SECRET_KEY = "test-secret-key"


class MockR2Server(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = False

    def __init__(self) -> None:
        self.objects: dict[str, bytes] = {}
        self.requests: list[tuple[str, str, dict[str, str]]] = []
        self.fail_next_get = 0
        self.fail_next_put = 0
        self.truncate_next_get = 0
        self.truncate_next_404 = 0
        self.force_status: int | None = None
        self.accepted_connections = 0
        super().__init__(("127.0.0.1", 0), MockR2Handler)

    def get_request(self) -> tuple[socket.socket, object]:
        req, addr = super().get_request()
        self.accepted_connections += 1
        return req, addr


class MockR2Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server: MockR2Server  # type: ignore[assignment]

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _send(self, status: int, body: bytes = b"", headers: dict[str, str] | None = None) -> None:
        self.send_response(status)
        if headers:
            for k, v in headers.items():
                self.send_header(k, v)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)

    def do_GET(self) -> None:  # noqa: N802
        hdrs = {k.lower(): v for k, v in self.headers.items()}
        self.server.requests.append(("GET", self.path, hdrs))
        if self.server.force_status is not None:
            self._send(self.server.force_status)
            return
        if self.server.fail_next_get > 0:
            self.server.fail_next_get -= 1
            self._send(503)
            return
        data = self.server.objects.get(self.path)
        if data is None:
            if self.server.truncate_next_404 > 0:
                self.server.truncate_next_404 -= 1
                self.send_response(404)
                self.send_header("Content-Length", "50")
                self.close_connection = True
                self.end_headers()
                self.wfile.flush()
                return
            self._send(404)
            return
        if self.server.truncate_next_get > 0:
            self.server.truncate_next_get -= 1
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Connection", "close")
            self.close_connection = True
            self.end_headers()
            self.wfile.write(data[: max(1, len(data) // 2)])
            self.wfile.flush()
            return
        self._send(200, data)

    def do_PUT(self) -> None:  # noqa: N802
        hdrs = {k.lower(): v for k, v in self.headers.items()}
        length = int(hdrs.get("content-length", "0"))
        body = self.rfile.read(length)
        self.server.requests.append(("PUT", self.path, hdrs))
        if self.server.force_status is not None:
            self._send(self.server.force_status)
            return
        if self.server.fail_next_put > 0:
            self.server.fail_next_put -= 1
            self._send(500)
            return
        if hdrs.get("if-none-match") == "*" and self.path in self.server.objects:
            self._send(412)
            return
        self.server.objects[self.path] = body
        self._send(200)


class R2CiCacheTest(unittest.TestCase):
    def setUp(self) -> None:
        self.mock_r2 = MockR2Server()
        self.mock_thread = threading.Thread(
            target=self.mock_r2.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        self.mock_thread.start()
        self.endpoint = f"http://127.0.0.1:{self.mock_r2.server_address[1]}"
        self.client = MOD.R2Client(BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY, endpoint_url=self.endpoint)

    def tearDown(self) -> None:
        self.client.close()
        self.mock_r2.shutdown()
        self.mock_r2.server_close()
        self.mock_thread.join(timeout=5)

    def test_validate_r2_config_rejects_prod_bucket_and_bad_inputs(self) -> None:
        MOD.validate_r2_config(BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY)
        for bad in (
            ("vm0-user-storages-prod", ACCOUNT, ACCESS_KEY, SECRET_KEY),
            ("BAD_BUCKET-dev", ACCOUNT, ACCESS_KEY, SECRET_KEY),
            (BUCKET, "not-a-hex-account", ACCESS_KEY, SECRET_KEY),
            (BUCKET, ACCOUNT, "", SECRET_KEY),
            (BUCKET, ACCOUNT, ACCESS_KEY, ""),
        ):
            with self.assertRaises(ValueError):
                MOD.validate_r2_config(*bad)

    def test_sigv4_sign_deterministic_headers(self) -> None:
        fixed = datetime(2026, 12, 22, 6, 30, 0, tzinfo=timezone.utc)
        empty_sha = hashlib.sha256(b"").hexdigest()
        h1 = MOD.sigv4_sign(
            "PUT",
            f"{ACCOUNT}.r2.cloudflarestorage.com",
            f"/{BUCKET}/android-gradle-dependencies/gradle-cache-v1/{'a' * 32}",
            empty_sha,
            ACCESS_KEY,
            SECRET_KEY,
            extra_headers={"If-None-Match": "*"},
            now=fixed,
        )
        h2 = MOD.sigv4_sign(
            "PUT",
            f"{ACCOUNT}.r2.cloudflarestorage.com",
            f"/{BUCKET}/android-gradle-dependencies/gradle-cache-v1/{'a' * 32}",
            empty_sha,
            ACCESS_KEY,
            SECRET_KEY,
            extra_headers={"if-none-match": "*"},
            now=fixed,
        )
        self.assertEqual(h1, h2)
        self.assertIn("SignedHeaders=host;if-none-match;x-amz-content-sha256;x-amz-date", h1["Authorization"])
        self.assertTrue(h1["Authorization"].startswith(f"AWS4-HMAC-SHA256 Credential={ACCESS_KEY}/20261222/auto/s3/aws4_request"))

        # Official AWS S3 SigV4 GET Object test vector (us-east-1)
        aws_headers = MOD.sigv4_sign(
            "GET",
            "examplebucket.s3.amazonaws.com",
            "/test.txt",
            empty_sha,
            "AKIAIOSFODNN7EXAMPLE",
            "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            extra_headers={"Range": "bytes=0-9"},
            now=datetime(2013, 5, 24, 0, 0, 0, tzinfo=timezone.utc),
            region="us-east-1",
            service="s3",
        )
        self.assertEqual(
            aws_headers["Authorization"],
            "AWS4-HMAC-SHA256 "
            "Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, "
            "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, "
            "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
        )

    def test_gradle_proxy_roundtrip_immutability_chunked_100_continue_and_shutdown(self) -> None:
        token = "0" * 32
        proxy = MOD.GradleCacheProxyServer(("127.0.0.1", 0), self.client, token)
        t = threading.Thread(target=proxy.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        t.start()
        port = proxy.server_address[1]
        key1 = "a" * 32
        key2 = "b" * 32
        try:
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            try:
                # Wrong token rejected
                conn.request("GET", f"/wrong/{key1}")
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 404)

                # Health check
                conn.request("GET", f"/{token}/health")
                r = conn.getresponse()
                self.assertEqual(r.status, 200)
                self.assertEqual(r.read(), b"ok")

                # Miss before PUT
                conn.request("GET", f"/{token}/{key1}")
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 404)

                # PUT with Content-Length + transient R2 500 retry
                self.mock_r2.fail_next_put = 1
                payload = b"gradle-cache-entry-payload-1" * 100
                conn.request("PUT", f"/{token}/{key1}", body=payload, headers={"Content-Length": str(len(payload))})
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 200)

                # Duplicate PUT returns 200 via R2 412 (immutable, original preserved)
                conn.request("PUT", f"/{token}/{key1}", body=b"overwrite-attempt", headers={"Content-Length": "17"})
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 200)

                # GET hits original bytes (even after transient R2 503 retry)
                self.mock_r2.fail_next_get = 1
                conn.request("GET", f"/{token}/{key1}")
                r = conn.getresponse()
                self.assertEqual(r.status, 200)
                self.assertEqual(r.read(), payload)

                # Raw socket PUT with Expect: 100-continue AND Transfer-Encoding: chunked
                with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                    req_head = (
                        f"PUT /{token}/{key2} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{port}\r\n"
                        f"Expect: 100-continue\r\n"
                        f"Transfer-Encoding: chunked\r\n"
                        f"Connection: close\r\n\r\n"
                    ).encode("ascii")
                    sock.sendall(req_head)
                    interim = sock.recv(1024)
                    self.assertIn(b"100 Continue", interim)
                    sock.sendall(b"5\r\nhello\r\n6\r\n-world\r\n0\r\n\r\n")
                    resp_raw = b""
                    while True:
                        part = sock.recv(4096)
                        if not part:
                            break
                        resp_raw += part
                    self.assertIn(b"200 OK", resp_raw)

                conn.request("GET", f"/{token}/{key2}")
                r = conn.getresponse()
                self.assertEqual(r.status, 200)
                self.assertEqual(r.read(), b"hello-world")

                # Upstream 502 error degrades gracefully to 404/204 without tripping the breaker below threshold
                self.mock_r2.force_status = 502
                conn.request("GET", f"/{token}/{'c' * 32}")
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 404)
                conn.request("PUT", f"/{token}/{'c' * 32}", body=b"abc", headers={"Content-Length": "3"})
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 204)
                self.assertIsNone(r.getheader("Content-Length"))
                self.mock_r2.force_status = None

                # Shutdown returns accurate stats
                conn.request("POST", f"/{token}/shutdown", headers={"Content-Length": "0"})
                r = conn.getresponse()
                self.assertEqual(r.status, 200)
                stats = json.loads(r.read().decode("utf-8"))
                self.assertEqual(stats["hits"], 2)
                self.assertEqual(stats["misses"], 1)
                self.assertEqual(stats["puts"], 2)
                self.assertEqual(stats["already_cached"], 1)
                self.assertEqual(stats["skipped_oversized"], 0)
                self.assertEqual(stats["short_circuited"], 0)
                self.assertEqual(stats["circuit_open"], 0)
                self.assertEqual(stats["errors"], 2)
                self.assertEqual(stats["bytes_read"], len(payload) + len(b"hello-world"))
                self.assertEqual(stats["bytes_written"], len(payload) + len(b"hello-world"))
            finally:
                conn.close()
            t.join(timeout=5)
            self.assertFalse(t.is_alive())
        finally:
            proxy.shutdown()
            proxy.server_close()

    def test_truncated_r2_get_retries_and_never_serves_partial_200(self) -> None:
        token = "1" * 32
        proxy = MOD.GradleCacheProxyServer(("127.0.0.1", 0), self.client, token)
        t = threading.Thread(target=proxy.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        t.start()
        port = proxy.server_address[1]
        key = "e" * 32
        payload = b"complete-gradle-artifact-bytes-" * 50
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{key}"] = payload
        try:
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            try:
                # Single mid-transfer truncation triggers retry and returns complete bytes
                self.mock_r2.truncate_next_get = 1
                conn.request("GET", f"/{token}/{key}")
                r = conn.getresponse()
                self.assertEqual(r.status, 200)
                self.assertEqual(r.read(), payload)

                # Consecutive truncations degrade to 404 (never truncated 200 OK)
                self.mock_r2.truncate_next_get = 2
                conn.request("GET", f"/{token}/{key}")
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 404)
                self.assertEqual(proxy.snapshot_stats()["errors"], 1)

                # Truncated non-200 response with EOF must not poison the connection pool
                self.mock_r2.truncate_next_404 = 1
                status, _, _ = self.client.get_object(f"{MOD.GRADLE_PREFIX}/{'0' * 32}", max_bytes=1024)
                self.assertEqual(status, 404)
                self.assertEqual(self.client._pool.qsize(), 0)
            finally:
                conn.close()
        finally:
            proxy.shutdown()
            proxy.server_close()
            t.join(timeout=5)

    def test_oversized_expect_100_and_chunked_puts_degrade_without_rst(self) -> None:
        token = "2" * 32
        proxy = MOD.GradleCacheProxyServer(("127.0.0.1", 0), self.client, token)
        t = threading.Thread(target=proxy.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        t.start()
        port = proxy.server_address[1]
        key = "f" * 32
        orig_limit = MOD.MAX_GRADLE_ENTRY_BYTES
        orig_drain = MOD.MAX_DRAIN_BYTES
        try:
            # Oversized Expect: 100-continue with Content-Length returns 204 without 100 Continue
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                oversized_len = orig_limit + 1024
                sock.sendall(
                    (
                        f"PUT /{token}/{key} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{port}\r\n"
                        f"Expect: 100-continue\r\n"
                        f"Content-Length: {oversized_len}\r\n\r\n"
                    ).encode("ascii")
                )
                resp = b""
                while True:
                    part = sock.recv(4096)
                    if not part:
                        break
                    resp += part
                self.assertNotIn(b"100 Continue", resp)
                self.assertIn(b"204 No Content", resp)
                self.assertNotIn(b"Content-Length", resp)

            # Invalid route with Expect: 100-continue returns 404 without 100 Continue
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                sock.sendall(
                    (
                        f"PUT /wrong/{key} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{port}\r\n"
                        f"Expect: 100-continue\r\n"
                        f"Content-Length: 10\r\n\r\n"
                    ).encode("ascii")
                )
                resp = sock.recv(4096)
                self.assertNotIn(b"100 Continue", resp)
                self.assertIn(b"404", resp)

            # Oversized Content-Length PUT without Expect: 100-continue drains cleanly & keeps connection alive
            MOD.MAX_GRADLE_ENTRY_BYTES = 16
            MOD.MAX_DRAIN_BYTES = 64
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            try:
                conn.request("PUT", f"/{token}/{key}", body=b"x" * 32, headers={"Content-Length": "32"})
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 204)
                self.assertIsNone(r.getheader("Content-Length"))
                # Same keep-alive connection remains usable
                conn.request("GET", f"/{token}/health")
                r2 = conn.getresponse()
                self.assertEqual(r2.status, 200)
                self.assertEqual(r2.read(), b"ok")
            finally:
                conn.close()

            # Content-Length exceeding MAX_DRAIN_BYTES closes cleanly and increments errors
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                sock.sendall(
                    (
                        f"PUT /{token}/{key} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{port}\r\n"
                        f"Content-Length: 128\r\n\r\n"
                    ).encode("ascii")
                )
                resp = b""
                while True:
                    part = sock.recv(4096)
                    if not part:
                        break
                    resp += part
                self.assertIn(b"204 No Content", resp)
                self.assertIn(b"Connection: close", resp)

            # Oversized chunked PUT drains cleanly and preserves keep-alive for next request
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                sock.sendall(
                    (
                        f"PUT /{token}/{key} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{port}\r\n"
                        f"Expect: 100-continue\r\n"
                        f"Transfer-Encoding: chunked\r\n\r\n"
                    ).encode("ascii")
                )
                interim = sock.recv(1024)
                self.assertIn(b"100 Continue", interim)
                sock.sendall(b"a\r\n0123456789\r\na\r\nabcdefghij\r\n0\r\n\r\n")
                resp1 = b""
                while b"\r\n\r\n" not in resp1:
                    part = sock.recv(4096)
                    if not part:
                        break
                    resp1 += part
                self.assertIn(b"204 No Content", resp1)
                self.assertNotIn(b"Content-Length", resp1)
                # Keep-alive connection remains usable
                sock.sendall(
                    f"GET /{token}/health HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n".encode(
                        "ascii"
                    )
                )
                resp2 = b""
                while True:
                    part = sock.recv(4096)
                    if not part:
                        break
                    resp2 += part
                self.assertIn(b"200 OK", resp2)
                self.assertTrue(resp2.endswith(b"ok"))

            stats = proxy.snapshot_stats()
            self.assertEqual(stats["skipped_oversized"], 3)
            self.assertEqual(stats["errors"], 1)
            self.assertEqual(stats["puts"], 0)
        finally:
            MOD.MAX_GRADLE_ENTRY_BYTES = orig_limit
            MOD.MAX_DRAIN_BYTES = orig_drain
            proxy.shutdown()
            proxy.server_close()
            t.join(timeout=5)

    def test_r2_client_pools_and_reuses_connections_across_proxy_threads(self) -> None:
        token = "3" * 32
        proxy = MOD.GradleCacheProxyServer(("127.0.0.1", 0), self.client, token)
        t = threading.Thread(target=proxy.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        t.start()
        port = proxy.server_address[1]
        key = "1" * 32
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{key}"] = b"pooled-value"
        try:
            for _ in range(5):
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                try:
                    conn.request("GET", f"/{token}/{key}", headers={"Connection": "close"})
                    r = conn.getresponse()
                    self.assertEqual(r.status, 200)
                    self.assertEqual(r.read(), b"pooled-value")
                finally:
                    conn.close()
            self.assertEqual(self.mock_r2.accepted_connections, 1)
        finally:
            proxy.shutdown()
            proxy.server_close()
            t.join(timeout=5)

    def test_r2_client_retries_with_fresh_connection_when_multiple_pooled_sockets_are_stale(self) -> None:
        key = f"{MOD.GRADLE_PREFIX}/{'2' * 32}"
        self.mock_r2.objects[f"/{BUCKET}/{key}"] = b"fresh-after-stale"

        # Pre-populate the pool with two dead/closed connections
        for _ in range(2):
            stale = self.client._new_connection()
            stale.connect()
            assert stale.sock is not None
            stale.sock.close()
            self.client._release(stale, reusable=True)

        status, _, data = self.client.get_object(key, max_bytes=1024)
        self.assertEqual(status, 200)
        self.assertEqual(data, b"fresh-after-stale")

    def test_start_and_stop_gradle_proxy_cli_lifecycle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            control = root / "r2-gradle-cache.json"
            gh_env = root / "github_env"
            gh_out = root / "github_output"
            env = {
                "PATH": os.environ.get("PATH", ""),
                "R2_BUCKET_NAME": BUCKET,
                "R2_ACCOUNT_ID": ACCOUNT,
                "AWS_ACCESS_KEY_ID": ACCESS_KEY,
                "AWS_SECRET_ACCESS_KEY": SECRET_KEY,
                "GITHUB_ENV": str(gh_env),
                "GITHUB_OUTPUT": str(gh_out),
            }
            start_res = subprocess.run(
                [sys.executable, "-I", "-W", "error", str(SCRIPT), "start-gradle-proxy", "--control-file", str(control)],
                env=env,
                text=True,
                capture_output=True,
            )
            try:
                self.assertEqual(start_res.returncode, 0, start_res.stderr)
                self.assertEqual(start_res.stderr, "")
                self.assertEqual(gh_out.read_text(encoding="utf-8").strip(), "started=true")
                env_lines = dict(
                    line.split("=", 1) for line in gh_env.read_text(encoding="utf-8").splitlines()
                )
                control_data = json.loads(control.read_text(encoding="utf-8"))
                token = control_data["token"]
                self.assertIn(f"::add-mask::{token}", start_res.stdout)
                self.assertEqual(
                    env_lines["OKOU_GRADLE_REMOTE_CACHE_URL"],
                    f"http://127.0.0.1:{control_data['port']}/{token}/",
                )
                self.assertEqual(env_lines["OKOU_GRADLE_REMOTE_CACHE_PUSH"], "true")
                self.assertEqual(control.stat().st_mode & 0o777, 0o600)
                for secret in (ACCOUNT, BUCKET, ACCESS_KEY, SECRET_KEY, "r2.cloudflarestorage.com"):
                    self.assertNotIn(secret, start_res.stdout)
                    self.assertNotIn(secret, gh_env.read_text(encoding="utf-8"))
            finally:
                stop_res = subprocess.run(
                    [sys.executable, "-I", "-W", "error", str(SCRIPT), "stop-gradle-proxy", "--control-file", str(control)],
                    env={"PATH": os.environ.get("PATH", "")},
                    text=True,
                    capture_output=True,
                )
            self.assertEqual(stop_res.returncode, 0, stop_res.stderr)
            self.assertEqual(stop_res.stderr, "")
            self.assertIn(
                "hits=0 misses=0 puts=0 already_cached=0 skipped_oversized=0 "
                "short_circuited=0 circuit_open=0 errors=0",
                stop_res.stdout,
            )
            self.assertFalse(control.exists())

    def test_start_gradle_proxy_cleans_up_daemon_on_export_failure(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            control = root / "r2-gradle-cache.json"
            gh_env = root / "github_env"
            bad_out_dir = root / "github_output_dir"
            bad_out_dir.mkdir()
            env = {
                "PATH": os.environ.get("PATH", ""),
                "R2_BUCKET_NAME": BUCKET,
                "R2_ACCOUNT_ID": ACCOUNT,
                "AWS_ACCESS_KEY_ID": ACCESS_KEY,
                "AWS_SECRET_ACCESS_KEY": SECRET_KEY,
                "GITHUB_ENV": str(gh_env),
                "GITHUB_OUTPUT": str(bad_out_dir),
            }
            res = subprocess.run(
                [sys.executable, "-I", "-W", "error", str(SCRIPT), "start-gradle-proxy", "--control-file", str(control)],
                env=env,
                text=True,
                capture_output=True,
            )
            self.assertNotEqual(res.returncode, 0)
            self.assertFalse(control.exists())
            env_lines = dict(
                line.split("=", 1) for line in gh_env.read_text(encoding="utf-8").splitlines()
            )
            url = env_lines["OKOU_GRADLE_REMOTE_CACHE_URL"]
            port = int(url.split(":")[2].split("/", 1)[0])
            with self.assertRaises(ConnectionRefusedError):
                with socket.create_connection(("127.0.0.1", port), timeout=1):
                    pass

    def test_circuit_breaker_trips_on_auth_error_and_consecutive_failures(self) -> None:
        token = "4" * 32
        key = "3" * 32

        # Case 1: Immediate trip on 403 stops further R2 calls on GET, PUT, and Expect: 100-continue PUT
        proxy = MOD.GradleCacheProxyServer(("127.0.0.1", 0), self.client, token)
        t = threading.Thread(target=proxy.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        t.start()
        port = proxy.server_address[1]
        try:
            self.mock_r2.force_status = 403
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            try:
                conn.request("GET", f"/{token}/{key}")
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 404)
                req_count_after_403 = len(self.mock_r2.requests)

                # Subsequent GET and PUT must short-circuit locally without touching R2
                conn.request("GET", f"/{token}/{key}")
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 404)

                conn.request("PUT", f"/{token}/{key}", body=b"abc", headers={"Content-Length": "3"})
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 204)

                # Zero-length PUT and follow-up keep-alive GET stay framed cleanly while circuit is open
                conn.request("PUT", f"/{token}/{key}", body=b"", headers={"Content-Length": "0"})
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 204)

                conn.request("GET", f"/{token}/health")
                r = conn.getresponse()
                self.assertEqual(r.status, 200)
                self.assertEqual(r.read(), b"ok")
            finally:
                conn.close()

            # Chunked PUT while circuit is open drains cleanly and preserves keep-alive
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                sock.sendall(
                    (
                        f"PUT /{token}/{key} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{port}\r\n"
                        f"Transfer-Encoding: chunked\r\n\r\n"
                        f"5\r\nhello\r\n0\r\n\r\n"
                    ).encode("ascii")
                )
                resp1 = b""
                while b"\r\n\r\n" not in resp1:
                    part = sock.recv(4096)
                    if not part:
                        break
                    resp1 += part
                self.assertIn(b"204 No Content", resp1)
                sock.sendall(
                    f"GET /{token}/health HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n".encode(
                        "ascii"
                    )
                )
                resp2 = b""
                while True:
                    part = sock.recv(4096)
                    if not part:
                        break
                    resp2 += part
                self.assertIn(b"200 OK", resp2)
                self.assertTrue(resp2.endswith(b"ok"))

            # Expect: 100-continue PUT short-circuits before 100 Continue
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                sock.sendall(
                    (
                        f"PUT /{token}/{key} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{port}\r\n"
                        f"Expect: 100-continue\r\n"
                        f"Content-Length: 1024\r\n\r\n"
                    ).encode("ascii")
                )
                resp = b""
                while True:
                    part = sock.recv(4096)
                    if not part:
                        break
                    resp += part
                self.assertNotIn(b"100 Continue", resp)
                self.assertIn(b"204 No Content", resp)

            self.assertEqual(len(self.mock_r2.requests), req_count_after_403)
            stats = proxy.snapshot_stats()
            self.assertEqual(stats["circuit_open"], 1)
            self.assertEqual(stats["errors"], 1)
            self.assertEqual(stats["short_circuited"], 5)
        finally:
            self.mock_r2.force_status = None
            proxy.shutdown()
            proxy.server_close()
            t.join(timeout=5)

        # Case 2: Consecutive 503 errors reset on healthy 404, then trip at threshold
        client2 = MOD.R2Client(BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY, endpoint_url=self.endpoint)
        proxy2 = MOD.GradleCacheProxyServer(("127.0.0.1", 0), client2, token)
        t2 = threading.Thread(target=proxy2.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        t2.start()
        port2 = proxy2.server_address[1]
        try:
            conn = http.client.HTTPConnection("127.0.0.1", port2, timeout=5)
            try:
                # 4 failures followed by a healthy 404 must reset consecutive error counter
                self.mock_r2.force_status = 503
                for _ in range(MOD.CIRCUIT_BREAKER_THRESHOLD - 1):
                    conn.request("GET", f"/{token}/{key}")
                    r = conn.getresponse()
                    r.read()
                    self.assertEqual(r.status, 404)
                self.assertEqual(proxy2.snapshot_stats()["circuit_open"], 0)

                self.mock_r2.force_status = None
                conn.request("GET", f"/{token}/{key}")
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 404)
                self.assertEqual(proxy2.snapshot_stats()["misses"], 1)

                # Now CIRCUIT_BREAKER_THRESHOLD consecutive failures trip the breaker
                self.mock_r2.force_status = 503
                for _ in range(MOD.CIRCUIT_BREAKER_THRESHOLD):
                    conn.request("GET", f"/{token}/{key}")
                    r = conn.getresponse()
                    r.read()
                    self.assertEqual(r.status, 404)
                self.assertEqual(proxy2.snapshot_stats()["circuit_open"], 1)

                req_before_short = len(self.mock_r2.requests)
                conn.request("GET", f"/{token}/{key}")
                r = conn.getresponse()
                r.read()
                self.assertEqual(r.status, 404)
                self.assertEqual(len(self.mock_r2.requests), req_before_short)
                self.assertEqual(proxy2.snapshot_stats()["short_circuited"], 1)
            finally:
                conn.close()
        finally:
            self.mock_r2.force_status = None
            proxy2.shutdown()
            proxy2.server_close()
            t2.join(timeout=5)

    def test_r2_client_does_not_retry_timeout_error(self) -> None:
        # Listen on a socket that accepts but never responds so the client times out cleanly.
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.bind(("127.0.0.1", 0))
        listener.listen(4)
        listener.settimeout(0.05)
        port = listener.getsockname()[1]
        ready_event = threading.Event()
        accepted_event = threading.Event()
        stop_event = threading.Event()
        accepted: list[socket.socket] = []

        def accept_loop() -> None:
            ready_event.set()
            while not stop_event.is_set():
                try:
                    sock, _ = listener.accept()
                except TimeoutError:
                    continue
                except OSError:
                    return
                accepted.append(sock)
                accepted_event.set()

        thread = threading.Thread(target=accept_loop, daemon=True)
        thread.start()
        self.assertTrue(ready_event.wait(timeout=2))
        slow_client = MOD.R2Client(
            BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY, endpoint_url=f"http://127.0.0.1:{port}", timeout=0.15
        )
        try:
            with self.assertRaises(TimeoutError):
                slow_client.get_object(f"{MOD.GRADLE_PREFIX}/{'5' * 32}", max_bytes=1024)
            # Only 1 attempt (not retried on TimeoutError)
            self.assertTrue(accepted_event.wait(timeout=2))
            self.assertEqual(len(accepted), 1)
        finally:
            stop_event.set()
            slow_client.close()
            listener.close()
            thread.join(timeout=2)
            for sock in accepted:
                sock.close()
        self.assertFalse(thread.is_alive())

    def test_stop_gradle_proxy_handles_corrupt_control_files_and_empty_runner_temp(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # Missing control file exits 0 cleanly
            missing = root / "missing.json"
            res = subprocess.run(
                [sys.executable, "-I", "-W", "error", str(SCRIPT), "stop-gradle-proxy", "--control-file", str(missing)],
                env={"PATH": os.environ.get("PATH", "")},
                text=True,
                capture_output=True,
            )
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertEqual(res.stderr, "")

            for name, payload in (
                ("non-utf8.json", b"\xff\xfe\xfd"),
                ("bad-json.json", b"{not-json"),
                ("non-dict.json", b"[]"),
                ("bad-port-type.json", b'{"port": "abc", "pid": 1, "token": "00000000000000000000000000000000"}'),
                ("bool-pid.json", b'{"port": 8080, "pid": true, "token": "00000000000000000000000000000000"}'),
                ("null-token.json", b'{"port": 8080, "pid": 1, "token": null}'),
                ("short-token.json", b'{"port": 8080, "pid": 1, "token": "t"}'),
                ("non-ascii-token.json", '{"port": 8080, "pid": 1, "token": "bad\\u00e9"}'.encode("utf-8")),
                ("out-of-range-port.json", b'{"port": 99999, "pid": 1, "token": "00000000000000000000000000000000"}'),
            ):
                ctrl = root / name
                ctrl.write_bytes(payload)
                res = subprocess.run(
                    [sys.executable, "-I", "-W", "error", str(SCRIPT), "stop-gradle-proxy", "--control-file", str(ctrl)],
                    env={"PATH": os.environ.get("PATH", "")},
                    text=True,
                    capture_output=True,
                )
                self.assertEqual(res.returncode, 0, (name, res.stderr))
                self.assertEqual(res.stderr, "", name)
                self.assertFalse(ctrl.exists(), name)

        # Verify self-pipe SIGTERM shutdown exits cleanly
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ctrl = root / "sigterm.json"
            env = {
                "PATH": os.environ.get("PATH", ""),
                "R2_BUCKET_NAME": BUCKET,
                "R2_ACCOUNT_ID": ACCOUNT,
                "AWS_ACCESS_KEY_ID": ACCESS_KEY,
                "AWS_SECRET_ACCESS_KEY": SECRET_KEY,
            }
            proc = subprocess.Popen(
                [sys.executable, "-I", "-W", "error", str(SCRIPT), "gradle-proxy", "--control-file", str(ctrl)],
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            try:
                deadline = time.monotonic() + 5.0
                while time.monotonic() < deadline and not ctrl.is_file():
                    self.assertIsNone(proc.poll())
                    time.sleep(0.02)
                self.assertTrue(ctrl.is_file())
                proc.terminate()
                _, stderr = proc.communicate(timeout=5)
                self.assertEqual(proc.returncode, 0, stderr)
                self.assertEqual(stderr, "")
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=2)

        old_runner_temp = os.environ.get("RUNNER_TEMP")
        try:
            os.environ["RUNNER_TEMP"] = ""
            ctrl_path = MOD.default_control_file()
            self.assertEqual(ctrl_path.name, "r2-gradle-cache.json")
            self.assertNotEqual(str(ctrl_path.parent), ".")
        finally:
            if old_runner_temp is None:
                os.environ.pop("RUNNER_TEMP", None)
            else:
                os.environ["RUNNER_TEMP"] = old_runner_temp

    def test_cli_rejects_prod_bucket_before_starting(self) -> None:
        env = {
            "PATH": os.environ.get("PATH", ""),
            "R2_BUCKET_NAME": "vm0-user-storages-prod",
            "R2_ACCOUNT_ID": ACCOUNT,
            "AWS_ACCESS_KEY_ID": ACCESS_KEY,
            "AWS_SECRET_ACCESS_KEY": SECRET_KEY,
        }
        res = subprocess.run(
            [sys.executable, "-I", str(SCRIPT), "start-gradle-proxy"],
            env=env,
            text=True,
            capture_output=True,
        )
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("-dev", res.stderr)


if __name__ == "__main__":
    unittest.main()
