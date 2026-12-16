"""Helpers for direct WebSocket inspection tests and production-hook delivery."""

import json
from collections.abc import Generator

import mitm_addon
from tests.model_provider_websocket_helpers import append_websocket_message
from tests.repeated_bytes_helpers import repeat_marker


def run_steps[Result](steps: Generator[None, None, Result]) -> Result:
    """Collect the final observation for tests that exercise the parser directly."""
    while True:
        try:
            next(steps)
        except StopIteration as completed:
            return completed.value


def costly_message(side, repetitions):
    text = "中"
    if side == "client":
        event = {
            "type": "response.create",
            "input": [{"role": "user", "content": [{"type": "input_text", "text": text}]}],
        }
    else:
        response: dict = {"id": "resp_costly", "model": "gpt-5.5"}
        if side == "terminal":
            response["output"] = [{"content": [{"type": "output_text", "text": text}]}]
            response["usage"] = {"input_tokens": 9, "output_tokens": 4}
        else:
            response["instructions"] = text
        event = {
            "type": "response.completed" if side == "terminal" else "response.created",
            "response": response,
        }
    envelope = json.dumps(event).encode()
    return repeat_marker(envelope, b"\\u4e2d", repetitions)


async def deliver(flow, body, *, from_client=False):
    message = append_websocket_message(flow, from_client=from_client, content=body)
    completion = mitm_addon.websocket_message(flow)
    if completion is not None:
        await completion
    assert message.content == body
    assert not message.dropped
    return message
