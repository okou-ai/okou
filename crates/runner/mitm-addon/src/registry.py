"""Proxy registry loading and sandbox lookup cache."""

import hashlib
import json
from dataclasses import dataclass, field
from functools import cached_property
from pathlib import Path

import addon_process_logging
import connector_runtime_metadata
import matching
import registry_firewalls
import registry_observation
import run_usage
import state_file
from firewall_auth_cache import (
    FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE,
    evict_all_cache_keys,
    reconcile_registry_cache_ownership,
)

SandboxContext = tuple[
    dict,
    matching.CompiledFirewallSet | None,
    matching.CompiledNetworkPolicies,
]
type _RegistryFileKey = state_file.StateFileIdentity
MAX_REGISTRY_BYTES = 16 * 1024 * 1024


class RegistrySandboxInfo(dict):
    """Published sandbox mapping with private process-local ownership state."""

    @cached_property
    def connector_ids(self) -> dict[str, str]:
        """Use only registered connector owners, never account IDs or model firewalls."""
        ids = {}
        for firewall in self.get("firewalls") or ():
            kind = connector_runtime_metadata.connector_runtime_kind(firewall)
            name = firewall.get("name")
            if not isinstance(name, str) or not name:
                continue
            if kind == "builtin":
                ids[name] = name
            elif kind == "custom":
                ids[name] = f"custom:{firewall['customConnectorId']}"
        return ids

    @cached_property
    def active_firewall_names(self) -> frozenset[str]:
        """Resolved entries stay fixed until a registry or catalog reload replaces this object."""
        return frozenset(
            name
            for firewall in self.get("firewalls") or ()
            if isinstance(name := firewall.get("name"), str) and name
        )


class _RegistryFormatError(ValueError):
    """Registry JSON decoded successfully but does not have the expected shape."""


@dataclass(frozen=True)
class InvalidSandboxEntry:
    """Registry entry present for an IP but invalid for runtime sandbox context use.

    ``reason`` is the stable, client-visible diagnostic category. The supported
    values and their validation conditions are:

    - ``invalid_sandbox_entry``: the entry is not an object.
    - ``missing_run_id``: the ``runId`` field is absent.
    - ``invalid_run_id``: ``runId`` is not a string or has leading or trailing
      whitespace.
    - ``empty_run_id``: ``runId`` is a string whose stripped value is empty.
    - ``invalid_billable_firewalls``: ``billableFirewalls`` is not a list of
      strings.
    - ``missing_cli_agent_type``: the ``cliAgentType`` field is absent.
    - ``invalid_cli_agent_type``: ``cliAgentType`` is not a string.
    - ``empty_cli_agent_type``: ``cliAgentType`` is an empty string.
    - ``invalid_firewalls``: ``firewalls`` is a non-null non-list, or firewall
      entry resolution fails.
    - ``invalid_omitted_intents``: omitted firewall or connector ID metadata is
      not a list of non-empty strings or contains duplicates.
    - ``invalid_connector_routing_variables``: connector routing metadata is
      not an object with connector identities and string-map values.

    ``message`` is the detailed validation text for the individual entry. Both
    fields are copied verbatim into the local ``invalid_registry_sandbox`` 503
    response. Consumers should use ``reason`` for category-level handling and
    treat ``message`` as diagnostic text.
    """

    reason: str
    message: str


@dataclass(frozen=True)
class _RegistrySnapshot:
    sandboxes: dict[str, RegistrySandboxInfo]
    invalid_sandboxes: dict[str, InvalidSandboxEntry]
    compiled_firewalls: dict[str, matching.CompiledFirewallSet]
    compiled_custom_firewalls: dict[str, matching.CompiledFirewallSet]
    compiled_network_policies: dict[str, matching.CompiledNetworkPolicies]
    omitted_builtin_firewalls: dict[str, frozenset[str]]
    omitted_custom_connector_ids: dict[str, frozenset[str]]
    builtin_firewall_catalog_snapshot: registry_firewalls.BuiltinFirewallCatalogSnapshot | None
    loaded_key: _RegistryFileKey | None
    digest: str | None = None
    # Identify this complete publication without retaining its credential-bearing data.
    publication_identity: object = field(default_factory=object, compare=False, repr=False)


@dataclass(frozen=True)
class RegistryUnavailable:
    """Current registry file cannot be trusted as an enforcement source.

    ``reason`` is the stable diagnostic category for the unavailable state:

    - ``stat_failed`` means the registry could not be opened or validated as a
      regular file, so no file identity was available.
    - ``read_failed`` means the opened registry could not be read, including a
      bounded-read failure.
    - ``parse_failed`` means the bytes could not be decoded or did not have the
      expected registry shape.

    ``message`` contains detailed internal failure context. The local 503
    response exposes ``reason`` as its diagnostic category but uses its own
    fixed user-visible message instead of serializing this internal detail.
    """

    reason: str
    message: str
    loaded_key: _RegistryFileKey | None = None
    digest: str | None = None


