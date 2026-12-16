"""Bounded MITM JSON passthrough for running-sandbox subscription-usage reads.

Observes exact provider quota/plan endpoints authorized by
``model-provider:codex-oauth-token``, ``model-provider:antigravity``, or
``model-provider:claude-code-oauth-usage`` with unambiguous account-bound
credentials injected by this proxy, and posts a bounded best-effort webhook to
``POST /api/webhooks/subscription-usage`` using the host-only ``firewallToken``.

MITM performs no provider-specific schema parsing: it decodes up to
``MAX_DECODED_BYTES``, validates a UTF-8 JSON object compacting to at most
``MAX_COMPACT_JSON_BYTES``, and forwards the raw compact JSON string to the API.
Raw response bytes are discarded immediately on overflow, release, or finalization.
"""

from __future__ import annotations

import asyncio
import ipaddress
import json
import re
import time
from collections.abc import Callable
from dataclasses import dataclass, field

from mitmproxy import http

import body_decoding
import content_encoding
import flow_metadata
import flow_metadata_keys as metadata_keys
import platform_api
import platform_http_transport
import runtime_url_parsing
from logging_utils import log_proxy_entry

MAX_DECODED_BYTES = 64 * 1024
MAX_COMPACT_JSON_BYTES = 16 * 1024

_WEBHOOK_PATH = "/api/webhooks/subscription-usage"
_FORWARD_TIMEOUT_SECONDS = 5.0
_MAX_IN_FLIGHT_RUN_FORWARDS = 4
_FLOW_STATE = "_codex_subscription_usage_state"
_HTTPS_PORT = 443
_HTTP_STATUS_OK = 200
_HTTP_STATUS_UNAUTHORIZED = 401
_HTTP_STATUS_FORBIDDEN = 403
_IDENTIFIER_RE = re.compile(r"[a-zA-Z0-9_.:/-]{1,192}")

_run_forward_tasks: set[asyncio.Task[None]] = set()


@dataclass(frozen=True, slots=True)
class _TargetSpec:
    firewall_name: str
    provider_type: str
    required_secrets: frozenset[str]
    require_metadata_map_entries: bool
    method: str
    host: str
    path: str
    endpoint: str
    body_statuses: frozenset[int]
    optional_body_statuses: frozenset[int]
    status_only_statuses: frozenset[int]


_TARGETS_BY_FIREWALL: dict[str, tuple[_TargetSpec, ...]] = {
    "model-provider:codex-oauth-token": (
        _TargetSpec(
            firewall_name="model-provider:codex-oauth-token",
            provider_type="codex-oauth-token",
            required_secrets=frozenset({"CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"}),
            require_metadata_map_entries=True,
            method="GET",
            host="chatgpt.com",
            path="/backend-api/wham/usage",
            endpoint="usage",
            body_statuses=frozenset({_HTTP_STATUS_OK}),
            optional_body_statuses=frozenset(),
            status_only_statuses=frozenset({_HTTP_STATUS_UNAUTHORIZED}),
        ),
    ),
    "model-provider:antigravity": (
        _TargetSpec(
            firewall_name="model-provider:antigravity",
            provider_type="antigravity",
            required_secrets=frozenset({"ANTIGRAVITY_ACCESS_TOKEN"}),
            require_metadata_map_entries=False,
            method="POST",
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:loadCodeAssist",
            endpoint="load_code_assist",
            body_statuses=frozenset({_HTTP_STATUS_OK, _HTTP_STATUS_FORBIDDEN}),
            optional_body_statuses=frozenset({_HTTP_STATUS_FORBIDDEN}),
            status_only_statuses=frozenset(),
        ),
        _TargetSpec(
            firewall_name="model-provider:antigravity",
            provider_type="antigravity",
            required_secrets=frozenset({"ANTIGRAVITY_ACCESS_TOKEN"}),
            require_metadata_map_entries=False,
            method="POST",
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:retrieveUserQuotaSummary",
            endpoint="quota_summary",
            body_statuses=frozenset({_HTTP_STATUS_OK, _HTTP_STATUS_FORBIDDEN}),
            optional_body_statuses=frozenset({_HTTP_STATUS_FORBIDDEN}),
            status_only_statuses=frozenset(),
        ),
    ),
    "model-provider:claude-code-oauth-usage": (
        _TargetSpec(
            firewall_name="model-provider:claude-code-oauth-usage",
            provider_type="claude-code-oauth-token",
            required_secrets=frozenset({"CLAUDE_CODE_OAUTH_TOKEN"}),
            require_metadata_map_entries=True,
            method="GET",
            host="api.anthropic.com",
            path="/api/oauth/usage",
            endpoint="usage",
            body_statuses=frozenset({_HTTP_STATUS_OK}),
            optional_body_statuses=frozenset(),
            status_only_statuses=frozenset({_HTTP_STATUS_UNAUTHORIZED, _HTTP_STATUS_FORBIDDEN}),
        ),
    ),
}


