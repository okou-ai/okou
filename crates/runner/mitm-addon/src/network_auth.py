"""Classify personal-provider recovery evidence at the terminal HTTP hook."""

from http import HTTPStatus
from typing import Literal

from mitmproxy import http

import flow_metadata
from runtime_url_parsing import strip_url_query_and_fragment

type Provider = Literal["codex", "antigravity"]
type Failure = Literal["reconnect_required", "firewall_auth_failed"]

CODEX_RECONNECT = "codex_oauth_reconnect_required"
ANTIGRAVITY_RECONNECT = "antigravity_oauth_reconnect_required"
ANTIGRAVITY_RETRY = "antigravity_oauth_retry"
AUTH_FETCH_SATURATED = "firewall_auth_fetch_saturated"

_CODEX = "model-provider:codex-oauth-token"
_ANTIGRAVITY = "model-provider:antigravity"


def _provider(flow: http.HTTPFlow) -> Provider | None:
    # The trusted URL is captured before credential injection. Its authority
    # omits default ports and includes every non-default port.
    meta = flow.metadata
    match flow_metadata.trusted_authority_host(meta):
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


def outcome(flow: http.HTTPFlow, status: int) -> tuple[Provider, Failure | None] | None:
    """Ignore unrelated events. A matching non-failure clears earlier evidence."""
    provider = _provider(flow)
    if provider is None:
        return None
    meta = flow.metadata
    action = flow_metadata.firewall_action(meta)
    name = flow_metadata.firewall_name(meta)
    error = flow_metadata.firewall_error(meta)
    if provider == "antigravity":
        # AGY may complete its retry before the first translated 401 finishes.
        if action == "DENY" or (
            status == HTTPStatus.UNAUTHORIZED
            and name == _ANTIGRAVITY
            and error == ANTIGRAVITY_RETRY
        ):
            return None
        expected, reconnect = _ANTIGRAVITY, ANTIGRAVITY_RECONNECT
    else:
        expected, reconnect = _CODEX, CODEX_RECONNECT

    if name != expected or not flow_metadata.firewall_base(meta):
        return provider, None
    if status == HTTPStatus.BAD_GATEWAY and error == reconnect:
        return provider, "reconnect_required"
    if action == "ALLOW" and (
        (
            status == HTTPStatus.BAD_GATEWAY
            and error in ("auth_failed", "invalid_auth_expiry", "invalid_resolved_auth_header")
        )
        or (status == HTTPStatus.SERVICE_UNAVAILABLE and error == AUTH_FETCH_SATURATED)
    ):
        return provider, "firewall_auth_failed"
    return provider, None
