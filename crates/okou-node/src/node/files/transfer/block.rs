//! Length-prefixed blocks shared by tree batches and large file streams.
use std::io;

use bytes::Bytes;
use tokio::io::{AsyncRead, AsyncReadExt};

use crate::node::files::{self, Error};

pub(super) const MAX_BYTES: u64 = 8 * 1024 * 1024;

pub(super) fn packed(size: u64) -> bool {
    (4096..=MAX_BYTES).contains(&size)
}

// Grow a transfer-scoped scratch buffer without copying stale bytes or doubling
// past MAX_BYTES when consecutive blocks creep closer to the 8 MiB ceiling.
pub(super) fn ensure_scratch_len(buf: &mut Vec<u8>, len: usize) {
    if buf.len() >= len {
        return;
    }
    if buf.capacity() < len {
        let cap = buf
            .capacity()
            .saturating_mul(2)
            .min(MAX_BYTES as usize)
            .max(len);
        *buf = Vec::new();
        buf.reserve_exact(cap);
    }
    buf.resize(len, 0);
}

pub(super) fn compress(
    compressor: &mut zstd::bulk::Compressor<'_>,
    data: &[u8],
) -> io::Result<Option<Vec<u8>>> {
    let encoded = compressor.compress(data)?;
    Ok((encoded.len() < data.len()).then_some(encoded))
}

#[derive(Default)]
pub(super) struct Decoder {
    wire: Vec<u8>,
    decompressor: Option<zstd::bulk::Decompressor<'static>>,
}

impl Decoder {
    pub(super) async fn read(
        &mut self,
        io: &mut (impl AsyncRead + Unpin),
        expected: usize,
    ) -> files::Result<(Bytes, u64)> {
        let size = if packed(expected as u64) {
            io.read_u32().await? as usize
        } else {
            expected
        };
        if (size == 0 && expected != 0) || size > expected {
            return Err(Error::BadRequest("Invalid transfer block size"));
        }
        if size == expected {
            let mut wire = vec![0; size];
            io.read_exact(&mut wire).await?;
            return Ok((wire.into(), size as u64));
        }
        let mut scratch = std::mem::take(self);
        ensure_scratch_len(&mut scratch.wire, size);
        let Some(buf) = scratch.wire.get_mut(..size) else {
            return Err(io::Error::other("Wire transfer block buffer unavailable").into());
        };
        io.read_exact(buf).await?;
        let (bytes, scratch) = tokio::task::spawn_blocking(move || {
            let decompressor = match &mut scratch.decompressor {
                Some(decompressor) => decompressor,
                None => scratch
                    .decompressor
                    .insert(zstd::bulk::Decompressor::new()?),
            };
            let Some(wire) = scratch.wire.get(..size) else {
                return Err(io::Error::other("Wire transfer block buffer unavailable"));
            };
            let bytes = decompressor.decompress(wire, expected)?;
            Ok::<_, io::Error>((bytes, scratch))
        })
        .await
        .map_err(io::Error::other)??;
        if bytes.len() != expected {
            return Err(Error::BadRequest("Incorrect transfer block length"));
        }
        *self = scratch;
        Ok((bytes.into(), size as u64))
    }
}
