"""Shared HTTP request classification contract for mitmproxy hooks.

This module owns the classification result consumed by both `requestheaders()`
and `request()`. The header hook may classify as a probe before mitmproxy has
buffered the request body. It caches the classification only when header-phase
authorization is complete and mitmproxy may start upstream streaming before the
request hook. Body-admission paths keep their admission state separately so the
request hook classifies them against current registry state before upstream
dispatch.

The request hook consumes a cached classification when present, otherwise it
performs a fresh classification. Cached classifications are scoped to a single
flow and must be popped by terminal, response/error, and final request paths so
stale decisions cannot leak into later hook handling for the same flow.
"""

from dataclasses import dataclass, field
from typing import Literal, Protocol

from mitmproxy import http

import aws_sigv4_flow
import connection_endpoints
import connector_intent
import ephemeral_registry
import flow_metadata
import flow_metadata_keys as metadata_keys
import gmail_send
import http_header_syntax
import http_network_log
import matching
import outlook_send
import public_destination
import registry
import registry_firewalls
import upstream_admission
import upstream_destination_binding
from request_authority import AuthorityValidationError, TrustedAuthority, get_trusted_authority
from runtime_url_parsing import strip_url_query_and_fragment

REQUEST_CLASSIFICATION_METADATA_KEY = "_request_classification"
# Metadata that the requestheaders probe path may write while using this
# classification result. Restore it when the probe is not carried forward into
# request handling.
REQUEST_HEADERS_PROBE_METADATA_KEYS = (
    metadata_keys.SANDBOX_RUN_ID,
    metadata_keys.SANDBOX_NETWORK_LOG_PATH,
    metadata_keys.SANDBOX_PROXY_LOG_PATH,
    metadata_keys.CAPTURE_BODY,
    metadata_keys.SANDBOX_AUTH_KEY,
    metadata_keys.CLI_AGENT_TYPE,
    metadata_keys.BROWSER_USER_AGENT,
    metadata_keys.WEBSOCKET_UPGRADE_REQUEST,
    metadata_keys.RESPONSE_ENCODING_NEGOTIATION,
    metadata_keys.ORIGINAL_URL,
    metadata_keys.TRUSTED_AUTHORITY_HOST,
    metadata_keys.NETWORK_LOG_TARGET,
    metadata_keys.HTTP_REQUEST_START_MONOTONIC,
    metadata_keys.AWS_SIGV4_REQUEST_INSPECTION,
    metadata_keys.CONNECTOR_ROUTE_REASON,
    metadata_keys.CONNECTOR_ROUTE_CANDIDATES,
)

_BROWSER_USER_AGENT_MARKERS = (
    " chrome/",
    " chromium/",
    " crios/",
    " edg/",
    " firefox/",
    " fxios/",
    " headlesschrome/",
    " opr/",
    " safari/",
)
# User-Agent is only a spoofable business passthrough signal. Values above this
# budget conservatively continue through ordinary firewall classification.
_MAX_BROWSER_USER_AGENT_BYTES = 4096


def _firewall_request_context(
    flow: http.HTTPFlow,
    *,
    applied_credential_owner: str | None = None,
    credential_variables: object = None,
) -> matching.FirewallRequestContext:
    """Build bounded input for credential hints and AWS permission selectors.

    Ordinary firewall classification must not decode unrelated header values or
    parse oversized request targets. AWS signing already bounds both inputs;
    exceeding either bound makes AWS rule inspection unavailable and therefore
    fail-closed without affecting non-AWS path rules.
    """
    raw_fields = flow.request.headers.fields
    if (
        len(flow.request.data.path) > aws_sigv4_flow.MAX_AWS_SIGV4_REQUEST_TARGET_BYTES
        or not http_header_syntax.raw_header_list_within_budget(
            raw_fields,
            max_fields=aws_sigv4_flow.MAX_AWS_SIGV4_REQUEST_HEADER_FIELDS,
            max_bytes=aws_sigv4_flow.MAX_AWS_SIGV4_REQUEST_HEADER_LIST_BYTES,
            field_overhead_bytes=aws_sigv4_flow.AWS_SIGV4_REQUEST_HEADER_FIELD_OVERHEAD_BYTES,
        )
    ):
        return matching.FirewallRequestContext(
            body=flow.request.raw_content,
            aws_inspection_available=False,
            applied_credential_owner=applied_credential_owner,
        )

    selected: list[tuple[str, str]] = []
    for raw_name, raw_value in raw_fields:
        name_bytes = bytes(raw_name)
        if name_bytes.lower() not in matching.AWS_FIREWALL_REQUEST_HEADER_NAMES:
            continue
        selected.append(
            (
                name_bytes.decode("utf-8", "surrogateescape"),
                bytes(raw_value).decode("utf-8", "surrogateescape"),
            )
        )
    return matching.FirewallRequestContext(
        headers=tuple(selected),
        body=flow.request.raw_content,
        raw_header_fields=raw_fields,
        applied_credential_owner=applied_credential_owner,
        credential_variables=(
            credential_variables if isinstance(credential_variables, dict) else None
        ),
    )


