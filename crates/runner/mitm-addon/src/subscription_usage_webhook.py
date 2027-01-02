"""Bounded MITM JSON passthrough for subscription-usage reads.

Observes exact provider quota/plan endpoints authorized by the
Codex, Claude Code usage, Grok or Antigravity firewall with
unambiguous account-bound credentials injected by this proxy, and posts a
bounded best-effort webhook to ``POST /api/webhooks/subscription-usage`` using
the host-only ``firewallToken``.

MITM decodes up to ``MAX_DECODED_BYTES`` and forwards a compact UTF-8 JSON
object of at most ``MAX_COMPACT_JSON_BYTES``. Grok settings are private.
Only the subscription tier leaves the host for that request.
Raw response bytes are discarded immediately on overflow, release, or finalization.
"""

from __future__ import annotations

import asyncio
import ipaddress
import json
import time
from collections.abc import Callable
from dataclasses import dataclass, field

from mitmproxy import http

import flow_metadata
import flow_metadata_keys as metadata_keys
import platform_api
import platform_http_transport
import runtime_url_parsing
import subscription_usage
from bounded_body_capture import BoundedBodyCapture
from logging_utils import log_proxy_entry

MAX_DECODED_BYTES = 64 * 1024
MAX_COMPACT_JSON_BYTES = 16 * 1024
CLAUDE_CODE_USAGE_FIREWALL_NAME = "model-provider:claude-code-oauth-usage"

_WEBHOOK_PATH = "/api/webhooks/subscription-usage"
_FORWARD_TIMEOUT_SECONDS = 5.0
_MAX_IN_FLIGHT_FORWARDS = 4
_FLOW_STATE = "_subscription_usage_webhook_state"
_HTTPS_PORT = 443
_HTTP_STATUS_OK = 200
_HTTP_STATUS_UNAUTHORIZED = 401
_HTTP_STATUS_FORBIDDEN = 403
_HTTP_STATUS_TOO_MANY_REQUESTS = 429
_MAX_RETRY_AFTER_LENGTH = 128

_forward_tasks: set[asyncio.Task[None]] = set()


@dataclass(frozen=True, slots=True)
class _TargetSpec:
    firewall_name: str
    provider_type: str
    method: str
    host: str
    path: str
    endpoint: str
    body_statuses: frozenset[int]
    optional_body_statuses: frozenset[int]
    status_only_statuses: frozenset[int]
    query: str = ""
    tier_only: bool = False


_TARGETS_BY_FIREWALL: dict[str, tuple[_TargetSpec, ...]] = {
    CLAUDE_CODE_USAGE_FIREWALL_NAME: (
        _TargetSpec(
            firewall_name=CLAUDE_CODE_USAGE_FIREWALL_NAME,
            provider_type="claude-code-oauth-token",
            method="GET",
            host="api.anthropic.com",
            path="/api/oauth/usage",
            endpoint="claude_code_usage",
            body_statuses=frozenset({_HTTP_STATUS_OK}),
            optional_body_statuses=frozenset(),
            status_only_statuses=frozenset(),
        ),
    ),
    "model-provider:codex-oauth-token": tuple(
        _TargetSpec(
            firewall_name="model-provider:codex-oauth-token",
            provider_type="codex-oauth-token",
            method="GET",
            host="chatgpt.com",
            path=path,
            endpoint=endpoint,
            body_statuses=frozenset({_HTTP_STATUS_OK}),
            optional_body_statuses=frozenset(),
            status_only_statuses=frozenset({_HTTP_STATUS_UNAUTHORIZED})
            if endpoint == "codex_usage"
            else frozenset(),
        )
        for path, endpoint in (
            ("/backend-api/wham/usage", "codex_usage"),
            ("/backend-api/wham/rate-limit-reset-credits", "codex_reset_credits"),
        )
    ),
    "model-provider:grok": tuple(
        _TargetSpec(
            firewall_name="model-provider:grok",
            provider_type="grok",
            method="GET",
            host="cli-chat-proxy.grok.com",
            path=path,
            query=query,
            endpoint="grok_usage",
            tier_only=path == "/v1/settings",
            body_statuses=body_statuses,
            optional_body_statuses=frozenset(),
            status_only_statuses=frozenset(),
        )
        # Only the profile and billing reads can throttle the quota probe.
        for path, query, body_statuses in (
            ("/v1/settings", "", frozenset({_HTTP_STATUS_OK})),
            ("/v1/user", "include=coding_data_team", frozenset()),
            ("/v1/billing", "format=credits", frozenset({_HTTP_STATUS_OK})),
        )
    ),
    "model-provider:antigravity": (
        _TargetSpec(
            firewall_name="model-provider:antigravity",
            provider_type="antigravity",
            method="POST",
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:loadCodeAssist",
            endpoint="antigravity_load_code_assist",
            body_statuses=frozenset({_HTTP_STATUS_OK, _HTTP_STATUS_FORBIDDEN}),
            optional_body_statuses=frozenset({_HTTP_STATUS_FORBIDDEN}),
            status_only_statuses=frozenset(),
        ),
        _TargetSpec(
            firewall_name="model-provider:antigravity",
            provider_type="antigravity",
            method="POST",
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:retrieveUserQuotaSummary",
            endpoint="antigravity_quota_summary",
            body_statuses=frozenset({_HTTP_STATUS_OK, _HTTP_STATUS_FORBIDDEN}),
            optional_body_statuses=frozenset({_HTTP_STATUS_FORBIDDEN}),
            status_only_statuses=frozenset(),
        ),
    ),
}


