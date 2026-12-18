"""Connector admission request hook integration tests."""

import asyncio
import ipaddress
import json
from typing import cast
from unittest.mock import AsyncMock

import pytest
from mitmproxy import connection

import auth
import flow_metadata_keys as metadata_keys
import mitm_addon
import platform_api
import upstream_destination_binding
from body_limits import STREAM_BUFFER_LIMIT
from tests.firewall_auth_helpers import firewall_auth_response
from tests.firewall_helpers import cancel_pending_task
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.request_handler_helpers import (
    _single_firewall_sandbox,
    _write_github_firewall_registry,
    _write_registry,
)
from tests.requestheaders_helpers import await_requestheaders_result
from tests.upstream_connection_helpers import (
    bind_flow_upstream,
    mark_connected_tls_upstream,
    seed_server_binding,
    track_normalized_binding_ip_parses,
)


def _write_test_oauth_registry(tmp_path):
    return _write_registry(
        tmp_path,
        client_ip="10.200.0.5",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            firewall_name="test-oauth",
            api_entry={
                "base": "https://api.okou.ai/api/test/oauth-provider",
                "auth": {"headers": {"Authorization": "Bearer x"}},
                "permissions": [{"name": "echo", "rules": ["GET /echo"]}],
            },
            network_policy={
                "allow": ["echo"],
                "deny": [],
                "ask": [],
                "unknownPolicy": "deny",
            },
        ),
    )