type StaleTlsAdmissionReason = Literal[
    "client_ip_missing",
    "client_ip_mismatch",
    "registry_entry_missing",
    "run_id_mismatch",
]
type _PublicDestinationClassifications = dict[
    str,
    public_destination.RuntimeDestinationHostClassification,
]


class TlsAdmissionView(Protocol):
    """TLS admission facts captured before HTTP request classification."""

    @property
    def client_ip(self) -> str:
        raise NotImplementedError

    @property
    def run_id(self) -> str | None:
        raise NotImplementedError

    @property
    def ephemeral_registration(self) -> int | None:
        raise NotImplementedError


EPHEMERAL_FLOW = "_ephemeral_registration"
_EPHEMERAL_REJECTED_HEADERS = ephemeral_registry.METHOD_OVERRIDE_HEADERS | {
    b"upgrade",
    b"trailer",
}


@dataclass(frozen=True)
class EphemeralAllow:
    entry: ephemeral_registry.Entry
    rule: ephemeral_registry.Rule
    path: str
    kind: Literal["ephemeral_allow"] = field(init=False, default="ephemeral_allow")


@dataclass(frozen=True)
class EphemeralDenied:
    entry: ephemeral_registry.Entry | None
    reason: str
    kind: Literal["ephemeral_denied"] = field(init=False, default="ephemeral_denied")


EphemeralClassification = EphemeralAllow | EphemeralDenied


@dataclass(frozen=True)
class PublicDestinationDenial:
    """Runtime publicDestination denial returned with its logging context."""

    name: str
    base: str
    trusted_authority_host: str
    destination_host: str
    reason: public_destination.DestinationDenialReason


@dataclass(frozen=True)
class NoClientIp:
    kind: Literal["no_client_ip"] = field(init=False, default="no_client_ip")


@dataclass(frozen=True)
class PassThrough:
    kind: Literal["pass_through"] = field(init=False, default="pass_through")


@dataclass(frozen=True)
class NativeRejected:
    kind: Literal["native_rejected"] = field(init=False, default="native_rejected")


@dataclass(frozen=True)
class RegistryUnavailable:
    registry_unavailable: registry.RegistryUnavailable
    kind: Literal["registry_unavailable"] = field(init=False, default="registry_unavailable")


@dataclass(frozen=True)
class StaleTlsAdmission:
    stale_tls_reason: StaleTlsAdmissionReason
    kind: Literal["stale_tls_admission"] = field(init=False, default="stale_tls_admission")


@dataclass(frozen=True)
class InvalidRegistrySandbox:
    invalid_sandbox: registry.InvalidSandboxEntry
    kind: Literal["invalid_registry_sandbox"] = field(
        init=False, default="invalid_registry_sandbox"
    )


@dataclass(frozen=True)
class AuthorityDenied:
    sandbox_info: dict
    authority_error: AuthorityValidationError
    kind: Literal["authority_denied"] = field(init=False, default="authority_denied")


@dataclass(frozen=True)
class ApiAllow:
    sandbox_info: dict
    kind: Literal["api_allow"] = field(init=False, default="api_allow")


@dataclass(frozen=True)
class PlatformPathDenied:
    sandbox_info: dict
    kind: Literal["platform_path_denied"] = field(
        init=False,
        default="platform_path_denied",
    )


@dataclass(frozen=True)
class BrowserAllow:
    sandbox_info: dict
    kind: Literal["browser_allow"] = field(init=False, default="browser_allow")


@dataclass(frozen=True)
class GmailSendBlocked:
    sandbox_info: dict
    kind: Literal["gmail_send_blocked"] = field(init=False, default="gmail_send_blocked")


@dataclass(frozen=True)
class OutlookSendBlocked:
    sandbox_info: dict
    kind: Literal["outlook_send_blocked"] = field(init=False, default="outlook_send_blocked")


@dataclass(frozen=True)
class FirewallInvalidInput:
    sandbox_info: dict
    firewall_invalid_input: matching.FirewallInvalidInput
    kind: Literal["firewall_invalid_input"] = field(init=False, default="firewall_invalid_input")


@dataclass(frozen=True)
class FirewallBlock:
    sandbox_info: dict
    firewall_block: matching.FirewallBlock
    kind: Literal["firewall_block"] = field(init=False, default="firewall_block")


