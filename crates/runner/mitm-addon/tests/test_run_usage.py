"""Cumulative measurements through real request/response hooks and private reads."""

import asyncio
import gzip
import json
from concurrent.futures import ThreadPoolExecutor

import pytest
from mitmproxy.flow import Error
from mitmproxy.test import tutils

import mitm_addon
import registry
import run_usage
import usage
from tests.control_helpers import control_connection, control_request, exchange
from tests.deferred_callback_helpers import (
    cancel_on_next_loop_turn,
    capture_deferred_callbacks,
    run_deferred_callbacks,
)
from tests.flow_helpers import header_map, response_stream
from tests.model_provider_flow_helpers import (
    make_openai_responses_websocket_request_flow,
    make_openai_responses_websocket_response_headers,
)
from tests.model_provider_websocket_helpers import (
    feed_websocket_server_message,
    openai_websocket_usage_frame,
    set_websocket_message,
)
from tests.request_handler_helpers import _single_firewall_sandbox, _write_registry
from tests.requestheaders_helpers import await_requestheaders_result
from tests.run_usage_helpers import (
    admit,
    json_response,
    payload,
    read_usage,
    write_registration,
)
from tests.run_usage_helpers import (
    control as control,
)
from tests.websocket_cooperative_helpers import costly_message, deliver


def write_subscription_registration(tmp_path, *, diagnostics=False):
    return _write_registry(
        tmp_path,
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            run_id="run-1",
            firewall_name="model-provider:claude-code-oauth-token",
            api_entry={
                "base": "https://api.anthropic.com",
                "auth": {"headers": {}},
                "permissions": [{"name": "inference", "rules": ["POST /v1/messages"]}],
            },
            network_policy={"allow": ["inference"], "deny": [], "ask": [], "unknownPolicy": "deny"},
            sandbox_fields={
                "usageGeneration": "generation-1",
                "cliAgentType": "claude-code",
                "runDiagnostics": diagnostics,
            },
        ),
    )


def write_antigravity_registration(
    tmp_path, *, diagnostics=False, extra_cloud_code_rules: tuple[str, ...] = ()
):
    firewall_name = "model-provider:antigravity"
    return _write_registry(
        tmp_path,
        sandbox_info={
            "runId": "run-1",
            "cliAgentType": "antigravity",
            "runDiagnostics": diagnostics,
            "usageGeneration": "generation-1",
            "billableFirewalls": [],
            "sandboxToken": "tok-antigravity",
            "firewallToken": "host-firewall-token",
            "networkLogPath": str(tmp_path / "net.jsonl"),
            "proxyLogPath": str(tmp_path / "proxy.jsonl"),
            "firewalls": [
                {
                    "kind": "inline",
                    "firewall": {
                        "name": firewall_name,
                        "apis": [
                            {
                                "base": "https://daily-cloudcode-pa.googleapis.com",
                                "auth": {"headers": {}},
                                "permissions": [
                                    {
                                        "name": "antigravity:cloud-code",
                                        "rules": [
                                            "POST /v1internal:loadCodeAssist",
                                            "POST /v1internal:fetchAvailableModels",
                                            "POST /v1internal:fetchAdminControls",
                                            "POST /v1internal:fetchUserInfo",
                                            "POST /v1internal:listExperiments",
                                            "POST /v1internal:retrieveUserQuotaSummary",
                                            "POST /v1internal:writeTrajectoryAcls",
                                            "POST /v1internal:generateContent",
                                            "POST /v1internal:streamGenerateContent",
                                            *extra_cloud_code_rules,
                                        ],
                                    }
                                ],
                            },
                            {
                                "base": "https://www.googleapis.com/oauth2/v2/userinfo",
                                "auth": {"headers": {}},
                                "permissions": [
                                    {"name": "antigravity:userinfo", "rules": ["GET /"]}
                                ],
                            },
                            {
                                "base": "https://aicode.googleapis.com",
                                "auth": {"headers": {}},
                                "permissions": [
                                    {
                                        "name": "antigravity:cloud-code",
                                        "rules": ["GET /v1alpha:fetchConfig"],
                                    }
                                ],
                            },
                        ],
                    },
                }
            ],
            "networkPolicies": {
                firewall_name: {
                    "allow": ["antigravity:cloud-code", "antigravity:userinfo"],
                    "deny": [],
                    "ask": [],
                    "unknownPolicy": "deny",
                }
            },
        },
    )


async def test_first_request_excludes_local_auth_failure_and_survives_stream_interruption(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, monkeypatch
):
    path = _write_registry(
        tmp_path,
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            run_id="run-1",
            firewall_name="model-provider:usage-test",
            api_entry={
                "base": "https://openrouter.ai/api/v1/responses",
                "auth": {"headers": {"Authorization": "Bearer token"}},
                "permissions": [],
            },
            network_policy=None,
            sandbox_fields={"usageGeneration": "generation-1"},
        ),
    )
    now_ms = 1_800_000_000_123
    monkeypatch.setattr(run_usage.time, "time_ns", lambda: now_ms * 1_000_000)

    def request():
        return real_flow(
            with_response=False,
            host="openrouter.ai",
            client_ip="10.200.0.5",
            method="POST",
            path="/api/v1/responses",
        )

    with mitm_ctx(registry_path=str(path)), fake_firewall_headers() as auth:
        auth.side_effect = OSError("auth unavailable")
        rejected = request()
        await mitm_addon.request(rejected)
        assert rejected.response is not None
        assert "firstLlmRequestAtMs" not in read_usage(control)

        auth.side_effect = None
        flow = request()
        flow.request.headers["Content-Length"] = str(mitm_addon.STREAM_BUFFER_LIMIT + 1)
        await await_requestheaders_result(mitm_addon.requestheaders(flow))
        assert callable(flow.request.stream)
        assert read_usage(control)["firstLlmRequestAtMs"] == now_ms
        now_ms += 500
        flow.error = Error("interrupted upload")
        mitm_addon.error(flow)
        await admit(real_flow)
        assert read_usage(control)["firstLlmRequestAtMs"] == now_ms - 500


@pytest.mark.parametrize("billable", [False, True])
async def test_json_totals_survive_flush_and_deduplicate_across_flows(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    usage_webhook_api,
    sync_usage_executor,
    billable,
):
    path = write_registration(tmp_path, billable=billable)
    with (
        usage_webhook_api() as webhook,
        mitm_ctx(registry_path=str(path), api_url=webhook.api_url),
        fake_firewall_headers(),
    ):
        flow = await admit(real_flow)
        assert read_usage(control)["outstandingResponses"] == 1
        json_response(flow, payload())
        first = read_usage(control)
        assert first["totals"] == {
            "input": 25,
            "cacheRead": 10,
            "cacheCreation": 15,
            "output": 20,
            "total": 70,
        }
        assert first["complete"] is True
        assert first["observedResponses"] == 1
        usage.flush_usage_events(trigger="test")
        duplicate = await admit(real_flow)
        json_response(duplicate, payload())
        after_duplicate = read_usage(control)
        assert after_duplicate["totals"] == first["totals"]
        assert after_duplicate["observedResponses"] == 1
        child = await admit(real_flow)
        json_response(child, payload("response-2"))
        assert read_usage(control)["totals"]["total"] == 140
        usage.flush_usage_events(trigger="test")
    assert bool(webhook.usage_events()) is billable


