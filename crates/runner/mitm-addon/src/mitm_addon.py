#!/usr/bin/env python3
"""
mitmproxy addon for the Okou runner-level network proxy.

This addon runs on the runner HOST (not inside sandboxes) and:
1. Intercepts all HTTPS requests from sandboxes
2. Looks up the source sandbox's runId from the proxy registry
3. Injects auth headers for configured firewall rules (proxy-side token replacement)
4. Logs network activity per-run to JSONL files
5. Reports model-provider and connector usage
6. Participates in runner-triggered webhook delivery drain before proxy shutdown
"""

import asyncio
import tempfile
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Literal, NoReturn

from mitmproxy import connection, ctx, http, tcp, tls
from mitmproxy.addonmanager import Loader
from mitmproxy.proxy import layer

import addon_process_logging

# --- Sub-module imports ---
#
# auth_base_forwarder/connector_diagnostics/connector_intent/
# matching/model_websocket_usage/
# response_encoding_negotiation/
# response_streaming/
# runner_flush_lifecycle/terminal_usage/upstream_admission/usage/websocket_framing/
# websocket_handshake/
# websocket_retention are imported
# by module (not selective `from X import ...`) so that:
#   1. Cross-module calls read as ``auth_base_forwarder.X(...)`` /
#      ``connector_diagnostics.X(...)`` /
#      ``connector_intent.X(...)`` /
#      ``matching.X(...)`` / ``model_websocket_usage.X(...)`` /
#      ``response_streaming.X(...)`` / ``runner_flush_lifecycle.X(...)`` /
#      ``terminal_usage.X(...)`` /
#      ``upstream_admission.X(...)`` / ``usage.X(...)`` /
#      ``websocket_framing.X(...)`` / ``websocket_handshake.X(...)`` /
#      ``websocket_retention.X(...)``, making the
#      module boundary visible at call sites.
#   2. Tests can patch names on the owning module object and affect all
#      callers — no mock-placement pitfalls from copied function bindings.
import auth_base_forwarder
import aws_sigv4_body_admission
import aws_sigv4_flow
import aws_sigv4_hash_executor
import builtin_connector_diagnostics
import builtin_host_policy
import codex_model_catalog_cache
import codex_subscription_usage
import connection_endpoints
import connector_diagnostics
import connector_intent
import custom_http
import data_router
import ephemeral_body_capture
import ephemeral_registry
import firewall_auth_config
import flow_metadata
import flow_metadata_keys as metadata_keys
import gmail_draft_update
import header_auth_response
import http_local_responses
import http_network_log
import managed_openrouter
import managed_upload
import managed_upload_runtime
import matching
import mitmproxy_compat
import model_websocket_usage
import platform_api
import platform_http_transport
import public_destination_body_admission
import registry
import registry_control
import request_authority
import request_body_admission
import request_classification
import request_probe_snapshot
import request_streaming
import response_encoding_negotiation
import response_streaming
import run_usage
import runner_control
import runner_flush_lifecycle
import subscription_usage
import tcp_logging
import terminal_usage
import upstream_admission
import upstream_destination_binding
import usage
import websocket_framing
import websocket_handshake
import websocket_inspection
import websocket_retention
from auth import (
    FirewallAuthHandlingResult,
    FirewallHeaderPhaseAuthResult,
    handle_firewall_request,
    handle_response_auth_failure,
    is_billable_firewall,
    mark_auth_base_forwarding_saturated,
    mark_auth_base_request_length_required,
    mark_auth_base_request_too_large,
    mark_aws_sigv4_request_admission_saturated,
    mark_aws_sigv4_request_length_required,
    mark_aws_sigv4_request_too_large,
    prepare_firewall_metadata,
    release_network_admission_from_flow,
    try_apply_stream_safe_firewall_auth_for_requestheaders,
)
from body_limits import STREAM_BUFFER_LIMIT
from generated.data_router import DATA_ROUTER_REQUEST_BODY_MAX_BYTES
from logging_utils import (
    elapsed_ms,
    log_proxy_entry,
    project_connection_error_for_log,
    project_url_for_proxy_log,
    shutdown_log_writer,
)

# HTTP status boundaries used in response-phase classification.
_HTTP_STATUS_BAD_GATEWAY = 502
_HTTP_STATUS_ERROR_MIN = 400  # inclusive: start of 4xx/5xx error range
# Request-header phase state.
# Creator: requestheaders() and header-phase stream/auth helpers.
# Consumer: request() and terminal cleanup.
# Release: auth marker is popped by terminal cleanup.
# _REQUEST_HEADERS_TERMINATED is a flow-local sentinel for request() early exit.
# Match the existing 64 KiB HTTP/2/SigV4 minimum per-field accounting budget.
_MAX_REQUEST_HEADER_FIELDS = 2048
_MAX_REQUEST_HEADER_NAME_BYTES = 4096
_REQUEST_HEADERS_TERMINATED = "_request_headers_terminated"
_FIREWALL_AUTH_APPLIED_IN_REQUESTHEADERS = "_firewall_auth_applied_in_requestheaders"
_STALE_FIREWALL_AUTHORIZATION_METADATA_KEYS = (
    metadata_keys.FIREWALL_BASE,
    metadata_keys.FIREWALL_API_ID,
    metadata_keys.FIREWALL_SOURCE_ID,
    metadata_keys.FIREWALL_AUTH_CACHE_KEY,
    metadata_keys.FIREWALL_AUTH_CACHE_ENTRY_IDENTITY,
    metadata_keys.FIREWALL_NAME,
    metadata_keys.FIREWALL_PERMISSION,
    metadata_keys.FIREWALL_RULE_MATCH,
    metadata_keys.FIREWALL_PARAMS,
    metadata_keys.FIREWALL_BILLABLE,
    metadata_keys.FIREWALL_ACTION,
    metadata_keys.FIREWALL_ERROR,
    metadata_keys.CONNECTOR_ROUTE_REASON,
    metadata_keys.CONNECTOR_ROUTE_CANDIDATES,
    metadata_keys.AUTH_RESOLVED_SECRETS,
    metadata_keys.AUTH_REFRESHED_CONNECTORS,
    metadata_keys.AUTH_REFRESHED_SECRETS,
    metadata_keys.AUTH_CACHE_HIT,
    metadata_keys.AUTH_URL_REWRITE,
    metadata_keys.MODEL_USAGE_PROVIDER,
    metadata_keys.MODEL_USAGE_LONG_CONTEXT_MIN_TOTAL_INPUT_TOKENS,
)

_AUTH_BASE_BODYLESS_METHODS = frozenset(("GET", "HEAD"))
_WEBSOCKET_HANDSHAKE_HEADER_WORK_LIMIT = 8 * 1024


# ============================================================================
# Addon Configuration
# ============================================================================


def load(loader: Loader) -> None:
    """Initialize compatibility and process-global state before addon options.

    Exact-version mitmproxy and wsproto compatibility is installed first. An
    unreviewed runtime raises ``RuntimeError`` before custom options are registered.
    """
    mitmproxy_compat.install_runtime_compatibility()
    loader.add_option(
        name="okou_api_url",
        typespec=str,
        default="https://api.okou.ai",
        help="Okou API URL for proxy endpoint",
    )
    loader.add_option(
        name="okou_proxy_registry_path",
        typespec=str,
        # This default is a placeholder shown in `mitmdump --help`; the runner
        # always passes `--set okou_proxy_registry_path=<per-runner path>` (see
        # `proxy::process::spawn_mitmdump` in
        # `crates/runner-network/src/proxy/process.rs`), so the default is never used in
        # production. Computed via tempfile.gettempdir() so that standalone
        # debugging works on platforms where /tmp is not the system temp dir.
        default=str(Path(tempfile.gettempdir()) / "proxy-registry.json"),
        help="Path to proxy registry file",
    )
    loader.add_option(
        name="okou_builtin_firewall_catalog_cache_path",
        typespec=str,
        default=str(Path(tempfile.gettempdir()) / "builtin-firewall-catalog-cache.json"),
        help="Path to runner builtin firewall catalog cache file",
    )
    loader.add_option(
        name="okou_usage_state_id",
        typespec=str,
        default="",
        help="Runner-generated addon control generation",
    )
    loader.add_option(
        name="okou_control_socket_dir",
        typespec=str,
        default="",
        help="Runner-owned private launch directory for the control socket",
    )
    loader.add_option(
        name="okou_client_session_id",
        typespec=str,
        default="",
        help="Runner-generated client session id for platform API requests",
    )
    loader.add_option(
        name="okou_client_version",
        typespec=str,
        default="",
        help="Runner package version for platform API request attribution",
    )
    loader.add_option(
        name="okou_usage_flush_interval_seconds",
        typespec=float,
        default=usage.DEFAULT_FLUSH_INTERVAL_SECONDS,
        help="Usage-event buffer flush interval in seconds",
    )


def configure(updated: set[str]) -> None:
    if "okou_builtin_firewall_catalog_cache_path" in updated:
        # Runner disables its listener until running() below. Script loading
        # itself is asynchronous and does not precede native listener setup.
        builtin_connector_diagnostics.prepare_configured_catalog_snapshot()
    platform_api.configure_client_headers(
        client_session_id=ctx.options.okou_client_session_id,
        client_version=ctx.options.okou_client_version,
    )
    if "okou_usage_flush_interval_seconds" in updated:
        usage.configure_usage_buffer(
            flush_interval_seconds=ctx.options.okou_usage_flush_interval_seconds
        )


class _EphemeralTransportAdmission:
    @staticmethod
    def next_layer(data: layer.NextLayer) -> None:
        upstream_admission.handle_next_layer(data)

    @staticmethod
    def tls_clienthello(data: tls.ClientHelloData) -> None:
        admission = upstream_admission.tls_admission_for_client(data.context.client)
        if admission is not None and admission.ephemeral_registration is not None:
            # Let the HTTP policy authorize the method and path before dialing.
            data.establish_server_tls_first = False


_ephemeral_transport_admission: _EphemeralTransportAdmission | None = None
_runner_control: runner_control.ControlServer | None = None
_registry_control: registry_control.RegistryControl | None = None


def running() -> None:
    global _ephemeral_transport_admission, _runner_control, _registry_control

    # The default ScriptLoader runs before NextLayer and TlsConfig. The
    # transport policy needs the decisions from both native addons.
    if _ephemeral_transport_admission is None:
        admission = _EphemeralTransportAdmission()
        ctx.master.addons.add(admission)
        _ephemeral_transport_admission = admission

    control_dir = ctx.options.okou_control_socket_dir
    usage_state_id = ctx.options.okou_usage_state_id
    run_usage.initialize(usage_state_id or None)
    if control_dir and usage_state_id:
        proxy_server = ctx.master.addons.get("proxyserver")
        if proxy_server is None:
            raise RuntimeError("managed addon requires the native proxy server")
        proxy_servers = proxy_server.servers
        registry_owner = registry_control.RegistryControl(
            asyncio.get_running_loop(), get_registry_path()
        )
        control = runner_control.ControlServer(
            Path(control_dir),
            usage_state_id,
            registry_owner,
            runner_flush_lifecycle.DeliveryControl(),
            ephemeral_owner=ephemeral_registry.registry,
            usage_snapshot=run_usage.snapshot,
            # Native server maps are replaced, and is_running only reads each
            # instance's published listener state. No policy work runs here.
            listener_ready=lambda: any(server.is_running for server in proxy_servers),
        )
        control.start()
        _registry_control = registry_owner
        _runner_control = control
        # Managed launches start with server=false so reconnecting sandboxes
        # cannot enter before configure() has validated the existing catalog.
        ctx.options.update(server=True)


