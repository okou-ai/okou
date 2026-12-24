"""Cooperative, owner-loop response inspection with no input queue.

The version-locked transport bridge joins pending inspection before the next
body event and before the connection reads again. A callback retains one lazy
wire-input iterator, the current decoder output and the parser's bounded state;
it never queues later wire callbacks. Brotli retains its existing soft output
batch limit; zlib and identity output deliveries are hard chunk-bounded.
"""

import asyncio
from collections.abc import Callable, Generator, Iterator
from functools import partial
from typing import Protocol

from body_limits import STREAM_BUFFER_LIMIT
from http_stream import BoundedBuffer

# Each step is at most one bounded row/event (including accounting), or a
# bounded partial/discarded fragment. This is an aggregate quantum across ALL
# decoded deliveries, not a new allowance for each feed.
_STEPS_PER_TURN = 8
JSON_STEP_BYTES = 4 * 1024
INSPECTION_INTERRUPTED = "response inspection interrupted"


class _JsonFeed(Protocol):
    def feed(self, chunk: bytes) -> None: ...
    def accepts_more_input(self) -> bool: ...


class CooperativeResponseInspection:
    def __init__(
        self,
        steps: Callable[[bytes], Generator[None]],
        fail: Callable[[str], None],
    ) -> None:
        self._steps = steps
        self._fail = fail
        self._pending: Generator[None] | None = None
        self._draining: asyncio.Future[None] | None = None
        self._closed = False

    def has_pending(self) -> bool:
        return self._pending is not None

    def feed(self, chunk: bytes) -> None:
        # Empty complete messages still need their iterator's final observation.
        if self._closed:
            return
        if self._pending is not None:
            raise RuntimeError("response inspection must finish before the next wire callback")
        self._pending = self._steps(chunk)
        try:
            self._advance()
        except BaseException:
            self.close()
            raise

    def _advance(self) -> None:
        pending = self._pending
        if pending is None:
            return
        for _ in range(_STEPS_PER_TURN):
            try:
                next(pending)
            except StopIteration:
                self._pending = None
                return

    async def drain(self) -> None:
        """Join one owner; all other callers wait without replaying its work."""
        if self._draining is not None:
            await asyncio.shield(self._draining)
            return
        if self._pending is None:
            return
        completed = asyncio.get_running_loop().create_future()
        self._draining = completed
        try:
            while self._pending is not None:
                # Yield before the next quantum, including the first deferred
                # one, so another ready callback can run after stream() returns.
                await asyncio.sleep(0)
                self._advance()
        except BaseException:
            self.close()
            raise
        finally:
            self._draining = None
            completed.set_result(None)

    def close(self) -> None:
        """Release input, and make abandonment explicitly unparsed, not zero."""
        self._closed = True
        pending, self._pending = self._pending, None
        if pending is not None:
            pending.close()
            self._fail(INSPECTION_INTERRUPTED)


class BufferedResponseInspection(CooperativeResponseInspection):
    """Collect wire bytes until the terminal hook can inspect a complete response."""

    def __init__(
        self,
        steps: Callable[[bytes], Generator[None]],
        fail: Callable[[str], None],
        *,
        on_overflow: Callable[[], None],
        allow_interrupted_start: bool,
    ) -> None:
        super().__init__(steps, fail)
        self._on_overflow = on_overflow
        self._allow_interrupted_start = allow_interrupted_start
        self._buffer: BoundedBuffer | None = BoundedBuffer(STREAM_BUFFER_LIMIT)

    def feed(self, chunk: bytes) -> None:
        if self._buffer is not None:
            self._buffer.append(chunk)

    def start(self, *, interrupted: bool) -> None:
        if self._buffer is None or (interrupted and not self._allow_interrupted_start):
            return
        body = self._buffer.take()
        self._buffer = None
        if body is None:
            self._on_overflow()
        else:
            super().feed(body)

    def close(self) -> None:
        self._buffer = None
        super().close()


def json_steps(inspector: _JsonFeed, chunk: bytes) -> Generator[None]:
    """Feed bounded HTTP JSON slices without replacing the inspector's state."""
    for offset in range(0, len(chunk), JSON_STEP_BYTES):
        if not inspector.accepts_more_input():
            return
        inspector.feed(chunk[offset : offset + JSON_STEP_BYTES])
        yield


def inspect_decoded_response(
    iter_chunks: Callable[[bytes], Iterator[bytes]],
    feed_steps: Callable[[bytes], Iterator[None]],
    fail: Callable[[str], None],
) -> CooperativeResponseInspection:
    """Bind one streaming decoder and parser to a cooperative inspection owner."""
    return CooperativeResponseInspection(partial(_decoded_steps, iter_chunks, feed_steps), fail)


def _decoded_steps(
    iter_chunks: Callable[[bytes], Iterator[bytes]],
    feed_steps: Callable[[bytes], Iterator[None]],
    chunk: bytes,
) -> Generator[None]:
    # Streaming EOF stays with the explicit decoder/parser finalization path.
    if not chunk:
        return
    for decoded in iter_chunks(chunk):
        yield from feed_steps(decoded)
