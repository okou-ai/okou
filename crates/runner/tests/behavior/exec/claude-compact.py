import json
import os
import re
import subprocess
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

# The packaged Guest runs this probe directly. The archive test supplies a
# Session file for each cold start, including what the previous CLI appended.
archive_file = Path(sys.argv[2]) if len(sys.argv) > 1 else None
session_id = (
    archive_file.stem if archive_file else "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
)
boundary_id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
summary_id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
old_id = "11111111-1111-4111-8111-111111111111"
reply_id = "22222222-2222-4222-8222-222222222222"
prompt_id = "33333333-3333-4333-8333-333333333333"
date_id = "44444444-4444-4444-8444-444444444444"
requests = []


def response():
    events = [
        (
            "message_start",
            {
                "message": {
                    "id": "msg_next",
                    "type": "message",
                    "role": "assistant",
                    "model": "claude-sonnet-4-6",
                    "content": [],
                    "stop_reason": None,
                    "stop_sequence": None,
                    "usage": {"input_tokens": 15, "output_tokens": 1},
                }
            },
        ),
        (
            "content_block_start",
            {"index": 0, "content_block": {"type": "text", "text": ""}},
        ),
        (
            "content_block_delta",
            {"index": 0, "delta": {"type": "text_delta", "text": "PROBE_ANSWER"}},
        ),
        ("content_block_stop", {"index": 0}),
        (
            "message_delta",
            {
                "delta": {"stop_reason": "end_turn", "stop_sequence": None},
                "usage": {"output_tokens": 3},
            },
        ),
        ("message_stop", {}),
    ]
    return "".join(
        f"event: {kind}\ndata: {json.dumps({'type': kind, **data})}\n\n"
        for kind, data in events
    ).encode()


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("content-length", "0"))
        payload = self.rfile.read(length)
        if self.path.split("?")[0] != "/v1/messages":
            self.send_error(404)
            return
        messages = json.loads(payload)["messages"]
        markers = [
            (message["role"], marker)
            for message in messages
            for marker in re.findall(r"PROBE_[A-Z]+", json.dumps(message["content"]))
        ]
        tools = [
            (block["type"], block.get("id") or block.get("tool_use_id"))
            for message in messages
            if isinstance(message["content"], list)
            for block in message["content"]
            if block["type"] in ("tool_use", "tool_result")
        ]
        requests.append((markers, tools))
        body = response()
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, _format, *_args):
        pass


def histories(workspace, version):
    common = {
        "isSidechain": False,
        "userType": "external",
        "cwd": str(workspace),
        "sessionId": session_id,
        "version": version,
        "gitBranch": "",
    }
    records = [
        {
            "type": "user",
            "uuid": old_id,
            "parentUuid": None,
            "message": {"role": "user", "content": "PROBE_OLD"},
        },
        {
            "type": "assistant",
            "uuid": reply_id,
            "parentUuid": old_id,
            "message": {
                "id": "msg_synthetic",
                "role": "assistant",
                "content": [
                    {"type": "text", "text": "PROBE_REPLY"},
                    {
                        "type": "tool_use",
                        "id": "toolu_read",
                        "name": "Read",
                        "input": {"file_path": "/tmp/PROBE_TOOL"},
                    },
                ],
            },
        },
        {
            "type": "user",
            "uuid": prompt_id,
            "parentUuid": reply_id,
            "message": {
                "role": "user",
                "content": [
                    {
                        "type": "tool_result",
                        "tool_use_id": "toolu_read",
                        "content": "PROBE_RESULT",
                    },
                    {"type": "text", "text": "PROBE_PROMPT"},
                ],
            },
        },
        {
            "type": "system",
            "subtype": "compact_boundary",
            "content": "Conversation compacted",
            "isMeta": False,
            "uuid": boundary_id,
            "parentUuid": None,
            "logicalParentUuid": prompt_id,
            "compactMetadata": {
                "trigger": "auto",
                "preTokens": 100,
                "preservedMessages": {
                    "anchorUuid": summary_id,
                    "uuids": [reply_id, prompt_id],
                },
                "preservedSegment": {
                    "anchorUuid": summary_id,
                    "headUuid": reply_id,
                    "tailUuid": prompt_id,
                },
            },
        },
        {
            "type": "attachment",
            "uuid": date_id,
            "parentUuid": boundary_id,
            "attachment": {"type": "date", "date": "2026-01-01"},
        },
        {
            "type": "user",
            "uuid": summary_id,
            "parentUuid": date_id,
            "message": {"role": "user", "content": "PROBE_SUMMARY"},
            "isCompactSummary": True,
        },
    ]

    def encode(rows):
        return [
            json.dumps(
                {**common, "timestamp": f"2026-01-01T00:00:00.{i:03d}Z", **row},
                separators=(",", ":"),
            )
            + "\n"
            for i, row in enumerate(rows)
        ]

    # The legacy parent chain includes a progress link and skips a sibling.
    legacy = records[3]["compactMetadata"].copy()
    del legacy["preservedMessages"]
    sibling = {
        **records[2],
        "uuid": "55555555-5555-4555-8555-555555555555",
        "message": {"role": "user", "content": "PROBE_SIBLING"},
    }
    progress = {
        "type": "progress",
        "uuid": "66666666-6666-4666-8666-666666666666",
        "parentUuid": reply_id,
        "parentToolUseID": "toolu_read",
        "data": {"type": "hook_progress", "hookEvent": "PreToolUse"},
    }
    segment = encode(
        [
            records[0],
            records[1],
            sibling,
            progress,
            {**records[2], "parentUuid": progress["uuid"]},
            {**records[3], "compactMetadata": legacy},
            *records[4:],
        ]
    )
    lines = encode(records)
    return {
        "original": "".join(lines).encode(),
        "reordered": "".join([lines[0], lines[2], lines[1], *lines[3:]]).encode(),
        "legacy": "".join(segment).encode(),
    }


