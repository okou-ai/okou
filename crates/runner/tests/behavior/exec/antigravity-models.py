"""Exercise the installed CLI through the Guest's ACP interface on loopback."""

import asyncio
import json
import os
import re
import socket
import sqlite3
import tempfile
import threading
from contextlib import closing, suppress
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
        instruction_parts = body.get("systemInstruction", {}).get("parts", [])
        finish_reason = "STOP"
        # agy 1.5.29 switched independent ACP titles from preview to stable Flash-Lite.
        if (
            path in (
                "/v1beta/models/gemini-3.1-flash-lite-preview:streamGenerateContent",
                "/v1beta/models/gemini-3.1-flash-lite:streamGenerateContent",
            )
            and effort is None
            and not body.get("tools")
            and any(
                part.get("text", "").startswith("You are a conversation title generator.")
                for part in instruction_parts
            )
        ):
            parts = [{"text": "Fixture conversation"}]
        else:
            self.server.requests.append((path, effort))
            if body.get("tools"):
                self.server.agent_requests.append(body)
            parts = [{"text": self.server.reply}]
            if self.server.prompt_failure is not None:
                status, failure = self.server.prompt_failure
                if status != 200:
                    self.send_payload(status, "application/json", json.dumps(failure))
                    return
                parts = []
                finish_reason = failure
            elif self.server.tool_script is not None or self.server.subagent_tool_script is not None:
                sys_instruction = "\n".join(
                    part.get("text", "") for part in instruction_parts
                )
                if not body.get("tools"):
                    # The real CLI can request a secondary safety assessment.
                    parts = [{"text": "{}"}]
                elif "<Agent System Instructions>" in sys_instruction:
                    if self.server.subagent_tool_script:
                        parts = [
                            {"functionCall": self.server.subagent_tool_script.pop(0)}
                        ]
                elif self.server.tool_script:
                    step = self.server.tool_script.pop(0)
                    parts = step(body) if callable(step) else [{"functionCall": step}]
        response = {
            "candidates": [
                {
                    "content": {
                        "role": "model",
                        "parts": parts,
                    },
                    "finishReason": finish_reason,
                }
            ],
            "usageMetadata": {
                "promptTokenCount": 12,
                "candidatesTokenCount": 4,
                "totalTokenCount": 16,
            },
        }
        self.send_payload(
            200, "text/event-stream", "data: " + json.dumps(response) + "\n\n"
        )

    def send_payload(self, status, content_type, body):
        payload = body.encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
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
                        "user_message_chunk",
                        "tool_call",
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


async def prompt_session(
    client,
    model,
    effort,
    workspace,
    resume,
    append_system_prompt,
    prompt,
    reject_effort,
    check_listing,
):
    result, _ = await client.request(
        "initialize",
        {"protocolVersion": 1, "clientCapabilities": {}},
    )
    assert result["protocolVersion"] == 1, result

    params = {"cwd": str(workspace), "mcpServers": []}
    session_id = resume
    if session_id is None:
        result, _ = await client.request("session/new", params)
        session_id = result["sessionId"]
        assert session_id, result
    else:
        if check_listing:
            listed, _ = await client.request("session/list", {"cwd": str(workspace)})
            assert any(
                item["sessionId"] == session_id
                and item["cwd"] == str(workspace)
                and item.get("updatedAt")
                for item in listed["sessions"]
            ), listed
        params["sessionId"] = session_id
        result, _ = await client.request("session/resume", params)
        assert result.get("sessionId", session_id) == session_id, result
        await client.request("session/close", {"sessionId": session_id})
    if resume is not None or append_system_prompt:
        params["sessionId"] = session_id
        if append_system_prompt:
            params["_meta"] = {
                "antigravity": {"systemPrompt": {"append": append_system_prompt}}
            }
        result, _ = await client.request("session/resume", params)
        assert result.get("sessionId", session_id) == session_id, result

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
        await client.request("session/close", {"sessionId": session_id})
        return session_id, None, []
    # The matching response completes this prompt after its ordered updates.
    result, updates = await client.request(
        "session/prompt",
        {
            "sessionId": session_id,
            "prompt": [{"type": "text", "text": prompt}],
        },
    )
    await client.request("session/close", {"sessionId": session_id})
    return session_id, result, updates


