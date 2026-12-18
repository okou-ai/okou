"""Native mitmproxy 12.3.1 HTTP/2 recovery tests after transient upstream connect/TLS failures."""

from collections import deque
from contextlib import suppress
from dataclasses import dataclass, field
from pathlib import Path
from types import SimpleNamespace
from typing import Literal
from unittest.mock import AsyncMock, patch

from h2.config import H2Configuration
from h2.connection import H2Connection
from h2.events import (
    DataReceived,
    RequestReceived,
    ResponseReceived,
    StreamEnded,
)
from mitmproxy import connection
from mitmproxy.addons.proxyserver import Proxyserver
from mitmproxy.addons.tlsconfig import TlsConfig
from mitmproxy.proxy import commands, events
from mitmproxy.proxy.layers.http import HttpLayer, HTTPMode
from mitmproxy.proxy.layers.http._hooks import (
    HttpErrorHook,
    HttpRequestHeadersHook,
    HttpRequestHook,
    HttpResponseHeadersHook,
    HttpResponseHook,
)
from mitmproxy.proxy.layers.tls import (
    TlsEstablishedServerHook,
    TlsFailedServerHook,
    TlsStartServerHook,
)
from mitmproxy.test import taddons
from OpenSSL import SSL

import auth
import mitm_addon
import mitmproxy_compat
from tests.firewall_auth_helpers import firewall_auth_response
from tests.mitmproxy_http_framing_helpers import start_http_layer
from tests.request_handler_helpers import _sandbox_without_firewalls, _write_registry
from tests.test_mitmproxy_auth_wait_disconnect import _HOST, _TOKEN, _write_recovery_registry
from tests.test_mitmproxy_auth_wait_tls import (
    _setup_disconnected_transparent_layer,
    _tls_material,
)

type AttemptMode = Literal["tcp_error", "tls_error", "valid"]


@dataclass
class _ScriptedSession:
    server: connection.Server
    mode: AttemptMode
    tls_peer: SSL.Connection | None = None
    h2_peer: H2Connection | None = None
    received_sni: bytes | None = None
    tls_established: bool = False
    tls_failed: bool = False
    received_headers: list[dict[bytes, bytes]] = field(default_factory=list)


def _client_h2_statuses(client_h2: H2Connection, history: list[commands.Command]) -> dict[int, str]:
    statuses: dict[int, str] = {}
    for cmd in history:
        if isinstance(cmd, commands.SendData) and isinstance(cmd.connection, connection.Client):
            for ev in client_h2.receive_data(cmd.data):
                if isinstance(ev, ResponseReceived):
                    hdrs = dict(ev.headers)
                    statuses[ev.stream_id] = hdrs[b":status"].decode("ascii")
    return statuses


