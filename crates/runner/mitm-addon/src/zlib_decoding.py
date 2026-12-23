"""Bounded complete-stream traversal for zlib-backed encodings."""

import zlib
from dataclasses import dataclass
from typing import Literal

from compressed_input import CompressedInputCursor

GZIP_WBITS = 16 + zlib.MAX_WBITS
ZLIB_WRAPPED_WBITS = zlib.MAX_WBITS
RAW_DEFLATE_WBITS = -zlib.MAX_WBITS

ZlibDecodeStatus = Literal[
    "complete",
    "invalid",
    "incomplete",
    "trailing_data",
    "output_limit_exceeded",
]


@dataclass(frozen=True, slots=True)
class ZlibDecodeResult:
    """Only a complete stream has a decoded body."""

    body: bytes
    status: ZlibDecodeStatus


def decode_zlib_bounded(
    data: bytes,
    *,
    wbits: int,
    max_output: int,
    allow_concatenated: bool = True,
) -> ZlibDecodeResult:
    """Decode complete zlib-backed members under one output cap.

    Input is traversed once in bounded chunks. At an exact output boundary,
    each decompressor call may materialize one temporary probe byte so the
    result can distinguish complete empty tails from real overflow. The probe
    byte is never retained in ``body``.

    With concatenation disabled, any bytes after the first member are
    trailing data, even if they form another valid member.
    """
    if max_output < 0:
        raise ValueError("max_output must be non-negative")

    input_cursor = CompressedInputCursor(data)
    if not input_cursor:
        return ZlibDecodeResult(b"", "complete")

    out = bytearray()
    obj = zlib.decompressobj(wbits)

    while input_cursor:
        remaining_output = max_output - len(out)
        try:
            decoded = obj.decompress(
                input_cursor.take(),
                max_length=remaining_output + 1,
            )
        except zlib.error:
            return ZlibDecodeResult(b"", "invalid")

        if len(decoded) > remaining_output:
            return ZlibDecodeResult(b"", "output_limit_exceeded")
        out.extend(decoded)

        if obj.eof:
            input_cursor.carry(obj.unused_data)
            if not input_cursor:
                return ZlibDecodeResult(bytes(out), "complete")
            if not allow_concatenated:
                return ZlibDecodeResult(b"", "trailing_data")
            obj = zlib.decompressobj(wbits)
        elif obj.unconsumed_tail:
            input_cursor.carry(obj.unconsumed_tail)

    return ZlibDecodeResult(b"", "incomplete")
