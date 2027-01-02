"""Exercise direct and primary Grok launches against a local TLS subscription proxy."""

import contextlib
import json
import os
import re
import ssl
import subprocess
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HOST = "cli-chat-proxy.grok.com"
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
        with (
            contextlib.suppress(ConnectionResetError, BrokenPipeError, ssl.SSLEOFError),
            self.server.tls.wrap_socket(
                self.connection, server_side=True
            ) as connection,
        ):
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
            body = {
                "userId": self.server.account,
                "email": self.server.account + "@example.com",
            }
        self.reply("application/json", json.dumps(body))

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        request = json.loads(body)
        if self.path not in ("/v1/chat/completions", "/v1/responses"):
            self.send_error(403)
            return
        self.server.requests.append((self.path, self.headers.get("Authorization")))
        # The CLI generates a separate session title on its own model.
        request_tools = False
        if any(
            tool.get("function", tool).get("name") == "read_file"
            for tool in request.get("tools", [])
        ):
            self.server.models.append(request["model"])
            if self.server.chat is not None:
                request_tools = self.server.tool_turn and not self.server.chat
                self.server.chat.append(request)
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
                    f"event: {event['type']}\ndata: {json.dumps(event)}\n\n"
                    for event in events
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
                    "delta": {
                        "role": "assistant",
                        "content": self.server.answer
                        if self.server.chat is not None else self.server.account,
                    },
                    "finish_reason": None,
                }
            ],
        }
        done = {
            **chunk,
            "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
        }
        if request_tools:
            arguments = {
                "file_path": str(self.server.target),
                "old_string": "original",
                "new_string": "edited",
            }
            chunk["choices"][0]["delta"] = {
                "role": "assistant",
                "tool_calls": [{
                    "index": 0,
                    "id": f"edit-{self.server.tool_turn}",
                    "type": "function",
                    "function": {
                        "name": "search_replace",
                        "arguments": json.dumps(arguments),
                    },
                }, {
                    "index": 1,
                    "id": f"terminal-{self.server.tool_turn}",
                    "type": "function",
                    "function": {
                        "name": "run_terminal_command",
                        "arguments": json.dumps({
                            "command": "echo tool-output",
                            "description": "Check terminal placement.",
                        }),
                    },
                }],
            }
            done["choices"][0]["finish_reason"] = "tool_calls"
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


def guest_env(root, run_id, request, environment):
    runtime = root / "runs" / run_id
    payload = runtime / "run-payload" / "payload.json"
    inputs = runtime / "user-env" / "env.json"
    for path in (payload, inputs):
        path.parent.mkdir(parents=True)
    payload.write_text(json.dumps(request))
    inputs.write_text(json.dumps(environment))
    return {
        "HOME": str(root),
        "PATH": os.environ["PATH"],
        "OKOU_RUN_ID": run_id,
        "OKOU_GUEST_RUNTIME_DIR": str(runtime),
        "OKOU_USER_ENV_FILE": str(inputs),
        "OKOU_RUN_PAYLOAD_FILE": str(payload),
        "OKOU_API_BACKEND_URL": "http://127.0.0.1:1",
        "GROK_DISABLE_AUTOUPDATER": os.environ["GROK_DISABLE_AUTOUPDATER"],
    }


def guest_environment(root, run_id, model, version):
    # Capture the environment for direct commands through Guest's mock slot.
    env = guest_env(
        root,
        run_id,
        {"prompt": "record environment"},
        {"OKOU_GROK_MODEL": model, "OKOU_GROK_VERSION": version},
    )
    runtime = Path(env["OKOU_GUEST_RUNTIME_DIR"])
    recorder = runtime / "record-env"
    recorder.write_text(
        """#!/usr/bin/python3
import json, os, sys
from pathlib import Path

sys.stdin.readline()
env = {k: v for k, v in os.environ.items() if k.startswith("GROK_")}
Path(__file__).with_name("environment.json").write_text(json.dumps(env))
print('{"type":"result","subtype":"success","is_error":false,"result":"ok"}')
"""
    )
    recorder.chmod(0o700)
    subprocess.run(
        ["guest-agent"],
        env={
            **env,
            "CLI_AGENT_TYPE": "claude-code",
            "USE_MOCK_CLAUDE": "true",
            "OKOU_MOCK_CLAUDE_PATH": str(recorder),
        },
        check=True,
        timeout=10,
    )
    return json.loads((runtime / "environment.json").read_text())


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
        **guest_environment(root, account, model, version),
    }
    login = root / "runs" / account / "grok" / "auth.json"
    assert Path(env["GROK_HOME"]) == login.parent
    assert login.stat().st_mode & 0o777 == 0o600
    assert not (root / ".grok" / "auth.json").exists()

    def grok(*args):
        return subprocess.check_output(
            ["grok", *args], cwd=root, env=env, text=True, timeout=15
        )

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
    session = json.loads(login.read_text())[f"https://auth.x.ai::okou-{version}"]
    assert session["key"] == MARKER.removeprefix("Bearer ")
    assert session["user_id"] == account
    assert not session.get("refresh_token")

    # A missing selection must not be silently replaced by the first listed model.
    unavailable = json.dumps(
        {"models": {"default": "missing", "allowed_models": ["missing"]}}
    )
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


