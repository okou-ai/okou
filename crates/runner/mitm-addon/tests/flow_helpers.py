"""Shared mitm flow helpers for mitm-addon tests."""

from collections.abc import Awaitable, Callable, Iterable
from typing import Literal

from mitmproxy import http

import response_streaming
from tests.deferred_callback_helpers import cancel_on_next_loop_turn


def header_map(values: dict[str, str]) -> http.Headers:
    return http.Headers([(name.encode(), value.encode()) for name, value in values.items()])


def response_stream(flow: http.HTTPFlow) -> Callable[[bytes], bytes | Iterable[bytes]]:
    assert flow.response is not None
    stream = flow.response.stream
    assert callable(stream)
    return stream


async def interrupt_buffered_response_inspection(
    flow: http.HTTPFlow,
    completion: Awaitable[None],
    interruption: Literal["cancel", "release", "abandon"],
) -> None:
    """Interrupt inspection and join the existing terminal continuation."""
    if interruption == "cancel":
        await cancel_on_next_loop_turn(completion)
    else:
        if interruption == "release":
            response_streaming.release_response_stream_state(flow)
        else:
            response_streaming.abandon_response_inspection(flow)
        await completion
