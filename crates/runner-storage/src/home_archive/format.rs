//! Versioned format types, proof envelopes, and canonical entry hashing for offline Home archives.

use std::path::PathBuf;

use guest_contracts::home_mount::HOME_DRIVE_LAYOUT;
use guest_contracts::session_source::SessionSource;
use runner_types::ids::RunId;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

/// Current offline Home archive schema version.
pub const HOME_ARCHIVE_VERSION: u32 = 1;
/// Current Home image cache layout version matched by offline archives.
pub const HOME_ARCHIVE_HOME_FORMAT_VERSION: u32 = 4;
/// Fixed Guest/Runner Home drive layout identity embedded in archives.
pub const HOME_ARCHIVE_HOME_LAYOUT: &str = HOME_DRIVE_LAYOUT;
/// Wire Content-Type matching `#57036` R2 object grants.
pub const HOME_ARCHIVE_CONTENT_TYPE: &str = "application/zstd";
/// First tar entry: small self-describing header validated before payload extraction.
pub const HOME_ARCHIVE_HEADER_ENTRY: &str = "meta/header.json";
/// Final tar entry: full verification manifest validated after all payload entries.
pub const HOME_ARCHIVE_MANIFEST_ENTRY: &str = "meta/manifest.json";
/// Prefix isolating archived Home entries from archive metadata.
pub const HOME_ARCHIVE_PAYLOAD_PREFIX: &str = "home/";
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
/// Maximum JSON bytes accepted for `meta/manifest.json`.
pub const MAX_HOME_ARCHIVE_MANIFEST_BYTES: u64 = 16 * 1024 * 1024;
/// Maximum total entries accepted inside one Home archive.
pub const MAX_HOME_ARCHIVE_ENTRIES: u64 = 250_000;
/// Maximum sparse data segments accepted in a single PAX 1.0 sparse entry.
pub const MAX_SPARSE_SEGMENTS: usize = 65_536;
/// Maximum logical Home image size accepted by default (`16 GiB`).
pub const DEFAULT_MAX_LOGICAL_BYTES: u64 = 16 * 1024 * 1024 * 1024;

/// Which sanitized backup form an archive carries.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum HomeBackupKind {
    /// Complete sanitized Home tree including user files and multi-CLI histories.
    Full,
    /// Clean Home containing only the selected Session and verification metadata.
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
/// decoded header, manifest, Sessions, or Home files.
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

/// Required ownership policy for archived and imported Home entries.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HomeOwnerPolicy {
    /// Required POSIX UID for every archived/imported Home entry.
    pub uid: u32,
    /// Required POSIX GID for every archived/imported Home entry.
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

/// Leading archive header (`meta/header.json`), verified before any payload writes.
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
    /// Logical byte size of the source ext4 image (non-zero multiple of 1 MiB).
    pub logical_image_size_bytes: u64,
}

/// Digest and stored size of an explicit Session sidecar file, when present in the archive.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SessionSidecarProof {
    /// Home-relative path of the sidecar file.
    pub relative_path: String,
    /// Stored byte length in the archive.
    pub stored_bytes: u64,
    /// Lowercase hex SHA-256 of the stored sidecar bytes.
    pub sha256: String,
}

/// Offline verification proof for one validated CLI Session inside the archive.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SessionProof {
    /// Native CLI identity for source-format validation across CLI switches.
    pub source: SessionSource,
    /// Home-relative path of the primary Session file.
    pub relative_path: String,
    /// Exact stored byte length (including `.zst` compression for compressed Codex rollouts).
    pub stored_bytes: u64,
    /// Exact decoded byte length verified during source-format parsing.
    pub decoded_bytes: u64,
    /// Lowercase hex SHA-256 of the stored primary Session bytes.
    pub sha256: String,
    /// Any additional Session sidecar files archived alongside the primary file.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub sidecars: Vec<SessionSidecarProof>,
}

impl std::fmt::Debug for SessionProof {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionProof")
            .field("framework", &self.source.framework_name())
            .field("stored_bytes", &self.stored_bytes)
            .field("decoded_bytes", &self.decoded_bytes)
            .field("sidecar_count", &self.sidecars.len())
            .finish_non_exhaustive()
    }
}

