//! Offline compact sparse-ext4 Home archive exporter (`full` and `session` forms).

use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{FileExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};

use guest_contracts::home_mount::HOME_DEFAULTS;
use guest_contracts::session_source::SessionSource;
use runner_types::ids::RunId;
use sha2::{Digest, Sha256};

use super::HomeArchiveError;
use super::format::{
    ArchiveEncoding, CleanupTempDir, HOME_ARCHIVE_HEADER_ENTRY, HOME_ARCHIVE_HOME_FORMAT_VERSION,
    HOME_ARCHIVE_HOME_LAYOUT, HOME_ARCHIVE_IMAGE_ENTRY, HOME_ARCHIVE_VERSION, HomeArchiveExport,
    HomeArchiveHeader, HomeBackupKind, HomeOwnerPolicy, SessionProof,
};
use super::sparse::{
    SparseSegment, begin_sparse_content_hasher, compute_sparse_file_digest,
    detect_file_sparse_segments, encode_pax_sparse_map,
};
use super::tools::{
    extract_selected_session_from_ext4, run_e2image_compact, run_mkfs_ext4,
    validate_ext4_superblock,
};

const MAX_USTAR_OCTAL_SIZE: u64 = 0o77_777_777_777;
const STREAM_BUF_BYTES: usize = 64 * 1024;

/// Parameters controlling an offline compact ext4 Home archive export.
#[derive(Clone)]
pub struct HomeExportRequest {
    /// Producing Run UUID embedded in `meta/header.json`.
    pub source_run_id: RunId,
    /// Backup form (`Full` compacted ext4 or `Session`-only clean ext4).
    pub backup_kind: HomeBackupKind,
    /// Required for `Session` exports; ignored for `Full` exports.
    pub selected_session: Option<SessionSource>,
    /// POSIX UID/GID applied when formatting a clean `Session` ext4 image.
    pub owner_policy: HomeOwnerPolicy,
    /// Zstd compression parameters (decoded header and restored ext4 are independent of these).
    pub encoding: ArchiveEncoding,
    /// Explicit logical ext4 image size for directory-sourced `Session` exports
    /// (optional override for ext4-sourced `Session` exports; ignored for `Full` exports).
    pub logical_image_size_bytes: Option<u64>,
    /// Local private scratch directory for compaction and Session staging.
    pub scratch_dir: PathBuf,
}

impl std::fmt::Debug for HomeExportRequest {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HomeExportRequest")
            .field("source_run_id", &self.source_run_id)
            .field("backup_kind", &self.backup_kind)
            .field(
                "selected_session_framework",
                &self
                    .selected_session
                    .as_ref()
                    .map(SessionSource::framework_name),
            )
            .field("owner_policy", &self.owner_policy)
            .field("encoding", &self.encoding)
            .field("logical_image_size_bytes", &self.logical_image_size_bytes)
            .finish_non_exhaustive()
    }
}

/// Export a compact sparse-ext4 Home archive directly from an inactive, isolated ext4 image.
///
/// - [`HomeBackupKind::Full`]: validates the ext4 superblock, compacts deleted/unallocated
///   ext4 blocks into sparse holes via unprivileged read-only `e2image -ra`, and streams
///   only `SEEK_DATA` extents into the 2-entry `.tar.zst` archive.
/// - [`HomeBackupKind::Session`]: extracts only `selected_session` via read-only `debugfs`,
///   validates and consolidates it via `#57033` `SessionSource::copy_to`, formats a clean
///   sparse ext4 image via `mkfs.ext4 -d`, and packs it into the exact same 2-entry format.
pub fn export_ext4_home_archive<W: Write>(
    image_path: &Path,
    request: &HomeExportRequest,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let source_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(image_path)
        .map_err(|error| {
            HomeArchiveError::Io(format!(
                "open ext4 home image {}: {error}",
                image_path.display()
            ))
        })?;
    let source_len = validate_ext4_superblock(&source_file)?;
    drop(source_file);

    let work_dir = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create export scratch dir: {error}")))?;

    match request.backup_kind {
        HomeBackupKind::Full => {
            let compacted_path = work_dir.path().join("compacted.ext4");
            run_e2image_compact(image_path, &compacted_path)?;
            let compacted = OpenOptions::new()
                .read(true)
                .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
                .open(&compacted_path)
                .map_err(|error| {
                    HomeArchiveError::Io(format!("open compacted ext4 image: {error}"))
                })?;
            let compacted_len = validate_ext4_superblock(&compacted)?;
            if compacted_len != source_len {
                return Err(HomeArchiveError::ToolError(format!(
                    "e2image compacted size mismatch: expected {source_len}, got {compacted_len}"
                )));
            }
            write_sparse_ext4_archive(&compacted, source_len, None, request, writer)
        }
        HomeBackupKind::Session => {
            let selected = request.selected_session.as_ref().ok_or_else(|| {
                HomeArchiveError::InvalidInput(
                    "session backup export requires selected_session".into(),
                )
            })?;
            let target_size = request.logical_image_size_bytes.unwrap_or(source_len);
            let extract_dir = CleanupTempDir::new_in(work_dir.path())
                .map_err(|error| HomeArchiveError::Io(format!("create extract dir: {error}")))?;
            extract_selected_session_from_ext4(image_path, selected, extract_dir.path())?;
            export_validated_session_image(
                extract_dir.path(),
                selected,
                target_size,
                work_dir.path(),
                request,
                writer,
            )
        }
    }
}

