"""Ephemeral policy through native request hooks and private control."""

import gzip
import json
import ssl
from collections import deque
from collections.abc import Iterable
from compression import zstd
from pathlib import Path
from types import SimpleNamespace
from typing import Literal
from unittest.mock import patch
from uuid import UUID, uuid4

import brotli
import pytest
from mitmproxy import connection, http, options, tcp, tls
from mitmproxy.addons.proxyserver import Proxyserver
from mitmproxy.addons.script import ScriptLoader
from mitmproxy.flow import Error
from mitmproxy.proxy import commands, events, layer, layers
from mitmproxy.proxy.context import Context
from mitmproxy.proxy.layers.http import (
    GetHttpConnection,
    GetHttpConnectionCompleted,
    HttpLayer,
    HTTPMode,
    HttpStream,
    SendHttp,
)
from mitmproxy.proxy.layers.http._events import (
    ErrorCode,
    RequestData,
    RequestEndOfMessage,
    RequestHeaders,
    RequestProtocolError,
    ResponseEndOfMessage,
    ResponseHeaders,
)
from mitmproxy.proxy.layers.http._hooks import HttpRequestHeadersHook, HttpRequestHook
from mitmproxy.proxy.layers.tls import parse_client_hello
from mitmproxy.proxy.server_hooks import ServerConnectionHookData
from mitmproxy.test import taddons, tutils
from mitmproxy.tools.dump import DumpMaster

import ephemeral_registry
import mitm_addon
import request_classification
import runner_control
import upstream_destination_binding
from tests.control_helpers import exchange, running_control_server, status_request
from tests.mitmproxy_http_framing_helpers import CLIENT_IP, start_http2_request, start_http_layer

_TASK_ID = str(UUID(int=1))
_HOST = "api.example.com"
_IDENTITY: dict[str, object] = {"taskId": _TASK_ID, "clientIp": CLIENT_IP}
_RULE = {
    "scheme": "https",
    "host": _HOST,
    "methods": ["GET"],
    "pathPrefixes": ["/v1/usage"],
    "injectHeaders": {"Authorization": "Bearer host-fixture"},
    "stripHeaders": ["X-Guest-Key"],
}
_HOSTNAME_CASES: dict[str, dict[str, str]] = json.loads(
    (Path(__file__).parent / "fixtures" / "ephemeral_egress_hostnames.json").read_text(
        encoding="utf-8"
    )
)


def _registration(**rule_overrides: object) -> dict[str, object]:
    return _IDENTITY | {"ttlMs": 1000, "egress": {"rules": [_RULE | rule_overrides]}}


@pytest.fixture
def owner(monkeypatch: pytest.MonkeyPatch) -> ephemeral_registry.EphemeralRegistry:
    owner = ephemeral_registry.EphemeralRegistry()
    monkeypatch.setattr(ephemeral_registry, "registry", owner)
    return owner


@pytest.mark.parametrize(
    "updates",
    [
        {"scheme": "http"},
        {"port": True},
        {"methods": ["TRACE"]},
        {"methods": ["TRACK"]},
        {"methods": ["CONNECT"]},
        {"pathPrefixes": ["/v1/../usage"]},
        {"pathPrefixes": ["/v1%252fusage"]},
        {"pathPrefixes": ["/v1/usage?"]},
        {"pathPrefixes": []},
        {"exactPaths": []},
        {"exactPaths": ["/v1/../usage"]},
        {"injectHeaders": {"Authorization": "value\r\nmore"}},
        {"injectHeaders": {"Header": "a", "header": "b"}},
        {"injectHeaders": {"Trailer": "x"}},
        {"stripHeaders": ["Host"]},
        {"captureResponseBody": "true"},
        {"captureResponseBody": 1},
        {"captureResponseBody": None},
    ],
)
def test_invalid_rules_are_rejected_on_the_real_control_socket(
    tmp_path: Path, owner: ephemeral_registry.EphemeralRegistry, updates: dict[str, object]
) -> None:
    with running_control_server(
        runner_control.ControlServer(tmp_path, "generation-1", ephemeral_owner=owner)
    ):
        actual = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.register", "params": _registration(**updates)},
        )
    assert actual["code"] == "invalid_request"
    assert owner.lookup(CLIENT_IP) is None


@pytest.mark.parametrize(
    ("host", "accepted"),
    [
        pytest.param(host, result == "accepted", id=name)
        for result, hosts in _HOSTNAME_CASES.items()
        for name, host in hosts.items()
    ],
)
def test_hostname_contract_on_the_real_control_socket(
    tmp_path: Path, owner: ephemeral_registry.EphemeralRegistry, host: str, accepted: bool
) -> None:
    with running_control_server(
        runner_control.ControlServer(tmp_path, "generation-1", ephemeral_owner=owner)
    ):
        actual = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.register", "params": _registration(host=host)},
        )
    if accepted:
        assert actual["type"] == "result"
        assert actual["data"] == {"registered": True, **_IDENTITY}
    else:
        assert actual["code"] == "invalid_request"
        assert owner.lookup(CLIENT_IP) is None


