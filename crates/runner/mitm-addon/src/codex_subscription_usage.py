"""Bounded, allowlisted MITM observation for Codex subscription-usage reads.

Single host-side observation/extraction engine shared by both trigger modes:
- **Running sandboxes**: observes ``GET https://chatgpt.com/backend-api/wham/usage``
  authorized by ``model-provider:codex-oauth-token`` with unambiguous account-bound
  credentials injected by this proxy, and emits ``VM0_SUBSCRIPTION_USAGE_OBSERVATION_V1``
  records over the host-only addon stderr pipe.
- **EphemeralTasks**: observes ``GET https://chatgpt.com/backend-api/wham/usage``
  and ``GET https://chatgpt.com/backend-api/wham/rate-limit-reset-credits`` on
  admitted ephemeral flows where host egress rules inject both ``authorization``
  and ``chatgpt-account-id``, returning the allowlisted extracted payload to the
  ephemeral registry for synchronous delivery back to the API.

Raw response bytes are decoded incrementally up to ``MAX_DECODED_BYTES`` and
discarded immediately on overflow, release, or finalization.
"""

from __future__ import annotations

import ipaddress
import json
import math
import re
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import UTC, datetime

from mitmproxy import http

import addon_process_logging
import body_decoding
import content_encoding
import ephemeral_registry
import flow_metadata
import flow_metadata_keys as metadata_keys
import runtime_url_parsing

PREFIX = b"VM0_SUBSCRIPTION_USAGE_OBSERVATION_V1 "
MAX_DECODED_BYTES = 64 * 1024
MAX_SAFE_INT = (1 << 53) - 1

_FLOW_STATE = "_codex_subscription_usage_state"
_EPHEMERAL_FLOW_STATE = "_ephemeral_subscription_usage_state"
_CODEX_FIREWALL_NAME = "model-provider:codex-oauth-token"
_CODEX_PROVIDER_TYPE = "codex-oauth-token"
_REQUIRED_SECRET_ALIASES = frozenset({"CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"})
_REQUIRED_EPHEMERAL_INJECTED_HEADERS = frozenset({b"authorization", b"chatgpt-account-id"})
_EXPECTED_HOST = "chatgpt.com"
_EXPECTED_PATH = "/backend-api/wham/usage"
_RESET_CREDITS_PATH = "/backend-api/wham/rate-limit-reset-credits"
_HTTPS_PORT = 443
_HTTP_STATUS_OK = 200
_HTTP_STATUS_UNAUTHORIZED = 401
_PRINTABLE_ASCII_MIN = 0x21
_PRINTABLE_ASCII_MAX = 0x7E
_MAX_PLAN_TYPE_BYTES = 64
_MAX_RESET_CREDIT_ENTRIES = 512
_MIN_RFC3339_YEAR = 1970
_MAX_RFC3339_YEAR = 9999
_IDENTIFIER_RE = re.compile(r"[a-zA-Z0-9_.:/-]{1,192}")
_CREDIT_BALANCE_RE = re.compile(r"^\d+(?:\.\d+)?$")


@dataclass(slots=True)
class _BodyState:
    stream_started: bool = False
    stream_finished: bool = False
    zstd_buffered: bool = False
    body_invalid: bool = False
    decoder: body_decoding.StreamDecodeSession | None = None
    buf: bytearray = field(default_factory=bytearray)

    def invalidate_body(self) -> None:
        self.body_invalid = True
        self.buf.clear()

    def clear_buffer(self) -> None:
        self.buf.clear()
        self.decoder = None


@dataclass(slots=True)
class _FlowState(_BodyState):
    run_id: str = ""
    account_id: str = ""
    auth_injected: bool = False


@dataclass(slots=True)
class _EphemeralFlowState(_BodyState):
    path: str = ""


def _valid_identifier(value: object) -> str | None:
    return value if isinstance(value, str) and _IDENTIFIER_RE.fullmatch(value) else None


