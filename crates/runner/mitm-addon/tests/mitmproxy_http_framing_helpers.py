"""Shared HTTP-layer drivers for real mitmproxy framing tests."""

from h2.config import H2Configuration
from h2.connection import H2Connection
from mitmproxy import connection, http
from mitmproxy.proxy import events
from mitmproxy.proxy.context import Context
from mitmproxy.proxy.layers.http import HttpLayer, HTTPMode, HttpStream
from mitmproxy.proxy.layers.http._hooks import HttpRequestHeadersHook
from mitmproxy.test import taddons

CLIENT_IP = "10.200.0.5"
PLACEHOLDER_HOST = "placeholder.example.com"


def start_http_layer(
    addon_context: taddons.context,
    *,
    alpn: bytes,
    host: str = PLACEHOLDER_HOST,
    server_host: str | None = None,
    server_port: int = 443,
    mode: HTTPMode = HTTPMode.regular,
) -> tuple[connection.Client, HttpLayer]:
    client = connection.Client(
        peername=(CLIENT_IP, 12345),
        sockname=("127.0.0.1", 8080),
        state=connection.ConnectionState.OPEN,
        tls=True,
        alpn=alpn,
        sni=host,
    )
    context = Context(client, addon_context.options)
    context.server.address = (server_host or host, server_port)
    if mode is HTTPMode.transparent:
        context.server.tls = True
    http_layer = HttpLayer(context, mode)
    list(http_layer.handle_event(events.Start()))
    return client, http_layer


def start_response_body_stream(
    addon_context: taddons.context,
    flow: http.HTTPFlow,
    *,
    server_state: connection.ConnectionState | None = None,
) -> tuple[Context, HttpStream]:
    """Return the handler context and a native stream ready for the response body."""
    context = Context(flow.client_conn, addon_context.options)
    context.server = flow.server_conn
    if server_state is not None:
        context.server.state = server_state
    stream = HttpStream(context.fork(), 1)
    list(stream.handle_event(events.Start()))
    stream.flow = flow
    stream.client_state = stream.state_done
    stream.server_state = stream.state_stream_response_body
    return context, stream


def start_http2_request(
    addon_context: taddons.context,
    *,
    method: str,
    end_stream: bool,
    regular_headers: tuple[tuple[bytes, bytes], ...] = (),
    host: str = PLACEHOLDER_HOST,
    path: str = "/",
) -> tuple[HttpLayer, HttpRequestHeadersHook]:
    client, http_layer = start_http_layer(addon_context, alpn=b"h2", host=host)

    http2 = H2Connection(H2Configuration(client_side=True, header_encoding=None))
    http2.initiate_connection()
    http2.send_headers(
        1,
        [
            (b":method", method.encode()),
            (b":scheme", b"https"),
            (b":authority", host.encode()),
            (b":path", path.encode()),
            *regular_headers,
        ],
        end_stream=end_stream,
    )
    commands = list(http_layer.handle_event(events.DataReceived(client, http2.data_to_send())))
    request_headers_hook = next(
        command for command in commands if isinstance(command, HttpRequestHeadersHook)
    )
    return http_layer, request_headers_hook
