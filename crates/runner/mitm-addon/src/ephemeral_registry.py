"""Process-local egress policy and observations for non-Run sandboxes."""

import json
import math
import re
import threading
import time
import unicodedata
from dataclasses import dataclass, field
from datetime import UTC, datetime
from ipaddress import IPv4Address, ip_address
from typing import NotRequired, TypedDict
from urllib.parse import unquote
from uuid import UUID

import http_header_syntax
import path_security
from host_normalization import normalize_hostname

_MIN_TTL_MS = 1_000
_MAX_TTL_MS = 120_000
_STALE_RULE_RETENTION_SECONDS = 600
_MAX_PORT = 65_535
_MAX_HOST_LENGTH = 253
_MAX_METHOD_LENGTH = 32
_MAX_PATH_LENGTH = 1_024
_MAX_RULES = 16
_MAX_REQUESTS = 32
_MAX_DENIED_COUNT = (1 << 32) - 1
_MAX_ENTRIES = 256
MAX_RESPONSE_BODY_BYTES = 16 * 1024
_MAX_TOTAL_RESPONSE_BODY_JSON_BYTES = 32 * 1024
# runner_control rejects control replies over 64 KiB; keep serialized requests
# under 56 KiB so the JSON-RPC envelope always fits with margin.
_MAX_REQUESTS_JSON_BYTES = 56 * 1024
# Worst-case finish() growth for an in-flight slot (`status: null` -> int plus
# optional `retryAfterSeconds <= 86400` [26 B] and `responseBodyTruncated: true`
# [29 B] = 55 B). Reserving 64 B per pending slot keeps unregister() <= 56 KiB.
_PENDING_FINISH_OVERHEAD_BYTES = 64
_MAX_RETRY_AFTER_LENGTH = 128
_MAX_RETRY_AFTER_SECONDS = 24 * 60 * 60
_TWO_DIGIT_YEAR_WINDOW = 50
_CENTURY = 100
_DNS_NAME = re.compile(r"[a-z0-9](?:[-a-z0-9]*[a-z0-9])?(?:\.[a-z0-9](?:[-a-z0-9]*[a-z0-9])?)+")
_URI_PATH = re.compile(r"/[A-Za-z0-9._~!$&'()*+,=:@/%-]*")
_IMF_FIXDATE = re.compile(
    r"^(Mon|Tue|Wed|Thu|Fri|Sat|Sun), (\d{2}) ([A-Z][a-z]{2}) (\d{4}) (\d{2}:\d{2}:\d{2}) GMT$"
)
_RFC850_DATE = re.compile(
    r"^(Sunday|Monday|Tuesday|Wednesday|Thursday|Friday|Saturday), "
    r"(\d{2})-([A-Z][a-z]{2})-(\d{2}) (\d{2}:\d{2}:\d{2}) GMT$"
)
_ASCTIME_DATE = re.compile(
    r"^(Mon|Tue|Wed|Thu|Fri|Sat|Sun) ([A-Z][a-z]{2}) ( \d|\d{2}) (\d{2}:\d{2}:\d{2}) (\d{4})$"
)
_PATH_SEPARATORS = "/:;?#\\"
_FORBIDDEN_METHODS = frozenset({"CONNECT", "TRACE", "TRACK"})
METHOD_OVERRIDE_HEADERS = frozenset(
    {b"x-http-method-override", b"x-method-override", b"x-http-method"}
)
_REQUIRED_RULE_KEYS = {"scheme", "host", "methods"}
_OPTIONAL_RULE_KEYS = {
    "port",
    "pathPrefixes",
    "exactPaths",
    "injectHeaders",
    "stripHeaders",
    "captureResponseBody",
}
_PROTECTED_HEADERS = (
    frozenset(
        {
            b"host",
            b"connection",
            b"content-length",
            b"expect",
            b"keep-alive",
            b"proxy-authenticate",
            b"proxy-authorization",
            b"proxy-connection",
            b"te",
            b"trailer",
            b"transfer-encoding",
            b"upgrade",
        }
    )
    | METHOD_OVERRIDE_HEADERS
)


class RegistrationConflictError(Exception):
    """A different task or request owns this IP."""


class RegistryFullError(Exception):
    """All slots are owned, including expired IPs awaiting VM teardown."""


