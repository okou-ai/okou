//! Versionless single-Session `.tar.zst` streaming encoder and private-R2 importer.

use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use std::time::{Duration, UNIX_EPOCH};

use guest_contracts::session_files::parse_canonical_session_path;
use guest_contracts::session_source::SessionSource;
use sha2::{Digest, Sha256};

use super::ext4::{
    ensure_owner_policy_supported, ensure_staged_tree_ownership, extract_ext4_session_files,
    run_mkfs_ext4, seed_pristine_home_defaults,
};
use super::{
    HomeOwnerPolicy, MAX_SESSION_ARCHIVE_COMPRESSED_BYTES, MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG,
    ScratchDir, SessionArchiveError, SessionArchiveExport, SessionArchiveImport,
    SessionImportRequest, validate_absolute_dir,
};

const ZSTD_LEVEL: i32 = 3;
const MAX_USTAR_OCTAL_VALUE: u64 = 0o77_777_777_777;

/// Export one validated native Session directly from an inactive ext4 image into `.tar.zst`.
pub fn export_ext4_session_archive<W: Write>(
    image_path: &Path,
    selected_session: &SessionSource,
    scratch_dir: &Path,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    let source_file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(image_path)?;
    let extract_dir = ScratchDir::new_in(scratch_dir, ".session-extract-")?;
    extract_ext4_session_files(source_file, selected_session, extract_dir.path())?;
    pack_extracted_session_archive(extract_dir.path(), selected_session, scratch_dir, writer)
}

