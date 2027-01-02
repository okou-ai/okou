"""Tests for bounded MITM JSON passthrough of subscription-usage reads."""

from __future__ import annotations

import asyncio
import gzip
import json
from compression import zstd
from email.message import Message
from unittest.mock import patch

import pytest
from mitmproxy.test import tflow

import flow_metadata_keys as metadata_keys
import mitm_addon
import platform_http_transport
import subscription_usage_webhook
from tests.flow_helpers import response_stream
from tests.jsonl_log_helpers import read_jsonl_entries_after_flush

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
        status=200, reason="OK", headers=Message(), body=b'{"status":"published"}'
    )


def _sandbox(
    *,
    run_id: str = RUN_ID,
    account_id: str | None = ACCOUNT_ID,
    user_id: str = USER_ID,
    provider_type: str | None = "codex-oauth-token",
    firewall_token: str | None = FIREWALL_TOKEN,
) -> dict:
    identity: dict[str, object] = {
        "userId": user_id,
        "orgId": ORG_ID,
    }
    if provider_type is not None:
        identity["providerType"] = provider_type
    if account_id is not None:
        identity["accountId"] = account_id
    entry: dict = {
        "runId": run_id,
        "subscriptionUsageIdentity": identity,
    }
    if firewall_token is not None:
        entry["firewallToken"] = firewall_token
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
    forwarded_headers: dict[str, str] | None = None,
) -> list[tuple[str, str, dict[str, object]]]:
    sent: list[tuple[str, str, dict[str, object]]] = []

    async def fake_send(request, body: bytes, _progress):
        if forwarded_headers is not None:
            forwarded_headers.update((k.lower(), v) for k, v in request.header_items())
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
            subscription_usage_webhook.platform_api,
            "get_api_url",
            return_value="https://api.okou.ai",
        ),
        patch.object(
            subscription_usage_webhook.platform_http_transport, "send", side_effect=fake_send
        ),
    ):
        subscription_usage_webhook.prepare_flow(
            flow, firewall_name, sandbox if sandbox is not None else _sandbox()
        )
        if confirm_auth:
            subscription_usage_webhook.confirm_auth_injected(flow)
        if stream_chunks is not None:
            mitm_addon.responseheaders(flow)
            assert "model_json_usage_finish" not in flow.metadata
            assert "model_sse_usage_finish" not in flow.metadata
            stream = response_stream(flow)
            for chunk in stream_chunks:
                assert stream(chunk) == chunk
        if release_before_finalize:
            subscription_usage_webhook.release_flow(flow)
        pending = mitm_addon.response(flow)
        if pending is not None:
            await pending
        if subscription_usage_webhook._forward_tasks:
            await asyncio.gather(*tuple(subscription_usage_webhook._forward_tasks))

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
    assert set(body) == {"accountId", "endpoint", "observedAtMs", "httpStatus", "responseBody"}
    assert body["accountId"] == ACCOUNT_ID
    assert body["endpoint"] == "codex_usage"
    assert body["httpStatus"] == 200
    assert isinstance(body["observedAtMs"], int)
    assert body["responseBody"] == json.dumps(payload, separators=(",", ":"))


async def test_codex_usage_requires_both_credentials_for_the_run_account() -> None:
    sandbox = _sandbox(account_id=OTHER_ACCOUNT_ID)
    [(_, _, body)] = await _run_and_capture(_make_flow(), sandbox=sandbox)
    assert body["accountId"] == OTHER_ACCOUNT_ID
    assert body["endpoint"] == "codex_usage"

    flow = _make_flow()
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = ["CHATGPT_ACCESS_TOKEN"]
    assert not await _run_and_capture(flow, sandbox=sandbox)


async def test_grok_settings_only_forward_the_bound_tier() -> None:
    name = "model-provider:grok"
    host = "cli-chat-proxy.grok.com"
    url = f"https://{host}/v1/settings"
    raw = b'{"subscription_tier":"supergrok","email":"private","config":{"creditUsagePercent":42}}'

    async def observe(*, target=url, content=raw, resolved="GROK_ACCESS_TOKEN", **kwargs):
        flow = _make_flow(url=target, trusted_host=host, content=content, **kwargs)
        flow.metadata[metadata_keys.FIREWALL_NAME] = name
        flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = [resolved]
        return await _run_and_capture(
            flow, firewall_name=name, sandbox=_sandbox(provider_type="grok")
        )

    [(_, _, body)] = await observe()
    assert body["accountId"] == ACCOUNT_ID
    assert body["endpoint"] == "grok_usage"
    assert body["responseBody"] == '{"subscription_tier":"supergrok"}'
    assert not await observe(target=url + "?team=other")
    assert not await observe(original_url=url + "?team=other")
    assert not await observe(method="POST")
    assert not await observe(run_id="another-run")
    assert not await observe(resolved="OTHER_TOKEN")
    assert not await observe(status_code=429, headers={"Retry-After": "900"})
    for value in (None, "", "  ", {"private": "data"}, ["supergrok"]):
        assert not await observe(content=json.dumps({"subscription_tier": value}).encode())
    assert not await observe(content=b'{"allow_access":true}')