def read_summary_state(home, session_id):
    db = home / ".gemini/antigravity-cli/conversation_summaries.db"
    if not db.exists():
        return None, None
    try:
        conn = sqlite3.connect(f"{db.as_uri()}?mode=ro", uri=True, timeout=0.05)
        try:
            row = conn.execute(
                "SELECT status, step_count, not_fully_idle "
                "FROM conversation_summaries WHERE conversation_id = ?",
                (session_id,),
            ).fetchone()
            return row, None
        finally:
            conn.close()
    except sqlite3.OperationalError as error:
        return None, error


async def wait_for_settled_summary(home, session_id, prior_step_count):
    # In agy 1.5.24, session/prompt returns end_turn before AgentState's async
    # summary callback updates jetbox_summaries_store, and session/close does
    # not flush it. Closing stdin immediately can persist not_fully_idle=1 and
    # make the next process in the same HOME auto-resume the finished session.
    # Store.flushBatch persists jetbox_summaries_proto.pb before syncing
    # conversation_summaries.db, and each completed prompt turn appends at least
    # the user input and planner response steps (>= prior_step_count + 2).
    min_settled_steps = prior_step_count + 2
    last_state = None
    last_error = None
    try:
        async with asyncio.timeout(10):
            while True:
                last_state, last_error = read_summary_state(home, session_id)
                if (
                    last_state is not None
                    and last_state[0] == "CASCADE_RUN_STATUS_IDLE"
                    and last_state[1] >= min_settled_steps
                    and last_state[2] == 0
                ):
                    return
                await asyncio.sleep(0.02)
    except TimeoutError as error:
        raise AssertionError(
            f"agy summary did not settle for {session_id}: "
            f"last={last_state!r}, last_error={last_error!r}, "
            f"min_steps={min_settled_steps}"
        ) from error