@dataclass(frozen=True)
class FirewallAllow:
    sandbox_info: registry.RegistrySandboxInfo
    firewall_allow: matching.FirewallAllow
    builtin_firewall_catalog_snapshot: registry_firewalls.BuiltinFirewallCatalogSnapshot | None
    platform_connector_auth: bool = False
    kind: Literal["firewall_allow"] = field(init=False, default="firewall_allow")


@dataclass(frozen=True)
class FirewallPolicyAllow:
    sandbox_info: dict
    firewall_allow: matching.FirewallAllow
    kind: Literal["firewall_policy_allow"] = field(
        init=False,
        default="firewall_policy_allow",
    )


@dataclass(frozen=True)
class PublicDestinationDenied:
    sandbox_info: dict
    public_destination_denial: PublicDestinationDenial
    kind: Literal["public_destination_denied"] = field(
        init=False,
        default="public_destination_denied",
    )


@dataclass(frozen=True)
class Allow:
    sandbox_info: registry.RegistrySandboxInfo
    builtin_firewall_catalog_snapshot: registry_firewalls.BuiltinFirewallCatalogSnapshot | None
    is_asterisk_form: bool
    kind: Literal["allow"] = field(init=False, default="allow")


# This must remain a runtime union because cached metadata is validated with
# ``isinstance`` before it is returned to request handling. Blocking members
# own a canonical local response in both primary dispatch and revalidation.
BlockingRequestClassification = (
    RegistryUnavailable
    | StaleTlsAdmission
    | InvalidRegistrySandbox
    | AuthorityDenied
    | PlatformPathDenied
    | GmailSendBlocked
    | OutlookSendBlocked
    | FirewallBlock
    | FirewallInvalidInput
    | PublicDestinationDenied
)
RequestClassification = (
    NoClientIp
    | PassThrough
    | NativeRejected
    | EphemeralClassification
    | BlockingRequestClassification
    | ApiAllow
    | BrowserAllow
    | FirewallAllow
    | FirewallPolicyAllow
    | Allow
)


def cache_classification(flow: http.HTTPFlow, classification: RequestClassification) -> None:
    """Cache a header-phase classification for request-phase reuse.

    Callers must cache only after header-phase authorization is complete and
    mitmproxy may start upstream streaming before the request hook. Reserving
    buffered body admission alone does not authorize reuse. Terminal and
    early-response paths must pop the cached value.
    """

    flow.metadata[REQUEST_CLASSIFICATION_METADATA_KEY] = classification


def pop_cached_classification(flow: http.HTTPFlow) -> RequestClassification | None:
    """Remove and return the flow-scoped cached classification, if present."""

    classification = flow.metadata.pop(REQUEST_CLASSIFICATION_METADATA_KEY, None)
    return classification if isinstance(classification, RequestClassification) else None


def cached_classification(flow: http.HTTPFlow) -> RequestClassification | None:
    """Return the flow-scoped cached classification without consuming it."""

    classification = flow.metadata.get(REQUEST_CLASSIFICATION_METADATA_KEY)
    return classification if isinstance(classification, RequestClassification) else None


def classification_for_request(
    flow: http.HTTPFlow,
    *,
    registry_path: str,
    api_url: str,
    tls_admission: TlsAdmissionView | None,
) -> RequestClassification:
    """Return a classification valid for the current request state.

    The request hook reuses a header-phase cached classification when one was
    intentionally carried forward. Cached firewall allows are revalidated
    against the current runtime destination because the endpoint may have
    changed between hooks. Otherwise, this classifies the current flow.
    """

    classification = cached_classification(flow)
    if classification is None:
        return classify_request(
            flow,
            registry_path=registry_path,
            api_url=api_url,
            tls_admission=tls_admission,
        )
    return revalidate_classification_for_current_destination(flow, classification)


def revalidate_classification_for_current_destination(
    flow: http.HTTPFlow,
    classification: RequestClassification,
    *,
    defer_unresolved_public_destination: bool = False,
) -> RequestClassification:
    """Recheck destination-dependent policy for an existing classification."""

    if isinstance(classification, FirewallAllow | FirewallPolicyAllow):
        public_destination_denial = current_public_destination_denial(
            flow,
            classification.firewall_allow,
            defer_unresolved_hostnames=defer_unresolved_public_destination,
        )
        if public_destination_denial is not None:
            return PublicDestinationDenied(
                sandbox_info=classification.sandbox_info,
                public_destination_denial=public_destination_denial,
            )
    return classification


