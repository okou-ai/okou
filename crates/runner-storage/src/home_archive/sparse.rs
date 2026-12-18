//! POSIX PAX 1.0 sparse file encoding, decoding, and sparse-preserving staging I/O.
//!
//! Format per GNU tar PAX 1.0 specification:
//! - PAX keys: `GNU.sparse.major=1`, `GNU.sparse.minor=0`, `GNU.sparse.realsize=<u64>`,
//!   `GNU.sparse.name=<tar_path>`.
//! - Entry payload begins with a 512-byte-padded ASCII map:
//!   `<count>\n<offset_0>\n<len_0>\n...`
//!   followed immediately by the concatenated non-hole data bytes of each segment.

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom, Write};

use sha2::{Digest, Sha256};

use super::HomeArchiveError;
use super::format::MAX_SPARSE_SEGMENTS;

const TAR_BLOCK_BYTES: usize = 512;
const MAX_SPARSE_MAP_BYTES: usize = 4 * 1024 * 1024;
const COPY_BUF_BYTES: usize = 64 * 1024;

/// One initialized non-hole byte range inside a sparse regular file.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct SparseSegment {
    pub(crate) offset: u64,
    pub(crate) len: u64,
}

/// Validated POSIX PAX 1.0 sparse metadata parsed from tar PAX extensions.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct PaxSparseHeader {
    pub(crate) real_size: u64,
    pub(crate) name: Vec<u8>,
    pub(crate) payload_size: Option<u64>,
}

/// Encode a validated sparse map into a 512-byte-aligned PAX 1.0 sparse header block sequence.
pub(crate) fn encode_pax_sparse_map(
    real_size: u64,
    segments: &[SparseSegment],
) -> Result<(Vec<u8>, u64), HomeArchiveError> {
    if segments.len() > MAX_SPARSE_SEGMENTS {
        return Err(HomeArchiveError::CorruptArchive(
            "sparse file exceeds maximum segment count".into(),
        ));
    }
    let mut prev_end = 0u64;
    let mut total_data = 0u64;
    let mut encoded = format!("{}\n", segments.len()).into_bytes();
    for seg in segments {
        if seg.len == 0 {
            return Err(HomeArchiveError::CorruptArchive(
                "sparse segment length must be positive".into(),
            ));
        }
        let end = seg
            .offset
            .checked_add(seg.len)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("sparse segment overflow".into()))?;
        if seg.offset < prev_end || end > real_size {
            return Err(HomeArchiveError::CorruptArchive(
                "sparse segments overlap or exceed logical size".into(),
            ));
        }
        prev_end = end;
        total_data = total_data.checked_add(seg.len).ok_or_else(|| {
            HomeArchiveError::CorruptArchive("sparse data length overflow".into())
        })?;
        encoded.extend_from_slice(format!("{}\n{}\n", seg.offset, seg.len).as_bytes());
    }
    let remainder = encoded.len() % TAR_BLOCK_BYTES;
    if remainder != 0 {
        encoded.resize(encoded.len() + (TAR_BLOCK_BYTES - remainder), 0);
    }
    Ok((encoded, total_data))
}

