"""Assertions for response buffers used by bounded usage inspection."""

from mitmproxy import http

import stream_capture


def response_stream_capture(flow: http.HTTPFlow) -> stream_capture.CapturedStreamBody:
    """Require the public captured response view for a positive capture assertion."""
    captured = stream_capture.captured_response_stream_body(flow)
    assert captured is not None
    return captured
