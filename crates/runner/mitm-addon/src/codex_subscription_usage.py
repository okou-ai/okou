"""Bounded MITM JSON passthrough for Codex subscription-usage reads.

Single host-side observation forwarder shared by both trigger modes:
- **Running sandboxes**: passively observes ``GET https://chatgpt.com/backend-api/wham/usage``
  authorized by ``model-provider:codex-oauth-token`` with unambiguous account-bound
  credentials injected by this proxy, and posts a bounded best-effort webhook to
  ``POST /api/webhooks/subscription-usage`` using the host-only ``firewallToken``.
- **EphemeralTasks**: observes ``GET https://chatgpt.com/backend-api/wham/usage``
  and ``GET https://chatgpt.com/backend-api/wham/rate-limit-reset-credits`` on
  admitted ephemeral flows with host-injected credentials and a task-scoped
  ``observationToken``. Known-length responses within ``MAX_DECODED_BYTES`` are
  buffered until delivery to ``POST /api/webhooks/subscription-usage`` settles;
  chunked/unknown-length responses schedule forwarding at EOF and drain during
  ``ephemeral.unregister``.

MITM performs no provider-specific schema parsing: it decodes up to
``MAX_DECODED_BYTES``, validates a UTF-8 JSON object compacting to at most
``MAX_COMPACT_JSON_BYTES``, and forwards the raw compact JSON string to the API.
Raw response bytes are discarded immediately on overflow, release, or finalization.
"""

from __future__ import annotations

import asyncio
import concurrent.futures
import contextlib
import ipaddress
import json
import re
import threading
import time
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field

from mitmproxy import http

import body_decoding
import content_encoding
import ephemeral_registry
import flow_metadata
import flow_metadata_keys as metadata_keys
import platform_api
import platform_http_transport
import runtime_url_parsing
from logging_utils import log_proxy_entry

MAX_DECODED_BYTES = 64 * 1024
MAX_COMPACT_JSON_BYTES = 16 * 1024

_WEBHOOK_PATH = "/api/webhooks/subscription-usage"
_FORWARD_TIMEOUT_SECONDS = 5.0
_EPHEMERAL_DRAIN_TIMEOUT_SECONDS = 3.5
_MAX_IN_FLIGHT_RUN_FORWARDS = 4
_FLOW_STATE = "_codex_subscription_usage_state"
_EPHEMERAL_FLOW_STATE = "_ephemeral_subscription_usage_state"
_CODEX_FIREWALL_NAME = "model-provider:codex-oauth-token"
_CODEX_PROVIDER_TYPE = "codex-oauth-token"
_REQUIRED_SECRET_ALIASES = frozenset({"CHATGPT_ACCESS_TOKEN", "CHATGPT_ACCOUNT_ID"})
_REQUIRED_EPHEMERAL_INJECTED_HEADERS = frozenset({b"authorization", b"chatgpt-account-id"})
_EXPECTED_HOST = "chatgpt.com"
_EXPECTED_PATH = "/backend-api/wham/usage"
_RESET_CREDITS_PATH = "/backend-api/wham/rate-limit-reset-credits"
_HTTPS_PORT = 443
_HTTP_STATUS_OK = 200
_HTTP_STATUS_UNAUTHORIZED = 401
_IDENTIFIER_RE = re.compile(r"[a-zA-Z0-9_.:/-]{1,192}")

_run_forward_tasks: set[asyncio.Task[None]] = set()
_ephemeral_forwards_lock = threading.Lock()
_ephemeral_forwards: dict[str, set[tuple[asyncio.Task[None], concurrent.futures.Future[None]]]] = {}


@dataclass(slots=True)
class _BodyState:
    stream_started: bool = False
    stream_finished: bool = False
    zstd_buffered: bool = False
    body_invalid: bool = False
    decoder: body_decoding.StreamDecodeSession | None = None
    buf: bytearray = field(default_factory=bytearray)

    def invalidate_body(self) -> None:
        self.body_invalid = True
        self.buf.clear()

    def clear_buffer(self) -> None:
        self.buf.clear()
        self.decoder = None


@dataclass(slots=True)
class _FlowState(_BodyState):
    run_id: str = ""
    account_id: str = ""
    firewall_token: str = field(default="", repr=False)
    auth_injected: bool = False