def test_expiry_never_releases_ip_ownership(
    owner: ephemeral_registry.EphemeralRegistry,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = 10.0
    monkeypatch.setattr(ephemeral_registry, "time", SimpleNamespace(monotonic=lambda: now))
    owner.register(_registration())
    entry = owner.lookup(CLIENT_IP)
    assert entry is not None
    now += 0.9
    owner.register(_registration())
    assert owner.lookup(CLIENT_IP) is entry
    owner.deny(entry)
    now += 0.2
    assert entry.active_rules() is None
    with pytest.raises(ephemeral_registry.RegistrationConflictError):
        owner.register(_registration())
    now += 700
    owner.register(_registration() | {"clientIp": "10.200.0.9", "taskId": str(uuid4())})
    assert owner.lookup(CLIENT_IP) is entry
    assert entry.rules == ()
    with pytest.raises(ephemeral_registry.RegistrationConflictError):
        owner.unregister(_IDENTITY | {"taskId": str(uuid4())})
    assert owner.unregister(_IDENTITY) == {
        "removed": True,
        "egress": {"requests": [], "requestsTruncated": False, "deniedCount": 1},
    }
    assert owner.unregister(_IDENTITY) == {"removed": False, "egress": None}


@pytest.mark.parametrize("status", [401, 101])
async def test_allowed_request_replaces_headers_and_records_only_terminal_status(
    owner: ephemeral_registry.EphemeralRegistry,
    real_flow,
    headers,
    mitm_ctx,
    status: int,
) -> None:
    owner.register(_registration())
    flow = real_flow(
        client_ip=CLIENT_IP,
        host="203.0.113.10",
        sni=_HOST,
        path="/v1/usage:read?fixture=query#fragment",
        request_headers=headers(
            ("Host", _HOST),
            ("Content-Length", "4"),
            ("AUTHORIZATION", "Bearer guest-one"),
            ("Authorization", "Bearer guest-two"),
            ("X-Guest-Key", "fixture-guest"),
            ("Connection", "Authorization"),
            ("Proxy-Connection", "Authorization"),
            ("X-Other", "keep"),
        ),
        with_response=False,
    )
    flow.client_conn.timestamp_tls_setup = 1.0
    flow.server_conn.state = connection.ConnectionState.CLOSED
    with (
        mitm_ctx(),
        patch("registry.load_registry_state", side_effect=AssertionError("Run registry")),
        patch(
            "codex_model_catalog_cache.capture_and_strip_prefetch_marker",
            side_effect=AssertionError("Codex prehook"),
        ),
    ):
        assert mitm_addon.requestheaders(flow) is None
        assert not flow.request.stream
        assert tuple(flow.request.headers.get_all("Authorization")) == (
            "Bearer guest-one",
            "Bearer guest-two",
        )
        flow.request.raw_content = b"test"
        await mitm_addon.request(flow)
        assert flow.response is None
        assert flow.server_conn.address == (_HOST, 443)
        assert flow.request.host == _HOST
        assert flow.request.headers.get_all("Authorization") == ["Bearer host-fixture"]
        assert "X-Guest-Key" not in flow.request.headers
        assert "Connection" not in flow.request.headers
        assert "Proxy-Connection" not in flow.request.headers
        assert flow.request.headers["X-Other"] == "keep"
        flow.response = http.Response.make(status)
        mitm_addon.responseheaders(flow)
        if status == 101:
            assert flow.error is not None
            assert flow.error.msg == Error.KILLED_MESSAGE
            assert mitm_addon.error(flow) is None
        else:
            assert flow.response.stream is True
            assert mitm_addon.response(flow) is None
    assert owner.unregister(_IDENTITY) == {
        "removed": True,
        "egress": {
            "requests": [
                {"host": _HOST, "method": "GET", "path": "/v1/usage:read", "status": status}
            ],
            "requestsTruncated": False,
            "deniedCount": 0,
        },
    }


@pytest.mark.parametrize(
    ("host", "scheme", "method", "path", "extra_header", "reason"),
    [
        ("api.okou.ai", "https", "GET", "/api/health", None, "egress_denied"),
        (_HOST, "http", "GET", "/v1/usage", None, "https_required"),
        (_HOST, "https", "POST", "/v1/usage", None, "egress_denied"),
        (_HOST, "https", "get", "/v1/usage", None, "egress_denied"),
        (_HOST, "https", "GET", "/v1/usage-other", None, "egress_denied"),
        (_HOST, "https", "GET", "/v1/usage/%252fprivate", None, "invalid_path"),
        (_HOST, "https", "GET", "/v1/usage", "X-Method-Override", "unsupported_request_headers"),
        (_HOST, "https", "GET", "/v1/usage", "Upgrade", "unsupported_request_headers"),
    ],
)
async def test_denials_bypass_api_browser_and_unmanaged_fallbacks(
    owner: ephemeral_registry.EphemeralRegistry,
    real_flow,
    headers,
    mitm_ctx,
    host: str,
    scheme: str,
    method: str,
    path: str,
    extra_header: str | None,
    reason: str,
) -> None:
    owner.register(_registration())
    pairs = [("Host", host), ("User-Agent", "Mozilla/5.0 (X11; Linux x86_64)")]
    if extra_header is not None:
        pairs.append((extra_header, "fixture"))
    flow = real_flow(
        client_ip=CLIENT_IP,
        host=host,
        scheme=scheme,
        method=method,
        path=path,
        request_headers=headers(*pairs),
        with_response=False,
    )
    flow.client_conn.timestamp_tls_setup = 1.0 if scheme == "https" else None
    with (
        mitm_ctx(api_url="https://api.okou.ai"),
        patch("registry.load_registry_state", side_effect=AssertionError("Run registry")),
    ):
        assert mitm_addon.requestheaders(flow) is None
        await mitm_addon.request(flow)
    assert flow.response is not None
    assert flow.response.status_code == 403
    assert flow.response.json()["reason"] == reason
    assert "Authorization" not in flow.request.headers
    assert owner.unregister(_IDENTITY)["egress"] == {
        "requests": [],
        "requestsTruncated": False,
        "deniedCount": 1,
    }


@pytest.mark.parametrize(
    "reason",
    [
        "expired",
        "stale_registration",
        "upstream_destination_unbound",
        "unsupported_request_headers",
    ],
)
async def test_request_phase_authorization_can_stop_injection(
    owner: ephemeral_registry.EphemeralRegistry,
    real_flow,
    headers,
    mitm_ctx,
    monkeypatch: pytest.MonkeyPatch,
    reason: str,
) -> None:
    now = 1.0
    monkeypatch.setattr(ephemeral_registry, "time", SimpleNamespace(monotonic=lambda: now))
    owner.register(_registration())
    flow = real_flow(
        client_ip=CLIENT_IP,
        host=_HOST,
        path="/v1/usage",
        request_headers=headers(("Host", _HOST), ("Content-Length", "1")),
        with_response=False,
    )
    flow.client_conn.timestamp_tls_setup = 1.0
    with mitm_ctx(ssl_insecure=reason == "upstream_destination_unbound"):
        mitm_addon.requestheaders(flow)
        assert flow.response is None
        if reason == "stale_registration":
            owner.unregister(_IDENTITY)
            owner.register(_registration() | {"taskId": str(uuid4())})
        elif reason == "expired":
            now += 1
        elif reason == "unsupported_request_headers":
            flow.request.trailers = headers(("X-Fixture", "trailer"))
        flow.request.raw_content = b"x"
        await mitm_addon.request(flow)
    assert flow.response is not None
    assert flow.response.json()["reason"] == reason
    assert "Authorization" not in flow.request.headers
    mitm_addon.response(flow)


def test_tls_prebinds_exact_origin_and_rejects_expired_registration(
    owner: ephemeral_registry.EphemeralRegistry,
    mitm_ctx,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = 1.0
    monkeypatch.setattr(ephemeral_registry, "time", SimpleNamespace(monotonic=lambda: now))
    owner.register(_registration())
    with (
        mitm_ctx(),
        patch("registry.load_registry_state", side_effect=AssertionError("disk registry")),
    ):
        client = connection.Client(peername=(CLIENT_IP, 12345), sockname=("127.0.0.1", 8123))
        context = Context(client, options.Options())
        context.server.address = ("203.0.113.10", 443)
        context.server.tls = True
        outgoing = ssl.MemoryBIO()
        handshake = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT).wrap_bio(
            ssl.MemoryBIO(), outgoing, server_hostname=_HOST
        )
        with pytest.raises(ssl.SSLWantReadError):
            handshake.do_handshake()
        parsed = parse_client_hello(outgoing.read())
        assert parsed is not None
        hello = tls.ClientHelloData(
            context=context,
            client_hello=parsed,
            ignore_connection=True,
        )
        mitm_addon.tls_clienthello(hello)
        assert not hello.ignore_connection
        assert context.server.address == (_HOST, 443)

        replacement = connection.Server(address=("203.0.113.10", 443), tls=True)
        mitm_addon.server_connect(ServerConnectionHookData(replacement, client))
        assert replacement.error is None
        assert replacement.address == (_HOST, 443)

        plaintext = connection.Server(address=("203.0.113.10", 443))
        mitm_addon.server_connect(ServerConnectionHookData(plaintext, client))
        assert plaintext.error == "ephemeral egress denied"

        now += 1
        mitm_addon.tls_clienthello(hello)
        assert not hello.ignore_connection
        expired = connection.Server(address=("203.0.113.10", 443), tls=True)
        mitm_addon.server_connect(ServerConnectionHookData(expired, client))
        assert expired.error == "ephemeral egress denied"
        assert expired.address == ("203.0.113.10", 443)


@pytest.mark.usefixtures("fresh_usage_executor")
@pytest.mark.parametrize(
    ("transport", "port", "alpn", "tls_version", "selected_layer"),
    [
        pytest.param("tcp", 443, None, None, layers.TCPLayer, id="tcp"),
        pytest.param("udp", 443, None, None, layers.UDPLayer, id="udp"),
        pytest.param("udp", 53, None, None, layers.DNSLayer, id="dns"),
        pytest.param("udp", 443, b"test", "QUICv1", layers.RawQuicLayer, id="raw-quic"),
        pytest.param("tcp", 443, b"h2", "TLSv1.3", layers.HttpLayer, id="http"),
    ],
)
async def test_default_addons_enforce_ephemeral_transport_after_selection(
    tmp_path: Path,
    owner: ephemeral_registry.EphemeralRegistry,
    transport: Literal["tcp", "udp"],
    port: int,
    alpn: bytes | None,
    tls_version: connection.TlsVersion | None,
    selected_layer: type[layer.Layer],
) -> None:
    opts = options.Options(confdir=str(tmp_path), server=False)
    master = DumpMaster(opts, with_termlog=False, with_dumper=False)
    default_chain = tuple(master.addons.chain)
    await master.running()
    try:
        opts.update(scripts=[mitm_addon.__file__])
        script_loader = master.addons.get("scriptloader")
        assert isinstance(script_loader, ScriptLoader)
        [script] = script_loader.addons
        # Load the configured script through its native loader without waiting for its watcher.
        script.loadscript()
        rejects_transport = selected_layer is not layers.HttpLayer
        for registered in (False, True):
            if registered:
                owner.register(_registration())
            client = connection.Client(
                peername=(CLIENT_IP, 12345),
                sockname=("127.0.0.1", 8123),
                transport_protocol=transport,
                alpn=alpn,
                tls_version=tls_version,
            )
            context = Context(client, opts)
            context.server.address = ("203.0.113.10", port)
            layers.modes.TransparentProxy(context)
            native = layer.NextLayer(context, ask_on_start=True)
            [hook] = native.handle_event(events.Start())
            assert isinstance(hook, layer.NextLayerHook)
            await master.addons.handle_lifecycle(hook)
            if registered and rejects_transport:
                [close] = native.handle_event(events.HookCompleted(hook))
                assert isinstance(close, commands.CloseConnection)
                assert close.connection is client
            else:
                assert isinstance(native.layer, selected_layer)

        assert owner.unregister(_IDENTITY)["egress"] == {
            "requests": [],
            "requestsTruncated": False,
            "deniedCount": int(rejects_transport),
        }
    finally:
        opts.update(scripts=[])
        await master.done()
    assert tuple(master.addons.chain) == default_chain


@pytest.mark.parametrize("tls_enabled", [False, True], ids=["plaintext", "tls"])
def test_tcp_rejection_preserves_the_server_error_and_counts_once(
    owner: ephemeral_registry.EphemeralRegistry, mitm_ctx, tls_enabled: bool
) -> None:
    owner.register(_registration())
    client = connection.Client(peername=(CLIENT_IP, 12345), sockname=("127.0.0.1", 8123))
    client.sni = _HOST if tls_enabled else None
    address = ("203.0.113.10", 443)
    server = connection.Server(address=address, tls=tls_enabled)
    flow = tcp.TCPFlow(client, server, live=True)

    with mitm_ctx():
        mitm_addon.tcp_start(flow)
        assert server.error == "ephemeral egress denied"
        mitm_addon.server_connect(ServerConnectionHookData(server, client))

    assert server.error == "ephemeral egress denied"
    assert server.address == address
    assert not upstream_destination_binding.has_server_binding(server)
    assert owner.unregister(_IDENTITY)["egress"] == {
        "requests": [],
        "requestsTruncated": False,
        "deniedCount": 1,
    }


@pytest.mark.parametrize("alpn", [b"http/1.1", b"h2"])
async def test_native_http_decides_before_acquiring_an_upstream(
    tmp_path: Path,
    owner: ephemeral_registry.EphemeralRegistry,
    alpn: bytes,
) -> None:
    owner.register(_registration())
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), mitm_addon) as addon_context,
    ):
        for path, allowed in [("/v1/usage", True), ("/other", False)]:
            if alpn == b"h2":
                stream, head = start_http2_request(
                    addon_context, method="GET", path=path, host=_HOST, end_stream=True
                )
                initial: list[commands.Command] = [head]
            else:
                client, stream = start_http_layer(
                    addon_context,
                    alpn=alpn,
                    host=_HOST,
                    server_host="203.0.113.10",
                    mode=HTTPMode.transparent,
                )
                wire = f"GET {path} HTTP/1.1\r\nHost: {_HOST}\r\n\r\n".encode()
                initial = list(stream.handle_event(events.DataReceived(client, wire)))
                [head] = [item for item in initial if isinstance(item, HttpRequestHeadersHook)]
            head.flow.client_conn.timestamp_tls_setup = 1.0
            await addon_context.master.addons.invoke_addon(mitm_addon, head)
            step = list(stream.handle_event(events.HookCompleted(head, None)))
            assert all(not isinstance(item, commands.OpenConnection) for item in initial + step)
            if not allowed:
                assert head.flow.response is not None
                assert head.flow.response.status_code == 403
                continue
            [request] = [item for item in step if isinstance(item, HttpRequestHook)]
            assert head.flow.response is None
            await addon_context.master.addons.invoke_addon(mitm_addon, request)
            outgoing = list(stream.handle_event(events.HookCompleted(request, None)))
            [opening] = [item for item in outgoing if isinstance(item, commands.OpenConnection)]
            assert isinstance(opening.connection, connection.Server)
            assert opening.connection.address == (_HOST, 443)
            assert opening.connection.tls
            assert request.flow.request.headers["authorization"] == "Bearer host-fixture"


