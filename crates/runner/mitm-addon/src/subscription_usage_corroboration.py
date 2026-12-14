"""Bounded, allowlisted MITM corroboration for Codex subscription-usage reads.

Observes only exact Codex quota responses (``GET https://chatgpt.com/backend-api/wham/usage``)
authorized by the ``model-provider:codex-oauth-token`` firewall using unambiguous
account-bound credentials injected by this proxy.

Raw response bytes are decoded incrementally up to ``MAX_DECODED_BYTES`` and
discarded immediately on overflow, release, or finalization. Only parsed
allowlisted quota/plan/credit fields are retained in bounded per-run ring
buffers tagged with sandbox registration metadata and pruned on unregister or
sandbox reuse.
"""

from __future__ import annotations

import ipaddress
import json
import math
import re
import threading
import time
from collections import deque
from collections.abc import Callable
from dataclasses import dataclass, field

from mitmproxy import http

import body_decoding
import content_encoding
import flow_metadata
import flow_metadata_keys as metadata_keys
import runtime_url_parsing

MAX_RUNS = 256
MAX_OBSERVATIONS_PER_RUN = 16
MAX_DECODED_BYTES = 64 * 1024
MAX_JSON_DEPTH = 16
MAX_ID_BYTES = 1024
MAX_SAFE_INT = (1 << 53) - 1

_FLOW_STATE = "_subscription_usage_corroboration_state"
_CODEX_FIREWALL_NAME = "model-provider:codex-oauth-token"
_CODEX_PROVIDER_TYPE = "codex-oauth-token"
_REQUIRED_SECRET_ALIASES = frozenset({"CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"})
_EXPECTED_HOST = "chatgpt.com"
_EXPECTED_PATH = "/backend-api/wham/usage"
_HTTPS_PORT = 443
_HTTP_STATUS_OK = 200
_HTTP_STATUS_MIN = 100
_HTTP_STATUS_MAX = 599
_PRINTABLE_ASCII_MIN = 0x21
_PRINTABLE_ASCII_MAX = 0x7E
_MAX_PLAN_TYPE_BYTES = 64
_IDENTIFIER_RE = re.compile(r"[a-zA-Z0-9_.:/-]{1,192}")
_CREDIT_BALANCE_RE = re.compile(r"^\d+(?:\.\d+)?$")


@dataclass(slots=True, frozen=True)
class _Observation:
    seq: int
    observed_at_ms: int
    http_status: int
    body_verified: bool
    body: dict[str, object] | None = None

    def to_wire(self) -> dict[str, object]:
        record: dict[str, object] = {
            "seq": self.seq,
            "observedAtMs": self.observed_at_ms,
            "httpStatus": self.http_status,
            "bodyVerified": self.body_verified,
        }
        if self.body_verified and self.body is not None:
            record["body"] = self.body
        return record


@dataclass(slots=True)
class _RunBuffer:
    run_id: str
    registered_at: int | None
    account_id: str
    latest_seq: int = 0
    observations: deque[_Observation] = field(
        default_factory=lambda: deque(maxlen=MAX_OBSERVATIONS_PER_RUN)
    )
    retained: bool = True

    def discard(self) -> None:
        self.retained = False
        self.observations.clear()


@dataclass(slots=True)
class _FlowState:
    run_id: str
    registered_at: int | None
    account_id: str
    auth_injected: bool = False
    stream_hook_invoked: bool = False
    stream_eof_seen: bool = False
    body_unverifiable: bool = False
    overflowed: bool = False
    decode_failed: bool = False
    decoder: body_decoding.StreamDecodeSession | None = None
    buf: bytearray = field(default_factory=bytearray)

    def clear_buffer(self) -> None:
        self.buf.clear()
        self.decoder = None


@dataclass(slots=True)
class _Store:
    runs: dict[str, _RunBuffer] = field(default_factory=dict)
    last_registry: object | None = None


_lock = threading.Lock()
_store = _Store()


def initialize() -> None:
    """Reset per-launch corroboration buffers before serving traffic."""
    with _lock:
        for run in _store.runs.values():
            run.discard()
        _store.runs.clear()
        _store.last_registry = None


def reset_for_tests() -> None:
    """Clear corroboration state between unit tests."""
    initialize()


def _valid_identifier(value: object) -> str | None:
    return value if isinstance(value, str) and _IDENTIFIER_RE.fullmatch(value) else None