RegistryState = _RegistrySnapshot | RegistryUnavailable


def _empty_snapshot() -> _RegistrySnapshot:
    return _RegistrySnapshot({}, {}, {}, {}, {}, {}, {}, None, None)


@dataclass(frozen=True, slots=True)
class _CachedValidSandbox:
    sandbox_template: dict
    compiled_firewalls: matching.CompiledFirewallSet | None
    compiled_custom_firewalls: matching.CompiledFirewallSet | None
    compiled_network_policies: matching.CompiledNetworkPolicies
    omitted_builtin_firewalls: frozenset[str]
    omitted_custom_connector_ids: frozenset[str]
    builtin_core_cache_keys: frozenset[registry_firewalls.BuiltinFirewallCoreCacheKey]
    builtin_resolved_cache_keys: frozenset[registry_firewalls.BuiltinFirewallResolvedCacheKey]


@dataclass(frozen=True, slots=True)
class _CachedSandboxEntry:
    raw_fingerprint: bytes
    uses_builtin_catalog: bool
    valid: _CachedValidSandbox | None = None
    invalid: InvalidSandboxEntry | None = None


@dataclass(frozen=True, slots=True)
class _PendingSandboxBuild:
    raw_fingerprint: bytes | None
    uses_builtin_catalog: bool
    sandbox_template: dict
    resolved_entries: tuple[registry_firewalls.ResolvedFirewallEntry, ...] | None
    omitted_builtin_firewalls: frozenset[str]
    omitted_custom_connector_ids: frozenset[str]


@dataclass
class _RegistryCacheState:
    registry_path: str | None = None
    # Successful registry state is stored in one snapshot so raw sandbox entries and
    # compiled matcher sidecars are published together.
    snapshot: _RegistrySnapshot = field(default_factory=_empty_snapshot)
    unavailable: RegistryUnavailable | None = None
    # Known-bad decoded registry input. This key should short-circuit until the
    # file changes again, while enforcement continues to see RegistryUnavailable.
    failed_key: _RegistryFileKey | None = None
    # Open/stat failures do not provide a key, so use a one-shot guard. Read
    # errors have a key but are retried on every call; track their last warning
    # key only to avoid request-path log spam without poisoning the file state.
    stat_error_logged: bool = False
    read_error_key: _RegistryFileKey | None = None
    # Per-IP compiled artifacts from the active snapshot for incremental reloads.
    cached_sandboxes: dict[str, _CachedSandboxEntry] = field(default_factory=dict)
    builtin_firewall_core_cache: dict[
        registry_firewalls.BuiltinFirewallCoreCacheKey,
        matching.CompiledFirewallCore,
    ] = field(default_factory=dict)
    builtin_firewall_resolved_cache: dict[
        registry_firewalls.BuiltinFirewallResolvedCacheKey,
        registry_firewalls.ResolvedBuiltinFirewallTemplate,
    ] = field(default_factory=dict)

    def reset(self, registry_path: str | None = None) -> None:
        self.registry_path = registry_path
        self.snapshot = _empty_snapshot()
        self.unavailable = None
        self.failed_key = None
        self.stat_error_logged = False
        self.read_error_key = None
        self.cached_sandboxes = {}
        self.builtin_firewall_core_cache = {}
        self.builtin_firewall_resolved_cache = {}


_registry_state = _RegistryCacheState()
_next_firewall_auth_registry_generation = 0


def reset_cache_for_tests() -> None:
    """Reset module cache state between tests."""
    global _next_firewall_auth_registry_generation

    _registry_state.reset()
    _next_firewall_auth_registry_generation = 0
    registry_firewalls.reset_cache_for_tests()
    registry_observation.reset()


def _allocate_firewall_auth_registry_generation() -> int:
    """Allocate ownership generations independently of registry path resets."""
    global _next_firewall_auth_registry_generation

    _next_firewall_auth_registry_generation += 1
    return _next_firewall_auth_registry_generation


def _state_for_path(path_key: str) -> _RegistryCacheState:
    if _registry_state.registry_path != path_key:
        if _registry_state.snapshot.loaded_key is not None:
            evict_all_cache_keys()
        _registry_state.reset(path_key)
    return _registry_state


def _raw_sandbox_fingerprint(raw_sandbox: object) -> bytes | None:
    """Fingerprint a raw decoded sandbox entry preserving JSON types and key order."""
    try:
        encoded = json.dumps(
            raw_sandbox,
            separators=(",", ":"),
            allow_nan=False,
        ).encode("ascii")
    except TypeError, ValueError, RecursionError:
        return None
    return hashlib.sha256(encoded).digest()


