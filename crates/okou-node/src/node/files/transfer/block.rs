//! Length-prefixed blocks shared by packed transfer batches and large file streams.
use std::io;

use bytes::Bytes;
use tokio::io::{AsyncRead, AsyncReadExt};

use crate::node::files::{self, Error};

pub const MAX_BYTES: u64 = 8 * 1024 * 1024;

pub(super) const INCOMPRESSIBLE_STREAK_TRIGGER: u8 = 3;
pub(super) const INCOMPRESSIBLE_SKIP_CHUNKS: u8 = 15;

#[derive(Default, Clone, Copy)]
pub(super) struct ProbeBackoff {
    raw_streak: u8,
    skip_remaining: u8,
}

impl ProbeBackoff {
    pub(super) fn should_probe(&mut self) -> bool {
        if self.skip_remaining > 0 {
            self.skip_remaining -= 1;
            return false;
        }
        true
    }

    pub(super) fn record(&mut self, compressed: bool) {
        if compressed {
            self.raw_streak = 0;
            self.skip_remaining = 0;
        } else {
            self.raw_streak = self.raw_streak.saturating_add(1);
            if self.raw_streak >= INCOMPRESSIBLE_STREAK_TRIGGER {
                self.skip_remaining = INCOMPRESSIBLE_SKIP_CHUNKS;
            }
        }
    }
}

pub fn packed(size: u64) -> bool {
    (4096..=MAX_BYTES).contains(&size)
}

// Grow a transfer-scoped scratch buffer without copying stale bytes or doubling
// past `cap_limit` when consecutive blocks creep closer to the protocol ceiling.
#[cfg(not(target_os = "android"))]
pub(super) fn ensure_scratch_len(buf: &mut Vec<u8>, len: usize) {
    ensure_scratch_len_capped(buf, len, MAX_BYTES as usize);
}

pub(super) fn ensure_scratch_len_capped(buf: &mut Vec<u8>, len: usize, cap_limit: usize) {
    if buf.len() >= len {
        return;
    }
    if buf.capacity() < len {
        let cap = buf.capacity().saturating_mul(2).min(cap_limit).max(len);
        *buf = Vec::new();
        buf.reserve_exact(cap);
    }
    buf.resize(len, 0);
}

// Reserve spare capacity for appending bytes without Vec's default doubling
// overshooting `cap_limit` (e.g., turning an 8 MiB batch into a 16 MiB buffer).
pub(super) fn reserve_bounded(buf: &mut Vec<u8>, additional: usize, cap_limit: usize) {
    let needed = buf.len().saturating_add(additional);
    if buf.capacity() >= needed {
        return;
    }
    let cap = buf.capacity().saturating_mul(2).min(cap_limit).max(needed);
    buf.reserve_exact(cap - buf.len());
}

pub(super) fn compress_to_scratch(
    compressor: &mut zstd::bulk::Compressor<'_>,
    data: &[u8],
    scratch: &mut Vec<u8>,
) -> io::Result<Option<usize>> {
    let bound = zstd::compress_bound(data.len());
    scratch.clear();
    if scratch.capacity() < bound {
        let cap = scratch
            .capacity()
            .saturating_mul(2)
            .min(zstd::compress_bound(super::delta::MAX_PACKED_REUSE_RAW))
            .max(bound);
        *scratch = Vec::new();
        scratch.reserve_exact(cap);
    }
    let written = compressor.compress_to_buffer(data, scratch)?;
    Ok((written < data.len()).then_some(written))
}

#[cfg(not(target_os = "android"))]
pub(super) fn compress_with_prefix(
    compressor: &mut zstd::bulk::Compressor<'_>,
    data: &[u8],
    prefix_len: usize,
    dst: &mut Vec<u8>,
) -> io::Result<Option<usize>> {
    let bound = prefix_len + zstd::compress_bound(data.len());
    let cap_limit = prefix_len + zstd::compress_bound(super::delta::MAX_PACKED_REUSE_RAW);
    dst.clear();
    if dst.capacity() < bound {
        let cap = dst.capacity().saturating_mul(2).min(cap_limit).max(bound);
        *dst = Vec::new();
        dst.reserve_exact(cap);
    }
    dst.resize(prefix_len, 0);
    let mut cursor = io::Cursor::new(&mut *dst);
    cursor.set_position(prefix_len as u64);
    let written = compressor.compress_to_buffer(data, &mut cursor)?;
    if written < data.len() {
        Ok(Some(written))
    } else {
        dst.clear();
        Ok(None)
    }
}

pub(super) fn compress_into(
    compressor: &mut zstd::bulk::Compressor<'_>,
    data: &[u8],
    scratch: &mut Vec<u8>,
) -> io::Result<Option<Vec<u8>>> {
    let Some(written) = compress_to_scratch(compressor, data, scratch)? else {
        return Ok(None);
    };
    let encoded = scratch
        .get(..written)
        .ok_or_else(|| io::Error::other("Compressed transfer block buffer unavailable"))?;
    Ok(Some(encoded.to_vec()))
}

#[derive(Default)]
pub struct Decoder {
    wire: Vec<u8>,
    decoded: Vec<u8>,
    decompressor: Option<zstd::bulk::Decompressor<'static>>,
}

impl Decoder {
    pub(super) async fn read_wire(
        &mut self,
        io: &mut (impl AsyncRead + Unpin),
        wire_len: usize,
        cap_limit: usize,
    ) -> files::Result<()> {
        ensure_scratch_len_capped(&mut self.wire, wire_len, cap_limit);
        let Some(buf) = self.wire.get_mut(..wire_len) else {
            return Err(io::Error::other("Wire transfer block buffer unavailable").into());
        };
        io.read_exact(buf).await?;
        Ok(())
    }

