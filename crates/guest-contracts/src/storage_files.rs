//! Bounded decoded storage files carried by the dedicated storage operation.
//!
//! This is an internal Runner/Guest contract, not an API manifest or persisted format.

use std::collections::HashSet;
use std::io::{self, Read};
use std::iter::FusedIterator;
use std::ops::Range;
use std::path::Path;

/// Maximum encoded files payload, including metadata.
pub const MAX_PAYLOAD_BYTES: usize = 15 * 1024 * 1024;
/// Maximum files in one admitted storage.
pub const MAX_FILES: usize = 4096;
/// Maximum bytes in one file.
pub const MAX_FILE_BYTES: usize = 256 * 1024;
/// Maximum relative path length in bytes.
pub const MAX_PATH_BYTES: usize = 4096;
/// Maximum combined relative-path bytes in one admitted storage.
pub const MAX_TOTAL_PATH_BYTES: usize = 512 * 1024;
/// Maximum decoded content bytes in one storage.
pub const MAX_STORAGE_BYTES: usize = 8 * 1024 * 1024;
/// Maximum mount groups in one operation.
pub const MAX_MOUNTS: usize = 1024;
/// Retain the original 32-files-per-mount whole-input allocation envelope.
pub const MAX_TOTAL_FILES: usize = 32 * MAX_MOUNTS;
/// Prefix identifying binary input to the fixed storage helper.
pub const INPUT_MAGIC: &[u8; 8] = b"VM0FILE1";
/// Directory used by the Runner for staged compressed archives.
pub const STAGED_ARCHIVE_DIR: &str = "/tmp/vm0-storage-cache";
/// Maximum number of archives transferred in one staging or apply request.
pub const MAX_STAGED_ARCHIVES: usize = 64;
/// Archive source marker on the first mount of a packed decoded batch.
pub const PACKED_BATCH_START_URL: &str = "decoded://batch";
/// Archive source marker on the remaining mounts of a packed decoded batch.
pub const PACKED_BATCH_FILE_URL: &str = "decoded://";
/// Manifest limit within binary input; generic exec stdin is unchanged.
pub const MAX_MANIFEST_BYTES: usize = 64 * 1024;
/// Maximum complete binary helper input.
pub const MAX_INPUT_BYTES: usize = 16 + MAX_MANIFEST_BYTES + MAX_PAYLOAD_BYTES;
/// Fixed Guest helper argument for binary Storage input read from stdin.
pub const STDIN_ARGUMENT: &str = "--storage-files-stdin";
/// Fixed Guest helper argument for binary Storage input mapped from sealed stdin.
#[cfg(target_os = "linux")]
pub const SEALED_STDIN_ARGUMENT: &str = "--storage-files-sealed-stdin";

mod bindings;
pub use bindings::{conflicting_mounts, validate_bindings};
pub mod inline_archives;

/// Build binary helper input containing a canonical manifest and decoded groups.
pub fn encode_input(manifest: &[u8], groups: &[(&str, &[StorageFile])]) -> io::Result<Vec<u8>> {
    let payload_len = input_payload_len(manifest, groups)?;
    Ok(encode_validated_input(manifest, groups, payload_len))
}

/// Build validated binary helper input whose file payloads stay borrowed in place.
pub fn encode_vectored_input<'a>(
    manifest: &[u8],
    groups: &[(&str, &'a [StorageFile])],
) -> io::Result<VectoredStorageInput<'a>> {
    let payload_len = input_payload_len(manifest, groups)?;
    Ok(encode_validated_vectored_input(
        manifest,
        groups,
        payload_len,
    ))
}

#[derive(Debug, Clone)]
enum StorageSegment<'a> {
    Inline(Range<usize>),
    Borrowed(&'a [u8]),
}

/// Validated binary storage input whose payload slices remain borrowed in place.
///
/// Framing headers, manifests, paths, and metadata live in one compact buffer,
/// while archive and decoded file contents stay borrowed from the caller so
/// transport writers can send the complete frame via vectored I/O without
/// materializing a contiguous multi-megabyte buffer.
#[derive(Debug, Clone)]
pub struct VectoredStorageInput<'a> {
    inline_bytes: Vec<u8>,
    segments: Vec<StorageSegment<'a>>,
    manifest_len: usize,
    payload_len: usize,
}