def classify_request(
    flow: http.HTTPFlow,
    *,
    registry_path: str,
    api_url: str,
    tls_admission: TlsAdmissionView | None,
    defer_unresolved_public_destination: bool = False,
    applied_credential_owner: str | None = None,
) -> RequestClassification:
    """Classify a flow and write metadata needed by downstream hook handling.

    The decision order is registry/TLS admission, registered sandbox resolution,
    trusted authority validation, platform path admission, platform API allow or
    allowlisted connector eligibility, browser passthrough, fixed mail send
    restrictions, firewall match, Outlook batch policy, publicDestination
    validation, and default allow.

    After registry and TLS admission checks accept a registered sandbox,
    classification stores sandbox/run metadata on the flow. Once trusted authority
    validation succeeds, it stores the original URL, trusted authority host, and
    network log target. Browser passthrough detection also records its metadata
    marker. Header-phase callers that use this as a probe must snapshot and
    restore those metadata fields if they do not carry the classification
    forward.

    `defer_unresolved_public_destination` is for header-phase classification
    before the runtime endpoint may be fully known. A deferred `firewall_allow`
    still requires request-phase publicDestination revalidation before the flow
    is allowed to proceed.
    """
    return _classify_request(
        flow,
        registry_path=registry_path,
        api_url=api_url,
        tls_admission=tls_admission,
        trusted_authority=None,
        defer_unresolved_public_destination=defer_unresolved_public_destination,
        applied_credential_owner=applied_credential_owner,
    )


def classify_request_with_trusted_authority(
    flow: http.HTTPFlow,
    *,
    registry_path: str,
    api_url: str,
    tls_admission: TlsAdmissionView | None,
    trusted_authority: TrustedAuthority,
    defer_unresolved_public_destination: bool = False,
) -> RequestClassification:
    """Classify using authority validated from this unchanged synchronous flow.

    Call this only immediately after `get_trusted_authority(flow)`, without
    yielding or mutating request or SNI state. All other callers must use
    `classify_request()`.
    """
    return _classify_request(
        flow,
        registry_path=registry_path,
        api_url=api_url,
        tls_admission=tls_admission,
        trusted_authority=trusted_authority,
        defer_unresolved_public_destination=defer_unresolved_public_destination,
    )


def classify_ephemeral_request(
    flow: http.HTTPFlow,
    tls_admission: TlsAdmissionView | None,
) -> EphemeralClassification | None:
    entry = upstream_admission.ephemeral_entry_for_client(flow.client_conn)
    registration = flow.metadata.get(EPHEMERAL_FLOW)
    if registration is None and tls_admission is not None:
        registration = tls_admission.ephemeral_registration
    if entry is None and registration is None:
        return None
    if entry is None or (registration is not None and registration != entry.registration):
        flow.metadata[EPHEMERAL_FLOW] = registration
        return EphemeralDenied(None, "stale_registration")

    flow.metadata[EPHEMERAL_FLOW] = entry.registration
    rules = entry.active_rules()
    if rules is None:
        return EphemeralDenied(entry, "expired")
    if flow.request.scheme != "https" or not flow.client_conn.tls_established:
        return EphemeralDenied(entry, "https_required")
    if flow.request.trailers or any(
        name.lower() in _EPHEMERAL_REJECTED_HEADERS for name, _value in flow.request.headers.fields
    ):
        return EphemeralDenied(entry, "unsupported_request_headers")
    try:
        authority = get_trusted_authority(flow)
    except AuthorityValidationError:
        return EphemeralDenied(entry, "invalid_authority")
    path = strip_url_query_and_fragment(flow.request.path)
    if not ephemeral_registry.valid_path(path):
        return EphemeralDenied(entry, "invalid_path")
    # Request.method uppercases the native value. Bind the wire verb that
    # mitmproxy actually forwards to the permitted origin.
    method = flow.request.data.method.decode("ascii", "surrogateescape")
    for rule in rules:
        if rule.matches(authority.host, authority.port, method, path):
            return EphemeralAllow(entry, rule, path)
    return EphemeralDenied(entry, "egress_denied")


def _firewall_base_is_exact_platform_connector_resource(
    raw_base: object,
    *,
    original_url: str,
) -> bool:
    """Return whether a selected static firewall base owns this platform resource."""
    if not isinstance(raw_base, str):
        return False
    base_key = matching.static_firewall_base_config_key(raw_base)
    request_key = matching.static_firewall_base_config_key(
        strip_url_query_and_fragment(original_url)
    )
    return base_key is not None and base_key == request_key


def _firewall_owner_has_identity(
    compiled_firewalls: matching.CompiledFirewallSet,
    owner_name: str,
    identity: str,
) -> bool:
    """Require the selected firewall name to identify one connector across the registry."""
    identities = {
        firewall.intent_identity
        for firewall in compiled_firewalls.firewalls
        if firewall.name == owner_name
    }
    return identities == {identity}


