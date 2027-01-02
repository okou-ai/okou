"""Bound HTTP JSON inspection through production response and terminal hooks."""

import asyncio

import pytest
from mitmproxy.flow import Error

import body_decoding
import flow_metadata_keys as metadata_keys
import mitm_addon
import response_streaming
import usage
from tests.body_decode_helpers import encode_buffered_fixture_body
from tests.deferred_callback_helpers import cancel_on_next_loop_turn
from tests.flow_helpers import response_stream
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.model_json_cooperative_helpers import (
    make_model_json_pipeline_flow,
    model_json_body,
)
from tests.model_provider_response_helpers import CLAUDE_CODE_JSON_CASE, standard_success_payload
from tests.process_log_helpers import capture_addon_process_events


@pytest.fixture(autouse=True)
def _inline_delivery(sync_usage_executor):
    pass


@pytest.mark.parametrize(
    ("protocol", "encoding", "billable"),
    [
        ("anthropic", "gzip", True),
        ("responses", "gzip", True),
        ("chat", "gzip", False),
        ("google", "gzip", False),
        ("anthropic", "deflate", False),
        ("responses", "deflate", True),
    ],
)
async def test_small_wire_callback_yields_before_complete_document_usage(
    real_flow, tmp_path, usage_webhook_api, protocol, encoding, billable
):
    flow = make_model_json_pipeline_flow(
        real_flow, tmp_path, protocol=protocol, encoding=encoding, billable=billable
    )
    body = model_json_body(protocol)
    wire = encode_buffered_fixture_body(body, encoding)
    assert len(body) > 64 * 1024
    assert len(wire) < 65_535
    mitm_addon.responseheaders(flow)
    heartbeat = asyncio.get_running_loop().create_future()
    with usage_webhook_api() as webhook:
        asyncio.get_running_loop().call_soon(
            lambda: heartbeat.set_result(
                (
                    response_streaming.has_pending_response_inspection(flow),
                    flow.metadata.get(metadata_keys.MODEL_PROVIDER_USAGE),
                    webhook.usage_events(),
                )
            )
        )
        assert response_stream(flow)(wire) == wire
        assert response_streaming.has_pending_response_inspection(flow)
        assert not heartbeat.done()
        await mitm_addon.responseinspection(flow)
        assert await heartbeat == (True, None, [])
        # Even fully inspected selected fields remain private until EOF validation.
        assert metadata_keys.MODEL_PROVIDER_USAGE not in flow.metadata
        assert response_streaming.streamed_response_size(flow) == len(wire)
        assert response_stream(flow)(b"") == b""
        assert mitm_addon.response(flow) is None
        usage.flush_usage_events(trigger="test")
    quantities = flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE]
    assert quantities["tokens.input"] == 50
    assert quantities["tokens.output"] == 200
    assert (
        quantities["message_id"]
        == {
            "anthropic": "msg_1",
            "responses": "resp_1",
            "chat": "chatcmpl_1",
            "google": "gresp_1",
        }[protocol]
    )
    assert len(webhook.usage_events()) == (2 if billable else 0)
    assert not response_streaming.has_pending_response_inspection(flow)
    assert flow.response is not None
    assert flow.response.stream is False


def test_parser_step_cannot_reach_error_after_4k_input():
    inspector = usage.create_model_json_response_inspector("anthropic_messages")
    steps = inspector.feed_steps(b" " * 4096 + b"!")
    next(steps)
    assert inspector.accepts_more_input()
    next(steps)
    assert not inspector.accepts_more_input()
    assert list(steps) == []
    assert inspector.finish().usage_error is not None


