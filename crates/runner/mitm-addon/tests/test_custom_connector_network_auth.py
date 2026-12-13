"""Exercise independently cached network admission through the public request hooks."""

import asyncio
import threading
import time
from types import SimpleNamespace
from unittest.mock import patch

import pytest
from mitmproxy import http

import flow_metadata_keys as metadata_keys
import mitm_addon
from tests.auth_endpoint_helpers import FakeAuthEndpoint, firewall_auth_success_response
from tests.request_handler_helpers import _single_firewall_sandbox, _write_registry
from tests.upstream_connection_helpers import mark_connected_tls_upstream

_CUSTOM_ID = "550e8400-e29b-41d4-a716-446655440000"


def _network_response():
    return firewall_auth_success_response({}) | {"networkAdmission": {"kind": "direct"}}


@pytest.mark.parametrize("application_auth", [False, True])
async def test_network_admission_uses_trusted_authority_for_transparent_ip_destination(
    tmp_path, real_flow, mitm_ctx, application_auth
):
    sandbox = _single_firewall_sandbox(
        tmp_path,
        custom_connector_id=_CUSTOM_ID,
        firewall_name="custom_network",
        api_entry={
            "id": "custom_network:0",
            "base": "https://custom.example.test/api/",
            "auth": {"headers": {"Authorization": "Bearer ${{ secrets.APP }}"}}
            if application_auth
            else {},
            "networkIntent": {"kind": "direct"},
        },
        network_policy={"allow": [], "deny": [], "ask": [], "unknownPolicy": "allow"},
    )
    registry = _write_registry(tmp_path, sandbox_info=sandbox)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="custom.example.test",
        path="/api/items?include=metadata",
    )
    # Transparent interception preserves SO_ORIGINAL_DST as the request host.
    # TLS SNI and the validated HTTP authority identify the custom connector.
    flow.request.host = "8.8.8.8"
    flow.request.headers["Host"] = "custom.example.test"
    mark_connected_tls_upstream(
        flow,
        sni="custom.example.test",
        server_address=("8.8.8.8", 443),
        peername=("8.8.8.8", 443),
    )
    endpoint = FakeAuthEndpoint()
    endpoint.queue_json_response(_network_response())
    if application_auth:
        endpoint.queue_json_response(
            firewall_auth_success_response({"Authorization": "Bearer app"})
        )
    with endpoint.run(), mitm_ctx(registry_path=str(registry), api_url=endpoint.api_url):
        continuation = mitm_addon.requestheaders(flow)
        if continuation is not None:
            await continuation
        await mitm_addon.request(flow)
    assert flow.response is None
    assert flow.request.url == "https://8.8.8.8/api/items?include=metadata"
    assert endpoint.requests[0].json_body()["networkRequest"] == {
        "method": "GET",
        "url": "https://custom.example.test/api/items?include=metadata",
        "intent": {"kind": "direct"},
    }


async def test_rejected_network_admission_stops_before_application_auth(
    tmp_path, real_flow, mitm_ctx
):
    sandbox = _single_firewall_sandbox(
        tmp_path,
        custom_connector_id=_CUSTOM_ID,
        firewall_name="custom_network",
        api_entry={
            "id": "custom_network:0",
            "base": "https://custom.example.test/api/",
            "auth": {"headers": {"Authorization": "Bearer ${{ secrets.APP }}"}},
            "networkIntent": {"kind": "direct"},
        },
        network_policy={"allow": [], "deny": [], "ask": [], "unknownPolicy": "allow"},
    )
    reg_path = _write_registry(tmp_path, sandbox_info=sandbox)
    endpoint = FakeAuthEndpoint()
    endpoint.queue_json_response(
        {"error": {"code": "FORBIDDEN", "message": "Network authority changed"}}, status=403
    )
    flow = real_flow(
        with_response=False, client_ip="10.200.0.5", host="custom.example.test", path="/api/items"
    )
    mark_connected_tls_upstream(
        flow, sni="custom.example.test", server_address=("8.8.8.8", 443), peername=("8.8.8.8", 443)
    )
    with endpoint.run(), mitm_ctx(registry_path=str(reg_path), api_url=endpoint.api_url):
        await mitm_addon.request(flow)
    assert flow.response is not None
    assert flow.response.status_code >= 400
    assert endpoint.request_count == 1
    assert "Authorization" not in flow.request.headers


def _cached_sandbox(tmp_path, *, application_auth=False, run_id="network-run"):
    return _single_firewall_sandbox(
        tmp_path,
        run_id=run_id,
        custom_connector_id=_CUSTOM_ID,
        firewall_name="custom_network",
        api_entry={
            "id": "custom_network:0",
            "base": "https://custom.example.test/api/",
            "auth": {"headers": {"Authorization": "Bearer ${{ secrets.APP }}"}}
            if application_auth
            else {},
            "networkIntent": {"kind": "direct"},
        },
        network_policy={"allow": [], "deny": [], "ask": [], "unknownPolicy": "allow"},
    )


def _cached_flow(real_flow, path="/api/items"):
    flow = real_flow(
        with_response=False, client_ip="10.200.0.5", host="custom.example.test", path=path
    )
    mark_connected_tls_upstream(
        flow, sni="custom.example.test", server_address=("8.8.8.8", 443), peername=("8.8.8.8", 443)
    )
    return flow


