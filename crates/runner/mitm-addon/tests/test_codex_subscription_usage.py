"""Tests for bounded MITM JSON passthrough of Codex subscription-usage reads."""

from __future__ import annotations

import asyncio
import gzip
import json
from compression import zstd
from email.message import Message
from unittest.mock import patch

import pytest
from mitmproxy.test import tflow

import codex_subscription_usage
import flow_metadata_keys as metadata_keys
import platform_http_transport

RUN_ID = "11111111-1111-4111-8111-111111111111"
ACCOUNT_ID = "22222222-2222-4222-8222-222222222222"
OTHER_ACCOUNT_ID = "33333333-3333-4333-8333-333333333333"
USER_ID = "user_alpha"
ORG_ID = "org_alpha"
FIREWALL_TOKEN = "vm0_firewall_fixture"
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
    assert body["providerType"] == "codex-oauth-token"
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
    assert sent_401[0][2]["providerType"] == "codex-oauth-token"
    assert sent_401[0][2]["endpoint"] == "usage"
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


ANTIGRAVITY_FIREWALL = "model-provider:antigravity"
ANTIGRAVITY_LOAD_URL = "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist"
ANTIGRAVITY_QUOTA_URL = (
    "https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary"
)


def _antigravity_sandbox(
    *,
    run_id: str = RUN_ID,
    account_id: str = ACCOUNT_ID,
    user_id: str = USER_ID,
    firewall_token: str | None = FIREWALL_TOKEN,
    observe_subscription_usage: bool | None = True,
    metadata_map: dict | None = None,
) -> dict:
    return _sandbox(
        run_id=run_id,
        account_id=account_id,
        user_id=user_id,
        provider_type="antigravity",
        firewall_token=firewall_token,
        observe_subscription_usage=observe_subscription_usage,
        metadata_map={} if metadata_map is None else metadata_map,
    )


def _make_antigravity_flow(
    *,
    method: str = "POST",
    url: str = ANTIGRAVITY_QUOTA_URL,
    original_url: str | None = None,
    trusted_host: str = "daily-cloudcode-pa.googleapis.com",
    run_id: str = RUN_ID,
    status_code: int = 200,
    content: bytes = b'{"groups":[]}',
    headers: dict[str, str] | None = None,
    resolved_secrets: list[str] | None = None,
):
    flow = _make_flow(
        method=method,
        url=url,
        original_url=original_url,
        trusted_host=trusted_host,
        run_id=run_id,
        status_code=status_code,
        content=content,
        headers=headers,
    )
    flow.metadata[metadata_keys.FIREWALL_NAME] = ANTIGRAVITY_FIREWALL
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = (
        ["ANTIGRAVITY_ACCESS_TOKEN"] if resolved_secrets is None else resolved_secrets
    )
    return flow


async def test_antigravity_forwards_load_and_quota_200_with_empty_metadata_map() -> None:
    load_payload = {
        "cloudaicompanionProject": "proj-1",
        "paidTier": {"id": "g1-pro-tier", "name": "Google AI Pro"},
    }
    sent_load = await _run_and_capture(
        _make_antigravity_flow(
            url=ANTIGRAVITY_LOAD_URL,
            content=json.dumps(load_payload, indent=2).encode("utf-8"),
        ),
        sandbox=_antigravity_sandbox(),
        firewall_name=ANTIGRAVITY_FIREWALL,
    )
    assert len(sent_load) == 1
    assert sent_load[0][2]["accountId"] == ACCOUNT_ID
    assert sent_load[0][2]["providerType"] == "antigravity"
    assert sent_load[0][2]["endpoint"] == "load_code_assist"
    assert sent_load[0][2]["httpStatus"] == 200
    assert sent_load[0][2]["responseBody"] == json.dumps(load_payload, separators=(",", ":"))

    quota_payload = {
        "groups": [
            {
                "displayName": "Gemini Models",
                "buckets": [
                    {
                        "bucketId": "gemini-5h",
                        "window": "5h",
                        "remainingFraction": 0.75,
                        "resetTime": "2026-12-16T00:00:00Z",
                    }
                ],
            }
        ]
    }
    compressed = gzip.compress(json.dumps(quota_payload).encode("utf-8"))
    sent_quota = await _run_and_capture(
        _make_antigravity_flow(
            url=ANTIGRAVITY_QUOTA_URL,
            content=b"",
            headers={"content-encoding": "gzip"},
        ),
        sandbox=_antigravity_sandbox(),
        firewall_name=ANTIGRAVITY_FIREWALL,
        stream_chunks=[compressed[:16], compressed[16:], b""],
    )
    assert len(sent_quota) == 1
    assert sent_quota[0][2]["accountId"] == ACCOUNT_ID
    assert sent_quota[0][2]["providerType"] == "antigravity"
    assert sent_quota[0][2]["endpoint"] == "quota_summary"
    assert sent_quota[0][2]["httpStatus"] == 200
    assert sent_quota[0][2]["responseBody"] == json.dumps(quota_payload, separators=(",", ":"))


