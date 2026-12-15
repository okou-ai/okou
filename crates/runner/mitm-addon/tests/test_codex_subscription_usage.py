"""Tests for bounded MITM JSON passthrough of Codex subscription-usage reads."""

from __future__ import annotations

import asyncio
import gzip
import json
from compression import zstd
from email.message import Message
from pathlib import Path
from unittest.mock import patch

import pytest
from mitmproxy.test import tflow

import codex_subscription_usage
import ephemeral_registry
import flow_metadata_keys as metadata_keys
import platform_http_transport
import runner_control
from tests.control_helpers import exchange, running_control_server, status_request

RUN_ID = "11111111-1111-4111-8111-111111111111"
ACCOUNT_ID = "22222222-2222-4222-8222-222222222222"
OTHER_ACCOUNT_ID = "33333333-3333-4333-8333-333333333333"
USER_ID = "user_alpha"
ORG_ID = "org_alpha"
FIREWALL_TOKEN = "vm0_firewall_fixture"
OBSERVATION_TOKEN = "vm0_sub_usage_fixture"
FIREWALL = "model-provider:codex-oauth-token"
DEFAULT_VALID_BODY = b'{"plan_type": "pro"}'


def _ok_response() -> platform_http_transport.HttpResponse:
    return platform_http_transport.HttpResponse(
        status=200, reason="OK", headers=Message(), body=b'{"status":"updated"}'
    )


def _sandbox(
    *,
    run_id: str = RUN_ID,
    account_id: str = ACCOUNT_ID,
    user_id: str = USER_ID,
    provider_type: str = "codex-oauth-token",
    firewall_token: str | None = FIREWALL_TOKEN,
    observe_subscription_usage: bool | None = True,
    metadata_map: dict | None = None,
) -> dict:
    entry: dict = {
        "runId": run_id,
        "subscriptionUsageIdentity": {
            "userId": user_id,
            "orgId": ORG_ID,
            "providerType": provider_type,
            "accountId": account_id,
        },
        "secretConnectorMetadataMap": (
            metadata_map
            if metadata_map is not None
            else {
                "CHATGPT_ACCESS_TOKEN": {
                    "sourceType": "model-provider",
                    "sourceUserId": user_id,
                    "sourceId": account_id,
                    "metadataKey": "codex-oauth-token",
                },
                "CHATGPT_ACCOUNT_ID": {
                    "sourceType": "model-provider",
                    "sourceUserId": user_id,
                    "sourceId": account_id,
                    "metadataKey": "codex-oauth-token",
                },
            }
        ),
    }
    if firewall_token is not None:
        entry["firewallToken"] = firewall_token
    if observe_subscription_usage is not None:
        entry["observeSubscriptionUsage"] = observe_subscription_usage
    return entry


def _make_flow(
    *,
    method: str = "GET",
    url: str = "https://chatgpt.com/backend-api/wham/usage",
    original_url: str | None = None,
    trusted_host: str = "chatgpt.com",
    run_id: str = RUN_ID,
    status_code: int = 200,
    content: bytes = DEFAULT_VALID_BODY,
    headers: dict[str, str] | None = None,
):
    flow = tflow.tflow(resp=True)
    flow.request.method = method
    flow.request.url = url
    flow.metadata[metadata_keys.SANDBOX_RUN_ID] = run_id
    flow.metadata[metadata_keys.TRUSTED_AUTHORITY_HOST] = trusted_host
    flow.metadata[metadata_keys.ORIGINAL_URL] = original_url if original_url is not None else url
    flow.metadata[metadata_keys.FIREWALL_NAME] = FIREWALL
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = [
        "CHATGPT_ACCESS_TOKEN",
        "CHATGPT_ACCOUNT_ID",
    ]
    assert flow.response is not None
    flow.response.status_code = status_code
    flow.response.raw_content = content
    if headers:
        for k, v in headers.items():
            flow.response.headers[k] = v
    return flow


