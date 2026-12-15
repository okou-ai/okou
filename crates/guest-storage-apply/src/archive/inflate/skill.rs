//! One-shot inflation for inline Skill archives. Keep the existing tar reader
//! and writer, including all path, link, metadata and partial-write semantics.

use super::{MIN_COMPRESSED_BYTES, inline_expanded_bytes};
use crate::archive::{extract_tar, extract_tar_gz};
use crate::error::DownloadError;
use crate::source::{ArchiveSource, HttpBodyReadFailure};
use sirocco::{Format, inflate::Decoder};
use std::path::Path;
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};

const MAX_BYTES: usize = 4 * 1024 * 1024;
const OUTPUT_BUDGET: usize = 8 * 1024 * 1024;

pub(crate) fn extract(
    bytes: &[u8],
    target: &Path,
    concurrency: usize,
) -> Result<(), DownloadError> {
    static IN_USE: AtomicUsize = AtomicUsize::new(0);

    try_extract(bytes, target, concurrency, &IN_USE).unwrap_or_else(|| {
        // Streaming a corrupt member can write earlier entries before reporting
        // an error. Only fall back while the target is still untouched.
        extract_tar_gz(ArchiveSource::inline(bytes), target, concurrency)
    })
}

struct Reservation<'a> {
    used: &'a AtomicUsize,
    size: usize,
}

impl Drop for Reservation<'_> {
    fn drop(&mut self) {
        self.used.fetch_sub(self.size, Relaxed);
    }
}

pub(super) fn try_extract(
    bytes: &[u8],
    target: &Path,
    concurrency: usize,
    used: &AtomicUsize,
) -> Option<Result<(), DownloadError>> {
    // Leave optional gzip headers to the existing streaming parser.
    if !(MIN_COMPRESSED_BYTES as usize..=MAX_BYTES).contains(&bytes.len())
        || !bytes.starts_with(&[0x1f, 0x8b, 8, 0])
    {
        return None;
    }
    // ISIZE is only a hint. Require a complete, checksum-verified member.
    let size = inline_expanded_bytes(bytes)? as usize;
    if !(1..=MAX_BYTES).contains(&size) {
        return None;
    }
    // No data passes between workers. Contention for space never queues a task.
    used.try_update(Relaxed, Relaxed, |n| {
        (n + size <= OUTPUT_BUDGET).then_some(n + size)
    })
    .ok()?;
    let _reservation = Reservation { used, size };
    let mut decoded = Vec::new();
    decoded.try_reserve_exact(size).ok()?;
    decoded.resize(size, 0);
    let member = Decoder::new(Format::Gzip)
        .decompress(bytes, &mut decoded, true)
        .ok()?;
    if !member.done || member.output.len() != size {
        return None;
    }
    Some(extract_tar(
        member.output,
        HttpBodyReadFailure::disabled(),
        target,
        concurrency,
        u64::MAX,
        |_, _, _, _| Ok(()),
    ))
}