@dataclass(slots=True)
class _EphemeralFlowState(_BodyState):
    task_id: str = ""
    path: str = ""
    observation_token: str = field(default="", repr=False)
    forward_task: asyncio.Task[None] | None = None
    eof_handled: bool = False


def _valid_identifier(value: object) -> str | None:
    return value if isinstance(value, str) and _IDENTIFIER_RE.fullmatch(value) else None


def _extract_codex_binding(sandbox: dict) -> tuple[str, str, str] | None:
    """Return ``(run_id, account_id, firewall_token)`` for opted-in Codex runs."""
    if sandbox.get("observeSubscriptionUsage") is not True:
        return None
    run_id = _valid_identifier(sandbox.get("runId"))
    if run_id is None:
        return None
    firewall_token = sandbox.get("firewallToken")
    if not isinstance(firewall_token, str) or not firewall_token:
        return None
    identity = sandbox.get("subscriptionUsageIdentity")
    if not isinstance(identity, dict) or identity.get("providerType") != _CODEX_PROVIDER_TYPE:
        return None
    user_id = _valid_identifier(identity.get("userId"))
    org_id = _valid_identifier(identity.get("orgId"))
    account_id = _valid_identifier(identity.get("accountId"))
    if user_id is None or org_id is None or account_id is None:
        return None

    metadata_map = sandbox.get("secretConnectorMetadataMap")
    if not isinstance(metadata_map, dict):
        return None

    codex_entries = {
        alias: entry
        for alias, entry in metadata_map.items()
        if isinstance(alias, str)
        and isinstance(entry, dict)
        and entry.get("sourceType") == "model-provider"
        and entry.get("metadataKey") == _CODEX_PROVIDER_TYPE
    }
    if not _REQUIRED_SECRET_ALIASES.issubset(codex_entries):
        return None
    if any(
        entry.get("sourceId") != account_id or entry.get("sourceUserId") != user_id
        for entry in codex_entries.values()
    ):
        return None

    return run_id, account_id, firewall_token


def _is_expected_request_host(raw_host: str) -> bool:
    normalized = raw_host.strip()
    if not normalized:
        return False
    if normalized.rstrip(".").lower() == _EXPECTED_HOST:
        return True
    candidate = (
        normalized[1:-1] if normalized.startswith("[") and normalized.endswith("]") else normalized
    )
    if "%" in candidate:
        return False
    try:
        ipaddress.ip_address(candidate)
    except ValueError:
        return False
    return True


def _matches_exact_codex_usage_request(flow: http.HTTPFlow) -> bool:
    if (
        flow.request.method.upper() != "GET"
        or flow.request.scheme.lower() != "https"
        or flow.request.port != _HTTPS_PORT
        or flow.request.path != _EXPECTED_PATH
        or bool(flow.request.query)
    ):
        return False
    trusted_host = flow_metadata.trusted_authority_host(flow.metadata)
    if not trusted_host or trusted_host.lower() != _EXPECTED_HOST:
        return False
    if not _is_expected_request_host(flow.request.host or ""):
        return False
    if (flow.request.pretty_host or "").strip().rstrip(".").lower() != _EXPECTED_HOST:
        return False
    original_url = flow_metadata.original_url(flow.metadata)
    if not original_url:
        return False
    try:
        parsed = runtime_url_parsing.split_runtime_url(original_url)
        parsed_port = parsed.port
    except ValueError:
        return False
    return not (
        parsed.scheme.lower() != "https"
        or (parsed.hostname or "").lower() != _EXPECTED_HOST
        or parsed_port not in (None, _HTTPS_PORT)
        or parsed.path != _EXPECTED_PATH
        or parsed.query != ""
        or parsed.fragment != ""
        or parsed.username is not None
        or parsed.password is not None
    )


def _is_blocked_or_errored(flow: http.HTTPFlow) -> bool:
    return (
        bool(flow.metadata.get(metadata_keys.FIREWALL_ERROR))
        or bool(flow.metadata.get(metadata_keys.CONNECTOR_DIAGNOSTIC_SLUG))
        or flow.metadata.get(metadata_keys.FIREWALL_ACTION) in ("DENY", "BLOCK")
    )