async def test_matching_sni_and_host_blocks_firewall_auth_when_upstream_is_unbound(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    body = json.loads(flow.response.content)
    assert body["error"] == "upstream_destination_unbound"
    assert body["reason"] == "connector_auth"
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "BLOCK"
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers

    with mitm_ctx():
        mitm_addon.response(flow)

    [entry] = read_jsonl_entries_after_flush(tmp_path / "net.jsonl")
    assert entry["action"] == "BLOCK"
    assert entry["firewall_error"] == "upstream_destination_unbound"
    assert entry["upstream_binding_reason"] == "connector_auth"
    assert entry["upstream_binding_trusted_host"] == "api.github.com"
    assert entry["upstream_binding_request_host"] == "203.0.113.10"
    assert entry["upstream_binding_request_port"] == 443
    assert entry["upstream_binding_server_connected"] is True
    assert entry["upstream_binding_server_address"] == "203.0.113.10:443"
    assert entry["upstream_binding_direct_binding_present"] is False
    assert entry["upstream_binding_client_binding_count"] == 0


async def test_matching_sni_and_host_retargets_unconnected_firewall_auth(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    monkeypatch,
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers(),
    ):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.server_conn.address == ("api.github.com", 443)
    assert flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.github.com"
    assert flow.request.headers["Authorization"] == "Bearer x"
    assert "x-vercel-protection-bypass" not in flow.request.headers
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.github.com"
    assert binding.kinds == frozenset(("connector_auth",))
    assert binding.original_address == ("203.0.113.10", 443)


async def test_same_host_and_port_on_other_api_scheme_uses_normal_connector_auth(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers
):
    reg_path = _write_github_firewall_registry(
        tmp_path,
        base="https://api.okou.ai:443",
    )
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="api.okou.ai",
        path="/repos",
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="http://api.okou.ai:443"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.okou.ai:443"
    assert flow.request.headers["Authorization"] == "Bearer x"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.okou.ai"
    assert binding.port == 443
    assert binding.kinds == frozenset(("connector_auth",))


async def test_matching_sni_and_host_records_binding_when_unconnected_address_already_matches(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="api.github.com",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers(),
    ):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.server_conn.address == ("api.github.com", 443)
    assert flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.github.com"
    assert flow.request.headers["Authorization"] == "Bearer x"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.github.com"
    assert binding.kinds == frozenset(("connector_auth",))
    assert binding.original_address == ("api.github.com", 443)


async def test_matching_sni_and_host_blocks_connected_firewall_auth_without_verified_tls(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="140.82.112.5",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN
    flow.server_conn.peername = ("140.82.112.5", 443)

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers


@pytest.mark.parametrize(
    "has_certificate_evidence",
    [
        pytest.param(True, id="certificate-present"),
        pytest.param(False, id="certificate-missing"),
    ],
)
async def test_matching_sni_and_host_requires_upstream_certificate_evidence(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    has_certificate_evidence: bool,
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="140.82.112.5",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.github.com",
        server_address=("140.82.112.5", 443),
        peername=("140.82.112.5", 443),
    )
    if not has_certificate_evidence:
        flow.server_conn.certificate_list = ()

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    bindings = upstream_destination_binding.binding_snapshot_for_tests()
    if has_certificate_evidence:
        auth_fetch.assert_awaited_once()
        assert flow.response is None
        assert flow.request.headers["Authorization"] == "Bearer x"
        binding = bindings[flow.server_conn.id]
        assert binding.host == "api.github.com"
        assert binding.original_address == ("140.82.112.5", 443)
    else:
        auth_fetch.assert_not_called()
        assert flow.response is not None
        assert flow.response.status_code == 403
        assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
        assert "Authorization" not in flow.request.headers
        assert flow.server_conn.id not in bindings


async def test_matching_sni_and_host_blocks_connected_firewall_auth_when_upstream_sni_differs(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="140.82.112.5",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN
    flow.server_conn.peername = ("140.82.112.5", 443)
    flow.server_conn.sni = "attacker.example.com"
    flow.server_conn.timestamp_tls_setup = 1.0
    flow.server_conn.certificate_list = (object(),)
    flow.server_conn.error = None

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers


async def test_matching_sni_and_host_blocks_connected_firewall_auth_when_upstream_tls_failed(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="140.82.112.5",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN
    flow.server_conn.peername = ("140.82.112.5", 443)
    flow.server_conn.sni = "api.github.com"
    flow.server_conn.timestamp_tls_setup = 1.0
    flow.server_conn.certificate_list = (object(),)
    flow.server_conn.error = "certificate verify failed"

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers


async def test_matching_sni_and_host_allows_connected_firewall_auth_with_early_binding(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="140.82.112.5",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN
    flow.server_conn.peername = ("140.82.112.5", 443)
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.github.com",
        port=443,
        kinds=frozenset(("connector_auth",)),
        original_address=("140.82.112.5", 443),
    )
    binding_ip_parses = track_normalized_binding_ip_parses(monkeypatch)

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.server_conn.address == ("140.82.112.5", 443)
    assert flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.github.com"
    assert flow.request.headers["Authorization"] == "Bearer x"
    # Admission rechecks the actual endpoint after the credential wait.
    assert binding_ip_parses == [("140.82.112.5",), ("140.82.112.5",)]


async def test_matching_sni_and_host_allows_connected_firewall_auth_after_retargeting(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.github.com",
        server_address=("api.github.com", 443),
        peername=("140.82.112.5", 443),
    )
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.github.com",
        port=443,
        kinds=frozenset(("connector_auth",)),
        original_address=("203.0.113.10", 443),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.server_conn.address == ("api.github.com", 443)
    assert flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.github.com"
    assert flow.request.headers["Authorization"] == "Bearer x"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.original_address == ("140.82.112.5", 443)


async def test_matching_sni_and_host_allows_connected_firewall_auth_with_verified_tls_no_peername(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.github.com",
        server_address=("api.github.com", 443),
        peername=None,
        client_sockname=("140.82.112.5", 443),
    )
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.github.com",
        port=443,
        kinds=frozenset(("connector_auth",)),
        original_address=("203.0.113.10", 443),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.request.headers["Authorization"] == "Bearer x"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.original_address == ("140.82.112.5", 443)


async def test_matching_sni_and_host_blocks_connected_firewall_auth_without_endpoint_proof(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    flow.server_conn.address = ("api.github.com", 443)
    flow.server_conn.state = connection.ConnectionState.OPEN
    flow.server_conn.peername = None
    flow.client_conn.sockname = ("127.0.0.1", 8080)
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.github.com",
        port=443,
        kinds=frozenset(("connector_auth",)),
        original_address=("203.0.113.10", 443),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers


@pytest.mark.parametrize(
    "client_sockname",
    [
        pytest.param(cast(tuple[str, int], ("203.0.113.10",)), id="short-tuple"),
        pytest.param(
            cast(
                tuple[str, int],
                (int(ipaddress.IPv4Address("203.0.113.10")), 443),
            ),
            id="integer-host",
        ),
        pytest.param(("127.0.0.1", 443), id="loopback"),
        pytest.param((str(ipaddress.IPv4Address(0)), 443), id="unspecified-ipv4"),
        pytest.param(("::", 443), id="unspecified-ipv6"),
    ],
)
async def test_matching_sni_and_host_blocks_non_authoritative_connected_endpoint(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    client_sockname: tuple[str, int],
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.github.com",
        server_address=("api.github.com", 443),
        peername=None,
        client_sockname=client_sockname,
    )
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.github.com",
        port=443,
        kinds=frozenset(("connector_auth",)),
        original_address=("203.0.113.10", 443),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers


async def test_matching_sni_and_host_allows_equivalent_ipv6_binding_peer(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.github.com",
        server_address=("api.github.com", 443),
        peername=None,
    )
    flow.server_conn.peername = cast(
        tuple[str, int],
        ("2001:4860:4860:0:0:0:0:8888", 443, 0, 0),
    )
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.github.com",
        port=443,
        kinds=frozenset(("connector_auth",)),
        original_address=("2001:4860:4860::8888", 443),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.request.headers["Authorization"] == "Bearer x"


async def test_matching_sni_and_host_blocks_connected_firewall_auth_with_stale_binding_peer(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.99",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN
    flow.server_conn.peername = ("203.0.113.99", 443)
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.github.com",
        port=443,
        kinds=frozenset(("connector_auth",)),
        original_address=("140.82.112.5", 443),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers


async def test_matching_sni_and_host_allows_bound_firewall_auth(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.github.com",
        path="/repos",
        request_headers=headers(("Host", "api.github.com")),
    )
    bind_flow_upstream(flow)

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers(),
    ):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.github.com"
    assert flow.metadata[metadata_keys.FIREWALL_NAME] == "github"
    assert flow.metadata[metadata_keys.FIREWALL_PERMISSION] == "full-access"
    assert flow.request.headers["Authorization"] == "Bearer x"
    assert flow.metadata[metadata_keys.ORIGINAL_URL] == "https://api.github.com/repos"
    assert flow.metadata[metadata_keys.NETWORK_LOG_TARGET] == {
        "url": "https://api.github.com/repos",
        "host": "api.github.com",
        "port": 443,
    }


async def test_matching_sni_and_host_allows_test_connector_on_authenticated_api_edge(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "preview-secret"),
        ),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.okou.ai",
        server_address=("203.0.113.10", 443),
        peername=("203.0.113.10", 443),
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(
            registry_path=str(reg_path),
            api_url="https://api.okou.ai",
            ssl_insecure=False,
        ),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.request.headers["Authorization"] == "Bearer x"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.okou.ai"
    assert binding.kinds == frozenset(("connector_auth",))
    assert binding.original_address == ("203.0.113.10", 443)


async def test_matching_sni_and_host_blocks_test_connector_with_insecure_upstream_tls(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "preview-secret"),
        ),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.okou.ai",
        server_address=("203.0.113.10", 443),
        peername=("203.0.113.10", 443),
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(
            registry_path=str(reg_path),
            api_url="https://api.okou.ai",
            ssl_insecure=True,
        ),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.server_conn.id not in upstream_destination_binding.binding_snapshot_for_tests()
    assert flow.response is not None
    assert flow.response.status_code == 403
    body = json.loads(flow.response.content)
    assert body["error"] == "upstream_destination_unbound"
    assert body["reason"] == "connector_auth"
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "BLOCK"
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers


async def test_test_connector_extends_existing_api_allow_binding(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "preview-secret"),
        ),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN
    flow.server_conn.peername = ("203.0.113.10", 443)
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.okou.ai",
        port=443,
        kinds=frozenset(("api_allow",)),
        original_address=("203.0.113.10", 443),
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.request.headers["Authorization"] == "Bearer x"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.okou.ai"
    assert binding.kinds == frozenset(("api_allow", "connector_auth"))
    assert binding.original_address == ("203.0.113.10", 443)


async def test_test_connector_without_bypass_does_not_extend_existing_api_allow_binding(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "wrong-secret"),
        ),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.okou.ai",
        port=443,
        kinds=frozenset(("api_allow",)),
        original_address=("203.0.113.10", 443),
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.okou.ai"
    assert binding.kinds == frozenset(("api_allow",))


async def test_test_connector_unconnected_without_bypass_blocks_before_binding(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "wrong-secret"),
        ),
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


