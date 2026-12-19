"""Cryptographic TLS on native post-auth connection acquisition, without live networking."""

from collections import deque
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from typing import Literal
from unittest.mock import AsyncMock, patch

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from h2.config import H2Configuration
from h2.connection import H2Connection
from h2.events import DataReceived, RequestReceived, StreamEnded
from mitmproxy import connection, http
from mitmproxy.addons.proxyserver import Proxyserver
from mitmproxy.addons.tlsconfig import TlsConfig
from mitmproxy.proxy import commands, events
from mitmproxy.proxy.layers.http import HttpClient, HttpLayer, HTTPMode, SendHttp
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
import platform_api
from tests.firewall_auth_helpers import firewall_auth_response
from tests.mitmproxy_http_framing_helpers import start_http_layer
from tests.request_handler_helpers import _sandbox_without_firewalls, _write_registry
from tests.test_mitmproxy_auth_wait_disconnect import (
    _BODY,
    _HOST,
    _TOKEN,
    _pause_native_stream,
    _write_recovery_registry,
)

type CertificateCase = Literal["valid", "wrong-host", "untrusted"]


def _tls_material(
    tmp_path: Path, certificate_case: CertificateCase, *, hostname: str = _HOST
) -> tuple[Path, SSL.Context]:
    now = datetime.now(UTC)
    trusted_key = ec.generate_private_key(ec.SECP384R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Synthetic trust root")])
    root = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(trusted_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=1))
        .not_valid_after(now + timedelta(days=1))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .sign(trusted_key, hashes.SHA256())
    )
    trusted_ca = tmp_path / "upstream-root.pem"
    trusted_ca.write_bytes(root.public_bytes(serialization.Encoding.PEM))
    signer = (
        ec.generate_private_key(ec.SECP384R1()) if certificate_case == "untrusted" else trusted_key
    )
    server_key = ec.generate_private_key(ec.SECP384R1())
    host = "other.example" if certificate_case == "wrong-host" else hostname
    leaf = (
        x509.CertificateBuilder()
        .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, host)]))
        .issuer_name(subject)
        .public_key(server_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=1))
        .not_valid_after(now + timedelta(days=1))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName(host)]), critical=False)
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .sign(signer, hashes.SHA256())
    )
    server_context = SSL.Context(SSL.TLS_SERVER_METHOD)
    server_context.use_certificate(leaf)
    server_context.use_privatekey(server_key)
    return trusted_ca, server_context


