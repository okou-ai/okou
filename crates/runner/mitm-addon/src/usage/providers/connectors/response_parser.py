"""Connector response parser result types."""

from collections.abc import Callable, Iterator
from typing import NamedTuple


class ConnectorResponseParser(NamedTuple):
    """Cooperative parser hooks for connector response-body usage extraction.

    A registered factory may return no parser. Every parser it creates must
    deliver bounded work through ``feed_steps`` and publish unparsed state
    through ``finish_decode_error`` if decoding fails or inspection is abandoned.

    Each step covers at most one bounded row (including identity and reporting)
    or a bounded fragment. Blank and failed rows must also yield. Response
    streaming shares one work quantum across all decoded chunks in a wire
    callback. The transport joins pending steps before the next body event
    or read and before terminal reporting.

    ### Incremental parser delivery

    ``feed`` binds the shared decoder's synchronous adapter. Connector inspection
    iterates over decoded chunks lazily and passes each to ``feed_steps``.
    The streaming decode chunk limit applies to all encodings, including
    identity. For ``gzip``, ``deflate``, and ``br``, the decoder also enforces a
    response-wide decoded-byte budget. Brotli 1.2's ``output_buffer_limit`` is
    a soft threshold for temporary allocations.

    ``should_continue`` is optional and only valid for one-document parsers
    whose errors are permanent. Response decoding checks it after each decoded
    chunk and stops inspection once it returns false. Event- or line-scoped
    parsers that recover on later input must leave it unset.

    ### Terminal fallback for non-incremental encodings

    When policy allows buffered JSON inspection for ``zstd``, the addon strictly
    decodes the complete response before passing the body to ``feed_steps``.
    The native response hook owns and joins the cooperative continuation.
    Implementations must treat ``b""`` as a no-op.

    ### Finalization and interruption

    ``report_on_interruption`` explicitly declares whether state accumulated by
    this parser may be finalized and reported after a connection error. Use it
    only when partial observations are independently billable. Ordinary JSON
    parsers must leave it false so an incomplete body cannot reach request-side
    billing fallbacks.

    ``finish`` is optional. When provided, normal completed-response
    finalization calls it once after streaming has fed all chunks and before
    ``report_connector_usage`` consumes connector metadata. An interrupted
    response also calls it when ``report_on_interruption`` is true. It should
    publish final parser state to connector-owned ``flow.metadata`` keys through
    the closure created by the connector parser factory.

    ``finish_decode_error`` replaces normal finalization on failure, including
    incomplete compressed input. Its second argument indicates an oversized
    wire response. It runs before any opted-in interruption
    report so partial input cannot be mistaken for a successful zero count.
    """

    feed: Callable[[bytes], None]
    feed_steps: Callable[[bytes], Iterator[None]]
    report_on_interruption: bool
    finish_decode_error: Callable[[str, bool], None]
    finish: Callable[[], None] | None = None
    should_continue: Callable[[], bool] | None = None
