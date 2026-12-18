"""Platform API admission request hook integration tests."""

import json

import pytest
from mitmproxy import connection

import flow_metadata_keys as metadata_keys
import mitm_addon
import platform_api
import platform_api_url
import registry
import request_classification
import upstream_destination_binding
from tests.request_handler_helpers import (
    _sandbox_without_firewalls,
    _single_firewall_sandbox,
    _write_registry,
)
from tests.requestheaders_helpers import await_requestheaders_result
from tests.upstream_connection_helpers import (
    bind_flow_upstream,
    mark_connected_tls_upstream,
)


@pytest.mark.parametrize(
    ("host", "bearers", "expected"),
    [
        ("api.okou.ai", ["header.run.proxy"], ["header.run.signed"]),
        ("api.okou.ai", ["header.other.proxy"], ["header.other.proxy"]),
        ("api.okou.ai", ["other"], ["other"]),
        ("api.okou.ai", ["header.run.proxy", "other"], ["header.run.proxy", "other"]),
        ("sub.api.okou.ai", ["header.run.proxy"], ["header.run.proxy"]),
        ("example.com", ["header.run.proxy"], ["header.run.proxy"]),
    ],
)
async def test_platform_agent_authorization_is_run_and_origin_bound(
    tmp_path, real_flow, mitm_ctx, headers, host, bearers, expected
):
    registry_path = _write_registry(
        tmp_path,
        sandbox_info=_sandbox_without_firewalls(
            tmp_path, sandbox_fields={"okouToken": "vm0_sandbox_header.run.signed"}
        ),
    )
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host=host,
        path="/api/cli/whoami",
        request_headers=headers(
            ("Host", host),
            *(("Authorization", f"Bearer vm0_sandbox_{value}") for value in bearers),
        ),
    )
    with mitm_ctx(registry_path=str(registry_path), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.request.headers.get_all("Authorization") == [
        f"Bearer vm0_sandbox_{value}" for value in expected
    ]


async def test_matching_sni_and_host_blocks_connected_platform_api_edge_when_unbound(
    tmp_path, real_flow, mitm_ctx, headers
):
    registry_file = _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_sandbox_without_firewalls(
            tmp_path, sandbox_fields={"okouToken": "vm0_sandbox_header.run.signed"}
        ),
    )
    flow = real_flow(
        with_response=False,
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/webhooks/run/heartbeat",
        request_headers=headers(
            ("Host", "api.okou.ai"), ("Authorization", "Bearer vm0_sandbox_header.run.proxy")
        ),
    )
    flow.server_conn.state = connection.ConnectionState.OPEN

    with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 403
    body = json.loads(flow.response.content)
    assert body["error"] == "upstream_destination_unbound"
    assert body["reason"] == "api_allow"
    assert flow.request.headers["Authorization"] == "Bearer vm0_sandbox_header.run.proxy"
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "BLOCK"


async def test_matching_sni_and_host_allows_authenticated_connected_platform_api_edge(
    registry_file, real_flow, mitm_ctx, headers
):
    flow = real_flow(
        with_response=False,
        host="203.0.113.10",
        sni="api.okou.ai",
        method="POST",
        path="/api/webhooks/run/heartbeat",
        request_headers=headers(
            ("Authorization", "Bearer tok-xyz"),
            ("Host", "api.okou.ai"),
        ),
    )
    mark_connected_tls_upstream(
        flow,
        sni="api.okou.ai",
        server_address=("203.0.113.10", 443),
        peername=("203.0.113.10", 443),
    )

    with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.okou.ai"
    assert binding.kinds == frozenset(("api_allow",))
    assert binding.original_address == ("203.0.113.10", 443)


async def test_matching_sni_and_host_retargets_unconnected_platform_api_auto_allow(
    registry_file, real_flow, mitm_ctx, headers
):
    flow = real_flow(
        with_response=False,
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/runs/heartbeat",
        request_headers=headers(("Host", "api.okou.ai")),
    )

    with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.server_conn.address == ("api.okou.ai", 443)
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.host == "api.okou.ai"
    assert binding.kinds == frozenset(("api_allow",))
    assert binding.original_address == ("203.0.113.10", 443)


