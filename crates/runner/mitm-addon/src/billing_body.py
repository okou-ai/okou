"""Request body decoding policy for connector billing inspection."""

from mitmproxy import http

import content_encoding
from body_limits import REQUEST_BODY_BILLING_INSPECTION_LIMIT
from zlib_decoding import GZIP_WBITS, RAW_DEFLATE_WBITS, ZLIB_WRAPPED_WBITS, decode_zlib_bounded


def _decode_gzip(data: bytes) -> bytes | None:
    """Decode every gzip member under one output cap."""
    result = decode_zlib_bounded(
        data,
        wbits=GZIP_WBITS,
        max_output=REQUEST_BODY_BILLING_INSPECTION_LIMIT,
    )
    return result.body if result.status == "complete" else None


def _decode_deflate(data: bytes) -> bytes | None:
    """Decode one zlib-wrapped or raw deflate stream under one output cap."""
    for wbits in (ZLIB_WRAPPED_WBITS, RAW_DEFLATE_WBITS):
        result = decode_zlib_bounded(
            data,
            wbits=wbits,
            max_output=REQUEST_BODY_BILLING_INSPECTION_LIMIT,
            allow_concatenated=False,
        )
        if result.status == "complete":
            return result.body
        if result.status == "output_limit_exceeded":
            return None
    return None


def decode_request_body_for_billing(
    raw_content: bytes | None,
    headers: http.Headers,
) -> bytes | None:
    """Decode only complete request bodies within the billing limits.

    Invalid or unsupported encodings and exhausted header budgets make the
    body uninspectable. All gzip members share one decoded-output budget.
    Deflate accepts one zlib-wrapped or raw stream.
    """
    if not raw_content or len(raw_content) > REQUEST_BODY_BILLING_INSPECTION_LIMIT:
        return None

    encoding = content_encoding.read_folded(headers)
    if encoding is None:
        return None
    if not encoding or encoding == "identity":
        return raw_content
    if encoding == "gzip":
        return _decode_gzip(raw_content)
    if encoding == "deflate":
        return _decode_deflate(raw_content)
    return None
