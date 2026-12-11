"""Native transparent startup with the Runner's eager launch semantics."""

import ssl
from collections import deque
from collections.abc import AsyncIterator
from pathlib import Path
from uuid import uuid4

import pytest
from mitmproxy import connection, options
from mitmproxy.addons.proxyserver import Proxyserver
from mitmproxy.addons.script import ScriptLoader
from mitmproxy.proxy import commands, events, layer, server_hooks
from mitmproxy.proxy.context import Context
from mitmproxy.proxy.layers.http._hooks import HttpRequestHook
from mitmproxy.proxy.mode_servers import TransparentInstance
from mitmproxy.tools.dump import DumpMaster

import ephemeral_registry
import mitm_addon
from tests.mitmproxy_http_framing_helpers import CLIENT_IP

_HOST = "api.example.com"
_DESTINATION = ("203.0.113.10", 443)
_AUTHORIZED_PATH = "/v1/usage"


@pytest.fixture
async def managed_proxy(tmp_path: Path, registry_file: Path) -> AsyncIterator[DumpMaster]:
    opts = options.Options(mode=["transparent"], upstream_cert=False, server=False)
    master = DumpMaster(opts, with_termlog=False, with_dumper=False)
    opts.update(confdir=str(tmp_path / "ca"))
    opts.set(
        f"okou_proxy_registry_path={registry_file}",
        f"okou_builtin_firewall_catalog_cache_path={tmp_path / 'catalog.json'}",
        defer=True,
    )
    await master.running()
    try:
        opts.update(scripts=[mitm_addon.__file__])
        loader = master.addons.get("scriptloader")
        assert isinstance(loader, ScriptLoader)
        [script] = loader.addons
        # Use the real loader while keeping the native listeners and file watcher idle.
        script.loadscript()
        yield master
    finally:
        opts.update(scripts=[])
        await master.done()


@pytest.fixture
def registered_task(monkeypatch: pytest.MonkeyPatch) -> dict[str, object]:
    owner = ephemeral_registry.EphemeralRegistry()
    monkeypatch.setattr(ephemeral_registry, "registry", owner)
    registration = {
        "taskId": str(uuid4()),
        "clientIp": CLIENT_IP,
        "ttlMs": 60_000,
        "egress": {
            "rules": [
                {
                    "scheme": "https",
                    "host": _HOST,
                    "methods": ["GET"],
                    "pathPrefixes": [_AUTHORIZED_PATH],
                    "injectHeaders": {"Authorization": "Bearer host-fixture"},
                }
            ]
        },
    }
    owner.register(registration)
    return {key: registration[key] for key in ("taskId", "clientIp")}


def _transparent_connection(master: DumpMaster, client_ip: str) -> tuple[Context, layer.Layer]:
    manager = master.addons.get("proxyserver")
    assert isinstance(manager, Proxyserver)
    instance = TransparentInstance.make(master.options.mode[0], manager)
    client = connection.Client(
        peername=(client_ip, 12345),
        sockname=_DESTINATION,
        proxy_mode=instance.mode,
        state=connection.ConnectionState.OPEN,
    )
    context = Context(client, master.options)
    context.server.address = _DESTINATION
    return context, instance.make_top_layer(context)


async def _dispatch(
    master: DumpMaster, proxy: layer.Layer, event: events.Event
) -> list[commands.Command]:
    pending = deque(proxy.handle_event(event))
    history = []
    while pending:
        command = pending.popleft()
        history.append(command)
        if isinstance(command, commands.StartHook):
            await master.addons.handle_lifecycle(command)
            pending.extend(proxy.handle_event(events.HookCompleted(command)))
    return history


def _received(history: list[commands.Command], client: connection.Client) -> bytes:
    return b"".join(
        command.data
        for command in history
        if isinstance(command, commands.SendData) and command.connection is client
    )


async def _client_tls(
    master: DumpMaster, proxy: layer.Layer, client: connection.Client
) -> tuple[ssl.SSLObject, ssl.MemoryBIO, ssl.MemoryBIO]:
    ca_file = Path(master.options.confdir) / "mitmproxy-ca-cert.pem"
    tls = ssl.create_default_context(cafile=str(ca_file))
    tls.set_alpn_protocols(["http/1.1"])
    incoming, outgoing = ssl.MemoryBIO(), ssl.MemoryBIO()
    peer = tls.wrap_bio(incoming, outgoing, server_hostname=_HOST)
    for _ in range(8):
        try:
            peer.do_handshake()
        except ssl.SSLWantReadError:
            complete = False
        else:
            complete = True
        if wire := outgoing.read():
            history = await _dispatch(master, proxy, events.DataReceived(client, wire))
            assert not any(isinstance(command, commands.OpenConnection) for command in history)
            if response := _received(history, client):
                incoming.write(response)
        if complete:
            return peer, incoming, outgoing
    pytest.fail("client TLS handshake did not complete")