async def _drive_scripted_h2_layer(
    addon_context: taddons.context,
    *,
    client: connection.Client,
    http_layer: HttpLayer,
    tls_config: TlsConfig,
    valid_ctx: SSL.Context,
    bad_ctx: SSL.Context,
    attempt_modes: deque[AttemptMode],
    initial_events: list[events.Event],
    sessions: dict[connection.Server, _ScriptedSession],
    defer_close_servers: list[connection.Server] | None = None,
) -> list[commands.Command]:
    pending: deque[events.Event | commands.Command] = deque()
    for ev in initial_events:
        pending.extend(http_layer.handle_event(ev))

    history: list[commands.Command] = []
    steps = 0
    while pending:
        steps += 1
        assert steps < 500, "transparent HttpLayer did not settle"
        item = pending.popleft()
        if isinstance(item, events.Event):
            pending.extend(http_layer.handle_event(item))
            continue

        command = item
        history.append(command)
        if isinstance(command, commands.OpenConnection):
            server = command.connection
            assert isinstance(server, connection.Server)
            mode = attempt_modes.popleft()
            mitm_addon.server_connect(SimpleNamespace(client=client, server=server))
            server.timestamp_start = 10.0 + len(sessions)
            if mode == "tcp_error":
                server.error = "Connection timed out"
                sessions[server] = _ScriptedSession(server=server, mode=mode)
                pending.extend(
                    http_layer.handle_event(
                        events.OpenConnectionCompleted(command, "Connection timed out")
                    )
                )
                continue

            server.timestamp_tcp_setup = 10.1 + len(sessions)
            server.state = connection.ConnectionState.OPEN
            server.peername = (f"104.21.16.{20 + len(sessions)}", 443)
            peer = SSL.Connection(valid_ctx if mode == "valid" else bad_ctx)
            peer.set_accept_state()
            h2_peer = H2Connection(config=H2Configuration(client_side=False))
            h2_peer.initiate_connection()
            sessions[server] = _ScriptedSession(
                server=server,
                mode=mode,
                tls_peer=peer,
                h2_peer=h2_peer,
            )
            pending.extend(http_layer.handle_event(events.OpenConnectionCompleted(command, None)))
        elif isinstance(command, commands.CloseConnection) and isinstance(
            command.connection, connection.Server
        ):
            if defer_close_servers is not None:
                defer_close_servers.append(command.connection)
            else:
                command.connection.state = connection.ConnectionState.CLOSED
                command.connection.timestamp_end = 20.0 + len(sessions)
                mitm_addon.server_disconnected(SimpleNamespace(server=command.connection))
                pending.append(events.ConnectionClosed(command.connection))
        elif isinstance(command, commands.StartHook):
            if isinstance(command, TlsStartServerHook):
                await addon_context.master.addons.invoke_addon(tls_config, command)
            elif isinstance(command, TlsEstablishedServerHook):
                assert isinstance(command.data.conn, connection.Server)
                session = sessions[command.data.conn]
                session.tls_established = True
                assert session.tls_peer is not None
                session.received_sni = session.tls_peer.get_servername()
            elif isinstance(command, TlsFailedServerHook):
                assert isinstance(command.data.conn, connection.Server)
                session = sessions[command.data.conn]
                session.tls_failed = True
                assert session.tls_peer is not None
                session.received_sni = session.tls_peer.get_servername()
            elif isinstance(
                command,
                (
                    HttpRequestHeadersHook,
                    HttpRequestHook,
                    HttpResponseHeadersHook,
                    HttpResponseHook,
                    HttpErrorHook,
                ),
            ):
                await addon_context.master.addons.invoke_addon(mitm_addon, command)
            pending.extend(http_layer.handle_event(events.HookCompleted(command, None)))
        elif isinstance(command, commands.SendData) and isinstance(
            command.connection, connection.Server
        ):
            session = sessions.get(command.connection)
            if session is None or session.tls_peer is None:
                continue
            session.tls_peer.bio_write(command.data)
            new_plaintext = bytearray()
            try:
                session.tls_peer.do_handshake()
                while True:
                    new_plaintext.extend(session.tls_peer.recv(65536))
            except SSL.WantReadError:
                pass
            except SSL.Error:
                assert session.mode != "valid"
            if session.received_sni is None:
                session.received_sni = session.tls_peer.get_servername()
            if new_plaintext and session.h2_peer is not None:
                for h2_ev in session.h2_peer.receive_data(bytes(new_plaintext)):
                    if isinstance(h2_ev, RequestReceived):
                        session.received_headers.append(dict(h2_ev.headers))
                    elif isinstance(h2_ev, DataReceived):
                        pass
                    elif isinstance(h2_ev, StreamEnded):
                        session.h2_peer.send_headers(
                            h2_ev.stream_id,
                            [(b":status", b"200")],
                            end_stream=False,
                        )
                        session.h2_peer.send_data(
                            h2_ev.stream_id,
                            b'{"ok":true}',
                            end_stream=True,
                        )
                reply = session.h2_peer.data_to_send()
                if reply:
                    session.tls_peer.sendall(reply)
            try:
                wire = session.tls_peer.bio_read(65536)
            except SSL.WantReadError:
                continue
            pending.extend(http_layer.handle_event(events.DataReceived(session.server, wire)))

    return history


def _send_h2_post(
    client_h2: H2Connection,
    *,
    stream_id: int,
    authority: str,
    path: str,
    body: bytes = b'{"ok":true}',
    extra_headers: list[tuple[bytes, bytes]] | None = None,
) -> bytes:
    headers: list[tuple[bytes, bytes]] = [
        (b":method", b"POST"),
        (b":scheme", b"https"),
        (b":authority", authority.encode("ascii")),
        (b":path", path.encode("ascii")),
        (b"content-type", b"application/json"),
        (b"content-length", str(len(body)).encode("ascii")),
    ]
    if extra_headers:
        headers.extend(extra_headers)
    client_h2.send_headers(stream_id, headers, end_stream=False)
    client_h2.send_data(stream_id, body, end_stream=True)
    return client_h2.data_to_send()


