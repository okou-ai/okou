"""Guest-owned Ably token exchange through the Runner request hooks."""

import pytest

import flow_metadata_keys as metadata_keys
import mitm_addon
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.request_handler_helpers import (
    _sandbox_without_firewalls,
    _single_firewall_sandbox,
    _write_registry,
)

_TOKEN_PATH = "/keys/testKey.testId/requestToken"


def _sandbox(tmp_path, host, policy):
    if policy is None:
        return _sandbox_without_firewalls(tmp_path)
    return _single_firewall_sandbox(
        tmp_path,
        firewall_name="ably",
        api_entry={
            "base": f"https://{host}",
            "auth": {"headers": {"Authorization": "Basic ${{ secrets.ABLY_API_KEY }}"}},
            "permissions": [],
        },
        network_policy={"allow": [], "deny": [], "ask": [], "unknownPolicy": policy},
    )


@pytest.mark.parametrize("policy", [None, "deny", "allow"])
async def test_node_exchanges_its_own_token_request(
    tmp_path, real_flow, mitm_ctx, fake_firewall_headers, headers, policy
):
    host = "rest.ably.io"
    registry = _write_registry(tmp_path, sandbox_info=_sandbox(tmp_path, host, policy))
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host=host,
        method="POST",
        path=_TOKEN_PATH,
        request_headers=headers(("Host", host), ("User-Agent", "okou-node")),
    )
    with (
        mitm_ctx(registry_path=str(registry), api_url="https://api.okou.ai"),
        fake_firewall_headers() as resolve,
    ):
        pending = mitm_addon.requestheaders(flow)
        if pending is not None:
            await pending
        await mitm_addon.request(flow)
        resolve.assert_not_called()
        assert flow.response is None
        assert "Authorization" not in flow.request.headers
        flow.response = mitm_addon.http.Response.make(201)
        mitm_addon.response(flow)

    entry = read_jsonl_entries_after_flush(tmp_path / "net.jsonl")[0]
    assert entry["action"] == "ALLOW"
    assert "browser_user_agent" not in entry
    assert "firewall_name" not in entry


@pytest.mark.parametrize(
    ("ua", "method", "host", "path"),
    [
        ("curl", "POST", "rest.ably.io", _TOKEN_PATH),
        ("okou-node-extra", "POST", "rest.ably.io", _TOKEN_PATH),
        ("okou-node", "GET", "rest.ably.io", _TOKEN_PATH),
        ("okou-node", "POST", "rest.ably.io", "/channels/private/messages"),
        ("okou-node", "POST", "rest.ably.io", "/keys/../requestToken"),
        ("okou-node", "POST", "other.example.com", _TOKEN_PATH),
    ],
)
async def test_other_requests_keep_connector_policy(
    tmp_path, real_flow, mitm_ctx, headers, ua, method, host, path
):
    registry = _write_registry(tmp_path, sandbox_info=_sandbox(tmp_path, host, "deny"))
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.5",
        host=host,
        method=method,
        path=path,
        request_headers=headers(("Host", host), ("User-Agent", ua)),
    )
    with mitm_ctx(registry_path=str(registry), api_url="https://api.okou.ai"):
        await mitm_addon.request(flow)
    assert flow.response.status_code == 403
    assert flow.metadata[metadata_keys.FIREWALL_ACTION] == "DENY"
