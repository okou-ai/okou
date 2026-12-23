"""Shared body size limits for mitm-addon buffering and decoding."""

# Cap for request and response stream buffers. Stream-buffered request-body
# billing inspection depends on this cap for complete, untruncated bodies, so do
# not raise its inspection cap independently without also changing that source.
STREAM_BUFFER_LIMIT = 64 * 1024

# Cap for connector request-body billing inspection. This is intentionally tied
# to STREAM_BUFFER_LIMIT while stream-buffered billing refinement reads complete
# bodies from request stream buffers.
REQUEST_BODY_BILLING_INSPECTION_LIMIT = STREAM_BUFFER_LIMIT

# Maximum decoded chunk size fed to incremental usage parsers. gzip/deflate
# also enforce this as a hard decompressor output limit. Brotli 1.2 treats its
# output_buffer_limit as a soft allocation threshold, so supporting br accepts
# that the decoder may transiently return more; body_decoding slices that output
# before parser delivery.
STREAM_DECODE_CHUNK_LIMIT = 64 * 1024  # 64 KB

# Initial decoded-output allowance for streaming compressed usage inspection.
# This permits small or initially bursty compressed bodies without imposing a
# fixed total cap on long, low-ratio streams. It limits bytes delivered to
# parsers, not Brotli's transient output allocation described above.
STREAM_DECODE_EXPANSION_GRACE = 5 * 1024 * 1024  # 5 MB

# Maximum cumulative decoded bytes allowed per compressed byte seen by a
# streaming compressed response session, after the grace allowance is spent.
STREAM_DECODE_MAX_EXPANSION_RATIO = 100

# Decompression cap for production model-provider and connector JSON usage
# fallback paths. Keep this larger than STREAM_BUFFER_LIMIT so diagnostic
# and silent usage fallbacks can parse complete usage payloads while still
# bounding decompression bombs.
LARGE_RESPONSE_DECOMPRESS_LIMIT = 5 * 1024 * 1024  # 5 MB
