"""Antigravity OAuth recovery through the public MITM hooks."""

import asyncio
import json
import time
from unittest.mock import patch

import pytest
from mitmproxy import http

import mitm_addon
import request_streaming
from tests.auth_endpoint_helpers import FakeAuthEndpoint, firewall_auth_success_response
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.registry_builtin_helpers import write_registry_with_cache
from tests.requestheaders_helpers import await_requestheaders_result

_HOST = "daily-cloudcode-pa.googleapis.com"
_STREAM = "/v1internal:streamGenerateContent?alt=sse"
_SECRET = "ANTIGRAVITY_ACCESS_TOKEN"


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
                                    "POST /v1internal:generateContent",
                                    "POST /v1internal:streamGenerateContent",
                                ],
                            }
                        ],
                    },
                    {
                        "base": "https://oauth2.googleapis.com/token",
                        "auth": {"headers": {}},
                        "permissions": [],
                    },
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
    tmp_path,
    real_flow,
    auth_endpoint,
    reason,
    connectors,
    status,
    expected_level,
    expected_diagnostic,
):
    error = {
        "code": "TOKEN_REFRESH_FAILED",
        "message": "Connector credential requires reconnect for: antigravity.",
        "connectors": connectors,
    }
    if reason is not None:
        error["failureReason"] = reason
    auth_endpoint.queue_json_response({"error": error}, status=status)
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.6",
        host=_HOST,
        method="POST",
        path="/v1internal:loadCodeAssist",
    )
    await mitm_addon.request(flow)
    mitm_addon.response(flow)

    assert auth_endpoint.request_count == 1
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


@pytest.fixture
def auth_endpoint(tmp_path, mitm_ctx):
    registry_path, catalog_path = _antigravity_registry(tmp_path)
    endpoint = FakeAuthEndpoint()
    with (
        endpoint.run(),
        mitm_ctx(
            registry_path=str(registry_path),
            builtin_firewall_catalog_cache_path=str(catalog_path),
            api_url=endpoint.api_url,
        ),
    ):
        yield endpoint


def _grant(token, *, refreshed=False):
    return firewall_auth_success_response(
        {"Authorization": f"Bearer {token}"},
        expires_at=int(time.time()) + 1800,
        resolved_secrets=[_SECRET],
        refreshed_connectors=["antigravity"] if refreshed else [],
        refreshed_secrets=[_SECRET] if refreshed else [],
    )


@pytest.fixture
def inference(real_flow, headers):
    def make_flow(path=_STREAM):
        return real_flow(
            with_response=False,
            client_ip="10.200.0.6",
            host=_HOST,
            method="POST",
            path=path,
            request_headers=headers(
                ("Host", _HOST),
                ("Authorization", "Bearer placeholder"),
                ("Content-Type", "application/json"),
                ("Content-Length", "78478"),
            ),
        )

    return make_flow


async def _upload(flow):
    await await_requestheaders_result(mitm_addon.requestheaders(flow))
    assert flow.response is None
    stream = flow.request.stream
    assert callable(stream)
    body = b"x" * 78478
    assert stream(body) == body
    assert stream(b"") == b""
    assert request_streaming.captured_request_stream_body(flow) is None
    await mitm_addon.request(flow)
    return flow.request.headers["Authorization"]


def _reject(flow):
    flow.response = http.Response.make(401, b"", {"WWW-Authenticate": "Bearer"})
    mitm_addon.responseheaders(flow)
    assert flow.response.status_code == 503
    assert "WWW-Authenticate" not in flow.response.headers
    assert callable(flow.response.stream)
    assert flow.response.stream(b"upstream error") == b""
    assert flow.response.stream(b"") == b""