async def test_platform_api_auto_allow_injects_runner_preview_bypass(
    registry_file, real_flow, mitm_ctx, monkeypatch
):
    flow = real_flow(
        with_response=False,
        host="preview-api.vm6.ai",
        path="/api/chat-threads/thread-id/metadata",
    )
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with mitm_ctx(
        registry_path=str(registry_file),
        api_url="https://preview-api.vm6.ai",
    ):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.request.headers["x-vercel-protection-bypass"] == "preview-secret"


@pytest.mark.parametrize(
    "path",
    [
        pytest.param("/api/ordinary/../test/example", id="literal-dot-segment"),
        pytest.param(
            "/api/ordinary/%2e%2e/test/example",
            id="encoded-dot-segment",
        ),
        pytest.param("/api\\test\\example", id="backslash"),
        pytest.param("/api/ordinary/%zz/test/example", id="malformed-escape"),
    ],
)
async def test_platform_api_unsafe_paths_fail_closed_before_binding_or_bypass(
    registry_file, real_flow, mitm_ctx, monkeypatch, path
):
    flow = real_flow(
        with_response=False,
        host="preview-api.vm6.ai",
        path=path,
    )
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with mitm_ctx(
        registry_path=str(registry_file),
        api_url="https://preview-api.vm6.ai",
    ):
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 403
    assert json.loads(flow.response.content) == {
        "error": "unsafe_platform_path",
        "message": "Request blocked: unsafe platform API path",
    }
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "BLOCK"
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "unsafe_platform_path"
    assert "x-vercel-protection-bypass" not in flow.request.headers
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


async def test_platform_api_unsafe_browser_path_does_not_fall_through_to_browser_allow(
    registry_file, real_flow, mitm_ctx, headers, monkeypatch
):
    flow = real_flow(
        with_response=False,
        host="preview-api.vm6.ai",
        path="/api/ordinary/../test/example",
        request_headers=headers(
            ("Host", "preview-api.vm6.ai"),
            ("User-Agent", "Mozilla/5.0 Chrome/151.0.0.0 Safari/537.36"),
        ),
    )
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with mitm_ctx(
        registry_path=str(registry_file),
        api_url="https://preview-api.vm6.ai",
    ):
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "unsafe_platform_path"
    assert flow.metadata[metadata_keys.BROWSER_USER_AGENT] is True
    assert "x-vercel-protection-bypass" not in flow.request.headers
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


async def test_platform_api_safe_repeated_separator_path_remains_auto_allowed(
    registry_file, real_flow, mitm_ctx, monkeypatch
):
    flow = real_flow(
        with_response=False,
        host="preview-api.vm6.ai",
        path="/api//test/example",
    )
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with mitm_ctx(
        registry_path=str(registry_file),
        api_url="https://preview-api.vm6.ai",
    ):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert flow.request.headers["x-vercel-protection-bypass"] == "preview-secret"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.kinds == frozenset(("api_allow",))


async def test_non_api_request_does_not_receive_runner_preview_bypass(
    registry_file, real_flow, mitm_ctx, monkeypatch
):
    flow = real_flow(with_response=False, host="example.com", path="/resource")
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with mitm_ctx(
        registry_path=str(registry_file),
        api_url="https://preview-api.vm6.ai",
    ):
        await mitm_addon.request(flow)

    assert "x-vercel-protection-bypass" not in flow.request.headers


async def test_matching_sni_and_host_allows_bound_platform_api_auto_allow(
    registry_file, real_flow, mitm_ctx, headers
):
    flow = real_flow(
        with_response=False,
        host="203.0.113.10",
        sni="api.okou.ai",
        path="/api/runs/heartbeat",
        request_headers=headers(("Host", "api.okou.ai")),
    )
    bind_flow_upstream(flow, host="api.okou.ai", kinds=frozenset(("api_allow",)))

    with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"


