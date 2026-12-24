"""Zero-dependency R2 CI cache proxy for Android Gradle Build Cache and Maven Central.

Shares immutable, per-entry Gradle Build Cache artifacts and pull-through Maven
Central artifacts across trusted PR, merge_group, and main runs under the
development bucket's 14-day android-gradle-dependencies/ lifecycle prefix,
matching setup-r2-sccache's trust boundary without exposing R2 credentials to
Gradle or test subprocesses.
"""

import argparse
from collections.abc import Callable, Iterator
import contextlib
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
import hashlib
import hmac
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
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
from urllib.parse import quote, urljoin, urlsplit
import zipfile
import zlib

BUCKET_PATTERN = re.compile(r"[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
ACCOUNT_PATTERN = re.compile(r"[a-f0-9]{32}")
TOKEN_PATTERN = re.compile(r"[a-f0-9]{32}")
GRADLE_KEY_PATTERN = re.compile(r"[a-f0-9]{32,64}")
MAVEN_SEGMENT_PATTERN = re.compile(r"[A-Za-z0-9._+-]{1,255}")

GRADLE_PREFIX = "android-gradle-dependencies/gradle-cache-v1"
GRADLE_SEED_PREFIX = "android-gradle-dependencies/gradle-cache-seed-v1"
MAVEN_PREFIX = "android-gradle-dependencies/maven-central-v1"
GRADLE_SEED_WRITER_JOBS = frozenset(
    {
        "app-jvm-tests",
        "instrumentation",
        "module-tests",
        "lint",
        "release-smoke-apk",
        "release-smoke-aab",
    }
)
GRADLE_SEED_SHARDED_JOBS = frozenset(
    {
        "app-jvm-tests",
        "instrumentation",
    }
)
GRADLE_SEED_READER_ALIASES = {
    "capture": "instrumentation",
}
MAVEN_UPSTREAM_URLS = (
    "https://repo.maven.apache.org/maven2",
    "https://maven-central.storage-download.googleapis.com/maven2",
)
MAVEN_CHECKSUM_SUFFIXES = (
    (".sha1", "sha1"),
    (".sha256", "sha256"),
    (".sha512", "sha512"),
    (".md5", "md5"),
)

MAX_GRADLE_ENTRY_BYTES = 128 * 1024 * 1024
MAX_SEED_ENTRY_BYTES = 2 * 1024 * 1024
MAX_SEED_ARCHIVE_BYTES = 128 * 1024 * 1024
SEED_REFRESH_MIN_COVERAGE = 0.80
MAX_SEED_AGE = timedelta(days=7)
SHUTDOWN_TIMEOUT_SECONDS = 3.0
SHUTDOWN_PUBLISH_TIMEOUT_SECONDS = 60.0
ZIP_LOCAL_HEADER_MAGIC = b"PK\x03\x04"
ZIP_LOCAL_HEADER_BYTES = 30
ZIP_CENTRAL_HEADER_BYTES = 46
ZIP_EOCD_MARGIN_BYTES = 256
ZIP_FIXED_DATE_TIME = (2026, 1, 1, 0, 0, 0)
MAX_MAVEN_ENTRY_BYTES = 512 * 1024 * 1024
MAX_DRAIN_BYTES = 512 * 1024 * 1024
MAX_MAVEN_PATH_LEN = 1024
MAX_MODULE_METADATA_BYTES = 1024 * 1024
STREAM_CHUNK_BYTES = 64 * 1024
HTTP_TIMEOUT_SECONDS = 30
POOL_SIZE = 16
CIRCUIT_BREAKER_THRESHOLD = 5
RETRYABLE_STATUSES = frozenset({408, 429, 500, 502, 503, 504})
REDIRECT_STATUSES = frozenset({301, 302, 303, 307, 308})
MAX_UPSTREAM_REDIRECTS = 5
UPSTREAM_USER_AGENT = "okou-android-ci-cache/1.0"
AUTH_ERROR_STATUSES = frozenset({401, 403})
EMPTY_SHA256 = hashlib.sha256(b"").hexdigest()


def _open_http_connection(
    scheme: str,
    host: str,
    port: int | None,
    *,
    timeout: float,
    ssl_context: ssl.SSLContext | None,
) -> http.client.HTTPConnection:
    if scheme == "https":
        # Python 3.11+ with explicit ssl.create_default_context() verifies certificates and hostnames.
        return http.client.HTTPSConnection(  # nosemgrep: python.lang.security.audit.httpsconnection-detected.httpsconnection-detected
            host, port, timeout=timeout, context=ssl_context
        )
    return http.client.HTTPConnection(host, port, timeout=timeout)


def default_gradle_user_home() -> Path:
    raw = os.environ.get("GRADLE_USER_HOME", "").strip()
    return Path(raw) if raw else (Path.home() / ".gradle")


def is_dependency_seed_writer() -> bool:
    return (
        os.getenv("GITHUB_EVENT_NAME") == "push"
        and os.getenv("GITHUB_REF") == "refs/heads/main"
        and os.getenv("GITHUB_JOB") == "instrumentation"
        and os.getenv("SHARD_INDEX") == "0"
    )


def is_gradle_remote_cache_push_enabled() -> bool:
    return os.getenv("SHARD_INDEX", "").strip() in ("", "0")


def resolve_gradle_seed_family() -> str | None:
    job = os.getenv("GITHUB_JOB", "").strip()
    if job in GRADLE_SEED_WRITER_JOBS:
        return job
    return GRADLE_SEED_READER_ALIASES.get(job)


def is_gradle_seed_writer() -> bool:
    if (
        os.getenv("GITHUB_EVENT_NAME") != "push"
        or os.getenv("GITHUB_REF") != "refs/heads/main"
    ):
        return False
    job = os.getenv("GITHUB_JOB", "").strip()
    if job not in GRADLE_SEED_WRITER_JOBS:
        return False
    shard = os.getenv("SHARD_INDEX", "").strip()
    if job in GRADLE_SEED_SHARDED_JOBS:
        if shard != "0":
            return False
    elif shard not in ("", "0"):
        return False
    repo = os.getenv("GITHUB_REPOSITORY", "").strip()
    workflow_ref = os.getenv("GITHUB_WORKFLOW_REF", "").strip()
    return bool(repo) and workflow_ref.startswith(f"{repo}/.github/workflows/android.yml@")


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
                or not GRADLE_KEY_PATTERN.fullmatch(info.filename)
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


def validate_maven_relpath(raw_segments: list[str]) -> str | None:
    if not raw_segments:
        return None
    for seg in raw_segments:
        if seg in ("", ".", "..") or not MAVEN_SEGMENT_PATTERN.fullmatch(seg):
            return None
    relpath = "/".join(raw_segments)
    if len(relpath) > MAX_MAVEN_PATH_LEN:
        return None
    return relpath


def is_cacheable_maven_path(relpath: str) -> bool:
    parts = relpath.split("/")
    filename = parts[-1]
    if filename == "maven-metadata.xml" or filename.startswith("maven-metadata.xml."):
        return False
    return not (len(parts) >= 2 and parts[-2].upper().endswith("-SNAPSHOT"))


def _resolve_redirect_target(
    origin_scheme: str,
    origin_host: str,
    current_url: str,
    location: str,
) -> tuple[str, str, int | None, str] | None:
    raw_loc = location.strip()
    if not raw_loc:
        return None
    target_url = urljoin(current_url, raw_loc)
    parsed = urlsplit(target_url)
    if not parsed.hostname or parsed.username or parsed.password:
        return None
    if origin_scheme == "https":
        if parsed.scheme != "https":
            return None
        host_lower = parsed.hostname.lower().rstrip(".")
        if host_lower == "localhost" or host_lower.endswith((".localhost", ".local", ".internal")):
            return None
        try:
            ip = ipaddress.ip_address(host_lower)
        except ValueError:
            pass
        else:
            if not ip.is_global:
                return None
    else:
        if parsed.scheme != "http" or parsed.hostname != origin_host:
            return None
    req_path = parsed.path or "/"
    if parsed.query:
        req_path = f"{req_path}?{parsed.query}"
    return parsed.scheme, parsed.hostname, parsed.port, req_path


def _maven_content_type(relpath: str) -> str:
    lower = relpath.lower()
    if lower.endswith((".sha1", ".sha256", ".sha512", ".md5", ".asc")):
        return "text/plain"
    if lower.endswith((".pom", ".xml")):
        return "application/xml"
    if lower.endswith(".module"):
        return "application/json"
    return "application/octet-stream"


def _find_unique_local_file(
    version_dir: Path, resolved_root: Path, filename: str
) -> tuple[str, Path | None]:
    matches: list[Path] = []
    for entry in version_dir.iterdir():
        if entry.is_symlink() or not entry.is_dir():
            continue
        candidate = entry / filename
        if not os.path.lexists(candidate):
            continue
        if candidate.is_symlink() or not candidate.is_file():
            return "invalid", None
        if not candidate.resolve(strict=True).is_relative_to(resolved_root):
            return "invalid", None
        matches.append(candidate)
        if len(matches) > 1:
            return "invalid", None
    if len(matches) == 1:
        return "found", matches[0]
    return "missing", None


def _resolve_module_local_name(
    version_dir: Path, resolved_root: Path, artifact: str, version: str, base_name: str
) -> str | None:
    module_filename = f"{artifact}-{version}.module"
    if base_name == module_filename:
        return None
    state, module_path = _find_unique_local_file(version_dir, resolved_root, module_filename)
    if state != "found" or module_path is None:
        return None
    try:
        with module_path.open("rb") as source:
            raw = source.read(MAX_MODULE_METADATA_BYTES + 1)
    except OSError:
        return None
    if len(raw) > MAX_MODULE_METADATA_BYTES:
        return None
    try:
        metadata = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return None
    if not isinstance(metadata, dict):
        return None
    variants = metadata.get("variants")
    if not isinstance(variants, list):
        return None
    mapped_names: set[str] = set()
    for variant in variants:
        if not isinstance(variant, dict):
            continue
        files = variant.get("files")
        if not isinstance(files, list):
            continue
        for file_entry in files:
            if not isinstance(file_entry, dict) or file_entry.get("url") != base_name:
                continue
            name = file_entry.get("name")
            if (
                not isinstance(name, str)
                or name in ("", ".", "..")
                or not MAVEN_SEGMENT_PATTERN.fullmatch(name)
            ):
                return None
            mapped_names.add(name)
    if len(mapped_names) != 1:
        return None
    local_name = next(iter(mapped_names))
    return None if local_name == base_name else local_name


def resolve_local_gradle_artifact(
    files_root: Path | None, relpath: str
) -> tuple[Path, str | None] | None:
    if files_root is None or not is_cacheable_maven_path(relpath):
        return None
    parts = relpath.split("/")
    if len(parts) < 4:
        return None
    filename = parts[-1]
    version = parts[-2]
    artifact = parts[-3]
    group = ".".join(parts[:-3])
    base_name = filename
    hash_alg: str | None = None
    for suffix, alg in MAVEN_CHECKSUM_SUFFIXES:
        if filename.endswith(suffix):
            base_name = filename[: -len(suffix)]
            hash_alg = alg
            break
    if not base_name:
        return None
    try:
        if files_root.is_symlink() or not files_root.is_dir():
            return None
        resolved_root = files_root.resolve(strict=True)
        version_dir = files_root / group / artifact / version
        if version_dir.is_symlink() or not version_dir.is_dir():
            return None
        if not version_dir.resolve(strict=True).is_relative_to(resolved_root):
            return None
        state, matched = _find_unique_local_file(version_dir, resolved_root, base_name)
        if state == "found" and matched is not None:
            return matched, hash_alg
        if state != "missing":
            return None
        # KMP Android artifacts publish a distinct Gradle Module Metadata `name` (e.g. coil.aar)
        # while requesting the Maven `url` (e.g. coil-android-3.6.3.aar).
        local_name = _resolve_module_local_name(
            version_dir, resolved_root, artifact, version, base_name
        )
        if local_name is None:
            return None
        state, matched = _find_unique_local_file(version_dir, resolved_root, local_name)
    except OSError:
        return None
    if state != "found" or matched is None:
        return None
    return matched, hash_alg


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


def _drain_response_if_small(resp: http.client.HTTPResponse, limit: int = 64 * 1024) -> tuple[bytes, bool]:
    data = resp.read(limit + 1)
    if len(data) > limit:
        return b"", False
    return data, resp.isclosed() and not resp.will_close


def validate_r2_config(bucket: str, account: str, access_key: str, secret_key: str) -> None:
    if not bucket.endswith("-dev") or not BUCKET_PATTERN.fullmatch(bucket):
        raise ValueError("Android R2 cache requires the repository development bucket (-dev)")
    if not ACCOUNT_PATTERN.fullmatch(account):
        raise ValueError("Android R2 cache requires a valid 32-hex R2 account ID")
    if not access_key or not secret_key:
        raise ValueError("Android R2 cache requires repository R2 credentials")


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
                content_length = resp_headers.get("content-length")
                declared: int | None = None
                if content_length is not None:
                    try:
                        declared = int(content_length)
                    except ValueError as exc:
                        raise http.client.HTTPException("invalid Content-Length") from exc
                    if declared < 0:
                        raise http.client.HTTPException("negative Content-Length")
                    if declared > max_response_bytes:
                        raise ValueError("object exceeds maximum size")
                data = resp.read(max_response_bytes + 1)
                if len(data) > max_response_bytes:
                    raise ValueError("object exceeds maximum size")
                if status == 200 and declared is not None and len(data) != declared:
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
        self, key: str, *, max_bytes: int
    ) -> tuple[int, dict[str, str], bytes]:
        return self._request("GET", key, max_response_bytes=max_bytes)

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