def get_api_url() -> str:
    """Get API URL from options."""
    return ctx.options.okou_api_url


def get_registry_path() -> str:
    """Get registry path from options."""
    return ctx.options.okou_proxy_registry_path


def _request_headers_probe_metadata_keys() -> tuple[str, ...]:
    return (
        *request_classification.REQUEST_HEADERS_PROBE_METADATA_KEYS,
        *connector_intent.REQUEST_HEADERS_PROBE_METADATA_KEYS,
    )


def _classify_request_for_flow(
    flow: http.HTTPFlow,
    *,
    defer_unresolved_public_destination: bool = False,
    applied_credential_owner: str | None = None,
) -> request_classification.RequestClassification:
    return request_classification.classify_request(
        flow,
        registry_path=get_registry_path(),
        api_url=get_api_url(),
        tls_admission=upstream_admission.tls_admission_for_client(flow.client_conn),
        defer_unresolved_public_destination=defer_unresolved_public_destination,
        applied_credential_owner=applied_credential_owner,
    )


def _classify_request_for_flow_with_trusted_authority(
    flow: http.HTTPFlow,
    *,
    trusted_authority: request_authority.TrustedAuthority,
    defer_unresolved_public_destination: bool = False,
) -> request_classification.RequestClassification:
    return request_classification.classify_request_with_trusted_authority(
        flow,
        registry_path=get_registry_path(),
        api_url=get_api_url(),
        tls_admission=upstream_admission.tls_admission_for_client(flow.client_conn),
        trusted_authority=trusted_authority,
        defer_unresolved_public_destination=defer_unresolved_public_destination,
    )


def _request_classification_for_flow(
    flow: http.HTTPFlow,
) -> request_classification.RequestClassification:
    return request_classification.classification_for_request(
        flow,
        registry_path=get_registry_path(),
        api_url=get_api_url(),
        tls_admission=upstream_admission.tls_admission_for_client(flow.client_conn),
    )


def _admit_platform_api_request(
    flow: http.HTTPFlow, classification: request_classification.ApiAllow
) -> bool:
    if not upstream_admission.ensure_bound_destination(
        flow,
        kind="api_allow",
        api_url=get_api_url(),
    ):
        return False
    platform_api.add_vercel_bypass_header(flow.request.headers)
    if upstream_admission.is_exact_https_api_origin(flow, get_api_url()):
        platform_api.inject_agent_authorization(flow.request.headers, classification.sandbox_info)
    return True


def _admit_connector_auth_request(
    flow: http.HTTPFlow,
    *,
    platform_connector_auth: bool,
) -> bool:
    if flow.request.scheme == "http" and request_authority.custom_http_binding(flow) is not None:
        request_authority.get_trusted_authority(flow)
        return True
    if not upstream_admission.ensure_bound_destination(
        flow,
        kind="connector_auth",
        api_url=get_api_url(),
        platform_connector_auth=platform_connector_auth,
    ):
        return False
    if platform_connector_auth:
        platform_api.add_vercel_bypass_header(flow.request.headers)
    return True


def _prebind_requestheaders_upstream_destination(
    flow: http.HTTPFlow,
    classification: request_classification.RequestClassification,
) -> None:
    """Bind privileged upstreams while requestheaders can still retarget."""
    if classification.kind == "api_allow":
        upstream_admission.ensure_bound_destination(flow, kind="api_allow", api_url=get_api_url())
        return
    if classification.kind != "firewall_allow":
        return
    allow = classification.firewall_allow
    if not _firewall_allow_injects_ordinary_upstream_credentials(allow):
        return
    _admit_connector_auth_request(
        flow,
        platform_connector_auth=classification.platform_connector_auth,
    )


def _prebind_bounded_requestheaders_upstream_destination(
    flow: http.HTTPFlow,
) -> request_classification.RequestClassification | None:
    """Classify and prebind while leaving successful probe metadata in place.

    The caller owns restoring requestheaders probe metadata after every call
    unless it retains the returned classification.
    """
    if getattr(ctx, "options", None) is None:
        return None
    api_url = get_api_url()
    try:
        trusted_authority = request_authority.get_trusted_authority(flow)
    except request_authority.AuthorityValidationError:
        return None
    flow.metadata[metadata_keys.TRUSTED_AUTHORITY_HOST] = trusted_authority.host
    is_api_destination = upstream_admission.api_destination_matches(
        api_url,
        scheme=flow.request.scheme,
        hostname=trusted_authority.host,
        port=trusted_authority.port,
    )
    reuse_binding = (
        not is_api_destination
        and upstream_admission.has_bound_destination(
            flow,
            allowed_kinds=frozenset(("connector_auth",)),
        )
        and not aws_sigv4_flow.may_use_aws_sigv4(flow)
        # Reusing a connection skips binding work, never current path validation.
        # Managed OpenRouter still requires body admission.
        and trusted_authority.host != managed_openrouter.HOST
    )
    classification = _classify_request_for_flow_with_trusted_authority(
        flow,
        trusted_authority=trusted_authority,
        defer_unresolved_public_destination=True,
    )
    if reuse_binding:
        return classification
    _prebind_requestheaders_upstream_destination(flow, classification)
    return classification


def _start_request_timing(flow: http.HTTPFlow) -> None:
    flow_metadata.start_request_timing(flow.metadata)


def _firewall_allow_injects_ordinary_upstream_credentials(
    allow: matching.FirewallAllow,
) -> bool:
    return firewall_auth_config.api_injects_ordinary_upstream_credentials(allow.api_entry)


def _builtin_host_policy_error_for_firewall_allow(
    flow: http.HTTPFlow,
    allow: matching.FirewallAllow,
) -> builtin_host_policy.BuiltinRuntimeHostPolicyError | None:
    marker_name = builtin_host_policy.BUILTIN_HOST_POLICY_RUNTIME_MARKER
    if marker_name not in allow.api_entry:
        return None
    if not _firewall_allow_injects_ordinary_upstream_credentials(allow):
        return None
    upstream_endpoint = upstream_destination_binding.bound_destination_endpoint_for_flow(
        flow,
        allowed_kinds=frozenset(("connector_auth",)),
    )
    try:
        builtin_host_policy.validate_credentialed_builtin_request_destination(
            firewall_name=allow.name,
            trusted_host=flow_metadata.trusted_authority_host(flow.metadata),
            trusted_port=flow.request.port,
            auth_config=allow.api_entry.get("auth"),
            host_policy=allow.api_entry[marker_name],
            upstream_endpoint=upstream_endpoint,
        )
    except builtin_host_policy.BuiltinRuntimeHostPolicyError as e:
        return e
    return None


def _connector_auth_destination_is_current(
    flow: http.HTTPFlow,
    current: request_classification.FirewallAllow,
) -> bool:
    if flow.request.scheme == "http":
        return request_authority.custom_http_auth_is_allowed(
            flow, current.firewall_allow.api_entry, current.sandbox_info
        )
    if flow.error is not None or flow.request.scheme != "https" or ctx.options.ssl_insecure:
        return False
    if flow.server_conn.connected:
        return not flow.server_conn.error and _admit_connector_auth_request(
            flow,
            platform_connector_auth=current.platform_connector_auth,
        )
    if flow.request.stream or request_streaming.streamed_request_size(flow) is not None:
        return False
    # An unavailable original Server may retain an acquisition error. The current
    # HTTP flow is still pre-forward; normal acquisition owns its transport outcome.
    direct_binding_matches = upstream_destination_binding.flow_matches_direct_bound_destination(
        flow,
        allowed_kinds=frozenset(("connector_auth",)),
    )
    if request_classification.firewall_allow_uses_public_destination(current.firewall_allow):
        # TLS authenticates a host, not its public routability. Keep the existing
        # pending-binding path, but never substitute DNS for a lost/failed endpoint.
        return direct_binding_matches and not flow.server_conn.error

    authority = request_authority.get_trusted_authority(flow)
    wire_authority = flow.request.authority
    wire_headers = flow.request.headers.fields
    # Public request.host selects normal acquisition and its TLS hostname.
    # This is credential preparation, not replacement-socket admission/replay.
    flow.request.host = authority.host
    flow.request.authority = wire_authority
    flow.request.headers.fields = wire_headers
    if not direct_binding_matches:
        upstream_admission.forget_server_binding(flow.server_conn)
    return True


def _auth_base_body_header_check(
    flow: http.HTTPFlow,
    *,
    request_end_stream: bool | None,
) -> request_body_admission.RequestBodyHeaderCheck:
    return request_body_admission.check_request_headers(
        flow,
        request_end_stream=request_end_stream,
        max_body_bytes=auth_base_forwarder.MAX_AUTH_BASE_REQUEST_BODY_BYTES,
        method_allows_missing_content_length=(
            flow.request.method.upper() in _AUTH_BASE_BODYLESS_METHODS
        ),
    )


def _aws_sigv4_body_header_check(
    flow: http.HTTPFlow,
    *,
    request_end_stream: bool | None,
) -> request_body_admission.RequestBodyHeaderCheck:
    return request_body_admission.check_request_headers(
        flow,
        request_end_stream=request_end_stream,
        max_body_bytes=aws_sigv4_body_admission.MAX_AWS_SIGV4_REQUEST_BODY_BYTES,
        method_allows_missing_content_length=True,
    )


def _request_body_fits_stream_buffer(flow: http.HTTPFlow) -> bool:
    # requestheaders() does not expose mitmproxy's end_stream flag. Treat
    # missing Content-Length as unknown length even for GET/HEAD because
    # HTTP/2 can carry DATA frames after headers without a length header.
    return (
        request_body_admission.check_request_headers(
            flow,
            request_end_stream=None,
            max_body_bytes=STREAM_BUFFER_LIMIT,
            method_allows_missing_content_length=False,
        ).kind
        == "ok"
    )


def _restore_request_headers_probe_metadata(
    flow: http.HTTPFlow, snapshot: dict[str, object]
) -> None:
    request_classification.restore_request_headers_probe_metadata(
        flow,
        snapshot,
        extra_keys=connector_intent.REQUEST_HEADERS_PROBE_METADATA_KEYS,
    )


def _block_upstream_destination_unbound(
    flow: http.HTTPFlow,
    *,
    reason: upstream_destination_binding.BindingKind,
) -> None:
    server_address = getattr(flow.server_conn, "address", None)
    diagnostics = upstream_admission.record_unbound_diagnostics(flow, reason=reason)
    http_local_responses.block_upstream_destination_unbound(
        flow,
        reason=reason,
        server_address=server_address,
        diagnostics=diagnostics,
    )


def _block_builtin_host_policy_denied(
    flow: http.HTTPFlow,
    *,
    allow: matching.FirewallAllow,
    error: builtin_host_policy.BuiltinRuntimeHostPolicyError,
) -> None:
    upstream_endpoint = upstream_destination_binding.bound_destination_endpoint_for_flow(
        flow,
        allowed_kinds=frozenset(("connector_auth",)),
    )
    http_local_responses.block_builtin_host_policy_denied(
        flow,
        allow=allow,
        error=error,
        upstream_endpoint=connection_endpoints.diagnostic_text(upstream_endpoint),
    )


def server_connect(data: object) -> None:
    upstream_admission.handle_server_connect(
        data,
        registry_path=get_registry_path(),
        api_url=get_api_url(),
    )


def server_disconnected(data: object) -> None:
    upstream_admission.forget_server_binding_from_event(data)


def server_connect_error(data: object) -> None:
    upstream_admission.forget_server_binding_from_event(data)


# ============================================================================
# TLS ClientHello Handler
# ============================================================================