@pytest.mark.parametrize("case", ["allowed", "unmatched", "unregistered"])
async def test_ephemeral_https_reaches_policy_before_opening_upstream(
    managed_proxy: DumpMaster, registered_task: dict[str, object], case: str
) -> None:
    context, proxy = _transparent_connection(managed_proxy, CLIENT_IP)
    startup = await _dispatch(managed_proxy, proxy, events.Start())
    assert not any(isinstance(command, commands.OpenConnection) for command in startup)
    if case == "unregistered":
        ephemeral_registry.registry.unregister(registered_task)

    client = context.client
    peer, incoming, outgoing = await _client_tls(managed_proxy, proxy, client)
    path = "/other" if case == "unmatched" else _AUTHORIZED_PATH
    peer.write(f"GET {path} HTTP/1.1\r\nHost: {_HOST}\r\n\r\n".encode())
    history = await _dispatch(managed_proxy, proxy, events.DataReceived(client, outgoing.read()))
    openings = [command for command in history if isinstance(command, commands.OpenConnection)]

    if case == "allowed":
        [opening] = openings
        [request_hook] = [command for command in history if isinstance(command, HttpRequestHook)]
        assert history.index(request_hook) < history.index(opening)
        assert request_hook.flow.request.headers["Authorization"] == "Bearer host-fixture"
        server = opening.connection
        assert isinstance(server, connection.Server)
        assert server.tls
        assert server.address == (_HOST, 443)
        await managed_proxy.addons.handle_lifecycle(
            server_hooks.ServerConnectHook(server_hooks.ServerConnectionHookData(server, client))
        )
        assert server.error is None
    else:
        assert not openings
        incoming.write(_received(history, client))
        assert peer.read().startswith(b"HTTP/1.1 403")


@pytest.mark.parametrize("registration_replaced", [False, True], ids=["current", "replaced"])
async def test_native_start_rejects_non_http_for_an_ephemeral_task(
    managed_proxy: DumpMaster,
    registered_task: dict[str, object],
    registration_replaced: bool,
) -> None:
    context, proxy = _transparent_connection(managed_proxy, CLIENT_IP)
    assert not await _dispatch(managed_proxy, proxy, events.Start())
    owner = ephemeral_registry.registry
    identity: dict[str, object] = registered_task
    if registration_replaced:
        owner.unregister(identity)
        identity = {"taskId": str(uuid4()), "clientIp": CLIENT_IP}
        owner.register({**identity, "ttlMs": 60_000, "egress": {"rules": []}})
    history = await _dispatch(
        managed_proxy, proxy, events.DataReceived(context.client, b"SSH-2.0-test-client\r\n")
    )
    assert not any(isinstance(command, commands.OpenConnection) for command in history)
    assert any(
        isinstance(command, commands.CloseConnection) and command.connection is context.client
        for command in history
    )
    assert owner.unregister(identity)["egress"] == {
        "requests": [],
        "requestsTruncated": False,
        "deniedCount": 0 if registration_replaced else 1,
    }


@pytest.mark.usefixtures("registered_task")
async def test_ordinary_tcp_relays_server_greeting_before_client_data(
    managed_proxy: DumpMaster,
) -> None:
    context, proxy = _transparent_connection(managed_proxy, "10.200.0.1")
    [opening] = await _dispatch(managed_proxy, proxy, events.Start())
    assert isinstance(opening, commands.OpenConnection)
    assert opening.connection is context.server
    await managed_proxy.addons.handle_lifecycle(
        server_hooks.ServerConnectHook(
            server_hooks.ServerConnectionHookData(context.server, context.client)
        )
    )
    assert context.server.error is None
    context.server.state = connection.ConnectionState.OPEN
    context.server.timestamp_start = 1.0
    await _dispatch(managed_proxy, proxy, events.OpenConnectionCompleted(opening, None))
    greeting = b"SSH-2.0-test-server\r\n"
    history = await _dispatch(managed_proxy, proxy, events.DataReceived(context.server, greeting))
    assert _received(history, context.client) == greeting
