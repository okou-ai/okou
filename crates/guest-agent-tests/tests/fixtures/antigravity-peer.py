#!/usr/bin/python3
"""Deterministic peer for the Antigravity ACP JSON-RPC 2.0 protocol."""

import json
import os
import re
import socket
import sys
from pathlib import Path

args = sys.argv[1:]


def read_msg():
    line = sys.stdin.readline()
    if not line:
        return None
    return json.loads(line)


def read_expected_requests(method, *, count=1):
    """Read the whole group before checking its methods."""
    requests = [read_msg() for _ in range(count)]
    for request in requests:
        assert request["method"] == method
    return requests


def send_msg(obj):
    print(json.dumps(obj), flush=True)


def send_result(req_id, result):
    send_msg({"jsonrpc": "2.0", "id": req_id, "result": result})


def send_error(req_id, code, message):
    send_msg(
        {"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}}
    )


def send_update(session_id, update):
    send_msg(
        {
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {"sessionId": session_id, "update": update},
        }
    )


def sync_peer_consumed(sync_id):
    # `AntigravityAcpClient::next_incoming` replies to `session/request_permission`
    # synchronously inside the event loop, so awaiting its reply proves the Guest
    # already processed every earlier stdout notification and re-entered
    # `next_acp_run_event` with any updated deadline armed.
    send_msg(
        {
            "jsonrpc": "2.0",
            "id": sync_id,
            "method": "session/request_permission",
            "params": {},
        }
    )
    reply = read_msg()
    assert reply is not None and reply.get("id") == sync_id, reply
    assert reply["result"]["outcome"]["outcome"] == "cancelled", reply


def wait_for_release_socket(release_sock_path, marker_path, marker_text):
    release_sock_path.unlink(missing_ok=True)
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
        listener.bind(str(release_sock_path))
        listener.listen(1)
        marker_path.write_text(marker_text)
        conn, _ = listener.accept()
        conn.close()
    release_sock_path.unlink(missing_ok=True)


def expect_resume(session_id, append):
    (req,) = read_expected_requests("session/resume")
    assert req["params"]["sessionId"] == session_id
    if append:
        actual = req["params"]["_meta"]["antigravity"]["systemPrompt"]["append"]
        if mode in ("memory", "resume-memory"):
            (directory / "startup-append").write_text(actual)
        elif mode in ("recovery", "resume-missing"):
            assert actual.startswith(append + "\n\n")
            assert actual.count("okou chat messages --output-dir /tmp/okou-chat-history") == 1
        else:
            assert actual == append
    else:
        assert "_meta" not in req["params"]
    return req["id"]


def expect_close(session_id):
    (req,) = read_expected_requests("session/close")
    assert req["params"] == {"sessionId": session_id}
    return req["id"]


def finish(session_id):
    req_id = expect_close(session_id)
    if mode == "close-eof":
        # The provider stops writing ACP responses before its stdin-EOF checkpoint.
        os.close(sys.stdout.fileno())
    elif mode == "multiline-403":
        print("SQLITE_FULL during session close", file=sys.stderr, flush=True)
        send_result(req_id, {})
    elif mode == "empty-append":
        send_error(req_id, -32603, "close failed after turn settled")
    else:
        send_result(req_id, {})
    assert read_msg() is None
    (directory / "checkpointed-session").write_text(session_id)


session = "ec30d0a7-1690-4e41-9da9-34dbca47bb8a"
mode = os.environ["AGY_TEST_CASE"]
directory = Path(os.environ["AGY_TEST_DIR"])

assert args[0] == "acp"
assert "--agent" in args
assert args[args.index("--agent") + 1] == "okou"
assert "--dangerously-skip-permissions" in args
assert "--disable-telemetry" in args
assert "--include-default-customizations=false" in args
add_dirs = [args[i + 1] for i, a in enumerate(args) if a == "--add-dir"]
assert "/home/user/workspace" in add_dirs
rules = Path(add_dirs[0])
assert rules == Path(os.environ["HOME"]) / ".okou-antigravity-runtime"
(directory / "rules-dir").write_text(str(rules))
assert Path.cwd() == Path("/home/user/workspace")

custom_agent = (rules / ".agents" / "agents" / "okou.md").read_text()
assert "name: okou" in custom_agent
assert "mainAgent: true" in custom_agent
assert "inheritCustomizations: true" in custom_agent
assert "excludeDefaultComponents" not in custom_agent
assert "- view_content_chunk" not in custom_agent

hooks = json.loads((rules / ".agents" / "hooks.json").read_text())
matcher = hooks["okou-tool-policy"]["PreToolUse"][0]["matcher"]
assert matcher.startswith("^(") and matcher.endswith(")$")
patterns = set(matcher[2:-2].split("|"))
for builtin_denied in (
    "browser_.*",
    "open_browser_url",
    "read_browser_page",
    "run_workflow",
    "swarm",
):
    assert builtin_denied in patterns, (mode, builtin_denied, patterns)
for blocked_tool in (
    "browser_subagent",
    "browser_click_element",
    "open_browser_url",
    "read_browser_page",
    "execute_browser_javascript",
    "capture_browser_screenshot",
    "run_workflow",
    "swarm",
):
    assert re.fullmatch(matcher, blocked_tool), (mode, blocked_tool, matcher)
for allowed_tool in (
    "read_file",
    "edit_file",
    "write_file",
    "run_command",
    "manage_task",
    "mcp_browser_tool",
    "mcp_generate_image",
):
    assert not re.fullmatch(matcher, allowed_tool), (mode, allowed_tool, matcher)
if mode == "web-search-enabled":
    assert "- search_web\n" in custom_agent
    assert "search_web" not in patterns
    assert not re.fullmatch(matcher, "search_web")
    assert {"schedule", "read_url_content", "view_content_chunk"}.issubset(patterns)
    assert re.fullmatch(matcher, "view_content_chunk")
else:
    assert "- search_web" not in custom_agent
    assert "search_web" in patterns
    assert re.fullmatch(matcher, "search_web")
if mode == "image-generation-enabled":
    assert "- generate_image\n" in custom_agent
    assert "generate_image" not in patterns
    assert not re.fullmatch(matcher, "generate_image")
else:
    assert "- generate_image" not in custom_agent
    assert "generate_image" in patterns
    assert re.fullmatch(matcher, "generate_image")

skills_manifest = json.loads((rules / ".agents" / "skills.json").read_text())
for builtin in (
    "agy-customizations",
    "antigravity_guide",
    "conversations",
    "run-workflow",
    "swarm_monitor",
    "swarm_pane",
):
    assert builtin in skills_manifest["exclude"]


settings_path = (
    Path(os.environ["HOME"]) / ".gemini" / "antigravity-cli" / "settings.json"
)
settings = json.loads(settings_path.read_text())
assert settings["modelProvider"] == "" and settings["useG1Credits"] is False
assert settings["enableTerminalSandbox"] is False
assert settings["toolPermission"] == "always-proceed"
credential_path = settings_path.with_name("antigravity-oauth-token")
assert credential_path.stat().st_mode & 0o777 == 0o600
credential = json.loads(credential_path.read_text())
assert credential["access_token"] == "okou-antigravity-local-access-placeholder"
assert "GEMINI_API_KEY" not in os.environ
assert "AGY_ADC_AUTH" not in os.environ
assert "AGY_LLM_GATEWAY_URL" not in os.environ
assert "AGY_LLM_GATEWAY_MODELS" not in os.environ
assert "AGY_LLM_GATEWAY_EXTRA_MODELS" not in os.environ
assert "AGY_LLM_GATEWAY_API_KEY" not in os.environ
assert "CLOUD_CODE_URL" not in os.environ
assert os.environ["AGY_CLI_DISABLE_AUTO_UPDATE"] == "true"
assert os.environ["AGY_CLI_BACKGROUND_TASK_IDLE_NUDGE_SECONDS"] == "180"
assert os.environ["USE_AICODE"] == "false"

print(
    "OAuth challenge https://accounts.google.com/o/oauth2/v2/auth?state=provider-private-marker",
    file=sys.stderr,
    flush=True,
)

# 1. initialize
(init_req,) = read_expected_requests("initialize")
send_result(
    init_req["id"],
    {
        "protocolVersion": 1,
        "agentCapabilities": {},
        "agentInfo": {"name": "agy-peer", "version": "1.5.18"},
    },
)

# 2. Resume retained history, or create a session before applying Run rules.
rule = "Use the run-specific system rule."
retained_session = mode in ("resume", "resume-memory", "resume-mismatch")
if mode.startswith("resume") or mode == "recovery":
    (req,) = read_expected_requests("session/list")
    cwd = "/home/user/workspace"
    assert req["params"]["cwd"] == cwd
    sessions = [
        {"cwd": "/other", "updatedAt": "2026-02-01T10:00:00Z", "sessionId": "33333333-3333-4333-8333-333333333333"},
    ]
    if mode.startswith("resume"):
        sessions += [
            {"cwd": cwd, "updatedAt": "2026-01-01T10:00:00Z", "sessionId": "44444444-4444-4444-8444-444444444444"},
            {"cwd": cwd, "updatedAt": "2026-01-02T10:00:00Z", "sessionId": session},
        ]
    if mode == "resume-memory":
        latest = sessions.pop()
        send_result(req["id"], {"sessions": sessions, "nextCursor": "more"})
        (req,) = read_expected_requests("session/list")
        assert req["params"] == {"cwd": cwd, "cursor": "more"}
        # Later in UTC, despite the earlier wall time in the local zone.
        latest["updatedAt"] = "2026-01-01T09:00:00-05:00"
        sessions = [latest]
    send_result(req["id"], {"sessions": sessions})
if mode.startswith("resume"):
    req_id = expect_resume(session, "")
    if retained_session:
        send_result(req_id, {"sessionId": session})
        close_id = expect_close(session)
        send_update(
            session,
            {
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": "previous executor output"},
            },
        )
        send_result(close_id, {})
        req_id = expect_resume(session, rule)
        if mode == "resume-mismatch":
            send_result(req_id, {"sessionId": "11111111-1111-4111-8111-111111111111"})
            assert read_msg() is None
            sys.exit(0)
        send_result(req_id, {})
    else:
        send_error(
            req_id,
            -32603,
            f"Failed to read session {session}; retry, or load it with session/load",
        )

if not retained_session:
    (req,) = read_expected_requests("session/new")
    assert "_meta" not in req["params"]
    if mode == "auth":
        send_error(req["id"], -32000, "Authentication required")
        sys.exit(0)
    if mode != "memory":
        session = "22222222-2222-4222-8222-222222222222"
    send_result(req["id"], {"sessionId": session})
    if mode != "empty-append":
        send_result(expect_resume(session, rule), {})

# 3. session/set_mode & session/set_config_option
(mode_req,) = read_expected_requests("session/set_mode")
assert mode_req["params"] == {"sessionId": session, "modeId": "accept-edits"}
send_result(mode_req["id"], {})

(model_req,) = read_expected_requests("session/set_config_option")
assert model_req["params"] == {
    "sessionId": session,
    "configId": "model",
    "value": "gemini-4-argon",
}
if mode == "unknown-model":
    send_error(model_req["id"], -32602, "Unknown model ID: gemini-4-argon")
    finish(session)
    sys.exit(0)
send_result(model_req["id"], {})

if mode != "no-effort":
    (effort_req,) = read_expected_requests("session/set_config_option")
    assert effort_req["params"] == {
        "sessionId": session,
        "configId": "thought_level",
        "value": "high",
    }
    send_result(effort_req["id"], {})

# 4. initial session/prompt
(prompt_req,) = read_expected_requests("session/prompt")
assert prompt_req["params"] == {
    "sessionId": session,
    "prompt": [{"type": "text", "text": 'First line\n"Second" line.'}],
}

if mode == "missing":
    sys.exit(0)
if mode in ("rpc-disk-stderr", "malformed-disk-stderr"):
    print("SQLITE_FULL: private disk diagnostic", file=sys.stderr, flush=True)
if mode in ("malformed", "malformed-disk-stderr"):
    print("provider-private-marker", flush=True)
    sys.exit(0)
if mode == "rpc-disk-stderr":
    send_error(prompt_req["id"], -32603, "Internal error")
    finish(session)
    sys.exit(0)
if mode == "nonzero":
    sys.exit(23)
if mode == "partial-then-exit":
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "Partial before crash.\n"
                    "⚠ PERMISSION_DENIED (code 403): provider-private-marker"
                ),
            },
        },
    )
    sys.exit(17)
