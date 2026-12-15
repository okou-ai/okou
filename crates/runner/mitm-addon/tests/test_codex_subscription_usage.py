"""Tests for bounded allowlisted Codex subscription-usage MITM observation."""

from __future__ import annotations

import gzip
import json
from compression import zstd
from unittest.mock import patch

import pytest
from mitmproxy.test import tflow

import codex_subscription_usage
import flow_metadata_keys as metadata_keys

RUN_ID = "11111111-1111-4111-8111-111111111111"
ACCOUNT_ID = "22222222-2222-4222-8222-222222222222"
OTHER_ACCOUNT_ID = "33333333-3333-4333-8333-333333333333"
USER_ID = "user_alpha"
ORG_ID = "org_alpha"
FIREWALL = "model-provider:codex-oauth-token"
DEFAULT_VALID_BODY = b'{"plan_type":"pro"}'


def _sandbox(
    *,
    run_id: str = RUN_ID,
    account_id: str = ACCOUNT_ID,
    user_id: str = USER_ID,
    provider_type: str = "codex-oauth-token",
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


def _run_and_capture(
    flow,
    *,
    sandbox: dict | None = None,
    firewall_name: str = FIREWALL,
    stream_chunks: list[bytes] | None = None,
    confirm_auth: bool = True,
    release_before_finalize: bool = False,
) -> list[dict[str, object]]:
    emitted: list[bytes] = []
    with patch.object(
        codex_subscription_usage.addon_process_logging,
        "write_addon_pipe_record",
        side_effect=emitted.append,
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

    parsed: list[dict[str, object]] = []
    for raw in emitted:
        assert raw.startswith(codex_subscription_usage.PREFIX)
        assert raw.endswith(b"\n")
        parsed.append(json.loads(raw.removeprefix(codex_subscription_usage.PREFIX).decode("utf-8")))
    return parsed


def test_emits_allowlisted_fields_and_strips_raw_pii() -> None:
    payload = {
        "plan_type": "pro",
        "email": "secret@example.com",
        "account_name": "Should Not Appear",
        "rate_limit": {
            "primary_window": {
                "used_percent": 42.5,
                "limit_window_seconds": 18000,
                "reset_at": 1_800_000_000,
                "reset_after_seconds": 3600,
            },
            "secondary_window": {
                "used_percent": 0,
                "limit_window_seconds": 604800,
                "reset_at": 1_800_600_000,
            },
        },
        "credits": {"unlimited": False, "balance": "12.50"},
        "rate_limit_reset_credits": {"available_count": 3},
    }
    flow = _make_flow(content=json.dumps(payload).encode("utf-8"))
    records = _run_and_capture(flow)
    assert len(records) == 1
    record = records[0]
    assert record["runId"] == RUN_ID
    assert record["accountId"] == ACCOUNT_ID
    assert record["httpStatus"] == 200
    assert isinstance(record["observedAtMs"], int)
    assert record["body"] == {
        "planType": "pro",
        "primaryWindow": {
            "usedPercent": 42.5,
            "limitWindowSeconds": 18000,
            "resetAtEpochSeconds": 1_800_000_000,
            "resetAfterSeconds": 3600,
        },
        "secondaryWindow": {
            "usedPercent": 0.0,
            "limitWindowSeconds": 604800,
            "resetAtEpochSeconds": 1_800_600_000,
        },
        "credits": {"unlimited": False, "balance": 12.5},
        "resetCreditsAvailableCount": 3,
    }


def test_skips_observation_when_sandbox_is_not_opted_in() -> None:
    for sandbox in (
        _sandbox(observe_subscription_usage=False),
        _sandbox(observe_subscription_usage=None),
    ):
        flow = _make_flow()
        codex_subscription_usage.prepare_flow(flow, FIREWALL, sandbox)
        codex_subscription_usage.confirm_auth_injected(flow)
        assert codex_subscription_usage.response_stream_observer(flow) is None
        assert _run_and_capture(_make_flow(), sandbox=sandbox) == []


def test_accepts_transparent_proxy_ipv4_and_ipv6_requests() -> None:
    for raw_host in ("104.18.32.47", "2606:4700::1"):
        flow = _make_flow(
            url="https://chatgpt.com/backend-api/wham/usage",
            original_url="https://chatgpt.com/backend-api/wham/usage",
        )
        flow.request.host = raw_host
        flow.request.host_header = "chatgpt.com"
        records = _run_and_capture(flow)
        assert len(records) == 1
        assert records[0]["body"] == {"planType": "pro"}


def test_streams_gzip_chunks_and_discards_overflow_and_unsupported_encoding() -> None:
    compressed = gzip.compress(json.dumps({"plan_type": "plus"}).encode("utf-8"))
    flow = _make_flow(content=b"", headers={"content-encoding": "gzip"})
    records = _run_and_capture(
        flow,
        stream_chunks=[compressed[:10], compressed[10:], b""],
    )
    assert len(records) == 1
    assert records[0]["body"] == {"planType": "plus"}

    oversized = b'{"plan_type":"' + b"a" * (codex_subscription_usage.MAX_DECODED_BYTES + 64) + b'"}'
    flow_big = _make_flow(content=b"")
    assert (
        _run_and_capture(flow_big, stream_chunks=[oversized[:32768], oversized[32768:], b""]) == []
    )

    # Unsupported encoding fails in response_stream_observer and must not re-decode in finalize.
    flow_bad_enc = _make_flow(
        content=DEFAULT_VALID_BODY,
        headers={"content-encoding": "unsupported-codec"},
    )
    assert _run_and_capture(flow_bad_enc, stream_chunks=[DEFAULT_VALID_BODY, b""]) == []


def test_decodes_streamed_and_buffered_zstd_and_rejects_truncated_or_bomb() -> None:
    compressed = zstd.compress(json.dumps({"plan_type": "team"}).encode("utf-8"))
    streamed = _make_flow(content=b"", headers={"content-encoding": "zstd"})
    records = _run_and_capture(
        streamed,
        stream_chunks=[compressed[:8], compressed[8:], b""],
    )
    assert len(records) == 1
    assert records[0]["body"] == {"planType": "team"}

    buffered = _make_flow(content=compressed, headers={"content-encoding": "zstd"})
    buffered_records = _run_and_capture(buffered)
    assert len(buffered_records) == 1
    assert buffered_records[0]["body"] == {"planType": "team"}

    truncated = _make_flow(content=b"", headers={"content-encoding": "zstd"})
    assert _run_and_capture(truncated, stream_chunks=[compressed[:-3], b""]) == []

    # Small compressed payload expanding beyond MAX_DECODED_BYTES must be rejected.
    bomb_plain = (
        b'{"plan_type":"' + b"a" * (codex_subscription_usage.MAX_DECODED_BYTES + 256) + b'"}'
    )
    bomb = zstd.compress(bomb_plain)
    assert len(bomb) < codex_subscription_usage.MAX_DECODED_BYTES
    flow_bomb = _make_flow(content=b"", headers={"content-encoding": "zstd"})
    assert _run_and_capture(flow_bomb, stream_chunks=[bomb, b""]) == []


def test_malformed_credits_does_not_discard_valid_windows() -> None:
    payload = {
        "plan_type": "unknown",
        "rate_limit": {"primary_window": {"used_percent": 15, "limit_window_seconds": 18000}},
        "credits": {"unlimited": False, "balance": "not-a-number"},
    }
    records = _run_and_capture(_make_flow(content=json.dumps(payload).encode("utf-8")))
    assert len(records) == 1
    assert records[0]["body"] == {
        "primaryWindow": {"usedPercent": 15.0, "limitWindowSeconds": 18000},
        "credits": {"unlimited": False, "balance": None},
    }


def test_out_of_range_window_timing_omits_optional_fields_without_dropping_quota() -> None:
    payload = {
        "plan_type": "pro",
        "rate_limit": {
            "primary_window": {
                "used_percent": 100,
                "limit_window_seconds": 0,
                "reset_at": 1_800_000_000.9,
                "reset_after_seconds": -1,
            },
            "secondary_window": {
                "used_percent": 40,
                "limit_window_seconds": 604800,
                "reset_after_seconds": 12.5,
            },
        },
    }
    records = _run_and_capture(_make_flow(content=json.dumps(payload).encode("utf-8")))
    assert len(records) == 1
    assert records[0]["body"] == {
        "planType": "pro",
        "primaryWindow": {
            "usedPercent": 100.0,
            "resetAtEpochSeconds": 1_800_000_000,
        },
        "secondaryWindow": {
            "usedPercent": 40.0,
            "limitWindowSeconds": 604800,
            "resetAfterSeconds": 12,
        },
    }


def test_emits_401_without_body_and_ignores_non_200_401_and_invalid_200() -> None:
    records_401 = _run_and_capture(_make_flow(status_code=401, content=b'{"error":"expired"}'))
    assert len(records_401) == 1
    assert records_401[0]["httpStatus"] == 401
    assert "body" not in records_401[0]

    assert _run_and_capture(_make_flow(status_code=429)) == []
    assert _run_and_capture(_make_flow(status_code=503)) == []
    for bad_body in (
        b"not-json",
        b"{}",
        b'{"plan_type":"unknown"}',
        b'{"plan_type":"pro\\nnewline"}',
        b'{"rate_limit":{"primary_window":{}}}',
        b'{"rate_limit":{"primary_window":{"limit_window_seconds":18000}}}',
        b'{"rate_limit":{"primary_window":{"used_percent":50,"reset_after_seconds":"soon"}}}',
        b'{"rate_limit":{"primary_window":{"used_percent":50,"limit_window_seconds":true}}}',
        b'{"plan_type":"pro","plan_type":"plus"}',
        b'{"rate_limit":{"primary_window":{"used_percent":NaN}}}',
        b'{"rate_limit":{"primary_window":{"used_percent":Infinity}}}',
    ):
        assert _run_and_capture(_make_flow(status_code=200, content=bad_body)) == []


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
def test_rejects_non_exact_request(overrides: dict) -> None:
    flow = _make_flow(**overrides)
    assert _run_and_capture(flow) == []


def test_rejects_scoped_ipv6_and_post_auth_mutation_and_release() -> None:
    flow_scoped = _make_flow()
    flow_scoped.request.host = "fe80::1%eth0"
    flow_scoped.request.host_header = "chatgpt.com"
    assert _run_and_capture(flow_scoped) == []

    # Post-auth mutation before finalize must be rejected.
    flow_mutated = _make_flow()
    emitted: list[bytes] = []
    with patch.object(
        codex_subscription_usage.addon_process_logging,
        "write_addon_pipe_record",
        side_effect=emitted.append,
    ):
        codex_subscription_usage.prepare_flow(flow_mutated, FIREWALL, _sandbox())
        codex_subscription_usage.confirm_auth_injected(flow_mutated)
        flow_mutated.request.path = "/backend-api/wham/usage?mutated=1"
        codex_subscription_usage.finalize_response(flow_mutated)
    assert emitted == []

    # Release before finalize discards state without emitting.
    assert _run_and_capture(_make_flow(), release_before_finalize=True) == []


def test_rejects_ambiguous_missing_or_uninjected_auth() -> None:
    partial_map = {
        "CHATGPT_ACCESS_TOKEN": {
            "sourceType": "model-provider",
            "sourceUserId": USER_ID,
            "sourceId": ACCOUNT_ID,
            "metadataKey": "codex-oauth-token",
        }
    }
    assert _run_and_capture(_make_flow(), sandbox=_sandbox(metadata_map=partial_map)) == []

    ambiguous_map = {
        **_sandbox()["secretConnectorMetadataMap"],
        "EXTRA_TOKEN": {
            "sourceType": "model-provider",
            "sourceUserId": USER_ID,
            "sourceId": OTHER_ACCOUNT_ID,
            "metadataKey": "codex-oauth-token",
        },
    }
    assert _run_and_capture(_make_flow(), sandbox=_sandbox(metadata_map=ambiguous_map)) == []

    assert _run_and_capture(_make_flow(), confirm_auth=False) == []

    flow = _make_flow()
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = ["CHATGPT_ACCESS_TOKEN"]
    assert _run_and_capture(flow) == []

    flow_rw = _make_flow()
    flow_rw.metadata[metadata_keys.AUTH_URL_REWRITE] = True
    assert _run_and_capture(flow_rw) == []

    flow_err = _make_flow()
    flow_err.metadata[metadata_keys.FIREWALL_ACTION] = "DENY"
    assert _run_and_capture(flow_err) == []


def _make_ephemeral_rule(
    *,
    host: str = "chatgpt.com",
    port: int = 443,
    path: str = "/backend-api/wham/usage",
    inject_headers: tuple[tuple[bytes, bytes], ...] = (
        (b"authorization", b"Bearer secret-token"),
        (b"chatgpt-account-id", b"acct-123"),
    ),
) -> codex_subscription_usage.ephemeral_registry.Rule:
    return codex_subscription_usage.ephemeral_registry.Rule(
        host=host,
        port=port,
        methods=frozenset({"GET"}),
        path_prefixes=(),
        exact_paths=frozenset({path}),
        inject_headers=inject_headers,
        strip_headers=frozenset({b"cookie"}),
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


def test_ephemeral_observes_usage_and_reset_credit_details_streamed_and_buffered() -> None:
    usage_payload = {
        "plan_type": "pro",
        "email": "private@example.com",
        "rate_limit": {
            "primary_window": {"used_percent": 30, "limit_window_seconds": 18000},
        },
        "credits": {"unlimited": False, "balance": "12.50"},
        "rate_limit_reset_credits": {"available_count": 2},
    }
    compressed = gzip.compress(json.dumps(usage_payload).encode("utf-8"))
    flow = _make_ephemeral_flow(content=b"", headers={"content-encoding": "gzip"})
    rule = _make_ephemeral_rule(path="/backend-api/wham/usage")
    codex_subscription_usage.prepare_ephemeral_flow(flow, rule, "/backend-api/wham/usage")
    observer = codex_subscription_usage.ephemeral_response_stream_observer(flow)
    assert observer is not None
    observer(compressed[:12])
    observer(compressed[12:])
    observer(b"")
    usage_body, details = codex_subscription_usage.finalize_ephemeral_response(flow)
    assert details is None
    assert usage_body == {
        "planType": "pro",
        "primaryWindow": {"usedPercent": 30.0, "limitWindowSeconds": 18000},
        "credits": {"unlimited": False, "balance": 12.5},
        "resetCreditsAvailableCount": 2,
    }

    details_payload = {
        "credits": [
            {"status": "used", "expires_at": "2099-01-01T00:00:00Z"},
            {"status": "available", "expires_at": "2020-01-01T00:00:00Z"},
            {"status": "available", "expires_at": "2099-06-02T12:00:00Z"},
            {"status": "available", "expires_at": "2099-06-01T12:00:00+00:00"},
            {"status": "available", "expires_at": None},
        ]
    }
    zstd_details = zstd.compress(json.dumps(details_payload).encode("utf-8"))
    details_flow = _make_ephemeral_flow(
        url="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        content=b"",
        headers={"content-encoding": "zstd"},
    )
    details_rule = _make_ephemeral_rule(path="/backend-api/wham/rate-limit-reset-credits")
    codex_subscription_usage.prepare_ephemeral_flow(
        details_flow, details_rule, "/backend-api/wham/rate-limit-reset-credits"
    )
    details_observer = codex_subscription_usage.ephemeral_response_stream_observer(details_flow)
    assert details_observer is not None
    details_observer(zstd_details)
    details_observer(b"")
    usage_body2, details2 = codex_subscription_usage.finalize_ephemeral_response(details_flow)
    assert usage_body2 is None
    assert details2 == {"nextExpiresAt": "2099-06-01T12:00:00Z"}

    # Empty credits list is a valid fetched result with nextExpiresAt=None.
    empty_flow = _make_ephemeral_flow(
        url="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        content=b'{"credits":[]}',
    )
    codex_subscription_usage.prepare_ephemeral_flow(
        empty_flow, details_rule, "/backend-api/wham/rate-limit-reset-credits"
    )
    assert codex_subscription_usage.finalize_ephemeral_response(empty_flow) == (
        None,
        {"nextExpiresAt": None},
    )


def test_ephemeral_rejects_unauthenticated_query_malformed_and_released_flows() -> None:
    # Missing required injected headers must not attach observation.
    missing_auth = _make_ephemeral_rule(inject_headers=((b"authorization", b"Bearer token"),))
    flow_unauth = _make_ephemeral_flow()
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_unauth, missing_auth, "/backend-api/wham/usage"
    )
    assert codex_subscription_usage.ephemeral_response_stream_observer(flow_unauth) is None
    assert codex_subscription_usage.finalize_ephemeral_response(flow_unauth) == (None, None)

    # Query string must not be observed.
    flow_query = _make_ephemeral_flow(url="https://chatgpt.com/backend-api/wham/usage?foo=1")
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_query, _make_ephemeral_rule(), "/backend-api/wham/usage"
    )
    assert codex_subscription_usage.finalize_ephemeral_response(flow_query) == (None, None)

    # Malformed reset-credit details body returns None (unavailable, not cached).
    details_rule = _make_ephemeral_rule(path="/backend-api/wham/rate-limit-reset-credits")
    for bad_body in (b"not-json", b'{"credits":"bad"}', b'{"credits":[123]}'):
        flow_bad = _make_ephemeral_flow(
            url="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
            content=bad_body,
        )
        codex_subscription_usage.prepare_ephemeral_flow(
            flow_bad, details_rule, "/backend-api/wham/rate-limit-reset-credits"
        )
        assert codex_subscription_usage.finalize_ephemeral_response(flow_bad) == (None, None)

    # Release discards buffered state before finalize.
    flow_released = _make_ephemeral_flow()
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_released, _make_ephemeral_rule(), "/backend-api/wham/usage"
    )
    codex_subscription_usage.release_ephemeral_flow(flow_released)
    assert codex_subscription_usage.finalize_ephemeral_response(flow_released) == (None, None)