def _extract_codex_binding(sandbox: dict) -> tuple[str, str] | None:
    """Return ``(run_id, account_id)`` when opted-in Codex bindings are unambiguous."""
    if sandbox.get("observeSubscriptionUsage") is not True:
        return None
    run_id = _valid_identifier(sandbox.get("runId"))
    if run_id is None:
        return None
    identity = sandbox.get("subscriptionUsageIdentity")
    if not isinstance(identity, dict) or identity.get("providerType") != _CODEX_PROVIDER_TYPE:
        return None
    user_id = _valid_identifier(identity.get("userId"))
    org_id = _valid_identifier(identity.get("orgId"))
    account_id = _valid_identifier(identity.get("accountId"))
    if user_id is None or org_id is None or account_id is None:
        return None

    metadata_map = sandbox.get("secretConnectorMetadataMap")
    if not isinstance(metadata_map, dict):
        return None

    codex_entries = {
        alias: entry
        for alias, entry in metadata_map.items()
        if isinstance(alias, str)
        and isinstance(entry, dict)
        and entry.get("sourceType") == "model-provider"
        and entry.get("metadataKey") == _CODEX_PROVIDER_TYPE
    }
    if not _REQUIRED_SECRET_ALIASES.issubset(codex_entries):
        return None
    if any(
        entry.get("sourceId") != account_id or entry.get("sourceUserId") != user_id
        for entry in codex_entries.values()
    ):
        return None

    return run_id, account_id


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
    if (
        flow.request.method.upper() != "GET"
        or flow.request.scheme.lower() != "https"
        or flow.request.port != _HTTPS_PORT
        or flow.request.path != _EXPECTED_PATH
        or bool(flow.request.query)
    ):
        return False
    trusted_host = flow_metadata.trusted_authority_host(flow.metadata)
    if not trusted_host or trusted_host.lower() != _EXPECTED_HOST:
        return False
    if not _is_expected_request_host(flow.request.host or ""):
        return False
    if (flow.request.pretty_host or "").strip().rstrip(".").lower() != _EXPECTED_HOST:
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


def _is_blocked_or_errored(flow: http.HTTPFlow) -> bool:
    return (
        bool(flow.metadata.get(metadata_keys.FIREWALL_ERROR))
        or bool(flow.metadata.get(metadata_keys.CONNECTOR_DIAGNOSTIC_SLUG))
        or flow.metadata.get(metadata_keys.FIREWALL_ACTION) in ("DENY", "BLOCK")
    )


def _auth_invariants_hold(flow: http.HTTPFlow, state: _FlowState) -> bool:
    flow_run_id = flow_metadata.run_id(flow.metadata)
    if flow_run_id and flow_run_id != state.run_id:
        return False
    resolved = flow.metadata.get(metadata_keys.AUTH_RESOLVED_SECRETS)
    return (
        _matches_exact_codex_usage_request(flow)
        and flow.metadata.get(metadata_keys.FIREWALL_NAME) == _CODEX_FIREWALL_NAME
        and not _is_blocked_or_errored(flow)
        and flow.metadata.get(metadata_keys.AUTH_URL_REWRITE) is not True
        and isinstance(resolved, (list, tuple, set, frozenset))
        and _REQUIRED_SECRET_ALIASES.issubset(resolved)
    )


def prepare_flow(flow: http.HTTPFlow, firewall_name: str, sandbox_info: dict) -> None:
    """Attach observation tracking when the matched firewall and request are exact."""
    release_flow(flow)
    if firewall_name != _CODEX_FIREWALL_NAME or not _matches_exact_codex_usage_request(flow):
        return
    binding = _extract_codex_binding(sandbox_info)
    if binding is None:
        return
    run_id, account_id = binding
    flow_run_id = flow_metadata.run_id(flow.metadata)
    if flow_run_id and flow_run_id != run_id:
        return
    flow.metadata[_FLOW_STATE] = _FlowState(run_id=run_id, account_id=account_id)


