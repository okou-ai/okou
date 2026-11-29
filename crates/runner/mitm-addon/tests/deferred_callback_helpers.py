"""Shared deferred callback scheduling helpers for mitm addon tests."""

import asyncio
from collections.abc import Awaitable, Callable

import pytest

import deferred_callbacks

type ScheduledCallback = Callable[[], None]


async def await_ready_callbacks() -> None:
    """Wait for a marker queued after the loop's currently ready callbacks."""
    ready = asyncio.Event()
    asyncio.get_running_loop().call_soon(ready.set)
    await ready.wait()


async def cancel_on_next_loop_turn(completion: Awaitable[None]) -> None:
    """Schedule cancellation after starting the awaitable and join its task."""
    task = asyncio.ensure_future(completion)
    asyncio.get_running_loop().call_soon(task.cancel)
    with pytest.raises(asyncio.CancelledError):
        await task


def capture_deferred_callbacks(
    monkeypatch: pytest.MonkeyPatch,
) -> list[ScheduledCallback]:
    scheduled: list[ScheduledCallback] = []

    def call_soon[CallbackArg](callback: Callable[[CallbackArg], None], arg: CallbackArg) -> None:
        def run_callback() -> None:
            callback(arg)

        scheduled.append(run_callback)

    monkeypatch.setattr(deferred_callbacks, "call_soon", call_soon)
    return scheduled


def run_deferred_callbacks(scheduled: list[ScheduledCallback]) -> None:
    pending = list(scheduled)
    scheduled.clear()
    for callback in pending:
        callback()