class UpstreamMavenClient:
    """Pull-through HTTPS client for Maven Central with mirror fallback on 429/5xx."""

    def __init__(
        self,
        upstream_urls: tuple[str, ...] = MAVEN_UPSTREAM_URLS,
        *,
        timeout: float = HTTP_TIMEOUT_SECONDS,
    ) -> None:
        if not upstream_urls:
            raise ValueError("at least one upstream Maven URL is required")
        parsed_upstreams: list[tuple[str, str, int | None, str]] = []
        for url in upstream_urls:
            parsed = urlsplit(url.rstrip("/"))
            if parsed.scheme not in ("http", "https") or not parsed.hostname:
                raise ValueError("invalid upstream Maven URL")
            parsed_upstreams.append((parsed.scheme, parsed.hostname, parsed.port, parsed.path.rstrip("/")))
        self._upstreams = tuple(parsed_upstreams)
        self.timeout = timeout
        self._ssl_context = ssl.create_default_context()

    def _request_path(self, base_path: str, relpath: str) -> str:
        quoted = quote(relpath, safe="/-_.~+")
        return f"{base_path}/{quoted}" if base_path else f"/{quoted}"

    def _request_with_redirects(
        self,
        method: str,
        origin_scheme: str,
        origin_host: str,
        origin_port: int | None,
        initial_path: str,
    ) -> tuple[
        int,
        dict[str, str],
        http.client.HTTPConnection | None,
        http.client.HTTPResponse | None,
    ]:
        scheme, host, port, req_path = origin_scheme, origin_host, origin_port, initial_path
        for hop in range(MAX_UPSTREAM_REDIRECTS + 1):
            host_part = f"[{host}]" if ":" in host else host
            netloc = f"{host_part}:{port}" if port is not None else host_part
            current_url = f"{scheme}://{netloc}{req_path}"
            conn = _open_http_connection(
                scheme,
                host,
                port,
                timeout=self.timeout,
                ssl_context=self._ssl_context if scheme == "https" else None,
            )
            keep_open = False
            try:
                conn.request(
                    method,
                    req_path,
                    headers={
                        "Connection": "close",
                        "Accept-Encoding": "identity",
                        "User-Agent": UPSTREAM_USER_AGENT,
                    },
                )
                resp = conn.getresponse()
                status = resp.status
                resp_headers = {k.lower(): v for k, v in resp.getheaders()}
                if status in REDIRECT_STATUSES:
                    location = resp_headers.get("location")
                    if hop >= MAX_UPSTREAM_REDIRECTS or not location:
                        return 502, {}, None, None
                    target = _resolve_redirect_target(
                        origin_scheme, origin_host, current_url, location
                    )
                    if target is None:
                        return 502, {}, None, None
                    scheme, host, port, req_path = target
                    continue
                if 300 <= status < 400:
                    return 502, {}, None, None
                if status == 200 and method == "GET":
                    keep_open = True
                    return 200, resp_headers, conn, resp
                if method == "HEAD":
                    resp.read()
                else:
                    resp.read(64 * 1024)
                return status, resp_headers, None, None
            finally:
                if not keep_open:
                    with contextlib.suppress(OSError):
                        conn.close()
        return 502, {}, None, None

    def head(self, relpath: str) -> tuple[int, dict[str, str]]:
        last_status = 502
        for scheme, host, port, base_path in self._upstreams:
            try:
                status, resp_headers, _, _ = self._request_with_redirects(
                    "HEAD", scheme, host, port, self._request_path(base_path, relpath)
                )
                if status == 200:
                    _parse_content_length(resp_headers)
                    return 200, resp_headers
                if status == 404:
                    return 404, {}
                if status in RETRYABLE_STATUSES:
                    last_status = status
                    continue
                return status, {}
            except (http.client.HTTPException, OSError):
                last_status = 502
                continue
        return last_status, {}

    def fetch_to_tempfile(
        self, relpath: str, *, max_bytes: int = MAX_MAVEN_ENTRY_BYTES
    ) -> tuple[int, BinaryIO | None, int, str | None, dict[str, str]]:
        last_status = 502
        for scheme, host, port, base_path in self._upstreams:
            conn: http.client.HTTPConnection | None = None
            temp_file: BinaryIO | None = None
            try:
                status, resp_headers, conn, resp = self._request_with_redirects(
                    "GET", scheme, host, port, self._request_path(base_path, relpath)
                )
                if status == 404:
                    return 404, None, 0, None, {}
                if status in RETRYABLE_STATUSES:
                    last_status = status
                    continue
                if status != 200 or resp is None:
                    return status, None, 0, None, {}
                declared = _parse_content_length(resp_headers)
                if declared is not None and declared > max_bytes:
                    return 502, None, 0, None, {}
                temp_file = tempfile.TemporaryFile()
                hasher = hashlib.sha256()
                total = 0
                oversized = False
                while True:
                    chunk = resp.read(STREAM_CHUNK_BYTES)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > max_bytes:
                        oversized = True
                        break
                    temp_file.write(chunk)
                    hasher.update(chunk)
                if oversized:
                    temp_file.close()
                    temp_file = None
                    return 502, None, 0, None, {}
                if declared is not None and total != declared:
                    temp_file.close()
                    temp_file = None
                    last_status = 502
                    continue
                temp_file.seek(0)
                returned = temp_file
                temp_file = None
                return 200, returned, total, hasher.hexdigest(), resp_headers
            except (http.client.HTTPException, OSError):
                last_status = 502
                continue
            finally:
                if temp_file is not None:
                    temp_file.close()
                if conn is not None:
                    with contextlib.suppress(OSError):
                        conn.close()
        return last_status, None, 0, None, {}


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

    def read_entry(self, key: str) -> bytes | None:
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
            return data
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