def _catalog_snapshot_unchanged(
    previous: registry_firewalls.BuiltinFirewallCatalogSnapshot | None,
    current: registry_firewalls.BuiltinFirewallCatalogSnapshot | None,
) -> bool:
    if current is previous:
        return True
    return (
        previous is not None
        and current is not None
        and previous.catalog is None
        and current.catalog is None
        and current == previous
    )


def _prune_cache[Key, Value](cache: dict[Key, Value], active_keys: set[Key]) -> None:
    stale_keys = set(cache) - active_keys
    for cache_key in stale_keys:
        del cache[cache_key]


def _compile_registry(
    new_registry: dict[str, RegistrySandboxInfo],
    reused_valid_entries: dict[str, _CachedSandboxEntry],
    pending_sandbox_builds: dict[str, _PendingSandboxBuild],
    next_cached_sandboxes: dict[str, _CachedSandboxEntry],
    builtin_firewall_core_cache: dict[
        registry_firewalls.BuiltinFirewallCoreCacheKey,
        matching.CompiledFirewallCore,
    ],
    builtin_firewall_resolved_cache: dict[
        registry_firewalls.BuiltinFirewallResolvedCacheKey,
        registry_firewalls.ResolvedBuiltinFirewallTemplate,
    ],
) -> tuple[
    dict[str, matching.CompiledFirewallSet],
    dict[str, matching.CompiledFirewallSet],
    dict[str, matching.CompiledNetworkPolicies],
]:
    compiled_firewall_registry: dict[str, matching.CompiledFirewallSet] = {}
    compiled_custom_firewall_registry: dict[str, matching.CompiledFirewallSet] = {}
    compiled_policy_registry: dict[str, matching.CompiledNetworkPolicies] = {}
    active_core_keys: set[registry_firewalls.BuiltinFirewallCoreCacheKey] = set()
    active_resolved_keys: set[registry_firewalls.BuiltinFirewallResolvedCacheKey] = set()

    for client_ip, reused_entry in reused_valid_entries.items():
        cached_valid = reused_entry.valid
        if cached_valid is None:
            continue
        if cached_valid.compiled_firewalls is not None:
            compiled_firewall_registry[client_ip] = cached_valid.compiled_firewalls
        if cached_valid.compiled_custom_firewalls is not None:
            compiled_custom_firewall_registry[client_ip] = cached_valid.compiled_custom_firewalls
        compiled_policy_registry[client_ip] = cached_valid.compiled_network_policies
        active_core_keys.update(cached_valid.builtin_core_cache_keys)
        active_resolved_keys.update(cached_valid.builtin_resolved_cache_keys)
        next_cached_sandboxes[client_ip] = reused_entry

    for client_ip, pending in pending_sandbox_builds.items():
        sandbox = new_registry[client_ip]
        compiled_firewalls = _compile_firewalls_with_builtin_cache(
            pending.resolved_entries,
            builtin_firewall_core_cache,
        )
        compiled_custom_firewalls: matching.CompiledFirewallSet | None = None
        if compiled_firewalls is not None:
            compiled_firewall_registry[client_ip] = compiled_firewalls
            custom_firewalls = tuple(
                firewall
                for firewall in compiled_firewalls.firewalls
                if firewall.connector_runtime_kind == "custom"
            )
            if custom_firewalls:
                # Keep the projection with its snapshot, not on the request path.
                compiled_custom_firewalls = (
                    compiled_firewalls
                    if len(custom_firewalls) == len(compiled_firewalls.firewalls)
                    else matching.CompiledFirewallSet(custom_firewalls)
                )
                compiled_custom_firewall_registry[client_ip] = compiled_custom_firewalls
        compiled_policies = matching.compile_network_policies(sandbox.get("networkPolicies"))
        compiled_policy_registry[client_ip] = compiled_policies

        entry_core_keys = frozenset(
            entry.cache_key
            for entry in (pending.resolved_entries or ())
            if entry.cache_key is not None
        )
        entry_resolved_keys = frozenset(
            entry.resolved_cache_key
            for entry in (pending.resolved_entries or ())
            if entry.resolved_cache_key is not None
        )
        active_core_keys.update(entry_core_keys)
        active_resolved_keys.update(entry_resolved_keys)

        if pending.raw_fingerprint is not None:
            next_cached_sandboxes[client_ip] = _CachedSandboxEntry(
                raw_fingerprint=pending.raw_fingerprint,
                uses_builtin_catalog=pending.uses_builtin_catalog,
                valid=_CachedValidSandbox(
                    sandbox_template=pending.sandbox_template,
                    compiled_firewalls=compiled_firewalls,
                    compiled_custom_firewalls=compiled_custom_firewalls,
                    compiled_network_policies=compiled_policies,
                    omitted_builtin_firewalls=pending.omitted_builtin_firewalls,
                    omitted_custom_connector_ids=pending.omitted_custom_connector_ids,
                    builtin_core_cache_keys=entry_core_keys,
                    builtin_resolved_cache_keys=entry_resolved_keys,
                ),
            )

    _prune_cache(builtin_firewall_core_cache, active_core_keys)
    _prune_cache(builtin_firewall_resolved_cache, active_resolved_keys)
    return compiled_firewall_registry, compiled_custom_firewall_registry, compiled_policy_registry


