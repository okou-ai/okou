"""Shared HTTP stream buffers and callback ownership."""

from collections.abc import Callable, Iterable
from dataclasses import dataclass, field
from typing import NamedTuple

from mitmproxy import http

type StreamCallback = Callable[[bytes], bytes | Iterable[bytes]]


class RequestInspection(NamedTuple):
    """A consumer stops on a false feed result and finishes only on a complete request."""

    feed: Callable[[bytes], bool]
    finish: Callable[[], None]


@dataclass(slots=True, repr=False)
class BoundedBuffer:
    """Keep a complete message only while it fits the byte limit."""

    limit: int
    _data: bytearray | None = field(default_factory=bytearray, init=False)

    def append(self, chunk: bytes) -> bool:
        if self._data is None:
            return False
        if len(self._data) + len(chunk) > self.limit:
            self._data = None
            return False
        self._data.extend(chunk)
        return True

    def take(self) -> bytes | None:
        data, self._data = self._data, None
        return bytes(data) if data is not None else None


def replace_owned_stream(
    message: http.Message | None,
    expected_callback: object,
    *,
    replacement: StreamCallback | None = None,
) -> None:
    """Disable or restore a message stream only if its caller still owns the slot."""
    if (
        message is not None
        and expected_callback is not None
        and message.stream is expected_callback
    ):
        message.stream = replacement or False