if mode == "rpc-rate-limit":
    send_error(prompt_req["id"], -32000, "RESOURCE_EXHAUSTED: too many requests")
    finish(session)
    sys.exit(0)
if mode == "multiline-403":
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "Partial answer.\n"
                    "⚠ PERMISSION_DENIED (code 403): Your account has been suspended.\n"
                    "Appeal at https://example.com/appeal?token=provider-private-marker\n"
                ),
            },
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)
if mode == "quota-1525":
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": "Partial before quota.\n⚠ 5-hour usage limit reached. Resets in 2h15m.\n",
            },
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)
if mode in ("ai-credits-low", "verification-required"):
    notice = (
        "Verification Required"
        if mode == "verification-required"
        else "Your AI credits balance is too low to continue."
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": f"\n⚠ {notice}\n",
            },
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "cancel":
    (directory / "ready").write_text(str(os.getpid()))
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    send_result(prompt_req["id"], {"stopReason": "cancelled"})
    finish(session)
    sys.exit(0)

if mode == "cancel-drain-rpc-error":
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "Partial before cancel.\n"
                    "⚠ agent executor error: generating and executing: "
                    "Error 500, Message: provider-private-marker, Status: INTERNAL, Details: []\n"
                ),
            },
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    send_error(prompt_req["id"], -32603, "cancel failed: provider-private-marker")
    # If the Guest erroneously attempts a clean session/close after an RPC error
    # during cancellation drain, record it so the test fails loudly.
    next_msg = read_msg()
    if next_msg is not None and next_msg.get("method") == "session/close":
        send_result(next_msg["id"], {})
        (directory / "checkpointed-session").write_text(session)
    sys.exit(0)