def tls_clienthello(data: tls.ClientHelloData) -> None:
    upstream_admission.handle_tls_clienthello(
        data,
        registry_path=get_registry_path(),
        api_url=get_api_url(),
    )


def client_disconnected(client: connection.Client) -> None:
    upstream_admission.forget_client(client)


# ============================================================================
# HTTP Request Handler (MITM mode)
# ============================================================================


def _terminate_classified_requestheaders(flow: http.HTTPFlow) -> None:
    """Drop cached classification and kill a rejected header-phase request."""
    request_classification.pop_cached_classification(flow)
    flow.metadata[_REQUEST_HEADERS_TERMINATED] = True
    flow.kill()


def _mark_local_requestheaders_response(flow: http.HTTPFlow) -> None:
    """Skip request dispatch and hand the local response to native framing."""
    flow.metadata[_REQUEST_HEADERS_TERMINATED] = True
    header_auth_response.mark(flow)


_EPHEMERAL_OBSERVATION = "_ephemeral_observation"
_HTTP_SWITCHING_PROTOCOLS = 101
_MAX_EPHEMERAL_REQUEST_BODY_BYTES = 1024 * 1024
_MAX_EPHEMERAL_ADMITTED_REQUESTS = 16
_MAX_EPHEMERAL_ADMITTED_BODY_BYTES = 8 * 1024 * 1024
_ephemeral_body_budget = request_body_admission.RequestBodyAdmissionBudget(
    metadata_key=metadata_keys.EPHEMERAL_BODY_ADMISSION,
    negative_size_message="ephemeral request body size cannot be negative",
    already_attached_message="ephemeral request-body admission is already attached",
)


def _ephemeral_classification(
    flow: http.HTTPFlow,
) -> request_classification.EphemeralClassification | None:
    return request_classification.classify_ephemeral_request(
        flow, upstream_admission.tls_admission_for_client(flow.client_conn)
    )


def _deny_ephemeral_request(
    flow: http.HTTPFlow, entry: ephemeral_registry.Entry | None, reason: str
) -> None:
    if entry is not None:
        ephemeral_registry.registry.deny(entry)
    flow.response = http_local_responses.make_local_json_response(
        flow, 403, {"error": "ephemeral_denied", "reason": reason}
    )


def _prepare_ephemeral_requestheaders(
    flow: http.HTTPFlow,
    classification: request_classification.EphemeralClassification,
    *,
    request_end_stream: bool | None,
) -> None:
    # Request-phase authorization checks the live registration and trailers
    # before native forwarding or credential injection.
    flow.request.stream = False
    if flow.error is not None:
        return
    if isinstance(classification, request_classification.EphemeralDenied):
        reason = classification.reason
    else:
        body_check = request_body_admission.check_request_headers(
            flow,
            request_end_stream=request_end_stream,
            max_body_bytes=_MAX_EPHEMERAL_REQUEST_BODY_BYTES,
            method_allows_missing_content_length=True,
        )
        if body_check.kind == "too_large":
            reason = "request_body_too_large"
        elif body_check.kind == "length_required":
            reason = "request_body_length_required"
        elif request_end_stream is True:
            return
        else:
            try:
                admission = _ephemeral_body_budget.reserve(
                    body_check.observed_size,
                    max_admitted_count=_MAX_EPHEMERAL_ADMITTED_REQUESTS,
                    max_admitted_body_bytes=_MAX_EPHEMERAL_ADMITTED_BODY_BYTES,
                )
            except (
                request_body_admission.RequestBodyAdmissionCountSaturatedError,
                request_body_admission.RequestBodyAdmissionByteSaturatedError,
            ):
                reason = "request_body_admission_saturated"
            else:
                admission.transfer_to_flow(flow)
                return

    _deny_ephemeral_request(flow, classification.entry, reason)
    _mark_local_requestheaders_response(flow)


def http_connect(flow: http.HTTPFlow) -> None:
    if (classification := _ephemeral_classification(flow)) is not None:
        _deny_ephemeral_request(flow, classification.entry, "tunnel_denied")


def _handle_ephemeral_request(
    flow: http.HTTPFlow, classification: request_classification.EphemeralClassification
) -> None:
    if isinstance(classification, request_classification.EphemeralDenied):
        _deny_ephemeral_request(flow, classification.entry, classification.reason)
        return
    entry = classification.entry
    rule = classification.rule
    flow.metadata[metadata_keys.TRUSTED_AUTHORITY_HOST] = rule.host
    if not upstream_admission.ensure_bound_destination(
        flow, kind="ephemeral", api_url=get_api_url()
    ):
        _deny_ephemeral_request(flow, entry, "upstream_destination_unbound")
        return

    allowed, index = ephemeral_registry.registry.admit(
        entry, rule.host, flow.request.method, classification.path
    )
    if not allowed:
        _deny_ephemeral_request(flow, entry, "registration_inactive")
        return
    if index is not None:
        flow.metadata[_EPHEMERAL_OBSERVATION] = (entry.client_ip, entry.registration, index)

    # Native HTTP acquisition uses request.host, including when it creates a
    # different Server than the one seen in ClientHello. Keep validated wire
    # authority separate from the canonical destination used to acquire TLS.
    authority = flow.request.authority
    fields = flow.request.headers.fields
    flow.request.host = rule.host
    flow.request.authority = authority
    removed = rule.strip_headers | {name for name, _ in rule.inject_headers}
    if rule.inject_headers:
        # Guest Connection directives cannot nominate injected credentials
        # as hop-by-hop or influence the upstream connection.
        removed |= {b"connection", b"proxy-connection"}
    flow.request.headers.fields = (
        *((name, value) for name, value in fields if name.lower() not in removed),
        *rule.inject_headers,
    )
    if index is not None and rule.capture_response_body:
        ephemeral_body_capture.prepare(flow)


_EPHEMERAL_RETRY_AFTER_STATUS_CODES = frozenset({429, 503})


def _ephemeral_retry_after_seconds(response: http.Response) -> int | None:
    if response.status_code not in _EPHEMERAL_RETRY_AFTER_STATUS_CODES:
        return None
    values = response.headers.get_all("retry-after")
    if len(values) != 1:
        return None
    return ephemeral_registry.parse_retry_after_seconds(values[0])


def _finish_ephemeral_http(flow: http.HTTPFlow, *, completed: bool) -> None:
    _ephemeral_body_budget.release_from_flow(flow)
    response_body, response_body_truncated = ephemeral_body_capture.finish(
        flow, completed=completed
    )
    observation = flow.metadata.pop(_EPHEMERAL_OBSERVATION, None)
    if observation is not None and flow.response is not None:
        client_ip, registration, index = observation
        ephemeral_registry.registry.finish(
            client_ip,
            registration,
            index,
            flow.response.status_code,
            retry_after_seconds=_ephemeral_retry_after_seconds(flow.response),
            response_body=response_body,
            response_body_truncated=response_body_truncated,
        )
    header_auth_response.take(flow)


def requestheaders(flow: http.HTTPFlow) -> Awaitable[None] | None:
    try:
        return _requestheaders(flow)
    finally:
        managed_upload_runtime.headers_classified(flow)


def _requestheaders(flow: http.HTTPFlow) -> Awaitable[None] | None:
    """Handle request-header-only decisions before mitmproxy buffers bodies."""
    request_end_stream = mitmproxy_compat.take_request_end_stream(flow)
    request_header_fields = flow.request.headers.fields
    if len(request_header_fields) > _MAX_REQUEST_HEADER_FIELDS:
        # A local response waits for body completion. Kill before mitmproxy's
        # Expect lookup instead of retaining or rescanning the rejected tuple.
        flow.request.headers.fields = ()
        flow.metadata[_REQUEST_HEADERS_TERMINATED] = True
        flow.kill()
        return None
    if any(len(name) > _MAX_REQUEST_HEADER_NAME_BYTES for name, _value in request_header_fields):
        # A local response waits for body completion. Drop rejected names and
        # kill before mitmproxy's Expect lookup or request-body buffering.
        flow.request.headers.fields = tuple(
            (name, value)
            for name, value in request_header_fields
            if len(name) <= _MAX_REQUEST_HEADER_NAME_BYTES
        )
        flow.metadata[_REQUEST_HEADERS_TERMINATED] = True
        flow.kill()
        return None

    ephemeral = _ephemeral_classification(flow)
    if ephemeral is not None:
        _prepare_ephemeral_requestheaders(flow, ephemeral, request_end_stream=request_end_stream)
        return None

    codex_model_catalog_cache.capture_and_strip_prefetch_marker(flow)
    connector_intent.capture_and_strip(flow)

    if flow.error is not None:
        # Native validation emits this hook to register rejected flows. Keep
        # error-log attribution without body checks, admission or authorization.
        _classify_request_for_flow(flow)
        return None

    try:
        preparation = custom_http.prepare(flow, registry_path=get_registry_path())
    except custom_http.InvalidFirewallInputError as error:
        _block_custom_http_invalid_input(flow, error)
        _mark_local_requestheaders_response(flow)
        return None
    except request_authority.AuthorityValidationError as error:
        _reject_custom_http_requestheaders(flow, error)
        return None
    if preparation is not None:
        return _prepare_custom_http_requestheaders(
            flow, preparation=preparation, request_end_stream=request_end_stream
        )
    return _requestheaders_after_authority(flow, request_end_stream=request_end_stream)


def _block_custom_http_invalid_input(
    flow: http.HTTPFlow, error: custom_http.InvalidFirewallInputError
) -> None:
    _classify_request_for_flow(flow)
    # Classification may observe a newer registry without this sandbox. The
    # rejecting preparation already validated this immutable diagnostic target.
    authority = error.authority
    flow.metadata[metadata_keys.ORIGINAL_URL] = authority.url
    http_network_log.set_target(flow, url=authority.url, host=authority.host, port=authority.port)
    _start_request_timing(flow)
    http_local_responses.set_firewall_invalid_input_response(flow, error.result)


def _reject_custom_http_requestheaders(
    flow: http.HTTPFlow, error: request_authority.AuthorityValidationError
) -> None:
    # Preserve early error framing rather than forwarding an unadmitted body.
    _classify_request_for_flow(flow)
    http_local_responses.block_authority_validation_error(flow, error)
    _mark_local_requestheaders_response(flow)


async def _prepare_custom_http_requestheaders(
    flow: http.HTTPFlow, *, preparation: Awaitable[None], request_end_stream: bool | None
) -> None:
    try:
        await preparation
    except request_authority.AuthorityValidationError as error:
        _reject_custom_http_requestheaders(flow, error)
        return
    continuation = _requestheaders_after_authority(flow, request_end_stream=request_end_stream)
    if continuation is not None:
        await continuation