def _valid_registered_at(value: object) -> int | None:
    if isinstance(value, int) and not isinstance(value, bool):
        return value
    return None


def _extract_codex_binding(sandbox: dict) -> tuple[str, int | None, str] | None:
    """Return ``(run_id, registered_at, account_id)`` when Codex bindings are unambiguous."""
    run_id = sandbox.get("runId")
    if not isinstance(run_id, str) or not run_id or len(run_id.encode()) > MAX_ID_BYTES:
        return None
    identity = sandbox.get("subscriptionUsageIdentity")
    if not isinstance(identity, dict):
        return None
    if identity.get("providerType") != _CODEX_PROVIDER_TYPE:
        return None
    user_id = _valid_identifier(identity.get("userId"))
    org_id = _valid_identifier(identity.get("orgId"))
    account_id = _valid_identifier(identity.get("accountId"))
    if user_id is None or org_id is None or account_id is None:
        return None

    metadata_map = sandbox.get("secretConnectorMetadataMap")
    if not isinstance(metadata_map, dict):
        return None

    codex_entries: dict[str, dict] = {}
    for alias, entry in metadata_map.items():
        if not isinstance(alias, str) or not isinstance(entry, dict):
            continue
        if (
            entry.get("sourceType") == "model-provider"
            and entry.get("metadataKey") == _CODEX_PROVIDER_TYPE
        ):
            codex_entries[alias] = entry

    if not _REQUIRED_SECRET_ALIASES.issubset(codex_entries):
        return None
    for entry in codex_entries.values():
        if entry.get("sourceId") != account_id or entry.get("sourceUserId") != user_id:
            return None

    return run_id, _valid_registered_at(sandbox.get("registeredAt")), account_id


def reconcile(sandboxes: dict, registry_identity: object) -> None:
    """Prune unregistered or re-registered sandboxes from corroboration state."""
    with _lock:
        if registry_identity is _store.last_registry:
            return

    # Project outside _lock; reject ambiguous duplicate runIds across sandboxes.
    seen_run_ids: set[str] = set()
    ambiguous_run_ids: set[str] = set()
    eligible: dict[str, tuple[int | None, str]] = {}
    for entry in sandboxes.values():
        if not isinstance(entry, dict):
            continue
        raw_run_id = entry.get("runId")
        if not isinstance(raw_run_id, str) or not raw_run_id:
            continue
        if raw_run_id in seen_run_ids:
            ambiguous_run_ids.add(raw_run_id)
            eligible.pop(raw_run_id, None)
            continue
        seen_run_ids.add(raw_run_id)
        binding = _extract_codex_binding(entry)
        if binding is not None:
            run_id, registered_at, account_id = binding
            if run_id not in ambiguous_run_ids:
                eligible[run_id] = (registered_at, account_id)

    with _lock:
        if registry_identity is _store.last_registry:
            return
        _store.last_registry = registry_identity

        for run_id in list(_store.runs):
            expected = eligible.get(run_id)
            current = _store.runs[run_id]
            if expected is None or (current.registered_at, current.account_id) != expected:
                _store.runs.pop(run_id).discard()

        for run_id, (registered_at, account_id) in eligible.items():
            if run_id in _store.runs:
                continue
            while len(_store.runs) >= MAX_RUNS:
                oldest_run_id = next(iter(_store.runs))
                _store.runs.pop(oldest_run_id).discard()
            _store.runs[run_id] = _RunBuffer(
                run_id=run_id,
                registered_at=registered_at,
                account_id=account_id,
            )


def _is_expected_request_host(raw_host: str) -> bool:
    normalized = raw_host.strip()
    if not normalized:
        return False
    if normalized.rstrip(".").lower() == _EXPECTED_HOST:
        return True
    candidate = (
        normalized[1:-1] if normalized.startswith("[") and normalized.endswith("]") else normalized
    )
    if "%" in candidate:
        return False
    try:
        ipaddress.ip_address(candidate)
    except ValueError:
        return False
    return True


