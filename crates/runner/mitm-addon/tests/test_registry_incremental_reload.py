"""Tests for per-sandbox incremental registry reloads and builtin resolution caching."""

import asyncio
import hashlib
import json
import os
import threading
from pathlib import Path
from unittest.mock import patch

import pytest

import builtin_base_url
import builtin_host_policy
import flow_metadata_keys as metadata_keys
import matching
import mitm_addon
import registry
import registry_control
import registry_observation
import runner_control
from firewall_auth_cache import FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE
from tests.auth_state_helpers import auth_cache_key, has_auth_state, set_cached_headers
from tests.control_helpers import (
    control_connection,
    exchange,
    frame,
    read_reply,
    registry_apply_request,
    registry_status_request,
)
from tests.process_log_helpers import capture_addon_process_events
from tests.registry_builtin_helpers import (
    cache_firewall,
    first_firewall_core,
    write_catalog_cache,
    write_registry_with_cache,
)
from tests.registry_helpers import builtin_sandbox, inline_sandbox, write_multi_sandbox_registry

_CUSTOM_CONNECTOR_ID = "660e8400-e29b-41d4-a716-446655440001"
_SOURCE_ID_A = "550e8400-e29b-41d4-a716-446655440001"
_SOURCE_ID_B = "550e8400-e29b-41d4-a716-446655440002"
_BASE_MTIME_NS = 1_700_000_000_000_000_000


def _write_registry_step(path: Path, sandboxes: dict, step: int) -> str:
    write_multi_sandbox_registry(path, sandboxes)
    mtime_ns = _BASE_MTIME_NS + step
    os.utime(path, ns=(mtime_ns, mtime_ns))
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _write_catalog_step(
    path: Path,
    *,
    digest_char: str,
    version: str,
    firewalls: dict[str, dict],
    step: int,
) -> None:
    write_catalog_cache(
        path,
        digest=f"sha256:{digest_char * 64}",
        version=version,
        firewalls=firewalls,
    )
    mtime_ns = _BASE_MTIME_NS + step
    os.utime(path, ns=(mtime_ns, mtime_ns))


def _mixed_builtin_and_custom_sandbox(run_id: str, builtin_name: str, source_id: str) -> dict:
    return {
        "runId": run_id,
        "billableFirewalls": [],
        "cliAgentType": "claude-code",
        "connectorRuntimeTargets": [
            {"kind": "builtin", "connectorSlug": builtin_name},
            {"kind": "custom", "customConnectorId": _CUSTOM_CONNECTOR_ID},
        ],
        "firewalls": [
            {"kind": "builtin", "name": builtin_name, "sourceId": source_id},
            {
                "kind": "inline",
                "customConnectorId": _CUSTOM_CONNECTOR_ID,
                "firewall": {
                    "name": "custom-api",
                    "apis": [
                        {
                            "base": "https://custom.example.com",
                            "auth": {},
                            "permissions": [{"name": "read", "rules": ["GET /custom"]}],
                        }
                    ],
                },
            },
        ],
        "networkPolicies": {
            builtin_name: {"allow": ["read"], "deny": [], "unknownPolicy": "deny"},
            "custom-api": {"allow": ["read"], "deny": [], "unknownPolicy": "deny"},
        },
    }


def _subdomain_firewall(name: str) -> dict:
    return {
        "name": name,
        "apis": [
            {
                "base": "https://${{ vars.SUBDOMAIN }}.example.com",
                "hostPolicy": {
                    "kind": "providerOwned",
                    "suffixes": ["example.com"],
                },
                "auth": {"headers": {"Authorization": "Bearer ${{ secrets.TOKEN }}"}},
                "permissions": [{"name": "read", "rules": ["GET /items"]}],
            }
        ],
    }