def _intent_selects_firewall_owner(
    compiled_firewalls: matching.CompiledFirewallSet,
    owner_name: str,
    intent: connector_intent.ConnectorIntent,
) -> bool:
    """Keep platform API connector auth opt-in tied to its selected owner."""
    if intent.status != "present" or intent.value is None:
        return False
    return _firewall_owner_has_identity(compiled_firewalls, owner_name, intent.value)


def _classify_request(
    flow: http.HTTPFlow,
    *,
    registry_path: str,
    api_url: str,
    tls_admission: TlsAdmissionView | None,
    trusted_authority: TrustedAuthority | None,
    defer_unresolved_public_destination: bool,
    applied_credential_owner: str | None = None,
) -> RequestClassification:
    ephemeral = classify_ephemeral_request(flow, tls_admission)
    if ephemeral is not None:
        return ephemeral

    client_peername = connection_endpoints.client_peername(flow.client_conn)
    client_ip = client_peername[0] if client_peername is not None else None

    if not client_ip:
        if tls_admission is not None:
            return StaleTlsAdmission(
                stale_tls_reason="client_ip_missing",
            )
        return NoClientIp()

    registry_state = registry.load_registry_state(registry_path)
    if isinstance(registry_state, registry.RegistryUnavailable):
        return RegistryUnavailable(
            registry_unavailable=registry_state,
        )

    if tls_admission is not None and tls_admission.client_ip != client_ip:
        return StaleTlsAdmission(
            stale_tls_reason="client_ip_mismatch",
        )

    sandbox_info = registry_state.sandboxes.get(client_ip)
    if sandbox_info is None:
        invalid_sandbox = registry_state.invalid_sandboxes.get(client_ip)
        if invalid_sandbox is not None:
            return InvalidRegistrySandbox(
                invalid_sandbox=invalid_sandbox,
            )
        if tls_admission is not None:
            return StaleTlsAdmission(
                stale_tls_reason="registry_entry_missing",
            )
        return PassThrough()

    run_id = sandbox_info.get("runId", "")
    if (
        tls_admission is not None
        and tls_admission.run_id is not None
        and tls_admission.run_id != run_id
    ):
        return StaleTlsAdmission(
            stale_tls_reason="run_id_mismatch",
        )

    _store_registered_request_metadata(flow, sandbox_info=sandbox_info, run_id=run_id)

    if is_browser_passthrough_heuristic(flow):
        flow.metadata[metadata_keys.BROWSER_USER_AGENT] = True

    if trusted_authority is None:
        try:
            trusted_authority = get_trusted_authority(flow)
        except AuthorityValidationError as e:
            if flow.error is not None:
                # Native rejection owns the response, but error logging still
                # needs the same diagnostic target as authority denial.
                flow.metadata[metadata_keys.ORIGINAL_URL] = e.fallback_url
                http_network_log.set_target_from_url(flow, e.fallback_url)
                return NativeRejected()
            return AuthorityDenied(
                sandbox_info=sandbox_info,
                authority_error=e,
            )

    original_url = trusted_authority.url
    _store_trusted_authority_metadata(
        flow,
        original_url=original_url,
        host=trusted_authority.host,
        port=trusted_authority.port,
    )

    if flow.error is not None:
        # Register native-rejected flows without inspecting body framing or
        # selecting a permission/credential owner for a request that cannot run.
        return NativeRejected()

    intent = connector_intent.from_flow(flow)
    platform_connector_api_fallback: ApiAllow | None = None
    if upstream_admission.api_destination_matches(
        api_url,
        scheme=flow.request.scheme,
        hostname=trusted_authority.host,
        port=trusted_authority.port,
    ):
        platform_path_decision = upstream_admission.platform_request_path_decision(
            flow.request.path
        )
        if platform_path_decision == "deny":
            return PlatformPathDenied(sandbox_info=sandbox_info)
        if platform_path_decision == "api_allow":
            if not (
                intent.status == "present"
                and upstream_admission.platform_connector_auth_path_decision(flow.request.path)
                == "allow"
            ):
                return ApiAllow(sandbox_info=sandbox_info)
            # A present connector intent makes an allowlisted platform resource
            # eligible for normal firewall owner selection. It does not authorize
            # credentials by itself; every non-selected outcome falls back to the
            # ordinary platform API path below.
            platform_connector_api_fallback = ApiAllow(sandbox_info=sandbox_info)

    if (
        flow.metadata.get(metadata_keys.BROWSER_USER_AGENT)
        and platform_connector_api_fallback is None
    ):
        return BrowserAllow(sandbox_info=sandbox_info)

    outlook_decision = outlook_send.classify_outlook_send(trusted_authority.host, flow.request.path)
    if outlook_decision == "block":
        return OutlookSendBlocked(sandbox_info=sandbox_info)

    if gmail_send.blocks_gmail_send(trusted_authority.host, flow.request.path):
        return GmailSendBlocked(sandbox_info=sandbox_info)

    is_asterisk_form = flow.request.path == "*"
    compiled_firewalls = registry_state.compiled_firewalls.get(client_ip)
    compiled_network_policies = registry_state.compiled_network_policies[client_ip]
    if compiled_firewalls:
        result = matching.match_compiled_firewall_request(
            original_url,
            flow.request.method,
            compiled_firewalls,
            compiled_network_policies,
            intent,
            _firewall_request_context(
                flow,
                applied_credential_owner=applied_credential_owner,
                credential_variables=sandbox_info.get("vars"),
            ),
            is_asterisk_form=is_asterisk_form,
        )
        if isinstance(result, matching.FirewallInvalidInput):
            return FirewallInvalidInput(sandbox_info=sandbox_info, firewall_invalid_input=result)
        if isinstance(result, matching.FirewallAmbiguous):
            flow.metadata[metadata_keys.CONNECTOR_ROUTE_REASON] = result.reason
            flow.metadata[metadata_keys.CONNECTOR_ROUTE_CANDIDATES] = list(result.candidates)
        if isinstance(result, matching.FirewallBlock):
            if platform_connector_api_fallback is not None and (
                not _firewall_base_is_exact_platform_connector_resource(
                    result.base,
                    original_url=original_url,
                )
                or not _intent_selects_firewall_owner(compiled_firewalls, result.name, intent)
            ):
                return platform_connector_api_fallback
            return FirewallBlock(
                sandbox_info=sandbox_info,
                firewall_block=result,
            )
        if isinstance(result, matching.FirewallAllow | matching.FirewallPolicyAllow):
            firewall_allow = (
                result.firewall_allow
                if isinstance(result, matching.FirewallPolicyAllow)
                else result
            )
            if platform_connector_api_fallback is not None and (
                not _firewall_base_is_exact_platform_connector_resource(
                    firewall_allow.api_entry.get("base"),
                    original_url=original_url,
                )
                or not _intent_selects_firewall_owner(
                    compiled_firewalls, firewall_allow.name, intent
                )
            ):
                return platform_connector_api_fallback
            if outlook_decision == "batch":
                owner_name = firewall_allow.name
                if not (
                    outlook_send.allows_batch_for_builtin(owner_name)
                    and _firewall_owner_has_identity(compiled_firewalls, owner_name, owner_name)
                ):
                    return OutlookSendBlocked(sandbox_info=sandbox_info)
            public_destination_denial = _public_destination_denial(
                flow,
                firewall_allow,
                trusted_authority_host=trusted_authority.host,
                defer_unresolved_hostnames=defer_unresolved_public_destination,
            )
            if public_destination_denial is not None:
                return PublicDestinationDenied(
                    sandbox_info=sandbox_info,
                    public_destination_denial=public_destination_denial,
                )
            if isinstance(result, matching.FirewallPolicyAllow):
                return FirewallPolicyAllow(
                    sandbox_info=sandbox_info,
                    firewall_allow=firewall_allow,
                )
            return FirewallAllow(
                sandbox_info=sandbox_info,
                firewall_allow=firewall_allow,
                builtin_firewall_catalog_snapshot=(
                    registry_state.builtin_firewall_catalog_snapshot
                ),
                platform_connector_auth=platform_connector_api_fallback is not None,
            )

    if platform_connector_api_fallback is not None:
        return platform_connector_api_fallback

    if outlook_decision == "batch":
        return OutlookSendBlocked(sandbox_info=sandbox_info)

    # No firewall owner was selected. Keep ordinary network fallback separate
    # from the connector credential-resolution path.
    return Allow(
        sandbox_info=sandbox_info,
        builtin_firewall_catalog_snapshot=registry_state.builtin_firewall_catalog_snapshot,
        is_asterisk_form=is_asterisk_form,
    )


