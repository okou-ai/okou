"""Observe connector use through the same hooks and control socket as live usage."""

import pytest

import mitm_addon
from tests.registry_builtin_helpers import cache_firewall, write_registry_with_cache
from tests.request_handler_helpers import _single_firewall_sandbox
from tests.run_usage_helpers import admit, read_usage
from tests.run_usage_helpers import control as control


@pytest.mark.asyncio
async def test_live_connector_activity_is_cumulative_and_run_scoped(
    tmp_path, control, mitm_ctx, fake_firewall_headers, real_flow
):
    custom = "550e8400-e29b-41d4-a716-446655440000"
    sandbox = _single_firewall_sandbox(
        tmp_path,
        run_id="run-1",
        firewall_name="custom_example",
        api_entry={
            "base": "https://example.com",
            "auth": {"headers": {}},
            "permissions": [{"name": "read", "rules": ["POST /items"]}],
        },
        custom_connector_id=custom,
        network_policy={"allow": ["read"], "unknownPolicy": "deny"},
        sandbox_fields={
            "usageGeneration": "generation-1",
            "runDiagnostics": True,
            "connectorRuntimeTargets": [
                {"kind": "builtin", "connectorSlug": "axiom"},
                {"kind": "custom", "customConnectorId": custom},
            ],
        },
    )
    firewalls = sandbox["firewalls"]
    policies = sandbox["networkPolicies"]
    assert isinstance(firewalls, list)
    assert isinstance(policies, dict)
    firewalls.append({"kind": "builtin", "name": "axiom"})
    policies["axiom"] = {"allow": ["read"], "unknownPolicy": "deny"}
    axiom = cache_firewall("axiom", "https://api.axiom.co", rules=["POST /query"])
    axiom["apis"][0]["auth"] = {"headers": {}}
    path, cache = write_registry_with_cache(tmp_path, {"10.200.0.5": sandbox}, {"axiom": axiom})
    with (
        mitm_ctx(registry_path=str(path), builtin_firewall_catalog_cache_path=str(cache)),
        fake_firewall_headers(),
    ):
        denied = real_flow(
            with_response=False,
            host="api.axiom.co",
            client_ip="10.200.0.5",
            method="POST",
            path="/forbidden",
        )
        await mitm_addon.request(denied)
        assert denied.response is not None
        assert "connectors" not in read_usage(control)
        await admit(real_flow, host="example.com", path="/items")
        await admit(real_flow, host="api.axiom.co", path="/query")
        snapshot = read_usage(control)
        await admit(real_flow, host="example.com", path="/items")
        assert read_usage(control)["revision"] == snapshot["revision"]
        assert snapshot["connectors"] == [f"custom:{custom}", "axiom"]
        assert snapshot["observedResponses"] == 0
        assert "connectors" not in read_usage(control, "another-run")
