"""Trusted MITM corroboration for Codex running-sandbox subscription usage reads."""

from __future__ import annotations

import asyncio
import gzip
import json
import urllib.parse
import zlib
from collections.abc import Iterator
from pathlib import Path

import brotli
import pytest

import auth
import flow_metadata_keys as metadata_keys
import mitm_addon
import registry
import response_streaming
import runner_control
import subscription_usage_corroboration
from tests.control_helpers import exchange, running_control_server
from tests.flow_helpers import response_stream


def _available_observations(result: dict[str, object]) -> list[dict[str, object]]:
    assert result["state"] == "available"
    raw = result["observations"]
    assert isinstance(raw, list)
    items: list[dict[str, object]] = []
    for entry in raw:
        assert isinstance(entry, dict)
        items.append(entry)
    return items


def _result_data(reply: dict[str, object]) -> dict[str, object]:
    assert reply["type"] == "result"
    data = reply["data"]
    assert isinstance(data, dict)
    return data


def _as_dict(value: object) -> dict[str, object]:
    assert isinstance(value, dict)
    return value


def _sandbox_entry(
    *,
    run_id: str = "run-1",
    user_id: str = "user-1",
    org_id: str = "org-1",
    account_id: str = "acct-1",
    registered_at: int = 1_700_000_000_000,
    extra_secret_meta: dict | None = None,
) -> dict:
    secret_meta = {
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
    if extra_secret_meta:
        secret_meta.update(extra_secret_meta)
    return {
        "runId": run_id,
        "sandboxId": f"sb-{run_id}",
        "registeredAt": registered_at,
        "subscriptionUsageIdentity": {
            "userId": user_id,
            "orgId": org_id,
            "providerType": "codex-oauth-token",
            "accountId": account_id,
        },
        "secretConnectorMetadataMap": secret_meta,
    }


def _register_sandboxes(entries: dict[str, dict]) -> None:
    subscription_usage_corroboration.reconcile(entries, object())


def _make_usage_flow(
    real_flow,
    *,
    run_id: str = "run-1",
    method: str = "GET",
    url: str = "https://chatgpt.com/backend-api/wham/usage",
    port: int = 443,
    firewall_name: str = "model-provider:codex-oauth-token",
    sandbox: dict | None = None,
    resolved_secrets: list[str] | None = None,
    status_code: int = 200,
    content_encoding: str | None = None,
):
    sandbox_data = sandbox if sandbox is not None else _sandbox_entry(run_id=run_id)
    parsed = urllib.parse.urlsplit(url)
    path = parsed.path or "/"
    if parsed.query:
        path = f"{path}?{parsed.query}"
    flow = real_flow(
        scheme=parsed.scheme or "https",
        method=method,
        host=parsed.hostname or "chatgpt.com",
        port=port,
        path=path,
        response_status=status_code,
        response_encoding=content_encoding,
    )
    flow.metadata[metadata_keys.SANDBOX_RUN_ID] = run_id
    flow.metadata[metadata_keys.FIREWALL_NAME] = firewall_name
    subscription_usage_corroboration.prepare_flow(flow, firewall_name, sandbox_data)
    if resolved_secrets is not None:
        flow.metadata[metadata_keys.AUTH_RESOLVED_SECRETS] = list(resolved_secrets)
        subscription_usage_corroboration.confirm_auth_injected(flow)
    return flow


def _deliver_response(flow, chunks: list[bytes]) -> None:
    response_streaming.configure_response_stream(flow, websocket_header_work_limit=1024)
    stream = response_stream(flow)
    for chunk in chunks:
        assert stream(chunk) == chunk
        if response_streaming.has_pending_response_inspection(flow):
            asyncio.run(response_streaming.drain_response_inspection(flow))
    assert stream(b"") == b""
    if response_streaming.has_pending_response_inspection(flow):
        asyncio.run(response_streaming.drain_response_inspection(flow))
    subscription_usage_corroboration.finalize_response(flow)


@pytest.fixture(autouse=True)
def _reset_corroboration() -> Iterator[None]:
    subscription_usage_corroboration.reset_for_tests()
    yield
    subscription_usage_corroboration.reset_for_tests()


def _valid_usage_payload() -> dict:
    return {
        "plan_type": "pro",
        "rate_limit": {
            "primary_window": {
                "used_percent": 37.5,
                "limit_window_seconds": 18_000,
                "reset_at": 1_800_000_000,
                "reset_after_seconds": 9_000,
            },
            "secondary_window": {
                "used_percent": 12,
                "limit_window_seconds": 604_800,
                "reset_at": 1_800_500_000,
                "reset_after_seconds": 500_000,
            },
        },
        "credits": {
            "unlimited": False,
            "balance": "14.25",
        },
        "rate_limit_reset_credits": {
            "available_count": 2,
        },
        "private_prompt_echo": "must-never-be-retained",
    }


@pytest.mark.parametrize(
    ("encoding", "encoder"),
    [
        (None, lambda data: data),
        ("gzip", gzip.compress),
        ("deflate", zlib.compress),
        ("br", brotli.compress),
    ],
)
def test_corroborates_exact_usage_response_across_content_encodings(real_flow, encoding, encoder):
    sandbox = _sandbox_entry(run_id="run-enc")
    _register_sandboxes({"10.0.0.1": sandbox})
    flow = _make_usage_flow(
        real_flow,
        run_id="run-enc",
        sandbox=sandbox,
        resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
        content_encoding=encoding,
    )
    raw = encoder(json.dumps(_valid_usage_payload()).encode("utf-8"))
    mid = max(1, len(raw) // 2)
    _deliver_response(flow, [raw[:mid], raw[mid:]])

    result = subscription_usage_corroboration.observations("run-enc", after_seq=0)
    assert result["runId"] == "run-enc"
    assert result["latestSeq"] == 1
    [obs] = _available_observations(result)
    assert obs["seq"] == 1
    assert obs["httpStatus"] == 200
    assert obs["bodyVerified"] is True
    observed_at_ms = obs["observedAtMs"]
    assert isinstance(observed_at_ms, int)
    assert observed_at_ms > 0
    assert obs["body"] == {
        "planType": "pro",
        "primaryWindow": {
            "usedPercent": 37.5,
            "limitWindowSeconds": 18_000,
            "resetAtEpochSeconds": 1_800_000_000,
            "resetAfterSeconds": 9_000,
        },
        "secondaryWindow": {
            "usedPercent": 12.0,
            "limitWindowSeconds": 604_800,
            "resetAtEpochSeconds": 1_800_500_000,
            "resetAfterSeconds": 500_000,
        },
        "credits": {
            "unlimited": False,
            "balance": 14.25,
        },
        "resetCreditsAvailableCount": 2,
    }
    assert "must-never-be-retained" not in json.dumps(obs)


@pytest.mark.parametrize(
    "overrides",
    [
        {"method": "POST"},
        {"url": "https://chatgpt.com/backend-api/wham/usage?extra=1"},
        {"url": "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits"},
        {"url": "https://evil.example.com/backend-api/wham/usage"},
        {"port": 8443},
        {"firewall_name": "model-provider:other"},
        {"resolved_secrets": ["CHATGPT_ACCESS_TOKEN"]},
        {"resolved_secrets": ["CHATGPT_ACCOUNT_ID"]},
        {"resolved_secrets": None},
    ],
)
def test_ignores_flows_failing_exact_request_firewall_or_auth_invariants(real_flow, overrides):
    sandbox = _sandbox_entry(run_id="run-reject")
    _register_sandboxes({"10.0.0.1": sandbox})
    kwargs = {
        "run_id": "run-reject",
        "sandbox": sandbox,
        "resolved_secrets": ["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
    }
    kwargs.update(overrides)
    flow = _make_usage_flow(real_flow, **kwargs)
    _deliver_response(flow, [json.dumps(_valid_usage_payload()).encode("utf-8")])

    result = subscription_usage_corroboration.observations("run-reject", after_seq=0)
    assert result["state"] == "available"
    assert result["latestSeq"] == 0
    assert result["observations"] == []


def test_ignores_ambiguous_or_mismatched_secret_bindings(real_flow):
    ambiguous = _sandbox_entry(
        run_id="run-ambig",
        extra_secret_meta={
            "OTHER_CODEX_SECRET": {
                "sourceType": "model-provider",
                "sourceUserId": "user-1",
                "sourceId": "acct-other",
                "metadataKey": "codex-oauth-token",
            }
        },
    )
    _register_sandboxes({"10.0.0.1": ambiguous})
    flow = _make_usage_flow(
        real_flow,
        run_id="run-ambig",
        sandbox=ambiguous,
        resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
    )
    _deliver_response(flow, [json.dumps(_valid_usage_payload()).encode("utf-8")])
    assert subscription_usage_corroboration.observations("run-ambig") == {
        "state": "unavailable",
        "runId": "run-ambig",
    }

    wrong_user = _sandbox_entry(run_id="run-user")
    wrong_user["secretConnectorMetadataMap"]["CHATGPT_ACCESS_TOKEN"]["sourceUserId"] = "other-user"
    _register_sandboxes({"10.0.0.2": wrong_user})
    flow2 = _make_usage_flow(
        real_flow,
        run_id="run-user",
        sandbox=wrong_user,
        resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
    )
    _deliver_response(flow2, [json.dumps(_valid_usage_payload()).encode("utf-8")])
    assert subscription_usage_corroboration.observations("run-user") == {
        "state": "unavailable",
        "runId": "run-user",
    }


@pytest.mark.parametrize(
    "raw_body",
    [
        pytest.param(b'{"plan_type":"pro","plan_type":"free"}', id="duplicate-key"),
        pytest.param(b'{"rate_limit":{"primary_window":{"used_percent":NaN}}}', id="nan"),
        pytest.param(b'{"rate_limit":{"primary_window":{"used_percent":Infinity}}}', id="infinity"),
        pytest.param(b'{"rate_limit":{"primary_window":{"used_percent":true}}}', id="bool-percent"),
        pytest.param(b'{"plan_type":123}', id="non-string-plan-type"),
        pytest.param(b'{"a":' + b"[" * 20 + b"1" + b"]" * 20 + b"}", id="depth-exceeded"),
        pytest.param(b"{" + b'"pad":"' + b"x" * (65 * 1024) + b'"}', id="oversized-65kb"),
        pytest.param(b"not json at all", id="malformed-json"),
    ],
)
def test_unverified_or_oversized_or_malformed_200_emits_body_verified_false(real_flow, raw_body):
    sandbox = _sandbox_entry(run_id="run-bad-body")
    _register_sandboxes({"10.0.0.1": sandbox})
    flow = _make_usage_flow(
        real_flow,
        run_id="run-bad-body",
        sandbox=sandbox,
        resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
    )
    _deliver_response(flow, [raw_body])

    result = subscription_usage_corroboration.observations("run-bad-body", after_seq=0)
    [obs] = _available_observations(result)
    assert obs["httpStatus"] == 200
    assert obs["bodyVerified"] is False
    assert "body" not in obs


def test_unknown_plan_type_is_omitted_without_failing_body_verification(real_flow):
    sandbox = _sandbox_entry(run_id="run-unknown-plan")
    _register_sandboxes({"10.0.0.1": sandbox})
    flow = _make_usage_flow(
        real_flow,
        run_id="run-unknown-plan",
        sandbox=sandbox,
        resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
    )
    payload = _valid_usage_payload()
    payload["plan_type"] = "unknown"
    _deliver_response(flow, [json.dumps(payload).encode("utf-8")])

    result = subscription_usage_corroboration.observations("run-unknown-plan", after_seq=0)
    [obs] = _available_observations(result)
    assert obs["httpStatus"] == 200
    assert obs["bodyVerified"] is True
    body = _as_dict(obs["body"])
    assert "planType" not in body
    assert _as_dict(body["primaryWindow"])["usedPercent"] == 37.5


def test_non_200_records_status_without_body_and_aborted_flow_emits_nothing(real_flow):
    sandbox = _sandbox_entry(run_id="run-401")
    _register_sandboxes({"10.0.0.1": sandbox})

    flow_401 = _make_usage_flow(
        real_flow,
        run_id="run-401",
        sandbox=sandbox,
        resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
        status_code=401,
    )
    _deliver_response(flow_401, [b'{"detail":"expired token"}'])

    flow_aborted = _make_usage_flow(
        real_flow,
        run_id="run-401",
        sandbox=sandbox,
        resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
        status_code=200,
    )
    response_streaming.configure_response_stream(flow_aborted, websocket_header_work_limit=1024)
    response_stream(flow_aborted)(b'{"plan_type":"pro"')
    # Aborted / error path releases without finalizing.
    subscription_usage_corroboration.release_flow(flow_aborted)

    result = subscription_usage_corroboration.observations("run-401", after_seq=0)
    assert result["latestSeq"] == 1
    [obs] = _available_observations(result)
    assert obs["httpStatus"] == 401
    assert obs["bodyVerified"] is False
    assert "body" not in obs


def test_control_socket_cursor_filtering_and_registry_reconcile_pruning(real_flow, tmp_path: Path):
    sandbox_a = _sandbox_entry(run_id="run-ctl", account_id="acct-a", registered_at=100)
    _register_sandboxes({"10.0.0.1": sandbox_a})

    for pct in (10, 25):
        payload = _valid_usage_payload()
        payload["rate_limit"]["primary_window"]["used_percent"] = pct
        flow = _make_usage_flow(
            real_flow,
            run_id="run-ctl",
            sandbox=sandbox_a,
            resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
        )
        _deliver_response(flow, [json.dumps(payload).encode("utf-8")])

    server = runner_control.ControlServer(
        tmp_path,
        "gen-1",
        subscription_usage_observations=subscription_usage_corroboration.observations,
    )
    with running_control_server(server):
        full = exchange(
            tmp_path,
            {
                "requestId": "req-1",
                "generation": "gen-1",
                "method": "subscription_usage.observations",
                "params": {"runId": "run-ctl", "afterSeq": 0},
            },
        )
        full_data = _result_data(full)
        assert full_data["latestSeq"] == 2
        assert [obs["seq"] for obs in _available_observations(full_data)] == [1, 2]

        after_one = exchange(
            tmp_path,
            {
                "requestId": "req-2",
                "generation": "gen-1",
                "method": "subscription_usage.observations",
                "params": {"runId": "run-ctl", "afterSeq": 1},
            },
        )
        after_one_obs = _available_observations(_result_data(after_one))
        assert [obs["seq"] for obs in after_one_obs] == [2]
        assert _as_dict(_as_dict(after_one_obs[0]["body"])["primaryWindow"])["usedPercent"] == 25.0

        # Re-registering the same runId with a new registeredAt or accountId prunes prior state.
        sandbox_b = _sandbox_entry(run_id="run-ctl", account_id="acct-b", registered_at=200)
        _register_sandboxes({"10.0.0.1": sandbox_b})
        after_rereg = exchange(
            tmp_path,
            {
                "requestId": "req-3",
                "generation": "gen-1",
                "method": "subscription_usage.observations",
                "params": {"runId": "run-ctl", "afterSeq": 0},
            },
        )
        after_rereg_data = _result_data(after_rereg)
        assert after_rereg_data["latestSeq"] == 0
        assert _available_observations(after_rereg_data) == []

        # Unregistering removes the run immediately.
        _register_sandboxes({})
        after_unreg = exchange(
            tmp_path,
            {
                "requestId": "req-4",
                "generation": "gen-1",
                "method": "subscription_usage.observations",
                "params": {"runId": "run-ctl", "afterSeq": 0},
            },
        )
        assert after_unreg["type"] == "result"
        assert after_unreg["data"] == {"state": "unavailable", "runId": "run-ctl"}

        # Invalid params fail closed.
        bad = exchange(
            tmp_path,
            {
                "requestId": "req-5",
                "generation": "gen-1",
                "method": "subscription_usage.observations",
                "params": {"runId": "run-ctl", "afterSeq": -1},
            },
        )
        assert bad["type"] == "error"
        assert bad["code"] == "invalid_request"


def test_mitm_addon_hooks_wire_corroboration_end_to_end(real_flow):
    sandbox = _sandbox_entry(run_id="run-e2e")
    _register_sandboxes({"10.0.0.9": sandbox})
    flow = _make_usage_flow(
        real_flow,
        run_id="run-e2e",
        sandbox=sandbox,
        resolved_secrets=["CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"],
    )
    response_streaming.configure_response_stream(flow, websocket_header_work_limit=1024)
    response_stream(flow)(json.dumps(_valid_usage_payload()).encode("utf-8"))
    response_stream(flow)(b"")
    mitm_addon._finish_response_handling(
        flow,
        run_id="run-e2e",
        latency_ms=10,
        original_url="https://chatgpt.com/backend-api/wham/usage",
        firewall_action="ALLOW",
    )

    result = subscription_usage_corroboration.observations("run-e2e", after_seq=0)
    assert result["latestSeq"] == 1
    assert _available_observations(result)[0]["bodyVerified"] is True
    # Confirm registry & auth modules expose our wired hooks without errors.
    assert callable(auth._finalize_firewall_auth_success)
    assert callable(registry.reset_cache_for_tests)
