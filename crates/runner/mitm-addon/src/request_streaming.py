"""Count forwarded request bytes and feed usage observers."""

from collections.abc import Callable
from dataclasses import dataclass

from mitmproxy import http

import flow_metadata_keys as metadata_keys
import http_stream
import subscription_usage
import usage


@dataclass(slots=True, eq=False, repr=False)
class _RequestStream:
    observe_usage: Callable[[bytes], None] | None
    inspection: http_stream.RequestInspection | None
    total_bytes: int = 0

    def __call__(self, chunk: bytes) -> bytes:
        self.total_bytes += len(chunk)
        if self.inspection is not None and not self.inspection.feed(chunk):
            self.inspection = None
        if self.observe_usage is not None:
            self.observe_usage(chunk)
        return chunk


def configure_request_stream(flow: http.HTTPFlow) -> None:
    """Install a pass-through observer only when the stream has no owner."""
    if callable(flow.request.stream):
        return

    stream = _RequestStream(
        observe_usage=subscription_usage.request_observer(flow),
        inspection=usage.create_connector_request_inspection(flow),
    )
    flow.metadata[metadata_keys.REQUEST_STREAM_STATE] = stream
    flow.request.stream = stream


def _request_stream(flow: http.HTTPFlow) -> _RequestStream | None:
    return flow.metadata.get(metadata_keys.REQUEST_STREAM_STATE)


def streamed_request_size(flow: http.HTTPFlow) -> int | None:
    """Return the observed byte count, including zero, for an addon-owned stream."""
    stream = _request_stream(flow)
    return stream.total_bytes if stream is not None else None


def finish_request_inspection(flow: http.HTTPFlow) -> None:
    """Only the request hook confirms that the entire upload arrived."""
    stream = _request_stream(flow)
    if stream is not None and stream.inspection is not None:
        inspection, stream.inspection = stream.inspection, None
        inspection.finish()


def release_request_stream_state(flow: http.HTTPFlow) -> None:
    """Release the observer after network logging and connector usage reporting."""
    stream: _RequestStream | None = flow.metadata.pop(metadata_keys.REQUEST_STREAM_STATE, None)
    if stream is not None:
        stream.inspection = None
        http_stream.replace_owned_stream(flow.request, stream)