@pytest.mark.parametrize(
    ("protocol", "encoding", "chunk_size", "ensure_ascii"),
    [
        pytest.param("anthropic", "gzip", 7, False, id="anthropic-gzip-split-utf8"),
        pytest.param("responses", "gzip", 7, False, id="responses-gzip-split-utf8"),
        pytest.param("chat", "gzip", 7, False, id="chat-gzip-split-utf8"),
        pytest.param("google", "gzip", 7, False, id="google-gzip-split-utf8"),
        pytest.param("anthropic", "", 7, False, id="anthropic-identity-split-utf8"),
        pytest.param("anthropic", "deflate", 7, False, id="anthropic-deflate-split-utf8"),
        pytest.param("anthropic", "br", 7, False, id="anthropic-br-split-utf8"),
        pytest.param("anthropic", "gzip", 7, True, id="anthropic-gzip-split-escaped"),
        pytest.param("responses", "gzip", None, True, id="responses-gzip-whole-escaped"),
    ],
)
async def test_partitions_preserve_usage_and_lexical_state(
    real_flow, tmp_path, protocol, encoding, chunk_size, ensure_ascii
):
    flow = make_model_json_pipeline_flow(real_flow, tmp_path, protocol=protocol, encoding=encoding)
    body = model_json_body(protocol, characters=6_000, ensure_ascii=ensure_ascii)
    wire = encode_buffered_fixture_body(body, encoding)
    mitm_addon.responseheaders(flow)
    forwarded_size = 0
    size = chunk_size or len(wire)
    for offset in range(0, len(wire), size):
        chunk = wire[offset : offset + size]
        emitted = response_stream(flow)(chunk)
        assert emitted == chunk == wire[forwarded_size : forwarded_size + len(chunk)]
        assert isinstance(emitted, bytes)
        forwarded_size += len(chunk)
        if response_streaming.has_pending_response_inspection(flow):
            await mitm_addon.responseinspection(flow)
    assert forwarded_size == len(wire)
    assert response_stream(flow)(b"") == b""
    assert mitm_addon.response(flow) is None
    quantities = flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE]
    assert quantities["tokens.input"] == 50
    assert quantities["tokens.output"] == 200
    assert not response_streaming.has_pending_response_inspection(flow)


@pytest.mark.parametrize("encoding", ["gzip", "deflate"])
@pytest.mark.parametrize("extra_space", [0, 1], ids=["exact-budget", "one-unit-over"])
async def test_document_budget_survives_parser_steps_and_decoder_deliveries(
    real_flow, tmp_path, usage_webhook_api, encoding, extra_space
):
    # This document uses ten units, plus one for each trailing whitespace byte.
    body = b'{"usage":{"input_tokens":1}}' + b" " * (65_526 + extra_space)
    flow = make_model_json_pipeline_flow(real_flow, tmp_path, encoding=encoding, billable=True)
    wire = encode_buffered_fixture_body(body, encoding)
    mitm_addon.responseheaders(flow)
    with usage_webhook_api() as webhook:
        assert response_stream(flow)(wire) == wire
        assert response_streaming.has_pending_response_inspection(flow)
        completion = mitm_addon.response(flow)
        assert completion is not None
        await completion
        usage.flush_usage_events(trigger="test")
    if extra_space:
        assert metadata_keys.MODEL_PROVIDER_USAGE not in flow.metadata
        assert webhook.usage_events() == []
        entries = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
        assert any(entry.get("error") == "work limit exceeded" for entry in entries)
    else:
        assert flow.metadata[metadata_keys.MODEL_PROVIDER_USAGE] == {"tokens.input": 1}
        (event,) = webhook.usage_events()
        assert event["quantity"] == 1
    assert not response_streaming.has_pending_response_inspection(flow)


@pytest.mark.parametrize(
    ("encoding", "failure"),
    [
        ("gzip", "incomplete"),
        ("gzip", "checksum"),
        ("gzip", "trailing-json"),
        ("deflate", "checksum"),
    ],
)
async def test_terminal_join_rejects_invalid_suffix_after_selected_usage(
    real_flow, tmp_path, usage_webhook_api, encoding, failure
):
    body = model_json_body()
    if failure == "trailing-json":
        body += b"!"
    wire = encode_buffered_fixture_body(body, encoding)
    if failure == "incomplete":
        wire = wire[:-1]
    elif failure == "checksum":
        wire = wire[:-1] + bytes([wire[-1] ^ 0xFF])
    flow = make_model_json_pipeline_flow(real_flow, tmp_path, encoding=encoding, billable=True)
    mitm_addon.responseheaders(flow)
    with usage_webhook_api() as webhook:
        assert response_stream(flow)(wire) == wire
        assert response_streaming.has_pending_response_inspection(flow)
        completion = mitm_addon.response(flow)
        assert completion is not None
        await completion
        assert mitm_addon.response(flow) is None
        usage.flush_usage_events(trigger="test")
    assert metadata_keys.MODEL_PROVIDER_USAGE not in flow.metadata
    assert webhook.usage_events() == []
    entries = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    (warning,) = [
        entry
        for entry in entries
        if entry.get("message") == "Model provider JSON usage extraction failed"
    ]
    assert (
        warning["error"]
        == {
            "incomplete": body_decoding.INCOMPLETE_COMPRESSED_BODY,
            "checksum": body_decoding.INVALID_COMPRESSED_BODY,
            "trailing-json": "trailing data after root value",
        }[failure]
    )
    assert not response_streaming.has_pending_response_inspection(flow)


