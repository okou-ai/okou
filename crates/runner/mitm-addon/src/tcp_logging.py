"""Byte accounting and optional logging for registered TCP flows."""

import time

from mitmproxy import tcp

import connection_endpoints
import deferred_callbacks
import flow_metadata
import flow_metadata_keys as metadata_keys
import logging_utils
import registry
import run_usage

# TCP message-drain state.
# Creator: message() and _drain_tcp_messages().
# Consumer: byte_totals().
# Release: scheduled marker is popped by _drain_tcp_messages(); counters are flow-local.
_TCP_MESSAGE_DRAIN_SCHEDULED = "_tcp_message_drain_scheduled"
_TCP_REQUEST_SIZE = "_tcp_request_size"
_TCP_RESPONSE_SIZE = "_tcp_response_size"


def start(flow: tcp.TCPFlow, *, registry_path: str) -> None:
    """Apply registry admission and install TCP logging metadata for a valid sandbox.

    Outcomes:
    - A missing client peer address is a no-op.
    - An unregistered client is a no-op.
    - An unavailable registry calls ``flow.kill()`` without installing TCP logging metadata.
    - An invalid sandbox entry calls ``flow.kill()`` without installing TCP logging metadata.
    - A valid registered sandbox installs the run ID, network and proxy log paths, and
      ``TCP_START_MONOTONIC``.
    """
    client_peername = connection_endpoints.client_peername(flow.client_conn)
    client_ip = client_peername[0] if client_peername is not None else None
    if not client_ip:
        return

    registry_state = registry.load_registry_state(registry_path)
    if isinstance(registry_state, registry.RegistryUnavailable):
        flow.kill()
        return

    sandbox_info = registry_state.sandboxes.get(client_ip)
    if sandbox_info is None:
        if client_ip in registry_state.invalid_sandboxes:
            flow.kill()
        return

    run_id = sandbox_info.get("runId", "")
    flow_metadata.set_sandbox_log_context(flow.metadata, sandbox_info, run_id=run_id)
    flow.metadata[metadata_keys.TCP_START_MONOTONIC] = time.monotonic()


def message(flow: tcp.TCPFlow) -> None:
    """Preserve byte totals while bounding registered TCP message retention.

    The hook coalesces message events into a deferred drain, which records request and response
    byte totals before clearing retained messages.
    """
    if not flow_metadata.run_id(flow.metadata) or flow.metadata.get(_TCP_MESSAGE_DRAIN_SCHEDULED):
        return
    flow.metadata[_TCP_MESSAGE_DRAIN_SCHEDULED] = True
    deferred_callbacks.call_soon(_drain_tcp_messages, flow)


def end(flow: tcp.TCPFlow) -> None:
    """Settle a closed TCP connection."""
    _finish(flow)


def error(flow: tcp.TCPFlow) -> None:
    """Settle a failed TCP connection."""
    _finish(flow)


def _tcp_counter_value(flow: tcp.TCPFlow, key: str) -> int:
    value = flow.metadata.get(key)
    if type(value) is not int:
        return 0
    return max(0, min(value, logging_utils.NETWORK_LOG_MAX_SAFE_SIZE))


def byte_totals(flow: tcp.TCPFlow) -> tuple[int, int]:
    """Return the client and server bytes drained so far."""
    return _tcp_counter_value(flow, _TCP_REQUEST_SIZE), _tcp_counter_value(flow, _TCP_RESPONSE_SIZE)


def _drain_tcp_messages(flow: tcp.TCPFlow) -> None:
    flow.metadata.pop(_TCP_MESSAGE_DRAIN_SCHEDULED, None)
    if not flow.messages:
        return

    request_size, response_size = byte_totals(flow)
    for message in flow.messages:
        if message.from_client:
            request_size = min(
                logging_utils.NETWORK_LOG_MAX_SAFE_SIZE,
                request_size + len(message.content),
            )
        else:
            response_size = min(
                logging_utils.NETWORK_LOG_MAX_SAFE_SIZE,
                response_size + len(message.content),
            )
    flow.metadata[_TCP_REQUEST_SIZE] = request_size
    flow.metadata[_TCP_RESPONSE_SIZE] = response_size
    flow.messages.clear()


def _finish(flow: tcp.TCPFlow) -> None:
    run_id = flow_metadata.run_id(flow.metadata)
    if not run_id:
        return
    # End and error can precede the scheduled callback.
    _drain_tcp_messages(flow)
    start_time = flow.metadata.get(metadata_keys.TCP_START_MONOTONIC)
    latency_ms = logging_utils.elapsed_ms(start_time)
    request_size, response_size = byte_totals(flow)
    run_usage.observe_traffic(flow.metadata, request_size, response_size, latency_ms)

    network_log_path = flow_metadata.network_log_path(flow.metadata)
    if not network_log_path:
        return

    server_addr = flow.server_conn.address if flow.server_conn else None
    host = server_addr[0] if server_addr else "unknown"
    port = server_addr[1] if server_addr else 0

    # [NETWORK_LOG_FIELDS] — TCP fields.
    log_entry = {
        "type": "tcp",
        "host": host,
        "port": port,
        "latency_ms": latency_ms,
        "request_size": request_size,
        "response_size": response_size,
    }

    if flow.error:
        log_entry["error"] = flow.error.msg

    logging_utils.log_network_entry(network_log_path, log_entry)
