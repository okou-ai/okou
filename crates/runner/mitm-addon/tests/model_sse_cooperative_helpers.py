"""Synthetic provider bytes and real addon flows for cooperative SSE tests."""

import json
from functools import lru_cache
from io import BytesIO
from pathlib import Path

from mitmproxy import http

import flow_metadata_keys as metadata_keys
from tests.model_provider_flow_helpers import RealFlowFactory, make_model_provider_sse_flow

_SSE_JSON_ENCODER = json.JSONEncoder(separators=(",", ":"))


def make_model_sse_pipeline_flow(
    real_flow: RealFlowFactory,
    tmp_path: Path,
    *,
    protocol: str = "anthropic",
    encoding: str = "gzip",
    billable: bool = False,
) -> http.HTTPFlow:
    host = {
        "anthropic": "api.anthropic.com",
        "responses": "api.openai.com",
        "chat": "api.openai.com",
        "google": "daily-cloudcode-pa.googleapis.com",
    }[protocol]
    path = {
        "anthropic": "/v1/messages",
        "responses": "/v1/responses",
        "chat": "/v1/chat/completions",
        "google": "/v1internal:streamGenerateContent?alt=sse",
    }[protocol]
    firewall_name = {
        "anthropic": "model-provider:anthropic-claude-code",
        "responses": "model-provider:openai-codex",
        "chat": "model-provider:openai-codex",
        "google": "model-provider:antigravity",
    }[protocol]
    cli_agent_type = {
        "anthropic": "claude-code",
        "responses": "codex",
        "chat": "codex",
        "google": "antigravity",
    }[protocol]
    model_usage_provider = {
        "anthropic": "claude-sonnet-4-6",
        "responses": "gpt-5.5",
        "chat": "gpt-5.5",
        "google": "gemini-4-neon",
    }[protocol]
    flow = make_model_provider_sse_flow(
        real_flow,
        tmp_path,
        host=host,
        original_url=f"https://{host}{path}",
        firewall_name=firewall_name,
        cli_agent_type=cli_agent_type,
        model_usage_provider=model_usage_provider,
    )
    flow.request.method = "POST"
    flow.request.path = path
    flow.metadata[metadata_keys.FIREWALL_BILLABLE] = billable
    assert flow.response is not None
    if encoding:
        flow.response.headers["content-encoding"] = encoding
    return flow


def _model_sse_update_template(protocol: str) -> bytes:
    if protocol == "anthropic":
        event = b"message_delta"
    elif protocol == "responses":
        # Unknown compatible-provider events may legitimately contain usage.
        event = b"gateway.usage"
    elif protocol == "google":
        return b'data: {"response":{"usageMetadata":{"candidatesTokenCount":%s}}}\n\n'
    else:
        return b'data: {"usage":{"completion_tokens":%s}}\n\n'
    return (
        b"event: " + event + b'\ndata: {"type":"' + event + b'","usage":{"output_tokens":%s}}\n\n'
    )


def model_sse_update(protocol: str, output: int) -> bytes:
    return _model_sse_update_template(protocol) % _SSE_JSON_ENCODER.encode(output).encode()


def build_model_sse_updates(protocol: str, outputs: range) -> bytes:
    """Render integer ranges without retaining each frame until the body is complete."""
    template = _model_sse_update_template(protocol)
    body = BytesIO()
    for output in outputs:
        body.write(template % str(output).encode("ascii"))
    return body.getvalue()


@lru_cache(maxsize=8)
def model_sse_updates(protocol: str, count: int) -> bytes:
    """Reuse the four protocols' 40/10,000-event inputs, never per-flow state."""
    return build_model_sse_updates(protocol, range(1, count + 1))


def model_sse_terminal(protocol: str, output: int) -> bytes:
    if protocol == "anthropic":
        return model_sse_update(protocol, output) + (
            b'event: message_stop\ndata: {"type":"message_stop"}\n\n'
        )
    if protocol == "chat":
        return model_sse_update(protocol, output) + b"data: [DONE]\n\n"
    if protocol == "google":
        return (
            b"data: "
            + _SSE_JSON_ENCODER.encode(
                {
                    "response": {
                        "candidates": [{"finishReason": "STOP"}],
                        "usageMetadata": {"candidatesTokenCount": output},
                    }
                }
            ).encode()
            + b"\n\n"
        )
    return (
        b"event: response.completed\ndata: "
        + _SSE_JSON_ENCODER.encode(
            {"type": "response.completed", "response": {"usage": {"output_tokens": output}}}
        ).encode()
        + b"\n\n"
    )