def test_single_sandbox_add_and_remove_reuses_unchanged_compiled_entries_and_prunes_caches(
    tmp_path, mitm_ctx
):
    path = tmp_path / "registry.json"
    cache_path = tmp_path / "builtin-firewall-catalog-cache.json"
    _write_catalog_step(
        cache_path,
        digest_char="a",
        version="catalog-a",
        firewalls={
            "alpha": cache_firewall("alpha", "https://alpha.example.com"),
            "beta": cache_firewall("beta", "https://beta.example.com"),
        },
        step=1,
    )
    sb1 = _mixed_builtin_and_custom_sandbox("run-1", "alpha", _SOURCE_ID_A)
    sb2 = builtin_sandbox("run-2", "beta")
    _write_registry_step(path, {"10.200.0.1": sb1, "10.200.0.2": sb2}, step=1)

    with mitm_ctx(
        registry_path=str(path),
        builtin_firewall_catalog_cache_path=str(cache_path),
    ):
        state1 = registry.load_registry_state(str(path))
        assert not isinstance(state1, registry.RegistryUnavailable)
        gen1_sb1 = getattr(
            state1.sandboxes["10.200.0.1"], FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE
        )
        run1_auth_key = auth_cache_key(run_id="run-1", api_id="run-1:0")
        run2_auth_key = auth_cache_key(run_id="run-2", api_id="run-2:0")
        set_cached_headers(run1_auth_key, headers={"Authorization": "Bearer run-1"})
        set_cached_headers(run2_auth_key, headers={"Authorization": "Bearer run-2"})

        sb3 = _mixed_builtin_and_custom_sandbox("run-3", "alpha", _SOURCE_ID_B)
        _write_registry_step(
            path,
            {"10.200.0.1": sb1, "10.200.0.2": sb2, "10.200.0.3": sb3},
            step=2,
        )
        with (
            patch.object(
                builtin_base_url,
                "resolve_base_url_template",
                wraps=builtin_base_url.resolve_base_url_template,
            ) as resolve_base,
            patch.object(
                builtin_host_policy,
                "validate_credentialed_builtin_base",
                wraps=builtin_host_policy.validate_credentialed_builtin_base,
            ) as validate_policy,
        ):
            state2 = registry.load_registry_state(str(path))

        assert not isinstance(state2, registry.RegistryUnavailable)
        # Adding a sandbox referencing already-cached builtin "alpha" reuses both
        # the resolved builtin template and compiled core without re-validating.
        assert resolve_base.call_count == 0
        assert validate_policy.call_count == 0

        # Unchanged sandboxes reuse compiled matchers, custom projections, and policies.
        assert state2.compiled_firewalls["10.200.0.1"] is state1.compiled_firewalls["10.200.0.1"]
        assert (
            state2.compiled_custom_firewalls["10.200.0.1"]
            is state1.compiled_custom_firewalls["10.200.0.1"]
        )
        assert (
            state2.compiled_network_policies["10.200.0.1"]
            is state1.compiled_network_policies["10.200.0.1"]
        )
        assert state2.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]
        assert (
            state2.compiled_network_policies["10.200.0.2"]
            is state1.compiled_network_policies["10.200.0.2"]
        )

        # Fresh RegistrySandboxInfo shell preserves prior snapshot's generation.
        assert state2.sandboxes["10.200.0.1"] is not state1.sandboxes["10.200.0.1"]
        gen2_sb1 = getattr(
            state2.sandboxes["10.200.0.1"], FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE
        )
        assert gen2_sb1 > gen1_sb1
        assert (
            getattr(state1.sandboxes["10.200.0.1"], FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE)
            == gen1_sb1
        )

        # Added sandbox shares compiled builtin core with 10.200.0.1 but keeps
        # isolated firewall/API shells and run-scoped IDs.
        assert first_firewall_core(state2.compiled_firewalls["10.200.0.3"]) is first_firewall_core(
            state2.compiled_firewalls["10.200.0.1"]
        )
        assert state2.sandboxes["10.200.0.3"]["firewalls"][0]["apis"][0]["id"] == "run-3:0"
        assert state2.sandboxes["10.200.0.3"]["firewalls"][0]["apis"][0]["sourceId"] == _SOURCE_ID_B
        assert state2.sandboxes["10.200.0.1"]["firewalls"][0]["apis"][0]["id"] == "run-1:0"
        assert (
            state2.sandboxes["10.200.0.3"]["firewalls"][0]
            is not state2.sandboxes["10.200.0.1"]["firewalls"][0]
        )

        # API entry identity with compiled match results remains intact on reused entries.
        reused_match = matching.match_compiled_firewall_request(
            "https://alpha.example.com/items",
            "GET",
            state2.compiled_firewalls["10.200.0.1"],
            state2.compiled_network_policies["10.200.0.1"],
        )
        assert isinstance(reused_match, matching.FirewallAllow)
        assert reused_match.api_entry is state2.sandboxes["10.200.0.1"]["firewalls"][0]["apis"][0]

        # Remove 10.200.0.2 (the sole consumer of builtin "beta").
        _write_registry_step(path, {"10.200.0.1": sb1, "10.200.0.3": sb3}, step=3)
        state3 = registry.load_registry_state(str(path))

        assert not isinstance(state3, registry.RegistryUnavailable)
        assert "10.200.0.2" not in state3.sandboxes
        assert "10.200.0.2" not in state3.compiled_firewalls
        assert "10.200.0.2" not in state3.compiled_network_policies
        assert state3.compiled_firewalls["10.200.0.1"] is state1.compiled_firewalls["10.200.0.1"]
        assert state3.compiled_firewalls["10.200.0.3"] is state2.compiled_firewalls["10.200.0.3"]
        assert {key[0] for key in registry._registry_state.builtin_firewall_core_cache} == {"alpha"}
        assert {key[0] for key in registry._registry_state.builtin_firewall_resolved_cache} == {
            "alpha"
        }
        assert has_auth_state(run1_auth_key)
        assert not has_auth_state(run2_auth_key)