async def _run_and_capture(
    flow,
    *,
    sandbox: dict | None = None,
    firewall_name: str = FIREWALL,
    stream_chunks: list[bytes] | None = None,
    confirm_auth: bool = True,
    release_before_finalize: bool = False,
) -> list[tuple[str, str, dict[str, object]]]:
    sent: list[tuple[str, str, dict[str, object]]] = []

    async def fake_send(request, body: bytes, _progress):
        sent.append(
            (
                request.full_url,
                request.get_header("Authorization") or "",
                json.loads(body.decode("utf-8")),
            )
        )
        return _ok_response()

    with (
        patch.object(
            codex_subscription_usage.platform_api, "get_api_url", return_value="https://api.okou.ai"
        ),
        patch.object(
            codex_subscription_usage.platform_http_transport, "send", side_effect=fake_send
        ),
    ):
        codex_subscription_usage.prepare_flow(
            flow, firewall_name, sandbox if sandbox is not None else _sandbox()
        )
        if confirm_auth:
            codex_subscription_usage.confirm_auth_injected(flow)
        if stream_chunks is not None:
            observer = codex_subscription_usage.response_stream_observer(flow)
            if observer is not None:
                for chunk in stream_chunks:
                    observer(chunk)
        if release_before_finalize:
            codex_subscription_usage.release_flow(flow)
        codex_subscription_usage.finalize_response(flow)
        if codex_subscription_usage._run_forward_tasks:
            await asyncio.gather(*tuple(codex_subscription_usage._run_forward_tasks))

    return sent


async def test_forwards_compact_json_response_body_with_firewall_token() -> None:
    payload = {
        "plan_type": "pro",
        "rate_limit": {
            "primary_window": {
                "used_percent": 42.5,
                "limit_window_seconds": 18000,
                "reset_at": 1_800_000_000,
                "reset_after_seconds": 3600,
            }
        },
        "credits": {"unlimited": False, "balance": "12.50"},
        "rate_limit_reset_credits": {"available_count": 3},
    }
    raw = json.dumps(payload, indent=2).encode("utf-8")
    sent = await _run_and_capture(_make_flow(content=raw))
    assert len(sent) == 1
    url, auth_header, body = sent[0]
    assert url == "https://api.okou.ai/api/webhooks/subscription-usage"
    assert auth_header == f"Bearer {FIREWALL_TOKEN}"
    assert body["accountId"] == ACCOUNT_ID
    assert body["endpoint"] == "usage"
    assert body["httpStatus"] == 200
    assert isinstance(body["observedAtMs"], int)
    assert body["responseBody"] == json.dumps(payload, separators=(",", ":"))


async def test_skips_observation_when_sandbox_is_not_opted_in_or_missing_token() -> None:
    for sandbox in (
        _sandbox(observe_subscription_usage=False),
        _sandbox(observe_subscription_usage=None),
        _sandbox(firewall_token=None),
        _sandbox(firewall_token=""),
    ):
        flow = _make_flow()
        codex_subscription_usage.prepare_flow(flow, FIREWALL, sandbox)
        codex_subscription_usage.confirm_auth_injected(flow)
        assert codex_subscription_usage.response_stream_observer(flow) is None
        assert await _run_and_capture(_make_flow(), sandbox=sandbox) == []


async def test_accepts_transparent_proxy_ipv4_and_ipv6_requests() -> None:
    for raw_host in ("104.18.32.47", "2606:4700::1"):
        flow = _make_flow(
            url="https://chatgpt.com/backend-api/wham/usage",
            original_url="https://chatgpt.com/backend-api/wham/usage",
        )
        flow.request.host = raw_host
        flow.request.host_header = "chatgpt.com"
        sent = await _run_and_capture(flow)
        assert len(sent) == 1
        assert sent[0][2]["responseBody"] == '{"plan_type":"pro"}'