@pytest.mark.parametrize(
    ("api_url", "host", "scheme", "port", "expected_api_allow"),
    [
        pytest.param(
            "https://api.okou.ai",
            "api.okou.ai",
            "https",
            443,
            True,
            id="https-default-port",
        ),
        pytest.param(
            "http://api.okou.ai",
            "api.okou.ai",
            "http",
            80,
            True,
            id="http-default-port",
        ),
        pytest.param(
            "https://api.okou.ai:8443",
            "api.okou.ai",
            "https",
            8443,
            True,
            id="explicit-non-default-port",
        ),
        pytest.param(
            "https://api.okou.ai",
            "preview.api.okou.ai",
            "https",
            443,
            True,
            id="subdomain",
        ),
        pytest.param(
            "https://api.okou.ai",
            "notapi.okou.ai",
            "https",
            443,
            False,
            id="adjacent-label",
        ),
        pytest.param(
            "https://api.okou.ai",
            "api.okou.ai.example.com",
            "https",
            443,
            False,
            id="superdomain",
        ),
        pytest.param(
            "https://api.okou.ai",
            "api.okou.ai",
            "https",
            8443,
            False,
            id="wrong-default-port",
        ),
        pytest.param(
            "https://api.okou.ai:8443",
            "api.okou.ai",
            "https",
            443,
            False,
            id="wrong-explicit-port",
        ),
        pytest.param(
            "https://api.okou.ai",
            "api.okou.ai",
            "http",
            443,
            False,
            id="https-configured-http-observed",
        ),
        pytest.param(
            "http://api.okou.ai:443",
            "api.okou.ai",
            "https",
            443,
            False,
            id="http-configured-https-observed",
        ),
    ],
)
async def test_platform_api_auto_allow_respects_authority_boundary(
    registry_file,
    real_flow,
    mitm_ctx,
    monkeypatch,
    api_url,
    host,
    scheme,
    port,
    expected_api_allow,
):
    flow = real_flow(
        with_response=False,
        host=host,
        scheme=scheme,
        port=port,
    )
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with (
        mitm_ctx(registry_path=str(registry_file), api_url=api_url),
    ):
        await mitm_addon.request(flow)

    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    bindings = upstream_destination_binding.binding_snapshot_for_tests()
    if expected_api_allow:
        binding = bindings[flow.server_conn.id]
        assert binding.host == host
        assert binding.port == port
        assert binding.kinds == frozenset(("api_allow",))
        assert flow.request.headers["x-vercel-protection-bypass"] == "preview-secret"
    else:
        assert bindings == {}
        assert "x-vercel-protection-bypass" not in flow.request.headers


async def test_malformed_platform_api_url_is_cached_as_non_match(
    registry_file,
    real_flow,
    mitm_ctx,
    monkeypatch,
    malformed_platform_api_url,
):
    parsed_api_urls: list[str] = []
    parse_api_url = platform_api_url.parse_platform_api_url

    def track_api_url_parse(
        api_url: str,
    ) -> platform_api_url.PlatformApiUrl:
        parsed_api_urls.append(api_url)
        return parse_api_url(api_url)

    monkeypatch.setattr(platform_api_url, "parse_platform_api_url", track_api_url_parse)
    flows = [
        real_flow(with_response=False, host="api.okou.ai"),
        real_flow(with_response=False, host="api.okou.ai"),
    ]
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with mitm_ctx(
        registry_path=str(registry_file),
        api_url=malformed_platform_api_url,
    ):
        for flow in flows:
            await mitm_addon.request(flow)

        assert parsed_api_urls == [malformed_platform_api_url]

        updated_api_url = "ftp://api.okou.ai"
        mitm_addon.ctx.options.okou_api_url = updated_api_url
        mitm_addon.configure({"okou_api_url"})
        updated_flow = real_flow(with_response=False, host="api.okou.ai")
        flows.append(updated_flow)
        await mitm_addon.request(updated_flow)

    for flow in flows:
        assert flow.response is None
        assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
        assert "x-vercel-protection-bypass" not in flow.request.headers
    assert parsed_api_urls == [malformed_platform_api_url, updated_api_url]
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


async def test_platform_api_wrong_port_uses_matching_firewall_deny_policy(
    tmp_path,
    real_flow,
    mitm_ctx,
):
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.5",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            firewall_name="alternate-api-port",
            api_entry={
                "base": "https://api.okou.ai:8443",
                "auth": {"headers": {}},
                "permissions": [{"name": "read", "rules": ["GET /restricted"]}],
            },
            network_policy={
                "allow": [],
                "deny": ["read"],
                "ask": [],
                "unknownPolicy": "allow",
            },
        ),
    )
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="api.okou.ai",
        port=8443,
        path="/restricted",
    )

    with mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 403
    body = json.loads(flow.response.content)
    assert body["reason"] == "permission_denied"
    assert body["permissions"] == ["read"]
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "DENY"
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