def confirm_auth_injected(flow: http.HTTPFlow) -> None:
    """Confirm that the proxy actually injected both Codex credential aliases."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState):
        return
    if not _auth_invariants_hold(flow, state):
        release_flow(flow)
        return
    state.auth_injected = True


def _create_body_decoder(state: _BodyState, encoding: str | None) -> bool:
    def feed_decoded(decoded: bytes) -> None:
        if state.body_invalid:
            return
        if len(state.buf) + len(decoded) > MAX_DECODED_BYTES:
            state.invalidate_body()
            return
        state.buf.extend(decoded)

    decoder = body_decoding.create_stream_decode_session(
        encoding,
        feed_decoded,
        should_continue=lambda: not state.body_invalid,
    )
    if decoder is None:
        state.invalidate_body()
        return False
    state.decoder = decoder
    return True


def _finish_decoder(state: _BodyState) -> None:
    if state.decoder is None or state.body_invalid:
        return
    state.decoder.feed(b"")
    if state.decoder.finish_error() is not None:
        state.invalidate_body()


def _decode_buffered_zstd(raw_bytes: bytes, headers: http.Headers) -> bytes | None:
    if len(raw_bytes) > MAX_DECODED_BYTES:
        return None
    decoded, error = body_decoding.decompress_json_usage_body(
        raw_bytes,
        headers,
        max_output=MAX_DECODED_BYTES,
    )
    if error is not None:
        return None
    return decoded


def _make_stream_observer(
    state: _BodyState, response: http.Response
) -> Callable[[bytes], None] | None:
    if response.status_code != _HTTP_STATUS_OK:
        return None
    encoding = content_encoding.read_folded(response.headers)
    if encoding == "zstd":
        state.zstd_buffered = True

        def observe_zstd(chunk: bytes) -> None:
            state.stream_started = True
            if not chunk:
                state.stream_finished = True
                return
            if state.body_invalid:
                return
            if len(state.buf) + len(chunk) > MAX_DECODED_BYTES:
                state.invalidate_body()
                return
            state.buf.extend(chunk)

        return observe_zstd

    if not _create_body_decoder(state, encoding) or state.decoder is None:
        return None

    decoder = state.decoder

    def observe(chunk: bytes) -> None:
        state.stream_started = True
        if not chunk:
            state.stream_finished = True
            _finish_decoder(state)
            return
        if not state.body_invalid:
            decoder.feed(chunk)

    return observe


def _resolve_decoded_body(state: _BodyState, response: http.Response) -> bytes | None:
    decoded_bytes: bytes | None = None
    if not state.stream_started and not state.body_invalid:
        raw_content = response.raw_content
        encoding = content_encoding.read_folded(response.headers)
        if raw_content is None:
            state.invalidate_body()
        elif encoding == "zstd":
            decoded_bytes = _decode_buffered_zstd(raw_content, response.headers)
            if decoded_bytes is None:
                state.invalidate_body()
        elif _create_body_decoder(state, encoding) and state.decoder:
            state.decoder.feed(raw_content)
            _finish_decoder(state)
            decoded_bytes = bytes(state.buf)
    elif state.zstd_buffered and not state.body_invalid:
        decoded_bytes = _decode_buffered_zstd(bytes(state.buf), response.headers)
        if decoded_bytes is None:
            state.invalidate_body()
    elif not state.body_invalid:
        if state.stream_started and not state.stream_finished:
            _finish_decoder(state)
        decoded_bytes = bytes(state.buf)

    if state.body_invalid or decoded_bytes is None:
        return None
    return decoded_bytes


def response_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], None] | None:
    """Return a bounded stream observer for eligible HTTP 200 Codex usage responses."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState) or not state.auth_injected or flow.response is None:
        return None
    if not _auth_invariants_hold(flow, state):
        release_flow(flow)
        return None
    return _make_stream_observer(state, flow.response)