def _compile_firewalls_with_builtin_cache(
    entries: tuple[registry_firewalls.ResolvedFirewallEntry, ...] | None,
    builtin_firewall_core_cache: dict[
        registry_firewalls.BuiltinFirewallCoreCacheKey,
        matching.CompiledFirewallCore,
    ],
) -> matching.CompiledFirewallSet | None:
    if not entries:
        return None

    compiled_firewalls = []
    for entry in entries:
        firewall, cache_key = entry.firewall, entry.cache_key
        if cache_key is None:
            inline_compiled = matching.compile_firewalls([firewall])
            if inline_compiled is not None:
                compiled_firewalls.extend(inline_compiled.firewalls)
            continue

        compiled_core = builtin_firewall_core_cache.get(cache_key)
        if compiled_core is None:
            compiled_core = matching.compile_firewall_core(firewall)
            if compiled_core is None:
                continue
            builtin_firewall_core_cache[cache_key] = compiled_core
        compiled_firewall = matching.bind_compiled_firewall_core(firewall, compiled_core)
        if compiled_firewall is not None:
            compiled_firewalls.append(compiled_firewall)

    if not compiled_firewalls:
        return None
    return matching.CompiledFirewallSet(tuple(compiled_firewalls))


def _builtin_firewall_catalog_cache_path() -> str | None:
    return registry_firewalls.configured_catalog_cache_path()


def _classify_registry_sandbox_fields(
    sandbox: object,
) -> InvalidSandboxEntry | tuple[frozenset[str], frozenset[str]]:
    """Classify raw fields before catalog resolution or batch publication."""
    if not isinstance(sandbox, dict):
        return InvalidSandboxEntry(
            "invalid_sandbox_entry",
            "proxy registry sandbox entry must be an object",
        )

    if "runId" not in sandbox:
        return InvalidSandboxEntry(
            "missing_run_id",
            "proxy registry sandbox entry is missing runId",
        )

    run_id = sandbox["runId"]
    if not isinstance(run_id, str):
        return InvalidSandboxEntry(
            "invalid_run_id",
            "proxy registry sandbox entry runId must be a string",
        )
    if not run_id.strip():
        return InvalidSandboxEntry(
            "empty_run_id",
            "proxy registry sandbox entry runId must be non-empty",
        )
    if run_id != run_id.strip():
        return InvalidSandboxEntry(
            "invalid_run_id",
            "proxy registry sandbox entry runId must not include leading or trailing whitespace",
        )

    billable_firewalls = sandbox.get("billableFirewalls")
    if not isinstance(billable_firewalls, list) or any(
        not isinstance(firewall_name, str) for firewall_name in billable_firewalls
    ):
        return InvalidSandboxEntry(
            "invalid_billable_firewalls",
            "proxy registry sandbox entry billableFirewalls must be a list of strings",
        )

    if "cliAgentType" not in sandbox:
        return InvalidSandboxEntry(
            "missing_cli_agent_type",
            "proxy registry sandbox entry is missing cliAgentType",
        )

    cli_agent_type = sandbox["cliAgentType"]
    if not isinstance(cli_agent_type, str):
        return InvalidSandboxEntry(
            "invalid_cli_agent_type",
            "proxy registry sandbox entry cliAgentType must be a string",
        )
    if not cli_agent_type:
        return InvalidSandboxEntry(
            "empty_cli_agent_type",
            "proxy registry sandbox entry cliAgentType must be non-empty",
        )

    if (
        "firewalls" in sandbox
        and sandbox["firewalls"] is not None
        and not isinstance(sandbox["firewalls"], list)
    ):
        return InvalidSandboxEntry(
            "invalid_firewalls",
            "proxy registry sandbox entry firewalls must be a list",
        )

    try:
        explicit_omitted_builtins = _omitted_runtime_intents(sandbox, "omittedBuiltinFirewalls")
        explicit_omitted_custom_ids = _omitted_runtime_intents(sandbox, "omittedCustomConnectorIds")
    except ValueError as e:
        return InvalidSandboxEntry("invalid_omitted_intents", str(e))
    try:
        _validate_connector_routing_variables(sandbox)
    except (TypeError, ValueError) as e:
        return InvalidSandboxEntry("invalid_connector_routing_variables", str(e))
    return explicit_omitted_builtins, explicit_omitted_custom_ids