async def test_test_connector_without_bypass_does_not_reuse_connector_auth_binding(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "wrong-secret"),
        ),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN
    flow.server_conn.peername = ("203.0.113.10", 443)
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.okou.ai",
        port=443,
        kinds=frozenset(("api_allow", "connector_auth")),
        original_address=("203.0.113.10", 443),
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.okou.ai"
    assert binding.kinds == frozenset(("api_allow", "connector_auth"))
    assert binding.original_address == ("203.0.113.10", 443)


async def test_test_connector_rejects_stale_unconnected_api_allow_binding(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.99",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "preview-secret"),
        ),
    )
    flow.server_conn.address = ("203.0.113.99", 443)
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host="api.okou.ai",
        port=443,
        kinds=frozenset(("api_allow",)),
        original_address=("203.0.113.10", 443),
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.okou.ai"
    assert binding.kinds == frozenset(("api_allow",))
    assert binding.original_address == ("203.0.113.10", 443)


@pytest.mark.parametrize(
    ("binding_host", "binding_port"),
    [
        pytest.param("api.github.com", 443, id="host-mismatch"),
        pytest.param("api.okou.ai", 8443, id="port-mismatch"),
    ],
)
async def test_test_connector_rejects_mismatched_existing_binding_after_verified_tls(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    monkeypatch,
    binding_host: str,
    binding_port: int,
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "preview-secret"),
        ),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.okou.ai",
        server_address=("api.okou.ai", 443),
        peername=("203.0.113.10", 443),
    )
    seed_server_binding(
        flow.server_conn,
        client=flow.client_conn,
        host=binding_host,
        port=binding_port,
        kinds=frozenset(("api_allow",)),
        original_address=("203.0.113.10", 443),
    )
    original_binding = upstream_destination_binding.binding_snapshot_for_tests()[
        flow.server_conn.id
    ]
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding == original_binding