class GradleSeedStore:
    """Fail-open background-loaded ZIP_STORED L1 hot-entry seed with drift-gated main refresh."""

    def __init__(
        self,
        client: R2Client,
        *,
        family: str | None,
        writer: bool,
        max_entry_bytes: int = MAX_SEED_ENTRY_BYTES,
        max_archive_bytes: int = MAX_SEED_ARCHIVE_BYTES,
        min_coverage: float = SEED_REFRESH_MIN_COVERAGE,
        max_age: timedelta = MAX_SEED_AGE,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        if writer and not family:
            raise ValueError("Gradle seed writer requires a resolved job family")
        self._client = client
        self.family = family
        self.seed_key = f"{GRADLE_SEED_PREFIX}/{family}.zip" if family else None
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
        self._state = "disabled" if family is None else "loading"
        if family is None:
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

    def read(self, key: str) -> bytes | None:
        with self._lock:
            archive = self._archive
        if archive is None:
            return None
        data = archive.read_entry(key)
        if data is None:
            return None
        if self.writer:
            with self._lock:
                if not self._finalized and not self._closed:
                    self._observed_eligible_keys.add(key)
        return data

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
            if self.family is None:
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

            if state in ("missing", "corrupt", "oversized"):
                should_refresh = True
            elif state == "ready" and archive is not None:
                age_stale = (
                    archive.last_modified is None
                    or (self._now_fn() - archive.last_modified) >= self.max_age
                )
                covered = sum(1 for key in observed if key in archive.entries)
                coverage = covered / len(observed)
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
            out_file = tempfile.TemporaryFile()
            cd_bytes = 0
            written = 0
            with zipfile.ZipFile(
                out_file, mode="w", compression=zipfile.ZIP_STORED, allowZip64=True
            ) as zf:
                for size, key, source in candidates:
                    key_len = len(key.encode("utf-8"))
                    projected = (
                        out_file.tell()
                        + ZIP_LOCAL_HEADER_BYTES
                        + key_len
                        + size
                        + cd_bytes
                        + ZIP_CENTRAL_HEADER_BYTES
                        + key_len
                        + ZIP_EOCD_MARGIN_BYTES
                    )
                    if projected > self.max_archive_bytes:
                        continue
                    data: bytes | None = None
                    if source == "archive" and archive is not None:
                        data = archive.read_entry(key)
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
                    cd_bytes += ZIP_CENTRAL_HEADER_BYTES + key_len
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
            payload_sha256 = hashlib.file_digest(out_file, "sha256").hexdigest()
            out_file.seek(0)
            put_status = self._client.put_file(
                self.seed_key,
                out_file,
                zip_size,
                payload_sha256,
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
            close_staging: BinaryIO | None = None
            with self._lock:
                self._in_finalize = False
                if self._closed and self._staging_file is not None:
                    close_staging = self._staging_file
                    self._staging_file = None
                    self._staged_entries.clear()
            if close_staging is not None:
                with contextlib.suppress(OSError):
                    close_staging.close()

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
        with self._lock:
            self._closed = True
            archive = self._archive
            self._archive = None
            staging: BinaryIO | None = None
            if not self._in_finalize:
                staging = self._staging_file
                self._staging_file = None
                self._staged_entries.clear()
        if archive is not None:
            archive.close()
        if staging is not None:
            with contextlib.suppress(OSError):
                staging.close()


def client_from_env() -> R2Client:
    return R2Client(
        os.environ.get("R2_BUCKET_NAME", ""),
        os.environ.get("R2_ACCOUNT_ID", ""),
        os.environ.get("AWS_ACCESS_KEY_ID", ""),
        os.environ.get("AWS_SECRET_ACCESS_KEY", ""),
    )


class GradleCacheProxyServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        server_address: tuple[str, int],
        client: R2Client,
        token: str,
        *,
        gradle_user_home: Path | None = None,
        maven_upstreams: tuple[str, ...] = MAVEN_UPSTREAM_URLS,
        maven_timeout: float = HTTP_TIMEOUT_SECONDS,
        seed_family: str | None = None,
        seed_writer: bool = False,
        seed_max_entry_bytes: int = MAX_SEED_ENTRY_BYTES,
        seed_max_archive_bytes: int = MAX_SEED_ARCHIVE_BYTES,
        seed_min_coverage: float = SEED_REFRESH_MIN_COVERAGE,
        seed_max_age: timedelta = MAX_SEED_AGE,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        self.r2_client = client
        self.token = token
        self.local_files_root = (
            (gradle_user_home if gradle_user_home is not None else default_gradle_user_home())
            / "caches"
            / "modules-2"
            / "files-2.1"
        )
        self.maven_client = UpstreamMavenClient(maven_upstreams, timeout=maven_timeout)
        self.seed_store = GradleSeedStore(
            client,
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
        self._maven_locks_guard = threading.Lock()
        self._maven_inflight: dict[str, tuple[threading.Lock, int]] = {}
        self.stats = {
            "hits": 0,
            "seed_hits": 0,
            "seed_bytes_read": 0,
            "misses": 0,
            "puts": 0,
            "already_cached": 0,
            "skipped_oversized": 0,
            "short_circuited": 0,
            "errors": 0,
            "bytes_read": 0,
            "bytes_written": 0,
            "maven_local_hits": 0,
            "maven_r2_hits": 0,
            "maven_upstream_hits": 0,
            "maven_puts": 0,
            "maven_already_cached": 0,
            "maven_errors": 0,
            "maven_bytes_read": 0,
            "maven_bytes_written": 0,
        }
        super().__init__(server_address, GradleCacheRequestHandler)
        self.seed_store.start()

    @contextlib.contextmanager
    def maven_key_lock(self, relpath: str) -> Iterator[bool]:
        with self._maven_locks_guard:
            lock, count = self._maven_inflight.get(relpath, (None, 0))
            if lock is None:
                lock = threading.Lock()
            self._maven_inflight[relpath] = (lock, count + 1)
            acquired = lock.acquire(blocking=False)
            contended = (not acquired) or (count > 0)
        if not acquired:
            lock.acquire()
        try:
            yield contended
        finally:
            with self._maven_locks_guard:
                cur_lock, cur_count = self._maven_inflight[relpath]
                if cur_count <= 1:
                    del self._maven_inflight[relpath]
                else:
                    self._maven_inflight[relpath] = (cur_lock, cur_count - 1)
                lock.release()

    def bump(self, key: str, delta: int = 1) -> None:
        with self.stats_lock:
            self.stats[key] += delta

    def is_circuit_open(self) -> bool:
        with self.stats_lock:
            return self._circuit_open

    def record_upstream_success(self) -> None:
        with self.stats_lock:
            self._consecutive_errors = 0

    def record_upstream_error(self, *, immediate: bool = False) -> None:
        with self.stats_lock:
            self.stats["errors"] += 1
            self._consecutive_errors += 1
            if immediate or self._consecutive_errors >= CIRCUIT_BREAKER_THRESHOLD:
                self._circuit_open = True

    def snapshot_stats(self) -> dict[str, int | str]:
        with self.stats_lock:
            snap: dict[str, int | str] = dict(self.stats)
            snap["circuit_open"] = 1 if self._circuit_open else 0
        snap.update(self.seed_store.snapshot_stats())
        return snap

    def read_gradle_seed(self, key: str) -> bytes | None:
        return self.seed_store.read(key)

    def record_gradle_seed_candidate(self, key: str, data: bytes) -> None:
        self.seed_store.record_candidate(key, data)

    def finalize_seed(self, *, publish_seed: bool) -> None:
        self.seed_store.finalize(publish_seed=publish_seed, circuit_open=self.is_circuit_open())

    def server_close(self) -> None:
        try:
            super().server_close()
        finally:
            self.seed_store.close()
            self.r2_client.close()


class GradleCacheRequestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server: GradleCacheProxyServer  # type: ignore[assignment]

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
        omit_content_length: bool = False,
    ) -> None:
        self.send_response(status)
        if content_type and status != 204:
            self.send_header("Content-Type", content_type)
        if extra_headers:
            for name, value in extra_headers.items():
                self.send_header(name, value)
        if status != 204 and not omit_content_length:
            length = content_length if content_length is not None else len(body)
            self.send_header("Content-Length", str(length))
        if close:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        if not head_only and body and status != 204:
            self.wfile.write(body)
        self.wfile.flush()

    def _stream_file_response(
        self,
        file_obj: BinaryIO,
        size: int,
        *,
        content_type: str,
        head_only: bool,
        on_ready: Callable[[], None] | None = None,
    ) -> None:
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(size))
        if head_only or size == 0:
            if on_ready is not None:
                on_ready()
            self.end_headers()
            try:
                self.wfile.flush()
            except OSError:
                self.close_connection = True
            return
        self.end_headers()
        remaining = size
        while remaining > 0:
            chunk = file_obj.read(min(remaining, STREAM_CHUNK_BYTES))
            if not chunk:
                self.close_connection = True
                return
            remaining -= len(chunk)
            if remaining == 0 and on_ready is not None:
                on_ready()
            try:
                self.wfile.write(chunk)
            except OSError:
                self.close_connection = True
                return
        try:
            self.wfile.flush()
        except OSError:
            self.close_connection = True

    def _parse_route(self) -> tuple[str | None, str | None]:
        parsed = urlsplit(self.path)
        if not parsed.path.startswith("/"):
            return None, None
        raw_parts = parsed.path[1:].split("/")
        if not raw_parts or not hmac.compare_digest(raw_parts[0], self.server.token):
            return None, None
        if len(raw_parts) >= 3 and raw_parts[1] == "maven-central":
            if parsed.query:
                return None, None
            relpath = validate_maven_relpath(raw_parts[2:])
            if relpath is None:
                return None, None
            return "maven-central", relpath
        parts = [p for p in raw_parts if p]
        if len(parts) != 2:
            return None, None
        return "gradle", parts[1]

    def handle_expect_100(self) -> bool:
        if self.command == "PUT":
            kind, target = self._parse_route()
            if kind == "maven-central":
                self._send(405, close=True, extra_headers={"Allow": "GET, HEAD"})
                return False
            if kind != "gradle" or target is None or not GRADLE_KEY_PATTERN.fullmatch(target):
                self._send(404, close=True)
                return False
            if self.server.is_circuit_open():
                self.server.bump("short_circuited")
                self._send(204, close=True)
                return False
            te = self.headers.get("Transfer-Encoding", "").lower()
            if "chunked" not in te:
                cl_raw = self.headers.get("Content-Length")
                if cl_raw is not None:
                    try:
                        length = int(cl_raw)
                    except ValueError:
                        self.server.bump("errors")
                        self._send(204, close=True)
                        return False
                    if length < 0:
                        self.server.bump("errors")
                        self._send(204, close=True)
                        return False
                    if length > MAX_GRADLE_ENTRY_BYTES:
                        self.server.bump("skipped_oversized")
                        self._send(204, close=True)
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
        if length < 0:
            return None, False
        if length > limit:
            if length <= MAX_DRAIN_BYTES and self._drain_exact(length):
                return None, True
            return None, False
        data = self.rfile.read(length)
        if len(data) != length:
            return None, False
        return data, False

    def _try_serve_maven_from_local(self, relpath: str, *, head_only: bool) -> bool:
        resolved = resolve_local_gradle_artifact(self.server.local_files_root, relpath)
        if resolved is None:
            return False
        local_path, hash_alg = resolved
        headers_sent = False
        try:
            with local_path.open("rb") as source:
                if hash_alg is not None:
                    digest = hashlib.file_digest(source, hash_alg).hexdigest().encode("ascii")
                    self.server.bump("maven_local_hits")
                    if not head_only:
                        self.server.bump("maven_bytes_read", len(digest))
                    headers_sent = True
                    self._send(
                        200,
                        b"" if head_only else digest,
                        content_type="text/plain",
                        head_only=head_only,
                        content_length=len(digest),
                    )
                    return True
                size = os.fstat(source.fileno()).st_size

                def record_local_hit() -> None:
                    self.server.bump("maven_local_hits")
                    if not head_only:
                        self.server.bump("maven_bytes_read", size)

                headers_sent = True
                self._stream_file_response(
                    source,
                    size,
                    content_type=_maven_content_type(relpath),
                    head_only=head_only,
                    on_ready=record_local_hit,
                )
                return True
        except OSError:
            if headers_sent:
                self.close_connection = True
                return True
            return False

    def _try_serve_maven_from_r2(self, r2_key: str, relpath: str) -> bool:
        headers_sent = False
        try:
            with self.server.r2_client.open_object_stream(
                r2_key, max_bytes=MAX_MAVEN_ENTRY_BYTES
            ) as (status, declared, _, resp):
                if status == 404:
                    self.server.record_upstream_success()
                    return False
                if status != 200 or declared is None or resp is None:
                    self.server.record_upstream_error(immediate=status in AUTH_ERROR_STATUSES)
                    return False
                self.server.record_upstream_success()
                if declared == 0:
                    resp.read()
                else:
                    self.send_response(200)
                    self.send_header("Content-Type", _maven_content_type(relpath))
                    self.send_header("Content-Length", str(declared))
                    headers_sent = True
                    self.end_headers()
                    sent = 0
                    while sent < declared:
                        try:
                            chunk = resp.read(min(declared - sent, STREAM_CHUNK_BYTES))
                        except (http.client.HTTPException, OSError):
                            self.server.record_upstream_error()
                            self.close_connection = True
                            return True
                        if not chunk:
                            self.server.record_upstream_error()
                            self.close_connection = True
                            return True
                        sent += len(chunk)
                        if sent == declared:
                            self.server.bump("maven_r2_hits")
                            self.server.bump("maven_bytes_read", sent)
                        try:
                            self.wfile.write(chunk)
                        except OSError:
                            self.close_connection = True
                            return True
                    try:
                        self.wfile.flush()
                    except OSError:
                        self.close_connection = True
                        return True
                    return True
            self.server.bump("maven_r2_hits")
            headers_sent = True
            self._send(
                200,
                content_type=_maven_content_type(relpath),
                head_only=False,
                content_length=0,
            )
            return True
        except (http.client.HTTPException, OSError, ValueError):
            if headers_sent:
                self.close_connection = True
                return True
            self.server.record_upstream_error()
            return False

    def _store_maven_in_r2(self, r2_key: str, temp_file: BinaryIO, size: int, sha256: str) -> None:
        if self.server.is_circuit_open():
            return
        try:
            put_status = self.server.r2_client.put_file(
                r2_key, temp_file, size, sha256, if_none_match=True
            )
        except (http.client.HTTPException, OSError, ValueError):
            self.server.record_upstream_error()
            return
        if put_status in (200, 201, 204):
            self.server.record_upstream_success()
            self.server.bump("maven_puts")
            self.server.bump("maven_bytes_written", size)
        elif put_status == 412:
            self.server.record_upstream_success()
            self.server.bump("maven_already_cached")
        else:
            self.server.record_upstream_error(immediate=put_status in AUTH_ERROR_STATUSES)

    def _fetch_and_serve_maven_upstream(
        self, relpath: str, r2_key: str, *, cacheable: bool, head_only: bool
    ) -> None:
        if head_only:
            status, headers = self.server.maven_client.head(relpath)
            if status == 200:
                declared = None
                with contextlib.suppress(http.client.HTTPException):
                    declared = _parse_content_length(headers)
                self.server.bump("maven_upstream_hits")
                self._send(
                    200,
                    content_type=_maven_content_type(relpath),
                    head_only=True,
                    content_length=declared,
                    omit_content_length=declared is None,
                    close=declared is None,
                )
                return
            if status == 404:
                self._send(404, head_only=True)
                return
            self.server.bump("maven_errors")
            self._send(status, head_only=True)
            return

        status, temp_file, size, sha256, _ = self.server.maven_client.fetch_to_tempfile(
            relpath, max_bytes=MAX_MAVEN_ENTRY_BYTES
        )
        if status != 200 or temp_file is None or sha256 is None:
            if status != 404:
                self.server.bump("maven_errors")
            self._send(status)
            return
        try:
            if cacheable:
                self._store_maven_in_r2(r2_key, temp_file, size, sha256)
            temp_file.seek(0)
            self.server.bump("maven_upstream_hits")
            self._stream_file_response(
                temp_file,
                size,
                content_type=_maven_content_type(relpath),
                head_only=False,
                on_ready=lambda: self.server.bump("maven_bytes_read", size),
            )
        finally:
            temp_file.close()

    def _handle_maven_request(self, relpath: str, *, head_only: bool) -> None:
        if self._try_serve_maven_from_local(relpath, head_only=head_only):
            return
        if head_only:
            # HEAD never populates R2; bypass R2 HeadObject to avoid repeated 404 probes
            # and an extra RTT on uncached existence checks.
            self._fetch_and_serve_maven_upstream(
                relpath, "", cacheable=False, head_only=True
            )
            return
        cacheable = is_cacheable_maven_path(relpath)
        r2_key = f"{MAVEN_PREFIX}/{relpath}"
        if cacheable and not self.server.is_circuit_open():
            if self._try_serve_maven_from_r2(r2_key, relpath):
                return
        if not cacheable:
            self._fetch_and_serve_maven_upstream(
                relpath, r2_key, cacheable=False, head_only=False
            )
            return

        # Deduplicate concurrent cold misses on the same artifact within this runner.
        # Uncontended callers populate R2 while holding the lock, then release it
        # before streaming to the client; contended waiters release and read R2 in parallel.
        temp_file: BinaryIO | None = None
        fetched_size = 0
        upstream_status = 0
        waiter_retry_r2 = False
        try:
            with self.server.maven_key_lock(relpath) as contended:
                if contended and not self.server.is_circuit_open():
                    waiter_retry_r2 = True
                else:
                    upstream_status, temp_file, fetched_size, sha256, _ = (
                        self.server.maven_client.fetch_to_tempfile(
                            relpath, max_bytes=MAX_MAVEN_ENTRY_BYTES
                        )
                    )
                    if upstream_status == 200 and temp_file is not None and sha256 is not None:
                        self._store_maven_in_r2(r2_key, temp_file, fetched_size, sha256)
            if waiter_retry_r2:
                if not self.server.is_circuit_open() and self._try_serve_maven_from_r2(
                    r2_key, relpath
                ):
                    return
                self._fetch_and_serve_maven_upstream(
                    relpath, r2_key, cacheable=True, head_only=False
                )
                return
            if upstream_status != 200 or temp_file is None:
                if upstream_status != 404:
                    self.server.bump("maven_errors")
                self._send(upstream_status)
                return
            temp_file.seek(0)
            self.server.bump("maven_upstream_hits")
            self._stream_file_response(
                temp_file,
                fetched_size,
                content_type=_maven_content_type(relpath),
                head_only=False,
                on_ready=lambda: self.server.bump("maven_bytes_read", fetched_size),
            )
        finally:
            if temp_file is not None:
                temp_file.close()

    def do_HEAD(self) -> None:  # noqa: N802
        kind, target = self._parse_route()
        if kind == "maven-central" and target is not None:
            self._handle_maven_request(target, head_only=True)
            return
        self._send(404, head_only=True)

    def do_GET(self) -> None:  # noqa: N802
        kind, target = self._parse_route()
        if kind == "maven-central" and target is not None:
            self._handle_maven_request(target, head_only=False)
            return
        if kind != "gradle" or target is None:
            self._send(404)
            return
        if target == "health":
            self._send(200, b"ok", content_type="text/plain")
            return
        if not GRADLE_KEY_PATTERN.fullmatch(target):
            self._send(404)
            return
        seed_data = self.server.read_gradle_seed(target)
        if seed_data is not None:
            self.server.bump("seed_hits")
            self.server.bump("seed_bytes_read", len(seed_data))
            self.server.bump("bytes_read", len(seed_data))
            self._send(200, seed_data, content_type="application/vnd.gradle.build-cache-artifact.v2")
            return
        if self.server.is_circuit_open():
            self.server.bump("short_circuited")
            self._send(404)
            return
        r2_key = f"{GRADLE_PREFIX}/{target}"
        try:
            status, _, data = self.server.r2_client.get_object(
                r2_key, max_bytes=MAX_GRADLE_ENTRY_BYTES
            )
        except (http.client.HTTPException, OSError, ValueError):
            self.server.record_upstream_error()
            self._send(404)
            return
        if status == 200:
            self.server.record_upstream_success()
            self.server.record_gradle_seed_candidate(target, data)
            self.server.bump("hits")
            self.server.bump("bytes_read", len(data))
            self._send(200, data, content_type="application/vnd.gradle.build-cache-artifact.v2")
        elif status == 404:
            self.server.record_upstream_success()
            self.server.bump("misses")
            self._send(404)
        else:
            self.server.record_upstream_error(immediate=status in AUTH_ERROR_STATUSES)
            self._send(404)

    def do_PUT(self) -> None:  # noqa: N802
        kind, target = self._parse_route()
        if kind == "maven-central":
            self._send(405, close=True, extra_headers={"Allow": "GET, HEAD"})
            return
        if kind != "gradle" or target is None or not GRADLE_KEY_PATTERN.fullmatch(target):
            self._send(404, close=True)
            return
        circuit_open = self.server.is_circuit_open()
        body, oversized = self._read_body(0 if circuit_open else MAX_GRADLE_ENTRY_BYTES)
        if circuit_open:
            if body is None and not oversized:
                self.server.bump("errors")
                self._send(204, close=True)
                return
            self.server.bump("short_circuited")
            self._send(204)
            return
        if oversized:
            self.server.bump("skipped_oversized")
            self._send(204)
            return
        if body is None:
            self.server.bump("errors")
            self._send(204, close=True)
            return
        if self.server.is_circuit_open():
            self.server.bump("short_circuited")
            self._send(204)
            return
        r2_key = f"{GRADLE_PREFIX}/{target}"
        try:
            status = self.server.r2_client.put_object(r2_key, body, if_none_match=True)
        except (http.client.HTTPException, OSError, ValueError):
            self.server.record_upstream_error()
            self._send(204)
            return
        if status in (200, 201, 204):
            self.server.record_upstream_success()
            self.server.record_gradle_seed_candidate(target, body)
            self.server.bump("puts")
            self.server.bump("bytes_written", len(body))
            self._send(200)
        elif status == 412:
            self.server.record_upstream_success()
            self.server.record_gradle_seed_candidate(target, body)
            self.server.bump("already_cached")
            self._send(200)
        else:
            self.server.record_upstream_error(immediate=status in AUTH_ERROR_STATUSES)
            self._send(204)

    def do_POST(self) -> None:  # noqa: N802
        kind, target = self._parse_route()
        if kind != "gradle" or target != "shutdown":
            self._send(404, close=True)
            return
        publish_seed = urlsplit(self.path).query == "publish_seed=1"
        self.server.finalize_seed(publish_seed=publish_seed)
        payload = json.dumps(self.server.snapshot_stats(), sort_keys=True).encode("utf-8")
        self._send(200, payload, content_type="application/json", close=True)
        threading.Thread(target=self.server.shutdown, daemon=True).start()


def default_control_file() -> Path:
    return Path(os.environ.get("RUNNER_TEMP") or tempfile.gettempdir()) / "r2-gradle-cache.json"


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


def _parse_control_info(info: object) -> tuple[int, int, str] | None:
    if not isinstance(info, dict):
        return None
    port = info.get("port")
    pid = info.get("pid")
    token = info.get("token")
    if (
        type(port) is not int
        or not (1 <= port <= 65535)
        or type(pid) is not int
        or pid <= 0
        or not isinstance(token, str)
        or not TOKEN_PATTERN.fullmatch(token)
    ):
        return None
    return port, pid, token


def run_gradle_proxy(control_file: Path) -> int:
    client = client_from_env()
    token = secrets.token_hex(16)
    server = GradleCacheProxyServer(
        ("127.0.0.1", 0),
        client,
        token,
        seed_family=resolve_gradle_seed_family(),
        seed_writer=is_gradle_seed_writer(),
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
                json.dump({"pid": os.getpid(), "port": port, "token": token}, out)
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


def start_gradle_proxy(control_file: Path) -> int:
    # Validate R2 configuration synchronously before detaching.
    validate_r2_config(
        os.environ.get("R2_BUCKET_NAME", ""),
        os.environ.get("R2_ACCOUNT_ID", ""),
        os.environ.get("AWS_ACCESS_KEY_ID", ""),
        os.environ.get("AWS_SECRET_ACCESS_KEY", ""),
    )
    control_file.unlink(missing_ok=True)
    proc = subprocess.Popen(
        [sys.executable, "-I", str(Path(__file__).resolve()), "gradle-proxy", "--control-file", str(control_file)],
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
            print("::warning::Android R2 Gradle build cache proxy exited during startup")
            return 0
        if control_file.is_file():
            with contextlib.suppress(OSError, UnicodeDecodeError, json.JSONDecodeError):
                info = json.loads(control_file.read_text(encoding="utf-8"))
                break
        time.sleep(0.05)

    parsed = _parse_control_info(info)
    if parsed is None:
        _terminate_proc(proc)
        control_file.unlink(missing_ok=True)
        print("::warning::Android R2 Gradle build cache proxy did not become ready in time")
        return 0

    port, _, token = parsed
    healthy = False
    while True:
        if proc.poll() is not None:
            break
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=1.0)
        try:
            with contextlib.suppress(http.client.HTTPException, OSError):
                conn.request("GET", f"/{token}/health")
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
        print("::warning::Android R2 Gradle build cache proxy failed health check")
        return 0

    exported = False
    try:
        print(f"::add-mask::{token}")
        remote_url = f"http://127.0.0.1:{port}/{token}/"
        maven_url = f"http://127.0.0.1:{port}/{token}/maven-central/"
        github_env = os.environ.get("GITHUB_ENV")
        if github_env:
            push_enabled = "true" if is_gradle_remote_cache_push_enabled() else "false"
            with open(github_env, "a", encoding="utf-8") as env_file:
                print(f"OKOU_GRADLE_REMOTE_CACHE_URL={remote_url}", file=env_file)
                print(f"OKOU_GRADLE_REMOTE_CACHE_PUSH={push_enabled}", file=env_file)
                if not is_dependency_seed_writer():
                    print(f"OKOU_MAVEN_CENTRAL_MIRROR_URL={maven_url}", file=env_file)
        github_output = os.environ.get("GITHUB_OUTPUT")
        if github_output:
            with open(github_output, "a", encoding="utf-8") as out_file:
                print("started=true", file=out_file)
        exported = True
    finally:
        if not exported:
            _terminate_proc(proc)
            control_file.unlink(missing_ok=True)
    # Mark the intentionally detached daemon handled so Popen.__del__ emits no ResourceWarning.
    proc.returncode = 0
    print("Android R2 Gradle build cache: proxy started")
    return 0


def stop_gradle_proxy(control_file: Path) -> int:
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
    port, pid, token = parsed
    publish_seed = os.getenv("JOB_STATUS", "").strip() == "success"
    shutdown_path = f"/{token}/shutdown?publish_seed=1" if publish_seed else f"/{token}/shutdown"
    shutdown_timeout = (
        SHUTDOWN_PUBLISH_TIMEOUT_SECONDS if publish_seed else SHUTDOWN_TIMEOUT_SECONDS
    )
    stats: dict[str, int | str] | None = None
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=shutdown_timeout)
    try:
        with contextlib.suppress(http.client.HTTPException, OSError, json.JSONDecodeError, UnicodeDecodeError):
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
        print(
            "Android R2 Gradle build cache: "
            f"hits={stats.get('hits', 0)} misses={stats.get('misses', 0)} "
            f"puts={stats.get('puts', 0)} already_cached={stats.get('already_cached', 0)} "
            f"skipped_oversized={stats.get('skipped_oversized', 0)} "
            f"short_circuited={stats.get('short_circuited', 0)} "
            f"circuit_open={stats.get('circuit_open', 0)} "
            f"errors={stats.get('errors', 0)} bytes_read={stats.get('bytes_read', 0)} "
            f"bytes_written={stats.get('bytes_written', 0)} "
            f"seed_hits={stats.get('seed_hits', 0)} "
            f"seed_state={stats.get('seed_state', 'disabled')} "
            f"seed_refresh={stats.get('seed_refresh', 'disabled')}"
        )
        print(
            "Android R2 Maven Central mirror: "
            f"local_hits={stats.get('maven_local_hits', 0)} "
            f"r2_hits={stats.get('maven_r2_hits', 0)} "
            f"upstream_hits={stats.get('maven_upstream_hits', 0)} "
            f"puts={stats.get('maven_puts', 0)} "
            f"already_cached={stats.get('maven_already_cached', 0)} "
            f"errors={stats.get('maven_errors', 0)} "
            f"bytes_read={stats.get('maven_bytes_read', 0)} "
            f"bytes_written={stats.get('maven_bytes_written', 0)}"
        )
    else:
        print("Android R2 Gradle build cache: proxy stopped (stats unavailable)")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    for cmd in ("start-gradle-proxy", "gradle-proxy", "stop-gradle-proxy"):
        p = sub.add_parser(cmd)
        p.add_argument("--control-file", type=Path, default=default_control_file())

    args = parser.parse_args(argv)
    try:
        if args.command == "start-gradle-proxy":
            return start_gradle_proxy(args.control_file)
        if args.command == "gradle-proxy":
            return run_gradle_proxy(args.control_file)
        if args.command == "stop-gradle-proxy":
            return stop_gradle_proxy(args.control_file)
    except ValueError as exc:
        sys.exit(str(exc))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
