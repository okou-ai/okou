"""Zero-dependency R2 CI cache proxy for Android Gradle Build Cache.

Shares immutable, per-entry Gradle Build Cache artifacts across trusted PR,
merge_group, and main runs under the development bucket's 14-day
android-gradle-dependencies/ lifecycle prefix, matching setup-r2-sccache's
trust boundary without exposing R2 credentials to Gradle or test subprocesses.
"""

import argparse
import contextlib
from datetime import datetime, timezone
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
import subprocess
import sys
import tempfile
import threading
import time
from urllib.parse import quote, urlsplit

BUCKET_PATTERN = re.compile(r"[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
ACCOUNT_PATTERN = re.compile(r"[a-f0-9]{32}")
TOKEN_PATTERN = re.compile(r"[a-f0-9]{32}")
GRADLE_KEY_PATTERN = re.compile(r"[a-f0-9]{32,64}")

GRADLE_PREFIX = "android-gradle-dependencies/gradle-cache-v1"

MAX_GRADLE_ENTRY_BYTES = 128 * 1024 * 1024
MAX_DRAIN_BYTES = 512 * 1024 * 1024
HTTP_TIMEOUT_SECONDS = 30
POOL_SIZE = 16
CIRCUIT_BREAKER_THRESHOLD = 5
RETRYABLE_STATUSES = frozenset({408, 429, 500, 502, 503, 504})
AUTH_ERROR_STATUSES = frozenset({401, 403})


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
        if self.scheme == "https":
            # Python 3.11+ with explicit ssl.create_default_context() verifies certificates and hostnames.
            return http.client.HTTPSConnection(  # nosemgrep: python.lang.security.audit.httpsconnection-detected.httpsconnection-detected
                self.host, self.port, timeout=self.timeout, context=self._ssl_context
            )
        return http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)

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

    def __init__(self, server_address: tuple[str, int], client: R2Client, token: str) -> None:
        self.r2_client = client
        self.token = token
        self.stats_lock = threading.Lock()
        self._consecutive_errors = 0
        self._circuit_open = False
        self.stats = {
            "hits": 0,
            "misses": 0,
            "puts": 0,
            "already_cached": 0,
            "skipped_oversized": 0,
            "short_circuited": 0,
            "errors": 0,
            "bytes_read": 0,
            "bytes_written": 0,
        }
        super().__init__(server_address, GradleCacheRequestHandler)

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

    def snapshot_stats(self) -> dict[str, int]:
        with self.stats_lock:
            snap = dict(self.stats)
            snap["circuit_open"] = 1 if self._circuit_open else 0
            return snap

    def server_close(self) -> None:
        try:
            super().server_close()
        finally:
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
    ) -> None:
        self.send_response(status)
        if content_type and status != 204:
            self.send_header("Content-Type", content_type)
        if status != 204:
            self.send_header("Content-Length", str(len(body)))
        if close:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        if body and status != 204:
            self.wfile.write(body)
        self.wfile.flush()

    def _parse_route(self) -> tuple[str | None, str | None]:
        path = urlsplit(self.path).path
        parts = [p for p in path.split("/") if p]
        if len(parts) != 2 or not hmac.compare_digest(parts[0], self.server.token):
            return None, None
        return parts[0], parts[1]

    def handle_expect_100(self) -> bool:
        if self.command == "PUT":
            _, target = self._parse_route()
            if target is None or not GRADLE_KEY_PATTERN.fullmatch(target):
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

    def do_GET(self) -> None:  # noqa: N802
        _, target = self._parse_route()
        if target is None:
            self._send(404)
            return
        if target == "health":
            self._send(200, b"ok", content_type="text/plain")
            return
        if not GRADLE_KEY_PATTERN.fullmatch(target):
            self._send(404)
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
        _, target = self._parse_route()
        if target is None or not GRADLE_KEY_PATTERN.fullmatch(target):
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
            self.server.bump("puts")
            self.server.bump("bytes_written", len(body))
            self._send(200)
        elif status == 412:
            self.server.record_upstream_success()
            self.server.bump("already_cached")
            self._send(200)
        else:
            self.server.record_upstream_error(immediate=status in AUTH_ERROR_STATUSES)
            self._send(204)

    def do_POST(self) -> None:  # noqa: N802
        _, target = self._parse_route()
        if target != "shutdown":
            self._send(404, close=True)
            return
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
    server = GradleCacheProxyServer(("127.0.0.1", 0), client, token)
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
        github_env = os.environ.get("GITHUB_ENV")
        if github_env:
            with open(github_env, "a", encoding="utf-8") as env_file:
                print(f"OKOU_GRADLE_REMOTE_CACHE_URL={remote_url}", file=env_file)
                print("OKOU_GRADLE_REMOTE_CACHE_PUSH=true", file=env_file)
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
    stats: dict[str, int] | None = None
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3.0)
    try:
        with contextlib.suppress(http.client.HTTPException, OSError, json.JSONDecodeError, UnicodeDecodeError):
            conn.request("POST", f"/{token}/shutdown", headers={"Content-Length": "0"})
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
            f"bytes_written={stats.get('bytes_written', 0)}"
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
