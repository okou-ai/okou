"""Native X response framing, diagnostic capture and usage delivery."""

from collections import deque
from http import HTTPStatus

import pytest
from mitmproxy.addons.proxyserver import Proxyserver
from mitmproxy.proxy import commands, events
from mitmproxy.proxy.layers.http import SendHttp
from mitmproxy.proxy.layers.http._base import ReceiveHttp
from mitmproxy.proxy.layers.http._events import (
    RequestEndOfMessage,
    RequestHeaders,
    ResponseData,
    ResponseEndOfMessage,
)
from mitmproxy.proxy.layers.http._http1 import Http1Client
from mitmproxy.test import taddons

import flow_metadata_keys as metadata_keys
import mitm_addon
import usage
from tests.body_decode_helpers import encode_buffered_fixture_body
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.mitmproxy_http_framing_helpers import start_response_body_stream
from tests.x_connector_usage.helpers import assert_lost_visibility_error
from tests.x_flow_helpers import make_x_pipeline_flow


async def _forward_response(addon_context, flow, wire):
    context, stream = start_response_body_stream(addon_context, flow)
    # Feed native response headers too, so the wire status determines parser admission.
    stream.server_state = stream.state_wait_for_response_headers
    upstream = Http1Client(context.fork())
    list(upstream.handle_event(events.Start()))
    list(upstream.handle_event(RequestHeaders(1, flow.request, end_stream=True)))
    list(upstream.handle_event(RequestEndOfMessage(1)))

    forwarded = []
    for received in upstream.handle_event(events.DataReceived(context.server, wire)):
        if not isinstance(received, ReceiveHttp):
            continue
        pending = deque(stream.handle_event(received.event))
        while pending:
            command = pending.popleft()
            if isinstance(command, commands.StartHook):
                await addon_context.master.addons.invoke_addon(mitm_addon, command)
                pending.extend(stream.handle_event(events.HookCompleted(command, None)))
            elif isinstance(command, SendHttp):
                forwarded.append(command.event)

    assert isinstance(forwarded[-1], ResponseEndOfMessage)
    return b"".join(event.data for event in forwarded if isinstance(event, ResponseData))


_POST = b'{"data":{"id":"44"}}'


@pytest.mark.parametrize("capture", [False, True], ids=["capture-off", "capture-on"])
@pytest.mark.parametrize(
    ("status", "encoding", "payload", "hint"),
    [
        pytest.param(200, "", _POST, False, id="200-json"),
        pytest.param(200, "zstd", _POST, False, id="200-zstd"),
        pytest.param(204, "", b"", False, id="204-empty"),
        pytest.param(205, "", b"", False, id="205-empty"),
        pytest.param(205, "", _POST, False, id="205-json"),
        pytest.param(205, "zstd", _POST, False, id="205-zstd"),
        pytest.param(205, "", _POST, True, id="205-ids"),
    ],
)
async def test_x_usage_independent_of_diagnostic_capture(
    real_flow,
    tmp_path,
    sync_usage_executor,
    usage_webhook_api,
    capture,
    status,
    encoding,
    payload,
    hint,
):
    flow = make_x_pipeline_flow(
        real_flow,
        tmp_path,
        path="/2/tweets?ids=11,22" if hint else "/2/tweets/44",
        rule="GET /2/tweets" if hint else "GET /2/tweets/{id}",
    )
    flow.metadata[metadata_keys.CAPTURE_BODY] = capture
    body = encode_buffered_fixture_body(payload, encoding)
    wire = (
        f"HTTP/1.1 {status} {HTTPStatus(status).phrase}\r\n".encode()
        + b"Content-Type: application/json\r\n"
        + (f"Content-Encoding: {encoding}\r\n".encode() if encoding else b"")
        + (f"Content-Length: {len(body)}\r\n".encode() if status != 204 else b"")
        + b"\r\n"
        + body
    )
    with (
        taddons.context(Proxyserver(), mitm_addon) as addon_context,
        usage_webhook_api() as webhook,
    ):
        assert await _forward_response(addon_context, flow, wire) == body
        usage.flush_usage_events(trigger="test")

    [entry] = read_jsonl_entries_after_flush(tmp_path / "network.jsonl")
    assert entry["status"] == status
    assert entry["response_size"] == len(body)
    if payload:
        assert entry.get("response_body") == (payload.decode() if capture else None)

    if status != 200 and not hint:
        assert webhook.usage_events() == []
        error = assert_lost_visibility_error(tmp_path / "proxy.jsonl")
        assert error["body_truncated"] is False
        assert "parse_error" not in error
        return

    [event] = webhook.usage_events()
    assert event["protocol"] == "x-resource-v1"
    assert event["category"] == "posts.read"
    if hint:
        assert event["quantity"] == 2
        assert event["resources"] == []
        assert event["remainder"] == [{"reason": "parse_fallback", "quantity": 2}]
    else:
        assert event["quantity"] == 1
        assert event["resources"] == [{"id": "44", "occurrences": 1}]
        assert event["remainder"] == []
