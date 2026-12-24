#!/usr/bin/env python3
"""Loopback S3 proxy with background-loaded ZIP_STORED L1 hot-entry seeds for R2 sccache.

Design:
- Pure Python 3 standard library (`python3 -I` safe, Linux & macOS).
- `start`: validates R2 config, spawns a detached loopback HTTP/1.1 proxy holding R2 credentials
  in memory only (with `GH_TOKEN`/`GITHUB_TOKEN` stripped), waits for `/health`, masks the
  random loopback `cache_token` and `control_token`, and writes a `0o600` control file.
- `serve`: downloads `runner-sccache/seed-v1/<arch>/<family>.zip` in a background daemon thread
  (+0s startup critical path), validates every `ZIP_STORED` Local File Header and CRC32, and
  serves matching small keys lock-free via `os.pread` ahead of per-entry R2 L2 lookups.
- `stop`: invoked by `.github/scripts/report-sccache-stats.sh` (without R2 credentials) to
  trigger gated `main`-only seed refresh when `JOB_STATUS == "success"`, print proxy/seed
  metrics, emit warnings on upstream auth/circuit errors, and shut down the proxy cleanly.
"""

from __future__ import annotations

import argparse
from collections.abc import Callable, Iterator
import contextlib
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
import hashlib
import hmac
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import queue
import re
import secrets
import signal
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
from typing import BinaryIO
from urllib.parse import quote, urlsplit
import zipfile
import zlib

EMPTY_SHA256 = hashlib.sha256(b"").hexdigest()
ACCOUNT_PATTERN = re.compile(r"[a-f0-9]{32}")
BUCKET_PATTERN = re.compile(r"[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")
TOKEN_PATTERN = re.compile(r"[a-f0-9]{32}")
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
SEED_REFRESH_MIN_COVERAGE = 0.80
MAX_SEED_AGE = timedelta(days=7)

ZIP_LOCAL_HEADER_MAGIC = b"PK\x03\x04"
ZIP_LOCAL_HEADER_BYTES = 30
ZIP_CENTRAL_HEADER_BYTES = 46
ZIP_EOCD_MARGIN_BYTES = 256
ZIP_FIXED_DATE_TIME = (2020, 1, 1, 0, 0, 0)

HTTP_TIMEOUT_SECONDS = 30.0
SHUTDOWN_TIMEOUT_SECONDS = 5.0
SHUTDOWN_PUBLISH_TIMEOUT_SECONDS = 45.0
STREAM_CHUNK_BYTES = 256 * 1024
POOL_SIZE = 16
CIRCUIT_BREAKER_THRESHOLD = 3
RETRYABLE_STATUSES = frozenset({408, 429, 500, 502, 503, 504})
AUTH_ERROR_STATUSES = frozenset({401, 403})
STRIPPED_DAEMON_ENV_KEYS = frozenset({"GH_TOKEN", "GITHUB_TOKEN"})


def validate_r2_config(bucket: str, account: str, access_key: str, secret_key: str) -> None:
    if not BUCKET_PATTERN.fullmatch(bucket):
        raise ValueError("R2 sccache proxy requires a valid R2 bucket name")
    if not ACCOUNT_PATTERN.fullmatch(account):
        raise ValueError("R2 sccache proxy requires a valid 32-hex R2 account ID")
    if not access_key or not secret_key:
        raise ValueError("R2 sccache proxy requires R2 credentials")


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


def _parse_http_datetime(value: str | None) -> datetime | None:
    if not isinstance(value, str):
        return None
    text = value.strip()
    if not text:
        return None
    try:
        parsed = parsedate_to_datetime(text)
    except (TypeError, ValueError):
        try:
            parsed = datetime.fromisoformat(text)
        except ValueError:
            return None
    if parsed is None or parsed.tzinfo is None:
        return None
    return parsed.astimezone(timezone.utc)


def _parse_content_length(headers: dict[str, str]) -> int | None:
    raw = headers.get("content-length")
    if raw is None:
        return None
    try:
        declared = int(raw)
    except ValueError as exc:
        raise http.client.HTTPException("invalid Content-Length") from exc
    if declared < 0:
        raise http.client.HTTPException("negative Content-Length")
    return declared


def _drain_response_if_small(
    resp: http.client.HTTPResponse, limit: int = 64 * 1024
) -> tuple[bytes, bool]:
    data = resp.read(limit + 1)
    if len(data) > limit:
        return b"", False
    return data, resp.isclosed() and not resp.will_close