impl VectoredStorageInput<'_> {
    /// Exact outer manifest byte length.
    pub fn manifest_len(&self) -> usize {
        self.manifest_len
    }

    /// Exact binary payload byte length, excluding the 16-byte envelope and outer manifest.
    pub fn payload_len(&self) -> usize {
        self.payload_len
    }

    /// Exact total wire byte length of the complete binary storage helper input.
    pub fn total_len(&self) -> usize {
        16 + self.manifest_len + self.payload_len
    }

    /// Iterate over non-empty wire-ordered slices without copying borrowed payloads.
    pub fn slices(&self) -> VectoredStorageSlices<'_> {
        VectoredStorageSlices {
            inline_bytes: &self.inline_bytes,
            segments: self.segments.iter(),
        }
    }

    /// Materialize the complete binary input into one contiguous buffer (mock/test only).
    pub fn to_vec(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.total_len());
        for slice in self.slices() {
            out.extend_from_slice(slice);
        }
        debug_assert_eq!(out.len(), self.total_len());
        out
    }
}

/// Iterator over the wire-ordered slices of a [`VectoredStorageInput`].
pub struct VectoredStorageSlices<'a> {
    inline_bytes: &'a [u8],
    segments: std::slice::Iter<'a, StorageSegment<'a>>,
}

impl<'a> Iterator for VectoredStorageSlices<'a> {
    type Item = &'a [u8];

    fn next(&mut self) -> Option<Self::Item> {
        self.segments.next().map(|segment| match segment {
            StorageSegment::Inline(range) => {
                self.inline_bytes.get(range.clone()).unwrap_or_default()
            }
            StorageSegment::Borrowed(bytes) => *bytes,
        })
    }

    fn size_hint(&self) -> (usize, Option<usize>) {
        self.segments.size_hint()
    }
}

impl ExactSizeIterator for VectoredStorageSlices<'_> {
    fn len(&self) -> usize {
        self.segments.len()
    }
}

impl FusedIterator for VectoredStorageSlices<'_> {}

struct VectoredBuilder<'a> {
    inline_bytes: Vec<u8>,
    segments: Vec<StorageSegment<'a>>,
    inline_start: usize,
    manifest_len: usize,
    payload_len: usize,
}

impl<'a> VectoredBuilder<'a> {
    fn new(
        manifest_len: usize,
        payload_len: usize,
        inline_capacity: usize,
        borrowed_slices: usize,
    ) -> Self {
        Self {
            inline_bytes: Vec::with_capacity(inline_capacity),
            segments: Vec::with_capacity(1 + 2 * borrowed_slices),
            inline_start: 0,
            manifest_len,
            payload_len,
        }
    }

    fn push_inline(&mut self, bytes: &[u8]) {
        self.inline_bytes.extend_from_slice(bytes);
    }

    fn push_u32(&mut self, value: u32) {
        self.push_inline(&value.to_be_bytes());
    }

    fn push_u64(&mut self, value: u64) {
        self.push_inline(&value.to_be_bytes());
    }

    fn push_inline_bytes(&mut self, bytes: &[u8]) {
        self.push_u32(bytes.len() as u32);
        self.push_inline(bytes);
    }

    fn push_header(&mut self, manifest: &[u8], payload_len: usize) {
        self.push_inline(INPUT_MAGIC);
        self.push_inline_bytes(manifest);
        self.push_u32(payload_len as u32);
    }

    fn push_borrowed_bytes(&mut self, bytes: &'a [u8]) {
        self.push_u32(bytes.len() as u32);
        if bytes.is_empty() {
            return;
        }
        self.flush_inline();
        self.segments.push(StorageSegment::Borrowed(bytes));
    }

