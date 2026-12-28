"""Zero-dependency R2 CI cache proxy for Android Gradle Build Cache and Maven Central.

Shares immutable, per-entry Gradle Build Cache artifacts and pull-through Maven
Central artifacts across trusted PR, merge_group, and main runs under the
development bucket's 14-day android-gradle-dependencies/ lifecycle prefix,
matching setup-r2-sccache's trust boundary without exposing R2 credentials to
Gradle or test subprocesses.
"""

import argparse
from collections import deque
from collections.abc import Callable, Iterator
import contextlib
from datetime import datetime, timedelta
import hashlib
import hmac
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import ssl
import sys
import tempfile
import threading
import time
from typing import BinaryIO
from urllib.parse import quote, urljoin, urlsplit


def _load_r2_cache_core():
    here = Path(__file__).resolve().parent
    sibling = here / "r2_cache_core.py"
    if sibling.is_file():
        core_path = sibling
    elif here.name == "scripts" and here.parent.name == "android":
        core_path = here.parents[1] / ".github/scripts/r2_cache_core.py"
    else:
        raise RuntimeError("missing sibling r2_cache_core.py")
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

TOKEN_PATTERN = _CORE.TOKEN_PATTERN
GRADLE_KEY_PATTERN = re.compile(r"[a-f0-9]{32,64}")
MAVEN_SEGMENT_PATTERN = re.compile(r"[A-Za-z0-9._+-]{1,255}")
SHARD_INDEX_PATTERN = re.compile(r"[0-9]{1,3}")

