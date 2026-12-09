"""Antigravity OAuth reconnect failures preserve host diagnostics without error noise."""

import json

import pytest

import mitm_addon
from tests.auth_endpoint_helpers import FakeAuthEndpoint
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.registry_builtin_helpers import write_registry_with_cache


def _antigravity_registry(tmp_path):
    firewall_name = "model-provider:antigravity"
    return write_registry_with_cache(
        tmp_path,
        {
            "10.200.0.6": {
                "runId": "antigravity-reconnect",
                "cliAgentType": "antigravity",
                "sandboxToken": "sandbox-token",
                "firewallToken": "host-firewall-token",
                "networkLogPath": str(tmp_path / "network.jsonl"),
                "proxyLogPath": str(tmp_path / "proxy.jsonl"),
                "billableFirewalls": [],
                "firewalls": [{"kind": "builtin", "name": firewall_name}],
                "networkPolicies": {
                    firewall_name: {
                        "allow": ["antigravity:cloud-code", "antigravity:userinfo"],
                        "deny": [],
                        "ask": [],
                        "unknownPolicy": "deny",
                    }
                },
            }
        },
        {
            firewall_name: {
                "name": firewall_name,
                "apis": [
                    {
                        "base": "https://daily-cloudcode-pa.googleapis.com",
                        "auth": {
                            "headers": {
                                "Authorization": "Bearer ${{ secrets.ANTIGRAVITY_ACCESS_TOKEN }}"
                            }
                        },
                        "permissions": [
                            {
                                "name": "antigravity:cloud-code",
                                "rules": [
                                    "POST /v1internal:loadCodeAssist",
                                    "POST /v1internal:fetchAvailableModels",
                                    "POST /v1internal:streamGenerateContent",
                                ],
                            }
                        ],
                    }
                ],
            }
        },
    )


@pytest.mark.parametrize(
    ("reason", "connectors", "status", "expected_level", "expected_diagnostic"),
    [
        (
            "reconnect_required",
            ["antigravity"],
            502,
            "info",
            "antigravity_oauth_reconnect_required",
        ),
        ("upstream_provider", ["antigravity"], 502, "error", "TOKEN_REFRESH_FAILED"),
        (None, ["antigravity"], 502, "error", "TOKEN_REFRESH_FAILED"),
        ("reconnect_required", ["codex-oauth-token"], 502, "error", "TOKEN_REFRESH_FAILED"),
        (
            "reconnect_required",
            ["antigravity", "notion"],
            502,
            "error",
            "TOKEN_REFRESH_FAILED",
        ),
        ("reconnect_required", ["antigravity"], 500, "error", "TOKEN_REFRESH_FAILED"),
    ],
)
async def test_antigravity_auth_failure_preserves_reconnect_evidence(
    tmp_path, real_flow, mitm_ctx, reason, connectors, status, expected_level, expected_diagnostic
):
    registry_path, catalog_path = _antigravity_registry(tmp_path)
    endpoint = FakeAuthEndpoint()
    error = {
        "code": "TOKEN_REFRESH_FAILED",
        "message": "Connector credential requires reconnect for: antigravity.",
        "connectors": connectors,
    }
    if reason is not None:
        error["failureReason"] = reason
    endpoint.queue_json_response({"error": error}, status=status)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.6",
        host="daily-cloudcode-pa.googleapis.com",
        method="POST",
        path="/v1internal:loadCodeAssist",
    )
    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry_path),
            builtin_firewall_catalog_cache_path=str(catalog_path),
            api_url=endpoint.api_url,
        ),
    ):
        await mitm_addon.request(flow)
        mitm_addon.response(flow)

    assert endpoint.request_count == 1
    assert flow.response is not None
    assert flow.response.status_code == status
    response = json.loads(flow.response.get_text())
    assert response["error"] == "TOKEN_REFRESH_FAILED"
    assert response["connectors"] == connectors
    assert response.get("failureReason") == reason
    network = read_jsonl_entries_after_flush(tmp_path / "network.jsonl")
    assert len(network) == 1
    assert network[0]["firewall_error"] == expected_diagnostic
    assert network[0]["firewall_name"] == "model-provider:antigravity"
    proxy = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    auth_errors = [entry for entry in proxy if entry.get("error_code") == "TOKEN_REFRESH_FAILED"]
    assert len(auth_errors) == 1
    assert auth_errors[0]["level"] == expected_level