def run_probes(root, port):
    claude = os.environ.get("CLAUDE_TEST_BIN", "/usr/local/bin/claude")
    workspace = (
        Path(root) / "workspace" if archive_file else Path("/home/user/workspace")
    )
    if archive_file:
        workspace.mkdir()
    env = {
        "PATH": os.environ["PATH"],
        "HOME": root,
        "CLAUDE_CONFIG_DIR": f"{root}/.claude",
        "ANTHROPIC_BASE_URL": f"http://127.0.0.1:{port}",
        "ANTHROPIC_API_KEY": "synthetic-loopback-only",
        "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC": "1",
        "DISABLE_AUTOUPDATER": "1",
    }

    project_dir = (
        Path(root) / ".claude/projects" / re.sub("[^a-zA-Z0-9]", "-", str(workspace))
    )
    project_dir.mkdir(parents=True)
    history_file = project_dir / f"{session_id}.jsonl"

    def probe(history, resume, prompt="PROBE_NEXT"):
        history_file.write_bytes(history)
        requests.clear()
        resumed = subprocess.run(
            [claude, *resume, "--print", prompt],
            cwd=workspace,
            env=env,
            capture_output=True,
            text=True,
            timeout=30,
            check=False,
        )
        assert resumed.returncode == 0, resumed.stdout + resumed.stderr
        assert "PROBE_ANSWER" in resumed.stdout, resumed.stdout
        expected = [
            ("user", "PROBE_SUMMARY"),
            ("assistant", "PROBE_REPLY"),
            ("assistant", "PROBE_TOOL"),
            ("user", "PROBE_RESULT"),
            ("user", "PROBE_PROMPT"),
            ("user", "PROBE_NEXT"),
        ]
        if prompt == "PROBE_FINAL":
            expected.extend([("assistant", "PROBE_ANSWER"), ("user", "PROBE_FINAL")])
        tools = [("tool_use", "toolu_read"), ("tool_result", "toolu_read")]
        assert (expected, tools) in requests, f"Unexpected resumed context: {requests}"
        continued = history_file.read_bytes()
        assert continued.startswith(history)
        appended = [json.loads(line) for line in continued[len(history) :].splitlines()]
        assert any(row.get("sessionId") == session_id for row in appended)
        assert all(row.get("sessionId", session_id) == session_id for row in appended)
        return continued

    if archive_file and sys.argv[1] in ("PROBE_NEXT", "PROBE_FINAL"):
        archive_file.write_bytes(
            probe(archive_file.read_bytes(), ["--continue"], sys.argv[1])
        )
        return

    version = subprocess.check_output(
        [claude, "--version"],
        env=env,
        cwd=workspace,
        text=True,
        timeout=10,
    ).split()[0]
    samples = histories(workspace, version)
    if archive_file:
        original = samples[sys.argv[1]]
        probe(original, ["--continue"])
        archive_file.write_bytes(original)
    else:
        probe(samples["original"], ["--resume", session_id])
        for sample in samples.values():
            probe(sample.split(b"\n", 1)[1], ["--continue"])


with (
    tempfile.TemporaryDirectory(prefix="claude-compact-smoke-") as root,
    ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server,
):
    server_thread = threading.Thread(
        target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
    )
    server_thread.start()
    try:
        run_probes(root, server.server_port)
    finally:
        server.shutdown()
        server_thread.join()
