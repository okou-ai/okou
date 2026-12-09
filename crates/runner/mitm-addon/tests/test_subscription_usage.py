"""Subscription usage records emitted at the proxy's request boundaries."""

import gzip
import json

import pytest

import flow_metadata_keys as metadata_keys
import mitm_addon
import request_streaming
import subscription_usage
from tests.flow_helpers import response_stream
from tests.model_provider_flow_helpers import (
    make_model_provider_sse_flow,
    make_openai_responses_websocket_flow,
)
from tests.model_provider_websocket_helpers import (
    feed_websocket_client_message,
    feed_websocket_server_message,
)


@pytest.fixture
def records(monkeypatch):
    entries = []

    def capture(record):
        assert record.startswith(subscription_usage.PREFIX)
        entries.append(json.loads(record.removeprefix(subscription_usage.PREFIX)))

    monkeypatch.setattr(
        subscription_usage.addon_process_logging, "write_addon_pipe_record", capture
    )
    return entries


def _attribute(flow, provider, *, resolved_alias="SUBSCRIPTION_TOKEN"):
    subscription_usage.record_attribution(
        flow,
        f"model-provider:{provider}",
        {
            "subscriptionUsageIdentity": {"userId": "user_run", "orgId": "org_run"},
            "secretConnectorMetadataMap": {
                "SUBSCRIPTION_TOKEN": {
                    "sourceType": "model-provider",
                    "metadataKey": provider,
                    "sourceId": "account-1",
                },
            },
        },
    )
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = [resolved_alias]
    flow.metadata[metadata_keys.FIREWALL_BILLABLE] = False


def test_claude_http_uses_final_usage_and_selectively_reads_compressed_effort(
    real_flow, tmp_path, records
):
    flow = make_model_provider_sse_flow(
        real_flow,
        tmp_path,
        host="api.anthropic.com",
        original_url="https://api.anthropic.com/v1/messages",
        firewall_name="model-provider:claude-code-oauth-token",
        model_usage_provider=None,
    )
    flow.request.method = "POST"
    flow.request.headers["content-encoding"] = "gzip"
    _attribute(flow, "claude-code-oauth-token")
    request_streaming.configure_request_stream(flow, capture_body=False)
    wire = gzip.compress(b'{"messages":[{"content":"private"}],"output_config":{"effort":"high"}}')
    request_stream = flow.request.stream
    assert callable(request_stream)
    assert request_stream(wire[:10]) == wire[:10]
    assert request_stream(wire[10:]) == wire[10:]
    assert request_stream(b"") == b""
    assert request_streaming.captured_request_stream_body(flow) is None

    mitm_addon.responseheaders(flow)
    response_stream(flow)(
        b'event: message_start\ndata: {"type":"message_start","message":{"id":"msg_1",'
        b'"model":"claude-opus","usage":{"input_tokens":12,"output_tokens":1,'
        b'"cache_creation_input_tokens":0,"cache_read_input_tokens":100,'
        b'"speed":"fast","service_tier":"standard"}}}\n\n'
        b'event: message_delta\ndata: {"type":"message_delta","usage":{"output_tokens":9}}\n\n'
        b'event: message_stop\ndata: {"type":"message_stop"}\n\n'
    )
    mitm_addon.response(flow)
    subscription_usage.report_http(flow, latency_ms=0, interrupted=True)

    [row] = records
    assert {
        key: row[key] for key in ("run_id", "user_id", "org_id", "subscription_account_id")
    } == {
        "run_id": "run-abc-123",
        "user_id": "user_run",
        "org_id": "org_run",
        "subscription_account_id": "account-1",
    }
    assert (row["model"], row["response_id"], row["provider_type"]) == (
        "claude-opus",
        "msg_1",
        "claude-code-oauth-token",
    )
    assert (row["service_tier"], row["speed"], row["effort"]) == ("standard", "fast", "high")
    assert (
        row["input_tokens"],
        row["output_tokens"],
        row["cache_read_tokens"],
        row["cache_write_tokens"],
    ) == (12, 9, 100, 0)
    assert "private" not in row.values()