@pytest.mark.parametrize(
    ("terminal", "billable"),
    [
        ("release", True),
        ("close", True),
        ("response", True),
        ("response", False),
        ("error", True),
        ("checkpoint", True),
    ],
)
async def test_abandonment_never_finalizes_an_already_valid_prefix(
    real_flow, tmp_path, usage_webhook_api, terminal, billable
):
    flow = make_model_json_pipeline_flow(real_flow, tmp_path, billable=billable)
    # The initial quantum contains a valid complete JSON root. An uninspected
    # trailing suffix must not be silently ignored by finishing that prefix.
    body = standard_success_payload(CLAUDE_CODE_JSON_CASE) + b" " * 40_000 + b"!"
    wire = encode_buffered_fixture_body(body, "gzip")
    mitm_addon.responseheaders(flow)
    with usage_webhook_api() as webhook, capture_addon_process_events() as process_log:
        assert response_stream(flow)(wire) == wire
        assert response_streaming.has_pending_response_inspection(flow)
        if terminal == "release":
            response_streaming.release_response_stream_state(flow)
        elif terminal == "close":
            response_streaming.abandon_response_inspection(flow)
        else:
            if terminal == "checkpoint":
                completion = mitm_addon.responseinspection(flow)
            elif terminal == "error":
                flow.error = Error("synthetic interruption during JSON inspection")
                completion = mitm_addon.error(flow)
            else:
                completion = mitm_addon.response(flow)
            assert completion is not None
            await cancel_on_next_loop_turn(completion)
        completion = mitm_addon.response(flow)
        if completion is not None:
            await completion
        assert mitm_addon.response(flow) is None
        flow.error = Error("duplicate terminal notification")
        assert mitm_addon.error(flow) is None
        usage.flush_usage_events(trigger="test")
    assert metadata_keys.MODEL_PROVIDER_USAGE not in flow.metadata
    assert webhook.usage_events() == []
    entries = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    (failure,) = [
        entry for entry in entries if entry.get("reason") == "response_inspection_interrupted"
    ]
    assert failure["parse_error"] == "response inspection interrupted"
    assert failure["firewall_billable"] is billable
    if billable:
        assert failure["type"] == "usage_underbilling"
        assert failure["underbilling_class"] == "risk"
        assert failure["level"] == "error"
    else:
        assert failure["type"] == "usage_event"
        assert "underbilling_class" not in failure
        assert failure["level"] == "warn"
    process_alerts = [
        fields
        for call in process_log.error.call_args_list
        for fields in call.args[1:2]
        if fields.get("reason") == "response_inspection_interrupted"
    ]
    assert len(process_alerts) == int(billable)
    if billable:
        assert process_alerts[0]["type"] == "usage_underbilling"
        assert process_alerts[0]["underbilling_class"] == "risk"
    assert not response_streaming.has_pending_response_inspection(flow)
    assert flow.response is not None
    assert flow.response.stream is False


async def test_error_hook_joins_pending_document_and_cleans_up(
    real_flow, tmp_path, usage_webhook_api
):
    flow = make_model_json_pipeline_flow(real_flow, tmp_path, billable=True)
    mitm_addon.responseheaders(flow)
    with usage_webhook_api() as webhook:
        wire = encode_buffered_fixture_body(model_json_body(), "gzip")
        assert response_stream(flow)(wire) == wire
        assert response_streaming.has_pending_response_inspection(flow)
        flow.error = Error("synthetic connection error")
        completion = mitm_addon.error(flow)
        assert completion is not None
        await completion
        usage.flush_usage_events(trigger="test")
    assert webhook.usage_events() == []
    assert metadata_keys.MODEL_PROVIDER_USAGE not in flow.metadata
    assert not response_streaming.has_pending_response_inspection(flow)
    assert flow.response is not None
    assert flow.response.stream is False
