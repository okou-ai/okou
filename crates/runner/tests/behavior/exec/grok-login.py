"""Exercise the image's native Grok login against an isolated TLS subscription proxy."""

import contextlib
import json
import os
import ssl
import subprocess
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HOST = "cli-chat-proxy.grok.com"
LOGIN = Path("/etc/grok/okou-auth.json")
MARKER = "Bearer OkouModelProviderGrokAccessToken"


class SubscriptionProxy(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_CONNECT(self):
        if self.path != HOST + ":443":
            self.send_error(403)
            return
        self.send_response(200)
        self.end_headers()
        # The CLI can cancel background requests when the prompt completes.
        with contextlib.suppress(ConnectionResetError, BrokenPipeError, ssl.SSLEOFError):
            with self.server.tls.wrap_socket(self.connection, server_side=True) as connection:
                self.request = connection
                self.setup()
                self.handle_one_request()

    def do_GET(self):
        path = self.path.partition("?")[0]
        if path not in ("/v1/user", "/v1/models", "/v1/settings"):
            self.send_error(403)
            return
        self.server.requests.append((path, self.headers.get("Authorization")))
        body = {}
        if path == "/v1/models":
            body = {
                "object": "list",
                "data": [
                    {"id": name, "object": "model", "created": 1, "owned_by": "xai"}
                    for name in ("grok-4.6", "grok-4.7")
                ],
            }
        elif path == "/v1/user":
            body = {"id": self.server.account, "email": self.server.account + "@example.com"}
        self.reply("application/json", json.dumps(body))

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        request = json.loads(body)
        if self.path not in ("/v1/chat/completions", "/v1/responses"):
            self.send_error(403)
            return
        self.server.requests.append((self.path, self.headers.get("Authorization")))
        # The CLI generates a separate session title on its own model.
        if any(
            tool.get("function", tool).get("name") == "read_file"
            for tool in request.get("tools", [])
        ):
            self.server.models.append(request["model"])
        if self.path == "/v1/responses":
            response = {
                "id": "resp_1",
                "created_at": 1700000000,
                "model": request["model"],
                "object": "response",
                "status": "in_progress",
                "output": [],
            }
            events = [
                {"type": "response.created", "response": response},
                {
                    "type": "response.output_text.delta",
                    "delta": self.server.account,
                    "item_id": "msg_1",
                    "output_index": 0,
                    "content_index": 0,
                },
                {
                    "type": "response.completed",
                    "response": {
                        **response,
                        "status": "completed",
                        "output": [
                            {
                                "type": "message",
                                "role": "assistant",
                                "id": "msg_1",
                                "status": "completed",
                                "content": [
                                    {
                                        "type": "output_text",
                                        "text": self.server.account,
                                        "annotations": [],
                                        "logprobs": [],
                                    }
                                ],
                            }
                        ],
                    },
                },
            ]
            for index, event in enumerate(events):
                event["sequence_number"] = index
            self.reply(
                "text/event-stream",
                "".join(
                    f"event: {event['type']}\ndata: {json.dumps(event)}\n\n" for event in events
                ),
            )
            return
        chunk = {
            "id": "chatcmpl-test",
            "object": "chat.completion.chunk",
            "created": 1700000000,
            "model": self.server.model,
            "choices": [
                {
                    "index": 0,
                    "delta": {"role": "assistant", "content": self.server.account},
                    "finish_reason": None,
                }
            ],
        }
        done = {**chunk, "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]}
        self.reply(
            "text/event-stream",
            f"data: {json.dumps(chunk)}\n\ndata: {json.dumps(done)}\n\ndata: [DONE]\n\n",
        )

    def reply(self, mime, text):
        body = text.encode()
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def exercise(root, server, account, model):
    server.account = account
    server.model = model
    server.requests = []
    server.models = []
    proxy = f"http://127.0.0.1:{server.server_port}"
    version = subprocess.check_output(["grok", "--version"], text=True).split()[1]
    env = {
        "HOME": str(root),
        "PATH": os.environ["PATH"],
        "SSL_CERT_FILE": str(root / "cert.pem"),
        "HTTPS_PROXY": proxy,
        "HTTP_PROXY": proxy,
        "GROK_DISABLE_AUTOUPDATER": os.environ["GROK_DISABLE_AUTOUPDATER"],
        "GROK_HOME": str(root / account),
        "GROK_AUTH_PATH": str(LOGIN),
        "GROK_OIDC_CLIENT_ID": f"okou-{version}",
        "GROK_OIDC_ISSUER": "https://auth.x.ai",
        "GROK_CONFIG": json.dumps({"models": {"default": model, "allowed_models": [model]}}),
    }

    def grok(*args):
        return subprocess.check_output(["grok", *args], cwd=root, env=env, text=True, timeout=15)

    mismatch = subprocess.run(
        ["grok", "-p", "ping", "--no-memory"],
        cwd=root,
        env={**env, "GROK_OIDC_CLIENT_ID": "okou-incompatible"},
        capture_output=True,
        timeout=10,
        check=False,
    )
    assert mismatch.returncode != 0 and not server.requests
    assert f"Default model: {model}" in grok("models")
    assert server.requests and server.requests[0][1] == MARKER
    assert grok("-p", "Identify this account", "--no-memory").strip() == account
    assert ("/v1/user", MARKER) in server.requests
    assert all(value == MARKER for _, value in server.requests)
    assert server.models and set(server.models) == {model}
    assert not (root / account / "auth.json").exists()

    # A missing selection must not be silently replaced by the first listed model.
    unavailable = json.dumps({"models": {"default": "missing", "allowed_models": ["missing"]}})
    server.models.clear()
    result = subprocess.run(
        ["grok", "-p", "ping", "--no-memory"],
        cwd=root,
        env={**env, "GROK_CONFIG": unavailable},
        capture_output=True,
        timeout=10,
        check=False,
    )
    assert result.returncode != 0 and not server.models


with (
    tempfile.TemporaryDirectory() as directory,
    ThreadingHTTPServer(("127.0.0.1", 0), SubscriptionProxy) as server,
):
    root = Path(directory)
    subprocess.run(
        [
            "openssl",
            "req",
            "-x509",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-days",
            "1",
            "-subj",
            f"/CN={HOST}",
            "-addext",
            f"subjectAltName=DNS:{HOST}",
            "-addext",
            "basicConstraints=CA:FALSE",
            "-keyout",
            "key.pem",
            "-out",
            "cert.pem",
        ],
        cwd=root,
        stderr=subprocess.PIPE,
        check=True,
    )
    server.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server.tls.load_cert_chain(root / "cert.pem", root / "key.pem")
    threading.Thread(target=server.serve_forever, daemon=True).start()
    original = LOGIN.read_bytes()
    exercise(root, server, "first", "grok-4.7")
    exercise(root, server, "second", "grok-4.6")
    assert LOGIN.read_bytes() == original
    server.shutdown()