def classification_needs_request_timing(classification: RequestClassification) -> bool:
    return classification.kind in (
        "authority_denied",
        "api_allow",
        "platform_path_denied",
        "browser_allow",
        "gmail_send_blocked",
        "outlook_send_blocked",
        "firewall_block",
        "firewall_invalid_input",
        "firewall_allow",
        "firewall_policy_allow",
        "public_destination_denied",
        "allow",
    )


def should_stream_request(classification: RequestClassification) -> bool:
    """Header-authorized passthrough streaming is independent of diagnostic capture."""
    if isinstance(classification, FirewallPolicyAllow):
        return not firewall_allow_uses_public_destination(classification.firewall_allow)
    return isinstance(classification, Allow | ApiAllow | BrowserAllow)


def should_try_firewall_stream_request(classification: RequestClassification) -> bool:
    """Probe header-safe auth independently of capture, keeping destination deferral."""
    if not isinstance(classification, FirewallAllow):
        return False
    allow = classification.firewall_allow
    # Router JSON-RPC calls stay buffered for request-body admission, including
    # when credential authorization is already cached. Execution-ID registration
    # happens after receiving the upstream response.
    return allow.name != "data-router" and not firewall_allow_uses_public_destination(allow)


def firewall_allow_uses_public_destination(allow: matching.FirewallAllow) -> bool:
    host_policy = allow.api_entry.get("hostPolicy")
    return isinstance(host_policy, dict) and host_policy.get("kind") == "publicDestination"