async def test_antigravity_forwards_403_with_optional_body_and_ignores_401() -> None:
    forbidden_body = {
        "error": {
            "code": 403,
            "details": [
                {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    "reason": "USER_PROJECT_DENIED",
                }
            ],
        }
    }
    sent_403_json = await _run_and_capture(
        _make_antigravity_flow(
            url=ANTIGRAVITY_QUOTA_URL,
            status_code=403,
            content=json.dumps(forbidden_body, indent=2).encode("utf-8"),
        ),
        sandbox=_antigravity_sandbox(),
        firewall_name=ANTIGRAVITY_FIREWALL,
    )
    assert len(sent_403_json) == 1
    assert sent_403_json[0][2]["providerType"] == "antigravity"
    assert sent_403_json[0][2]["endpoint"] == "quota_summary"
    assert sent_403_json[0][2]["httpStatus"] == 403
    assert sent_403_json[0][2]["responseBody"] == json.dumps(forbidden_body, separators=(",", ":"))

    # Even if Google returns a non-JSON or oversized 403 body, MITM still forwards
    # the 403 status without responseBody so the API arms the cooldown.
    sent_403_html = await _run_and_capture(
        _make_antigravity_flow(
            url=ANTIGRAVITY_LOAD_URL,
            status_code=403,
            content=b"<html>Forbidden</html>",
        ),
        sandbox=_antigravity_sandbox(),
        firewall_name=ANTIGRAVITY_FIREWALL,
    )
    assert len(sent_403_html) == 1
    assert sent_403_html[0][2]["providerType"] == "antigravity"
    assert sent_403_html[0][2]["endpoint"] == "load_code_assist"
    assert sent_403_html[0][2]["httpStatus"] == 403
    assert "responseBody" not in sent_403_html[0][2]

    # Running-sandbox Antigravity 401 is handled by MITM auth cache invalidation, not usage webhook.
    assert (
        await _run_and_capture(
            _make_antigravity_flow(status_code=401, content=b'{"error":"unauthenticated"}'),
            sandbox=_antigravity_sandbox(),
            firewall_name=ANTIGRAVITY_FIREWALL,
        )
        == []
    )


async def test_antigravity_rejects_unopted_conflicting_or_non_exact_requests() -> None:
    # Opt-out sandbox or wrong provider identity.
    assert (
        await _run_and_capture(
            _make_antigravity_flow(),
            sandbox=_antigravity_sandbox(observe_subscription_usage=False),
            firewall_name=ANTIGRAVITY_FIREWALL,
        )
        == []
    )
    assert (
        await _run_and_capture(
            _make_antigravity_flow(),
            sandbox=_sandbox(provider_type="codex-oauth-token"),
            firewall_name=ANTIGRAVITY_FIREWALL,
        )
        == []
    )

    # Conflicting secretConnectorMetadataMap entry must fail closed.
    conflicting_map = {
        "ANTIGRAVITY_ACCESS_TOKEN": {
            "sourceType": "model-provider",
            "sourceUserId": USER_ID,
            "sourceId": OTHER_ACCOUNT_ID,
            "metadataKey": "antigravity",
        }
    }
    assert (
        await _run_and_capture(
            _make_antigravity_flow(),
            sandbox=_antigravity_sandbox(metadata_map=conflicting_map),
            firewall_name=ANTIGRAVITY_FIREWALL,
        )
        == []
    )

    # Missing ANTIGRAVITY_ACCESS_TOKEN in resolved secrets or denied firewall flow.
    assert (
        await _run_and_capture(
            _make_antigravity_flow(resolved_secrets=[]),
            sandbox=_antigravity_sandbox(),
            firewall_name=ANTIGRAVITY_FIREWALL,
        )
        == []
    )
    denied = _make_antigravity_flow(status_code=403)
    denied.metadata[metadata_keys.FIREWALL_ACTION] = "DENY"
    assert (
        await _run_and_capture(
            denied,
            sandbox=_antigravity_sandbox(),
            firewall_name=ANTIGRAVITY_FIREWALL,
        )
        == []
    )

    # Wrong method, host, path, or query string.
    for invalid_flow in (
        _make_antigravity_flow(method="GET"),
        _make_antigravity_flow(
            url="https://daily-cloudcode-pa.googleapis.com/v1internal:generateContent",
        ),
        _make_antigravity_flow(url=f"{ANTIGRAVITY_QUOTA_URL}?alt=json"),
        _make_antigravity_flow(trusted_host="evil.example.com"),
    ):
        assert (
            await _run_and_capture(
                invalid_flow,
                sandbox=_antigravity_sandbox(),
                firewall_name=ANTIGRAVITY_FIREWALL,
            )
            == []
        )


