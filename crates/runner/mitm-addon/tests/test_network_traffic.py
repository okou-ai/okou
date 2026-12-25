"""Per-Run traffic through terminal hooks and the private usage socket."""

import time

import pytest
from mitmproxy import http, tcp
from mitmproxy.flow import Error

import flow_metadata_keys as metadata_keys
import mitm_addon
from tests.flow_helpers import response_stream
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.request_handler_helpers import _sandbox_without_firewalls, _write_registry
from tests.run_usage_helpers import control as control
from tests.run_usage_helpers import read_usage


@pytest.mark.parametrize("details", [True, False])
async def test_traffic_without_inference_includes_partial_and_failed_flows(
    tmp_path, control, real_flow, real_tcp_flow, mitm_ctx, details
):
    log = tmp_path / "net.jsonl"
    proxy = tmp_path / "proxy.jsonl"
    sandbox = _sandbox_without_firewalls(
        tmp_path,
        run_id="run-1",
        sandbox_fields={
            "usageGeneration": "generation-1",
            "networkLogPath": str(log) if details else "",
            "proxyLogPath": str(proxy) if details else "",
        },
    )
    path = _write_registry(tmp_path, sandbox_info=sandbox)
    with mitm_ctx(registry_path=str(path)):
        for interrupted in [False, True]:
            flow = real_flow(
                client_ip="10.200.0.5",
                with_response=False,
                method="POST",
                path="/private?marker=secret",
                request_body=b"hello",
            )
            assert mitm_addon.requestheaders(flow) is None
            stream = flow.request.stream
            assert callable(stream)
            assert stream(b"hello") == b"hello"
            stream(b"")
            await mitm_addon.request(flow)
            assert flow.response is None
            flow.response = http.Response.make(200, b"response")
            mitm_addon.responseheaders(flow)
            if interrupted:
                # A declared length of eight does not mean eight bytes arrived.
                assert response_stream(flow)(b"abc") == b"abc"
                flow.error = Error("timed out")
                mitm_addon.error(flow)
            else:
                response_stream(flow)(b"response")
                response_stream(flow)(b"")
                mitm_addon.response(flow)

        for failed in [False, True]:
            connection = real_tcp_flow(
                client_ip="10.200.0.5",
                messages=[tcp.TCPMessage(True, b"hi"), tcp.TCPMessage(False, b"ack")],
            )
            mitm_addon.tcp_start(connection)
            if not failed:
                connection.metadata[metadata_keys.TCP_START_MONOTONIC] = time.monotonic() - 2
            mitm_addon.tcp_message(connection)
            if failed:
                connection.error = Error("connection reset")
                mitm_addon.tcp_error(connection)
            else:
                mitm_addon.tcp_end(connection)

    observed = read_usage(control)
    assert observed["observedResponses"] == 0
    traffic = observed["traffic"]
    longest_ms = traffic["maxConnDurationMs"]
    assert longest_ms >= 2000
    assert traffic == {
        "netTxBytes": 14,
        "netRxBytes": 17,
        "connCount": 4,
        "maxConnDurationMs": longest_ms,
    }
    assert read_usage(control)["traffic"] == traffic
    rows = read_jsonl_entries_after_flush(log, missing_ok=True)
    diagnostics = read_jsonl_entries_after_flush(proxy, missing_ok=True)
    if details:
        assert any(entry["type"] == "connection_error" for entry in diagnostics)
        assert len(rows) == 4
        assert longest_ms == max(row["latency_ms"] for row in rows)
    else:
        assert not log.exists()
        assert not proxy.exists()
    mitm_addon.tcp_error(connection)
    assert read_usage(control)["traffic"] == traffic