async def _complete_hooks(
    addon_context: taddons.context,
    stream: HttpLayer | HttpStream,
    emitted: Iterable[commands.Command],
) -> list[commands.Command]:
    pending = deque(emitted)
    history = []
    while pending:
        command = pending.popleft()
        history.append(command)
        if isinstance(command, commands.StartHook):
            await addon_context.master.addons.invoke_addon(mitm_addon, command)
            pending.extend(stream.handle_event(events.HookCompleted(command, None)))
    return history


@pytest.mark.parametrize("framing", ["oversized", "chunked", "http2-open"])
async def test_native_ephemeral_rejections_complete_at_request_headers(
    tmp_path: Path, owner: ephemeral_registry.EphemeralRegistry, framing: str
) -> None:
    owner.register(_registration(methods=["POST"]))
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), mitm_addon) as addon_context,
    ):
        if framing == "http2-open":
            stream, head = start_http2_request(
                addon_context, method="POST", path="/v1/usage", host=_HOST, end_stream=False
            )
            initial: list[commands.Command] = [head]
        else:
            client, stream = start_http_layer(
                addon_context, alpn=b"http/1.1", host=_HOST, mode=HTTPMode.transparent
            )
            body_header = (
                f"Content-Length: {mitm_addon._MAX_EPHEMERAL_REQUEST_BODY_BYTES + 1}"
                if framing == "oversized"
                else "Transfer-Encoding: chunked"
            )
            wire = (
                f"POST /v1/usage HTTP/1.1\r\nHost: {_HOST}\r\n"
                f"Expect: 100-continue\r\n{body_header}\r\n\r\n"
            ).encode()
            initial = list(stream.handle_event(events.DataReceived(client, wire)))
            [head] = [command for command in initial if isinstance(command, HttpRequestHeadersHook)]
        flow = head.flow
        flow.client_conn.timestamp_tls_setup = 1.0
        history = await _complete_hooks(addon_context, stream, initial)
        assert flow.response is not None
        assert flow.response.status_code == 403
        assert flow.response.json() == {
            "error": "ephemeral_denied",
            "reason": (
                "request_body_too_large"
                if framing == "oversized"
                else "request_body_length_required"
            ),
        }
        assert flow.request.raw_content is None
        assert "Authorization" not in flow.request.headers
        assert not any(
            isinstance(command, (HttpRequestHook, commands.OpenConnection)) for command in history
        )
        wire = b"".join(
            command.data
            for command in history
            if isinstance(command, commands.SendData) and command.connection is flow.client_conn
        )
        assert wire
        if framing != "http2-open":
            assert wire.startswith(b"HTTP/1.1 403")

    assert owner.unregister(_IDENTITY)["egress"] == {
        "requests": [],
        "requestsTruncated": False,
        "deniedCount": 1,
    }


