"""Exercise the installed CLI through the Guest's ACP interface on loopback."""

import asyncio
import json
import os
import socket
import tempfile
import threading
from contextlib import suppress
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit


class InferenceHandler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        path = urlsplit(self.path).path
        effort = (
            body.get("generationConfig", {})
            .get("thinkingConfig", {})
            .get("thinkingLevel")
        )
        if (path, effort) == (
            "/v1beta/models/gemini-3.1-flash-lite-preview:streamGenerateContent",
            None,
        ):
            # ACP can generate a title independently of the prompt.
            parts = [{"text": "Fixture conversation"}]
        else:
            self.server.requests.append((path, effort))
            if body.get("tools"):
                self.server.last_contents = body["contents"]
            parts = [{"text": self.server.reply}]
            if self.server.tool_script is not None:
                if not body.get("tools"):
                    # The real CLI can request a secondary safety assessment.
                    parts = [{"text": "{}"}]
                else:
                    self.server.system_instructions.append(
                        body.get("systemInstruction", {})
                    )
                    if self.server.tool_script:
                        parts = [{"functionCall": self.server.tool_script.pop(0)}]
        response = {
            "candidates": [
                {
                    "content": {
                        "role": "model",
                        "parts": parts,
                    },
                    "finishReason": "STOP",
                }
            ],
            "usageMetadata": {
                "promptTokenCount": 12,
                "candidatesTokenCount": 4,
                "totalTokenCount": 16,
            },
        }
        payload = ("data: " + json.dumps(response) + "\n\n").encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, _format, *_args):
        pass


class AcpClient:
    def __init__(self, process):
        self.process = process
        self.request_id = 0

    async def request(self, method, params, *, error_code=None):
        self.request_id += 1
        request = {
            "jsonrpc": "2.0",
            "id": self.request_id,
            "method": method,
            "params": params,
        }
        self.process.stdin.write((json.dumps(request) + "\n").encode())
        await self.process.stdin.drain()
        updates = []
        while line := await self.process.stdout.readline():
            message = json.loads(line)
            assert message["jsonrpc"] == "2.0", (method, message)
            if message.get("method") == "session/update" and "id" not in message:
                notification = message["params"]
                if "sessionId" in params:
                    assert notification["sessionId"] == params["sessionId"], (
                        method,
                        notification["sessionId"],
                        params["sessionId"],
                    )
                if method == "session/prompt":
                    update = notification["update"]
                    if update["sessionUpdate"] in (
                        "agent_message_chunk",
                        "tool_call_update",
                    ):
                        updates.append(update)
                continue
            assert "method" not in message and message.get("id") == self.request_id, (
                method,
                message,
            )
            if error_code is not None:
                assert message.get("error", {}).get("code") == error_code, message
                return None, updates
            assert "error" not in message, (method, message)
            return message["result"], updates
        raise AssertionError(f"agy closed stdout before answering {method}")


async def prompt_session(client, model, effort, workspace, resume, reject_effort):
    result, _ = await client.request(
        "initialize",
        {"protocolVersion": 1, "clientCapabilities": {}},
    )
    assert result["protocolVersion"] == 1, result

    params = {"cwd": str(workspace), "mcpServers": []}
    if resume is None:
        result, _ = await client.request("session/new", params)
    else:
        result, _ = await client.request(
            "session/resume", {**params, "sessionId": resume}
        )
    session_id = result["sessionId"]
    assert session_id and (resume is None or session_id == resume), (resume, result)

    await client.request(
        "session/set_mode", {"sessionId": session_id, "modeId": "accept-edits"}
    )
    await client.request(
        "session/set_config_option",
        {"sessionId": session_id, "configId": "model", "value": model},
    )
    await client.request(
        "session/set_config_option",
        {"sessionId": session_id, "configId": "thought_level", "value": effort},
        error_code=-32602 if reject_effort else None,
    )
    if reject_effort:
        return session_id, None, []
    # The matching response completes this prompt after its ordered updates.
    result, updates = await client.request(
        "session/prompt",
        {
            "sessionId": session_id,
            "prompt": [{"type": "text", "text": "Reply briefly."}],
        },
    )
    return session_id, result, updates