async def test_streams_gzip_zstd_and_rejects_overflow_bombs_and_oversized_compact_json() -> None:
    compressed = gzip.compress(json.dumps({"plan_type": "plus"}).encode("utf-8"))
    flow = _make_flow(content=b"", headers={"content-encoding": "gzip"})
    sent = await _run_and_capture(flow, stream_chunks=[compressed[:10], compressed[10:], b""])
    assert len(sent) == 1
    assert sent[0][2]["responseBody"] == '{"plan_type":"plus"}'

    zstd_compressed = zstd.compress(json.dumps({"plan_type": "team"}).encode("utf-8"))
    zstd_flow = _make_flow(content=b"", headers={"content-encoding": "zstd"})
    zstd_sent = await _run_and_capture(
        zstd_flow, stream_chunks=[zstd_compressed[:8], zstd_compressed[8:], b""]
    )
    assert len(zstd_sent) == 1
    assert zstd_sent[0][2]["responseBody"] == '{"plan_type":"team"}'

    zstd_buffered = _make_flow(content=zstd_compressed, headers={"content-encoding": "zstd"})
    zstd_buf_sent = await _run_and_capture(zstd_buffered)
    assert len(zstd_buf_sent) == 1
    assert zstd_buf_sent[0][2]["responseBody"] == '{"plan_type":"team"}'

    # Truncated zstd must be discarded.
    truncated = _make_flow(content=b"", headers={"content-encoding": "zstd"})
    assert await _run_and_capture(truncated, stream_chunks=[zstd_compressed[:-3], b""]) == []

    # Decoded size > 64 KiB (plain or zstd bomb) is discarded.
    oversized = b'{"plan_type":"' + b"a" * (codex_subscription_usage.MAX_DECODED_BYTES + 64) + b'"}'
    assert (
        await _run_and_capture(
            _make_flow(content=b""), stream_chunks=[oversized[:32768], oversized[32768:], b""]
        )
        == []
    )
    bomb = zstd.compress(oversized)
    assert len(bomb) < codex_subscription_usage.MAX_DECODED_BYTES
    assert (
        await _run_and_capture(
            _make_flow(content=b"", headers={"content-encoding": "zstd"}),
            stream_chunks=[bomb, b""],
        )
        == []
    )

    # Decoded <= 64 KiB but compact JSON > 16 KiB is discarded.
    over_compact = (
        b'{"pad":"' + b"x" * (codex_subscription_usage.MAX_COMPACT_JSON_BYTES + 1) + b'"}'
    )
    assert len(over_compact) <= codex_subscription_usage.MAX_DECODED_BYTES
    assert await _run_and_capture(_make_flow(content=over_compact)) == []

    # Unsupported encoding fails in response_stream_observer and must not re-decode in finalize.
    flow_bad_enc = _make_flow(
        content=DEFAULT_VALID_BODY,
        headers={"content-encoding": "unsupported-codec"},
    )
    assert await _run_and_capture(flow_bad_enc, stream_chunks=[DEFAULT_VALID_BODY, b""]) == []


async def test_forwards_401_without_body_and_rejects_non_object_or_invalid_json() -> None:
    sent_401 = await _run_and_capture(_make_flow(status_code=401, content=b'{"error":"expired"}'))
    assert len(sent_401) == 1
    assert sent_401[0][2]["httpStatus"] == 401
    assert "responseBody" not in sent_401[0][2]

    assert await _run_and_capture(_make_flow(status_code=429)) == []
    assert await _run_and_capture(_make_flow(status_code=503)) == []
    for bad_body in (
        b"",
        b"not-json",
        b"\xff\xfe",
        b"[]",
        b'"string"',
        b"123",
        b"null",
        b'{"used_percent":NaN}',
        b'{"used_percent":Infinity}',
        b'{"used_percent":-Infinity}',
    ):
        assert await _run_and_capture(_make_flow(status_code=200, content=bad_body)) == []


@pytest.mark.parametrize(
    "overrides",
    [
        {"method": "POST"},
        {"url": "http://chatgpt.com/backend-api/wham/usage"},
        {"url": "https://chatgpt.com/backend-api/wham/usage?extra=1"},
        {"url": "https://chatgpt.com/backend-api/wham/usage/extra"},
        {"trusted_host": "evil.example.com"},
        {"original_url": ""},
        {"original_url": "https://evil.example.com/backend-api/wham/usage"},
        {"original_url": "https://chatgpt.com/backend-api/wham/usage?foo=bar"},
        {"original_url": "https://chatgpt.com/backend-api/wham/usage#frag"},
        {"original_url": "https://user:pass@chatgpt.com/backend-api/wham/usage"},
        {"original_url": "https://chatgpt.com:8443/backend-api/wham/usage"},
    ],
)
async def test_rejects_non_exact_request(overrides: dict) -> None:
    assert await _run_and_capture(_make_flow(**overrides)) == []