@dataclass(slots=True)
class _FlowState:
    target: _TargetSpec
    identity: subscription_usage.SubscriptionIdentity
    firewall_token: str = field(repr=False)
    auth_injected: bool = False
    capture: BoundedBodyCapture = field(
        default_factory=lambda: BoundedBodyCapture(max_bytes=MAX_DECODED_BYTES)
    )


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
    expected = f"{target.path}?{target.query}" if target.query else target.path
    if (
        flow.request.method.upper() != target.method
        or flow.request.scheme.lower() != "https"
        or flow.request.port != _HTTPS_PORT
        or flow.request.path != expected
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
        or parsed.query != target.query
        or parsed.fragment != ""
        or parsed.username is not None
        or parsed.password is not None
    )


def _match_target(flow: http.HTTPFlow, firewall_name: str) -> _TargetSpec | None:
    for candidate in _TARGETS_BY_FIREWALL.get(firewall_name, ()):
        if _matches_exact_target_request(flow, candidate):
            return candidate
    return None


def is_usage_request(flow: http.HTTPFlow, firewall_name: str) -> bool:
    """Identify quota requests independently of account binding and response status."""
    return _match_target(flow, firewall_name) is not None


def _is_blocked_or_errored(flow: http.HTTPFlow) -> bool:
    return (
        bool(flow.metadata.get(metadata_keys.FIREWALL_ERROR))
        or bool(flow.metadata.get(metadata_keys.CONNECTOR_DIAGNOSTIC_SLUG))
        or flow.metadata.get(metadata_keys.FIREWALL_ACTION) in ("DENY", "BLOCK")
    )


def _auth_invariants_hold(flow: http.HTTPFlow, state: _FlowState) -> bool:
    return (
        _matches_exact_target_request(flow, state.target)
        and flow.metadata.get(metadata_keys.FIREWALL_NAME) == state.target.firewall_name
        and not _is_blocked_or_errored(flow)
        and flow.metadata.get(metadata_keys.AUTH_URL_REWRITE) is not True
        and subscription_usage.credentials_injected(flow, state.identity)
    )


