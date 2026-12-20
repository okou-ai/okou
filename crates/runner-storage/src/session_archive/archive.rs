//! Versionless single-Session `.tar.zst` streaming encoder.

use std::fs::File;
use std::io::{self, Read, Write};
use std::path::Path;
use std::time::UNIX_EPOCH;

use guest_contracts::session_source::{SESSION_BACKUP_MAX_EXTRACTED_BYTES, SessionSource};
use sha2::{Digest, Sha256};

use super::{SessionArchiveError, SessionArchiveExport, create_scratch_dir};

const ZSTD_LEVEL: i32 = 3;
const MAX_USTAR_OCTAL_VALUE: u64 = 0o77_777_777_777;
/// Maximum R2 single-`PutObject` size (`5 GiB - 5 MiB`).
const MAX_COMPRESSED_BYTES: u64 = 5 * 1024 * 1024 * 1024 - 5 * 1024 * 1024;

/// Validate an extracted Session directory via `SessionSource::copy_to` and stream into `.tar.zst`.
pub fn pack_extracted_session_archive<W: Write>(
    extracted_home: &Path,
    selected_session: &SessionSource,
    scratch_dir: &Path,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    pack_extracted_session_archive_with_limits(
        extracted_home,
        selected_session,
        scratch_dir,
        writer,
        SESSION_BACKUP_MAX_EXTRACTED_BYTES,
        MAX_COMPRESSED_BYTES,
    )
}

pub(super) fn pack_extracted_session_archive_with_limits<W: Write>(
    extracted_home: &Path,
    selected_session: &SessionSource,
    scratch_dir: &Path,
    writer: W,
    max_extracted_bytes: u64,
    max_compressed_bytes: u64,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    let verify_dir = create_scratch_dir(scratch_dir, ".session-verify-")?;
    let copy = selected_session
        .copy_to(extracted_home, verify_dir.path())
        .map_err(|e| {
            SessionArchiveError::Invalid(format!(
                "selected {} session failed validation: {e}",
                selected_session.framework_name()
            ))
        })?;
    if copy.bytes > max_extracted_bytes {
        return Err(SessionArchiveError::LimitExceeded(format!(
            "validated session ({} bytes) exceeds max {max_extracted_bytes} bytes",
            copy.bytes
        )));
    }
    let relative_path = copy
        .relative_path
        .to_str()
        .ok_or_else(|| SessionArchiveError::Invalid("session path is not UTF-8".into()))?
        .to_owned();

    let staged_file = File::open(copy.home.path().join(&copy.relative_path))?;
    let mtime_secs = staged_file
        .metadata()?
        .modified()
        .ok()
        .and_then(|ts| ts.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs())
        .min(MAX_USTAR_OCTAL_VALUE);

    let counting = BoundedHashingWriter::new(writer, max_compressed_bytes);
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
    hdr.set_size(copy.bytes);

    if needs_pax_path {
        builder
            .append_pax_extensions([("path", relative_path.as_bytes())])
            .map_err(|err| map_write_err(err, max_compressed_bytes))?;
    }
    hdr.set_cksum();

    builder
        .append(&hdr, &mut staged_file.take(copy.bytes))
        .map_err(|err| map_write_err(err, max_compressed_bytes))?;
    let counting = builder
        .into_inner()
        .map_err(|err| map_write_err(err, max_compressed_bytes))?
        .finish()
        .map_err(|err| map_write_err(err, max_compressed_bytes))?;
    let (mut inner_writer, compressed_bytes, compressed_sha256) = counting.finish();
    inner_writer.flush()?;

    Ok(SessionArchiveExport {
        compressed_bytes,
        compressed_sha256,
        relative_path,
        stored_bytes: copy.bytes,
        session_sha256: hex::encode(copy.sha256),
    })
}

fn map_write_err(error: io::Error, max_compressed_bytes: u64) -> SessionArchiveError {
    if error.kind() == io::ErrorKind::FileTooLarge {
        SessionArchiveError::LimitExceeded(format!(
            "compressed session archive exceeds max {max_compressed_bytes} bytes"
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
                .ok_or_else(|| io::Error::other("write exceeded buffer length"))?,
        );
        self.written += n as u64;
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}