async def test_rejects_scoped_ipv6_post_auth_mutation_ambiguous_auth_and_release() -> None:
    flow_scoped = _make_flow()
    flow_scoped.request.host = "fe80::1%eth0"
    flow_scoped.request.host_header = "chatgpt.com"
    assert await _run_and_capture(flow_scoped) == []

    # Post-auth mutation before finalize must be rejected.
    flow_mutated = _make_flow()
    with patch.object(codex_subscription_usage.platform_http_transport, "send") as send_mock:
        codex_subscription_usage.prepare_flow(flow_mutated, FIREWALL, _sandbox())
        codex_subscription_usage.confirm_auth_injected(flow_mutated)
        flow_mutated.request.path = "/backend-api/wham/usage?mutated=1"
        codex_subscription_usage.finalize_response(flow_mutated)
        assert not codex_subscription_usage._run_forward_tasks
        send_mock.assert_not_called()

    assert await _run_and_capture(_make_flow(), release_before_finalize=True) == []

    partial_map = {
        "CHATGPT_ACCESS_TOKEN": {
            "sourceType": "model-provider",
            "sourceUserId": USER_ID,
            "sourceId": ACCOUNT_ID,
            "metadataKey": "codex-oauth-token",
        }
    }
    assert await _run_and_capture(_make_flow(), sandbox=_sandbox(metadata_map=partial_map)) == []

    ambiguous_map = {
        **_sandbox()["secretConnectorMetadataMap"],
        "EXTRA_TOKEN": {
            "sourceType": "model-provider",
            "sourceUserId": USER_ID,
            "sourceId": OTHER_ACCOUNT_ID,
            "metadataKey": "codex-oauth-token",
        },
    }
    assert await _run_and_capture(_make_flow(), sandbox=_sandbox(metadata_map=ambiguous_map)) == []
    assert await _run_and_capture(_make_flow(), confirm_auth=False) == []

    flow_partial_resolved = _make_flow()
    flow_partial_resolved.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = ["CHATGPT_ACCESS_TOKEN"]
    assert await _run_and_capture(flow_partial_resolved) == []

    flow_rw = _make_flow()
    flow_rw.metadata[metadata_keys.AUTH_URL_REWRITE] = True
    assert await _run_and_capture(flow_rw) == []

    flow_err = _make_flow()
    flow_err.metadata[metadata_keys.FIREWALL_ACTION] = "DENY"
    assert await _run_and_capture(flow_err) == []


def _make_ephemeral_rule(
    *,
    host: str = "chatgpt.com",
    port: int = 443,
    path: str = "/backend-api/wham/usage",
    inject_headers: tuple[tuple[bytes, bytes], ...] = (
        (b"authorization", b"Bearer secret-token"),
        (b"chatgpt-account-id", b"acct-123"),
    ),
) -> ephemeral_registry.Rule:
    return ephemeral_registry.Rule(
        host=host,
        port=port,
        methods=frozenset({"GET"}),
        path_prefixes=(),
        exact_paths=frozenset({path}),
        inject_headers=inject_headers,
        strip_headers=frozenset({b"cookie"}),
    )


def _make_ephemeral_entry(
    *,
    rule: ephemeral_registry.Rule,
    observation_token: str | None = OBSERVATION_TOKEN,
) -> ephemeral_registry.Entry:
    return ephemeral_registry.Entry(
        registration=1,
        task_id="00000000-0000-0000-0000-000000000001",
        client_ip="10.200.0.1",
        ttl_ms=60_000,
        expires_at=999_999_999.0,
        rules=(rule,),
        observation_token=observation_token,
    )


def _make_ephemeral_flow(
    *,
    url: str = "https://chatgpt.com/backend-api/wham/usage",
    status_code: int = 200,
    content: bytes = DEFAULT_VALID_BODY,
    headers: dict[str, str] | None = None,
):
    flow = tflow.tflow(resp=True)
    flow.request.method = "GET"
    flow.request.url = url
    assert flow.response is not None
    flow.response.status_code = status_code
    flow.response.raw_content = content
    if headers:
        for k, v in headers.items():
            flow.response.headers[k] = v
    return flow


