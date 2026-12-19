//! Offline versionless single-Session `.tar.zst` export, validation, and cold-Home ext4 restore.
//!
//! Each archive is a single-frame `.tar.zst` containing one validated native CLI Session file
//! at its canonical `/home/user`-relative path (preserving `mtime`).
//!
//! - **Export:** reads only the selected Session file (plus optional Antigravity SQLite sidecars)
//!   from an inactive ext4 image via pure-Rust read-only [`ext4_view`], validates and consolidates
//!   it via shared `guest_contracts::session_source::SessionSource::copy_to`, and streams that
//!   single file into `.tar.zst`.
//! - **Import:** stream-decompresses and parses the bounded 1-file `.tar.zst` via `tar::Archive`,
//!   infers and re-validates the Session via `SessionSource::copy_to`, seeds
//!   `guest_contracts::home_mount::HOME_DEFAULTS` and an empty `workspace/`, formats a fresh
//!   sparse `home.ext4` via `mkfs.ext4 -d` at the caller-selected disk size, and publishes it
//!   atomically.

mod archive;
mod ext4;

#[cfg(test)]
mod tests;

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
/// Maximum PAX extended header bytes accepted for a long Session path or >8 GiB size.
pub const MAX_SESSION_ARCHIVE_PAX_BYTES: u64 = 4 * 1024;
/// Default safety ceiling for a single extracted Session file (`4 GiB`).
pub const DEFAULT_MAX_SESSION_BYTES: u64 = 4 * 1024 * 1024 * 1024;
/// Tar framing headroom above `DEFAULT_MAX_SESSION_BYTES` (optional PAX, header, padding, trailer).
const DEFAULT_DECOMPRESSED_FRAMING_OVERHEAD_BYTES: u64 = 16 * 1024 * 1024;

/// Typed failure outcomes for offline Session archive export and cold-Home ext4 restore.
#[derive(Debug, Error)]
pub enum SessionArchiveError {
    /// Caller supplied invalid export or import parameters.
    #[error("invalid session archive request: {0}")]
    InvalidInput(String),
    /// Source or materialized ext4 superblock/metadata is corrupt, truncated, or unsupported.
    #[error("corrupt or invalid ext4 home image: {0}")]
    CorruptExt4(String),
    /// Source ext4 image requires journal recovery (`INCOMPAT_RECOVER`).
    #[error("dirty ext4 home image journal: {0}")]
    DirtyExt4Journal(String),
    /// Archive framing, zstd stream, tar header, PAX extension, or trailer failed validation.
    #[error("corrupt session archive: {0}")]
    CorruptArchive(String),
    /// Session path, extraction, or source-format validation failed.
    #[error("session archive validation failed: {0}")]
    SessionValidation(String),
    /// Archive exceeded configured compressed, decompressed, or Session byte limits.
    #[error("session archive exceeded safety limit: {0}")]
    LimitExceeded(String),
    /// Host `mkfs.ext4` command failed or timed out.
    #[error("ext4 tool failed: {0}")]
    ToolError(String),
    /// Local host filesystem I/O failure.
    #[error("session archive I/O error: {0}")]
    Io(String),
}

/// Zstd compression parameters for Session archive export.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ArchiveEncoding {
    /// Zstd compression level (for example `1`..=`19`; default `3`).
    pub zstd_level: i32,
    /// Multi-threaded zstd worker count (`0` or `1` disables worker threads).
    pub zstd_workers: u32,
}

impl Default for ArchiveEncoding {
    fn default() -> Self {
        let workers = std::thread::available_parallelism()
            .map(|n| n.get().min(4) as u32)
            .unwrap_or(2);
        Self {
            zstd_level: 3,
            zstd_workers: workers,
        }
    }
}

/// POSIX UID/GID applied when formatting a cold-equivalent ext4 Home image on restore.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HomeOwnerPolicy {
    /// Root, `workspace`, shell defaults, and Session file UID inside the formatted ext4 image.
    pub uid: u32,
    /// Root, `workspace`, shell defaults, and Session file GID inside the formatted ext4 image.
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