@pytest.mark.parametrize(
    ("limit_name", "limit"),
    [("_MAX_EPHEMERAL_ADMITTED_REQUESTS", 1), ("_MAX_EPHEMERAL_ADMITTED_BODY_BYTES", 4)],
    ids=["count", "bytes"],
)
@pytest.mark.parametrize("disconnect", [False, True], ids=["response", "disconnect"])
async def test_native_ephemeral_body_budget_recovers_on_terminal_hooks(
    tmp_path: Path,
    owner: ephemeral_registry.EphemeralRegistry,
    monkeypatch: pytest.MonkeyPatch,
    limit_name: str,
    limit: int,
    disconnect: bool,
) -> None:
    monkeypatch.setattr(mitm_addon, limit_name, limit)
    owner.register(_registration(methods=["POST"]))
    peer_closed = RequestProtocolError(1, "client closed", ErrorCode.CLIENT_DISCONNECTED)
    with (
        patch.object(mitm_addon, "__file__", str(tmp_path / "mitm_addon.py")),
        taddons.context(Proxyserver(), mitm_addon) as addon_context,
    ):

        async def start_upload() -> HttpStream:
            client, http_layer = start_http_layer(
                addon_context, alpn=b"http/1.1", host=_HOST, mode=HTTPMode.transparent
            )
            client.timestamp_tls_setup = 1.0
            stream = HttpStream(http_layer.context.fork(), 1)
            list(stream.handle_event(events.Start()))
            request = tutils.treq(
                scheme=b"https",
                method=b"POST",
                host=_HOST.encode(),
                port=443,
                path=b"/v1/usage",
                headers=http.Headers(host=_HOST, content_length="4"),
                content=None,
            )
            await _complete_hooks(
                addon_context,
                stream,
                stream.handle_event(RequestHeaders(1, request, end_stream=False)),
            )
            return stream

        admitted = await start_upload()
        assert admitted.flow.response is None
        # More than one data event arrives before authorization and forwarding.
        assert not list(admitted.handle_event(RequestData(1, b"te")))
        assert admitted.flow.request.raw_content is None
        rejected = await start_upload()
        assert rejected.flow.response is not None
        assert rejected.flow.response.json()["reason"] == "request_body_admission_saturated"

        if disconnect:
            await _complete_hooks(addon_context, admitted, admitted.handle_event(peer_closed))
        else:
            assert not list(admitted.handle_event(RequestData(1, b"st")))
            outgoing = await _complete_hooks(
                addon_context, admitted, admitted.handle_event(RequestEndOfMessage(1))
            )
            [acquisition] = [
                command for command in outgoing if isinstance(command, GetHttpConnection)
            ]
            assert acquisition.address == (_HOST, 443)
            sent = list(
                admitted.handle_event(
                    GetHttpConnectionCompleted(acquisition, (admitted.flow.server_conn, None))
                )
            )
            assert [
                command.event.data
                for command in sent
                if isinstance(command, SendHttp) and isinstance(command.event, RequestData)
            ] == [b"test"]
            while_awaiting_response = await start_upload()
            assert while_awaiting_response.flow.response is not None
            assert while_awaiting_response.flow.response.json()["reason"] == (
                "request_body_admission_saturated"
            )
            await _complete_hooks(
                addon_context,
                admitted,
                admitted.handle_event(ResponseHeaders(1, http.Response.make(200), end_stream=True)),
            )
            await _complete_hooks(
                addon_context, admitted, admitted.handle_event(ResponseEndOfMessage(1))
            )

        replacement = await start_upload()
        assert replacement.flow.response is None
        await _complete_hooks(addon_context, replacement, replacement.handle_event(peer_closed))


async def test_egress_observations_are_bounded_and_keep_connect_failures(
    owner: ephemeral_registry.EphemeralRegistry,
    real_flow,
    mitm_ctx,
) -> None:
    owner.register(_registration())
    with mitm_ctx():
        for index in range(34):
            flow = real_flow(
                client_ip=CLIENT_IP,
                host=_HOST,
                path=f"/v1/usage/{index}?ignore=1",
                with_response=False,
            )
            flow.client_conn.timestamp_tls_setup = 1.0
            flow.server_conn.state = connection.ConnectionState.CLOSED
            await mitm_addon.request(flow)
            assert request_classification.EPHEMERAL_FLOW in flow.metadata
            flow.error = Error("connect failed")
            assert mitm_addon.error(flow) is None
    summary = owner.unregister(_IDENTITY)["egress"]
    assert isinstance(summary, dict)
    assert summary["requestsTruncated"]
    assert summary["deniedCount"] == 0
    assert summary["requests"] == [
        {"host": _HOST, "method": "GET", "path": f"/v1/usage/{index}", "status": None}
        for index in range(32)
    ]


