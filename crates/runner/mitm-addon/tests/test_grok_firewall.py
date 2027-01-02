"""Grok CLI requests through the host auth boundary on a reused sandbox."""

import json
import time

from mitmproxy import http

import mitm_addon
from tests.auth_endpoint_helpers import FakeAuthEndpoint, firewall_auth_success_response
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.registry_builtin_helpers import write_registry_with_cache
from tests.registry_helpers import builtin_sandbox, write_multi_sandbox_registry

_HOST = "cli-chat-proxy.grok.com"
_NAME = "model-provider:grok"
_IP = "10.200.0.1"
_MARKER = "Bearer OkouModelProviderGrokAccessToken"
_TEMPLATE = "Bearer ${{ secrets.GROK_ACCESS_TOKEN }}"


def _sandbox(tmp_path, run_id):
    return {
        _IP: {
            **builtin_sandbox(run_id, _NAME),
            "cliAgentType": "grok",
            "sandboxToken": f"sandbox-{run_id}",
            "firewallToken": f"host-{run_id}",
            "networkLogPath": str(tmp_path / "network.jsonl"),
            "proxyLogPath": str(tmp_path / "proxy.jsonl"),
            "networkPolicies": {
                _NAME: {"allow": ["grok:api"], "deny": [], "ask": [], "unknownPolicy": "deny"}
            },
        }
    }


async def test_first_request_after_reuse_and_refresh_are_bound_to_the_current_run(
    tmp_path, real_flow, headers, mitm_ctx
):
    api = {
        "base": f"https://{_HOST}",
        "auth": {"headers": {"Authorization": _TEMPLATE}},
        "permissions": [{"name": "grok:api", "rules": ["GET /v1/user", "POST /v1/responses"]}],
    }
    registry, catalog = write_registry_with_cache(
        tmp_path, _sandbox(tmp_path, "a"), {_NAME: {"name": _NAME, "apis": [api]}}
    )
    endpoint = FakeAuthEndpoint()
    tokens = ["grant-first", "grant-renewed", "grant-second"]
    for token in tokens:
        endpoint.queue_json_response(
            firewall_auth_success_response(
                {"Authorization": f"Bearer {token}"},
                expires_at=int(time.time()) + 3600,
                resolved_secrets=["GROK_ACCESS_TOKEN"],
            )
        )

    async def request(method, path):
        flow = real_flow(
            client_ip=_IP,
            host=_HOST,
            method=method,
            path=path,
            with_response=False,
            request_headers=headers(("Host", _HOST), ("Authorization", _MARKER)),
        )
        await mitm_addon.request(flow)
        return flow

    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry),
            builtin_firewall_catalog_cache_path=str(catalog),
            api_url=endpoint.api_url,
        ),
    ):
        denied = await request("POST", "/v1/user")
        assert denied.response.status_code == 403
        assert endpoint.request_count == 0

        for index, (method, path, status) in enumerate(
            [
                ("POST", "/v1/responses", 401),
                ("GET", "/v1/user?include=coding_data_team", 200),
                ("GET", "/v1/user?include=coding_data_team", 200),
            ]
        ):
            if index == 2:
                write_multi_sandbox_registry(registry, _sandbox(tmp_path, "b"))
            flow = await request(method, path)
            assert flow.response is None
            assert flow.request.headers["Authorization"] == f"Bearer {tokens[index]}"
            flow.response = http.Response.make(status, b"{}")
            mitm_addon.responseheaders(flow)
            mitm_addon.response(flow)
            assert flow.response.status_code == status

    assert [r.headers["authorization"] for r in endpoint.requests] == [
        "Bearer host-a",
        "Bearer host-a",
        "Bearer host-b",
    ]
    assert [r.json_body().get("forceRefresh", False) for r in endpoint.requests] == [
        False,
        True,
        False,
    ]
    assert all(
        r.json_body()["authHeaders"] == {"Authorization": _TEMPLATE} for r in endpoint.requests
    )
    for name in ("network.jsonl", "proxy.jsonl"):
        log = json.dumps(read_jsonl_entries_after_flush(tmp_path / name))
        assert not any(token in log for token in tokens)