def test_reused_sandbox_shell_isolates_auth_identity_cache_across_snapshots(tmp_path):
    path = tmp_path / "registry.json"
    sb1 = inline_sandbox("run-1")
    sb2 = inline_sandbox("run-2")
    _write_registry_step(path, {"10.200.0.1": sb1}, step=1)

    state1 = registry.load_registry_state(str(path))
    assert not isinstance(state1, registry.RegistryUnavailable)
    first_info = state1.sandboxes["10.200.0.1"]
    first_gen = getattr(first_info, FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE)
    marker = object()
    first_info["_firewallAuthIdentityCache"] = marker

    _write_registry_step(path, {"10.200.0.1": sb1, "10.200.0.2": sb2}, step=2)
    state2 = registry.load_registry_state(str(path))
    assert not isinstance(state2, registry.RegistryUnavailable)
    second_info = state2.sandboxes["10.200.0.1"]
    second_gen = getattr(second_info, FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE)

    assert second_info is not first_info
    assert "_firewallAuthIdentityCache" not in second_info
    assert first_info["_firewallAuthIdentityCache"] is marker
    assert second_gen > first_gen
    assert getattr(first_info, FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE) == first_gen


def test_modified_sandbox_recompiles_including_json_type_and_validity_transitions(
    tmp_path, mitm_ctx
):
    path = tmp_path / "registry.json"
    cache_path = tmp_path / "builtin-firewall-catalog-cache.json"
    _write_catalog_step(
        cache_path,
        digest_char="a",
        version="catalog-a",
        firewalls={"sub": _subdomain_firewall("sub")},
        step=1,
    )
    sb1 = {
        **builtin_sandbox("run-1", "sub", {"SUBDOMAIN": "acme"}),
        "runDiagnostics": 1,
        "networkPolicies": {"sub": {"allow": ["read"], "deny": [], "unknownPolicy": "deny"}},
    }
    sb2 = inline_sandbox("run-2")
    _write_registry_step(
        path,
        {"10.200.0.1": sb1, "10.200.0.2": sb2, "10.200.0.9": "broken"},
        step=1,
    )

    with mitm_ctx(
        registry_path=str(path),
        builtin_firewall_catalog_cache_path=str(cache_path),
    ):
        with capture_addon_process_events():
            state1 = registry.load_registry_state(str(path))
        assert not isinstance(state1, registry.RegistryUnavailable)
        assert state1.sandboxes["10.200.0.1"]["runDiagnostics"] == 1
        assert state1.sandboxes["10.200.0.1"]["runDiagnostics"] is not True
        assert state1.invalid_sandboxes["10.200.0.9"].reason == "invalid_sandbox_entry"

        # JSON type-only change: 1 -> True must NOT reuse cached entry despite Python 1 == True.
        sb1_bool = {**sb1, "runDiagnostics": True}
        _write_registry_step(
            path,
            {"10.200.0.1": sb1_bool, "10.200.0.2": sb2, "10.200.0.9": "broken"},
            step=2,
        )
        with capture_addon_process_events():
            state2 = registry.load_registry_state(str(path))
        assert not isinstance(state2, registry.RegistryUnavailable)
        assert state2.sandboxes["10.200.0.1"]["runDiagnostics"] is True
        assert (
            state2.compiled_firewalls["10.200.0.1"] is not state1.compiled_firewalls["10.200.0.1"]
        )
        assert state2.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]
        assert state2.invalid_sandboxes["10.200.0.9"] is state1.invalid_sandboxes["10.200.0.9"]

        # Modify baseUrlVars and networkPolicies on 10.200.0.1 while 10.200.0.2 stays reused.
        sb1_beta = {
            **builtin_sandbox("run-1", "sub", {"SUBDOMAIN": "beta"}),
            "runDiagnostics": True,
            "networkPolicies": {"sub": {"allow": [], "deny": ["read"], "unknownPolicy": "deny"}},
        }
        _write_registry_step(
            path,
            {"10.200.0.1": sb1_beta, "10.200.0.2": sb2, "10.200.0.9": "broken"},
            step=3,
        )
        with capture_addon_process_events():
            state3 = registry.load_registry_state(str(path))
        assert not isinstance(state3, registry.RegistryUnavailable)
        assert (
            state3.sandboxes["10.200.0.1"]["firewalls"][0]["apis"][0]["base"]
            == "https://beta.example.com"
        )
        blocked = matching.match_compiled_firewall_request(
            "https://beta.example.com/items",
            "GET",
            state3.compiled_firewalls["10.200.0.1"],
            state3.compiled_network_policies["10.200.0.1"],
        )
        assert isinstance(blocked, matching.FirewallBlock)
        assert state3.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]

        # Valid -> invalid -> valid transition on 10.200.0.1.
        _write_registry_step(
            path,
            {"10.200.0.1": {"runId": ""}, "10.200.0.2": sb2},
            step=4,
        )
        with capture_addon_process_events():
            state4 = registry.load_registry_state(str(path))
        assert not isinstance(state4, registry.RegistryUnavailable)
        assert "10.200.0.1" not in state4.sandboxes
        assert state4.invalid_sandboxes["10.200.0.1"].reason == "empty_run_id"
        assert state4.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]
        assert registry._registry_state.builtin_firewall_core_cache == {}
        assert registry._registry_state.builtin_firewall_resolved_cache == {}

        _write_registry_step(
            path,
            {"10.200.0.1": sb1_bool, "10.200.0.2": sb2},
            step=5,
        )
        state5 = registry.load_registry_state(str(path))
        assert not isinstance(state5, registry.RegistryUnavailable)
        assert "10.200.0.1" in state5.sandboxes
        assert state5.invalid_sandboxes == {}
        assert (
            state5.sandboxes["10.200.0.1"]["firewalls"][0]["apis"][0]["base"]
            == "https://acme.example.com"
        )
        assert state5.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]