    pub fn wire_slice(&self, wire_len: usize) -> Option<&[u8]> {
        self.wire.get(..wire_len)
    }

    pub(super) fn decompress_wire_into(
        &mut self,
        wire_len: usize,
        raw_len: usize,
        dst: &mut [u8],
    ) -> io::Result<usize> {
        let Some(wire) = self.wire.get(..wire_len) else {
            return Err(io::Error::other("Wire transfer block buffer unavailable"));
        };
        let Some(out) = dst.get_mut(..raw_len) else {
            return Err(io::Error::other(
                "Decoded transfer block buffer unavailable",
            ));
        };
        let decompressor = match &mut self.decompressor {
            Some(decompressor) => decompressor,
            None => self.decompressor.insert(zstd::bulk::Decompressor::new()?),
        };
        decompressor.decompress_to_buffer(wire, out)
    }

    pub fn decompress_wire_slice(
        &mut self,
        wire_len: usize,
        raw_len: usize,
    ) -> files::Result<&[u8]> {
        let Some(wire) = self.wire.get(..wire_len) else {
            return Err(io::Error::other("Wire transfer block buffer unavailable").into());
        };
        ensure_scratch_len_capped(
            &mut self.decoded,
            raw_len,
            super::delta::MAX_PACKED_REUSE_RAW,
        );
        let Some(out) = self.decoded.get_mut(..raw_len) else {
            return Err(io::Error::other("Decoded transfer block buffer unavailable").into());
        };
        let decompressor = match &mut self.decompressor {
            Some(decompressor) => decompressor,
            None => self.decompressor.insert(zstd::bulk::Decompressor::new()?),
        };
        let written = decompressor.decompress_to_buffer(wire, out)?;
        if written != raw_len {
            return Err(Error::BadRequest("Incorrect packed reuse batch length"));
        }
        self.decoded
            .get(..raw_len)
            .ok_or_else(|| io::Error::other("Decoded transfer block buffer unavailable").into())
    }

    /// Read and decode one length-prefixed transfer block into a caller-reused
    /// buffer, exposing exact decoded bytes in `out[..expected]`.
    pub async fn read_into(
        &mut self,
        io: &mut (impl AsyncRead + Unpin),
        expected: usize,
        out: &mut Vec<u8>,
    ) -> files::Result<u64> {
        let size = if packed(expected as u64) {
            io.read_u32().await? as usize
        } else {
            expected
        };
        if (size == 0 && expected != 0) || size > expected {
            return Err(Error::BadRequest("Invalid transfer block size"));
        }
        ensure_scratch_len_capped(out, expected, MAX_BYTES as usize);
        if size == expected {
            let Some(dst) = out.get_mut(..expected) else {
                return Err(io::Error::other("Decoded transfer block buffer unavailable").into());
            };
            io.read_exact(dst).await?;
            return Ok(size as u64);
        }
        let mut scratch = std::mem::take(self);
        scratch.read_wire(io, size, MAX_BYTES as usize).await?;
        let mut dst = std::mem::take(out);
        let (written, dst, scratch) = tokio::task::spawn_blocking(move || {
            let written = scratch.decompress_wire_into(size, expected, &mut dst)?;
            Ok::<_, io::Error>((written, dst, scratch))
        })
        .await
        .map_err(io::Error::other)??;
        *self = scratch;
        *out = dst;
        if written != expected {
            return Err(Error::BadRequest("Incorrect transfer block length"));
        }
        Ok(size as u64)
    }

    pub async fn read(
        &mut self,
        io: &mut (impl AsyncRead + Unpin),
        expected: usize,
    ) -> files::Result<(Bytes, u64)> {
        let mut out = Vec::new();
        let encoded = self.read_into(io, expected, &mut out).await?;
        out.truncate(expected);
        Ok((out.into(), encoded))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compress_into_reuses_scratch_and_returns_exact_length() {
        let mut compressor = zstd::bulk::Compressor::new(-1).unwrap();
        let mut scratch = Vec::new();
        let compressible = vec![b'a'; 256 * 1024];

        let first = compress_into(&mut compressor, &compressible, &mut scratch)
            .unwrap()
            .unwrap();
        assert!(first.len() < compressible.len());
        assert_eq!(first.capacity(), first.len());
        let scratch_cap = scratch.capacity();
        assert!(scratch_cap >= zstd::compress_bound(compressible.len()));

        let second = compress_into(&mut compressor, &compressible, &mut scratch)
            .unwrap()
            .unwrap();
        assert_eq!(second, first);
        assert_eq!(scratch.capacity(), scratch_cap);

        // Incompressible data returns None and leaves scratch reusable.
        let mut state: u64 = 0x1234_5678_9abc_def0;
        let noisy: Vec<u8> = (0..16 * 1024)
            .map(|_| {
                state = state
                    .wrapping_mul(6_364_136_223_846_793_005)
                    .wrapping_add(1);
                (state >> 33) as u8
            })
            .collect();
        assert!(
            compress_into(&mut compressor, &noisy, &mut scratch)
                .unwrap()
                .is_none()
        );
        assert_eq!(scratch.capacity(), scratch_cap);
    }

    #[test]
    fn reserve_bounded_caps_growth_at_protocol_limit() {
        let mut buf = Vec::new();
        let limit = 1024 * 1024;
        for _ in 0..160 {
            reserve_bounded(&mut buf, 6 * 1024, limit);
            buf.extend_from_slice(&[7u8; 6 * 1024]);
        }
        assert_eq!(buf.len(), 160 * 6 * 1024);
        assert!(buf.capacity() <= limit);
    }
}