def current_public_destination_denial(
    flow: http.HTTPFlow,
    allow: matching.FirewallAllow,
    *,
    defer_unresolved_hostnames: bool = False,
) -> PublicDestinationDenial | None:
    """Revalidate an existing firewall allow against the current runtime destination.

    Header-phase publicDestination checks may defer unresolved runtime hostnames
    until the request phase can observe the final destination. Callers must opt
    into that header-phase behavior explicitly.
    """

    trusted_authority_host = flow_metadata.trusted_authority_host(flow.metadata)
    if not trusted_authority_host:
        try:
            trusted_authority_host = get_trusted_authority(flow).host
        except AuthorityValidationError:
            trusted_authority_host = ""
    return _public_destination_denial(
        flow,
        allow,
        trusted_authority_host=trusted_authority_host,
        defer_unresolved_hostnames=defer_unresolved_hostnames,
    )


def is_browser_passthrough_heuristic(flow: http.HTTPFlow) -> bool:
    # Short-term business passthrough heuristic for browser-originated traffic.
    # This is not trusted browser provenance: any sandbox client can set this
    # header. The spoofable User-Agent heuristic is currently accepted as a
    # known tradeoff until runner-owned browser provenance is prioritized again.
    if (
        http_header_syntax.header_value_budget_status(
            flow.request.headers.fields,
            b"user-agent",
            max_value_bytes=_MAX_BROWSER_USER_AGENT_BYTES,
            separator_bytes=len(b", "),
        )
        != "within_budget"
    ):
        return False

    user_agent = flow.request.headers.get("User-Agent")
    if not user_agent:
        return False

    normalized = f" {user_agent.lower()}"
    return "mozilla/" in normalized and any(
        marker in normalized for marker in _BROWSER_USER_AGENT_MARKERS
    )


def restore_request_headers_probe_metadata(
    flow: http.HTTPFlow,
    snapshot: dict[str, object],
    *,
    extra_keys: tuple[str, ...] = (),
) -> None:
    """Restore metadata after a requestheaders classification probe.

    `REQUEST_HEADERS_PROBE_METADATA_KEYS` covers the metadata touched by this
    module and adjacent requestheaders processing that depends on the
    classification result. `extra_keys` lets callers restore companion probe
    metadata owned by other modules, such as connector diagnostics.
    """

    for key in (*REQUEST_HEADERS_PROBE_METADATA_KEYS, *extra_keys):
        if key in snapshot:
            flow.metadata[key] = snapshot[key]
        else:
            flow.metadata.pop(key, None)


def _store_registered_request_metadata(
    flow: http.HTTPFlow,
    *,
    sandbox_info: dict,
    run_id: str,
) -> None:
    flow_metadata.set_sandbox_log_context(flow.metadata, sandbox_info, run_id=run_id)
    flow.metadata[metadata_keys.CAPTURE_BODY] = sandbox_info.get("captureNetworkBodies", False)
    flow.metadata[metadata_keys.SANDBOX_AUTH_KEY] = sandbox_info.get("sandboxToken", "")
    flow.metadata[metadata_keys.CLI_AGENT_TYPE] = sandbox_info["cliAgentType"]


def _store_trusted_authority_metadata(
    flow: http.HTTPFlow,
    *,
    original_url: str,
    host: str,
    port: int,
) -> None:
    flow.metadata[metadata_keys.ORIGINAL_URL] = original_url
    flow.metadata[metadata_keys.TRUSTED_AUTHORITY_HOST] = host
    http_network_log.set_target(
        flow,
        url=original_url,
        host=host,
        port=port,
    )


def _public_destination_denial(
    flow: http.HTTPFlow,
    allow: matching.FirewallAllow,
    *,
    trusted_authority_host: str,
    defer_unresolved_hostnames: bool = False,
) -> PublicDestinationDenial | None:
    host_policy = allow.api_entry.get("hostPolicy")
    if not isinstance(host_policy, dict) or host_policy.get("kind") != "publicDestination":
        return None

    validation = _public_destination_runtime_denial(
        flow,
        defer_unresolved_hostnames=defer_unresolved_hostnames,
    )
    if validation is None:
        return None

    raw_base = allow.api_entry.get("base", "")
    base = raw_base if isinstance(raw_base, str) else ""
    if validation.reason is None:
        raise RuntimeError("publicDestination denial is missing a reason")
    return PublicDestinationDenial(
        name=allow.name,
        base=base,
        trusted_authority_host=trusted_authority_host,
        destination_host=validation.destination_host,
        reason=validation.reason,
    )