def test_rule_without_path_prefixes_or_exact_paths_is_rejected(
    tmp_path: Path, owner: ephemeral_registry.EphemeralRegistry
) -> None:
    rule = {k: v for k, v in _RULE.items() if k != "pathPrefixes"}
    params = _IDENTITY | {"ttlMs": 1000, "egress": {"rules": [rule]}}
    with running_control_server(
        runner_control.ControlServer(tmp_path, "generation-1", ephemeral_owner=owner)
    ):
        actual = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.register", "params": params},
        )
    assert actual["code"] == "invalid_request"
    assert owner.lookup(CLIENT_IP) is None


async def test_exact_paths_enforce_literal_path_and_strip_conflicting_headers(
    owner: ephemeral_registry.EphemeralRegistry,
    real_flow,
    headers,
    mitm_ctx,
) -> None:
    owner.register(
        _IDENTITY
        | {
            "ttlMs": 1000,
            "egress": {
                "rules": [
                    {
                        "scheme": "https",
                        "host": "chatgpt.com",
                        "methods": ["GET"],
                        "exactPaths": ["/backend-api/wham/usage"],
                        "injectHeaders": {
                            "Authorization": "Bearer real-token",
                            "ChatGPT-Account-Id": "acct-real",
                        },
                        "stripHeaders": ["Cookie"],
                    },
                    {
                        "scheme": "https",
                        "host": "chatgpt.com",
                        "methods": ["GET"],
                        "exactPaths": ["/backend-api/wham/rate-limit-reset-credits"],
                        "injectHeaders": {
                            "Authorization": "Bearer real-token",
                            "ChatGPT-Account-Id": "acct-real",
                        },
                        "stripHeaders": ["Cookie"],
                    },
                ]
            },
        }
    )

    with mitm_ctx():
        allowed = real_flow(
            client_ip=CLIENT_IP,
            host="203.0.113.10",
            sni="chatgpt.com",
            path="/backend-api/wham/usage?foo=1",
            request_body=b"",
            request_headers=headers(
                ("Host", "chatgpt.com"),
                ("Content-Length", "0"),
                ("Authorization", "Bearer guest-spoof"),
                ("ChatGPT-Account-Id", "acct-guest"),
                ("Cookie", "session=guest"),
            ),
            with_response=False,
        )
        allowed.client_conn.timestamp_tls_setup = 1.0
        allowed.server_conn.state = connection.ConnectionState.CLOSED
        assert mitm_addon.requestheaders(allowed) is None
        await mitm_addon.request(allowed)
        assert allowed.response is None
        assert allowed.request.headers.get_all("Authorization") == ["Bearer real-token"]
        assert allowed.request.headers.get_all("ChatGPT-Account-Id") == ["acct-real"]
        assert "Cookie" not in allowed.request.headers
        allowed.response = http.Response.make(200)
        mitm_addon.responseheaders(allowed)
        assert allowed.response.stream is True
        assert mitm_addon.response(allowed) is None

        denied_cases = [
            ("chatgpt.com", "GET", "/backend-api/wham/usage/foo"),
            ("chatgpt.com", "GET", "/backend-api/wham/usage:bar"),
            ("chatgpt.com", "GET", "/backend-api/wham/rate-limit-reset-credits/consume"),
            ("chatgpt.com", "POST", "/backend-api/wham/rate-limit-reset-credits/consume"),
            ("chatgpt.com", "POST", "/backend-api/wham/usage"),
            ("auth.openai.com", "GET", "/backend-api/wham/usage"),
        ]
        for host, method, path in denied_cases:
            denied = real_flow(
                client_ip=CLIENT_IP,
                host=host,
                sni=host,
                method=method,
                path=path,
                request_body=b"",
                request_headers=headers(("Host", host), ("Content-Length", "0")),
                with_response=False,
            )
            denied.client_conn.timestamp_tls_setup = 1.0
            assert mitm_addon.requestheaders(denied) is None
            await mitm_addon.request(denied)
            assert denied.response is not None
            assert denied.response.status_code == 403
            assert denied.response.json()["reason"] == "egress_denied"
            assert "Authorization" not in denied.request.headers
            assert "ChatGPT-Account-Id" not in denied.request.headers

    summary = owner.unregister(_IDENTITY)["egress"]
    assert summary == {
        "requests": [
            {
                "host": "chatgpt.com",
                "method": "GET",
                "path": "/backend-api/wham/usage",
                "status": 200,
            }
        ],
        "requestsTruncated": False,
        "deniedCount": 6,
    }


@pytest.mark.parametrize(
    ("status", "retry_after_headers", "expected_seconds"),
    [
        (429, [("Retry-After", "0")], 0),
        (429, [("Retry-After", "120")], 120),
        (503, [("Retry-After", "86400")], 86400),
        (429, [("Retry-After", "86401")], None),
        (429, [("Retry-After", "-5")], None),
        (429, [("Retry-After", "1.5")], None),
        (429, [("Retry-After", "invalid")], None),
        (429, [("Retry-After", "60"), ("Retry-After", "120")], None),
        (200, [("Retry-After", "60")], None),
        (401, [("Retry-After", "60")], None),
        (429, [("Retry-After", "Wed, 21 Oct 2026 00:02:00 GMT")], 120),
        (429, [("Retry-After", "Wednesday, 21-Oct-26 00:01:30 GMT")], 90),
        (429, [("Retry-After", "Wed Oct 21 00:00:45 2026")], 45),
        (429, [("Retry-After", "Tue, 21 Oct 2026 00:02:00 GMT")], None),
        (429, [("Retry-After", "Wed, 21 Oct 2026 00:00:00 GMT")], 0),
        (429, [("Retry-After", "Wed, 21 Oct 2026 00:00:00 UTC")], None),
        (429, [("Retry-After", "Tue, 20 Oct 2026 23:59:59 GMT")], None),
    ],
)
async def test_ephemeral_observation_records_bounded_retry_after_seconds(
    owner: ephemeral_registry.EphemeralRegistry,
    real_flow,
    headers,
    mitm_ctx,
    monkeypatch: pytest.MonkeyPatch,
    status: int,
    retry_after_headers: list[tuple[str, str]],
    expected_seconds: int | None,
) -> None:
    # 2026-10-21T00:00:00Z = 1792540800.0
    fixed_epoch = 1792540800.0
    monkeypatch.setattr(
        ephemeral_registry,
        "time",
        SimpleNamespace(monotonic=lambda: 10.0, time=lambda: fixed_epoch),
    )
    owner.register(
        _IDENTITY
        | {
            "ttlMs": 1000,
            "egress": {
                "rules": [
                    {
                        "scheme": "https",
                        "host": _HOST,
                        "methods": ["GET"],
                        "exactPaths": ["/v1/credits"],
                    }
                ]
            },
        }
    )
    flow = real_flow(
        client_ip=CLIENT_IP,
        host="203.0.113.10",
        sni=_HOST,
        path="/v1/credits",
        request_body=b"",
        request_headers=headers(("Host", _HOST), ("Content-Length", "0")),
        with_response=False,
    )
    flow.client_conn.timestamp_tls_setup = 1.0
    flow.server_conn.state = connection.ConnectionState.CLOSED
    with mitm_ctx():
        assert mitm_addon.requestheaders(flow) is None
        await mitm_addon.request(flow)
        assert flow.response is None
        flow.response = http.Response.make(status, b"", headers(*retry_after_headers))
        mitm_addon.responseheaders(flow)
        assert mitm_addon.response(flow) is None
    expected_entry: dict[str, object] = {
        "host": _HOST,
        "method": "GET",
        "path": "/v1/credits",
        "status": status,
    }
    if expected_seconds is not None:
        expected_entry["retryAfterSeconds"] = expected_seconds
    assert owner.unregister(_IDENTITY)["egress"] == {
        "requests": [expected_entry],
        "requestsTruncated": False,
        "deniedCount": 0,
    }


