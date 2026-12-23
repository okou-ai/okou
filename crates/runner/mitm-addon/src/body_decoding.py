"""HTTP body decoding helpers shared by streaming and usage extraction paths.

Exports:

- Bounded streaming usage decoding for gzip, deflate, br; one-shot
  decompression for gzip, deflate, br, zstd.
- JSON usage decompression with diagnostic error classification.
"""

import zlib
from collections.abc import Callable, Iterator
from compression import zstd
from typing import Literal, NamedTuple

import brotli  # type: ignore[import-untyped]
from mitmproxy import http

import content_encoding
from body_limits import (
    LARGE_RESPONSE_DECOMPRESS_LIMIT,
    STREAM_DECODE_CHUNK_LIMIT,
    STREAM_DECODE_EXPANSION_GRACE,
    STREAM_DECODE_MAX_EXPANSION_RATIO,
)
from compressed_input import CompressedInputCursor
from stream_capture import CapturedStreamBody
from zlib_decoding import (
    GZIP_WBITS,
    ZLIB_WRAPPED_WBITS,
    decode_zlib_bounded,
)

# Brotli 1.2's output_buffer_limit is a soft allocation threshold, not a hard
# returned-byte cap. Keep small compressed inputs on tiny chunks as a second
# high-compression guard, but scale up for larger inputs to avoid thousands of
# Python-to-C calls.
_BROTLI_DECOMPRESS_MIN_INPUT_CHUNK_SIZE = 16
_BROTLI_DECOMPRESS_MAX_INPUT_CHUNK_SIZE = 1024
_BROTLI_DECOMPRESS_TARGET_INPUT_CHUNKS = 64
# Keep copied unused tails small across concatenated frames. The codec's
# max_length also bounds each returned allocation, including buffered output.
_ZSTD_PREFIX_INPUT_CHUNK_SIZE = 1024
_ZSTD_VALIDATE_INPUT_CHUNK_SIZE = 32
# Preserve ordinary concatenation with substantial headroom while capping
# per-frame decoder construction independently of compressed and decoded bytes.
_ZSTD_MAX_FRAMES = 64
INVALID_COMPRESSED_BODY = "invalid compressed body"
INCOMPLETE_COMPRESSED_BODY = "incomplete compressed body"
DECODED_BODY_LIMIT_EXCEEDED = "decoded body limit exceeded"
COMPRESSED_FRAME_LIMIT_EXCEEDED = "compressed frame limit exceeded"
_CONTENT_ENCODING_HEADER_LIMIT_EXCEEDED = "content encoding header inspection limit exceeded"
_ZLIB_WBITS_BY_ENCODING = {
    "gzip": GZIP_WBITS,
    "deflate": ZLIB_WRAPPED_WBITS,
}
_STREAM_DECODABLE_CONTENT_ENCODINGS = (*_ZLIB_WBITS_BY_ENCODING, "br", "identity")
_SUPPORTED_ONE_SHOT_BODY_ENCODINGS = frozenset({"gzip", "deflate", "br", "zstd"})


_StreamDecodeFeed = Callable[[bytes], None]
_StreamDecodeFinishError = Callable[[], str | None]
_StreamDecodeShouldContinue = Callable[[], bool]


class StreamDecodeSession(NamedTuple):
    """Incremental inspection decoder with transport-completion diagnostics.

    ``finish_error`` reports only decoder failures that remain authoritative.
    When a configured downstream parser permanently stops accepting input, the
    session intentionally abandons decoding and leaves final error reporting to
    that parser. ``iter_chunks`` exposes the same decoding lazily for a
    cooperative consumer: do not feed another wire chunk or finalize the
    decoder until that iterator is exhausted. The ordinary ``feed`` adapter
    consumes it synchronously for unchanged parsers.
    """

    feed: _StreamDecodeFeed
    finish_error: _StreamDecodeFinishError
    iter_chunks: Callable[[bytes], Iterator[bytes]]


def _stream_decode_session(
    iter_chunks: Callable[[bytes], Iterator[bytes]],
    finish_error: _StreamDecodeFinishError,
    feed: _StreamDecodeFeed,
) -> StreamDecodeSession:
    def feed_all(chunk: bytes) -> None:
        for decoded in iter_chunks(chunk):
            feed(decoded)

    return StreamDecodeSession(feed_all, finish_error, iter_chunks)


def _no_stream_decode_error() -> str | None:
    return None


