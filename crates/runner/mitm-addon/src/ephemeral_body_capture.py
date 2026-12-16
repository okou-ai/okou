"""Bounded opt-in response body capture for ephemeral-task egress rules."""

from __future__ import annotations

from collections.abc import Callable

from mitmproxy import http

import ephemeral_registry
from bounded_body_capture import BoundedBodyCapture

MAX_CAPTURE_RAW_BYTES = 64 * 1024
MAX_CAPTURE_DECODED_BYTES = ephemeral_registry.MAX_RESPONSE_BODY_BYTES

_FLOW_STATE = "_ephemeral_body_capture"


def _decode_utf8_strict(data: bytes) -> str | None:
    if len(data) > MAX_CAPTURE_DECODED_BYTES:
        return None
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return None


def prepare(flow: http.HTTPFlow) -> None:
    """Attach bounded response-body capture state to an opted-in ephemeral flow."""
    release(flow)
    flow.metadata[_FLOW_STATE] = BoundedBodyCapture(
        max_raw_bytes=MAX_CAPTURE_RAW_BYTES,
        max_decoded_bytes=MAX_CAPTURE_DECODED_BYTES,
    )


def release(flow: http.HTTPFlow) -> None:
    """Discard any retained response-body capture state on ``flow``."""
    capture = flow.metadata.pop(_FLOW_STATE, None)
    if isinstance(capture, BoundedBodyCapture):
        capture.clear()


def make_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], bytes] | None:
    """Return a passthrough stream callback for opted-in ephemeral responses.

    Returns ``None`` when the flow did not opt in, or when response headers
    already prove capture must be omitted as truncated (oversized Content-Length
    or unsupported Content-Encoding).
    """
    capture = flow.metadata.get(_FLOW_STATE)
    if not isinstance(capture, BoundedBodyCapture) or flow.response is None:
        return None
    observer = capture.make_observer(flow.response)
    if observer is None:
        return None

    def _passthrough(chunk: bytes) -> bytes:
        observer(chunk)
        return chunk

    return _passthrough


def finish(flow: http.HTTPFlow, *, completed: bool) -> tuple[str | None, bool]:
    """Finalize and release capture state, returning ``(response_body, truncated)``."""
    capture = flow.metadata.pop(_FLOW_STATE, None)
    if not isinstance(capture, BoundedBodyCapture):
        return None, False
    try:
        if flow.response is None:
            return None, False
        decoded = capture.finish_bytes(flow.response, completed=completed)
        if decoded is None:
            return None, True
        text = _decode_utf8_strict(decoded)
        if text is None:
            return None, True
        return text, False
    finally:
        capture.clear()