if mode in ("cancel-hold-timeout", "cancel-hold-user"):
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-cancel-hold",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 60"},
            "status": "in_progress",
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Partial before cancel."},
        },
    )
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    release_sock_path = directory / "r.sock"
    release_sock_path.unlink(missing_ok=True)
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
        listener.bind(str(release_sock_path))
        listener.listen(1)
        (directory / "cancel-received").write_text("cancel-received\n")
        conn, _ = listener.accept()
        conn.close()
    release_sock_path.unlink(missing_ok=True)
    send_update(
        session,
        {
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-cancel-hold",
            "name": "run_command",
            "status": "failed",
            "rawOutput": {"output": "cancelled", "exit_code": 130},
        },
    )
    send_result(prompt_req["id"], {"stopReason": "cancelled"})
    finish(session)
    sys.exit(0)

if mode == "cancel-grace-exceeded":
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Partial before hung cancel."},
        },
    )
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    (directory / "cancel-received").write_text("cancel-received\n")
    # Withhold the prompt response so CANCEL_GRACE must expire; if the Guest
    # erroneously sends session/close anyway, record it so the test fails loudly.
    next_msg = read_msg()
    if next_msg is not None and next_msg.get("method") == "session/close":
        send_result(next_msg["id"], {})
        (directory / "checkpointed-session").write_text(session)
    sys.exit(0)

