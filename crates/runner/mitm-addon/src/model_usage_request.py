"""Shared request-target rules for response parsing and cumulative model usage."""

from typing import Literal

from mitmproxy import http

import flow_metadata
import runtime_url_parsing
import usage

ANTIGRAVITY_FIREWALL_NAME = "model-provider:antigravity"
# Keep aligned with turbo/apps/api/src/lib/model-provider-firewalls.ts
# (CLAUDE_CODE_OAUTH_USAGE_FIREWALL_NAME).
CLAUDE_CODE_OAUTH_USAGE_FIREWALL_NAME = "model-provider:claude-code-oauth-usage"

# Keep aligned with non-inference POST rules in
# turbo/apps/api/src/lib/model-provider-firewalls.ts (MODEL_PROVIDER_FIREWALL_CONFIGS.antigravity).
_NON_INFERENCE_ANTIGRAVITY_POST_PATHS = frozenset(
    (
        "/v1internal:loadCodeAssist",
        "/v1internal:fetchAvailableModels",
        "/v1internal:fetchAdminControls",
        "/v1internal:fetchUserInfo",
        "/v1internal:listExperiments",
        "/v1internal:retrieveUserQuotaSummary",
        "/v1internal:writeTrajectoryAcls",
    )
)
_GOOGLE_GENERATE_CONTENT_ACTIONS = frozenset(("generateContent", "streamGenerateContent"))


def normalized_target(flow: http.HTTPFlow) -> str:
    """Prefer the captured original target and remove query, fragment and trailing slashes."""
    target = flow_metadata.original_url(flow.metadata) or flow.request.path
    return runtime_url_parsing.strip_url_query_and_fragment(target).rstrip("/")


def normalized_path(target: str) -> str:
    """Extract the normalized URL path without populating urllib's global LRU cache."""
    return runtime_url_parsing.runtime_url_path(target).rstrip("/")


def openai_protocol(target: str) -> Literal["openai_chat_completions", "openai_responses"] | None:
    """Recognize the explicit OpenAI operation in a normalized target."""
    if target.endswith("/chat/completions"):
        return "openai_chat_completions"
    if target.endswith("/responses"):
        return "openai_responses"
    return None


def google_generate_content_protocol(
    target: str,
) -> Literal["google_generate_content"] | None:
    """Recognize Cloud Code / Gemini :generateContent and :streamGenerateContent paths."""
    path = normalized_path(target)
    segment = path.rsplit("/", 1)[-1]
    prefix, separator, action = segment.rpartition(":")
    if separator and prefix and action in _GOOGLE_GENERATE_CONTENT_ACTIONS:
        return "google_generate_content"
    return None


def explicit_protocol(target: str) -> usage.ModelUsageProtocol | None:
    """Recognize an explicit model inference protocol from a normalized target."""
    protocol = openai_protocol(target)
    if protocol is not None:
        return protocol
    if target.endswith("/messages"):
        return "anthropic_messages"
    return google_generate_content_protocol(target)


def is_non_inference_request(
    flow: http.HTTPFlow,
    *,
    namespace: str,
    target: str,
    websocket: bool = False,
) -> bool:
    """Return whether a model-provider request is a known non-inference call."""
    if namespace == CLAUDE_CODE_OAUTH_USAGE_FIREWALL_NAME:
        return True
    if namespace != ANTIGRAVITY_FIREWALL_NAME:
        return False
    if flow.request.method.upper() != "POST":
        return not websocket
    return normalized_path(target) in _NON_INFERENCE_ANTIGRAVITY_POST_PATHS