/// Export a clean `session`-only sparse-ext4 Home archive directly from a quiescent Home directory
/// (such as a staged `#57033` / `#57035` directory) without touching an ext4 source image.
pub fn export_session_directory_home_archive<W: Write>(
    home_dir: &Path,
    request: &HomeExportRequest,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    if request.backup_kind != HomeBackupKind::Session {
        return Err(HomeArchiveError::InvalidInput(
            "directory export supports HomeBackupKind::Session only".into(),
        ));
    }
    let selected = request.selected_session.as_ref().ok_or_else(|| {
        HomeArchiveError::InvalidInput("session backup export requires selected_session".into())
    })?;
    let target_size = request.logical_image_size_bytes.ok_or_else(|| {
        HomeArchiveError::InvalidInput(
            "directory session export requires explicit logical_image_size_bytes".into(),
        )
    })?;
    let work_dir = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create export scratch dir: {error}")))?;
    export_validated_session_image(
        home_dir,
        selected,
        target_size,
        work_dir.path(),
        request,
        writer,
    )
}

fn export_validated_session_image<W: Write>(
    source_home: &Path,
    selected: &SessionSource,
    target_image_size_bytes: u64,
    work_dir: &Path,
    request: &HomeExportRequest,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let verify_dir = CleanupTempDir::new_in(work_dir)
        .map_err(|error| HomeArchiveError::Io(format!("create verify dir: {error}")))?;
    let copy = selected
        .copy_to(source_home, verify_dir.path())
        .map_err(|error| {
            HomeArchiveError::SessionValidation(format!(
                "selected {} session failed validation: {error}",
                selected.framework_name()
            ))
        })?;
    let relative_path = copy
        .relative_path
        .to_str()
        .ok_or_else(|| HomeArchiveError::SessionValidation("session path is not UTF-8".into()))?
        .to_owned();
    let proof = SessionProof {
        source: selected.clone(),
        relative_path,
        stored_bytes: copy.bytes,
        decoded_bytes: copy.decoded_bytes,
        sha256: hex::encode(copy.sha256),
    };

    seed_pristine_home_defaults(copy.home.path())?;

    let session_img_path = work_dir.join("session.ext4");
    run_mkfs_ext4(
        copy.home.path(),
        request.owner_policy,
        &session_img_path,
        target_image_size_bytes,
    )?;

    let session_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&session_img_path)
        .map_err(|error| HomeArchiveError::Io(format!("open session ext4 image: {error}")))?;
    let actual_len = validate_ext4_superblock(&session_file)?;
    if actual_len != target_image_size_bytes {
        return Err(HomeArchiveError::ToolError(format!(
            "mkfs.ext4 size mismatch: expected {target_image_size_bytes}, got {actual_len}"
        )));
    }

    write_sparse_ext4_archive(
        &session_file,
        target_image_size_bytes,
        Some(proof),
        request,
        writer,
    )
}

/// Seed the same public initial shell defaults and empty `workspace` directory that
/// `guest-home-mount` initializes on a pristine cold-sandbox Home drive.
fn seed_pristine_home_defaults(staged_root: &Path) -> Result<(), HomeArchiveError> {
    let workspace = staged_root.join("workspace");
    std::fs::create_dir(&workspace).map_err(|error| {
        HomeArchiveError::Io(format!("create session home workspace dir: {error}"))
    })?;
    std::fs::set_permissions(&workspace, std::fs::Permissions::from_mode(0o755)).map_err(
        |error| HomeArchiveError::Io(format!("chmod session home workspace dir: {error}")),
    )?;

    for (name, content) in HOME_DEFAULTS {
        let target = staged_root.join(name);
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o644)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&target)
            .map_err(|error| {
                HomeArchiveError::Io(format!("create session home default {name}: {error}"))
            })?;
        file.set_permissions(std::fs::Permissions::from_mode(0o644))
            .map_err(|error| {
                HomeArchiveError::Io(format!("chmod session home default {name}: {error}"))
            })?;
        file.write_all(content).map_err(|error| {
            HomeArchiveError::Io(format!("write session home default {name}: {error}"))
        })?;
    }
    Ok(())
}

