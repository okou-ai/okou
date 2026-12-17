//! Compressed archive sources carried inside the existing Storage file frame.

use super::{
    MAX_MANIFEST_BYTES, MAX_PATH_BYTES, MAX_PAYLOAD_BYTES, MAX_STAGED_ARCHIVES, PreparedInput,
    STAGED_ARCHIVE_DIR, VectoredBuilder, VectoredStorageInput, borrowed_groups_stats, bytes,
    encode_groups_into, encode_header, number, put_bytes,
};
use std::collections::{HashMap, HashSet};
use std::io;
use std::path::Path;

// The decoded-file payload requires a nonzero mount count.
const ARCHIVE_TAG: [u8; 4] = [0; 4];
// A decoded-file mount count cannot reach this tag.
const ORDERED_TAG: [u8; 4] = u32::MAX.to_be_bytes();
const MIXED_TAG: [u8; 4] = (u32::MAX - 2).to_be_bytes();

/// Guest status when a mixed request needs staged delivery before any target is changed.
pub const STAGING_REQUIRED_EXIT_CODE: i32 = 4;

/// Determine whether a binary Storage payload carries compressed archives.
pub fn is_archive_payload(payload: &[u8]) -> bool {
    payload.starts_with(&ARCHIVE_TAG)
}

/// Attach unique staging paths and their original gzip bytes to a manifest.
/// Returns `None` when the sources do not fit a single bounded request.
pub fn encode_input(manifest: &[u8], sources: &[(&str, &[u8])]) -> Option<Vec<u8>> {
    if manifest.len() > MAX_MANIFEST_BYTES {
        return None;
    }
    let size = encoded_payload_len(sources.iter().copied())?;
    let mut output = Vec::with_capacity(16 + manifest.len() + size);
    encode_header(&mut output, manifest, size);
    encode_archives(&mut output, sources);
    Some(output)
}

/// Attach unique staging paths and borrowed gzip bytes to a manifest without copying payloads.
/// Returns `None` when the sources do not fit a single bounded request.
pub fn encode_vectored_input<'a>(
    manifest: &[u8],
    sources: &[(&str, &'a [u8])],
) -> Option<VectoredStorageInput<'a>> {
    if manifest.len() > MAX_MANIFEST_BYTES {
        return None;
    }
    let size = encoded_payload_len(sources.iter().copied())?;
    let total = 16 + manifest.len() + size;
    let (borrowed_bytes, borrowed_slices) = borrowed_sources_stats(sources);
    let mut builder = VectoredBuilder::new(
        manifest.len(),
        size,
        total - borrowed_bytes,
        borrowed_slices,
    );
    builder.push_header(manifest, size);
    encode_archives_vectored(&mut builder, sources);
    Some(builder.finish())
}

/// Attach ready archives to the same manifest and decoded group list.
pub fn encode_mixed_input(sources: &[(&str, &[u8])], files: &PreparedInput<'_>) -> Option<Vec<u8>> {
    let archives_len = encoded_payload_len(sources.iter().copied())?;
    let size = 2 * size_of::<u32>() + archives_len + files.payload_len();
    if size > MAX_PAYLOAD_BYTES {
        return None;
    }
    let mut output = Vec::with_capacity(16 + files.manifest_len() + size);
    encode_header(&mut output, &files.manifest, size);
    output.extend_from_slice(&MIXED_TAG);
    output.extend_from_slice(&(archives_len as u32).to_be_bytes());
    encode_archives(&mut output, sources);
    encode_groups_into(&mut output, &files.groups);
    Some(output)
}

/// Attach ready archives and decoded groups without copying archive or file payloads.
pub fn encode_vectored_mixed_input<'a>(
    sources: &[(&str, &'a [u8])],
    files: &PreparedInput<'a>,
) -> Option<VectoredStorageInput<'a>> {
    let archives_len = encoded_payload_len(sources.iter().copied())?;
    let size = 2 * size_of::<u32>() + archives_len + files.payload_len();
    if size > MAX_PAYLOAD_BYTES {
        return None;
    }
    let total = 16 + files.manifest_len() + size;
    let (archive_bytes, archive_slices) = borrowed_sources_stats(sources);
    let (file_bytes, file_slices) = borrowed_groups_stats(&files.groups);
    let mut builder = VectoredBuilder::new(
        files.manifest_len(),
        size,
        total - archive_bytes - file_bytes,
        archive_slices + file_slices,
    );
    builder.push_header(&files.manifest, size);
    builder.push_inline(&MIXED_TAG);
    builder.push_u32(archives_len as u32);
    encode_archives_vectored(&mut builder, sources);
    builder.push_groups(&files.groups);
    Some(builder.finish())
}