if mode == "quota":
    # Antigravity reports an exhausted subscription quota as assistant text.
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": "\n\u26a0 Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 68h12m36s.\n",
            },
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "executor-error":
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "\n⚠ agent executor error: generating and executing: Error 401, "
                    "Message: provider-private-marker, Status: UNAUTHENTICATED, Details: []\n"
                ),
            },
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "executor-construct-split":
    for chunk in (
        "\n",
        "⚠ ",
        "failed to construct ",
        "executor: plan model not specified (provider-private-marker)\n",
    ):
        send_update(
            session,
            {
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": chunk},
            },
        )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "executor-overloaded":
    for chunk in (
        "Partial answer.\n",
        "⚠ agent executor error: generating and executing: Error 503, "
        "Message: No capacity available (provider-private-marker), "
        "Status: UNAVAILABLE, Details: [MODEL_CAPACITY_EXHAUSTED]\n",
    ):
        send_update(
            session,
            {
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": chunk},
            },
        )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "executor-stream-error":
    for chunk in (
        "\n⚠ agent executor error: generating and executing: "
        "A response attempt was discarded due to a generation error: provider-private-marker\n",
        "Output retries exhausted after 4 attempts\n",
    ):
        send_update(
            session,
            {
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": chunk},
            },
        )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "executor-not-found":
    for chunk in (
        "Partial answer.\n",
        "⚠ NOT_FOUND (code 404): Requested entity was not found.\n",
    ):
        send_update(
            session,
            {
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": chunk},
            },
        )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "passive":
    hook = hooks["okou-inner-voice"]["PreInvocation"][0]
    assert hook["command"] == "/usr/local/bin/guest-tool-exec inner-voice"
    with socket.socket(socket.AF_UNIX) as stream:
        stream.connect(os.environ["OKOU_INNER_VOICE_SOCKET"])
        # The selector races startup. Either an empty sample or the one
        # published hint is valid, and neither should create a new ACP request.
        assert stream.recv(1024) in (b"", b"Use GitHub.")