fn write_sparse_ext4_archive<W: Write>(
    image_file: &File,
    logical_size: u64,
    session_proof: Option<SessionProof>,
    request: &HomeExportRequest,
    writer: W,
) -> Result<HomeArchiveExport, HomeArchiveError> {
    let segments = match detect_file_sparse_segments(image_file, logical_size)
        .map_err(|error| HomeArchiveError::Io(format!("probe sparse ext4 extents: {error}")))?
    {
        Some(segs) => segs,
        None => vec![SparseSegment {
            offset: 0,
            len: logical_size,
        }],
    };
    let (map_bytes, data_bytes) = encode_pax_sparse_map(logical_size, &segments)?;
    let payload_size = (map_bytes.len() as u64)
        .checked_add(data_bytes)
        .ok_or_else(|| HomeArchiveError::LimitExceeded("sparse tar payload overflow".into()))?;

    let (hashed_bytes, expected_digest) =
        compute_sparse_file_digest(image_file, logical_size, &segments)?;
    if hashed_bytes != data_bytes {
        return Err(HomeArchiveError::Internal(
            "sparse extent byte total mismatch".into(),
        ));
    }
    let image_sha256 = hex::encode(expected_digest);

    let header = HomeArchiveHeader {
        archive_version: HOME_ARCHIVE_VERSION,
        home_layout: HOME_ARCHIVE_HOME_LAYOUT.to_owned(),
        home_format_version: HOME_ARCHIVE_HOME_FORMAT_VERSION,
        backup_kind: request.backup_kind,
        source_run_id: request.source_run_id,
        logical_image_size_bytes: logical_size,
        stored_image_bytes: data_bytes,
        image_sha256,
        session_proof,
    };

    let counting = HashingCountingWriter::new(writer);
    let mut encoder = zstd::stream::write::Encoder::new(counting, request.encoding.zstd_level)
        .map_err(|error| HomeArchiveError::Io(format!("init zstd encoder: {error}")))?;
    if request.encoding.zstd_workers > 1 {
        encoder
            .multithread(request.encoding.zstd_workers)
            .map_err(|error| HomeArchiveError::Io(format!("configure zstd threads: {error}")))?;
    }
    let mut builder = tar::Builder::new(encoder);

    // Entry #0: plain meta/header.json (no PAX)
    let header_bytes = serde_json::to_vec(&header)
        .map_err(|error| HomeArchiveError::Internal(format!("serialize header: {error}")))?;
    let mut meta_hdr = tar::Header::new_ustar();
    meta_hdr.set_entry_type(tar::EntryType::Regular);
    meta_hdr
        .set_path(HOME_ARCHIVE_HEADER_ENTRY)
        .map_err(|error| HomeArchiveError::Internal(format!("set header path: {error}")))?;
    meta_hdr.set_mode(0o444);
    meta_hdr.set_uid(0);
    meta_hdr.set_gid(0);
    meta_hdr.set_mtime(0);
    meta_hdr.set_size(header_bytes.len() as u64);
    meta_hdr.set_cksum();
    builder
        .append(&meta_hdr, header_bytes.as_slice())
        .map_err(|error| HomeArchiveError::Io(format!("append meta/header.json: {error}")))?;

    // Entry #1: PAX 1.0 sparse home.ext4
    let real_size_str = logical_size.to_string();
    let payload_size_str = payload_size.to_string();
    let mut pax_items: Vec<(&str, &[u8])> = vec![
        ("GNU.sparse.major", b"1"),
        ("GNU.sparse.minor", b"0"),
        ("GNU.sparse.realsize", real_size_str.as_bytes()),
        ("GNU.sparse.name", HOME_ARCHIVE_IMAGE_ENTRY.as_bytes()),
    ];
    if payload_size > MAX_USTAR_OCTAL_SIZE {
        pax_items.push(("size", payload_size_str.as_bytes()));
    }
    builder
        .append_pax_extensions(pax_items)
        .map_err(|error| HomeArchiveError::Io(format!("append PAX sparse header: {error}")))?;

    let mut img_hdr = tar::Header::new_ustar();
    img_hdr.set_entry_type(tar::EntryType::Regular);
    img_hdr
        .set_path(HOME_ARCHIVE_IMAGE_ENTRY)
        .map_err(|error| HomeArchiveError::Internal(format!("set image path: {error}")))?;
    img_hdr.set_mode(0o600);
    img_hdr.set_uid(0);
    img_hdr.set_gid(0);
    img_hdr.set_mtime(0);
    img_hdr.set_size(payload_size);
    img_hdr.set_cksum();

    let mut data_reader = HashingSparseReader::new(
        HostSparseDataReader::new(image_file, &segments),
        begin_sparse_content_hasher(logical_size, &segments),
        data_bytes,
    );
    let mut combined = io::Cursor::new(map_bytes).chain(&mut data_reader);
    builder
        .append(&img_hdr, &mut combined)
        .map_err(|error| HomeArchiveError::Io(format!("append sparse home.ext4: {error}")))?;

    let (streamed_bytes, streamed_digest) = data_reader.finish();
    if streamed_bytes != data_bytes || streamed_digest != expected_digest {
        return Err(HomeArchiveError::Io(
            "sparse ext4 image changed while streaming archive".into(),
        ));
    }

    let encoder = builder
        .into_inner()
        .map_err(|error| HomeArchiveError::Io(format!("finish tar archive: {error}")))?;
    let counting = encoder
        .finish()
        .map_err(|error| HomeArchiveError::Io(format!("finish zstd frame: {error}")))?;
    let (mut inner_writer, compressed_bytes, compressed_sha256) = counting.finish();
    inner_writer
        .flush()
        .map_err(|error| HomeArchiveError::Io(format!("flush archive output: {error}")))?;

    Ok(HomeArchiveExport {
        compressed_bytes,
        compressed_sha256,
        header,
    })
}