def test_unknown_observation_token_is_rejected_on_control_socket(
    tmp_path: Path, owner: ephemeral_registry.EphemeralRegistry
) -> None:
    params = _IDENTITY | {
        "ttlMs": 1000,
        "egress": {"rules": [_RULE], "observationToken": "vm0_sub_usage_legacy"},
    }
    with running_control_server(
        runner_control.ControlServer(tmp_path, "generation-1", ephemeral_owner=owner)
    ):
        actual = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.register", "params": params},
        )
    assert actual["code"] == "invalid_request"
    assert owner.lookup(CLIENT_IP) is None


async def test_ephemeral_capture_response_body_opt_in_streams_identity_gzip_br_and_zstd(
    owner: ephemeral_registry.EphemeralRegistry,
    real_flow,
    headers,
    mitm_ctx,
) -> None:
    owner.register(
        _IDENTITY
        | {
            "ttlMs": 1000,
            "egress": {
                "rules": [
                    {
                        "scheme": "https",
                        "host": "chatgpt.com",
                        "methods": ["GET"],
                        "exactPaths": ["/backend-api/wham/usage"],
                        "captureResponseBody": True,
                    },
                    {
                        "scheme": "https",
                        "host": "chatgpt.com",
                        "methods": ["GET"],
                        "exactPaths": ["/backend-api/wham/rate-limit-reset-credits"],
                        "captureResponseBody": False,
                    },
                ],
            },
        }
    )

    def _make_ephemeral_flow(path: str):
        flow = real_flow(
            client_ip=CLIENT_IP,
            host="203.0.113.10",
            sni="chatgpt.com",
            path=path,
            request_body=b"",
            request_headers=headers(("Host", "chatgpt.com"), ("Content-Length", "0")),
            with_response=False,
        )
        flow.client_conn.timestamp_tls_setup = 1.0
        flow.server_conn.state = connection.ConnectionState.CLOSED
        return flow

    chunked_body = b'{"plan_type":"pro","rate_limit":{"primary_window":{"used_percent":25}}}'
    buffered_body = b'{"plan_type":"plus"}'
    gzip_text = '{"plan_type":"team","encoding":"gzip"}'
    br_text = '{"plan_type":"team","encoding":"br"}'
    zstd_text = '{"plan_type":"team","encoding":"zstd"}'

    with mitm_ctx():
        # 1. Opt-out rule keeps response.stream=True and omits responseBody fields.
        opt_out = _make_ephemeral_flow("/backend-api/wham/rate-limit-reset-credits")
        assert mitm_addon.requestheaders(opt_out) is None
        await mitm_addon.request(opt_out)
        opt_out.response = http.Response.make(200, b'{"credits":[]}')
        mitm_addon.responseheaders(opt_out)
        assert opt_out.response.stream is True
        assert mitm_addon.response(opt_out) is None

        # 2. Chunked identity response streams untouched chunks and captures UTF-8 synchronously.
        chunked = _make_ephemeral_flow("/backend-api/wham/usage")
        assert mitm_addon.requestheaders(chunked) is None
        await mitm_addon.request(chunked)
        chunked.response = http.Response.make(200, b"", headers(("Transfer-Encoding", "chunked")))
        chunked.response.headers.pop("content-length", None)
        mitm_addon.responseheaders(chunked)
        assert callable(chunked.response.stream)
        assert chunked.response.stream(chunked_body[:20]) == chunked_body[:20]
        assert chunked.response.stream(chunked_body[20:]) == chunked_body[20:]
        assert chunked.response.stream(b"") == b""
        assert mitm_addon.response(chunked) is None

        # 3. Buffered (non-streamed) response falls back to raw_content decoding on response().
        buffered = _make_ephemeral_flow("/backend-api/wham/usage")
        assert mitm_addon.requestheaders(buffered) is None
        await mitm_addon.request(buffered)
        buffered.response = http.Response.make(200, buffered_body)
        mitm_addon.responseheaders(buffered)
        assert callable(buffered.response.stream)
        assert mitm_addon.response(buffered) is None

        # 4. Gzip, brotli, and zstd streamed responses decode cleanly.
        for encoding, encoded in (
            ("gzip", gzip.compress(gzip_text.encode("utf-8"))),
            ("br", brotli.compress(br_text.encode("utf-8"))),
            ("zstd", zstd.compress(zstd_text.encode("utf-8"))),
        ):
            flow = _make_ephemeral_flow("/backend-api/wham/usage")
            assert mitm_addon.requestheaders(flow) is None
            await mitm_addon.request(flow)
            flow.response = http.Response.make(
                200, b"", headers(("Content-Encoding", encoding), ("Transfer-Encoding", "chunked"))
            )
            flow.response.headers.pop("content-length", None)
            mitm_addon.responseheaders(flow)
            assert callable(flow.response.stream)
            mid = max(1, len(encoded) // 2)
            assert flow.response.stream(encoded[:mid]) == encoded[:mid]
            assert flow.response.stream(encoded[mid:]) == encoded[mid:]
            assert flow.response.stream(b"") == b""
            assert mitm_addon.response(flow) is None

    summary = owner.unregister(_IDENTITY)["egress"]
    assert summary == {
        "requests": [
            {
                "host": "chatgpt.com",
                "method": "GET",
                "path": "/backend-api/wham/rate-limit-reset-credits",
                "status": 200,
            },
            {
                "host": "chatgpt.com",
                "method": "GET",
                "path": "/backend-api/wham/usage",
                "status": 200,
                "responseBody": chunked_body.decode("utf-8"),
            },
            {
                "host": "chatgpt.com",
                "method": "GET",
                "path": "/backend-api/wham/usage",
                "status": 200,
                "responseBody": buffered_body.decode("utf-8"),
            },
            {
                "host": "chatgpt.com",
                "method": "GET",
                "path": "/backend-api/wham/usage",
                "status": 200,
                "responseBody": gzip_text,
            },
            {
                "host": "chatgpt.com",
                "method": "GET",
                "path": "/backend-api/wham/usage",
                "status": 200,
                "responseBody": br_text,
            },
            {
                "host": "chatgpt.com",
                "method": "GET",
                "path": "/backend-api/wham/usage",
                "status": 200,
                "responseBody": zstd_text,
            },
        ],
        "requestsTruncated": False,
        "deniedCount": 0,
    }


async def test_ephemeral_capture_response_body_truncation_and_post_eof(
    owner: ephemeral_registry.EphemeralRegistry,
    real_flow,
    headers,
    mitm_ctx,
) -> None:
    owner.register(
        _IDENTITY
        | {
            "ttlMs": 1000,
            "egress": {
                "rules": [
                    {
                        "scheme": "https",
                        "host": "chatgpt.com",
                        "methods": ["GET"],
                        "exactPaths": ["/backend-api/wham/usage"],
                        "captureResponseBody": True,
                    }
                ],
            },
        }
    )

    async def _admit():
        flow = real_flow(
            client_ip=CLIENT_IP,
            host="203.0.113.10",
            sni="chatgpt.com",
            path="/backend-api/wham/usage",
            request_body=b"",
            request_headers=headers(("Host", "chatgpt.com"), ("Content-Length", "0")),
            with_response=False,
        )
        flow.client_conn.timestamp_tls_setup = 1.0
        flow.server_conn.state = connection.ConnectionState.CLOSED
        assert mitm_addon.requestheaders(flow) is None
        await mitm_addon.request(flow)
        return flow

    oversized_plain = b"x" * (ephemeral_registry.MAX_RESPONSE_BODY_BYTES + 1)

    with mitm_ctx():
        # 1. Oversized identity Content-Length (> 16 KiB) skips callback and marks truncated.
        over_cl = await _admit()
        over_cl.response = http.Response.make(200, b"")
        over_cl.response.headers["Content-Length"] = str(len(oversized_plain))
        mitm_addon.responseheaders(over_cl)
        assert over_cl.response.stream is True
        assert mitm_addon.response(over_cl) is None

        # 2. Oversized compressed Content-Length (> 64 KiB) marks truncated.
        over_raw = await _admit()
        over_raw.response = http.Response.make(200, b"", headers(("Content-Encoding", "gzip")))
        over_raw.response.headers["Content-Length"] = str(64 * 1024 + 1)
        mitm_addon.responseheaders(over_raw)
        assert over_raw.response.stream is True
        assert mitm_addon.response(over_raw) is None

        # 3. Gzip decompression bomb (small wire size, decoded > 16 KiB) marks truncated.
        gzip_bomb = gzip.compress(oversized_plain)
        assert len(gzip_bomb) < ephemeral_registry.MAX_RESPONSE_BODY_BYTES
        f_gzip_bomb = await _admit()
        f_gzip_bomb.response = http.Response.make(
            200, b"", headers(("Content-Encoding", "gzip"), ("Transfer-Encoding", "chunked"))
        )
        f_gzip_bomb.response.headers.pop("content-length", None)
        mitm_addon.responseheaders(f_gzip_bomb)
        assert callable(f_gzip_bomb.response.stream)
        f_gzip_bomb.response.stream(gzip_bomb)
        f_gzip_bomb.response.stream(b"")
        assert mitm_addon.response(f_gzip_bomb) is None

        # 4. Zstd decompression bomb marks truncated.
        zstd_bomb = zstd.compress(oversized_plain)
        f_zstd_bomb = await _admit()
        f_zstd_bomb.response = http.Response.make(
            200, b"", headers(("Content-Encoding", "zstd"), ("Transfer-Encoding", "chunked"))
        )
        f_zstd_bomb.response.headers.pop("content-length", None)
        mitm_addon.responseheaders(f_zstd_bomb)
        assert callable(f_zstd_bomb.response.stream)
        f_zstd_bomb.response.stream(zstd_bomb)
        f_zstd_bomb.response.stream(b"")
        assert mitm_addon.response(f_zstd_bomb) is None

        # 5. Invalid UTF-8 bytes mark truncated.
        bad_utf8 = await _admit()
        bad_utf8.response = http.Response.make(200, b"\xff\xfe")
        mitm_addon.responseheaders(bad_utf8)
        assert mitm_addon.response(bad_utf8) is None

        # 6. Unsupported Content-Encoding marks truncated.
        bad_enc = await _admit()
        bad_enc.response = http.Response.make(200, b"{}")
        bad_enc.response.headers["Content-Encoding"] = "unsupported-codec"
        mitm_addon.responseheaders(bad_enc)
        assert bad_enc.response.stream is True
        assert mitm_addon.response(bad_enc) is None

        # 7. Mid-stream error BEFORE EOF marks truncated without returning partial bytes.
        mid_err = await _admit()
        mid_err.response = http.Response.make(200, b"", headers(("Transfer-Encoding", "chunked")))
        mid_err.response.headers.pop("content-length", None)
        mitm_addon.responseheaders(mid_err)
        assert callable(mid_err.response.stream)
        mid_err.response.stream(b'{"partial":')
        mid_err.error = Error("reset by peer")
        assert mitm_addon.error(mid_err) is None

        # 8. Late client disconnect AFTER upstream EOF still commits complete captured body.
        post_eof = await _admit()
        post_eof.response = http.Response.make(200, b"", headers(("Transfer-Encoding", "chunked")))
        post_eof.response.headers.pop("content-length", None)
        mitm_addon.responseheaders(post_eof)
        assert callable(post_eof.response.stream)
        post_eof.response.stream(b'{"complete":true}')
        post_eof.response.stream(b"")
        post_eof.error = Error("client closed after EOF")
        assert mitm_addon.error(post_eof) is None

    summary = owner.unregister(_IDENTITY)["egress"]
    assert isinstance(summary, dict)
    assert summary["requestsTruncated"] is False
    assert summary["deniedCount"] == 0
    requests = summary["requests"]
    assert isinstance(requests, list)
    assert len(requests) == 8
    for entry in requests[:7]:
        assert "responseBody" not in entry
        assert entry["responseBodyTruncated"] is True
    assert requests[7] == {
        "host": "chatgpt.com",
        "method": "GET",
        "path": "/backend-api/wham/usage",
        "status": 200,
        "responseBody": '{"complete":true}',
    }


def test_ephemeral_capture_response_body_enforces_cumulative_and_control_frame_budgets(
    tmp_path: Path, owner: ephemeral_registry.EphemeralRegistry
) -> None:
    params = _IDENTITY | {
        "ttlMs": 1000,
        "egress": {
            "rules": [
                {
                    "scheme": "https",
                    "host": "chatgpt.com",
                    "methods": ["GET"],
                    "exactPaths": ["/backend-api/wham/usage"],
                    "captureResponseBody": True,
                }
            ]
        },
    }
    with running_control_server(
        runner_control.ControlServer(tmp_path, "generation-1", ephemeral_owner=owner)
    ):
        reg_resp = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.register", "params": params},
        )
        assert reg_resp["type"] == "result"
        assert reg_resp["data"] == {"registered": True, **_IDENTITY}
        entry = owner.lookup(CLIENT_IP)
        assert entry is not None

        # Two ~15 KiB ASCII bodies fit inside the 32 KiB cumulative JSON budget;
        # a third ~15 KiB body overflows and is marked responseBodyTruncated.
        body_15k = "a" * (15 * 1024)
        for _ in range(3):
            ok, idx = owner.admit(entry, "chatgpt.com", "GET", "/backend-api/wham/usage")
            assert ok
            assert idx is not None
            owner.finish(
                CLIENT_IP,
                entry.registration,
                idx,
                200,
                response_body=body_15k,
            )

        # Unicode body whose UTF-8 length is <= 16 KiB but ASCII JSON (\uXXXX)
        # exceeds remaining cumulative budget is also safely rejected as truncated.
        ok, idx = owner.admit(entry, "chatgpt.com", "GET", "/backend-api/wham/usage")
        assert ok
        assert idx is not None
        owner.finish(
            CLIENT_IP,
            entry.registration,
            idx,
            200,
            response_body="\u4e2d" * 1000,
        )

        # Unregister over the real control socket must fit within runner_control's 64 KiB frame cap.
        unreg = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.unregister", "params": _IDENTITY},
        )
    assert unreg["type"] == "result"
    unreg_data = unreg["data"]
    assert isinstance(unreg_data, dict)
    egress = unreg_data["egress"]
    assert isinstance(egress, dict)
    requests = egress["requests"]
    assert isinstance(requests, list)
    assert len(requests) == 4
    assert requests[0]["responseBody"] == body_15k
    assert "responseBodyTruncated" not in requests[0]
    assert requests[1]["responseBody"] == body_15k
    assert "responseBodyTruncated" not in requests[1]
    assert "responseBody" not in requests[2]
    assert requests[2]["responseBodyTruncated"] is True
    assert "responseBody" not in requests[3]
    assert requests[3]["responseBodyTruncated"] is True