@pytest.mark.parametrize("diagnostics", [False, True])
@pytest.mark.parametrize("input_tokens", [55, 60], ids=["same-total", "larger-total"])
async def test_output_regression_preserves_last_coherent_usage(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, input_tokens, diagnostics
):
    path = write_registration(tmp_path, diagnostics=diagnostics)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        json_response(await admit(real_flow), payload())
        first = read_usage(control)
        json_response(await admit(real_flow), payload(input_tokens=input_tokens, output_tokens=15))
        revised = read_usage(control)

    if diagnostics:
        assert first["timing"]["generated"] == 20
        assert revised["timing"]["generated"] <= revised["totals"]["output"]
        assert revised["timing"] == first["timing"]
    assert revised["totals"] == first["totals"]
    assert revised["observedResponses"] == 1
    assert revised["outstandingResponses"] == 0
    assert revised["complete"] is False
    assert revised["reasons"] == ["ambiguous_response"]


@pytest.mark.parametrize("zero", [False, True])
async def test_provider_zero_is_distinct_from_absent_usage(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    zero,
):
    path = write_registration(tmp_path)
    assert read_usage(control)["state"] == "unavailable"
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        json_response(
            flow, payload(input_tokens=0, output_tokens=0) if zero else {"id": "no-usage"}
        )
    result = read_usage(control)
    assert result["totals"]["total"] == 0
    assert result["observedResponses"] == int(zero)
    assert result["complete"] is zero
    assert ("missing_usage" in result["reasons"]) is not zero