/// Ordered ordinary and decoded inputs share one control request but do not share a manifest.
/// A mixed input instead carries these two payloads for a single manifest.
pub struct MixedInput<'a> {
    /// The compressed archive table.
    pub archives: &'a [u8],
    /// The decoded file groups.
    pub decoded_files: &'a [u8],
}

/// Split a mixed input without copying either part.
pub fn split_mixed_payload(payload: &[u8]) -> io::Result<Option<MixedInput<'_>>> {
    let Some(mut rest) = payload.strip_prefix(&MIXED_TAG) else {
        return Ok(None);
    };
    let archives = bytes(&mut rest, MAX_PAYLOAD_BYTES)?;
    if !is_archive_payload(archives) || rest.len() < size_of::<u32>() {
        return Err(io::Error::other("invalid mixed Storage payload"));
    }
    Ok(Some(MixedInput {
        archives,
        decoded_files: rest,
    }))
}

fn ordered_payload_sizes<'a>(
    manifest_len: usize,
    sources: impl ExactSizeIterator<Item = (&'a str, &'a [u8])>,
    decoded: &PreparedInput<'_>,
) -> Option<(usize, usize)> {
    if manifest_len > MAX_MANIFEST_BYTES {
        return None;
    }
    let archives_len = encoded_payload_len(sources)?;
    let payload_len = ORDERED_TAG.len()
        + 2 * size_of::<u32>()
        + archives_len
        + decoded.manifest_len()
        + decoded.payload_len();
    (payload_len <= MAX_PAYLOAD_BYTES).then_some((archives_len, payload_len))
}

/// Return the encoded ordered payload size when the archive batch and decoded
/// batch fit within the existing single-request byte budget.
pub fn encoded_ordered_payload_len<'a>(
    manifest_len: usize,
    sources: impl ExactSizeIterator<Item = (&'a str, &'a [u8])>,
    decoded: &PreparedInput<'_>,
) -> Option<usize> {
    ordered_payload_sizes(manifest_len, sources, decoded).map(|(_, payload_len)| payload_len)
}

/// Carry two ready batches within the existing single-request byte budget.
/// The outer manifest owns the first, inline archive batch. The second
/// manifest and decoded files retain their individual codec limits.
pub fn encode_ordered_input(
    manifest: &[u8],
    sources: &[(&str, &[u8])],
    decoded: &PreparedInput<'_>,
) -> Option<Vec<u8>> {
    let (archives_len, payload_len) =
        ordered_payload_sizes(manifest.len(), sources.iter().copied(), decoded)?;
    let mut output = Vec::with_capacity(16 + manifest.len() + payload_len);
    encode_header(&mut output, manifest, payload_len);
    output.extend_from_slice(&ORDERED_TAG);
    output.extend_from_slice(&(archives_len as u32).to_be_bytes());
    encode_archives(&mut output, sources);
    put_bytes(&mut output, &decoded.manifest);
    encode_groups_into(&mut output, &decoded.groups);
    Some(output)
}

/// Carry two ready batches within the existing single-request byte budget
/// without copying archive or decoded file payloads.
pub fn encode_vectored_ordered_input<'a>(
    manifest: &[u8],
    sources: &[(&str, &'a [u8])],
    decoded: &PreparedInput<'a>,
) -> Option<VectoredStorageInput<'a>> {
    let (archives_len, payload_len) =
        ordered_payload_sizes(manifest.len(), sources.iter().copied(), decoded)?;
    let total = 16 + manifest.len() + payload_len;
    let (archive_bytes, archive_slices) = borrowed_sources_stats(sources);
    let (file_bytes, file_slices) = borrowed_groups_stats(&decoded.groups);
    let mut builder = VectoredBuilder::new(
        manifest.len(),
        payload_len,
        total - archive_bytes - file_bytes,
        archive_slices + file_slices,
    );
    builder.push_header(manifest, payload_len);
    builder.push_inline(&ORDERED_TAG);
    builder.push_u32(archives_len as u32);
    encode_archives_vectored(&mut builder, sources);
    builder.push_inline_bytes(&decoded.manifest);
    builder.push_groups(&decoded.groups);
    Some(builder.finish())
}