async def test_ephemeral_forwards_usage_401_and_reset_credit_details() -> None:
    sent: list[tuple[str, str, dict[str, object]]] = []

    async def fake_send(request, body: bytes, _progress):
        sent.append(
            (
                request.full_url,
                request.get_header("Authorization") or "",
                json.loads(body.decode("utf-8")),
            )
        )
        return _ok_response()

    with (
        patch.object(
            codex_subscription_usage.platform_api, "get_api_url", return_value="https://api.okou.ai"
        ),
        patch.object(
            codex_subscription_usage.platform_http_transport, "send", side_effect=fake_send
        ),
    ):
        usage_payload = {"plan_type": "pro", "rate_limit_reset_credits": {"available_count": 2}}
        compressed = gzip.compress(json.dumps(usage_payload).encode("utf-8"))
        flow = _make_ephemeral_flow(
            content=b"",
            headers={"content-encoding": "gzip", "transfer-encoding": "chunked"},
        )
        assert flow.response is not None
        flow.response.headers.pop("content-length", None)
        rule = _make_ephemeral_rule(path="/backend-api/wham/usage")
        entry = _make_ephemeral_entry(rule=rule)
        codex_subscription_usage.prepare_ephemeral_flow(
            flow, entry, rule, "/backend-api/wham/usage"
        )
        assert not codex_subscription_usage.should_buffer_ephemeral_response(flow)
        observer = codex_subscription_usage.ephemeral_response_stream_observer(flow)
        assert observer is not None
        observer(compressed[:12])
        observer(compressed[12:])
        observer(b"")
        awaitable = codex_subscription_usage.finalize_ephemeral_response(flow)
        assert awaitable is not None
        await awaitable

        # Known-length <= 64 KiB should buffer before releasing response to guest.
        details_payload = {
            "credits": [{"status": "available", "expires_at": "2099-06-01T12:00:00Z"}]
        }
        zstd_details = zstd.compress(json.dumps(details_payload).encode("utf-8"))
        details_flow = _make_ephemeral_flow(
            url="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
            content=zstd_details,
            headers={"content-encoding": "zstd", "content-length": str(len(zstd_details))},
        )
        details_rule = _make_ephemeral_rule(path="/backend-api/wham/rate-limit-reset-credits")
        details_entry = _make_ephemeral_entry(rule=details_rule)
        codex_subscription_usage.prepare_ephemeral_flow(
            details_flow, details_entry, details_rule, "/backend-api/wham/rate-limit-reset-credits"
        )
        assert codex_subscription_usage.should_buffer_ephemeral_response(details_flow)
        awaitable2 = codex_subscription_usage.finalize_ephemeral_response(details_flow)
        assert awaitable2 is not None
        await awaitable2

        # 401 on /wham/usage forwards without body.
        unauth_flow = _make_ephemeral_flow(status_code=401, content=b'{"error":"expired"}')
        codex_subscription_usage.prepare_ephemeral_flow(
            unauth_flow, entry, rule, "/backend-api/wham/usage"
        )
        assert codex_subscription_usage.should_buffer_ephemeral_response(unauth_flow)
        awaitable3 = codex_subscription_usage.finalize_ephemeral_response(unauth_flow)
        assert awaitable3 is not None
        await awaitable3

    assert len(sent) == 3
    assert sent[0][0] == "https://api.okou.ai/api/webhooks/subscription-usage"
    assert sent[0][1] == f"Bearer {OBSERVATION_TOKEN}"
    assert sent[0][2]["endpoint"] == "usage"
    assert sent[0][2]["httpStatus"] == 200
    assert "accountId" not in sent[0][2]
    assert sent[0][2]["responseBody"] == json.dumps(usage_payload, separators=(",", ":"))

    assert sent[1][2]["endpoint"] == "reset_credit_details"
    assert sent[1][2]["httpStatus"] == 200
    assert sent[1][2]["responseBody"] == json.dumps(details_payload, separators=(",", ":"))

    assert sent[2][2]["endpoint"] == "usage"
    assert sent[2][2]["httpStatus"] == 401
    assert "responseBody" not in sent[2][2]