async def test_platform_api_wrong_scheme_uses_matching_firewall_deny_policy(
    tmp_path,
    real_flow,
    mitm_ctx,
):
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.5",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            firewall_name="plaintext-api-port",
            api_entry={
                "base": "http://api.okou.ai:443",
                "auth": {"headers": {}},
                "permissions": [{"name": "read", "rules": ["GET /restricted"]}],
            },
            network_policy={
                "allow": [],
                "deny": ["read"],
                "ask": [],
                "unknownPolicy": "allow",
            },
        ),
    )
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="api.okou.ai",
        scheme="http",
        port=443,
        path="/restricted",
    )

    with mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 403
    body = json.loads(flow.response.content)
    assert body["reason"] == "permission_denied"
    assert body["permissions"] == ["read"]
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "DENY"
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


async def test_platform_api_wrong_port_uses_normal_connector_auth(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
):
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.5",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            firewall_name="alternate-api-port",
            api_entry={
                "base": "https://api.okou.ai:8443",
                "auth": {
                    "headers": {
                        "Authorization": "Bearer ${{ secrets.API_TOKEN }}",
                    }
                },
                "permissions": [{"name": "read", "rules": ["GET /restricted"]}],
            },
            network_policy={
                "allow": ["read"],
                "deny": [],
                "ask": [],
                "unknownPolicy": "deny",
            },
        ),
    )
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host="api.okou.ai",
        port=8443,
        path="/restricted",
        request_headers=headers(("Host", "api.okou.ai:8443")),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers(headers={"Authorization": "Bearer resolved-api-token"}) as auth_fetch,
    ):
        await await_requestheaders_result(mitm_addon.requestheaders(flow))
        binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
        assert binding.host == "api.okou.ai"
        assert binding.port == 8443
        assert binding.kinds == frozenset(("connector_auth",))

        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.okou.ai:8443"
    assert flow.request.headers["Authorization"] == "Bearer resolved-api-token"


async def test_registry_unavailable_blocks_platform_api_auto_allow(
    registry_file, real_flow, mitm_ctx
):
    registry.load_registry(str(registry_file))
    registry_file.write_text("{ broken registry")
    flow = real_flow(with_response=False, host="api.okou.ai")

    with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 503
    assert json.loads(flow.response.content) == {
        "error": "registry_unavailable",
        "message": "Proxy registry is unavailable",
        "reason": "parse_failed",
    }
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "BLOCK"
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "registry_unavailable"
    assert metadata_keys.SANDBOX_RUN_ID not in flow.metadata


async def test_unknown_cached_classification_does_not_bypass_registry_gate(
    tmp_path,
    real_flow,
    mitm_ctx,
):
    reg_path = tmp_path / "proxy-registry.json"
    reg_path.write_text("{ broken registry")
    flow = real_flow(with_response=False, host="api.okou.ai")
    flow.metadata[request_classification.REQUEST_CLASSIFICATION_METADATA_KEY] = object()

    with mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 503
    assert json.loads(flow.response.content)["error"] == "registry_unavailable"
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "BLOCK"
    assert request_classification.REQUEST_CLASSIFICATION_METADATA_KEY not in flow.metadata


@pytest.mark.parametrize(
    "path",
    [
        pytest.param("/api/test/oauth-provider/echo", id="pathname"),
        pytest.param(
            "/api/test/oauth-provider/echo?visible=1#fragment",
            id="query-and-fragment",
        ),
    ],
)
async def test_platform_api_test_paths_skip_auto_allow(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    monkeypatch,
    path,
):
    """`/api/test/*` routes exist to exercise the firewall pipeline itself.

    If they entered the platform API auto-allow fast path, the test-oauth E2E test
    would never get proxy-injected Authorization headers and the pipeline it's
    supposed to exercise would be silently bypassed. The carve-out instead lets the
    registered firewall match these paths and run `handle_firewall_request`.
    """
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            run_id="run-test-oauth",
            sandbox_marker="tok-test",
            firewall_name="test-oauth",
            api_entry={
                "base": "https://api.okou.ai/api/test/oauth-provider",
                "auth": {
                    "headers": {
                        "Authorization": "Bearer ${{ secrets.TEST_OAUTH_TOKEN }}",
                    }
                },
                "permissions": [{"name": "echo", "rules": ["GET /echo"]}],
            },
            network_policy=None,
        ),
    )

    flow = real_flow(
        with_response=False,
        host="api.okou.ai",
        path=path,
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("x-okou-test-endpoint-bypass", "preview-secret"),
        ),
    )
    monkeypatch.setenv("VERCEL_AUTOMATION_BYPASS_SECRET", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers(
            headers={"Authorization": "Bearer resolved-test-token"}
        ) as auth_fetch,
    ):
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert flow.request.headers["Authorization"] == "Bearer resolved-test-token"
    assert (
        flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.okou.ai/api/test/oauth-provider"
    )
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.kinds == frozenset(("connector_auth",))


