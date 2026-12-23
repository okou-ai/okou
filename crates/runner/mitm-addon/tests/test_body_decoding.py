"""Tests for shared HTTP body decoding helpers."""

import gzip
import hashlib
import zlib

import brotli
import pytest
import zstandard

from body_decoding import (
    create_stream_decode_session,
    decompress_json_usage_body,
    stream_decode_skip_reason,
)
from body_limits import (
    STREAM_BUFFER_LIMIT,
    STREAM_DECODE_CHUNK_LIMIT,
    STREAM_DECODE_EXPANSION_GRACE,
    STREAM_DECODE_MAX_EXPANSION_RATIO,
)
from tests.body_decode_helpers import (
    compress_one_shot_body,
    pseudo_random_ascii,
    track_brotli_decompressor,
    track_zlib_decompressor,
    track_zstd_decompressor,
    zstd_skippable_frame,
)
from tests.repeated_bytes_helpers import repeat_bytes
from usage.json_selective import JsonSelectiveExtractor

_ZLIB_INPUT_BOUND = 1024


def _many_empty_zlib_members(encoding: str) -> bytes:
    member = compress_one_shot_body(encoding, b"")
    return member * (STREAM_BUFFER_LIMIT // len(member))


def _assert_zlib_input_is_bounded(stats) -> None:
    assert stats["calls"] > 0
    assert stats["max_input"] <= _ZLIB_INPUT_BOUND
    assert stats["max_unused_data"] <= _ZLIB_INPUT_BOUND


class TestStreamDecodeSession:
    """Direct tests for the bounded streaming decoder session lifecycle."""

    def test_supported_encodings_across_small_chunks(self):
        plaintext = b'{"model":"claude-sonnet-4-6","usage":{"input_tokens":42}}'
        compressed_by_encoding = {
            "gzip": gzip.compress(plaintext),
            "deflate": zlib.compress(plaintext),
            "br": brotli.compress(plaintext),
        }

        for encoding, compressed in compressed_by_encoding.items():
            chunks: list[bytes] = []
            session = create_stream_decode_session(encoding, chunks.append)
            assert session is not None
            for idx in range(0, len(compressed), 3):
                session.feed(compressed[idx : idx + 3])
            assert b"".join(chunks) == plaintext, encoding
            assert session.finish_error() is None

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_session_reports_truncated_trailer(self, encoding):
        plaintext = b'{"model":"claude-sonnet-4-6","usage":{"input_tokens":42}}'
        compressed = gzip.compress(plaintext) if encoding == "gzip" else zlib.compress(plaintext)
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(compressed[:-1])

        assert b"".join(chunks) == plaintext
        assert session.finish_error() == "incomplete compressed body"

    def test_brotli_session_reports_truncated_stream(self):
        plaintext = b'{"model":"claude-sonnet-4-6","usage":{"input_tokens":42}}'
        compressed = brotli.compress(plaintext)
        chunks: list[bytes] = []
        session = create_stream_decode_session("br", chunks.append)
        assert session is not None

        session.feed(compressed[:-1])

        assert session.finish_error() == "incomplete compressed body"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_session_reports_corrupt_member_after_decoded_payload(self, encoding):
        plaintext = b'{"model":"claude-sonnet-4-6","usage":{"input_tokens":42}}'
        trailing_member = bytearray(compress_one_shot_body(encoding, b""))
        checksum_offset = -8 if encoding == "gzip" else -1
        trailing_member[checksum_offset] ^= 0xFF
        compressed = compress_one_shot_body(encoding, plaintext) + bytes(trailing_member)
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(compressed)

        assert b"".join(chunks) == plaintext
        assert session.finish_error() == "invalid compressed body"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_concatenated_zlib_members_same_callback(self, encoding):
        plaintext = b'{"model":"claude-sonnet-4-6","usage":{"input_tokens":42}}'
        if encoding == "gzip":
            compressed = gzip.compress(b"") + gzip.compress(plaintext)
        else:
            compressed = zlib.compress(b"") + zlib.compress(plaintext)
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(compressed)

        assert b"".join(chunks) == plaintext
        assert session.finish_error() is None

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_many_empty_zlib_members_use_bounded_input(self, monkeypatch, encoding):
        compressed = _many_empty_zlib_members(encoding)
        stats = track_zlib_decompressor(monkeypatch)
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(compressed)

        assert chunks == []
        assert session.finish_error() is None
        _assert_zlib_input_is_bounded(stats)

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_concatenated_zlib_members_across_callbacks(self, encoding):
        plaintext = b'{"model":"claude-sonnet-4-6","usage":{"input_tokens":42}}'
        if encoding == "gzip":
            empty_member = gzip.compress(b"")
            payload_member = gzip.compress(plaintext)
        else:
            empty_member = zlib.compress(b"")
            payload_member = zlib.compress(plaintext)
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(empty_member)
        session.feed(payload_member)

        assert b"".join(chunks) == plaintext
        assert session.finish_error() is None

    @pytest.mark.parametrize("encoding", ["", "identity"], ids=["missing", "identity"])
    def test_identity_stream_feeds_bounded_chunks(self, encoding):
        chunks: list[bytes] = []
        session = create_stream_decode_session(
            encoding,
            chunks.append,
            max_decoded_chunk=8,
        )
        assert session is not None
        session.feed(b"abcdefghijklmnopqrstuvwxy")
        assert chunks == [b"abcdefgh", b"ijklmnop", b"qrstuvwx", b"y"]
        assert session.finish_error() is None

    @pytest.mark.parametrize("encoding", ["", "identity"], ids=["missing", "identity"])
    def test_identity_stream_stops_between_bounded_chunks(self, encoding):
        chunks: list[bytes] = []
        continuation_checks = 0

        def should_continue() -> bool:
            nonlocal continuation_checks
            continuation_checks += 1
            return False

        session = create_stream_decode_session(
            encoding,
            chunks.append,
            max_decoded_chunk=8,
            should_continue=should_continue,
        )
        assert session is not None
        session.feed(b"abcdefghijklmnopqrstuvwxy")
        session.feed(b"later")
        assert chunks == [b"abcdefgh"]
        assert continuation_checks == 1
        assert session.finish_error() is None

    @pytest.mark.parametrize("encoding", ["", "identity"], ids=["missing", "identity"])
    def test_identity_stream_forwards_empty_chunks(self, encoding):
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None
        session.feed(b"")
        assert chunks == [b""]
        assert session.finish_error() is None

    @pytest.mark.parametrize("encoding", ["identity", "gzip", "br"])
    @pytest.mark.parametrize("max_decoded_chunk", [0, -1])
    def test_non_positive_max_decoded_chunk_is_rejected(self, encoding, max_decoded_chunk):
        chunks: list[bytes] = []

        with pytest.raises(ValueError, match=r"^max_decoded_chunk must be positive$"):
            create_stream_decode_session(
                encoding,
                chunks.append,
                max_decoded_chunk=max_decoded_chunk,
            )

        assert chunks == []

    def test_identity_document_parser_termination_stops_callbacks(self):
        extractor = JsonSelectiveExtractor(max_work_units=1)
        decoded_callbacks = 0

        def feed(chunk: bytes) -> None:
            nonlocal decoded_callbacks
            decoded_callbacks += 1
            extractor.feed(chunk)

        session = create_stream_decode_session(
            "",
            feed,
            should_continue=extractor.accepts_more_input,
        )
        assert session is not None

        session.feed(b"[0")
        assert extractor.accepts_more_input() is False

        session.feed(b"]")
        assert decoded_callbacks == 1
        assert extractor.finish().error == "work limit exceeded"
        assert session.finish_error() is None

    def test_gzip_high_ratio_output_is_chunked(self):
        plaintext = b"A" * (STREAM_DECODE_CHUNK_LIMIT * 3 + 123)
        chunks: list[bytes] = []
        session = create_stream_decode_session("gzip", chunks.append)
        assert session is not None

        session.feed(gzip.compress(plaintext))

        assert b"".join(chunks) == plaintext
        assert len(chunks) > 1
        assert max(len(chunk) for chunk in chunks) <= STREAM_DECODE_CHUNK_LIMIT
        assert session.finish_error() is None

    def test_brotli_high_ratio_output_is_chunked(self):
        plaintext = b"A" * (STREAM_DECODE_CHUNK_LIMIT * 3 + 123)
        chunks: list[bytes] = []
        session = create_stream_decode_session("br", chunks.append)
        assert session is not None

        session.feed(brotli.compress(plaintext))

        assert b"".join(chunks) == plaintext
        assert len(chunks) > 1
        assert max(len(chunk) for chunk in chunks) <= STREAM_DECODE_CHUNK_LIMIT
        assert session.finish_error() is None

    def test_brotli_high_ratio_output_stops_at_expansion_budget(self):
        plaintext = b"A" * (8 * 1024 * 1024)
        compressed = brotli.compress(plaintext)
        assert len(compressed) * STREAM_DECODE_MAX_EXPANSION_RATIO < STREAM_DECODE_EXPANSION_GRACE
        chunks: list[bytes] = []
        session = create_stream_decode_session("br", chunks.append)
        assert session is not None

        session.feed(compressed)

        assert b"".join(chunks) == plaintext[:STREAM_DECODE_EXPANSION_GRACE]
        assert max(len(chunk) for chunk in chunks) <= STREAM_DECODE_CHUNK_LIMIT
        assert session.finish_error() == "decoded body limit exceeded"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_document_parser_termination_stops_zlib_traversal(self, monkeypatch, encoding):
        dense_array = repeat_bytes(b"", b"0,", 40_000, b"0")
        random_tail = hashlib.shake_256(b"issue-25212-regression").hexdigest(128 * 1024).encode()
        plaintext = repeat_bytes(
            b'{"padding":[' + dense_array + b'],"random":"' + random_tail + b'","bulk":"',
            b"A",
            12 * 1024 * 1024,
            b'"}',
        )
        compressed = compress_one_shot_body(encoding, plaintext)
        assert 50 * len(compressed) < len(plaintext) < 100 * len(compressed)

        extractor = JsonSelectiveExtractor(max_work_units=65_536)
        decoded_callbacks = 0
        decoded_bytes = 0

        def feed(chunk: bytes) -> None:
            nonlocal decoded_bytes, decoded_callbacks
            decoded_callbacks += 1
            decoded_bytes += len(chunk)
            extractor.feed(chunk)

        stats = track_zlib_decompressor(monkeypatch)
        session = create_stream_decode_session(
            encoding,
            feed,
            should_continue=extractor.accepts_more_input,
        )
        assert session is not None
        midpoint = len(compressed) // 2

        session.feed(compressed[:midpoint])

        assert extractor.accepts_more_input() is False
        assert decoded_callbacks < len(plaintext) // STREAM_DECODE_CHUNK_LIMIT // 10
        assert decoded_bytes < len(plaintext) // 10
        assert stats["input_bytes"] < len(compressed) // 10
        counts_after_termination = (decoded_callbacks, decoded_bytes, stats["calls"])

        session.feed(compressed[midpoint:])

        assert (decoded_callbacks, decoded_bytes, stats["calls"]) == counts_after_termination
        assert extractor.finish().error == "work limit exceeded"
        assert session.finish_error() is None

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_expansion_budget_allows_exact_grace_and_empty_member(self, encoding):
        plaintext = b"A" * STREAM_DECODE_EXPANSION_GRACE
        compressed = compress_one_shot_body(encoding, plaintext) + compress_one_shot_body(
            encoding, b""
        )
        assert len(compressed) * STREAM_DECODE_MAX_EXPANSION_RATIO < len(plaintext)
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(compressed)

        assert b"".join(chunks) == plaintext
        assert session.finish_error() is None

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_high_ratio_output_stops_at_expansion_budget(self, encoding):
        plaintext_size = 8 * 1024 * 1024
        compression_block = hashlib.shake_256(b"vm0-streaming-zlib-ratio-budget").digest(5 * 1024)
        plaintext = (compression_block * (plaintext_size // len(compression_block) + 1))[
            :plaintext_size
        ]
        compressed = compress_one_shot_body(encoding, plaintext)
        assert len(compressed) < STREAM_DECODE_CHUNK_LIMIT
        expected_decoded_bytes = len(compressed) * STREAM_DECODE_MAX_EXPANSION_RATIO
        assert STREAM_DECODE_EXPANSION_GRACE < expected_decoded_bytes < len(plaintext)
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(compressed)

        assert b"".join(chunks) == plaintext[:expected_decoded_bytes]
        assert (
            len(chunks)
            == (expected_decoded_bytes + STREAM_DECODE_CHUNK_LIMIT - 1) // STREAM_DECODE_CHUNK_LIMIT
        )
        assert max(len(chunk) for chunk in chunks) <= STREAM_DECODE_CHUNK_LIMIT
        assert session.finish_error() == "decoded body limit exceeded"

        session.feed(compressed)

        assert b"".join(chunks) == plaintext[:expected_decoded_bytes]
        assert session.finish_error() == "decoded body limit exceeded"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_expansion_budget_is_shared_across_callbacks(self, encoding):
        plaintext = b"A" * (8 * 1024 * 1024)
        compressed = compress_one_shot_body(encoding, plaintext)
        assert len(compressed) * STREAM_DECODE_MAX_EXPANSION_RATIO < STREAM_DECODE_EXPANSION_GRACE
        split_at = len(compressed) // 3
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(compressed[:split_at])
        decoded_after_first_callback = sum(len(chunk) for chunk in chunks)
        assert 0 < decoded_after_first_callback < STREAM_DECODE_EXPANSION_GRACE
        session.feed(compressed[split_at:])

        assert b"".join(chunks) == plaintext[:STREAM_DECODE_EXPANSION_GRACE]
        assert session.finish_error() == "decoded body limit exceeded"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_concatenated_zlib_members_share_expansion_budget(self, encoding):
        first_plaintext = b"A" * (3 * 1024 * 1024)
        second_plaintext = b"B" * (3 * 1024 * 1024)
        first_member = compress_one_shot_body(encoding, first_plaintext)
        second_member = compress_one_shot_body(encoding, second_plaintext)
        assert (
            len(first_member + second_member) * STREAM_DECODE_MAX_EXPANSION_RATIO
            < STREAM_DECODE_EXPANSION_GRACE
        )
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(first_member)
        assert b"".join(chunks) == first_plaintext
        assert session.finish_error() is None
        session.feed(second_member)

        remaining = STREAM_DECODE_EXPANSION_GRACE - len(first_plaintext)
        assert b"".join(chunks) == first_plaintext + second_plaintext[:remaining]
        assert session.finish_error() == "decoded body limit exceeded"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_low_ratio_output_can_exceed_expansion_grace(self, encoding):
        plaintext = hashlib.shake_256(b"vm0-streaming-zlib-low-ratio").digest(
            STREAM_DECODE_EXPANSION_GRACE + STREAM_DECODE_CHUNK_LIMIT
        )
        compressed = compress_one_shot_body(encoding, plaintext)
        assert len(compressed) * STREAM_DECODE_MAX_EXPANSION_RATIO > len(plaintext)
        chunks: list[bytes] = []
        session = create_stream_decode_session(encoding, chunks.append)
        assert session is not None

        session.feed(compressed)

        assert b"".join(chunks) == plaintext
        assert session.finish_error() is None

    def test_gzip_error_short_circuits(self):
        chunks: list[bytes] = []
        session = create_stream_decode_session("gzip", chunks.append)
        assert session is not None
        session.feed(b"not gzip at all")
        session.feed(b"more garbage")
        session.feed(b"even more")
        assert chunks == []
        assert session.finish_error() == "invalid compressed body"

    def test_brotli_error_short_circuits(self, monkeypatch):
        stats = track_brotli_decompressor(monkeypatch)
        chunks: list[bytes] = []
        session = create_stream_decode_session("br", chunks.append)
        assert session is not None

        session.feed(b"not brotli at all")
        calls_after_error = stats["calls"]
        session.feed(b"more garbage")

        assert chunks == []
        assert stats["calls"] == calls_after_error
        assert session.finish_error() == "invalid compressed body"

    def test_brotli_has_no_stream_decode_skip_reason(self):
        assert stream_decode_skip_reason("br") is None

    def test_zstd_unsafe_encoding_does_not_feed(self):
        chunks: list[bytes] = []
        session = create_stream_decode_session("zstd", chunks.append)
        assert session is None
        assert chunks == []

    def test_zstd_has_specific_stream_decode_skip_reason(self):
        assert stream_decode_skip_reason("zstd") == "zstd streaming output cannot be hard-bounded"

    def test_repeated_error_input_does_not_raise(self):
        chunks: list[bytes] = []
        session = create_stream_decode_session("gzip", chunks.append)
        assert session is not None
        session.feed(b"garbage")
        session.feed(b"more garbage")
        assert chunks == []
        assert session.finish_error() == "invalid compressed body"

    def test_unsupported_encoding_does_not_feed(self):
        chunks: list[bytes] = []
        session = create_stream_decode_session("compress", chunks.append)
        assert session is None
        assert chunks == []

    def test_short_circuit_skips_decomp_fn_after_failure(self, mitm_ctx, monkeypatch):
        # zlib's C decompressor type has read-only methods, so the shared
        # transparent factory proxy records delegations.
        stats = track_zlib_decompressor(monkeypatch)
        chunks: list[bytes] = []
        with mitm_ctx():
            session = create_stream_decode_session("gzip", chunks.append)
            assert session is not None
            session.feed(b"not gzip")
            session.feed(b"more garbage")
            session.feed(b"and more")
        # Only the first chunk reaches zlib; later ones are short-circuited.
        assert stats["objects"] == 1
        assert stats["calls"] == 1
        assert chunks == []
        assert session.finish_error() == "invalid compressed body"


class TestDecompressJsonUsageBody:
    """Direct tests for strict JSON usage decompression."""

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_many_empty_zlib_members_use_bounded_input(self, headers, monkeypatch, encoding):
        compressed = _many_empty_zlib_members(encoding)
        stats = track_zlib_decompressor(
            monkeypatch,
            "zlib_decoding.zlib.decompressobj",
        )
        hdrs = headers(("Content-Encoding", encoding))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=1)

        assert decoded == b""
        assert error is None
        _assert_zlib_input_is_bounded(stats)

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_concatenated_zlib_members_return_complete_body(self, headers, encoding):
        first = b'{"usage":'
        second = b'{"input_tokens":1}}'
        compressed = compress_one_shot_body(encoding, first) + compress_one_shot_body(
            encoding, second
        )
        hdrs = headers(("Content-Encoding", encoding))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=1024)

        assert decoded == first + second
        assert error is None

    def test_brotli_exact_limit_consumes_later_frame_trailer(self, headers, monkeypatch):
        body = pseudo_random_ascii(13)
        compressed = brotli.compress(body)
        assert len(compressed) == 17

        boundary_decoder = brotli.Decompressor()
        assert boundary_decoder.process(compressed[:16]) == body
        assert not boundary_decoder.is_finished()

        stats = track_brotli_decompressor(monkeypatch)
        hdrs = headers(("Content-Encoding", "br"))
        decoded, error = decompress_json_usage_body(
            compressed,
            hdrs,
            max_output=len(body),
        )
        assert stats["calls"] == 2
        assert stats["max_input"] == 16

        truncated, truncated_error = decompress_json_usage_body(
            compressed[:-1],
            hdrs,
            max_output=len(body),
        )

        assert decoded == body
        assert error is None
        assert truncated == body
        assert truncated_error == "incomplete compressed body"

    def test_brotli_exact_limit_validates_later_wire_input(self, headers, monkeypatch):
        body = pseudo_random_ascii(12)
        compressed = brotli.compress(body)
        assert len(compressed) == 16
        malformed = compressed + b"trailing garbage"

        stats = track_brotli_decompressor(monkeypatch)
        hdrs = headers(("Content-Encoding", "br"))
        decoded, error = decompress_json_usage_body(
            malformed,
            hdrs,
            max_output=len(body),
        )

        assert stats["calls"] == 2
        assert stats["max_input"] == 16
        assert decoded == b""
        assert error == "invalid compressed body"

    def test_brotli_single_frame_exceeding_limit_returns_error(self, headers):
        body = pseudo_random_ascii(33)
        compressed = brotli.compress(body)
        hdrs = headers(("Content-Encoding", "br"))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=32)

        assert decoded == body[:32]
        assert error == "decoded body limit exceeded"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_exact_limit_accepts_empty_trailing_members(self, headers, encoding):
        body = b"A" * 32
        compressed = (
            compress_one_shot_body(encoding, body)
            + compress_one_shot_body(encoding, b"")
            + compress_one_shot_body(encoding, b"")
        )
        hdrs = headers(("Content-Encoding", encoding))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=len(body))

        assert decoded == body
        assert error is None

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_exact_limit_rejects_nonempty_trailing_member(self, headers, encoding):
        body = b"A" * 32
        compressed = (
            compress_one_shot_body(encoding, body)
            + compress_one_shot_body(encoding, b"")
            + compress_one_shot_body(encoding, b"B")
        )
        hdrs = headers(("Content-Encoding", encoding))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=len(body))

        assert decoded == body
        assert error == "decoded body limit exceeded"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_exact_limit_classifies_invalid_trailing_data(self, headers, encoding):
        body = b"A" * 32
        compressed = compress_one_shot_body(encoding, body) + b"not compressed"
        hdrs = headers(("Content-Encoding", encoding))

        _decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=len(body))

        assert error == "invalid compressed body"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_exact_limit_classifies_incomplete_trailing_member(self, headers, encoding):
        body = b"A" * 32
        trailing_member = compress_one_shot_body(encoding, b"")
        compressed = compress_one_shot_body(encoding, body) + trailing_member[:-1]
        hdrs = headers(("Content-Encoding", encoding))

        _decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=len(body))

        assert error == "incomplete compressed body"

    @pytest.mark.parametrize("encoding", ["gzip", "deflate"])
    def test_zlib_single_member_exceeding_limit_returns_error(self, headers, encoding):
        body = b"A" * 33
        compressed = compress_one_shot_body(encoding, body)
        hdrs = headers(("Content-Encoding", encoding))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=32)

        assert decoded == body[:32]
        assert error == "decoded body limit exceeded"

    def test_zstd_valid_single_frame_returns_decoded_body(self, headers):
        body = b'{"usage":{"input_tokens":1}}'
        compressed = zstandard.ZstdCompressor().compress(body)
        hdrs = headers(("Content-Encoding", "zstd"))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=1024)

        assert decoded == body
        assert error is None

    def test_zstd_valid_concatenated_frames_return_decoded_body(self, headers):
        first = b'{"usage":'
        second = b'{"input_tokens":1}}'
        compressed = zstandard.ZstdCompressor().compress(
            first
        ) + zstandard.ZstdCompressor().compress(second)
        hdrs = headers(("Content-Encoding", "zstd"))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=1024)

        assert decoded == first + second
        assert error is None

    def test_zstd_invalid_body_returns_error(self, headers):
        hdrs = headers(("Content-Encoding", "zstd"))

        _decoded, error = decompress_json_usage_body(b"not zstd", hdrs, max_output=1024)

        assert error == "invalid compressed body"

    def test_zstd_truncated_first_frame_returns_error(self, headers):
        compressed = zstandard.ZstdCompressor().compress(b'{"ok":true}')
        hdrs = headers(("Content-Encoding", "zstd"))

        _decoded, error = decompress_json_usage_body(compressed[:-1], hdrs, max_output=1024)

        assert error == "incomplete compressed body"

    def test_zstd_trailing_garbage_returns_error(self, headers):
        compressed = zstandard.ZstdCompressor().compress(b'{"ok":true}') + b"garbage"
        hdrs = headers(("Content-Encoding", "zstd"))

        _decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=1024)

        assert error == "invalid compressed body"

    def test_zstd_trailing_truncated_frame_returns_error(self, headers):
        first = zstandard.ZstdCompressor().compress(b'{"ok":true}')
        trailing_frame = zstandard.ZstdCompressor().compress(b"{}")
        hdrs = headers(("Content-Encoding", "zstd"))

        _decoded, error = decompress_json_usage_body(
            first + trailing_frame[:5],
            hdrs,
            max_output=1024,
        )

        assert error == "incomplete compressed body"

    @pytest.mark.parametrize("max_output", [128, 3 * 64 * 1024 + 123])
    def test_zstd_decoded_limit_exceeded_returns_error(self, headers, monkeypatch, max_output):
        body = b"x" * (max_output + 1)
        compressed = zstandard.ZstdCompressor().compress(body)
        hdrs = headers(("Content-Encoding", "zstd"))
        stats = track_zstd_decompressor(monkeypatch, max_output=max_output + 1)

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=max_output)

        assert decoded == body[:max_output]
        assert error == "decoded body limit exceeded"
        assert stats["output_bytes"] == max_output + 1
        assert 0 < stats["max_output_request"] <= min(max_output + 1, 64 * 1024)

    def test_zstd_without_content_size_returns_decoded_body(self, headers):
        body = b'{"usage":{"input_tokens":1}}'
        compressed = zstandard.ZstdCompressor(write_content_size=False).compress(body)
        hdrs = headers(("Content-Encoding", "zstd"))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=1024)

        assert decoded == body
        assert error is None

    @pytest.mark.parametrize("truncated_tail", [False, True])
    def test_zstd_drains_buffered_output_across_frames_and_preserves_completion_policy(
        self, headers, monkeypatch, truncated_tail
    ):
        first = b"a" * (3 * STREAM_DECODE_CHUNK_LIMIT)
        second = b"b" * (2 * STREAM_DECODE_CHUNK_LIMIT)
        compressor = zstandard.ZstdCompressor(write_content_size=False)
        compressed = (
            compressor.compress(first)
            + zstd_skippable_frame(b"ignored metadata")
            + compressor.compress(second)
        )
        if truncated_tail:
            compressed += compressor.compress(b"")[:5]
        body = first + second
        hdrs = headers(("Content-Encoding", "zstd"))
        max_output = len(body) + 1
        stats = track_zstd_decompressor(monkeypatch, max_output=max_output + 1)

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=max_output)

        assert decoded == body
        assert error == ("incomplete compressed body" if truncated_tail else None)
        assert 0 < stats["max_output_request"] <= 64 * 1024

    @pytest.mark.parametrize("skippable_count", [63, 64])
    def test_zstd_skippable_frames_consume_strict_frame_budget(self, headers, skippable_count):
        body = b"{}"
        compressed = zstandard.ZstdCompressor().compress(body) + (
            zstd_skippable_frame() * skippable_count
        )
        hdrs = headers(("Content-Encoding", "zstd"))

        decoded, error = decompress_json_usage_body(compressed, hdrs, max_output=3)

        assert decoded == body
        assert error == (None if skippable_count == 63 else "compressed frame limit exceeded")