def _requestheaders_after_authority(
    flow: http.HTTPFlow, *, request_end_stream: bool | None
) -> Awaitable[None] | None:
    auth_base_body_check = _auth_base_body_header_check(
        flow,
        request_end_stream=request_end_stream,
    )
    aws_sigv4_body_check = _aws_sigv4_body_header_check(
        flow,
        request_end_stream=request_end_stream,
    )
    body_fits_stream_buffer = (
        auth_base_body_check.kind == "ok" and _request_body_fits_stream_buffer(flow)
    )
    metadata_snapshot = {
        key: flow.metadata[key]
        for key in _request_headers_probe_metadata_keys()
        if key in flow.metadata
    }
    if body_fits_stream_buffer:
        try:
            bounded_classification = _prebind_bounded_requestheaders_upstream_destination(flow)
        except BaseException:
            _restore_request_headers_probe_metadata(flow, metadata_snapshot)
            raise
        if isinstance(bounded_classification, request_classification.FirewallInvalidInput):
            _start_request_timing(flow)
            http_local_responses.block_request_classification(flow, bounded_classification)
            _mark_local_requestheaders_response(flow)
            return None
        if bounded_classification is not None and _admit_managed_openrouter_from_headers(
            flow, bounded_classification, request_end_stream=request_end_stream
        ):
            return _authorize_managed_upload(flow, bounded_classification)
        if (
            isinstance(bounded_classification, request_classification.FirewallBlock)
            and bounded_classification.firewall_block.aws_sigv4_body_pending
        ):
            _admit_buffered_aws_sigv4_request(
                flow,
                classification=bounded_classification,
                body_check=aws_sigv4_body_check,
            )
            return None
        if (
            bounded_classification is None
            or bounded_classification.kind != "firewall_allow"
            or firewall_auth_config.auth_base_from_config(
                bounded_classification.firewall_allow.api_entry.get("auth", {})
            )
            or (
                not firewall_auth_config.uses_aws_sigv4(
                    bounded_classification.firewall_allow.api_entry.get("auth", {})
                )
                and bounded_classification.firewall_allow.name != data_router.OWNER
                and bounded_classification.firewall_allow.api_entry.get("networkIntent") is None
            )
        ):
            _restore_request_headers_probe_metadata(flow, metadata_snapshot)
            return None
        classification = request_classification.revalidate_classification_for_current_destination(
            flow,
            bounded_classification,
            defer_unresolved_public_destination=True,
        )
    else:
        classification = _classify_request_for_flow(
            flow,
            defer_unresolved_public_destination=True,
        )
    if _admit_managed_openrouter_from_headers(
        flow, classification, request_end_stream=request_end_stream
    ):
        return _authorize_managed_upload(flow, classification)
    if (
        isinstance(classification, request_classification.FirewallBlock)
        and classification.firewall_block.aws_sigv4_body_pending
    ):
        _admit_buffered_aws_sigv4_request(
            flow,
            classification=classification,
            body_check=aws_sigv4_body_check,
        )
        return None
    if classification.kind == "firewall_invalid_input":
        _start_request_timing(flow)
        http_local_responses.block_request_classification(flow, classification)
        _mark_local_requestheaders_response(flow)
        return None
    if classification.kind == "public_destination_denied":
        _start_request_timing(flow)
        http_local_responses.block_public_destination_denied(
            flow,
            classification.public_destination_denial,
            send_response=False,
        )
        flow.metadata[_REQUEST_HEADERS_TERMINATED] = True
        flow.kill()
        return None

    if (
        classification.kind == "firewall_allow"
        and connector_diagnostics.maybe_make_connector_owner_local_response(
            flow,
            classification,
            commit=False,
        )
    ):
        flow.metadata[_REQUEST_HEADERS_TERMINATED] = True
        return None

    _prebind_requestheaders_upstream_destination(flow, classification)
    if (
        classification.kind == "firewall_allow"
        and classification.firewall_allow.name == data_router.OWNER
    ):
        _check_data_router_request_body(
            flow, classification=classification, request_end_stream=request_end_stream
        )
        if flow.error is not None:
            return None
    if isinstance(
        classification,
        request_classification.FirewallAllow | request_classification.FirewallPolicyAllow,
    ) and (
        (
            request_classification.firewall_allow_uses_public_destination(
                classification.firewall_allow
            )
            or request_authority.custom_http_binding(flow) is not None
        )
        and (
            classification.kind == "firewall_policy_allow"
            or (
                not firewall_auth_config.auth_base_from_config(
                    classification.firewall_allow.api_entry.get("auth", {})
                )
                and not firewall_auth_config.uses_aws_sigv4(
                    classification.firewall_allow.api_entry.get("auth", {})
                )
            )
        )
    ):
        _admit_buffered_public_destination_request(
            flow,
            classification=classification,
            request_end_stream=request_end_stream,
        )
        if (
            flow.error is None
            and classification.kind == "firewall_allow"
            and classification.firewall_allow.api_entry.get("networkIntent") is not None
        ):
            return _admit_custom_network_from_headers(flow, classification, metadata_snapshot)
        if flow.error is None:
            _restore_request_headers_probe_metadata(flow, metadata_snapshot)
        return None

    if classification.kind == "firewall_allow":
        allow = classification.firewall_allow
        sandbox_info = classification.sandbox_info
        auth_base = firewall_auth_config.auth_base_from_config(allow.api_entry.get("auth", {}))
        if auth_base_body_check.kind != "ok" and auth_base:
            _start_request_timing(flow)
            prepare_firewall_metadata(flow, allow, sandbox_info)
            proxy_log_path = flow_metadata.proxy_log_path(flow.metadata)
            firewall_base = flow.metadata[metadata_keys.FIREWALL_BASE]
            if auth_base_body_check.kind == "too_large":
                mark_auth_base_request_too_large(
                    flow,
                    proxy_log_path=proxy_log_path,
                    firewall_base=firewall_base,
                    observed_size=auth_base_body_check.observed_size,
                )
            else:
                mark_auth_base_request_length_required(
                    flow,
                    proxy_log_path=proxy_log_path,
                    firewall_base=firewall_base,
                    reason=auth_base_body_check.reason,
                )
            _terminate_classified_requestheaders(flow)
            return None

        if auth_base and auth_base_body_check.kind == "ok":
            try:
                admission = auth_base_forwarder.reserve_forward_request_admission(
                    auth_base_body_check.observed_size
                )
            except (
                auth_base_forwarder.AuthBaseForwardingSaturatedError,
                RuntimeError,
            ):
                _start_request_timing(flow)
                prepare_firewall_metadata(flow, allow, sandbox_info)
                proxy_log_path = flow_metadata.proxy_log_path(flow.metadata)
                firewall_base = flow.metadata[metadata_keys.FIREWALL_BASE]
                mark_auth_base_forwarding_saturated(
                    flow,
                    proxy_log_path=proxy_log_path,
                    firewall_base=firewall_base,
                )
                _terminate_classified_requestheaders(flow)
                return None
            admission.transfer_to_flow(flow)
            return None

        if firewall_auth_config.uses_aws_sigv4(allow.api_entry.get("auth", {})):
            can_apply_from_headers = (
                not request_classification.firewall_allow_uses_public_destination(allow)
                and not aws_sigv4_flow.requires_body_for_signing(flow)
            )
            if can_apply_from_headers:
                return _try_firewall_request_stream_from_headers(
                    flow,
                    classification=classification,
                    metadata_snapshot=metadata_snapshot,
                    request_end_stream=request_end_stream,
                    capture_body=bool(sandbox_info.get("captureNetworkBodies", False)),
                    aws_sigv4_buffered_fallback=aws_sigv4_body_check,
                )
            _admit_buffered_aws_sigv4_request(
                flow,
                classification=classification,
                body_check=aws_sigv4_body_check,
            )
            return None

    if isinstance(
        classification,
        request_classification.ApiAllow
        | request_classification.BrowserAllow
        | request_classification.FirewallPolicyAllow
        | request_classification.Allow,
    ) and request_classification.should_stream_request(classification):
        if classification.kind == "api_allow" and not _admit_platform_api_request(
            flow, classification
        ):
            _restore_request_headers_probe_metadata(flow, metadata_snapshot)
            return None
        if classification.kind == "allow":
            connector_diagnostics.record_allow_context(flow, classification)
        request_classification.cache_classification(flow, classification)
        _start_request_timing(flow)
        request_streaming.configure_request_stream(
            flow,
            capture_body=bool(classification.sandbox_info.get("captureNetworkBodies", False)),
        )
        return None

    if (
        classification.kind == "firewall_allow"
        and request_classification.should_try_firewall_stream_request(classification)
    ):
        return _try_firewall_request_stream_from_headers(
            flow,
            classification=classification,
            metadata_snapshot=metadata_snapshot,
            request_end_stream=request_end_stream,
            capture_body=bool(classification.sandbox_info.get("captureNetworkBodies", False)),
            aws_sigv4_buffered_fallback=None,
        )

    _restore_request_headers_probe_metadata(flow, metadata_snapshot)
    return None


def _reject_managed_openrouter_request(
    flow: http.HTTPFlow,
    classification: request_classification.FirewallAllow,
    error: managed_openrouter.RequestRejectedError,
    *,
    terminate: bool = False,
    rejection_phase: Literal["requestheaders", "request"] = "request",
) -> None:
    prepare_firewall_metadata(flow, classification.firewall_allow, classification.sandbox_info)
    upload = managed_upload.get(flow)
    if upload is None or not callable(flow.request.stream):
        flow.request.stream = False
    flow.metadata[metadata_keys.SUPPRESS_REQUEST_BODY_CAPTURE] = True
    flow.metadata[metadata_keys.FIREWALL_BILLABLE] = False
    flow_metadata.set_firewall_decision(
        flow.metadata, "BLOCK", error="managed_openrouter_request_rejected"
    )
    length_diagnostics: dict[str, object] = {}
    if isinstance(error, managed_openrouter.BodyLengthRejectedError):
        length_diagnostics = {
            "content_length_kind": error.kind,
            "content_length_limit_bytes": error.limit_bytes,
            "declared_content_length_bytes": error.declared_bytes,
            "declared_content_length_is_exact": error.declared_bytes is not None,
        }
    log_proxy_entry(
        flow_metadata.proxy_log_path(flow.metadata),
        "warn",
        "Managed OpenRouter request rejected",
        type="managed_model_policy",
        reason=str(error),
        rejection_phase=rejection_phase,
        **length_diagnostics,
    )
    if upload is not None and callable(flow.request.stream):
        upload.phase = managed_upload.Phase.REJECTED
        upload.failure = str(error)
        upload.validator = None
        upload.tail = b""
        upload.ready.set()
        # Native response ownership survives a later upload rejection.
        return
    if terminate:
        request_classification.pop_cached_classification(flow)
        flow.metadata[_REQUEST_HEADERS_TERMINATED] = True
        managed_openrouter.release_from_flow(flow)
        flow.kill()
    else:
        flow.response = http_local_responses.make_local_json_response(
            flow,
            403,
            {
                "error": "managed_openrouter_request_rejected",
                "reason": str(error),
                "message": "Request blocked by the managed model preset policy",
            },
        )


def _admit_managed_openrouter_from_headers(
    flow: http.HTTPFlow,
    classification: request_classification.RequestClassification,
    *,
    request_end_stream: bool | None,
) -> bool:
    """Intercept managed auth before every header-phase streaming fast path."""
    if (
        classification.kind != "firewall_allow"
        or classification.firewall_allow.name != managed_openrouter.OWNER
    ):
        return False
    _start_request_timing(flow)
    _prebind_requestheaders_upstream_destination(flow, classification)
    try:
        managed_openrouter.admit_request(
            flow, classification.sandbox_info, request_end_stream=request_end_stream
        )
        upload = managed_upload.get(flow)
        if upload is not None:
            managed_upload_runtime.register(upload)
    except managed_openrouter.RequestRejectedError as error:
        # Known EOF lets the native local response complete without a body wait.
        _reject_managed_openrouter_request(
            flow,
            classification,
            error,
            terminate=request_end_stream is not True,
            rejection_phase="requestheaders",
        )
    return True


def _authorize_managed_upload(
    flow: http.HTTPFlow, classification: request_classification.RequestClassification
) -> Awaitable[None] | None:
    if managed_upload.get(flow) is None or classification.kind != "firewall_allow":
        return None
    return _try_firewall_request_stream_from_headers(
        flow,
        classification=classification,
        metadata_snapshot={},
        request_end_stream=False,
        capture_body=classification.sandbox_info.get("captureNetworkBodies") is True,
        aws_sigv4_buffered_fallback=None,
        managed_policy=managed_openrouter.policy_for_sandbox(classification.sandbox_info),
    )


