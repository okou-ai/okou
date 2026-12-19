//! Offline versionless single-Session `.tar.zst` archive exporter.

use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use guest_contracts::session_source::SessionSource;
use sha2::{Digest, Sha256};

use super::SessionArchiveError;
use super::format::{
    ArchiveEncoding, CleanupTempDir, MAX_SESSION_ARCHIVE_COMPRESSED_BYTES, SessionArchiveExport,
};
use super::tools::{
    extract_selected_session_from_ext4, validate_absolute_dir_arg, validate_ext4_superblock,
};

const MAX_USTAR_OCTAL_SIZE: u64 = 0o77_777_777_777;
const MAX_USTAR_OCTAL_MTIME: u64 = 0o77_777_777_777;

/// Parameters controlling an offline versionless Session `.tar.zst` export.
#[derive(Clone)]
pub struct SessionExportRequest {
    /// Selected native CLI Session identity to extract and validate via `SessionSource::copy_to`.
    pub selected_session: SessionSource,
    /// Zstd compression parameters (decoded Session bytes are independent of these).
    pub encoding: ArchiveEncoding,
    /// Local private scratch directory for read-only extraction and validation staging.
    pub scratch_dir: PathBuf,
}

impl std::fmt::Debug for SessionExportRequest {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionExportRequest")
            .field(
                "selected_session_framework",
                &self.selected_session.framework_name(),
            )
            .field("encoding", &self.encoding)
            .finish_non_exhaustive()
    }
}

/// Export one validated native Session directly from an inactive, isolated ext4 image into a
/// versionless single-file `.tar.zst` archive (preserving canonical Home-relative path & `mtime`).
pub fn export_ext4_session_archive<W: Write>(
    image_path: &Path,
    request: &SessionExportRequest,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    validate_absolute_dir_arg(&request.scratch_dir, "scratch_dir")?;
    let source_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(image_path)
        .map_err(|error| {
            SessionArchiveError::Io(format!(
                "open ext4 home image {}: {error}",
                image_path.display()
            ))
        })?;
    let _source_len = validate_ext4_superblock(&source_file)?;
    drop(source_file);

    let work_dir = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| SessionArchiveError::Io(format!("create export scratch dir: {error}")))?;
    let extract_dir = CleanupTempDir::new_in(work_dir.path())
        .map_err(|error| SessionArchiveError::Io(format!("create extract dir: {error}")))?;
    extract_selected_session_from_ext4(image_path, &request.selected_session, extract_dir.path())?;
    export_validated_session(extract_dir.path(), work_dir.path(), request, writer)
}

/// Export one validated native Session directly from a quiescent Home directory into a
/// versionless single-file `.tar.zst` archive without touching an ext4 source image.
pub fn export_directory_session_archive<W: Write>(
    home_dir: &Path,
    request: &SessionExportRequest,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    validate_absolute_dir_arg(home_dir, "home_dir")?;
    validate_absolute_dir_arg(&request.scratch_dir, "scratch_dir")?;
    let work_dir = CleanupTempDir::new_in(&request.scratch_dir)
        .map_err(|error| SessionArchiveError::Io(format!("create export scratch dir: {error}")))?;
    export_validated_session(home_dir, work_dir.path(), request, writer)
}