def _pread_exact(fd: int, size: int, offset: int) -> bytes:
    if size == 0:
        return b""
    chunks: list[bytes] = []
    remaining = size
    pos = offset
    while remaining > 0:
        chunk = os.pread(fd, remaining, pos)
        if not chunk:
            raise OSError("unexpected EOF during pread")
        chunks.append(chunk)
        read_len = len(chunk)
        remaining -= read_len
        pos += read_len
    return chunks[0] if len(chunks) == 1 else b"".join(chunks)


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


def _index_seed_archive(
    file_obj: BinaryIO,
    archive_size: int,
    *,
    max_entry_bytes: int,
    max_archive_bytes: int,
    abort_event: threading.Event | None = None,
) -> dict[str, tuple[int, int, int]]:
    if archive_size <= 0 or archive_size > max_archive_bytes:
        raise ValueError("seed archive size out of bounds")
    file_obj.seek(0)
    fd = file_obj.fileno()
    entries: dict[str, tuple[int, int, int]] = {}
    total_payload = 0
    with zipfile.ZipFile(file_obj, mode="r") as zf:
        for info in zf.infolist():
            if abort_event is not None and abort_event.is_set():
                raise InterruptedError("seed validation aborted")
            if (
                info.is_dir()
                or info.compress_type != zipfile.ZIP_STORED
                or (info.flag_bits & 0x1) != 0
                or not is_valid_sccache_key(info.filename)
                or info.filename in entries
                or info.file_size < 0
                or info.compress_size != info.file_size
                or info.file_size > max_entry_bytes
                or info.header_offset < 0
                or info.header_offset + ZIP_LOCAL_HEADER_BYTES > archive_size
            ):
                raise ValueError("invalid seed archive entry")
            local_hdr = _pread_exact(fd, ZIP_LOCAL_HEADER_BYTES, info.header_offset)
            if local_hdr[:4] != ZIP_LOCAL_HEADER_MAGIC:
                raise ValueError("invalid ZIP local file header magic")
            local_flags, local_method = struct.unpack("<HH", local_hdr[6:10])
            if (local_flags & 0x1) != 0 or local_method != zipfile.ZIP_STORED:
                raise ValueError("invalid ZIP local file header flags or method")
            fname_len, extra_len = struct.unpack("<HH", local_hdr[26:30])
            data_offset = info.header_offset + ZIP_LOCAL_HEADER_BYTES + fname_len + extra_len
            if data_offset + info.file_size > archive_size:
                raise ValueError("seed entry exceeds archive bounds")
            total_payload += info.file_size
            if total_payload > max_archive_bytes:
                raise ValueError("seed archive payload exceeds maximum size")
            crc = 0
            pos = data_offset
            remaining = info.file_size
            while remaining > 0:
                if abort_event is not None and abort_event.is_set():
                    raise InterruptedError("seed validation aborted")
                chunk = _pread_exact(fd, min(remaining, STREAM_CHUNK_BYTES), pos)
                crc = zlib.crc32(chunk, crc)
                pos += len(chunk)
                remaining -= len(chunk)
            expected_crc = info.CRC & 0xFFFFFFFF
            if (crc & 0xFFFFFFFF) != expected_crc:
                raise ValueError("seed entry CRC mismatch")
            entries[info.filename] = (data_offset, info.file_size, expected_crc)
    if not entries:
        raise ValueError("empty seed archive")
    return entries