def test_handles_overflowing_json_integers_and_rfc3339_boundary_offsets_without_crashing() -> None:
    huge_int = "1" + ("0" * 310)

    # Overflowing JSON integer in used_percent is rejected cleanly without raising OverflowError.
    bad_percent_body = (
        f'{{"rate_limit":{{"primary_window":{{"used_percent":{huge_int}}}}}}}'.encode()
    )
    assert _run_and_capture(_make_flow(content=bad_percent_body)) == []

    flow_ephemeral_percent = _make_ephemeral_flow(content=bad_percent_body)
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_ephemeral_percent, _make_ephemeral_rule(), "/backend-api/wham/usage"
    )
    assert codex_subscription_usage.finalize_ephemeral_response(flow_ephemeral_percent) == (
        None,
        None,
    )

    # Overflowing JSON integer in credits.balance degrades to None while preserving windows.
    huge_balance_body = (
        f'{{"rate_limit":{{"primary_window":{{"used_percent":42}}}},'
        f'"credits":{{"unlimited":false,"balance":{huge_int}}}}}'.encode()
    )
    flow_ephemeral_balance = _make_ephemeral_flow(content=huge_balance_body)
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_ephemeral_balance, _make_ephemeral_rule(), "/backend-api/wham/usage"
    )
    assert codex_subscription_usage.finalize_ephemeral_response(flow_ephemeral_balance) == (
        {
            "primaryWindow": {"usedPercent": 42.0},
            "credits": {"unlimited": False, "balance": None},
        },
        None,
    )

    # Boundary RFC 3339 offsets that overflow UTC datetime year bounds are ignored cleanly.
    details_rule = _make_ephemeral_rule(path="/backend-api/wham/rate-limit-reset-credits")
    overflow_only_details = json.dumps(
        {
            "credits": [
                {"status": "available", "expires_at": "9999-12-31T23:59:59-05:00"},
                {"status": "available", "expires_at": "0001-01-01T00:00:00+05:00"},
            ]
        }
    ).encode("utf-8")
    flow_overflow_only = _make_ephemeral_flow(
        url="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        content=overflow_only_details,
    )
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_overflow_only, details_rule, "/backend-api/wham/rate-limit-reset-credits"
    )
    assert codex_subscription_usage.finalize_ephemeral_response(flow_overflow_only) == (
        None,
        {"nextExpiresAt": None},
    )

    overflow_with_valid_details = json.dumps(
        {
            "credits": [
                {"status": "available", "expires_at": "9999-12-31T23:59:59-05:00"},
                {"status": "available", "expires_at": "0001-01-01T00:00:00+05:00"},
                {"status": "available", "expires_at": "2099-07-01T00:00:00Z"},
            ]
        }
    ).encode("utf-8")
    flow_details = _make_ephemeral_flow(
        url="https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
        content=overflow_with_valid_details,
    )
    codex_subscription_usage.prepare_ephemeral_flow(
        flow_details, details_rule, "/backend-api/wham/rate-limit-reset-credits"
    )
    assert codex_subscription_usage.finalize_ephemeral_response(flow_details) == (
        None,
        {"nextExpiresAt": "2099-07-01T00:00:00Z"},
    )
