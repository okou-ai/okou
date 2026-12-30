import json
import os
import re
import socket
import subprocess
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

session_id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
boundary_id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
summary_id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
old_id = "11111111-1111-4111-8111-111111111111"
reply_id = "22222222-2222-4222-8222-222222222222"
prompt_id = "33333333-3333-4333-8333-333333333333"
date_id = "44444444-4444-4444-8444-444444444444"
requests = []


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("content-length", "0"))
        payload = self.rfile.read(length)
        if self.path.split("?")[0] == "/v1/messages":
            messages = json.loads(payload)["messages"]
            requests.append(re.findall(r"PROBE_[A-Z]+", json.dumps(messages)))
        body = json.dumps(
            {
                "type": "error",
                "error": {
                    "type": "invalid_request_error",
                    "message": "loopback compatibility probe",
                },
            }
        ).encode()
        self.send_response(400)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, _format, *_args):
        pass


with tempfile.TemporaryDirectory(prefix="claude-compact-smoke-") as root:
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        port = server.server_port
        env = os.environ.copy()
        env.update(
            {
                "HOME": root,
                "CLAUDE_CONFIG_DIR": f"{root}/.claude",
                "ANTHROPIC_BASE_URL": f"http://127.0.0.1:{port}",
                "CLAUDE_CODE_OAUTH_TOKEN": (
                    "sk-ant-oat01-"
                    + "synthetic-no-provider-authority".ljust(93, "0")
                    + "AA"
                ),
                "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC": "1",
                "DISABLE_AUTOUPDATER": "1",
                "NO_PROXY": "127.0.0.1,localhost",
                "no_proxy": "127.0.0.1,localhost",
            }
        )

        def run_claude(*args):
            return subprocess.run(
                [
                    "/usr/local/bin/claude",
                    *args,
                    "--output-format",
                    "stream-json",
                    "--verbose",
                ],
                cwd="/home/user/workspace",
                env=env,
                capture_output=True,
                text=True,
                timeout=30,
                check=False,
            )

        # Let Claude create its isolated config metadata, then replace only the
        # session JSONL with the compact generation under test.
        run_claude(
            "--session-id",
            session_id,
            "--print",
            "seed compatibility metadata",
        )
        project_dir = Path(root) / ".claude/projects/-home-user-workspace"
        history_file = project_dir / f"{session_id}.jsonl"
        assert history_file.is_file(), (
            "Claude metadata seed did not create session history"
        )
        version = subprocess.check_output(
            ["/usr/local/bin/claude", "--version"],
            text=True,
        ).split()[0]
        common = {
            "isSidechain": False,
            "userType": "external",
            "cwd": "/home/user/workspace",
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
                    "content": [{"type": "text", "text": "PROBE_REPLY"}],
                },
            },
            {
                "type": "user",
                "uuid": prompt_id,
                "parentUuid": reply_id,
                "message": {"role": "user", "content": "PROBE_PROMPT"},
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
                ) + "\n"
                for i, row in enumerate(rows)
            ]

        lines = encode(records)
        # The legacy format follows parents past a sibling on another branch.
        legacy = records[3]["compactMetadata"].copy()
        del legacy["preservedMessages"]
        sibling = {
            **records[2],
            "uuid": "55555555-5555-4555-8555-555555555555",
            "message": {"role": "user", "content": "PROBE_SIBLING"},
        }
        segment = encode([
            records[1], sibling, records[2],
            {**records[3], "compactMetadata": legacy}, *records[4:],
        ])

        # Claude can resume and append even if the preserved turn is missing.
        # Compare the original with the exported suffix, including a file
        # whose write order differs from the logical order in the UUID list.
        for history, resume in (
            (lines, ["--resume", session_id]),
            (lines[1:], ["--continue"]),
            ([lines[2], lines[1], *lines[3:]], ["--continue"]),
            (segment, ["--continue"]),
        ):
            history_file.write_text("".join(history))
            requests.clear()
            resumed = run_claude(*resume, "--print", "PROBE_NEXT")
            output = resumed.stdout + resumed.stderr
            assert "No conversation found with session ID" not in output, output
            assert [
                "PROBE_SUMMARY", "PROBE_REPLY", "PROBE_PROMPT", "PROBE_NEXT"
            ] in requests, f"Unexpected resumed context: {requests}"

            retained = [
                json.loads(line)
                for line in history_file.read_text().splitlines()
            ]
            appended = retained[len(history) :]
            assert any(
                record.get("sessionId") == session_id
                for record in appended
            ), "Claude appended no record for the resumed session"
            assert all(
                record.get("sessionId", session_id) == session_id
                for record in retained
            ), "Claude changed the session ID while appending"

        try:
            server.socket.shutdown(socket.SHUT_RDWR)
        finally:
            server.shutdown()
            server_thread.join()