async def test_grok_forwards_credits_and_honors_backoff_on_both_reads() -> None:
    name = "model-provider:grok"
    host = "cli-chat-proxy.grok.com"
    profile = f"https://{host}/v1/user?include=coding_data_team"
    billing = f"https://{host}/v1/billing"
    url = f"{billing}?format=credits"
    sandbox = _sandbox(provider_type="grok")
    raw = b'{"config":{"creditUsagePercent":42.5,"currentPeriod":{"type":"WEEKLY"}}}'
    forwarded = {}

    async def observe(*, target=url, resolved="GROK_ACCESS_TOKEN", context=sandbox, **kwargs):
        flow = _make_flow(url=target, trusted_host=host, content=raw, **kwargs)
        flow.metadata[metadata_keys.FIREWALL_NAME] = name
        flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = [resolved]
        return await _run_and_capture(
            flow, firewall_name=name, sandbox=context, forwarded_headers=forwarded
        )

    [(_, auth, body)] = await observe()
    assert auth == f"Bearer {FIREWALL_TOKEN}"
    assert body["accountId"] == ACCOUNT_ID
    assert body["endpoint"] == "grok_usage"
    assert body["responseBody"] == raw.decode()
    assert isinstance(body["observedAtMs"], int)
    for target in (billing, url + "&team=other", url + "&format=credits", billing + "?format=usd"):
        assert not await observe(target=target)
        assert not await observe(original_url=target)
    assert not await observe(method="POST")
    assert not await observe(run_id="another-run")
    assert not await observe(context=_sandbox())
    assert not await observe(resolved="OTHER_TOKEN")
    assert not await observe(status_code=401)
    assert not await observe(target=profile)

    for target, delay in ((url, "600"), (profile, "900")):
        [(_, _, backoff)] = await observe(
            target=target, status_code=429, headers={"Retry-After": delay}
        )
        assert forwarded["x-upstream-retry-after"] == delay
        assert backoff["accountId"] == ACCOUNT_ID
        assert backoff["endpoint"] == "grok_usage"
        assert backoff["httpStatus"] == 429
        assert "responseBody" not in backoff
    assert not await observe(
        target=profile, original_url=url, status_code=429, headers={"Retry-After": "900"}
    )


async def test_codex_credit_details_only_forward_the_exact_read() -> None:
    url = "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits"
    payload = b'{"credits":[{"status":"available","expires_at":"2030-01-01T00:00:00Z"}]}'
    sent = await _run_and_capture(_make_flow(url=url, content=payload))
    assert len(sent) == 1
    assert sent[0][2]["accountId"] == ACCOUNT_ID
    assert sent[0][2]["endpoint"] == "codex_reset_credits"
    assert sent[0][2]["responseBody"] == payload.decode()
    for flow in (
        _make_flow(url=url, method="POST"),
        _make_flow(url=f"{url}/consume"),
        _make_flow(url=url, status_code=401),
    ):
        assert await _run_and_capture(flow) == []


async def test_claude_usage_only_forwards_bound_oauth_reads() -> None:
    firewall = "model-provider:claude-code-oauth-usage"
    provider = "claude-code-oauth-token"
    secret = "CLAUDE_CODE_OAUTH_TOKEN"
    url = "https://api.anthropic.com/api/oauth/usage"
    payload = b'{"five_hour": {"utilization": 25}}'
    sandbox = _sandbox(provider_type=provider)

    async def observe(
        target: str = url,
        *,
        method: str = "GET",
        status: int = 200,
        injected: bool = True,
    ) -> list[tuple[str, str, dict[str, object]]]:
        flow = _make_flow(
            url=target,
            trusted_host="api.anthropic.com",
            method=method,
            status_code=status,
            content=payload,
        )
        flow.metadata[metadata_keys.FIREWALL_NAME] = firewall
        flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = [secret] if injected else []
        return await _run_and_capture(flow, firewall_name=firewall, sandbox=sandbox)

    [(webhook, auth, body)] = await observe()
    assert webhook == "https://api.okou.ai/api/webhooks/subscription-usage"
    assert auth == f"Bearer {FIREWALL_TOKEN}"
    assert body["endpoint"] == "claude_code_usage"
    assert body["accountId"] == ACCOUNT_ID
    assert body["responseBody"] == '{"five_hour":{"utilization":25}}'
    assert not await observe(url + "?other=1")
    assert not await observe("https://api.anthropic.com/api/oauth/profile")
    assert not await observe("https://api.anthropic.com/v1/messages", method="POST")
    assert not await observe(method="POST")
    assert not await observe(injected=False)
    for status in (401, 403, 429):
        assert not await observe(status=status)