def test_ephemeral_rejects_missing_token_unauth_query_oversized_and_401_details() -> None:
    rule = _make_ephemeral_rule()
    entry_no_token = _make_ephemeral_entry(rule=rule, observation_token=None)
    flow_no_token = _make_ephemeral_flow()
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_no_token, entry_no_token, rule, "/backend-api/wham/usage"
    )
    assert not codex_subscription_usage.should_buffer_ephemeral_response(flow_no_token)
    assert codex_subscription_usage.ephemeral_response_stream_observer(flow_no_token) is None
    assert codex_subscription_usage.finalize_ephemeral_response(flow_no_token) is None

    # Missing required injected headers must not attach observation.
    missing_auth = _make_ephemeral_rule(inject_headers=((b"authorization", b"Bearer token"),))
    entry_missing_auth = _make_ephemeral_entry(rule=missing_auth)
    flow_unauth = _make_ephemeral_flow()
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_unauth, entry_missing_auth, missing_auth, "/backend-api/wham/usage"
    )
    assert codex_subscription_usage.finalize_ephemeral_response(flow_unauth) is None

    # Query string must not be observed.
    entry = _make_ephemeral_entry(rule=rule)
    flow_query = _make_ephemeral_flow(url="https://chatgpt.com/backend-api/wham/usage?foo=1")
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_query, entry, rule, "/backend-api/wham/usage"
    )
    assert codex_subscription_usage.finalize_ephemeral_response(flow_query) is None

    # Content-Length > 64 KiB must not buffer or observe.
    flow_oversized = _make_ephemeral_flow(
        content=b"",
        headers={"content-length": str(codex_subscription_usage.MAX_DECODED_BYTES + 1)},
    )
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_oversized, entry, rule, "/backend-api/wham/usage"
    )
    assert not codex_subscription_usage.should_buffer_ephemeral_response(flow_oversized)
    assert codex_subscription_usage.ephemeral_response_stream_observer(flow_oversized) is None
    assert codex_subscription_usage.finalize_ephemeral_response(flow_oversized) is None

    # 401 on reset-credit details is not forwarded.
    details_rule = _make_ephemeral_rule(path="/backend-api/wham/rate-limit-reset-credits")
    details_entry = _make_ephemeral_entry(rule=details_rule)
    flow_details_401 = _make_ephemeral_flow(
        url="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        status_code=401,
    )
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_details_401, details_entry, details_rule, "/backend-api/wham/rate-limit-reset-credits"
    )
    assert not codex_subscription_usage.should_buffer_ephemeral_response(flow_details_401)
    assert codex_subscription_usage.finalize_ephemeral_response(flow_details_401) is None

    # Release discards buffered state before finalize.
    flow_released = _make_ephemeral_flow()
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_released, entry, rule, "/backend-api/wham/usage"
    )
    codex_subscription_usage.release_ephemeral_flow(flow_released)
    assert codex_subscription_usage.finalize_ephemeral_response(flow_released) is None


async def test_ephemeral_chunked_stream_schedules_at_eof_and_drains_on_wait() -> None:
    rule = _make_ephemeral_rule()
    entry = _make_ephemeral_entry(rule=rule)
    payload = {"plan_type": "pro", "rate_limit": {"primary_window": {"used_percent": 31}}}
    raw = json.dumps(payload).encode("utf-8")
    flow = _make_ephemeral_flow(content=b"", headers={"transfer-encoding": "chunked"})
    codex_subscription_usage.prepare_ephemeral_flow(flow, entry, rule, "/backend-api/wham/usage")
    assert not codex_subscription_usage.should_buffer_ephemeral_response(flow)

    gate = asyncio.Event()
    sent: list[dict[str, object]] = []

    async def fake_send(
        _req: object, body: bytes, _progress: object
    ) -> platform_http_transport.HttpResponse:
        await gate.wait()
        sent.append(json.loads(body.decode("utf-8")))
        return _ok_response()

    with (
        patch.object(
            codex_subscription_usage.platform_api, "get_api_url", return_value="https://api.okou.ai"
        ),
        patch.object(
            codex_subscription_usage.platform_http_transport, "send", side_effect=fake_send
        ),
    ):
        observer = codex_subscription_usage.ephemeral_response_stream_observer(flow)
        assert observer is not None
        observer(raw[:20])
        observer(raw[20:])
        observer(b"")

        # wait_ephemeral_forwards drains the EOF-scheduled task even before finalize runs.
        drain_task = asyncio.create_task(
            codex_subscription_usage.wait_ephemeral_forwards(entry.task_id)
        )
        await asyncio.sleep(0.02)
        assert not drain_task.done()

        # Finalize returns the same tracked task without scheduling a duplicate webhook.
        finalize_awaitable = codex_subscription_usage.finalize_ephemeral_response(flow)
        assert finalize_awaitable is not None
        gate.set()
        await drain_task
        await finalize_awaitable

    assert len(sent) == 1
    assert sent[0]["endpoint"] == "usage"
    assert sent[0]["httpStatus"] == 200
    assert sent[0]["responseBody"] == json.dumps(payload, separators=(",", ":"))


