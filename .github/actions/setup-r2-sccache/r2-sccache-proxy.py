#!/usr/bin/env python3
"""Loopback S3 proxy with background-loaded ZIP_STORED L1 hot-entry seeds for R2 sccache.

Thin S3 protocol adapter over `.github/scripts/r2_cache_core.py`:
- Pure Python 3 standard library (`python3 -I` safe, Linux & macOS).
- `start`: validates R2/architecture/family config, spawns a detached loopback HTTP/1.1
  proxy holding R2 credentials in memory only (with `GH_TOKEN`/`GITHUB_TOKEN` stripped),
  waits for `/_control/<control_token>/health`, masks the separated `cache_token` and
  `control_token`, and writes a `0o600` control file.
- `serve`: downloads `runner-sccache/seed-v1/<arch>/<family>.zip` in a background daemon
  thread (+0s startup critical path), serves matching small keys lock-free via `os.pread`
  (supporting `HEAD` and `Range 206/416`), and returns OpenDAL-compatible `200 OK` on `PUT`.
- `stop`: invoked by `.github/scripts/report-sccache-stats.sh` (without R2 credentials) to
  trigger gated `main`-only single-writer seed refresh when `JOB_STATUS == "success"`,
  print proxy/seed metrics, emit warnings on upstream auth/circuit errors, and shut down.
"""

from __future__ import annotations

import argparse
from collections.abc import Callable
import contextlib
from datetime import datetime, timedelta
import hashlib
import hmac
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
import os
from pathlib import Path
import re
import secrets
import sys
import tempfile
import threading
from urllib.parse import urlsplit


def _load_r2_cache_core():
    core_path = Path(__file__).resolve().parents[2] / "scripts/r2_cache_core.py"
    if not core_path.is_file():
        raise RuntimeError(f"missing shared R2 cache core: {core_path}")
    spec = importlib.util.spec_from_file_location("r2_cache_core", core_path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"unable to load shared R2 cache core: {core_path}")
    mod = importlib.util.module_from_spec(spec)
    sys.modules["r2_cache_core"] = mod
    spec.loader.exec_module(mod)
    return mod


_CORE = _load_r2_cache_core()

EMPTY_SHA256 = _CORE.EMPTY_SHA256
ACCOUNT_PATTERN = _CORE.ACCOUNT_PATTERN
BUCKET_PATTERN = _CORE.BUCKET_PATTERN
TOKEN_PATTERN = _CORE.TOKEN_PATTERN
FAMILY_PATTERN = re.compile(r"[a-z0-9][a-z0-9-]{0,63}")
SCCACHE_KEY_PATTERN = re.compile(r"([a-f0-9])/([a-f0-9])/([a-f0-9])/([a-f0-9]{32,128})")
RANGE_PATTERN = re.compile(r"bytes=(\d*)-(\d*)")

VALID_ARCHITECTURES = frozenset({"arm64", "x86_64", "macos-arm64"})
SCCACHE_PREFIX_ROOT = "runner-sccache"
SCCACHE_SEED_PREFIX = f"{SCCACHE_PREFIX_ROOT}/seed-v1"

# Single authorized `push` to `refs/heads/main` writer `(workflow_relpath, job_id)` per
# `(architecture, seed_family)`. All other jobs/events are strictly read-only seed consumers.
SEED_WRITERS: dict[tuple[str, str], tuple[str, str]] = {
    ("x86_64", "check"): (".github/workflows/crates.yml", "check"),
    ("x86_64", "check-docs"): (".github/workflows/crates.yml", "check-docs"),
    ("x86_64", "tunnel-wasm"): (".github/workflows/crates.yml", "check-tunnel-wasm"),
    ("x86_64", "guest-production"): (".github/workflows/crates.yml", "check-guest-production"),
    ("x86_64", "coverage"): (".github/workflows/crates.yml", "coverage"),
    ("x86_64", "guest-home-cleanup"): (".github/workflows/crates.yml", "guest-home-cleanup-test"),
    ("x86_64", "musl-local"): (".github/workflows/crates.yml", "runner-rootfs-process-test"),
    ("arm64", "musl-local"): (".github/workflows/crates.yml", "runner-rootfs-process-test"),
    ("x86_64", "musl-release"): (".github/workflows/crates.yml", "guest-rpc-firecracker-build"),
    ("arm64", "musl-release"): (".github/workflows/crates.yml", "guest-rpc-firecracker-build"),
    ("macos-arm64", "desktop"): (".github/workflows/desktop.yml", "package-macos"),
}
VALID_SEED_FAMILIES = frozenset(family for _, family in SEED_WRITERS)