def _make_tls_pair(tmp_path: Path, hostname: str) -> tuple[Path, SSL.Context, SSL.Context]:
    valid_dir = tmp_path / "valid"
    bad_dir = tmp_path / "bad"
    valid_dir.mkdir()
    bad_dir.mkdir()
    trusted_ca, valid_ctx = _tls_material(valid_dir, "valid", hostname=hostname)
    valid_ctx.set_alpn_select_callback(lambda _ssl, _offers: b"h2")
    _, bad_ctx = _tls_material(bad_dir, "untrusted", hostname=hostname)
    bad_ctx.set_alpn_select_callback(lambda _ssl, _offers: b"h2")
    return trusted_ca, valid_ctx, bad_ctx


async def test_h2_api_allow_recovers_after_transient_tls_failure_with_concurrent_waiters(
    tmp_path: Path,
) -> None:
    """Concurrent H2 api_allow streams share one failed TLS attempt, then retries recover."""
    api_host = "api.okou.ai"
    trusted_ca, valid_ctx, bad_ctx = _make_tls_pair(tmp_path, api_host)
    registry_path = _write_registry(tmp_path, sandbox_info=_sandbox_without_firewalls(tmp_path))

    tls_config = TlsConfig()
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as tctx,
    ):
        tctx.options.update(
            confdir=str(tmp_path / "conf"),
            okou_proxy_registry_path=str(registry_path),
            okou_api_url=f"https://{api_host}",
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
            ssl_insecure=False,
        )
        client, http_layer, _initial_server = _setup_disconnected_transparent_layer(
            tctx,
            alpn=b"h2",
            hostname=api_host,
            edge_ip="104.21.16.1",
        )
        client_h2 = H2Connection(config=H2Configuration(client_side=True))
        client_h2.initiate_connection()
        client_h2.send_headers(
            1,
            [
                (b":method", b"POST"),
                (b":scheme", b"https"),
                (b":authority", api_host.encode("ascii")),
                (b":path", b"/api/webhooks/run/heartbeat"),
                (b"content-type", b"application/json"),
                (b"content-length", b"13"),
            ],
            end_stream=False,
        )
        client_h2.send_data(1, b'{"runId":"1"}', end_stream=True)
        client_h2.send_headers(
            3,
            [
                (b":method", b"POST"),
                (b":scheme", b"https"),
                (b":authority", api_host.encode("ascii")),
                (b":path", b"/api/webhooks/run/telemetry"),
                (b"content-type", b"application/json"),
                (b"content-length", b"13"),
            ],
            end_stream=False,
        )
        client_h2.send_data(3, b'{"runId":"1"}', end_stream=True)

        sessions: dict[connection.Server, _ScriptedSession] = {}
        attempt_modes: deque[AttemptMode] = deque(["tls_error", "valid"])
        deferred_closes: list[connection.Server] = []

        first_history = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.DataReceived(client, client_h2.data_to_send())],
            sessions=sessions,
            defer_close_servers=deferred_closes,
        )

        # Both concurrent streams coalesced onto one failing Server and got 502.
        assert len(sessions) == 1
        failed_session = next(iter(sessions.values()))
        assert failed_session.tls_failed is True
        assert _client_h2_statuses(client_h2, first_history) == {1: "502", 3: "502"}
        # Failed Server is evicted from active connections and tracked in retired set until close.
        assert failed_session.server not in http_layer.connections
        retired = getattr(http_layer, mitmproxy_compat._RETIRED_ERRORED_SERVERS)
        assert failed_session.server in retired
        assert deferred_closes == [failed_session.server]

        # Even before late ConnectionClosed(failed_server) arrives, retry on stream 5 opens
        # a brand-new Server and succeeds on the exact same open H2 client connection.
        retry_wire = _send_h2_post(
            client_h2,
            stream_id=5,
            authority=api_host,
            path="/api/webhooks/run/heartbeat",
        )
        second_history = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.DataReceived(client, retry_wire)],
            sessions=sessions,
            defer_close_servers=deferred_closes,
        )
        assert _client_h2_statuses(client_h2, second_history) == {5: "200"}
        assert len(sessions) == 2
        healthy_session = next(s for s in sessions.values() if s.mode == "valid")
        assert healthy_session.tls_established is True
        assert healthy_session.received_sni == api_host.encode("ascii")
        assert healthy_session.server in http_layer.connections

        # Late ConnectionClosed for the retired errored Server must not raise KeyError
        # and must clean up the retired set without disturbing healthy_session.
        failed_session.server.state = connection.ConnectionState.CLOSED
        failed_session.server.timestamp_end = 30.0
        mitm_addon.server_disconnected(SimpleNamespace(server=failed_session.server))
        assert list(http_layer.handle_event(events.ConnectionClosed(failed_session.server))) == []
        assert retired == set()
        assert healthy_session.server in http_layer.connections