def _auth_invariants_hold(flow: http.HTTPFlow, state: _FlowState) -> bool:
    flow_run_id = flow_metadata.run_id(flow.metadata)
    if flow_run_id and flow_run_id != state.run_id:
        return False
    resolved = flow.metadata.get(metadata_keys.AUTH_RESOLVED_SECRETS)
    return (
        _matches_exact_codex_usage_request(flow)
        and flow.metadata.get(metadata_keys.FIREWALL_NAME) == _CODEX_FIREWALL_NAME
        and not _is_blocked_or_errored(flow)
        and flow.metadata.get(metadata_keys.AUTH_URL_REWRITE) is not True
        and isinstance(resolved, (list, tuple, set, frozenset))
        and _REQUIRED_SECRET_ALIASES.issubset(resolved)
    )


def prepare_flow(flow: http.HTTPFlow, firewall_name: str, sandbox_info: dict) -> None:
    """Attach observation tracking when the matched firewall and request are exact."""
    release_flow(flow)
    if firewall_name != _CODEX_FIREWALL_NAME or not _matches_exact_codex_usage_request(flow):
        return
    binding = _extract_codex_binding(sandbox_info)
    if binding is None:
        return
    run_id, account_id, firewall_token = binding
    flow_run_id = flow_metadata.run_id(flow.metadata)
    if flow_run_id and flow_run_id != run_id:
        return
    flow.metadata[_FLOW_STATE] = _FlowState(
        run_id=run_id, account_id=account_id, firewall_token=firewall_token
    )


