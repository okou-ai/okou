"""Unit tests for android/scripts/r2-ci-cache.py."""

from contextlib import closing, contextmanager
from datetime import datetime, timedelta, timezone
from email.utils import format_datetime
import gc
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import json
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
import warnings
import zipfile

SCRIPT = Path(__file__).with_name("r2-ci-cache.py").resolve()
SPEC = importlib.util.spec_from_file_location("r2_ci_cache", SCRIPT)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)

ACCOUNT = "0123456789abcdef0123456789abcdef"
BUCKET = "vm0-user-storages-dev"
ACCESS_KEY = "test-access-key"
SECRET_KEY = "test-secret-key"


def read_response(sock, *, headers_only=False):
    response = bytearray()
    while chunk := sock.recv(4096):
        response.extend(chunk)
        if headers_only and b"\r\n\r\n" in response:
            break
    return bytes(response)


class MockR2Server(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = False

    def __init__(self) -> None:
        self.objects: dict[str, bytes] = {}
        self.object_headers: dict[str, dict[str, str]] = {}
        self.path_status_overrides: dict[tuple[str, str], int] = {}
        self.entered: dict[str, threading.Event] = {}
        self.release: dict[str, threading.Event] = {}
        self.put_entered: dict[str, threading.Event] = {}
        self.put_release: dict[str, threading.Event] = {}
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

    def _send(
        self,
        status: int,
        body: bytes = b"",
        headers: dict[str, str] | None = None,
        *,
        head_only: bool = False,
        content_length: int | None = None,
    ) -> None:
        self.send_response(status)
        if headers:
            for k, v in headers.items():
                self.send_header(k, v)
        self.send_header("Content-Length", str(content_length if content_length is not None else len(body)))
        self.end_headers()
        if not head_only and body:
            self.wfile.write(body)

    def do_HEAD(self) -> None:  # noqa: N802
        hdrs = {k.lower(): v for k, v in self.headers.items()}
        self.server.requests.append(("HEAD", self.path, hdrs))
        if self.server.force_status is not None:
            self._send(self.server.force_status, head_only=True)
            return
        if self.server.fail_next_get > 0:
            self.server.fail_next_get -= 1
            self._send(503, head_only=True)
            return
        data = self.server.objects.get(self.path)
        if data is None:
            self._send(404, head_only=True)
            return
        self._send(200, head_only=True, content_length=len(data))

    def do_GET(self) -> None:  # noqa: N802
        hdrs = {k.lower(): v for k, v in self.headers.items()}
        self.server.requests.append(("GET", self.path, hdrs))
        entered = self.server.entered.get(self.path)
        if entered is not None:
            entered.set()
        release = self.server.release.get(self.path)
        if release is not None:
            release.wait(timeout=5)
        override = self.server.path_status_overrides.get(("GET", self.path))
        if override is not None:
            self._send(override)
            return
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
        self._send(200, data, headers=self.server.object_headers.get(self.path))

    def do_PUT(self) -> None:  # noqa: N802
        hdrs = {k.lower(): v for k, v in self.headers.items()}
        length = int(hdrs.get("content-length", "0"))
        body = self.rfile.read(length)
        self.server.requests.append(("PUT", self.path, hdrs))
        put_entered = self.server.put_entered.get(self.path)
        if put_entered is not None:
            put_entered.set()
        put_release = self.server.put_release.get(self.path)
        if put_release is not None:
            put_release.wait(timeout=5)
        override = self.server.path_status_overrides.get(("PUT", self.path))
        if override is not None:
            self._send(override)
            return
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


class MockMavenServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = False

    def __init__(self) -> None:
        self.objects: dict[str, bytes] = {}
        self.status_overrides: dict[str, int] = {}
        self.redirects: dict[str, tuple[int, str | None]] = {}
        self.omit_head_length: set[str] = set()
        self.requests: list[tuple[str, str]] = []
        self.truncate_next_get = 0
        self.entered: dict[str, threading.Event] = {}
        self.release: dict[str, threading.Event] = {}
        super().__init__(("127.0.0.1", 0), MockMavenHandler)


class MockMavenHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server: MockMavenServer  # type: ignore[assignment]

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _serve(self, *, head_only: bool) -> None:
        self.server.requests.append(("HEAD" if head_only else "GET", self.path))
        entered = self.server.entered.get(self.path)
        if entered is not None:
            entered.set()
        release = self.server.release.get(self.path)
        if release is not None:
            release.wait(timeout=5)
        redirect = self.server.redirects.get(self.path)
        if redirect is not None:
            code, location = redirect
            self.send_response(code)
            if location is not None:
                self.send_header("Location", location)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        override = self.server.status_overrides.get(self.path)
        if override is not None:
            self.send_response(override)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        data = self.server.objects.get(self.path)
        if data is None:
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if not head_only and self.server.truncate_next_get > 0:
            self.server.truncate_next_get -= 1
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Connection", "close")
            self.close_connection = True
            self.end_headers()
            self.wfile.write(data[: max(1, len(data) // 2)])
            self.wfile.flush()
            return
        self.send_response(200)
        if not (head_only and self.path in self.server.omit_head_length):
            self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if not head_only:
            self.wfile.write(data)
            self.wfile.flush()

    def do_HEAD(self) -> None:  # noqa: N802
        self._serve(head_only=True)

    def do_GET(self) -> None:  # noqa: N802
        self._serve(head_only=False)


class R2CiCacheTest(unittest.TestCase):
    def setUp(self) -> None:
        self.mock_r2 = MockR2Server()
        self.mock_thread = threading.Thread(
            target=self.mock_r2.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        self.mock_thread.start()
        self.endpoint = f"http://127.0.0.1:{self.mock_r2.server_address[1]}"
        self.client = self.new_client()

    def new_client(self):
        return MOD.R2Client(BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY, endpoint_url=self.endpoint)

    @staticmethod
    def connect(port):
        return closing(http.client.HTTPConnection("127.0.0.1", port, timeout=5))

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

        def sign(header):
            return MOD.sigv4_sign(
                "PUT",
                f"{ACCOUNT}.r2.cloudflarestorage.com",
                f"/{BUCKET}/android-gradle-dependencies/gradle-cache-v1/{'a' * 32}",
                empty_sha,
                ACCESS_KEY,
                SECRET_KEY,
                extra_headers={header: "*"},
                now=fixed,
            )

        h1 = sign("If-None-Match")
        h2 = sign("if-none-match")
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

    @contextmanager
    def proxy(self, token, *, client=None, gradle_user_home=None, maven_upstreams=None, **seed_kwargs):
        kwargs = dict(seed_kwargs)
        if gradle_user_home is not None:
            kwargs["gradle_user_home"] = gradle_user_home
        if maven_upstreams is not None:
            kwargs["maven_upstreams"] = maven_upstreams
        proxy = MOD.GradleCacheProxyServer(
            ("127.0.0.1", 0), self.client if client is None else client, token, **kwargs
        )
        thread = threading.Thread(target=proxy.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        thread.start()
        try:
            yield proxy, proxy.server_address[1], thread
        finally:
            self.mock_r2.force_status = None
            proxy.shutdown()
            proxy.server_close()
            thread.join(timeout=5)

    def maven_proxy(self, token, home, *upstreams):
        return self.proxy(token, gradle_user_home=home, maven_upstreams=upstreams)

    @contextmanager
    def maven_server(self):
        srv = MockMavenServer()
        thread = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        thread.start()
        try:
            yield srv, f"http://127.0.0.1:{srv.server_address[1]}"
        finally:
            srv.shutdown()
            srv.server_close()
            thread.join(timeout=5)

    def assert_stats(self, stats, **expected):
        for name, count in expected.items():
            self.assertEqual(stats[name], count, name)

    def assert_request(self, conn, status, method, path, *, expected=None, no_length=False, **kwargs):
        conn.request(method, path, **kwargs)
        response = conn.getresponse()
        body = response.read()
        self.assertEqual(status, response.status, f"{method} {path}")
        if expected is not None:
            self.assertEqual(expected, body)
        if no_length:
            self.assertIsNone(response.getheader("Content-Length"))

    @staticmethod
    def _wait_gradle_puts_idle(proxy, *, timeout: float = 5.0) -> None:
        deadline = time.monotonic() + timeout
        with proxy._put_cond:
            while proxy._put_queue or proxy._put_active > 0:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise AssertionError("background Gradle PUT workers did not become idle")
                proxy._put_cond.wait(timeout=remaining)

    def test_gradle_proxy_roundtrip_immutability_chunked_100_continue_and_shutdown(self) -> None:
        token = "0" * 32
        key1 = "a" * 32
        key2 = "b" * 32
        with self.proxy(token) as (proxy, port, t):
            with self.connect(port) as conn:
                # Wrong token rejected
                self.assert_request(conn, 404, "GET", f"/wrong/{key1}")

                # Health check
                self.assert_request(conn, 200, "GET", f"/{token}/health", expected=b"ok")

                # Miss before PUT
                self.assert_request(conn, 404, "GET", f"/{token}/{key1}")

                # PUT with Content-Length + transient R2 500 retry
                self.mock_r2.fail_next_put = 1
                payload = b"gradle-cache-entry-payload-1" * 100
                self.assert_request(conn, 200, "PUT", f"/{token}/{key1}", body=payload, headers={"Content-Length": str(len(payload))})
                self._wait_gradle_puts_idle(proxy)

                # Duplicate PUT returns 200 via R2 412 (immutable, original preserved)
                self.assert_request(conn, 200, "PUT", f"/{token}/{key1}", body=b"overwrite-attempt", headers={"Content-Length": "17"})
                self._wait_gradle_puts_idle(proxy)

                # GET hits original bytes from R2 (even after transient R2 503 retry)
                self.mock_r2.fail_next_get = 1
                self.assert_request(conn, 200, "GET", f"/{token}/{key1}", expected=payload)

                # Raw socket PUT with Expect: 100-continue AND Transfer-Encoding: chunked
                with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                    self.send_put(
                        sock, port, f"/{token}/{key2}", "Expect: 100-continue",
                        "Transfer-Encoding: chunked", "Connection: close",
                    )
                    interim = sock.recv(1024)
                    self.assertIn(b"100 Continue", interim)
                    sock.sendall(b"5\r\nhello\r\n6\r\n-world\r\n0\r\n\r\n")
                    resp_raw = read_response(sock)
                    self.assertIn(b"200 OK", resp_raw)

                self._wait_gradle_puts_idle(proxy)
                self.assert_request(conn, 200, "GET", f"/{token}/{key2}", expected=b"hello-world")

                # Upstream 502 error degrades gracefully (GET -> 404, async PUT records error) without tripping breaker
                self.mock_r2.force_status = 502
                self.assert_request(conn, 404, "GET", f"/{token}/{'c' * 32}")
                self.assert_request(conn, 200, "PUT", f"/{token}/{'c' * 32}", body=b"abc", headers={"Content-Length": "3"})
                self._wait_gradle_puts_idle(proxy)
                self.mock_r2.force_status = None

                # Shutdown returns accurate stats
                conn.request("POST", f"/{token}/shutdown", headers={"Content-Length": "0"})
                r = conn.getresponse()
                self.assertEqual(r.status, 200)
                stats = json.loads(r.read().decode("utf-8"))
                self.assert_stats(
                    stats,
                    hits=2, misses=1, puts=2, already_cached=1, skipped_oversized=0, short_circuited=0,
                    circuit_open=0, errors=2,
                )
                self.assertEqual(stats["bytes_read"], len(payload) + len(b"hello-world"))
                self.assertEqual(stats["bytes_written"], len(payload) + len(b"hello-world"))
            t.join(timeout=5)
            self.assertFalse(t.is_alive())

    def test_gradle_put_is_nonblocking_consistent_deduplicated_and_drained_on_shutdown(self) -> None:
        token = "a" * 32
        key1 = "1" * 32
        key2 = "2" * 32
        path1 = f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{key1}"
        path2 = f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{key2}"
        seed_path = f"/{BUCKET}/{MOD.GRADLE_SEED_PREFIX}/release-smoke-apk.zip"
        payload1 = b"r8-cache-entry-payload-" * 20
        payload2 = b"compile-entry-payload-" * 10

        put_entered = threading.Event()
        put_release = threading.Event()
        self.mock_r2.put_entered[path1] = put_entered
        self.mock_r2.put_release[path1] = put_release
        client = self.new_client()
        try:
            with self.proxy(
                token,
                client=client,
                seed_family="release-smoke-apk",
                seed_writer=True,
                max_put_workers=2,
            ) as (proxy, port, _):
                self._wait_seed_loader(proxy)
                with self.connect(port) as conn:
                    # PUT returns 200 immediately while R2 upload is blocked.
                    self.assert_request(
                        conn, 200, "PUT", f"/{token}/{key1}", body=payload1, headers={"Content-Length": str(len(payload1))}
                    )
                    self.assertTrue(put_entered.wait(timeout=5))
                    self.assertNotIn(path1, self.mock_r2.objects)

                    # Same-session GET serves the in-flight entry directly; duplicate PUT deduplicates without overwriting.
                    self.assert_request(conn, 200, "GET", f"/{token}/{key1}", expected=payload1)
                    self.assert_request(
                        conn, 200, "PUT", f"/{token}/{key1}", body=b"overwrite-inflight", headers={"Content-Length": "18"}
                    )
                    self.assert_request(conn, 200, "GET", f"/{token}/{key1}", expected=payload1)

                    # A second PUT uploads in parallel on another worker without waiting on key1.
                    key2_entered = threading.Event()
                    self.mock_r2.put_entered[path2] = key2_entered
                    try:
                        self.assert_request(
                            conn, 200, "PUT", f"/{token}/{key2}", body=payload2, headers={"Content-Length": str(len(payload2))}
                        )
                        self.assertTrue(key2_entered.wait(timeout=5))
                    finally:
                        self.mock_r2.put_entered.pop(path2, None)

                # Concurrent shutdowns both wait for key1 to finish uploading before finalizing seed and stats.
                results: list[dict[str, int | str]] = []
                errors: list[Exception] = []
                drain_started = threading.Event()
                orig_drain = proxy.drain_gradle_puts
                drain_calls = 0
                drain_guard = threading.Lock()

                def observed_drain(*, timeout: float) -> bool:
                    nonlocal drain_calls
                    with drain_guard:
                        drain_calls += 1
                        if drain_calls >= 2:
                            drain_started.set()
                    return orig_drain(timeout=timeout)

                proxy.drain_gradle_puts = observed_drain  # type: ignore[method-assign]

                def call_shutdown() -> None:
                    try:
                        with self.connect(port) as sconn:
                            sconn.request("POST", f"/{token}/shutdown?publish_seed=1", headers={"Content-Length": "0"})
                            resp = sconn.getresponse()
                            self.assertEqual(resp.status, 200)
                            results.append(json.loads(resp.read().decode("utf-8")))
                    except Exception as exc:  # pragma: no cover - surfaced by assertion
                        errors.append(exc)

                t1 = threading.Thread(target=call_shutdown)
                t2 = threading.Thread(target=call_shutdown)
                t1.start()
                t2.start()
                self.assertTrue(drain_started.wait(timeout=5))
                drain_flag_deadline = time.monotonic() + 5.0
                while not proxy.is_put_draining():
                    self.assertLess(time.monotonic(), drain_flag_deadline)
                    time.sleep(0.001)
                self.assertEqual(results, [])

                # New PUTs arriving after shutdown drain begins short-circuit cleanly (including Expect: 100-continue).
                with self.connect(port) as conn:
                    self.assert_request(
                        conn, 204, "PUT", f"/{token}/{'3' * 32}", body=b"late", headers={"Content-Length": "4"}, no_length=True
                    )
                with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                    self.send_put(sock, port, f"/{token}/{'4' * 32}", "Expect: 100-continue", "Content-Length: 4")
                    resp_raw = read_response(sock)
                    self.assertNotIn(b"100 Continue", resp_raw)
                    self.assertIn(b"204 No Content", resp_raw)

                put_release.set()
                t1.join(timeout=5)
                t2.join(timeout=5)
                self.assertEqual(errors, [])
                self.assertEqual(len(results), 2)
                for stats in results:
                    self.assert_stats(
                        stats,
                        hits=2,
                        puts=2,
                        already_cached=1,
                        short_circuited=2,
                        errors=0,
                        seed_refresh="published",
                    )
                    self.assertEqual(stats["bytes_written"], len(payload1) + len(payload2))

                self.assertEqual(self.mock_r2.objects[path1], payload1)
                self.assertEqual(self.mock_r2.objects[path2], payload2)
                self.assertIn(seed_path, self.mock_r2.objects)
                key1_r2_puts = [req for req in self.mock_r2.requests if req[0] == "PUT" and req[1] == path1]
                self.assertEqual(len(key1_r2_puts), 1)
                with zipfile.ZipFile(io.BytesIO(self.mock_r2.objects[seed_path]), "r") as zf:
                    self.assertEqual(set(zf.namelist()), {key1, key2})
        finally:
            put_release.set()
            self.mock_r2.put_entered.pop(path1, None)
            self.mock_r2.put_release.pop(path1, None)
            client.close()

    def test_idle_gradle_put_worker_releases_uploaded_body(self) -> None:
        released = threading.Event()

        class Payload(bytes):
            def __del__(self) -> None:
                released.set()

        key = "f" * 32
        with self.proxy("a" * 32) as (proxy, _, _):
            self.assertEqual(proxy.enqueue_gradle_put(key, Payload(b"entry")), "enqueued")
            self._wait_gradle_puts_idle(proxy)
            self.assertEqual(self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{key}"], b"entry")
            gc.collect()
            self.assertTrue(released.is_set())

    def test_gradle_async_put_backpressure_circuit_breaker_and_shutdown_timeout(self) -> None:
        token = "b" * 32
        k1 = "1" * 32
        k2 = "2" * 32
        k3 = "3" * 32
        p1 = f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k1}"
        p2 = f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k2}"
        p3 = f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k3}"

        # 1. Byte-budget backpressure degrades to 204 without blocking and recovers once uploads finish.
        entered = threading.Event()
        release = threading.Event()
        self.mock_r2.put_entered[p1] = entered
        self.mock_r2.put_release[p1] = release
        c1 = self.new_client()
        try:
            with self.proxy(token, client=c1, max_async_put_bytes=64, max_put_workers=1) as (proxy, port, _):
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "PUT", f"/{token}/{k1}", body=b"a" * 40, headers={"Content-Length": "40"})
                    self.assertTrue(entered.wait(timeout=5))
                    # 40 + 30 > 64 -> backpressure short-circuits cleanly with 204.
                    self.assert_request(conn, 204, "PUT", f"/{token}/{k2}", body=b"b" * 30, headers={"Content-Length": "30"}, no_length=True)
                    # 40 + 20 <= 64 -> fits and queues behind k1.
                    self.assert_request(conn, 200, "PUT", f"/{token}/{k3}", body=b"c" * 20, headers={"Content-Length": "20"})

                release.set()
                self._wait_gradle_puts_idle(proxy)
                self.assertEqual(self.mock_r2.objects[p1], b"a" * 40)
                self.assertNotIn(p2, self.mock_r2.objects)
                self.assertEqual(self.mock_r2.objects[p3], b"c" * 20)
                self.assert_stats(proxy.snapshot_stats(), puts=2, short_circuited=1, errors=0)

                # Once in-flight bytes are released, k2 can now be accepted and uploaded.
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "PUT", f"/{token}/{k2}", body=b"b" * 30, headers={"Content-Length": "30"})
                self._wait_gradle_puts_idle(proxy)
                self.assertEqual(self.mock_r2.objects[p2], b"b" * 30)
                self.assert_stats(proxy.snapshot_stats(), puts=3, short_circuited=1, errors=0)
        finally:
            release.set()
            self.mock_r2.put_entered.pop(p1, None)
            self.mock_r2.put_release.pop(p1, None)
            c1.close()

        # 2. Auth 403 in a background PUT trips the breaker and short-circuits queued remaining PUTs without touching R2.
        self.mock_r2.objects.clear()
        self.mock_r2.requests.clear()
        entered2 = threading.Event()
        release2 = threading.Event()
        self.mock_r2.put_entered[p1] = entered2
        self.mock_r2.put_release[p1] = release2
        self.mock_r2.path_status_overrides[("PUT", p1)] = 403
        c2 = self.new_client()
        try:
            with self.proxy(token, client=c2, max_put_workers=1) as (proxy, port, _):
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "PUT", f"/{token}/{k1}", body=b"x" * 10, headers={"Content-Length": "10"})
                    self.assertTrue(entered2.wait(timeout=5))
                    self.assert_request(conn, 200, "PUT", f"/{token}/{k2}", body=b"y" * 10, headers={"Content-Length": "10"})
                    self.assert_request(conn, 200, "PUT", f"/{token}/{k3}", body=b"z" * 10, headers={"Content-Length": "10"})
                release2.set()
                self._wait_gradle_puts_idle(proxy)
                self.assert_stats(proxy.snapshot_stats(), circuit_open=1, errors=1, short_circuited=2, puts=0)
                r2_put_paths = [req[1] for req in self.mock_r2.requests if req[0] == "PUT"]
                self.assertEqual(r2_put_paths, [p1])
        finally:
            release2.set()
            self.mock_r2.put_entered.pop(p1, None)
            self.mock_r2.put_release.pop(p1, None)
            self.mock_r2.path_status_overrides.pop(("PUT", p1), None)
            c2.close()

        # 3. Stalled R2 upload exceeding put_drain_timeout does not hang shutdown or server_close, and drops unstarted queued entries.
        self.mock_r2.objects.clear()
        self.mock_r2.requests.clear()
        entered3 = threading.Event()
        release3 = threading.Event()
        self.mock_r2.put_entered[p1] = entered3
        self.mock_r2.put_release[p1] = release3
        c3 = self.new_client()
        try:
            with self.proxy(token, client=c3, max_put_workers=1, put_drain_timeout=0.15) as (proxy, port, thread):
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "PUT", f"/{token}/{k1}", body=b"stall" * 4, headers={"Content-Length": "20"})
                    self.assertTrue(entered3.wait(timeout=5))
                    self.assert_request(conn, 200, "PUT", f"/{token}/{k2}", body=b"queued" * 4, headers={"Content-Length": "24"})

                    started = time.monotonic()
                    conn.request("POST", f"/{token}/shutdown", headers={"Content-Length": "0"})
                    resp = conn.getresponse()
                    self.assertEqual(resp.status, 200)
                    stats = json.loads(resp.read().decode("utf-8"))
                    elapsed = time.monotonic() - started

                self.assertLess(elapsed, 2.0)
                self.assert_stats(stats, short_circuited=1, puts=0)
                self.assertNotIn(p2, self.mock_r2.objects)
                thread.join(timeout=5)
                self.assertFalse(thread.is_alive())
                r2_put_paths = [req[1] for req in self.mock_r2.requests if req[0] == "PUT"]
                self.assertEqual(r2_put_paths, [p1])
        finally:
            release3.set()
            self.mock_r2.put_entered.pop(p1, None)
            self.mock_r2.put_release.pop(p1, None)
            c3.close()

    def test_truncated_r2_get_retries_and_never_serves_partial_200(self) -> None:
        token = "1" * 32
        key = "e" * 32
        payload = b"complete-gradle-artifact-bytes-" * 50
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{key}"] = payload
        with self.proxy(token) as (proxy, port, _):
            with self.connect(port) as conn:
                # Single mid-transfer truncation triggers retry and returns complete bytes
                self.mock_r2.truncate_next_get = 1
                self.assert_request(conn, 200, "GET", f"/{token}/{key}", expected=payload)

                # Consecutive truncations degrade to 404 (never truncated 200 OK)
                self.mock_r2.truncate_next_get = 2
                self.assert_request(conn, 404, "GET", f"/{token}/{key}")
                self.assertEqual(proxy.snapshot_stats()["errors"], 1)

                # Truncated non-200 response with EOF must not poison the connection pool
                self.mock_r2.truncate_next_404 = 1
                status, _, _ = self.client.get_object(f"{MOD.GRADLE_PREFIX}/{'0' * 32}", max_bytes=1024)
                self.assertEqual(status, 404)
                self.assertEqual(self.client._pool.qsize(), 0)

    @staticmethod
    def send_put(sock, port, path, *headers, body=b""):
        lines = [f"PUT {path} HTTP/1.1", f"Host: 127.0.0.1:{port}", *headers, "", ""]
        sock.sendall("\r\n".join(lines).encode("ascii") + body)

    def assert_healthy(self, sock, port, token):
        sock.sendall(f"GET /{token}/health HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n".encode("ascii"))
        response = read_response(sock)
        self.assertIn(b"200 OK", response)
        self.assertTrue(response.endswith(b"ok"))

    def test_gradle_expect_100_at_entry_size_limit(self) -> None:
        token = "2" * 32
        path = f"/{token}/{'f' * 32}"
        # Use one byte per MiB so the proxy can read the entire boundary payload.
        limit = MOD.MAX_GRADLE_ENTRY_BYTES // (1024 * 1024)
        payload = b"x" * 192
        with patch.object(MOD, "MAX_GRADLE_ENTRY_BYTES", limit), self.proxy(token) as (proxy, port, _):
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                self.send_put(
                    sock, port, path, "Expect: 100-continue", f"Content-Length: {len(payload)}", "Connection: close"
                )
                self.assertIn(b"100 Continue", read_response(sock, headers_only=True))
                sock.sendall(payload)
                self.assertIn(b"200 OK", read_response(sock))
            self._wait_gradle_puts_idle(proxy)
            with self.connect(port) as conn:
                self.assert_request(conn, 200, "GET", path, expected=payload)

            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                self.send_put(sock, port, path, "Expect: 100-continue", f"Content-Length: {len(payload) + 1}")
                resp = read_response(sock, headers_only=True)
                self.assertNotIn(b"100 Continue", resp)
                self.assertIn(b"204 No Content", resp)
                self.assertNotIn(b"Content-Length", resp)
            self.assert_stats(proxy.snapshot_stats(), skipped_oversized=1, puts=1, errors=0)

    def test_invalid_expect_100_and_oversized_puts_degrade_without_rst(self) -> None:
        token = "2" * 32
        key = "f" * 32
        orig_limit = MOD.MAX_GRADLE_ENTRY_BYTES
        orig_drain = MOD.MAX_DRAIN_BYTES
        with self.proxy(token) as (proxy, port, _):
            # Invalid route with Expect: 100-continue returns 404 without 100 Continue
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                self.send_put(sock, port, f"/wrong/{key}", "Expect: 100-continue", "Content-Length: 10")
                resp = sock.recv(4096)
                self.assertNotIn(b"100 Continue", resp)
                self.assertIn(b"404", resp)

            # Oversized Content-Length PUT without Expect: 100-continue drains cleanly & keeps connection alive
            self.addCleanup(setattr, MOD, "MAX_GRADLE_ENTRY_BYTES", orig_limit)
            self.addCleanup(setattr, MOD, "MAX_DRAIN_BYTES", orig_drain)
            MOD.MAX_GRADLE_ENTRY_BYTES = 16
            MOD.MAX_DRAIN_BYTES = 64
            with self.connect(port) as conn:
                self.assert_request(conn, 204, "PUT", f"/{token}/{key}", body=b"x" * 32, headers={"Content-Length": "32"}, no_length=True)
                # Same keep-alive connection remains usable
                self.assert_request(conn, 200, "GET", f"/{token}/health", expected=b"ok")

            # Content-Length exceeding MAX_DRAIN_BYTES closes cleanly and increments errors
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                self.send_put(sock, port, f"/{token}/{key}", "Content-Length: 128")
                resp = read_response(sock)
                self.assertIn(b"204 No Content", resp)
                self.assertIn(b"Connection: close", resp)

            # Oversized chunked PUT drains cleanly and preserves keep-alive for next request
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                self.send_put(sock, port, f"/{token}/{key}", "Expect: 100-continue", "Transfer-Encoding: chunked")
                interim = sock.recv(1024)
                self.assertIn(b"100 Continue", interim)
                sock.sendall(b"a\r\n0123456789\r\na\r\nabcdefghij\r\n0\r\n\r\n")
                resp1 = read_response(sock, headers_only=True)
                self.assertIn(b"204 No Content", resp1)
                self.assertNotIn(b"Content-Length", resp1)
                # Keep-alive connection remains usable
                self.assert_healthy(sock, port, token)

            stats = proxy.snapshot_stats()
            self.assert_stats(stats, skipped_oversized=2, errors=1, puts=0)

    def test_r2_client_pools_and_reuses_connections_across_proxy_threads(self) -> None:
        token = "3" * 32
        key = "1" * 32
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{key}"] = b"pooled-value"
        with self.proxy(token) as (proxy, port, _):
            for _ in range(5):
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/{key}", headers={"Connection": "close"}, expected=b"pooled-value")
            self.assertEqual(self.mock_r2.accepted_connections, 1)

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

    @staticmethod
    def proxy_command(command, control):
        return [sys.executable, "-I", "-W", "error", str(SCRIPT), command, "--control-file", str(control)]

    @staticmethod
    def proxy_env(**overrides):
        return {
            "PATH": os.environ.get("PATH", ""),
            "R2_BUCKET_NAME": BUCKET,
            "R2_ACCOUNT_ID": ACCOUNT,
            "AWS_ACCESS_KEY_ID": ACCESS_KEY,
            "AWS_SECRET_ACCESS_KEY": SECRET_KEY,
            **overrides,
        }

    def start_proxy(self, control, gh_env, gh_out, **overrides):
        return subprocess.run(
            self.proxy_command("start-gradle-proxy", control),
            env=self.proxy_env(GITHUB_ENV=str(gh_env), GITHUB_OUTPUT=str(gh_out), **overrides),
            text=True, capture_output=True,
        )

    def stop_proxy(self, control):
        return subprocess.run(
            self.proxy_command("stop-gradle-proxy", control),
            env={"PATH": os.environ.get("PATH", "")},
            text=True, capture_output=True,
        )

    def test_start_and_stop_gradle_proxy_cli_lifecycle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            control = root / "r2-gradle-cache.json"
            gh_env = root / "github_env"
            gh_out = root / "github_output"
            start_res = self.start_proxy(control, gh_env, gh_out)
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
                self.assertEqual(
                    env_lines["OKOU_MAVEN_CENTRAL_MIRROR_URL"],
                    f"http://127.0.0.1:{control_data['port']}/{token}/maven-central/",
                )
                self.assertEqual(control.stat().st_mode & 0o777, 0o600)
                for secret in (ACCOUNT, BUCKET, ACCESS_KEY, SECRET_KEY, "r2.cloudflarestorage.com"):
                    self.assertNotIn(secret, start_res.stdout)
                    self.assertNotIn(secret, gh_env.read_text(encoding="utf-8"))
            finally:
                stop_res = self.stop_proxy(control)
            self.assertEqual(stop_res.returncode, 0, stop_res.stderr)
            self.assertEqual(stop_res.stderr, "")
            self.assertIn(
                "hits=0 misses=0 puts=0 already_cached=0 skipped_oversized=0 "
                "short_circuited=0 circuit_open=0 errors=0",
                stop_res.stdout,
            )
            self.assertIn(
                "Android R2 Maven Central mirror: local_hits=0 r2_hits=0 upstream_hits=0 "
                "puts=0 already_cached=0 errors=0 bytes_read=0 bytes_written=0",
                stop_res.stdout,
            )
            self.assertFalse(control.exists())

            # Main instrumentation shard 0 publishes dependencies-v2 and must keep canonical mavenCentral().
            gh_env.write_text("", encoding="utf-8")
            gh_out.write_text("", encoding="utf-8")
            writer_start = self.start_proxy(
                control, gh_env, gh_out,
                GITHUB_EVENT_NAME="push",
                GITHUB_REF="refs/heads/main",
                GITHUB_JOB="instrumentation",
                SHARD_INDEX="0",
            )
            try:
                self.assertEqual(writer_start.returncode, 0, writer_start.stderr)
                writer_lines = dict(
                    line.split("=", 1) for line in gh_env.read_text(encoding="utf-8").splitlines()
                )
                self.assertIn("OKOU_GRADLE_REMOTE_CACHE_URL", writer_lines)
                self.assertEqual(writer_lines["OKOU_GRADLE_REMOTE_CACHE_PUSH"], "true")
                self.assertNotIn("OKOU_MAVEN_CENTRAL_MIRROR_URL", writer_lines)
            finally:
                self.stop_proxy(control).check_returncode()

    def test_start_gradle_proxy_gates_remote_cache_push_by_shard_index(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            control = root / "r2-gradle-cache.json"
            gh_env = root / "github_env"
            gh_out = root / "github_output"
            base_env = {
                "PATH": os.environ.get("PATH", ""),
                "R2_BUCKET_NAME": BUCKET,
                "R2_ACCOUNT_ID": ACCOUNT,
                "AWS_ACCESS_KEY_ID": ACCESS_KEY,
                "AWS_SECRET_ACCESS_KEY": SECRET_KEY,
                "GITHUB_ENV": str(gh_env),
                "GITHUB_OUTPUT": str(gh_out),
            }
            for job, shard_index, expected_push in (
                ("", "", "true"),
                ("", "0", "true"),
                ("", "1", "false"),
                ("", "5", "false"),
                ("", "invalid", "false"),
                ("feature-tests", "0", "true"),
                ("feature-tests", "1", "true"),
                ("feature-tests", "", "false"),
                ("feature-tests", "invalid", "false"),
                ("feature-tests", "../0", "false"),
                ("instrumentation", "0", "true"),
                ("instrumentation", "1", "false"),
                ("instrumentation", "2", "false"),
                ("app-jvm-tests", "0", "true"),
                ("app-jvm-tests", "1", "true"),
                ("app-jvm-tests", "5", "true"),
                ("app-jvm-tests", "7", "true"),
                ("app-jvm-tests", "9", "true"),
                ("app-jvm-tests", "invalid", "false"),
                ("app-jvm-tests", "-1", "false"),
                ("app-jvm-tests", "../0", "false"),
                ("app-jvm-tests", "²", "false"),
                ("app-jvm-tests", "1000", "false"),
            ):
                with self.subTest(job=job, shard_index=shard_index):
                    gh_env.write_text("", encoding="utf-8")
                    gh_out.write_text("", encoding="utf-8")
                    case_env = base_env | {"SHARD_INDEX": shard_index}
                    if job:
                        case_env["GITHUB_JOB"] = job
                    start_res = subprocess.run(
                        [sys.executable, "-I", "-W", "error", str(SCRIPT), "start-gradle-proxy", "--control-file", str(control)],
                        env=case_env,
                        text=True,
                        capture_output=True,
                    )
                    try:
                        self.assertEqual(start_res.returncode, 0, start_res.stderr)
                        self.assertEqual(start_res.stderr, "")
                        env_lines = dict(
                            line.split("=", 1) for line in gh_env.read_text(encoding="utf-8").splitlines()
                        )
                        self.assertEqual(env_lines["OKOU_GRADLE_REMOTE_CACHE_PUSH"], expected_push)
                        self.assertIn("OKOU_GRADLE_REMOTE_CACHE_URL", env_lines)
                        self.assertIn("OKOU_MAVEN_CENTRAL_MIRROR_URL", env_lines)
                    finally:
                        stop_res = subprocess.run(
                            [sys.executable, "-I", "-W", "error", str(SCRIPT), "stop-gradle-proxy", "--control-file", str(control)],
                            env={"PATH": os.environ.get("PATH", "")},
                            text=True,
                            capture_output=True,
                            check=True,
                        )
                        self.assertEqual(stop_res.stderr, "")
                        self.assertFalse(control.exists())

    def test_start_gradle_proxy_cleans_up_daemon_on_export_failure(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            control = root / "r2-gradle-cache.json"
            gh_env = root / "github_env"
            bad_out_dir = root / "github_output_dir"
            bad_out_dir.mkdir()
            res = self.start_proxy(control, gh_env, bad_out_dir)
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

    def test_circuit_breaker_trips_on_auth_error(self) -> None:
        token = "4" * 32
        key = "3" * 32

        # Immediate trip on 403 stops further R2 calls on GET, PUT, and Expect: 100-continue PUT
        with self.proxy(token) as (proxy, port, _):
            self.mock_r2.force_status = 403
            with self.connect(port) as conn:
                self.assert_request(conn, 404, "GET", f"/{token}/{key}")
                req_count_after_403 = len(self.mock_r2.requests)

                # Subsequent GET and PUT must short-circuit locally without touching R2
                self.assert_request(conn, 404, "GET", f"/{token}/{key}")

                self.assert_request(conn, 204, "PUT", f"/{token}/{key}", body=b"abc", headers={"Content-Length": "3"})

                # Zero-length PUT and follow-up keep-alive GET stay framed cleanly while circuit is open
                self.assert_request(conn, 204, "PUT", f"/{token}/{key}", body=b"", headers={"Content-Length": "0"})

                self.assert_request(conn, 200, "GET", f"/{token}/health", expected=b"ok")

            # Chunked PUT while circuit is open drains cleanly and preserves keep-alive
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                self.send_put(sock, port, f"/{token}/{key}", "Transfer-Encoding: chunked", body=b"5\r\nhello\r\n0\r\n\r\n")
                resp1 = read_response(sock, headers_only=True)
                self.assertIn(b"204 No Content", resp1)
                self.assert_healthy(sock, port, token)

            # Expect: 100-continue PUT short-circuits before 100 Continue
            with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                self.send_put(sock, port, f"/{token}/{key}", "Expect: 100-continue", "Content-Length: 1024")
                resp = read_response(sock)
                self.assertNotIn(b"100 Continue", resp)
                self.assertIn(b"204 No Content", resp)

            self.assertEqual(len(self.mock_r2.requests), req_count_after_403)
            stats = proxy.snapshot_stats()
            self.assert_stats(stats, circuit_open=1, errors=1, short_circuited=5)

    def test_circuit_breaker_only_counts_consecutive_failures(self) -> None:
        token = "4" * 32
        key = "3" * 32
        with self.proxy(token) as (proxy, port, _):
            with self.connect(port) as conn:
                # 4 failures followed by a healthy 404 must reset consecutive error counter
                self.mock_r2.force_status = 503
                for _ in range(MOD.CIRCUIT_BREAKER_THRESHOLD - 1):
                    self.assert_request(conn, 404, "GET", f"/{token}/{key}")
                self.assertEqual(proxy.snapshot_stats()["circuit_open"], 0)

                self.mock_r2.force_status = None
                self.assert_request(conn, 404, "GET", f"/{token}/{key}")
                self.assertEqual(proxy.snapshot_stats()["misses"], 1)

                # Now CIRCUIT_BREAKER_THRESHOLD consecutive failures trip the breaker
                self.mock_r2.force_status = 503
                for _ in range(MOD.CIRCUIT_BREAKER_THRESHOLD):
                    self.assert_request(conn, 404, "GET", f"/{token}/{key}")
                self.assertEqual(proxy.snapshot_stats()["circuit_open"], 1)

                req_before_short = len(self.mock_r2.requests)
                self.assert_request(conn, 404, "GET", f"/{token}/{key}")
                self.assertEqual(len(self.mock_r2.requests), req_before_short)
                self.assertEqual(proxy.snapshot_stats()["short_circuited"], 1)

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
            for name, payload in (
                ("missing.json", None),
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
                if payload is not None:
                    ctrl.write_bytes(payload)
                res = self.stop_proxy(ctrl)
                self.assertEqual(res.returncode, 0, (name, res.stderr))
                self.assertEqual(res.stderr, "", name)
                self.assertFalse(ctrl.exists(), name)

        # Verify self-pipe SIGTERM shutdown exits cleanly
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ctrl = root / "sigterm.json"
            proc = subprocess.Popen(
                self.proxy_command("gradle-proxy", ctrl),
                env=self.proxy_env(),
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

        with patch.dict(os.environ, RUNNER_TEMP=""):
            ctrl_path = MOD.default_control_file()
            self.assertEqual(ctrl_path.name, "r2-gradle-cache.json")
            self.assertNotEqual(str(ctrl_path.parent), ".")

    def test_cli_rejects_prod_bucket_before_starting(self) -> None:
        env = self.proxy_env(R2_BUCKET_NAME="vm0-user-storages-prod")
        res = subprocess.run(
            [sys.executable, "-I", str(SCRIPT), "start-gradle-proxy"],
            env=env,
            text=True,
            capture_output=True,
        )
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("-dev", res.stderr)

    def test_maven_mirror_serves_guava_android_variant_from_jre_component(self) -> None:
        token = "5" * 32
        jar = "guava-33.7.2-android.jar"
        path = f"/{token}/maven-central/com/google/guava/guava/33.7.2-android/{jar}"
        variant = {"name": jar, "url": f"../33.7.2-android/{jar}"}
        with tempfile.TemporaryDirectory() as tmp, self.maven_server() as (upstream, upstream_url):
            home = Path(tmp)
            module = home / "caches/modules-2/files-2.1/com.google.guava/guava"
            cached = module / "33.7.2-jre/abcd" / jar
            cached.parent.mkdir(parents=True)
            cached.write_bytes(b"android")
            metadata = module / "33.7.2-jre/ef01/guava-33.7.2-jre.module"
            metadata.parent.mkdir()

            def publish(*entries: dict[str, str]) -> None:
                variants = [{"files": [entry]} for entry in entries]
                metadata.write_text(json.dumps({"variants": variants}), encoding="utf-8")

            # Guava declares the same file in its Android API and runtime variants.
            publish(variant, variant)
            with self.maven_proxy(token, home, upstream_url) as (_, port, _), self.connect(port) as conn:
                conn.request("HEAD", path)
                response = conn.getresponse()
                self.assertEqual(response.status, 200)
                self.assertEqual(response.getheader("Content-Length"), "7")
                self.assertEqual(response.read(), b"")
                self.assert_request(conn, 200, "GET", path, expected=b"android")
                self.assert_request(
                    conn,
                    200,
                    "GET",
                    path + ".sha1",
                    expected=b"e4bbe5b7a4c1eb55652965aee885dd59bd2ee7f4",
                )

                direct = module / "33.7.2-android/1234" / jar
                direct.parent.mkdir(parents=True)
                direct.write_bytes(b"direct")
                self.assert_request(conn, 200, "GET", path, expected=b"direct")
                self.assertEqual(upstream.requests, [])
                self.assertEqual(self.mock_r2.requests, [])

                direct.unlink()
                publish({**variant, "url": f"../33.7.1-android/{jar}"})
                self.assert_request(conn, 404, "HEAD", path)
                (cached.parent / "other.jar").write_bytes(b"wrong")
                other = {**variant, "name": "other.jar"}
                publish(other)
                self.assert_request(conn, 404, "GET", path)
                publish(variant, other)
                self.assert_request(conn, 404, "GET", path)
                publish(variant)
                cached.unlink()
                self.assert_request(conn, 404, "GET", path)

    def test_maven_mirror_serves_local_files_2_1_and_checksums_without_network(self) -> None:
        token = "5" * 32
        jar_bytes = b"local-seeded-jar-bytes" * 100
        pom_bytes = b"<project><artifactId>demo</artifactId></project>"
        with tempfile.TemporaryDirectory() as tmp, self.maven_server() as (upstream, upstream_url):
            ghome = Path(tmp)
            f21 = ghome / "caches/modules-2/files-2.1"
            jar_path = f21 / "org.example/demo/1.0/abcd1234/demo-1.0.jar"
            pom_path = f21 / "org.example/demo/1.0/ef567890/demo-1.0.pom"
            jar_path.parent.mkdir(parents=True)
            pom_path.parent.mkdir(parents=True)
            jar_path.write_bytes(jar_bytes)
            pom_path.write_bytes(pom_bytes)

            # Ambiguous duplicate hash entries and symlinks must never be served from local cache.
            for hash_dir in ("1111", "2222"):
                dup = f21 / "org.example/dup/1.0" / hash_dir / "dup-1.0.jar"
                dup.parent.mkdir(parents=True)
                dup.write_bytes(b"dup")
            secret = ghome / "secret.txt"
            secret.write_bytes(b"top-secret")
            link = f21 / "org.example/link/1.0/3333/link-1.0.jar"
            link.parent.mkdir(parents=True)
            link.symlink_to(secret)

            # KMP Android artifacts cache under Gradle Module Metadata `name` (e.g. coil.aar)
            # while Maven requests use `url` (e.g. coil-android-3.6.3.aar).
            aar_bytes = b"kmp-coil-android-aar-bytes" * 40
            coil_ver = f21 / "io.coil-kt.coil3/coil-android/3.6.3"
            (coil_ver / "aaa111").mkdir(parents=True)
            (coil_ver / "bbb222").mkdir(parents=True)
            (coil_ver / "aaa111/coil.aar").write_bytes(aar_bytes)
            variants = [
                {"name": name, "files": [{"name": "coil.aar", "url": "coil-android-3.6.3.aar"}]}
                for name in ("androidApiElements-published", "androidRuntimeElements-published")
            ]
            (coil_ver / "bbb222/coil-android-3.6.3.module").write_text(
                json.dumps({"formatVersion": "1.1", "variants": variants}), encoding="utf-8"
            )

            # Ambiguous, unsafe, symlinked, corrupt, and oversized .module mappings must not serve locally.
            bad_mod_cases = (
                ("conflict", [{"name": "a.aar", "url": "conflict-1.0.aar"}], [{"name": "b.aar", "url": "conflict-1.0.aar"}]),
                ("traversal", [{"name": "../secret.txt", "url": "traversal-1.0.aar"}], []),
                ("nested", [{"name": "sub/nested.aar", "url": "nested-1.0.aar"}], []),
            )
            for art, f1, f2 in bad_mod_cases:
                vdir = f21 / "org.example" / art / "1.0"
                (vdir / "1111").mkdir(parents=True)
                (vdir / "1111/a.aar").write_bytes(b"a")
                (vdir / "1111/b.aar").write_bytes(b"b")
                (vdir / "2222").mkdir(parents=True)
                (vdir / "2222" / f"{art}-1.0.module").write_text(
                    json.dumps({"variants": [{"files": f1}, {"files": f2}]}), encoding="utf-8"
                )
            mod_link = f21 / "org.example/modlink/1.0"
            (mod_link / "1111").mkdir(parents=True)
            (mod_link / "1111/modlink.aar").symlink_to(secret)
            (mod_link / "2222").mkdir(parents=True)
            (mod_link / "2222/modlink-1.0.module").write_text(
                json.dumps({"variants": [{"files": [{"name": "modlink.aar", "url": "modlink-1.0.aar"}]}]}),
                encoding="utf-8",
            )
            mod_corrupt = f21 / "org.example/corruptmod/1.0"
            (mod_corrupt / "1111").mkdir(parents=True)
            (mod_corrupt / "1111/corruptmod.aar").write_bytes(b"x")
            (mod_corrupt / "2222").mkdir(parents=True)
            (mod_corrupt / "2222/corruptmod-1.0.module").write_text("{not-json", encoding="utf-8")

            mod_dup_meta = f21 / "org.example/dupmeta/1.0"
            (mod_dup_meta / "1111").mkdir(parents=True)
            (mod_dup_meta / "1111/dupmeta.aar").write_bytes(b"x")
            for hdir in ("2222", "3333"):
                (mod_dup_meta / hdir).mkdir(parents=True)
                (mod_dup_meta / hdir / "dupmeta-1.0.module").write_text(
                    json.dumps({"variants": [{"files": [{"name": "dupmeta.aar", "url": "dupmeta-1.0.aar"}]}]}),
                    encoding="utf-8",
                )

            mod_dup_target = f21 / "org.example/duptarget/1.0"
            for hdir in ("1111", "2222"):
                (mod_dup_target / hdir).mkdir(parents=True)
                (mod_dup_target / hdir / "duptarget.aar").write_bytes(b"x")
            (mod_dup_target / "3333").mkdir(parents=True)
            (mod_dup_target / "3333/duptarget-1.0.module").write_text(
                json.dumps({"variants": [{"files": [{"name": "duptarget.aar", "url": "duptarget-1.0.aar"}]}]}),
                encoding="utf-8",
            )

            mod_huge = f21 / "org.example/hugemod/1.0"
            (mod_huge / "1111").mkdir(parents=True)
            (mod_huge / "1111/hugemod.aar").write_bytes(b"x")
            (mod_huge / "2222").mkdir(parents=True)
            pad = " " * (MOD.MAX_MODULE_METADATA_BYTES + 16)
            (mod_huge / "2222/hugemod-1.0.module").write_text(
                '{"variants":[{"files":[{"name":"hugemod.aar","url":"hugemod-1.0.aar"}]}]}' + pad,
                encoding="utf-8",
            )

            # Direct ambiguous files must not fall back to .module lookup.
            (f21 / "org.example/dup/1.0/3333").mkdir(parents=True)
            (f21 / "org.example/dup/1.0/3333/dup-alias.jar").write_bytes(b"alias")
            (f21 / "org.example/dup/1.0/4444").mkdir(parents=True)
            (f21 / "org.example/dup/1.0/4444/dup-1.0.module").write_text(
                json.dumps({"variants": [{"files": [{"name": "dup-alias.jar", "url": "dup-1.0.jar"}]}]}),
                encoding="utf-8",
            )

            with self.maven_proxy(token, ghome, upstream_url) as (proxy, port, _):
                with self.connect(port) as conn:
                    base = f"/{token}/maven-central/org/example/demo/1.0"
                    conn.request("HEAD", f"{base}/demo-1.0.jar")
                    r = conn.getresponse()
                    self.assertEqual(r.status, 200)
                    self.assertEqual(r.getheader("Content-Length"), str(len(jar_bytes)))
                    self.assertEqual(r.read(), b"")

                    self.assert_request(conn, 200, "GET", f"{base}/demo-1.0.jar", expected=jar_bytes)
                    self.assert_request(conn, 200, "GET", f"{base}/demo-1.0.pom", expected=pom_bytes)
                    self.assert_request(
                        conn,
                        200,
                        "GET",
                        f"{base}/demo-1.0.jar.sha1",
                        expected=b"376ad3ee2f03091be9e23bf201f23070d3b7d62d",
                    )
                    self.assert_request(
                        conn,
                        200,
                        "GET",
                        f"{base}/demo-1.0.jar.sha512",
                        expected=hashlib.sha512(jar_bytes).hexdigest().encode("ascii"),
                    )
                    self.assert_request(
                        conn,
                        200,
                        "GET",
                        f"{base}/demo-1.0.pom.md5",
                        expected=b"1cc2f4587cb4ddf49a1284cdb0b2c530",
                    )

                    # KMP -android.aar HEAD, GET, and checksums serve locally via .module url->name lookup.
                    coil_base = f"/{token}/maven-central/io/coil-kt/coil3/coil-android/3.6.3"
                    conn.request("HEAD", f"{coil_base}/coil-android-3.6.3.aar")
                    cr = conn.getresponse()
                    self.assertEqual(cr.status, 200)
                    self.assertEqual(cr.getheader("Content-Length"), str(len(aar_bytes)))
                    self.assertEqual(cr.read(), b"")
                    self.assert_request(
                        conn,
                        200,
                        "GET",
                        f"{coil_base}/coil-android-3.6.3.aar.sha1",
                        expected=b"60569c50a26ac62e7fe52fbad3142e5f2616d55c",
                    )
                    self.assert_request(
                        conn, 200, "GET", f"{coil_base}/coil-android-3.6.3.aar", expected=aar_bytes
                    )
                    self.assertEqual(len(self.mock_r2.requests), 0)
                    self.assertEqual(len(upstream.requests), 0)

                    # Symlinked, ambiguous, and unsafe .module local artifacts fall through (404 when absent upstream).
                    for miss in (
                        "org/example/link/1.0/link-1.0.jar",
                        "org/example/dup/1.0/dup-1.0.jar",
                        "org/example/conflict/1.0/conflict-1.0.aar",
                        "org/example/traversal/1.0/traversal-1.0.aar",
                        "org/example/nested/1.0/nested-1.0.aar",
                        "org/example/modlink/1.0/modlink-1.0.aar",
                        "org/example/corruptmod/1.0/corruptmod-1.0.aar",
                        "org/example/dupmeta/1.0/dupmeta-1.0.aar",
                        "org/example/duptarget/1.0/duptarget-1.0.aar",
                        "org/example/hugemod/1.0/hugemod-1.0.aar",
                    ):
                        self.assert_request(conn, 404, "GET", f"/{token}/maven-central/{miss}")
                        conn.request("HEAD", f"/{token}/maven-central/{miss}")
                        hr = conn.getresponse()
                        hr.read()
                        self.assertEqual(hr.status, 404, miss)
                    # HEAD probes never issue R2 HeadObject requests.
                    self.assertEqual([req for req in self.mock_r2.requests if req[0] == "HEAD"], [])

                    # Path traversal, empty segments, and query strings are rejected without hitting R2/upstream.
                    r2_before = len(self.mock_r2.requests)
                    up_before = len(upstream.requests)
                    for bad in (
                        f"/{token}/maven-central/../secret.txt",
                        f"/{token}/maven-central/org//demo/1.0/demo-1.0.jar",
                        f"/{token}/maven-central/org/example/demo/1.0/demo-1.0.jar?x=1",
                        f"/{token}/maven-central/org/example/demo/1.0/bad%20space.jar",
                    ):
                        self.assert_request(conn, 404, "GET", bad)
                    self.assertEqual(len(self.mock_r2.requests), r2_before)
                    self.assertEqual(len(upstream.requests), up_before)

                stats = proxy.snapshot_stats()
                self.assert_stats(stats, maven_local_hits=9, maven_r2_hits=0, maven_upstream_hits=0)

    def test_maven_mirror_r2_pull_through_immutability_and_streaming(self) -> None:
        token = "6" * 32
        rel = "org/robolectric/nativeruntime-dist-compat/1.0.20/nativeruntime-dist-compat-1.0.20.jar"
        payload = (b"native-runtime-chunk-0123456789abcdef" * 5000)  # ~185 KiB multi-chunk stream
        with tempfile.TemporaryDirectory() as tmp, self.maven_server() as (upstream, upstream_url):
            upstream.objects[f"/{rel}"] = payload
            with self.maven_proxy(token, Path(tmp), upstream_url) as (proxy, port, _):
                with self.connect(port) as conn:
                    # Cold miss fetches upstream and stores immutably in R2.
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel}", expected=payload)
                    r2_key = f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{rel}"
                    self.assertEqual(self.mock_r2.objects[r2_key], payload)
                    self.assertEqual(len(upstream.requests), 1)

                    # Warm GET serves from R2 with zero upstream traffic and reuses pooled R2 socket.
                    conns_before = self.mock_r2.accepted_connections
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel}", expected=payload)
                    self.assertEqual(len(upstream.requests), 1)
                    self.assertEqual(self.mock_r2.accepted_connections, conns_before)

                    # Local-miss HEAD bypasses R2 (never issues HeadObject) and hits upstream directly.
                    r2_before_head = len(self.mock_r2.requests)
                    conn.request("HEAD", f"/{token}/maven-central/{rel}")
                    hr = conn.getresponse()
                    self.assertEqual(hr.status, 200)
                    self.assertEqual(hr.getheader("Content-Length"), str(len(payload)))
                    self.assertEqual(hr.read(), b"")
                    self.assertEqual(len(self.mock_r2.requests), r2_before_head)
                    self.assertEqual(len(upstream.requests), 2)
                    self.assertEqual(upstream.requests[-1], ("HEAD", f"/{rel}"))

                    # Client PUT to maven-central is forbidden (405, never writes to R2).
                    conn.request("PUT", f"/{token}/maven-central/{rel}", body=b"evil", headers={"Content-Length": "4"})
                    pr = conn.getresponse()
                    pr.read()
                    self.assertEqual(pr.status, 405)
                    self.assertEqual(pr.getheader("Allow"), "GET, HEAD")
                    self.assertEqual(self.mock_r2.objects[r2_key], payload)

                    # Concurrent writer winning the R2 PUT (412) still returns 200 and records already_cached.
                    rel_race = "org/robolectric/nativeruntime/4.18.1/nativeruntime-4.18.1.jar"
                    race_bytes = b"race-artifact-bytes"
                    upstream.objects[f"/{rel_race}"] = race_bytes
                    race_r2_key = f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{rel_race}"
                    entered = threading.Event()
                    release = threading.Event()
                    upstream.entered[f"/{rel_race}"] = entered
                    upstream.release[f"/{rel_race}"] = release

                    race_out: list[tuple[int, bytes]] = []

                    def fetch_race() -> None:
                        with self.connect(port) as c2:
                            c2.request("GET", f"/{token}/maven-central/{rel_race}")
                            r2_resp = c2.getresponse()
                            race_out.append((r2_resp.status, r2_resp.read()))

                    rt = threading.Thread(target=fetch_race)
                    rt.start()
                    self.assertTrue(entered.wait(timeout=5))
                    # Another runner populates R2 before our upstream fetch completes.
                    self.mock_r2.objects[race_r2_key] = race_bytes
                    release.set()
                    rt.join(timeout=5)
                    self.assertEqual(race_out, [(200, race_bytes)])

                # Expect: 100-continue PUT to maven-central is also rejected before 100 Continue.
                with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
                    sock.sendall(
                        (
                            f"PUT /{token}/maven-central/{rel} HTTP/1.1\r\n"
                            f"Host: 127.0.0.1:{port}\r\n"
                            f"Expect: 100-continue\r\n"
                            f"Content-Length: 4\r\n\r\n"
                        ).encode("ascii")
                    )
                    resp = read_response(sock)
                    self.assertNotIn(b"100 Continue", resp)
                    self.assertIn(b"405", resp)

                stats = proxy.snapshot_stats()
                self.assert_stats(stats, maven_upstream_hits=3, maven_puts=1, maven_already_cached=1, maven_r2_hits=1)
                self.assertEqual(stats["maven_bytes_written"], len(payload))
                self.assertEqual(stats["maven_bytes_read"], 2 * len(payload) + len(race_bytes))

    def test_maven_mirror_falls_back_to_secondary_on_429_5xx_truncation_but_not_404(self) -> None:
        token = "7" * 32
        rel_429 = "org/robolectric/android-all-instrumented/15/android-all-instrumented-15.jar"
        rel_trunc = "org/robolectric/nativeruntime/4.18.1/nativeruntime-4.18.1.pom"
        rel_missing = "org/example/missing/1.0/missing-1.0.jar"
        rel_down = "org/example/down/1.0/down-1.0.jar"
        jar_bytes = b"sdk-jar-content-" * 100
        pom_bytes = b"<project>ok</project>"

        with (
            tempfile.TemporaryDirectory() as tmp,
            self.maven_server() as (primary, primary_url),
            self.maven_server() as (secondary, secondary_url),
        ):
            primary.status_overrides[f"/{rel_429}"] = 429
            secondary.objects[f"/{rel_429}"] = jar_bytes

            primary.objects[f"/{rel_trunc}"] = pom_bytes
            primary.truncate_next_get = 1
            secondary.objects[f"/{rel_trunc}"] = pom_bytes

            primary.status_overrides[f"/{rel_down}"] = 429
            secondary.status_overrides[f"/{rel_down}"] = 503

            with self.maven_proxy(token, Path(tmp), primary_url, secondary_url) as (proxy, port, _):
                with self.connect(port) as conn:
                    # HEAD falls back on primary 429 -> secondary 200 without hitting R2 or caching.
                    r2_before_head = len(self.mock_r2.requests)
                    conn.request("HEAD", f"/{token}/maven-central/{rel_429}")
                    hr = conn.getresponse()
                    self.assertEqual(hr.status, 200)
                    self.assertEqual(hr.getheader("Content-Length"), str(len(jar_bytes)))
                    hr.read()
                    self.assertEqual(len(self.mock_r2.requests), r2_before_head)

                    # GET falls back on primary 429 -> secondary 200 and caches in R2.
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_429}", expected=jar_bytes)
                    self.assertEqual(self.mock_r2.objects[f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{rel_429}"], jar_bytes)

                    # Truncated primary 200 is discarded, falls back to secondary, and caches complete bytes.
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_trunc}", expected=pom_bytes)
                    self.assertEqual(self.mock_r2.objects[f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{rel_trunc}"], pom_bytes)

                    # Primary 404 returns 404 immediately without consulting secondary or writing R2.
                    sec_before = len(secondary.requests)
                    self.assert_request(conn, 404, "GET", f"/{token}/maven-central/{rel_missing}")
                    self.assertEqual(len(secondary.requests), sec_before)
                    self.assertNotIn(f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{rel_missing}", self.mock_r2.objects)

                    # Both upstreams failing returns upstream status (503, never 404) and does not trip R2 breaker.
                    for _ in range(MOD.CIRCUIT_BREAKER_THRESHOLD + 1):
                        self.assert_request(conn, 503, "GET", f"/{token}/maven-central/{rel_down}")
                    self.assertEqual(proxy.snapshot_stats()["circuit_open"], 0)
                    self.assertEqual(proxy.snapshot_stats()["errors"], 0)
                    self.assertEqual(proxy.snapshot_stats()["maven_errors"], MOD.CIRCUIT_BREAKER_THRESHOLD + 1)

    def test_maven_mirror_bypasses_r2_for_mutable_metadata_and_snapshots(self) -> None:
        token = "8" * 32
        meta = "org/robolectric/android-all-instrumented/maven-metadata.xml"
        snap = "org/example/lib/1.0-SNAPSHOT/lib-1.0-SNAPSHOT.jar"
        snap_ts = "org/example/lib/1.0-SNAPSHOT/lib-1.0-20261224.120000-1.jar"
        release_named_snapshot = "org/example/snapshot-testing/1.0.0/snapshot-testing-1.0.0.jar"
        with tempfile.TemporaryDirectory() as tmp, self.maven_server() as (upstream, upstream_url):
            upstream.objects[f"/{meta}"] = b"<metadata>v1</metadata>"
            upstream.objects[f"/{snap}"] = b"snap-v1"
            upstream.objects[f"/{snap_ts}"] = b"snap-ts-v1"
            upstream.objects[f"/{release_named_snapshot}"] = b"release-jar"
            with self.maven_proxy(token, Path(tmp), upstream_url) as (proxy, port, _):
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{meta}", expected=b"<metadata>v1</metadata>")
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{snap}", expected=b"snap-v1")
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{snap_ts}", expected=b"snap-ts-v1")
                    upstream.objects[f"/{meta}"] = b"<metadata>v2</metadata>"
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{meta}", expected=b"<metadata>v2</metadata>")
                    self.assertEqual(len(self.mock_r2.requests), 0)
                    self.assertEqual(proxy.snapshot_stats()["maven_puts"], 0)

                    # Release coordinates containing "snapshot" in the artifact name are immutable and cached.
                    self.assert_request(
                        conn,
                        200,
                        "GET",
                        f"/{token}/maven-central/{release_named_snapshot}",
                        expected=b"release-jar",
                    )
                    self.assertEqual(
                        self.mock_r2.objects[f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{release_named_snapshot}"],
                        b"release-jar",
                    )
                    self.assertEqual(proxy.snapshot_stats()["maven_puts"], 1)

    def test_maven_mirror_follows_safe_redirects_and_falls_back_on_broken_redirects(self) -> None:
        token = "b" * 32
        rel_ok = "org/jetbrains/kotlin/kotlin-compiler-embeddable/2.4.10/kotlin-compiler-embeddable-2.4.10.jar"
        rel_noloc = "org/example/noloc/1.0/noloc-1.0.jar"
        rel_loop = "org/example/loop/1.0/loop-1.0.jar"
        rel_no_cl = "org/example/nocl/1.0/nocl-1.0.jar"
        jar_bytes = b"redirected-compiler-jar-" * 100
        fallback_bytes = b"secondary-after-broken-redirect"

        # Verify HTTPS redirect policy blocks scheme downgrades, localhost, private IPs, and userinfo.
        self.assertIsNotNone(
            MOD._resolve_redirect_target(
                "https",
                "repo.maven.apache.org",
                "https://repo.maven.apache.org/maven2/a/b.jar",
                "https://repo1.maven.org/maven2/a/b.jar?sig=abc",
            )
        )
        for unsafe_loc in (
            "http://repo1.maven.org/maven2/a/b.jar",
            "https://localhost/a/b.jar",
            "https://127.0.0.1/a/b.jar",
            "https://169.254.169.254/latest/meta-data/",
            "https://[::1]/a/b.jar",
            "https://user:pass@repo1.maven.org/a/b.jar",
            "",
        ):
            self.assertIsNone(
                MOD._resolve_redirect_target(
                    "https",
                    "repo.maven.apache.org",
                    "https://repo.maven.apache.org/maven2/a/b.jar",
                    unsafe_loc,
                ),
                unsafe_loc,
            )

        with (
            tempfile.TemporaryDirectory() as tmp,
            self.maven_server() as (primary, primary_url),
            self.maven_server() as (cdn, cdn_url),
            self.maven_server() as (secondary, secondary_url),
        ):
            # Primary redirects relative -> cross-port CDN URL with query string.
            primary.redirects[f"/{rel_ok}"] = (301, "/hop1/compiler.jar")
            primary.redirects["/hop1/compiler.jar"] = (302, f"{cdn_url}/signed/compiler.jar?token=xyz")
            cdn.objects["/signed/compiler.jar?token=xyz"] = jar_bytes

            # Missing Location header and redirect loops must fall back to secondary instead of leaking 3xx.
            primary.redirects[f"/{rel_noloc}"] = (301, None)
            secondary.objects[f"/{rel_noloc}"] = fallback_bytes

            primary.redirects[f"/{rel_loop}"] = (302, f"/{rel_loop}")
            secondary.objects[f"/{rel_loop}"] = fallback_bytes

            # Upstream HEAD 200 without Content-Length omits Content-Length rather than fabricating 0.
            primary.objects[f"/{rel_no_cl}"] = b"non-empty-payload"
            primary.omit_head_length.add(f"/{rel_no_cl}")

            with self.maven_proxy(token, Path(tmp), primary_url, secondary_url) as (proxy, port, _):
                with self.connect(port) as conn:
                    conn.request("HEAD", f"/{token}/maven-central/{rel_ok}")
                    hr = conn.getresponse()
                    self.assertEqual(hr.status, 200)
                    self.assertEqual(hr.getheader("Content-Length"), str(len(jar_bytes)))
                    hr.read()

                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_ok}", expected=jar_bytes)
                    self.assertEqual(self.mock_r2.objects[f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{rel_ok}"], jar_bytes)

                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_noloc}", expected=fallback_bytes)
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_loop}", expected=fallback_bytes)

                with self.connect(port) as conn:
                    conn.request("HEAD", f"/{token}/maven-central/{rel_no_cl}")
                    hr = conn.getresponse()
                    self.assertEqual(hr.status, 200)
                    self.assertIsNone(hr.getheader("Content-Length"))
                    hr.read()

                self.assertEqual(proxy.snapshot_stats()["maven_errors"], 0)

    def test_maven_mirror_deduplicates_concurrent_cold_misses(self) -> None:
        token = "9" * 32
        rel = "org/robolectric/nativeruntime-dist-compat/1.0.20/nativeruntime-dist-compat-1.0.20.jar"
        payload = b"single-flight-payload-" * 500
        with tempfile.TemporaryDirectory() as tmp, self.maven_server() as (upstream, upstream_url):
            upstream.objects[f"/{rel}"] = payload
            entered = threading.Event()
            release = threading.Event()
            upstream.entered[f"/{rel}"] = entered
            upstream.release[f"/{rel}"] = release

            with self.maven_proxy(token, Path(tmp), upstream_url) as (proxy, port, _):
                results: list[tuple[int, bytes]] = []
                errors: list[Exception] = []

                def worker() -> None:
                    try:
                        with self.connect(port) as conn:
                            conn.request("GET", f"/{token}/maven-central/{rel}")
                            resp = conn.getresponse()
                            results.append((resp.status, resp.read()))
                    except Exception as exc:  # pragma: no cover - surfaced by assertion
                        errors.append(exc)

                t1 = threading.Thread(target=worker)
                t1.start()
                self.assertTrue(entered.wait(timeout=5))
                t2 = threading.Thread(target=worker)
                t3 = threading.Thread(target=worker)
                t2.start()
                t3.start()
                # Wait until both waiters are queued behind t1's per-key lock.
                queued = False
                deadline = time.monotonic() + 5.0
                while time.monotonic() < deadline:
                    with proxy._maven_locks_guard:
                        if proxy._maven_inflight.get(rel, (None, 0))[1] >= 3:
                            queued = True
                            break
                    time.sleep(0.01)
                self.assertTrue(queued)
                release.set()
                t1.join(timeout=5)
                t2.join(timeout=5)
                t3.join(timeout=5)

                self.assertEqual(errors, [])
                self.assertEqual(results, [(200, payload), (200, payload), (200, payload)])
                self.assertEqual(len(upstream.requests), 1)
                stats = proxy.snapshot_stats()
                self.assert_stats(stats, maven_upstream_hits=1, maven_puts=1, maven_r2_hits=2)
                self.assertEqual(stats["maven_bytes_read"], 3 * len(payload))
                with proxy._maven_locks_guard:
                    self.assertEqual(proxy._maven_inflight, {})

    def test_maven_mirror_serves_empty_artifacts_with_immediate_stats_and_r2_reuse(self) -> None:
        token = "c" * 32
        rel_local = "org/example/empty-local/1.0/empty-local-1.0.jar"
        rel_r2 = "org/example/empty-r2/1.0/empty-r2-1.0.jar"
        self.mock_r2.objects[f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{rel_r2}"] = b""

        with tempfile.TemporaryDirectory() as tmp, self.maven_server() as (_, upstream_url):
            ghome = Path(tmp)
            local_empty = ghome / "caches/modules-2/files-2.1/org.example/empty-local/1.0/abcd1234/empty-local-1.0.jar"
            local_empty.parent.mkdir(parents=True)
            local_empty.write_bytes(b"")

            with self.maven_proxy(token, ghome, upstream_url) as (proxy, port, _):
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_local}", expected=b"")
                stats = proxy.snapshot_stats()
                self.assertEqual(stats["maven_local_hits"], 1)
                self.assertEqual(stats["maven_bytes_read"], 0)

                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_r2}", expected=b"")
                stats = proxy.snapshot_stats()
                self.assertEqual(stats["maven_r2_hits"], 1)
                self.assertEqual(stats["maven_bytes_read"], 0)
                conns_after_first = self.mock_r2.accepted_connections

                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_r2}", expected=b"")
                stats = proxy.snapshot_stats()
                self.assertEqual(stats["maven_r2_hits"], 2)
                self.assertEqual(self.mock_r2.accepted_connections, conns_after_first)

    def test_maven_mirror_survives_open_r2_circuit_breaker_and_r2_truncation(self) -> None:
        token = "a" * 32
        rel_r2 = "org/example/trunc/1.0/trunc-1.0.jar"
        rel_up = "org/example/live/1.0/live-1.0.jar"
        payload = b"complete-maven-jar-" * 100
        self.mock_r2.objects[f"/{BUCKET}/{MOD.MAVEN_PREFIX}/{rel_r2}"] = payload

        with tempfile.TemporaryDirectory() as tmp, self.maven_server() as (upstream, upstream_url):
            upstream.objects[f"/{rel_up}"] = payload
            with self.maven_proxy(token, Path(tmp), upstream_url) as (proxy, port, _):
                # Mid-stream R2 truncation closes client socket so client raises IncompleteRead.
                self.mock_r2.truncate_next_get = 1
                with self.connect(port) as conn:
                    conn.request("GET", f"/{token}/maven-central/{rel_r2}")
                    resp = conn.getresponse()
                    with self.assertRaises(http.client.IncompleteRead):
                        resp.read()
                trunc_stats = proxy.snapshot_stats()
                self.assertEqual(trunc_stats["errors"], 1)
                self.assertEqual(trunc_stats["maven_r2_hits"], 0)
                self.assertEqual(trunc_stats["maven_bytes_read"], 0)

                # R2 403 trips the R2 circuit breaker, yet Maven mirror still falls back cleanly to upstream.
                self.mock_r2.force_status = 403
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_up}", expected=payload)
                    self.assertEqual(proxy.snapshot_stats()["circuit_open"], 1)
                    r2_after_trip = len(self.mock_r2.requests)
                    self.assert_request(conn, 200, "GET", f"/{token}/maven-central/{rel_up}", expected=payload)
                    self.assertEqual(len(self.mock_r2.requests), r2_after_trip)

    @staticmethod
    def _build_seed_zip(
        entries: list[tuple[str, bytes]],
        *,
        compression: int = zipfile.ZIP_STORED,
        local_extra: bytes = b"",
    ) -> bytes:
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, mode="w", compression=compression) as zf:
            for name, payload in entries:
                info = zipfile.ZipInfo(filename=name, date_time=(2026, 1, 1, 0, 0, 0))
                info.compress_type = compression
                if local_extra:
                    info.extra = local_extra
                zf.writestr(info, payload, compress_type=compression)
        return buf.getvalue()

    @staticmethod
    def _wait_seed_loader(proxy) -> None:
        loader = proxy.seed_store._loader_thread
        if loader is not None:
            loader.join(timeout=5)
            assert not loader.is_alive(), "seed loader thread did not finish"

    def test_gradle_seed_env_reader_and_writer_authorization_matrix(self) -> None:
        saved = {
            k: os.environ.get(k)
            for k in (
                "GITHUB_EVENT_NAME",
                "GITHUB_REF",
                "GITHUB_JOB",
                "SHARD_INDEX",
                "GITHUB_REPOSITORY",
                "GITHUB_WORKFLOW_REF",
            )
        }

        def with_env(overrides: dict[str, str | None]):
            for key in saved:
                os.environ.pop(key, None)
            for key, val in overrides.items():
                if val is not None:
                    os.environ[key] = val

        try:
            for job in ("app-jvm-tests", "instrumentation", "module-tests", "lint", "release-smoke-apk", "release-smoke-aab"):
                with_env({"GITHUB_JOB": job})
                self.assertEqual(MOD.resolve_gradle_seed_family(), job)

            for shard in ("0", "1"):
                with_env({"GITHUB_JOB": "feature-tests", "SHARD_INDEX": shard})
                self.assertEqual(MOD.resolve_gradle_seed_family(), f"feature-tests-shard-{shard}")
            for bad_shard in (None, "", "invalid", "../0", "1000"):
                with_env({"GITHUB_JOB": "feature-tests", "SHARD_INDEX": bad_shard})
                self.assertIsNone(MOD.resolve_gradle_seed_family(), bad_shard)

            with_env({"GITHUB_JOB": "capture"})
            self.assertEqual(MOD.resolve_gradle_seed_family(), "instrumentation")

            for unknown in (None, "", "detect", "release-avd", "ci-gate-android"):
                with_env({"GITHUB_JOB": unknown})
                self.assertIsNone(MOD.resolve_gradle_seed_family())

            base_main = {
                "GITHUB_EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "GITHUB_REPOSITORY": "okou-ai/okou",
                "GITHUB_WORKFLOW_REF": "okou-ai/okou/.github/workflows/android.yml@refs/heads/main",
            }
            for job in ("app-jvm-tests", "instrumentation"):
                with_env(base_main | {"GITHUB_JOB": job, "SHARD_INDEX": "0"})
                self.assertTrue(MOD.is_gradle_seed_writer(), job)
                for bad_shard in (None, "", "1", "5", "invalid"):
                    with_env(base_main | {"GITHUB_JOB": job, "SHARD_INDEX": bad_shard})
                    self.assertFalse(MOD.is_gradle_seed_writer(), (job, bad_shard))

            for shard in ("0", "1"):
                with_env(base_main | {"GITHUB_JOB": "feature-tests", "SHARD_INDEX": shard})
                self.assertTrue(MOD.is_gradle_seed_writer(), ("feature-tests", shard))
            for bad_shard in (None, "", "invalid", "../0", "1000"):
                with_env(base_main | {"GITHUB_JOB": "feature-tests", "SHARD_INDEX": bad_shard})
                self.assertFalse(MOD.is_gradle_seed_writer(), ("feature-tests", bad_shard))

            for job in ("module-tests", "lint", "release-smoke-apk", "release-smoke-aab"):
                for shard in (None, "", "0"):
                    with_env(base_main | {"GITHUB_JOB": job, "SHARD_INDEX": shard})
                    self.assertTrue(MOD.is_gradle_seed_writer(), (job, shard))
                with_env(base_main | {"GITHUB_JOB": job, "SHARD_INDEX": "1"})
                self.assertFalse(MOD.is_gradle_seed_writer(), job)

            for label, override in (
                ("pr-event", {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_JOB": "module-tests"}),
                ("merge-group", {"GITHUB_EVENT_NAME": "merge_group", "GITHUB_JOB": "module-tests"}),
                ("dispatch", {"GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_JOB": "module-tests"}),
                ("other-ref", {"GITHUB_REF": "refs/heads/feature", "GITHUB_JOB": "module-tests"}),
                ("capture-job", {"GITHUB_JOB": "capture"}),
                (
                    "capture-workflow",
                    {
                        "GITHUB_JOB": "module-tests",
                        "GITHUB_WORKFLOW_REF": "okou-ai/okou/.github/workflows/android-capture.yml@refs/heads/main",
                    },
                ),
                (
                    "other-repo-workflow",
                    {
                        "GITHUB_JOB": "module-tests",
                        "GITHUB_WORKFLOW_REF": "fork/okou/.github/workflows/android.yml@refs/heads/main",
                    },
                ),
                ("missing-workflow-ref", {"GITHUB_JOB": "module-tests", "GITHUB_WORKFLOW_REF": None}),
                ("missing-repo", {"GITHUB_JOB": "module-tests", "GITHUB_REPOSITORY": None}),
            ):
                with_env(base_main | override)
                self.assertFalse(MOD.is_gradle_seed_writer(), label)
        finally:
            for key, val in saved.items():
                if val is None:
                    os.environ.pop(key, None)
                else:
                    os.environ[key] = val

    def test_gradle_seed_background_load_fallback_concurrent_pread_and_open_breaker(self) -> None:
        token = "d" * 32
        k1 = "a" * 32
        k2 = "b" * 32
        k3 = "c" * 32
        k_miss = "f" * 32
        p1 = b"seeded-payload-1-" * 200
        p2 = b"seeded-payload-2-" * 150
        p3 = b"l2-only-payload-3-" * 100
        seed_path = f"/{BUCKET}/{MOD.GRADLE_SEED_PREFIX}/app-jvm-tests.zip"
        # Include non-empty local extra bytes to verify Local File Header offset math.
        self.mock_r2.objects[seed_path] = self._build_seed_zip(
            [(k1, p1), (k2, p2)], local_extra=b"\xef\xbe\x04\x00test"
        )
        self.mock_r2.object_headers[seed_path] = {
            "Last-Modified": format_datetime(datetime(2026, 12, 24, 10, 0, tzinfo=timezone.utc), usegmt=True)
        }
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k1}"] = p1
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k3}"] = p3

        entered = threading.Event()
        release = threading.Event()
        self.mock_r2.entered[seed_path] = entered
        self.mock_r2.release[seed_path] = release

        try:
            with self.proxy(token, seed_family="app-jvm-tests", seed_writer=False) as (proxy, port, _):
                self.assertTrue(entered.wait(timeout=5))
                self.assertEqual(proxy.snapshot_stats()["seed_state"], "loading")

                # While background seed download is in progress, GETs fall through to R2 L2 without blocking.
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=p1)
                self.assertEqual(proxy.snapshot_stats()["hits"], 1)
                self.assertEqual(proxy.snapshot_stats()["seed_hits"], 0)

                release.set()
                self._wait_seed_loader(proxy)
                ready_stats = proxy.snapshot_stats()
                self.assertEqual(ready_stats["seed_state"], "ready")
                self.assertEqual(ready_stats["seed_entries"], 2)

                # Concurrent multi-threaded GETs serve lock-free via os.pread with zero R2 traffic.
                r2_before_seed_hits = len(self.mock_r2.requests)
                errors: list[Exception] = []

                def reader_worker(idx: int) -> None:
                    try:
                        with self.connect(port) as c:
                            for _ in range(4):
                                target_k, expected = (k1, p1) if idx % 2 == 0 else (k2, p2)
                                c.request("GET", f"/{token}/{target_k}")
                                resp = c.getresponse()
                                body = resp.read()
                                if resp.status != 200 or body != expected:
                                    raise AssertionError(f"unexpected response: {resp.status}")
                    except Exception as exc:  # pragma: no cover - surfaced by assertion
                        errors.append(exc)

                threads = [threading.Thread(target=reader_worker, args=(i,)) for i in range(6)]
                for t in threads:
                    t.start()
                for t in threads:
                    t.join(timeout=5)
                self.assertEqual(errors, [])
                self.assertEqual(len(self.mock_r2.requests), r2_before_seed_hits)
                after_concurrent = proxy.snapshot_stats()
                self.assertEqual(after_concurrent["seed_hits"], 24)
                self.assertEqual(after_concurrent["hits"], 1)

                # Unseeded key falls back to R2 L2.
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/{k3}", expected=p3)
                    self.assertEqual(proxy.snapshot_stats()["hits"], 2)

                    # Even after L2 circuit breaker trips on 403, L1 seed hits keep serving locally.
                    self.mock_r2.force_status = 403
                    self.assert_request(conn, 404, "GET", f"/{token}/{k_miss}")
                    self.assertEqual(proxy.snapshot_stats()["circuit_open"], 1)
                    r2_after_trip = len(self.mock_r2.requests)
                    self.assert_request(conn, 200, "GET", f"/{token}/{k2}", expected=p2)
                    self.assertEqual(len(self.mock_r2.requests), r2_after_trip)
                    self.assertEqual(proxy.snapshot_stats()["seed_hits"], 25)
        finally:
            release.set()

    def test_gradle_seed_corrupt_invalid_oversized_and_r2_error_fail_open(self) -> None:
        token = "e" * 32
        k1 = "1" * 32
        l2_payload = b"healthy-r2-l2-artifact"
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k1}"] = l2_payload
        seed_path = f"/{BUCKET}/{MOD.GRADLE_SEED_PREFIX}/lint.zip"

        # Craft specific invalid ZIP fixtures.
        deflated_zip = self._build_seed_zip([(k1, b"deflated-data" * 20)], compression=zipfile.ZIP_DEFLATED)
        empty_zip = self._build_seed_zip([])
        bad_name_zip = self._build_seed_zip([("../escape", b"evil")])
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            dup_zip = self._build_seed_zip([(k1, b"one"), (k1, b"two")])
        oversized_entry_zip = self._build_seed_zip([(k1, b"x" * 200)])

        # Flip one payload byte after building a valid ZIP_STORED archive to trigger CRC mismatch.
        valid_for_crc = bytearray(self._build_seed_zip([(k1, b"crc-check-payload")]))
        payload_idx = valid_for_crc.index(b"crc-check-payload")
        valid_for_crc[payload_idx] ^= 0xFF
        bad_crc_zip = bytes(valid_for_crc)

        # Set encrypted flag bit (bit 0) in Local File Header and Central Directory.
        enc_zip = bytearray(self._build_seed_zip([(k1, b"plain")]))
        flags = struct.unpack_from("<H", enc_zip, 6)[0]
        struct.pack_into("<H", enc_zip, 6, flags | 0x1)
        cd_pos = enc_zip.index(b"PK\x01\x02")
        cd_flags = struct.unpack_from("<H", enc_zip, cd_pos + 8)[0]
        struct.pack_into("<H", enc_zip, cd_pos + 8, cd_flags | 0x1)
        encrypted_zip = bytes(enc_zip)

        cases: list[tuple[str, bytes | None, int | None, bool, str]] = [
            ("missing-404", None, None, False, "missing"),
            ("r2-503-error", None, 503, False, "error"),
            ("r2-403-error", None, 403, False, "error"),
            ("truncated-download", self._build_seed_zip([(k1, b"x" * 100)]), None, True, "error"),
            ("empty-bytes", b"", None, False, "corrupt"),
            ("garbage-bytes", b"not-a-zip-archive", None, False, "corrupt"),
            ("empty-zip", empty_zip, None, False, "corrupt"),
            ("deflated-zip", deflated_zip, None, False, "corrupt"),
            ("bad-crc", bad_crc_zip, None, False, "corrupt"),
            ("bad-filename", bad_name_zip, None, False, "corrupt"),
            ("duplicate-key", dup_zip, None, False, "corrupt"),
            ("encrypted-entry", encrypted_zip, None, False, "corrupt"),
            ("entry-over-cap", oversized_entry_zip, None, False, "corrupt"),
            ("archive-over-cap", self._build_seed_zip([(k1, b"y" * 80), ("2" * 32, b"z" * 80)]), None, False, "oversized"),
        ]

        for label, seed_bytes, seed_status, truncate, expected_state in cases:
            with self.subTest(case=label):
                self.mock_r2.objects.pop(seed_path, None)
                self.mock_r2.path_status_overrides.clear()
                self.mock_r2.truncate_next_get = 0
                if seed_bytes is not None:
                    self.mock_r2.objects[seed_path] = seed_bytes
                if seed_status is not None:
                    self.mock_r2.path_status_overrides[("GET", seed_path)] = seed_status
                if truncate:
                    self.mock_r2.truncate_next_get = 2

                client = self.new_client()
                try:
                    with self.proxy(
                        token,
                        client=client,
                        seed_family="lint",
                        seed_writer=False,
                        seed_max_entry_bytes=128,
                        seed_max_archive_bytes=400 if label == "archive-over-cap" else 8192,
                    ) as (proxy, port, _):
                        self._wait_seed_loader(proxy)
                        stats = proxy.snapshot_stats()
                        self.assertEqual(stats["seed_state"], expected_state, label)
                        # Seed errors must never trip the L2 circuit breaker.
                        self.assertEqual(stats["circuit_open"], 0, label)
                        self.assertEqual(stats["errors"], 0, label)
                        with self.connect(port) as conn:
                            self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=l2_payload)
                        after = proxy.snapshot_stats()
                        self.assertEqual(after["hits"], 1, label)
                        self.assertEqual(after["seed_hits"], 0, label)
                        self.assertEqual(after["circuit_open"], 0, label)
                finally:
                    client.close()

    def test_gradle_seed_drift_age_size_caps_and_main_writer_refresh(self) -> None:
        token = "f" * 32
        seed_path = f"/{BUCKET}/{MOD.GRADLE_SEED_PREFIX}/module-tests.zip"
        now = datetime(2026, 12, 24, 12, 0, tzinfo=timezone.utc)
        fresh_lm = format_datetime(now - timedelta(days=1), usegmt=True)
        stale_lm = format_datetime(now - timedelta(days=7, minutes=1), usegmt=True)

        keys = [f"{i:032x}" for i in range(1, 9)]
        k1, k2, k3, k4, k5, k6, k_big, k_stale = keys

        @contextmanager
        def loaded_seed(*, max_bytes=4096, writer=True):
            with closing(self.new_client()) as client, self.proxy(
                token,
                client=client,
                seed_family="module-tests",
                seed_writer=writer,
                seed_max_entry_bytes=100,
                seed_max_archive_bytes=max_bytes,
                now_fn=lambda: now,
            ) as (proxy, port, _):
                self._wait_seed_loader(proxy)
                yield proxy, port

        def shutdown_proxy(port: int, *, publish_seed: bool = True) -> dict[str, int | str]:
            path = f"/{token}/shutdown?publish_seed=1" if publish_seed else f"/{token}/shutdown"
            with self.connect(port) as conn:
                conn.request("POST", path, headers={"Content-Length": "0"})
                resp = conn.getresponse()
                self.assertEqual(resp.status, 200)
                return json.loads(resp.read().decode("utf-8"))

        def seed_put_count():
            return sum(1 for m, p, _ in self.mock_r2.requests if m == "PUT" and p == seed_path)

        def read_uploaded_seed() -> dict[str, bytes]:
            raw = self.mock_r2.objects[seed_path]
            with zipfile.ZipFile(io.BytesIO(raw), mode="r") as zf:
                out = {}
                for info in zf.infolist():
                    self.assertEqual(info.compress_type, zipfile.ZIP_STORED)
                    out[info.filename] = zf.read(info.filename)
                return out

        # 1. Warmup from 404: skips > max_entry_bytes, includes GET + PUT + 412 PUT, packs smallest-first under archive cap.
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k1}"] = b"a" * 20
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k2}"] = b"b" * 30
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k3}"] = b"c" * 90  # fits entry cap, dropped by archive cap
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k_big}"] = b"Z" * 150  # exceeds entry cap (100)
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k5}"] = b"e" * 25  # triggers 412 already_cached on PUT

        # Archive cap 950 bytes: fits the 4 smallest entries (657B + 256B margin = 913B) while dropping k3 (1143B).
        with loaded_seed(max_bytes=950) as (proxy, port):
            self.assertEqual(proxy.snapshot_stats()["seed_state"], "missing")
            with self.connect(port) as conn:
                self.assert_request(conn, 200, "GET", f"/{token}/{k3}", expected=b"c" * 90)
                self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
                self.assert_request(conn, 200, "GET", f"/{token}/{k2}", expected=b"b" * 30)
                self.assert_request(conn, 200, "GET", f"/{token}/{k_big}", expected=b"Z" * 150)
                self.assert_request(
                    conn, 200, "PUT", f"/{token}/{k4}", body=b"d" * 22, headers={"Content-Length": "22"}
                )
                self.assert_request(
                    conn, 200, "PUT", f"/{token}/{k5}", body=b"e" * 25, headers={"Content-Length": "25"}
                )
            stats = shutdown_proxy(port)
            self.assertEqual(stats["seed_refresh"], "published")
            self.assertEqual(stats["seed_refresh_entries"], 4)
            self.assertLessEqual(stats["seed_refresh_bytes"], 950)

        uploaded = read_uploaded_seed()
        self.assertEqual(uploaded, {k1: b"a" * 20, k4: b"d" * 22, k5: b"e" * 25, k2: b"b" * 30})

        # 2. Fresh steady-state run (100% eligible coverage + oversized L2 hit + age < 7d) skips refresh.
        self.mock_r2.object_headers[seed_path] = {"Last-Modified": fresh_lm}
        puts_before = seed_put_count()
        with loaded_seed() as (proxy, port):
            with self.connect(port) as conn:
                self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
                self.assert_request(conn, 200, "GET", f"/{token}/{k2}", expected=b"b" * 30)
                self.assert_request(conn, 200, "GET", f"/{token}/{k_big}", expected=b"Z" * 150)
            stats = shutdown_proxy(port)
            self.assertEqual(stats["seed_hits"], 2)
            self.assertEqual(stats["hits"], 1)
            self.assertEqual(stats["seed_refresh"], "skipped_fresh")
        self.assertEqual(seed_put_count(), puts_before)

        # 3. Drift < 80% (via R2 GET miss + new PUT) refreshes and drops unaccessed keys (k4, k5, k_stale).
        self.mock_r2.objects[seed_path] = self._build_seed_zip(
            [(k1, b"a" * 20), (k2, b"b" * 30), (k4, b"d" * 22), (k_stale, b"old")]
        )
        self.mock_r2.object_headers[seed_path] = {"Last-Modified": fresh_lm}
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k5}"] = b"e" * 25
        with loaded_seed() as (proxy, port):
            with self.connect(port) as conn:
                # 3 covered (k1, k2, k4) + 2 uncovered (k5 via GET, k6 via PUT) => 3/5 = 60% < 80%.
                self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
                self.assert_request(conn, 200, "GET", f"/{token}/{k2}", expected=b"b" * 30)
                self.assert_request(conn, 200, "GET", f"/{token}/{k4}", expected=b"d" * 22)
                self.assert_request(conn, 200, "GET", f"/{token}/{k5}", expected=b"e" * 25)
                self.assert_request(
                    conn, 200, "PUT", f"/{token}/{k6}", body=b"f" * 16, headers={"Content-Length": "16"}
                )
            stats = shutdown_proxy(port)
            self.assertEqual(stats["seed_refresh"], "published")
            self.assertEqual(stats["seed_refresh_entries"], 5)
        self.assertEqual(
            read_uploaded_seed(),
            {k1: b"a" * 20, k2: b"b" * 30, k4: b"d" * 22, k5: b"e" * 25, k6: b"f" * 16},
        )

        # 4. Age >= 7d OR missing Last-Modified refreshes even at 100% seed coverage.
        for age_label, hdrs in (("age-7d", {"Last-Modified": stale_lm}), ("no-last-modified", {})):
            with self.subTest(age=age_label):
                self.mock_r2.object_headers[seed_path] = hdrs
                with loaded_seed() as (proxy, port):
                    with self.connect(port) as conn:
                        self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
                    stats = shutdown_proxy(port)
                    self.assertEqual(stats["seed_hits"], 1, age_label)
                    self.assertEqual(stats["seed_refresh"], "published", age_label)

        # 5. Corrupt seed self-heals on main writer.
        self.mock_r2.objects[seed_path] = b"corrupted-seed-data"
        with loaded_seed() as (proxy, port):
            self.assertEqual(proxy.snapshot_stats()["seed_state"], "corrupt")
            with self.connect(port) as conn:
                self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
            stats = shutdown_proxy(port)
            self.assertEqual(stats["seed_refresh"], "published")
        self.assertEqual(read_uploaded_seed(), {k1: b"a" * 20})

        # 6. Guards that must NOT publish: failed job, non-writer, empty run, load error, in-flight load, open breaker, failed PUT.
        self.mock_r2.objects.pop(seed_path, None)
        guard_cases = (
            ("job-failed", True, False, None, None, "skipped_job_failed"),
            ("non-writer", False, True, None, None, "skipped_not_writer"),
            ("empty-run", True, True, None, None, "skipped_empty"),
            ("load-error", True, True, 503, None, "skipped_unavailable"),
            ("put-failed", True, True, None, 503, "failed"),
        )
        for label, writer, pub, get_err, put_err, expected_refresh in guard_cases:
            with self.subTest(guard=label):
                self.mock_r2.objects.pop(seed_path, None)
                self.mock_r2.path_status_overrides.clear()
                if get_err is not None:
                    self.mock_r2.path_status_overrides[("GET", seed_path)] = get_err
                if put_err is not None:
                    self.mock_r2.path_status_overrides[("PUT", seed_path)] = put_err
                with loaded_seed(writer=writer) as (proxy, port):
                    if label != "empty-run":
                        with self.connect(port) as conn:
                            self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
                    stats = shutdown_proxy(port, publish_seed=pub)
                    self.assertEqual(stats["seed_refresh"], expected_refresh, label)
                    self.assertNotIn(seed_path, self.mock_r2.objects, label)
                    self.mock_r2.path_status_overrides.clear()

        # In-flight background load at shutdown aborts cleanly without blocking or overwriting,
        # and a subsequent load error after shutdown must not mutate finalized seed_state.
        entered = threading.Event()
        release = threading.Event()
        self.mock_r2.objects[seed_path] = self._build_seed_zip([(k1, b"a" * 20)])
        self.mock_r2.entered[seed_path] = entered
        self.mock_r2.release[seed_path] = release
        self.mock_r2.path_status_overrides[("GET", seed_path)] = 503
        c_inflight = self.new_client()
        try:
            with self.proxy(token, client=c_inflight, seed_family="module-tests", seed_writer=True) as (proxy, port, _):
                self.assertTrue(entered.wait(timeout=5))
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
                stats = shutdown_proxy(port)
                self.assertEqual(stats["seed_state"], "loading")
                self.assertEqual(stats["seed_refresh"], "skipped_unavailable")
                release.set()
                self._wait_seed_loader(proxy)
                self.assertEqual(proxy.snapshot_stats()["seed_state"], "loading")
        finally:
            release.set()
            self.mock_r2.entered.pop(seed_path, None)
            self.mock_r2.release.pop(seed_path, None)
            self.mock_r2.path_status_overrides.clear()
            c_inflight.close()

        # Concurrent POST /shutdown requests serialize behind the single seed publish attempt.
        self.mock_r2.objects.pop(seed_path, None)
        put_entered = threading.Event()
        put_release = threading.Event()
        self.mock_r2.put_entered[seed_path] = put_entered
        self.mock_r2.put_release[seed_path] = put_release
        c_conc = self.new_client()
        try:
            with self.proxy(token, client=c_conc, seed_family="module-tests", seed_writer=True) as (proxy, port, _):
                self._wait_seed_loader(proxy)
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
                put_count_before = seed_put_count()
                results: list[dict[str, int | str]] = []
                errors: list[Exception] = []

                def call_shutdown() -> None:
                    try:
                        results.append(shutdown_proxy(port))
                    except Exception as exc:  # pragma: no cover - surfaced by assertion
                        errors.append(exc)

                t1 = threading.Thread(target=call_shutdown)
                second_entered = threading.Event()
                finalize_calls = 0
                finalize_guard = threading.Lock()
                orig_finalize = proxy.finalize_seed

                def observed_finalize(*, publish_seed: bool) -> None:
                    nonlocal finalize_calls
                    with finalize_guard:
                        finalize_calls += 1
                        if finalize_calls >= 2:
                            second_entered.set()
                    orig_finalize(publish_seed=publish_seed)

                proxy.finalize_seed = observed_finalize  # type: ignore[method-assign]
                t1.start()
                self.assertTrue(put_entered.wait(timeout=5))
                t2 = threading.Thread(target=call_shutdown)
                t2.start()
                self.assertTrue(second_entered.wait(timeout=5))
                put_release.set()
                t1.join(timeout=5)
                t2.join(timeout=5)
                self.assertEqual(errors, [])
                self.assertEqual(len(results), 2)
                for res in results:
                    self.assertEqual(res["seed_refresh"], "published")
                put_count_after = seed_put_count()
                self.assertEqual(put_count_after - put_count_before, 1)
        finally:
            put_release.set()
            self.mock_r2.put_entered.pop(seed_path, None)
            self.mock_r2.put_release.pop(seed_path, None)
            c_conc.close()

        # Open L2 circuit breaker skips seed refresh.
        self.mock_r2.objects.pop(seed_path, None)
        c_open = self.new_client()
        try:
            with self.proxy(token, client=c_open, seed_family="module-tests", seed_writer=True) as (proxy, port, _):
                self._wait_seed_loader(proxy)
                with self.connect(port) as conn:
                    self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=b"a" * 20)
                    self.mock_r2.force_status = 403
                    self.assert_request(conn, 404, "GET", f"/{token}/{k2}")
                self.mock_r2.force_status = None
                stats = shutdown_proxy(port)
                self.assertEqual(stats["seed_refresh"], "skipped_circuit_open")
                self.assertNotIn(seed_path, self.mock_r2.objects)
        finally:
            c_open.close()

    def test_stop_gradle_proxy_cli_reports_seed_stats_and_gates_on_job_status(self) -> None:
        token = "9" * 32
        k1 = "7" * 32
        payload = b"cli-stop-seed-entry"
        seed_path = f"/{BUCKET}/{MOD.GRADLE_SEED_PREFIX}/release-smoke-apk.zip"
        self.mock_r2.objects[f"/{BUCKET}/{MOD.GRADLE_PREFIX}/{k1}"] = payload

        for job_status, expected_refresh, expect_published in (
            ("failure", "skipped_job_failed", False),
            ("cancelled", "skipped_job_failed", False),
            ("", "skipped_job_failed", False),
            ("success", "published", True),
        ):
            with self.subTest(job_status=job_status), tempfile.TemporaryDirectory() as tmp:
                self.mock_r2.objects.pop(seed_path, None)
                control = Path(tmp) / "r2-gradle-cache.json"
                client = self.new_client()
                try:
                    with self.proxy(
                        token, client=client, seed_family="release-smoke-apk", seed_writer=True
                    ) as (proxy, port, _):
                        self._wait_seed_loader(proxy)
                        with self.connect(port) as conn:
                            self.assert_request(conn, 200, "GET", f"/{token}/{k1}", expected=payload)
                        control.write_text(
                            json.dumps({"pid": os.getpid(), "port": port, "token": token}),
                            encoding="utf-8",
                        )
                        env = {"PATH": os.environ.get("PATH", "")}
                        if job_status:
                            env["JOB_STATUS"] = job_status
                        stop_res = subprocess.run(
                            [
                                sys.executable,
                                "-I",
                                "-W",
                                "error",
                                str(SCRIPT),
                                "stop-gradle-proxy",
                                "--control-file",
                                str(control),
                            ],
                            env=env,
                            text=True,
                            capture_output=True,
                            check=True,
                        )
                        self.assertEqual(stop_res.stderr, "")
                        self.assertIn(
                            f"seed_hits=0 seed_state=missing seed_refresh={expected_refresh}",
                            stop_res.stdout,
                        )
                        self.assertEqual(seed_path in self.mock_r2.objects, expect_published)
                        self.assertFalse(control.exists())
                finally:
                    client.close()


if __name__ == "__main__":
    unittest.main()
