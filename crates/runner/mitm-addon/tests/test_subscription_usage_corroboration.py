"""Tests for bounded allowlisted Codex subscription-usage MITM observation."""

from __future__ import annotations

import gzip
import json
from unittest.mock import patch

import pytest
from mitmproxy.test import tflow

import flow_metadata_keys as metadata_keys
import subscription_usage_corroboration as corroboration

RUN_ID = "11111111-1111-4111-8111-111111111111"
ACCOUNT_ID = "22222222-2222-4222-8222-222222222222"
OTHER_ACCOUNT_ID = "33333333-3333-4333-8333-333333333333"
USER_ID = "user_alpha"
ORG_ID = "org_alpha"
FIREWALL = "model-provider:codex-oauth-token"


def _sandbox(
    *,
    run_id: str = RUN_ID,
    account_id: str = ACCOUNT_ID,
    user_id: str = USER_ID,
    provider_type: str = "codex-oauth-token",
    metadata_map: dict | None = None,
) -> dict:
    return {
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


def _make_flow(
    *,
    method: str = "GET",
    url: str = "https://chatgpt.com/backend-api/wham/usage",
    trusted_host: str = "chatgpt.com",
    run_id: str = RUN_ID,
    status_code: int = 200,
    content: bytes = b"{}",
    headers: dict[str, str] | None = None,
):
    flow = tflow.tflow(resp=True)
    flow.request.method = method
    flow.request.url = url
    flow.metadata[metadata_keys.SANDBOX_RUN_ID] = run_id
    flow.metadata[metadata_keys.TRUSTED_AUTHORITY_HOST] = trusted_host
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
) -> list[dict[str, object]]:
    emitted: list[bytes] = []
    with patch.object(
        corroboration.addon_process_logging,
        "write_addon_pipe_record",
        side_effect=emitted.append,
    ):
        corroboration.prepare_flow(flow, firewall_name, sandbox or _sandbox())
        if confirm_auth:
            corroboration.confirm_auth_injected(flow)
        if stream_chunks is not None:
            observer = corroboration.response_stream_observer(flow)
            if observer is not None:
                for chunk in stream_chunks:
                    observer(chunk)
        corroboration.finalize_response(flow)

    parsed: list[dict[str, object]] = []
    for raw in emitted:
        assert raw.startswith(corroboration.PREFIX)
        assert raw.endswith(b"\n")
        parsed.append(json.loads(raw.removeprefix(corroboration.PREFIX).decode("utf-8")))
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


def test_streams_gzip_chunks_and_discards_overflow_over_64kib() -> None:
    compressed = gzip.compress(json.dumps({"plan_type": "plus"}).encode("utf-8"))
    flow = _make_flow(content=b"", headers={"content-encoding": "gzip"})
    records = _run_and_capture(
        flow,
        stream_chunks=[compressed[:10], compressed[10:], b""],
    )
    assert len(records) == 1
    assert records[0]["body"] == {"planType": "plus"}

    oversized = b'{"plan_type":"' + b"a" * (corroboration.MAX_DECODED_BYTES + 64) + b'"}'
    flow_big = _make_flow(content=b"")
    assert (
        _run_and_capture(flow_big, stream_chunks=[oversized[:32768], oversized[32768:], b""]) == []
    )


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
        "credits": {"unlimited": False},
    }


def test_emits_401_without_body_and_ignores_429_503_and_invalid_200() -> None:
    records_401 = _run_and_capture(_make_flow(status_code=401, content=b'{"error":"expired"}'))
    assert len(records_401) == 1
    assert records_401[0]["httpStatus"] == 401
    assert "body" not in records_401[0]

    assert _run_and_capture(_make_flow(status_code=429, content=b"{}")) == []
    assert _run_and_capture(_make_flow(status_code=503, content=b"{}")) == []
    assert _run_and_capture(_make_flow(status_code=200, content=b"not-json")) == []


@pytest.mark.parametrize(
    "overrides",
    [
        {"method": "POST"},
        {"url": "http://chatgpt.com/backend-api/wham/usage"},
        {"url": "https://chatgpt.com/backend-api/wham/usage?extra=1"},
        {"url": "https://chatgpt.com/backend-api/wham/usage/extra"},
        {"trusted_host": "evil.example.com"},
    ],
)
def test_rejects_non_exact_request(overrides: dict) -> None:
    flow = _make_flow(**overrides)
    assert _run_and_capture(flow) == []


def test_rejects_ambiguous_missing_or_uninjected_auth() -> None:
    # Missing CHATGPT_ACCOUNT_ID in secretConnectorMetadataMap
    partial_map = {
        "CHATGPT_ACCESS_TOKEN": {
            "sourceType": "model-provider",
            "sourceUserId": USER_ID,
            "sourceId": ACCOUNT_ID,
            "metadataKey": "codex-oauth-token",
        }
    }
    assert _run_and_capture(_make_flow(), sandbox=_sandbox(metadata_map=partial_map)) == []

    # Conflicting extra Codex account binding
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

    # Auth not confirmed injected
    assert _run_and_capture(_make_flow(), confirm_auth=False) == []

    # Only one alias injected
    flow = _make_flow()
    flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = ["CHATGPT_ACCESS_TOKEN"]
    assert _run_and_capture(flow) == []

    # URL rewritten or firewall errored
    flow_rw = _make_flow()
    flow_rw.metadata[metadata_keys.AUTH_URL_REWRITE] = True
    assert _run_and_capture(flow_rw) == []

    flow_err = _make_flow()
    flow_err.metadata[metadata_keys.FIREWALL_ACTION] = "DENY"
    assert _run_and_capture(flow_err) == []