async def run_turn(
    model,
    effort,
    home,
    endpoint,
    *extra_args,
    workspace=None,
    resume=None,
    settings=None,
    reject_effort=False,
):
    config = home / ".gemini/antigravity-cli/settings.json"
    config.parent.mkdir(parents=True, exist_ok=True)
    config.write_text(json.dumps({"modelProvider": "gemini", **(settings or {})}))
    # This synthetic key selects the local Gemini protocol fixture. Never inherit
    # a real key, a Google account, a keyring session, or a remote model endpoint.
    env = {
        "PATH": os.environ["PATH"],
        "HOME": str(home),
        "AGY_CLI_DISABLE_AUTO_UPDATE": "true",
        "GEMINI_API_KEY": "loopback-fixture",
        "GOOGLE_GEMINI_BASE_URL": endpoint,
        "HTTP_PROXY": endpoint,
        "HTTPS_PROXY": endpoint,
        "NO_PROXY": "127.0.0.1",
    }
    workspace = workspace or home
    with tempfile.TemporaryFile() as stderr:
        try:
            async with asyncio.timeout(15):
                process = await asyncio.create_subprocess_exec(
                    "agy",
                    "acp",
                    "--disable-telemetry",
                    *extra_args,
                    env=env,
                    cwd=workspace,
                    stdin=asyncio.subprocess.PIPE,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=stderr,
                )
                try:
                    outcome = await prompt_session(
                        AcpClient(process),
                        model,
                        effort,
                        workspace,
                        resume,
                        reject_effort,
                    )
                    # Let agy checkpoint the conversation before another process resumes it.
                    process.stdin.close()
                    await process.communicate()
                    assert process.returncode == 0, process.returncode
                    return outcome
                finally:
                    if process.returncode is None:
                        with suppress(ProcessLookupError):
                            process.kill()
                        await process.communicate()
        except (AssertionError, TimeoutError) as error:
            stderr_size = stderr.seek(0, os.SEEK_END)
            stderr.seek(max(0, stderr_size - 4096))
            raise AssertionError(
                {
                    "model": model,
                    "effort": effort,
                    "error": repr(error),
                    "stderr": stderr.read().decode(errors="replace"),
                }
            ) from error


def assert_answer(server, result, updates, expected):
    response = "".join(
        update["content"]["text"]
        for update in updates
        if update["sessionUpdate"] == "agent_message_chunk"
        and update["content"]["type"] == "text"
    )
    assert result["stopReason"] == "end_turn" and response.strip() == expected, {
        "expected_response": expected,
        "response": response,
        "result": result,
        "updates": updates,
        "fixture_requests": server.requests,
    }


async def check_models(server, endpoint):
    server.reply = "fixture answer"
    for family in ("neon", "carbon", "hydrogen"):
        model = f"gemini-4-{family}"
        for effort in ("low", "medium", "high", "xhigh"):
            server.requests.clear()
            reject_effort = family == "carbon" and effort == "xhigh"
            with tempfile.TemporaryDirectory(prefix="agy-model-") as home:
                _, result, updates = await run_turn(
                    model, effort, Path(home), endpoint, reject_effort=reject_effort
                )
            if reject_effort:
                assert not server.requests, server.requests
                continue
            assert server.requests == [
                (f"/v1beta/models/{model}:streamGenerateContent", effort.upper())
            ], (model, effort, server.requests)
            assert_answer(server, result, updates, "fixture answer")
            assert result["usage"]["totalTokens"] == 16, (model, effort, result)


async def check_resume(server, endpoint):
    # A fresh process with the explicitly selected conversation must receive
    # the previous answer, even if another conversation was started meanwhile.
    server.requests.clear()
    with tempfile.TemporaryDirectory(prefix="agy-resume-") as directory:
        home = Path(directory)
        model, effort = "gemini-4-neon", "medium"
        server.reply = "original conversation"
        conversation, result, updates = await run_turn(model, effort, home, endpoint)
        assert_answer(server, result, updates, "original conversation")
        server.reply = "other conversation"
        other, result, updates = await run_turn(model, effort, home, endpoint)
        assert other != conversation, conversation
        assert_answer(server, result, updates, "other conversation")
        server.reply = "resumed conversation"
        _, result, updates = await run_turn(
            model, effort, home, endpoint, resume=conversation
        )
        assert_answer(server, result, updates, "resumed conversation")
        assert any(
            part.get("text", "").strip() == "original conversation"
            for content in server.last_contents
            if content.get("role") == "model"
            for part in content["parts"]
        ), "the resumed model request did not include the earlier answer"