CLAUDE_USAGE_FIREWALL = "model-provider:claude-code-oauth-usage"
CLAUDE_INFERENCE_FIREWALL = "model-provider:claude-code-oauth-token"
CLAUDE_USAGE_URL = "https://api.anthropic.com/api/oauth/usage"


def _claude_sandbox(
    *,
    run_id: str = RUN_ID,
    account_id: str = ACCOUNT_ID,
    user_id: str = USER_ID,
    firewall_token: str | None = FIREWALL_TOKEN,
    observe_subscription_usage: bool | None = True,
    metadata_map: dict | None = None,
) -> dict:
    return _sandbox(
        run_id=run_id,
        account_id=account_id,
        user_id=user_id,
        provider_type="claude-code-oauth-token",
        firewall_token=firewall_token,
        observe_subscription_usage=observe_subscription_usage,
        metadata_map=(
            metadata_map
            if metadata_map is not None
            else {
                "CLAUDE_CODE_OAUTH_TOKEN": {
                    "sourceType": "model-provider",
                    "sourceUserId": user_id,
                    "sourceId": account_id,
                    "metadataKey": "claude-code-oauth-token",
                }
            }
        ),
    )


def _make_claude_flow(
    *,
    method: str = "GET",
    url: str = CLAUDE_USAGE_URL,
    original_url: str | None = None,
    trusted_host: str = "api.anthropic.com",
    run_id: str = RUN_ID,
    status_code: int = 200,
    content: bytes = b'{"five_hour":{"utilization":25,"resets_at":"2026-12-16T00:00:00Z"}}',
    headers: dict[str, str] | None = None,
    firewall_name: str = CLAUDE_USAGE_FIREWALL,
    resolved_secrets: list[str] | None = None,
):
    flow = _make_flow(
        method=method,
        url=url,
        original_url=original_url,
        trusted_host=trusted_host,
        run_id=run_id,
        status_code=status_code,
        content=content,
        headers=headers,
    )
    flow.metadata[metadata_keys.FIREWALL_NAME] = firewall_name
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = (
        ["CLAUDE_CODE_OAUTH_TOKEN"] if resolved_secrets is None else resolved_secrets
    )
    return flow


async def test_claude_forwards_200_identity_gzip_and_zstd_usage_snapshots() -> None:
    payload = {
        "five_hour": {"utilization": 18.5, "resets_at": "2026-12-16T05:00:00Z"},
        "seven_day": {"utilization": 42, "resets_at": "2026-12-20T00:00:00Z"},
        "limits": [
            {
                "kind": "weekly_scoped",
                "percent": 12,
                "resets_at": "2026-12-20T00:00:00Z",
                "scope": {"model": {"id": "claude-opus-5", "display_name": "Opus"}},
            }
        ],
    }
    sent_plain = await _run_and_capture(
        _make_claude_flow(content=json.dumps(payload, indent=2).encode("utf-8")),
        sandbox=_claude_sandbox(),
        firewall_name=CLAUDE_USAGE_FIREWALL,
    )
    assert len(sent_plain) == 1
    url, auth_header, body = sent_plain[0]
    assert url == "https://api.okou.ai/api/webhooks/subscription-usage"
    assert auth_header == f"Bearer {FIREWALL_TOKEN}"
    assert body["accountId"] == ACCOUNT_ID
    assert body["providerType"] == "claude-code-oauth-token"
    assert body["endpoint"] == "usage"
    assert body["httpStatus"] == 200
    assert isinstance(body["observedAtMs"], int)
    assert body["responseBody"] == json.dumps(payload, separators=(",", ":"))

    compressed_gzip = gzip.compress(json.dumps(payload).encode("utf-8"))
    sent_gzip = await _run_and_capture(
        _make_claude_flow(content=b"", headers={"content-encoding": "gzip"}),
        sandbox=_claude_sandbox(),
        firewall_name=CLAUDE_USAGE_FIREWALL,
        stream_chunks=[compressed_gzip[:16], compressed_gzip[16:], b""],
    )
    assert len(sent_gzip) == 1
    assert sent_gzip[0][2]["providerType"] == "claude-code-oauth-token"
    assert sent_gzip[0][2]["endpoint"] == "usage"
    assert sent_gzip[0][2]["responseBody"] == json.dumps(payload, separators=(",", ":"))

    compressed_zstd = zstd.compress(json.dumps(payload).encode("utf-8"))
    sent_zstd = await _run_and_capture(
        _make_claude_flow(content=b"", headers={"content-encoding": "zstd"}),
        sandbox=_claude_sandbox(),
        firewall_name=CLAUDE_USAGE_FIREWALL,
        stream_chunks=[compressed_zstd[:12], compressed_zstd[12:], b""],
    )
    assert len(sent_zstd) == 1
    assert sent_zstd[0][2]["providerType"] == "claude-code-oauth-token"
    assert sent_zstd[0][2]["endpoint"] == "usage"
    assert sent_zstd[0][2]["responseBody"] == json.dumps(payload, separators=(",", ":"))