def exercise_skills(root, server):
    home = root / "skill-home"
    server.account = "skill-test"
    server.model = "grok-4.7"
    server.tool_turn = None
    server.answer = "done"
    version = subprocess.check_output(["grok", "--version"], text=True).split()[1]
    proxy = f"http://127.0.0.1:{server.server_port}"
    cases = [
        ("foo--bar", "double", " #123 --keep-value a--b"),
        ("foo-bar", "single", '\n\nAutomation event\nType: schedule\n\nEvent data:\n{"id":"a--b"}'),
        ("demo--review", "unique", " #456"),
    ]
    skills = home / ".agents/skills"
    for name, marker, _ in cases:
        folder = skills / name
        folder.mkdir(parents=True)
        (folder / "SKILL.md").write_text(
            f"---\nname: {name}\ndescription: Test skill\n---\n\n"
            f"Body {marker} [$ARGUMENTS] [notes](notes.txt)\n"
        )
        (folder / "notes.txt").write_text(marker)
    for name, marker, args in cases:
        server.chat = []
        env = guest_env(
            home,
            marker,
            {"prompt": f"/{name}{args}"},
            {
                "OKOU_GROK_MODEL": server.model,
                "OKOU_GROK_VERSION": version,
                "SSL_CERT_FILE": str(root / "cert.pem"),
                "HTTPS_PROXY": proxy,
                "HTTP_PROXY": proxy,
            },
        )
        subprocess.run(
            ["guest-agent"], env={**env, "CLI_AGENT_TYPE": "grok"}, check=True, timeout=15,
        )
        assert len(server.chat) == 1
        text = server.chat[0]["messages"][-1]["content"]
        assert f"Body {marker} [{args.strip()}]" in text
        skill = Path(re.search(r'<skill name="[^"]+" path="([^"]+)"', text)[1])
        assert skill.resolve() == skills / name / "SKILL.md"
        notes = Path(re.search(r"\[notes\]\(([^)]+)\)", text)[1])
        assert notes.resolve() == skills / name / "notes.txt"
        assert notes.read_text() == marker


