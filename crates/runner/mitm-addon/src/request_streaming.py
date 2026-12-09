"""Shared request streaming state for size, capture logging, and X billing.

When this module installs its pass-through callback, the callback counts every
chunk. Callers requesting diagnostic capture or billing inspection also retain a
capped prefix. Inspection alone does not enable persisted network body capture.

Configuration preserves any existing callable stream without composing with it.
When setup first finds an externally owned callback, it creates no addon
observation or capture state, so the size and capture helpers return ``None``. A
repeated call for this module's callback leaves its existing state intact.
Terminal response and error handling retain installed metadata through connector
usage reporting, then release it.
"""

from mitmproxy import http

import flow_metadata_keys as metadata_keys
import stream_capture
import subscription_usage
from body_limits import STREAM_BUFFER_LIMIT

_REQUEST_STREAM_CALLBACK = "_request_stream_callback"


def configure_request_stream(
    flow: http.HTTPFlow,
    *,
    capture_body: bool = True,
    inspect_body: bool = False,
) -> None:
    """Install size observation and an optional capped capture/inspection prefix.

    If the request stream is already callable, preserve it without composition
    and do not create or reset addon request-stream metadata. An external callback
    encountered before addon setup therefore leaves no addon size or capture state,
    while repeated addon configuration retains the state installed by the first
    call.
    """
    if callable(flow.request.stream):
        return

    state = stream_capture.empty_stream_byte_count()
    buf_limit = STREAM_BUFFER_LIMIT
    retain_body = capture_body or inspect_body
    capture = stream_capture.StreamCapture() if retain_body else None
    observe_usage_request = subscription_usage.request_observer(flow)

    def stream_and_buffer(chunk: bytes) -> bytes:
        state["total_bytes"] += len(chunk)
        if capture is not None:
            capture.append(chunk, limit=buf_limit)
        if observe_usage_request is not None:
            observe_usage_request(chunk)
        return chunk

    flow.request.stream = stream_and_buffer
    if capture is not None:
        flow.metadata[metadata_keys.REQUEST_STREAM_CAPTURE] = capture
    flow.metadata[metadata_keys.REQUEST_STREAM_STATE] = state
    flow.metadata[_REQUEST_STREAM_CALLBACK] = stream_and_buffer


def streamed_request_size(flow: http.HTTPFlow) -> int | None:
    """Return total request bytes observed by the request stream callback."""
    return stream_capture.streamed_byte_count(flow.metadata.get(metadata_keys.REQUEST_STREAM_STATE))


def captured_request_stream_body(flow: http.HTTPFlow) -> stream_capture.CapturedStreamBody | None:
    """Return buffered bytes and truncation state to capture and billing consumers.

    Request completeness is recorded separately in ``REQUEST_STREAM_COMPLETE``.
    """
    return stream_capture.captured_stream_body(
        flow.metadata.get(metadata_keys.REQUEST_STREAM_CAPTURE)
    )


def release_request_stream_state(flow: http.HTTPFlow) -> None:
    """Release shared stream state after terminal consumers have finished.

    Terminal cleanup calls this after network logging and applicable connector
    usage reporting.
    """
    stream_callback = flow.metadata.pop(_REQUEST_STREAM_CALLBACK, None)
    flow.metadata.pop(metadata_keys.REQUEST_STREAM_CAPTURE, None)
    flow.metadata.pop(metadata_keys.REQUEST_STREAM_STATE, None)
    flow.metadata.pop(metadata_keys.REQUEST_STREAM_COMPLETE, None)
    stream_capture.replace_owned_stream(flow.request, stream_callback)