def _remaining_stream_decode_allowance(
    compressed_bytes_seen: int, decoded_bytes_emitted: int
) -> int:
    allowed_decoded_bytes = max(
        STREAM_DECODE_EXPANSION_GRACE,
        compressed_bytes_seen * STREAM_DECODE_MAX_EXPANSION_RATIO,
    )
    return allowed_decoded_bytes - decoded_bytes_emitted


def _create_zlib_stream_decode_session(
    feed: _StreamDecodeFeed,
    *,
    wbits: int,
    max_decoded_chunk: int,
    should_continue: _StreamDecodeShouldContinue | None,
) -> StreamDecodeSession:
    obj = zlib.decompressobj(wbits)
    compressed_bytes_seen = 0
    decode_error: str | None = None
    decoded_bytes_emitted = 0
    inspection_stopped = False
    member_in_progress = False
    saw_input = False

    def finish_failed_decode(error: str, pending_decoded: bytearray) -> Iterator[bytes]:
        nonlocal decode_error, inspection_stopped
        if pending_decoded:
            yield bytes(pending_decoded)
            if should_continue is not None and not should_continue():
                inspection_stopped = True
                return
        decode_error = error

    def decode(chunk: bytes) -> Iterator[bytes]:
        nonlocal compressed_bytes_seen, decoded_bytes_emitted
        nonlocal inspection_stopped, member_in_progress, obj, saw_input
        if decode_error is not None or inspection_stopped:
            return
        if chunk:
            saw_input = True
            compressed_bytes_seen += len(chunk)
        input_cursor = CompressedInputCursor(chunk)
        # Input slicing can make zlib return partial parser chunks. Coalesce
        # only within this callback and member so existing delivery boundaries
        # and the max_decoded_chunk contract remain intact.
        pending_decoded = bytearray()
        while input_cursor:
            data = input_cursor.take()
            member_in_progress = True
            remaining_decoded_bytes = _remaining_stream_decode_allowance(
                compressed_bytes_seen, decoded_bytes_emitted
            )
            probing_for_additional_output = remaining_decoded_bytes == 0
            max_length = (
                1
                if probing_for_additional_output
                else min(
                    max_decoded_chunk - len(pending_decoded),
                    remaining_decoded_bytes,
                )
            )
            try:
                decoded = obj.decompress(data, max_length=max_length)
            except zlib.error:
                yield from finish_failed_decode(INVALID_COMPRESSED_BODY, pending_decoded)
                return
            if probing_for_additional_output and decoded:
                yield from finish_failed_decode(DECODED_BODY_LIMIT_EXCEEDED, pending_decoded)
                return
            if decoded:
                decoded_bytes_emitted += len(decoded)
                pending_decoded.extend(decoded)
                if len(pending_decoded) == max_decoded_chunk:
                    yield bytes(pending_decoded)
                    pending_decoded.clear()
                    if should_continue is not None and not should_continue():
                        inspection_stopped = True
                        return
            if obj.eof:
                if pending_decoded:
                    yield bytes(pending_decoded)
                    pending_decoded.clear()
                    if should_continue is not None and not should_continue():
                        inspection_stopped = True
                        return
                # At an exact output boundary, zlib can expose the next member
                # through both unused_data and unconsumed_tail. Reset before
                # consulting unconsumed_tail so the next member makes progress.
                input_cursor.carry(obj.unused_data)
                obj = zlib.decompressobj(wbits)
                member_in_progress = False
                continue
            if obj.unconsumed_tail:
                input_cursor.carry(obj.unconsumed_tail)
        if pending_decoded:
            yield bytes(pending_decoded)
            if should_continue is not None and not should_continue():
                inspection_stopped = True

    def finish_error() -> str | None:
        if decode_error is not None:
            return decode_error
        if inspection_stopped:
            return None
        if saw_input and member_in_progress:
            return INCOMPLETE_COMPRESSED_BODY
        return None

    return _stream_decode_session(decode, finish_error, feed)


