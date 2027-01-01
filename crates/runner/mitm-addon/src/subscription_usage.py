"""Run identity and best-effort per-inference telemetry for member subscriptions."""

import json
import re
import time
from collections.abc import Callable
from typing import TypedDict

from mitmproxy import http

import addon_process_logging
import body_decoding
import content_encoding
import flow_metadata
import flow_metadata_keys as metadata_keys
import model_usage_request
from usage.json_limits import MODEL_JSON_MAX_WORK_UNITS
from usage.json_selective import JsonSelectiveExtractor, ScalarField
from utc_timestamp import utc_millisecond_timestamp

PREFIX = b"VM0_SUBSCRIPTION_LLM_USAGE_V1 "
_ATTRIBUTION = "_subscription_usage_attribution"
_REQUIRED_SECRETS = {
    "claude-code-oauth-token": frozenset({"CLAUDE_CODE_OAUTH_TOKEN"}),
    "codex-oauth-token": frozenset({"CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"}),
    "antigravity": frozenset({"ANTIGRAVITY_ACCESS_TOKEN"}),
}
_REQUEST_EFFORT = "_subscription_usage_request_effort"
_HTTP_REPORTED = "_subscription_usage_http_reported"
_IDENTIFIER = re.compile(r"[a-zA-Z0-9_.:/-]{1,192}")
_TEXT = ScalarField("string", max_bytes=32, overflow_policy="discard")
_EFFORT_PATHS = {
    "claude-code-oauth-token": (("output_config", "effort"),),
    "codex-oauth-token": (("reasoning", "effort"),),
    "antigravity": (
        ("request", "generationConfig", "thinkingConfig", "thinkingLevel"),
        ("generationConfig", "thinkingConfig", "thinkingLevel"),
    ),
}
_TOKEN_FIELDS = {
    "input_tokens": "tokens.input",
    "output_tokens": "tokens.output",
    "cache_read_tokens": "tokens.cache_read",
    "cache_write_tokens": "tokens.cache_creation",
}


class SubscriptionIdentity(TypedDict):
    run_id: str
    provider_type: str
    user_id: str
    org_id: str
    subscription_account_id: str


def _identifier(value: object) -> str | None:
    return value if isinstance(value, str) and _IDENTIFIER.fullmatch(value) else None


def resolve_identity(
    flow: http.HTTPFlow, sandbox: dict, provider: str
) -> SubscriptionIdentity | None:
    """Use only the Run's subscription account for both inference and quota reports."""
    run_id = _identifier(sandbox.get("runId"))
    if not run_id or run_id != flow_metadata.run_id(flow.metadata):
        return None
    identity = sandbox.get("subscriptionUsageIdentity")
    if not isinstance(identity, dict) or identity.get("providerType") != provider:
        return None
    user_id = _identifier(identity.get("userId"))
    org_id = _identifier(identity.get("orgId"))
    account_id = _identifier(identity.get("accountId"))
    if not user_id or not org_id or not account_id:
        return None

    # Routing metadata can contradict the Run, but cannot supply a missing identity.
    sources = sandbox.get("secretConnectorMetadataMap")
    if sources is not None and not isinstance(sources, dict):
        return None
    for alias, source in (sources or {}).items():
        matches_provider = (
            isinstance(source, dict)
            and source.get("sourceType") == "model-provider"
            and source.get("metadataKey") == provider
        )
        if not matches_provider and alias not in _REQUIRED_SECRETS[provider]:
            continue
        if (
            not matches_provider
            or source.get("sourceId") != account_id
            or source.get("sourceUserId") != user_id
        ):
            return None

    return {
        "run_id": run_id,
        "provider_type": provider,
        "user_id": user_id,
        "org_id": org_id,
        "subscription_account_id": account_id,
    }


def credentials_injected(flow: http.HTTPFlow, identity: SubscriptionIdentity | None) -> bool:
    resolved = flow.metadata.get(metadata_keys.AUTH_RESOLVED_SECRETS)
    return (
        identity is not None
        and identity["run_id"] == flow_metadata.run_id(flow.metadata)
        and isinstance(resolved, (list, tuple, set, frozenset))
        and _REQUIRED_SECRETS[identity["provider_type"]].issubset(resolved)
    )


def record_attribution(flow: http.HTTPFlow, namespace: str, sandbox: dict) -> None:
    """Bind attribution to the trusted firewall match for this request."""
    flow.metadata.pop(_ATTRIBUTION, None)
    provider = namespace.removeprefix("model-provider:")
    if provider not in _EFFORT_PATHS or not namespace.startswith("model-provider:"):
        return
    identity = resolve_identity(flow, sandbox, provider)
    if identity is not None:
        flow.metadata[_ATTRIBUTION] = identity