struct HashingCountingWriter<W> {
    inner: W,
    hasher: Sha256,
    written: u64,
}

impl<W> HashingCountingWriter<W> {
    fn new(inner: W) -> Self {
        Self {
            inner,
            hasher: Sha256::new(),
            written: 0,
        }
    }

    fn finish(self) -> (W, u64, String) {
        (
            self.inner,
            self.written,
            hex::encode(self.hasher.finalize()),
        )
    }
}

impl<W: Write> Write for HashingCountingWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let n = self.inner.write(buf)?;
        let written = buf
            .get(..n)
            .ok_or_else(|| io::Error::other("short write slice"))?;
        self.hasher.update(written);
        self.written = self
            .written
            .checked_add(n as u64)
            .ok_or_else(|| io::Error::other("compressed archive size overflow"))?;
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

struct HashingSparseReader<R> {
    inner: R,
    hasher: Sha256,
    remaining: u64,
    read: u64,
}

impl<R> HashingSparseReader<R> {
    fn new(inner: R, hasher: Sha256, expected: u64) -> Self {
        Self {
            inner,
            hasher,
            remaining: expected,
            read: 0,
        }
    }

    fn finish(self) -> (u64, [u8; 32]) {
        (self.read, self.hasher.finalize().into())
    }
}

impl<R: Read> Read for HashingSparseReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.remaining == 0 || buf.is_empty() {
            return Ok(0);
        }
        let max_len = usize::try_from(self.remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..max_len)
            .ok_or_else(|| io::Error::other("sparse hash reader slice"))?;
        let n = self.inner.read(slice)?;
        let chunk = slice
            .get(..n)
            .ok_or_else(|| io::Error::other("sparse hash reader read slice"))?;
        self.hasher.update(chunk);
        self.remaining -= n as u64;
        self.read += n as u64;
        Ok(n)
    }
}

struct HostSparseDataReader<'a> {
    file: &'a File,
    segments: &'a [SparseSegment],
    seg_idx: usize,
    within: u64,
}

impl<'a> HostSparseDataReader<'a> {
    fn new(file: &'a File, segments: &'a [SparseSegment]) -> Self {
        Self {
            file,
            segments,
            seg_idx: 0,
            within: 0,
        }
    }
}

impl Read for HostSparseDataReader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        loop {
            let Some(seg) = self.segments.get(self.seg_idx) else {
                return Ok(0);
            };
            if self.within >= seg.len {
                self.seg_idx += 1;
                self.within = 0;
                continue;
            }
            let avail = seg.len - self.within;
            let to_read = usize::try_from(avail)
                .unwrap_or(buf.len())
                .min(buf.len())
                .min(STREAM_BUF_BYTES);
            let slice = buf
                .get_mut(..to_read)
                .ok_or_else(|| io::Error::other("host sparse read slice"))?;
            let n = self.file.read_at(slice, seg.offset + self.within)?;
            if n == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "unexpected EOF reading sparse ext4 segment",
                ));
            }
            self.within += n as u64;
            return Ok(n);
        }
    }
}