async def test_sse_live_repeated_partial_usage_and_late_response_keep_original_run(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        event = (
            b"data: "
            + json.dumps({"type": "response.completed", "response": payload()}).encode()
            + b"\n\n"
        )
        response_stream(flow)(event)
        assert read_usage(control)["totals"]["total"] == 70
        response_stream(flow)(event)
        assert read_usage(control)["totals"]["total"] == 70
        write_registration(tmp_path, run_id="run-2")
        replacement = await admit(real_flow)
        json_response(replacement, payload("replacement", input_tokens=100))
        flow.error = Error("interrupted after known usage")
        mitm_addon.error(flow)
    original = read_usage(control)
    assert original["totals"]["total"] == 70
    assert original["outstandingResponses"] == 0
    assert "interrupted" in original["reasons"]
    assert read_usage(control, "run-2")["totals"]["total"] == 120


async def test_chat_sse_uses_disjoint_categories(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow, path="/api/v1/chat/completions")
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        data = {
            "id": "chat-1",
            "usage": {
                "prompt_tokens": 50,
                "completion_tokens": 20,
                "prompt_tokens_details": {"cached_tokens": 10, "cache_write_tokens": 15},
            },
        }
        event = b"data: " + json.dumps(data).encode() + b"\n\n"
        response_stream(flow)(event + event + b"data: [DONE]\n\n")
        mitm_addon.response(flow)
    result = read_usage(control)
    assert result["totals"]["input"] == 25
    assert result["totals"]["total"] == 70
    assert result["complete"] is True


async def test_websocket_idle_prewarm_multiple_responses_and_flush(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    capture_deferred_callbacks(monkeypatch)
    now_ms = 1_800_000_000_000
    monkeypatch.setattr(run_usage.time, "time_ns", lambda: now_ms * 1_000_000)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        mitm_addon.response(flow)
        assert read_usage(control)["outstandingResponses"] == 0
        assert "firstLlmRequestAtMs" not in read_usage(control)
        for response_id, prewarm in [("warm", True), ("one", False), ("two", False)]:
            now_ms += 100
            set_websocket_message(
                flow,
                from_client=True,
                content=json.dumps(
                    {
                        "type": "response.create",
                        "response": {"generate": not prewarm},
                        "generate": not prewarm,
                    }
                ).encode(),
            )
            mitm_addon.websocket_message(flow)
            pending = read_usage(control)
            assert pending["outstandingResponses"] == (0 if prewarm else 1)
            if prewarm:
                assert "firstLlmRequestAtMs" not in pending
            else:
                assert pending["firstLlmRequestAtMs"] == 1_800_000_000_200
            feed_websocket_server_message(
                flow,
                json.dumps({"type": "response.created", "response": {"id": response_id}}).encode(),
            )
            frame = json.dumps(
                {"type": "response.completed", "response": payload(response_id)}
            ).encode()
            feed_websocket_server_message(flow, frame)
            feed_websocket_server_message(flow, frame)
            assert read_usage(control)["outstandingResponses"] == 0
        after_responses = read_usage(control)
        assert after_responses["totals"]["total"] == 140
        assert after_responses["observedResponses"] == 2
        mitm_addon.websocket_end(flow)
        # HTTP fallback must not start a second clock for the same run.
        await admit(real_flow)
        assert read_usage(control)["firstLlmRequestAtMs"] == 1_800_000_000_200
    assert read_usage(control)["totals"]["total"] == 140


async def test_registry_refresh_restart_and_lost_retention_are_explicit(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    monkeypatch.setattr(run_usage, "MAX_RUNS", 1)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        json_response(flow, payload())
        write_registration(tmp_path)
        registry.load_registry_state(str(path))
        assert read_usage(control)["totals"]["total"] == 70
        run_usage.initialize("replacement-generation")
        registry.load_registry_state(str(path))
        assert "history_lost" in read_usage(control)["reasons"]
        await admit(real_flow)
        assert "firstLlmRequestAtMs" not in read_usage(control)
        write_registration(tmp_path, run_id="run-2", generation="replacement-generation")
        registry.load_registry_state(str(path))
        assert read_usage(control)["state"] == "unavailable"
        assert "retention_lost" in read_usage(control, "run-2")["reasons"]


@pytest.mark.parametrize("prewarm_usage", [False, True])
async def test_duplicate_prewarm_terminal_does_not_finish_active_inference(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
    prewarm_usage,
):
    capture_deferred_callbacks(monkeypatch)
    path = write_registration(tmp_path)
    warm = payload("warm") if prewarm_usage else {"id": "warm"}
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        for response_id, prewarm in [("warm", True), ("active", False)]:
            set_websocket_message(
                flow,
                from_client=True,
                content=json.dumps({"type": "response.create", "generate": not prewarm}).encode(),
            )
            mitm_addon.websocket_message(flow)
            feed_websocket_server_message(
                flow,
                json.dumps({"type": "response.created", "response": {"id": response_id}}).encode(),
            )
            if prewarm:
                feed_websocket_server_message(
                    flow,
                    json.dumps({"type": "response.completed", "response": warm}).encode(),
                )
        assert read_usage(control)["outstandingResponses"] == 1
        # This terminal is provably a duplicate of the completed prewarm,
        # while a different response still owns the connection's active work.
        feed_websocket_server_message(
            flow,
            json.dumps({"type": "response.completed", "response": warm}).encode(),
        )
        pending = read_usage(control)
        assert pending["outstandingResponses"] == 1
        assert pending["reasons"] == ["in_flight"]
        assert pending["complete"] is False
        assert pending["observedResponses"] == 0
        feed_websocket_server_message(
            flow,
            json.dumps({"type": "response.completed", "response": payload("active")}).encode(),
        )
        mitm_addon.websocket_end(flow)
    result = read_usage(control)
    assert result["outstandingResponses"] == 0
    assert result["complete"] is True
    assert result["totals"]["total"] == 70


@pytest.mark.parametrize("diagnostics", [False, True])
@pytest.mark.parametrize("complete", [False, True], ids=["disconnect", "complete"])
async def test_late_websocket_terminal_preserves_active_inference(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, diagnostics, complete
):
    path = write_registration(tmp_path, diagnostics=diagnostics)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        mitm_addon.response(flow)

        async def start(response_id: str):
            await deliver(flow, b'{"type":"response.create","generate":true}', from_client=True)
            await deliver(
                flow,
                json.dumps({"type": "response.created", "response": {"id": response_id}}).encode(),
            )

        async def terminal(response_id: str, kind: str):
            await deliver(
                flow, json.dumps({"type": kind, "response": payload(response_id)}).encode()
            )

        await start("A")
        await terminal("A", "response.completed")
        await start("B")
        assert read_usage(control)["outstandingResponses"] == 1

        # The second replay arrives after prewarm correlation is already ambiguous.
        for kind in ("response.completed", "response.done"):
            await terminal("A", kind)
            pending = read_usage(control)
            assert pending["outstandingResponses"] == 1
            assert pending["reasons"] == ["ambiguous_response", "in_flight"]
            assert pending["totals"]["total"] == 70
        await deliver(flow, b'{"type":"response.output_text.delta","response_id":"B","delta":"x"}')
        assert read_usage(control)["outstandingResponses"] == 1
        if complete:
            await terminal("B", "response.completed")
            assert read_usage(control)["outstandingResponses"] == 0
        mitm_addon.websocket_end(flow)

    result = read_usage(control)
    assert result["outstandingResponses"] == 0
    assert result["observedResponses"] == (2 if complete else 1)
    assert result["totals"]["total"] == (140 if complete else 70)
    assert result["reasons"] == (
        ["ambiguous_response"]
        if complete
        else ["ambiguous_response", "interrupted", "missing_usage"]
    )
    if diagnostics:
        assert result["timing"]["generated"] == (40 if complete else 20)


async def test_response_capacity_never_forgets_duplicate_identity(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    monkeypatch.setattr(run_usage, "MAX_RESPONSES_PER_RUN", 1)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        for response_id in ["one", "two", "one"]:
            flow = await admit(real_flow)
            json_response(flow, payload(response_id))
    result = read_usage(control)
    assert result["totals"]["total"] == 70
    assert result["observedResponses"] == 1
    assert "retention_lost" in result["reasons"]


def test_socket_reads_are_strict_concurrent_and_survive_disconnected_peer(control):
    for params in [{}, {"runId": "run-1", "extra": True}, {"runId": 1}]:
        reply = exchange(control, control_request("usage.snapshot", params=params))
        assert reply["code"] == "invalid_request"
    with control_connection(control) as abandoned:
        abandoned.sendall(b"\x00")
        with ThreadPoolExecutor(max_workers=8) as pool:
            replies = list(pool.map(lambda _: read_usage(control), range(16)))
        assert all(reply["state"] == "unavailable" for reply in replies)
    assert read_usage(control)["state"] == "unavailable"


@pytest.mark.parametrize(
    "protocol", ["responses", "chat/completions", "messages", "streamGenerateContent"]
)
async def test_known_usage_survives_later_malformed_event_in_same_chunk(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    protocol,
):
    if protocol == "messages":
        path = write_subscription_registration(tmp_path)
        flow_target = {"host": "api.anthropic.com", "path": "/v1/messages"}
    elif protocol == "streamGenerateContent":
        path = write_antigravity_registration(tmp_path)
        flow_target = {
            "host": "daily-cloudcode-pa.googleapis.com",
            "path": "/v1internal:streamGenerateContent?alt=sse",
        }
    else:
        path = write_registration(tmp_path)
        flow_target = {"host": "openrouter.ai", "path": "/api/v1/" + protocol}
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow, **flow_target)
        assert read_usage(control)["firstLlmRequestAtMs"] > 0
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        if protocol == "responses":
            event = {"type": "response.completed", "response": payload()}
            prefix = b"event: response.completed\n"
        elif protocol == "messages":
            event = {
                "type": "message_start",
                "message": {
                    "id": "msg-1",
                    "usage": {
                        "input_tokens": 25,
                        "output_tokens": 20,
                        "cache_read_input_tokens": 10,
                        "cache_creation_input_tokens": 15,
                    },
                },
            }
            prefix = b"event: message_start\n"
        elif protocol == "streamGenerateContent":
            event = {
                "response": {
                    "responseId": "gresp-1",
                    "usageMetadata": {
                        "promptTokenCount": 50,
                        "cachedContentTokenCount": 10,
                        "candidatesTokenCount": 15,
                        "thoughtsTokenCount": 5,
                    },
                }
            }
            prefix = b""
        else:
            event = {
                "id": "chat-1",
                "usage": {
                    "prompt_tokens": 50,
                    "completion_tokens": 20,
                    "prompt_tokens_details": {"cached_tokens": 10, "cache_write_tokens": 15},
                },
            }
            prefix = b""
        valid = prefix + b"data: " + json.dumps(event).encode() + b"\n\n"
        response_stream(flow)(valid + prefix + b"data: {invalid\n\n")
        flow.error = Error("provider interrupted")
        mitm_addon.error(flow)
    result = read_usage(control)
    assert result["totals"]["total"] == 70
    assert result["outstandingResponses"] == 0
    assert result["complete"] is False
    assert "interrupted" in result["reasons"]


async def test_overlapping_cache_quantities_are_explicitly_incomplete(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        json_response(flow, payload(input_tokens=5))
    result = read_usage(control)
    assert result["totals"]["total"] == 25
    assert result["complete"] is False
    assert "parse_error" in result["reasons"]


async def test_total_overflow_preserves_last_known_snapshot(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        first = await admit(real_flow)
        json_response(first, payload())
        overflow = await admit(real_flow)
        json_response(overflow, payload("overflow", input_tokens=(1 << 53) - 1))
    result = read_usage(control)
    assert result["totals"]["total"] == 70
    assert result["complete"] is False
    assert "overflow" in result["reasons"]


async def test_expired_run_recreation_and_late_flow_cannot_claim_continuity(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    monkeypatch.setattr(run_usage, "RETIRED_SECONDS", 0)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        old = await admit(real_flow)
        write_registration(tmp_path, run_id="run-2")
        replacement = await admit(real_flow)
        json_response(replacement, payload("new"))
        assert read_usage(control)["state"] == "unavailable"
        json_response(old, payload("late"))
        assert read_usage(control, "run-2")["totals"]["total"] == 70
        write_registration(tmp_path)
        registry.load_registry_state(str(path))
        recreated = read_usage(control)
        assert recreated["totals"]["total"] == 0
        assert "retention_lost" in recreated["reasons"]


async def test_complete_json_before_connection_error_is_retained(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        flow.response = tutils.tresp(headers=header_map({"content-type": "application/json"}))
        mitm_addon.responseheaders(flow)
        response_stream(flow)(json.dumps(payload()).encode())
        flow.error = Error("connection error after body")
        mitm_addon.error(flow)
    result = read_usage(control)
    assert result["totals"]["total"] == 70
    assert result["reasons"] == ["interrupted"]


@pytest.mark.parametrize("terminal", [False, True])
async def test_zero_sse_observation_requires_protocol_terminal_for_complete_coverage(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    terminal,
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        event = {
            "type": "response.completed" if terminal else "provider.future_event",
            "response": payload(input_tokens=0, output_tokens=0),
        }
        response_stream(flow)(b"data: " + json.dumps(event).encode() + b"\n\n")
        mitm_addon.response(flow)
    result = read_usage(control)
    assert result["observedResponses"] == 1
    assert result["totals"]["total"] == 0
    assert result["complete"] is terminal


async def test_repeated_websocket_snapshots_keep_disjoint_input_when_details_disappear(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    capture_deferred_callbacks(monkeypatch)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        first = payload()
        second = payload()
        second["usage"].pop("input_tokens_details")
        for response in [first, second]:
            feed_websocket_server_message(
                flow,
                json.dumps(
                    {
                        "type": "response.completed",
                        "response": response,
                    }
                ).encode(),
            )
        mitm_addon.websocket_end(flow)
    result = read_usage(control)
    assert result["totals"] == {
        "input": 25,
        "cacheRead": 10,
        "cacheCreation": 15,
        "output": 20,
        "total": 70,
    }
    assert result["observedResponses"] == 1


async def test_websocket_revisions_allow_cache_repartition_but_preserve_measured_output(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers
):
    path = write_registration(tmp_path, diagnostics=True)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        mitm_addon.response(flow)
        await deliver(flow, b'{"type":"response.create"}', from_client=True)
        await deliver(flow, b'{"type":"response.created","response":{"id":"response-1"}}')
        await deliver(
            flow, b'{"type":"response.output_item.added","item":{"type":"function_call"}}'
        )

        async def complete(response):
            event = {"type": "response.completed", "response": response}
            await deliver(flow, json.dumps(event).encode())
            return read_usage(control)

        first = await complete(payload())
        repartitioned = payload()
        repartitioned["usage"]["input_tokens_details"]["cached_tokens"] = 15
        valid = await complete(repartitioned)
        assert valid["complete"] is True
        assert valid["totals"] == {**first["totals"], "input": 20, "cacheRead": 15}
        assert valid["timing"] == first["timing"]
        revised = await complete(payload(input_tokens=55, output_tokens=15))
        assert revised["timing"]["generated"] <= revised["totals"]["output"]
        mitm_addon.websocket_end(flow)

    result = read_usage(control)
    assert result["totals"] == valid["totals"]
    assert result["timing"] == first["timing"]
    assert result["timing"]["generated"] == 20
    assert result["timing"]["toolCalls"] == 1
    assert result["reasons"] == ["ambiguous_response"]


async def test_ambiguous_websocket_recovers_observable_idle_and_pending_boundaries(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    capture_deferred_callbacks(monkeypatch)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        # A missing client boundary makes correlation partial, but does not
        # justify counting the persistent connection forever after completion.
        for response_id in ["one", "two"]:
            feed_websocket_server_message(
                flow,
                json.dumps({"type": "response.created", "response": {"id": response_id}}).encode(),
            )
            assert read_usage(control)["outstandingResponses"] == 1
            feed_websocket_server_message(
                flow,
                json.dumps(
                    {"type": "response.completed", "response": payload(response_id)}
                ).encode(),
            )
            assert read_usage(control)["outstandingResponses"] == 0
        mitm_addon.websocket_end(flow)
    result = read_usage(control)
    assert result["totals"]["total"] == 140
    assert "ambiguous_response" in result["reasons"]


async def test_websocket_diagnostic_exhaustion_preserves_accounting_and_recovery(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    scheduled = capture_deferred_callbacks(monkeypatch)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        for _ in range(10):
            feed_websocket_server_message(flow, b'{"usage":{"input_tokens":9007199254740992}}')
        run_deferred_callbacks(scheduled)
        after_integer_errors = read_usage(control)
        assert "parse_error" in after_integer_errors["reasons"]
        assert "ambiguous_response" not in after_integer_errors["reasons"]
        assert after_integer_errors["totals"]["total"] == 0

        # Correlation and accounting still inspect this frame after all four
        # diagnostics have been spent on a different error kind.
        completion = feed_websocket_server_message(
            flow, b'{"padding":[' + (b"0," * 40_000)[:-1] + b"]}"
        )
        assert completion is not None
        await completion
        run_deferred_callbacks(scheduled)
        assert "ambiguous_response" in read_usage(control)["reasons"]
        feed_websocket_server_message(
            flow, openai_websocket_usage_frame("after-errors", input_tokens=7, output_tokens=2)
        )
        run_deferred_callbacks(scheduled)
        mitm_addon.websocket_end(flow)

    result = read_usage(control)
    assert result["totals"] == {
        "input": 7,
        "cacheRead": 0,
        "cacheCreation": 0,
        "output": 2,
        "total": 9,
    }
    assert result["observedResponses"] == 1
    assert result["outstandingResponses"] == 0
    assert result["complete"] is False
    assert "parse_error" in result["reasons"]
    assert "ambiguous_response" in result["reasons"]


@pytest.mark.parametrize("termination", ["cancel", "end", "error"])
async def test_abandoned_websocket_inspection_preserves_cumulative_observations(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, termination
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        assert mitm_addon.response(flow) is None
        await deliver(flow, b'{"type":"response.create"}', from_client=True)
        await deliver(flow, b'{"type":"response.created","response":{"id":"previous"}}')
        await deliver(flow, openai_websocket_usage_frame("previous"))
        await deliver(flow, b'{"type":"response.create"}', from_client=True)
        await deliver(flow, b'{"type":"response.created","response":{"id":"resp_costly"}}')
        set_websocket_message(flow, from_client=False, content=costly_message("terminal", 250_000))
        completion = mitm_addon.websocket_message(flow)
        assert completion is not None
        owner = asyncio.ensure_future(completion)
        await asyncio.sleep(0)
        pending = read_usage(control)
        assert pending["totals"]["total"] == 14
        assert pending["outstandingResponses"] == 1
        if termination == "cancel":
            owner.cancel()
            with pytest.raises(asyncio.CancelledError):
                await owner
            await deliver(flow, openai_websocket_usage_frame("recovery"))
            mitm_addon.websocket_end(flow)
        elif termination == "end":
            mitm_addon.websocket_end(flow)
            await owner
        else:
            flow.error = Error("connection closed during message inspection")
            assert mitm_addon.error(flow) is None
            await owner
    result = read_usage(control)
    assert result["totals"]["total"] == (28 if termination == "cancel" else 14)
    assert result["observedResponses"] == (2 if termination == "cancel" else 1)
    assert result["outstandingResponses"] == 0
    assert result["complete"] is False
    assert {"parse_error", "interrupted", "ambiguous_response"} <= set(result["reasons"])


@pytest.mark.parametrize("repetitions", [250_000, 350_000], ids=["accepted", "over-budget"])
async def test_costly_websocket_client_intent_commits_after_complete_inspection(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, repetitions
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        assert mitm_addon.response(flow) is None
        set_websocket_message(flow, from_client=True, content=costly_message("client", repetitions))
        completion = mitm_addon.websocket_message(flow)
        assert completion is not None
        pulse = asyncio.get_running_loop().create_future()
        asyncio.get_running_loop().call_soon(lambda: pulse.set_result(read_usage(control)))
        await completion
        assert (await pulse)["outstandingResponses"] == 0
        observed = read_usage(control)
        assert observed["outstandingResponses"] == int(repetitions == 250_000)
        assert ("firstLlmRequestAtMs" in observed) is (repetitions == 250_000)
        assert ("ambiguous_response" in observed["reasons"]) is (repetitions == 350_000)
        assert observed["totals"]["total"] == 0
        mitm_addon.websocket_end(flow)
    assert read_usage(control)["outstandingResponses"] == 0


async def test_global_response_capacity_does_not_erase_another_run(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    monkeypatch.setattr(run_usage, "MAX_RESPONSES", 1)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        first = await admit(real_flow)
        json_response(first, payload())
        write_registration(tmp_path, run_id="run-2")
        second = await admit(real_flow)
        json_response(second, payload("two"))
    assert read_usage(control)["totals"]["total"] == 70
    result = read_usage(control, "run-2")
    assert result["totals"]["total"] == 0
    assert "retention_lost" in result["reasons"]


async def test_websocket_close_keeps_known_usage_and_marks_unfinished_inference(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
):
    capture_deferred_callbacks(monkeypatch)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        set_websocket_message(flow, content=b'{"type":"response.create"}', from_client=True)
        mitm_addon.websocket_message(flow)
        feed_websocket_server_message(
            flow, b'{"type":"response.created","response":{"id":"response-1"}}'
        )
        feed_websocket_server_message(
            flow,
            json.dumps({"type": "provider.future_event", "response": payload()}).encode(),
        )
        before_close = read_usage(control)
        assert before_close["totals"]["total"] == 70
        assert before_close["outstandingResponses"] == 1
        mitm_addon.websocket_end(flow)
    result = read_usage(control)
    assert result["totals"]["total"] == 70
    assert result["outstandingResponses"] == 0
    assert "interrupted" in result["reasons"]
    assert result["complete"] is False


@pytest.mark.parametrize("zero_usage", [False, True])
async def test_websocket_usage_without_lifecycle_cannot_claim_complete_coverage(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    monkeypatch,
    zero_usage,
):
    capture_deferred_callbacks(monkeypatch)
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        feed_websocket_server_message(
            flow,
            json.dumps(
                {
                    "type": "provider.future_event",
                    "response": payload(
                        input_tokens=0 if zero_usage else 50,
                        output_tokens=0 if zero_usage else 20,
                    ),
                }
            ).encode(),
        )
        result = read_usage(control)
        assert result["totals"]["total"] == (0 if zero_usage else 70)
        assert result["observedResponses"] == 1
        assert result["complete"] is False
        assert "ambiguous_response" in result["reasons"]
        mitm_addon.websocket_end(flow)
    result = read_usage(control)
    assert result["totals"]["total"] == (0 if zero_usage else 70)
    assert result["complete"] is False


@pytest.mark.parametrize("terminal", ["complete", "cancel-checkpoint", "cancel-terminal"])
@pytest.mark.parametrize("accepted_prefix", [False, True])
async def test_cooperative_sse_completion_or_cancellation_has_explicit_snapshot_coverage(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, terminal, accepted_prefix
):
    path = write_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        flow.response = tutils.tresp(
            headers=header_map({"content-type": "text/event-stream", "content-encoding": "gzip"})
        )
        mitm_addon.responseheaders(flow)
        prefix = (
            b"data: "
            + json.dumps({"type": "provider.future_event", "response": payload()}).encode()
            + b"\n\n"
            if accepted_prefix
            else b""
        )
        last = (
            b"data: "
            + json.dumps(
                {"type": "response.completed", "response": payload(output_tokens=999)}
            ).encode()
            + b"\n\n"
        )
        wire = gzip.compress(prefix + b"\n" * 100 + last)
        assert response_stream(flow)(wire) == wire
        first = read_usage(control)
        assert first["totals"]["total"] == (70 if accepted_prefix else 0)
        assert first["outstandingResponses"] == 1
        if terminal == "complete":
            await mitm_addon.responseinspection(flow)
        else:
            completion = (
                mitm_addon.responseinspection(flow)
                if terminal == "cancel-checkpoint"
                else mitm_addon.response(flow)
            )
            assert completion is not None
            await cancel_on_next_loop_turn(completion)
        completion = mitm_addon.response(flow)
        if completion is not None:
            await completion
    result = read_usage(control)
    assert result["outstandingResponses"] == 0
    if terminal == "complete":
        assert result["complete"] is True
        assert result["totals"]["total"] == 1049
        assert result["observedResponses"] == 1
    else:
        assert result["complete"] is False
        assert result["totals"]["total"] == (70 if accepted_prefix else 0)
        assert result["observedResponses"] == int(accepted_prefix)
        assert "parse_error" in result["reasons"]
        assert "interrupted" in result["reasons"]


async def test_antigravity_non_inference_and_cloud_code_inference_usage(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
):
    path = write_antigravity_registration(tmp_path)
    non_inference_requests = [
        ("POST", "daily-cloudcode-pa.googleapis.com", "/v1internal:loadCodeAssist"),
        ("POST", "daily-cloudcode-pa.googleapis.com", "/v1internal:fetchAvailableModels"),
        ("POST", "daily-cloudcode-pa.googleapis.com", "/v1internal:fetchAdminControls"),
        ("POST", "daily-cloudcode-pa.googleapis.com", "/v1internal:fetchUserInfo"),
        ("POST", "daily-cloudcode-pa.googleapis.com", "/v1internal:listExperiments"),
        ("POST", "daily-cloudcode-pa.googleapis.com", "/v1internal:retrieveUserQuotaSummary"),
        ("POST", "daily-cloudcode-pa.googleapis.com", "/v1internal:writeTrajectoryAcls"),
        ("GET", "www.googleapis.com", "/oauth2/v2/userinfo"),
        ("GET", "aicode.googleapis.com", "/v1alpha:fetchConfig"),
    ]
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        for method, host, req_path in non_inference_requests:
            flow = real_flow(
                with_response=False,
                host=host,
                client_ip="10.200.0.5",
                method=method,
                path=req_path,
            )
            await mitm_addon.request(flow)
            assert flow.response is None
            flow.response = tutils.tresp(headers=header_map({"content-type": "application/json"}))
            mitm_addon.responseheaders(flow)
            body = b'{"ok":true}'
            assert response_stream(flow)(body) == body
            response_stream(flow)(b"")
            mitm_addon.response(flow)

        before_inference = read_usage(control)
        assert "firstLlmRequestAtMs" not in before_inference
        assert before_inference["observedResponses"] == 0
        assert before_inference["outstandingResponses"] == 0
        assert before_inference["complete"] is True
        assert before_inference["reasons"] == []

        # Streamed Cloud Code SSE with cache-read omission on an intermediate chunk.
        sse_flow = await admit(
            real_flow,
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:streamGenerateContent?alt=sse",
        )
        assert read_usage(control)["outstandingResponses"] == 1
        sse_flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(sse_flow)
        sse_frames = (
            b"data: "
            + json.dumps(
                {
                    "response": {
                        "responseId": "resp-sse-1",
                        "modelVersion": "gemini-4-neon",
                        "usageMetadata": {
                            "promptTokenCount": 1000,
                            "cachedContentTokenCount": 800,
                            "thoughtsTokenCount": 12,
                        },
                    }
                }
            ).encode()
            + b"\n\n"
            + b"data: "
            + json.dumps(
                {
                    "response": {
                        "candidates": [{"finishReason": "STOP"}],
                        "usageMetadata": {
                            "promptTokenCount": 1000,
                            "candidatesTokenCount": 15,
                            "thoughtsTokenCount": 20,
                        },
                    }
                }
            ).encode()
            + b"\n\n"
        )
        assert response_stream(sse_flow)(sse_frames) == sse_frames
        mitm_addon.response(sse_flow)

        after_sse = read_usage(control)
        assert after_sse["observedResponses"] == 1
        assert after_sse["outstandingResponses"] == 0
        assert after_sse["totals"] == {
            "input": 200,
            "cacheRead": 800,
            "cacheCreation": 0,
            "output": 35,
            "total": 1035,
        }
        assert after_sse["reasons"] == ["missing_categories"]

        # Duplicate responseId across flows deduplicates cleanly.
        duplicate = await admit(
            real_flow,
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:generateContent",
        )
        json_response(
            duplicate,
            {
                "response": {
                    "responseId": "resp-sse-1",
                    "usageMetadata": {
                        "promptTokenCount": 1000,
                        "cachedContentTokenCount": 800,
                        "candidatesTokenCount": 15,
                        "thoughtsTokenCount": 20,
                    },
                }
            },
        )
        assert read_usage(control)["observedResponses"] == 1
        assert read_usage(control)["totals"] == after_sse["totals"]

        # Non-streaming JSON :generateContent accumulates independently.
        json_flow = await admit(
            real_flow,
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:generateContent",
        )
        json_response(
            json_flow,
            {
                "response": {
                    "responseId": "resp-json-2",
                    "modelVersion": "gemini-4-neon",
                    "usageMetadata": {
                        "promptTokenCount": 120,
                        "cachedContentTokenCount": 20,
                        "toolUsePromptTokenCount": 10,
                        "candidatesTokenCount": 25,
                        "thoughtsTokenCount": 5,
                    },
                }
            },
        )

    final = read_usage(control)
    assert final["observedResponses"] == 2
    assert final["outstandingResponses"] == 0
    assert final["totals"] == {
        "input": 310,
        "cacheRead": 820,
        "cacheCreation": 0,
        "output": 65,
        "total": 1195,
    }
    assert final["reasons"] == ["missing_categories"]


@pytest.mark.parametrize(
    ("content_type", "body"),
    [
        ("application/json", b'[{"processingDetails":{"modelConfig":{"id":"gemini-4-neon"}}}]'),
        (
            "text/event-stream",
            b'data: {"processingDetails":{"modelConfig":{"id":"gemini-4-neon"}}}\n\n',
        ),
    ],
)
async def test_antigravity_unsupported_post_fails_closed_without_anthropic_fallback(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    content_type,
    body,
):
    path = write_antigravity_registration(
        tmp_path,
        extra_cloud_code_rules=("POST /v1internal:streamGenerateChat",),
    )
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(
            real_flow,
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:streamGenerateChat",
        )
        flow.response = tutils.tresp(headers=header_map({"content-type": content_type}))
        mitm_addon.responseheaders(flow)
        assert response_stream(flow)(body) == body
        response_stream(flow)(b"")
        mitm_addon.response(flow)

    result = read_usage(control)
    assert result["observedResponses"] == 0
    assert result["outstandingResponses"] == 0
    assert result["totals"]["total"] == 0
    assert result["complete"] is False
    # If an Anthropic SSE fallback parser ran on text/event-stream, reasons would
    # include "interrupted" because no message_stop event appeared.
    assert result["reasons"] == ["missing_usage", "unsupported_protocol"]
    assert "firstLlmRequestAtMs" not in result


async def test_antigravity_interrupted_sse_retains_partial_usage(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
):
    path = write_antigravity_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(
            real_flow,
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:streamGenerateContent?alt=sse",
        )
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        partial_frame = (
            b'data: {"response":{"responseId":"resp-partial","usageMetadata":'
            b'{"promptTokenCount":120,"cachedContentTokenCount":80,"thoughtsTokenCount":9}}}\n\n'
        )
        assert response_stream(flow)(partial_frame) == partial_frame
        flow.error = Error("upstream stream disconnected")
        mitm_addon.error(flow)

    result = read_usage(control)
    assert result["observedResponses"] == 1
    assert result["outstandingResponses"] == 0
    assert result["complete"] is False
    assert result["totals"] == {
        "input": 40,
        "cacheRead": 80,
        "cacheCreation": 0,
        "output": 9,
        "total": 129,
    }
    assert result["reasons"] == ["interrupted", "missing_categories"]


async def test_antigravity_overlap_overflow_and_conflicting_response_id_mark_partial(
    tmp_path,
    control,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
):
    path = write_antigravity_registration(tmp_path)
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        overlap_flow = await admit(
            real_flow,
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:generateContent",
        )
        json_response(
            overlap_flow,
            {
                "response": {
                    "responseId": "resp-overlap",
                    "usageMetadata": {
                        "promptTokenCount": 50,
                        "cachedContentTokenCount": 80,
                        "candidatesTokenCount": 10,
                    },
                }
            },
        )
        after_overlap = read_usage(control)
        assert after_overlap["totals"] == {
            "input": 0,
            "cacheRead": 50,
            "cacheCreation": 0,
            "output": 10,
            "total": 60,
        }
        assert "parse_error" in after_overlap["reasons"]

        conflict_flow = await admit(
            real_flow,
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:streamGenerateContent?alt=sse",
        )
        conflict_flow.response = tutils.tresp(
            headers=header_map({"content-type": "text/event-stream"})
        )
        mitm_addon.responseheaders(conflict_flow)
        frames = (
            b'data: {"response":{"responseId":"resp-sse-a","usageMetadata":'
            b'{"promptTokenCount":10,"candidatesTokenCount":5}}}\n\n'
            b'data: {"response":{"responseId":"resp-sse-b",'
            b'"candidates":[{"finishReason":"STOP"}],"usageMetadata":'
            b'{"promptTokenCount":99,"candidatesTokenCount":99}}}\n\n'
        )
        assert response_stream(conflict_flow)(frames) == frames
        mitm_addon.response(conflict_flow)

        overflow_flow = await admit(
            real_flow,
            host="daily-cloudcode-pa.googleapis.com",
            path="/v1internal:generateContent",
        )
        json_response(
            overflow_flow,
            {
                "response": {
                    "responseId": "resp-overflow",
                    "usageMetadata": {
                        "candidatesTokenCount": (1 << 53) - 1,
                        "thoughtsTokenCount": 1,
                    },
                }
            },
        )

    final = read_usage(control)
    assert final["observedResponses"] == 2
    assert final["totals"]["total"] == 75
    assert {
        "ambiguous_response",
        "interrupted",
        "missing_categories",
        "missing_usage",
        "parse_error",
    } <= set(final["reasons"])
    assert "unsupported_protocol" not in final["reasons"]


async def test_live_window_expires_during_stream_and_resumes_before_settlement(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, monkeypatch
):
    path = write_registration(tmp_path, diagnostics=True)
    clock = [1_000_000_000]
    monkeypatch.setattr(run_usage.time, "monotonic_ns", lambda: clock[0])
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        stream = response_stream(flow)
        delta = b'data: {"type":"response.output_text.delta","delta":"x"}\n\n'
        stream(delta * 3)
        clock[0] += 1_000_000_000
        stream(delta * 2)
        first = read_usage(control)
        assert first["liveRates"]["tps"] == [0.0] * 28 + [1.0, 1.7]
        assert first["liveRates"]["averageTtftMs"] == 0
        assert first["observedResponses"] == 0
        assert first["totals"]["output"] == 0
        clock[0] += 2_000_000_000
        assert read_usage(control)["liveRates"]["tps"][-1] == 0.7
        clock[0] += 1_000_000_000
        assert read_usage(control)["liveRates"]["tps"][-1] == 0
        stream(delta)
        assert read_usage(control)["liveRates"]["tps"][-1] == 0.3
        clock[0] += 33_000_000_000
        assert read_usage(control)["liveRates"]["tps"] == [0.0] * 30


async def test_batched_output_counts_full_request_and_preserves_history_without_viewers(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, monkeypatch
):
    path = write_registration(tmp_path, diagnostics=True)
    clock = [100_000_000_000]
    monkeypatch.setattr(run_usage.time, "monotonic_ns", lambda: clock[0])
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow)
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        clock[0] += 500_000_000
        completed = {"type": "response.completed", "response": payload("batched")}
        response_stream(flow)(
            b'data: {"type":"response.output_text.delta","delta":"x"}\n\n'
            + b"data: "
            + json.dumps(completed).encode()
            + b"\n\n"
        )
        mitm_addon.response(flow)
        clock[0] += 10_000_000_000
        snapshot = read_usage(control)
        assert snapshot["timing"]["generated"] == 20
        assert snapshot["timing"]["generationMs"] == 500
        assert snapshot["liveRates"]["averageTtftMs"] == 500
        assert snapshot["liveRates"]["tps"] == [0.0] * 19 + [6.7] * 3 + [0.0] * 8


async def test_request_speed_includes_ttft_and_completion_but_excludes_tools_and_replays(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, monkeypatch
):
    path = write_registration(tmp_path, diagnostics=True)
    clock = [1_000_000_000]
    monkeypatch.setattr(run_usage.time, "monotonic_ns", lambda: clock[0])
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        for response_id in ("one", "two", "two"):
            clock[0] += 10_000_000_000
            flow = await admit(real_flow)
            flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
            mitm_addon.responseheaders(flow)

            def emit(event, flow=flow):
                response_stream(flow)(b"data: " + json.dumps(event).encode() + b"\n\n")

            clock[0] += 300_000_000
            emit({"type": "response.output_item.added", "item": {"type": "function_call"}})
            clock[0] += 500_000_000
            emit({"type": "response.function_call_arguments.delta", "delta": "{}"})
            clock[0] += 2_000_000_000
            emit({"type": "response.completed", "response": payload(response_id)})
            mitm_addon.response(flow)
    assert read_usage(control)["timing"] == {
        "generated": 40,
        "generationMs": 5600,
        "firstTokenMs": 300,
        "toolCalls": 2,
    }


async def test_generation_restarts_for_each_websocket_response(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, monkeypatch
):
    capture_deferred_callbacks(monkeypatch)
    path = write_registration(tmp_path, diagnostics=True)
    clock = [1_000_000_000]
    monkeypatch.setattr(run_usage.time, "monotonic_ns", lambda: clock[0])
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = make_openai_responses_websocket_request_flow(real_flow)
        await mitm_addon.request(flow)
        flow.response = tutils.tresp(
            status_code=101, headers=make_openai_responses_websocket_response_headers()
        )
        mitm_addon.responseheaders(flow)
        mitm_addon.response(flow)
        for response_id in ("one", "two"):
            clock[0] += 5_000_000_000
            set_websocket_message(flow, from_client=True, content=b'{"type":"response.create"}')
            mitm_addon.websocket_message(flow)
            feed_websocket_server_message(
                flow,
                json.dumps({"type": "response.created", "response": {"id": response_id}}).encode(),
            )
            if response_id == "two":
                clock[0] += 600_000_000
            for _ in range(2):
                clock[0] += 200_000_000
                feed_websocket_server_message(
                    flow, b'{"type":"response.output_text.delta","delta":"x"}'
                )
            feed_websocket_server_message(
                flow,
                json.dumps(
                    {"type": "response.completed", "response": payload(response_id)}
                ).encode(),
            )
        mitm_addon.websocket_end(flow)
        rates = read_usage(control)["liveRates"]
        assert rates["tps"][-1] == 6.7
        assert rates["averageTtftMs"] == 500
        clock[0] += 3_000_000_000
        assert read_usage(control)["liveRates"]["tps"][-1] == 0
    assert read_usage(control)["timing"] == {
        "generated": 40,
        "generationMs": 1400,
        "firstTokenMs": 200,
        "toolCalls": 0,
    }


@pytest.mark.parametrize(
    ("output", "tool_calls"),
    [
        pytest.param(None, 0, id="empty-only"),
        pytest.param({"content": "Hello"}, 0, id="text"),
        pytest.param({"reasoning": " "}, 0, id="reasoning-space"),
        pytest.param({"reasoning_content": "\n"}, 0, id="reasoning-newline"),
        pytest.param({"tool_calls": [{"index": 0, "id": "call_1"}]}, 1, id="tool"),
        pytest.param(
            {"tool_calls": [{"index": 0, "function": {"arguments": "{"}}]}, 0, id="arguments"
        ),
    ],
)
async def test_chat_timing_waits_for_real_output(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, monkeypatch, output, tool_calls
):
    path = write_registration(tmp_path, diagnostics=True)
    clock = [1_000_000_000]
    monkeypatch.setattr(run_usage.time, "monotonic_ns", lambda: clock[0])
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow, path="/api/v1/chat/completions")
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        stream = response_stream(flow)

        def emit(delta):
            event = {"id": "chat-1", "choices": [{"index": 0, "delta": delta}]}
            stream(b"data: " + json.dumps(event).encode() + b"\n\n")

        clock[0] += 50_000_000
        for placeholder in (
            {},
            {"content": ""},
            {"content": None},
            {"reasoning": None},
            {"reasoning_content": ""},
            {"tool_calls": []},
            {"tool_calls": [{"index": 0, "id": None, "function": {"arguments": ""}}]},
        ):
            emit({"role": "assistant", **placeholder})
        waiting = read_usage(control)
        assert waiting["liveRates"]["tps"][-1] == 0
        assert "averageTtftMs" not in waiting["liveRates"]
        assert "firstTokenMs" not in waiting["timing"]

        clock[0] += 950_000_000
        if output is not None:
            emit(output)
            rates = read_usage(control)["liveRates"]
            assert rates["averageTtftMs"] == 1000
            assert rates["tps"][-1] == (0 if tool_calls else 0.3)

        clock[0] += 300_000_000
        tokens = int(output is not None)
        end = {
            "id": "chat-1",
            "usage": {
                "prompt_tokens": 40,
                "completion_tokens": tokens,
                "prompt_tokens_details": {"cached_tokens": 0, "cache_write_tokens": 0},
            },
        }
        stream(b"data: " + json.dumps(end).encode() + b"\n\ndata: [DONE]\n\n")
        mitm_addon.response(flow)

    result = read_usage(control)
    assert result["complete"] is True
    assert result["totals"]["output"] == result["timing"]["generated"] == tokens
    assert result["timing"]["toolCalls"] == tool_calls
    if output is None:
        assert "firstTokenMs" not in result["timing"]
        assert "averageTtftMs" not in result["liveRates"]
        assert result["liveRates"]["tps"][-1] == 0
    else:
        assert result["timing"]["firstTokenMs"] == 1000


@pytest.mark.parametrize("protocol", ["messages", "chat", "gemini"])
async def test_stream_timing_includes_first_token_wait_and_terminal_usage(
    tmp_path, control, real_flow, mitm_ctx, fake_firewall_headers, monkeypatch, protocol
):
    clock = [1_000_000_000]
    monkeypatch.setattr(run_usage.time, "monotonic_ns", lambda: clock[0])
    if protocol == "messages":
        path = write_subscription_registration(tmp_path, diagnostics=True)
        host, endpoint = "api.anthropic.com", "/v1/messages"
        start = (
            b'event: message_start\ndata: {"type":"message_start","message":{"id":"msg-1",'
            b'"usage":{"input_tokens":40,"output_tokens":1}}}\n\n'
        )
        delta = (
            b'event: content_block_delta\ndata: {"type":"content_block_delta","delta":'
            b'{"type":"text_delta","text":"a"}}\n\n'
        )
        end = (
            b'event: message_delta\ndata: {"type":"message_delta","usage":{"output_tokens":'
            b'20}}\n\nevent: message_stop\ndata: {"type":"message_stop"}\n\n'
        )
    elif protocol == "gemini":
        path = write_antigravity_registration(tmp_path, diagnostics=True)
        host, endpoint = (
            "daily-cloudcode-pa.googleapis.com",
            "/v1internal:streamGenerateContent?alt=sse",
        )
        start = b'data: {"response":{"responseId":"resp-1"}}\n\n'
        delta = b'data: {"response":{"candidates":[{"content":{"parts":[{"text":"x"}]}}]}}\n\n'
        end = (
            b'data: {"response":{"responseId":"resp-1","candidates":[{"finishReason":'
            b'"STOP"}],"usageMetadata":{"promptTokenCount":40,"candidatesTokenCount":'
            b"20}}}\n\n"
        )
    else:
        path = write_registration(tmp_path, diagnostics=True)
        host, endpoint = "openrouter.ai", "/api/v1/chat/completions"
        start = b'data: {"id":"chat-1","choices":[{"delta":{"role":"assistant"}}]}\n\n'
        delta = b'data: {"id":"chat-1","choices":[{"delta":{"content":"x"}}]}\n\n'
        end = (
            b'data: {"id":"chat-1","usage":{"prompt_tokens":40,"completion_tokens":'
            b"20}}\n\ndata: [DONE]\n\n"
        )
    with mitm_ctx(registry_path=str(path)), fake_firewall_headers():
        flow = await admit(real_flow, host=host, path=endpoint)
        flow.response = tutils.tresp(headers=header_map({"content-type": "text/event-stream"}))
        mitm_addon.responseheaders(flow)
        stream = response_stream(flow)
        stream(start)
        clock[0] += 100_000_000
        stream(delta)
        clock[0] += 400_000_000
        stream(delta)
        clock[0] += 700_000_000
        stream(end)
        mitm_addon.response(flow)
    assert read_usage(control)["timing"] == {
        "generated": 20,
        "generationMs": 1200,
        "firstTokenMs": 100,
        "toolCalls": 0,
    }
