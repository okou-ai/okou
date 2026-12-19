//! Offline versionless single-Session `.tar.zst` export and cold-Home ext4 restore.

mod archive;
mod ext4;

#[cfg(test)]
mod tests;

use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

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

/// Private `0o700` scratch directory removed automatically on drop.
pub type ScratchDir = tempfile::TempDir;

/// Create a private `0o700` temporary directory inside `parent`.
pub fn create_scratch_dir(parent: &Path, prefix: &str) -> io::Result<ScratchDir> {
    tempfile::Builder::new()
        .prefix(prefix)
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir_in(parent)
}

/// Typed failure outcomes for offline Session archive export and cold-Home ext4 restore.
#[derive(Debug, Error)]
pub enum SessionArchiveError {
    /// Invalid request, corrupt/dirty ext4 image, corrupt archive, or session validation failure.
    #[error("invalid session archive or source: {0}")]
    Invalid(String),
    /// Archive exceeded configured compressed or Session byte limits.
    #[error("session archive exceeded safety limit: {0}")]
    LimitExceeded(String),
    /// Host filesystem I/O or `mkfs.ext4` tool failure.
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

/// Summary returned after restoring a Session `.tar.zst` archive into a fresh `home.ext4`.
#[derive(Clone, Debug, PartialEq, Eq)]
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