async def test_ephemeral_unregister_on_control_thread_drains_main_loop_forward(
    tmp_path: Path,
) -> None:
    owner = ephemeral_registry.EphemeralRegistry()
    task_id = "00000000-0000-0000-0000-000000000002"
    client_ip = "10.200.0.2"
    rule = _make_ephemeral_rule()
    payload = {"plan_type": "plus"}
    raw = json.dumps(payload).encode("utf-8")

    started = asyncio.Event()
    gate = asyncio.Event()
    sent: list[dict[str, object]] = []

    async def fake_send(
        _req: object, body: bytes, _progress: object
    ) -> platform_http_transport.HttpResponse:
        started.set()
        await gate.wait()
        sent.append(json.loads(body.decode("utf-8")))
        return _ok_response()

    with (
        running_control_server(
            runner_control.ControlServer(tmp_path, "generation-1", ephemeral_owner=owner)
        ),
        patch.object(
            codex_subscription_usage.platform_api, "get_api_url", return_value="https://api.okou.ai"
        ),
        patch.object(
            codex_subscription_usage.platform_http_transport, "send", side_effect=fake_send
        ),
    ):
        register_reply = await asyncio.to_thread(
            exchange,
            tmp_path,
            status_request()
            | {
                "method": "ephemeral.register",
                "params": {
                    "taskId": task_id,
                    "clientIp": client_ip,
                    "ttlMs": 10_000,
                    "egress": {
                        "observationToken": OBSERVATION_TOKEN,
                        "rules": [
                            {
                                "scheme": "https",
                                "host": "chatgpt.com",
                                "methods": ["GET"],
                                "exactPaths": ["/backend-api/wham/usage"],
                                "injectHeaders": {
                                    "Authorization": "Bearer secret-token",
                                    "ChatGPT-Account-Id": "acct-123",
                                },
                                "stripHeaders": ["Cookie"],
                            }
                        ],
                    },
                },
            },
        )
        assert register_reply["type"] == "result"
        registered_entry = owner.lookup(client_ip)
        assert registered_entry is not None

        flow = _make_ephemeral_flow(content=b"", headers={"transfer-encoding": "chunked"})
        assert flow.response is not None
        flow.response.headers.pop("content-length", None)
        codex_subscription_usage.prepare_ephemeral_flow(
            flow, registered_entry, rule, "/backend-api/wham/usage"
        )
        observer = codex_subscription_usage.ephemeral_response_stream_observer(flow)
        assert observer is not None
        observer(raw)
        observer(b"")
        await started.wait()

        # ephemeral.unregister executes on ControlServer's separate runner-control
        # event loop thread and must drain the main-loop forward without failing.
        unregister_task = asyncio.create_task(
            asyncio.to_thread(
                exchange,
                tmp_path,
                status_request()
                | {
                    "method": "ephemeral.unregister",
                    "params": {"taskId": task_id, "clientIp": client_ip},
                },
            )
        )
        await asyncio.sleep(0.05)
        assert not unregister_task.done()

        gate.set()
        unregister_reply = await unregister_task
        finalize_awaitable = codex_subscription_usage.finalize_ephemeral_response(flow)
        assert finalize_awaitable is not None
        await finalize_awaitable

    assert unregister_reply["type"] == "result"
    unregister_data = unregister_reply["data"]
    assert isinstance(unregister_data, dict)
    assert unregister_data["removed"] is True
    assert len(sent) == 1
    assert sent[0]["endpoint"] == "usage"
    assert sent[0]["httpStatus"] == 200
    assert sent[0]["responseBody"] == json.dumps(payload, separators=(",", ":"))


async def test_ephemeral_chunked_invalid_body_clears_buffer_at_eof_without_redecoding() -> None:
    rule = _make_ephemeral_rule()
    entry = _make_ephemeral_entry(rule=rule)
    flow = _make_ephemeral_flow(content=b"", headers={"transfer-encoding": "chunked"})
    assert flow.response is not None
    flow.response.headers.pop("content-length", None)
    codex_subscription_usage.prepare_ephemeral_flow(flow, entry, rule, "/backend-api/wham/usage")
    observer = codex_subscription_usage.ephemeral_response_stream_observer(flow)
    assert observer is not None
    state = flow.metadata[codex_subscription_usage._EPHEMERAL_FLOW_STATE]
    observer(b"not-valid-json")
    assert len(state.buf) > 0
    observer(b"")
    assert state.eof_handled is True
    assert len(state.buf) == 0
    with patch.object(
        codex_subscription_usage,
        "_encode_ephemeral_payload",
        wraps=codex_subscription_usage._encode_ephemeral_payload,
    ) as encode_spy:
        assert codex_subscription_usage.finalize_ephemeral_response(flow) is None
        encode_spy.assert_not_called()