async def _authenticate(flow):
    continuation = mitm_addon.requestheaders(flow)
    if continuation is not None:
        await continuation
    await mitm_addon.request(flow)


async def _complete(flow, status=200):
    flow.response = http.Response.make(status)
    continuation = mitm_addon.response(flow)
    if continuation is not None:
        await continuation


async def test_static_network_and_application_caches_survive_elapsed_time_and_keep_recipient_scope(
    tmp_path, real_flow, mitm_ctx
):
    path = _write_registry(tmp_path, sandbox_info=_cached_sandbox(tmp_path, application_auth=True))
    endpoint = FakeAuthEndpoint()
    response = firewall_auth_success_response({}) | {"networkAdmission": {"kind": "direct"}}
    endpoint.queue_json_response(response)
    endpoint.queue_json_response(firewall_auth_success_response({"Authorization": "Bearer app"}))
    clock = SimpleNamespace(wall=time.time(), monotonic=1000.0)
    cache_clock = SimpleNamespace(time=lambda: clock.wall, monotonic=lambda: clock.monotonic)
    with (
        endpoint.run(),
        mitm_ctx(registry_path=str(path), api_url=endpoint.api_url),
        patch("firewall_auth_cache.time", cache_clock),
    ):
        for index, url in enumerate(["/api/items/one", "/api/items/two"]):
            if index:
                clock.wall += 3600
                clock.monotonic += 3600
            flow = _cached_flow(real_flow, url)
            await _authenticate(flow)
            assert flow.response is None
            assert flow.request.headers["Authorization"] == "Bearer app"
            assert flow.metadata[metadata_keys.AUTH_CACHE_HIT] is (index > 0)
            await _complete(flow)
        outside = _cached_flow(real_flow, "/outside/items")
        await _authenticate(outside)
        assert "Authorization" not in outside.request.headers
        await _complete(outside)
    assert [bool(request.json_body().get("networkAdmission")) for request in endpoint.requests] == [
        True,
        False,
    ]


async def test_network_cache_honors_explicit_expiry_and_fails_closed_on_refresh_failure(
    tmp_path, real_flow, mitm_ctx
):
    path = _write_registry(tmp_path, sandbox_info=_cached_sandbox(tmp_path))
    endpoint = FakeAuthEndpoint()
    started_at = time.time()
    endpoint.queue_json_response(_network_response() | {"expiresAt": started_at + 60})
    endpoint.queue_json_response(_network_response() | {"expiresAt": started_at + 120})
    endpoint.queue_json_response(
        {"error": {"code": "UNAVAILABLE", "message": "Unavailable"}}, status=503
    )
    clock = SimpleNamespace(wall=started_at, monotonic=1000.0)
    cache_clock = SimpleNamespace(time=lambda: clock.wall, monotonic=lambda: clock.monotonic)
    with (
        endpoint.run(),
        mitm_ctx(registry_path=str(path), api_url=endpoint.api_url),
        patch("firewall_auth_cache.time", cache_clock),
    ):
        for index in range(3):
            if index:
                clock.wall += 61
                clock.monotonic += 61
            flow = _cached_flow(real_flow)
            await _authenticate(flow)
            if index == 2:
                assert flow.response is not None
                assert flow.response.status_code >= 400
            else:
                assert flow.response is None
            await _complete(flow)
    assert endpoint.request_count == 3


async def test_concurrent_network_miss_survives_cancelled_leader_and_coalesces(
    tmp_path, real_flow, mitm_ctx
):
    path = _write_registry(tmp_path, sandbox_info=_cached_sandbox(tmp_path))
    endpoint = FakeAuthEndpoint()
    release = threading.Event()
    endpoint.queue_json_response(_network_response(), release_event=release)
    flows = [_cached_flow(real_flow) for _ in range(3)]
    with endpoint.run(), mitm_ctx(registry_path=str(path), api_url=endpoint.api_url):
        tasks = [asyncio.create_task(_authenticate(flow)) for flow in flows]
        try:
            assert await asyncio.to_thread(endpoint.wait_for_request_count, 1)
            tasks[0].cancel()
            with pytest.raises(asyncio.CancelledError):
                await tasks[0]
            release.set()
            await asyncio.gather(*tasks[1:])
            for flow in flows[1:]:
                assert flow.response is None
                await _complete(flow)
        finally:
            release.set()
            for task in tasks:
                if not task.done():
                    task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
    assert endpoint.request_count == 1


async def test_late_rejection_cannot_invalidate_a_replaced_network_cache_entry(
    tmp_path, real_flow, mitm_ctx
):
    path = _write_registry(tmp_path, sandbox_info=_cached_sandbox(tmp_path))
    endpoint = FakeAuthEndpoint()
    endpoint.queue_json_response(_network_response())
    endpoint.queue_json_response(_network_response())
    with endpoint.run(), mitm_ctx(registry_path=str(path), api_url=endpoint.api_url):
        old = _cached_flow(real_flow)
        await _authenticate(old)
        assert old.response is None
        rejected = _cached_flow(real_flow)
        await _authenticate(rejected)
        assert rejected.response is None
        await _complete(rejected, 401)
        current = _cached_flow(real_flow)
        await _authenticate(current)
        assert current.response is None
        await _complete(old, 401)
        later = _cached_flow(real_flow)
        await _authenticate(later)
        assert later.response is None
        await _complete(current)
        await _complete(later)
    assert endpoint.request_count == 2
