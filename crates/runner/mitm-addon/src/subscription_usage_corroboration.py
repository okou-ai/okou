"""Bounded, allowlisted MITM observation for Codex subscription-usage reads.

Observes exact Codex quota responses (``GET https://chatgpt.com/backend-api/wham/usage``)
authorized by the ``model-provider:codex-oauth-token`` firewall using unambiguous
account-bound credentials injected by this proxy.

Raw response bytes are decoded incrementally up to ``MAX_DECODED_BYTES`` and
discarded immediately on overflow, release, or finalization. Only parsed
allowlisted quota/plan/credit fields (or HTTP 401 auth rejections) are emitted
over the host-only addon pipe to the Runner.
"""

from __future__ import annotations

import json
import math
import re
import time
from collections.abc import Callable
from dataclasses import dataclass, field

from mitmproxy import http

import addon_process_logging
import body_decoding
import content_encoding
import flow_metadata
import flow_metadata_keys as metadata_keys

PREFIX = b"VM0_SUBSCRIPTION_USAGE_OBSERVATION_V1 "
MAX_DECODED_BYTES = 64 * 1024
MAX_SAFE_INT = (1 << 53) - 1

_FLOW_STATE = "_subscription_usage_corroboration_state"
_CODEX_FIREWALL_NAME = "model-provider:codex-oauth-token"
_CODEX_PROVIDER_TYPE = "codex-oauth-token"
_REQUIRED_SECRET_ALIASES = frozenset({"CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"})
_EXPECTED_HOST = "chatgpt.com"
_EXPECTED_PATH = "/backend-api/wham/usage"
_HTTPS_PORT = 443
_HTTP_STATUS_OK = 200
_HTTP_STATUS_UNAUTHORIZED = 401
_MAX_PLAN_TYPE_BYTES = 64
_IDENTIFIER_RE = re.compile(r"[a-zA-Z0-9_.:/-]{1,192}")
_CREDIT_BALANCE_RE = re.compile(r"^\d+(?:\.\d+)?$")


@dataclass(slots=True)
class _FlowState:
    run_id: str
    account_id: str
    auth_injected: bool = False
    stream_started: bool = False
    stream_finished: bool = False
    body_invalid: bool = False
    decoder: body_decoding.StreamDecodeSession | None = None
    buf: bytearray = field(default_factory=bytearray)

    def invalidate_body(self) -> None:
        self.body_invalid = True
        self.buf.clear()

    def clear_buffer(self) -> None:
        self.buf.clear()
        self.decoder = None


def _valid_identifier(value: object) -> str | None:
    return value if isinstance(value, str) and _IDENTIFIER_RE.fullmatch(value) else None


def _extract_codex_binding(sandbox: dict) -> tuple[str, str] | None:
    """Return ``(run_id, account_id)`` when Codex bindings are unambiguous."""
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


def _matches_codex_usage_request(flow: http.HTTPFlow) -> bool:
    trusted_host = flow_metadata.trusted_authority_host(flow.metadata)
    return (
        flow.request.method.upper() == "GET"
        and flow.request.scheme.lower() == "https"
        and flow.request.port == _HTTPS_PORT
        and flow.request.path == _EXPECTED_PATH
        and not flow.request.query
        and bool(trusted_host)
        and trusted_host.lower() == _EXPECTED_HOST
    )


def _is_blocked_or_errored(flow: http.HTTPFlow) -> bool:
    return (
        bool(flow.metadata.get(metadata_keys.FIREWALL_ERROR))
        or bool(flow.metadata.get(metadata_keys.CONNECTOR_DIAGNOSTIC_SLUG))
        or flow.metadata.get(metadata_keys.FIREWALL_ACTION) in ("DENY", "BLOCK")
    )


def prepare_flow(flow: http.HTTPFlow, firewall_name: str, sandbox_info: dict) -> None:
    """Attach observation tracking when the matched firewall and request are exact."""
    release_flow(flow)
    if firewall_name != _CODEX_FIREWALL_NAME or not _matches_codex_usage_request(flow):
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
    resolved = flow.metadata.get(metadata_keys.AUTH_RESOLVED_SECRETS)
    if (
        flow.metadata.get(metadata_keys.FIREWALL_NAME) != _CODEX_FIREWALL_NAME
        or _is_blocked_or_errored(flow)
        or flow.metadata.get(metadata_keys.AUTH_URL_REWRITE) is True
        or not isinstance(resolved, (list, tuple, set, frozenset))
        or not _REQUIRED_SECRET_ALIASES.issubset(resolved)
    ):
        release_flow(flow)
        return
    state.auth_injected = True