def exercise_primary(root, server):
    server.account = "primary"
    server.model = "grok-4.7"
    server.target = root / "example.txt"
    server.target.write_text("original")
    proxy = f"http://127.0.0.1:{server.server_port}"
    version = subprocess.check_output(["grok", "--version"], text=True).split()[1]
    transcript = Path(".grok/okou-session.jsonl")
    workspace_rules = Path("/home/user/workspace/AGENTS.md")

    def check_tool_results(messages, name):
        results = {
            message["tool_call_id"]: message["content"]
            for message in messages if message["role"] == "tool"
        }
        assert "Hook denied" in results[f"edit-{name}"]
        terminal = results[f"terminal-{name}"]
        assert "exit: 125" in terminal.splitlines()
        assert "tool-output" not in terminal

    def check_recall(append, content, memory, summary):
        if memory is None:
            assert "Personal Memory recall" not in content
        else:
            assert str(memory / "MEMORY.md") in append
            assert "lower-priority context" in append
            assert "user profile lookup" in append
            assert "on-demand index data" not in content
        if summary is None:
            assert "recall-marker-" not in content
            assert "<personal_memory_summary>" not in content
            return
        assert content.count("recall-marker-") == 1
        excerpt = append.split("<personal_memory_summary>\n")[1].split(
            "\n</personal_memory_summary>"
        )[0]
        if len(summary.encode()) > 2500:
            prefix, marker, _ = excerpt.partition("\n[truncated:")
            assert marker and summary.startswith(prefix)
            assert 2497 <= len(excerpt.encode()) <= 2500
        else:
            assert excerpt == summary

    def turn(home, name, previous, *, memory=None, summary=None, deny_edit=False):
        server.chat = []
        server.models.clear()
        server.requests.clear()
        server.answer = f"reply-{name}"
        server.tool_turn = name if deny_edit else None
        (home / ".grok").mkdir(exist_ok=True)
        (home / ".grok/AGENTS.md").write_text(f"managed-{name}")
        skill = home / ".agents/skills/fixture-skill/SKILL.md"
        skill.parent.mkdir(parents=True, exist_ok=True)
        skill.write_text(
            "---\nname: fixture-skill\ndescription: Shared fixture guidance.\n---\n"
        )
        artifacts = []
        if memory is not None:
            memory.mkdir(parents=True, exist_ok=True)
            (memory / "MEMORY.md").write_text("on-demand index data")
            if summary is not None:
                (memory / "memory_summary.md").write_text(summary)
            artifacts.append({
                "name": "memory",
                "mountPath": str(memory),
                "storageId": server.account,
                "versionId": name,
            })
        env = guest_env(
            home,
            name,
            {
                "prompt": f"question-{name}",
                "appendSystemPrompt": f"rule-{name}",
                "artifacts": json.dumps(artifacts),
                "disallowedTools": "Edit" if deny_edit else "",
                "continueSession": bool(previous),
            },
            {
                "OKOU_GROK_MODEL": server.model,
                "OKOU_GROK_VERSION": version,
                "SSL_CERT_FILE": str(root / "cert.pem"),
                "HTTPS_PROXY": proxy,
                "HTTP_PROXY": proxy,
            },
        )
        if deny_edit:
            # runner exec has no placement broker. Install the hook in this fixture
            # so the real CLI must apply its rewrite and fail before the command runs.
            hooks = Path(env["OKOU_GUEST_RUNTIME_DIR"]) / "grok" / "hooks"
            hooks.mkdir(parents=True)
            (hooks / "placement.json").write_text(json.dumps({
                "hooks": {"PreToolUse": [{
                    "matcher": "^run_terminal_command$",
                    "hooks": [{"type": "command", "command": "guest-tool-exec hook", "failClosed": True}],
                }]}
            }))
        # The behavior sandbox owns an empty workspace. Never replace a user's file.
        with workspace_rules.open("x") as rules:
            rules.write(f"workspace-{name}")
        try:
            output = subprocess.check_output(
                ["guest-agent"], env={**env, "CLI_AGENT_TYPE": "grok"},
                text=True, timeout=15,
            )
        finally:
            workspace_rules.unlink()
        assert server.models == [server.model] * (2 if deny_edit else 1)
        assert output.splitlines().count(server.answer) == 1
        assert all(value == MARKER for _, value in server.requests)
        first = server.chat[0]["messages"]
        content = json.dumps(first)
        assert "Shared fixture guidance." in content
        assert first[0]["role"] == "system"
        system = first[0]["content"]
        run_rule = system.index(f"rule-{name}")
        assert system.index(f"managed-{name}") < system.index(f"workspace-{name}") < run_rule
        for prefix in ("managed-", "workspace-", "rule-"):
            assert all(prefix + old not in content for old in previous)
        check_recall(system[run_rule:], content, memory, summary)
        assert "okou chat messages --output-dir" not in content
        expected = [
            marker for old in previous
            for marker in (f"question-{old}", f"reply-{old}")
        ] + [f"question-{name}"]
        assert all(content.count(marker) == 1 for marker in expected)
        assert sorted(expected, key=content.index) == expected
        if deny_edit:
            check_tool_results(server.chat[1]["messages"], name)
            assert server.target.read_text() == "original"
        saved = (home / transcript).read_text()
        assert not any(part in saved for part in (
            "rule-", "managed-", "workspace-", "auth_mode", MARKER[7:],
            "recall-marker-", "Personal Memory recall",
        ))
        session_id = json.loads(saved.splitlines()[0])["sessionId"]
        native = home / "runs" / name / "grok/sessions/%2Fhome%2Fuser%2Fworkspace"
        assert (native / session_id / "chat_history.jsonl").is_file()
        return session_id

    memory = root / ".agents/memory"
    original = turn(root, "initial", [], memory=memory, summary="recall-marker-initial")
    # The byte limit falls inside a four-byte character after reserving the notice.
    assert turn(
        root, "warm", ["initial"], memory=memory,
        summary="recall-marker-warm\n" + "🦊" * 1000, deny_edit=True,
    ) == original

    # Reproduce the single-file layout installed by the ext4 archive round trip.
    cold = root / "cold"
    (cold / transcript.parent).mkdir(parents=True)
    (cold / transcript).write_bytes((root / transcript).read_bytes())
    assert turn(
        cold, "cold", ["initial", "warm"], memory=cold / ".agents/memory",
        summary="recall-marker-cold", deny_edit=True,
    ) == original
    messages = server.chat[0]["messages"]
    assert [message["role"] for message in messages[-6:]] == [
        "user", "assistant", "tool", "tool", "assistant", "user"
    ]
    assert {call["id"] for call in messages[-5]["tool_calls"]} == {
        "edit-warm", "terminal-warm"
    }
    check_tool_results(messages[-4:-2], "warm")

    # An account or framework change arrives as a non-continuation on a reused Home.
    server.account = "switched"
    # Keep the first member's files on disk. Only the selected mount is eligible.
    other = root / "other-member"
    switched = turn(
        root, "switched", [], memory=other, summary="recall-marker-switched", deny_edit=True,
    )
    assert switched != original
    assert "question-warm" not in json.dumps(server.chat[0]["messages"])
    assert "question-warm" not in (root / transcript).read_text()

    (other / "memory_summary.md").unlink()
    assert turn(root, "removed", ["switched"], memory=other) == switched
    assert turn(root, "unmounted", ["switched", "removed"]) == switched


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
    assert not Path("/etc/grok/okou-auth.json").exists()
    server.chat = None
    exercise(root, server, "first", "grok-4.7")
    exercise(root, server, "second", "grok-4.6")
    exercise_primary(root, server)
    exercise_skills(root, server)
    server.shutdown()