/// Final archive manifest (`meta/manifest.json`), verified after payload extraction completes.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct HomeArchiveManifest {
    /// Archive container format version (must match [`HomeArchiveHeader::archive_version`]).
    pub archive_version: u32,
    /// Fixed Guest/Runner Home drive layout (must match header).
    pub home_layout: String,
    /// Home cache layout version (must match header).
    pub home_format_version: u32,
    /// Backup form (must match header).
    pub backup_kind: HomeBackupKind,
    /// Producing Run UUID (must match header).
    pub source_run_id: RunId,
    /// Logical byte size of the source ext4 image (must match header).
    pub logical_image_size_bytes: u64,
    /// Exact number of `home/...` entries archived.
    pub entry_count: u64,
    /// Sum of logical file sizes across archived regular and sparse files.
    pub total_logical_bytes: u64,
    /// Sum of stored payload bytes across archived regular and sparse files.
    pub total_stored_bytes: u64,
    /// Rolling SHA-256 digest over all canonical `home/...` entry records in order.
    pub entries_sha256: String,
    /// Verified CLI Sessions present in this archive.
    pub sessions: Vec<SessionProof>,
}

impl HomeArchiveManifest {
    /// Verify that manifest identity fields match the leading archive header.
    #[must_use]
    pub fn matches_header(&self, header: &HomeArchiveHeader) -> bool {
        self.archive_version == header.archive_version
            && self.home_layout == header.home_layout
            && self.home_format_version == header.home_format_version
            && self.backup_kind == header.backup_kind
            && self.source_run_id == header.source_run_id
            && self.logical_image_size_bytes == header.logical_image_size_bytes
    }
}

/// Summary returned after exporting one sanitized Home archive.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HomeArchiveExport {
    /// Compressed `.tar.zst` archive byte length.
    pub compressed_bytes: u64,
    /// Lowercase hex SHA-256 of the compressed `.tar.zst` archive bytes.
    pub compressed_sha256: String,
    /// Leading archive header embedded in entry #0.
    pub header: HomeArchiveHeader,
    /// Final verification manifest embedded in the closing entry.
    pub manifest: HomeArchiveManifest,
}

/// Resource bounds enforced while decoding and validating an untrusted archive.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HomeImportLimits {
    /// Maximum compressed `.tar.zst` bytes accepted from the stream.
    pub max_compressed_bytes: u64,
    /// Maximum decompressed tar stream bytes accepted.
    pub max_decompressed_bytes: u64,
    /// Maximum cumulative logical file bytes (including sparse holes) accepted.
    pub max_logical_bytes: u64,
    /// Maximum cumulative allocated payload bytes written to staging.
    pub max_stored_bytes: u64,
    /// Maximum number of `home/...` entries accepted.
    pub max_entries: u64,
}

impl Default for HomeImportLimits {
    fn default() -> Self {
        Self {
            max_compressed_bytes: MAX_HOME_ARCHIVE_COMPRESSED_BYTES,
            max_decompressed_bytes: DEFAULT_MAX_LOGICAL_BYTES,
            max_logical_bytes: DEFAULT_MAX_LOGICAL_BYTES,
            max_stored_bytes: MAX_HOME_ARCHIVE_COMPRESSED_BYTES,
            max_entries: MAX_HOME_ARCHIVE_ENTRIES,
        }
    }
}

/// Verified offline Home import staged in a private temporary directory.
///
/// Dropping this value deletes the staging directory and leaves no partial Home.
pub struct ValidatedHomeImport {
    pub(crate) staged_home: CleanupTempDir,
    /// Verified leading header.
    pub header: HomeArchiveHeader,
    /// Verified closing manifest including all validated Session proofs.
    pub manifest: HomeArchiveManifest,
}

impl ValidatedHomeImport {
    /// Path to the private verified clean-Home staging directory.
    #[must_use]
    pub fn staged_root(&self) -> &std::path::Path {
        self.staged_home.path()
    }
}

/// Private temporary directory that restores owner write/exec bits on read-only
/// subdirectories before removal so cleanup cannot leave stranded trees.
pub(crate) struct CleanupTempDir(Option<tempfile::TempDir>);

impl CleanupTempDir {
    pub(crate) fn new_in(parent: &std::path::Path) -> std::io::Result<Self> {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::Builder::new()
            .permissions(std::fs::Permissions::from_mode(0o700))
            .tempdir_in(parent)?;
        Ok(Self(Some(dir)))
    }