def test_catalog_change_and_outage_invalidate_builtin_entries_while_reusing_inline_entries(
    tmp_path, mitm_ctx
):
    path = tmp_path / "registry.json"
    cache_path = tmp_path / "builtin-firewall-catalog-cache.json"
    _write_catalog_step(
        cache_path,
        digest_char="a",
        version="catalog-v1",
        firewalls={"alpha": cache_firewall("alpha", "https://alpha-v1.example.com")},
        step=1,
    )
    sandboxes = {
        "10.200.0.1": builtin_sandbox("run-alpha", "alpha"),
        "10.200.0.2": inline_sandbox("run-inline"),
        "10.200.0.3": builtin_sandbox("run-late", "late-connector"),
    }
    _write_registry_step(path, sandboxes, step=1)

    with mitm_ctx(
        registry_path=str(path),
        builtin_firewall_catalog_cache_path=str(cache_path),
    ):
        state1 = registry.load_registry_state(str(path))
        assert not isinstance(state1, registry.RegistryUnavailable)
        v1_api = state1.sandboxes["10.200.0.1"]["firewalls"][0]["apis"][0]
        v1_policy = v1_api[builtin_host_policy.BUILTIN_HOST_POLICY_RUNTIME_MARKER]
        assert v1_api["base"] == "https://alpha-v1.example.com"
        assert state1.omitted_builtin_firewalls == {"10.200.0.3": frozenset({"late-connector"})}

        # Update catalog: alpha changes base and late-connector appears; registry file unchanged.
        _write_catalog_step(
            cache_path,
            digest_char="b",
            version="catalog-v2",
            firewalls={
                "alpha": cache_firewall("alpha", "https://alpha-v2.example.com"),
                "late-connector": cache_firewall("late-connector", "https://late.example.com"),
            },
            step=2,
        )
        state2 = registry.load_registry_state(str(path))
        assert not isinstance(state2, registry.RegistryUnavailable)
        v2_api = state2.sandboxes["10.200.0.1"]["firewalls"][0]["apis"][0]
        v2_policy = v2_api[builtin_host_policy.BUILTIN_HOST_POLICY_RUNTIME_MARKER]
        assert v2_api["base"] == "https://alpha-v2.example.com"
        assert v2_policy is not v1_policy
        assert first_firewall_core(state2.compiled_firewalls["10.200.0.1"]) is not (
            first_firewall_core(state1.compiled_firewalls["10.200.0.1"])
        )
        assert state2.omitted_builtin_firewalls == {}
        assert (
            state2.sandboxes["10.200.0.3"]["firewalls"][0]["apis"][0]["base"]
            == "https://late.example.com"
        )
        # Inline-only sandbox stays reused across catalog updates.
        assert state2.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]
        assert (
            state2.compiled_network_policies["10.200.0.2"]
            is state1.compiled_network_policies["10.200.0.2"]
        )
        assert len(registry._registry_state.builtin_firewall_resolved_cache) == 2
        assert len(registry._registry_state.builtin_firewall_core_cache) == 2

        # Catalog outage invalidates builtin sandboxes, clears builtin caches,
        # and keeps inline sandboxes reused.
        cache_path.unlink()
        with capture_addon_process_events():
            state3 = registry.load_registry_state(str(path))
        assert not isinstance(state3, registry.RegistryUnavailable)
        assert set(state3.invalid_sandboxes) == {"10.200.0.1", "10.200.0.3"}
        assert state3.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]
        assert registry._registry_state.builtin_firewall_core_cache == {}
        assert registry._registry_state.builtin_firewall_resolved_cache == {}

        # Catalog recovery re-evaluates previously invalid builtin sandboxes.
        _write_catalog_step(
            cache_path,
            digest_char="b",
            version="catalog-v2",
            firewalls={
                "alpha": cache_firewall("alpha", "https://alpha-v2.example.com"),
                "late-connector": cache_firewall("late-connector", "https://late.example.com"),
            },
            step=3,
        )
        state4 = registry.load_registry_state(str(path))
        assert not isinstance(state4, registry.RegistryUnavailable)
        assert state4.invalid_sandboxes == {}
        assert set(state4.sandboxes) == {"10.200.0.1", "10.200.0.2", "10.200.0.3"}
        assert state4.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]