/// Parse the 512-byte-padded PAX 1.0 sparse map from the start of a tar entry payload.
///
/// Returns `(segments, map_padded_bytes, total_segment_data_bytes)` and validates strict
/// ordering, non-overlap, bounds against `real_size`, and exact match against `entry_payload_size`.
pub(crate) fn read_pax_sparse_map<R: Read>(
    reader: &mut R,
    real_size: u64,
    entry_payload_size: u64,
) -> Result<(Vec<SparseSegment>, u64, u64), HomeArchiveError> {
    let mut map_bytes = Vec::new();
    let mut block = [0u8; TAR_BLOCK_BYTES];

    let mut read_block =
        |reader: &mut R, map_bytes: &mut Vec<u8>| -> Result<(), HomeArchiveError> {
            if map_bytes.len().saturating_add(TAR_BLOCK_BYTES) > MAX_SPARSE_MAP_BYTES {
                return Err(HomeArchiveError::CorruptArchive(
                    "PAX sparse map exceeds maximum byte limit".into(),
                ));
            }
            reader.read_exact(&mut block).map_err(|_| {
                HomeArchiveError::CorruptArchive("truncated PAX sparse map header".into())
            })?;
            map_bytes.extend_from_slice(&block);
            Ok(())
        };

    read_block(reader, &mut map_bytes)?;

    let mut cursor = 0usize;
    let count_line = read_ascii_line(reader, &mut map_bytes, &mut cursor, &mut read_block)?;
    let count: usize = parse_decimal_u64(&count_line)
        .and_then(|value| usize::try_from(value).ok())
        .ok_or_else(|| {
            HomeArchiveError::CorruptArchive("invalid PAX sparse segment count".into())
        })?;
    if count > MAX_SPARSE_SEGMENTS {
        return Err(HomeArchiveError::CorruptArchive(
            "PAX sparse segment count exceeds limit".into(),
        ));
    }

    let mut segments = Vec::with_capacity(count.min(1024));
    let mut prev_end = 0u64;
    let mut total_data = 0u64;

    for _ in 0..count {
        let offset_line = read_ascii_line(reader, &mut map_bytes, &mut cursor, &mut read_block)?;
        let len_line = read_ascii_line(reader, &mut map_bytes, &mut cursor, &mut read_block)?;
        let offset = parse_decimal_u64(&offset_line)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("invalid PAX sparse offset".into()))?;
        let len = parse_decimal_u64(&len_line)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("invalid PAX sparse length".into()))?;
        if len == 0 {
            return Err(HomeArchiveError::CorruptArchive(
                "PAX sparse segment length must be positive".into(),
            ));
        }
        let end = offset
            .checked_add(len)
            .ok_or_else(|| HomeArchiveError::CorruptArchive("PAX sparse range overflow".into()))?;
        if offset < prev_end || end > real_size {
            return Err(HomeArchiveError::CorruptArchive(
                "PAX sparse segment out of order or out of bounds".into(),
            ));
        }
        prev_end = end;
        total_data = total_data.checked_add(len).ok_or_else(|| {
            HomeArchiveError::CorruptArchive("PAX sparse payload overflow".into())
        })?;
        segments.push(SparseSegment { offset, len });
    }

    // Remaining padding bytes in the final 512-byte map block must be NUL.
    let trailing_pad = map_bytes.get(cursor..).unwrap_or_default();
    if trailing_pad.iter().any(|&byte| byte != 0) {
        return Err(HomeArchiveError::CorruptArchive(
            "non-zero padding in PAX sparse map block".into(),
        ));
    }

    let map_padded_bytes = map_bytes.len() as u64;
    if map_padded_bytes
        .checked_add(total_data)
        .is_none_or(|expected| expected != entry_payload_size)
    {
        return Err(HomeArchiveError::CorruptArchive(
            "PAX sparse entry payload size does not match sparse map".into(),
        ));
    }

    Ok((segments, map_padded_bytes, total_data))
}

fn read_ascii_line<R, F>(
    reader: &mut R,
    buf: &mut Vec<u8>,
    cursor: &mut usize,
    mut read_block: F,
) -> Result<Vec<u8>, HomeArchiveError>
where
    R: Read,
    F: FnMut(&mut R, &mut Vec<u8>) -> Result<(), HomeArchiveError>,
{
    loop {
        if let Some(slice) = buf.get(*cursor..)
            && let Some(pos) = slice.iter().position(|&b| b == b'\n')
        {
            let line = slice.get(..pos).unwrap_or_default().to_vec();
            *cursor += pos + 1;
            return Ok(line);
        }
        read_block(reader, buf)?;
    }
}

pub(crate) fn parse_decimal_u64(bytes: &[u8]) -> Option<u64> {
    if bytes.is_empty() || bytes.len() > 20 || !bytes.iter().all(u8::is_ascii_digit) {
        return None;
    }
    if bytes.len() > 1 && bytes.first() == Some(&b'0') {
        return None;
    }
    std::str::from_utf8(bytes).ok()?.parse::<u64>().ok()
}

/// Begin the canonical digest for a sparse regular file (independent of zero holes).
pub(crate) fn begin_sparse_content_hasher(real_size: u64, segments: &[SparseSegment]) -> Sha256 {
    let mut hasher = Sha256::new();
    hasher.update(b"okou-sparse-v1\0");
    hasher.update(real_size.to_le_bytes());
    hasher.update((segments.len() as u64).to_le_bytes());
    for seg in segments {
        hasher.update(seg.offset.to_le_bytes());
        hasher.update(seg.len.to_le_bytes());
    }
    hasher
}