def normalize_effort(value: object) -> str | None:
    if not isinstance(value, str):
        return None
    level = value.lower()
    return level if level in {"minimal", "low", "medium", "high", "xhigh", "max", "none"} else None


def request_observer(flow: http.HTTPFlow) -> Callable[[bytes], None] | None:
    attribution = flow.metadata.get(_ATTRIBUTION)
    if attribution is None or flow.request.method.upper() != "POST":
        return None
    target = model_usage_request.normalized_target(flow)
    if model_usage_request.explicit_protocol(target) is None:
        return None
    paths = _EFFORT_PATHS[attribution["provider_type"]]
    parser = JsonSelectiveExtractor(
        scalar_fields=dict.fromkeys(paths, _TEXT),
        scalar_consistency_paths=set(paths),
        max_work_units=MODEL_JSON_MAX_WORK_UNITS,
    )
    decoder = body_decoding.create_stream_decode_session(
        content_encoding.read_folded(flow.request.headers),
        parser.feed,
        should_continue=parser.accepts_more_input,
    )
    if decoder is None:
        return None

    def observe(chunk: bytes) -> None:
        decoder.feed(chunk)
        if chunk or decoder.finish_error() is not None:
            return
        result = parser.finish()
        if result.complete:
            for path in paths:
                effort = normalize_effort(result.values.get(path))
                if effort is not None and parser.selected_scalar_values_are_consistent(path):
                    flow.metadata[_REQUEST_EFFORT] = effort
                    break

    return observe


def _emit(
    flow: http.HTTPFlow,
    values: dict,
    *,
    event_id: str,
    response_id: str | None,
    transport: str,
    outcome: str,
    latency_ms: int | None,
    status_code: int | None,
    effort: str | None,
) -> None:
    row = {
        **flow.metadata[_ATTRIBUTION],
        "_time": utc_millisecond_timestamp(),
        "event_id": event_id,
        "response_id": _identifier(response_id),
        "transport": transport,
        "outcome": outcome,
        "status_code": status_code,
        "latency_ms": latency_ms,
        "model": _identifier(values.get("model")),
        "service_tier": _identifier(values.get("service_tier")),
        "speed": _identifier(values.get("speed")),
        "effort": normalize_effort(values.get("effort")) or effort,
        **{name: values.get(key) for name, key in _TOKEN_FIELDS.items()},
    }
    record = PREFIX + json.dumps(row, separators=(",", ":"), allow_nan=False).encode() + b"\n"
    addon_process_logging.write_addon_pipe_record(record)


def report_http(flow: http.HTTPFlow, *, latency_ms: int, interrupted: bool = False) -> None:
    if (
        not credentials_injected(flow, flow.metadata.get(_ATTRIBUTION))
        or flow.metadata.get(_HTTP_REPORTED)
        or flow.metadata.get(metadata_keys.WEBSOCKET_UPGRADE_REQUEST)
        or flow.request.method.upper() != "POST"
        or model_usage_request.explicit_protocol(model_usage_request.normalized_target(flow))
        is None
    ):
        return
    flow.metadata[_HTTP_REPORTED] = True
    values = flow.metadata.get(metadata_keys.MODEL_PROVIDER_USAGE) or {}
    effort = flow.metadata.get(_REQUEST_EFFORT)
    if effort is None and not flow.request.stream and flow.request.raw_content:
        observe = request_observer(flow)
        if observe is not None:
            observe(flow.request.raw_content)
            observe(b"")
            effort = flow.metadata.get(_REQUEST_EFFORT)
    status = flow.metadata.get(
        metadata_keys.FIREWALL_ORIGINAL_STATUS,
        flow.response.status_code if flow.response is not None else None,
    )
    _emit(
        flow,
        values,
        event_id=flow.id,
        response_id=values.get("message_id"),
        transport="http",
        outcome="interrupted" if interrupted else "response",
        status_code=status,
        latency_ms=latency_ms,
        effort=effort,
    )


def report_websocket(
    flow: http.HTTPFlow,
    values: dict,
    *,
    response_id: str | None,
    outcome: str,
    effort: str | None,
    started_at_ns: int,
) -> None:
    identity = _identifier(response_id)
    if not credentials_injected(flow, flow.metadata.get(_ATTRIBUTION)):
        return
    _emit(
        flow,
        values,
        event_id=f"{flow.id}:{identity or started_at_ns}",
        response_id=identity,
        transport="websocket",
        outcome=outcome,
        status_code=None,
        latency_ms=(time.monotonic_ns() - started_at_ns) // 1_000_000,
        effort=effort,
    )
