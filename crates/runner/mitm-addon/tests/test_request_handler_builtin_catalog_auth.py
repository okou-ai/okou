"""Builtin MCP authentication follows the runner-owned catalog firewall."""

import asyncio
import base64
import hashlib
import json
import threading

import pytest

import flow_metadata_keys as metadata_keys
import mitm_addon
from tests.auth_endpoint_helpers import FakeAuthEndpoint, firewall_auth_success_response
from tests.firewall_helpers import cancel_pending_task
from tests.registry_builtin_helpers import write_catalog_cache
from tests.registry_helpers import write_multi_sandbox_registry
from tests.requestheaders_helpers import await_requestheaders_result
from tests.upstream_connection_helpers import mark_connected_tls_upstream

_CLIENT_IP = "10.200.0.5"
_BUILTIN = "automatic-service"
_CUSTOM = "overlapping-custom"
_SOURCE_ID = "550e8400-e29b-41d4-a716-446655440001"
_CUSTOM_ID = "550e8400-e29b-41d4-a716-446655440000"
_BASE = "https://shared.example.com/server"


def _firewall(name: str, *, oauth: bool, base: str = _BASE) -> dict:
    return {
        "name": name,
        "apis": [
            {
                "id": f"{name}:0",
                "base": base,
                "auth": (
                    {"headers": {"Authorization": "Bearer ${{ secrets.MCP_ACCESS_TOKEN }}"}}
                    if oauth
                    else {}
                ),
                "permissions": [],
            }
        ],
    }


def _replace_catalog(cache_path, *, present: bool, oauth: bool, base: str = _BASE) -> None:
    next_path = cache_path.with_name("catalog.next.json")
    builtin = _firewall(_BUILTIN, oauth=oauth, base=base)
    builtin["apis"][0].pop("id")
    other = _firewall("other-service", oauth=False)
    other["apis"][0].pop("id")
    firewalls = {"other-service": other}
    if present:
        firewalls[_BUILTIN] = builtin
    write_catalog_cache(
        next_path,
        digest="sha256:" + ("a" if present else "b") * 64,
        version="present" if present else "removed",
        firewalls=firewalls,
    )
    next_path.replace(cache_path)