class TestStrictZstdFrameBudget:
    """Real decoding preserves strict frame and bounded allocation contracts."""

    def test_zstd_validation_bounds_frame_transitions_for_strict_consumers(
        self, headers, monkeypatch
    ):
        frame = zstandard.ZstdCompressor().compress(b"")
        hdrs = headers(("Content-Encoding", "zstd"))
        stats = track_zstd_decompressor(monkeypatch, max_output=2)

        accepted = frame * 64
        decoded, error = decompress_json_usage_body(
            accepted,
            hdrs,
            max_output=1,
        )

        assert decoded == b""
        assert error is None
        assert stats["objects"] <= 128
        assert 0 < stats["max_input"] <= 1024

        over_budget = frame * (STREAM_BUFFER_LIMIT // len(frame))
        assert len(over_budget) < STREAM_BUFFER_LIMIT

        stats["objects"] = 0
        decoded, error = decompress_json_usage_body(over_budget, hdrs, max_output=1)
        assert decoded == b""
        assert error == "compressed frame limit exceeded"
        assert stats["objects"] <= 64


def _single_member_body(encoding: str, wire_size: int, decoded_body: bytes) -> bytes:
    """Add no-output metadata/blocks to an independently validated single member."""
    wbits = 16 + zlib.MAX_WBITS if encoding == "gzip" else zlib.MAX_WBITS
    compressed = zlib.compress(decoded_body, wbits=wbits)
    padding_size = wire_size - len(compressed)
    if encoding == "gzip":
        # RFC 1952 FNAME flag, followed by a zero-terminated name after the header.
        body = repeat_bytes(
            compressed[:3] + bytes([compressed[3] | 8]) + compressed[4:10],
            b"m",
            padding_size - 1,
            b"\0" + compressed[10:],
        )
    else:
        # Empty non-final stored blocks are five bytes. An empty fixed-Huffman
        # block followed by an empty stored block is six bytes, ending aligned.
        # Mix them to reach the exact boundary without producing any output.
        six_byte_blocks = padding_size % 5
        five_byte_blocks = (padding_size - 6 * six_byte_blocks) // 5
        body = repeat_bytes(
            compressed[:2] + b"\x02\x00\x00\x00\xff\xff" * six_byte_blocks,
            b"\x00\x00\x00\xff\xff",
            five_byte_blocks,
            compressed[2:],
        )
    assert len(body) == wire_size
    assert zlib.decompress(body, wbits=wbits) == decoded_body
    return body


@pytest.mark.parametrize("encoding", ["gzip", "deflate"])
def test_large_zlib_input_preserves_json_usage(headers, encoding):
    decoded_body = b"ordinary response"
    body = _single_member_body(encoding, 128 * 1024 + 1, decoded_body)
    assert decompress_json_usage_body(body, headers(("Content-Encoding", encoding))) == (
        decoded_body,
        None,
    )