async def test_claude_forwards_401_and_403_status_only_and_drops_other_errors() -> None:
    for status_code, content in (
        (401, b'{"error":{"type":"authentication_error"}}'),
        (403, b"<html>Forbidden</html>"),
    ):
        sent = await _run_and_capture(
            _make_claude_flow(status_code=status_code, content=content),
            sandbox=_claude_sandbox(),
            firewall_name=CLAUDE_USAGE_FIREWALL,
        )
        assert len(sent) == 1
        assert sent[0][2]["accountId"] == ACCOUNT_ID
        assert sent[0][2]["providerType"] == "claude-code-oauth-token"
        assert sent[0][2]["endpoint"] == "usage"
        assert sent[0][2]["httpStatus"] == status_code
        assert "responseBody" not in sent[0][2]

    for status_code in (429, 500, 503):
        assert (
            await _run_and_capture(
                _make_claude_flow(status_code=status_code),
                sandbox=_claude_sandbox(),
                firewall_name=CLAUDE_USAGE_FIREWALL,
            )
            == []
        )

    for bad_body in (b"", b"not-json", b"[]", b"null"):
        assert (
            await _run_and_capture(
                _make_claude_flow(status_code=200, content=bad_body),
                sandbox=_claude_sandbox(),
                firewall_name=CLAUDE_USAGE_FIREWALL,
            )
            == []
        )


async def test_claude_rejects_wrong_firewall_metadata_and_non_exact_requests() -> None:
    # Inference firewall must never observe /api/oauth/usage.
    assert (
        await _run_and_capture(
            _make_claude_flow(firewall_name=CLAUDE_INFERENCE_FIREWALL),
            sandbox=_claude_sandbox(),
            firewall_name=CLAUDE_INFERENCE_FIREWALL,
        )
        == []
    )
    # Opt-out sandbox or wrong provider identity.
    assert (
        await _run_and_capture(
            _make_claude_flow(),
            sandbox=_claude_sandbox(observe_subscription_usage=False),
            firewall_name=CLAUDE_USAGE_FIREWALL,
        )
        == []
    )
    assert (
        await _run_and_capture(
            _make_claude_flow(),
            sandbox=_sandbox(provider_type="codex-oauth-token"),
            firewall_name=CLAUDE_USAGE_FIREWALL,
        )
        == []
    )
    # Missing or conflicting secretConnectorMetadataMap must fail closed.
    assert (
        await _run_and_capture(
            _make_claude_flow(),
            sandbox=_claude_sandbox(metadata_map={}),
            firewall_name=CLAUDE_USAGE_FIREWALL,
        )
        == []
    )
    conflicting_map = {
        "CLAUDE_CODE_OAUTH_TOKEN": {
            "sourceType": "model-provider",
            "sourceUserId": USER_ID,
            "sourceId": OTHER_ACCOUNT_ID,
            "metadataKey": "claude-code-oauth-token",
        }
    }
    assert (
        await _run_and_capture(
            _make_claude_flow(),
            sandbox=_claude_sandbox(metadata_map=conflicting_map),
            firewall_name=CLAUDE_USAGE_FIREWALL,
        )
        == []
    )
    # Missing resolved secret or denied firewall flow.
    assert (
        await _run_and_capture(
            _make_claude_flow(resolved_secrets=[]),
            sandbox=_claude_sandbox(),
            firewall_name=CLAUDE_USAGE_FIREWALL,
        )
        == []
    )
    denied = _make_claude_flow(status_code=403)
    denied.metadata[metadata_keys.FIREWALL_ACTION] = "DENY"
    assert (
        await _run_and_capture(
            denied,
            sandbox=_claude_sandbox(),
            firewall_name=CLAUDE_USAGE_FIREWALL,
        )
        == []
    )
    # Wrong method, path, query string, or untrusted host.
    for invalid_flow in (
        _make_claude_flow(method="POST"),
        _make_claude_flow(url="https://api.anthropic.com/api/oauth/profile"),
        _make_claude_flow(url="https://api.anthropic.com/v1/messages"),
        _make_claude_flow(url=f"{CLAUDE_USAGE_URL}?extra=1"),
        _make_claude_flow(trusted_host="evil.example.com"),
    ):
        assert (
            await _run_and_capture(
                invalid_flow,
                sandbox=_claude_sandbox(),
                firewall_name=CLAUDE_USAGE_FIREWALL,
            )
            == []
        )