_PLATFORM_MCP_CUSTOM_CONNECTOR_ID = "550e8400-e29b-41d4-a716-446655440000"


def _write_platform_mcp_registry(
    tmp_path,
    *,
    api_origin="https://api.okou.ai",
):
    return _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            run_id="run-platform-mcp",
            sandbox_marker="tok-platform-mcp",
            firewall_name="platform-mcp",
            custom_connector_id=_PLATFORM_MCP_CUSTOM_CONNECTOR_ID,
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


async def test_platform_mcp_matching_intent_injects_oauth_through_request_lifecycle(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
):
    reg_path = _write_platform_mcp_registry(tmp_path)
    request_body = b'{"jsonrpc":"2.0","method":"initialize","id":1}'
    flow = real_flow(
        with_response=False,
        host="api.okou.ai",
        method="POST",
        path="/mcp?session=one",
        request_body=request_body,
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("Content-Length", str(len(request_body))),
            ("Content-Type", "application/json"),
            ("X-Okou-Connector-Intent", _PLATFORM_MCP_CUSTOM_CONNECTOR_ID),
        ),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers(
            headers={"Authorization": "Bearer resolved-platform-mcp-token"}
        ) as auth_fetch,
    ):
        assert mitm_addon.requestheaders(flow) is None
        assert "X-Okou-Connector-Intent" not in flow.request.headers
        auth_fetch.assert_not_called()

        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert flow.metadata[metadata_keys.FIREWALL_NAME] == "platform-mcp"
    assert flow.metadata[metadata_keys.FIREWALL_BASE] == "https://api.okou.ai/mcp"
    assert flow.request.headers["Authorization"] == "Bearer resolved-platform-mcp-token"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.kinds == frozenset(("connector_auth",))


async def test_platform_mcp_connector_auth_injects_runner_preview_bypass(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    monkeypatch,
):
    api_origin = "https://preview-api.vm6.ai"
    reg_path = _write_platform_mcp_registry(tmp_path, api_origin=api_origin)
    flow = real_flow(
        with_response=False,
        host="preview-api.vm6.ai",
        method="POST",
        path="/mcp",
        request_headers=headers(
            ("Host", "preview-api.vm6.ai"),
            ("X-Okou-Connector-Intent", _PLATFORM_MCP_CUSTOM_CONNECTOR_ID),
        ),
    )
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with (
        mitm_ctx(registry_path=str(reg_path), api_url=api_origin),
        fake_firewall_headers(
            headers={"Authorization": "Bearer resolved-platform-mcp-token"}
        ) as auth_fetch,
    ):
        await await_requestheaders_result(mitm_addon.requestheaders(flow))
        assert flow.request.headers["x-vercel-protection-bypass"] == "preview-secret"
        await mitm_addon.request(flow)

    auth_fetch.assert_awaited_once()
    assert flow.response is None
    assert flow.request.headers["Authorization"] == "Bearer resolved-platform-mcp-token"
    assert flow.request.headers["x-vercel-protection-bypass"] == "preview-secret"
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.kinds == frozenset(("connector_auth",))