    fn push_groups(&mut self, groups: &[(&str, &'a [StorageFile])]) {
        self.push_u32(groups.len() as u32);
        for (mount, files) in groups {
            self.push_inline_bytes(mount.as_bytes());
            self.push_u32(files.len() as u32);
            for file in *files {
                self.push_inline_bytes(file.path.as_bytes());
                self.push_u32(file.mode);
                self.push_u64(file.mtime);
                self.push_borrowed_bytes(&file.content);
            }
        }
    }

    fn flush_inline(&mut self) {
        let end = self.inline_bytes.len();
        if end > self.inline_start {
            self.segments
                .push(StorageSegment::Inline(self.inline_start..end));
            self.inline_start = end;
        }
    }

    fn finish(mut self) -> VectoredStorageInput<'a> {
        self.flush_inline();
        let input = VectoredStorageInput {
            inline_bytes: self.inline_bytes,
            segments: self.segments,
            manifest_len: self.manifest_len,
            payload_len: self.payload_len,
        };
        debug_assert_eq!(
            input.slices().map(<[u8]>::len).sum::<usize>(),
            input.total_len()
        );
        input
    }
}

fn borrowed_groups_stats(groups: &[(&str, &[StorageFile])]) -> (usize, usize) {
    let mut bytes = 0usize;
    let mut slices = 0usize;
    for (_, files) in groups {
        for file in *files {
            if !file.content.is_empty() {
                bytes += file.content.len();
                slices += 1;
            }
        }
    }
    (bytes, slices)
}

/// Validated immutable input whose final byte copy may be deferred until use.
///
/// Construction checks all codec bounds without copying file contents. The
/// caller remains responsible for manifest semantics and mount bindings.
#[derive(Debug)]
pub struct PreparedInput<'a> {
    manifest: Box<[u8]>,
    groups: Vec<(&'a str, &'a [StorageFile])>,
    payload_len: usize,
}

impl<'a> PreparedInput<'a> {
    /// Validate owned manifest/descriptors while borrowing immutable file data.
    pub fn new(manifest: Vec<u8>, groups: Vec<(&'a str, &'a [StorageFile])>) -> io::Result<Self> {
        let payload_len = input_payload_len(&manifest, &groups)?;
        Ok(Self {
            // Do not retain serializer growth capacity for every future batch.
            manifest: manifest.into_boxed_slice(),
            groups,
            payload_len,
        })
    }

    /// Exact canonical manifest byte length.
    pub fn manifest_len(&self) -> usize {
        self.manifest.len()
    }

    /// Exact binary payload byte length, including its framing and metadata.
    pub fn payload_len(&self) -> usize {
        self.payload_len
    }

    /// Emit the already validated input without another fallible codec stage.
    pub fn into_bytes(self) -> Vec<u8> {
        encode_validated_input(&self.manifest, &self.groups, self.payload_len)
    }

    /// Emit the already validated input as vectored slices without copying file contents.
    pub fn into_vectored(self) -> VectoredStorageInput<'a> {
        encode_validated_vectored_input(&self.manifest, &self.groups, self.payload_len)
    }
}

fn input_payload_len(manifest: &[u8], groups: &[(&str, &[StorageFile])]) -> io::Result<usize> {
    if manifest.len() > MAX_MANIFEST_BYTES {
        return Err(invalid());
    }
    encoded_payload_len(groups)
}

fn encode_validated_input(
    manifest: &[u8],
    groups: &[(&str, &[StorageFile])],
    payload_len: usize,
) -> Vec<u8> {
    let mut out = Vec::with_capacity(16 + manifest.len() + payload_len);
    encode_header(&mut out, manifest, payload_len);
    encode_groups_into(&mut out, groups);
    out
}

fn encode_validated_vectored_input<'a>(
    manifest: &[u8],
    groups: &[(&str, &'a [StorageFile])],
    payload_len: usize,
) -> VectoredStorageInput<'a> {
    let total = 16 + manifest.len() + payload_len;
    let (borrowed_bytes, borrowed_slices) = borrowed_groups_stats(groups);
    let mut builder = VectoredBuilder::new(
        manifest.len(),
        payload_len,
        total - borrowed_bytes,
        borrowed_slices,
    );
    builder.push_header(manifest, payload_len);
    builder.push_groups(groups);
    builder.finish()
}

fn encode_header(out: &mut Vec<u8>, manifest: &[u8], payload_len: usize) {
    out.extend_from_slice(INPUT_MAGIC);
    put_bytes(out, manifest);
    out.extend_from_slice(&(payload_len as u32).to_be_bytes());
}

/// Split bounded binary input without copying its content.
pub fn split_input(mut input: &[u8]) -> io::Result<(&[u8], &[u8])> {
    if number::<8>(&mut input)? != *INPUT_MAGIC || input.len() > MAX_INPUT_BYTES - 8 {
        return Err(invalid());
    }
    let manifest = bytes(&mut input, MAX_MANIFEST_BYTES)?;
    let files = bytes(&mut input, MAX_PAYLOAD_BYTES)?;
    if !input.is_empty() || files.is_empty() {
        return Err(invalid());
    }
    Ok((manifest, files))
}

