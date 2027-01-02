"""Grok CLI requests through the host auth boundary on a reused sandbox."""

import asyncio
import json
import time

import pytest
from mitmproxy import http
from mitmproxy.flow import Error

import mitm_addon
import subscription_usage
from tests.auth_endpoint_helpers import FakeAuthEndpoint, firewall_auth_success_response
from tests.flow_helpers import response_stream
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.registry_builtin_helpers import write_registry_with_cache
from tests.registry_helpers import builtin_sandbox, write_multi_sandbox_registry
from tests.run_usage_helpers import control as control
from tests.run_usage_helpers import json_response, read_usage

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
            "usageGeneration": "generation-1",
            "subscriptionUsageIdentity": {
                "providerType": "grok",
                "userId": f"user-{run_id}",
                "orgId": f"org-{run_id}",
                "accountId": f"account-{run_id}",
            },
            "sandboxToken": f"sandbox-{run_id}",
            "firewallToken": f"host-{run_id}",
            "networkLogPath": str(tmp_path / "network.jsonl"),
            "proxyLogPath": str(tmp_path / "proxy.jsonl"),
            "networkPolicies": {
                _NAME: {"allow": ["grok:api"], "deny": [], "ask": [], "unknownPolicy": "deny"}
            },
        }
    }


def _registration(tmp_path):
    rules = ["GET /v1/user", "GET /v1/billing", "POST /v1/responses", "POST /v1/chat/completions"]
    api = {
        "base": f"https://{_HOST}",
        "auth": {"headers": {"Authorization": _TEMPLATE}},
        "permissions": [{"name": "grok:api", "rules": rules}],
    }
    return write_registry_with_cache(
        tmp_path, _sandbox(tmp_path, "a"), {_NAME: {"name": _NAME, "apis": [api]}}
    )


@pytest.fixture
def rows(monkeypatch):
    records = []
    write = subscription_usage.addon_process_logging.write_addon_pipe_record

    def capture(record):
        if record.startswith(subscription_usage.PREFIX):
            records.append(json.loads(record.removeprefix(subscription_usage.PREFIX)))
        else:
            write(record)

    monkeypatch.setattr(
        subscription_usage.addon_process_logging, "write_addon_pipe_record", capture
    )
    return records


async def test_first_request_after_reuse_and_refresh_are_bound_to_the_current_run(
    tmp_path, real_flow, headers, mitm_ctx, rows
):
    registry, catalog = _registration(tmp_path)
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

    [denied_usage] = rows
    assert denied_usage["status_code"] == 401
    assert denied_usage["subscription_account_id"] == "account-a"
    assert denied_usage["model"] is None
    assert denied_usage["input_tokens"] is None
    assert denied_usage["output_tokens"] is None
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


async def test_grok_usage_excludes_billing_and_keeps_interrupted_usage_with_its_run(
    tmp_path, real_flow, headers, mitm_ctx, control, rows
):
    registry, catalog = _registration(tmp_path)
    endpoint = FakeAuthEndpoint()
    for run in ("a", "b"):
        endpoint.queue_json_response(
            firewall_auth_success_response(
                {"Authorization": f"Bearer grant-{run}"},
                expires_at=int(time.time()) + 3600,
                resolved_secrets=["GROK_ACCESS_TOKEN"],
            )
        )
        if run == "a":
            endpoint.queue_json_response({"status": "published"})

    async def request(path, run="a"):
        flow = real_flow(
            client_ip=_IP,
            host=_HOST,
            method="GET" if path.startswith("/v1/billing") else "POST",
            path=path,
            with_response=False,
            request_headers=headers(("Host", _HOST), ("Authorization", _MARKER)),
        )
        await mitm_addon.request(flow)
        assert flow.response is None
        assert flow.request.headers["Authorization"] == f"Bearer grant-{run}"
        return flow

    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry),
            builtin_firewall_catalog_cache_path=str(catalog),
            api_url=endpoint.api_url,
        ),
    ):
        billing = await request("/v1/billing?format=credits")
        json_response(billing, {"config": {"creditUsagePercent": 75}})
        assert await asyncio.to_thread(endpoint.wait_for_request_count, 2)
        assert endpoint.requests[1].json_body()["accountId"] == "account-a"
        assert not rows
        # A total alone cannot establish an input/output partition.
        json_response(
            await request("/v1/responses"),
            {"id": "resp-1", "model": "grok-4.6", "usage": {"total_tokens": 100}},
        )
        [unknown] = rows
        assert all(
            unknown[field] is None
            for field in (
                "input_tokens",
                "output_tokens",
                "cache_read_tokens",
                "cache_write_tokens",
            )
        )
        assert read_usage(control, "a")["observedResponses"] == 0

        body = {
            "id": "resp-1",
            "model": "grok-4.6",
            "usage": {
                "input_tokens": 50,
                "input_tokens_details": {"cached_tokens": 20},
                "output_tokens": 7,
            },
        }
        # A retry supplies measured counters for the same response.
        json_response(await request("/v1/responses"), body)
        chat = await request("/v1/chat/completions")
        chat.response = http.Response.make(200, b"", {"content-type": "text/event-stream"})
        mitm_addon.responseheaders(chat)
        event = (
            b'data: {"id":"chat-1","model":"grok-4.7","choices":[],"usage":'
            b'{"prompt_tokens":12,"prompt_tokens_details":{"cached_tokens":2},'
            b'"completion_tokens":4}}\n\n'
        )
        response_stream(chat)(event + event)
        write_multi_sandbox_registry(registry, _sandbox(tmp_path, "b"))
        json_response(await request("/v1/responses", "b"), body)
        chat.error = Error("disconnected after a complete usage event")
        mitm_addon.error(chat)

    first = read_usage(control, "a")
    assert first["observedResponses"] == 2
    assert first["totals"] == {
        "input": 40,
        "cacheRead": 22,
        "cacheCreation": 0,
        "output": 11,
        "total": 73,
    }
    assert "interrupted" in first["reasons"]
    assert "missing_usage" in first["reasons"]
    assert read_usage(control, "b")["totals"]["total"] == 57
    assert [
        (row["run_id"], row["model"], row["input_tokens"], row["output_tokens"]) for row in rows[1:]
    ] == [
        ("a", "grok-4.6", 30, 7),
        ("b", "grok-4.6", 30, 7),
        ("a", "grok-4.7", 10, 4),
    ]
    assert [row["cache_read_tokens"] for row in rows[1:]] == [20, 20, 2]
    for row in rows:
        assert row["provider_type"] == "grok"
        assert row["user_id"] == "user-" + row["run_id"]
        assert row["org_id"] == "org-" + row["run_id"]
        assert row["subscription_account_id"] == "account-" + row["run_id"]
        assert row["cache_write_tokens"] is None