async def check_tools(server, endpoint):
    for family in ("neon", "carbon", "hydrogen"):
        with tempfile.TemporaryDirectory(prefix="agy-tools-") as root:
            # Match the Guest ordering where /home/user/workspace precedes /tmp.
            work = Path(root, "a-workspace")
            rules = Path(root, "z-instructions")
            home = Path(root, "home")
            for directory in (work, rules, home):
                directory.mkdir()
            (rules / "AGENTS.md").write_text("Use the Okou fixture system rule.")
            (work / "test_answer.py").write_text(
                "from unittest import TestCase\nfrom answer import answer\n"
                "class Check(TestCase):\n    def test_answer(self):\n        self.assertEqual(answer, 42)\n"
            )
            server.tool_script = [
                {
                    "name": "write_file",
                    "args": {
                        "Path": str(work / "answer.py"),
                        "Content": "answer = 42\n",
                    },
                },
                {
                    "name": "run_command",
                    "args": {
                        "CommandLine": "python3 -B -m unittest -q test_answer && echo AGY_TEST_PASSED",
                        "toolSummary": "Run workspace test",
                        "WaitMsBeforeAsync": 5000,
                    },
                },
            ]
            server.reply = "Finished the workspace test."
            server.requests.clear()
            server.system_instructions.clear()
            _, result, updates = await run_turn(
                f"gemini-4-{family}",
                "medium",
                home,
                endpoint,
                "--add-dir",
                str(rules),
                "--add-dir",
                str(work),
                workspace=work,
                settings={
                    "toolPermission": "proceed-in-sandbox",
                    "enableTerminalSandbox": True,
                    "allowNonWorkspaceAccess": False,
                    "useG1Credits": False,
                },
            )
            assert_answer(server, result, updates, "Finished the workspace test.")
            assert (work / "answer.py").read_text().strip() == "answer = 42", family
            assert not server.tool_script, family
            assert any(
                "Use the Okou fixture system rule." in json.dumps(s)
                for s in server.system_instructions
            ), family
            assert any(
                update["sessionUpdate"] == "tool_call_update"
                and update.get("name") == "run_command"
                and update.get("status") == "completed"
                and "AGY_TEST_PASSED" in update.get("rawOutput", {}).get("output", "")
                for update in updates
            ), (family, updates)


async def check_skills(server, endpoint):
    with tempfile.TemporaryDirectory(prefix="agy-skills-") as root:
        home = Path(root, "home")
        workspace = Path(root, "workspace")
        workspace.mkdir()
        skill = home / ".gemini/skills/okou-fixture"
        skill.mkdir(parents=True)
        instruction = skill / "SKILL.md"
        resource = skill / "reference.md"
        description = "Discover the Okou ACP skill fixture."
        body = "Use the bundled reference.md when reading this fixture."
        resource_text = "Okou ACP bundled reference content."
        instruction.write_text(
            f"---\nname: okou-fixture\ndescription: {description}\n---\n\n{body}\n"
        )
        resource.write_text(resource_text)
        server.system_instructions.clear()
        server.tool_script = [
            {"name": "read_file", "args": {"Path": str(instruction)}},
            {"name": "read_file", "args": {"Path": str(resource)}},
        ]
        server.reply = "Read the Okou fixture skill."
        _, result, updates = await run_turn(
            "gemini-4-neon",
            "medium",
            home,
            endpoint,
            "--dangerously-skip-permissions",
            workspace=workspace,
            settings={
                "toolPermission": "always-proceed",
                "enableTerminalSandbox": False,
                "allowNonWorkspaceAccess": True,
            },
        )
        assert_answer(server, result, updates, server.reply)
        initial_context = json.dumps(server.system_instructions[0])
        assert description in initial_context and str(instruction) in initial_context
        contents = json.dumps(server.last_contents)
        assert body in contents and resource_text in contents


async def main():
    with ThreadingHTTPServer(("127.0.0.1", 0), InferenceHandler) as server:
        server.tool_script = None
        server.system_instructions = []
        server.requests = []
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            endpoint = f"http://127.0.0.1:{server.server_port}"
            await check_models(server, endpoint)
            await check_resume(server, endpoint)
            await check_tools(server, endpoint)
            await check_skills(server, endpoint)
        finally:
            try:
                # Wake the listener so shutdown does not wait for the next poll.
                server.socket.shutdown(socket.SHUT_RDWR)
            finally:
                server.shutdown()
                thread.join()


asyncio.run(main())
