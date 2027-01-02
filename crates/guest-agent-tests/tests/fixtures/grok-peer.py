#!/usr/bin/python3
"""Pinned Grok ACP envelopes with deterministic prompt and cancellation barriers."""

import json
import os
import re
import sys
from pathlib import Path

home = Path(os.environ["GROK_HOME"])
mode = os.environ["GROK_TEST_MODE"]
session = "01a2d534-a687-7371-b877-0c26c709fb84"
sessions = home / "sessions" / "%2Fhome%2Fuser%2Fworkspace"
previous = "01a2d5e2-5188-7ba0-be83-bb1f082a9c27"
oauth_detail = "private [WKE=unauthorized:oauth2-auth-required]"


def send(**message):
    print(json.dumps({"jsonrpc": "2.0", **message}), flush=True)


def forbidden(detail):
    return {"http_status": 403, "message": f"API error (status 403 Forbidden): {detail}"}


def update(index, kind, **fields):
    send(
        method="session/update",
        params={
            "sessionId": session,
            "update": {"sessionUpdate": kind, **fields},
            "_meta": {"eventId": f"{session}-{index}"},
        },
    )


def text(index, value):
    update(index, "agent_message_chunk", content={"type": "text", "text": value})


def record(**message):
    # A failed history write does not prevent a successful ACP response.
    if mode == "unsaved":
        return
    with (sessions / session / "chat_history.jsonl").open("a") as history:
        print(json.dumps(message), file=history)


def complete(request):
    record(type="assistant", content="finished")
    send(id=request, result={"stopReason": "end_turn", "_meta": {"modelId": "grok-4.7"}})


assert sys.argv[1] == "agent" and sys.argv[-1] == "stdio"
assert "--no-leader" in sys.argv and "--model=grok-4.7" in sys.argv
assert "--reasoning-effort=high" in sys.argv
assert os.environ["GROK_MEMORY"] == "0"
policy = json.loads((home / "hooks/okou.json").read_text())
rule = policy["hooks"]["PreToolUse"][0]
assert rule["hooks"][0]["failClosed"]
for tool in (
    "search_replace", "scheduler_create", "ask_user_question", "image_gen",
    "image_edit", "image_to_video", "reference_to_video", "monitor", "workflow",
):
    assert re.fullmatch(rule["matcher"], tool)
for tool in ("web_search", "x_keyword_search", "x_semantic_search"):
    assert bool(re.fullmatch(rule["matcher"], tool)) == (mode != "search-enabled")