@pytest.mark.parametrize("failure_mode", ["stat_failed", "read_failed", "parse_failed"])
def test_registry_unavailable_clears_incremental_and_resolved_caches_fail_closed(
    tmp_path, mitm_ctx, failure_mode: str
):
    path, cache_path = write_registry_with_cache(
        tmp_path,
        {
            "10.200.0.1": builtin_sandbox("run-1", "alpha"),
            "10.200.0.2": inline_sandbox("run-2"),
        },
        {"alpha": cache_firewall("alpha", "https://alpha.example.com")},
    )
    os.utime(path, ns=(_BASE_MTIME_NS + 1, _BASE_MTIME_NS + 1))

    with mitm_ctx(
        registry_path=str(path),
        builtin_firewall_catalog_cache_path=str(cache_path),
    ):
        state1 = registry.load_registry_state(str(path))
        assert not isinstance(state1, registry.RegistryUnavailable)
        assert len(registry._registry_state.cached_sandboxes) == 2
        assert len(registry._registry_state.builtin_firewall_core_cache) == 1
        assert len(registry._registry_state.builtin_firewall_resolved_cache) == 1

        if failure_mode == "stat_failed":
            path.unlink()
        elif failure_mode == "read_failed":
            with path.open("wb") as oversized:
                oversized.truncate(registry.MAX_REGISTRY_BYTES + 1)
        else:
            path.write_text("{broken")
            os.utime(path, ns=(_BASE_MTIME_NS + 2, _BASE_MTIME_NS + 2))

        with capture_addon_process_events():
            unavailable = registry.load_registry_state(str(path))

        assert isinstance(unavailable, registry.RegistryUnavailable)
        assert unavailable.reason == failure_mode
        assert registry.get_sandbox_context("10.200.0.1", str(path)) is None
        assert registry._registry_state.cached_sandboxes == {}
        assert registry._registry_state.builtin_firewall_core_cache == {}
        assert registry._registry_state.builtin_firewall_resolved_cache == {}

        # Recover cleanly from scratch without stale state.
        _write_registry_step(
            path,
            {
                "10.200.0.1": builtin_sandbox("run-1", "alpha"),
                "10.200.0.2": inline_sandbox("run-2"),
            },
            step=3,
        )
        recovered = registry.load_registry_state(str(path))
        assert not isinstance(recovered, registry.RegistryUnavailable)
        assert set(recovered.sandboxes) == {"10.200.0.1", "10.200.0.2"}
        assert (
            recovered.compiled_firewalls["10.200.0.2"]
            is not state1.compiled_firewalls["10.200.0.2"]
        )


