#!/usr/bin/env python3
"""Offline unit and integration tests for .github/scripts/r2_cache_core.py."""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from email.utils import format_datetime
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import zipfile

CORE_PATH = Path(__file__).resolve().parents[1] / "r2_cache_core.py"
SPEC = importlib.util.spec_from_file_location("r2_cache_core", CORE_PATH)
assert SPEC and SPEC.loader
CORE = importlib.util.module_from_spec(SPEC)
sys.modules["r2_cache_core"] = CORE
SPEC.loader.exec_module(CORE)

BUCKET = "vm0-s3-user-storages-dev"
ACCOUNT = "0123456789abcdef0123456789abcdef"
ACCESS_KEY = "test-access-key-id"
SECRET_KEY = "test-secret-access-key"
HEX_KEY_RE = re.compile(r"[a-f0-9]{32}")


def make_zip(entries: dict[str, bytes], *, compression: int = zipfile.ZIP_STORED) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, mode="w", compression=compression) as zf:
        for name, data in entries.items():
            info = zipfile.ZipInfo(filename=name, date_time=CORE.ZIP_FIXED_DATE_TIME)
            info.compress_type = compression
            zf.writestr(info, data, compress_type=compression)
    return buf.getvalue()


class FakeR2(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.objects: dict[str, bytes] = {}
        self.last_modified: dict[str, datetime] = {}
        self.forced_status: dict[tuple[str, str], list[int]] = {}
        self.puts: list[str] = []
        super().__init__(("127.0.0.1", 0), FakeR2Handler)

    def handle_error(self, request: object, client_address: object) -> None:
        exc = sys.exc_info()[1]
        if isinstance(exc, (BrokenPipeError, ConnectionResetError)):
            return
        super().handle_error(request, client_address)


class FakeR2Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server: FakeR2  # type: ignore[assignment]

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _key(self) -> str | None:
        prefix = f"/{BUCKET}/"
        return self.path[len(prefix) :] if self.path.startswith(prefix) else None

    def _send(self, status: int, body: bytes = b"", headers: dict[str, str] | None = None, head: bool = False) -> None:
        self.send_response(status)
        if headers:
            for k, v in headers.items():
                self.send_header(k, v)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if not head and body:
            self.wfile.write(body)
        self.wfile.flush()

    def do_HEAD(self) -> None:  # noqa: N802
        key = self._key()
        if key is None:
            self._send(404, head=True)
            return
        with self.server.lock:
            data = self.server.objects.get(key)
        if data is None:
            self._send(404, head=True)
            return
        self._send(200, data, headers={"ETag": '"test-etag"'}, head=True)

    def do_GET(self) -> None:  # noqa: N802
        key = self._key()
        if key is None:
            self._send(404)
            return
        with self.server.lock:
            forced = self.server.forced_status.get(("GET", key))
            if forced:
                self._send(forced.pop(0))
                return
            data = self.server.objects.get(key)
            lm = self.server.last_modified.get(key)
        if data is None:
            self._send(404)
            return
        hdrs: dict[str, str] = {}
        if lm is not None:
            hdrs["Last-Modified"] = format_datetime(lm, usegmt=True)
        range_hdr = self.headers.get("Range")
        if range_hdr == "bytes=0-3":
            hdrs["Content-Range"] = f"bytes 0-3/{len(data)}"
            self._send(206, data[:4], headers=hdrs)
            return
        self._send(200, data, headers=hdrs)

    def do_PUT(self) -> None:  # noqa: N802
        key = self._key()
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length) if length > 0 else b""
        if key is None:
            self._send(404)
            return
        with self.server.lock:
            forced = self.server.forced_status.get(("PUT", key))
            if forced:
                self._send(forced.pop(0))
                return
            if self.headers.get("If-None-Match") == "*" and key in self.server.objects:
                self._send(412)
                return
            self.server.objects[key] = body
            self.server.last_modified[key] = datetime.now(timezone.utc)
            self.server.puts.append(key)
        self._send(200)