/// The ordered payload's existing archive and decoded inputs after framing.
pub struct OrderedBatches<'a> {
    /// Inline archive table for the manifest in the outer input.
    pub archives: &'a [u8],
    /// The second batch's manifest.
    pub decoded_manifest: &'a [u8],
    /// The second batch's decoded-file payload.
    pub decoded_files: &'a [u8],
}

/// Split an already bounded payload without copying or applying either batch.
/// The caller still validates each batch with its original codec.
pub fn split_ordered_payload(payload: &[u8]) -> io::Result<Option<OrderedBatches<'_>>> {
    let Some(mut rest) = payload.strip_prefix(&ORDERED_TAG) else {
        return Ok(None);
    };
    let archives = bytes(&mut rest, MAX_PAYLOAD_BYTES)?;
    let decoded_manifest = bytes(&mut rest, MAX_MANIFEST_BYTES)?;
    if !is_archive_payload(archives)
        || rest.len() < size_of::<u32>()
        || is_archive_payload(rest)
        || rest.starts_with(&ORDERED_TAG)
        || rest.starts_with(&MIXED_TAG)
    {
        return Err(io::Error::other("invalid ordered Storage batches"));
    }
    Ok(Some(OrderedBatches {
        archives,
        decoded_manifest,
        decoded_files: rest,
    }))
}

fn encode_archives(output: &mut Vec<u8>, sources: &[(&str, &[u8])]) {
    output.extend_from_slice(&ARCHIVE_TAG);
    output.extend_from_slice(&(sources.len() as u32).to_be_bytes());
    for (path, content) in sources {
        put_bytes(output, path.as_bytes());
        put_bytes(output, content);
    }
}

fn encode_archives_vectored<'a>(builder: &mut VectoredBuilder<'a>, sources: &[(&str, &'a [u8])]) {
    builder.push_inline(&ARCHIVE_TAG);
    builder.push_u32(sources.len() as u32);
    for &(path, content) in sources {
        builder.push_inline_bytes(path.as_bytes());
        builder.push_borrowed_bytes(content);
    }
}

fn borrowed_sources_stats(sources: &[(&str, &[u8])]) -> (usize, usize) {
    let bytes = sources
        .iter()
        .map(|(_, content)| content.len())
        .sum::<usize>();
    (bytes, sources.len())
}

/// Check frame bounds and staging path uniqueness without copying any archive bytes.
pub fn encoded_payload_len<'a>(
    sources: impl ExactSizeIterator<Item = (&'a str, &'a [u8])>,
) -> Option<usize> {
    if !(1..=MAX_STAGED_ARCHIVES).contains(&sources.len()) {
        return None;
    }
    let mut paths = HashSet::with_capacity(sources.len());
    let mut size = ARCHIVE_TAG.len() + size_of::<u32>();
    for (path, content) in sources {
        if !is_staging_path(path) || content.is_empty() || !paths.insert(path) {
            return None;
        }
        size = size.checked_add(2 * size_of::<u32>() + path.len())?;
        size = size.checked_add(content.len())?;
        if size > MAX_PAYLOAD_BYTES {
            return None;
        }
    }
    Some(size)
}

/// Decode the bounded source table with content borrowed from the input.
pub fn decode(payload: &[u8]) -> io::Result<HashMap<&str, &[u8]>> {
    let invalid = || {
        io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid inline Storage archives",
        )
    };
    let mut input = payload.strip_prefix(&ARCHIVE_TAG).ok_or_else(invalid)?;
    let count = u32::from_be_bytes(number(&mut input)?) as usize;
    if count == 0 || count > MAX_STAGED_ARCHIVES || payload.len() > MAX_PAYLOAD_BYTES {
        return Err(invalid());
    }
    let mut sources = HashMap::with_capacity(count);
    for _ in 0..count {
        let path =
            std::str::from_utf8(bytes(&mut input, MAX_PATH_BYTES)?).map_err(|_| invalid())?;
        let content = bytes(&mut input, MAX_PAYLOAD_BYTES)?;
        if !is_staging_path(path) || content.is_empty() || sources.insert(path, content).is_some() {
            return Err(invalid());
        }
    }
    if !input.is_empty() {
        return Err(invalid());
    }
    Ok(sources)
}

fn is_staging_path(path: &str) -> bool {
    path.len() <= MAX_PATH_BYTES
        && !path.as_bytes().contains(&0)
        && path.ends_with(".tar.gz")
        && Path::new(path).parent() == Some(Path::new(STAGED_ARCHIVE_DIR))
}
