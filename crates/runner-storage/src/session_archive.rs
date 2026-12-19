//! Offline versionless single-Session `.tar.zst` export and cold-Home ext4 restore.

mod archive;
mod ext4;

#[cfg(test)]
mod tests;

use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::{Component, Path, PathBuf};

use guest_contracts::session_source::SessionSource;
use thiserror::Error;

pub use archive::{
    export_ext4_session_archive, import_session_archive_to_ext4_image,
    pack_extracted_session_archive,
};
pub use ext4::extract_ext4_session_files;

/// Wire Content-Type for R2 Session archive object grants.
pub const SESSION_ARCHIVE_CONTENT_TYPE: &str = "application/zstd";
/// Canonical Guest sandbox account UID (`user`).
pub const CANONICAL_GUEST_UID: u32 = 1000;
/// Canonical Guest sandbox account GID (`user`).
pub const CANONICAL_GUEST_GID: u32 = 1000;
/// Maximum R2 single-`PutObject` size (`5 GiB - 5 MiB`).
pub const MAX_SESSION_ARCHIVE_COMPRESSED_BYTES: u64 = 5 * 1024 * 1024 * 1024 - 5 * 1024 * 1024;
/// Maximum streaming zstd window log (`128 MiB`, matching `r2_cache::archive`).
pub const MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG: u32 = 27;
/// Default safety ceiling for a single extracted Session file (`4 GiB`).
pub const DEFAULT_MAX_SESSION_BYTES: u64 = 4 * 1024 * 1024 * 1024;

/// Typed failure outcomes for offline Session archive export and cold-Home ext4 restore.
#[derive(Debug, Error)]
pub enum SessionArchiveError {
    /// Invalid export or import parameters.
    #[error("invalid session archive request: {0}")]
    InvalidInput(String),
    /// Source ext4 superblock or metadata is corrupt, truncated, or unsupported.
    #[error("corrupt or invalid ext4 home image: {0}")]
    CorruptExt4(String),
    /// Source ext4 image requires journal recovery (`INCOMPAT_RECOVER`).
    #[error("dirty ext4 home image journal: {0}")]
    DirtyExt4Journal(String),
    /// Archive framing, zstd stream, or tar entry failed decoding.
    #[error("corrupt session archive: {0}")]
    CorruptArchive(String),
    /// Session path, extraction, or source-format validation failed.
    #[error("session archive validation failed: {0}")]
    SessionValidation(String),
    /// Archive exceeded configured compressed or Session byte limits.
    #[error("session archive exceeded safety limit: {0}")]
    LimitExceeded(String),
    /// Host `mkfs.ext4` command failed or timed out.
    #[error("ext4 tool failed: {0}")]
    ToolError(String),
    /// Local host filesystem I/O failure.
    #[error("session archive I/O error: {0}")]
    Io(#[from] io::Error),
}

/// POSIX UID/GID applied when formatting a cold-equivalent ext4 Home image on restore.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HomeOwnerPolicy {
    /// Owner UID inside the formatted ext4 image.
    pub uid: u32,
    /// Owner GID inside the formatted ext4 image.
    pub gid: u32,
}

impl HomeOwnerPolicy {
    /// Production Guest `user:user` (`1000:1000`) ownership policy.
    pub const CANONICAL_GUEST: Self = Self {
        uid: CANONICAL_GUEST_UID,
        gid: CANONICAL_GUEST_GID,
    };

    /// Ownership matching the current effective process UID/GID (for unprivileged tests).
    #[must_use]
    pub fn current_process() -> Self {
        Self {
            uid: nix::unistd::geteuid().as_raw(),
            gid: nix::unistd::getegid().as_raw(),
        }
    }
}

impl Default for HomeOwnerPolicy {
    fn default() -> Self {
        Self::CANONICAL_GUEST
    }
}