async def test_skips_observation_when_missing_token_or_personal_identity() -> None:
    for sandbox in (
        _sandbox(provider_type=None, account_id=None),
        _sandbox(account_id=None),
        _sandbox(user_id=""),
        _sandbox(run_id="different-run"),
        _sandbox(firewall_token=None),
        _sandbox(firewall_token=""),
    ):
        flow = _make_flow()
        subscription_usage_webhook.prepare_flow(flow, FIREWALL, sandbox)
        subscription_usage_webhook.confirm_auth_injected(flow)
        assert subscription_usage_webhook.response_stream_observer(flow) is None
        sent = await _run_and_capture(
            _make_flow(content=b""), sandbox=sandbox, stream_chunks=[DEFAULT_VALID_BODY, b""]
        )
        assert sent == []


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
    flow.metadata[metadata_keys.CLI_AGENT_TYPE] = "codex"
    sent = await _run_and_capture(flow, stream_chunks=[compressed[:10], compressed[10:], b""])
    assert len(sent) == 1
    assert sent[0][2]["accountId"] == ACCOUNT_ID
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
    oversized = (
        b'{"plan_type":"' + b"a" * (subscription_usage_webhook.MAX_DECODED_BYTES + 64) + b'"}'
    )
    assert (
        await _run_and_capture(
            _make_flow(content=b""), stream_chunks=[oversized[:32768], oversized[32768:], b""]
        )
        == []
    )
    bomb = zstd.compress(oversized)
    assert len(bomb) < subscription_usage_webhook.MAX_DECODED_BYTES
    assert (
        await _run_and_capture(
            _make_flow(content=b"", headers={"content-encoding": "zstd"}),
            stream_chunks=[bomb, b""],
        )
        == []
    )

    # Decoded <= 64 KiB but compact JSON > 16 KiB is discarded.
    over_compact = (
        b'{"pad":"' + b"x" * (subscription_usage_webhook.MAX_COMPACT_JSON_BYTES + 1) + b'"}'
    )
    assert len(over_compact) <= subscription_usage_webhook.MAX_DECODED_BYTES
    assert await _run_and_capture(_make_flow(content=over_compact)) == []

    # Unsupported encoding fails in response_stream_observer and must not re-decode in finalize.
    flow_bad_enc = _make_flow(
        content=DEFAULT_VALID_BODY,
        headers={"content-encoding": "unsupported-codec"},
    )
    assert await _run_and_capture(flow_bad_enc, stream_chunks=[DEFAULT_VALID_BODY, b""]) == []


@pytest.mark.parametrize("status", [401, 429])
async def test_codex_quota_text_error_logs_only_the_http_error(tmp_path, status) -> None:
    log_path = tmp_path / "proxy.jsonl"
    flow = _make_flow(status_code=status, content=b"", headers={"content-type": "text/plain"})
    flow.metadata[metadata_keys.CLI_AGENT_TYPE] = "codex"
    flow.metadata[metadata_keys.SANDBOX_PROXY_LOG_PATH] = str(log_path)

    sent = await _run_and_capture(flow, stream_chunks=[b"quota unavailable", b""])

    [entry] = read_jsonl_entries_after_flush(log_path)
    assert (entry["type"], entry["status"]) == ("http_error", status)
    if status == 401:
        [(_, _, body)] = sent
        assert body["httpStatus"] == 401
        assert "responseBody" not in body
    else:
        assert sent == []


async def test_forwards_only_the_retry_deadline_for_bound_429_responses() -> None:
    headers = {"Retry-After": "1800", "Set-Cookie": "not-for-the-api"}
    forwarded: dict[str, str] = {}
    [(_, _, body)] = await _run_and_capture(
        _make_flow(status_code=429, headers=headers, content=b'{"error":"private"}'),
        forwarded_headers=forwarded,
    )
    assert body["httpStatus"] == 429
    assert "responseBody" not in body
    assert forwarded["x-upstream-retry-after"] == "1800"
    assert "set-cookie" not in forwarded
    assert not await _run_and_capture(
        _make_flow(status_code=429, headers=headers), confirm_auth=False
    )
    assert not await _run_and_capture(
        _make_flow(status_code=429, headers={"Retry-After": "9" * 129})
    )