def prepare_flow(flow: http.HTTPFlow, firewall_name: str, sandbox_info: dict) -> None:
    """Attach observation tracking when the matched firewall and request are exact."""
    release_flow(flow)
    target = _match_target(flow, firewall_name)
    if target is None:
        return
    firewall_token = sandbox_info.get("firewallToken")
    if not isinstance(firewall_token, str) or not firewall_token:
        return
    identity = subscription_usage.resolve_identity(flow, sandbox_info, target.provider_type)
    if identity is None:
        return
    flow.metadata[_FLOW_STATE] = _FlowState(
        target=target,
        identity=identity,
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


def response_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], None] | None:
    """Return a bounded stream observer for eligible subscription-usage responses."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState) or not state.auth_injected or flow.response is None:
        return None
    if not _auth_invariants_hold(flow, state):
        release_flow(flow)
        return None
    if flow.response.status_code not in state.target.body_statuses:
        return None
    return state.capture.make_observer(flow.response)


def _reject_constant(_value: str) -> object:
    raise ValueError("non-finite JSON constant")


def _compact_json_object(raw_bytes: bytes, *, tier_only: bool) -> str | None:
    try:
        parsed: object = json.loads(
            raw_bytes.decode("utf-8"),
            parse_constant=_reject_constant,
        )
        if not isinstance(parsed, dict):
            return None
        if tier_only:
            tier = parsed.get("subscription_tier")
            if not isinstance(tier, str) or not tier.strip():
                return None
            parsed = {"subscription_tier": tier}
        compact = json.dumps(parsed, separators=(",", ":"), allow_nan=False)
    except TypeError, ValueError, OverflowError, UnicodeDecodeError, RecursionError:
        return None
    if len(compact.encode("utf-8")) > MAX_COMPACT_JSON_BYTES:
        return None
    return compact


async def _forward_observation(
    token: str, body: bytes, *, log_path: str, retry_after: str | None
) -> None:
    try:
        url = f"{platform_api.get_api_url()}{_WEBHOOK_PATH}"
        request = platform_api.make_api_request(url, body, token)
        if retry_after is not None:
            request.add_unredirected_header("X-Upstream-Retry-After", retry_after)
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


def _schedule_forward(token: str, body: bytes, *, log_path: str, retry_after: str | None) -> None:
    if len(_forward_tasks) >= _MAX_IN_FLIGHT_FORWARDS:
        return
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        return
    task = loop.create_task(
        _forward_observation(token, body, log_path=log_path, retry_after=retry_after)
    )
    _forward_tasks.add(task)
    task.add_done_callback(_forward_tasks.discard)


def shutdown() -> None:
    """Cancel any pending subscription-usage forwards on addon exit."""
    for task in tuple(_forward_tasks):
        task.cancel()
    _forward_tasks.clear()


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
        retry_after: str | None = None
        if status_code == _HTTP_STATUS_TOO_MANY_REQUESTS:
            if state.target.tier_only:
                return
            # Send only the provider's retry hint. The API owns parsing and
            # backoff limits. Older API versions ignore this header.
            values = flow.response.headers.get_all("retry-after")
            if len(values) != 1:
                return
            retry_after = values[0].strip()
            if not (
                0 < len(retry_after) <= _MAX_RETRY_AFTER_LENGTH
                and retry_after.isascii()
                and retry_after.isprintable()
            ):
                return
        elif status_code in state.target.body_statuses:
            decoded_bytes = state.capture.finish_bytes(flow.response)
            if decoded_bytes is not None:
                response_body = _compact_json_object(
                    decoded_bytes, tier_only=state.target.tier_only
                )
            if response_body is None and status_code not in state.target.optional_body_statuses:
                return
        elif status_code not in state.target.status_only_statuses:
            return

        payload: dict[str, object] = {
            "accountId": state.identity["subscription_account_id"],
            "endpoint": state.target.endpoint,
            "observedAtMs": time.time_ns() // 1_000_000,
            "httpStatus": status_code,
        }
        if response_body is not None:
            payload["responseBody"] = response_body
        encoded = json.dumps(payload, separators=(",", ":"), allow_nan=False).encode("utf-8")
        _schedule_forward(
            state.firewall_token,
            encoded,
            log_path=flow_metadata.proxy_log_path(flow.metadata),
            retry_after=retry_after,
        )
    finally:
        state.capture.clear()


def release_flow(flow: http.HTTPFlow) -> None:
    """Discard in-flight buffers without emitting a false observation."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if isinstance(state, _FlowState):
        state.capture.clear()
