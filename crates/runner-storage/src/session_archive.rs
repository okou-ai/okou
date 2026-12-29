//! Offline versionless single-Session `.tar.zst` export from inactive ext4 Home images.

mod archive;
mod ext4;
mod prune;

#[cfg(test)]
mod tests;

use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;

use thiserror::Error;

pub use archive::pack_extracted_session_archive;
pub use ext4::{MAX_EXTRACTED_SESSION_BYTES, extract_ext4_session_files};

/// Private `0o700` scratch directory removed automatically on drop.
pub type ScratchDir = tempfile::TempDir;

/// Create a private `0o700` temporary directory inside `parent`.
pub fn create_scratch_dir(parent: &Path, prefix: &str) -> io::Result<ScratchDir> {
    tempfile::Builder::new()
        .prefix(prefix)
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir_in(parent)
}

/// Typed failure outcomes for offline Session archive export.
#[derive(Debug, Error)]
pub enum SessionArchiveError {
    /// Corrupt or dirty ext4 image, invalid path, or Session validation failure.
    #[error("invalid session archive or source: {0}")]
    Invalid(String),
    /// Export exceeded configured compressed or extracted Session byte limits.
    #[error("session archive exceeded safety limit: {0}")]
    LimitExceeded(String),
    /// The caller's remaining scratch budget cannot hold this snapshot.
    #[error("session staging capacity unavailable")]
    StagingFull,
    /// Host filesystem I/O error.
    #[error("session archive I/O error: {0}")]
    Io(#[from] io::Error),
}

/// The exact check that failed while opening a selected file in ext4.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SessionOpenReason {
    InvalidPath,
    LookupFailed,
    Missing,
    NotRegular,
    Empty,
    TooLarge,
    OpenFailed,
    MetadataChanged,
}

/// Content-free details of a failed Session file check.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct SessionOpenFailure {
    /// Static role of the selected file, either `main` or `wal`.
    pub file_role: &'static str,
    /// Validation or I/O operation that rejected the file.
    pub reason: SessionOpenReason,
}

/// Preserve the operation separately from the potentially sensitive error detail.
#[derive(Debug, Error)]
#[error("{step}: {source}")]
pub struct SessionExtractionError {
    /// Static operation name, independent of the selected Session or image path.
    pub step: &'static str,
    /// Present only when verifying the main file or its optional sidecar.
    pub open_failure: Option<SessionOpenFailure>,
    /// Original validation, capacity or I/O failure.
    pub source: SessionArchiveError,
}

/// Summary returned after exporting one versionless Session `.tar.zst` archive.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SessionArchiveExport {
    /// Compressed `.tar.zst` byte length (for R2 `Content-Length`).
    pub compressed_bytes: u64,
    /// Lowercase hex SHA-256 of the compressed `.tar.zst` bytes.
    pub compressed_sha256: String,
    /// Canonical `/home/user`-relative path stored inside the tar archive.
    pub relative_path: String,
    /// Stored Session byte length.
    pub stored_bytes: u64,
    /// Lowercase hex SHA-256 of the validated Session bytes as stored.
    pub session_sha256: String,
}