/// Stream sparse segments from `reader` into `target` preserving holes via `seek` + `set_len`,
/// returning the canonical sparse content SHA-256 digest.
pub(crate) fn unpack_sparse_segments<R: Read>(
    reader: &mut R,
    target: &mut File,
    real_size: u64,
    segments: &[SparseSegment],
) -> Result<[u8; 32], HomeArchiveError> {
    let mut hasher = begin_sparse_content_hasher(real_size, segments);
    let mut buf = vec![0u8; COPY_BUF_BYTES];

    for seg in segments {
        target
            .seek(SeekFrom::Start(seg.offset))
            .map_err(|error| HomeArchiveError::Io(format!("seek sparse target: {error}")))?;
        let mut remaining = seg.len;
        while remaining > 0 {
            let to_read = usize::try_from(remaining)
                .unwrap_or(buf.len())
                .min(buf.len());
            let slice = buf
                .get_mut(..to_read)
                .ok_or_else(|| HomeArchiveError::Internal("sparse buffer slice".into()))?;
            let read = reader.read(slice).map_err(|error| {
                HomeArchiveError::CorruptArchive(format!("truncated sparse segment: {error}"))
            })?;
            if read == 0 {
                return Err(HomeArchiveError::CorruptArchive(
                    "unexpected EOF inside sparse segment".into(),
                ));
            }
            let chunk = slice
                .get(..read)
                .ok_or_else(|| HomeArchiveError::Internal("sparse read slice".into()))?;
            hasher.update(chunk);
            target
                .write_all(chunk)
                .map_err(|error| HomeArchiveError::Io(format!("write sparse target: {error}")))?;
            remaining -= read as u64;
        }
    }

    target
        .set_len(real_size)
        .map_err(|error| HomeArchiveError::Io(format!("set sparse logical length: {error}")))?;

    Ok(hasher.finalize().into())
}

/// Discover non-hole data ranges in a real host file using Linux `SEEK_DATA`/`SEEK_HOLE`.
///
/// Returns `Ok(None)` when the file has no holes (should be archived as a plain regular file),
/// or `Ok(Some(segments))` when the file is sparse (including all-hole files with `segments = []`).
pub(crate) fn detect_file_sparse_segments(
    file: &File,
    logical_size: u64,
) -> io::Result<Option<Vec<SparseSegment>>> {
    if logical_size == 0 {
        return Ok(None);
    }

    let mut segments = Vec::new();
    let mut offset = 0u64;

    while offset < logical_size {
        let data_start = match rustix::fs::seek(file, rustix::fs::SeekFrom::Data(offset)) {
            Ok(pos) => pos,
            Err(rustix::io::Errno::NXIO) => {
                // Rest of the file is a trailing hole (or entire file is a hole).
                break;
            }
            Err(
                rustix::io::Errno::INVAL | rustix::io::Errno::OPNOTSUPP | rustix::io::Errno::NOSYS,
            ) => {
                let _ = rustix::fs::seek(file, rustix::fs::SeekFrom::Start(0));
                return Ok(None);
            }
            Err(err) => return Err(err.into()),
        };
        if data_start >= logical_size {
            break;
        }
        let hole_start = rustix::fs::seek(file, rustix::fs::SeekFrom::Hole(data_start))
            .map_err(io::Error::from)?;
        let seg_end = hole_start.min(logical_size);
        if seg_end > data_start {
            segments.push(SparseSegment {
                offset: data_start,
                len: seg_end - data_start,
            });
        }
        offset = seg_end;
    }

    // Restore fd offset to 0 for any subsequent reads.
    let _ = rustix::fs::seek(file, rustix::fs::SeekFrom::Start(0));

    let total_data: u64 = segments.iter().map(|seg| seg.len).sum();
    if total_data == logical_size
        && segments.len() == 1
        && segments.first().is_some_and(|s| s.offset == 0)
    {
        return Ok(None);
    }
    Ok(Some(segments))
}

/// Compute the canonical sparse SHA-256 digest and stored byte count for `file` over `segments`.
pub(crate) fn compute_sparse_file_digest(
    file: &File,
    real_size: u64,
    segments: &[SparseSegment],
) -> Result<(u64, [u8; 32]), HomeArchiveError> {
    use std::os::unix::fs::FileExt;
    let mut hasher = begin_sparse_content_hasher(real_size, segments);
    let mut buf = vec![0u8; COPY_BUF_BYTES];
    let mut total_bytes = 0u64;

    for seg in segments {
        let mut within = 0u64;
        while within < seg.len {
            let remaining = seg.len - within;
            let to_read = usize::try_from(remaining)
                .unwrap_or(buf.len())
                .min(buf.len());
            let slice = buf
                .get_mut(..to_read)
                .ok_or_else(|| HomeArchiveError::Internal("sparse digest slice".into()))?;
            let read = file
                .read_at(slice, seg.offset + within)
                .map_err(|error| HomeArchiveError::Io(format!("read sparse extent: {error}")))?;
            if read == 0 {
                return Err(HomeArchiveError::Io(
                    "unexpected EOF hashing sparse ext4 image".into(),
                ));
            }
            let chunk = slice
                .get(..read)
                .ok_or_else(|| HomeArchiveError::Internal("sparse digest read slice".into()))?;
            hasher.update(chunk);
            within += read as u64;
            total_bytes = total_bytes.checked_add(read as u64).ok_or_else(|| {
                HomeArchiveError::LimitExceeded("sparse image stored bytes overflow".into())
            })?;
        }
    }

    Ok((total_bytes, hasher.finalize().into()))
}