def _reject_buffered_allowed_request_body(
    flow: http.HTTPFlow,
    *,
    classification: request_classification.FirewallAllow
    | request_classification.FirewallPolicyAllow,
    body_check: request_body_admission.RequestBodyHeaderCheck,
    error: str,
    message: str,
    max_body_bytes: int,
) -> None:
    """Record and terminate an allowed request rejected by buffered body admission."""
    _start_request_timing(flow)
    prepare_firewall_metadata(flow, classification.firewall_allow, classification.sandbox_info)
    flow.metadata[metadata_keys.SUPPRESS_REQUEST_BODY_CAPTURE] = True
    flow_metadata.set_firewall_decision(flow.metadata, "ALLOW", error=error)
    log_proxy_entry(
        flow_metadata.proxy_log_path(flow.metadata),
        "warn",
        message,
        type="firewall",
        firewall_base=flow.metadata[metadata_keys.FIREWALL_BASE],
        error=error,
        framing_error=body_check.reason,
        observed_size=body_check.observed_size,
        request_body_limit_bytes=max_body_bytes,
    )
    _terminate_classified_requestheaders(flow)


def _check_data_router_request_body(
    flow: http.HTTPFlow,
    *,
    classification: request_classification.FirewallAllow,
    request_end_stream: bool | None,
) -> None:
    body_check = request_body_admission.check_request_headers(
        flow,
        request_end_stream=request_end_stream,
        max_body_bytes=DATA_ROUTER_REQUEST_BODY_MAX_BYTES,
        method_allows_missing_content_length=True,
    )
    if body_check.kind == "ok":
        return

    error = (
        "data_router_request_body_too_large"
        if body_check.kind == "too_large"
        else "data_router_request_body_length_required"
    )
    _reject_buffered_allowed_request_body(
        flow,
        classification=classification,
        body_check=body_check,
        error=error,
        message="Data Router request-body limit rejected",
        max_body_bytes=DATA_ROUTER_REQUEST_BODY_MAX_BYTES,
    )


def _admit_buffered_public_destination_request(
    flow: http.HTTPFlow,
    *,
    classification: request_classification.FirewallAllow
    | request_classification.FirewallPolicyAllow,
    request_end_stream: bool | None,
) -> None:
    body_check = request_body_admission.check_request_headers(
        flow,
        request_end_stream=request_end_stream,
        max_body_bytes=public_destination_body_admission.MAX_REQUEST_BODY_BYTES,
        method_allows_missing_content_length=True,
    )
    if body_check.kind == "ok":
        try:
            admission = public_destination_body_admission.reserve(body_check.observed_size)
        except (
            request_body_admission.RequestBodyAdmissionCountSaturatedError,
            request_body_admission.RequestBodyAdmissionByteSaturatedError,
        ):
            error = "public_destination_request_body_admission_saturated"
        else:
            admission.transfer_to_flow(flow)
            return
    elif body_check.kind == "too_large":
        error = "public_destination_request_body_too_large"
    else:
        error = "public_destination_request_body_length_required"

    _reject_buffered_allowed_request_body(
        flow,
        classification=classification,
        body_check=body_check,
        error=error,
        message="publicDestination request-body admission rejected",
        max_body_bytes=public_destination_body_admission.MAX_REQUEST_BODY_BYTES,
    )


def _admit_buffered_aws_sigv4_request(
    flow: http.HTTPFlow,
    *,
    classification: request_classification.FirewallAllow | request_classification.FirewallBlock,
    body_check: request_body_admission.RequestBodyHeaderCheck,
) -> None:
    # Native framing rejection already owns the error and prevents buffering.
    if flow.error is not None:
        return
    if body_check.kind == "ok":
        try:
            admission = aws_sigv4_body_admission.reserve(body_check.observed_size)
        except aws_sigv4_body_admission.AwsSigV4BodyAdmissionSaturatedError:
            pass
        else:
            admission.transfer_to_flow(flow)
            return

    _start_request_timing(flow)
    if isinstance(classification, request_classification.FirewallAllow):
        prepare_firewall_metadata(flow, classification.firewall_allow, classification.sandbox_info)
        action = "ALLOW"
    else:
        # Pending body admission supplies no permission, API identity or auth.
        flow.metadata[metadata_keys.FIREWALL_BASE] = classification.firewall_block.base
        flow.metadata[metadata_keys.FIREWALL_NAME] = classification.firewall_block.name
        action = "BLOCK"
    proxy_log_path = flow_metadata.proxy_log_path(flow.metadata)
    firewall_base = flow.metadata[metadata_keys.FIREWALL_BASE]
    if body_check.kind == "too_large":
        mark_aws_sigv4_request_too_large(
            flow,
            proxy_log_path=proxy_log_path,
            firewall_base=firewall_base,
            observed_size=body_check.observed_size,
            action=action,
        )
    elif body_check.kind != "ok":
        mark_aws_sigv4_request_length_required(
            flow,
            proxy_log_path=proxy_log_path,
            firewall_base=firewall_base,
            reason=body_check.reason,
            action=action,
        )
    else:
        mark_aws_sigv4_request_admission_saturated(
            flow,
            proxy_log_path=proxy_log_path,
            firewall_base=firewall_base,
            action=action,
        )
    aws_sigv4_flow.release_inspection(flow)
    _terminate_classified_requestheaders(flow)


async def _admit_custom_network_from_headers(
    flow: http.HTTPFlow,
    classification: request_classification.FirewallAllow,
    metadata_snapshot: dict[str, object],
) -> None:
    """Authenticate without bypassing the existing bounded upload owner."""
    allow = classification.firewall_allow
    expected_run_id = flow_metadata.run_id(flow.metadata)
    expected_request = request_authority.capture_firewall_request_identity(flow)
    result = await try_apply_stream_safe_firewall_auth_for_requestheaders(
        flow,
        allow,
        classification.sandbox_info,
        revalidate_current_firewall_authorization=lambda: (
            _firewall_authorization_is_current_for_requestheaders(
                flow, allow, expected_run_id=expected_run_id, expected_request=expected_request
            )
        ),
    )
    if result is FirewallHeaderPhaseAuthResult.REJECTED:
        _mark_local_requestheaders_response(flow)
    elif result is FirewallHeaderPhaseAuthResult.APPLIED:
        request_classification.cache_classification(flow, classification)
        flow.metadata[_FIREWALL_AUTH_APPLIED_IN_REQUESTHEADERS] = True
    else:
        _restore_request_headers_probe_metadata(flow, metadata_snapshot)


async def _try_firewall_request_stream_from_headers(
    flow: http.HTTPFlow,
    *,
    classification: request_classification.FirewallAllow,
    metadata_snapshot: dict[str, object],
    request_end_stream: bool | None,
    capture_body: bool,
    aws_sigv4_buffered_fallback: request_body_admission.RequestBodyHeaderCheck | None,
    managed_policy: managed_openrouter.PresetPolicy | None = None,
) -> None:
    allow = classification.firewall_allow
    sandbox_info = classification.sandbox_info
    request_snapshot = request_probe_snapshot.RequestProbeSnapshot.capture(flow.request)

    def restore_request_state() -> None:
        request_snapshot.restore(flow.request)

    def fall_back() -> None:
        restore_request_state()
        if managed_policy is not None:
            managed_openrouter.release_from_flow(flow)
            flow.metadata[_REQUEST_HEADERS_TERMINATED] = True
            flow.kill()
            return
        if aws_sigv4_buffered_fallback is None:
            _restore_request_headers_probe_metadata(flow, metadata_snapshot)
            return
        _admit_buffered_aws_sigv4_request(
            flow,
            classification=classification,
            body_check=aws_sigv4_buffered_fallback,
        )

    if _firewall_allow_injects_ordinary_upstream_credentials(
        allow
    ) and not _admit_connector_auth_request(
        flow,
        platform_connector_auth=classification.platform_connector_auth,
    ):
        fall_back()
        return
    if _builtin_host_policy_error_for_firewall_allow(flow, allow) is not None:
        fall_back()
        return

    response_encoding_negotiation.prepare_request(
        flow,
        firewall_name=allow.name,
        billable=is_billable_firewall(allow.name, sandbox_info),
        websocket_header_work_limit=_WEBSOCKET_HANDSHAKE_HEADER_WORK_LIMIT,
    )
    _start_request_timing(flow)
    expected_run_id = flow_metadata.run_id(flow.metadata)
    expected_request = request_authority.capture_firewall_request_identity(flow)
    try:
        result = await try_apply_stream_safe_firewall_auth_for_requestheaders(
            flow,
            allow,
            sandbox_info,
            revalidate_current_firewall_authorization=lambda: (
                _firewall_authorization_is_current_for_requestheaders(
                    flow,
                    allow,
                    expected_run_id=expected_run_id,
                    expected_request=expected_request,
                    expected_managed_policy=managed_policy,
                )
            ),
        )
    except asyncio.CancelledError, Exception:
        if managed_policy is not None:
            managed_openrouter.release_from_flow(flow)
            if flow.killable:
                flow.kill()
        restore_request_state()
        _restore_request_headers_probe_metadata(flow, metadata_snapshot)
        raise
    if result is FirewallHeaderPhaseAuthResult.REJECTED:
        restore_request_state()
        # Complete the local error through native framing before upload EOF.
        # The compatibility owner bypasses body buffering and retires the upload.
        managed_openrouter.release_from_flow(flow)
        _release_request_probe_state(flow)
        _mark_local_requestheaders_response(flow)
        return
    if result is not FirewallHeaderPhaseAuthResult.APPLIED:
        fall_back()
        return

    terminal_usage.track_flow_if_needed(
        flow,
        is_billable_firewall(allow.name, sandbox_info),
    )
    try:
        request_classification.cache_classification(flow, classification)
        flow.metadata[_FIREWALL_AUTH_APPLIED_IN_REQUESTHEADERS] = True
        await _prepare_codex_catalog_request_with_upstream_revalidation(
            flow,
            allow,
            expected_run_id=expected_run_id,
            expected_request=expected_request,
            request_end_stream=request_end_stream is True,
        )
        if flow.response is None:
            request_streaming.configure_request_stream(
                flow,
                capture_body=capture_body,
                inspect_body=usage.needs_connector_request_body_inspection(flow),
            )
            if managed_policy is not None:
                upload = managed_upload.get(flow)
                if upload is None or not callable(flow.request.stream):
                    fall_back()
                    return
                upload.observe = flow.request.stream
                upload.authorized = lambda: _firewall_authorization_is_current_for_requestheaders(
                    flow,
                    allow,
                    expected_run_id=expected_run_id,
                    expected_request=expected_request,
                    expected_managed_policy=managed_policy,
                    credentials_applied=True,
                )
                upload.on_reject = lambda reason: _reject_managed_openrouter_request(
                    flow, classification, managed_openrouter.RequestRejectedError(reason)
                )
                flow.request.stream = upload
            if allow.name == managed_openrouter.OWNER:
                managed_openrouter.enable_routing_log(flow)
            # A streaming upload may receive an upstream response before request EOF.
            _observe_connector(flow, sandbox_info, allow.name)
    except asyncio.CancelledError, Exception:
        _release_terminal_flow_state(flow, release_tracking=True)
        restore_request_state()
        _restore_request_headers_probe_metadata(flow, metadata_snapshot)
        raise