def valid_path(path: str) -> bool:
    if (
        len(path) > _MAX_PATH_LENGTH
        or _URI_PATH.fullmatch(path) is None
        or "//" in path
        or path_security.has_unsafe_path(path)
    ):
        return False
    # Verify each interpretation of encoded data preserves the path boundaries.
    # has_unsafe_path already checked escape validity and nested decode depth.
    current = path
    while "%" in current:
        decoded = unquote(current)
        normalized = unicodedata.normalize("NFKC", decoded)
        if any(normalized.count(char) != path.count(char) for char in _PATH_SEPARATORS):
            return False
        if decoded == current:
            break
        current = decoded
    return True


def _header_name(value: object) -> bytes:
    if not isinstance(value, str) or not http_header_syntax.is_http_header_name(value):
        raise ValueError("invalid header name")
    name = value.lower().encode("ascii")
    if name in _PROTECTED_HEADERS:
        raise ValueError("protected header name")
    return name


def parse_retry_after_seconds(value: str | None, *, now_epoch: float | None = None) -> int | None:
    """Parse an HTTP Retry-After header into a bounded whole-second delay."""
    if not value or len(value) > _MAX_RETRY_AFTER_LENGTH or not value.isascii():
        return None
    header = value.strip()
    if not header:
        return None
    if header.isdigit():
        seconds = int(header)
        return seconds if seconds <= _MAX_RETRY_AFTER_SECONDS else None

    current = time.time() if now_epoch is None else now_epoch
    normalized = _normalize_http_date(header, current)
    if normalized is None:
        return None
    try:
        parsed = datetime.strptime(normalized, "%a, %d %b %Y %H:%M:%S GMT").replace(tzinfo=UTC)
    except ValueError:
        return None
    if parsed.strftime("%a, %d %b %Y %H:%M:%S GMT") != normalized:
        return None
    delta = parsed.timestamp() - current
    if delta < 0:
        return None
    seconds = math.ceil(delta)
    return seconds if seconds <= _MAX_RETRY_AFTER_SECONDS else None