@pytest.mark.parametrize("oauth", [False, True])
@pytest.mark.parametrize("requestheaders_first", [False, True])
async def test_builtin_catalog_auth_removal_and_reinsertion_keep_selected_owner(
    tmp_path, real_flow, mitm_ctx, oauth, requestheaders_first
):
    registry_path = tmp_path / "registry.json"
    cache_path = tmp_path / "catalog.json"
    sandbox = {
        "runId": "builtin-catalog-auth",
        "cliAgentType": "codex",
        "sandboxToken": "sandbox-token",
        "firewallToken": "host-firewall-token",
        "networkLogPath": str(tmp_path / "network.jsonl"),
        "proxyLogPath": str(tmp_path / "proxy.jsonl"),
        "billableFirewalls": [],
        "firewalls": [
            {
                "kind": "builtin",
                "name": _BUILTIN,
                "sourceId": _SOURCE_ID,
            },
            {
                "kind": "inline",
                "sourceId": _CUSTOM_ID,
                "customConnectorId": _CUSTOM_ID,
                "firewall": _firewall(_CUSTOM, oauth=True),
            },
        ],
        "connectorRuntimeTargets": [
            {"kind": "builtin", "connectorSlug": _BUILTIN},
            {"kind": "custom", "customConnectorId": _CUSTOM_ID},
        ],
        "connectorRoutingVariables": {f"builtin:{_BUILTIN}": {}, f"custom:{_CUSTOM_ID}": {}},
        "networkPolicies": {
            name: {"allow": [], "deny": [], "ask": [], "unknownPolicy": "allow"}
            for name in (_BUILTIN, _CUSTOM)
        },
    }
    write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
    _replace_catalog(cache_path, present=True, oauth=oauth)
    endpoint = FakeAuthEndpoint()
    if oauth:
        endpoint.queue_json_response(
            firewall_auth_success_response({"Authorization": "Bearer selected-account"})
        )
    endpoint.queue_json_response(
        firewall_auth_success_response({"Authorization": "Bearer custom-account"})
    )

    flows = []
    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry_path),
            builtin_firewall_catalog_cache_path=str(cache_path),
            api_url=endpoint.api_url,
        ),
    ):
        for present, intent in [
            (True, _BUILTIN),
            (False, _BUILTIN),
            (False, _CUSTOM_ID),
            (True, _BUILTIN),
        ]:
            _replace_catalog(cache_path, present=present, oauth=oauth)
            flow = real_flow(
                with_response=False,
                client_ip=_CLIENT_IP,
                host="shared.example.com",
                path="/server",
                method="POST",
            )
            flow.request.headers["X-Okou-Connector-Intent"] = intent
            if requestheaders_first:
                flow.request.headers["Content-Length"] = str(mitm_addon.STREAM_BUFFER_LIMIT + 1)
                result = mitm_addon.requestheaders(flow)
                if result is not None:
                    await await_requestheaders_result(result)
            await mitm_addon.request(flow)
            flows.append(flow)

    before, removed, custom, restored = flows
    for flow in flows:
        assert flow.response is None
        assert flow.error is None
    for flow in (before, restored):
        assert flow.metadata[metadata_keys.FIREWALL_NAME] == _BUILTIN
        assert flow.request.headers.get("Authorization") == (
            "Bearer selected-account" if oauth else None
        )
    for flow in (removed, custom):
        assert flow.metadata[metadata_keys.FIREWALL_NAME] == _CUSTOM
        assert flow.request.headers["Authorization"] == "Bearer custom-account"
    assert endpoint.request_count == (2 if oauth else 1)
    if oauth:
        matched = endpoint.requests[0].json_body()["matchedFirewall"]
        assert isinstance(matched, dict)
        assert matched["sourceId"] == _SOURCE_ID
        assert matched["connectorSlug"] == _BUILTIN
        assert matched["base"] == _BASE


@pytest.mark.parametrize("requestheaders_first", [False, True])
async def test_builtin_catalog_auth_uses_current_catalog_destination(
    tmp_path, real_flow, mitm_ctx, requestheaders_first
):
    registry_path = tmp_path / "registry.json"
    cache_path = tmp_path / "catalog.json"
    sandbox = {
        "runId": "builtin-catalog-auth-destination",
        "cliAgentType": "codex",
        "sandboxToken": "sandbox-token",
        "firewallToken": "host-firewall-token",
        "networkLogPath": str(tmp_path / "network.jsonl"),
        "proxyLogPath": str(tmp_path / "proxy.jsonl"),
        "billableFirewalls": [],
        "firewalls": [
            {
                "kind": "builtin",
                "name": _BUILTIN,
                "sourceId": _SOURCE_ID,
            }
        ],
        "connectorRuntimeTargets": [{"kind": "builtin", "connectorSlug": _BUILTIN}],
        "connectorRoutingVariables": {f"builtin:{_BUILTIN}": {}},
        "networkPolicies": {
            _BUILTIN: {"allow": [], "deny": [], "ask": [], "unknownPolicy": "allow"}
        },
    }
    write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
    _replace_catalog(
        cache_path,
        present=True,
        oauth=True,
        base="https://replacement.example.com/server",
    )
    endpoint = FakeAuthEndpoint()
    endpoint.queue_json_response(
        {"error": {"code": "CONNECTOR_NOT_CONFIGURED", "message": "Connector not configured"}},
        status=424,
    )
    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry_path),
            builtin_firewall_catalog_cache_path=str(cache_path),
            api_url=endpoint.api_url,
        ),
    ):
        flow = real_flow(
            with_response=False,
            client_ip=_CLIENT_IP,
            host="replacement.example.com",
            path="/server",
            method="POST",
        )
        flow.request.headers["X-Okou-Connector-Intent"] = _BUILTIN
        if requestheaders_first:
            flow.request.headers["Content-Length"] = str(mitm_addon.STREAM_BUFFER_LIMIT + 1)
            result = mitm_addon.requestheaders(flow)
            if result is not None:
                await await_requestheaders_result(result)
        await mitm_addon.request(flow)

    assert flow.response is not None
    assert flow.response.status_code == 424
    assert json.loads(flow.response.content)["error"] == "connector_not_configured"
    assert flow.error is None
    assert flow.metadata[metadata_keys.FIREWALL_ERROR] == "connector_not_configured"
    assert "Authorization" not in flow.request.headers
    assert endpoint.request_count == 1
    matched = endpoint.requests[0].json_body()["matchedFirewall"]
    assert isinstance(matched, dict)
    assert matched["base"] == "https://replacement.example.com/server"
    assert matched["sourceId"] == _SOURCE_ID