@pytest.mark.parametrize(
    "intent_headers",
    [
        pytest.param((), id="missing"),
        pytest.param(
            (
                ("X-Okou-Connector-Intent", _PLATFORM_MCP_CUSTOM_CONNECTOR_ID),
                ("X-Okou-Connector-Intent", "other"),
            ),
            id="malformed-duplicate",
        ),
    ],
)
async def test_platform_mcp_without_usable_intent_preserves_api_allow(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    intent_headers,
):
    reg_path = _write_platform_mcp_registry(tmp_path)
    flow = real_flow(
        with_response=False,
        host="api.okou.ai",
        method="POST",
        path="/mcp",
        request_headers=headers(("Host", "api.okou.ai"), *intent_headers),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        assert mitm_addon.requestheaders(flow) is None
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert "X-Okou-Connector-Intent" not in flow.request.headers
    assert "Authorization" not in flow.request.headers
    assert metadata_keys.FIREWALL_BASE not in flow.metadata
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.kinds == frozenset(("api_allow",))


@pytest.mark.parametrize("intent_state", ["wrong", "removed"])
async def test_platform_mcp_unselected_intent_cannot_obtain_connector_credentials(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    intent_state,
):
    if intent_state == "removed":
        reg_path = _write_registry(
            tmp_path,
            client_ip="10.200.0.1",
            sandbox_info=_sandbox_without_firewalls(
                tmp_path,
                run_id="run-platform-mcp-removed",
                sandbox_marker="tok-platform-mcp-removed",
                sandbox_fields={
                    "connectorRoutingVariables": {
                        f"custom:{_PLATFORM_MCP_CUSTOM_CONNECTOR_ID}": {}
                    },
                    "omittedCustomConnectorIds": [_PLATFORM_MCP_CUSTOM_CONNECTOR_ID],
                },
            ),
        )
        intent = _PLATFORM_MCP_CUSTOM_CONNECTOR_ID
    else:
        reg_path = _write_platform_mcp_registry(tmp_path)
        intent = "00000000-0000-4000-8000-000000000000"

    flow = real_flow(
        with_response=False,
        host="api.okou.ai",
        method="POST",
        path="/mcp",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("X-Okou-Connector-Intent", intent),
        ),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        assert mitm_addon.requestheaders(flow) is None
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert "X-Okou-Connector-Intent" not in flow.request.headers
    assert "Authorization" not in flow.request.headers
    assert metadata_keys.FIREWALL_BASE not in flow.metadata
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.kinds == frozenset(("api_allow",))


@pytest.mark.parametrize("intent_state", ["selected", "wrong"])
async def test_platform_mcp_denial_applies_only_to_selected_exact_owner(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    intent_state,
):
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            run_id="run-denied-platform-mcp",
            sandbox_marker="tok-denied-platform-mcp",
            firewall_name="denied-platform-mcp",
            custom_connector_id=_PLATFORM_MCP_CUSTOM_CONNECTOR_ID,
            api_entry={
                "base": "https://api.okou.ai/mcp",
                "auth": {
                    "headers": {
                        "Authorization": "Bearer ${{ secrets.PLATFORM_MCP_TOKEN }}",
                    }
                },
                "permissions": [{"name": "mcp", "rules": ["ANY /"]}],
            },
            network_policy={
                "allow": [],
                "deny": ["mcp"],
                "ask": [],
                "unknownPolicy": "deny",
            },
        ),
    )
    flow = real_flow(
        with_response=False,
        host="api.okou.ai",
        method="POST",
        path="/mcp",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            (
                "X-Okou-Connector-Intent",
                _PLATFORM_MCP_CUSTOM_CONNECTOR_ID if intent_state == "selected" else "wrong",
            ),
        ),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        assert mitm_addon.requestheaders(flow) is None
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert "Authorization" not in flow.request.headers
    if intent_state == "selected":
        assert flow.response is not None
        assert flow.response.status_code == 403
        assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "DENY"
        assert upstream_destination_binding.binding_snapshot_for_tests() == {}
    else:
        assert flow.response is None
        assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
        assert metadata_keys.FIREWALL_BASE not in flow.metadata
        binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
        assert binding.kinds == frozenset(("api_allow",))