async def test_streamed_rejections_share_one_refresh_before_body_completion(
    tmp_path, auth_endpoint, inference
):
    auth_endpoint.queue_json_response(_grant("old-credential"))
    auth_endpoint.queue_json_response(_grant("new-credential", refreshed=True))
    first, peer, late = inference(), inference("/v1internal:generateContent"), inference()
    for flow in (first, peer, late):
        assert await _upload(flow) == "Bearer old-credential"
    _reject(first)
    _reject(peer)
    assert auth_endpoint.request_count == 1

    # AGY can retry before the original upstream body finishes draining.
    retry, other = inference(), inference()
    assert await asyncio.gather(_upload(retry), _upload(other)) == ["Bearer new-credential"] * 2
    _reject(late)
    for flow in (first, peer, late):
        mitm_addon.response(flow)
    last = inference()
    assert await _upload(last) == "Bearer new-credential"
    for flow in (retry, other, last):
        flow.response = http.Response.make(200, b"{}")
        mitm_addon.response(flow)
    assert [r.json_body().get("forceRefresh", False) for r in auth_endpoint.requests] == [
        False,
        True,
    ]
    network = read_jsonl_entries_after_flush(tmp_path / "network.jsonl")
    assert [row["status"] for row in network] == [401, 401, 401, 200, 200, 200]
    assert all(row["request_size"] == 78478 for row in network)
    assert all(row["firewall_error"] == "antigravity_oauth_retry" for row in network[:3])
    assert any(row["auth_refreshed_connectors"] == ["antigravity"] for row in network[3:])
    assert network[-1]["auth_cache_hit"]
    proxy = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    errors = [row for row in proxy if row.get("type") == "http_error"]
    assert [(row["status"], row["client_status"]) for row in errors] == [(401, 503)] * 3
    assert "old-credential" not in json.dumps([network, proxy])
    assert "new-credential" not in json.dumps([network, proxy])


async def test_rejected_retry_stops_even_after_refresh_cooldown(auth_endpoint, inference):
    for token in ("first", "retry", "ordinary"):
        auth_endpoint.queue_json_response(_grant(token))
    first = inference()
    assert await _upload(first) == "Bearer first"
    _reject(first)
    mitm_addon.response(first)
    retry = inference()
    assert await _upload(retry) == "Bearer retry"
    retry.response = http.Response.make(401)
    with patch("time.monotonic", return_value=time.monotonic() + 300):
        mitm_addon.responseheaders(retry)
        mitm_addon.response(retry)
    assert retry.response.status_code == 401
    following = inference()
    assert await _upload(following) == "Bearer ordinary"
    following.response = http.Response.make(200)
    mitm_addon.response(following)
    assert [r.json_body().get("forceRefresh", False) for r in auth_endpoint.requests] == [
        False,
        True,
        False,
    ]


@pytest.mark.parametrize(
    ("reason", "status"), [("reconnect_required", 424), ("upstream_provider", 502)]
)
async def test_forced_refresh_failure_preserves_host_status(
    tmp_path, auth_endpoint, inference, reason, status
):
    auth_endpoint.queue_json_response(_grant("old"))
    auth_endpoint.queue_json_response(
        {
            "error": {
                "code": "TOKEN_REFRESH_FAILED",
                "message": "Token refresh failed",
                "connectors": ["antigravity"],
                "failureReason": reason,
            }
        },
        status=502,
    )
    first = inference()
    await _upload(first)
    _reject(first)
    mitm_addon.response(first)
    retry = inference()
    await await_requestheaders_result(mitm_addon.requestheaders(retry))
    assert retry.response.status_code == status
    assert json.loads(retry.response.get_text())["failureReason"] == reason
    mitm_addon.response(retry)
    assert auth_endpoint.requests[1].json_body()["forceRefresh"] is True
    network = read_jsonl_entries_after_flush(tmp_path / "network.jsonl")
    assert network[-1]["status"] == 502
    expected = "antigravity_oauth_reconnect_required" if status == 424 else "TOKEN_REFRESH_FAILED"
    assert network[-1]["firewall_error"] == expected
    assert network[-1]["action"] == "ALLOW"
    proxy = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    last_error = [row for row in proxy if row.get("type") == "http_error"][-1]
    assert last_error["status"] == 502
    assert last_error.get("client_status", 502) == status


@pytest.mark.parametrize(
    ("path", "status"),
    [("/v1internal:loadCodeAssist", 401), (_STREAM, 403), (_STREAM, 429), (_STREAM, 200)],
)
async def test_unrelated_responses_pass_through(auth_endpoint, inference, path, status):
    auth_endpoint.queue_json_response(_grant("valid"))
    flow = inference(path)
    await _upload(flow)
    flow.response = http.Response.make(status, b"", {"Content-Type": "text/event-stream"})
    mitm_addon.responseheaders(flow)
    assert flow.response.status_code == status
    chunk = b'data: {"error": {"code": 401}}\n\n'
    assert callable(flow.response.stream)
    assert flow.response.stream(chunk) == chunk
    mitm_addon.response(flow)
    assert auth_endpoint.request_count == 1


async def test_google_token_endpoint_stays_denied(auth_endpoint, real_flow):
    flow = real_flow(
        with_response=False,
        client_ip="10.200.0.6",
        host="oauth2.googleapis.com",
        method="POST",
        path="/token",
    )
    await mitm_addon.request(flow)
    assert flow.response.status_code == 403
    assert auth_endpoint.request_count == 0