def confirm_auth_injected(flow: http.HTTPFlow) -> None:
    """Confirm that the proxy actually injected both Codex credential aliases."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState):
        return
    if not _auth_invariants_hold(flow, state):
        release_flow(flow)
        return
    state.auth_injected = True


def _create_body_decoder(state: _BodyState, encoding: str | None) -> bool:
    def feed_decoded(decoded: bytes) -> None:
        if state.body_invalid:
            return
        if len(state.buf) + len(decoded) > MAX_DECODED_BYTES:
            state.invalidate_body()
            return
        state.buf.extend(decoded)

    decoder = body_decoding.create_stream_decode_session(
        encoding,
        feed_decoded,
        should_continue=lambda: not state.body_invalid,
    )
    if decoder is None:
        state.invalidate_body()
        return False
    state.decoder = decoder
    return True


def _finish_decoder(state: _BodyState) -> None:
    if state.decoder is None or state.body_invalid:
        return
    state.decoder.feed(b"")
    if state.decoder.finish_error() is not None:
        state.invalidate_body()


def _decode_buffered_zstd(raw_bytes: bytes, headers: http.Headers) -> bytes | None:
    if len(raw_bytes) > MAX_DECODED_BYTES:
        return None
    decoded, error = body_decoding.decompress_json_usage_body(
        raw_bytes,
        headers,
        max_output=MAX_DECODED_BYTES,
    )
    if error is not None:
        return None
    return decoded


def _make_stream_observer(
    state: _BodyState, response: http.Response
) -> Callable[[bytes], None] | None:
    if response.status_code != _HTTP_STATUS_OK:
        return None
    encoding = content_encoding.read_folded(response.headers)
    if encoding == "zstd":
        state.zstd_buffered = True

        def observe_zstd(chunk: bytes) -> None:
            state.stream_started = True
            if not chunk:
                state.stream_finished = True
                return
            if state.body_invalid:
                return
            if len(state.buf) + len(chunk) > MAX_DECODED_BYTES:
                state.invalidate_body()
                return
            state.buf.extend(chunk)

        return observe_zstd

    if not _create_body_decoder(state, encoding) or state.decoder is None:
        return None

    decoder = state.decoder

    def observe(chunk: bytes) -> None:
        state.stream_started = True
        if not chunk:
            state.stream_finished = True
            _finish_decoder(state)
            return
        if not state.body_invalid:
            decoder.feed(chunk)

    return observe


def _resolve_decoded_body(state: _BodyState, response: http.Response) -> bytes | None:
    decoded_bytes: bytes | None = None
    if not state.stream_started and not state.body_invalid:
        raw_content = response.raw_content
        encoding = content_encoding.read_folded(response.headers)
        if raw_content is None:
            state.invalidate_body()
        elif encoding == "zstd":
            decoded_bytes = _decode_buffered_zstd(raw_content, response.headers)
            if decoded_bytes is None:
                state.invalidate_body()
        elif _create_body_decoder(state, encoding) and state.decoder:
            state.decoder.feed(raw_content)
            _finish_decoder(state)
            decoded_bytes = bytes(state.buf)
    elif state.zstd_buffered and not state.body_invalid:
        decoded_bytes = _decode_buffered_zstd(bytes(state.buf), response.headers)
        if decoded_bytes is None:
            state.invalidate_body()
    elif not state.body_invalid:
        if state.stream_started and not state.stream_finished:
            _finish_decoder(state)
        decoded_bytes = bytes(state.buf)

    if state.body_invalid or decoded_bytes is None:
        return None
    return decoded_bytes


def response_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], None] | None:
    """Return a bounded stream observer for eligible HTTP 200 Codex usage responses."""
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _FlowState) or not state.auth_injected or flow.response is None:
        return None
    if not _auth_invariants_hold(flow, state):
        release_flow(flow)
        return None
    return _make_stream_observer(state, flow.response)


def _reject_constant(_value: str) -> object:
    raise ValueError("non-finite JSON constant")


def _compact_json_object(raw_bytes: bytes) -> str | None:
    try:
        parsed: object = json.loads(
            raw_bytes.decode("utf-8"),
            parse_constant=_reject_constant,
        )
        if not isinstance(parsed, dict):
            return None
        compact = json.dumps(parsed, separators=(",", ":"), allow_nan=False)
    except TypeError, ValueError, OverflowError, UnicodeDecodeError, RecursionError:
        return None
    if len(compact.encode("utf-8")) > MAX_COMPACT_JSON_BYTES:
        return None
    return compact


async def _forward_observation(token: str, body: bytes, *, log_path: str = "") -> None:
    try:
        url = f"{platform_api.get_api_url()}{_WEBHOOK_PATH}"
        request = platform_api.make_api_request(url, body, token)
        async with asyncio.timeout(_FORWARD_TIMEOUT_SECONDS):
            response = await platform_http_transport.send(
                request, body, platform_http_transport.RequestProgress()
            )
        if not response.ok and log_path:
            log_proxy_entry(
                log_path,
                "warn",
                "Subscription usage observation rejected",
                status=response.status,
            )
    except Exception as error:
        if log_path:
            log_proxy_entry(
                log_path,
                "warn",
                "Subscription usage observation unavailable",
                error=type(error).__name__,
            )


def _schedule_run_forward(token: str, body: bytes, *, log_path: str) -> None:
    if len(_run_forward_tasks) >= _MAX_IN_FLIGHT_RUN_FORWARDS:
        return
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        return
    task = loop.create_task(_forward_observation(token, body, log_path=log_path))
    _run_forward_tasks.add(task)
    task.add_done_callback(_run_forward_tasks.discard)


def _complete_done_future(done_future: concurrent.futures.Future[None]) -> None:
    if not done_future.done():
        with contextlib.suppress(concurrent.futures.InvalidStateError):
            done_future.set_result(None)


def _schedule_ephemeral_forward(task_id: str, token: str, body: bytes) -> asyncio.Task[None] | None:
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        return None
    task = loop.create_task(_forward_observation(token, body))
    done_future: concurrent.futures.Future[None] = concurrent.futures.Future()
    entry = (task, done_future)
    with _ephemeral_forwards_lock:
        _ephemeral_forwards.setdefault(task_id, set()).add(entry)

    def _discard(_done_task: asyncio.Task[None]) -> None:
        with _ephemeral_forwards_lock:
            entries = _ephemeral_forwards.get(task_id)
            if entries is not None:
                entries.discard(entry)
                if not entries:
                    _ephemeral_forwards.pop(task_id, None)
        _complete_done_future(done_future)

    task.add_done_callback(_discard)
    return task


async def wait_ephemeral_forwards(task_id: str) -> None:
    """Wait until in-flight webhook forwards for ``task_id`` finish or time out.

    Safe to call from a different thread/event loop than mitmproxy's main loop
    (such as ``runner_control.ControlServer`` handling ``ephemeral.unregister``).
    """
    with contextlib.suppress(TimeoutError):
        async with asyncio.timeout(_EPHEMERAL_DRAIN_TIMEOUT_SECONDS):
            while True:
                with _ephemeral_forwards_lock:
                    pending = [
                        done_future
                        for _, done_future in _ephemeral_forwards.get(task_id, ())
                        if not done_future.done()
                    ]
                if not pending:
                    return
                wrapped = [asyncio.wrap_future(done_future) for done_future in pending]
                await asyncio.wait(wrapped)


def shutdown() -> None:
    """Cancel any pending subscription-usage forwards on addon exit."""
    for task in tuple(_run_forward_tasks):
        task.cancel()
    _run_forward_tasks.clear()
    with _ephemeral_forwards_lock:
        pending = [entry for entries in _ephemeral_forwards.values() for entry in entries]
        _ephemeral_forwards.clear()
    for task, done_future in pending:
        task.cancel()
        _complete_done_future(done_future)


def finalize_response(flow: http.HTTPFlow) -> None:
    """Schedule one best-effort webhook forward for an observed Codex usage response."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if not isinstance(state, _FlowState):
        return

    try:
        if (
            not state.auth_injected
            or flow.response is None
            or not _auth_invariants_hold(flow, state)
        ):
            return

        status_code = flow.response.status_code
        response_body: str | None = None
        if status_code == _HTTP_STATUS_OK:
            decoded_bytes = _resolve_decoded_body(state, flow.response)
            if decoded_bytes is None:
                return
            response_body = _compact_json_object(decoded_bytes)
            if response_body is None:
                return
        elif status_code != _HTTP_STATUS_UNAUTHORIZED:
            return

        payload: dict[str, object] = {
            "accountId": state.account_id,
            "endpoint": "usage",
            "observedAtMs": time.time_ns() // 1_000_000,
            "httpStatus": status_code,
        }
        if response_body is not None:
            payload["responseBody"] = response_body
        encoded = json.dumps(payload, separators=(",", ":"), allow_nan=False).encode("utf-8")
        _schedule_run_forward(
            state.firewall_token,
            encoded,
            log_path=flow_metadata.proxy_log_path(flow.metadata),
        )
    finally:
        state.clear_buffer()