if mode == "steer":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-steer-1",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    assert steer_req["params"] == {
        "sessionId": session,
        "prompt": [{"type": "text", "text": "Steer to the new answer."}],
    }
    # Hand off turn ownership: settle prompt #1 immediately with incremental usage.
    send_result(
        prompt_req["id"],
        {
            "stopReason": "end_turn",
            "usage": {"inputTokens": 12, "outputTokens": 4, "totalTokens": 16},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-steer-1",
            "name": "run_command",
            "status": "completed",
            "rawOutput": {"output": "done", "exit_code": 0},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Steered answer"},
        },
    )
    send_result(
        steer_req["id"],
        {
            "stopReason": "end_turn",
            "usage": {"inputTokens": 20, "outputTokens": 6, "totalTokens": 26},
        },
    )
    finish(session)
    sys.exit(0)

if mode == "steer-rpc-error":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-steer-err",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_update(
        session,
        {
            "sessionUpdate": "session_info_update",
            "title": "Async metadata must not confirm steer",
        },
    )
    send_error(steer_req["id"], -32002, "Session not found")
    assert read_msg() is None
    (directory / "eof-observed").write_text("1")
    sys.exit(0)

if mode == "steer-early-exit":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-steer-exit",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    read_expected_requests("session/prompt")
    sys.exit(17)

if mode == "steer-natural-finish-then-rpc-error":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-race",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_update(
        session,
        {
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-race",
            "name": "run_command",
            "status": "completed",
            "rawOutput": {"output": "done", "exit_code": 0},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Original answer"},
        },
    )
    send_result(
        prompt_req["id"],
        {
            "stopReason": "end_turn",
            "usage": {"inputTokens": 10, "outputTokens": 5, "totalTokens": 15},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "usage_update",
            "used": 15,
            "size": 1048576,
        },
    )
    send_error(steer_req["id"], -32602, "Invalid steer prompt")
    finish(session)
    sys.exit(0)

if mode == "steer-executor-not-idle":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-busy",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "\n⚠ executor is not idle\n"},
        },
    )
    send_result(steer_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-quota":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-quota-steer",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": "\n\u26a0 Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 68h12m36s.\n",
            },
        },
    )
    send_result(steer_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-cancelled-response":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-cancel-steer",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_result(steer_req["id"], {"stopReason": "cancelled"})
    finish(session)
    sys.exit(0)

if mode == "steer-response-only":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-resp-only",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_result(
        prompt_req["id"],
        {
            "stopReason": "end_turn",
            "usage": {"inputTokens": 12, "outputTokens": 4, "totalTokens": 16},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "config_option_update",
            "configOptions": [],
        },
    )
    send_result(
        steer_req["id"],
        {
            "stopReason": "end_turn",
            "usage": {"inputTokens": 8, "outputTokens": 2, "totalTokens": 10},
        },
    )
    finish(session)
    sys.exit(0)

if mode == "steer-concurrent-two":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-two",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    steer_1, steer_2 = read_expected_requests("session/prompt", count=2)
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_result(steer_1["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Both steers handled"},
        },
    )
    send_result(steer_2["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-cancel-pending":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-cancel-pending",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 60"},
            "status": "in_progress",
        },
    )
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    (steer_req,) = read_expected_requests("session/prompt")
    (directory / "steer-received").write_text("steer-received\n")
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    (directory / "cancel-received").write_text("cancel-received\n")
    # Even if prompt #1 finishes and emits late output during cancel drain,
    # the unconfirmed steer must never be declared steered after cancel fired.
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Late text during cancel drain."},
        },
    )
    send_result(steer_req["id"], {"stopReason": "cancelled"})
    finish(session)
    sys.exit(0)

