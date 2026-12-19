//! Versionless single-Session `.tar.zst` streaming encoder and private-R2 importer.

use std::ffi::CString;
use std::fs::OpenOptions;
use std::io::{self, Read, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use std::time::{Duration, UNIX_EPOCH};

use guest_contracts::nofollow_fs::Dir;
use guest_contracts::session_files::parse_canonical_session_path;
use rustix::fs::RenameFlags;
use sha2::{Digest, Sha256};

use super::ext4::{
    extract_ext4_session_files, run_mkfs_ext4, seed_pristine_home_defaults,
    validate_ext4_superblock_clean,
};
use super::{
    MAX_SESSION_ARCHIVE_COMPRESSED_BYTES, MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG, SessionArchiveError,
    SessionArchiveExport, SessionArchiveImport, SessionExportRequest, SessionImportRequest,
    UnlinkFileOnDrop, private_tempdir_in, validate_absolute_dir_arg,
};

const MAX_USTAR_OCTAL_VALUE: u64 = 0o77_777_777_777;

/// Export one validated native Session directly from an inactive ext4 image into a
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

    let extract_dir = private_tempdir_in(&request.scratch_dir, "export extract dir")?;
    extract_ext4_session_files(source_file, &request.selected_session, extract_dir.path())?;
    pack_extracted_session_archive(extract_dir.path(), request, writer)
}