def test_cold_load_caches_builtin_resolution_across_sandboxes(tmp_path, mitm_ctx):
    path, cache_path = write_registry_with_cache(
        tmp_path,
        {
            "10.200.0.1": builtin_sandbox("run-1", "sub", {"SUBDOMAIN": "acme"}),
            "10.200.0.2": builtin_sandbox("run-2", "sub", {"SUBDOMAIN": "acme"}),
            "10.200.0.3": builtin_sandbox("run-3", "sub", {"SUBDOMAIN": "acme"}),
            "10.200.0.4": builtin_sandbox("run-4", "sub", {"SUBDOMAIN": "beta"}),
        },
        {"sub": _subdomain_firewall("sub")},
    )

    with (
        mitm_ctx(
            registry_path=str(path),
            builtin_firewall_catalog_cache_path=str(cache_path),
        ),
        patch.object(
            builtin_base_url,
            "resolve_base_url_template",
            wraps=builtin_base_url.resolve_base_url_template,
        ) as resolve_base,
        patch.object(
            builtin_host_policy,
            "validate_credentialed_builtin_base",
            wraps=builtin_host_policy.validate_credentialed_builtin_base,
        ) as validate_policy,
    ):
        state = registry.load_registry_state(str(path))

    assert not isinstance(state, registry.RegistryUnavailable)
    # 4 sandboxes, 2 distinct (name, baseUrlVars) pairs -> resolved only twice.
    assert resolve_base.call_count == 2
    assert validate_policy.call_count == 2
    assert len(registry._registry_state.builtin_firewall_resolved_cache) == 2

    acme1_api = state.sandboxes["10.200.0.1"]["firewalls"][0]["apis"][0]
    acme2_api = state.sandboxes["10.200.0.2"]["firewalls"][0]["apis"][0]
    beta_api = state.sandboxes["10.200.0.4"]["firewalls"][0]["apis"][0]
    assert acme1_api is not acme2_api
    assert acme1_api["id"] == "run-1:0"
    assert acme2_api["id"] == "run-2:0"
    assert beta_api["id"] == "run-4:0"
    assert acme1_api["base"] == "https://acme.example.com"
    assert acme2_api["base"] == "https://acme.example.com"
    assert beta_api["base"] == "https://beta.example.com"
    assert (
        acme1_api[builtin_host_policy.BUILTIN_HOST_POLICY_RUNTIME_MARKER]
        is acme2_api[builtin_host_policy.BUILTIN_HOST_POLICY_RUNTIME_MARKER]
    )


def _response_data(response: dict[str, object]) -> dict:
    assert response["type"] == "result", response
    data = response["data"]
    assert isinstance(data, dict)
    return data


async def test_request_path_synchronous_revocation_and_registry_apply_receipts(
    tmp_path, mitm_ctx, real_flow, fake_firewall_headers
):
    path = tmp_path / "registry.json"
    owner = registry_control.RegistryControl(asyncio.get_running_loop(), str(path))
    server = runner_control.ControlServer(tmp_path, "generation-1", owner)
    server.start()
    try:
        sb1 = {
            **inline_sandbox("run-1"),
            "sandboxToken": "tok-1",
            "firewallToken": "fw-1",
            "networkPolicies": {
                "example": {"allow": ["read"], "deny": [], "unknownPolicy": "deny"}
            },
        }
        sb1["firewalls"][0]["firewall"]["apis"][0]["auth"] = {
            "headers": {"Authorization": "Bearer ${{ secrets.API_TOKEN }}"}
        }
        sb2 = inline_sandbox("run-2")
        sb2["firewalls"][0]["firewall"]["apis"][0]["auth"] = {}
        sb2["networkPolicies"] = {
            "example": {"allow": ["read"], "deny": [], "unknownPolicy": "deny"}
        }
        digest1 = _write_registry_step(path, {"10.200.0.1": sb1, "10.200.0.2": sb2}, step=1)

        with (
            mitm_ctx(registry_path=str(path)),
            fake_firewall_headers(headers={"Authorization": "Bearer injected-secret"}) as fetch,
        ):
            data1 = _response_data(
                await asyncio.to_thread(exchange, tmp_path, registry_apply_request(digest1))
            )
            assert data1["state"] == "applied"
            assert data1["snapshot"]["validEntries"] == 2

            allow1 = real_flow(
                with_response=False,
                client_ip="10.200.0.1",
                host="api.example.com",
                path="/items",
            )
            await mitm_addon.request(allow1)
            assert allow1.response is None
            assert allow1.request.headers["Authorization"] == "Bearer injected-secret"
            assert allow1.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
            assert fetch.await_count == 1

            # Remove 10.200.0.1 on disk; request path must observe revocation synchronously
            # even before a registry.apply control request arrives: no credentials injected.
            digest2 = _write_registry_step(path, {"10.200.0.2": sb2}, step=2)
            revoked = real_flow(
                with_response=False,
                client_ip="10.200.0.1",
                host="api.example.com",
                path="/items",
            )
            await mitm_addon.request(revoked)
            assert revoked.request.headers.get("Authorization") is None
            assert metadata_keys.FIREWALL_ACTION not in revoked.metadata
            assert fetch.await_count == 1

            still_allowed = real_flow(
                with_response=False,
                client_ip="10.200.0.2",
                host="api.example.com",
                path="/items",
            )
            await mitm_addon.request(still_allowed)
            assert still_allowed.response is None
            assert still_allowed.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"

            superseded = _response_data(
                await asyncio.to_thread(exchange, tmp_path, registry_apply_request(digest1))
            )
            assert superseded["state"] == "superseded"
            assert superseded["snapshot"]["digest"] == digest2
            assert superseded["snapshot"]["validEntries"] == 1

            applied2 = _response_data(
                await asyncio.to_thread(exchange, tmp_path, registry_apply_request(digest2))
            )
            assert applied2["state"] == "applied"
            assert applied2["snapshot"]["validEntries"] == 1

            # Restrict 10.200.0.2 permission to deny; synchronous request denial takes effect.
            sb2_denied = {
                **sb2,
                "networkPolicies": {
                    "example": {"allow": [], "deny": ["read"], "unknownPolicy": "deny"}
                },
            }
            _write_registry_step(path, {"10.200.0.2": sb2_denied}, step=3)
            denied = real_flow(
                with_response=False,
                client_ip="10.200.0.2",
                host="api.example.com",
                path="/items",
            )
            await mitm_addon.request(denied)
            assert denied.response is not None
            assert denied.response.status_code == 403
            assert json.loads(denied.response.content)["error"] == "permission_denied"

            # Corrupt registry file -> rejected receipt and fail-closed on request path.
            path.write_text("{broken")
            os.utime(path, ns=(_BASE_MTIME_NS + 4, _BASE_MTIME_NS + 4))
            broken_digest = hashlib.sha256(path.read_bytes()).hexdigest()
            with capture_addon_process_events():
                rejected = _response_data(
                    await asyncio.to_thread(
                        exchange, tmp_path, registry_apply_request(broken_digest)
                    )
                )
            assert rejected["state"] == "rejected"
            assert rejected["snapshot"]["reason"] == "parse_failed"
            status_data = _response_data(exchange(tmp_path, registry_status_request()))
            assert status_data["state"] == "unavailable"

            fail_closed = real_flow(
                with_response=False,
                client_ip="10.200.0.2",
                host="api.example.com",
                path="/items",
            )
            await mitm_addon.request(fail_closed)
            assert fail_closed.response is not None
            assert fail_closed.response.status_code == 503
            assert json.loads(fail_closed.response.content)["error"] == "registry_unavailable"
    finally:
        owner.close()
        server.stop()