@dataclass(slots=True)
class _FlowState:
    target: _TargetSpec
    run_id: str = ""
    account_id: str = ""
    firewall_token: str = field(default="", repr=False)
    auth_injected: bool = False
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


def _valid_identifier(value: object) -> str | None:
    return value if isinstance(value, str) and _IDENTIFIER_RE.fullmatch(value) else None


def _extract_provider_binding(sandbox: dict, target: _TargetSpec) -> tuple[str, str, str] | None:
    """Return ``(run_id, account_id, firewall_token)`` for opted-in provider runs."""
    if sandbox.get("observeSubscriptionUsage") is not True:
        return None
    run_id = _valid_identifier(sandbox.get("runId"))
    if run_id is None:
        return None
    firewall_token = sandbox.get("firewallToken")
    if not isinstance(firewall_token, str) or not firewall_token:
        return None
    identity = sandbox.get("subscriptionUsageIdentity")
    if not isinstance(identity, dict) or identity.get("providerType") != target.provider_type:
        return None
    user_id = _valid_identifier(identity.get("userId"))
    org_id = _valid_identifier(identity.get("orgId"))
    account_id = _valid_identifier(identity.get("accountId"))
    if user_id is None or org_id is None or account_id is None:
        return None

    metadata_map = sandbox.get("secretConnectorMetadataMap")
    if target.require_metadata_map_entries:
        if not isinstance(metadata_map, dict):
            return None
    elif metadata_map is not None and not isinstance(metadata_map, dict):
        return None

    provider_entries = (
        {
            alias: entry
            for alias, entry in metadata_map.items()
            if isinstance(alias, str)
            and isinstance(entry, dict)
            and entry.get("sourceType") == "model-provider"
            and entry.get("metadataKey") == target.provider_type
        }
        if isinstance(metadata_map, dict)
        else {}
    )
    if target.require_metadata_map_entries and not target.required_secrets.issubset(
        provider_entries
    ):
        return None
    if any(
        entry.get("sourceId") != account_id or entry.get("sourceUserId") != user_id
        for entry in provider_entries.values()
    ):
        return None

    return run_id, account_id, firewall_token


def _is_expected_request_host(raw_host: str, expected_host: str) -> bool:
    normalized = raw_host.strip()
    if not normalized:
        return False
    if normalized.rstrip(".").lower() == expected_host:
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


def _matches_exact_target_request(flow: http.HTTPFlow, target: _TargetSpec) -> bool:
    if (
        flow.request.method.upper() != target.method
        or flow.request.scheme.lower() != "https"
        or flow.request.port != _HTTPS_PORT
        or flow.request.path != target.path
        or bool(flow.request.query)
    ):
        return False
    trusted_host = flow_metadata.trusted_authority_host(flow.metadata)
    if not trusted_host or trusted_host.lower() != target.host:
        return False
    if not _is_expected_request_host(flow.request.host or "", target.host):
        return False
    if (flow.request.pretty_host or "").strip().rstrip(".").lower() != target.host:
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
        or (parsed.hostname or "").lower() != target.host
        or parsed_port not in (None, _HTTPS_PORT)
        or parsed.path != target.path
        or parsed.query != ""
        or parsed.fragment != ""
        or parsed.username is not None
        or parsed.password is not None
    )


def _match_target(flow: http.HTTPFlow, firewall_name: str) -> _TargetSpec | None:
    for candidate in _TARGETS_BY_FIREWALL.get(firewall_name, ()):
        if _matches_exact_target_request(flow, candidate):
            return candidate
    return None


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
        _matches_exact_target_request(flow, state.target)
        and flow.metadata.get(metadata_keys.FIREWALL_NAME) == state.target.firewall_name
        and not _is_blocked_or_errored(flow)
        and flow.metadata.get(metadata_keys.AUTH_URL_REWRITE) is not True
        and isinstance(resolved, (list, tuple, set, frozenset))
        and state.target.required_secrets.issubset(resolved)
    )