def test_ephemeral_admit_and_inflight_finish_stay_within_control_frame_limit(
    tmp_path: Path, owner: ephemeral_registry.EphemeralRegistry
) -> None:
    long_host = ".".join(["a" * 60, "b" * 60, "c" * 60, "d" * 60, "example"])
    assert len(long_host) == 251
    long_path = "/v1/usage/" + ("p" * 1014)
    assert len(long_path) == 1024
    params = _IDENTITY | {
        "ttlMs": 1000,
        "egress": {
            "rules": [
                {
                    "scheme": "https",
                    "host": long_host,
                    "methods": ["GET"],
                    "pathPrefixes": ["/v1/usage"],
                    "captureResponseBody": True,
                }
            ]
        },
    }
    with running_control_server(
        runner_control.ControlServer(tmp_path, "generation-1", ephemeral_owner=owner)
    ):
        reg_resp = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.register", "params": params},
        )
        assert reg_resp["type"] == "result"
        entry = owner.lookup(CLIENT_IP)
        assert entry is not None

        # Finish two 15 KiB bodies (~30 KiB), then admit long-host/long-path
        # concurrent in-flight requests until the 56 KiB projected frame budget
        # truncates admission (well before runner_control's 64 KiB frame cap).
        body_15k = "a" * (15 * 1024)
        for _ in range(2):
            ok, idx = owner.admit(entry, long_host, "GET", "/v1/usage")
            assert ok
            assert idx is not None
            owner.finish(CLIENT_IP, entry.registration, idx, 200, response_body=body_15k)

        admitted_long_indices: list[int] = []
        truncated_seen = False
        for _ in range(30):
            ok, idx = owner.admit(entry, long_host, "GET", long_path)
            assert ok
            if idx is None:
                truncated_seen = True
                break
            admitted_long_indices.append(idx)

        assert truncated_seen
        assert admitted_long_indices
        assert len(admitted_long_indices) < 30

        # Once truncated, even a short path must stay truncated to keep chronological prefix order.
        ok, short_idx = owner.admit(entry, long_host, "GET", "/v1/usage")
        assert ok
        assert short_idx is None

        # Finishing all in-flight slots with worst-case non-body fields must still fit
        # inside runner_control's 64 KiB frame cap and succeed over the real control socket.
        for idx in admitted_long_indices:
            owner.finish(
                CLIENT_IP,
                entry.registration,
                idx,
                429,
                retry_after_seconds=86400,
                response_body_truncated=True,
            )

        unreg = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.unregister", "params": _IDENTITY},
        )
    assert unreg["type"] == "result"
    unreg_data = unreg["data"]
    assert isinstance(unreg_data, dict)
    egress = unreg_data["egress"]
    assert isinstance(egress, dict)
    assert egress["requestsTruncated"] is True
    requests = egress["requests"]
    assert isinstance(requests, list)
    assert len(requests) == 2 + len(admitted_long_indices)
    assert requests[0]["responseBody"] == body_15k
    assert requests[1]["responseBody"] == body_15k
    for item in requests[2:]:
        assert item["path"] == long_path
        assert item["retryAfterSeconds"] == 86400
        assert item["responseBodyTruncated"] is True