async def run_turn(
    model,
    effort,
    home,
    endpoint,
    *extra_args,
    workspace=None,
    resume=None,
    append_system_prompt="",
    prompt="Reply briefly.",
    settings=None,
    extra_env=None,
    reject_effort=False,
    wait_for_summary=False,
    check_listing=False,
):
    prior_step_count = 0
    if wait_for_summary and not reject_effort and resume is not None:
        prior, prior_error = read_summary_state(home, resume)
        assert prior is not None and prior_error is None, (
            resume,
            prior,
            prior_error,
        )
        prior_step_count = prior[1]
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
        **(extra_env or {}),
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
                        append_system_prompt,
                        prompt,
                        reject_effort,
                        check_listing,
                    )
                    if wait_for_summary and not reject_effort:
                        await wait_for_settled_summary(
                            home, outcome[0], prior_step_count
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


async def check_executor_failures(server, endpoint):
    notice_prefix = "\n⚠ agent executor error: "
    context_error = {
        "error": {
            "code": 400,
            "status": "INVALID_ARGUMENT",
            "message": "The input token count (1234) exceeds the maximum number of tokens allowed (1024).",
        }
    }
    not_found_error = {
        "error": {
            "code": 404,
            "status": "NOT_FOUND",
            "message": "Requested entity was not found.",
        }
    }
    overloaded_error = {
        "error": {
            "code": 529,
            "status": "OVERLOADED",
            "message": "The service is overloaded.",
        }
    }
    for status, failure, expected in (
        (
            200,
            "MAX_TOKENS",
            "A response attempt was discarded because its combined reasoning and output exceeded the output token limit",
        ),
        (
            200,
            "SAFETY",
            "A response attempt was blocked by content safety filters",
        ),
        (
            200,
            "OTHER",
            "A response attempt was discarded due to an unspecified provider stop reason",
        ),
        (400, context_error, "Error 400, Message: The input token count"),
        (
            404,
            not_found_error,
            "Error 404, Message: Requested entity was not found., Status: NOT_FOUND",
        ),
        (529, overloaded_error, "Error 529, Message: The service is overloaded."),
    ):
        server.prompt_failure = (status, failure)
        with tempfile.TemporaryDirectory(prefix="agy-executor-failure-") as home:
            _, result, updates = await run_turn(
                "gemini-4-neon", "medium", Path(home), endpoint
            )
        assert result["stopReason"] == "end_turn", (failure, result)
        final = updates[-1]
        assert final["sessionUpdate"] == "agent_message_chunk", (failure, updates)
        warning = final["content"]["text"]
        detail = warning.removeprefix(notice_prefix).removeprefix(
            "generating and executing: "
        )
        assert (
            warning.startswith(notice_prefix)
            and warning.endswith("\n")
            and detail.startswith(expected)
        ), (failure, warning)
    server.prompt_failure = None

    # Executor construction failures also surface as `"\n⚠ ..."` before `end_turn`.
    with tempfile.TemporaryDirectory(prefix="agy-construct-failure-") as root:
        home = Path(root, "home")
        workspace = Path(root, "workspace")
        runtime = Path(root, "runtime")
        workspace.mkdir()
        agent = runtime / ".agents/agents/okou.md"
        agent.parent.mkdir(parents=True)
        agent.write_text(
            "---\nname: okou\ndescription: Invalid tool test\nmainAgent: true\n"
            "subagent: false\ninheritCustomizations: true\ntools:\n"
            "  - view_content_chunk\n---\nOkou.\n"
        )
        _, result, updates = await run_turn(
            "gemini-4-neon",
            "medium",
            home,
            endpoint,
            "--agent",
            "okou",
            "--include-default-customizations=false",
            "--add-dir",
            str(runtime),
            "--add-dir",
            str(workspace),
            workspace=workspace,
        )
        assert result["stopReason"] == "end_turn", result
        warning = updates[-1]["content"]["text"]
        assert (
            warning.startswith("\n⚠ failed to construct executor: ")
            and warning.endswith("\n")
        ), warning


async def check_tool_policy(server, endpoint):
    base_tools = (
        "read_file",
        "edit_file",
        "write_file",
        "run_command",
        "manage_task",
        "update_steps",
        "invoke_subagent",
        "define_subagent",
        "manage_subagents",
        "send_message",
    )

    def okou_md(enable_web_search, enable_image_generation=False):
        tools = list(base_tools)
        if enable_web_search:
            tools.append("search_web")
        if enable_image_generation:
            tools.append("generate_image")
        tool_lines = "\n".join(f"  - {tool}" for tool in tools)
        return (
            "---\nname: okou\ndescription: Okou policy check\nmainAgent: true\n"
            f"subagent: false\ninheritCustomizations: true\ntools:\n{tool_lines}\n---\n"
            "# Identity\nYou are Okou.\n"
        )

    for enable_web_search, enable_image_generation in (
        (False, False),
        (True, False),
        (False, True),
        (True, True),
    ):
        with tempfile.TemporaryDirectory(prefix="agy-tool-policy-") as root:
            home = Path(root, "home")
            workspace = Path(root, "workspace")
            runtime = Path(root, "runtime")
            workspace.mkdir()
            agent = runtime / ".agents/agents/okou.md"
            agent.parent.mkdir(parents=True)
            agent.write_text(okou_md(enable_web_search, enable_image_generation))
            server.agent_requests.clear()
            server.reply = "Policy checked."
            _, result, updates = await run_turn(
                "gemini-4-neon",
                "medium",
                home,
                endpoint,
                "--agent",
                "okou",
                "--dangerously-skip-permissions",
                "--include-default-customizations=false",
                "--add-dir",
                str(runtime),
                "--add-dir",
                str(workspace),
                workspace=workspace,
                settings={
                    "toolPermission": "always-proceed",
                    "enableTerminalSandbox": False,
                    "allowNonWorkspaceAccess": True,
                },
            )
            assert_answer(server, result, updates, "Policy checked.")
            assert server.agent_requests, "missing Okou model request"
            expected = set(base_tools)
            if enable_web_search:
                expected.add("search_web")
            if enable_image_generation:
                expected.add("generate_image")
            for request in server.agent_requests:
                instruction = "\n".join(
                    part.get("text", "") for part in request["systemInstruction"]["parts"]
                )
                assert "You are Okou." in instruction, "missing custom agent identity"
                declared = {
                    decl["name"]
                    for group in request["tools"]
                    for decl in group.get("functionDeclarations", [])
                }
                assert declared == expected, {
                    "missing": sorted(expected - declared),
                    "unexpected": sorted(declared - expected),
                }

    # PreToolUse hooks must also deny disallowed tools invoked by runtime subagents.
    with tempfile.TemporaryDirectory(prefix="agy-subagent-policy-") as root:
        home = Path(root, "home")
        workspace = Path(root, "workspace")
        runtime = Path(root, "runtime")
        workspace.mkdir()
        agent = runtime / ".agents/agents/okou.md"
        agent.parent.mkdir(parents=True)
        agent.write_text(okou_md(False))
        (runtime / ".agents/hooks.json").write_text(
            json.dumps(
                {
                    "okou-tool-policy": {
                        "PreToolUse": [
                            {
                                "matcher": "^(browser_.*|generate_image|run_workflow|search_web|swarm)$",
                                "hooks": [
                                    {
                                        "type": "command",
                                        "command": 'echo \'{"decision":"deny","reason":"This tool is disabled for this Run."}\'',
                                    }
                                ],
                            }
                        ]
                    }
                }
            )
        )
        server.agent_requests.clear()
        server.subagent_tool_script = [
            {
                "name": "generate_image",
                "args": {"Prompt": "a test icon", "ImageName": "icon"},
            },
            {"name": "search_web", "args": {"query": "test"}},
        ]
        server.tool_script = [
            {
                "name": "define_subagent",
                "args": {
                    "Name": "policy_probe",
                    "Description": "Verify hook denial inside subagent",
                    "SystemPrompt": "Call the requested tools.",
                    "EnableWriteTools": True,
                },
            },
            {
                "name": "invoke_subagent",
                "args": {
                    "TypeName": "policy_probe",
                    "Role": "Policy Probe",
                    "Prompt": "Attempt blocked tools.",
                },
            },
        ]
        server.reply = "Subagent policy checked."
        try:
            _, result, updates = await run_turn(
                "gemini-4-neon",
                "medium",
                home,
                endpoint,
                "--agent",
                "okou",
                "--dangerously-skip-permissions",
                "--include-default-customizations=false",
                "--add-dir",
                str(runtime),
                "--add-dir",
                str(workspace),
                workspace=workspace,
                settings={
                    "toolPermission": "always-proceed",
                    "enableTerminalSandbox": False,
                    "allowNonWorkspaceAccess": True,
                },
            )
        finally:
            server.tool_script = None
            server.subagent_tool_script = None
        assert result["stopReason"] == "end_turn", (result, updates)
        subagent_responses = [
            part["functionResponse"]
            for req in server.agent_requests
            if "<Agent System Instructions>"
            in "\n".join(
                p.get("text", "") for p in req.get("systemInstruction", {}).get("parts", [])
            )
            for content in req.get("contents", [])
            for part in content.get("parts", [])
            if "functionResponse" in part
        ]
        denied_tools = {
            resp["name"]
            for resp in subagent_responses
            if "This tool is disabled for this Run." in json.dumps(resp.get("response", {}))
        }
        assert denied_tools == {"generate_image", "search_web"}, subagent_responses


async def check_resume(server, endpoint):
    # A fresh process with the explicitly selected conversation must receive
    # the previous answer, even if another conversation was started meanwhile.
    server.requests.clear()
    with tempfile.TemporaryDirectory(prefix="agy-resume-") as directory:
        home = Path(directory)
        model, effort = "gemini-4-neon", "medium"
        first_rule, next_rule = "First Run fixture rule.", "Second Run fixture rule."
        old_member, new_member = "Initial member fixture.", "Updated member fixture."
        workspace = home / "workspace"
        workspace.mkdir()
        runtime = home / "runtime"
        agent = runtime / ".agents/agents/okou.md"
        agent.parent.mkdir(parents=True)
        agent.write_text(
            "---\nname: okou\ndescription: Resume test\nmainAgent: true\n"
            "inheritCustomizations: true\n---\nUse the custom agent fixture."
        )
        member_file = home / ".gemini/GEMINI.md"
        member_file.parent.mkdir()
        member_file.write_text(old_member)

        async def turn(
            reply,
            member_rule,
            run_rule="",
            *,
            resume=None,
            wait_for_summary=True,
        ):
            server.agent_requests.clear()
            server.reply = reply
            prompt = f"Reply with the words '{reply}'."
            # This exceeds agy's aggregate inline budget for workspace rule files.
            append = ""
            if run_rule:
                append = (
                    f"{run_rule} Follow the active workspace policy.\n" * 2400
                ).rstrip()
            session, result, updates = await run_turn(
                model,
                effort,
                home,
                endpoint,
                "--agent",
                "okou",
                "--include-default-customizations=false",
                "--add-dir",
                str(runtime),
                "--add-dir",
                str(workspace),
                workspace=workspace,
                resume=resume,
                append_system_prompt=append,
                prompt=prompt,
                wait_for_summary=wait_for_summary,
            )
            assert_answer(server, result, updates, reply)
            assert server.agent_requests, f"missing model request for {prompt!r}"
            expected = {member_rule, run_rule} - {""}
            for req in server.agent_requests:
                # A previous conversation left open at EOF can issue a restart
                # notice here before agy handles this Run's actual user input.
                assert any(
                    prompt in part.get("text", "")
                    for content in req["contents"]
                    if content.get("role") == "user"
                    for part in content["parts"]
                ), f"unexpected background model request during {prompt!r}"
                instruction = "\n".join(
                    part.get("text", "") for part in req["systemInstruction"]["parts"]
                )
                assert "Use the custom agent fixture." in instruction
                if run_rule:
                    assert append in instruction, f"incomplete Run prompt for {reply!r}"
                    append_index = instruction.index(append)
                    for builtin_tag in ("<artifacts>", "<communication_style>"):
                        if builtin_tag in instruction:
                            assert instruction.index(builtin_tag) < append_index, (
                                builtin_tag,
                                reply,
                            )
                actual = {
                    rule
                    for rule in (first_rule, next_rule, old_member, new_member)
                    if rule in instruction
                }
                assert actual == expected, (actual, expected)
                if resume:
                    assert any(
                        part.get("text", "").strip() == "original conversation"
                        for content in req["contents"]
                        if content.get("role") == "model"
                        for part in content["parts"]
                    ), "the resumed model request did not include the earlier answer"
            return session

        conversation = await turn("original conversation", old_member, first_rule)
        other = await turn("other conversation", old_member)
        assert other != conversation, conversation
        member_file.write_text(new_member)
        await turn(
            "resumed conversation",
            new_member,
            next_rule,
            resume=conversation,
        )
        await turn(
            "resumed without a Run append",
            new_member,
            resume=conversation,
            wait_for_summary=False,
        )


async def check_pruned_resume(server, endpoint):
    with tempfile.TemporaryDirectory(prefix="agy-pruned-") as root:
        home = Path(root, "seed")
        restored = Path(root, "restored")
        work = Path(root, "workspace")
        work.mkdir()

        async def turn(home, prompt, resume=None, **options):
            return await run_turn(
                "gemini-4-neon",
                "low",
                home,
                endpoint,
                workspace=work,
                resume=resume,
                prompt=prompt,
                **options,
            )

        server.reply = "Initial answer"
        session, _, _ = await turn(home, "Start a conversation.")
        server.reply = "First native checkpoint"
        await turn(home, "/compact", session)
        relative = Path(".gemini/antigravity-cli/conversations", session + ".db")
        path = restored / relative
        path.parent.mkdir(parents=True)
        # Restore just the consolidated DB. No summary index or brain files
        # from the seed Home should help the CLI find or resume this session.
        with closing(sqlite3.connect(home / relative)) as source, closing(
            sqlite3.connect(path)
        ) as db:
            source.backup(db)
            assert db.execute("PRAGMA user_version").fetchone() == (1,)
            # An added table or column can make the Rust exporter refuse a
            # future build even when the old DELETE statements still work.
            columns = {
                name: " ".join(
                    col for (col,) in db.execute(
                        "SELECT name FROM pragma_table_xinfo(?) ORDER BY cid", (name,)
                    )
                )
                for (name,) in db.execute("SELECT name FROM sqlite_schema WHERE type='table'")
            }
            assert columns == {
                "battle_mode_infos": "idx data",
                "executor_metadata": "idx data",
                "gen_metadata": "idx data size",
                "parent_references": "idx data",
                "steps": (
                    "idx step_type status has_subtrajectory metadata error_details "
                    "permissions task_details render_info step_payload step_format"
                ),
                "trajectory_meta": "trajectory_id cascade_id trajectory_type source",
                "trajectory_metadata_blob": "id data",
            }, columns
            assert db.execute(
                "SELECT NOT EXISTS (SELECT 1 FROM battle_mode_infos) "
                "AND NOT EXISTS (SELECT 1 FROM parent_references) "
                "AND NOT EXISTS (SELECT 1 FROM steps WHERE has_subtrajectory IS NOT 0)"
            ).fetchone() == (1,)
            db.executescript(
                "PRAGMA journal_mode=DELETE;"
                "DELETE FROM gen_metadata; DELETE FROM executor_metadata; VACUUM;"
            )
            assert db.execute("PRAGMA integrity_check(1)").fetchone() == ("ok",)
            checkpoint = db.execute(
                "SELECT max(idx) FROM steps WHERE step_type=23 AND status=3"
            ).fetchone()[0]
            assert checkpoint and checkpoint > 0
            db.executescript(
                "DELETE FROM steps WHERE idx < ("
                "SELECT max(idx) FROM steps WHERE step_type=23 AND status=3); VACUUM;"
            )
            assert db.execute("PRAGMA integrity_check(1)").fetchone() == ("ok",)
            assert db.execute("SELECT min(idx) FROM steps").fetchone() == (checkpoint,)
        assert list(path.parent.iterdir()) == [path]

        tool_file = work / "check.txt"
        tool_file.write_text("Result from the restored session")
        server.tool_script = [{"name": "read_file", "args": {"Path": str(tool_file)}}]
        server.agent_requests.clear()
        server.reply = "Read the file"
        _, result, updates = await turn(
            restored, "Read check.txt.", session, check_listing=True
        )
        assert_answer(server, result, updates, server.reply)
        assert not server.tool_script
        server.tool_script = None
        contents = json.dumps(server.agent_requests[-1]["contents"])
        assert "First native checkpoint" in contents and tool_file.read_text() in contents
        server.reply = "Second native checkpoint"
        await turn(restored, "/compact", session)
        with closing(sqlite3.connect(path)) as db:
            checkpoints = db.execute(
                "SELECT idx FROM steps WHERE step_type=23 AND status=3 ORDER BY idx"
            ).fetchall()
            assert len(checkpoints) == 2 and checkpoints[0] == (checkpoint,), checkpoints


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
            server.agent_requests.clear()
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
                "Use the Okou fixture system rule."
                in json.dumps(req["systemInstruction"])
                for req in server.agent_requests
            ), family
            # agy emits a fast tool's completion as its initial `tool_call`
            # (with no follow-up `tool_call_update`) when it finishes before
            # ACP observes an `in_progress` snapshot.
            assert any(
                update["sessionUpdate"] in ("tool_call", "tool_call_update")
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
        runtime = Path(root, "runtime")
        agents = runtime / ".agents"
        agents.mkdir(parents=True)
        skills = home / ".agents/skills"
        (agents / "skills.json").write_text(
            json.dumps({"entries": [{"path": str(skills)}]})
        )
        skill = skills / "okou-fixture"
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
        server.agent_requests.clear()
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
            "--include-default-customizations=false",
            "--add-dir",
            str(runtime),
            workspace=workspace,
            settings={
                "toolPermission": "always-proceed",
                "enableTerminalSandbox": False,
                "allowNonWorkspaceAccess": True,
            },
        )
        assert_answer(server, result, updates, server.reply)
        initial_context = json.dumps(server.agent_requests[0]["systemInstruction"])
        assert description in initial_context and str(instruction) in initial_context
        contents = json.dumps(server.agent_requests[-1]["contents"])
        assert body in contents and resource_text in contents