@pytest.mark.parametrize("alpn", [b"http/1.1", b"h2"])
@pytest.mark.parametrize("certificate_case", ["valid", "wrong-host", "untrusted"])
async def test_native_tls_verifies_authorized_hostname_before_http(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    alpn: bytes,
    certificate_case: CertificateCase,
) -> None:
    registry_path = _write_recovery_registry(tmp_path)
    trusted_ca, server_context = _tls_material(tmp_path, certificate_case)
    server_context.set_alpn_select_callback(lambda _ssl, _offers: alpn)
    peer = SSL.Connection(server_context)
    peer.set_accept_state()
    plaintext = bytearray()
    tls_established = False
    tls_failed = False
    tls_config = TlsConfig()
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as addon_context,
    ):
        addon_context.options.update(
            confdir=str(tmp_path / "conf"),
            okou_api_url="https://api.okou.ai",
            okou_proxy_registry_path=str(registry_path),
            ssl_insecure=False,
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
        )
        stream, flow, get_connection, history, fetch = await _pause_native_stream(
            addon_context, monkeypatch, alpn=alpn, phase="buffered"
        )
        flow.client_conn.alpn_offers = (alpn,)
        parent = stream.context.layers[-2]
        assert isinstance(parent, HttpLayer)
        parent.streams[1] = stream
        parent.command_sources[get_connection] = stream
        selected = list(parent.get_connection(get_connection))
        history.extend(selected)
        [opening] = [cmd for cmd in selected if isinstance(cmd, commands.OpenConnection)]
        replacement = opening.connection
        assert isinstance(replacement, connection.Server)
        assert replacement.address == (_HOST, 443)
        assert replacement.sni == _HOST
        replacement.state = connection.ConnectionState.OPEN
        replacement.peername = ("104.18.33.47", 443)
        pending = deque(parent.handle_event(events.OpenConnectionCompleted(opening, None)))
        steps = 0
        while pending:
            steps += 1
            assert steps < 100, "native TLS did not settle"
            command = pending.popleft()
            history.append(command)
            if isinstance(command, commands.StartHook):
                if isinstance(command, TlsStartServerHook):
                    await addon_context.master.addons.invoke_addon(tls_config, command)
                elif isinstance(command, TlsEstablishedServerHook):
                    assert not plaintext
                    tls_established = True
                elif isinstance(command, TlsFailedServerHook):
                    tls_failed = True
                elif isinstance(command, HttpErrorHook):
                    # Terminal addon cleanup is real; the downstream synthetic HTTP
                    # parser has no socket/client input and need not encode this error.
                    await addon_context.master.addons.invoke_addon(mitm_addon, command)
                    break
                pending.extend(parent.handle_event(events.HookCompleted(command, None)))
            elif isinstance(command, commands.SendData) and command.connection is replacement:
                peer.bio_write(command.data)
                try:
                    peer.do_handshake()
                    while True:
                        plaintext.extend(peer.recv(65536))
                except SSL.WantReadError:
                    pass
                except SSL.Error:
                    assert certificate_case != "valid"
                try:
                    wire = peer.bio_read(65536)
                except SSL.WantReadError:
                    continue
                pending.extend(parent.handle_event(events.DataReceived(replacement, wire)))
        fetch.assert_awaited_once()
        upstream_http = [
            cmd for cmd in history if isinstance(cmd, SendHttp) and cmd.connection is replacement
        ]
        if certificate_case == "valid":
            assert tls_established
            assert not tls_failed
            assert flow.server_conn is replacement
            assert replacement.certificate_list
            if alpn == b"http/1.1":
                assert _TOKEN.encode() in plaintext
                assert _BODY.rstrip(b" ") in plaintext
            else:
                h2_peer = H2Connection(config=H2Configuration(client_side=False))
                h2_peer.initiate_connection()
                received = h2_peer.receive_data(bytes(plaintext))
                [request] = [event for event in received if isinstance(event, RequestReceived)]
                assert dict(request.headers)[b"authorization"] == _TOKEN.encode()
                assert dict(request.headers)[b":authority"] == b"API.GITHUB.COM.:443"
                assert b"".join(
                    event.data for event in received if isinstance(event, DataReceived)
                ) == _BODY.rstrip(b" ")
                assert len([event for event in received if isinstance(event, StreamEnded)]) == 1
            assert flow.response is None
            mitm_addon.error(flow)
        else:
            assert tls_failed
            assert not tls_established
            assert replacement.error is not None
            assert "certificate verify failed" in replacement.error.lower()
            assert not plaintext
            assert not upstream_http


@dataclass
class _UpstreamPeerSession:
    server: connection.Server
    tls_peer: SSL.Connection
    h2_peer: H2Connection | None
    plaintext: bytearray = field(default_factory=bytearray)
    received_sni: bytes | None = None
    received_h2_requests: list[tuple[int, dict[bytes, bytes], bytearray]] = field(
        default_factory=list
    )
    completed_h2_streams: set[int] = field(default_factory=set)
    tls_established: bool = False
    tls_failed: bool = False


def _setup_disconnected_transparent_layer(
    addon_context: taddons.context,
    *,
    alpn: bytes,
    hostname: str,
    edge_ip: str,
    initial_server_error: str | None = None,
) -> tuple[connection.Client, HttpLayer, connection.Server]:
    client, http_layer = start_http_layer(
        addon_context,
        alpn=alpn,
        host=hostname,
        server_host=edge_ip,
        mode=HTTPMode.transparent,
    )
    client.alpn_offers = (alpn,)
    initial_server = http_layer.context.server
    initial_server.address = (edge_ip, 443)
    initial_server.peername = (edge_ip, 443)
    initial_server.timestamp_start = 1.0
    initial_server.timestamp_tcp_setup = 1.1
    initial_server.timestamp_tls_setup = 1.2
    initial_server.sni = hostname
    initial_server.alpn = alpn
    initial_server.tls = True
    initial_server.state = connection.ConnectionState.OPEN
    initial_context = http_layer.context.fork()
    initial_context.server = initial_server
    initial_layer = HttpClient(initial_context)
    http_layer.connections[initial_server] = initial_layer
    http_layer.waiting_for_establishment[initial_server] = []
    list(http_layer.event_to_child(initial_layer, events.Start()))
    initial_server.state = connection.ConnectionState.CLOSED
    initial_server.timestamp_end = 2.0
    if initial_server_error is not None:
        initial_server.error = initial_server_error
    mitm_addon.server_disconnected(SimpleNamespace(server=initial_server))
    list(http_layer.handle_event(events.ConnectionClosed(initial_server)))
    return client, http_layer, initial_server