def _public_destination_runtime_denial(
    flow: http.HTTPFlow,
    *,
    defer_unresolved_hostnames: bool = False,
) -> public_destination.RuntimeDestinationCheck | None:
    classifications: _PublicDestinationClassifications = {}
    for classification in _public_destination_runtime_hosts(flow, classifications):
        validation = classification.validation
        if (
            not validation.allowed
            and defer_unresolved_hostnames
            and classification.deferable_hostname
        ):
            continue
        if not validation.allowed:
            return validation
    return None


def _public_destination_runtime_host_classification(
    runtime_host: object,
    classifications: _PublicDestinationClassifications,
) -> public_destination.RuntimeDestinationHostClassification:
    if not isinstance(runtime_host, str):
        return public_destination.classify_runtime_destination_host(runtime_host)

    classification = classifications.get(runtime_host)
    if classification is None:
        classification = public_destination.classify_runtime_destination_host(runtime_host)
        classifications[runtime_host] = classification
    return classification


def _public_destination_runtime_hosts(
    flow: http.HTTPFlow,
    classifications: _PublicDestinationClassifications,
) -> tuple[public_destination.RuntimeDestinationHostClassification, ...]:
    original_address = upstream_destination_binding.server_binding_original_address(
        flow.server_conn
    )

    if flow.server_conn.connected:
        hosts = _public_destination_original_and_request_hosts(
            flow,
            original_address,
            classifications,
        )
        hosts.extend(_public_destination_connected_runtime_hosts(flow, classifications))
        return tuple(hosts)

    if original_address is not None:
        return tuple(
            _public_destination_original_and_request_hosts(
                flow,
                original_address,
                classifications,
            )
        )

    server_address = connection_endpoints.server_address(flow.server_conn)
    if server_address is not None:
        return (
            _public_destination_runtime_host_classification(
                _public_destination_endpoint_host_for_request(flow, server_address),
                classifications,
            ),
        )

    return (
        _public_destination_runtime_host_classification(
            flow.request.host,
            classifications,
        ),
    )


def _public_destination_endpoint_host_for_request(
    flow: http.HTTPFlow,
    endpoint: tuple[str, int],
) -> str | None:
    endpoint_host, endpoint_port = endpoint
    if endpoint_port != flow.request.port:
        return None
    return endpoint_host


def _public_destination_original_and_request_hosts(
    flow: http.HTTPFlow,
    original_address: tuple[str, int] | None,
    classifications: _PublicDestinationClassifications,
) -> list[public_destination.RuntimeDestinationHostClassification]:
    hosts: list[public_destination.RuntimeDestinationHostClassification] = []
    if original_address is not None:
        endpoint_host = _public_destination_endpoint_host_for_request(flow, original_address)
        endpoint_classification = _public_destination_runtime_host_classification(
            endpoint_host,
            classifications,
        )
        if (
            endpoint_host is None
            or not endpoint_classification.is_hostname
            or not flow.server_conn.connected
        ):
            hosts.append(endpoint_classification)
    request_classification = _public_destination_runtime_host_classification(
        flow.request.host,
        classifications,
    )
    if not request_classification.is_hostname:
        hosts.append(request_classification)
    return hosts


def _public_destination_connected_runtime_hosts(
    flow: http.HTTPFlow,
    classifications: _PublicDestinationClassifications,
) -> tuple[public_destination.RuntimeDestinationHostClassification, ...]:
    hosts: list[public_destination.RuntimeDestinationHostClassification] = []
    for endpoint in (
        connection_endpoints.server_peername(flow.server_conn),
        connection_endpoints.server_address(flow.server_conn),
    ):
        if endpoint is None:
            continue

        endpoint_host, endpoint_port = endpoint
        classification = _public_destination_runtime_host_classification(
            endpoint_host,
            classifications,
        )
        if classification.is_hostname:
            continue

        if endpoint_port != flow.request.port:
            hosts.append(
                _public_destination_runtime_host_classification(
                    None,
                    classifications,
                )
            )
            continue

        hosts.append(classification)

    if hosts:
        return tuple(hosts)

    connected_endpoint = connection_endpoints.connected_ip_destination_endpoint(
        flow.server_conn,
        port=flow.request.port,
        extra_endpoints=(connection_endpoints.connection_sockname(flow.client_conn),),
    )
    return (
        _public_destination_runtime_host_classification(
            connected_endpoint.address[0] if connected_endpoint is not None else None,
            classifications,
        ),
    )