def release_flow(flow: http.HTTPFlow) -> None:
    """Discard in-flight buffers without emitting a false observation."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if isinstance(state, _FlowState):
        state.clear_buffer()


def _matches_exact_ephemeral_codex_request(
    flow: http.HTTPFlow, rule: ephemeral_registry.Rule, path: str
) -> bool:
    if (
        rule.host != _EXPECTED_HOST
        or rule.port != _HTTPS_PORT
        or path not in (_EXPECTED_PATH, _RESET_CREDITS_PATH)
        or flow.request.method.upper() != "GET"
        or flow.request.scheme.lower() != "https"
        or flow.request.port != _HTTPS_PORT
        or flow.request.path != path
        or bool(flow.request.query)
    ):
        return False
    injected_names = {name for name, _ in rule.inject_headers}
    return _REQUIRED_EPHEMERAL_INJECTED_HEADERS.issubset(injected_names)


def _ephemeral_request_invariants_hold(flow: http.HTTPFlow, state: _EphemeralFlowState) -> bool:
    return (
        flow.request.method.upper() == "GET"
        and flow.request.path == state.path
        and not bool(flow.request.query)
    )


def _single_content_length(headers: http.Headers) -> int | None:
    if headers.get_all("transfer-encoding"):
        return None
    values = headers.get_all("content-length")
    if len(values) != 1:
        return None
    raw = values[0].strip()
    if not raw or not raw.isascii() or not raw.isdigit():
        return None
    return int(raw)


def prepare_ephemeral_flow(
    flow: http.HTTPFlow,
    entry: ephemeral_registry.Entry,
    rule: ephemeral_registry.Rule,
    path: str,
) -> None:
    """Attach bounded webhook observation to admitted Codex ephemeral requests."""
    release_ephemeral_flow(flow)
    if not entry.observation_token or not _matches_exact_ephemeral_codex_request(flow, rule, path):
        return
    flow.metadata[_EPHEMERAL_FLOW_STATE] = _EphemeralFlowState(
        task_id=entry.task_id,
        path=path,
        observation_token=entry.observation_token,
    )


def should_buffer_ephemeral_response(flow: http.HTTPFlow) -> bool:
    """Buffer bounded known-length Codex ephemeral responses until webhook delivery completes."""
    state = flow.metadata.get(_EPHEMERAL_FLOW_STATE)
    if not isinstance(state, _EphemeralFlowState) or flow.response is None:
        return False
    if not _ephemeral_request_invariants_hold(flow, state):
        release_ephemeral_flow(flow)
        return False
    status_code = flow.response.status_code
    is_observed_status = status_code == _HTTP_STATUS_OK or (
        state.path == _EXPECTED_PATH and status_code == _HTTP_STATUS_UNAUTHORIZED
    )
    if not is_observed_status:
        return False
    content_length = _single_content_length(flow.response.headers)
    return content_length is not None and content_length <= MAX_DECODED_BYTES


def _encode_ephemeral_payload(state: _EphemeralFlowState, response: http.Response) -> bytes | None:
    status_code = response.status_code
    response_body: str | None = None
    if status_code == _HTTP_STATUS_OK:
        decoded_bytes = _resolve_decoded_body(state, response)
        if decoded_bytes is None:
            return None
        response_body = _compact_json_object(decoded_bytes)
        if response_body is None:
            return None
    elif not (state.path == _EXPECTED_PATH and status_code == _HTTP_STATUS_UNAUTHORIZED):
        return None

    endpoint = "usage" if state.path == _EXPECTED_PATH else "reset_credit_details"
    payload: dict[str, object] = {
        "endpoint": endpoint,
        "observedAtMs": time.time_ns() // 1_000_000,
        "httpStatus": status_code,
    }
    if response_body is not None:
        payload["responseBody"] = response_body
    return json.dumps(payload, separators=(",", ":"), allow_nan=False).encode("utf-8")


def ephemeral_response_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], None] | None:
    """Return a bounded stream observer for admitted Codex ephemeral responses."""
    state = flow.metadata.get(_EPHEMERAL_FLOW_STATE)
    if not isinstance(state, _EphemeralFlowState) or flow.response is None:
        return None
    if not _ephemeral_request_invariants_hold(flow, state):
        release_ephemeral_flow(flow)
        return None
    response = flow.response
    if state.path == _EXPECTED_PATH and response.status_code == _HTTP_STATUS_UNAUTHORIZED:
        encoded = _encode_ephemeral_payload(state, response)
        if encoded is not None:
            state.forward_task = _schedule_ephemeral_forward(
                state.task_id, state.observation_token, encoded
            )
        return None
    content_length = _single_content_length(response.headers)
    if content_length is not None and content_length > MAX_DECODED_BYTES:
        state.invalidate_body()
        return None
    base_observer = _make_stream_observer(state, response)
    if base_observer is None:
        return None

    def observe_and_forward_at_eof(chunk: bytes) -> None:
        base_observer(chunk)
        if not chunk and not state.eof_handled:
            state.eof_handled = True
            try:
                encoded = _encode_ephemeral_payload(state, response)
                if encoded is not None:
                    state.forward_task = _schedule_ephemeral_forward(
                        state.task_id, state.observation_token, encoded
                    )
            finally:
                state.clear_buffer()

    return observe_and_forward_at_eof


def finalize_ephemeral_response(flow: http.HTTPFlow) -> Awaitable[None] | None:
    """Return an awaitable webhook forward for a completed Codex ephemeral response."""
    state = flow.metadata.pop(_EPHEMERAL_FLOW_STATE, None)
    if not isinstance(state, _EphemeralFlowState):
        return None
    try:
        if state.forward_task is not None:
            return state.forward_task
        if state.eof_handled:
            return None
        if flow.response is None or not _ephemeral_request_invariants_hold(flow, state):
            return None
        encoded = _encode_ephemeral_payload(state, flow.response)
        if encoded is None:
            return None
        task = _schedule_ephemeral_forward(state.task_id, state.observation_token, encoded)
        return task if task is not None else _forward_observation(state.observation_token, encoded)
    finally:
        state.clear_buffer()


def release_ephemeral_flow(flow: http.HTTPFlow) -> None:
    """Discard ephemeral observation buffers without forwarding a partial body."""
    state = flow.metadata.pop(_EPHEMERAL_FLOW_STATE, None)
    if isinstance(state, _EphemeralFlowState):
        state.clear_buffer()