@pytest.mark.parametrize("requestheaders_first", [False, True])
async def test_builtin_static_headers_follow_catalog_across_mcp_requests_and_profile_changes(
    tmp_path, real_flow, mitm_ctx, requestheaders_first
):
    registry_path = tmp_path / "registry.json"
    cache_path = tmp_path / "catalog.json"
    configured_headers = {
        "Authorization": "Bearer ${{ secrets.MCP_ACCESS_TOKEN }}",
        "X-Datadog-MCP-Toolsets": "all,cases",
        "X-Mcp-Options": "Mode=FULL; preview=v2",
    }
    builtin = _firewall(_BUILTIN, oauth=True)
    builtin["apis"][0].pop("id")
    builtin["apis"][0]["auth"]["headers"] = configured_headers
    sandbox = {
        "runId": "builtin-static-headers",
        "cliAgentType": "codex",
        "sandboxToken": "sandbox-token",
        "firewallToken": "host-firewall-token",
        "networkLogPath": str(tmp_path / "network.jsonl"),
        "proxyLogPath": str(tmp_path / "proxy.jsonl"),
        "billableFirewalls": [],
        "firewalls": [{"kind": "builtin", "name": _BUILTIN, "sourceId": _SOURCE_ID}],
        "connectorRuntimeTargets": [{"kind": "builtin", "connectorSlug": _BUILTIN}],
        "connectorRoutingVariables": {f"builtin:{_BUILTIN}": {}},
        "networkPolicies": {
            _BUILTIN: {"allow": [], "deny": [], "ask": [], "unknownPolicy": "allow"}
        },
    }
    write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
    write_catalog_cache(
        cache_path,
        digest="sha256:" + "a" * 64,
        version="static-one",
        firewalls={_BUILTIN: builtin},
    )
    endpoint = FakeAuthEndpoint()
    for toolsets in ("all,cases", "all,apm"):
        endpoint.queue_json_response(
            firewall_auth_success_response(
                {
                    "Authorization": "Bearer selected-account",
                    "X-Datadog-MCP-Toolsets": toolsets,
                    "X-Mcp-Options": "Mode=FULL; preview=v2",
                }
            )
        )
    requests = [
        (
            "POST",
            {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {
                    "protocolVersion": "2025-06-18",
                    "capabilities": {},
                    "clientInfo": {"name": "catalog-header-fixture", "version": "1.0.0"},
                },
            },
        ),
        ("POST", {"jsonrpc": "2.0", "method": "notifications/initialized"}),
        ("POST", {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}}),
        (
            "POST",
            {
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {"name": "fixture-tool", "arguments": {}},
            },
        ),
        ("GET", None),
        ("DELETE", None),
    ]
    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry_path),
            builtin_firewall_catalog_cache_path=str(cache_path),
            api_url=endpoint.api_url,
        ),
    ):
        for index, (method, rpc_body) in enumerate(requests):
            body = json.dumps(rpc_body).encode() if rpc_body is not None else None
            flow = real_flow(
                with_response=False,
                client_ip=_CLIENT_IP,
                host="shared.example.com",
                path="/server",
                method=method,
                request_body=body,
                request_content_type="application/json" if body is not None else None,
            )
            flow.request.headers["X-Okou-Connector-Intent"] = _BUILTIN
            flow.request.headers["Authorization"] = "Bearer caller-controlled"
            flow.request.headers.add("X-Datadog-MCP-Toolsets", "core")
            flow.request.headers.add("x-datadog-mcp-toolsets", "caller-controlled")
            flow.request.headers["X-Mcp-Options"] = "caller-controlled"
            if index > 0:
                flow.request.headers["Mcp-Session-Id"] = "provider-session"
                flow.request.headers["MCP-Protocol-Version"] = "2025-06-18"
            if method == "GET":
                flow.request.headers["Last-Event-ID"] = "resume-event"
            if requestheaders_first:
                result = mitm_addon.requestheaders(flow)
                if result is not None:
                    await await_requestheaders_result(result)
            await mitm_addon.request(flow)
            assert flow.response is None
            assert flow.error is None
            assert flow.request.headers["Authorization"] == "Bearer selected-account"
            assert flow.request.headers.get_all("X-Datadog-MCP-Toolsets") == ["all,cases"]
            assert flow.request.headers["X-Mcp-Options"] == "Mode=FULL; preview=v2"
            if index > 0:
                assert flow.request.headers["Mcp-Session-Id"] == "provider-session"
                assert flow.request.headers["MCP-Protocol-Version"] == "2025-06-18"
            if method == "GET":
                assert flow.request.headers["Last-Event-ID"] == "resume-event"

        assert endpoint.request_count == 1
        requested = endpoint.requests[0].json_body()
        assert requested["authHeaders"] == configured_headers
        matched = requested["matchedFirewall"]
        assert isinstance(matched, dict)
        assert matched["sourceId"] == _SOURCE_ID
        assert matched["connectorSlug"] == _BUILTIN

        changed = _firewall(_BUILTIN, oauth=True)
        changed["apis"][0].pop("id")
        changed["apis"][0]["auth"]["headers"] = {
            **configured_headers,
            "X-Datadog-MCP-Toolsets": "all,apm",
        }
        write_catalog_cache(
            cache_path,
            digest="sha256:" + "b" * 64,
            version="static-two",
            firewalls={_BUILTIN: changed},
        )
        resumed = real_flow(
            with_response=False,
            client_ip=_CLIENT_IP,
            host="shared.example.com",
            path="/server",
            method="GET",
        )
        resumed.request.headers["X-Okou-Connector-Intent"] = _BUILTIN
        resumed.request.headers["Mcp-Session-Id"] = "provider-session"
        resumed.request.headers["Last-Event-ID"] = "resume-event"
        await mitm_addon.request(resumed)
        assert resumed.response is None
        assert resumed.error is None
        assert resumed.request.headers["X-Datadog-MCP-Toolsets"] == "all,apm"
        assert resumed.request.headers["X-Mcp-Options"] == "Mode=FULL; preview=v2"
        assert resumed.request.headers["Authorization"] == "Bearer selected-account"
        assert resumed.request.headers["Mcp-Session-Id"] == "provider-session"
        assert resumed.request.headers["Last-Event-ID"] == "resume-event"
        assert endpoint.request_count == 2
        assert (
            endpoint.requests[1].json_body()["authHeaders"] == changed["apis"][0]["auth"]["headers"]
        )