class R2CacheCoreTest(unittest.TestCase):
    def setUp(self) -> None:
        self.r2 = FakeR2()
        self.r2_thread = threading.Thread(target=self.r2.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True)
        self.r2_thread.start()
        self.endpoint = f"http://127.0.0.1:{self.r2.server_address[1]}"

    def tearDown(self) -> None:
        self.r2.shutdown()
        self.r2_thread.join(timeout=2.0)
        self.r2.server_close()

    def test_open_http_connection_requires_ssl_context_for_https(self) -> None:
        with self.assertRaises(ValueError):
            CORE.open_http_connection("https", "example.com", 443, timeout=1.0, ssl_context=None)

    def test_validate_r2_config_enforces_optional_dev_bucket(self) -> None:
        CORE.validate_r2_config("okou-cache-prod", ACCOUNT, ACCESS_KEY, SECRET_KEY)
        with self.assertRaises(ValueError):
            CORE.validate_r2_config("okou-cache-prod", ACCOUNT, ACCESS_KEY, SECRET_KEY, require_dev_bucket=True)
        CORE.validate_r2_config(BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY, require_dev_bucket=True)

    def test_r2_client_retries_503_and_supports_head_range_and_if_none_match(self) -> None:
        self.r2.objects["k/obj"] = b"0123456789"
        self.r2.forced_status[("GET", "k/obj")] = [503]
        client = CORE.R2Client(BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY, endpoint_url=self.endpoint)
        try:
            st, _, body = client.get_object("k/obj", max_bytes=1024)
            self.assertEqual((st, body), (200, b"0123456789"))
            st_r, hdrs_r, body_r = client.get_object("k/obj", max_bytes=1024, range_header="bytes=0-3")
            self.assertEqual((st_r, body_r), (206, b"0123"))
            self.assertEqual(hdrs_r.get("content-range"), "bytes 0-3/10")
            st_h, hdrs_h = client.head_object("k/obj")
            self.assertEqual(st_h, 200)
            self.assertEqual(hdrs_h.get("content-length"), "10")
            self.assertEqual(client.put_object("k/obj", b"dup", if_none_match=True), 412)
            self.assertEqual(client.put_object("k/obj", b"new", if_none_match=False), 200)
            self.assertEqual(self.r2.objects["k/obj"], b"new")
        finally:
            client.close()

    def test_seed_store_capacity_bounded_coverage_and_atomic_control_file(self) -> None:
        seed_key = "seed-v1/family.zip"
        k1, k2, k3, k4 = [f"{i:032x}" for i in range(1, 5)]
        client = CORE.R2Client(BUCKET, ACCOUNT, ACCESS_KEY, SECRET_KEY, endpoint_url=self.endpoint)
        try:
            # Bootstrap: 2 small (100B) fit inside 1000B archive cap; 2 large (400B) overflow.
            store1 = CORE.HotEntrySeedStore(
                client,
                seed_key=seed_key,
                writer=True,
                key_validator=lambda k: bool(HEX_KEY_RE.fullmatch(k)),
                max_entry_bytes=512,
                max_archive_bytes=1000,
            )
            store1.start()
            deadline = time.monotonic() + 3.0
            while store1.snapshot_stats()["seed_state"] == "loading" and time.monotonic() < deadline:
                time.sleep(0.02)
            self.assertEqual(store1.snapshot_stats()["seed_state"], "missing")
            for k, b in ((k1, b"a" * 100), (k2, b"b" * 100), (k3, b"c" * 400), (k4, b"d" * 400)):
                store1.record_candidate(k, b)
            store1.finalize(publish_seed=True, circuit_open=False)
            snap1 = store1.snapshot_stats()
            self.assertEqual(snap1["seed_refresh"], "published")
            self.assertEqual(snap1["seed_refresh_entries"], 2)
            store1.close()

            # Re-run with identical 4 entries: 2/2 packable covered -> must skip refresh (no redundant upload).
            puts_before = len(self.r2.puts)
            store2 = CORE.HotEntrySeedStore(
                client,
                seed_key=seed_key,
                writer=True,
                key_validator=lambda k: bool(HEX_KEY_RE.fullmatch(k)),
                max_entry_bytes=512,
                max_archive_bytes=1000,
            )
            store2.start()
            deadline = time.monotonic() + 3.0
            while store2.snapshot_stats()["seed_state"] == "loading" and time.monotonic() < deadline:
                time.sleep(0.02)
            self.assertEqual(store2.snapshot_stats()["seed_state"], "ready")
            self.assertEqual(store2.read(k1), b"a" * 100)
            self.assertEqual(store2.read(k2), b"b" * 100)
            store2.record_candidate(k3, b"c" * 400)
            store2.record_candidate(k4, b"d" * 400)
            store2.finalize(publish_seed=True, circuit_open=False)
            self.assertEqual(store2.snapshot_stats()["seed_refresh"], "skipped_fresh")
            self.assertEqual(len(self.r2.puts), puts_before)
            store2.close()
        finally:
            client.close()

        with tempfile.TemporaryDirectory() as tmp:
            ctrl = Path(tmp) / "ctrl.json"
            CORE.write_control_file_atomic(ctrl, {"pid": os.getpid(), "port": 1234})
            self.assertEqual(stat.S_IMODE(ctrl.stat().st_mode), 0o600)

    def test_detached_android_helper_loads_sibling_core_under_isolated_mode(self) -> None:
        repo_root = CORE_PATH.parents[2]
        android_helper = repo_root / "android/scripts/r2-ci-cache.py"
        with tempfile.TemporaryDirectory() as tmp:
            detached = Path(tmp)
            copied_helper = detached / "r2-ci-cache.py"
            shutil.copy2(android_helper, copied_helper)

            # Without sibling r2_cache_core.py, detached helper must fail closed rather than touching cwd.
            missing = subprocess.run(
                [sys.executable, "-I", "-W", "error", str(copied_helper), "stop-gradle-proxy", "--control-file", str(detached / "none.json")],
                cwd=str(repo_root),
                text=True,
                capture_output=True,
            )
            self.assertNotEqual(missing.returncode, 0)
            self.assertIn("missing sibling r2_cache_core.py", missing.stderr)

            # With sibling r2_cache_core.py fetched beside it (android-capture.yml mode), it runs cleanly.
            shutil.copy2(CORE_PATH, detached / "r2_cache_core.py")
            ok = subprocess.run(
                [sys.executable, "-I", "-W", "error", str(copied_helper), "stop-gradle-proxy", "--control-file", str(detached / "none.json")],
                cwd=str(detached),
                text=True,
                capture_output=True,
                check=True,
            )
            self.assertEqual(ok.stdout, "")


if __name__ == "__main__":
    unittest.main()
