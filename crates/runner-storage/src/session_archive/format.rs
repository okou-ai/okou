//! Constants, request/result structs, and RAII cleanup guards for versionless Session archives.

use std::path::{Path, PathBuf};

use guest_contracts::session_source::SessionSource;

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

/// Zstd compression parameters for Session archive export.
///
/// Changing these parameters changes compressed bytes without changing the
/// decoded Session file or restored ext4 image.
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

/// Private `0o700` temporary directory removed automatically on drop.
pub(crate) struct CleanupTempDir(Option<tempfile::TempDir>);

impl CleanupTempDir {
    pub(crate) fn new_in(parent: &Path) -> std::io::Result<Self> {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::Builder::new()
            .permissions(std::fs::Permissions::from_mode(0o700))
            .tempdir_in(parent)?;
        Ok(Self(Some(dir)))
    }

    pub(crate) fn path(&self) -> &Path {
        self.0
            .as_ref()
            .map(tempfile::TempDir::path)
            .unwrap_or_else(|| Path::new(""))
    }
}

impl Drop for CleanupTempDir {
    fn drop(&mut self) {
        if let Some(dir) = self.0.take() {
            let _ = dir.close();
        }
    }
}

/// RAII unlink guard for staging files that have not yet been published atomically.
pub(crate) struct UnlinkFileOnDrop {
    path: Option<PathBuf>,
}

impl UnlinkFileOnDrop {
    pub(crate) fn new(path: PathBuf) -> Self {
        Self { path: Some(path) }
    }

    pub(crate) fn disarm(&mut self) {
        self.path = None;
    }
}

impl Drop for UnlinkFileOnDrop {
    fn drop(&mut self) {
        if let Some(path) = self.path.take() {
            let _ = std::fs::remove_file(path);
        }
    }
}