def test_antigravity_missing_cache_write_and_credential_attribution(real_flow, tmp_path, records):
    flow = make_model_provider_sse_flow(
        real_flow,
        tmp_path,
        host="daily-cloudcode-pa.googleapis.com",
        original_url="https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent",
        firewall_name="model-provider:antigravity",
        model_usage_provider=None,
    )
    flow.request.method = "POST"
    flow.request.content = (
        b'{"request":{"generationConfig":{"thinkingConfig":{"thinkingLevel":"HIGH"}}}}'
    )
    # Antigravity resolves its token from the persisted run account binding and
    # intentionally sends no secretConnectorMetadataMap entry for itself.
    antigravity_sandbox = {
        "subscriptionUsageIdentity": {
            "userId": "user_run",
            "orgId": "org_run",
            "providerType": "antigravity",
            "accountId": "account-agy-1",
        },
        "secretConnectorMetadataMap": None,
    }
    subscription_usage.record_attribution(flow, "model-provider:antigravity", antigravity_sandbox)
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = ["UNRELATED_SECRET"]
    flow.metadata[metadata_keys.FIREWALL_BILLABLE] = False
    subscription_usage.report_http(flow, latency_ms=10)
    assert records == []

    subscription_usage.record_attribution(flow, "model-provider:antigravity", antigravity_sandbox)
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = ["ANTIGRAVITY_ACCESS_TOKEN"]
    flow.metadata[metadata_keys.FIREWALL_BILLABLE] = False
    mitm_addon.responseheaders(flow)
    response_stream(flow)(
        b'data: {"response":{"responseId":"google-response","modelVersion":"gemini-4-neon",'
        b'"usageMetadata":{"promptTokenCount":31,"cachedContentTokenCount":21,'
        b'"candidatesTokenCount":8,"thoughtsTokenCount":2}}}\n\n'
    )
    mitm_addon.response(flow)
    [row] = records
    assert (
        row["provider_type"],
        row["subscription_account_id"],
        row["model"],
        row["effort"],
        row["input_tokens"],
        row["output_tokens"],
        row["cache_read_tokens"],
        row["cache_write_tokens"],
    ) == (
        "antigravity",
        "account-agy-1",
        "gemini-4-neon",
        "high",
        10,
        10,
        21,
        None,
    )


@pytest.mark.asyncio
async def test_codex_reports_each_correlated_response_once_without_prewarm(
    real_flow, tmp_path, records
):
    flow = make_openai_responses_websocket_flow(real_flow, tmp_path)
    _attribute(flow, "codex-oauth-token")
    mitm_addon.responseheaders(flow)

    for response_id, generates in (("warm", False), ("first", True), ("second", True)):
        feed_websocket_client_message(
            flow,
            json.dumps(
                {
                    "type": "response.create",
                    "generate": generates,
                    "reasoning": {"effort": "xhigh"},
                }
            ).encode(),
        )
        response = {"id": response_id, "model": "gpt-6", "service_tier": "priority"}
        feed_websocket_server_message(
            flow, json.dumps({"type": "response.created", "response": response}).encode()
        )
        terminal = json.dumps(
            {
                "type": "response.completed",
                "response": {
                    **response,
                    "usage": {
                        "input_tokens": 110,
                        "output_tokens": 8,
                        "input_tokens_details": {"cached_tokens": 100},
                    },
                },
            }
        ).encode()
        feed_websocket_server_message(flow, terminal)
        feed_websocket_server_message(flow, terminal)

    assert [row["response_id"] for row in records] == ["first", "second"]
    assert all(row["transport"] == "websocket" for row in records)
    assert all(row["effort"] == "xhigh" and row["service_tier"] == "priority" for row in records)
    assert all(row["input_tokens"] == 10 and row["cache_write_tokens"] is None for row in records)


@pytest.mark.asyncio
async def test_codex_disconnect_reports_missing_usage_for_pending_generation(
    real_flow, tmp_path, records
):
    flow = make_openai_responses_websocket_flow(real_flow, tmp_path)
    _attribute(flow, "codex-oauth-token")
    mitm_addon.responseheaders(flow)
    feed_websocket_client_message(flow, b'{"type":"response.create","reasoning":{"effort":"low"}}')

    mitm_addon.websocket_end(flow)

    [row] = records
    assert row["outcome"] == "interrupted"
    assert row["response_id"] is None
    assert row["effort"] == "low"
    assert row["input_tokens"] is None