    pub(crate) fn path(&self) -> &std::path::Path {
        self.0
            .as_ref()
            .map(tempfile::TempDir::path)
            .unwrap_or_else(|| std::path::Path::new(""))
    }

    pub(crate) fn disarm(&mut self) {
        if let Some(dir) = self.0.take() {
            let _ = dir.keep();
        }
    }
}

impl Drop for CleanupTempDir {
    fn drop(&mut self) {
        if let Some(dir) = self.0.take() {
            make_dirs_writable_best_effort(dir.path());
            let _ = dir.close();
        }
    }
}

fn make_dirs_writable_best_effort(root: &std::path::Path) {
    use std::os::unix::fs::PermissionsExt;
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let Ok(meta) = std::fs::symlink_metadata(&dir) else {
            continue;
        };
        if !meta.file_type().is_dir() {
            continue;
        }
        let mode = meta.permissions().mode() & 0o7777;
        if mode & 0o700 != 0o700 {
            let _ = std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(mode | 0o700));
        }
        let Ok(entries) = std::fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if entry.file_type().is_ok_and(|file_type| file_type.is_dir()) {
                stack.push(path);
            }
        }
    }
}

/// Canonical entry kind tag hashed into [`EntriesHasher`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub(crate) enum CanonicalEntryKind {
    Directory = 1,
    Regular = 2,
    SparseRegular = 3,
    Symlink = 4,
    Hardlink = 5,
}

/// Canonical per-entry metadata hashed identically on export and import.
pub(crate) struct CanonicalEntryRecord<'a> {
    pub(crate) path: &'a [u8],
    pub(crate) kind: CanonicalEntryKind,
    pub(crate) mode: u32,
    pub(crate) uid: u32,
    pub(crate) gid: u32,
    pub(crate) mtime_secs: i64,
    pub(crate) mtime_nanos: u32,
    pub(crate) logical_size: u64,
    pub(crate) stored_size: u64,
    pub(crate) content_or_target: &'a [u8],
}

/// Streaming rolling digest over all archived `home/...` entries in archive order.
pub(crate) struct EntriesHasher {
    hasher: Sha256,
    pub(crate) entry_count: u64,
    pub(crate) total_logical_bytes: u64,
    pub(crate) total_stored_bytes: u64,
}

impl EntriesHasher {
    pub(crate) fn new() -> Self {
        let mut hasher = Sha256::new();
        hasher.update(b"okou-home-archive-entries-v1\0");
        Self {
            hasher,
            entry_count: 0,
            total_logical_bytes: 0,
            total_stored_bytes: 0,
        }
    }

    pub(crate) fn update(&mut self, record: &CanonicalEntryRecord<'_>) -> Result<(), &'static str> {
        self.entry_count = self
            .entry_count
            .checked_add(1)
            .ok_or("archive entry count overflow")?;
        self.total_logical_bytes = self
            .total_logical_bytes
            .checked_add(record.logical_size)
            .ok_or("archive logical size overflow")?;
        self.total_stored_bytes = self
            .total_stored_bytes
            .checked_add(record.stored_size)
            .ok_or("archive stored size overflow")?;

        self.hasher.update([record.kind as u8]);
        self.hasher.update((record.path.len() as u64).to_le_bytes());
        self.hasher.update(record.path);
        self.hasher.update(record.mode.to_le_bytes());
        self.hasher.update(record.uid.to_le_bytes());
        self.hasher.update(record.gid.to_le_bytes());
        self.hasher.update(record.mtime_secs.to_le_bytes());
        self.hasher.update(record.mtime_nanos.to_le_bytes());
        self.hasher.update(record.logical_size.to_le_bytes());
        self.hasher.update(record.stored_size.to_le_bytes());
        self.hasher
            .update((record.content_or_target.len() as u64).to_le_bytes());
        self.hasher.update(record.content_or_target);
        Ok(())
    }

    pub(crate) fn finalize_hex(self) -> String {
        hex::encode(self.hasher.finalize())
    }
}

/// Optional caller-supplied mount exclusions for offline export.
#[derive(Clone, Debug, Default)]
pub struct ExportExclusions {
    /// Home-relative or `/home/user/...` paths to omit as unrelated mounts.
    pub excluded_mounts: Vec<PathBuf>,
}