async def test_matching_sni_and_host_blocks_test_connector_api_edge_without_bypass(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, monkeypatch
):
    reg_path = _write_test_oauth_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/test/oauth-provider/echo",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "wrong-secret"),
        ),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.okou.ai",
        server_address=("203.0.113.10", 443),
        peername=None,
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "Authorization" not in flow.request.headers


@pytest.mark.parametrize("phase", ["buffered", "headers"])
@pytest.mark.parametrize("server_state", ["disconnected", "errored"])
async def test_connector_auth_on_previously_disconnected_server_selects_request_host(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    phase: str,
    server_state: str,
):
    reg_path = _write_github_firewall_registry(
        tmp_path,
        sandbox_fields={"captureNetworkBodies": True},
    )
    content_length = str(STREAM_BUFFER_LIMIT + 1) if phase == "headers" else "4"
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="104.18.32.47",
        sni="api.github.com",
        method="POST",
        path="/repos/okou-ai/okou",
        request_body=b"body" if phase == "buffered" else b"",
        request_headers=headers(
            ("Host", "API.GITHUB.COM.:443"),
            ("Content-Length", content_length),
        ),
    )
    dead_server = flow.server_conn
    dead_server.timestamp_start = 1.0
    dead_server.peername = ("104.18.32.47", 443)
    if server_state == "disconnected":
        dead_server.timestamp_end = 2.0
    else:
        dead_server.error = "synthetic stale upstream failure"

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers(headers={"Authorization": "Bearer resolved"}) as auth_fetch,
    ):
        if phase == "buffered":
            assert mitm_addon.requestheaders(flow) is None
            assert dead_server.address == ("104.18.32.47", 443)
            assert flow.request.host == "104.18.32.47"
            assert "Authorization" not in flow.request.headers
            await mitm_addon.request(flow)
        else:
            await await_requestheaders_result(mitm_addon.requestheaders(flow))
            assert callable(flow.request.stream)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.request.host == "api.github.com"
    assert flow.request.headers["Host"] == "API.GITHUB.COM.:443"
    assert flow.request.headers["Authorization"] == "Bearer resolved"
    assert flow.server_conn is dead_server
    assert dead_server.address == ("104.18.32.47", 443)
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