async def test_h2_connector_auth_recovers_after_transient_tcp_connect_failure(
    tmp_path: Path,
) -> None:
    """connector_auth over HTTP/2 recovers after a transient TCP connect error."""
    trusted_ca, valid_ctx, bad_ctx = _make_tls_pair(tmp_path, _HOST)
    registry_path = _write_recovery_registry(tmp_path)

    tls_config = TlsConfig()
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as tctx,
        patch.object(
            auth,
            "get_firewall_headers",
            new=AsyncMock(return_value=firewall_auth_response(headers={"Authorization": _TOKEN})),
        ),
    ):
        tctx.options.update(
            confdir=str(tmp_path / "conf"),
            okou_proxy_registry_path=str(registry_path),
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
            ssl_insecure=False,
        )

        client, http_layer, _initial_server = _setup_disconnected_transparent_layer(
            tctx,
            alpn=b"h2",
            hostname=_HOST,
            edge_ip="104.21.16.1",
        )
        client_h2 = H2Connection(config=H2Configuration(client_side=True))
        client_h2.initiate_connection()

        sessions: dict[connection.Server, _ScriptedSession] = {}
        attempt_modes: deque[AttemptMode] = deque(["tcp_error", "valid"])

        wire_1 = _send_h2_post(
            client_h2,
            stream_id=1,
            authority=_HOST,
            path="/repos/okou-ai/okou",
        )
        history_1 = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.DataReceived(client, wire_1)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_1) == {1: "502"}
        failed_server = next(iter(sessions.keys()))
        assert failed_server not in http_layer.connections
        # Already CLOSED on TCP error, so not retained in _retired_errored either.
        assert not getattr(http_layer, mitmproxy_compat._RETIRED_ERRORED_SERVERS, None)

        wire_3 = _send_h2_post(
            client_h2,
            stream_id=3,
            authority=_HOST,
            path="/repos/okou-ai/okou",
        )
        history_3 = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.DataReceived(client, wire_3)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_3) == {3: "200"}
        healthy_session = next(s for s in sessions.values() if s.mode == "valid")
        assert healthy_session.received_sni == _HOST.encode("ascii")
        assert healthy_session.received_headers[0][b"authorization"] == _TOKEN.encode()


