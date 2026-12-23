"""Count forwarded request bytes and feed usage observers."""

from collections.abc import Callable
from dataclasses import dataclass

from mitmproxy import http

import flow_metadata_keys as metadata_keys
import stream_capture
import subscription_usage
from body_limits import REQUEST_BODY_BILLING_INSPECTION_LIMIT


@dataclass(slots=True, eq=False, repr=False)
class _RequestStream:
    observe_usage: Callable[[bytes], None] | None
    billing_buffer: bytearray | None
    total_bytes: int = 0
    billing_body: bytes | None = None

    def __call__(self, chunk: bytes) -> bytes:
        self.total_bytes += len(chunk)
        if self.billing_buffer is not None:
            if self.total_bytes > REQUEST_BODY_BILLING_INSPECTION_LIMIT:
                self.billing_buffer = None
            else:
                self.billing_buffer.extend(chunk)
        if self.observe_usage is not None:
            self.observe_usage(chunk)
        return chunk


def configure_request_stream(flow: http.HTTPFlow, *, inspect_for_billing: bool = False) -> None:
    """Install a pass-through observer only when the stream has no owner."""
    if callable(flow.request.stream):
        return

    stream = _RequestStream(
        observe_usage=subscription_usage.request_observer(flow),
        billing_buffer=bytearray() if inspect_for_billing else None,
    )
    flow.metadata[metadata_keys.REQUEST_STREAM_STATE] = stream
    flow.request.stream = stream


def _request_stream(flow: http.HTTPFlow) -> _RequestStream | None:
    return flow.metadata.get(metadata_keys.REQUEST_STREAM_STATE)


def streamed_request_size(flow: http.HTTPFlow) -> int | None:
    """Return the observed byte count, including zero, for an addon-owned stream."""
    stream = _request_stream(flow)
    return stream.total_bytes if stream is not None else None


def finish_billing_body(flow: http.HTTPFlow) -> None:
    """Only mitmproxy's request hook confirms that the entire upload arrived."""
    stream = _request_stream(flow)
    if stream is not None and stream.billing_buffer is not None:
        stream.billing_body = bytes(stream.billing_buffer)
        stream.billing_buffer = None


def request_body_for_billing(flow: http.HTTPFlow) -> bytes | None:
    """Use raw content only for buffered requests, never for partial uploads."""
    stream = _request_stream(flow)
    return flow.request.raw_content if stream is None else stream.billing_body


def release_request_stream_state(flow: http.HTTPFlow) -> None:
    """Release the observer after network logging and connector usage reporting."""
    stream = flow.metadata.pop(metadata_keys.REQUEST_STREAM_STATE, None)
    stream_capture.replace_owned_stream(flow.request, stream)