def _normalize_http_date(header: str, now_epoch: float) -> str | None:
    if _IMF_FIXDATE.fullmatch(header):
        return header
    if (match := _RFC850_DATE.fullmatch(header)) is not None:
        weekday, day, month, year_text, clock = match.groups()
        current_year = datetime.fromtimestamp(now_epoch, tz=UTC).year
        full_year = (current_year // _CENTURY) * _CENTURY + int(year_text)
        if full_year > current_year + _TWO_DIGIT_YEAR_WINDOW:
            full_year -= _CENTURY
        elif full_year < current_year - _TWO_DIGIT_YEAR_WINDOW:
            full_year += _CENTURY
        return f"{weekday[:3]}, {day} {month} {full_year:04d} {clock} GMT"
    if (match := _ASCTIME_DATE.fullmatch(header)) is not None:
        weekday, month, day_text, clock, year = match.groups()
        day = f"0{day_text[1]}" if day_text.startswith(" ") else day_text
        return f"{weekday}, {day} {month} {year} {clock} GMT"
    return None


@dataclass(frozen=True)
class Rule:
    host: str
    port: int
    methods: frozenset[str]
    path_prefixes: tuple[str, ...]
    exact_paths: frozenset[str]
    inject_headers: tuple[tuple[bytes, bytes], ...] = field(repr=False)
    strip_headers: frozenset[bytes]
    capture_response_body: bool = False

    def matches(self, host: str, port: int, method: str, path: str) -> bool:
        return (
            self.host == host
            and self.port == port
            and method in self.methods
            and (
                path in self.exact_paths
                or any(
                    path == prefix
                    or path.startswith(
                        prefix if prefix.endswith("/") else (prefix + "/", prefix + ":")
                    )
                    for prefix in self.path_prefixes
                )
            )
        )


def _rule_paths(raw: dict[str, object], key: str) -> tuple[str, ...]:
    if key not in raw:
        return ()
    paths = raw[key]
    if (
        not isinstance(paths, list)
        or not paths
        or any(not isinstance(path, str) or not valid_path(path) for path in paths)
    ):
        raise ValueError(f"invalid {key}")
    return tuple(paths)


def _rule(raw: object) -> Rule:
    if not isinstance(raw, dict) or _REQUIRED_RULE_KEYS - raw.keys():
        raise ValueError("missing egress rule fields")
    if raw.keys() - (_REQUIRED_RULE_KEYS | _OPTIONAL_RULE_KEYS):
        raise ValueError("unexpected egress rule fields")
    host = raw["host"]
    if (
        raw["scheme"] != "https"
        or not isinstance(host, str)
        or len(host) > _MAX_HOST_LENGTH
        or _DNS_NAME.fullmatch(host) is None
        or normalize_hostname(host) != host
    ):
        raise ValueError("expected a canonical HTTPS DNS origin")
    try:
        ip_address(host)
    except ValueError:
        pass
    else:
        raise ValueError("IP literal origins are not allowed")
    port = raw.get("port", 443)
    if type(port) is not int or not 1 <= port <= _MAX_PORT:
        raise ValueError("invalid port")
    methods = raw["methods"]
    if (
        not isinstance(methods, list)
        or not methods
        or any(
            not isinstance(method, str)
            or len(method) > _MAX_METHOD_LENGTH
            or not http_header_syntax.is_http_header_name(method)
            or method != method.upper()
            or method in _FORBIDDEN_METHODS
            for method in methods
        )
    ):
        raise ValueError("invalid HTTP methods")
    path_prefixes = _rule_paths(raw, "pathPrefixes")
    exact_paths = _rule_paths(raw, "exactPaths")
    if not path_prefixes and not exact_paths:
        raise ValueError("missing path matcher")
    inject = raw.get("injectHeaders", {})
    strip = raw.get("stripHeaders", [])
    if not isinstance(inject, dict) or not isinstance(strip, list):
        raise TypeError("invalid header policy")
    headers: dict[bytes, bytes] = {}
    for key, value in inject.items():
        name = _header_name(key)
        if (
            name in headers
            or not isinstance(value, str)
            or not value.isascii()
            or http_header_syntax.has_forbidden_header_value_control(value)
        ):
            raise ValueError("invalid injected header")
        headers[name] = value.encode("ascii")
    capture_response_body = raw.get("captureResponseBody", False)
    if type(capture_response_body) is not bool:
        raise ValueError("invalid captureResponseBody")
    return Rule(
        host,
        port,
        frozenset(methods),
        path_prefixes,
        frozenset(exact_paths),
        tuple(sorted(headers.items())),
        frozenset(_header_name(name) for name in strip),
        capture_response_body,
    )


def _identity(params: dict[str, object]) -> tuple[str, str]:
    task_id = params.get("taskId")
    client_ip = params.get("clientIp")
    if not isinstance(task_id, str) or str(UUID(task_id)) != task_id:
        raise ValueError("invalid task ID")
    if not isinstance(client_ip, str) or str(IPv4Address(client_ip)) != client_ip:
        raise ValueError("invalid client IP")
    return task_id, client_ip


class Observation(TypedDict):
    host: str
    method: str
    path: str
    status: int | None
    retryAfterSeconds: NotRequired[int]
    responseBody: NotRequired[str]
    responseBodyTruncated: NotRequired[bool]


@dataclass(repr=False)
class Entry:
    registration: int
    task_id: str
    client_ip: str
    ttl_ms: int
    expires_at: float
    rules: tuple[Rule, ...]
    requests: list[Observation] = field(default_factory=list)
    requests_truncated: bool = False
    denied_count: int = 0
    response_body_json_bytes: int = 0

    def active_rules(self) -> tuple[Rule, ...] | None:
        return self.rules if time.monotonic() < self.expires_at else None


def _projected_requests_json_bytes(requests: list[Observation]) -> int:
    serialized_len = len(json.dumps(requests, separators=(",", ":"), allow_nan=False).encode())
    pending_slots = sum(1 for item in requests if item["status"] is None)
    return serialized_len + pending_slots * _PENDING_FINISH_OVERHEAD_BYTES


class EphemeralRegistry:
    def __init__(self) -> None:
        self._entries: dict[str, Entry] = {}
        self._lock = threading.Lock()
        self._registration = 0

    def __bool__(self) -> bool:
        return bool(self._entries)

    def lookup(self, client_ip: str) -> Entry | None:
        # A single dict read is atomic. The ordinary path never acquires the
        # mutation lock. Final admission and observations recheck ownership.
        return self._entries.get(client_ip)

    def register(self, params: dict[str, object]) -> dict[str, object]:
        if set(params) != {"taskId", "clientIp", "ttlMs", "egress"}:
            raise ValueError("invalid register parameters")
        task_id, client_ip = _identity(params)
        ttl = params["ttlMs"]
        egress = params["egress"]
        if type(ttl) is not int or not _MIN_TTL_MS <= ttl <= _MAX_TTL_MS:
            raise ValueError("invalid TTL")
        if not isinstance(egress, dict) or set(egress) != {"rules"}:
            raise ValueError("invalid egress policy")
        raw_rules = egress["rules"]
        if not isinstance(raw_rules, list) or len(raw_rules) > _MAX_RULES:
            raise ValueError("invalid egress rules")
        rules = tuple(_rule(rule) for rule in raw_rules)
        with self._lock:
            now = time.monotonic()
            for entry in self._entries.values():
                if now >= entry.expires_at + _STALE_RULE_RETENTION_SECONDS:
                    # Release stale credentials. Preserve deny ownership: the
                    # control server cannot prove the sandbox has stopped.
                    entry.rules = ()
            existing = self._entries.get(client_ip)
            if existing is not None:
                if (
                    existing.task_id != task_id
                    or now >= existing.expires_at
                    or existing.rules != rules
                    or existing.ttl_ms != ttl
                ):
                    raise RegistrationConflictError
            else:
                if len(self._entries) >= _MAX_ENTRIES:
                    raise RegistryFullError
                self._registration += 1
                self._entries[client_ip] = Entry(
                    self._registration,
                    task_id,
                    client_ip,
                    ttl,
                    now + ttl / 1_000,
                    rules,
                )
        return {"registered": True, "taskId": task_id, "clientIp": client_ip}

    def unregister(self, params: dict[str, object]) -> dict[str, object]:
        if set(params) != {"taskId", "clientIp"}:
            raise ValueError("invalid unregister parameters")
        task_id, client_ip = _identity(params)
        with self._lock:
            entry = self._entries.get(client_ip)
            if entry is None:
                return {"removed": False, "egress": None}
            if entry.task_id != task_id:
                raise RegistrationConflictError
            del self._entries[client_ip]
            entry.rules = ()
            return {
                "removed": True,
                "egress": {
                    "requests": entry.requests,
                    "requestsTruncated": entry.requests_truncated,
                    "deniedCount": entry.denied_count,
                },
            }

    def deny(self, entry: Entry) -> None:
        with self._lock:
            if self.lookup(entry.client_ip) is entry:
                entry.denied_count = min(entry.denied_count + 1, _MAX_DENIED_COUNT)

    def admit(self, entry: Entry, host: str, method: str, path: str) -> tuple[bool, int | None]:
        """Commit admission against the live entry and reserve a status slot."""
        with self._lock:
            if self.lookup(entry.client_ip) is not entry or entry.active_rules() is None:
                return False, None
            if entry.requests_truncated or len(entry.requests) >= _MAX_REQUESTS:
                entry.requests_truncated = True
                return True, None
            observation: Observation = {
                "host": host,
                "method": method,
                "path": path,
                "status": None,
            }
            entry.requests.append(observation)
            if _projected_requests_json_bytes(entry.requests) > _MAX_REQUESTS_JSON_BYTES:
                entry.requests.pop()
                entry.requests_truncated = True
                return True, None
            return True, len(entry.requests) - 1

    def finish(
        self,
        client_ip: str,
        registration: int,
        index: int,
        status: int,
        *,
        retry_after_seconds: int | None = None,
        response_body: str | None = None,
        response_body_truncated: bool = False,
    ) -> None:
        with self._lock:
            entry = self.lookup(client_ip)
            if entry is None or entry.registration != registration:
                return
            observation = entry.requests[index]
            observation["status"] = status
            if retry_after_seconds is not None:
                observation["retryAfterSeconds"] = retry_after_seconds
            if response_body_truncated:
                observation["responseBodyTruncated"] = True
                return
            if response_body is None:
                return
            body_utf8_len = len(response_body.encode("utf-8"))
            # Match runner_control's compact ASCII JSON encoding so budget checks
            # reflect exact control-frame wire size.
            body_json_len = len(
                json.dumps(response_body, separators=(",", ":"), allow_nan=False).encode()
            )
            if (
                body_utf8_len > MAX_RESPONSE_BODY_BYTES
                or entry.response_body_json_bytes + body_json_len
                > _MAX_TOTAL_RESPONSE_BODY_JSON_BYTES
            ):
                observation["responseBodyTruncated"] = True
                return
            observation["responseBody"] = response_body
            if _projected_requests_json_bytes(entry.requests) > _MAX_REQUESTS_JSON_BYTES:
                del observation["responseBody"]
                observation["responseBodyTruncated"] = True
                return
            entry.response_body_json_bytes += body_json_len


registry = EphemeralRegistry()