fn export_validated_session<W: Write>(
    source_home: &Path,
    work_dir: &Path,
    request: &SessionExportRequest,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    let verify_dir = CleanupTempDir::new_in(work_dir)
        .map_err(|error| SessionArchiveError::Io(format!("create verify dir: {error}")))?;
    let copy = request
        .selected_session
        .copy_to(source_home, verify_dir.path())
        .map_err(|error| {
            SessionArchiveError::SessionValidation(format!(
                "selected {} session failed validation: {error}",
                request.selected_session.framework_name()
            ))
        })?;
    let relative_path = copy
        .relative_path
        .to_str()
        .ok_or_else(|| SessionArchiveError::SessionValidation("session path is not UTF-8".into()))?
        .to_owned();

    let staged_path = copy.home.path().join(&copy.relative_path);
    let staged_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&staged_path)
        .map_err(|error| SessionArchiveError::Io(format!("open staged session file: {error}")))?;
    let staged_meta = staged_file
        .metadata()
        .map_err(|error| SessionArchiveError::Io(format!("stat staged session file: {error}")))?;
    if !staged_meta.is_file() || staged_meta.len() != copy.bytes {
        return Err(SessionArchiveError::Io(
            "staged session file changed before archive streaming".into(),
        ));
    }
    let mtime_secs = staged_meta
        .modified()
        .ok()
        .and_then(|ts| ts.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs());

    let counting = BoundedHashingWriter::new(writer, MAX_SESSION_ARCHIVE_COMPRESSED_BYTES);
    let mut encoder = zstd::stream::write::Encoder::new(counting, request.encoding.zstd_level)
        .map_err(|error| SessionArchiveError::Io(format!("init zstd encoder: {error}")))?;
    if request.encoding.zstd_workers > 1 {
        encoder
            .multithread(request.encoding.zstd_workers)
            .map_err(|error| SessionArchiveError::Io(format!("configure zstd threads: {error}")))?;
    }
    let mut builder = tar::Builder::new(encoder);

    let mut hdr = tar::Header::new_ustar();
    let needs_pax_path = hdr.set_path(&relative_path).is_err();
    if needs_pax_path {
        // `tar::Header::set_path` writes `prefix` before failing on >100-byte leaves;
        // reset to a clean ustar header so the fallback path is strictly `"session"`.
        hdr = tar::Header::new_ustar();
        hdr.set_path("session").map_err(|error| {
            SessionArchiveError::Internal(format!("set fallback ustar path: {error}"))
        })?;
    }
    hdr.set_entry_type(tar::EntryType::Regular);
    hdr.set_mode(0o600);
    hdr.set_uid(0);
    hdr.set_gid(0);
    let needs_pax_size = copy.bytes > MAX_USTAR_OCTAL_SIZE;
    let needs_pax_mtime = mtime_secs > MAX_USTAR_OCTAL_MTIME;
    hdr.set_mtime(if needs_pax_mtime { 0 } else { mtime_secs });
    hdr.set_size(copy.bytes);

    if needs_pax_path || needs_pax_size || needs_pax_mtime {
        let size_str = copy.bytes.to_string();
        let mtime_str = mtime_secs.to_string();
        let mut pax_items: Vec<(&str, &[u8])> = Vec::with_capacity(3);
        if needs_pax_path {
            pax_items.push(("path", relative_path.as_bytes()));
        }
        if needs_pax_size {
            pax_items.push(("size", size_str.as_bytes()));
        }
        if needs_pax_mtime {
            pax_items.push(("mtime", mtime_str.as_bytes()));
        }
        builder
            .append_pax_extensions(pax_items)
            .map_err(|error| map_write_error(error, "append session PAX header"))?;
    }
    hdr.set_cksum();

    let mut exact_reader = ExactLenReader::new(staged_file, copy.bytes);
    builder
        .append(&hdr, &mut exact_reader)
        .map_err(|error| map_write_error(error, "append session archive entry"))?;
    if exact_reader.read_bytes != copy.bytes {
        return Err(SessionArchiveError::Io(
            "staged session file byte count mismatch during archive streaming".into(),
        ));
    }

    let encoder = builder
        .into_inner()
        .map_err(|error| map_write_error(error, "finish tar archive"))?;
    let counting = encoder
        .finish()
        .map_err(|error| map_write_error(error, "finish zstd frame"))?;
    let (mut inner_writer, compressed_bytes, compressed_sha256) = counting.finish();
    inner_writer.flush().map_err(|error| {
        SessionArchiveError::Io(format!("flush session archive output: {error}"))
    })?;

    Ok(SessionArchiveExport {
        compressed_bytes,
        compressed_sha256,
        relative_path,
        stored_bytes: copy.bytes,
        decoded_bytes: copy.decoded_bytes,
        session_sha256: hex::encode(copy.sha256),
    })
}

fn map_write_error(error: io::Error, context: &str) -> SessionArchiveError {
    if error.kind() == io::ErrorKind::FileTooLarge {
        SessionArchiveError::LimitExceeded(format!(
            "compressed session archive exceeds max {} bytes",
            MAX_SESSION_ARCHIVE_COMPRESSED_BYTES
        ))
    } else {
        SessionArchiveError::Io(format!("{context}: {error}"))
    }
}

struct ExactLenReader {
    file: File,
    remaining: u64,
    read_bytes: u64,
}

impl ExactLenReader {
    fn new(file: File, expected: u64) -> Self {
        Self {
            file,
            remaining: expected,
            read_bytes: 0,
        }
    }
}

impl Read for ExactLenReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.remaining == 0 || buf.is_empty() {
            return Ok(0);
        }
        let allowed = usize::try_from(self.remaining)
            .unwrap_or(buf.len())
            .min(buf.len());
        let slice = buf
            .get_mut(..allowed)
            .ok_or_else(|| io::Error::other("exact len reader slice"))?;
        let n = self.file.read(slice)?;
        self.remaining -= n as u64;
        self.read_bytes += n as u64;
        Ok(n)
    }
}

struct BoundedHashingWriter<W> {
    inner: W,
    hasher: Sha256,
    written: u64,
    max_bytes: u64,
}

impl<W> BoundedHashingWriter<W> {
    fn new(inner: W, max_bytes: u64) -> Self {
        Self {
            inner,
            hasher: Sha256::new(),
            written: 0,
            max_bytes,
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

impl<W: Write> Write for BoundedHashingWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let next = self
            .written
            .checked_add(buf.len() as u64)
            .ok_or_else(|| io::Error::from(io::ErrorKind::FileTooLarge))?;
        if next > self.max_bytes {
            return Err(io::Error::from(io::ErrorKind::FileTooLarge));
        }
        let n = self.inner.write(buf)?;
        let written = buf
            .get(..n)
            .ok_or_else(|| io::Error::other("short write slice"))?;
        self.hasher.update(written);
        self.written += n as u64;
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}