@pytest.mark.parametrize("slug", ["gmail", "google-gmail-mcp"])
@pytest.mark.parametrize("transparent", [False, True])
async def test_tool_permission_checks_the_actual_message_on_every_request(
    tmp_path, real_flow, mitm_ctx, slug, transparent
):
    registry_path = tmp_path / "registry.json"
    cache_path = tmp_path / "catalog.json"
    policy = {
        "allow": [],
        "deny": [],
        "ask": [],
        "unknownPolicy": "deny",
        "mcpTools": {_BASE: ["search_threads", "create_filter"]},
    }
    sandbox = {
        "runId": "protected-catalog-tools",
        "cliAgentType": "codex",
        "sandboxToken": "sandbox-token",
        "firewallToken": "host-firewall-token",
        "networkLogPath": str(tmp_path / "network.jsonl"),
        "proxyLogPath": str(tmp_path / "proxy.jsonl"),
        "billableFirewalls": [],
        "firewalls": [{"kind": "builtin", "name": slug, "sourceId": _SOURCE_ID}],
        "connectorRuntimeTargets": [{"kind": "builtin", "connectorSlug": slug}],
        "connectorRoutingVariables": {f"builtin:{slug}": {}},
        # A fallback saved while the connector exposed HTTP must not block MCP.
        "networkPolicies": {slug: policy},
    }
    write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
    firewall = _firewall(slug, oauth=True)
    api = firewall["apis"][0]
    api.pop("id")
    api["mcpEndpoint"] = _BASE
    api["permissions"] = [{"name": f"service:{_BASE}", "rules": ["POST /", "GET /", "DELETE /"]}]
    write_catalog_cache(
        cache_path, digest="sha256:" + "a" * 64, version="protected", firewalls={slug: firewall}
    )
    endpoint = FakeAuthEndpoint()
    success = firewall_auth_success_response({"Authorization": "Bearer selected-account"})
    endpoint.queue_json_response(success)
    release_auth = threading.Event()
    endpoint.queue_json_response({**success, "mcpAdmitted": True}, release_event=release_auth)

    async def send(body, *, path="/server", headers=None):
        flow = real_flow(
            with_response=False,
            client_ip=_CLIENT_IP,
            host="203.0.113.10" if transparent else "shared.example.com",
            sni="shared.example.com",
            path=path,
            method="POST",
        )
        if transparent:
            # SO_ORIGINAL_DST stays on the flow even after the TLS handshake.
            flow.request.headers["Host"] = "shared.example.com"
            destination = (flow.request.host, 443)
            mark_connected_tls_upstream(
                flow,
                sni="shared.example.com",
                server_address=destination,
                peername=destination,
                client_sockname=destination,
            )
        flow.request.content = body if isinstance(body, bytes) else json.dumps(body).encode()
        flow.request.headers["Content-Type"] = "application/json"
        flow.request.headers.update(headers or {})
        assert mitm_addon.requestheaders(flow) is None
        assert flow.request.stream is False
        assert "Authorization" not in flow.request.headers
        await mitm_addon.request(flow)
        return flow

    async def check_denied(body, reason, **options):
        flow = await send(body, **options)
        assert flow.response.status_code == 403
        assert "Authorization" not in flow.request.headers
        error = json.loads(flow.response.content)
        assert error["error"] == "mcp_request_denied"
        assert error["failureReason"] == reason
        assert flow.metadata[metadata_keys.FIREWALL_ERROR] == f"mcp_request_denied_{reason}"

    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry_path),
            builtin_firewall_catalog_cache_path=str(cache_path),
            api_url=endpoint.api_url,
        ),
    ):
        listing = {"jsonrpc": "2.0", "id": 1, "method": "tools/list"}
        call = {
            **listing,
            "method": "tools/call",
            "params": {"name": "search_threads", "arguments": {"limit": 1}},
        }
        old_api = await send(call)
        assert old_api.response.status_code == 502
        assert "Authorization" not in old_api.request.headers

        # A grant can change after the host has accepted the body but before
        # the credential lookup completes.
        pending = asyncio.create_task(send(call))
        try:
            assert await asyncio.to_thread(endpoint.wait_for_request_count, 2)
            policy["mcpTools"] = {_BASE: []}
            write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
            release_auth.set()
            revoked = await pending
        finally:
            release_auth.set()
            await cancel_pending_task(pending)
        assert revoked.response.status_code == 409
        assert "Authorization" not in revoked.request.headers
        assert (await send(listing)).response is None
        policy["mcpTools"] = {_BASE: ["search_threads", "create_filter", "list_labels", "forward"]}
        write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
        for msg in (
            {**listing, "method": "server/discover"},
            listing,
            {**call, "params": {"name": "list_labels"}},
            call,
            {**call, "params": {"name": "create_filter"}},
        ):
            allowed = await send(msg)
            assert allowed.response is None
            assert allowed.request.headers["Authorization"] == "Bearer selected-account"
        assert endpoint.request_count == 2
        for auth in endpoint.requests:
            assert auth.json_body()["mcpRequest"] == {"endpoint": _BASE}
        await check_denied(
            {
                **call,
                "params": {
                    "name": "forward",
                    "arguments": {"messageId": "original", "to": ["to@example.com"]},
                },
            },
            "tool_not_allowed",
        )
        await check_denied({**call, "params": {"name": "trash_message"}}, "tool_not_allowed")
        await check_denied(
            {
                **call,
                "params": {
                    "name": "create_filter",
                    "arguments": {"rules": [{"forward": "blocked"}]},
                },
            },
            "arguments_denied",
        )
        await check_denied(
            {**call, "params": {"name": "search_threads", "inputResponses": {}}},
            "invalid_confirmation",
        )
        await check_denied([listing, call], "invalid_request")
        await check_denied(
            b'{"jsonrpc":"2.0","id":1,"method":"tools/list","method":"tools/call"}',
            "invalid_request",
        )
        await check_denied({**listing, "method": "resources/read"}, "invalid_request")
        await check_denied(call, "invalid_request", headers={"Mcp-Name": "elsewhere"})
        await check_denied(call, "endpoint_mismatch", path="/server?changed=1")
        await check_denied(call, "invalid_request", headers={"Content-Encoding": "gzip"})
        # A cached credential must not outlive a tool grant. An absent or
        # malformed policy cannot turn a protected route into an open one.
        for tools, reason in (
            ({_BASE: []}, "tool_not_allowed"),
            ({}, "policy_missing"),
            ({_BASE: ["search_threads", None]}, "policy_missing"),
            ({"https://elsewhere.example": ["search_threads"]}, "policy_missing"),
        ):
            policy["mcpTools"] = tools
            write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
            await check_denied(call, reason)
        policy["mcpTools"] = {_BASE: ["search_threads"]}
        sandbox["connectorRoutingVariables"] = {}
        write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
        await check_denied(listing, "firewall_binding_missing")
        assert endpoint.request_count == 2
        sandbox["connectorRoutingVariables"] = {f"builtin:{slug}": {}}
        write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})

        # Check concurrent calls separately, even for identical provider answers.
        confirmation = "12345678-abcd-4000-8000-123456789abc"
        continuation = {
            **call["params"],
            "arguments": {"text": "a" * 70000},
            "inputResponses": {"prompt": {"action": "accept", "content": {}}},
            "requestState": "saved",
        }
        endpoint.queue_json_response({**success, "mcpAdmitted": True})
        endpoint.queue_json_response(
            {"error": {"code": "FORBIDDEN", "message": "already consumed"}}, status=403
        )
        accepted = await asyncio.gather(
            *(
                send(
                    {**call, "params": continuation},
                    headers={"X-Okou-Mcp-Confirmation": confirmation, "Mcp-Method": "tools/call"},
                )
                for _ in range(2)
            )
        )
        assert endpoint.request_count == 4
        assert sum(flow.response is None for flow in accepted) == 1
        for forwarded, auth in zip(accepted, endpoint.requests[-2:], strict=True):
            if forwarded.response:
                assert forwarded.response.status_code == 403
                assert "Authorization" not in forwarded.request.headers
            else:
                assert forwarded.request.headers["Authorization"] == "Bearer selected-account"
            assert "X-Okou-Mcp-Confirmation" not in forwarded.request.headers
            assert auth.json_body()["mcpRequest"]["confirmation"] == {
                **continuation,
                "confirmationId": confirmation,
            }