def _matches_exact_codex_usage_request(flow: http.HTTPFlow) -> bool:
    if flow.request.method.upper() != "GET":
        return False
    if flow.request.scheme.lower() != "https":
        return False
    if flow.request.port != _HTTPS_PORT:
        return False
    trusted_host = flow_metadata.trusted_authority_host(flow.metadata)
    if not trusted_host or trusted_host.lower() != _EXPECTED_HOST:
        return False
    if not _is_expected_request_host(flow.request.host or ""):
        return False
    pretty_host = (flow.request.pretty_host or "").strip().rstrip(".").lower()
    if pretty_host != _EXPECTED_HOST:
        return False
    if flow.request.path != _EXPECTED_PATH or bool(flow.request.query):
        return False
    original_url = flow_metadata.original_url(flow.metadata)
    if not original_url:
        return False
    try:
        parsed = runtime_url_parsing.split_runtime_url(original_url)
        parsed_port = parsed.port
    except ValueError:
        return False
    return not (
        parsed.scheme.lower() != "https"
        or (parsed.hostname or "").lower() != _EXPECTED_HOST
        or parsed_port not in (None, _HTTPS_PORT)
        or parsed.path != _EXPECTED_PATH
        or parsed.query != ""
        or parsed.fragment != ""
        or parsed.username is not None
        or parsed.password is not None
    )


def prepare_flow(flow: http.HTTPFlow, firewall_name: str, sandbox_info: dict) -> None:
    """Attach corroboration tracking when the matched firewall and request are exact."""
    release_flow(flow)
    if firewall_name != _CODEX_FIREWALL_NAME:
        return
    if not _matches_exact_codex_usage_request(flow):
        return
    binding = _extract_codex_binding(sandbox_info)
    if binding is None:
        return
    run_id, registered_at, account_id = binding
    flow_run_id = flow_metadata.run_id(flow.metadata)
    if flow_run_id and flow_run_id != run_id:
        return

    with _lock:
        run = _store.runs.get(run_id)
        if (
            run is None
            or not run.retained
            or run.registered_at != registered_at
            or run.account_id != account_id
        ):
            return

    flow.metadata[_FLOW_STATE] = _FlowState(
        run_id=run_id,
        registered_at=registered_at,
        account_id=account_id,
    )


def confirm_auth_injected(flow: http.HTTPFlow) -> None:
    """Confirm that the proxy actually injected both Codex credential aliases."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState):
        return
    if (
        not _matches_exact_codex_usage_request(flow)
        or flow.metadata.get(metadata_keys.FIREWALL_NAME) != _CODEX_FIREWALL_NAME
        or flow.metadata.get(metadata_keys.FIREWALL_ACTION) in ("DENY", "BLOCK")
        or bool(flow.metadata.get(metadata_keys.FIREWALL_ERROR))
        or flow.metadata.get(metadata_keys.AUTH_URL_REWRITE) is True
    ):
        release_flow(flow)
        return
    resolved = flow.metadata.get(metadata_keys.AUTH_RESOLVED_SECRETS)
    if not isinstance(resolved, (list, tuple, set, frozenset)):
        release_flow(flow)
        return
    if not _REQUIRED_SECRET_ALIASES.issubset(resolved):
        release_flow(flow)
        return
    state.auth_injected = True


def _create_body_decoder(state: _FlowState, headers: http.Headers) -> bool:
    encoding = content_encoding.read_folded(headers)

    def feed_decoded(decoded: bytes) -> None:
        if state.overflowed:
            return
        if len(state.buf) + len(decoded) > MAX_DECODED_BYTES:
            state.overflowed = True
            state.buf.clear()
            return
        state.buf.extend(decoded)

    decoder = body_decoding.create_stream_decode_session(
        encoding,
        feed_decoded,
        should_continue=lambda: not state.overflowed,
    )
    if decoder is None:
        state.body_unverifiable = True
        return False
    state.decoder = decoder
    return True


def response_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], None] | None:
    """Return a bounded stream observer for eligible HTTP 200 Codex usage responses."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState) or not state.auth_injected or flow.response is None:
        return None
    if (
        bool(flow.metadata.get(metadata_keys.FIREWALL_ERROR))
        or bool(flow.metadata.get(metadata_keys.CONNECTOR_DIAGNOSTIC_SLUG))
        or flow.metadata.get(metadata_keys.FIREWALL_ACTION) in ("DENY", "BLOCK")
    ):
        release_flow(flow)
        return None
    if flow.response.status_code != _HTTP_STATUS_OK:
        return None
    if not _create_body_decoder(state, flow.response.headers):
        return None

    decoder = state.decoder
    if decoder is None:
        return None

    def observe(chunk: bytes) -> None:
        state.stream_hook_invoked = True
        if not chunk:
            state.stream_eof_seen = True
        if state.overflowed or state.decode_failed:
            return
        decoder.feed(chunk)
        if not chunk and decoder.finish_error() is not None:
            state.decode_failed = True
            state.buf.clear()

    return observe


