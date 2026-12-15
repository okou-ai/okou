"""Bounded opt-in response body capture for ephemeral-task egress rules."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field

from mitmproxy import http

import body_decoding
import content_encoding
import ephemeral_registry

MAX_CAPTURE_RAW_BYTES = 64 * 1024
MAX_CAPTURE_DECODED_BYTES = ephemeral_registry.MAX_RESPONSE_BODY_BYTES

_FLOW_STATE = "_ephemeral_body_capture"


@dataclass(slots=True)
class _CaptureState:
    stream_started: bool = False
    eof_complete: bool = False
    truncated: bool = False
    raw_bytes_seen: int = 0
    decoder: body_decoding.StreamDecodeSession | None = None
    buf: bytearray = field(default_factory=bytearray)
    captured_text: str | None = None

    def mark_truncated(self) -> None:
        self.truncated = True
        self.captured_text = None
        self.clear_working_buffers()

    def clear_working_buffers(self) -> None:
        self.buf.clear()
        self.decoder = None

    def clear_all(self) -> None:
        self.clear_working_buffers()
        self.captured_text = None


def _single_content_length(headers: http.Headers) -> int | None:
    if headers.get_all("transfer-encoding"):
        return None
    values = headers.get_all("content-length")
    if len(values) != 1:
        return None
    raw = values[0].strip()
    if not raw or not raw.isascii() or not raw.isdigit():
        return None
    return int(raw)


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
    flow.metadata[_FLOW_STATE] = _CaptureState()


def release(flow: http.HTTPFlow) -> None:
    """Discard any retained response-body capture state on ``flow``."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if isinstance(state, _CaptureState):
        state.clear_all()


def make_stream_observer(flow: http.HTTPFlow) -> Callable[[bytes], bytes] | None:
    """Return a passthrough stream callback for opted-in ephemeral responses.

    Returns ``None`` when the flow did not opt in, or when response headers
    already prove capture must be omitted as truncated (oversized Content-Length
    or unsupported Content-Encoding).
    """
    state = flow.metadata.get(_FLOW_STATE)
    if not isinstance(state, _CaptureState) or flow.response is None:
        return None

    response = flow.response
    encoding = content_encoding.read_folded(response.headers)
    if encoding is None:
        state.mark_truncated()
        return None

    is_identity = not encoding or encoding == "identity"
    content_length = _single_content_length(response.headers)
    if content_length is not None and (
        content_length > MAX_CAPTURE_RAW_BYTES
        or (is_identity and content_length > MAX_CAPTURE_DECODED_BYTES)
    ):
        state.mark_truncated()
        return None

    if encoding == "zstd":

        def _observe_zstd(chunk: bytes) -> bytes:
            state.stream_started = True
            if not chunk:
                if not state.truncated:
                    decoded, error = body_decoding.decompress_json_usage_body(
                        bytes(state.buf),
                        response.headers,
                        max_output=MAX_CAPTURE_DECODED_BYTES,
                    )
                    text = None if error is not None else _decode_utf8_strict(decoded)
                    if text is None:
                        state.mark_truncated()
                    else:
                        state.captured_text = text
                state.eof_complete = True
                state.clear_working_buffers()
                return chunk

            if not state.truncated:
                state.raw_bytes_seen += len(chunk)
                if state.raw_bytes_seen > MAX_CAPTURE_RAW_BYTES:
                    state.mark_truncated()
                else:
                    state.buf.extend(chunk)
            return chunk

        return _observe_zstd

    def _feed_decoded(decoded: bytes) -> None:
        if state.truncated:
            return
        if len(state.buf) + len(decoded) > MAX_CAPTURE_DECODED_BYTES:
            state.mark_truncated()
            return
        state.buf.extend(decoded)

    decoder = body_decoding.create_stream_decode_session(
        encoding,
        _feed_decoded,
        should_continue=lambda: not state.truncated,
    )
    if decoder is None:
        state.mark_truncated()
        return None
    state.decoder = decoder

    def _observe(chunk: bytes) -> bytes:
        state.stream_started = True
        if not chunk:
            if not state.truncated and state.decoder is not None:
                state.decoder.feed(b"")
                if state.decoder.finish_error() is not None or state.truncated:
                    state.mark_truncated()
                else:
                    text = _decode_utf8_strict(bytes(state.buf))
                    if text is None:
                        state.mark_truncated()
                    else:
                        state.captured_text = text
            state.eof_complete = True
            state.clear_working_buffers()
            return chunk

        if not state.truncated and state.decoder is not None:
            state.raw_bytes_seen += len(chunk)
            if state.raw_bytes_seen > MAX_CAPTURE_RAW_BYTES:
                state.mark_truncated()
            else:
                state.decoder.feed(chunk)
                if state.truncated:
                    state.clear_working_buffers()
        return chunk

    return _observe


def _decode_buffered_response(response: http.Response) -> str | None:
    raw = response.raw_content
    if raw is None or len(raw) > MAX_CAPTURE_RAW_BYTES:
        return None
    encoding = content_encoding.read_folded(response.headers)
    if encoding is None:
        return None
    if not encoding or encoding == "identity":
        return _decode_utf8_strict(raw)
    decoded, error = body_decoding.decompress_json_usage_body(
        raw,
        response.headers,
        max_output=MAX_CAPTURE_DECODED_BYTES,
    )
    if error is not None:
        return None
    return _decode_utf8_strict(decoded)


def finish(flow: http.HTTPFlow, *, completed: bool) -> tuple[str | None, bool]:
    """Finalize and release capture state, returning ``(response_body, truncated)``."""
    state = flow.metadata.pop(_FLOW_STATE, None)
    if not isinstance(state, _CaptureState):
        return None, False
    try:
        if flow.response is None:
            return None, False
        if state.eof_complete:
            if state.truncated:
                return None, True
            return state.captured_text, False
        if state.stream_started or state.truncated or not completed:
            return None, True
        text = _decode_buffered_response(flow.response)
        if text is None:
            return None, True
        return text, False
    finally:
        state.clear_all()