async def _drive_transparent_layer(
    addon_context: taddons.context,
    *,
    client: connection.Client,
    http_layer: HttpLayer,
    tls_config: TlsConfig,
    server_context: SSL.Context,
    alpn: bytes,
    certificate_case: CertificateCase,
    initial_events: list[events.Event],
    sessions: dict[connection.Server, _UpstreamPeerSession],
    flows: list[http.HTTPFlow],
    respond_h2: bool = False,
) -> list[commands.Command]:
    pending: deque[commands.Command] = deque()
    for initial_event in initial_events:
        pending.extend(http_layer.handle_event(initial_event))
    history: list[commands.Command] = []
    steps = 0
    while pending:
        steps += 1
        assert steps < 400, "transparent HttpLayer did not settle"
        command = pending.popleft()
        history.append(command)
        if isinstance(command, commands.OpenConnection):
            server = command.connection
            assert isinstance(server, connection.Server)
            mitm_addon.server_connect(SimpleNamespace(client=client, server=server))
            server.timestamp_start = 10.0 + len(sessions)
            server.timestamp_tcp_setup = 10.1 + len(sessions)
            server.state = connection.ConnectionState.OPEN
            server.peername = (f"104.21.16.{10 + len(sessions)}", 443)
            peer = SSL.Connection(server_context)
            peer.set_accept_state()
            h2_peer: H2Connection | None = None
            if alpn == b"h2":
                h2_peer = H2Connection(config=H2Configuration(client_side=False))
                h2_peer.initiate_connection()
            sessions[server] = _UpstreamPeerSession(
                server=server,
                tls_peer=peer,
                h2_peer=h2_peer,
            )
            pending.extend(http_layer.handle_event(events.OpenConnectionCompleted(command, None)))
        elif isinstance(command, commands.StartHook):
            if isinstance(command, TlsStartServerHook):
                await addon_context.master.addons.invoke_addon(tls_config, command)
            elif isinstance(command, TlsEstablishedServerHook):
                assert isinstance(command.data.conn, connection.Server)
                session = sessions[command.data.conn]
                assert not session.plaintext
                session.tls_established = True
                session.received_sni = session.tls_peer.get_servername()
            elif isinstance(command, TlsFailedServerHook):
                assert isinstance(command.data.conn, connection.Server)
                session = sessions[command.data.conn]
                session.tls_failed = True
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
                if isinstance(command, HttpRequestHeadersHook):
                    flows.append(command.flow)
                await addon_context.master.addons.invoke_addon(mitm_addon, command)
            pending.extend(http_layer.handle_event(events.HookCompleted(command, None)))
        elif isinstance(command, commands.SendData) and isinstance(
            command.connection, connection.Server
        ):
            session = sessions.get(command.connection)
            if session is None:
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
                assert certificate_case != "valid"
            if session.received_sni is None:
                session.received_sni = session.tls_peer.get_servername()
            if new_plaintext:
                session.plaintext.extend(new_plaintext)
                if session.h2_peer is not None:
                    h2_events = session.h2_peer.receive_data(bytes(new_plaintext))
                    for h2_event in h2_events:
                        if isinstance(h2_event, RequestReceived):
                            session.received_h2_requests.append(
                                (h2_event.stream_id, dict(h2_event.headers), bytearray())
                            )
                        elif isinstance(h2_event, DataReceived):
                            for stream_id, _hdrs, buf in session.received_h2_requests:
                                if stream_id == h2_event.stream_id:
                                    buf.extend(h2_event.data)
                                    break
                        elif isinstance(h2_event, StreamEnded):
                            session.completed_h2_streams.add(h2_event.stream_id)
                            if respond_h2:
                                session.h2_peer.send_headers(
                                    h2_event.stream_id,
                                    [(b":status", b"200")],
                                    end_stream=False,
                                )
                                session.h2_peer.send_data(
                                    h2_event.stream_id,
                                    b'{"ok":true}',
                                    end_stream=True,
                                )
                    h2_reply = session.h2_peer.data_to_send()
                    if h2_reply:
                        session.tls_peer.sendall(h2_reply)
            try:
                wire = session.tls_peer.bio_read(65536)
            except SSL.WantReadError:
                continue
            pending.extend(http_layer.handle_event(events.DataReceived(session.server, wire)))
    return history