MAX_OBJECT_BYTES = 256 * 1024 * 1024
MAX_DRAIN_BYTES = MAX_OBJECT_BYTES + 16 * 1024 * 1024
MAX_SEED_ENTRY_BYTES = 512 * 1024
MAX_SEED_ARCHIVE_BYTES = 64 * 1024 * 1024
SEED_REFRESH_MIN_COVERAGE = _CORE.SEED_REFRESH_MIN_COVERAGE
MAX_SEED_AGE = _CORE.MAX_SEED_AGE

HTTP_TIMEOUT_SECONDS = _CORE.HTTP_TIMEOUT_SECONDS
SHUTDOWN_TIMEOUT_SECONDS = _CORE.SHUTDOWN_TIMEOUT_SECONDS
SHUTDOWN_PUBLISH_TIMEOUT_SECONDS = _CORE.SHUTDOWN_PUBLISH_TIMEOUT_SECONDS
CIRCUIT_BREAKER_THRESHOLD = _CORE.CIRCUIT_BREAKER_THRESHOLD
AUTH_ERROR_STATUSES = _CORE.AUTH_ERROR_STATUSES

sigv4_sign = _CORE.sigv4_sign


def validate_r2_config(bucket: str, account: str, access_key: str, secret_key: str) -> None:
    _CORE.validate_r2_config(
        bucket,
        account,
        access_key,
        secret_key,
        require_dev_bucket=False,
        label="R2 sccache proxy",
    )


class R2Client(_CORE.R2Client):
    """sccache R2 client delegating transport to shared r2_cache_core.R2Client."""

    def __init__(
        self,
        bucket: str,
        account: str,
        access_key: str,
        secret_key: str,
        *,
        endpoint_url: str | None = None,
        timeout: float = HTTP_TIMEOUT_SECONDS,
    ) -> None:
        super().__init__(
            bucket,
            account,
            access_key,
            secret_key,
            endpoint_url=endpoint_url,
            timeout=timeout,
            require_dev_bucket=False,
            label="R2 sccache proxy",
        )


def validate_architecture(architecture: str) -> str:
    if architecture not in VALID_ARCHITECTURES:
        raise ValueError(f"unsupported sccache architecture: {architecture}")
    return architecture


def validate_seed_family(family: str) -> str:
    if not FAMILY_PATTERN.fullmatch(family) or family not in VALID_SEED_FAMILIES:
        raise ValueError(f"unsupported sccache seed family: {family}")
    return family


def validate_architecture_family(architecture: str, family: str) -> tuple[str, str]:
    arch = validate_architecture(architecture)
    fam = validate_seed_family(family)
    if (arch, fam) not in SEED_WRITERS:
        raise ValueError(f"unsupported sccache seed pair: {arch}/{fam}")
    return arch, fam


def is_valid_sccache_key(rel_key: str) -> bool:
    match = SCCACHE_KEY_PATTERN.fullmatch(rel_key)
    if not match:
        return False
    p0, p1, p2, digest = match.groups()
    return digest.startswith(f"{p0}{p1}{p2}")