def _revalidate_current_firewall_authorization_for_request(
    flow: http.HTTPFlow,
    allow: matching.FirewallAllow,
    *,
    expected_run_id: str,
    expected_request: request_authority.FirewallRequestIdentity,
    expected_managed_policy: managed_openrouter.PresetPolicy | None = None,
    credentials_applied: bool = False,
) -> bool:
    current_classification = _current_firewall_authorization_classification(
        flow,
        allow,
        original_authority=expected_request.authority,
        credentials_applied=credentials_applied,
    )
    current_allow = _equivalent_current_firewall_allow(
        current_classification,
        expected_allow=allow,
        expected_run_id=expected_run_id,
    )
    if current_allow is None or not request_authority.firewall_request_identity_is_current(
        flow, expected_request
    ):
        _block_current_firewall_authorization(flow, current_classification)
        return False
    if allow.name == managed_openrouter.OWNER and (
        expected_managed_policy is None
        or managed_openrouter.policy_for_sandbox(current_allow.sandbox_info)
        != expected_managed_policy
    ):
        _block_current_firewall_authorization(flow, current_classification)
        return False
    if _firewall_allow_injects_ordinary_upstream_credentials(
        allow
    ) and not _connector_auth_destination_is_current(flow, current_allow):
        _block_upstream_destination_unbound(flow, reason="connector_auth")
        return False

    host_policy_error = _builtin_host_policy_error_for_firewall_allow(
        flow,
        current_allow.firewall_allow,
    )
    if host_policy_error is not None:
        _block_builtin_host_policy_denied(
            flow,
            allow=current_allow.firewall_allow,
            error=host_policy_error,
        )
        return False

    return True


def _current_firewall_authorization_classification(
    flow: http.HTTPFlow,
    allow: matching.FirewallAllow,
    *,
    original_authority: request_authority.TrustedAuthority,
    credentials_applied: bool,
) -> request_classification.RequestClassification:
    preserved_probe_metadata = {
        key: flow.metadata[key]
        for key in (
            metadata_keys.HTTP_REQUEST_START_MONOTONIC,
            metadata_keys.WEBSOCKET_UPGRADE_REQUEST,
            metadata_keys.AWS_SIGV4_REQUEST_INSPECTION,
            metadata_keys.RESPONSE_ENCODING_NEGOTIATION,
        )
        if key in flow.metadata
    }
    request_classification.restore_request_headers_probe_metadata(
        flow,
        preserved_probe_metadata,
    )
    applied_credential_owner = (
        allow.name if credentials_applied and allow.selection_hint == "placeholder" else None
    )
    classification = _classify_request_for_flow(
        flow, applied_credential_owner=applied_credential_owner
    )
    # Reclassify the actual request, but retain the pre-injection log target.
    flow.metadata[metadata_keys.ORIGINAL_URL] = original_authority.url
    http_network_log.set_target(
        flow,
        url=original_authority.url,
        host=original_authority.host,
        port=original_authority.port,
    )
    return classification


def _equivalent_current_firewall_allow(
    classification: request_classification.RequestClassification,
    *,
    expected_allow: matching.FirewallAllow,
    expected_run_id: str,
) -> request_classification.FirewallAllow | None:
    if not isinstance(classification, request_classification.FirewallAllow):
        return None
    current_run_id = classification.sandbox_info.get("runId")
    if current_run_id != expected_run_id:
        return None
    current_allow = classification.firewall_allow
    # Intent and a sole owner can authorize the same route. The placeholder
    # binding must remain stable because injection replaces its input.
    if current_allow != expected_allow and (
        "placeholder" in (current_allow.selection_hint, expected_allow.selection_hint)
        or current_allow._replace(selection_hint=expected_allow.selection_hint) != expected_allow
    ):
        return None
    return classification


def _firewall_authorization_is_current_for_requestheaders(
    flow: http.HTTPFlow,
    allow: matching.FirewallAllow,
    *,
    expected_run_id: str,
    expected_request: request_authority.FirewallRequestIdentity,
    expected_managed_policy: managed_openrouter.PresetPolicy | None = None,
    credentials_applied: bool = False,
) -> bool:
    current_classification = _current_firewall_authorization_classification(
        flow,
        allow,
        original_authority=expected_request.authority,
        credentials_applied=credentials_applied,
    )
    current_allow = _equivalent_current_firewall_allow(
        current_classification,
        expected_allow=allow,
        expected_run_id=expected_run_id,
    )
    return (
        current_allow is not None
        and (
            allow.name != managed_openrouter.OWNER
            or managed_openrouter.policy_for_sandbox(current_allow.sandbox_info)
            == expected_managed_policy
        )
        and request_authority.firewall_request_identity_is_current(flow, expected_request)
        and _connector_auth_destination_is_current(flow, current_allow)
        and _builtin_host_policy_error_for_firewall_allow(flow, current_allow.firewall_allow)
        is None
    )


def _clear_stale_firewall_authorization_metadata(flow: http.HTTPFlow) -> None:
    for key in _STALE_FIREWALL_AUTHORIZATION_METADATA_KEYS:
        flow.metadata.pop(key, None)


def _block_current_firewall_authorization(
    flow: http.HTTPFlow,
    classification: request_classification.RequestClassification,
) -> None:
    original_url, host, port = http_network_log.target(flow)
    try:
        _clear_stale_firewall_authorization_metadata(flow)
        if isinstance(classification, request_classification.BlockingRequestClassification):
            http_local_responses.block_request_classification(flow, classification)
            return
        http_local_responses.block_firewall_authorization_changed(
            flow,
            current_decision=classification.kind,
        )
    finally:
        # Initial authority denial owns its diagnostic target. Post-auth denial
        # must retain the pre-injection target, not an injected query credential.
        flow.metadata[metadata_keys.ORIGINAL_URL] = original_url
        http_network_log.set_target(flow, url=original_url, host=host, port=port)


async def _prepare_codex_catalog_request_with_upstream_revalidation(
    flow: http.HTTPFlow,
    allow: matching.FirewallAllow,
    *,
    expected_run_id: str,
    expected_request: request_authority.FirewallRequestIdentity,
    request_end_stream: bool,
) -> None:
    """Coordinate catalog preparation with post-wait provider revalidation.

    A successful local cache response never continues to the provider. When
    ``prepare_request()`` reports that this flow waited and no local response exists,
    the suspension may have invalidated its connector binding, registry-backed
    firewall authorization, destination, or host-policy assumptions, so ordinary
    credential-bearing continuation is revalidated before proceeding. See
    ``test_catalog_wait_revalidates_only_provider_continuation`` for owner failure,
    timeout, and local-response coverage across both request hooks.
    """
    waited_for_in_flight = await codex_model_catalog_cache.prepare_request(
        flow,
        request_end_stream=request_end_stream,
    )
    if (
        waited_for_in_flight
        and flow.response is None
        and _firewall_allow_injects_ordinary_upstream_credentials(allow)
    ):
        _revalidate_current_firewall_authorization_for_request(
            flow,
            allow,
            expected_run_id=expected_run_id,
            expected_request=expected_request,
            credentials_applied=True,
        )


def _unhandled_request_classification(classification: NoReturn) -> NoReturn:
    raise AssertionError(f"Unhandled request classification: {classification!r}")


def _release_request_probe_state(flow: http.HTTPFlow) -> None:
    """Discard the reusable SigV4 inspection and cached request classification."""
    aws_sigv4_flow.release_inspection(flow)
    request_classification.pop_cached_classification(flow)


def _release_early_request_preparation(flow: http.HTTPFlow) -> None:
    """Release preparation state when the request hook skips normal dispatch."""
    auth_base_forwarder.release_forward_request_admission_from_flow(flow)
    aws_sigv4_body_admission.release_from_flow(flow)
    public_destination_body_admission.release_from_flow(flow)
    _release_request_probe_state(flow)


def _observe_connector(flow: http.HTTPFlow, sandbox: dict, name: str) -> None:
    if isinstance(sandbox, registry.RegistrySandboxInfo) and sandbox.get("runDiagnostics"):
        connector = sandbox.connector_ids.get(name)
        if connector is not None:
            run_usage.observe_connector(flow_metadata.run_id(flow.metadata), connector)