async def check_idle_nudge(server, endpoint):
    with tempfile.TemporaryDirectory(prefix="agy-idle-nudge-") as root:
        home = Path(root, "home")
        workspace = Path(root, "workspace")
        workspace.mkdir()
        wakeup_user_texts = []

        def kill_after_idle_wakeup(body):
            contents = body.get("contents", [])
            wakeup_user_texts.append(
                [
                    part["text"]
                    for content in contents
                    if content.get("role") == "user"
                    for part in content.get("parts", [])
                    if "text" in part
                ]
            )
            task_id = None
            for content in contents:
                for part in content.get("parts", []):
                    output = (
                        part.get("functionResponse", {})
                        .get("response", {})
                        .get("output", "")
                    )
                    match = re.search(r"task id:\s*(\S+)", output)
                    if match is not None:
                        task_id = match.group(1)
            if task_id is None:
                return [{"text": "Missing background task id."}]
            return [
                {
                    "functionCall": {
                        "name": "manage_task",
                        "args": {"Action": "kill", "TaskId": task_id},
                    }
                }
            ]

        server.agent_requests.clear()
        server.tool_script = [
            {
                "name": "run_command",
                "args": {
                    "CommandLine": "exec sleep 30",
                    "WaitMsBeforeAsync": 500,
                    "toolSummary": "Background sleep",
                },
            },
            lambda _body: [{"text": "Waiting on background task."}],
            kill_after_idle_wakeup,
        ]
        server.reply = "Killed stalled background task."
        try:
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
                extra_env={"AGY_CLI_BACKGROUND_TASK_IDLE_NUDGE_SECONDS": "1"},
            )
        finally:
            server.tool_script = None
        assert len(wakeup_user_texts) == 1 and any(
            "The conversation has been idle" in text for text in wakeup_user_texts[0]
        ), wakeup_user_texts
        assert_answer(
            server,
            result,
            updates,
            "Waiting on background task.\n\nKilled stalled background task.",
        )
        assert all(
            update["sessionUpdate"] != "user_message_chunk" for update in updates
        ), updates
        # agy emits a fast tool's completion as its initial `tool_call` (with
        # no follow-up `tool_call_update`) when it finishes before ACP observes
        # an `in_progress` snapshot.
        assert any(
            update["sessionUpdate"] in ("tool_call", "tool_call_update")
            and update.get("name") == "manage_task"
            and update.get("status") == "completed"
            for update in updates
        ), updates


async def main():
    with ThreadingHTTPServer(("127.0.0.1", 0), InferenceHandler) as server:
        server.tool_script = None
        server.subagent_tool_script = None
        server.prompt_failure = None
        server.agent_requests = []
        server.requests = []
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            endpoint = f"http://127.0.0.1:{server.server_port}"
            await check_models(server, endpoint)
            await check_executor_failures(server, endpoint)
            await check_tool_policy(server, endpoint)
            await check_resume(server, endpoint)
            await check_pruned_resume(server, endpoint)
            await check_tools(server, endpoint)
            await check_skills(server, endpoint)
            await check_idle_nudge(server, endpoint)
        finally:
            try:
                # Wake the listener so shutdown does not wait for the next poll.
                server.socket.shutdown(socket.SHUT_RDWR)
            finally:
                server.shutdown()
                thread.join()


asyncio.run(main())