def test_reused_sandbox_preserves_omitted_intents_and_no_firewall_entries(tmp_path):
    path = tmp_path / "registry.json"
    sb1 = {
        "runId": "run-no-fw",
        "billableFirewalls": [],
        "cliAgentType": "claude-code",
        "firewalls": None,
        "omittedBuiltinFirewalls": ["removed-builtin"],
        "omittedCustomConnectorIds": [_CUSTOM_CONNECTOR_ID],
    }
    sb2 = inline_sandbox("run-inline")
    _write_registry_step(path, {"10.200.0.1": sb1}, step=1)

    state1 = registry.load_registry_state(str(path))
    assert not isinstance(state1, registry.RegistryUnavailable)
    assert "10.200.0.1" not in state1.compiled_firewalls
    assert state1.omitted_builtin_firewalls == {"10.200.0.1": frozenset({"removed-builtin"})}
    assert state1.omitted_custom_connector_ids == {"10.200.0.1": frozenset({_CUSTOM_CONNECTOR_ID})}
    assert registry_observation.snapshot()["omittedEntries"] == 1

    _write_registry_step(path, {"10.200.0.1": sb1, "10.200.0.2": sb2}, step=2)
    state2 = registry.load_registry_state(str(path))
    assert not isinstance(state2, registry.RegistryUnavailable)
    assert "10.200.0.1" not in state2.compiled_firewalls
    assert (
        state2.compiled_network_policies["10.200.0.1"]
        is state1.compiled_network_policies["10.200.0.1"]
    )
    assert state2.omitted_builtin_firewalls == {"10.200.0.1": frozenset({"removed-builtin"})}
    assert state2.omitted_custom_connector_ids == {"10.200.0.1": frozenset({_CUSTOM_CONNECTOR_ID})}
    assert registry_observation.snapshot()["omittedEntries"] == 1