async def request(flow: http.HTTPFlow) -> None:
    """Dispatch a request-phase classification and apply its outcome.

    `request_classification.classification_for_request()` reuses an intentionally
    cached header-phase classification when present and revalidates cached
    firewall allows against the current destination. Otherwise it delegates to
    `request_classification.classify_request()`, which owns the canonical decision
    order. This hook dispatches the current-state result.
    """
    ephemeral = _ephemeral_classification(flow)
    if ephemeral is not None:
        if flow.response is None and flow.error is None:
            _handle_ephemeral_request(flow, ephemeral)
        return

    if flow.metadata.get(_REQUEST_HEADERS_TERMINATED):
        managed_openrouter.release_from_flow(flow)
        _release_early_request_preparation(flow)
        return

    codex_model_catalog_cache.capture_and_strip_prefetch_marker(flow)
    connector_intent.capture_and_strip(flow)

    if flow.response is not None or flow.error is not None:
        # An early provider response can overlap streamed EOF. Keep upload
        # transport ownership until its drain or terminal response boundary.
        if flow.error is not None:
            managed_openrouter.release_from_flow(flow)
        elif managed_upload.get(flow) is not None:
            flow.metadata[metadata_keys.REQUEST_STREAM_COMPLETE] = True
        _release_early_request_preparation(flow)
        return

    try:
        if request_streaming.streamed_request_size(flow) is not None:
            flow.metadata[metadata_keys.REQUEST_STREAM_COMPLETE] = True

        try:
            preparation = custom_http.prepare(flow, registry_path=get_registry_path())
            if preparation is not None:
                await preparation
        except custom_http.InvalidFirewallInputError as error:
            _block_custom_http_invalid_input(flow, error)
            return
        except request_authority.AuthorityValidationError as error:
            _classify_request_for_flow(flow)
            http_local_responses.block_authority_validation_error(flow, error)
            return
        classification = _request_classification_for_flow(flow)
        if isinstance(classification, request_classification.EphemeralClassification):
            _handle_ephemeral_request(flow, classification)
            return
        if (
            classification.kind != "firewall_allow"
            or not firewall_auth_config.auth_base_from_config(
                classification.firewall_allow.api_entry.get("auth", {})
            )
        ):
            auth_base_forwarder.release_forward_request_admission_from_flow(flow)
        if classification.kind != "firewall_allow" or not firewall_auth_config.uses_aws_sigv4(
            classification.firewall_allow.api_entry.get("auth", {})
        ):
            aws_sigv4_body_admission.release_from_flow(flow)

        if request_classification.classification_needs_request_timing(classification):
            _start_request_timing(flow)

        if classification.kind == "no_client_ip":
            addon_process_logging.emit_addon_process_event(
                "warn",
                "No client IP available, passing through",
            )
            return
        if isinstance(classification, request_classification.BlockingRequestClassification):
            if isinstance(classification, request_classification.PublicDestinationDenied):
                terminal_usage.release_tracked_flow(flow)
            http_local_responses.block_request_classification(flow, classification)
            return
        if classification.kind == "native_rejected":
            return
        if classification.kind == "pass_through":
            return
        if classification.kind == "api_allow":
            if not _admit_platform_api_request(flow, classification):
                _block_upstream_destination_unbound(flow, reason="api_allow")
                return
            flow_metadata.set_firewall_decision(flow.metadata, "ALLOW")
            return
        if classification.kind == "browser_allow":
            # Browser-originated traffic intentionally bypasses connector
            # firewall handling. User-Agent is the short-term heuristic for that
            # business passthrough, not trusted provenance.
            flow_metadata.set_firewall_decision(flow.metadata, "ALLOW")
            flow.metadata[metadata_keys.FIREWALL_BILLABLE] = False
            return
        if classification.kind == "firewall_policy_allow":
            prepare_firewall_metadata(
                flow,
                classification.firewall_allow,
                classification.sandbox_info,
            )
            flow.metadata[metadata_keys.FIREWALL_BILLABLE] = False
            flow.metadata.pop(metadata_keys.MODEL_USAGE_PROVIDER, None)
            flow.metadata.pop(metadata_keys.MODEL_USAGE_LONG_CONTEXT_MIN_TOTAL_INPUT_TOKENS, None)
            flow_metadata.set_firewall_decision(flow.metadata, "ALLOW")
            if websocket_handshake.is_websocket_upgrade_request(
                flow,
                websocket_header_work_limit=_WEBSOCKET_HANDSHAKE_HEADER_WORK_LIMIT,
            ):
                flow.metadata[metadata_keys.WEBSOCKET_UPGRADE_REQUEST] = True
            run_usage.admit(flow)
            return
        if classification.kind == "firewall_allow":
            allow = classification.firewall_allow
            sandbox_info = classification.sandbox_info
            managed_policy = None
            if allow.name == managed_openrouter.OWNER:
                try:
                    managed_policy = managed_openrouter.validate_request(flow, sandbox_info)
                except managed_openrouter.RequestRejectedError as error:
                    _reject_managed_openrouter_request(flow, classification, error)
                    return
            if connector_diagnostics.maybe_make_connector_owner_local_response(
                flow,
                classification,
                commit=True,
            ):
                auth_base_forwarder.release_forward_request_admission_from_flow(flow)
                terminal_usage.release_tracked_flow(flow)
                return
            if flow.metadata.get(_FIREWALL_AUTH_APPLIED_IN_REQUESTHEADERS):
                _observe_connector(flow, sandbox_info, allow.name)
                return
            if _firewall_allow_injects_ordinary_upstream_credentials(
                allow
            ) and not _admit_connector_auth_request(
                flow,
                platform_connector_auth=classification.platform_connector_auth,
            ):
                prepare_firewall_metadata(flow, allow, sandbox_info)
                _block_upstream_destination_unbound(flow, reason="connector_auth")
                return
            host_policy_error = _builtin_host_policy_error_for_firewall_allow(flow, allow)
            if host_policy_error is not None:
                prepare_firewall_metadata(flow, allow, sandbox_info)
                _block_builtin_host_policy_denied(
                    flow,
                    allow=allow,
                    error=host_policy_error,
                )
                return
            response_encoding_negotiation.prepare_request(
                flow,
                firewall_name=allow.name,
                billable=is_billable_firewall(allow.name, sandbox_info),
                websocket_header_work_limit=_WEBSOCKET_HANDSHAKE_HEADER_WORK_LIMIT,
            )
            run_usage.admit(flow, namespace=allow.name)
            terminal_usage.track_flow_if_needed(
                flow,
                is_billable_firewall(allow.name, sandbox_info),
            )
            expected_run_id = flow_metadata.run_id(flow.metadata)
            expected_request = request_authority.capture_firewall_request_identity(flow)
            auth_result = await handle_firewall_request(
                flow,
                allow,
                sandbox_info,
                revalidate_current_firewall_authorization=lambda: (
                    _revalidate_current_firewall_authorization_for_request(
                        flow,
                        allow,
                        expected_run_id=expected_run_id,
                        expected_request=expected_request,
                        expected_managed_policy=managed_policy,
                    )
                ),
            )
            if auth_result is FirewallAuthHandlingResult.LOCAL_RESPONSE:
                # Local firewall/auth errors never reach a provider. They only
                # need pre-tracking to keep shutdown from racing while auth is
                # resolving, so release as soon as the local response exists.
                auth_base_forwarder.release_forward_request_admission_from_flow(flow)
                terminal_usage.release_tracked_flow(flow)
            elif auth_result is FirewallAuthHandlingResult.CONTINUE_UPSTREAM:
                if allow.name == data_router.OWNER:
                    data_router.prepare_request(flow)
                await _prepare_codex_catalog_request_with_upstream_revalidation(
                    flow,
                    allow,
                    expected_run_id=expected_run_id,
                    expected_request=expected_request,
                    request_end_stream=True,
                )
                if allow.name == managed_openrouter.OWNER:
                    managed_openrouter.enable_routing_log(flow)
                if flow.response is None and flow.error is None:
                    _observe_connector(flow, sandbox_info, allow.name)
            elif auth_result is FirewallAuthHandlingResult.INLINE_PROVIDER_RESPONSE:
                _observe_connector(flow, sandbox_info, allow.name)
            return

        if classification.kind == "allow":
            connector_diagnostics.record_allow_context(flow, classification)
            flow_metadata.set_firewall_decision(flow.metadata, "ALLOW")
            return

        _unhandled_request_classification(classification)
    except (asyncio.CancelledError, Exception) as error:
        if isinstance(error, Exception) and flow.response is None and flow.error is None:
            flow.response = http_local_responses.make_local_json_response(
                flow,
                500,
                {
                    "error": "request_processing_failed",
                    "message": "Request processing failed",
                },
            )
        flow.metadata.pop(metadata_keys.HTTP_REQUEST_START_MONOTONIC, None)
        auth_base_forwarder.release_forward_request_admission_from_flow(flow)
        aws_sigv4_body_admission.release_from_flow(flow)
        public_destination_body_admission.release_from_flow(flow)
        managed_openrouter.release_from_flow(flow)
        codex_subscription_usage.release_flow(flow)
        terminal_usage.release_tracked_flow(flow)
        raise
    finally:
        _release_request_probe_state(flow)


# ============================================================================
# HTTP Response Handlers
# ============================================================================


def responseheaders(flow: http.HTTPFlow) -> None:
    """Install response stream buffering and incremental body parsers."""
    if request_classification.EPHEMERAL_FLOW in flow.metadata:
        if flow.response is not None:
            if flow.response.status_code == _HTTP_SWITCHING_PROTOCOLS:
                ephemeral_body_capture.release(flow)
                flow.kill()
            else:
                observer = ephemeral_body_capture.make_stream_observer(flow)
                flow.response.stream = observer if observer is not None else True
        return
    codex_model_catalog_cache.observe_authenticated_models_etag(flow)
    catalog = codex_model_catalog_cache.handle_response_headers(flow)
    if catalog == "stop":
        return
    if connector_diagnostics.install_response_stream_if_needed(flow):
        return
    response_streaming.configure_response_stream(
        flow,
        websocket_header_work_limit=_WEBSOCKET_HANDSHAKE_HEADER_WORK_LIMIT,
    )
    if isinstance(catalog, codex_model_catalog_cache.CaptureCandidate):
        codex_model_catalog_cache.wrap_response_stream(flow, catalog)


def websocket_message(flow: http.HTTPFlow) -> Awaitable[None] | None:
    """Bound WebSocket history and observe model-provider protocol events."""
    return websocket_inspection.inspect_message(flow)


def _release_terminal_flow_state(
    flow: http.HTTPFlow,
    *,
    release_tracking: bool,
    release_aws_sigv4_body_admission: bool = True,
) -> None:
    header_auth_response.take(flow)
    if release_tracking:
        websocket_inspection.release(flow)
        websocket_framing.log_limit_violation(flow)
        websocket_retention.release_terminal_messages(flow)
        terminal_usage.release_model_websocket_terminal_state(flow)
    request_classification.pop_cached_classification(flow)
    flow.metadata.pop(_FIREWALL_AUTH_APPLIED_IN_REQUESTHEADERS, None)
    release_network_admission_from_flow(flow)
    aws_sigv4_flow.release_inspection(flow)
    flow.metadata.pop(metadata_keys.WEBSOCKET_UPGRADE_REQUEST, None)
    flow.metadata.pop(metadata_keys.RESPONSE_ENCODING_NEGOTIATION, None)
    flow.metadata.pop(metadata_keys.CUSTOM_HTTP_BINDING, None)
    request_streaming.release_request_stream_state(flow)
    connector_diagnostics.release_flow_state(flow)
    codex_model_catalog_cache.release_flow_state(flow)
    codex_subscription_usage.release_flow(flow)
    response_streaming.release_response_stream_state(flow)
    auth_base_forwarder.release_forward_request_admission_from_flow(flow)
    public_destination_body_admission.release_from_flow(flow)
    managed_openrouter.release_from_flow(flow)
    if release_aws_sigv4_body_admission:
        aws_sigv4_body_admission.release_from_flow(flow)
    if release_tracking:
        terminal_usage.release_tracked_flow(flow)
        websocket_framing.release_flow_state(flow)


def websocket_end(flow: http.HTTPFlow) -> None:
    """Settle model-provider usage for a WebSocket-upgraded response."""
    try:
        websocket_inspection.release(flow)
        run_id = flow_metadata.run_id(flow.metadata)
        if run_id:
            terminal_usage.report_model_provider_usage_once(flow, run_id)
    finally:
        _release_terminal_flow_state(flow, release_tracking=True)


def _should_retain_model_websocket_tracking(flow: http.HTTPFlow) -> bool:
    return websocket_handshake.is_confirmed_websocket_upgrade_response(
        flow,
        websocket_header_work_limit=_WEBSOCKET_HANDSHAKE_HEADER_WORK_LIMIT,
    ) and model_websocket_usage.is_enabled(flow)


async def responseinspection(flow: http.HTTPFlow) -> None:
    """Join the bounded inspector at the version-locked transport checkpoint."""
    await response_streaming.drain_response_inspection(flow)


def response(flow: http.HTTPFlow) -> Awaitable[None] | None:
    if request_classification.EPHEMERAL_FLOW in flow.metadata:
        _finish_ephemeral_http(flow, completed=True)
        return None
    return _run_http_terminal_hook(flow, response_hook=True)


def _run_http_terminal_hook(
    flow: http.HTTPFlow,
    *,
    response_hook: bool,
) -> Awaitable[None] | None:
    handle = _handle_response if response_hook else _handle_error
    try:
        if response_streaming.has_pending_response_inspection(flow):
            return _complete_http_terminal_hook(
                flow,
                _handle_http_terminal_after_inspection(flow, handle),
                response_hook=response_hook,
            )
        continuation = handle(flow)
    except BaseException:
        _finish_http_terminal_hook(
            flow,
            response_hook=response_hook,
            handler_completed=False,
        )
        raise
    if continuation is not None:
        return _complete_http_terminal_hook(flow, continuation, response_hook=response_hook)

    _finish_http_terminal_hook(flow, response_hook=response_hook, handler_completed=True)
    return None


async def _handle_http_terminal_after_inspection(
    flow: http.HTTPFlow,
    handle: Callable[[http.HTTPFlow], Awaitable[None] | None],
) -> None:
    await responseinspection(flow)
    continuation = handle(flow)
    if continuation is not None:
        await continuation


async def _complete_http_terminal_hook(
    flow: http.HTTPFlow,
    continuation: Awaitable[None],
    *,
    response_hook: bool,
) -> None:
    handler_completed = False
    try:
        await continuation
        handler_completed = True
    finally:
        _finish_http_terminal_hook(
            flow,
            response_hook=response_hook,
            handler_completed=handler_completed,
        )


def _finish_http_terminal_hook(
    flow: http.HTTPFlow,
    *,
    response_hook: bool,
    handler_completed: bool,
) -> None:
    release_tracking = True
    try:
        if response_hook and handler_completed:
            release_tracking = not _should_retain_model_websocket_tracking(flow)
    finally:
        _release_terminal_flow_state(
            flow,
            release_tracking=release_tracking,
            release_aws_sigv4_body_admission=not response_hook or flow.websocket is None,
        )