async def test_h2_ordinary_https_recovers_from_eager_error_and_repeated_failures_stay_bounded(
    tmp_path: Path,
) -> None:
    """Ordinary HTTPS H2 reports eager initial error once, retries with SNI, and bounds state."""
    target_host = "api.anthropic.com"
    edge_ip = "104.21.16.55"
    trusted_ca, valid_ctx, bad_ctx = _make_tls_pair(tmp_path, target_host)
    registry_path = _write_registry(tmp_path, sandbox_info=_sandbox_without_firewalls(tmp_path))

    tls_config = TlsConfig()
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as tctx,
    ):
        tctx.options.update(
            confdir=str(tmp_path / "conf"),
            okou_proxy_registry_path=str(registry_path),
            okou_api_url="https://api.okou.ai",
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
            ssl_insecure=False,
        )
        # Transparent H2 layer whose initial eager context.server failed before stream 1.
        client, http_layer = start_http_layer(
            tctx,
            alpn=b"h2",
            host=target_host,
            server_host=edge_ip,
            mode=HTTPMode.transparent,
        )
        client.alpn_offers = (b"h2",)
        initial_server = http_layer.context.server
        initial_server.address = (edge_ip, 443)
        initial_server.tls = True
        initial_server.state = connection.ConnectionState.CLOSED
        initial_server.error = "synthetic eager connect failure"
        assert initial_server not in http_layer.connections

        client_h2 = H2Connection(config=H2Configuration(client_side=True))
        client_h2.initiate_connection()

        sessions: dict[connection.Server, _ScriptedSession] = {}
        attempt_modes: deque[AttemptMode] = deque(
            ["valid", "tcp_error", "tcp_error", "tcp_error", "valid"]
        )

        # Stream 1 reports the eager initial error once without mutating initial_server.error.
        wire_1 = _send_h2_post(client_h2, stream_id=1, authority=target_host, path="/v1/messages")
        history_1 = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.DataReceived(client, wire_1)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_1) == {1: "502"}
        assert initial_server.error == "synthetic eager connect failure"
        assert len(sessions) == 0

        # Stream 3 retries on the same H2 connection, dials a fresh Server with preserved
        # transparent SNI ("api.anthropic.com"), and succeeds.
        wire_3 = _send_h2_post(client_h2, stream_id=3, authority=target_host, path="/v1/messages")
        history_3 = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.DataReceived(client, wire_3)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_3) == {3: "200"}
        assert initial_server.error == "synthetic eager connect failure"
        first_valid = next(iter(sessions.values()))
        assert first_valid.received_sni == target_host.encode("ascii")

        # Close that healthy server cleanly, then fail 3 consecutive reconnects.
        first_valid.server.state = connection.ConnectionState.CLOSED
        first_valid.server.timestamp_end = 40.0
        mitm_addon.server_disconnected(SimpleNamespace(server=first_valid.server))
        list(http_layer.handle_event(events.ConnectionClosed(first_valid.server)))

        for sid in (5, 7, 9):
            wire = _send_h2_post(
                client_h2, stream_id=sid, authority=target_host, path="/v1/messages"
            )
            hist = await _drive_scripted_h2_layer(
                tctx,
                client=client,
                http_layer=http_layer,
                tls_config=tls_config,
                valid_ctx=valid_ctx,
                bad_ctx=bad_ctx,
                attempt_modes=attempt_modes,
                initial_events=[events.DataReceived(client, wire)],
                sessions=sessions,
            )
            assert _client_h2_statuses(client_h2, hist) == {sid: "502"}

        # Failed reconnect attempts must not accumulate in http_layer.connections or retired set.
        failed_servers = [s.server for s in sessions.values() if s.mode == "tcp_error"]
        assert len(failed_servers) == 3
        for failed_srv in failed_servers:
            assert failed_srv not in http_layer.connections
        assert not getattr(http_layer, mitmproxy_compat._RETIRED_ERRORED_SERVERS, None)

        # Stream 11 succeeds once upstream recovers.
        wire_11 = _send_h2_post(client_h2, stream_id=11, authority=target_host, path="/v1/messages")
        history_11 = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.DataReceived(client, wire_11)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_11) == {11: "200"}


