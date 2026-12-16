"""Protocol contract tests for shared bounded MITM response-body capture."""

from __future__ import annotations

from unittest.mock import patch

import brotli
from mitmproxy import http

import body_decoding
from bounded_body_capture import BoundedBodyCapture


def _make_response(
    content: bytes = b"",
    headers: list[tuple[bytes, bytes]] | None = None,
) -> http.Response:
    response = http.Response.make(200, content)
    if headers is not None:
        response.headers = http.Headers(headers)
    return response


def test_eof_decode_overflow_does_not_raise_and_fails_closed() -> None:
    """Flushing overflowing bytes during EOF feed(b'') must fail closed without raising."""
    capture = BoundedBodyCapture(max_raw_bytes=1024, max_decoded_bytes=8)
    response = _make_response(headers=[(b"content-encoding", b"gzip")])

    def fake_create_session(encoding, feed, *, should_continue=None):
        def feed_chunk(chunk: bytes) -> None:
            if chunk:
                feed(b"1234")
            else:
                # EOF flush overflows max_decoded_bytes and clears capture.decoder inside feed().
                feed(b"56789")

        return body_decoding.StreamDecodeSession(
            feed=feed_chunk,
            finish_error=lambda: None,
            iter_chunks=lambda chunk: iter(()),
        )

    with patch.object(
        body_decoding, "create_stream_decode_session", side_effect=fake_create_session
    ):
        observer = capture.make_observer(response)
        assert observer is not None
        observer(b"wire-bytes")
        assert not capture.failed
        assert capture.decoder is not None
        observer(b"")

    assert capture.failed
    assert capture.eof_complete
    assert capture.decoder is None
    assert len(capture.buf) == 0
    assert capture.finish_bytes(response, completed=True) is None


def test_rejects_repeated_identical_oversized_content_length_upfront() -> None:
    response = _make_response(
        headers=[
            (b"content-length", b"999999999"),
            (b"content-length", b"999999999"),
        ],
    )
    capture = BoundedBodyCapture(max_raw_bytes=1024, max_decoded_bytes=512)
    assert capture.make_observer(response) is None
    assert capture.failed
    assert capture.finish_bytes(response, completed=True) is None

    # Transfer-Encoding takes precedence over Content-Length per RFC 9112.
    chunked_response = _make_response(
        headers=[
            (b"content-length", b"999999999"),
            (b"transfer-encoding", b"chunked"),
        ],
    )
    chunked_capture = BoundedBodyCapture(max_raw_bytes=1024, max_decoded_bytes=512)
    observer = chunked_capture.make_observer(chunked_response)
    assert observer is not None
    observer(b'{"ok":true}')
    observer(b"")
    assert chunked_capture.finish_bytes(chunked_response, completed=True) == b'{"ok":true}'


def test_truncated_stream_without_eof_fails_closed() -> None:
    response = _make_response(content=b'{"stale":"buffered"}')
    capture = BoundedBodyCapture(max_raw_bytes=1024, max_decoded_bytes=512)
    observer = capture.make_observer(response)
    assert observer is not None
    observer(b'{"partial":')
    assert capture.stream_started
    assert not capture.eof_complete
    assert capture.finish_bytes(response, completed=True) is None
    assert capture.failed
    assert capture.decoder is None
    assert len(capture.buf) == 0


def test_brotli_streaming_success_and_overflow() -> None:
    payload = b'{"plan_type":"pro","ok":true}'
    compressed = brotli.compress(payload)
    response = _make_response(headers=[(b"content-encoding", b"br")])

    ok_capture = BoundedBodyCapture(max_raw_bytes=1024, max_decoded_bytes=512)
    observer = ok_capture.make_observer(response)
    assert observer is not None
    observer(compressed[:8])
    observer(compressed[8:])
    observer(b"")
    assert ok_capture.finish_bytes(response, completed=True) == payload

    oversized_payload = b'{"pad":"' + b"a" * 2048 + b'"}'
    oversized_br = brotli.compress(oversized_payload)
    assert len(oversized_br) < 1024
    overflow_capture = BoundedBodyCapture(max_raw_bytes=1024, max_decoded_bytes=512)
    overflow_observer = overflow_capture.make_observer(response)
    assert overflow_observer is not None
    overflow_observer(oversized_br)
    overflow_observer(b"")
    assert overflow_capture.failed
    assert overflow_capture.finish_bytes(response, completed=True) is None