def _handle_response(flow: http.HTTPFlow) -> Awaitable[None] | None:
    """
    Handle response and log network activity.
    """
    # Pop before any early return so tracked flows consume timing exactly once.
    start_time = flow.metadata.pop(metadata_keys.HTTP_REQUEST_START_MONOTONIC, None)

    run_id = flow_metadata.run_id(flow.metadata)
    if not run_id:
        # Unregistered sandbox: the request handler returned before populating
        # metadata, so none of this handler's work applies.
        return None

    latency_ms = elapsed_ms(start_time)
    original_url = flow.metadata[metadata_keys.ORIGINAL_URL]
    firewall_action = flow_metadata.firewall_action(flow.metadata)

    connector_diagnostics.maybe_replace_response(flow, original_url=original_url)
    pending_work: Awaitable[None] | None
    if flow_metadata.firewall_name(flow.metadata) == data_router.OWNER:
        pending_work = data_router.register_response(flow)
    else:
        pending_work = codex_model_catalog_cache.finalize_response(flow)
        # Preserve network latency's sampling point before newly deferred parsing.
        if pending_work is None and response_streaming.start_buffered_response_inspection(flow):
            pending_work = responseinspection(flow)
    if pending_work is not None:
        return _finish_response_after_terminal_work(
            flow,
            pending_work,
            run_id=run_id,
            latency_ms=latency_ms,
            original_url=original_url,
            firewall_action=firewall_action,
        )
    return _finish_response_handling(
        flow,
        run_id=run_id,
        latency_ms=latency_ms,
        original_url=original_url,
        firewall_action=firewall_action,
    )


async def _finish_response_after_terminal_work(
    flow: http.HTTPFlow,
    pending_work: Awaitable[None],
    *,
    run_id: str,
    latency_ms: int,
    original_url: str,
    firewall_action: str,
) -> None:
    await pending_work
    notification = _finish_response_handling(
        flow,
        run_id=run_id,
        latency_ms=latency_ms,
        original_url=original_url,
        firewall_action=firewall_action,
    )
    if notification is not None:
        await notification


def _finish_response_handling(
    flow: http.HTTPFlow,
    *,
    run_id: str,
    latency_ms: int,
    original_url: str,
    firewall_action: str,
) -> Awaitable[None] | None:
    request_size = http_network_log.request_size(flow)
    status_code = flow.response.status_code if flow.response else 0

    # Log HTTP network entry for this run. DNS/kmsg rows are produced by the
    # Rust runner; api-contracts is the shared network-log schema boundary.
    # [NETWORK_LOG_FIELDS]
    network_log_path = flow_metadata.network_log_path(flow.metadata)
    proxy_log_path = flow_metadata.proxy_log_path(flow.metadata)
    if network_log_path:
        response_size = http_network_log.response_size(flow)
        http_network_log.write_entry(
            flow,
            log_path=network_log_path,
            action=firewall_action,
            status_code=status_code,
            latency_ms=latency_ms,
            request_size=request_size,
            response_size=response_size,
        )

    response_streaming.finalize_model_sse_usage(flow)
    response_streaming.finalize_model_json_usage(flow, proxy_log_path)

    if not model_websocket_usage.is_enabled(flow):
        run_usage.observe_terminal_http(flow)
        subscription_usage.report_http(flow, latency_ms=latency_ms)
    codex_subscription_usage.finalize_response(flow)

    terminal_usage.report_model_provider_usage_once(flow, run_id)

    # Billable connector usage observation (issue #9504, stage 0).
    response_streaming.finalize_connector_response_state(flow)
    usage.report_connector_usage(flow, run_id)

    handle_response_auth_failure(flow)

    # Log HTTP error responses to the per-job proxy JSONL log.
    if flow.response and flow.response.status_code >= _HTTP_STATUS_ERROR_MIN:
        url_projection = project_url_for_proxy_log(original_url)
        log_proxy_entry(
            proxy_log_path,
            "warn",
            f"Response {flow.response.status_code}: {url_projection.value}",
            type="http_error",
            status=flow.response.status_code,
            **url_projection.truncation_fields(),
        )

    return gmail_draft_update.notify_if_updated(flow, run_id)


def error(flow: http.HTTPFlow) -> Awaitable[None] | None:
    if request_classification.EPHEMERAL_FLOW in flow.metadata:
        _finish_ephemeral_http(flow, completed=False)
        return None
    websocket_inspection.release(flow)
    return _run_http_terminal_hook(flow, response_hook=False)


def _handle_error(flow: http.HTTPFlow) -> Awaitable[None] | None:
    """Handle registered-run terminal work after a connection-level error."""
    start_time = flow.metadata.pop(metadata_keys.HTTP_REQUEST_START_MONOTONIC, None)
    codex_model_catalog_cache.handle_error(flow)

    if not flow_metadata.run_id(flow.metadata):
        return None

    latency_ms = elapsed_ms(start_time)
    connector_diagnostics.handle_error(flow)

    if flow_metadata.firewall_name(flow.metadata) == data_router.OWNER:
        return _finish_data_router_error(flow, latency_ms=latency_ms)

    # Complete captured model evidence remains observable on errors. Keep the
    # pre-inspection network timing and connector interruption policy intact.
    if response_streaming.start_buffered_response_inspection(flow, interrupted=True):
        return _finish_error_after_inspection(flow, latency_ms=latency_ms)
    _finish_error_handling(flow, latency_ms=latency_ms)
    return None


async def _finish_data_router_error(flow: http.HTTPFlow, *, latency_ms: int) -> None:
    try:
        await data_router.register_response(flow)
    finally:
        _finish_error_handling(flow, latency_ms=latency_ms)


async def _finish_error_after_inspection(flow: http.HTTPFlow, *, latency_ms: int) -> None:
    await responseinspection(flow)
    _finish_error_handling(flow, latency_ms=latency_ms)


def _finish_error_handling(flow: http.HTTPFlow, *, latency_ms: int) -> None:
    run_id = flow_metadata.run_id(flow.metadata)
    network_log_path = flow_metadata.network_log_path(flow.metadata)
    proxy_log_path = flow_metadata.proxy_log_path(flow.metadata)
    original_url = flow.metadata[metadata_keys.ORIGINAL_URL]
    firewall_action = flow_metadata.firewall_action(flow.metadata)
    request_size = http_network_log.request_size(flow)
    error_msg = project_connection_error_for_log(flow.error.msg if flow.error else "unknown error")

    if network_log_path:
        # [NETWORK_LOG_FIELDS] — HTTP error fields; api-contracts is the shared schema boundary.
        http_network_log.write_entry(
            flow,
            log_path=network_log_path,
            action=firewall_action,
            status_code=0,
            latency_ms=latency_ms,
            request_size=request_size,
            response_size=0,
            error=error_msg,
        )

    # Report proxy-extracted usage for model provider responses.
    # The SSE parser may have partially populated model_provider_usage before the
    # connection error occurred.  Partial data is better than none.
    response_streaming.finalize_model_sse_usage(flow)
    response_streaming.observe_interrupted_model_json(flow)
    run_usage.observe_terminal_http(flow, interrupted=True)
    subscription_usage.report_http(flow, latency_ms=latency_ms, interrupted=True)
    terminal_usage.report_model_provider_usage_once(flow, run_id)

    # Connector parsers opt into interrupted reporting only when accumulated
    # partial observations are independently billable. Ordinary JSON parsers do
    # not opt in because incomplete responses could reach request-side hints.
    if response_streaming.finalize_interrupted_connector_response_state(flow):
        usage.report_connector_usage(flow, run_id)

    url_projection = project_url_for_proxy_log(original_url)
    log_proxy_entry(
        proxy_log_path,
        "warn",
        f"Error: {error_msg}: {url_projection.value}",
        type="connection_error",
        error=error_msg,
        **url_projection.truncation_fields(),
    )


# ============================================================================
# Graceful Shutdown
# ============================================================================


def done():
    """Flush pending billing usage and stop addon workers before mitmproxy exits.

    The runner flush lifecycle closes delivery admission, waits for any active
    delivery worker, and flushes buffered billing usage before this hook shuts
    down and joins the usage executor. Billing usage retained by
    completed workers is then drained synchronously under the existing
    retry/idempotency policy. Control admission is already closed; pending log
    prefixes remain owned by the independent JSONL writer.
    Process diagnostics use ``addon_process_logging`` for one best-effort
    nonblocking stderr write, with no retained queue, retry, or shutdown drain.
    Delivery controls and this hook cannot replay a dropped process event.
    Auth.base forwarding does not need to finish running work during shutdown.
    Its `wait=False` worker shutdown closes admission, wakes or terminates
    affected forwards, cancels pending futures, and best-effort aborts active
    upstream work without joining daemon workers or waiting for slow upstream
    responses. JSONL writer shutdown is also bounded and best-effort; if it times
    out, process shutdown continues with accepted log entries possibly still
    pending.
    Catalog validation and SigV4 hashing close admission and join their bounded
    off-loop work.
    """
    global _ephemeral_transport_admission, _runner_control, _registry_control

    try:
        if _ephemeral_transport_admission is not None:
            ctx.master.addons.remove(_ephemeral_transport_admission)
            _ephemeral_transport_admission = None
        if _registry_control is not None:
            _registry_control.close()
            _registry_control = None
        if _runner_control is not None:
            _runner_control.stop()
            _runner_control = None
    finally:
        _drain_addon_workers()


def _drain_addon_workers() -> None:
    codex_subscription_usage.shutdown()
    platform_http_transport.close_transport()
    managed_upload.close_all()
    try:
        runner_flush_lifecycle.shutdown()
    finally:
        try:
            auth_base_forwarder.shutdown_forward_request_workers(wait=False)
        finally:
            try:
                codex_model_catalog_cache.shutdown()
            finally:
                try:
                    aws_sigv4_hash_executor.shutdown()
                finally:
                    shutdown_log_writer()


# ============================================================================
# TCP Connection Handlers
# ============================================================================


def tcp_start(flow: tcp.TCPFlow) -> None:
    """Apply ``tcp_logging.start()``'s canonical registry-admission contract.

    The delegated contract includes its no-op outcomes and fail-closed flow killing before TCP
    logging metadata is installed.
    """
    entry = upstream_admission.ephemeral_entry_for_client(flow.client_conn)
    admission = upstream_admission.tls_admission_for_client(flow.client_conn)
    if entry is not None or (
        admission is not None and admission.ephemeral_registration is not None
    ):
        if entry is not None:
            ephemeral_registry.registry.deny(entry)
        flow.server_conn.error = "ephemeral egress denied"
        flow.kill()
        return
    tcp_logging.start(flow, registry_path=get_registry_path())


def tcp_message(flow: tcp.TCPFlow) -> None:
    """Preserve byte totals while bounding registered TCP message retention.

    The hook coalesces message events into a deferred drain, which records request and response
    byte totals before clearing retained messages.
    """
    tcp_logging.message(flow)


def tcp_end(flow: tcp.TCPFlow) -> None:
    """Log TCP connection details when it closes."""
    tcp_logging.end(flow)


def tcp_error(flow: tcp.TCPFlow) -> None:
    """Log TCP connection errors."""
    tcp_logging.error(flow)


# mitmproxy addon registration
addons = [
    server_connect,
    server_disconnected,
    server_connect_error,
    tls_clienthello,
    client_disconnected,
    http_connect,
    request,
    responseheaders,
    responseinspection,
    websocket_message,
    websocket_end,
    response,
    error,
    tcp_start,
    tcp_message,
    tcp_end,
    tcp_error,
]