def _strict_object_pairs(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON object key")
        result[key] = value
    return result


def _reject_constant(_value: str) -> object:
    raise ValueError("non-finite JSON constant")


def _parse_int(value: object, *, minimum: int) -> int:
    if isinstance(value, bool):
        raise TypeError("boolean is not an integer")
    if isinstance(value, int):
        result = value
    elif isinstance(value, float) and math.isfinite(value) and value.is_integer():
        result = int(value)
    else:
        raise TypeError("expected integer")
    if result < minimum or result > MAX_SAFE_INT:
        raise ValueError("integer out of range")
    return result


def _parse_used_percent(value: object) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise TypeError("expected number")
    try:
        numeric = float(value)
    except OverflowError as exc:
        raise ValueError("expected finite number") from exc
    if not math.isfinite(numeric):
        raise ValueError("expected finite number")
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


def _parse_optional_window_int(value: object, *, minimum: int) -> int | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise TypeError("expected number")
    if isinstance(value, float) and not math.isfinite(value):
        raise ValueError("expected finite number")
    if value < minimum:
        return None
    truncated = value if isinstance(value, int) else math.trunc(value)
    if truncated > MAX_SAFE_INT:
        return None
    return truncated


def _extract_window(raw: object) -> dict[str, object] | None:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        raise TypeError("window must be an object")
    window: dict[str, object] = {}
    if raw.get("used_percent") is not None:
        window["usedPercent"] = _parse_used_percent(raw["used_percent"])
    if raw.get("limit_window_seconds") is not None:
        limit_window_seconds = _parse_optional_window_int(raw["limit_window_seconds"], minimum=1)
        if limit_window_seconds is not None:
            window["limitWindowSeconds"] = limit_window_seconds
    if raw.get("reset_at") is not None:
        reset_at = _parse_optional_window_int(raw["reset_at"], minimum=0)
        if reset_at is not None:
            window["resetAtEpochSeconds"] = reset_at
    if raw.get("reset_after_seconds") is not None:
        reset_after_seconds = _parse_optional_window_int(raw["reset_after_seconds"], minimum=0)
        if reset_after_seconds is not None:
            window["resetAfterSeconds"] = reset_after_seconds
    if not any(
        key in window for key in ("usedPercent", "resetAtEpochSeconds", "resetAfterSeconds")
    ):
        return None
    return window


def _extract_credits(raw: object) -> dict[str, object] | None:
    if not isinstance(raw, dict) or not isinstance(raw.get("unlimited"), bool):
        return None
    out: dict[str, object] = {"unlimited": raw["unlimited"], "balance": None}
    balance = raw.get("balance")
    if isinstance(balance, str):
        trimmed = balance.strip()
        if _CREDIT_BALANCE_RE.fullmatch(trimmed):
            numeric = float(trimmed)
            if math.isfinite(numeric) and numeric >= 0.0:
                out["balance"] = numeric + 0.0
    elif isinstance(balance, (int, float)) and not isinstance(balance, bool):
        try:
            numeric = float(balance)
        except OverflowError:
            numeric = math.inf
        if math.isfinite(numeric) and numeric >= 0.0:
            out["balance"] = numeric + 0.0
    return out


def _extract_body(raw_bytes: bytes) -> dict[str, object] | None:
    try:
        parsed: object = json.loads(
            raw_bytes.decode("utf-8"),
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
            primary = _extract_window(rate_limit.get("primary_window"))
            if primary is not None:
                body["primaryWindow"] = primary
            secondary = _extract_window(rate_limit.get("secondary_window"))
            if secondary is not None:
                body["secondaryWindow"] = secondary

        credits_out = _extract_credits(parsed.get("credits"))
        if credits_out is not None:
            body["credits"] = credits_out

        reset_credits = parsed.get("rate_limit_reset_credits")
        if reset_credits is not None:
            if not isinstance(reset_credits, dict):
                return None
            count = reset_credits.get("available_count")
            if count is not None:
                body["resetCreditsAvailableCount"] = _parse_int(count, minimum=0)

        return body or None
    except TypeError, ValueError, OverflowError, UnicodeDecodeError, RecursionError:
        return None


def _parse_rfc3339_utc(value: str) -> datetime | None:
    if not value or ("T" not in value and "t" not in value):
        return None
    try:
        parsed = datetime.fromisoformat(value)
        if parsed.tzinfo is None:
            return None
        utc = parsed.astimezone(UTC)
    except ValueError, OverflowError:
        return None
    if not _MIN_RFC3339_YEAR <= utc.year <= _MAX_RFC3339_YEAR:
        return None
    return utc


def _extract_reset_credit_details(
    raw_bytes: bytes, *, now_epoch: float | None = None
) -> dict[str, object] | None:
    try:
        parsed: object = json.loads(
            raw_bytes.decode("utf-8"),
            object_pairs_hook=_strict_object_pairs,
            parse_constant=_reject_constant,
        )
        if not isinstance(parsed, dict):
            return None
        raw_credits = parsed.get("credits")
        if raw_credits is None:
            return {"nextExpiresAt": None}
        if not isinstance(raw_credits, list) or len(raw_credits) > _MAX_RESET_CREDIT_ENTRIES:
            return None

        now_dt = datetime.fromtimestamp(time.time() if now_epoch is None else now_epoch, tz=UTC)
        earliest: datetime | None = None
        for entry in raw_credits:
            if not isinstance(entry, dict):
                return None
            status = entry.get("status")
            if status is not None and not isinstance(status, str):
                return None
            raw_expires = entry.get("expires_at")
            if raw_expires is not None and not isinstance(raw_expires, str):
                return None
            if status != "available" or not raw_expires:
                continue
            candidate = _parse_rfc3339_utc(raw_expires)
            if (
                candidate is not None
                and candidate > now_dt
                and (earliest is None or candidate < earliest)
            ):
                earliest = candidate

        return {
            "nextExpiresAt": (
                earliest.isoformat().replace("+00:00", "Z") if earliest is not None else None
            )
        }
    except TypeError, ValueError, OverflowError, UnicodeDecodeError, RecursionError:
        return None


def finalize_response(flow: http.HTTPFlow) -> None:
    """Emit one allowlisted Codex usage observation over the host-only addon pipe."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if not isinstance(state, _FlowState):
        return

    try:
        if (
            not state.auth_injected
            or flow.response is None
            or not _auth_invariants_hold(flow, state)
        ):
            return

        status_code = flow.response.status_code
        extracted_body: dict[str, object] | None = None
        if status_code == _HTTP_STATUS_OK:
            decoded_bytes = _resolve_decoded_body(state, flow.response)
            if decoded_bytes is None:
                return
            extracted_body = _extract_body(decoded_bytes)
            if extracted_body is None:
                return
        elif status_code != _HTTP_STATUS_UNAUTHORIZED:
            return

        payload: dict[str, object] = {
            "runId": state.run_id,
            "accountId": state.account_id,
            "observedAtMs": time.time_ns() // 1_000_000,
            "httpStatus": status_code,
        }
        if extracted_body is not None:
            payload["body"] = extracted_body
        record = (
            PREFIX + json.dumps(payload, separators=(",", ":"), allow_nan=False).encode() + b"\n"
        )
        addon_process_logging.write_addon_pipe_record(record)
    finally:
        state.clear_buffer()


def release_flow(flow: http.HTTPFlow) -> None:
    """Discard in-flight buffers without emitting a false observation."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if isinstance(state, _FlowState):
        state.clear_buffer()


def _matches_exact_ephemeral_codex_request(
    flow: http.HTTPFlow, rule: ephemeral_registry.Rule, path: str
) -> bool:
    if (
        rule.host != _EXPECTED_HOST
        or rule.port != _HTTPS_PORT
        or path not in (_EXPECTED_PATH, _RESET_CREDITS_PATH)
        or flow.request.method.upper() != "GET"
        or flow.request.scheme.lower() != "https"
        or flow.request.port != _HTTPS_PORT
        or flow.request.path != path
        or bool(flow.request.query)
    ):
        return False
    injected_names = {name for name, _ in rule.inject_headers}
    return _REQUIRED_EPHEMERAL_INJECTED_HEADERS.issubset(injected_names)


def prepare_ephemeral_flow(flow: http.HTTPFlow, rule: ephemeral_registry.Rule, path: str) -> None:
    """Attach bounded allowlisted observation to admitted Codex ephemeral requests."""
    release_ephemeral_flow(flow)
    if not _matches_exact_ephemeral_codex_request(flow, rule, path):
        return
    flow.metadata[_EPHEMERAL_FLOW_STATE] = _EphemeralFlowState(path=path)


def ephemeral_response_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], None] | None:
    """Return a bounded stream observer for admitted HTTP 200 Codex ephemeral responses."""
    state = flow.metadata.get(_EPHEMERAL_FLOW_STATE)
    if not isinstance(state, _EphemeralFlowState) or flow.response is None:
        return None
    if (
        flow.request.method.upper() != "GET"
        or flow.request.path != state.path
        or bool(flow.request.query)
    ):
        release_ephemeral_flow(flow)
        return None
    return _make_stream_observer(state, flow.response)