/// One regular file with the metadata supported by the direct path.
#[derive(Debug, PartialEq, Eq)]
pub struct StorageFile<Content = Vec<u8>> {
    /// Normalized relative path below the selected storage target.
    pub path: String,
    /// Unix permission bits; special mode bits are not admitted.
    pub mode: u32,
    /// Modification time in whole Unix seconds.
    pub mtime: u64,
    /// Final file content: owned by the Host cache or borrowed from Guest input.
    pub content: Content,
}

/// Decoded files belonging to exactly one manifest mount.
#[derive(Debug, PartialEq, Eq)]
pub struct StorageFiles<Content = Vec<u8>> {
    /// Exact logical mount path in the manifest.
    pub mount_path: String,
    /// Ordered files; unique and non-overlapping within this storage.
    pub files: Vec<StorageFile<Content>>,
}

fn invalid() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "invalid decoded storage files")
}

mod validation;
pub use validation::validate_files;

/// Encode a complete bounded set of mount groups.
pub fn encode(groups: &[(&str, &[StorageFile])]) -> io::Result<Vec<u8>> {
    let size = encoded_payload_len(groups)?;
    let mut out = Vec::with_capacity(size);
    encode_groups_into(&mut out, groups);
    Ok(out)
}

fn encode_groups_into(out: &mut Vec<u8>, groups: &[(&str, &[StorageFile])]) {
    out.extend_from_slice(&(groups.len() as u32).to_be_bytes());
    for (mount, files) in groups {
        put_bytes(out, mount.as_bytes());
        out.extend_from_slice(&(files.len() as u32).to_be_bytes());
        for file in *files {
            put_bytes(out, file.path.as_bytes());
            out.extend_from_slice(&file.mode.to_be_bytes());
            out.extend_from_slice(&file.mtime.to_be_bytes());
            put_bytes(out, &file.content);
        }
    }
}

/// Validate the complete group set and return its encoded length without copying file content.
pub fn encoded_payload_len(groups: &[(&str, &[StorageFile])]) -> io::Result<usize> {
    if groups.is_empty() || groups.len() > MAX_MOUNTS {
        return Err(invalid());
    }
    let mut size = 4usize;
    let mut file_count = 0usize;
    let mut mounts = HashSet::new();
    for (mount, files) in groups {
        validate_mount(mount)?;
        validate_files(files)?;
        file_count = file_count.checked_add(files.len()).ok_or_else(invalid)?;
        if file_count > MAX_TOTAL_FILES {
            return Err(invalid());
        }
        if !mounts.insert(*mount) {
            return Err(invalid());
        }
        size += 4 + mount.len() + 4;
        for file in *files {
            size += 4 + file.path.len() + 4 + 8 + 4 + file.content.len();
        }
        if size > MAX_PAYLOAD_BYTES {
            return Err(invalid());
        }
    }
    Ok(size)
}

fn put_bytes(out: &mut Vec<u8>, bytes: &[u8]) {
    out.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    out.extend_from_slice(bytes);
}

fn number<const N: usize>(input: &mut &[u8]) -> io::Result<[u8; N]> {
    let mut bytes = [0; N];
    input.read_exact(&mut bytes)?;
    Ok(bytes)
}

fn bytes<'a>(input: &mut &'a [u8], limit: usize) -> io::Result<&'a [u8]> {
    let len = u32::from_be_bytes(number(input)?) as usize;
    if len > limit || len > input.len() {
        return Err(invalid());
    }
    let (value, rest) = input.split_at(len);
    *input = rest;
    Ok(value)
}

fn string(input: &mut &[u8]) -> io::Result<String> {
    String::from_utf8(bytes(input, MAX_PATH_BYTES)?.to_vec()).map_err(|_| invalid())
}

fn validate_mount(mount: &str) -> io::Result<()> {
    if mount.len() > MAX_PATH_BYTES
        || mount.as_bytes().contains(&0)
        || !Path::new(mount).is_absolute()
    {
        return Err(invalid());
    }
    Ok(())
}