def _classify_registry_sandboxes(
    raw_registry: dict,
    *,
    builtin_firewall_catalog_cache_path: str | None,
    builtin_catalog_snapshot: registry_firewalls.BuiltinFirewallCatalogSnapshot | None = None,
    previous_cached_sandboxes: dict[str, _CachedSandboxEntry] | None = None,
    previous_catalog_snapshot: registry_firewalls.BuiltinFirewallCatalogSnapshot | None = None,
    builtin_firewall_resolved_cache: dict[
        registry_firewalls.BuiltinFirewallResolvedCacheKey,
        registry_firewalls.ResolvedBuiltinFirewallTemplate,
    ]
    | None = None,
) -> tuple[
    dict[str, RegistrySandboxInfo],
    dict[str, InvalidSandboxEntry],
    dict[str, _CachedSandboxEntry],
    dict[str, _PendingSandboxBuild],
    dict[str, _CachedSandboxEntry],
    dict[str, frozenset[str]],
    dict[str, frozenset[str]],
    registry_firewalls.BuiltinFirewallCatalogSnapshot | None,
]:
    new_registry: dict[str, RegistrySandboxInfo] = {}
    invalid_sandboxes: dict[str, InvalidSandboxEntry] = {}
    reused_valid_entries: dict[str, _CachedSandboxEntry] = {}
    pending_sandbox_builds: dict[str, _PendingSandboxBuild] = {}
    next_cached_sandboxes: dict[str, _CachedSandboxEntry] = {}
    omitted_builtin_firewalls: dict[str, frozenset[str]] = {}
    omitted_custom_connector_ids: dict[str, frozenset[str]] = {}
    prev_entries = previous_cached_sandboxes or {}
    catalog_unchanged: bool | None = None
    resolved_cache_checked = False

    def ensure_catalog_snapshot() -> tuple[registry_firewalls.BuiltinFirewallCatalogSnapshot, bool]:
        nonlocal builtin_catalog_snapshot, catalog_unchanged, resolved_cache_checked
        if builtin_catalog_snapshot is None:
            builtin_catalog_snapshot = registry_firewalls.load_catalog_snapshot(
                builtin_firewall_catalog_cache_path
            )
        if catalog_unchanged is None:
            catalog_unchanged = _catalog_snapshot_unchanged(
                previous_catalog_snapshot,
                builtin_catalog_snapshot,
            )
        if (
            not resolved_cache_checked
            and not catalog_unchanged
            and builtin_firewall_resolved_cache is not None
        ):
            builtin_firewall_resolved_cache.clear()
        resolved_cache_checked = True
        return builtin_catalog_snapshot, catalog_unchanged

    for client_ip, raw_sandbox in raw_registry.items():
        fingerprint = _raw_sandbox_fingerprint(raw_sandbox)
        prev_entry = prev_entries.get(client_ip) if fingerprint is not None else None
        if prev_entry is not None and prev_entry.raw_fingerprint == fingerprint:
            can_reuse = not prev_entry.uses_builtin_catalog
            if prev_entry.uses_builtin_catalog:
                _, can_reuse = ensure_catalog_snapshot()
            if can_reuse:
                if prev_entry.invalid is not None:
                    invalid_sandboxes[client_ip] = prev_entry.invalid
                    next_cached_sandboxes[client_ip] = prev_entry
                    continue
                if prev_entry.valid is not None:
                    cached_valid = prev_entry.valid
                    # Fresh top-level shell isolates per-snapshot generation and
                    # request-local auth identity caches from prior snapshots.
                    new_registry[client_ip] = RegistrySandboxInfo(cached_valid.sandbox_template)
                    if cached_valid.omitted_builtin_firewalls:
                        omitted_builtin_firewalls[client_ip] = (
                            cached_valid.omitted_builtin_firewalls
                        )
                    if cached_valid.omitted_custom_connector_ids:
                        omitted_custom_connector_ids[client_ip] = (
                            cached_valid.omitted_custom_connector_ids
                        )
                    reused_valid_entries[client_ip] = prev_entry
                    continue

        field_classification = _classify_registry_sandbox_fields(raw_sandbox)
        if isinstance(field_classification, InvalidSandboxEntry):
            invalid_sandboxes[client_ip] = field_classification
            if fingerprint is not None:
                next_cached_sandboxes[client_ip] = _CachedSandboxEntry(
                    raw_fingerprint=fingerprint,
                    uses_builtin_catalog=False,
                    invalid=field_classification,
                )
            continue
        explicit_omitted_builtins, explicit_omitted_custom_ids = field_classification

        raw_firewalls = raw_sandbox.get("firewalls")
        sandbox_uses_builtin_catalog_dependency = isinstance(raw_firewalls, list) and any(
            isinstance(entry, dict) and entry.get("kind") == "builtin" for entry in raw_firewalls
        )
        if sandbox_uses_builtin_catalog_dependency:
            ensure_catalog_snapshot()

        try:
            resolved_firewalls = registry_firewalls.resolve_firewall_entries(
                raw_sandbox,
                builtin_firewall_catalog_cache_path=builtin_firewall_catalog_cache_path,
                builtin_firewall_catalog_snapshot=builtin_catalog_snapshot,
                explicit_omitted_builtin_names=explicit_omitted_builtins,
                resolved_builtin_cache=builtin_firewall_resolved_cache,
            )
        except registry_firewalls.FirewallEntryResolutionError as e:
            invalid_entry = InvalidSandboxEntry("invalid_firewalls", str(e))
            invalid_sandboxes[client_ip] = invalid_entry
            if fingerprint is not None:
                next_cached_sandboxes[client_ip] = _CachedSandboxEntry(
                    raw_fingerprint=fingerprint,
                    uses_builtin_catalog=sandbox_uses_builtin_catalog_dependency,
                    invalid=invalid_entry,
                )
            continue

        sandbox_template = dict(raw_sandbox)
        sandbox_template.pop(FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE, None)
        if resolved_firewalls.entries is not None:
            sandbox_template["firewalls"] = [entry.firewall for entry in resolved_firewalls.entries]
            if resolved_firewalls.omitted_builtin_names:
                explicit_omitted_builtins = (
                    explicit_omitted_builtins | resolved_firewalls.omitted_builtin_names
                )

        if explicit_omitted_builtins:
            omitted_builtin_firewalls[client_ip] = explicit_omitted_builtins
        if explicit_omitted_custom_ids:
            omitted_custom_connector_ids[client_ip] = explicit_omitted_custom_ids

        new_registry[client_ip] = RegistrySandboxInfo(sandbox_template)
        pending_sandbox_builds[client_ip] = _PendingSandboxBuild(
            raw_fingerprint=fingerprint,
            uses_builtin_catalog=sandbox_uses_builtin_catalog_dependency,
            sandbox_template=sandbox_template,
            resolved_entries=resolved_firewalls.entries,
            omitted_builtin_firewalls=explicit_omitted_builtins,
            omitted_custom_connector_ids=explicit_omitted_custom_ids,
        )

    return (
        new_registry,
        invalid_sandboxes,
        reused_valid_entries,
        pending_sandbox_builds,
        next_cached_sandboxes,
        omitted_builtin_firewalls,
        omitted_custom_connector_ids,
        builtin_catalog_snapshot,
    )


