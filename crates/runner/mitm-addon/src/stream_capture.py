"""Shared HTTP stream capture, metadata access, and callback release."""

from collections.abc import Callable, Iterable
from dataclasses import dataclass, field
from typing import NamedTuple

from mitmproxy import http

import flow_metadata_keys as metadata_keys

type StreamCallback = Callable[[bytes], bytes | Iterable[bytes]]


class CapturedStreamBody(NamedTuple):
    buffer: bytearray
    truncated: bool


@dataclass(slots=True, repr=False)
class StreamCapture:
    """Own a retained raw prefix and its truncation state together."""

    buffer: bytearray = field(default_factory=bytearray)
    truncated: bool = False

    def append(self, chunk: bytes, *, limit: int) -> bool:
        """Append the fitting prefix and return true only on first truncation.

        Filling the buffer exactly, including an empty chunk at capacity, is complete.
        """
        if self.truncated:
            return False
        remaining = limit - len(self.buffer)
        if len(chunk) <= remaining:
            self.buffer.extend(chunk)
            return False
        self.buffer.extend(chunk[:remaining])
        self.truncated = True
        return True


def captured_response_stream_body(flow: http.HTTPFlow) -> CapturedStreamBody | None:
    """Read the bounded response prefix used for usage inspection."""
    capture: StreamCapture | None = flow.metadata.get(metadata_keys.RESPONSE_STREAM_CAPTURE)
    if capture is None:
        return None
    return CapturedStreamBody(capture.buffer, capture.truncated)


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