/// Scan the unique mount paths carried by a decoded-files payload without copying file data.
///
/// Validates group and file count/size bounds, UTF-8 absolute mount paths, mount uniqueness,
/// and exact payload consumption while skipping file paths, metadata, and contents.
/// Full semantic file validation remains the responsibility of [`decode`].
pub fn decoded_mount_paths(mut input: &[u8]) -> io::Result<Vec<&str>> {
    if input.len() > MAX_PAYLOAD_BYTES {
        return Err(invalid());
    }
    let count = u32::from_be_bytes(number(&mut input)?) as usize;
    if count == 0 || count > MAX_MOUNTS {
        return Err(invalid());
    }
    let mut mounts = Vec::with_capacity(count);
    let mut seen = HashSet::with_capacity(count);
    let mut total_files = 0usize;
    for _ in 0..count {
        let mount_path =
            std::str::from_utf8(bytes(&mut input, MAX_PATH_BYTES)?).map_err(|_| invalid())?;
        validate_mount(mount_path)?;
        if !seen.insert(mount_path) {
            return Err(invalid());
        }
        let file_count = u32::from_be_bytes(number(&mut input)?) as usize;
        total_files = total_files.checked_add(file_count).ok_or_else(invalid)?;
        if file_count == 0 || file_count > MAX_FILES || total_files > MAX_TOTAL_FILES {
            return Err(invalid());
        }
        let mut path_bytes = 0usize;
        let mut content_bytes = 0usize;
        for _ in 0..file_count {
            let path = bytes(&mut input, MAX_PATH_BYTES)?;
            path_bytes = path_bytes.checked_add(path.len()).ok_or_else(invalid)?;
            if path_bytes > MAX_TOTAL_PATH_BYTES {
                return Err(invalid());
            }
            // Skip 4-byte mode + 8-byte mtime.
            let _ = number::<12>(&mut input)?;
            let content = bytes(&mut input, MAX_FILE_BYTES)?;
            content_bytes = content_bytes
                .checked_add(content.len())
                .ok_or_else(invalid)?;
            if content_bytes > MAX_STORAGE_BYTES {
                return Err(invalid());
            }
        }
        mounts.push(mount_path);
    }
    if !input.is_empty() {
        return Err(invalid());
    }
    Ok(mounts)
}

/// Decode and validate all groups before any Guest filesystem changes.
///
/// File content borrows the complete input through application. Host cache
/// entries retain their owned content; the binary representation is unchanged.
pub fn decode(mut input: &[u8]) -> io::Result<Vec<StorageFiles<&[u8]>>> {
    if input.len() > MAX_PAYLOAD_BYTES {
        return Err(invalid());
    }
    let count = u32::from_be_bytes(number(&mut input)?) as usize;
    if count == 0 || count > MAX_MOUNTS {
        return Err(invalid());
    }
    let mut groups = Vec::with_capacity(count);
    let mut total_files = 0usize;
    let mut mounts = HashSet::new();
    for _ in 0..count {
        let mount_path = string(&mut input)?;
        validate_mount(&mount_path)?;
        if !mounts.insert(mount_path.clone()) {
            return Err(invalid());
        }
        let file_count = u32::from_be_bytes(number(&mut input)?) as usize;
        total_files = total_files.checked_add(file_count).ok_or_else(invalid)?;
        if file_count == 0 || file_count > MAX_FILES || total_files > MAX_TOTAL_FILES {
            return Err(invalid());
        }
        let mut files = Vec::with_capacity(file_count);
        let mut path_bytes = 0usize;
        let mut content_bytes = 0usize;
        for _ in 0..file_count {
            let path = bytes(&mut input, MAX_PATH_BYTES)?;
            path_bytes = path_bytes.checked_add(path.len()).ok_or_else(invalid)?;
            if path_bytes > MAX_TOTAL_PATH_BYTES {
                return Err(invalid());
            }
            let mode = u32::from_be_bytes(number(&mut input)?);
            let mtime = u64::from_be_bytes(number(&mut input)?);
            let content = bytes(&mut input, MAX_FILE_BYTES)?;
            content_bytes = content_bytes
                .checked_add(content.len())
                .ok_or_else(invalid)?;
            if content_bytes > MAX_STORAGE_BYTES {
                return Err(invalid());
            }
            // Enforce each group's content envelope before retaining wire
            // slices. The final validation still owns all semantic checks.
            files.push(StorageFile {
                path: String::from_utf8(path.to_vec()).map_err(|_| invalid())?,
                mode,
                mtime,
                content,
            });
        }
        validate_files(&files)?;
        groups.push(StorageFiles { mount_path, files });
    }
    if !input.is_empty() {
        return Err(invalid());
    }
    Ok(groups)
}

#[cfg(test)]
mod tests;