def _create_brotli_stream_decode_session(
    feed: _StreamDecodeFeed,
    *,
    max_decoded_chunk: int,
    should_continue: _StreamDecodeShouldContinue | None,
) -> StreamDecodeSession:
    obj = brotli.Decompressor()
    compressed_bytes_seen = 0
    decode_error: str | None = None
    decoded_bytes_emitted = 0
    inspection_stopped = False
    saw_input = False

    def decode(chunk: bytes) -> Iterator[bytes]:
        nonlocal compressed_bytes_seen, decode_error, decoded_bytes_emitted
        nonlocal inspection_stopped, saw_input
        if decode_error is not None or inspection_stopped:
            return
        if chunk:
            saw_input = True
            compressed_bytes_seen += len(chunk)

        pending_input = chunk
        while True:
            remaining_decoded_bytes = _remaining_stream_decode_allowance(
                compressed_bytes_seen, decoded_bytes_emitted
            )
            try:
                decoded = obj.process(
                    pending_input,
                    output_buffer_limit=min(max_decoded_chunk, remaining_decoded_bytes + 1),
                )
            except brotli.error:
                decode_error = INVALID_COMPRESSED_BODY
                return
            pending_input = b""

            output_limit_exceeded = len(decoded) > remaining_decoded_bytes
            accepted = decoded[:remaining_decoded_bytes]
            # A cooperative consumer may pause here. Do not retain the
            # binding's rejected soft-limit overshoot throughout that pause.
            del decoded
            for offset in range(0, len(accepted), max_decoded_chunk):
                decoded_chunk = accepted[offset : offset + max_decoded_chunk]
                decoded_bytes_emitted += len(decoded_chunk)
                yield decoded_chunk
                if should_continue is not None and not should_continue():
                    inspection_stopped = True
                    return
            if output_limit_exceeded:
                decode_error = DECODED_BODY_LIMIT_EXCEEDED
                return
            if obj.is_finished():
                return
            if not accepted and obj.can_accept_more_data():
                return

    def finish_error() -> str | None:
        if decode_error is not None:
            return decode_error
        if inspection_stopped:
            return None
        if saw_input and not obj.is_finished():
            return INCOMPLETE_COMPRESSED_BODY
        return None

    return _stream_decode_session(decode, finish_error, feed)


def stream_decodable_content_encodings() -> tuple[str, ...]:
    """Return ordered content codings supported by streaming inspection."""
    return _STREAM_DECODABLE_CONTENT_ENCODINGS


def stream_decode_skip_reason(encoding: str | None) -> str | None:
    """Return a fixed reason when a folded encoding cannot be streamed."""
    if encoding is None:
        return _CONTENT_ENCODING_HEADER_LIMIT_EXCEEDED
    if not encoding or encoding in stream_decodable_content_encodings():
        return None
    if encoding == "zstd":
        return "zstd streaming output cannot be hard-bounded"
    return "unsupported content encoding"


def can_decode_json_usage_body(encoding: str | None) -> bool:
    """Return whether bounded terminal JSON usage decoding supports the folded encoding."""
    return encoding is not None and (
        not encoding or encoding == "identity" or encoding in _SUPPORTED_ONE_SHOT_BODY_ENCODINGS
    )


def create_stream_decode_session(
    encoding: str | None,
    feed: _StreamDecodeFeed,
    *,
    max_decoded_chunk: int = STREAM_DECODE_CHUNK_LIMIT,
    should_continue: _StreamDecodeShouldContinue | None = None,
) -> StreamDecodeSession | None:
    """Create a bounded streaming decoder session for usage-parser chunks.

    Usage parsers are bounded-state scanners and may need to inspect long
    responses, so this helper does not enforce a fixed total decoded-byte cap.
    For compressed encodings, one response-scoped budget bounds cumulative
    decoded output to the larger of the streaming grace or compressed bytes
    seen times the maximum expansion ratio. The budget is shared across
    callbacks and concatenated zlib members. Each decoded parser chunk is
    bounded independently.

    Brotli 1.2's ``output_buffer_limit`` is a soft allocation threshold and a
    call may return more bytes than requested. Supporting Brotli streaming
    intentionally accepts that transient overshoot. Returned output is still
    split before parser delivery and charged against the response-scoped
    expansion budget, but this helper does not promise a byte-exact bound on
    the Brotli binding's temporary output allocation.

    Accepts the folded value from ``content_encoding.read_folded()``. Returns None
    when the encoding cannot be decoded incrementally or the header budget was
    exhausted.

    The returned session exposes ``finish_error()`` so billing paths can reject
    parser state from compressed streams that never reached a valid frame/member
    ending.

    ``should_continue`` is an optional permanent-parser capability. It is
    checked after each decoded delivery. Once false, the session suppresses
    later parser callbacks and decompression without classifying the abandoned
    compressed member as incomplete. Recoverable event or line parsers must not
    supply this capability.
    """
    if max_decoded_chunk <= 0:
        raise ValueError("max_decoded_chunk must be positive")
    if stream_decode_skip_reason(encoding) is not None:
        return None
    if not encoding or encoding == "identity":
        inspection_stopped = False

        def feed_identity_chunks(chunk: bytes) -> Iterator[bytes]:
            nonlocal inspection_stopped
            if inspection_stopped:
                return
            if not chunk:
                yield chunk
                if should_continue is not None and not should_continue():
                    inspection_stopped = True
                return
            for offset in range(0, len(chunk), max_decoded_chunk):
                yield chunk[offset : offset + max_decoded_chunk]
                if should_continue is not None and not should_continue():
                    inspection_stopped = True
                    return

        return _stream_decode_session(feed_identity_chunks, _no_stream_decode_error, feed)
    if encoding == "br":
        return _create_brotli_stream_decode_session(
            feed,
            max_decoded_chunk=max_decoded_chunk,
            should_continue=should_continue,
        )
    return _create_zlib_stream_decode_session(
        feed,
        wbits=_ZLIB_WBITS_BY_ENCODING[encoding],
        max_decoded_chunk=max_decoded_chunk,
        should_continue=should_continue,
    )