async def test_h2_concurrent_retry_during_paused_error_hook_evicts_failed_server_early(
    tmp_path: Path,
) -> None:
    """A stream arriving while HttpErrorHook is paused must not hit stale connection.error."""
    api_host = "api.okou.ai"
    trusted_ca, valid_ctx, bad_ctx = _make_tls_pair(tmp_path, api_host)
    registry_path = _write_registry(tmp_path, sandbox_info=_sandbox_without_firewalls(tmp_path))

    tls_config = TlsConfig()
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as tctx,
    ):
        tctx.options.update(
            confdir=str(tmp_path / "conf"),
            okou_proxy_registry_path=str(registry_path),
            okou_api_url=f"https://{api_host}",
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
            ssl_insecure=False,
        )
        client, http_layer, _initial_server = _setup_disconnected_transparent_layer(
            tctx,
            alpn=b"h2",
            hostname=api_host,
            edge_ip="104.21.16.1",
        )
        client_h2 = H2Connection(config=H2Configuration(client_side=True))
        client_h2.initiate_connection()
        wire_1 = _send_h2_post(
            client_h2,
            stream_id=1,
            authority=api_host,
            path="/api/webhooks/run/heartbeat",
        )

        # Drive stream 1 up to the point where upstream TCP connect fails and
        # HttpLayer suspends at HttpErrorHook(flow_1) without completing the hook yet.
        pending: deque[commands.Command] = deque(
            http_layer.handle_event(events.DataReceived(client, wire_1))
        )
        paused_error_hook: HttpErrorHook | None = None
        failed_server: connection.Server | None = None
        steps = 0
        while pending:
            steps += 1
            assert steps < 200
            cmd = pending.popleft()
            if isinstance(cmd, commands.OpenConnection):
                assert isinstance(cmd.connection, connection.Server)
                failed_server = cmd.connection
                mitm_addon.server_connect(SimpleNamespace(client=client, server=failed_server))
                failed_server.error = "Connection refused"
                pending.extend(
                    http_layer.handle_event(
                        events.OpenConnectionCompleted(cmd, "Connection refused")
                    )
                )
            elif isinstance(cmd, HttpErrorHook):
                paused_error_hook = cmd
                break
            elif isinstance(cmd, commands.StartHook):
                if isinstance(
                    cmd,
                    (
                        HttpRequestHeadersHook,
                        HttpRequestHook,
                        HttpResponseHeadersHook,
                        HttpResponseHook,
                    ),
                ):
                    await tctx.master.addons.invoke_addon(mitm_addon, cmd)
                pending.extend(http_layer.handle_event(events.HookCompleted(cmd, None)))

        assert paused_error_hook is not None
        assert failed_server is not None
        # Even while HttpErrorHook is still paused mid-register_connection,
        # failed_server must already be evicted from http_layer.connections.
        assert failed_server not in http_layer.connections

        # Deliver stream 3 BEFORE completing paused_error_hook; it must open a
        # brand-new Server and succeed 200 OK instead of short-circuiting on error.
        wire_3 = _send_h2_post(
            client_h2,
            stream_id=3,
            authority=api_host,
            path="/api/webhooks/run/heartbeat",
        )
        sessions: dict[connection.Server, _ScriptedSession] = {}
        attempt_modes: deque[AttemptMode] = deque(["valid"])
        history_3 = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.DataReceived(client, wire_3)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_3) == {3: "200"}
        assert len(sessions) == 1

        # Now resume the paused HttpErrorHook for stream 1 and drain cleanly.
        await tctx.master.addons.invoke_addon(mitm_addon, paused_error_hook)
        history_1_tail = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=attempt_modes,
            initial_events=[events.HookCompleted(paused_error_hook, None)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_1_tail) == {1: "502"}