async def test_platform_mcp_connector_auth_on_disconnected_server_selects_request_host(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    monkeypatch,
):
    connector_id = "550e8400-e29b-41d4-a716-446655440000"
    api_origin = "https://preview-api.vm6.ai"
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            run_id="run-platform-mcp",
            sandbox_marker="tok-platform-mcp",
            firewall_name="platform-mcp",
            custom_connector_id=connector_id,
            api_entry={
                "base": f"{api_origin}/mcp",
                "auth": {
                    "headers": {
                        "Authorization": "Bearer ${{ secrets.PLATFORM_MCP_TOKEN }}",
                    }
                },
                "permissions": [{"name": "mcp", "rules": ["ANY /"]}],
            },
            network_policy=None,
        ),
    )
    body = b'{"jsonrpc":"2.0","method":"initialize","id":1}'
    flow = real_flow(
        with_response=False,
        host="104.21.16.1",
        sni="preview-api.vm6.ai",
        method="POST",
        path="/mcp",
        request_body=body,
        request_headers=headers(
            ("Host", "preview-api.vm6.ai"),
            ("Content-Length", str(len(body))),
            ("X-Okou-Connector-Intent", connector_id),
        ),
    )
    dead_server = flow.server_conn
    dead_server.timestamp_start = 1.0
    dead_server.timestamp_end = 2.0
    dead_server.peername = ("104.21.16.1", 443)
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url=api_origin),
        fake_firewall_headers(headers={"Authorization": "Bearer mcp-token"}) as auth_fetch,
    ):
        assert mitm_addon.requestheaders(flow) is None
        assert "x-vercel-protection-bypass" not in flow.request.headers
        assert dead_server.address == ("104.21.16.1", 443)

        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.request.host == "preview-api.vm6.ai"
    assert flow.request.headers["Host"] == "preview-api.vm6.ai"
    assert flow.request.headers["x-vercel-protection-bypass"] == "preview-secret"
    assert flow.request.headers["Authorization"] == "Bearer mcp-token"
    assert dead_server.address == ("104.21.16.1", 443)
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


@pytest.mark.parametrize(
    "disconnected_state",
    [
        pytest.param(connection.ConnectionState.CLOSED, id="closed"),
        pytest.param(connection.ConnectionState.CAN_WRITE, id="half-closed"),
    ],
)
async def test_connector_auth_revalidation_forgets_binding_on_pending_hostname_disconnect(
    tmp_path,
    real_flow,
    mitm_ctx,
    headers,
    monkeypatch,
    disconnected_state: connection.ConnectionState,
):
    reg_path = _write_github_firewall_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="api.github.com",
        sni="api.github.com",
        method="POST",
        path="/repos/okou-ai/okou",
        request_body=b"body",
        request_headers=headers(
            ("Host", "API.GITHUB.COM.:443"),
            ("Content-Length", "4"),
        ),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.github.com",
        server_address=("api.github.com", 443),
        peername=("104.18.32.47", 443),
    )
    auth_entered = asyncio.Event()
    release_auth = asyncio.Event()

    async def resolve_auth(*_args, **_kwargs):
        auth_entered.set()
        await release_auth.wait()
        return firewall_auth_response(headers={"Authorization": "Bearer resolved"})

    auth_fetch = AsyncMock(side_effect=resolve_auth)
    monkeypatch.setattr(auth, "get_firewall_headers", auth_fetch)

    with mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"):
        task = asyncio.create_task(mitm_addon.request(flow))
        try:
            await asyncio.wait_for(auth_entered.wait(), timeout=1)
            assert flow.server_conn.id in upstream_destination_binding.binding_snapshot_for_tests()
            flow.server_conn.state = disconnected_state
            flow.server_conn.timestamp_end = 2.0
            release_auth.set()
            await task
        finally:
            release_auth.set()
            await cancel_pending_task(task)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.request.host == "api.github.com"
    assert flow.request.headers["Host"] == "API.GITHUB.COM.:443"
    assert flow.request.headers["Authorization"] == "Bearer resolved"
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}