def _decompress_brotli_bounded_with_status(
    data: bytes,
    max_output: int,
    *,
    validate_complete_input: bool,
) -> tuple[bytes, bool, bool]:
    if max_output <= 0:
        return b"", False, bool(data)

    chunk_size = min(
        _BROTLI_DECOMPRESS_MAX_INPUT_CHUNK_SIZE,
        max(
            _BROTLI_DECOMPRESS_MIN_INPUT_CHUNK_SIZE,
            (len(data) + _BROTLI_DECOMPRESS_TARGET_INPUT_CHUNKS - 1)
            // _BROTLI_DECOMPRESS_TARGET_INPUT_CHUNKS,
        ),
    )

    dec = brotli.Decompressor()
    out = bytearray()
    for offset in range(0, len(data), chunk_size):
        chunk = data[offset : offset + chunk_size]
        remaining = max_output - len(out)
        # The binding may return more than this soft threshold because it fills
        # allocation blocks before checking. Using one probe byte beyond the
        # remaining budget means a paused decoder has already proven overflow;
        # non-overflow results consume the complete input chunk, so another
        # nonempty chunk remains safe without an empty-input drain loop.
        decoded = dec.process(chunk, output_buffer_limit=remaining + 1)
        if len(decoded) > remaining:
            out.extend(decoded[:remaining])
            return bytes(out), dec.is_finished(), True
        out.extend(decoded)
        if not validate_complete_input and len(out) == max_output:
            return bytes(out), dec.is_finished(), False

    return bytes(out), dec.is_finished(), False


def _decompress_zlib_json_usage_body(
    data: bytes,
    encoding: Literal["gzip", "deflate"],
    max_output: int,
) -> tuple[bytes, str | None]:
    if max_output <= 0:
        return b"", DECODED_BODY_LIMIT_EXCEEDED if data else None

    wbits = _ZLIB_WBITS_BY_ENCODING[encoding]
    result = decode_zlib_bounded(data, wbits=wbits, max_output=max_output)
    if result.status == "complete":
        return result.body, None
    if result.status == "incomplete":
        return result.body, INCOMPLETE_COMPRESSED_BODY
    if result.status == "output_limit_exceeded":
        return result.body, DECODED_BODY_LIMIT_EXCEEDED
    return b"", INVALID_COMPRESSED_BODY


def _decode_zstd_prefix(data: bytes, max_output: int) -> tuple[bytes, str | None]:
    """Read a bounded cross-frame prefix, allowing incomplete final input."""
    output = bytearray()
    error = _walk_zstd_frames(
        data, max_output, chunk_size=_ZSTD_PREFIX_INPUT_CHUNK_SIZE, output=output
    )
    return bytes(output), error