if mode == "steer-cancel-multi-handoff":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-cancel-handoff",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 60"},
            "status": "in_progress",
        },
    )
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    steer_1, steer_2 = read_expected_requests("session/prompt", count=2)
    # Match real `agy 1.5.25` multi-steer handoff: both P1 and S1 settle early
    # with `end_turn` while P1's tool finishes and S2 holds the bundled turn.
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_result(steer_1["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-cancel-handoff",
            "name": "run_command",
            "status": "completed",
            "rawOutput": {"output": "done", "exit_code": 0},
        },
    )
    (directory / "steer-received").write_text("steer-received\n")
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    (directory / "cancel-received").write_text("cancel-received\n")
    send_result(steer_2["id"], {"stopReason": "cancelled"})
    finish(session)
    sys.exit(0)

if mode == "steer-timeout-pending":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-timeout-pending",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 60"},
            "status": "in_progress",
        },
    )
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    (steer_req,) = read_expected_requests("session/prompt")
    (directory / "steer-received").write_text("steer-received\n")
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    (directory / "cancel-received").write_text("cancel-received\n")
    send_result(prompt_req["id"], {"stopReason": "cancelled"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Late text during timeout drain."},
        },
    )
    send_result(steer_req["id"], {"stopReason": "cancelled"})
    finish(session)
    sys.exit(0)

if mode == "steer-multi-thought-then-cancel":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-multi-cancel",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    steer_1, steer_2 = read_expected_requests("session/prompt", count=2)
    send_update(
        session,
        {
            "sessionUpdate": "agent_thought_chunk",
            "content": {"type": "text", "text": "Prompt 1 reasoning before settling"},
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    # Steer 1 begins extended reasoning while Steer 2 stays queued behind it.
    send_update(
        session,
        {
            "sessionUpdate": "agent_thought_chunk",
            "content": {"type": "text", "text": "Deep reasoning for steer 1"},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_thought_chunk",
            "content": {"type": "text", "text": "More reasoning for steer 1"},
        },
    )
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    send_result(steer_1["id"], {"stopReason": "cancelled"})
    send_result(steer_2["id"], {"stopReason": "cancelled"})
    finish(session)
    sys.exit(0)

if mode == "steer-multi-thought-then-rpc-error":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-multi-rpc",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    steer_1 = read_expected_requests("session/prompt", count=2)[0]
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_thought_chunk",
            "content": {"type": "text", "text": "Reasoning on steer 1"},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-steer1-side-effect",
            "name": "run_command",
            "rawInput": {"CommandLine": "touch side-effect"},
            "status": "in_progress",
        },
    )
    send_error(steer_1["id"], -32603, "Steer 1 failed mid-turn")
    assert read_msg() is None
    sys.exit(0)

