#!/usr/bin/env python3
"""Offline unit and integration tests for .github/actions/setup-r2-sccache/r2-sccache-proxy.py."""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from email.utils import format_datetime
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import zipfile

SCRIPT = Path(__file__).with_name("r2-sccache-proxy.py").resolve()
SPEC = importlib.util.spec_from_file_location("r2_sccache_proxy", SCRIPT)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
sys.modules["r2_sccache_proxy"] = MOD
SPEC.loader.exec_module(MOD)

BUCKET = "vm0-s3-user-storages-dev"
ACCOUNT = "0123456789abcdef0123456789abcdef"
ACCESS_KEY = "test-access-key-id"
SECRET_KEY = "test-secret-access-key"
CACHE_TOKEN = "a" * 32
CONTROL_TOKEN = "b" * 32


def make_key(hex_seed: str) -> str:
    digest = hashlib.sha256(hex_seed.encode("utf-8")).hexdigest()
    return f"{digest[0]}/{digest[1]}/{digest[2]}/{digest}"


def build_seed_zip(
    entries: dict[str, bytes],
    *,
    compression: int = zipfile.ZIP_STORED,
) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, mode="w", compression=compression) as zf:
        for name, data in entries.items():
            info = zipfile.ZipInfo(filename=name, date_time=(2020, 1, 1, 0, 0, 0))
            info.compress_type = compression
            zf.writestr(info, data, compress_type=compression)
    return buf.getvalue()


class FakeR2Server(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.objects: dict[str, bytes] = {}
        self.last_modified: dict[str, datetime] = {}
        self.requests: list[tuple[str, str, dict[str, str]]] = []
        self.forced_status: dict[tuple[str, str], list[int]] = {}
        self.block_key_event: dict[str, threading.Event] = {}
        self.omit_last_modified: set[str] = set()
        super().__init__(("127.0.0.1", 0), FakeR2Handler)

    def set_object(
        self,
        key: str,
        data: bytes,
        *,
        last_modified: datetime | None = None,
    ) -> None:
        with self.lock:
            self.objects[key] = data
            self.last_modified[key] = last_modified or datetime.now(timezone.utc)

    def request_count(self, method: str, path_prefix: str) -> int:
        with self.lock:
            return sum(1 for m, p, _ in self.requests if m == method and p.startswith(path_prefix))

    def handle_error(self, request: object, client_address: object) -> None:
        exc = sys.exc_info()[1]
        if isinstance(exc, (BrokenPipeError, ConnectionResetError)):
            return
        super().handle_error(request, client_address)


class FakeR2Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server: FakeR2Server  # type: ignore[assignment]

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _key(self) -> str | None:
        prefix = f"/{BUCKET}/"
        if not self.path.startswith(prefix):
            return None
        return self.path[len(prefix) :]

    def _pop_forced(self, method: str, key: str) -> int | None:
        with self.server.lock:
            queue = self.server.forced_status.get((method, key))
            if queue:
                return queue.pop(0)
        return None

    def _record(self, method: str) -> None:
        hdrs = {k.lower(): v for k, v in self.headers.items()}
        with self.server.lock:
            self.server.requests.append((method, self.path, hdrs))

    def _send(
        self,
        status: int,
        body: bytes = b"",
        *,
        headers: dict[str, str] | None = None,
        head_only: bool = False,
        content_length: int | None = None,
    ) -> None:
        self.send_response(status)
        if headers:
            for k, v in headers.items():
                self.send_header(k, v)
        self.send_header("Content-Length", str(len(body) if content_length is None else content_length))
        self.end_headers()
        if not head_only and body:
            self.wfile.write(body)
        self.wfile.flush()

    def do_GET(self) -> None:  # noqa: N802
        self._record("GET")
        key = self._key()
        if key is None:
            self._send(404)
            return
        with self.server.lock:
            blocker = self.server.block_key_event.get(key)
        if blocker is not None:
            blocker.wait(timeout=5.0)
        forced = self._pop_forced("GET", key)
        if forced is not None:
            self._send(forced)
            return
        with self.server.lock:
            data = self.server.objects.get(key)
            lm = self.server.last_modified.get(key)
            omit_lm = key in self.server.omit_last_modified
        if data is None:
            self._send(404)
            return
        hdrs: dict[str, str] = {"ETag": f'"{hashlib.md5(data, usedforsecurity=False).hexdigest()}"'}
        if lm is not None and not omit_lm:
            hdrs["Last-Modified"] = format_datetime(lm, usegmt=True)
        range_hdr = self.headers.get("Range")
        if range_hdr:
            parsed = MOD._parse_single_range(range_hdr, len(data))
            if parsed is None:
                self._send(416, headers={"Content-Range": f"bytes */{len(data)}"})
                return
            start, end = parsed
            sliced = data[start : end + 1]
            hdrs["Content-Range"] = f"bytes {start}-{end}/{len(data)}"
            self._send(206, sliced, headers=hdrs)
            return
        self._send(200, data, headers=hdrs)

    def do_HEAD(self) -> None:  # noqa: N802
        self._record("HEAD")
        key = self._key()
        if key is None:
            self._send(404, head_only=True)
            return
        forced = self._pop_forced("HEAD", key)
        if forced is not None:
            self._send(forced, head_only=True)
            return
        with self.server.lock:
            data = self.server.objects.get(key)
        if data is None:
            self._send(404, head_only=True)
            return
        hdrs = {"ETag": f'"{hashlib.md5(data, usedforsecurity=False).hexdigest()}"'}
        self._send(200, headers=hdrs, head_only=True, content_length=len(data))

    def do_PUT(self) -> None:  # noqa: N802
        self._record("PUT")
        key = self._key()
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length) if length > 0 else b""
        if key is None:
            self._send(404)
            return
        forced = self._pop_forced("PUT", key)
        if forced is not None:
            self._send(forced)
            return
        if_none_match = self.headers.get("If-None-Match") == "*"
        with self.server.lock:
            if if_none_match and key in self.server.objects:
                self._send(412)
                return
            self.server.objects[key] = body
            self.server.last_modified[key] = datetime.now(timezone.utc)
        self._send(200)


class ProxyTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self.r2 = FakeR2Server()
        self.r2_thread = threading.Thread(
            target=self.r2.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True
        )
        self.r2_thread.start()
        self.endpoint = f"http://127.0.0.1:{self.r2.server_address[1]}"
        self.servers: list[tuple[MOD.SccacheProxyServer, threading.Thread]] = []

    def tearDown(self) -> None:
        for srv, thr in self.servers:
            srv.shutdown()
            thr.join(timeout=2.0)
            srv.server_close()
        self.r2.shutdown()
        self.r2_thread.join(timeout=2.0)
        self.r2.server_close()

    def start_server(
        self,
        *,
        architecture: str = "x86_64",
        family: str = "check",
        writer: bool = False,
        max_entry_bytes: int = MOD.MAX_SEED_ENTRY_BYTES,
        max_archive_bytes: int = MOD.MAX_SEED_ARCHIVE_BYTES,
        min_coverage: float = MOD.SEED_REFRESH_MIN_COVERAGE,
        max_age: timedelta = MOD.MAX_SEED_AGE,
        max_object_bytes: int = MOD.MAX_OBJECT_BYTES,
        now_fn=None,
    ) -> MOD.SccacheProxyServer:
        client = MOD.R2Client(BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY, endpoint_url=self.endpoint)
        srv = MOD.SccacheProxyServer(
            ("127.0.0.1", 0),
            client,
            cache_token=CACHE_TOKEN,
            control_token=CONTROL_TOKEN,
            architecture=architecture,
            seed_family=family,
            seed_writer=writer,
            seed_max_entry_bytes=max_entry_bytes,
            seed_max_archive_bytes=max_archive_bytes,
            seed_min_coverage=min_coverage,
            seed_max_age=max_age,
            max_object_bytes=max_object_bytes,
            now_fn=now_fn,
        )
        thr = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True)
        thr.start()
        self.servers.append((srv, thr))
        return srv

    def wait_seed_state(self, srv: MOD.SccacheProxyServer, expected: str, timeout: float = 3.0) -> None:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if srv.seed_store.snapshot_stats()["seed_state"] == expected:
                return
            time.sleep(0.02)
        self.fail(f"timed out waiting for seed_state={expected}, got {srv.seed_store.snapshot_stats()}")

    def proxy_request(
        self,
        srv: MOD.SccacheProxyServer,
        method: str,
        path: str,
        *,
        body: bytes | None = None,
        headers: dict[str, str] | None = None,
    ) -> tuple[int, dict[str, str], bytes]:
        conn = http.client.HTTPConnection("127.0.0.1", srv.server_address[1], timeout=5.0)
        try:
            conn.request(method, path, body=body, headers=headers or {})
            resp = conn.getresponse()
            data = resp.read()
            return resp.status, {k.lower(): v for k, v in resp.getheaders()}, data
        finally:
            conn.close()

    def test_background_seed_serves_concurrent_pread_head_and_range_without_r2(self) -> None:
        k1 = make_key("entry-1")
        k2 = make_key("entry-2")
        k_l2 = make_key("entry-l2")
        d1 = b"alpha-" * 100
        d2 = b"beta-" * 200
        d_l2 = b"gamma-" * 50
        self.r2.set_object("runner-sccache/seed-v1/x86_64/check.zip", build_seed_zip({k1: d1, k2: d2}))
        self.r2.set_object(f"runner-sccache/x86_64/{k_l2}", d_l2)

        srv = self.start_server(architecture="x86_64", family="check", writer=False)
        self.wait_seed_state(srv, "ready")

        errors: list[Exception] = []

        def worker(i: int) -> None:
            try:
                key, expected = (k1, d1) if i % 2 == 0 else (k2, d2)
                st, hdrs, body = self.proxy_request(
                    srv, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{key}"
                )
                assert st == 200 and body == expected and "etag" in hdrs
            except Exception as exc:
                errors.append(exc)

        threads = [threading.Thread(target=worker, args=(i,)) for i in range(12)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=5.0)
        self.assertEqual(errors, [])
        self.assertEqual(self.r2.request_count("GET", f"/{BUCKET}/runner-sccache/x86_64/"), 0)

        # HEAD served from L1 without R2 roundtrip.
        st, hdrs, body = self.proxy_request(srv, "HEAD", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k1}")
        self.assertEqual(st, 200)
        self.assertEqual(body, b"")
        self.assertEqual(hdrs.get("content-length"), str(len(d1)))
        self.assertEqual(self.r2.request_count("HEAD", f"/{BUCKET}/runner-sccache/x86_64/"), 0)

        # Range GET served from L1 (206 and 416).
        st, hdrs, body = self.proxy_request(
            srv, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k1}", headers={"Range": "bytes=0-11"}
        )
        self.assertEqual(st, 206)
        self.assertEqual(body, d1[:12])
        self.assertEqual(hdrs.get("content-range"), f"bytes 0-11/{len(d1)}")

        st, _, _ = self.proxy_request(
            srv, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k1}", headers={"Range": "bytes=99999-"}
        )
        self.assertEqual(st, 416)

        # L1 miss falls through cleanly to R2 L2.
        st, _, body = self.proxy_request(srv, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k_l2}")
        self.assertEqual(st, 200)
        self.assertEqual(body, d_l2)
        snap = srv.snapshot_stats()
        self.assertEqual(snap["seed_hits"], 13)
        self.assertEqual(snap["hits"], 1)
        self.assertEqual(snap["errors"], 0)

    def test_loading_missing_corrupt_oversized_and_error_seeds_fail_open_to_l2(self) -> None:
        k_l2 = make_key("fallback-key")
        payload = b"compiled-blob"
        self.r2.set_object(f"runner-sccache/x86_64/{k_l2}", payload)

        # 1. Still loading while request arrives -> immediate L2 hit without blocking.
        gate = threading.Event()
        seed_key = "runner-sccache/seed-v1/x86_64/check.zip"
        self.r2.set_object(seed_key, build_seed_zip({make_key("other"): b"x"}))
        self.r2.block_key_event[seed_key] = gate
        srv_loading = self.start_server(architecture="x86_64", family="check")
        try:
            st, _, body = self.proxy_request(srv_loading, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k_l2}")
            self.assertEqual((st, body), (200, payload))
            self.assertEqual(srv_loading.snapshot_stats()["seed_state"], "loading")
        finally:
            gate.set()
            self.r2.block_key_event.pop(seed_key, None)
        self.wait_seed_state(srv_loading, "ready")

        # 2. Corrupt (non-zip / deflated / bad CRC) and oversized seeds fail open.
        bad_zip_deflated = build_seed_zip({make_key("d"): b"hello" * 20}, compression=zipfile.ZIP_DEFLATED)
        good_zip = bytearray(build_seed_zip({make_key("c"): b"hello-crc"}))
        # Flip one payload byte to corrupt CRC32.
        idx = good_zip.index(b"hello-crc")
        good_zip[idx] ^= 0xFF
        cases = [
            ("corrupt", b"not-a-zip"),
            ("corrupt", bad_zip_deflated),
            ("corrupt", bytes(good_zip)),
            ("oversized", build_seed_zip({make_key("big"): b"x" * 4096})),
        ]
        for expected_state, blob in cases:
            with self.subTest(expected_state=expected_state, size=len(blob)):
                self.r2.set_object(seed_key, blob)
                srv = self.start_server(
                    architecture="x86_64", family="check", max_archive_bytes=1024
                )
                self.wait_seed_state(srv, expected_state)
                st, _, body = self.proxy_request(srv, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k_l2}")
                self.assertEqual((st, body), (200, payload))
                self.assertEqual(srv.snapshot_stats()["circuit_open"], 0)

    def test_put_returns_200_supports_chunked_expect_100_and_412_already_cached(self) -> None:
        k1 = make_key("put-1")
        k2 = make_key("put-chunked")
        k3 = make_key("put-oversized")
        srv = self.start_server(architecture="x86_64", family="check", max_object_bytes=64)
        self.wait_seed_state(srv, "missing")

        # Normal PUT -> 200, second PUT hits R2 412 -> proxy still returns 200 and counts already_cached.
        st, hdrs, _ = self.proxy_request(
            srv, "PUT", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k1}", body=b"abc123"
        )
        self.assertEqual(st, 200)
        self.assertIn("etag", hdrs)

        st2, _, _ = self.proxy_request(
            srv, "PUT", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k1}", body=b"abc123"
        )
        self.assertEqual(st2, 200)

        # Expect: 100-continue + normal body.
        st_exp, _, _ = self.proxy_request(
            srv,
            "PUT",
            f"/{CACHE_TOKEN}/runner-sccache/x86_64/{make_key('put-expect')}",
            body=b"expect-body",
            headers={"Expect": "100-continue"},
        )
        self.assertEqual(st_exp, 200)

        # Transfer-Encoding: chunked PUT.
        conn = http.client.HTTPConnection("127.0.0.1", srv.server_address[1], timeout=5.0)
        try:
            conn.putrequest("PUT", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k2}")
            conn.putheader("Transfer-Encoding", "chunked")
            conn.endheaders()
            conn.send(b"5\r\nhello\r\n6\r\n-world\r\n0\r\n\r\n")
            resp = conn.getresponse()
            resp.read()
            self.assertEqual(resp.status, 200)
        finally:
            conn.close()
        self.assertEqual(self.r2.objects[f"runner-sccache/x86_64/{k2}"], b"hello-world")

        # Oversized PUT returns 200 (OpenDAL rejects 204) and counts skipped_oversized.
        st_ov, _, _ = self.proxy_request(
            srv, "PUT", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k3}", body=b"z" * 128
        )
        self.assertEqual(st_ov, 200)
        snap = srv.snapshot_stats()
        self.assertEqual(snap["puts"], 3)
        self.assertEqual(snap["already_cached"], 1)
        self.assertEqual(snap["skipped_oversized"], 1)

    def test_token_isolation_key_validation_and_query_rejection(self) -> None:
        k1 = make_key("valid")
        srv = self.start_server(architecture="x86_64", family="check")
        self.wait_seed_state(srv, "missing")

        # cache_token cannot call control endpoints; control_token cannot call cache endpoints.
        st, _, _ = self.proxy_request(srv, "POST", f"/_control/{CACHE_TOKEN}/shutdown")
        self.assertEqual(st, 404)
        st, _, _ = self.proxy_request(srv, "GET", f"/_control/{CACHE_TOKEN}/health")
        self.assertEqual(st, 404)
        st, _, _ = self.proxy_request(srv, "GET", f"/{CONTROL_TOKEN}/runner-sccache/x86_64/{k1}")
        self.assertEqual(st, 404)

        # Mismatched shard prefix, traversal, wrong arch, and query parameters rejected.
        bad_paths = [
            f"/{CACHE_TOKEN}/runner-sccache/x86_64/0/0/0/{'f' * 64}",
            f"/{CACHE_TOKEN}/runner-sccache/arm64/{k1}",
            f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k1}?uploads",
            f"/{CACHE_TOKEN}/runner-sccache/x86_64/.sccache_check",
            f"/{CACHE_TOKEN}/../etc/passwd",
        ]
        for bad in bad_paths:
            with self.subTest(bad=bad):
                st, _, _ = self.proxy_request(srv, "GET", bad)
                self.assertEqual(st, 404)
                st_put, _, _ = self.proxy_request(srv, "PUT", bad, body=b"x")
                self.assertEqual(st_put, 404)

    def test_auth_403_trips_circuit_immediately_while_l1_seed_still_serves(self) -> None:
        k_seed = make_key("in-seed")
        k_r2 = make_key("r2-auth-fail")
        k_r2_second = make_key("r2-short-circuited")
        self.r2.set_object("runner-sccache/seed-v1/x86_64/check.zip", build_seed_zip({k_seed: b"local"}))
        self.r2.forced_status[("GET", f"runner-sccache/x86_64/{k_r2}")] = [403]

        srv = self.start_server(architecture="x86_64", family="check")
        self.wait_seed_state(srv, "ready")

        st, _, _ = self.proxy_request(srv, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k_r2}")
        self.assertEqual(st, 404)
        self.assertTrue(srv.is_circuit_open())

        # Subsequent R2 miss is short-circuited without hitting R2.
        st2, _, _ = self.proxy_request(srv, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k_r2_second}")
        self.assertEqual(st2, 404)
        self.assertEqual(self.r2.request_count("GET", f"/{BUCKET}/runner-sccache/x86_64/{k_r2_second}"), 0)

        # L1 seed continues serving even with L2 circuit open.
        st3, _, body3 = self.proxy_request(srv, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{k_seed}")
        self.assertEqual((st3, body3), (200, b"local"))
        snap = srv.snapshot_stats()
        self.assertEqual(snap["auth_errors"], 1)
        self.assertEqual(snap["circuit_open"], 1)
        self.assertEqual(snap["short_circuited"], 1)
        self.assertEqual(snap["seed_hits"], 1)

    def test_writer_lifecycle_bootstrap_skip_fresh_drift_age_size_cap_and_job_status(self) -> None:
        seed_key = "runner-sccache/seed-v1/macos-arm64/desktop.zip"
        k_small = make_key("small")
        k_med = make_key("med")
        k_big_skip = make_key("too-big-entry")
        k_new_1 = make_key("new-1")
        k_new_2 = make_key("new-2")
        self.r2.set_object(f"runner-sccache/macos-arm64/{k_small}", b"a" * 100)
        self.r2.set_object(f"runner-sccache/macos-arm64/{k_med}", b"b" * 300)
        self.r2.set_object(f"runner-sccache/macos-arm64/{k_big_skip}", b"c" * 2000)

        # 1. Failed job on main must NEVER publish.
        srv_fail = self.start_server(
            architecture="macos-arm64", family="desktop", writer=True, max_entry_bytes=512
        )
        self.wait_seed_state(srv_fail, "missing")
        self.proxy_request(srv_fail, "GET", f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{k_small}")
        st, _, raw = self.proxy_request(srv_fail, "POST", f"/_control/{CONTROL_TOKEN}/shutdown")
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["seed_refresh"], "skipped_job_failed")
        self.assertNotIn(seed_key, self.r2.objects)

        # 2. Successful writer on main publishes smallest-first and excludes >max_entry_bytes.
        srv_boot = self.start_server(
            architecture="macos-arm64",
            family="desktop",
            writer=True,
            max_entry_bytes=512,
            max_archive_bytes=2048,
        )
        self.wait_seed_state(srv_boot, "missing")
        for key in (k_small, k_med, k_big_skip):
            st, _, _ = self.proxy_request(srv_boot, "GET", f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{key}")
            self.assertEqual(st, 200)
        # Also test that partial 206 read is NOT staged into seed.
        k_partial = make_key("partial")
        self.r2.set_object(f"runner-sccache/macos-arm64/{k_partial}", b"p" * 100)
        st, _, _ = self.proxy_request(
            srv_boot,
            "GET",
            f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{k_partial}",
            headers={"Range": "bytes=0-9"},
        )
        self.assertEqual(st, 206)

        st, _, raw = self.proxy_request(
            srv_boot, "POST", f"/_control/{CONTROL_TOKEN}/shutdown?publish_seed=1"
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["seed_refresh"], "published")
        with zipfile.ZipFile(io.BytesIO(self.r2.objects[seed_key]), "r") as zf:
            self.assertEqual(zf.namelist(), [k_small, k_med])
            self.assertEqual(zf.read(k_small), b"a" * 100)
            self.assertEqual(zf.read(k_med), b"b" * 300)

        # 3. Subsequent main run with 100% coverage & fresh timestamp skips refresh.
        srv_fresh = self.start_server(
            architecture="macos-arm64", family="desktop", writer=True, max_entry_bytes=512
        )
        self.wait_seed_state(srv_fresh, "ready")
        self.proxy_request(srv_fresh, "GET", f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{k_small}")
        self.proxy_request(srv_fresh, "GET", f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{k_med}")
        puts_before = self.r2.request_count("PUT", f"/{BUCKET}/{seed_key}")
        st, _, raw = self.proxy_request(
            srv_fresh, "POST", f"/_control/{CONTROL_TOKEN}/shutdown?publish_seed=1"
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["seed_refresh"], "skipped_fresh")
        self.assertEqual(self.r2.request_count("PUT", f"/{BUCKET}/{seed_key}"), puts_before)

        # 4. Drift (<80% coverage) merges retained + staged entries and drops unaccessed k_med.
        self.r2.set_object(f"runner-sccache/macos-arm64/{k_new_1}", b"n1" * 40)
        srv_drift = self.start_server(
            architecture="macos-arm64", family="desktop", writer=True, max_entry_bytes=512
        )
        self.wait_seed_state(srv_drift, "ready")
        self.proxy_request(srv_drift, "GET", f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{k_small}")
        self.proxy_request(srv_drift, "GET", f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{k_new_1}")
        self.proxy_request(
            srv_drift, "PUT", f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{k_new_2}", body=b"n2" * 40
        )
        st, _, raw = self.proxy_request(
            srv_drift, "POST", f"/_control/{CONTROL_TOKEN}/shutdown?publish_seed=1"
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["seed_refresh"], "published")
        with zipfile.ZipFile(io.BytesIO(self.r2.objects[seed_key]), "r") as zf:
            self.assertEqual(set(zf.namelist()), {k_small, k_new_1, k_new_2})
            self.assertNotIn(k_med, zf.namelist())

        # 5. Age >= 7 days forces refresh even at 100% coverage.
        future_now = lambda: datetime.now(timezone.utc) + timedelta(days=8)
        srv_aged = self.start_server(
            architecture="macos-arm64",
            family="desktop",
            writer=True,
            max_entry_bytes=512,
            now_fn=future_now,
        )
        self.wait_seed_state(srv_aged, "ready")
        self.proxy_request(srv_aged, "GET", f"/{CACHE_TOKEN}/runner-sccache/macos-arm64/{k_small}")
        st, _, raw = self.proxy_request(
            srv_aged, "POST", f"/_control/{CONTROL_TOKEN}/shutdown?publish_seed=1"
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["seed_refresh"], "published")

    def test_capacity_capped_seed_skips_noop_reupload_and_refreshes_on_packable_drift(self) -> None:
        seed_key = "runner-sccache/seed-v1/x86_64/check.zip"
        # Smallest two entries (100 B each) fit in max_archive_bytes=1200; the two 400 B entries do not.
        small_keys = [make_key("cap-small-1"), make_key("cap-small-2")]
        overflow_keys = [make_key("cap-overflow-1"), make_key("cap-overflow-2")]
        for key in small_keys:
            self.r2.set_object(f"runner-sccache/x86_64/{key}", b"s" * 100)
        for key in overflow_keys:
            self.r2.set_object(f"runner-sccache/x86_64/{key}", b"o" * 400)

        # 1. Bootstrap publishes only the two smallest entries under the 1200 B archive budget.
        srv_boot = self.start_server(
            architecture="x86_64",
            family="check",
            writer=True,
            max_entry_bytes=512,
            max_archive_bytes=1200,
        )
        self.wait_seed_state(srv_boot, "missing")
        for key in small_keys + overflow_keys:
            st, _, _ = self.proxy_request(srv_boot, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{key}")
            self.assertEqual(st, 200)
        st, _, raw = self.proxy_request(
            srv_boot, "POST", f"/_control/{CONTROL_TOKEN}/shutdown?publish_seed=1"
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["seed_refresh"], "published")
        with zipfile.ZipFile(io.BytesIO(self.r2.objects[seed_key]), "r") as zf:
            self.assertEqual(set(zf.namelist()), set(small_keys))

        # 2. Re-running with the exact same working set (2/4 raw observed, 2/2 packable) must skip refresh.
        srv_same = self.start_server(
            architecture="x86_64",
            family="check",
            writer=True,
            max_entry_bytes=512,
            max_archive_bytes=1200,
        )
        self.wait_seed_state(srv_same, "ready")
        for key in small_keys + overflow_keys:
            st, _, _ = self.proxy_request(srv_same, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{key}")
            self.assertEqual(st, 200)
        puts_before = self.r2.request_count("PUT", f"/{BUCKET}/{seed_key}")
        st, _, raw = self.proxy_request(
            srv_same, "POST", f"/_control/{CONTROL_TOKEN}/shutdown?publish_seed=1"
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["seed_refresh"], "skipped_fresh")
        self.assertEqual(self.r2.request_count("PUT", f"/{BUCKET}/{seed_key}"), puts_before)

        # 3. A new smaller entry displacing one of the two packable slots drops packable coverage to 50% -> refresh.
        k_tiny_new = make_key("cap-tiny-new")
        self.r2.set_object(f"runner-sccache/x86_64/{k_tiny_new}", b"t" * 50)
        srv_displaced = self.start_server(
            architecture="x86_64",
            family="check",
            writer=True,
            max_entry_bytes=512,
            max_archive_bytes=1200,
        )
        self.wait_seed_state(srv_displaced, "ready")
        for key in [k_tiny_new, small_keys[0], overflow_keys[0]]:
            st, _, _ = self.proxy_request(
                srv_displaced, "GET", f"/{CACHE_TOKEN}/runner-sccache/x86_64/{key}"
            )
            self.assertEqual(st, 200)
        st, _, raw = self.proxy_request(
            srv_displaced, "POST", f"/_control/{CONTROL_TOKEN}/shutdown?publish_seed=1"
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["seed_refresh"], "published")
        with zipfile.ZipFile(io.BytesIO(self.r2.objects[seed_key]), "r") as zf:
            self.assertEqual(set(zf.namelist()), {k_tiny_new, small_keys[0]})

    def test_is_seed_writer_authorization_matrix(self) -> None:
        base_env = {
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_REF": "refs/heads/main",
            "GITHUB_REPOSITORY": "okou-ai/okou",
            "GITHUB_WORKFLOW_REF": "okou-ai/okou/.github/workflows/crates.yml@refs/heads/main",
            "GITHUB_JOB": "guest-rpc-firecracker-build",
        }
        self.assertTrue(MOD.is_seed_writer("x86_64", "musl-release", env=base_env))
        self.assertTrue(MOD.is_seed_writer("arm64", "musl-release", env=base_env))
        # Non-writer jobs, PRs, merge_group, wrong branch, wrong workflow all denied.
        self.assertFalse(MOD.is_seed_writer("x86_64", "musl-release", env={**base_env, "GITHUB_JOB": "nbd-cow-test"}))
        self.assertFalse(MOD.is_seed_writer("x86_64", "musl-release", env={**base_env, "GITHUB_EVENT_NAME": "pull_request"}))
        self.assertFalse(MOD.is_seed_writer("x86_64", "musl-release", env={**base_env, "GITHUB_EVENT_NAME": "merge_group"}))
        self.assertFalse(MOD.is_seed_writer("x86_64", "musl-release", env={**base_env, "GITHUB_REF": "refs/heads/other"}))
        self.assertFalse(
            MOD.is_seed_writer(
                "x86_64",
                "musl-release",
                env={**base_env, "GITHUB_WORKFLOW_REF": "okou-ai/okou/.github/workflows/runner-image.yml@refs/heads/main"},
            )
        )
        desktop_env = {
            **base_env,
            "GITHUB_WORKFLOW_REF": "okou-ai/okou/.github/workflows/desktop.yml@refs/heads/main",
            "GITHUB_JOB": "package-macos",
        }
        self.assertTrue(MOD.is_seed_writer("macos-arm64", "desktop", env=desktop_env))
        self.assertFalse(MOD.is_seed_writer("macos-arm64", "desktop", env={**desktop_env, "GITHUB_JOB": "deploy-desktop"}))

    def test_cli_start_stop_permissions_masking_and_summary(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            control = root / "r2-sccache-proxy.json"
            summary = root / "step-summary.md"
            summary.write_text("", encoding="utf-8")

            # Stop with missing control file is a clean no-op.
            noop = subprocess.run(
                [sys.executable, "-I", "-W", "error", str(SCRIPT), "stop", "--control-file", str(control)],
                text=True,
                capture_output=True,
                check=True,
            )
            self.assertEqual(noop.stdout, "")

            env = {
                "PATH": os.environ.get("PATH", ""),
                "AWS_ACCESS_KEY_ID": ACCESS_KEY,
                "AWS_SECRET_ACCESS_KEY": SECRET_KEY,
                "R2_ACCOUNT_ID": ACCOUNT,
                "SCCACHE_BUCKET": BUCKET,
                "SCCACHE_ARCHITECTURE": "x86_64",
                "SCCACHE_SEED_FAMILY": "check",
                "GH_TOKEN": "ghs_should_not_leak_to_daemon",
            }
            start_res = subprocess.run(
                [sys.executable, "-I", "-W", "error", str(SCRIPT), "start", "--control-file", str(control)],
                env=env,
                text=True,
                capture_output=True,
                check=True,
            )
            try:
                self.assertNotIn(ACCESS_KEY, start_res.stdout + start_res.stderr)
                self.assertNotIn(SECRET_KEY, start_res.stdout + start_res.stderr)
                self.assertEqual(stat.S_IMODE(control.stat().st_mode), 0o600)
                info = json.loads(control.read_text(encoding="utf-8"))
                self.assertIn(f"::add-mask::{info['cache_token']}", start_res.stdout)
                self.assertIn(f"::add-mask::{info['control_token']}", start_res.stdout)

                # Verify GH_TOKEN was stripped from the detached daemon's environment on Linux.
                proc_env = Path(f"/proc/{info['pid']}/environ")
                if proc_env.is_file():
                    self.assertNotIn(b"GH_TOKEN=", proc_env.read_bytes())
            finally:
                stop_res = subprocess.run(
                    [sys.executable, "-I", "-W", "error", str(SCRIPT), "stop", "--control-file", str(control)],
                    env={"PATH": os.environ.get("PATH", ""), "GITHUB_STEP_SUMMARY": str(summary)},
                    text=True,
                    capture_output=True,
                    check=True,
                )
            self.assertFalse(control.exists())
            self.assertIn("R2 sccache L1 seed proxy:", stop_res.stdout)
            self.assertIn("seed_hits=0", stop_res.stdout)
            self.assertIn("R2 sccache L1 seed proxy:", summary.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