async def test_platform_mcp_rejects_broad_platform_firewall_base(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
):
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            run_id="run-broad-platform-connector",
            sandbox_marker="tok-broad-platform-connector",
            firewall_name="broad-platform-connector",
            custom_connector_id=_PLATFORM_MCP_CUSTOM_CONNECTOR_ID,
            api_entry={
                "base": "https://api.okou.ai",
                "auth": {
                    "headers": {
                        "Authorization": "Bearer ${{ secrets.BROAD_PLATFORM_TOKEN }}",
                    }
                },
                "permissions": [],
            },
            network_policy=None,
        ),
    )
    flow = real_flow(
        with_response=False,
        host="api.okou.ai",
        method="POST",
        path="/mcp",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("X-Okou-Connector-Intent", _PLATFORM_MCP_CUSTOM_CONNECTOR_ID),
        ),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        assert mitm_addon.requestheaders(flow) is None
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert "Authorization" not in flow.request.headers
    assert metadata_keys.FIREWALL_BASE not in flow.metadata
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.kinds == frozenset(("api_allow",))


@pytest.mark.parametrize(
    "path",
    [
        pytest.param("/api", id="denylisted-api-root"),
        pytest.param("/api/runs", id="denylisted-api-descendant"),
        pytest.param("/mcp/", id="denylisted-mcp-trailing-slash"),
        pytest.param("/mcp/tools", id="denylisted-mcp-descendant"),
        pytest.param("/other", id="unlisted-platform-path"),
    ],
)
@pytest.mark.parametrize(
    "hook_lifecycle",
    [
        pytest.param("request-only", id="request-only"),
        pytest.param("requestheaders-to-request", id="requestheaders-to-request"),
    ],
)
async def test_non_allowlisted_platform_paths_auto_allow_before_firewall_auth(
    tmp_path,
    real_flow,
    mitm_ctx,
    fake_firewall_headers,
    headers,
    path,
    hook_lifecycle,
):
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_single_firewall_sandbox(
            tmp_path,
            run_id="run-excluded-platform-path",
            sandbox_marker="tok-excluded-platform-path",
            firewall_name="excluded-platform-path",
            custom_connector_id=_PLATFORM_MCP_CUSTOM_CONNECTOR_ID,
            api_entry={
                "base": f"https://api.okou.ai{path}",
                "auth": {
                    "headers": {
                        "Authorization": "Bearer ${{ secrets.EXCLUDED_PLATFORM_PATH_TOKEN }}",
                    }
                },
                "permissions": [{"name": "exact-resource", "rules": ["ANY /"]}],
            },
            network_policy=None,
        ),
    )
    flow = real_flow(
        with_response=False,
        host="api.okou.ai",
        path=path,
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("X-Okou-Connector-Intent", _PLATFORM_MCP_CUSTOM_CONNECTOR_ID),
        ),
    )

    with (
        mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"),
        fake_firewall_headers() as auth_fetch,
    ):
        if hook_lifecycle == "requestheaders-to-request":
            assert mitm_addon.requestheaders(flow) is None
            auth_fetch.assert_not_called()
        else:
            assert hook_lifecycle == "request-only"
        await mitm_addon.request(flow)

    auth_fetch.assert_not_called()
    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert "X-Okou-Connector-Intent" not in flow.request.headers
    assert "Authorization" not in flow.request.headers
    assert metadata_keys.FIREWALL_BASE not in flow.metadata
    binding = upstream_destination_binding.binding_snapshot_for_tests()[flow.server_conn.id]
    assert binding.kinds == frozenset(("api_allow",))


