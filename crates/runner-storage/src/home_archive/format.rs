//! Versioned format constants, header types, and RAII cleanup guards for sparse-ext4 Home archives.

use std::path::{Path, PathBuf};

use guest_contracts::home_mount::HOME_DRIVE_LAYOUT;
use guest_contracts::session_source::SessionSource;
use runner_types::ids::RunId;
use serde::{Deserialize, Serialize};

/// Current offline Home archive schema version.
pub const HOME_ARCHIVE_VERSION: u32 = 1;
/// Current Home image cache layout version matched by offline archives.
pub const HOME_ARCHIVE_HOME_FORMAT_VERSION: u32 = 4;
/// Fixed Guest/Runner Home drive layout identity embedded in archives.
pub const HOME_ARCHIVE_HOME_LAYOUT: &str = HOME_DRIVE_LAYOUT;
/// Wire Content-Type matching `#57036` R2 object grants.
pub const HOME_ARCHIVE_CONTENT_TYPE: &str = "application/zstd";
/// Entry #0: small self-describing JSON header validated before writing any image bytes.
pub const HOME_ARCHIVE_HEADER_ENTRY: &str = "meta/header.json";
/// Entry #1: PAX 1.0 sparse ext4 Home image ready for direct `HomeImageCache` reuse.
pub const HOME_ARCHIVE_IMAGE_ENTRY: &str = "home.ext4";
/// Canonical Guest sandbox account UID (`user`).
pub const CANONICAL_GUEST_UID: u32 = 1000;
/// Canonical Guest sandbox account GID (`user`).
pub const CANONICAL_GUEST_GID: u32 = 1000;
/// Maximum R2 single-PutObject size (`5 GiB - 5 MiB`, matching `#57036`).
pub const MAX_HOME_ARCHIVE_COMPRESSED_BYTES: u64 = 5 * 1024 * 1024 * 1024 - 5 * 1024 * 1024;
/// Maximum streaming zstd window log (`128 MiB`, matching `r2_cache::archive`).
pub const MAX_HOME_ARCHIVE_ZSTD_WINDOW_LOG: u32 = 27;
/// Maximum JSON bytes accepted for `meta/header.json`.
pub const MAX_HOME_ARCHIVE_HEADER_BYTES: u64 = 64 * 1024;
/// Maximum PAX extended header bytes accepted for `home.ext4`.
pub const MAX_HOME_ARCHIVE_PAX_BYTES: u64 = 4 * 1024;
/// Maximum sparse data segments accepted in `home.ext4`.
pub const MAX_SPARSE_SEGMENTS: usize = 65_536;
/// Maximum logical Home image size accepted by default (`16 GiB`).
pub const DEFAULT_MAX_LOGICAL_BYTES: u64 = 16 * 1024 * 1024 * 1024;
/// Tar framing allowance above `DEFAULT_MAX_LOGICAL_BYTES` (header, PAX, sparse map, trailer).
const DEFAULT_DECOMPRESSED_FRAMING_OVERHEAD_BYTES: u64 = 16 * 1024 * 1024;

/// Which backup form produced the archived ext4 Home image.
///
/// Used on upload to match `#57036`'s `kind` contract (`"full"` vs `"session"`).
/// Download and import treat both forms identically and mount the restored `.ext4` directly.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum HomeBackupKind {
    /// Compacted copy of the full local Home ext4 cache image.
    Full,
    /// Clean sparse ext4 Home containing only the selected validated Session.
    Session,
}

impl HomeBackupKind {
    /// Wire value matching `#57036`'s `backup-kind` metadata contract.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Full => "full",
            Self::Session => "session",
        }
    }
}

/// Zstd compression parameters for archive export.
///
/// Changing these parameters changes compressed bytes without changing the
/// decoded header or restored ext4 image.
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

/// POSIX UID/GID applied when formatting a clean `session`-only ext4 Home image.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HomeOwnerPolicy {
    /// Root and Session file UID inside the formatted ext4 image.
    pub uid: u32,
    /// Root and Session file GID inside the formatted ext4 image.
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

/// Verification metadata for the selected Session in a `session`-only archive.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SessionProof {
    /// Native CLI identity validated via `#57033`.
    pub source: SessionSource,
    /// Home-relative path of the validated Session file.
    pub relative_path: String,
    /// Exact stored byte length (including `.zst` compression for compressed Codex rollouts).
    pub stored_bytes: u64,
    /// Exact decoded byte length verified during source-format parsing.
    pub decoded_bytes: u64,
    /// Lowercase hex SHA-256 of the validated Session bytes.
    pub sha256: String,
}

impl std::fmt::Debug for SessionProof {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionProof")
            .field("framework", &self.source.framework_name())
            .field("stored_bytes", &self.stored_bytes)
            .field("decoded_bytes", &self.decoded_bytes)
            .finish_non_exhaustive()
    }
}

/// Leading archive header (`meta/header.json`), validated before unpacking `home.ext4`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct HomeArchiveHeader {
    /// Archive container format version (`1`).
    pub archive_version: u32,
    /// Fixed Guest/Runner Home drive layout (`home-drive-v1`).
    pub home_layout: String,
    /// Home cache layout version (`4`).
    pub home_format_version: u32,
    /// Backup form (`full` or `session`).
    pub backup_kind: HomeBackupKind,
    /// Producing Run UUID embedded in the archive bytes.
    pub source_run_id: RunId,
    /// Exact logical byte size of `home.ext4` (non-zero multiple of 4096).
    pub logical_image_size_bytes: u64,
    /// Exact non-hole data bytes stored inside sparse `home.ext4`.
    pub stored_image_bytes: u64,
    /// Lowercase hex canonical sparse SHA-256 of `home.ext4`.
    pub image_sha256: String,
    /// Present for `session`-only archives; records the validated Session metadata.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_proof: Option<SessionProof>,
}

/// Summary returned after exporting one compact sparse-ext4 Home archive.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HomeArchiveExport {
    /// Compressed `.tar.zst` archive byte length.
    pub compressed_bytes: u64,
    /// Lowercase hex SHA-256 of the compressed `.tar.zst` archive bytes.
    pub compressed_sha256: String,
    /// Leading archive header embedded in entry #0.
    pub header: HomeArchiveHeader,
}

/// Resource bounds enforced while decoding and unpacking an untrusted archive.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HomeImportLimits {
    /// Maximum compressed `.tar.zst` bytes accepted from the stream.
    pub max_compressed_bytes: u64,
    /// Maximum decompressed tar stream bytes accepted.
    pub max_decompressed_bytes: u64,
    /// Maximum logical `home.ext4` byte size (including sparse holes) accepted.
    pub max_logical_bytes: u64,
    /// Maximum non-hole `home.ext4` payload bytes written to disk.
    pub max_stored_bytes: u64,
}

impl Default for HomeImportLimits {
    fn default() -> Self {
        Self {
            max_compressed_bytes: MAX_HOME_ARCHIVE_COMPRESSED_BYTES,
            max_decompressed_bytes: DEFAULT_MAX_LOGICAL_BYTES
                + DEFAULT_DECOMPRESSED_FRAMING_OVERHEAD_BYTES,
            max_logical_bytes: DEFAULT_MAX_LOGICAL_BYTES,
            max_stored_bytes: DEFAULT_MAX_LOGICAL_BYTES,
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

/// Unlinks a temporary file on drop unless disarmed after atomic publication.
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
