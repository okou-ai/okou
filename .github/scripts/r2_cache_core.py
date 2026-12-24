"""Shared stdlib core for R2 CI cache loopback proxies (Android Gradle and sccache).

Provides the protocol-independent transport, L1 seed archive, and detached
daemon primitives shared by `android/scripts/r2-ci-cache.py` and
`.github/actions/setup-r2-sccache/r2-sccache-proxy.py`:
- SigV4 signing and pooled persistent-connection `R2Client` over stdlib `http.client`.
- Validated, refcounted, lock-free `os.pread` `ZIP_STORED` `SeedArchive`.
- Fail-open background-loaded `HotEntrySeedStore` with capacity-bounded coverage
  and age-gated refresh.
- Detached loopback daemon startup/health/signal/shutdown helpers with atomic
  `0o600` control files and `GH_TOKEN`/`GITHUB_TOKEN` stripping.

Pure Python 3 standard library (`python3 -I` safe, Linux & macOS).
"""

from __future__ import annotations

from collections.abc import Callable, Iterator
import contextlib
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
import hashlib
import hmac
import http.client
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import queue
import re
import signal
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
from typing import BinaryIO, TypeVar
from urllib.parse import quote, urlsplit
import zipfile
import zlib

T = TypeVar("T")

EMPTY_SHA256 = hashlib.sha256(b"").hexdigest()
BUCKET_PATTERN = re.compile(r"[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
ACCOUNT_PATTERN = re.compile(r"[a-f0-9]{32}")
TOKEN_PATTERN = re.compile(r"[a-f0-9]{32}")

SEED_REFRESH_MIN_COVERAGE = 0.80
MAX_SEED_AGE = timedelta(days=7)
SHUTDOWN_TIMEOUT_SECONDS = 3.0
SHUTDOWN_PUBLISH_TIMEOUT_SECONDS = 60.0

ZIP_LOCAL_HEADER_MAGIC = b"PK\x03\x04"
ZIP_LOCAL_HEADER_BYTES = 30
ZIP_CENTRAL_HEADER_BYTES = 46
ZIP_EOCD_MARGIN_BYTES = 256
ZIP_FIXED_DATE_TIME = (2026, 1, 1, 0, 0, 0)

STREAM_CHUNK_BYTES = 64 * 1024
HTTP_TIMEOUT_SECONDS = 30
POOL_SIZE = 16
CIRCUIT_BREAKER_THRESHOLD = 5
RETRYABLE_STATUSES = frozenset({408, 429, 500, 502, 503, 504})
AUTH_ERROR_STATUSES = frozenset({401, 403})
STRIPPED_DAEMON_ENV_KEYS = frozenset({"GH_TOKEN", "GITHUB_TOKEN"})


def open_http_connection(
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
            host, port, timeout=timeout, context=ssl_context
        )
    return http.client.HTTPConnection(host, port, timeout=timeout)


def validate_r2_config(
    bucket: str,
    account: str,
    access_key: str,
    secret_key: str,
    *,
    require_dev_bucket: bool = False,
    label: str = "R2 CI cache",
) -> None:
    if require_dev_bucket:
        if not bucket.endswith("-dev") or not BUCKET_PATTERN.fullmatch(bucket):
            raise ValueError(f"{label} requires the repository development bucket (-dev)")
    elif not BUCKET_PATTERN.fullmatch(bucket):
        raise ValueError(f"{label} requires a valid R2 bucket name")
    if not ACCOUNT_PATTERN.fullmatch(account):
        raise ValueError(f"{label} requires a valid 32-hex R2 account ID")
    if not access_key or not secret_key:
        raise ValueError(f"{label} requires repository R2 credentials")


def parse_http_datetime(value: str | None) -> datetime | None:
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


def parse_content_length(headers: dict[str, str]) -> int | None:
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


def drain_response_if_small(
    resp: http.client.HTTPResponse, limit: int = 64 * 1024
) -> tuple[bytes, bool]:
    data = resp.read(limit + 1)
    if len(data) > limit:
        return b"", False
    return data, resp.isclosed() and not resp.will_close


def pread_exact(fd: int, size: int, offset: int) -> bytes:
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


def index_seed_archive(
    file_obj: BinaryIO,
    archive_size: int,
    *,
    key_validator: Callable[[str], bool],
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
                or not key_validator(info.filename)
                or info.filename in entries
                or info.file_size < 0
                or info.compress_size != info.file_size
                or info.file_size > max_entry_bytes
                or info.header_offset < 0
                or info.header_offset + ZIP_LOCAL_HEADER_BYTES > archive_size
            ):
                raise ValueError("invalid seed archive entry")
            local_hdr = pread_exact(fd, ZIP_LOCAL_HEADER_BYTES, info.header_offset)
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
                chunk = pread_exact(fd, min(remaining, STREAM_CHUNK_BYTES), pos)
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
        require_dev_bucket: bool = False,
        label: str = "R2 CI cache",
    ) -> None:
        validate_r2_config(
            bucket,
            account,
            access_key,
            secret_key,
            require_dev_bucket=require_dev_bucket,
            label=label,
        )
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
        return open_http_connection(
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
                declared = parse_content_length(resp_headers)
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
                # Stale keep-alive sockets fail immediately; do not double wait time on timeouts.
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
                    declared = parse_content_length(resp_headers)
                    if declared is None:
                        raise http.client.HTTPException("missing Content-Length")
                    if declared > max_bytes:
                        raise ValueError("object exceeds maximum size")
                    conn = attempt_conn
                    resp = attempt_resp
                    keep_open = True
                    break
                _, reusable = drain_response_if_small(attempt_resp)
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
                _, reusable = drain_response_if_small(resp)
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


class SeedArchive:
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

    def read_entry_with_crc(self, key: str) -> tuple[bytes, int] | None:
        meta = self.entries.get(key)
        if meta is None:
            return None
        offset, size, expected_crc = meta
        with self._lock:
            if self._closing or self._closed:
                return None
            self._active_readers += 1
        try:
            data = pread_exact(self._fd, size, offset)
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

    def read_entry(self, key: str) -> bytes | None:
        result = self.read_entry_with_crc(key)
        return None if result is None else result[0]

    def close(self) -> None:
        with self._lock:
            self._closing = True
            if self._active_readers == 0 and not self._closed:
                self._closed = True
                with contextlib.suppress(OSError):
                    self._file_obj.close()


class HotEntrySeedStore:
    """Fail-open background-loaded ZIP_STORED L1 hot-entry seed with drift- and age-gated refresh."""

    def __init__(
        self,
        client: R2Client,
        *,
        seed_key: str | None,
        writer: bool,
        key_validator: Callable[[str], bool],
        max_entry_bytes: int,
        max_archive_bytes: int,
        min_coverage: float = SEED_REFRESH_MIN_COVERAGE,
        max_age: timedelta = MAX_SEED_AGE,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        if writer and not seed_key:
            raise ValueError("seed writer requires a resolved seed key")
        self._client = client
        self.seed_key = seed_key
        self.writer = writer
        self._key_validator = key_validator
        self.max_entry_bytes = max_entry_bytes
        self.max_archive_bytes = max_archive_bytes
        self.min_coverage = min_coverage
        self.max_age = max_age
        self._now_fn = now_fn or (lambda: datetime.now(timezone.utc))
        self._lock = threading.Lock()
        self._finalize_lock = threading.Lock()
        self._shutdown_event = threading.Event()
        self._loader_thread: threading.Thread | None = None
        self._archive: SeedArchive | None = None
        self._state = "disabled" if seed_key is None else "loading"
        if seed_key is None:
            self._refresh_status = "disabled"
        elif not writer:
            self._refresh_status = "skipped_not_writer"
        else:
            self._refresh_status = "pending"
        self._observed_eligible_keys: set[str] = set()
        self._staged_entries: dict[str, tuple[int, int, int]] = {}
        self._staging_file: BinaryIO | None = None
        self._staging_bytes = 0
        self._staging_limit = max_archive_bytes * 2
        self._refresh_entries = 0
        self._refresh_bytes = 0
        self._finalized = False
        self._in_finalize = False
        self._closed = False

    def start(self) -> None:
        if self.seed_key is None:
            return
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
        assert self.seed_key is not None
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
                last_modified = parse_http_datetime(resp_headers.get("last-modified"))
            if self._shutdown_event.is_set():
                return
            try:
                entries = index_seed_archive(
                    tmp_file,
                    total,
                    key_validator=self._key_validator,
                    max_entry_bytes=self.max_entry_bytes,
                    max_archive_bytes=self.max_archive_bytes,
                    abort_event=self._shutdown_event,
                )
            except InterruptedError:
                return
            except (zipfile.BadZipFile, ValueError, struct.error, OSError):
                self._set_load_state("corrupt")
                return
            archive = SeedArchive(tmp_file, entries, last_modified)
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

    def read_with_crc(self, key: str) -> tuple[bytes, int] | None:
        with self._lock:
            archive = self._archive
        if archive is None:
            return None
        result = archive.read_entry_with_crc(key)
        if result is None:
            return None
        if self.writer:
            with self._lock:
                if not self._finalized and not self._closed:
                    self._observed_eligible_keys.add(key)
        return result

    def read(self, key: str) -> bytes | None:
        result = self.read_with_crc(key)
        return None if result is None else result[0]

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
            if self.seed_key is None:
                self._refresh_status = "disabled"
                return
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

            assert self.seed_key is not None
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
                        data = archive.read_entry(key)
                    elif source == "staging" and staging_fd is not None:
                        offset, staged_size, expected_crc = staged[key]
                        try:
                            raw = pread_exact(staging_fd, staged_size, offset)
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
            if written == 0:
                with self._lock:
                    self._refresh_status = "skipped_empty"
                return
            if zip_size > self.max_archive_bytes:
                with self._lock:
                    self._refresh_status = "failed"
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

            put_status = self._client.put_file(
                self.seed_key,
                out_file,
                zip_size,
                hasher.hexdigest(),
                if_none_match=False,
            )
            with self._lock:
                if put_status in (200, 201, 204):
                    self._refresh_status = "published"
                    self._refresh_entries = written
                    self._refresh_bytes = zip_size
                else:
                    self._refresh_status = "failed"
        except (http.client.HTTPException, OSError, ValueError, zipfile.BadZipFile):
            with self._lock:
                self._refresh_status = "failed"
        finally:
            if out_file is not None:
                with contextlib.suppress(OSError):
                    out_file.close()
            archive_to_close: SeedArchive | None = None
            staging_to_close: BinaryIO | None = None
            with self._lock:
                self._in_finalize = False
                if self._closed:
                    archive_to_close = self._archive
                    self._archive = None
                    staging_to_close = self._staging_file
                    self._staging_file = None
                    self._staged_entries.clear()
            if archive_to_close is not None:
                archive_to_close.close()
            if staging_to_close is not None:
                with contextlib.suppress(OSError):
                    staging_to_close.close()

    def snapshot_stats(self) -> dict[str, int | str]:
        with self._lock:
            return {
                "seed_state": self._state,
                "seed_entries": len(self._archive.entries) if self._archive is not None else 0,
                "seed_refresh": self._refresh_status,
                "seed_refresh_entries": self._refresh_entries,
                "seed_refresh_bytes": self._refresh_bytes,
            }

    def close(self) -> None:
        self._shutdown_event.set()
        thread = self._loader_thread
        if thread is not None and thread.is_alive():
            thread.join(timeout=0.5)
        archive_to_close: SeedArchive | None = None
        staging_to_close: BinaryIO | None = None
        with self._lock:
            self._closed = True
            if not self._in_finalize:
                archive_to_close = self._archive
                self._archive = None
                staging_to_close = self._staging_file
                self._staging_file = None
                self._staged_entries.clear()
        if archive_to_close is not None:
            archive_to_close.close()
        if staging_to_close is not None:
            with contextlib.suppress(OSError):
                staging_to_close.close()


def terminate_proc(proc: subprocess.Popen[bytes]) -> None:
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


def write_control_file_atomic(control_file: Path, payload: dict[str, object]) -> None:
    control_file.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = control_file.with_name(f".{control_file.name}.{os.getpid()}.tmp")
    tmp_path.unlink(missing_ok=True)
    fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    moved = False
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as out:
            json.dump(payload, out)
        os.replace(tmp_path, control_file)
        moved = True
    finally:
        if not moved:
            tmp_path.unlink(missing_ok=True)


def serve_until_signal(
    server: ThreadingHTTPServer,
    control_file: Path,
    payload: dict[str, object],
) -> int:
    wake_r, wake_w = os.pipe()
    os.set_blocking(wake_w, False)
    shutdown_watcher: threading.Thread | None = None
    try:
        def handle_term(_signum: int, _frame: object) -> None:
            with contextlib.suppress(OSError):
                os.write(wake_w, b"T")

        signal.signal(signal.SIGTERM, handle_term)
        signal.signal(signal.SIGINT, handle_term)
        write_control_file_atomic(control_file, payload)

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


def spawn_detached_proxy(
    script_path: Path,
    command: str,
    control_file: Path,
    *,
    parse_control: Callable[[object], T | None],
    health_path_fn: Callable[[T], str],
    port_fn: Callable[[T], int],
    deadline_seconds: float = 5.0,
) -> tuple[subprocess.Popen[bytes] | None, T | None, str | None]:
    control_file.unlink(missing_ok=True)
    child_env = {k: v for k, v in os.environ.items() if k not in STRIPPED_DAEMON_ENV_KEYS}
    proc = subprocess.Popen(
        [
            sys.executable,
            "-I",
            str(script_path.resolve()),
            command,
            "--control-file",
            str(control_file),
        ],
        env=child_env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        start_new_session=True,
    )
    deadline = time.monotonic() + deadline_seconds
    info: object = None
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            control_file.unlink(missing_ok=True)
            return None, None, "exited"
        if control_file.is_file():
            with contextlib.suppress(OSError, UnicodeDecodeError, json.JSONDecodeError):
                info = json.loads(control_file.read_text(encoding="utf-8"))
                break
        time.sleep(0.05)

    parsed = parse_control(info)
    if parsed is None:
        terminate_proc(proc)
        control_file.unlink(missing_ok=True)
        return None, None, "timeout"

    port = port_fn(parsed)
    health_path = health_path_fn(parsed)
    healthy = False
    while True:
        if proc.poll() is not None:
            break
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=1.0)
        try:
            with contextlib.suppress(http.client.HTTPException, OSError):
                conn.request("GET", health_path)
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
        terminate_proc(proc)
        control_file.unlink(missing_ok=True)
        return None, None, "unhealthy"
    return proc, parsed, None


def shutdown_proxy_via_control(
    port: int,
    pid: int,
    control_file: Path,
    shutdown_path: str,
    *,
    timeout: float,
) -> dict[str, int | str] | None:
    stats: dict[str, int | str] | None = None
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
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
    return stats