context_hook = policy["hooks"]["PostToolUse"][0]["hooks"][0]
assert context_hook["command"] == "/usr/local/bin/guest-tool-exec inner-voice"
assert os.environ["OKOU_INNER_VOICE_SOCKET"]
assert not re.fullmatch(rule["matcher"], "run_terminal_command")
assert bool(re.fullmatch(rule["matcher"], "demo__echo")) == (mode == "denied")
first = None
for line in sys.stdin:
    msg = json.loads(line)
    method, params = msg["method"], msg["params"]
    if method == "initialize":
        assert params["protocolVersion"] == 1
        send(
            id=msg["id"],
            result={
                "protocolVersion": 1,
                "authMethods": [{"id": "cached_token"}],
                "_meta": {"agentVersion": "old" if mode == "old" else "1.0.122"},
            },
        )
    elif method == "authenticate":
        assert params["methodId"] == "cached_token" and params["_meta"]["headless"]
        if mode == "forbidden-setup":
            send(
                id=msg["id"],
                error={"code": -32603, "message": "Internal error", "data": forbidden(oauth_detail)},
            )
            continue
        send(id=msg["id"], result={})
    elif method == "session/new":
        assert params["cwd"] == os.getcwd()
        assert "managed rule" in params["_meta"]["rules"]
        assert "current run" in params["_meta"]["rules"]
        recovery = "okou chat messages --output-dir" in params["_meta"]["rules"]
        assert recovery == (mode in ("missing", "corrupt", "partial"))
        assert ("most recent complete turns" in params["_meta"]["rules"]) == (mode == "partial")
        native = sessions / session
        native.mkdir(parents=True)
        (native / "summary.json").write_text(json.dumps(
            {"info": {"id": session, "cwd": os.getcwd()}}
        ))
        (native / "chat_history.jsonl").write_text(json.dumps(
            {"type": "system", "content": params["_meta"]["rules"]}
        ) + "\n")
        model = "other" if mode == "model" else "grok-4.7"
        send(id=msg["id"], result={"sessionId": session, "models": {"currentModelId": model}})
    elif method == "session/resume":
        assert params["sessionId"] == previous
        session = previous
        native = sessions / session
        assert json.loads((native / "summary.json").read_text())["info"]["id"] == session
        lines = (native / "chat_history.jsonl").read_text().splitlines()
        assert len(lines) == 3 and "current run" in lines[0] and "old reply" in lines[2]
        text(1, "old reply")
        send(id=msg["id"], result={
            "models": {"currentModelId": "grok-4.7"},
            "_meta": {"sessionId": "other" if mode == "wrong-id" else session},
        })
    elif method == "session/close":
        assert params["sessionId"] == session
        send(id=msg["id"], result={})
    elif method == "session/cancel":
        assert params["sessionId"] == session
        (home / "cancelled").touch()
        send(id=first, result={"stopReason": "cancelled", "_meta": {"cancellationCategory": "MidTurnAbort"}})
    elif method == "session/prompt":
        (home / "prompted").touch()
        assert params["sessionId"] == session
        if first is not None:
            if mode == "cancel-steer":
                assert params["prompt"][0]["text"] == "Follow up"
                (home / "queued").touch()
                continue
            # Grok queues the request but writes it only after the preceding turn.
            assert mode == "steer"
            assert params["prompt"][0]["text"] == "/user:demo-review #123 --keep-value a--b"
            text(11, "First")
            complete(first)
        record(type="user", prompt_index=0, content=params["prompt"])
        if first is not None:
            text(11, "First")
            text(12, "Second")
            complete(msg["id"])
            continue
        first = msg["id"]
        assert params["prompt"] == [{"type": "text", "text": "Hello"}]
        if mode in ("missing", "corrupt", "partial", "explicit", "unsaved"):
            text(2, "new reply")
            complete(first)
        elif mode in ("steer", "cancel", "cancel-steer"):
            (home / "ready").touch()
        elif mode == "eof":
            sys.exit(0)
        elif mode == "event-id":
            text("invalid", "unsequenced")
            complete(first)
        elif mode.startswith("search"):
            update(1, "tool_call", toolCallId="search", title="web_search", rawInput={"query": "fixture"})
            if re.fullmatch(rule["matcher"], "web_search"):
                output = "Hook denied"
                update(2, "tool_call_update", toolCallId="search", status="failed",
                       content=[{"type": "content", "content": {"type": "text", "text": output}}])
            else:
                output = "Native search result"
                update(2, "tool_call_update", toolCallId="search", status="completed",
                       rawOutput={"type": "WebSearch", "query": "fixture", "content": output,
                                  "citations": [], "allowed_domains": None})
            text(3, output)
            complete(first)
        elif mode == "denied":
            update(1, "tool_call", toolCallId="edit", title="search_replace")
            update(2, "tool_call_update", toolCallId="edit", status="failed", _meta={"toolNotRun": "rejected"})
            send(id=first, result={"stopReason": "cancelled", "_meta": {"cancellationCategory": "PermissionRejected"}})
        elif mode == "success":
            send(method="session/update", params={"sessionId": "unrelated", "update": {
                "sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "foreign"}}})
            update(1, "tool_call", toolCallId="cmd", title="run_terminal_command", rawInput={"command": "pwd"})
            update(2, "tool_call_update", toolCallId="cmd", status="completed", rawOutput={"exit_code": 0})
            update(3, "tool_call_update", toolCallId="cmd", status="completed")
            update(4, "tool_call", toolCallId="mcp", title="use_tool", rawInput={"tool_name": "demo__echo"})
            update(5, "tool_call_update", toolCallId="mcp", status="completed",
                   rawOutput={"type": "MCP", "output": {"OkayOutput": "echoed"}})
            text(6, "ha")
            text(6, "ha")
            text(7, "ha")
            send(method="_x.ai/session/prompt_complete", params={"sessionId": session, "stopReason": "end_turn"})
            complete(first)
        elif mode == "retry":
            text(7, "partial")
            retry = {
                "sessionId": session,
                "update": {"sessionUpdate": "retry_state", "type": "retrying"},
                "_meta": {"eventId": f"{session}-9"},
            }
            send(method="_x.ai/session_notification", params=retry)
            # Grok can send the retry before the last delta of the failed stream.
            text(8, " stale")
            text(10, "partial answer")
            send(method="_x.ai/session_notification", params=retry)
            complete(first)
        else:
            code, data = {
                "auth": (-32603, {"http_status": 401}),
                "credits": (-32603, {"http_status": 402}),
                "forbidden": (-32603, {"http_status": 403}),
                "forbidden-oauth": (-32603, forbidden(oauth_detail)),
                "forbidden-team": (-32603, forbidden("private [WKE=permissions:team-member-missing-acl]")),
                "forbidden-free": (-32603, forbidden("[WKE=subscription:free-usage-exhausted]")),
                "forbidden-multiple": (-32603, forbidden("[WKE=private] [WKE=subscription:free-usage-exhausted]")),
                "forbidden-rpc": (-32602, forbidden(oauth_detail)),
                "forbidden-envelope": (-32603, {"http_status": 403, "message": oauth_detail}),
                "forbidden-unknown": (-32603, forbidden("quota_exceeded: private [WKE=private:account]")),
                "forbidden-quoted": (-32603, forbidden("private [WKE=subscription:free-usage-exhausted] quoted")),
                "forbidden-malformed": (-32603, {"http_status": 403, "message": ["private"]}),
                "quota-403": (-32603, {**forbidden(oauth_detail), "code": "quota_exceeded"}),
                "gateway": (-32603, {"http_status": 502}),
                "quota": (-32003, {"code": "insufficient_quota", "http_status": 429}),
                "throttle": (-32003, "HTTP 429"),
                "server": (-32603, {"http_status": 503}),
                "unknown": (-32603, {"message": "quoted 401 and 429"}),
            }[mode]
            print("private stderr", file=sys.stderr)
            send(id=first, error={"code": code, "message": "private error", "data": data})
    else:
        raise AssertionError(method)
(home / "closed").touch()