async def test_forwards_401_without_body_and_rejects_non_object_or_invalid_json() -> None:
    sent_401 = await _run_and_capture(_make_flow(status_code=401, content=b'{"error":"expired"}'))
    assert len(sent_401) == 1
    assert sent_401[0][2]["endpoint"] == "codex_usage"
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


async def test_rejects_scoped_ipv6_post_auth_mutation_incomplete_auth_and_release() -> None:
    flow_scoped = _make_flow()
    flow_scoped.request.host = "fe80::1%eth0"
    flow_scoped.request.host_header = "chatgpt.com"
    assert await _run_and_capture(flow_scoped) == []

    # Post-auth mutation before finalize must be rejected.
    flow_mutated = _make_flow()
    with patch.object(subscription_usage_webhook.platform_http_transport, "send") as send_mock:
        subscription_usage_webhook.prepare_flow(flow_mutated, FIREWALL, _sandbox())
        subscription_usage_webhook.confirm_auth_injected(flow_mutated)
        flow_mutated.request.path = "/backend-api/wham/usage?mutated=1"
        subscription_usage_webhook.finalize_response(flow_mutated)
        assert not subscription_usage_webhook._forward_tasks
        send_mock.assert_not_called()

    assert await _run_and_capture(_make_flow(), release_before_finalize=True) == []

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


async def test_antigravity_forwards_load_and_quota_for_the_run_account() -> None:
    load_payload = {
        "cloudaicompanionProject": "proj-1",
        "paidTier": {"id": "g1-pro-tier", "name": "Google AI Pro"},
    }
    sent_load = await _run_and_capture(
        _make_antigravity_flow(
            url=ANTIGRAVITY_LOAD_URL,
            content=json.dumps(load_payload, indent=2).encode("utf-8"),
        ),
        sandbox=_sandbox(provider_type="antigravity"),
        firewall_name=ANTIGRAVITY_FIREWALL,
    )
    assert len(sent_load) == 1
    assert set(sent_load[0][2]) == {
        "accountId",
        "endpoint",
        "observedAtMs",
        "httpStatus",
        "responseBody",
    }
    assert sent_load[0][2]["accountId"] == ACCOUNT_ID
    assert sent_load[0][2]["endpoint"] == "antigravity_load_code_assist"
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
        sandbox=_sandbox(provider_type="antigravity"),
        firewall_name=ANTIGRAVITY_FIREWALL,
        stream_chunks=[compressed[:16], compressed[16:], b""],
    )
    assert len(sent_quota) == 1
    assert sent_quota[0][2]["accountId"] == ACCOUNT_ID
    assert sent_quota[0][2]["endpoint"] == "antigravity_quota_summary"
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
        sandbox=_sandbox(provider_type="antigravity"),
        firewall_name=ANTIGRAVITY_FIREWALL,
    )
    assert len(sent_403_json) == 1
    assert sent_403_json[0][2]["endpoint"] == "antigravity_quota_summary"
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
        sandbox=_sandbox(provider_type="antigravity"),
        firewall_name=ANTIGRAVITY_FIREWALL,
    )
    assert len(sent_403_html) == 1
    assert sent_403_html[0][2]["endpoint"] == "antigravity_load_code_assist"
    assert sent_403_html[0][2]["httpStatus"] == 403
    assert "responseBody" not in sent_403_html[0][2]

    # Antigravity 401 is handled by MITM auth cache invalidation, not usage webhook.
    assert (
        await _run_and_capture(
            _make_antigravity_flow(status_code=401, content=b'{"error":"unauthenticated"}'),
            sandbox=_sandbox(provider_type="antigravity"),
            firewall_name=ANTIGRAVITY_FIREWALL,
        )
        == []
    )


async def test_antigravity_requires_matching_run_identity_and_exact_requests() -> None:
    # Missing personal subscription identity or wrong provider identity.
    assert (
        await _run_and_capture(
            _make_antigravity_flow(),
            sandbox=_sandbox(provider_type=None, account_id=None),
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

    # Missing ANTIGRAVITY_ACCESS_TOKEN in resolved secrets or denied firewall flow.
    assert (
        await _run_and_capture(
            _make_antigravity_flow(resolved_secrets=[]),
            sandbox=_sandbox(provider_type="antigravity"),
            firewall_name=ANTIGRAVITY_FIREWALL,
        )
        == []
    )
    denied = _make_antigravity_flow(status_code=403)
    denied.metadata[metadata_keys.FIREWALL_ACTION] = "DENY"
    assert (
        await _run_and_capture(
            denied,
            sandbox=_sandbox(provider_type="antigravity"),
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
                sandbox=_sandbox(provider_type="antigravity"),
                firewall_name=ANTIGRAVITY_FIREWALL,
            )
            == []
        )