def _omitted_runtime_intents(sandbox: dict, field_name: str) -> frozenset[str]:
    raw_values = sandbox.get(field_name, [])
    if not isinstance(raw_values, list) or any(
        not isinstance(value, str) or value == "" for value in raw_values
    ):
        raise ValueError(f"proxy registry sandbox entry {field_name} must be a string list")
    if len(set(raw_values)) != len(raw_values):
        raise ValueError(f"proxy registry sandbox entry {field_name} must be unique")
    return frozenset(raw_values)


def _validate_connector_routing_variables(sandbox: dict) -> None:
    routing_variables = sandbox.get("connectorRoutingVariables", {})
    if not isinstance(routing_variables, dict):
        raise TypeError("proxy registry sandbox entry connectorRoutingVariables must be an object")
    for identity, values in routing_variables.items():
        if not identity.startswith(("builtin:", "custom:")):
            raise ValueError(
                "proxy registry sandbox entry connectorRoutingVariables keys must "
                "identify a connector"
            )
        _, connector_identity = identity.split(":", 1)
        if connector_identity == "":
            raise ValueError(
                "proxy registry sandbox entry connectorRoutingVariables keys must "
                "identify a connector"
            )
        if not isinstance(values, dict) or any(
            not isinstance(value, str) for value in values.values()
        ):
            raise TypeError(
                "proxy registry sandbox entry connectorRoutingVariables values must be string maps"
            )
        if any(key == "" for key in values):
            raise ValueError(
                "proxy registry sandbox entry connectorRoutingVariables values must be string maps"
            )


def _read_registry_sandboxes(raw_bytes: bytes) -> dict:
    raw_registry = json.loads(raw_bytes.decode("utf-8"))
    if not isinstance(raw_registry, dict):
        raise _RegistryFormatError("proxy registry must be an object")
    raw_sandboxes = raw_registry.get("sandboxes", {})
    if not isinstance(raw_sandboxes, dict):
        raise _RegistryFormatError("proxy registry sandboxes must be an object")
    return raw_sandboxes