/// Validate an extracted Session directory via `SessionSource::copy_to` and stream into `.tar.zst`.
pub fn pack_extracted_session_archive<W: Write>(
    extracted_home: &Path,
    selected_session: &SessionSource,
    scratch_dir: &Path,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    validate_absolute_dir(extracted_home, "extracted_home")?;
    let verify_dir = ScratchDir::new_in(scratch_dir, ".session-verify-")?;
    let copy = selected_session
        .copy_to(extracted_home, verify_dir.path())
        .map_err(|e| {
            SessionArchiveError::SessionValidation(format!(
                "selected {} session failed validation: {e}",
                selected_session.framework_name()
            ))
        })?;
    let relative_path = copy
        .relative_path
        .to_str()
        .ok_or_else(|| SessionArchiveError::SessionValidation("session path is not UTF-8".into()))?
        .to_owned();

    let staged_file = File::open(copy.home.path().join(&copy.relative_path))?;
    let mtime_secs = staged_file
        .metadata()?
        .modified()
        .ok()
        .and_then(|ts| ts.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs())
        .min(MAX_USTAR_OCTAL_VALUE);

    let counting = BoundedHashingWriter::new(writer, MAX_SESSION_ARCHIVE_COMPRESSED_BYTES);
    let mut encoder = zstd::stream::write::Encoder::new(counting, ZSTD_LEVEL)?;
    encoder.multithread(crate::r2_cache::zstd_workers())?;
    let mut builder = tar::Builder::new(encoder);

    let mut hdr = tar::Header::new_ustar();
    let needs_pax_path = hdr.set_path(&relative_path).is_err();
    if needs_pax_path {
        hdr = tar::Header::new_ustar();
        hdr.set_path("session")?;
    }
    hdr.set_entry_type(tar::EntryType::Regular);
    hdr.set_mode(0o600);
    hdr.set_uid(0);
    hdr.set_gid(0);
    hdr.set_mtime(mtime_secs);
    let needs_pax_size = copy.bytes > MAX_USTAR_OCTAL_VALUE;
    hdr.set_size(if needs_pax_size { 0 } else { copy.bytes });

    if needs_pax_path || needs_pax_size {
        let size_str = copy.bytes.to_string();
        let mut pax: Vec<(&str, &[u8])> = Vec::with_capacity(2);
        if needs_pax_path {
            pax.push(("path", relative_path.as_bytes()));
        }
        if needs_pax_size {
            pax.push(("size", size_str.as_bytes()));
        }
        builder.append_pax_extensions(pax).map_err(map_write_err)?;
    }
    hdr.set_cksum();

    builder
        .append(&hdr, &mut staged_file.take(copy.bytes))
        .map_err(map_write_err)?;
    let counting = builder
        .into_inner()
        .map_err(map_write_err)?
        .finish()
        .map_err(map_write_err)?;
    let (mut inner_writer, compressed_bytes, compressed_sha256) = counting.finish();
    inner_writer.flush()?;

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
/// sparse `home.ext4` image at `target_image` (which must not already exist).
pub async fn import_session_archive_to_ext4_image<R>(
    reader: R,
    target_image: &Path,
    request: &SessionImportRequest,
) -> Result<SessionArchiveImport, SessionArchiveError>
where
    R: Read + Send + 'static,
{
    if request.target_image_size_bytes == 0 || !request.target_image_size_bytes.is_multiple_of(4096)
    {
        return Err(SessionArchiveError::InvalidInput(format!(
            "target_image_size_bytes ({}) must be a non-zero multiple of 4096",
            request.target_image_size_bytes
        )));
    }
    if target_image
        .parent()
        .is_none_or(|p| p.as_os_str().is_empty())
        || target_image.file_name().is_none()
    {
        return Err(SessionArchiveError::InvalidInput(
            "target ext4 image path must have a parent directory and filename".into(),
        ));
    }
    ensure_owner_policy_supported(request.owner_policy)?;

    let staged_dir = ScratchDir::new_in(&request.scratch_dir, ".session-stage-")?;
    let max_session_bytes = request.max_session_bytes;
    let owner_policy = request.owner_policy;
    let logical_image_size_bytes = request.target_image_size_bytes;

    let (staged_dir, summary) = tokio::task::spawn_blocking(move || {
        let summary = unpack_and_stage_session(
            reader,
            staged_dir.path(),
            max_session_bytes,
            owner_policy,
            logical_image_size_bytes,
        )?;
        Ok::<_, SessionArchiveError>((staged_dir, summary))
    })
    .await
    .map_err(|e| io::Error::other(format!("session unpack task failed: {e}")))??;

    run_mkfs_ext4(
        staged_dir.path(),
        request.owner_policy,
        target_image,
        request.target_image_size_bytes,
    )
    .await?;
    drop(staged_dir);
    Ok(summary)
}

fn unpack_and_stage_session<R: Read>(
    reader: R,
    staged_root: &Path,
    max_session_bytes: u64,
    owner_policy: HomeOwnerPolicy,
    logical_image_size_bytes: u64,
) -> Result<SessionArchiveImport, SessionArchiveError> {
    let mut decoder = zstd::stream::read::Decoder::new(reader).map_err(corrupt)?;
    decoder
        .window_log_max(MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG)
        .map_err(corrupt)?;
    let mut archive = tar::Archive::new(decoder.single_frame());

    let (relative_path, parsed_path, extracted_path, stored_bytes, session_sha256) = {
        let mut entries = archive.entries().map_err(corrupt)?;
        let mut entry = entries
            .next()
            .ok_or_else(|| SessionArchiveError::CorruptArchive("session archive is empty".into()))?
            .map_err(corrupt)?;
        if !entry.header().entry_type().is_file() {
            return Err(SessionArchiveError::CorruptArchive(
                "session archive must contain a single regular file entry".into(),
            ));
        }
        let relative_path = std::str::from_utf8(entry.path_bytes().as_ref())
            .map_err(|_| SessionArchiveError::CorruptArchive("non-UTF-8 archive path".into()))?
            .to_owned();
        let parsed_path = parse_canonical_session_path(&relative_path).map_err(|_| {
            SessionArchiveError::SessionValidation("unsupported canonical session path".into())
        })?;

        let entry_size = entry.size();
        if entry_size == 0 {
            return Err(SessionArchiveError::CorruptArchive(
                "session archive entry must not be empty".into(),
            ));
        }
        if entry_size > max_session_bytes {
            return Err(SessionArchiveError::LimitExceeded(format!(
                "session size ({entry_size}) exceeds max_session_bytes ({max_session_bytes})"
            )));
        }
        let mtime_secs = entry.header().mtime().map_err(corrupt)?;
        let modified = UNIX_EPOCH
            .checked_add(Duration::from_secs(mtime_secs))
            .ok_or_else(|| {
                SessionArchiveError::CorruptArchive("entry mtime out of range".into())
            })?;

        let extracted_path = staged_root.join(&relative_path);
        if let Some(parent) = extracted_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let mut out_file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&extracted_path)?;

        let mut hasher = Sha256::new();
        let mut buf = vec![0u8; 64 * 1024];
        let mut copied = 0u64;
        loop {
            let n = entry.read(&mut buf).map_err(corrupt)?;
            if n == 0 {
                break;
            }
            let chunk = buf
                .get(..n)
                .ok_or_else(|| io::Error::other("extract read slice"))?;
            copied = copied.saturating_add(n as u64);
            if copied > max_session_bytes {
                return Err(SessionArchiveError::LimitExceeded(format!(
                    "session exceeded max_session_bytes ({max_session_bytes})"
                )));
            }
            out_file.write_all(chunk)?;
            hasher.update(chunk);
        }
        if copied != entry_size {
            return Err(SessionArchiveError::CorruptArchive(
                "unexpected EOF inside session payload".into(),
            ));
        }
        out_file.set_modified(modified)?;
        if entries.next().transpose().map_err(corrupt)?.is_some() {
            return Err(SessionArchiveError::CorruptArchive(
                "session archive contains more than one entry".into(),
            ));
        }
        (
            relative_path,
            parsed_path,
            extracted_path,
            entry_size,
            hex::encode(hasher.finalize()),
        )
    };

    io::copy(&mut archive.into_inner(), &mut io::sink()).map_err(corrupt)?;
    let source = parsed_path
        .into_source(&extracted_path)
        .map_err(|e| SessionArchiveError::SessionValidation(e.to_string()))?;
    seed_pristine_home_defaults(staged_root)?;
    ensure_staged_tree_ownership(staged_root, owner_policy)?;

    Ok(SessionArchiveImport {
        source,
        relative_path,
        stored_bytes,
        session_sha256,
        logical_image_size_bytes,
    })
}

fn corrupt(error: impl std::fmt::Display) -> SessionArchiveError {
    SessionArchiveError::CorruptArchive(error.to_string())
}

fn map_write_err(error: io::Error) -> SessionArchiveError {
    if error.kind() == io::ErrorKind::FileTooLarge {
        SessionArchiveError::LimitExceeded(format!(
            "compressed session archive exceeds max {MAX_SESSION_ARCHIVE_COMPRESSED_BYTES} bytes"
        ))
    } else {
        SessionArchiveError::Io(error)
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
        if self
            .written
            .checked_add(buf.len() as u64)
            .is_none_or(|next| next > self.max_bytes)
        {
            return Err(io::Error::from(io::ErrorKind::FileTooLarge));
        }
        let n = self.inner.write(buf)?;
        self.hasher.update(
            buf.get(..n)
                .ok_or_else(|| io::Error::other("short write"))?,
        );
        self.written += n as u64;
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}
