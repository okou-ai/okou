"""Classify personal-provider recovery evidence at the terminal HTTP hook."""

from http import HTTPStatus
from typing import Literal

from mitmproxy import http

import flow_metadata
import subscription_usage
from runtime_url_parsing import strip_url_query_and_fragment

type Target = Literal["codex", "antigravity", "grokModels", "grok"]
type Failure = Literal["reconnect_required", "firewall_auth_failed", "upstream_provider"]

CODEX_RECONNECT = "codex_oauth_reconnect_required"
ANTIGRAVITY_RECONNECT = "antigravity_oauth_reconnect_required"
GROK_RECONNECT = "grok_oauth_reconnect_required"
GROK_REFRESH_FAILED = "grok_oauth_refresh_failed"
ANTIGRAVITY_RETRY = "antigravity_oauth_retry"
AUTH_FETCH_SATURATED = "firewall_auth_fetch_saturated"

_CODEX = "model-provider:codex-oauth-token"
_ANTIGRAVITY = "model-provider:antigravity"
_GROK = "model-provider:grok"
_GROK_BASE = "https://cli-chat-proxy.grok.com"


def _target(flow: http.HTTPFlow) -> Target | None:
    # The trusted URL is captured before credential injection. Its authority
    # omits default ports and includes every non-default port.
    meta = flow.metadata
    match flow_metadata.trusted_authority_host(meta):
        case "cli-chat-proxy.grok.com":
            if (
                flow_metadata.cli_agent_type(meta) != "grok"
                or flow_metadata.firewall_base(meta) != _GROK_BASE
                or not subscription_usage.has_attribution(flow, "grok")
                or flow.request.headers.get("X-Grok-Client-Mode") != "stdio"
            ):
                return None
            # Catalog refreshes can overlap inference. Neither can explain the other's error.
            url = strip_url_query_and_fragment(flow_metadata.original_url(meta))
            if flow.request.method == "GET" and url == f"{_GROK_BASE}/v1/models":
                return "grokModels"
            # The pinned CLI also sends background requests to /v1/responses.
            # Guest headers narrow the scope but never establish an auth failure.
            if (
                flow.request.method == "POST"
                and url in (f"{_GROK_BASE}/v1/responses", f"{_GROK_BASE}/v1/chat/completions")
                and flow.request.headers.get("X-Grok-Turn-Idx", "").isdecimal()
            ):
                return "grok"
        case "chatgpt.com":
            if (
                flow.request.method == "GET"
                and strip_url_query_and_fragment(flow_metadata.original_url(meta))
                == "https://chatgpt.com/backend-api/wham/accounts/check"
            ):
                return "codex"
        case "daily-cloudcode-pa.googleapis.com":
            if flow.request.method == "POST" and flow_metadata.original_url(meta).startswith(
                "https://daily-cloudcode-pa.googleapis.com/v1internal:"
            ):
                return "antigravity"
        case "www.googleapis.com":
            if flow.request.method == "GET" and strip_url_query_and_fragment(
                flow_metadata.original_url(meta)
            ) in (
                "https://www.googleapis.com/oauth2/v2/userinfo",
                "https://www.googleapis.com/oauth2/v2/userinfo/",
            ):
                return "antigravity"
        case "aicode.googleapis.com":
            if flow.request.method == "GET" and flow_metadata.original_url(meta).startswith(
                "https://aicode.googleapis.com/v1alpha"
            ):
                return "antigravity"
    return None


def outcome(flow: http.HTTPFlow, status: int) -> tuple[Target, Failure | None] | None:
    """Ignore unrelated events. A matching non-failure clears earlier evidence."""
    target = _target(flow)
    if target is None:
        return None
    meta = flow.metadata
    action = flow_metadata.firewall_action(meta)
    name = flow_metadata.firewall_name(meta)
    error = flow_metadata.firewall_error(meta)
    if target == "antigravity":
        # AGY may complete its retry before the first translated 401 finishes.
        if action == "DENY" or (
            status == HTTPStatus.UNAUTHORIZED
            and name == _ANTIGRAVITY
            and error == ANTIGRAVITY_RETRY
        ):
            return None
        expected, reconnect = _ANTIGRAVITY, ANTIGRAVITY_RECONNECT
    elif target in ("grokModels", "grok"):
        expected, reconnect = _GROK, GROK_RECONNECT
    else:
        expected, reconnect = _CODEX, CODEX_RECONNECT

    if name != expected or not flow_metadata.firewall_base(meta):
        return target, None
    if status == HTTPStatus.BAD_GATEWAY:
        if error == reconnect:
            return target, "reconnect_required"
        # Prompt errors retain the upstream 502. Discovery only reports a model mismatch.
        if target == "grokModels" and error == GROK_REFRESH_FAILED:
            return target, "upstream_provider"
    if action == "ALLOW" and (
        (
            status == HTTPStatus.BAD_GATEWAY
            and error in ("auth_failed", "invalid_auth_expiry", "invalid_resolved_auth_header")
        )
        or (status == HTTPStatus.SERVICE_UNAVAILABLE and error == AUTH_FETCH_SATURATED)
    ):
        return target, "firewall_auth_failed"
    return target, None