def finalize_ephemeral_response(
    flow: http.HTTPFlow,
) -> tuple[dict[str, object] | None, dict[str, object] | None]:
    """Return ``(subscription_usage_body, reset_credit_details)`` for an ephemeral flow."""
    state = flow.metadata.pop(_EPHEMERAL_FLOW_STATE, None)
    if not isinstance(state, _EphemeralFlowState):
        return None, None
    try:
        if (
            flow.response is None
            or flow.response.status_code != _HTTP_STATUS_OK
            or flow.request.method.upper() != "GET"
            or flow.request.path != state.path
            or bool(flow.request.query)
        ):
            return None, None
        decoded_bytes = _resolve_decoded_body(state, flow.response)
        if decoded_bytes is None:
            return None, None
        if state.path == _EXPECTED_PATH:
            return _extract_body(decoded_bytes), None
        if state.path == _RESET_CREDITS_PATH:
            return None, _extract_reset_credit_details(decoded_bytes)
        return None, None
    finally:
        state.clear_buffer()


def release_ephemeral_flow(flow: http.HTTPFlow) -> None:
    """Discard ephemeral observation buffers without recording a partial body."""
    state = flow.metadata.pop(_EPHEMERAL_FLOW_STATE, None)
    if isinstance(state, _EphemeralFlowState):
        state.clear_buffer()