def _build_client_request_wire(
    *,
    alpn: bytes,
    phase: Literal["buffered", "streamed"],
    wire_authority: str,
    path: str,
    body: bytes,
    extra_headers: tuple[tuple[bytes, bytes], ...] = (),
    h2_client: H2Connection | None = None,
    stream_id: int = 1,
) -> bytes:
    if alpn == b"h2":
        conn = h2_client or H2Connection(H2Configuration(client_side=True, header_encoding=None))
        if h2_client is None:
            conn.initiate_connection()
        headers_list: list[tuple[bytes, bytes]] = [
            (b":method", b"POST"),
            (b":scheme", b"https"),
            (b":authority", wire_authority.encode()),
            (b":path", path.encode()),
            *extra_headers,
        ]
        if phase == "buffered":
            headers_list.append((b"content-length", str(len(body)).encode()))
        conn.send_headers(stream_id, headers_list, end_stream=False)
        conn.send_data(stream_id, body, end_stream=True)
        return conn.data_to_send()
    header_lines = [
        f"POST {path} HTTP/1.1".encode(),
        f"Host: {wire_authority}".encode(),
        *(name + b": " + value for name, value in extra_headers),
    ]
    if phase == "buffered":
        header_lines.append(f"Content-Length: {len(body)}".encode())
        return b"\r\n".join(header_lines) + b"\r\n\r\n" + body
    header_lines.append(b"Transfer-Encoding: chunked")
    chunk = f"{len(body):x}\r\n".encode() + body + b"\r\n0\r\n\r\n"
    return b"\r\n".join(header_lines) + b"\r\n\r\n" + chunk


@pytest.mark.parametrize("alpn", [b"h2", b"http/1.1"])
@pytest.mark.parametrize("phase", ["buffered", "streamed"])
@pytest.mark.parametrize("certificate_case", ["valid", "wrong-host", "untrusted"])
async def test_transparent_api_allow_reconnect_preserves_sni_and_host(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    alpn: bytes,
    phase: Literal["buffered", "streamed"],
    certificate_case: CertificateCase,
) -> None:
    api_host = "api.okou.ai"
    wire_authority = "API.OKOU.AI.:443"
    body = b'{"status":"alive"}' if phase == "buffered" else b'{"events":[1,2,3]}'
    registry_path = _write_registry(
        tmp_path,
        sandbox_info=_sandbox_without_firewalls(
            tmp_path,
            sandbox_fields={
                "captureNetworkBodies": True,
                "okouToken": "vm0_sandbox_header.run.signed",
            },
        ),
    )
    trusted_ca, server_context = _tls_material(tmp_path, certificate_case, hostname=api_host)
    server_context.set_alpn_select_callback(lambda _ssl, _offers: alpn)
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")
    tls_config = TlsConfig()
    sessions: dict[connection.Server, _UpstreamPeerSession] = {}
    flows: list[http.HTTPFlow] = []

    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as addon_context,
    ):
        addon_context.options.update(
            confdir=str(tmp_path / "conf"),
            okou_api_url=f"https://{api_host}",
            okou_proxy_registry_path=str(registry_path),
            ssl_insecure=False,
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
        )
        client, http_layer, initial_server = _setup_disconnected_transparent_layer(
            addon_context,
            alpn=alpn,
            hostname=api_host,
            edge_ip="104.21.16.1",
        )
        wire = _build_client_request_wire(
            alpn=alpn,
            phase=phase,
            wire_authority=wire_authority,
            path="/api/webhooks/run/heartbeat",
            body=body,
            extra_headers=((b"authorization", b"Bearer vm0_sandbox_header.run.proxy"),),
        )
        await _drive_transparent_layer(
            addon_context,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            server_context=server_context,
            alpn=alpn,
            certificate_case=certificate_case,
            initial_events=[events.DataReceived(client, wire)],
            sessions=sessions,
            flows=flows,
        )

    assert initial_server.address == ("104.21.16.1", 443)
    assert len(sessions) == 1
    [replacement_session] = list(sessions.values())
    replacement = replacement_session.server
    assert replacement is not initial_server
    assert replacement.address == (api_host, 443)
    assert replacement.sni == api_host
    assert replacement_session.received_sni == api_host.encode()
    assert len(flows) == 1
    flow = flows[0]
    if certificate_case == "valid":
        assert replacement_session.tls_established
        assert not replacement_session.tls_failed
        assert flow.server_conn is replacement
        assert replacement.certificate_list
        if alpn == b"http/1.1":
            assert f"Host: {wire_authority}\r\n".encode() in replacement_session.plaintext
            assert b"Bearer vm0_sandbox_header.run.signed" in replacement_session.plaintext
            assert b"x-vercel-protection-bypass: preview-secret" in replacement_session.plaintext
            assert body in replacement_session.plaintext
        else:
            assert len(replacement_session.received_h2_requests) == 1
            stream_id, req_headers, req_body = replacement_session.received_h2_requests[0]
            assert stream_id in replacement_session.completed_h2_streams
            assert req_headers[b":authority"] == wire_authority.encode()
            assert req_headers[b"authorization"] == b"Bearer vm0_sandbox_header.run.signed"
            assert req_headers[b"x-vercel-protection-bypass"] == b"preview-secret"
            assert bytes(req_body) == body
        assert flow.response is None
    else:
        assert replacement_session.tls_failed
        assert not replacement_session.tls_established
        assert replacement.error is not None
        assert "certificate verify failed" in replacement.error.lower()
        assert not replacement_session.plaintext