def _mark_unavailable(
    state: _RegistryCacheState,
    *,
    reason: str,
    message: str,
    loaded_key: _RegistryFileKey | None = None,
    digest: str | None = None,
) -> RegistryUnavailable:
    if state.unavailable is None and state.snapshot.loaded_key is not None:
        evict_all_cache_keys()
    state.snapshot = _empty_snapshot()
    state.cached_sandboxes.clear()
    state.builtin_firewall_core_cache.clear()
    state.builtin_firewall_resolved_cache.clear()
    state.unavailable = RegistryUnavailable(reason, message, loaded_key, digest)
    return state.unavailable


def load_registry_state(registry_path: str) -> RegistryState:
    """Load through the event-loop owner and expose only its completed observation."""
    state = _load_registry_state(registry_path)
    if isinstance(state, RegistryUnavailable):
        registry_observation.publish(state, registry_observation.project_unavailable)
    else:
        run_usage.reconcile(state.sandboxes, state.publication_identity)
        registry_observation.publish(state, registry_observation.project_available)
    return state


def _load_registry_state(registry_path: str) -> RegistryState:
    """Load the proxy registry state, reusing cached data when possible.

    Cache state is scoped to one active registry path. A successful load
    publishes raw and compiled registry state together in a snapshot keyed by
    file identity metadata. Registry file open/stat/read/parse failures publish a
    separate unavailable state instead of returning a stale snapshot for
    enforcement. Malformed registry document input is recorded separately as a
    failed key so repeated reads of the same bad bytes do not reparse or
    re-warn. File read errors keep retrying that key, and internal
    compile/eviction errors are allowed to propagate.

    Per-entry validation failures remain in ``invalid_sandboxes`` within the
    successful snapshot while valid entries remain in ``sandboxes`` and stay
    available for enforcement. They do not make the whole registry unavailable;
    requests for an invalid entry are blocked as ``invalid_registry_sandbox``.
    A catalog dependency owns its identity-only reuse eligibility. Retryable
    failures are freshly probed before reusing an unchanged registry. Equal
    unavailable snapshots preserve already-rejected enforcement without another
    registry read or compilation; changed results rebuild using that exact probe.

    ``stat_failed`` covers failures before a file identity is available, and
    later calls retry opening the path while the stat warning guard suppresses
    duplicate warnings. ``read_failed`` covers bounded read errors; its file
    identity is not stored as a failed key, so the same identity is retried on
    the next call while ``read_error_key`` only suppresses duplicate warnings.
    ``parse_failed`` stores the file identity in ``failed_key`` and
    short-circuits subsequent calls for that identity until the file changes.
    An unavailable transition clears the previous enforcement snapshot rather
    than reusing stale registry data.
    """
    path = Path(registry_path)
    path_key = state_file.absolute_path_key(path)
    state = _state_for_path(path_key)
    builtin_catalog_cache_path = _builtin_firewall_catalog_cache_path()
    builtin_catalog_snapshot: registry_firewalls.BuiltinFirewallCatalogSnapshot | None = None

    try:
        opened_file = state_file.open_state_file(path, description="proxy registry")
    except OSError as e:
        message = str(e)
        if not state.stat_error_logged:
            state.stat_error_logged = True
            addon_process_logging.emit_addon_process_event(
                "warn",
                f"Failed to stat proxy registry: {message}",
            )
        return _mark_unavailable(state, reason="stat_failed", message=message)

    with opened_file:
        key = opened_file.identity
        loaded_catalog_snapshot = state.snapshot.builtin_firewall_catalog_snapshot
        if key == state.snapshot.loaded_key:
            reusable = loaded_catalog_snapshot is None or loaded_catalog_snapshot.can_reuse(
                registry_firewalls.catalog_file_key(builtin_catalog_cache_path)
            )
            if loaded_catalog_snapshot is not None and not reusable:
                builtin_catalog_snapshot = registry_firewalls.load_catalog_snapshot(
                    builtin_catalog_cache_path
                )
                # Retry the dependency, not the unchanged registry. Only an equal
                # failed result can retain enforcement that already excludes it.
                reusable = (
                    loaded_catalog_snapshot.catalog is None
                    and builtin_catalog_snapshot.catalog is None
                    and builtin_catalog_snapshot == loaded_catalog_snapshot
                )
            if reusable:
                state.unavailable = None
                state.stat_error_logged = False
                state.read_error_key = None
                return state.snapshot
        if key == state.failed_key:
            return state.unavailable or _mark_unavailable(
                state,
                reason="parse_failed",
                message="proxy registry is unavailable",
            )

        digest = None
        try:
            raw_bytes = opened_file.read_bytes(MAX_REGISTRY_BYTES)
            digest = hashlib.sha256(raw_bytes).hexdigest()
            raw_registry = _read_registry_sandboxes(raw_bytes)
            del raw_bytes
        except OSError as e:
            message = str(e)
            state.failed_key = None
            if key != state.read_error_key:
                state.read_error_key = key
                addon_process_logging.emit_addon_process_event(
                    "warn",
                    f"Failed to read proxy registry: {message}",
                )
            return _mark_unavailable(state, reason="read_failed", message=message, loaded_key=key)
        except (ValueError, RecursionError) as e:
            message = str(e)
            state.failed_key = key
            state.read_error_key = None
            addon_process_logging.emit_addon_process_event(
                "warn",
                f"Failed to parse proxy registry: {message}",
            )
            return _mark_unavailable(
                state, reason="parse_failed", message=message, loaded_key=key, digest=digest
            )

    (
        new_registry,
        invalid_sandboxes,
        reused_valid_entries,
        pending_sandbox_builds,
        next_cached_sandboxes,
        omitted_builtin_firewalls,
        omitted_custom_connector_ids,
        builtin_catalog_snapshot,
    ) = _classify_registry_sandboxes(
        raw_registry,
        builtin_firewall_catalog_cache_path=builtin_catalog_cache_path,
        builtin_catalog_snapshot=builtin_catalog_snapshot,
        previous_cached_sandboxes=state.cached_sandboxes,
        previous_catalog_snapshot=state.snapshot.builtin_firewall_catalog_snapshot,
        builtin_firewall_resolved_cache=state.builtin_firewall_resolved_cache,
    )
    if invalid_sandboxes and (
        key != state.snapshot.loaded_key or invalid_sandboxes != state.snapshot.invalid_sandboxes
    ):
        addon_process_logging.emit_addon_process_event(
            "warn",
            f"Rejected {len(invalid_sandboxes)} invalid proxy registry sandbox entries",
        )
    new_compiled_registry, new_compiled_custom_registry, new_compiled_policy_registry = (
        _compile_registry(
            new_registry,
            reused_valid_entries,
            pending_sandbox_builds,
            next_cached_sandboxes,
            state.builtin_firewall_core_cache,
            state.builtin_firewall_resolved_cache,
        )
    )

    firewall_auth_registry_generation = _allocate_firewall_auth_registry_generation()
    for sandbox in new_registry.values():
        setattr(
            sandbox,
            FIREWALL_AUTH_REGISTRY_GENERATION_ATTRIBUTE,
            firewall_auth_registry_generation,
        )

    active_run_generations = {
        sandbox["runId"]: firewall_auth_registry_generation for sandbox in new_registry.values()
    }
    reconcile_registry_cache_ownership(active_run_generations)

    state.snapshot = _RegistrySnapshot(
        new_registry,
        invalid_sandboxes,
        new_compiled_registry,
        new_compiled_custom_registry,
        new_compiled_policy_registry,
        omitted_builtin_firewalls,
        omitted_custom_connector_ids,
        builtin_catalog_snapshot,
        key,
        digest,
    )
    state.cached_sandboxes = next_cached_sandboxes
    state.unavailable = None
    state.failed_key = None
    state.stat_error_logged = False
    state.read_error_key = None
    return state.snapshot