def _walk_zstd_frames(
    data: bytes, remaining: int, *, chunk_size: int, output: bytearray | None
) -> str | None:
    """Traverse frames within the output allowance for either decoding pass.

    A prefix accumulator accepts partial final input and stops at the limit.
    Validation counts output without retaining it and reserves an overflow byte.
    """
    input_cursor = CompressedInputCursor(data, chunk_size=chunk_size)
    if output is None and not input_cursor:
        return None
    decoder = zstd.ZstdDecompressor()
    frames = 1
    while remaining > 0:
        if input_cursor.has_pending:
            chunk = input_cursor.take()
        elif decoder.needs_input:
            if not input_cursor:
                return INCOMPLETE_COMPRESSED_BODY if output is None else None
            chunk = input_cursor.take()
        else:
            chunk = b""
        try:
            decoded = decoder.decompress(
                chunk, max_length=min(remaining, STREAM_DECODE_CHUNK_LIMIT)
            )
        except zstd.ZstdError:
            if output is None:
                return INVALID_COMPRESSED_BODY
            raise

        if output is not None:
            output.extend(decoded)
        remaining -= len(decoded)
        del decoded
        if remaining <= 0:
            return DECODED_BODY_LIMIT_EXCEEDED if output is None else None
        if decoder.eof:
            input_cursor.carry(decoder.unused_data)
            if not input_cursor:
                break
            if frames >= _ZSTD_MAX_FRAMES:
                return COMPRESSED_FRAME_LIMIT_EXCEEDED
            decoder = zstd.ZstdDecompressor()
            frames += 1
    return None


def _validate_complete_zstd_frames(data: bytes, max_output: int) -> str | None:
    # Prefix decoding permits incomplete input. Billing requires complete frames.
    if max_output <= 0:
        return DECODED_BODY_LIMIT_EXCEEDED if data else None

    return _walk_zstd_frames(
        data, max_output + 1, chunk_size=_ZSTD_VALIDATE_INPUT_CHUNK_SIZE, output=None
    )


def _decompress_zstd_json_usage_body(
    data: bytes,
    max_output: int,
) -> tuple[bytes, str | None]:
    if max_output <= 0:
        return b"", DECODED_BODY_LIMIT_EXCEEDED if data else None

    try:
        body, error = _decode_zstd_prefix(data, max_output + 1)
    except zstd.ZstdError:
        return b"", INVALID_COMPRESSED_BODY

    if error is not None:
        return body, error
    if len(body) > max_output:
        return body[:max_output], DECODED_BODY_LIMIT_EXCEEDED
    return body, _validate_complete_zstd_frames(data, max_output)


def _decode_supported_body_with_complete_status(
    data: bytes,
    encoding: str,
    max_output: int,
) -> tuple[bytes, str | None]:
    if encoding in ("gzip", "deflate"):
        return _decompress_zlib_json_usage_body(
            data,
            encoding,
            max_output,
        )
    if encoding == "br":
        try:
            body, finished, limited = _decompress_brotli_bounded_with_status(
                data,
                max_output,
                validate_complete_input=True,
            )
        except brotli.error:
            return b"", INVALID_COMPRESSED_BODY
        if limited:
            return body, DECODED_BODY_LIMIT_EXCEEDED
        if data and not finished:
            return body, INCOMPLETE_COMPRESSED_BODY
        return body, None
    if encoding == "zstd":
        return _decompress_zstd_json_usage_body(data, max_output)
    raise ValueError(f"unsupported content encoding: {encoding}")


def decode_captured_json_usage_body(
    captured_body: CapturedStreamBody,
    headers: http.Headers,
) -> tuple[bytes, str | None]:
    """Admit only complete captured responses to bounded JSON usage decoding.

    A retained prefix may contain complete compressed frames and valid JSON
    even when an unseen suffix invalidates the response. Reject capture
    truncation before decoding; incremental inspectors own their completion
    checks independently of this buffer.
    """
    if captured_body.truncated:
        return b"", INCOMPLETE_COMPRESSED_BODY
    if not captured_body.buffer:
        return b"", None
    return decompress_json_usage_body(
        bytes(captured_body.buffer), headers, max_output=LARGE_RESPONSE_DECOMPRESS_LIMIT
    )


def decompress_json_usage_body(
    data: bytes,
    headers: http.Headers,
    max_output: int = LARGE_RESPONSE_DECOMPRESS_LIMIT,
) -> tuple[bytes, str | None]:
    """Decompress a JSON usage response body with an observable empty-prefix error.

    JSON usage fallback needs to distinguish a valid compressed empty response from an incomplete
    compressed frame that produced no JSON bytes. Strict zstd validation also
    rejects bodies that exceed its per-body frame budget.

    """
    encoding = content_encoding.read_folded(headers)
    if encoding is None:
        return b"", _CONTENT_ENCODING_HEADER_LIMIT_EXCEEDED
    if encoding in _SUPPORTED_ONE_SHOT_BODY_ENCODINGS:
        return _decode_supported_body_with_complete_status(
            data,
            encoding,
            max_output,
        )
    if encoding and encoding != "identity" and data:
        return b"", "unsupported content encoding"
    return data, None