def test_ephemeral_finish_reserves_inflight_overhead_before_attaching_body(
    tmp_path: Path, owner: ephemeral_registry.EphemeralRegistry
) -> None:
    long_host = ".".join(["a" * 60, "b" * 60, "c" * 60, "d" * 60, "example"])
    long_path = "/v1/usage/" + ("q" * 1014)
    params = _IDENTITY | {
        "ttlMs": 1000,
        "egress": {
            "rules": [
                {
                    "scheme": "https",
                    "host": long_host,
                    "methods": ["GET"],
                    "pathPrefixes": ["/v1/usage"],
                    "captureResponseBody": True,
                }
            ]
        },
    }
    with running_control_server(
        runner_control.ControlServer(tmp_path, "generation-1", ephemeral_owner=owner)
    ):
        reg_resp = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.register", "params": params},
        )
        assert reg_resp["type"] == "result"
        entry = owner.lookup(CLIENT_IP)
        assert entry is not None

        # Admit 30 long in-flight requests (~42 KiB projected with 64 B finish reserve each),
        # then finish one request with a 15 KiB body: raw serialized JSON would barely cross
        # or stay near 56 KiB, but projected size with 29 pending slots exceeds 56 KiB so the
        # body is marked truncated, preserving room for all pending slots' finish fields.
        inflight: list[int] = []
        for _ in range(30):
            ok, idx = owner.admit(entry, long_host, "GET", long_path)
            assert ok
            assert idx is not None
            inflight.append(idx)

        ok, body_idx = owner.admit(entry, long_host, "GET", "/v1/usage")
        assert ok
        assert body_idx is not None
        owner.finish(
            CLIENT_IP,
            entry.registration,
            body_idx,
            200,
            response_body="b" * (15 * 1024),
        )

        for idx in inflight:
            owner.finish(
                CLIENT_IP,
                entry.registration,
                idx,
                503,
                retry_after_seconds=86400,
                response_body_truncated=True,
            )

        unreg = exchange(
            tmp_path,
            status_request() | {"method": "ephemeral.unregister", "params": _IDENTITY},
        )
    assert unreg["type"] == "result"
    unreg_data = unreg["data"]
    assert isinstance(unreg_data, dict)
    egress = unreg_data["egress"]
    assert isinstance(egress, dict)
    assert egress["requestsTruncated"] is False
    requests = egress["requests"]
    assert isinstance(requests, list)
    assert len(requests) == 31
    assert "responseBody" not in requests[body_idx]
    assert requests[body_idx]["responseBodyTruncated"] is True