async def test_tls_admission_revocation_rejects_removed_sandbox_while_sibling_reuses(
    tmp_path, real_flow, make_tls_data, mitm_ctx
):
    path = tmp_path / "registry.json"
    sb1 = inline_sandbox("run-1")
    sb1["firewalls"][0]["firewall"]["apis"][0]["auth"] = {}
    sb1["networkPolicies"] = {"example": {"allow": ["read"], "deny": [], "unknownPolicy": "deny"}}
    sb2 = inline_sandbox("run-2")
    sb2["firewalls"][0]["firewall"]["apis"][0]["auth"] = {}
    sb2["networkPolicies"] = {"example": {"allow": ["read"], "deny": [], "unknownPolicy": "deny"}}
    _write_registry_step(path, {"10.200.0.1": sb1, "10.200.0.2": sb2}, step=1)

    flow1 = real_flow(
        with_response=False, client_ip="10.200.0.1", host="api.example.com", path="/items"
    )
    flow1.client_conn.id = "client-10.200.0.1"
    tls_data1 = make_tls_data(
        client_ip="10.200.0.1", sni="api.example.com", client_id="client-10.200.0.1"
    )
    flow2 = real_flow(
        with_response=False, client_ip="10.200.0.2", host="api.example.com", path="/items"
    )

    with mitm_ctx(registry_path=str(path)):
        state1 = registry.load_registry_state(str(path))
        assert not isinstance(state1, registry.RegistryUnavailable)
        mitm_addon.tls_clienthello(tls_data1)
        assert tls_data1.ignore_connection is False

        # Remove 10.200.0.1 while keeping 10.200.0.2 unchanged.
        _write_registry_step(path, {"10.200.0.2": sb2}, step=2)

        await mitm_addon.request(flow1)
        assert flow1.response is not None
        assert flow1.response.status_code == 503
        assert json.loads(flow1.response.content)["error"] == "stale_tls_admission"
        assert json.loads(flow1.response.content)["reason"] == "registry_entry_missing"

        await mitm_addon.request(flow2)
        assert flow2.response is None
        assert flow2.metadata[metadata_keys.FIREWALL_ACTION] == "ALLOW"
        state2 = registry.load_registry_state(str(path))
        assert not isinstance(state2, registry.RegistryUnavailable)
        assert state2.compiled_firewalls["10.200.0.2"] is state1.compiled_firewalls["10.200.0.2"]


async def test_concurrent_registry_apply_returns_busy_and_completes_incremental_reload(
    tmp_path, mitm_ctx, monkeypatch
):
    path = tmp_path / "registry.json"
    owner = registry_control.RegistryControl(asyncio.get_running_loop(), str(path))
    server = runner_control.ControlServer(tmp_path, "generation-1", owner)
    server.start()
    try:
        sb1 = inline_sandbox("run-1")
        sb2 = inline_sandbox("run-2")
        digest1 = _write_registry_step(path, {"10.200.0.1": sb1}, step=1)
        with mitm_ctx(registry_path=str(path)):
            initial = _response_data(
                await asyncio.to_thread(exchange, tmp_path, registry_apply_request(digest1))
            )
            assert initial["state"] == "applied"
            first_state = registry.load_registry_state(str(path))
            assert not isinstance(first_state, registry.RegistryUnavailable)

            digest2 = _write_registry_step(path, {"10.200.0.1": sb1, "10.200.0.2": sb2}, step=2)
            entered = threading.Event()
            release = threading.Event()
            real_read = os.read
            target_inode = path.stat().st_ino
            paused = False

            def paused_read(fd: int, count: int) -> bytes:
                nonlocal paused
                if not paused and os.fstat(fd).st_ino == target_inode:
                    paused = True
                    entered.set()
                    assert release.wait(10), "test peer did not release incremental read"
                return real_read(fd, count)

            def concurrent_peer() -> None:
                try:
                    with control_connection(tmp_path) as connection:
                        connection.sendall(
                            frame(json.dumps(registry_apply_request(digest2)).encode())
                        )
                        assert entered.wait(5)
                        busy_reply = exchange(tmp_path, registry_apply_request(digest2))
                        assert busy_reply["type"] == "error"
                        assert busy_reply["code"] == "busy"
                        release.set()
                        reply = read_reply(connection)
                        applied = _response_data(reply)
                        assert applied["state"] == "applied"
                        assert applied["snapshot"]["digest"] == digest2
                        assert applied["snapshot"]["validEntries"] == 2
                finally:
                    release.set()

            monkeypatch.setattr(os, "read", paused_read)
            await asyncio.to_thread(concurrent_peer)
            monkeypatch.setattr(os, "read", real_read)

            second_state = registry.load_registry_state(str(path))
            assert not isinstance(second_state, registry.RegistryUnavailable)
            assert (
                second_state.compiled_firewalls["10.200.0.1"]
                is first_state.compiled_firewalls["10.200.0.1"]
            )
            followup = _response_data(
                await asyncio.to_thread(exchange, tmp_path, registry_apply_request(digest2))
            )
            assert followup["state"] == "applied"
    finally:
        owner.close()
        server.stop()