def sigv4_sign(
    method: str,
    host: str,
    canonical_uri: str,
    payload_sha256: str,
    access_key: str,
    secret_key: str,
    *,
    extra_headers: dict[str, str] | None = None,
    now: datetime | None = None,
    region: str = "auto",
    service: str = "s3",
) -> dict[str, str]:
    timestamp = (now or datetime.now(timezone.utc)).astimezone(timezone.utc)
    amz_date = timestamp.strftime("%Y%m%dT%H%M%SZ")
    date_stamp = timestamp.strftime("%Y%m%d")

    headers = {
        "host": host,
        "x-amz-content-sha256": payload_sha256,
        "x-amz-date": amz_date,
    }
    if extra_headers:
        for name, value in extra_headers.items():
            headers[name.lower()] = value.strip()

    sorted_names = sorted(headers)
    canonical_headers = "".join(f"{name}:{headers[name]}\n" for name in sorted_names)
    signed_headers = ";".join(sorted_names)
    canonical_request = "\n".join(
        [method, canonical_uri, "", canonical_headers, signed_headers, payload_sha256]
    )
    scope = f"{date_stamp}/{region}/{service}/aws4_request"
    string_to_sign = "\n".join(
        [
            "AWS4-HMAC-SHA256",
            amz_date,
            scope,
            hashlib.sha256(canonical_request.encode("utf-8")).hexdigest(),
        ]
    )

    def sign(key: bytes, message: str) -> bytes:
        return hmac.new(key, message.encode("utf-8"), hashlib.sha256).digest()

    signing_key = sign(
        sign(sign(sign(("AWS4" + secret_key).encode("utf-8"), date_stamp), region), service),
        "aws4_request",
    )
    signature = hmac.new(signing_key, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()

    request_headers = {name: value for name, value in headers.items() if name != "host"}
    request_headers["Authorization"] = (
        f"AWS4-HMAC-SHA256 Credential={access_key}/{scope}, "
        f"SignedHeaders={signed_headers}, Signature={signature}"
    )
    return request_headers


def _open_http_connection(
    scheme: str,
    host: str,
    port: int | None,
    *,
    timeout: float,
    ssl_context: ssl.SSLContext | None,
) -> http.client.HTTPConnection:
    if scheme == "https":
        if ssl_context is None:
            raise ValueError("HTTPS connection requires an explicit SSLContext")
        # Python 3.11+ with explicit ssl.create_default_context() verifies certificates and hostnames.
        return http.client.HTTPSConnection(  # nosemgrep: python.lang.security.audit.httpsconnection-detected.httpsconnection-detected
            host, port=port, timeout=timeout, context=ssl_context
        )
    return http.client.HTTPConnection(host, port=port, timeout=timeout)


class R2Client:
    """Thread-safe persistent-connection R2 S3 client using SigV4 over stdlib http.client."""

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
        validate_r2_config(bucket, account, access_key, secret_key)
        self.bucket = bucket
        self.account = account
        self.access_key = access_key
        self.secret_key = secret_key
        self.timeout = timeout
        if endpoint_url is None:
            self.scheme = "https"
            self.host = f"{account}.r2.cloudflarestorage.com"
            self.port: int | None = None
            self.host_header = self.host
        else:
            parsed = urlsplit(endpoint_url)
            if parsed.scheme not in ("http", "https") or not parsed.hostname:
                raise ValueError("invalid endpoint URL")
            self.scheme = parsed.scheme
            self.host = parsed.hostname
            self.port = parsed.port
            self.host_header = parsed.netloc
        self._ssl_context = ssl.create_default_context() if self.scheme == "https" else None
        self._pool: queue.LifoQueue[http.client.HTTPConnection] = queue.LifoQueue(maxsize=POOL_SIZE)
        self._close_lock = threading.Lock()
        self._closed = False

    def _new_connection(self) -> http.client.HTTPConnection:
        return _open_http_connection(
            self.scheme,
            self.host,
            self.port,
            timeout=self.timeout,
            ssl_context=self._ssl_context,
        )

    def _acquire(self, *, fresh: bool = False) -> http.client.HTTPConnection:
        with self._close_lock:
            if self._closed:
                raise OSError("R2 client closed")
        if not fresh:
            with contextlib.suppress(queue.Empty):
                return self._pool.get_nowait()
        return self._new_connection()

    def _release(self, conn: http.client.HTTPConnection, *, reusable: bool) -> None:
        if reusable:
            with self._close_lock:
                if not self._closed:
                    with contextlib.suppress(queue.Full):
                        self._pool.put_nowait(conn)
                        return
        with contextlib.suppress(OSError):
            conn.close()

    def close(self) -> None:
        with self._close_lock:
            self._closed = True
        while True:
            try:
                conn = self._pool.get_nowait()
            except queue.Empty:
                break
            with contextlib.suppress(OSError):
                conn.close()

    def _canonical_uri(self, key: str) -> str:
        return quote(f"/{self.bucket}/{key}", safe="/-_.~")

    def _request(
        self,
        method: str,
        key: str,
        *,
        body: bytes = b"",
        extra_headers: dict[str, str] | None = None,
        max_response_bytes: int = 64 * 1024,
    ) -> tuple[int, dict[str, str], bytes]:
        uri = self._canonical_uri(key)
        payload_sha256 = hashlib.sha256(body).hexdigest()
        last_error: Exception | None = None

        for attempt in range(2):
            headers = sigv4_sign(
                method,
                self.host_header,
                uri,
                payload_sha256,
                self.access_key,
                self.secret_key,
                extra_headers=extra_headers,
            )
            if body or method == "PUT":
                headers["Content-Length"] = str(len(body))
            conn = self._acquire(fresh=attempt > 0)
            resp: http.client.HTTPResponse | None = None
            reusable = False
            try:
                conn.request(method, uri, body=body if method == "PUT" else None, headers=headers)
                resp = conn.getresponse()
                status = resp.status
                if status in RETRYABLE_STATUSES and attempt == 0:
                    continue
                resp_headers = {k.lower(): v for k, v in resp.getheaders()}
                if method == "HEAD":
                    resp.read()
                    reusable = resp.isclosed() and not resp.will_close
                    return status, resp_headers, b""
                declared = _parse_content_length(resp_headers)
                if declared is not None and declared > max_response_bytes:
                    raise ValueError("object exceeds maximum size")
                data = resp.read(max_response_bytes + 1)
                if len(data) > max_response_bytes:
                    raise ValueError("object exceeds maximum size")
                if status in (200, 206) and declared is not None and len(data) != declared:
                    raise http.client.IncompleteRead(data, max(0, declared - len(data)))
                reusable = (
                    resp.isclosed()
                    and not resp.will_close
                    and (declared is None or len(data) == declared)
                )
                return status, resp_headers, data
            except (http.client.HTTPException, OSError) as exc:
                last_error = exc
                if attempt == 0 and not isinstance(exc, TimeoutError):
                    continue
                raise
            finally:
                if resp is not None and not reusable:
                    resp.close()
                self._release(conn, reusable=reusable)
        raise last_error or OSError("R2 request failed")

    def get_object(
        self,
        key: str,
        *,
        max_bytes: int,
        range_header: str | None = None,
    ) -> tuple[int, dict[str, str], bytes]:
        extra = {"range": range_header} if range_header else None
        return self._request("GET", key, extra_headers=extra, max_response_bytes=max_bytes)

    def head_object(self, key: str) -> tuple[int, dict[str, str]]:
        status, headers, _ = self._request("HEAD", key, max_response_bytes=0)
        return status, headers

    @contextlib.contextmanager
    def open_object_stream(
        self, key: str, *, max_bytes: int
    ) -> Iterator[tuple[int, int | None, dict[str, str], http.client.HTTPResponse | None]]:
        uri = self._canonical_uri(key)
        last_error: Exception | None = None
        conn: http.client.HTTPConnection | None = None
        resp: http.client.HTTPResponse | None = None
        status = 0
        declared: int | None = None
        resp_headers: dict[str, str] = {}

        for attempt in range(2):
            headers = sigv4_sign(
                "GET",
                self.host_header,
                uri,
                EMPTY_SHA256,
                self.access_key,
                self.secret_key,
            )
            attempt_conn = self._acquire(fresh=attempt > 0)
            attempt_resp: http.client.HTTPResponse | None = None
            keep_open = False
            reusable = False
            try:
                attempt_conn.request("GET", uri, headers=headers)
                attempt_resp = attempt_conn.getresponse()
                status = attempt_resp.status
                if status in RETRYABLE_STATUSES and attempt == 0:
                    continue
                resp_headers = {k.lower(): v for k, v in attempt_resp.getheaders()}
                if status == 200:
                    declared = _parse_content_length(resp_headers)
                    if declared is None:
                        raise http.client.HTTPException("missing Content-Length")
                    if declared > max_bytes:
                        raise ValueError("object exceeds maximum size")
                    conn = attempt_conn
                    resp = attempt_resp
                    keep_open = True
                    break
                _, reusable = _drain_response_if_small(attempt_resp)
                declared = None
                break
            except (http.client.HTTPException, OSError) as exc:
                last_error = exc
                if attempt == 0 and not isinstance(exc, TimeoutError):
                    continue
                raise
            finally:
                if not keep_open:
                    if attempt_resp is not None and not reusable:
                        attempt_resp.close()
                    self._release(attempt_conn, reusable=reusable)
        else:
            raise last_error or OSError("R2 GET stream failed")

        if conn is None or resp is None:
            yield status, None, resp_headers, None
            return

        try:
            yield 200, declared, resp_headers, resp
        finally:
            reusable = resp.isclosed() and not resp.will_close and getattr(resp, "length", None) == 0
            if not reusable:
                with contextlib.suppress(OSError):
                    resp.close()
            self._release(conn, reusable=reusable)

    def put_object(
        self,
        key: str,
        body: bytes,
        *,
        if_none_match: bool = True,
    ) -> int:
        extra: dict[str, str] = {}
        if if_none_match:
            extra["if-none-match"] = "*"
        status, _, _ = self._request("PUT", key, body=body, extra_headers=extra)
        return status

    def put_file(
        self,
        key: str,
        file_obj: BinaryIO,
        size: int,
        payload_sha256: str,
        *,
        if_none_match: bool = True,
    ) -> int:
        uri = self._canonical_uri(key)
        extra: dict[str, str] = {}
        if if_none_match:
            extra["if-none-match"] = "*"
        last_error: Exception | None = None
        for attempt in range(2):
            headers = sigv4_sign(
                "PUT",
                self.host_header,
                uri,
                payload_sha256,
                self.access_key,
                self.secret_key,
                extra_headers=extra,
            )
            conn = self._acquire(fresh=attempt > 0)
            resp: http.client.HTTPResponse | None = None
            reusable = False
            try:
                file_obj.seek(0)
                conn.putrequest("PUT", uri)
                for header_name, header_val in headers.items():
                    conn.putheader(header_name, header_val)
                conn.putheader("Content-Length", str(size))
                conn.endheaders()
                remaining = size
                while remaining > 0:
                    chunk = file_obj.read(min(remaining, STREAM_CHUNK_BYTES))
                    if not chunk:
                        raise OSError("unexpected EOF while streaming R2 PUT")
                    conn.send(chunk)
                    remaining -= len(chunk)
                resp = conn.getresponse()
                status = resp.status
                if status in RETRYABLE_STATUSES and attempt == 0:
                    continue
                _, reusable = _drain_response_if_small(resp)
                return status
            except (http.client.HTTPException, OSError) as exc:
                last_error = exc
                if attempt == 0 and not isinstance(exc, TimeoutError):
                    continue
                raise
            finally:
                if resp is not None and not reusable:
                    resp.close()
                self._release(conn, reusable=reusable)
        raise last_error or OSError("R2 PUT failed")


class _SeedArchive:
    """Refcounted, lock-free os.pread reader over a validated ZIP_STORED seed file."""

    def __init__(
        self,
        file_obj: BinaryIO,
        entries: dict[str, tuple[int, int, int]],
        last_modified: datetime | None,
    ) -> None:
        self._file_obj = file_obj
        self._fd = file_obj.fileno()
        self.entries = entries
        self.last_modified = last_modified
        self._lock = threading.Lock()
        self._active_readers = 0
        self._closing = False
        self._closed = False

    def stat_entry(self, key: str) -> tuple[int, int] | None:
        meta = self.entries.get(key)
        if meta is None:
            return None
        _, size, expected_crc = meta
        return size, expected_crc

    def read_entry(self, key: str) -> tuple[bytes, int] | None:
        meta = self.entries.get(key)
        if meta is None:
            return None
        offset, size, expected_crc = meta
        with self._lock:
            if self._closing or self._closed:
                return None
            self._active_readers += 1
        try:
            data = _pread_exact(self._fd, size, offset)
            if (zlib.crc32(data) & 0xFFFFFFFF) != expected_crc:
                return None
            return data, expected_crc
        except OSError:
            return None
        finally:
            with self._lock:
                self._active_readers -= 1
                if self._closing and self._active_readers == 0 and not self._closed:
                    self._closed = True
                    with contextlib.suppress(OSError):
                        self._file_obj.close()

    def close(self) -> None:
        with self._lock:
            self._closing = True
            if self._active_readers == 0 and not self._closed:
                self._closed = True
                with contextlib.suppress(OSError):
                    self._file_obj.close()


class SccacheSeedStore:
    """Fail-open background-loaded ZIP_STORED L1 hot-entry seed with drift-gated main refresh."""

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
        self._client = client
        self.architecture = architecture
        self.family = family
        self.seed_key = f"{SCCACHE_SEED_PREFIX}/{architecture}/{family}.zip"
        self.writer = writer
        self.max_entry_bytes = max_entry_bytes
        self.max_archive_bytes = max_archive_bytes
        self.min_coverage = min_coverage
        self.max_age = max_age
        self._now_fn = now_fn or (lambda: datetime.now(timezone.utc))
        self._lock = threading.Lock()
        self._finalize_lock = threading.Lock()
        self._shutdown_event = threading.Event()
        self._loader_thread: threading.Thread | None = None
        self._archive: _SeedArchive | None = None
        self._state = "loading"
        self._refresh_status = "pending" if writer else "skipped_not_writer"
        self._observed_eligible_keys: set[str] = set()
        self._staged_entries: dict[str, tuple[int, int, int]] = {}
        self._staging_file: BinaryIO | None = None
        self._staging_bytes = 0
        self._staging_limit = max_archive_bytes * 2
        self._finalized = False
        self._in_finalize = False
        self._closed = False

    def start(self) -> None:
        thread = threading.Thread(target=self._load_seed_background, daemon=True)
        self._loader_thread = thread
        thread.start()

    def _set_load_state(self, state: str) -> None:
        with self._lock:
            if (
                not self._closed
                and not self._finalized
                and not self._shutdown_event.is_set()
                and self._archive is None
            ):
                self._state = state

    def _load_seed_background(self) -> None:
        tmp_file: BinaryIO | None = None
        try:
            with self._client.open_object_stream(
                self.seed_key, max_bytes=self.max_archive_bytes
            ) as (status, declared, resp_headers, resp):
                if self._shutdown_event.is_set():
                    return
                if status == 404:
                    self._set_load_state("missing")
                    return
                if status != 200 or declared is None or resp is None:
                    self._set_load_state("error")
                    return
                if declared == 0:
                    resp.read()
                    self._set_load_state("corrupt")
                    return
                tmp_file = tempfile.TemporaryFile()
                total = 0
                while total < declared:
                    if self._shutdown_event.is_set():
                        return
                    chunk = resp.read(min(declared - total, STREAM_CHUNK_BYTES))
                    if not chunk:
                        self._set_load_state("error")
                        return
                    total += len(chunk)
                    if total > self.max_archive_bytes:
                        self._set_load_state("oversized")
                        return
                    tmp_file.write(chunk)
                tmp_file.flush()
                last_modified = _parse_http_datetime(resp_headers.get("last-modified"))
            if self._shutdown_event.is_set():
                return
            try:
                entries = _index_seed_archive(
                    tmp_file,
                    total,
                    max_entry_bytes=self.max_entry_bytes,
                    max_archive_bytes=self.max_archive_bytes,
                    abort_event=self._shutdown_event,
                )
            except InterruptedError:
                return
            except (zipfile.BadZipFile, ValueError, struct.error, OSError):
                self._set_load_state("corrupt")
                return
            archive = _SeedArchive(tmp_file, entries, last_modified)
            with self._lock:
                if self._closed or self._shutdown_event.is_set():
                    archive.close()
                    tmp_file = None
                    return
                self._archive = archive
                self._state = "ready"
                tmp_file = None
        except ValueError:
            self._set_load_state("oversized")
        except (http.client.HTTPException, OSError):
            self._set_load_state("error")
        finally:
            if tmp_file is not None:
                with contextlib.suppress(OSError):
                    tmp_file.close()

    def stat(self, key: str) -> tuple[int, int] | None:
        with self._lock:
            archive = self._archive
        if archive is None:
            return None
        return archive.stat_entry(key)

    def read(self, key: str) -> tuple[bytes, int] | None:
        with self._lock:
            archive = self._archive
        if archive is None:
            return None
        result = archive.read_entry(key)
        if result is None:
            return None
        if self.writer:
            with self._lock:
                if not self._finalized and not self._closed:
                    self._observed_eligible_keys.add(key)
        return result

    def record_candidate(self, key: str, data: bytes) -> None:
        if not self.writer:
            return
        size = len(data)
        if size > self.max_entry_bytes:
            return
        crc = zlib.crc32(data) & 0xFFFFFFFF
        with self._lock:
            if self._finalized or self._closed:
                return
            self._observed_eligible_keys.add(key)
            if key in self._staged_entries or (
                self._archive is not None and key in self._archive.entries
            ):
                return
            if self._staging_bytes + size > self._staging_limit:
                return
            try:
                if self._staging_file is None:
                    self._staging_file = tempfile.TemporaryFile()
                offset = self._staging_bytes
                self._staging_file.seek(offset)
                self._staging_file.write(data)
                self._staged_entries[key] = (offset, size, crc)
                self._staging_bytes += size
            except OSError:
                return

    def finalize(self, *, publish_seed: bool, circuit_open: bool) -> None:
        with self._finalize_lock:
            self._finalize_once(publish_seed=publish_seed, circuit_open=circuit_open)

    def _finalize_once(self, *, publish_seed: bool, circuit_open: bool) -> None:
        with self._lock:
            if self._finalized:
                return
            self._finalized = True
            self._shutdown_event.set()
            if not self.writer:
                self._refresh_status = "skipped_not_writer"
                return
            if not publish_seed:
                self._refresh_status = "skipped_job_failed"
                return
            if circuit_open:
                self._refresh_status = "skipped_circuit_open"
                return
            self._in_finalize = True
            state = self._state
            archive = self._archive
            observed = set(self._observed_eligible_keys)
            staged = dict(self._staged_entries)
            staging_file = self._staging_file

        out_file: BinaryIO | None = None
        try:
            if state in ("loading", "error"):
                with self._lock:
                    self._refresh_status = "skipped_unavailable"
                return
            if not observed:
                with self._lock:
                    self._refresh_status = "skipped_empty"
                return

            candidates: list[tuple[int, str, str]] = []
            for key in observed:
                if archive is not None and key in archive.entries:
                    _, size, _ = archive.entries[key]
                    if size <= self.max_entry_bytes:
                        candidates.append((size, key, "archive"))
                elif key in staged:
                    _, size, _ = staged[key]
                    if size <= self.max_entry_bytes:
                        candidates.append((size, key, "staging"))

            if not candidates:
                with self._lock:
                    self._refresh_status = "skipped_empty"
                return

            candidates.sort(key=lambda item: (item[0], item[1]))
            selected: list[tuple[int, str, str]] = []
            local_bytes = 0
            cd_bytes = 0
            for size, key, source in candidates:
                key_len = len(key.encode("utf-8"))
                entry_local = ZIP_LOCAL_HEADER_BYTES + key_len + size
                entry_cd = ZIP_CENTRAL_HEADER_BYTES + key_len
                if (
                    local_bytes + entry_local + cd_bytes + entry_cd + ZIP_EOCD_MARGIN_BYTES
                    > self.max_archive_bytes
                ):
                    continue
                selected.append((size, key, source))
                local_bytes += entry_local
                cd_bytes += entry_cd

            if not selected:
                with self._lock:
                    self._refresh_status = "skipped_empty"
                return

            if state in ("missing", "corrupt", "oversized"):
                should_refresh = True
            elif state == "ready" and archive is not None:
                age_stale = (
                    archive.last_modified is None
                    or (self._now_fn() - archive.last_modified) >= self.max_age
                )
                covered = sum(1 for _, key, _ in selected if key in archive.entries)
                coverage = covered / len(selected)
                should_refresh = age_stale or coverage < self.min_coverage
            else:
                should_refresh = False

            if not should_refresh:
                with self._lock:
                    self._refresh_status = "skipped_fresh"
                return

            staging_fd: int | None = None
            if staging_file is not None:
                staging_file.flush()
                staging_fd = staging_file.fileno()

            out_file = tempfile.TemporaryFile()
            written = 0
            with zipfile.ZipFile(
                out_file, mode="w", compression=zipfile.ZIP_STORED, allowZip64=True
            ) as zf:
                for size, key, source in selected:
                    data: bytes | None = None
                    if source == "archive" and archive is not None:
                        read_res = archive.read_entry(key)
                        if read_res is not None:
                            data = read_res[0]
                    elif source == "staging" and staging_fd is not None:
                        offset, staged_size, expected_crc = staged[key]
                        try:
                            raw = _pread_exact(staging_fd, staged_size, offset)
                        except OSError:
                            raw = None
                        if raw is not None and (zlib.crc32(raw) & 0xFFFFFFFF) == expected_crc:
                            data = raw
                    if data is None or len(data) != size:
                        continue
                    zinfo = zipfile.ZipInfo(filename=key, date_time=ZIP_FIXED_DATE_TIME)
                    zinfo.compress_type = zipfile.ZIP_STORED
                    zf.writestr(zinfo, data, compress_type=zipfile.ZIP_STORED)
                    written += 1

            out_file.flush()
            zip_size = out_file.seek(0, os.SEEK_END)
            if written == 0 or zip_size > self.max_archive_bytes:
                with self._lock:
                    self._refresh_status = "skipped_empty" if written == 0 else "error"
                return

            out_file.seek(0)
            hasher = hashlib.sha256()
            remaining = zip_size
            while remaining > 0:
                chunk = out_file.read(min(remaining, STREAM_CHUNK_BYTES))
                if not chunk:
                    raise OSError("unexpected EOF while hashing seed archive")
                hasher.update(chunk)
                remaining -= len(chunk)

            status = self._client.put_file(
                self.seed_key,
                out_file,
                zip_size,
                hasher.hexdigest(),
                if_none_match=False,
            )
            with self._lock:
                self._refresh_status = "published" if status in (200, 201, 204) else "error"
        except (http.client.HTTPException, OSError, zipfile.BadZipFile, ValueError):
            with self._lock:
                self._refresh_status = "error"
        finally:
            if out_file is not None:
                with contextlib.suppress(OSError):
                    out_file.close()
            archive_to_close: _SeedArchive | None = None
            staging_to_close: BinaryIO | None = None
            with self._lock:
                self._in_finalize = False
                if self._closed:
                    archive_to_close = self._archive
                    self._archive = None
                    staging_to_close = self._staging_file
                    self._staging_file = None
            if archive_to_close is not None:
                archive_to_close.close()
            if staging_to_close is not None:
                with contextlib.suppress(OSError):
                    staging_to_close.close()

    def snapshot_stats(self) -> dict[str, str]:
        with self._lock:
            return {
                "seed_state": self._state,
                "seed_refresh": self._refresh_status,
            }

    def close(self) -> None:
        self._shutdown_event.set()
        archive_to_close: _SeedArchive | None = None
        staging_to_close: BinaryIO | None = None
        with self._lock:
            self._closed = True
            if not self._in_finalize:
                archive_to_close = self._archive
                self._archive = None
                staging_to_close = self._staging_file
                self._staging_file = None
        if archive_to_close is not None:
            archive_to_close.close()
        if staging_to_close is not None:
            with contextlib.suppress(OSError):
                staging_to_close.close()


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
                declared = _parse_content_length(resp_headers)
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
        seed_hit = self.server.seed_store.read(target)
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


def _terminate_proc(proc: subprocess.Popen[bytes]) -> None:
    try:
        proc.terminate()
    except OSError:
        proc.poll()
        return
    try:
        proc.wait(timeout=1.0)
    except subprocess.TimeoutExpired:
        with contextlib.suppress(OSError, subprocess.TimeoutExpired):
            proc.kill()
            proc.wait(timeout=1.0)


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
    wake_r, wake_w = os.pipe()
    os.set_blocking(wake_w, False)
    shutdown_watcher: threading.Thread | None = None
    try:
        port = server.server_address[1]

        def handle_term(_signum: int, _frame: object) -> None:
            with contextlib.suppress(OSError):
                os.write(wake_w, b"T")

        signal.signal(signal.SIGTERM, handle_term)
        signal.signal(signal.SIGINT, handle_term)

        control_file.parent.mkdir(parents=True, exist_ok=True)
        tmp_path = control_file.with_name(f".{control_file.name}.{os.getpid()}.tmp")
        tmp_path.unlink(missing_ok=True)
        fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        moved = False
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as out:
                json.dump(
                    {
                        "pid": os.getpid(),
                        "port": port,
                        "cache_token": cache_token,
                        "control_token": control_token,
                    },
                    out,
                )
            os.replace(tmp_path, control_file)
            moved = True
        finally:
            if not moved:
                tmp_path.unlink(missing_ok=True)

        def watch_term() -> None:
            with contextlib.suppress(OSError):
                if os.read(wake_r, 1) == b"T":
                    server.shutdown()

        shutdown_watcher = threading.Thread(target=watch_term, daemon=True)
        shutdown_watcher.start()

        server.serve_forever(poll_interval=0.2)
    finally:
        signal.signal(signal.SIGTERM, signal.SIG_DFL)
        signal.signal(signal.SIGINT, signal.SIG_DFL)
        with contextlib.suppress(OSError):
            os.write(wake_w, b"Q")
        if shutdown_watcher is not None:
            shutdown_watcher.join(timeout=2.0)
        with contextlib.suppress(OSError):
            os.close(wake_r)
        with contextlib.suppress(OSError):
            os.close(wake_w)
        server.server_close()
    return 0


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
    control_file.unlink(missing_ok=True)
    child_env = {k: v for k, v in os.environ.items() if k not in STRIPPED_DAEMON_ENV_KEYS}
    proc = subprocess.Popen(
        [
            sys.executable,
            "-I",
            str(Path(__file__).resolve()),
            "serve",
            "--control-file",
            str(control_file),
        ],
        env=child_env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        start_new_session=True,
    )
    deadline = time.monotonic() + 5.0
    info: object = None
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            control_file.unlink(missing_ok=True)
            raise ValueError("R2 sccache proxy exited during startup")
        if control_file.is_file():
            with contextlib.suppress(OSError, UnicodeDecodeError, json.JSONDecodeError):
                info = json.loads(control_file.read_text(encoding="utf-8"))
                break
        time.sleep(0.05)

    parsed = _parse_control_info(info)
    if parsed is None:
        _terminate_proc(proc)
        control_file.unlink(missing_ok=True)
        raise ValueError("R2 sccache proxy did not become ready in time")

    port, _, cache_token, control_token = parsed
    healthy = False
    while True:
        if proc.poll() is not None:
            break
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=1.0)
        try:
            with contextlib.suppress(http.client.HTTPException, OSError):
                conn.request("GET", f"/_control/{control_token}/health")
                resp = conn.getresponse()
                resp.read()
                if resp.status == 200:
                    healthy = True
                    break
        finally:
            conn.close()
        if time.monotonic() >= deadline:
            break
        time.sleep(0.05)

    if not healthy:
        _terminate_proc(proc)
        control_file.unlink(missing_ok=True)
        raise ValueError("R2 sccache proxy failed health check")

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
    stats: dict[str, int | str] | None = None
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=shutdown_timeout)
    try:
        with contextlib.suppress(
            http.client.HTTPException, OSError, json.JSONDecodeError, UnicodeDecodeError
        ):
            conn.request("POST", shutdown_path, headers={"Content-Length": "0"})
            resp = conn.getresponse()
            raw = resp.read(65536)
            if resp.status == 200:
                parsed_stats = json.loads(raw.decode("utf-8"))
                if isinstance(parsed_stats, dict):
                    stats = parsed_stats
    finally:
        conn.close()
    if stats is None:
        with contextlib.suppress(OSError):
            os.kill(pid, signal.SIGTERM)
    control_file.unlink(missing_ok=True)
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