/// Resource bounds enforced while decoding an untrusted Session `.tar.zst` archive.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SessionArchiveLimits {
    /// Maximum compressed `.tar.zst` bytes accepted from the stream.
    pub max_compressed_bytes: u64,
    /// Maximum decompressed tar stream bytes accepted.
    pub max_decompressed_bytes: u64,
    /// Maximum single Session file byte size accepted.
    pub max_session_bytes: u64,
}

impl Default for SessionArchiveLimits {
    fn default() -> Self {
        Self {
            max_compressed_bytes: MAX_SESSION_ARCHIVE_COMPRESSED_BYTES,
            max_decompressed_bytes: DEFAULT_MAX_SESSION_BYTES
                + DEFAULT_DECOMPRESSED_FRAMING_OVERHEAD_BYTES,
            max_session_bytes: DEFAULT_MAX_SESSION_BYTES,
        }
    }
}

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

/// Parameters controlling offline Session archive validation and fresh ext4 Home creation.
#[derive(Clone)]
pub struct SessionImportRequest {
    /// Target logical ext4 image byte size (non-zero multiple of 4096; decoupled from source Home size).
    pub target_image_size_bytes: u64,
    /// POSIX UID/GID applied inside the freshly formatted ext4 image (`1000:1000` in production).
    pub owner_policy: HomeOwnerPolicy,
    /// Resource limits enforced while decoding an untrusted `.tar.zst` stream.
    pub limits: SessionArchiveLimits,
    /// Local private scratch directory for extraction and Session validation staging.
    pub scratch_dir: PathBuf,
}

impl std::fmt::Debug for SessionImportRequest {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionImportRequest")
            .field("target_image_size_bytes", &self.target_image_size_bytes)
            .field("owner_policy", &self.owner_policy)
            .field("limits", &self.limits)
            .finish_non_exhaustive()
    }
}

/// Summary returned after exporting one versionless Session `.tar.zst` archive.
#[derive(Clone, PartialEq, Eq)]
pub struct SessionArchiveExport {
    /// Compressed `.tar.zst` byte length (for R2 `Content-Length`).
    pub compressed_bytes: u64,
    /// Lowercase hex SHA-256 of the compressed `.tar.zst` bytes (for R2 `x-amz-checksum-sha256`).
    pub compressed_sha256: String,
    /// Canonical `/home/user`-relative path stored inside the tar archive.
    pub relative_path: String,
    /// Exact stored Session byte length (including `.zst` compression for compressed Codex rollouts).
    pub stored_bytes: u64,
    /// Exact decoded Session byte length verified during source-format validation.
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

/// Summary returned after validating a Session `.tar.zst` archive and formatting a fresh `home.ext4`.
#[derive(Clone, PartialEq, Eq)]
pub struct SessionArchiveImport {
    /// Native CLI Session identity inferred from the archive and validated via `SessionSource::copy_to`.
    pub source: SessionSource,
    /// Canonical `/home/user`-relative path restored inside `home.ext4`.
    pub relative_path: String,
    /// Exact stored Session byte length restored inside `home.ext4`.
    pub stored_bytes: u64,
    /// Exact decoded Session byte length verified during source-format validation.
    pub decoded_bytes: u64,
    /// Lowercase hex SHA-256 of the validated Session bytes as stored.
    pub session_sha256: String,
    /// Logical byte size of the freshly formatted `home.ext4` image.
    pub logical_image_size_bytes: u64,
}

impl std::fmt::Debug for SessionArchiveImport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionArchiveImport")
            .field("framework", &self.source.framework_name())
            .field("stored_bytes", &self.stored_bytes)
            .field("decoded_bytes", &self.decoded_bytes)
            .field("logical_image_size_bytes", &self.logical_image_size_bytes)
            .finish_non_exhaustive()
    }
}

pub(crate) fn validate_absolute_dir_arg(
    path: &Path,
    label: &str,
) -> Result<(), SessionArchiveError> {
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

pub(crate) fn private_tempdir_in(
    parent: &Path,
    label: &str,
) -> Result<tempfile::TempDir, SessionArchiveError> {
    use std::os::unix::fs::PermissionsExt;
    tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir_in(parent)
        .map_err(|error| SessionArchiveError::Io(format!("create {label}: {error}")))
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