/// Validate an already-extracted Session directory via `SessionSource::copy_to` and stream the
/// single regular Session file into a versionless `.tar.zst` archive.
pub fn pack_extracted_session_archive<W: Write>(
    extracted_home: &Path,
    request: &SessionExportRequest,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    validate_absolute_dir_arg(extracted_home, "extracted_home")?;
    validate_absolute_dir_arg(&request.scratch_dir, "scratch_dir")?;
    let verify_dir = private_tempdir_in(&request.scratch_dir, "export verify dir")?;
    let copy = request
        .selected_session
        .copy_to(extracted_home, verify_dir.path())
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
            SessionArchiveError::Io(format!("set fallback ustar path: {error}"))
        })?;
    }
    hdr.set_entry_type(tar::EntryType::Regular);
    hdr.set_mode(0o600);
    hdr.set_uid(0);
    hdr.set_gid(0);
    let mtime_secs = mtime_secs.min(MAX_USTAR_OCTAL_VALUE);
    let needs_pax_size = copy.bytes > MAX_USTAR_OCTAL_VALUE;
    hdr.set_mtime(mtime_secs);
    hdr.set_size(if needs_pax_size { 0 } else { copy.bytes });

    if needs_pax_path || needs_pax_size {
        let size_str = copy.bytes.to_string();
        let mut pax_items: Vec<(&str, &[u8])> = Vec::with_capacity(2);
        if needs_pax_path {
            pax_items.push(("path", relative_path.as_bytes()));
        }
        if needs_pax_size {
            pax_items.push(("size", size_str.as_bytes()));
        }
        builder
            .append_pax_extensions(pax_items)
            .map_err(|error| map_write_error(error, "append session PAX header"))?;
    }
    hdr.set_cksum();

    let mut exact = staged_file.take(copy.bytes);
    builder
        .append(&hdr, &mut exact)
        .map_err(|error| map_write_error(error, "append session archive entry"))?;
    if exact.limit() != 0 {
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

/// Restore a single-Session `.tar.zst` archive from private R2 into a fresh cold-equivalent
/// sparse `home.ext4` image at `request.target_image_size_bytes` and publish it atomically to
/// `target_image` (which must not already exist).
///
/// Any failure removes all staging files and leaves `target_image` absent.
pub fn import_session_archive_to_ext4_image<R: Read>(
    reader: R,
    target_image: &Path,
    request: &SessionImportRequest,
) -> Result<SessionArchiveImport, SessionArchiveError> {
    if request.target_image_size_bytes == 0 || !request.target_image_size_bytes.is_multiple_of(4096)
    {
        return Err(SessionArchiveError::InvalidInput(format!(
            "target_image_size_bytes ({}) must be a non-zero multiple of 4096",
            request.target_image_size_bytes
        )));
    }
    validate_absolute_dir_arg(&request.scratch_dir, "scratch_dir")?;
    let parent_path = target_image
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .ok_or_else(|| {
            SessionArchiveError::InvalidInput(
                "target ext4 image path must have a parent directory".into(),
            )
        })?;
    let target_name = target_image.file_name().ok_or_else(|| {
        SessionArchiveError::InvalidInput("target ext4 image path must have a filename".into())
    })?;
    let target_name_cstr = CString::new(target_name.as_bytes()).map_err(|_| {
        SessionArchiveError::InvalidInput("target ext4 image filename contains NUL".into())
    })?;

    let mut decoder = zstd::stream::read::Decoder::new(reader).map_err(|error| {
        SessionArchiveError::CorruptArchive(format!("init zstd decoder: {error}"))
    })?;
    decoder
        .window_log_max(MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG)
        .map_err(|error| {
            SessionArchiveError::CorruptArchive(format!("configure zstd window limit: {error}"))
        })?;
    let mut archive = tar::Archive::new(decoder.single_frame());

    let staged_dir = private_tempdir_in(&request.scratch_dir, "import staged dir")?;
    let (relative_path, parsed_path, extracted_path, stored_bytes, session_sha256) = {
        let mut entries = archive.entries().map_err(|error| {
            SessionArchiveError::CorruptArchive(format!("iterate tar entries: {error}"))
        })?;
        let mut entry = entries
            .next()
            .ok_or_else(|| SessionArchiveError::CorruptArchive("session archive is empty".into()))?
            .map_err(|error| {
                SessionArchiveError::CorruptArchive(format!("read session tar entry: {error}"))
            })?;

        if !entry.header().entry_type().is_file() {
            return Err(SessionArchiveError::CorruptArchive(format!(
                "session archive must contain a single regular file entry, got {:?}",
                entry.header().entry_type()
            )));
        }

        let relative_path = std::str::from_utf8(entry.path_bytes().as_ref())
            .map_err(|_| {
                SessionArchiveError::CorruptArchive(
                    "session archive path is not valid UTF-8".into(),
                )
            })?
            .to_owned();
        let parsed_path = parse_canonical_session_path(&relative_path).map_err(|_| {
            SessionArchiveError::SessionValidation(
                "archive entry path does not match any supported canonical CLI session path".into(),
            )
        })?;

        let entry_size = entry.size();
        if entry_size == 0 {
            return Err(SessionArchiveError::CorruptArchive(
                "session archive file entry must not be empty".into(),
            ));
        }
        if entry_size > request.max_session_bytes {
            return Err(SessionArchiveError::LimitExceeded(format!(
                "session file size ({entry_size} bytes) exceeds max_session_bytes ({})",
                request.max_session_bytes
            )));
        }

        let mtime_secs = entry.header().mtime().map_err(|error| {
            SessionArchiveError::CorruptArchive(format!("read session entry mtime: {error}"))
        })?;
        let modified = UNIX_EPOCH
            .checked_add(Duration::from_secs(mtime_secs))
            .ok_or_else(|| {
                SessionArchiveError::CorruptArchive("session entry mtime out of range".into())
            })?;

        let extracted_path = staged_dir.path().join(&relative_path);
        if let Some(parent) = extracted_path.parent() {
            std::fs::create_dir_all(parent).map_err(|error| {
                SessionArchiveError::Io(format!("create extract parent dir: {error}"))
            })?;
        }
        let mut out_file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&extracted_path)
            .map_err(|error| {
                SessionArchiveError::Io(format!("create extracted session file: {error}"))
            })?;
        let mut hasher = Sha256::new();
        let mut buf = vec![0u8; 64 * 1024];
        let mut copied = 0u64;
        loop {
            let n = entry.read(&mut buf).map_err(|error| {
                SessionArchiveError::CorruptArchive(format!(
                    "extract session archive payload: {error}"
                ))
            })?;
            if n == 0 {
                break;
            }
            let chunk = buf
                .get(..n)
                .ok_or_else(|| SessionArchiveError::Io("extract read slice".into()))?;
            copied = copied.saturating_add(n as u64);
            if copied > request.max_session_bytes {
                return Err(SessionArchiveError::LimitExceeded(format!(
                    "session file exceeded max_session_bytes ({})",
                    request.max_session_bytes
                )));
            }
            out_file.write_all(chunk).map_err(|error| {
                SessionArchiveError::Io(format!("write extracted session file: {error}"))
            })?;
            hasher.update(chunk);
        }
        if copied != entry_size {
            return Err(SessionArchiveError::CorruptArchive(
                "unexpected EOF inside session archive payload".into(),
            ));
        }
        let session_sha256 = hex::encode(hasher.finalize());
        out_file.set_modified(modified).map_err(|error| {
            SessionArchiveError::Io(format!("restore session file mtime: {error}"))
        })?;

        if entries
            .next()
            .transpose()
            .map_err(|error| {
                SessionArchiveError::CorruptArchive(format!("verify single tar member: {error}"))
            })?
            .is_some()
        {
            return Err(SessionArchiveError::CorruptArchive(
                "session archive contains more than one entry".into(),
            ));
        }

        (
            relative_path,
            parsed_path,
            extracted_path,
            entry_size,
            session_sha256,
        )
    };
    let mut decoder = archive.into_inner();
    io::copy(&mut decoder, &mut io::sink()).map_err(|error| {
        SessionArchiveError::CorruptArchive(format!("verify zstd frame completion: {error}"))
    })?;

    let source = parsed_path.into_source(&extracted_path).map_err(|error| {
        SessionArchiveError::SessionValidation(format!("resolve session identity: {error}"))
    })?;
    seed_pristine_home_defaults(staged_dir.path())?;

    let parent_dir = Dir::open(parent_path).map_err(|error| {
        SessionArchiveError::Io(format!(
            "open target parent dir {}: {error}",
            parent_path.display()
        ))
    })?;
    let tmp_name = format!(".session-import-{}.ext4.tmp", uuid::Uuid::new_v4());
    let tmp_name_cstr = CString::new(tmp_name.as_bytes())
        .map_err(|_| SessionArchiveError::Io("tmp ext4 filename contains NUL".into()))?;
    let tmp_path = parent_path.join(&tmp_name);
    let mut unlink_guard = UnlinkFileOnDrop::new(tmp_path.clone());

    run_mkfs_ext4(
        staged_dir.path(),
        request.owner_policy,
        &tmp_path,
        request.target_image_size_bytes,
    )?;

    {
        let tmp_file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&tmp_path)
            .map_err(|error| {
                SessionArchiveError::Io(format!("open materialized ext4 image: {error}"))
            })?;
        let actual_len = validate_ext4_superblock_clean(&tmp_file)?;
        if actual_len != request.target_image_size_bytes {
            return Err(SessionArchiveError::ToolError(format!(
                "mkfs.ext4 size mismatch: expected {}, got {actual_len}",
                request.target_image_size_bytes
            )));
        }
        tmp_file.sync_all().map_err(|error| {
            SessionArchiveError::Io(format!("fsync materialized ext4 image: {error}"))
        })?;
    }

    rustix::fs::renameat_with(
        parent_dir.as_file(),
        tmp_name_cstr.as_c_str(),
        parent_dir.as_file(),
        target_name_cstr.as_c_str(),
        RenameFlags::NOREPLACE,
    )
    .map_err(|error| {
        SessionArchiveError::Io(format!(
            "publish restored ext4 image {}: {error}",
            target_image.display()
        ))
    })?;
    unlink_guard.disarm();

    parent_dir.as_file().sync_all().map_err(|error| {
        SessionArchiveError::Io(format!(
            "fsync target parent dir {}: {error}",
            parent_path.display()
        ))
    })?;

    Ok(SessionArchiveImport {
        source,
        relative_path,
        stored_bytes,
        session_sha256,
        logical_image_size_bytes: request.target_image_size_bytes,
    })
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