async def test_h2_tls_failure_with_sync_close_before_register_and_next_tick_connection_closed(
    tmp_path: Path,
) -> None:
    """Real ConnectionHandler sets state=CLOSED on CloseConnection before RegisterHttpConnection."""
    api_host = "api.okou.ai"
    trusted_ca, valid_ctx, bad_ctx = _make_tls_pair(tmp_path, api_host)
    registry_path = _write_registry(tmp_path, sandbox_info=_sandbox_without_firewalls(tmp_path))

    tls_config = TlsConfig()
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as tctx,
    ):
        tctx.options.update(
            confdir=str(tmp_path / "conf"),
            okou_proxy_registry_path=str(registry_path),
            okou_api_url=f"https://{api_host}",
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
            ssl_insecure=False,
        )
        client, http_layer, _initial_server = _setup_disconnected_transparent_layer(
            tctx,
            alpn=b"h2",
            hostname=api_host,
            edge_ip="104.21.16.1",
        )
        client_h2 = H2Connection(config=H2Configuration(client_side=True))
        client_h2.initiate_connection()
        wire_1 = _send_h2_post(
            client_h2,
            stream_id=1,
            authority=api_host,
            path="/api/webhooks/run/heartbeat",
        )

        # Drive events lazily exactly like ConnectionHandler.server_event(): each yielded
        # CloseConnection(server) mutates server.state = CLOSED synchronously mid-generator
        # before TunnelLayer._handshake_finished yields RegisterHttpConnection(server, err),
        # while handle_connection() delivers ConnectionClosed(server) on a later tick.
        event_queue: deque[events.Event] = deque([events.DataReceived(client, wire_1)])
        deferred_closes: list[connection.Server] = []
        sessions: dict[connection.Server, _ScriptedSession] = {}
        history_1: list[commands.Command] = []
        steps = 0
        while event_queue:
            steps += 1
            assert steps < 200
            ev = event_queue.popleft()
            for cmd in http_layer.handle_event(ev):
                history_1.append(cmd)
                if isinstance(cmd, commands.OpenConnection):
                    server = cmd.connection
                    assert isinstance(server, connection.Server)
                    mitm_addon.server_connect(SimpleNamespace(client=client, server=server))
                    server.timestamp_start = 10.0
                    server.timestamp_tcp_setup = 10.1
                    server.state = connection.ConnectionState.OPEN
                    server.peername = ("104.21.16.20", 443)
                    peer = SSL.Connection(bad_ctx)
                    peer.set_accept_state()
                    sessions[server] = _ScriptedSession(
                        server=server,
                        mode="tls_error",
                        tls_peer=peer,
                    )
                    event_queue.append(events.OpenConnectionCompleted(cmd, None))
                elif isinstance(cmd, commands.CloseConnection) and isinstance(
                    cmd.connection, connection.Server
                ):
                    # Synchronous mutation inside ConnectionHandler.close_connection()
                    # BEFORE the generator advances to RegisterHttpConnection(err)!
                    cmd.connection.state = connection.ConnectionState.CLOSED
                    deferred_closes.append(cmd.connection)
                elif isinstance(cmd, commands.StartHook):
                    if isinstance(cmd, TlsStartServerHook):
                        await tctx.master.addons.invoke_addon(tls_config, cmd)
                    elif isinstance(
                        cmd,
                        (
                            HttpRequestHeadersHook,
                            HttpRequestHook,
                            HttpResponseHeadersHook,
                            HttpResponseHook,
                            HttpErrorHook,
                        ),
                    ):
                        await tctx.master.addons.invoke_addon(mitm_addon, cmd)
                    event_queue.append(events.HookCompleted(cmd, None))
                elif isinstance(cmd, commands.SendData) and isinstance(
                    cmd.connection, connection.Server
                ):
                    session = sessions[cmd.connection]
                    assert session.tls_peer is not None
                    session.tls_peer.bio_write(cmd.data)
                    with suppress(SSL.WantReadError, SSL.Error):
                        session.tls_peer.do_handshake()
                    try:
                        wire = session.tls_peer.bio_read(65536)
                    except SSL.WantReadError:
                        continue
                    event_queue.append(events.DataReceived(session.server, wire))

        assert _client_h2_statuses(client_h2, history_1) == {1: "502"}
        assert len(sessions) == 1
        failed_server = next(iter(sessions.keys()))
        assert failed_server.state == connection.ConnectionState.CLOSED
        assert deferred_closes == [failed_server]
        assert failed_server not in http_layer.connections
        retired = getattr(http_layer, mitmproxy_compat._RETIRED_ERRORED_SERVERS)
        assert failed_server in retired

        # A non-empty trailing DataReceived (e.g., TLS alert bytes) while state==CLOSED
        # must drain silently without invoking the terminated layer or prematurely popping
        # retired, and next-tick ConnectionClosed must settle cleanly and drain retired.
        trailing_alert = b"\x15\x03\x03\x00\x02\x02\x28"
        assert (
            list(http_layer.handle_event(events.DataReceived(failed_server, trailing_alert))) == []
        )
        assert failed_server in retired
        failed_server.timestamp_end = 25.0
        mitm_addon.server_disconnected(SimpleNamespace(server=failed_server))
        assert list(http_layer.handle_event(events.ConnectionClosed(failed_server))) == []
        assert retired == set()

        # Stream 3 on the same H2 client opens a fresh Server and succeeds.
        wire_3 = _send_h2_post(
            client_h2,
            stream_id=3,
            authority=api_host,
            path="/api/webhooks/run/heartbeat",
        )
        history_3 = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=deque(["valid"]),
            initial_events=[events.DataReceived(client, wire_3)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_3) == {3: "200"}