def prepare_flow(flow: http.HTTPFlow, firewall_name: str, sandbox_info: dict) -> None:
    """Attach observation tracking when the matched firewall and request are exact."""
    release_flow(flow)
    target = _match_target(flow, firewall_name)
    if target is None:
        return
    binding = _extract_provider_binding(sandbox_info, target)
    if binding is None:
        return
    run_id, account_id, firewall_token = binding
    flow_run_id = flow_metadata.run_id(flow.metadata)
    if flow_run_id and flow_run_id != run_id:
        return
    flow.metadata[_FLOW_STATE] = _FlowState(
        target=target,
        run_id=run_id,
        account_id=account_id,
        firewall_token=firewall_token,
    )


def confirm_auth_injected(flow: http.HTTPFlow) -> None:
    """Confirm that the proxy actually injected the required provider credentials."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState):
        return
    if not _auth_invariants_hold(flow, state):
        release_flow(flow)
        return
    state.auth_injected = True


def _create_body_decoder(state: _FlowState, encoding: str | None) -> bool:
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
    state: _FlowState, response: http.Response
) -> Callable[[bytes], None] | None:
    if response.status_code not in state.target.body_statuses:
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


def _resolve_decoded_body(state: _FlowState, response: http.Response) -> bytes | None:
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
    """Return a bounded stream observer for eligible subscription-usage responses."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState) or not state.auth_injected or flow.response is None:
        return None
    if not _auth_invariants_hold(flow, state):
        release_flow(flow)
        return None
    return _make_stream_observer(state, flow.response)


def _reject_constant(_value: str) -> object:
    raise ValueError("non-finite JSON constant")


def _compact_json_object(raw_bytes: bytes) -> str | None:
    try:
        parsed: object = json.loads(
            raw_bytes.decode("utf-8"),
            parse_constant=_reject_constant,
        )
        if not isinstance(parsed, dict):
            return None
        compact = json.dumps(parsed, separators=(",", ":"), allow_nan=False)
    except TypeError, ValueError, OverflowError, UnicodeDecodeError, RecursionError:
        return None
    if len(compact.encode("utf-8")) > MAX_COMPACT_JSON_BYTES:
        return None
    return compact


async def _forward_observation(token: str, body: bytes, *, log_path: str = "") -> None:
    try:
        url = f"{platform_api.get_api_url()}{_WEBHOOK_PATH}"
        request = platform_api.make_api_request(url, body, token)
        async with asyncio.timeout(_FORWARD_TIMEOUT_SECONDS):
            response = await platform_http_transport.send(
                request, body, platform_http_transport.RequestProgress()
            )
        if not response.ok and log_path:
            log_proxy_entry(
                log_path,
                "warn",
                "Subscription usage observation rejected",
                status=response.status,
            )
    except Exception as error:
        if log_path:
            log_proxy_entry(
                log_path,
                "warn",
                "Subscription usage observation unavailable",
                error=type(error).__name__,
            )


def _schedule_run_forward(token: str, body: bytes, *, log_path: str) -> None:
    if len(_run_forward_tasks) >= _MAX_IN_FLIGHT_RUN_FORWARDS:
        return
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        return
    task = loop.create_task(_forward_observation(token, body, log_path=log_path))
    _run_forward_tasks.add(task)
    task.add_done_callback(_run_forward_tasks.discard)


def shutdown() -> None:
    """Cancel any pending subscription-usage forwards on addon exit."""
    for task in tuple(_run_forward_tasks):
        task.cancel()
    _run_forward_tasks.clear()


def finalize_response(flow: http.HTTPFlow) -> None:
    """Schedule one best-effort webhook forward for an observed usage response."""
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
        response_body: str | None = None
        if status_code in state.target.body_statuses:
            decoded_bytes = _resolve_decoded_body(state, flow.response)
            if decoded_bytes is not None:
                response_body = _compact_json_object(decoded_bytes)
            if response_body is None and status_code not in state.target.optional_body_statuses:
                return
        elif status_code not in state.target.status_only_statuses:
            return

        payload: dict[str, object] = {
            "accountId": state.account_id,
            "providerType": state.target.provider_type,
            "endpoint": state.target.endpoint,
            "observedAtMs": time.time_ns() // 1_000_000,
            "httpStatus": status_code,
        }
        if response_body is not None:
            payload["responseBody"] = response_body
        encoded = json.dumps(payload, separators=(",", ":"), allow_nan=False).encode("utf-8")
        _schedule_run_forward(
            state.firewall_token,
            encoded,
            log_path=flow_metadata.proxy_log_path(flow.metadata),
        )
    finally:
        state.clear_buffer()


def release_flow(flow: http.HTTPFlow) -> None:
    """Discard in-flight buffers without emitting a false observation."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if isinstance(state, _FlowState):
        state.clear_buffer()
