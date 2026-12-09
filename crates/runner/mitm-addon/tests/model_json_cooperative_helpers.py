"""Synthetic model JSON bytes and production response-hook flow setup."""

import json
from pathlib import Path

from mitmproxy import http
from mitmproxy.test import tutils

from tests.flow_helpers import header_map
from tests.model_provider_flow_helpers import RealFlowFactory
from tests.model_provider_response_helpers import (
    CLAUDE_CODE_JSON_CASE,
    OPENAI_RESPONSES_CASE,
    ModelProviderJsonCase,
    model_provider_flow,
)
from tests.repeated_bytes_helpers import repeat_marker

_CHAT_CASE = ModelProviderJsonCase(
    host="api.openai.com",
    original_url="https://api.openai.com/v1/chat/completions",
    firewall_name="model-provider:openai-codex",
    cli_agent_type="codex",
    message_id="chatcmpl_1",
    model="gpt-5.5",
)
_GOOGLE_CASE = ModelProviderJsonCase(
    host="daily-cloudcode-pa.googleapis.com",
    original_url="https://daily-cloudcode-pa.googleapis.com/v1internal:generateContent",
    firewall_name="model-provider:antigravity",
    cli_agent_type="antigravity",
    message_id="gresp_1",
    model="gemini-4-neon",
)
_CASES = {
    "anthropic": CLAUDE_CODE_JSON_CASE,
    "responses": OPENAI_RESPONSES_CASE,
    "chat": _CHAT_CASE,
    "google": _GOOGLE_CASE,
}


def make_model_json_pipeline_flow(
    real_flow: RealFlowFactory,
    tmp_path: Path,
    *,
    protocol: str = "anthropic",
    encoding: str = "gzip",
    billable: bool = False,
) -> http.HTTPFlow:
    flow = model_provider_flow(
        real_flow,
        tmp_path,
        _CASES[protocol],
        billable=billable,
        proxy_log_path=tmp_path / "proxy.jsonl",
    )
    flow.request.method = "POST"
    headers = {"content-type": "application/json"}
    if encoding:
        headers["content-encoding"] = encoding
    flow.response = tutils.tresp(status_code=200, headers=header_map(headers))
    return flow


def model_json_body(
    protocol: str = "anthropic", *, characters: int = 32_768, ensure_ascii: bool = True
) -> bytes:
    case = _CASES[protocol]
    text = "中"
    if protocol == "google":
        # Put usage first: accepted prefix fields must still wait for the document.
        body: dict[str, object] = {
            "response": {
                "responseId": case.message_id,
                "modelVersion": case.model,
                "usageMetadata": {"promptTokenCount": 50, "candidatesTokenCount": 200},
                "candidates": [{"content": {"role": "model", "parts": [{"text": text}]}}],
            }
        }
    else:
        quantities = (
            {"prompt_tokens": 50, "completion_tokens": 200}
            if protocol == "chat"
            else {"input_tokens": 50, "output_tokens": 200}
        )
        # Put usage first: accepted prefix fields must still wait for the document.
        body = {"id": case.message_id, "model": case.model, "usage": quantities}
        if protocol == "chat":
            body["choices"] = [{"message": {"role": "assistant", "content": text}}]
        elif protocol == "responses":
            body["output"] = [
                {"type": "message", "content": [{"type": "output_text", "text": text}]}
            ]
        else:
            body["content"] = [{"type": "text", "text": text}]
    envelope = json.dumps(body, ensure_ascii=ensure_ascii, separators=(",", ":")).encode()
    encoded_text = b"\\u4e2d" if ensure_ascii else "中".encode()
    return repeat_marker(envelope, encoded_text, characters)