/// Parameters controlling offline Session archive restore and fresh ext4 Home creation.
#[derive(Clone, Debug)]
pub struct SessionImportRequest {
    /// Target logical ext4 image byte size (non-zero multiple of 4096).
    pub target_image_size_bytes: u64,
    /// POSIX UID/GID applied inside the freshly formatted ext4 image.
    pub owner_policy: HomeOwnerPolicy,
    /// Maximum single Session file byte size accepted.
    pub max_session_bytes: u64,
    /// Local private scratch directory for staging before `mkfs.ext4`.
    pub scratch_dir: PathBuf,
}

/// Summary returned after exporting one versionless Session `.tar.zst` archive.
#[derive(Clone, PartialEq, Eq)]
pub struct SessionArchiveExport {
    /// Compressed `.tar.zst` byte length (for R2 `Content-Length`).
    pub compressed_bytes: u64,
    /// Lowercase hex SHA-256 of the compressed `.tar.zst` bytes.
    pub compressed_sha256: String,
    /// Canonical `/home/user`-relative path stored inside the tar archive.
    pub relative_path: String,
    /// Stored Session byte length.
    pub stored_bytes: u64,
    /// Decoded Session byte length verified during source-format validation.
    pub decoded_bytes: u64,
    /// Lowercase hex SHA-256 of the validated Session bytes as stored.
    pub session_sha256: String,
}

impl std::fmt::Debug for SessionArchiveExport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionArchiveExport")
            .field("compressed_bytes", &self.compressed_bytes)
            .field("stored_bytes", &self.stored_bytes)
            .field("decoded_bytes", &self.decoded_bytes)
            .finish_non_exhaustive()
    }
}

/// Summary returned after restoring a Session `.tar.zst` archive into a fresh `home.ext4`.
#[derive(Clone, PartialEq, Eq)]
pub struct SessionArchiveImport {
    /// Native CLI Session identity resolved from the archived canonical path (+ Pi header).
    pub source: SessionSource,
    /// Canonical `/home/user`-relative path restored inside `home.ext4`.
    pub relative_path: String,
    /// Stored Session byte length restored inside `home.ext4`.
    pub stored_bytes: u64,
    /// Lowercase hex SHA-256 of the restored Session bytes as stored.
    pub session_sha256: String,
    /// Logical byte size of the freshly formatted `home.ext4` image.
    pub logical_image_size_bytes: u64,
}

impl std::fmt::Debug for SessionArchiveImport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionArchiveImport")
            .field("framework", &self.source.framework_name())
            .field("stored_bytes", &self.stored_bytes)
            .field("logical_image_size_bytes", &self.logical_image_size_bytes)
            .finish_non_exhaustive()
    }
}

/// Private `0o700` scratch directory removed automatically on drop.
pub struct ScratchDir(tempfile::TempDir);

impl ScratchDir {
    /// Create a new private `0o700` temporary directory inside an absolute normalized `parent`.
    pub fn new_in(parent: &Path, prefix: &str) -> Result<Self, SessionArchiveError> {
        validate_absolute_dir(parent, "scratch_dir")?;
        Ok(Self(
            tempfile::Builder::new()
                .prefix(prefix)
                .permissions(std::fs::Permissions::from_mode(0o700))
                .tempdir_in(parent)?,
        ))
    }

    /// Path to the created private temporary directory.
    #[must_use]
    pub fn path(&self) -> &Path {
        self.0.path()
    }
}

pub(crate) fn validate_absolute_dir(path: &Path, label: &str) -> Result<(), SessionArchiveError> {
    if !path.is_absolute()
        || !path
            .components()
            .all(|c| matches!(c, Component::RootDir | Component::Normal(_)))
    {
        return Err(SessionArchiveError::InvalidInput(format!(
            "{label} must be an absolute normalized directory path"
        )));
    }
    Ok(())
}

pub(crate) struct UnlinkFileOnDrop(Option<PathBuf>);

impl UnlinkFileOnDrop {
    pub(crate) fn new(path: PathBuf) -> Self {
        Self(Some(path))
    }

    pub(crate) fn disarm(&mut self) {
        self.0 = None;
    }
}

impl Drop for UnlinkFileOnDrop {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = std::fs::remove_file(path);
        }
    }
}