async def test_transparent_h2_api_allow_concurrent_reconnect_reuse_and_second_reconnect(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    api_host = "api.okou.ai"
    registry_path = _write_registry(
        tmp_path,
        sandbox_info=_sandbox_without_firewalls(
            tmp_path,
            sandbox_fields={"okouToken": "vm0_sandbox_header.run.signed"},
        ),
    )
    trusted_ca, server_context = _tls_material(tmp_path, "valid", hostname=api_host)
    server_context.set_alpn_select_callback(lambda _ssl, _offers: b"h2")
    monkeypatch.setattr(platform_api, "VERCEL_BYPASS", "preview-secret")
    tls_config = TlsConfig()
    sessions: dict[connection.Server, _UpstreamPeerSession] = {}
    flows: list[http.HTTPFlow] = []

    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as addon_context,
    ):
        addon_context.options.update(
            confdir=str(tmp_path / "conf"),
            okou_api_url=f"https://{api_host}",
            okou_proxy_registry_path=str(registry_path),
            ssl_insecure=False,
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
        )
        client, http_layer, server_conn_0 = _setup_disconnected_transparent_layer(
            addon_context,
            alpn=b"h2",
            hostname=api_host,
            edge_ip="104.21.16.1",
        )
        h2_client = H2Connection(H2Configuration(client_side=True, header_encoding=None))
        h2_client.initiate_connection()
        hb_wire = _build_client_request_wire(
            alpn=b"h2",
            phase="buffered",
            wire_authority=api_host,
            path="/api/webhooks/run/heartbeat",
            body=b'{"kind":"heartbeat"}',
            extra_headers=((b"authorization", b"Bearer vm0_sandbox_header.run.proxy"),),
            h2_client=h2_client,
            stream_id=1,
        )
        output_wire = _build_client_request_wire(
            alpn=b"h2",
            phase="buffered",
            wire_authority=api_host,
            path="/api/webhooks/run/session-output",
            body=b'{"kind":"session-output"}',
            extra_headers=((b"authorization", b"Bearer vm0_sandbox_header.run.proxy"),),
            h2_client=h2_client,
            stream_id=3,
        )
        await _drive_transparent_layer(
            addon_context,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            server_context=server_context,
            alpn=b"h2",
            certificate_case="valid",
            initial_events=[events.DataReceived(client, hb_wire + output_wire)],
            sessions=sessions,
            flows=flows,
            respond_h2=True,
        )
        assert server_conn_0.address == ("104.21.16.1", 443)
        assert len(sessions) == 1
        [session_1] = list(sessions.values())
        server_conn_1 = session_1.server
        assert server_conn_1.address == (api_host, 443)
        assert server_conn_1.sni == api_host
        assert session_1.received_sni == api_host.encode()
        assert len(session_1.received_h2_requests) == 2
        assert {hdrs[b":path"] for _, hdrs, _ in session_1.received_h2_requests} == {
            b"/api/webhooks/run/heartbeat",
            b"/api/webhooks/run/session-output",
        }

        # Stream 5 reuses live server_conn_1 without opening a new upstream connection.
        reuse_wire = _build_client_request_wire(
            alpn=b"h2",
            phase="buffered",
            wire_authority=api_host,
            path="/api/webhooks/run/events",
            body=b'{"kind":"events"}',
            extra_headers=((b"authorization", b"Bearer vm0_sandbox_header.run.proxy"),),
            h2_client=h2_client,
            stream_id=5,
        )
        await _drive_transparent_layer(
            addon_context,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            server_context=server_context,
            alpn=b"h2",
            certificate_case="valid",
            initial_events=[events.DataReceived(client, reuse_wire)],
            sessions=sessions,
            flows=flows,
            respond_h2=True,
        )
        assert len(sessions) == 1
        assert len(session_1.received_h2_requests) == 3

        # Closing server_conn_1 allows stream 7 to reconnect cleanly to server_conn_2.
        server_conn_1.state = connection.ConnectionState.CLOSED
        server_conn_1.timestamp_end = 20.0
        mitm_addon.server_disconnected(SimpleNamespace(server=server_conn_1))
        reconnect_wire = _build_client_request_wire(
            alpn=b"h2",
            phase="buffered",
            wire_authority=api_host,
            path="/api/webhooks/run/complete",
            body=b'{"kind":"complete"}',
            extra_headers=((b"authorization", b"Bearer vm0_sandbox_header.run.proxy"),),
            h2_client=h2_client,
            stream_id=7,
        )
        await _drive_transparent_layer(
            addon_context,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            server_context=server_context,
            alpn=b"h2",
            certificate_case="valid",
            initial_events=[
                events.ConnectionClosed(server_conn_1),
                events.DataReceived(client, reconnect_wire),
            ],
            sessions=sessions,
            flows=flows,
            respond_h2=True,
        )
        assert len(sessions) == 2
        session_2 = next(s for s in sessions.values() if s.server is not server_conn_1)
        assert session_2.server.address == (api_host, 443)
        assert session_2.server.sni == api_host
        assert session_2.received_sni == api_host.encode()
        assert session_2.tls_established
        assert len(session_2.received_h2_requests) == 1
        assert session_2.received_h2_requests[0][1][b":path"] == b"/api/webhooks/run/complete"