GRADLE_PREFIX = "android-gradle-dependencies/gradle-cache-v1"
GRADLE_SEED_PREFIX = "android-gradle-dependencies/gradle-cache-seed-v1"
MAVEN_PREFIX = "android-gradle-dependencies/maven-central-v1"
GRADLE_SEED_WRITER_JOBS = frozenset(
    {
        "app-jvm-tests",
        "instrumentation",
        "module-tests",
        "feature-tests",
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
GRADLE_DISJOINT_SHARDED_JOBS = frozenset(
    {
        "feature-tests",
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

MAX_GRADLE_ENTRY_BYTES = 192 * 1024 * 1024
MAX_ASYNC_PUT_BYTES = 256 * 1024 * 1024
ASYNC_PUT_WORKERS = 4
MAX_SEED_ENTRY_BYTES = 2 * 1024 * 1024
MAX_SEED_ARCHIVE_BYTES = 128 * 1024 * 1024
SEED_REFRESH_MIN_COVERAGE = _CORE.SEED_REFRESH_MIN_COVERAGE
MAX_SEED_AGE = _CORE.MAX_SEED_AGE
SHUTDOWN_TIMEOUT_SECONDS = _CORE.SHUTDOWN_TIMEOUT_SECONDS
SHUTDOWN_PUBLISH_TIMEOUT_SECONDS = _CORE.SHUTDOWN_PUBLISH_TIMEOUT_SECONDS
PUT_DRAIN_SHUTDOWN_TIMEOUT_SECONDS = 2.0
PUT_DRAIN_PUBLISH_TIMEOUT_SECONDS = 30.0
MAX_MAVEN_ENTRY_BYTES = 512 * 1024 * 1024
MAX_DRAIN_BYTES = 512 * 1024 * 1024
MAX_MAVEN_PATH_LEN = 1024
MAX_MODULE_METADATA_BYTES = 1024 * 1024
STREAM_CHUNK_BYTES = _CORE.STREAM_CHUNK_BYTES
HTTP_TIMEOUT_SECONDS = _CORE.HTTP_TIMEOUT_SECONDS
CIRCUIT_BREAKER_THRESHOLD = _CORE.CIRCUIT_BREAKER_THRESHOLD
RETRYABLE_STATUSES = _CORE.RETRYABLE_STATUSES
REDIRECT_STATUSES = frozenset({301, 302, 303, 307, 308})
MAX_UPSTREAM_REDIRECTS = 5
UPSTREAM_USER_AGENT = "okou-android-ci-cache/1.0"
AUTH_ERROR_STATUSES = _CORE.AUTH_ERROR_STATUSES

_open_http_connection = _CORE.open_http_connection
_parse_content_length = _CORE.parse_content_length
sigv4_sign = _CORE.sigv4_sign
_terminate_proc = _CORE.terminate_proc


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
    shard = os.getenv("SHARD_INDEX", "").strip()
    job = os.getenv("GITHUB_JOB", "").strip()
    if job in GRADLE_DISJOINT_SHARDED_JOBS:
        return bool(SHARD_INDEX_PATTERN.fullmatch(shard))
    if shard in ("", "0"):
        return True
    return job == "app-jvm-tests" and bool(SHARD_INDEX_PATTERN.fullmatch(shard))


def resolve_gradle_seed_family() -> str | None:
    job = os.getenv("GITHUB_JOB", "").strip()
    if job in GRADLE_DISJOINT_SHARDED_JOBS:
        shard = os.getenv("SHARD_INDEX", "").strip()
        if not SHARD_INDEX_PATTERN.fullmatch(shard):
            return None
        return f"{job}-shard-{shard}"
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
    if job in GRADLE_DISJOINT_SHARDED_JOBS:
        if not SHARD_INDEX_PATTERN.fullmatch(shard):
            return False
    elif job in GRADLE_SEED_SHARDED_JOBS:
        if shard != "0":
            return False
    elif shard not in ("", "0"):
        return False
    repo = os.getenv("GITHUB_REPOSITORY", "").strip()
    workflow_ref = os.getenv("GITHUB_WORKFLOW_REF", "").strip()
    return bool(repo) and workflow_ref.startswith(f"{repo}/.github/workflows/android.yml@")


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
    if version_dir.is_symlink():
        return "invalid", None
    if not version_dir.is_dir():
        return "missing", None
    if not version_dir.resolve(strict=True).is_relative_to(resolved_root):
        return "invalid", None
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
    version_dir: Path, resolved_root: Path, file_url: str
) -> str | None:
    module_filename = f"{version_dir.parent.name}-{version_dir.name}.module"
    if file_url == module_filename:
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
            if not isinstance(file_entry, dict) or file_entry.get("url") != file_url:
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
    return None if local_name == file_url else local_name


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
        state, matched = _find_unique_local_file(version_dir, resolved_root, base_name)
        if state == "found" and matched is not None:
            return matched, hash_alg
        if state != "missing":
            return None
        # KMP Android artifacts publish a distinct Gradle Module Metadata `name` (e.g. coil.aar)
        # while requesting the Maven `url` (e.g. coil-android-3.6.3.aar).
        local_name = _resolve_module_local_name(version_dir, resolved_root, base_name)
        if local_name is None:
            if not version.endswith("-android") or base_name != f"{artifact}-{version}.jar":
                return None
            # Gradle stores Guava's Android variant under its JRE component. Match the
            # published URL literally, without resolving metadata paths on disk.
            version_dir = version_dir.with_name(version.removesuffix("-android") + "-jre")
            file_url = f"../{version}/{base_name}"
            local_name = _resolve_module_local_name(version_dir, resolved_root, file_url)
            if local_name != base_name:
                return None
        state, matched = _find_unique_local_file(version_dir, resolved_root, local_name)
    except OSError:
        return None
    if state != "found" or matched is None:
        return None
    return matched, hash_alg


def validate_r2_config(bucket: str, account: str, access_key: str, secret_key: str) -> None:
    _CORE.validate_r2_config(
        bucket,
        account,
        access_key,
        secret_key,
        require_dev_bucket=True,
        label="Android R2 cache",
    )


class R2Client(_CORE.R2Client):
    """Android R2 client enforcing repository development bucket (-dev) validation."""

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
            require_dev_bucket=True,
            label="Android R2 cache",
        )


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


class GradleSeedStore(_CORE.HotEntrySeedStore):
    """Fail-open background-loaded ZIP_STORED L1 hot-entry seed for Gradle Build Cache."""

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
        self.family = family
        super().__init__(
            client,
            seed_key=f"{GRADLE_SEED_PREFIX}/{family}.zip" if family else None,
            writer=writer,
            key_validator=lambda key: bool(GRADLE_KEY_PATTERN.fullmatch(key)),
            max_entry_bytes=max_entry_bytes,
            max_archive_bytes=max_archive_bytes,
            min_coverage=min_coverage,
            max_age=max_age,
            now_fn=now_fn,
        )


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
        max_async_put_bytes: int = MAX_ASYNC_PUT_BYTES,
        max_put_workers: int = ASYNC_PUT_WORKERS,
        put_drain_timeout: float = PUT_DRAIN_SHUTDOWN_TIMEOUT_SECONDS,
        put_drain_publish_timeout: float = PUT_DRAIN_PUBLISH_TIMEOUT_SECONDS,
        now_fn: Callable[[], datetime] | None = None,
    ) -> None:
        if max_async_put_bytes < 0:
            raise ValueError("max_async_put_bytes must be non-negative")
        if max_put_workers <= 0:
            raise ValueError("max_put_workers must be positive")
        if put_drain_timeout < 0 or put_drain_publish_timeout < 0:
            raise ValueError("put drain timeouts must be non-negative")
        self.r2_client = client
        self.token = token
        self.max_async_put_bytes = max_async_put_bytes
        self.max_put_workers = max_put_workers
        self.put_drain_timeout = put_drain_timeout
        self.put_drain_publish_timeout = put_drain_publish_timeout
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
        self._put_cond = threading.Condition()
        self._pending_puts: dict[str, bytes] = {}
        self._put_queue: deque[str] = deque()
        self._pending_put_bytes = 0
        self._put_active = 0
        self._put_draining = False
        self._put_closed = False
        self._put_workers: list[threading.Thread] = []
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

    def is_put_draining(self) -> bool:
        with self._put_cond:
            return self._put_draining or self._put_closed

    def _is_put_closed(self) -> bool:
        with self._put_cond:
            return self._put_closed

    def read_pending_gradle_put(self, key: str) -> bytes | None:
        with self._put_cond:
            return self._pending_puts.get(key)

    def enqueue_gradle_put(self, key: str, body: bytes) -> str:
        size = len(body)
        with self._put_cond:
            if self._put_draining or self._put_closed or self.is_circuit_open():
                return "short_circuited"
            if key in self._pending_puts:
                return "already_cached"
            if self._pending_put_bytes + size > self.max_async_put_bytes:
                return "short_circuited"
            self._pending_puts[key] = body
            self._pending_put_bytes += size
            self._put_queue.append(key)
            needed_workers = min(self.max_put_workers, len(self._put_queue) + self._put_active)
            while len(self._put_workers) < needed_workers:
                worker = threading.Thread(target=self._run_gradle_put_worker, daemon=True)
                self._put_workers.append(worker)
                worker.start()
            self._put_cond.notify()
            return "enqueued"

    def _drop_queued_gradle_puts_locked(self) -> int:
        dropped = 0
        while self._put_queue:
            key = self._put_queue.popleft()
            removed = self._pending_puts.pop(key, None)
            if removed is not None:
                self._pending_put_bytes -= len(removed)
            dropped += 1
        return dropped

    def _upload_gradle_put(self, key: str, body: bytes) -> None:
        if self.is_circuit_open():
            self.bump("short_circuited")
            return
        r2_key = f"{GRADLE_PREFIX}/{key}"
        try:
            status = self.r2_client.put_object(r2_key, body, if_none_match=True)
        except (http.client.HTTPException, OSError, ValueError):
            if not self._is_put_closed():
                self.record_upstream_error()
            return
        if status in (200, 201, 204):
            self.record_upstream_success()
            self.record_gradle_seed_candidate(key, body)
            self.bump("puts")
            self.bump("bytes_written", len(body))
        elif status == 412:
            self.record_upstream_success()
            self.record_gradle_seed_candidate(key, body)
            self.bump("already_cached")
        else:
            self.record_upstream_error(immediate=status in AUTH_ERROR_STATUSES)

    def _run_gradle_put_worker(self) -> None:
        while True:
            with self._put_cond:
                while not self._put_queue and not self._put_closed:
                    self._put_cond.wait()
                if self._put_closed:
                    return
                key = self._put_queue.popleft()
                body = self._pending_puts[key]
                self._put_active += 1
            try:
                self._upload_gradle_put(key, body)
            finally:
                with self._put_cond:
                    self._pending_put_bytes -= len(body)
                    # Release both references before the worker waits for another upload.
                    del self._pending_puts[key], body
                    self._put_active -= 1
                    if not self._put_queue and self._put_active == 0:
                        self._put_cond.notify_all()

    def drain_gradle_puts(self, *, timeout: float) -> bool:
        deadline = time.monotonic() + timeout
        dropped = 0
        with self._put_cond:
            self._put_draining = True
            while self._put_queue or self._put_active > 0:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    dropped = self._drop_queued_gradle_puts_locked()
                    break
                self._put_cond.wait(timeout=remaining)
            drained = not self._put_queue and self._put_active == 0
        if dropped:
            self.bump("short_circuited", dropped)
        return drained

    def close_gradle_puts(self) -> None:
        dropped = 0
        with self._put_cond:
            self._put_draining = True
            self._put_closed = True
            dropped = self._drop_queued_gradle_puts_locked()
            workers = list(self._put_workers)
            self._put_cond.notify_all()
        if dropped:
            self.bump("short_circuited", dropped)
        join_deadline = time.monotonic() + 0.5
        for worker in workers:
            if not worker.is_alive():
                continue
            remaining = join_deadline - time.monotonic()
            if remaining <= 0:
                break
            worker.join(timeout=remaining)

    def server_close(self) -> None:
        try:
            super().server_close()
        finally:
            self.close_gradle_puts()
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
            if self.server.is_circuit_open() or self.server.is_put_draining():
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
        pending_data = self.server.read_pending_gradle_put(target)
        if pending_data is not None:
            self.server.bump("hits")
            self.server.bump("bytes_read", len(pending_data))
            self._send(200, pending_data, content_type="application/vnd.gradle.build-cache-artifact.v2")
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
        skip_body = self.server.is_circuit_open() or self.server.is_put_draining()
        body, oversized = self._read_body(0 if skip_body else MAX_GRADLE_ENTRY_BYTES)
        if skip_body:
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
        outcome = self.server.enqueue_gradle_put(target, body)
        if outcome == "enqueued":
            self._send(200)
        elif outcome == "already_cached":
            self.server.bump("already_cached")
            self._send(200)
        else:
            self.server.bump("short_circuited")
            self._send(204)

    def do_POST(self) -> None:  # noqa: N802
        kind, target = self._parse_route()
        if kind != "gradle" or target != "shutdown":
            self._send(404, close=True)
            return
        publish_seed = urlsplit(self.path).query == "publish_seed=1"
        drain_timeout = (
            self.server.put_drain_publish_timeout
            if publish_seed
            else self.server.put_drain_timeout
        )
        self.server.drain_gradle_puts(timeout=drain_timeout)
        self.server.finalize_seed(publish_seed=publish_seed)
        payload = json.dumps(self.server.snapshot_stats(), sort_keys=True).encode("utf-8")
        self._send(200, payload, content_type="application/json", close=True)
        threading.Thread(target=self.server.shutdown, daemon=True).start()


def default_control_file() -> Path:
    return Path(os.environ.get("RUNNER_TEMP") or tempfile.gettempdir()) / "r2-gradle-cache.json"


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
    return _CORE.serve_until_signal(
        server,
        control_file,
        {"pid": os.getpid(), "port": server.server_address[1], "token": token},
    )


def start_gradle_proxy(control_file: Path) -> int:
    # Validate R2 configuration synchronously before detaching.
    validate_r2_config(
        os.environ.get("R2_BUCKET_NAME", ""),
        os.environ.get("R2_ACCOUNT_ID", ""),
        os.environ.get("AWS_ACCESS_KEY_ID", ""),
        os.environ.get("AWS_SECRET_ACCESS_KEY", ""),
    )
    proc, parsed, err = _CORE.spawn_detached_proxy(
        Path(__file__).resolve(),
        "gradle-proxy",
        control_file,
        parse_control=_parse_control_info,
        health_path_fn=lambda info: f"/{info[2]}/health",
        port_fn=lambda info: info[0],
    )
    if err is not None or proc is None or parsed is None:
        warning = {
            "exited": "Android R2 Gradle build cache proxy exited during startup",
            "timeout": "Android R2 Gradle build cache proxy did not become ready in time",
            "unhealthy": "Android R2 Gradle build cache proxy failed health check",
        }.get(err or "", "Android R2 Gradle build cache proxy failed to start")
        print(f"::warning::{warning}")
        return 0

    port, _, token = parsed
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
    stats = _CORE.shutdown_proxy_via_control(
        port, pid, control_file, shutdown_path, timeout=shutdown_timeout
    )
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
