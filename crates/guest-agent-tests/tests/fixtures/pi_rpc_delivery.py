#!/usr/bin/python3
"""Official RPC peer replaying the supplied event stream."""
import json
import os
import sys


def emit(record):
    print(json.dumps(record, ensure_ascii=False, separators=(",", ":")), flush=True)


def command(expected):
    line = sys.stdin.readline()
    with open(os.environ["PI_COMMANDS_PATH"], "a", encoding="utf-8") as output:
        output.write(line)
    record = json.loads(line)
    assert record["type"] == expected
    return record


state = command("get_state")
emit({"id": state["id"], "type": "response", "command": "get_state", "success": True,
      "data": {"sessionId": os.environ["PI_SESSION_ID"], "sessionFile": os.environ["PI_SESSION_PATH"]}})
prompt = command("prompt")
emit({"id": prompt["id"], "type": "response", "command": "prompt", "success": True})
with open(os.environ["PI_EVENTS_PATH"], encoding="utf-8") as source:
    for line in source:
        print(line, end="", flush=True)
emit({"type": "agent_settled"})
assert sys.stdin.readline() == ""