async def test_transparent_h2_api_allow_reconnect_skips_errored_initial_server(
    tmp_path: Path,
) -> None:
    api_host = "api.okou.ai"
    registry_path = _write_registry(
        tmp_path,
        sandbox_info=_sandbox_without_firewalls(tmp_path),
    )
    trusted_ca, server_context = _tls_material(tmp_path, "valid", hostname=api_host)
    server_context.set_alpn_select_callback(lambda _ssl, _offers: b"h2")
    tls_config = TlsConfig()
    sessions: dict[connection.Server, _UpstreamPeerSession] = {}
    flows: list[http.HTTPFlow] = []

    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as addon_context,
    ):
        addon_context.options.update(
            confdir=str(tmp_path / "conf"),
            okou_api_url=f"https://{api_host}",
            okou_proxy_registry_path=str(registry_path),
            ssl_insecure=False,
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
        )
        client, http_layer, initial_server = _setup_disconnected_transparent_layer(
            addon_context,
            alpn=b"h2",
            hostname=api_host,
            edge_ip="104.21.16.1",
            initial_server_error="synthetic stale upstream failure",
        )
        wire = _build_client_request_wire(
            alpn=b"h2",
            phase="buffered",
            wire_authority=api_host,
            path="/api/webhooks/run/heartbeat",
            body=b'{"status":"alive"}',
        )
        await _drive_transparent_layer(
            addon_context,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            server_context=server_context,
            alpn=b"h2",
            certificate_case="valid",
            initial_events=[events.DataReceived(client, wire)],
            sessions=sessions,
            flows=flows,
        )

    assert initial_server.address == ("104.21.16.1", 443)
    assert initial_server.error == "synthetic stale upstream failure"
    assert len(sessions) == 1
    [replacement_session] = list(sessions.values())
    assert replacement_session.tls_established
    assert replacement_session.received_sni == api_host.encode()
    assert len(replacement_session.received_h2_requests) == 1