def _create_body_decoder(state: _FlowState, headers: http.Headers) -> bool:
    encoding = content_encoding.read_folded(headers)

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


def _finish_decoder(state: _FlowState) -> None:
    if state.decoder is None or state.body_invalid:
        return
    state.decoder.feed(b"")
    if state.decoder.finish_error() is not None:
        state.invalidate_body()


def response_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], None] | None:
    """Return a bounded stream observer for eligible HTTP 200 Codex usage responses."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState) or not state.auth_injected or flow.response is None:
        return None
    if _is_blocked_or_errored(flow):
        release_flow(flow)
        return None
    if flow.response.status_code != _HTTP_STATUS_OK:
        return None
    if not _create_body_decoder(state, flow.response.headers) or state.decoder is None:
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


def _parse_int(value: object, *, minimum: int) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        raise TypeError("expected integer")
    if value < minimum or value > MAX_SAFE_INT:
        raise ValueError("integer out of range")
    return value


def _parse_used_percent(value: object) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise TypeError("expected number")
    numeric = float(value)
    if not math.isfinite(numeric):
        raise ValueError("expected finite number")
    return min(100.0, max(0.0, numeric)) + 0.0


def _extract_window(raw: object) -> dict[str, object] | None:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        raise TypeError("window must be an object")
    window: dict[str, object] = {}
    if raw.get("used_percent") is not None:
        window["usedPercent"] = _parse_used_percent(raw["used_percent"])
    if raw.get("limit_window_seconds") is not None:
        window["limitWindowSeconds"] = _parse_int(raw["limit_window_seconds"], minimum=1)
    if raw.get("reset_at") is not None:
        window["resetAtEpochSeconds"] = _parse_int(raw["reset_at"], minimum=0)
    if raw.get("reset_after_seconds") is not None:
        window["resetAfterSeconds"] = _parse_int(raw["reset_after_seconds"], minimum=0)
    return window


def _extract_credits(raw: object) -> dict[str, object] | None:
    if not isinstance(raw, dict) or not isinstance(raw.get("unlimited"), bool):
        return None
    out: dict[str, object] = {"unlimited": raw["unlimited"]}
    balance = raw.get("balance")
    if isinstance(balance, str):
        trimmed = balance.strip()
        if _CREDIT_BALANCE_RE.fullmatch(trimmed):
            numeric = float(trimmed)
            if math.isfinite(numeric) and numeric >= 0.0:
                out["balance"] = numeric + 0.0
    elif isinstance(balance, (int, float)) and not isinstance(balance, bool):
        numeric = float(balance)
        if math.isfinite(numeric) and numeric >= 0.0:
            out["balance"] = numeric + 0.0
    return out


def _extract_body(raw_bytes: bytes) -> dict[str, object] | None:
    try:
        parsed: object = json.loads(raw_bytes.decode("utf-8"))
        if not isinstance(parsed, dict):
            return None

        body: dict[str, object] = {}
        raw_plan = parsed.get("plan_type")
        if raw_plan is not None:
            if not isinstance(raw_plan, str):
                return None
            trimmed = raw_plan.strip()
            if trimmed and len(trimmed) <= _MAX_PLAN_TYPE_BYTES and trimmed.lower() != "unknown":
                body["planType"] = trimmed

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

        return body
    except TypeError, ValueError, UnicodeDecodeError, RecursionError:
        return None


def finalize_response(flow: http.HTTPFlow) -> None:
    """Emit one allowlisted Codex usage observation over the host-only addon pipe."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if not isinstance(state, _FlowState):
        return

    try:
        if not state.auth_injected or flow.response is None or _is_blocked_or_errored(flow):
            return

        status_code = flow.response.status_code
        extracted_body: dict[str, object] | None = None
        if status_code == _HTTP_STATUS_OK:
            if not state.stream_started:
                raw_content = flow.response.raw_content
                if raw_content is None:
                    state.invalidate_body()
                elif _create_body_decoder(state, flow.response.headers) and state.decoder:
                    state.decoder.feed(raw_content)
                    _finish_decoder(state)
            elif not state.stream_finished:
                _finish_decoder(state)

            if state.body_invalid:
                return
            extracted_body = _extract_body(bytes(state.buf))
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