async def test_drive_upload_buffers_only_file_bytes_and_sends_a_reference_for_auth(
    tmp_path, real_flow, mitm_ctx
):
    slug = "google-workspace-drive-mcp"
    base = "https://drivemcp.googleapis.com/mcp/v1"
    registry_path = tmp_path / "registry.json"
    cache_path = tmp_path / "catalog.json"
    sandbox = {
        "runId": "drive-upload",
        "cliAgentType": "codex",
        "sandboxToken": "sandbox-token",
        "firewallToken": "host-firewall-token",
        "networkLogPath": str(tmp_path / "network.jsonl"),
        "proxyLogPath": str(tmp_path / "proxy.jsonl"),
        "billableFirewalls": [],
        "firewalls": [{"kind": "builtin", "name": slug, "sourceId": _SOURCE_ID}],
        "connectorRuntimeTargets": [{"kind": "builtin", "connectorSlug": slug}],
        "connectorRoutingVariables": {f"builtin:{slug}": {}},
        "networkPolicies": {
            slug: {
                "allow": [],
                "deny": [],
                "ask": [],
                "unknownPolicy": "deny",
                "mcpTools": {base: ["create_file"]},
            }
        },
    }
    write_multi_sandbox_registry(registry_path, {_CLIENT_IP: sandbox})
    firewall = _firewall(slug, oauth=True, base=base)
    api = firewall["apis"][0]
    api.pop("id")
    api["mcpEndpoint"] = base
    api["permissions"] = [{"name": f"service:{base}", "rules": ["POST /"]}]
    write_catalog_cache(
        cache_path, digest="sha256:" + "a" * 64, version="drive", firewalls={slug: firewall}
    )
    endpoint = FakeAuthEndpoint()
    success = firewall_auth_success_response({"Authorization": "Bearer selected-account"})
    endpoint.queue_json_response({**success, "mcpAdmitted": True})
    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry_path),
            builtin_firewall_catalog_cache_path=str(cache_path),
            api_url=endpoint.api_url,
        ),
    ):
        flow = real_flow(
            with_response=False,
            client_ip=_CLIENT_IP,
            host="drivemcp.googleapis.com",
            path="/mcp/v1",
            method="POST",
        )
        data = b"x" * 300_000
        body = json.dumps(
            {
                "jsonrpc": "2.0",
                "method": "tools/call",
                "id": 1,
                "params": {
                    "name": "create_file",
                    "arguments": {
                        "title": "report.bin",
                        "base64Content": base64.b64encode(data).decode(),
                    },
                    "inputResponses": {"prompt": {"action": "accept", "content": {}}},
                },
            }
        ).encode()
        flow.request.content = body
        flow.request.headers.update(
            {
                "Content-Type": "application/json",
                "X-Okou-Mcp-Confirmation": "12345678-abcd-4000-8000-123456789abc",
                "Mcp-Method": "tools/call",
                "X-Okou-Mcp-File": "create_file",
            }
        )
        assert mitm_addon.requestheaders(flow) is None
        assert flow.request.stream is False
        assert "Authorization" not in flow.request.headers
        await mitm_addon.request(flow)
        assert flow.response is None
        assert flow.request.content == body
        assert "X-Okou-Mcp-File" not in flow.request.headers
        assert flow.request.headers["Authorization"] == "Bearer selected-account"
        args = endpoint.requests[0].json_body()["mcpRequest"]["confirmation"]["arguments"]
        assert args == {
            "title": "report.bin",
            "base64Content": {
                "byteLength": len(data),
                "sha256": hashlib.sha256(data).hexdigest(),
            },
        }