if mode == "steer-initial-thought-then-rpc-error":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-init-thought",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    steer_1 = read_expected_requests("session/prompt", count=2)[0]
    # Reasoning emitted while Prompt 1 is still in flight must not confirm steer 1.
    send_update(
        session,
        {
            "sessionUpdate": "agent_thought_chunk",
            "content": {"type": "text", "text": "Still reasoning for prompt 1"},
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_error(steer_1["id"], -32602, "Rejected steer 1 before execution")
    assert read_msg() is None
    sys.exit(0)

if mode == "steer-after-executor-error-recovers":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-err-recover-1",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "Partial before error.\n"
                    "⚠ agent executor error: generating and executing: Error 500, "
                    "Message: provider-private-marker, Status: INTERNAL, Details: []\n"
                ),
            },
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_thought_chunk",
            "content": {"type": "text", "text": "Recovering on steer 1"},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-err-recover-2",
            "name": "run_command",
            "rawInput": {"CommandLine": "echo ok"},
            "status": "completed",
            "rawOutput": {"output": "ok", "exit_code": 0},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Recovered answer"},
        },
    )
    send_result(steer_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-after-executor-error-empty":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-err-empty",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "\n⚠ agent executor error: generating and executing: Error 500, "
                    "Message: provider-private-marker, Status: INTERNAL, Details: []\n"
                ),
            },
        },
    )
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_result(steer_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode in ("steer-verification-combined", "steer-verification-separate"):
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    chunks = ["Partial answer.", "\n⚠ Verification Required\n"]
    if mode == "steer-verification-combined":
        chunks = ["".join(chunks)]
    for text in chunks:
        send_update(
            session,
            {
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": text},
            },
        )
    send_result(steer_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode in ("steer-inherited-tool-then-error", "steer-split-verification"):
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-inherited-pre",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    (steer_req,) = read_expected_requests("session/prompt")
    # `agy` resolves P1 immediately with `end_turn` on steer arrival while P1's
    # in-flight tool finishes, then fails the LLM call carrying S1.
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    if mode == "steer-split-verification":
        send_update(
            session,
            {
                "sessionUpdate": "agent_message_chunk",
                "content": {"type": "text", "text": "\n⚠ Verifi"},
            },
        )
        remaining = "cation Required\n"
    else:
        remaining = (
            "\n⚠ agent executor error: generating and executing: Error 401, "
            "Message: provider-private-marker, Status: UNAUTHENTICATED, Details: []\n"
        )
    send_update(
        session,
        {
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-inherited-pre",
            "name": "run_command",
            "status": "completed",
            "rawOutput": {"output": "pre-steer-tool-done", "exit_code": 0},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": remaining},
        },
    )
    send_result(steer_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-multi-handoff-then-error":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-multi-handoff",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    steer_1, steer_2 = read_expected_requests("session/prompt", count=2)
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_result(steer_1["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-multi-handoff",
            "name": "run_command",
            "status": "completed",
            "rawOutput": {"output": "pre-steer-tool-done", "exit_code": 0},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": "⚠ You have exhausted your quota on this model.",
            },
        },
    )
    send_result(steer_2["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-multi-handoff-response-only":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-multi-resp-only",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    steer_1, steer_2 = read_expected_requests("session/prompt", count=2)
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_result(steer_1["id"], {"stopReason": "end_turn"})
    send_result(steer_2["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-out-of-order-handoff":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-ooo-handoff",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    steer_1, steer_2 = read_expected_requests("session/prompt", count=2)
    # Match real `agy 1.5.25` concurrent steer race: P1 and the newer steer_2
    # resolve early with `end_turn` while steer_1 retains the active turn.
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_result(steer_2["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Merged answer"},
        },
    )
    send_result(steer_1["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-session-change-error":
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-sess-change",
            "name": "run_command",
            "rawInput": {"CommandLine": "sleep 1"},
            "status": "in_progress",
        },
    )
    (directory / "ready").write_text(str(os.getpid()))
    read_expected_requests("session/prompt")
    send_update(
        "11111111-1111-4111-8111-111111111111",
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Wrong session"},
        },
    )
    read_msg()
    sys.exit(0)

if mode == "steer-orphaned-401":
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    (steer_req,) = read_expected_requests("session/prompt")
    # Match live `agy 1.5.25`: resolve P1 with `end_turn` on steer handoff,
    # emit safe partial text + split terminal error notice + async title metadata,
    # and withhold `steer_req`'s JSON-RPC response until `session/cancel`.
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": "Partial before orphan.\n⚠ agent executor error: generating and executing: ",
            },
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "Error 401, Message: provider-private-marker, "
                    "Status: UNAUTHENTICATED, Details: []\n"
                ),
            },
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "session_info_update",
            "title": "Async title after error",
        },
    )
    sync_peer_consumed("sync-orphan-401")
    (directory / "notice-armed").write_text("notice-armed\n")
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    send_result(
        steer_req["id"],
        {
            "stopReason": "cancelled",
            "usage": {"inputTokens": 20, "outputTokens": 5, "totalTokens": 25},
        },
    )
    finish(session)
    sys.exit(0)

if mode == "steer-orphaned-multi-quota":
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    steer_1, steer_2 = read_expected_requests("session/prompt", count=2)
    # Match live `agy 1.5.25` multi-steer handoff: both P1 and S1 settle early
    # with `end_turn`, then the active HTTP request fails with a 429 quota
    # error and leaves S2 orphaned until `session/cancel`.
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_result(steer_1["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "\n⚠ agent executor error: generating and executing: Error 429, "
                    "Message: 5-hour usage limit reached. Resets in 2h15m., "
                    "Status: RESOURCE_EXHAUSTED, Details: []\n"
                ),
            },
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "session_info_update",
            "title": "Async title after multi-steer quota",
        },
    )
    sync_peer_consumed("sync-orphan-multi")
    (directory / "notice-armed").write_text("notice-armed\n")
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    send_result(steer_2["id"], {"stopReason": "cancelled"})
    finish(session)
    sys.exit(0)