def load_registry(registry_path: str) -> dict:
    """Load a lossy compatibility view containing only usable sandbox entries.

    Invalid entries are omitted. An empty mapping can mean either that a
    successfully loaded registry has no usable entries or that the registry is
    unavailable after an open, stat, read, or parse failure. Use
    `load_registry_state()` when those states must be distinguished.
    """
    state = load_registry_state(registry_path)
    if isinstance(state, RegistryUnavailable):
        return {}
    return state.sandboxes


def get_sandbox_info(client_ip: str, registry_path: str) -> dict | None:
    """Look up sandbox info in the lossy compatibility view for a client IP.

    `None` can mean that the IP is absent, its registry entry is invalid, or the
    registry is unavailable. Use `load_registry_state()` when those states must
    be distinguished.
    """
    return load_registry(registry_path).get(client_ip)


def get_sandbox_context(
    client_ip: str,
    registry_path: str,
) -> SandboxContext | None:
    """Look up raw sandbox info with compiled matcher sidecars in a compatibility view.

    `None` can mean that the IP is absent, its registry entry is invalid, or the
    registry is unavailable. Use `load_registry_state()` when those states must
    be distinguished.
    """
    snapshot = load_registry_state(registry_path)
    if isinstance(snapshot, RegistryUnavailable):
        return None
    sandbox_info = snapshot.sandboxes.get(client_ip)
    if sandbox_info is None:
        return None
    return (
        sandbox_info,
        snapshot.compiled_firewalls.get(client_ip),
        snapshot.compiled_network_policies[client_ip],
    )
