"""Bounded streaming and buffered response-body capture shared by MITM hooks."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field

from mitmproxy import http

import body_decoding
import content_encoding
import content_length


def _exceeds_declared_content_length(
    headers: http.Headers,
    *,
    is_identity: bool,
    max_raw_bytes: int,
    max_decoded_bytes: int,
) -> bool:
    if headers.get_all("transfer-encoding"):
        return False
    parsed = content_length.parse(headers.get_all("content-length"), max_value=max_raw_bytes)
    if parsed.kind == "over_limit":
        return True
    return parsed.kind == "valid" and is_identity and parsed.value > max_decoded_bytes


@dataclass(slots=True)
class BoundedBodyCapture:
    """Bounded response-body capture supporting streaming, zstd, and buffered modes."""

    max_raw_bytes: int
    max_decoded_bytes: int
    stream_started: bool = False
    eof_complete: bool = False
    failed: bool = False
    raw_bytes_seen: int = 0
    decoder: body_decoding.StreamDecodeSession | None = None
    buf: bytearray = field(default_factory=bytearray)
    captured_bytes: bytes | None = None

    def mark_failed(self) -> None:
        self.failed = True
        self.captured_bytes = None
        self.clear_working_buffers()

    def clear_working_buffers(self) -> None:
        self.buf.clear()
        self.decoder = None

    def clear(self) -> None:
        self.clear_working_buffers()
        self.captured_bytes = None

    def make_observer(self, response: http.Response) -> Callable[[bytes], None] | None:
        """Return a bounded stream observer or ``None`` when capture is rejected upfront."""
        encoding = content_encoding.read_folded(response.headers)
        if encoding is None:
            self.mark_failed()
            return None

        is_identity = not encoding or encoding == "identity"
        if _exceeds_declared_content_length(
            response.headers,
            is_identity=is_identity,
            max_raw_bytes=self.max_raw_bytes,
            max_decoded_bytes=self.max_decoded_bytes,
        ):
            self.mark_failed()
            return None

        if encoding == "zstd":

            def _observe_zstd(chunk: bytes) -> None:
                self.stream_started = True
                if not chunk:
                    if not self.failed:
                        decoded, error = body_decoding.decompress_json_usage_body(
                            bytes(self.buf),
                            response.headers,
                            max_output=self.max_decoded_bytes,
                        )
                        if error is not None or len(decoded) > self.max_decoded_bytes:
                            self.mark_failed()
                        else:
                            self.captured_bytes = decoded
                    self.eof_complete = True
                    self.clear_working_buffers()
                    return

                if not self.failed:
                    self.raw_bytes_seen += len(chunk)
                    if self.raw_bytes_seen > self.max_raw_bytes:
                        self.mark_failed()
                    else:
                        self.buf.extend(chunk)

            return _observe_zstd

        def _feed_decoded(decoded: bytes) -> None:
            if self.failed:
                return
            if len(self.buf) + len(decoded) > self.max_decoded_bytes:
                self.mark_failed()
                return
            self.buf.extend(decoded)

        decoder = body_decoding.create_stream_decode_session(
            encoding,
            _feed_decoded,
            should_continue=lambda: not self.failed,
        )
        if decoder is None:
            self.mark_failed()
            return None
        self.decoder = decoder

        def _observe(chunk: bytes) -> None:
            self.stream_started = True
            if not chunk:
                active_decoder = self.decoder
                if not self.failed and active_decoder is not None:
                    active_decoder.feed(b"")
                    if self.failed or active_decoder.finish_error() is not None:
                        self.mark_failed()
                    else:
                        self.captured_bytes = bytes(self.buf)
                self.eof_complete = True
                self.clear_working_buffers()
                return

            active_decoder = self.decoder
            if not self.failed and active_decoder is not None:
                self.raw_bytes_seen += len(chunk)
                if self.raw_bytes_seen > self.max_raw_bytes:
                    self.mark_failed()
                else:
                    active_decoder.feed(chunk)

        return _observe

    def _decode_buffered(self, response: http.Response) -> bytes | None:
        raw = response.raw_content
        if raw is None or len(raw) > self.max_raw_bytes:
            return None
        encoding = content_encoding.read_folded(response.headers)
        if encoding is None:
            return None
        if not encoding or encoding == "identity":
            return raw if len(raw) <= self.max_decoded_bytes else None
        decoded, error = body_decoding.decompress_json_usage_body(
            raw,
            response.headers,
            max_output=self.max_decoded_bytes,
        )
        if error is not None or len(decoded) > self.max_decoded_bytes:
            return None
        return decoded

    def finish_bytes(self, response: http.Response, *, completed: bool) -> bytes | None:
        """Finalize capture and clear retained buffers, returning decoded bytes or ``None``."""
        try:
            if self.eof_complete:
                return None if self.failed else self.captured_bytes
            if self.stream_started or self.failed or not completed:
                self.mark_failed()
                return None
            decoded = self._decode_buffered(response)
            if decoded is None:
                self.mark_failed()
                return None
            return decoded
        finally:
            self.clear()