@pytest.mark.parametrize("alpn", [b"h2", b"http/1.1"])
@pytest.mark.parametrize("phase", ["buffered", "streamed"])
@pytest.mark.parametrize("certificate_case", ["valid", "wrong-host", "untrusted"])
async def test_transparent_connector_auth_reconnect_preserves_sni_and_host(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    alpn: bytes,
    phase: Literal["buffered", "streamed"],
    certificate_case: CertificateCase,
) -> None:
    wire_authority = "API.GITHUB.COM.:443"
    body = b'{"name":"synthetic"}'
    registry_path = _write_recovery_registry(tmp_path)
    trusted_ca, server_context = _tls_material(tmp_path, certificate_case, hostname=_HOST)
    server_context.set_alpn_select_callback(lambda _ssl, _offers: alpn)
    fetch = AsyncMock(
        return_value=firewall_auth_response(
            headers={"Authorization": _TOKEN},
            query={"managed": "synthetic-query"},
        )
    )
    monkeypatch.setattr(auth, "get_firewall_headers", fetch)
    tls_config = TlsConfig()
    sessions: dict[connection.Server, _UpstreamPeerSession] = {}
    flows: list[http.HTTPFlow] = []

    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), tls_config, mitm_addon) as addon_context,
    ):
        addon_context.options.update(
            confdir=str(tmp_path / "conf"),
            okou_api_url="https://api.okou.ai",
            okou_proxy_registry_path=str(registry_path),
            ssl_insecure=False,
            ssl_verify_upstream_trusted_ca=str(trusted_ca),
        )
        client, http_layer, initial_server = _setup_disconnected_transparent_layer(
            addon_context,
            alpn=alpn,
            hostname=_HOST,
            edge_ip="104.18.32.47",
        )
        wire = _build_client_request_wire(
            alpn=alpn,
            phase=phase,
            wire_authority=wire_authority,
            path="/repos/okou-ai/okou",
            body=body,
        )
        await _drive_transparent_layer(
            addon_context,
            client=client,
            http_layer=http_layer,
            tls_config=tls_config,
            server_context=server_context,
            alpn=alpn,
            certificate_case=certificate_case,
            initial_events=[events.DataReceived(client, wire)],
            sessions=sessions,
            flows=flows,
        )

    fetch.assert_awaited_once()
    assert initial_server.address == ("104.18.32.47", 443)
    assert len(sessions) == 1
    [replacement_session] = list(sessions.values())
    replacement = replacement_session.server
    assert replacement is not initial_server
    assert replacement.address == (_HOST, 443)
    assert replacement.sni == _HOST
    assert replacement_session.received_sni == _HOST.encode()
    assert len(flows) == 1
    flow = flows[0]
    if certificate_case == "valid":
        assert replacement_session.tls_established
        assert not replacement_session.tls_failed
        assert flow.server_conn is replacement
        assert replacement.certificate_list
        if alpn == b"http/1.1":
            assert f"Host: {wire_authority}\r\n".encode() in replacement_session.plaintext
            assert _TOKEN.encode() in replacement_session.plaintext
            assert body in replacement_session.plaintext
        else:
            assert len(replacement_session.received_h2_requests) == 1
            stream_id, req_headers, req_body = replacement_session.received_h2_requests[0]
            assert stream_id in replacement_session.completed_h2_streams
            assert req_headers[b":authority"] == wire_authority.encode()
            assert req_headers[b"authorization"] == _TOKEN.encode()
            assert bytes(req_body) == body
        assert flow.response is None
    else:
        assert replacement_session.tls_failed
        assert not replacement_session.tls_established
        assert replacement.error is not None
        assert "certificate verify failed" in replacement.error.lower()
        assert not replacement_session.plaintext