@pytest.mark.parametrize(
    "server_state",
    ["disconnected", "half-closed-with-binding", "errored"],
)
async def test_platform_api_reconnect_selects_request_host_without_mutating_dead_server(
    tmp_path,
    real_flow,
    mitm_ctx,
    headers,
    monkeypatch,
    server_state: str,
):
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_sandbox_without_firewalls(
            tmp_path,
            sandbox_fields={"okouToken": "vm0_sandbox_header.run.signed"},
        ),
    )
    body = b'{"status":"alive"}'
    flow = real_flow(
        with_response=False,
        host="104.21.16.1",
        sni="api.okou.ai",
        method="POST",
        path="/api/webhooks/run/heartbeat",
        request_body=body,
        request_headers=headers(
            ("Host", "API.OKOU.AI.:443"),
            ("Authorization", "Bearer vm0_sandbox_header.run.proxy"),
            ("Content-Length", str(len(body))),
        ),
    )
    dead_server = flow.server_conn
    dead_server.timestamp_start = 1.0
    dead_server.peername = ("104.21.16.1", 443)
    if server_state == "disconnected":
        dead_server.timestamp_end = 2.0
    elif server_state == "half-closed-with-binding":
        dead_server.state = connection.ConnectionState.CAN_WRITE
        upstream_destination_binding.record_normalized_server_binding(
            dead_server,
            client=flow.client_conn,
            destination=upstream_destination_binding.normalize_upstream_destination(
                host="api.okou.ai",
                port=443,
            ),
            kinds=frozenset(("api_allow",)),
            original_address=("104.21.16.1", 443),
        )
    else:
        dead_server.error = "synthetic stale upstream failure"
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with mitm_ctx(registry_path=str(reg_path), api_url="https://api.okou.ai"):
        assert mitm_addon.requestheaders(flow) is None
        assert dead_server.address == ("104.21.16.1", 443)
        assert flow.request.host == "104.21.16.1"

        await mitm_addon.request(flow)

    assert flow.response is None
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
    assert flow.request.host == "api.okou.ai"
    assert flow.request.headers["Host"] == "API.OKOU.AI.:443"
    assert flow.request.headers["x-vercel-protection-bypass"] == "preview-secret"
    assert flow.request.headers["Authorization"] == "Bearer vm0_sandbox_header.run.signed"
    assert flow.server_conn is dead_server
    assert dead_server.address == ("104.21.16.1", 443)
    assert dead_server.error == (
        "synthetic stale upstream failure" if server_state == "errored" else None
    )
    assert upstream_destination_binding.binding_snapshot_for_tests() == {}


@pytest.mark.parametrize(
    "failure_case",
    ["ssl-insecure", "connected-server-error", "already-streamed", "http-scheme"],
)
async def test_platform_api_disconnected_reconnect_fails_closed(
    tmp_path,
    real_flow,
    mitm_ctx,
    headers,
    monkeypatch,
    failure_case: str,
):
    reg_path = _write_registry(
        tmp_path,
        client_ip="10.200.0.1",
        sandbox_info=_sandbox_without_firewalls(
            tmp_path,
            sandbox_fields={"okouToken": "vm0_sandbox_header.run.signed"},
        ),
    )
    is_http = failure_case == "http-scheme"
    flow = real_flow(
        with_response=False,
        host="104.21.16.1",
        scheme="http" if is_http else "https",
        port=80 if is_http else 443,
        sni=None if is_http else "api.okou.ai",
        method="POST",
        path="/api/webhooks/run/heartbeat",
        request_headers=headers(
            ("Host", "api.okou.ai"),
            ("Authorization", "Bearer vm0_sandbox_header.run.proxy"),
        ),
    )
    if is_http:
        flow.request.host = "api.okou.ai"
        flow.server_conn.address = ("api.okou.ai", 80)
    if failure_case == "connected-server-error":
        mark_connected_tls_upstream(
            flow,
            sni="api.okou.ai",
            server_address=("104.21.16.1", 443),
            peername=("104.21.16.1", 443),
        )
        upstream_destination_binding.record_normalized_server_binding(
            flow.server_conn,
            client=flow.client_conn,
            destination=upstream_destination_binding.normalize_upstream_destination(
                host="api.okou.ai",
                port=443,
            ),
            kinds=frozenset(("api_allow",)),
            original_address=("104.21.16.1", 443),
        )
        flow.server_conn.error = "synthetic live transport failure"
    else:
        flow.server_conn.timestamp_start = 1.0
        flow.server_conn.timestamp_end = 2.0
        flow.server_conn.peername = ("104.21.16.1", 80 if is_http else 443)
        if failure_case == "already-streamed":
            flow.request.stream = True
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")

    with mitm_ctx(
        registry_path=str(reg_path),
        api_url="http://api.okou.ai" if is_http else "https://api.okou.ai",
        ssl_insecure=(failure_case == "ssl-insecure"),
    ):
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "upstream_destination_unbound"
    assert "x-vercel-protection-bypass" not in flow.request.headers
    assert flow.request.headers["Authorization"] == "Bearer vm0_sandbox_header.run.proxy"
    if not is_http:
        assert flow.request.host == "104.21.16.1"
        assert flow.server_conn.address == ("104.21.16.1", 443)
