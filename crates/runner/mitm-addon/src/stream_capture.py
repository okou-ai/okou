"""Shared HTTP stream capture, metadata access, and callback release."""

from collections.abc import Callable, Iterable
from dataclasses import dataclass, field

from mitmproxy import http

import flow_metadata_keys as metadata_keys

type StreamCallback = Callable[[bytes], bytes | Iterable[bytes]]


@dataclass(slots=True, repr=False)
class StreamCapture:
    """Buffer a complete stream up to the inspection limit."""

    buffer: bytearray = field(default_factory=bytearray)
    truncated: bool = False

    def append(self, chunk: bytes, *, limit: int) -> bool:
        """Discard the buffer on overflow and report the first overflow once."""
        if self.truncated:
            return False
        if len(self.buffer) + len(chunk) > limit:
            self.buffer.clear()
            self.truncated = True
            return True
        self.buffer.extend(chunk)
        return False


def captured_response_stream_body(flow: http.HTTPFlow) -> StreamCapture | None:
    """Return the response buffer owned by usage inspection."""
    return flow.metadata.get(metadata_keys.RESPONSE_STREAM_CAPTURE)


def clear_response_capture_state(flow: http.HTTPFlow) -> None:
    """Release the response byte count and usage inspection buffer."""
    flow.metadata.pop(metadata_keys.RESPONSE_STREAM_STATE, None)
    flow.metadata.pop(metadata_keys.RESPONSE_STREAM_CAPTURE, None)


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