async def test_h2_peer_eof_during_tls_handshake_cleans_up_without_retired_leak(
    tmp_path: Path,
) -> None:
    """Peer TCP EOF mid-TLS-handshake delivers ConnectionClosed before RegisterHttpConnection."""
    api_host = "api.okou.ai"
    trusted_ca, valid_ctx, bad_ctx = _make_tls_pair(tmp_path, api_host)
    registry_path = _write_registry(tmp_path, sandbox_info=_sandbox_without_firewalls(tmp_path))

    tls_config = TlsConfig()
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as tctx,
    ):
        tctx.options.update(
            confdir=str(tmp_path / "conf"),
            okou_proxy_registry_path=str(registry_path),
            okou_api_url=f"https://{api_host}",
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
            ssl_insecure=False,
        )
        client, http_layer, _initial_server = _setup_disconnected_transparent_layer(
            tctx,
            alpn=b"h2",
            hostname=api_host,
            edge_ip="104.21.16.1",
        )
        client_h2 = H2Connection(config=H2Configuration(client_side=True))
        client_h2.initiate_connection()
        wire_1 = _send_h2_post(
            client_h2,
            stream_id=1,
            authority=api_host,
            path="/api/webhooks/run/heartbeat",
        )

        event_queue: deque[events.Event] = deque([events.DataReceived(client, wire_1)])
        failed_server: connection.Server | None = None
        eof_injected = False
        history_1: list[commands.Command] = []
        steps = 0
        while event_queue:
            steps += 1
            assert steps < 200
            ev = event_queue.popleft()
            for cmd in http_layer.handle_event(ev):
                history_1.append(cmd)
                if isinstance(cmd, commands.OpenConnection):
                    assert isinstance(cmd.connection, connection.Server)
                    failed_server = cmd.connection
                    mitm_addon.server_connect(SimpleNamespace(client=client, server=failed_server))
                    failed_server.timestamp_start = 10.0
                    failed_server.timestamp_tcp_setup = 10.1
                    failed_server.state = connection.ConnectionState.OPEN
                    failed_server.peername = ("104.21.16.21", 443)
                    event_queue.append(events.OpenConnectionCompleted(cmd, None))
                elif isinstance(cmd, commands.SendData) and isinstance(
                    cmd.connection, connection.Server
                ):
                    if not eof_injected:
                        eof_injected = True
                        # Upstream TCP peer closes right after receiving ClientHello.
                        cmd.connection.state &= ~connection.ConnectionState.CAN_READ
                        event_queue.append(events.ConnectionClosed(cmd.connection))
                elif isinstance(cmd, commands.CloseConnection) and isinstance(
                    cmd.connection, connection.Server
                ):
                    cmd.connection.state = connection.ConnectionState.CLOSED
                elif isinstance(cmd, commands.StartHook):
                    if isinstance(cmd, TlsStartServerHook):
                        await tctx.master.addons.invoke_addon(tls_config, cmd)
                    elif isinstance(
                        cmd,
                        (
                            HttpRequestHeadersHook,
                            HttpRequestHook,
                            HttpResponseHeadersHook,
                            HttpResponseHook,
                            HttpErrorHook,
                        ),
                    ):
                        await tctx.master.addons.invoke_addon(mitm_addon, cmd)
                    event_queue.append(events.HookCompleted(cmd, None))

        assert failed_server is not None
        assert _client_h2_statuses(client_h2, history_1) == {1: "502"}
        assert failed_server not in http_layer.connections
        # ConnectionClosed already settled during establishment, so neither tracking
        # structure may retain failed_server.
        assert not getattr(http_layer, mitmproxy_compat._RETIRED_ERRORED_SERVERS, None)
        assert not getattr(http_layer, mitmproxy_compat._CLOSED_DURING_ESTABLISHMENT, None)

        # Retry on stream 3 opens a fresh Server and succeeds.
        wire_3 = _send_h2_post(
            client_h2,
            stream_id=3,
            authority=api_host,
            path="/api/webhooks/run/heartbeat",
        )
        sessions: dict[connection.Server, _ScriptedSession] = {}
        history_3 = await _drive_scripted_h2_layer(
            tctx,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            valid_ctx=valid_ctx,
            bad_ctx=bad_ctx,
            attempt_modes=deque(["valid"]),
            initial_events=[events.DataReceived(client, wire_3)],
            sessions=sessions,
        )
        assert _client_h2_statuses(client_h2, history_3) == {3: "200"}