if mode == "steer-quoted-notice-slow-prose":
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    (steer_req,) = read_expected_requests("session/prompt")
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": "For example:\n⚠ agent executor error: demo\n",
            },
        },
    )
    sync_peer_consumed("sync-quoted-1")
    wait_for_release_socket(
        directory / "r1.sock", directory / "notice-armed", "notice-armed\n"
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "This is only an example."},
        },
    )
    sync_peer_consumed("sync-quoted-2")
    wait_for_release_socket(
        directory / "r2.sock", directory / "prose-resumed", "prose-resumed\n"
    )
    send_result(steer_req["id"], {"stopReason": "end_turn"})
    finish(session)
    sys.exit(0)

if mode == "steer-orphaned-cancel-timeout":
    (directory / "peer-pid").write_text(str(os.getpid()))
    (directory / "ready").write_text("ready\n")
    read_expected_requests("session/prompt")
    send_result(prompt_req["id"], {"stopReason": "end_turn"})
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {
                "type": "text",
                "text": (
                    "Partial before hung orphan cancel.\n"
                    "⚠ agent executor error: generating and executing: Error 500, "
                    "Message: provider-private-marker, Status: INTERNAL, Details: []\n"
                ),
            },
        },
    )
    sync_peer_consumed("sync-orphan-timeout")
    (directory / "notice-armed").write_text("notice-armed\n")
    (cancel_msg,) = read_expected_requests("session/cancel")
    assert cancel_msg["params"] == {"sessionId": session}
    (directory / "cancel-received").write_text("cancel-received\n")
    # Withhold the cancel response so CANCEL_GRACE expires; if the Guest
    # erroneously sends session/close anyway, record it so the test fails loudly.
    next_msg = read_msg()
    if next_msg is not None and next_msg.get("method") == "session/close":
        send_result(next_msg["id"], {})
        (directory / "checkpointed-session").write_text(session)
    sys.exit(0)

if mode == "terminal-tool-call":
    # Fast tools can settle before ACP sees an in-progress snapshot, emitting
    # only a terminal `tool_call` (plus verify any duplicate update is ignored).
    send_update(
        session,
        {
            "sessionUpdate": "tool_call",
            "toolCallId": "tc-fast-1",
            "name": "manage_task",
            "rawInput": {"Action": "kill", "TaskId": "run/task-2"},
            "status": "completed",
            "rawOutput": {"output": "killed", "exit_code": 0},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "tool_call_update",
            "toolCallId": "tc-fast-1",
            "name": "manage_task",
            "status": "completed",
            "rawOutput": {"output": "killed", "exit_code": 0},
        },
    )
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": "Stopped task."},
        },
    )
    send_result(
        prompt_req["id"],
        {
            "stopReason": "end_turn",
            "usage": {"inputTokens": 12, "outputTokens": 4, "totalTokens": 16},
        },
    )
    finish(session)
    sys.exit(0)

# Default "success" scenario
send_update(
    session,
    {
        "sessionUpdate": "usage_update",
        "used": 16,
        "size": 1048576,
    },
)
send_update(
    session,
    {
        "sessionUpdate": "tool_call",
        "toolCallId": "tc-1",
        "name": "run_command",
        "rawInput": {"CommandLine": "pwd"},
        "status": "in_progress",
    },
)
send_update(
    session,
    {
        "sessionUpdate": "tool_call_update",
        "toolCallId": "tc-1",
        "name": "run_command",
        "status": "completed",
        "rawOutput": {"output": "workspace", "exit_code": 0},
    },
)
for chunk in ["Answer: configured-", "secret"]:
    send_update(
        session,
        {
            "sessionUpdate": "agent_message_chunk",
            "content": {"type": "text", "text": chunk},
        },
    )
send_result(
    prompt_req["id"],
    {
        "stopReason": "end_turn",
        "usage": {"inputTokens": 12, "outputTokens": 4, "totalTokens": 16},
    },
)
finish(session)
