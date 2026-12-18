//! Offline sanitized Home archive export, validation, and atomic import (`#57037`).
//!
//! Produces and consumes self-describing, versioned `.tar.zst` Home archives in
//! two sanitized forms:
//! - [`HomeBackupKind::Full`]: complete sanitized Home tree with sparse-file preservation
//!   and offline proofs for all discovered CLI Sessions across Claude Code, Codex, Pi, and
//!   Antigravity.
//! - [`HomeBackupKind::Session`]: clean Home carrying only the selected validated Session
//!   and its ancestor directories.
//!
//! Offline ext4 reads use a pure-Rust, read-only ext4 reader without kernel loop mounts
//! or `debugfs -w`. Unpack validates every path, link, entry type, ownership, sparse map,
//! canonical rolling digest, and `#57033` Session source-format proof before publishing
//! atomically to an ext4 image or clean directory.

mod export;
mod ext4;
mod format;
mod import;
mod policy;
mod sparse;

#[cfg(test)]
mod tests;

use runner_types::ids::RunId;
use thiserror::Error;

pub use export::{HomeExportRequest, export_directory_home_archive, export_ext4_home_archive};
pub use format::{
    ArchiveEncoding, CANONICAL_GUEST_GID, CANONICAL_GUEST_UID, DEFAULT_MAX_LOGICAL_BYTES,
    ExportExclusions, HOME_ARCHIVE_CONTENT_TYPE, HOME_ARCHIVE_HEADER_ENTRY,
    HOME_ARCHIVE_HOME_FORMAT_VERSION, HOME_ARCHIVE_HOME_LAYOUT, HOME_ARCHIVE_MANIFEST_ENTRY,
    HOME_ARCHIVE_PAYLOAD_PREFIX, HOME_ARCHIVE_VERSION, HomeArchiveExport, HomeArchiveHeader,
    HomeArchiveManifest, HomeBackupKind, HomeImportLimits, HomeOwnerPolicy,
    MAX_HOME_ARCHIVE_COMPRESSED_BYTES, MAX_HOME_ARCHIVE_ENTRIES, MAX_HOME_ARCHIVE_HEADER_BYTES,
    MAX_HOME_ARCHIVE_MANIFEST_BYTES, MAX_HOME_ARCHIVE_ZSTD_WINDOW_LOG, MAX_SPARSE_SEGMENTS,
    SessionProof, SessionSidecarProof, ValidatedHomeImport,
};
pub use import::{
    HomeImportRequest, import_home_archive_to_clean_dir, import_home_archive_to_ext4_image,
    import_home_archive_to_staged_home, publish_staged_home_to_clean_dir,
    publish_staged_home_to_ext4_image,
};

/// Typed failure outcomes for offline Home archive export and import.
#[derive(Debug, Error)]
pub enum HomeArchiveError {
    /// Caller supplied invalid export or import parameters.
    #[error("invalid home archive request: {0}")]
    InvalidInput(String),
    /// Source ext4 image is malformed, truncated, failed checksum, or uses unsupported features.
    #[error("corrupt or unsupported ext4 home image: {0}")]
    CorruptExt4(String),
    /// Source ext4 image has uncheckpointed JBD2 journal transactions or requires recovery.
    #[error("dirty ext4 home image journal: {0}")]
    DirtyExt4Journal(String),
    /// Archive or source contains a traversal, non-canonical, empty, or duplicate path.
    #[error("invalid home archive path: {0}")]
    InvalidPath(String),
    /// Archive contains or links into a forbidden managed credential, runtime, or bookkeeping path.
    #[error("forbidden managed path in home archive: {0}")]
    ForbiddenPath(String),
    /// Symlink or hardlink escapes the Home root or violates backup-kind link rules.
    #[error("invalid link in home archive: {0}")]
    InvalidLink(String),
    /// Entry UID/GID does not match the required Home ownership policy.
    #[error(
        "ownership mismatch on {path}: expected {expected_uid}:{expected_gid}, got {actual_uid}:{actual_gid}"
    )]
    OwnershipMismatch {
        /// Home-relative path where ownership did not match.
        path: String,
        /// Required UID.
        expected_uid: u32,
        /// Required GID.
        expected_gid: u32,
        /// Observed UID.
        actual_uid: u32,
        /// Observed GID.
        actual_gid: u32,
    },
    /// Entry uses an unsupported file type, forbidden mode bits, or unsupported PAX/ext4 metadata.
    #[error("unsupported home archive entry: {0}")]
    UnsupportedEntry(String),
    /// Archive container version, Home layout, or Home format version is incompatible.
    #[error("incompatible home archive format: {0}")]
    IncompatibleArchive(String),
    /// Embedded `sourceRunId` does not match the expected predecessor Run ID.
    #[error("home archive sourceRunId mismatch: expected {expected}, got {actual}")]
    SourceRunMismatch {
        /// Expected predecessor Run ID.
        expected: RunId,
        /// Actual Run ID embedded in the archive.
        actual: RunId,
    },
    /// Embedded `backupKind` does not match the caller's expected backup kind.
    #[error("home archive backup kind mismatch: expected {expected:?}, got {actual:?}")]
    BackupKindMismatch {
        /// Expected backup kind.
        expected: HomeBackupKind,
        /// Actual backup kind embedded in the archive.
        actual: HomeBackupKind,
    },
    /// Archive framing, compression, sparse map, entry digest, or trailer failed validation.
    #[error("corrupt home archive: {0}")]
    CorruptArchive(String),
    /// Offline `#57033` Session source-format validation or proof verification failed.
    #[error("home archive session validation failed: {0}")]
    SessionValidation(String),
    /// Untrusted archive exceeded configured byte, entry, or size bounds.
    #[error("home archive exceeded safety limit: {0}")]
    LimitExceeded(String),
    /// Offline ext4 image generation (`mkfs.ext4 -d`) failed or timed out.
    #[error("offline ext4 formatting failed: {0}")]
    FormatTool(String),
    /// Local host filesystem I/O failure.
    #[error("home archive I/O error: {0}")]
    Io(String),
    /// Internal invariant error.
    #[error("internal home archive error: {0}")]
    Internal(String),
}