def _strict_object_pairs(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON object key")
        result[key] = value
    return result


def _reject_constant(_value: str) -> object:
    raise ValueError("non-finite JSON constant")


def _check_json_depth(text: str, max_depth: int) -> bool:
    in_string = False
    escaped = False
    depth = 0
    for ch in text:
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
            continue
        if ch == '"':
            in_string = True
        elif ch in ("{", "["):
            depth += 1
            if depth > max_depth:
                return False
        elif ch in ("}", "]"):
            depth -= 1
            if depth < 0:
                return False
    return True


def _parse_int_bound(value: object, *, minimum: int, maximum: int = MAX_SAFE_INT) -> int:
    if isinstance(value, bool):
        raise TypeError("boolean is not an integer")
    if isinstance(value, int):
        result = value
    elif isinstance(value, float) and math.isfinite(value) and value.is_integer():
        result = int(value)
    else:
        raise TypeError("expected integer value")
    if result < minimum or result > maximum:
        raise ValueError("integer out of range")
    return result


def _parse_used_percent(value: object) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise TypeError("used_percent must be numeric")
    numeric = float(value)
    if not math.isfinite(numeric):
        raise ValueError("used_percent must be finite")
    return min(100.0, max(0.0, numeric)) + 0.0


def _normalize_plan_type(value: object) -> str | None:
    if value is None:
        return None
    if not isinstance(value, str):
        raise TypeError("plan_type must be a string")
    trimmed = value.strip()
    if (
        not trimmed
        or len(trimmed) > _MAX_PLAN_TYPE_BYTES
        or trimmed.lower() == "unknown"
        or not all(_PRINTABLE_ASCII_MIN <= ord(ch) <= _PRINTABLE_ASCII_MAX for ch in trimmed)
    ):
        return None
    return trimmed


def _extract_window(raw: object) -> dict[str, object] | None:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        raise TypeError("rate_limit window must be an object")
    window: dict[str, object] = {}
    if raw.get("used_percent") is not None:
        window["usedPercent"] = _parse_used_percent(raw["used_percent"])
    if raw.get("limit_window_seconds") is not None:
        window["limitWindowSeconds"] = _parse_int_bound(raw["limit_window_seconds"], minimum=1)
    if raw.get("reset_at") is not None:
        window["resetAtEpochSeconds"] = _parse_int_bound(raw["reset_at"], minimum=0)
    if raw.get("reset_after_seconds") is not None:
        window["resetAfterSeconds"] = _parse_int_bound(raw["reset_after_seconds"], minimum=0)
    return window


def _extract_credits(raw: object) -> dict[str, object] | None:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        raise TypeError("credits must be an object")
    unlimited = raw.get("unlimited")
    if unlimited is None:
        return None
    if not isinstance(unlimited, bool):
        raise TypeError("credits.unlimited must be a boolean")
    credits_out: dict[str, object] = {"unlimited": unlimited}
    raw_balance = raw.get("balance")
    if raw_balance is not None:
        if isinstance(raw_balance, str):
            trimmed = raw_balance.strip()
            if _CREDIT_BALANCE_RE.fullmatch(trimmed):
                numeric = float(trimmed)
                if math.isfinite(numeric) and numeric >= 0.0:
                    credits_out["balance"] = numeric + 0.0
        elif isinstance(raw_balance, (int, float)) and not isinstance(raw_balance, bool):
            numeric = float(raw_balance)
            if not math.isfinite(numeric) or numeric < 0.0:
                raise ValueError("credits.balance must be non-negative finite")
            credits_out["balance"] = numeric + 0.0
        else:
            raise TypeError("credits.balance must be string or number")
    return credits_out


def _extract_reset_credits_available_count(raw: object) -> int | None:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        raise TypeError("rate_limit_reset_credits must be an object")
    count = raw.get("available_count")
    if count is None:
        return None
    return _parse_int_bound(count, minimum=0)


def _extract_corroborated_body(raw_bytes: bytes) -> dict[str, object] | None:
    try:
        text = raw_bytes.decode("utf-8")
        if not _check_json_depth(text, MAX_JSON_DEPTH):
            return None
        parsed: object = json.loads(
            text,
            object_pairs_hook=_strict_object_pairs,
            parse_constant=_reject_constant,
        )
        if not isinstance(parsed, dict):
            return None

        body: dict[str, object] = {}
        plan_type = _normalize_plan_type(parsed.get("plan_type"))
        if plan_type is not None:
            body["planType"] = plan_type

        rate_limit = parsed.get("rate_limit")
        if rate_limit is not None:
            if not isinstance(rate_limit, dict):
                return None
            primary_window = _extract_window(rate_limit.get("primary_window"))
            if primary_window is not None:
                body["primaryWindow"] = primary_window
            secondary_window = _extract_window(rate_limit.get("secondary_window"))
            if secondary_window is not None:
                body["secondaryWindow"] = secondary_window

        credits_out = _extract_credits(parsed.get("credits"))
        if credits_out is not None:
            body["credits"] = credits_out

        available_count = _extract_reset_credits_available_count(
            parsed.get("rate_limit_reset_credits")
        )
        if available_count is not None:
            body["resetCreditsAvailableCount"] = available_count

        return body
    except TypeError, ValueError, UnicodeDecodeError, RecursionError:
        return None


def finalize_response(flow: http.HTTPFlow) -> None:
    """Finalize one completed HTTP response into the bounded per-run ring buffer."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if not isinstance(state, _FlowState):
        return

    try:
        if (
            not state.auth_injected
            or not _matches_exact_codex_usage_request(flow)
            or flow.response is None
            or bool(flow.metadata.get(metadata_keys.FIREWALL_ERROR))
            or bool(flow.metadata.get(metadata_keys.CONNECTOR_DIAGNOSTIC_SLUG))
            or flow.metadata.get(metadata_keys.FIREWALL_ACTION) in ("DENY", "BLOCK")
        ):
            return

        status_code = flow.response.status_code
        if not isinstance(status_code, int) or isinstance(status_code, bool):
            return
        if not _HTTP_STATUS_MIN <= status_code <= _HTTP_STATUS_MAX:
            return

        body_verified = False
        extracted_body: dict[str, object] | None = None

        if status_code == _HTTP_STATUS_OK:
            if not state.stream_hook_invoked:
                raw_content = flow.response.raw_content
                if raw_content is not None and _create_body_decoder(state, flow.response.headers):
                    decoder = state.decoder
                    if decoder is not None:
                        decoder.feed(raw_content)
                        decoder.feed(b"")
                        if decoder.finish_error() is not None:
                            state.decode_failed = True
                            state.buf.clear()
                elif raw_content is None:
                    state.body_unverifiable = True
            elif (
                not state.stream_eof_seen
                and state.decoder is not None
                and not state.overflowed
                and not state.decode_failed
            ):
                state.decoder.feed(b"")
                if state.decoder.finish_error() is not None:
                    state.decode_failed = True
                    state.buf.clear()

            if not state.body_unverifiable and not state.overflowed and not state.decode_failed:
                extracted_body = _extract_corroborated_body(bytes(state.buf))
                body_verified = extracted_body is not None

        observed_at_ms = time.time_ns() // 1_000_000
        with _lock:
            run = _store.runs.get(state.run_id)
            if (
                run is None
                or not run.retained
                or run.registered_at != state.registered_at
                or run.account_id != state.account_id
            ):
                return
            run.latest_seq += 1
            run.observations.append(
                _Observation(
                    seq=run.latest_seq,
                    observed_at_ms=observed_at_ms,
                    http_status=status_code,
                    body_verified=body_verified,
                    body=extracted_body if body_verified else None,
                )
            )
    finally:
        state.clear_buffer()


def release_flow(flow: http.HTTPFlow) -> None:
    """Discard in-flight buffers without emitting a false observation."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if isinstance(state, _FlowState):
        state.clear_buffer()


def observations(run_id: str, after_seq: int = 0) -> dict[str, object]:
    """Return bounded observations after ``after_seq`` for one registered run."""
    with _lock:
        run = _store.runs.get(run_id)
        if run is None or not run.retained:
            return {"state": "unavailable", "runId": run_id}
        filtered = [obs.to_wire() for obs in run.observations if obs.seq > after_seq]
        return {
            "state": "available",
            "runId": run_id,
            "latestSeq": run.latest_seq,
            "observations": filtered,
        }
