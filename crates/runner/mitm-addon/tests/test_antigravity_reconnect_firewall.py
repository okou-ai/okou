"""Antigravity OAuth recovery through the public MITM hooks."""

import asyncio
import json
import threading
import time
from unittest.mock import patch

import pytest
from mitmproxy import flow as mitm_flow
from mitmproxy import http

import mitm_addon
import registry
import subscription_usage
from tests.auth_endpoint_helpers import FakeAuthEndpoint, firewall_auth_success_response
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush
from tests.registry_builtin_helpers import write_registry_with_cache
from tests.registry_helpers import write_multi_sandbox_registry
from tests.requestheaders_helpers import await_requestheaders_result
from tests.run_usage_helpers import control as control
from tests.run_usage_helpers import read_network

_HOST = "daily-cloudcode-pa.googleapis.com"
_STREAM = "/v1internal:streamGenerateContent?alt=sse"
_POLL = "/v1internal:listExperiments"
_SECRET = "ANTIGRAVITY_ACCESS_TOKEN"


def _antigravity_registry(
    tmp_path, *, cli="antigravity", firewall_name="model-provider:antigravity", accounts=None
):
    return write_registry_with_cache(
        tmp_path,
        {
            "10.200.0.6": {
                "runId": "antigravity-reconnect",
                "usageGeneration": "generation-1",
                "cliAgentType": cli,
                "sandboxToken": "sandbox-token",
                "firewallToken": "host-firewall-token",
                "networkLogPath": str(tmp_path / "network.jsonl"),
                "proxyLogPath": str(tmp_path / "proxy.jsonl"),
                "billableFirewalls": [],
                "secretConnectorMetadataMap": accounts,
                "subscriptionUsageIdentity": {
                    "userId": "user",
                    "orgId": "org",
                    "providerType": "antigravity",
                    "accountId": "account",
                },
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
                                    "POST /v1internal:listExperiments",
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
    control,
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
    expected = {"state": "available", "runId": "antigravity-reconnect"}
    if expected_diagnostic == "antigravity_oauth_reconnect_required":
        expected["antigravity"] = "reconnect_required"
    assert read_network(control, "antigravity-reconnect") == expected
    assert network[0]["firewall_name"] == "model-provider:antigravity"
    proxy = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    auth_errors = [entry for entry in proxy if entry.get("error_code") == "TOKEN_REFRESH_FAILED"]
    assert len(auth_errors) == 1
    assert auth_errors[0]["level"] == expected_level


@pytest.fixture
def usage_records(monkeypatch):
    records = []

    def capture(record):
        records.append(json.loads(record.removeprefix(subscription_usage.PREFIX)))

    monkeypatch.setattr(
        subscription_usage.addon_process_logging, "write_addon_pipe_record", capture
    )
    return records


@pytest.fixture
def auth_endpoint(tmp_path, mitm_ctx, usage_records):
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
    await mitm_addon.request(flow)
    return flow.request.headers["Authorization"]


def _reject(flow):
    flow.response = http.Response.make(401, b"", {"WWW-Authenticate": "Bearer"})
    mitm_addon.responseheaders(flow)
    # AGY retries only inference itself. Its HTTP client resends the rest.
    retried = "enerateContent" in flow.request.path
    assert flow.response.status_code == (503 if retried else 307)
    assert flow.response.headers.get("Location") == (None if retried else flow.request.path)
    assert "WWW-Authenticate" not in flow.response.headers
    assert callable(flow.response.stream)
    assert flow.response.stream(b"upstream error") == b""
    assert flow.response.stream(b"") == b""


def _pass_401(flow):
    flow.response = http.Response.make(401)
    mitm_addon.responseheaders(flow)
    assert flow.response.status_code == 401
    mitm_addon.response(flow)


async def test_streamed_rejections_share_one_refresh_before_body_completion(
    tmp_path, auth_endpoint, inference, usage_records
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
    assert [row["status_code"] for row in usage_records] == [401, 401, 401, 200, 200, 200]
    assert all(row["request_size"] == 78478 for row in network)
    assert all(row["firewall_error"] == "antigravity_oauth_retry" for row in network[:3])
    assert any(row["auth_refreshed_connectors"] == ["antigravity"] for row in network[3:])
    assert network[-1]["auth_cache_hit"]
    proxy = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    errors = [row for row in proxy if row.get("type") == "http_error"]
    assert [(row["status"], row["client_status"]) for row in errors] == [(401, 503)] * 3
    assert "old-credential" not in json.dumps([network, proxy])
    assert "new-credential" not in json.dumps([network, proxy])


@pytest.mark.parametrize("resent_first", [False, True])
async def test_rejected_background_poll_is_resent_and_leaves_inference_recoverable(
    tmp_path, auth_endpoint, inference, usage_records, resent_first
):
    auth_endpoint.queue_json_response(_grant("old"))
    auth_endpoint.queue_json_response(_grant("new", refreshed=True))
    first, poll = inference(), inference(_POLL)
    for flow in (first, poll):
        assert await _upload(flow) == "Bearer old"
    # A 401 here would sign AGY out, and it would never retry the inference.
    _reject(poll)
    mitm_addon.response(poll)
    resent, retry = inference(_POLL), inference()
    for flow in (resent, first) if resent_first else (first, resent):
        if flow is first:
            _reject(first)
            mitm_addon.response(first)
        else:
            assert await _upload(resent) == "Bearer new"
    assert await _upload(retry) == "Bearer new"
    retry.response = http.Response.make(200)
    mitm_addon.responseheaders(retry)
    # Headers alone do not establish recovery while inference is still in flight.
    _pass_401(resent)
    mitm_addon.response(retry)
    assert [r.json_body().get("forceRefresh", False) for r in auth_endpoint.requests] == [
        False,
        True,
    ]
    network = read_jsonl_entries_after_flush(tmp_path / "network.jsonl")
    polls = [row for row in network if row["url"].endswith(_POLL)]
    assert [(row["status"], row.get("firewall_error")) for row in polls] == [
        (401, "antigravity_oauth_retry"),
        (401, None),
    ]
    proxy = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    errors = [row for row in proxy if row.get("type") == "http_error"]
    assert [(row["status"], row.get("client_status")) for row in errors] == [
        (401, 307),
        (401, 503),
        (401, None),
    ]
    assert [row["status_code"] for row in usage_records] == [401, 200]


@pytest.mark.parametrize(
    ("path", "elapsed", "force_refresh"),
    [(_STREAM, 300, True), ("/v1internal:generateContent", 0, False)],
)
async def test_completed_inference_allows_another_recovery(
    auth_endpoint, inference, path, elapsed, force_refresh
):
    for token in ("old", "replacement", "latest"):
        auth_endpoint.queue_json_response(_grant(token))
    poll, late = inference(_POLL), inference()
    for flow in (poll, late):
        assert await _upload(flow) == "Bearer old"
    _reject(poll)
    mitm_addon.response(poll)

    recovered = inference(path)
    assert await _upload(recovered) == "Bearer replacement"
    recovered.response = http.Response.make(200)
    mitm_addon.response(recovered)

    # A slow request on the old credential still shares the poll's decision.
    _reject(late)
    mitm_addon.response(late)
    later = inference()
    assert await _upload(later) == "Bearer replacement"
    with patch("time.monotonic", return_value=time.monotonic() + elapsed):
        _reject(later)
    mitm_addon.response(later)
    continued = inference()
    assert await _upload(continued) == "Bearer latest"
    continued.response = http.Response.make(200)
    mitm_addon.response(continued)
    assert [r.json_body().get("forceRefresh", False) for r in auth_endpoint.requests] == [
        False,
        True,
        force_refresh,
    ]


async def test_only_current_completed_inference_restores_retry(auth_endpoint, inference):
    auth_endpoint.queue_json_response(_grant("old"))
    auth_endpoint.queue_json_response(_grant("replacement"))
    first, late = inference(), inference()
    for flow in (first, late):
        assert await _upload(flow) == "Bearer old"
    _reject(first)
    mitm_addon.response(first)
    poll, interrupted, retry = inference(_POLL), inference(), inference()
    for flow in (poll, interrupted, retry):
        assert await _upload(flow) == "Bearer replacement"
    for flow in (late, poll):
        flow.response = http.Response.make(200)
        mitm_addon.response(flow)
    interrupted.response = http.Response.make(200)
    mitm_addon.responseheaders(interrupted)
    interrupted.error = mitm_flow.Error("upstream disconnected")
    mitm_addon.error(interrupted)
    _pass_401(retry)


async def test_late_401_preserves_retry_after_successful_expiry_renewal(auth_endpoint, inference):
    now = time.time()
    auth_endpoint.queue_json_response({**_grant("old"), "expiresAt": int(now) + 100})
    auth_endpoint.queue_json_response(_grant("renewed"))
    old = inference()
    assert await _upload(old) == "Bearer old"
    with patch("time.time", return_value=now + 299):
        renewed = inference()
        assert await _upload(renewed) == "Bearer renewed"
        renewed.response = http.Response.make(200)
        mitm_addon.response(renewed)
        _reject(old)
        mitm_addon.response(old)
        current = inference()
        assert await _upload(current) == "Bearer renewed"
        _reject(current)
        mitm_addon.response(current)


@pytest.mark.parametrize("refresh_complete", [False, True])
@pytest.mark.parametrize("discovery_first", [False, True])
async def test_late_401s_reuse_expiry_renewal(
    auth_endpoint, inference, refresh_complete, discovery_first
):
    now = time.time()
    auth_endpoint.queue_json_response({**_grant("old"), "expiresAt": int(now) + 100})
    release = threading.Event()
    auth_endpoint.queue_json_response(_grant("new", refreshed=True), release_event=release)
    first, discovery = inference(), inference("/v1internal:loadCodeAssist")
    for flow in (first, discovery):
        assert await _upload(flow) == "Bearer old"
    with patch("time.time", return_value=now + 299):
        models = inference("/v1internal:fetchAvailableModels")
        renewal = asyncio.create_task(_upload(models))
        try:
            assert await asyncio.to_thread(auth_endpoint.wait_for_request_count, 2)
            if refresh_complete:
                release.set()
                await renewal
            for flow in (discovery, first) if discovery_first else (first, discovery):
                _reject(flow)
                mitm_addon.response(flow)
        finally:
            release.set()
            assert await renewal == "Bearer new"
        models.response = http.Response.make(200)
        mitm_addon.response(models)
        retry = inference()
        assert await _upload(retry) == "Bearer new"
        _pass_401(retry)
    assert auth_endpoint.request_count == 2
    assert not any(r.json_body().get("forceRefresh") for r in auth_endpoint.requests)


async def test_renewal_returning_the_rejected_credential_is_refreshed(auth_endpoint, inference):
    now = time.time()
    auth_endpoint.queue_json_response({**_grant("old"), "expiresAt": int(now) + 100})
    release = threading.Event()
    auth_endpoint.queue_json_response(_grant("old"), release_event=release)
    auth_endpoint.queue_json_response(_grant("new", refreshed=True))
    first = inference()
    assert await _upload(first) == "Bearer old"
    with patch("time.time", return_value=now + 299):
        models = inference("/v1internal:fetchAvailableModels")
        renewal = asyncio.create_task(_upload(models))
        try:
            assert await asyncio.to_thread(auth_endpoint.wait_for_request_count, 2)
            _reject(first)
            mitm_addon.response(first)
        finally:
            release.set()
            assert await renewal == "Bearer old"
        retry = inference()
        assert await _upload(retry) == "Bearer new"
        _pass_401(models)
        retry.response = http.Response.make(200)
        mitm_addon.response(retry)
    assert [r.json_body().get("forceRefresh", False) for r in auth_endpoint.requests] == [
        False,
        False,
        True,
    ]


@pytest.mark.parametrize("evicted", [False, True])
async def test_late_401_after_identity_change_keeps_the_new_retry(
    tmp_path, auth_endpoint, inference, evicted
):
    auth_endpoint.queue_json_response(_grant("old"))
    auth_endpoint.queue_json_response(_grant("new"))
    old = inference()
    assert await _upload(old) == "Bearer old"

    if evicted:
        path = tmp_path / "registry.json"
        write_multi_sandbox_registry(path, {})
        registry.load_registry_state(str(path))
        _antigravity_registry(tmp_path)
    else:
        # Switching any connector account changes the auth identity of the whole Run.
        account = {"sourceType": "connector", "sourceId": "second-account"}
        _antigravity_registry(tmp_path, accounts={"SLACK_TOKEN": account})
    assert await _upload(inference()) == "Bearer new"

    _reject(old)
    mitm_addon.response(old)
    current = inference()
    assert await _upload(current) == "Bearer new"
    _reject(current)
    mitm_addon.response(current)
    assert auth_endpoint.request_count == 2


async def test_aborted_retry_keeps_host_and_client_status(
    tmp_path, auth_endpoint, inference, usage_records
):
    auth_endpoint.queue_json_response(_grant("old"))
    first = inference()
    await _upload(first)
    _reject(first)
    first.error = mitm_flow.Error("client disconnected")
    mitm_addon.error(first)
    [row] = read_jsonl_entries_after_flush(tmp_path / "network.jsonl")
    assert row["status"] == 401
    assert row["firewall_error"] == "antigravity_oauth_retry"
    assert row["error"] == "client disconnected"
    proxy = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    [error] = [entry for entry in proxy if entry["type"] == "connection_error"]
    assert (error["status"], error["client_status"]) == (401, 503)
    [usage] = usage_records
    assert (usage["outcome"], usage["status_code"]) == ("interrupted", 401)


async def test_rejected_retry_stops_even_after_refresh_cooldown(auth_endpoint, inference):
    for token in ("first", "retry", "following"):
        auth_endpoint.queue_json_response(_grant(token))
    first = inference()
    assert await _upload(first) == "Bearer first"
    _reject(first)
    mitm_addon.response(first)
    retry = inference()
    assert await _upload(retry) == "Bearer retry"
    with patch("time.monotonic", return_value=time.monotonic() + 300):
        _pass_401(retry)
    following = inference()
    assert await _upload(following) == "Bearer following"
    following.response = http.Response.make(200)
    mitm_addon.response(following)
    assert [r.json_body().get("forceRefresh", False) for r in auth_endpoint.requests] == [
        False,
        True,
        True,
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
    retry = inference()
    await await_requestheaders_result(mitm_addon.requestheaders(retry))
    assert retry.response.status_code == status
    assert json.loads(retry.response.get_text())["failureReason"] == reason
    mitm_addon.response(retry)
    # An upstream error body can finish draining after the new attempt.
    mitm_addon.response(first)
    assert auth_endpoint.requests[1].json_body()["forceRefresh"] is True
    failure, original = read_jsonl_entries_after_flush(tmp_path / "network.jsonl")
    assert original["status"] == 401
    assert original["firewall_error"] == "antigravity_oauth_retry"
    assert failure["status"] == 502
    expected = "antigravity_oauth_reconnect_required" if status == 424 else "TOKEN_REFRESH_FAILED"
    assert failure["firewall_error"] == expected
    assert failure["action"] == "ALLOW"
    proxy = read_jsonl_entries_after_flush(tmp_path / "proxy.jsonl")
    auth_error = next(row for row in proxy if row.get("type") == "http_error")
    assert auth_error["status"] == 502
    assert auth_error.get("client_status", 502) == status


@pytest.mark.parametrize(
    ("owner", "status"),
    [
        ({"cli": "codex"}, 401),
        ({"firewall_name": "connector"}, 401),
        ({}, 403),
        ({}, 429),
        ({}, 200),
    ],
)
async def test_unrelated_responses_pass_through(tmp_path, auth_endpoint, inference, owner, status):
    _antigravity_registry(tmp_path, **owner)
    auth_endpoint.queue_json_response(_grant("valid"))
    flow = inference()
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