def is_seed_writer(
    architecture: str,
    family: str,
    *,
    env: dict[str, str] | os._Environ[str] | None = None,
) -> bool:
    source = os.environ if env is None else env
    if (
        source.get("GITHUB_EVENT_NAME") != "push"
        or source.get("GITHUB_REF") != "refs/heads/main"
    ):
        return False
    expected = SEED_WRITERS.get((architecture, family))
    if expected is None:
        return False
    expected_workflow, expected_job = expected
    if source.get("GITHUB_JOB", "").strip() != expected_job:
        return False
    repo = source.get("GITHUB_REPOSITORY", "").strip()
    workflow_ref = source.get("GITHUB_WORKFLOW_REF", "").strip()
    return bool(repo) and workflow_ref.startswith(f"{repo}/{expected_workflow}@")


def _parse_single_range(header: str, total_size: int) -> tuple[int, int] | None:
    """Parse a single HTTP byte range; returns `(start, end)` inclusive or `None` if invalid."""
    match = RANGE_PATTERN.fullmatch(header.strip())
    if not match or total_size <= 0:
        return None
    start_s, end_s = match.groups()
    if not start_s and not end_s:
        return None
    if not start_s:
        suffix = int(end_s)
        if suffix <= 0:
            return None
        start = max(0, total_size - suffix)
        return start, total_size - 1
    start = int(start_s)
    if start >= total_size:
        return None
    if not end_s:
        return start, total_size - 1
    end = min(int(end_s), total_size - 1)
    if end < start:
        return None
    return start, end


class SccacheSeedStore(_CORE.HotEntrySeedStore):
    """Fail-open background-loaded ZIP_STORED L1 hot-entry seed for sccache."""

    def __init__(
        self,
        client: R2Client,
        *,
        architecture: str,
        family: str,
        writer: bool,
        max_entry_bytes: int = MAX_SEED_ENTRY_BYTES,
        max_archive_bytes: int = MAX_SEED_ARCHIVE_BYTES,
        min_coverage: float = SEED_REFRESH_MIN_COVERAGE,
        max_age: timedelta = MAX_SEED_AGE,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        validate_architecture_family(architecture, family)
        self.architecture = architecture
        self.family = family
        super().__init__(
            client,
            seed_key=f"{SCCACHE_SEED_PREFIX}/{architecture}/{family}.zip",
            writer=writer,
            key_validator=is_valid_sccache_key,
            max_entry_bytes=max_entry_bytes,
            max_archive_bytes=max_archive_bytes,
            min_coverage=min_coverage,
            max_age=max_age,
            now_fn=now_fn,
        )


class SccacheProxyServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        server_address: tuple[str, int],
        client: R2Client,
        *,
        cache_token: str,
        control_token: str,
        architecture: str,
        seed_family: str,
        seed_writer: bool = False,
        seed_max_entry_bytes: int = MAX_SEED_ENTRY_BYTES,
        seed_max_archive_bytes: int = MAX_SEED_ARCHIVE_BYTES,
        seed_min_coverage: float = SEED_REFRESH_MIN_COVERAGE,
        seed_max_age: timedelta = MAX_SEED_AGE,
        max_object_bytes: int = MAX_OBJECT_BYTES,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        validate_architecture_family(architecture, seed_family)
        self.r2_client = client
        self.cache_token = cache_token
        self.control_token = control_token
        self.architecture = architecture
        self.key_prefix = f"{SCCACHE_PREFIX_ROOT}/{architecture}/"
        self.max_object_bytes = max_object_bytes
        self.seed_store = SccacheSeedStore(
            client,
            architecture=architecture,
            family=seed_family,
            writer=seed_writer,
            max_entry_bytes=seed_max_entry_bytes,
            max_archive_bytes=seed_max_archive_bytes,
            min_coverage=seed_min_coverage,
            max_age=seed_max_age,
            now_fn=now_fn,
        )
        self.stats_lock = threading.Lock()
        self._consecutive_errors = 0
        self._circuit_open = False
        self.stats: dict[str, int] = {
            "hits": 0,
            "seed_hits": 0,
            "seed_bytes_read": 0,
            "misses": 0,
            "puts": 0,
            "already_cached": 0,
            "skipped_oversized": 0,
            "short_circuited": 0,
            "errors": 0,
            "auth_errors": 0,
            "bytes_read": 0,
            "bytes_written": 0,
        }
        super().__init__(server_address, SccacheProxyRequestHandler)
        self.seed_store.start()

    def bump(self, key: str, delta: int = 1) -> None:
        with self.stats_lock:
            self.stats[key] += delta

    def is_circuit_open(self) -> bool:
        with self.stats_lock:
            return self._circuit_open

    def record_upstream_success(self) -> None:
        with self.stats_lock:
            self._consecutive_errors = 0

    def record_upstream_error(self, *, auth: bool = False) -> None:
        with self.stats_lock:
            self.stats["errors"] += 1
            if auth:
                self.stats["auth_errors"] += 1
            self._consecutive_errors += 1
            if auth or self._consecutive_errors >= CIRCUIT_BREAKER_THRESHOLD:
                self._circuit_open = True

    def snapshot_stats(self) -> dict[str, int | str]:
        with self.stats_lock:
            snap: dict[str, int | str] = dict(self.stats)
            snap["circuit_open"] = 1 if self._circuit_open else 0
        snap.update(self.seed_store.snapshot_stats())
        return snap

    def finalize_seed(self, *, publish_seed: bool) -> None:
        self.seed_store.finalize(publish_seed=publish_seed, circuit_open=self.is_circuit_open())

    def server_close(self) -> None:
        try:
            super().server_close()
        finally:
            self.seed_store.close()
            self.r2_client.close()

    def handle_error(self, request: object, client_address: object) -> None:
        exc = sys.exc_info()[1]
        if isinstance(exc, (BrokenPipeError, ConnectionResetError)):
            return
        super().handle_error(request, client_address)


class SccacheProxyRequestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server: SccacheProxyServer  # type: ignore[assignment]

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _send(
        self,
        status: int,
        body: bytes = b"",
        *,
        content_type: str | None = None,
        close: bool = False,
        extra_headers: dict[str, str] | None = None,
        head_only: bool = False,
        content_length: int | None = None,
    ) -> None:
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        if extra_headers:
            for name, value in extra_headers.items():
                self.send_header(name, value)
        length = content_length if content_length is not None else len(body)
        self.send_header("Content-Length", str(length))
        if close:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        if not head_only and body:
            self.wfile.write(body)
        self.wfile.flush()

    def _parse_route(self) -> tuple[str | None, str | None, str]:
        parsed = urlsplit(self.path)
        if not parsed.path.startswith("/"):
            return None, None, parsed.query
        raw_path = parsed.path[1:]
        parts = raw_path.split("/")
        if len(parts) == 3 and parts[0] == "_control":
            if hmac.compare_digest(parts[1], self.server.control_token):
                return "control", parts[2], parsed.query
            return None, None, parsed.query
        if len(parts) >= 2 and hmac.compare_digest(parts[0], self.server.cache_token):
            if parsed.query:
                return None, None, parsed.query
            object_key = "/".join(parts[1:])
            if not object_key.startswith(self.server.key_prefix):
                return None, None, parsed.query
            rel_key = object_key[len(self.server.key_prefix) :]
            if is_valid_sccache_key(rel_key):
                return "cache", rel_key, parsed.query
        return None, None, parsed.query

    def handle_expect_100(self) -> bool:
        if self.command == "PUT":
            kind, target, _ = self._parse_route()
            if kind != "cache" or target is None:
                self._send(404, close=True)
                return False
            if self.server.is_circuit_open():
                self.server.bump("short_circuited")
                self._send(200, close=True)
                return False
            te = self.headers.get("Transfer-Encoding", "").lower()
            if "chunked" not in te:
                cl_raw = self.headers.get("Content-Length")
                if cl_raw is not None:
                    try:
                        length = int(cl_raw)
                    except ValueError:
                        self.server.bump("errors")
                        self._send(200, close=True)
                        return False
                    if length < 0:
                        self.server.bump("errors")
                        self._send(200, close=True)
                        return False
                    if length > self.server.max_object_bytes:
                        self.server.bump("skipped_oversized")
                        self._send(200, close=True)
                        return False
        return super().handle_expect_100()

    def _drain_exact(self, remaining: int) -> bool:
        while remaining > 0:
            chunk = self.rfile.read(min(remaining, 65536))
            if not chunk:
                return False
            remaining -= len(chunk)
        return True

    def _read_body(self, limit: int) -> tuple[bytes | None, bool]:
        te = self.headers.get("Transfer-Encoding", "").lower()
        if "chunked" in te:
            chunks: list[bytes] = []
            total = 0
            oversized = False
            while True:
                line = self.rfile.readline(64)
                if not line or not line.endswith(b"\r\n"):
                    return None, False
                size_text = line[:-2].split(b";", 1)[0].strip()
                try:
                    chunk_size = int(size_text, 16)
                except ValueError:
                    return None, False
                if chunk_size < 0:
                    return None, False
                if chunk_size == 0:
                    while True:
                        trailer = self.rfile.readline(1024)
                        if not trailer or not trailer.endswith(b"\r\n"):
                            return None, False
                        if trailer == b"\r\n":
                            break
                    break
                total += chunk_size
                if total > MAX_DRAIN_BYTES:
                    return None, False
                if total > limit:
                    oversized = True
                    chunks.clear()
                if oversized:
                    if not self._drain_exact(chunk_size):
                        return None, False
                else:
                    chunk = self.rfile.read(chunk_size)
                    if len(chunk) != chunk_size:
                        return None, False
                    chunks.append(chunk)
                crlf = self.rfile.read(2)
                if crlf != b"\r\n":
                    return None, False
            if oversized:
                return None, True
            return b"".join(chunks), False

        cl_raw = self.headers.get("Content-Length")
        if cl_raw is None:
            return b"", False
        try:
            length = int(cl_raw)
        except ValueError:
            return None, False
        if length < 0 or length > MAX_DRAIN_BYTES:
            return None, False
        if length > limit:
            if not self._drain_exact(length):
                return None, False
            return None, True
        data = self.rfile.read(length)
        if len(data) != length:
            return None, False
        return data, False

    def do_HEAD(self) -> None:  # noqa: N802
        kind, target, _ = self._parse_route()
        if kind != "cache" or target is None:
            self._send(404, head_only=True)
            return
        seed_stat = self.server.seed_store.stat(target)
        if seed_stat is not None:
            size, crc = seed_stat
            self._send(
                200,
                content_type="application/octet-stream",
                extra_headers={"ETag": f'"{crc:08x}"'},
                head_only=True,
                content_length=size,
            )
            return
        if self.server.is_circuit_open():
            self.server.bump("short_circuited")
            self._send(404, head_only=True)
            return
        r2_key = f"{self.server.key_prefix}{target}"
        try:
            status, resp_headers = self.server.r2_client.head_object(r2_key)
        except (http.client.HTTPException, OSError):
            self.server.record_upstream_error()
            self._send(404, head_only=True)
            return
        if status == 200:
            self.server.record_upstream_success()
            extra: dict[str, str] = {}
            if "etag" in resp_headers:
                extra["ETag"] = resp_headers["etag"]
            try:
                declared = _CORE.parse_content_length(resp_headers)
            except http.client.HTTPException:
                declared = 0
            self._send(
                200,
                content_type="application/octet-stream",
                extra_headers=extra or None,
                head_only=True,
                content_length=declared if declared is not None else 0,
            )
        elif status == 404:
            self.server.record_upstream_success()
            self._send(404, head_only=True)
        else:
            self.server.record_upstream_error(auth=status in AUTH_ERROR_STATUSES)
            self._send(404, head_only=True)

    def do_GET(self) -> None:  # noqa: N802
        kind, target, query = self._parse_route()
        if kind == "control" and target == "health" and not query:
            self._send(200, b"ok", content_type="text/plain")
            return
        if kind != "cache" or target is None:
            self._send(404)
            return

        range_hdr = self.headers.get("Range")
        seed_hit = self.server.seed_store.read_with_crc(target)
        if seed_hit is not None:
            seed_data, crc = seed_hit
            etag = f'"{crc:08x}"'
            if range_hdr:
                parsed_range = _parse_single_range(range_hdr, len(seed_data))
                if parsed_range is None:
                    self._send(
                        416,
                        extra_headers={"Content-Range": f"bytes */{len(seed_data)}"},
                    )
                    return
                start, end = parsed_range
                slice_data = seed_data[start : end + 1]
                self.server.bump("seed_hits")
                self.server.bump("seed_bytes_read", len(slice_data))
                self.server.bump("bytes_read", len(slice_data))
                self._send(
                    206,
                    slice_data,
                    content_type="application/octet-stream",
                    extra_headers={
                        "ETag": etag,
                        "Content-Range": f"bytes {start}-{end}/{len(seed_data)}",
                    },
                )
                return
            self.server.bump("seed_hits")
            self.server.bump("seed_bytes_read", len(seed_data))
            self.server.bump("bytes_read", len(seed_data))
            self._send(
                200,
                seed_data,
                content_type="application/octet-stream",
                extra_headers={"ETag": etag},
            )
            return

        if self.server.is_circuit_open():
            self.server.bump("short_circuited")
            self._send(404)
            return

        r2_key = f"{self.server.key_prefix}{target}"
        try:
            status, resp_headers, data = self.server.r2_client.get_object(
                r2_key,
                max_bytes=self.server.max_object_bytes,
                range_header=range_hdr,
            )
        except (http.client.HTTPException, OSError, ValueError):
            self.server.record_upstream_error()
            self._send(404)
            return

        if status == 200:
            self.server.record_upstream_success()
            self.server.seed_store.record_candidate(target, data)
            self.server.bump("hits")
            self.server.bump("bytes_read", len(data))
            extra: dict[str, str] = {}
            if "etag" in resp_headers:
                extra["ETag"] = resp_headers["etag"]
            self._send(
                200,
                data,
                content_type="application/octet-stream",
                extra_headers=extra or None,
            )
        elif status == 206:
            self.server.record_upstream_success()
            self.server.bump("hits")
            self.server.bump("bytes_read", len(data))
            extra = {}
            if "etag" in resp_headers:
                extra["ETag"] = resp_headers["etag"]
            if "content-range" in resp_headers:
                extra["Content-Range"] = resp_headers["content-range"]
            self._send(
                206,
                data,
                content_type="application/octet-stream",
                extra_headers=extra or None,
            )
        elif status == 404:
            self.server.record_upstream_success()
            self.server.bump("misses")
            self._send(404)
        elif status == 416:
            self.server.record_upstream_success()
            extra = {}
            if "content-range" in resp_headers:
                extra["Content-Range"] = resp_headers["content-range"]
            self._send(416, extra_headers=extra or None)
        else:
            self.server.record_upstream_error(auth=status in AUTH_ERROR_STATUSES)
            self._send(404)

    def do_PUT(self) -> None:  # noqa: N802
        kind, target, _ = self._parse_route()
        if kind != "cache" or target is None:
            self._send(404, close=True)
            return

        circuit_open = self.server.is_circuit_open()
        body, oversized = self._read_body(0 if circuit_open else self.server.max_object_bytes)
        if circuit_open:
            if body is None and not oversized:
                self.server.bump("errors")
                self._send(200, close=True)
                return
            self.server.bump("short_circuited")
            self._send(200)
            return
        if oversized:
            self.server.bump("skipped_oversized")
            self._send(200)
            return
        if body is None:
            self.server.bump("errors")
            self._send(200, close=True)
            return
        if self.server.is_circuit_open():
            self.server.bump("short_circuited")
            self._send(200)
            return

        r2_key = f"{self.server.key_prefix}{target}"
        try:
            status = self.server.r2_client.put_object(r2_key, body, if_none_match=True)
        except (http.client.HTTPException, OSError, ValueError):
            self.server.record_upstream_error()
            self._send(200)
            return

        etag = f'"{hashlib.md5(body, usedforsecurity=False).hexdigest()}"'
        if status in (200, 201, 204):
            self.server.record_upstream_success()
            self.server.seed_store.record_candidate(target, body)
            self.server.bump("puts")
            self.server.bump("bytes_written", len(body))
            self._send(200, extra_headers={"ETag": etag})
        elif status == 412:
            self.server.record_upstream_success()
            self.server.seed_store.record_candidate(target, body)
            self.server.bump("already_cached")
            self._send(200, extra_headers={"ETag": etag})
        else:
            self.server.record_upstream_error(auth=status in AUTH_ERROR_STATUSES)
            self._send(200)

    def do_POST(self) -> None:  # noqa: N802
        kind, target, query = self._parse_route()
        if kind != "control" or target != "shutdown":
            self._send(404, close=True)
            return
        publish_seed = query == "publish_seed=1"
        self.server.finalize_seed(publish_seed=publish_seed)
        payload = json.dumps(self.server.snapshot_stats(), sort_keys=True).encode("utf-8")
        self._send(200, payload, content_type="application/json", close=True)
        threading.Thread(target=self.server.shutdown, daemon=True).start()


def default_control_file() -> Path:
    return Path(os.environ.get("RUNNER_TEMP") or tempfile.gettempdir()) / "r2-sccache-proxy.json"


def _parse_control_info(info: object) -> tuple[int, int, str, str] | None:
    if not isinstance(info, dict):
        return None
    port = info.get("port")
    pid = info.get("pid")
    cache_token = info.get("cache_token")
    control_token = info.get("control_token")
    if (
        type(port) is not int
        or not (1 <= port <= 65535)
        or type(pid) is not int
        or pid <= 0
        or not isinstance(cache_token, str)
        or not TOKEN_PATTERN.fullmatch(cache_token)
        or not isinstance(control_token, str)
        or not TOKEN_PATTERN.fullmatch(control_token)
    ):
        return None
    return port, pid, cache_token, control_token


def _client_from_env() -> R2Client:
    return R2Client(
        os.environ.get("SCCACHE_BUCKET", ""),
        os.environ.get("R2_ACCOUNT_ID", ""),
        os.environ.get("AWS_ACCESS_KEY_ID", ""),
        os.environ.get("AWS_SECRET_ACCESS_KEY", ""),
    )


def serve_proxy(control_file: Path) -> int:
    architecture, family = validate_architecture_family(
        os.environ.get("SCCACHE_ARCHITECTURE", "").strip(),
        os.environ.get("SCCACHE_SEED_FAMILY", "").strip(),
    )
    client = _client_from_env()
    cache_token = secrets.token_hex(16)
    control_token = secrets.token_hex(16)
    server = SccacheProxyServer(
        ("127.0.0.1", 0),
        client,
        cache_token=cache_token,
        control_token=control_token,
        architecture=architecture,
        seed_family=family,
        seed_writer=is_seed_writer(architecture, family),
    )
    return _CORE.serve_until_signal(
        server,
        control_file,
        {
            "pid": os.getpid(),
            "port": server.server_address[1],
            "cache_token": cache_token,
            "control_token": control_token,
        },
    )


def start_proxy(control_file: Path) -> int:
    architecture, family = validate_architecture_family(
        os.environ.get("SCCACHE_ARCHITECTURE", "").strip(),
        os.environ.get("SCCACHE_SEED_FAMILY", "").strip(),
    )
    validate_r2_config(
        os.environ.get("SCCACHE_BUCKET", ""),
        os.environ.get("R2_ACCOUNT_ID", ""),
        os.environ.get("AWS_ACCESS_KEY_ID", ""),
        os.environ.get("AWS_SECRET_ACCESS_KEY", ""),
    )
    proc, parsed, err = _CORE.spawn_detached_proxy(
        Path(__file__).resolve(),
        "serve",
        control_file,
        parse_control=_parse_control_info,
        health_path_fn=lambda info: f"/_control/{info[3]}/health",
        port_fn=lambda info: info[0],
    )
    if err is not None or proc is None or parsed is None:
        message = {
            "exited": "R2 sccache proxy exited during startup",
            "timeout": "R2 sccache proxy did not become ready in time",
            "unhealthy": "R2 sccache proxy failed health check",
        }.get(err or "", "R2 sccache proxy failed to start")
        raise ValueError(message)

    _, _, cache_token, control_token = parsed
    print(f"::add-mask::{cache_token}")
    print(f"::add-mask::{control_token}")
    # Mark intentionally detached daemon handled so Popen.__del__ emits no ResourceWarning.
    proc.returncode = 0
    print(f"R2 sccache L1 seed proxy: started ({architecture}/{family})")
    return 0


def stop_proxy(control_file: Path) -> int:
    if not control_file.is_file():
        return 0
    try:
        info = json.loads(control_file.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError):
        control_file.unlink(missing_ok=True)
        return 0
    parsed = _parse_control_info(info)
    if parsed is None:
        control_file.unlink(missing_ok=True)
        return 0
    port, pid, _, control_token = parsed
    publish_seed = os.getenv("JOB_STATUS", "").strip() == "success"
    shutdown_path = (
        f"/_control/{control_token}/shutdown?publish_seed=1"
        if publish_seed
        else f"/_control/{control_token}/shutdown"
    )
    shutdown_timeout = (
        SHUTDOWN_PUBLISH_TIMEOUT_SECONDS if publish_seed else SHUTDOWN_TIMEOUT_SECONDS
    )
    stats = _CORE.shutdown_proxy_via_control(
        port, pid, control_file, shutdown_path, timeout=shutdown_timeout
    )
    if stats is not None:
        summary_line = (
            "R2 sccache L1 seed proxy: "
            f"hits={stats.get('hits', 0)} misses={stats.get('misses', 0)} "
            f"puts={stats.get('puts', 0)} already_cached={stats.get('already_cached', 0)} "
            f"skipped_oversized={stats.get('skipped_oversized', 0)} "
            f"short_circuited={stats.get('short_circuited', 0)} "
            f"circuit_open={stats.get('circuit_open', 0)} "
            f"errors={stats.get('errors', 0)} auth_errors={stats.get('auth_errors', 0)} "
            f"bytes_read={stats.get('bytes_read', 0)} "
            f"bytes_written={stats.get('bytes_written', 0)} "
            f"seed_hits={stats.get('seed_hits', 0)} "
            f"seed_bytes_read={stats.get('seed_bytes_read', 0)} "
            f"seed_state={stats.get('seed_state', 'disabled')} "
            f"seed_refresh={stats.get('seed_refresh', 'disabled')}"
        )
        print(summary_line)
        auth_errors = int(stats.get("auth_errors", 0))
        circuit_open = int(stats.get("circuit_open", 0))
        if auth_errors > 0 or circuit_open > 0:
            print(
                "::warning::R2 sccache proxy encountered upstream R2 errors "
                f"(auth_errors={auth_errors}, errors={stats.get('errors', 0)}, "
                f"circuit_open={circuit_open})"
            )
        step_summary = os.environ.get("GITHUB_STEP_SUMMARY", "").strip()
        if step_summary:
            with contextlib.suppress(OSError):
                with open(step_summary, "a", encoding="utf-8") as out:
                    out.write(f"\n`{summary_line}`\n")
    else:
        print("R2 sccache L1 seed proxy: stopped (stats unavailable)")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    for cmd in ("start", "serve", "stop"):
        p = sub.add_parser(cmd)
        p.add_argument("--control-file", type=Path, default=default_control_file())

    args = parser.parse_args(argv)
    try:
        if args.command == "start":
            return start_proxy(args.control_file)
        if args.command == "serve":
            return serve_proxy(args.control_file)
        if args.command == "stop":
            return stop_proxy(args.control_file)
    except ValueError as exc:
        sys.exit(str(exc))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
