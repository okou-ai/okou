//! Offline compact sparse-ext4 Home archive export, validation, and atomic import (`#57037`).
//!
//! Both backup forms produce the exact same versioned, single-frame 2-entry `.tar.zst`
//! archive (`meta/header.json` + PAX 1.0 sparse `home.ext4`):
//! - [`HomeBackupKind::Full`]: compacts an inactive local ext4 Home image via unprivileged
//!   read-only `e2image -ra` (turning deleted and unallocated ext4 blocks into sparse holes)
//!   and streams only `SEEK_DATA` extents with zstd compression.
//! - [`HomeBackupKind::Session`]: extracts and validates the selected Session via shared
//!   `#57033` handling (from either a quiescent directory or an inactive ext4 image via
//!   read-only `debugfs`), formats a clean sparse ext4 image via `mkfs.ext4 -d`, and packs
//!   it into the same 2-entry archive.
//!
//! Import treats `full` and `session` archives identically, streaming the verified sparse
//! `home.ext4` image directly to disk without `mkfs.ext4 -d` so the restored image is
//! immediately usable by `HomeImageCache` and Firecracker.

mod export;
mod format;
mod import;
mod sparse;
mod tools;

#[cfg(test)]
mod tests;

use runner_types::ids::RunId;
use thiserror::Error;

pub use export::{
    HomeExportRequest, export_ext4_home_archive, export_session_directory_home_archive,
};
pub use format::{
    ArchiveEncoding, CANONICAL_GUEST_GID, CANONICAL_GUEST_UID, DEFAULT_MAX_LOGICAL_BYTES,
    HOME_ARCHIVE_CONTENT_TYPE, HOME_ARCHIVE_HEADER_ENTRY, HOME_ARCHIVE_HOME_FORMAT_VERSION,
    HOME_ARCHIVE_HOME_LAYOUT, HOME_ARCHIVE_IMAGE_ENTRY, HOME_ARCHIVE_VERSION, HomeArchiveExport,
    HomeArchiveHeader, HomeBackupKind, HomeImportLimits, HomeOwnerPolicy,
    MAX_HOME_ARCHIVE_COMPRESSED_BYTES, MAX_HOME_ARCHIVE_HEADER_BYTES, MAX_HOME_ARCHIVE_PAX_BYTES,
    MAX_HOME_ARCHIVE_ZSTD_WINDOW_LOG, MAX_SPARSE_SEGMENTS, SessionProof,
};
pub use import::{HomeImportRequest, import_home_archive_to_ext4_image};

/// Typed failure outcomes for offline compact ext4 Home archive export and import.
#[derive(Debug, Error)]
pub enum HomeArchiveError {
    /// Caller supplied invalid export or import parameters.
    #[error("invalid home archive request: {0}")]
    InvalidInput(String),
    /// Source or restored ext4 superblock is corrupt, truncated, or failed checksum validation.
    #[error("corrupt or invalid ext4 home image: {0}")]
    CorruptExt4(String),
    /// Source ext4 image requires journal recovery (`INCOMPAT_RECOVER`).
    #[error("dirty ext4 home image journal: {0}")]
    DirtyExt4Journal(String),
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
    /// Archive logical ext4 image size does not match the caller's required image size.
    #[error(
        "home archive logical image size mismatch: expected {expected} bytes, got {actual} bytes"
    )]
    ImageSizeMismatch {
        /// Expected logical ext4 image byte size.
        expected: u64,
        /// Actual logical ext4 image byte size declared in the archive.
        actual: u64,
    },
    /// Archive framing, zstd stream, sparse map, digest, or trailer failed validation.
    #[error("corrupt home archive: {0}")]
    CorruptArchive(String),
    /// Selected `#57033` Session extraction or source-format validation failed.
    #[error("home archive session validation failed: {0}")]
    SessionValidation(String),
    /// Archive exceeded configured compressed, decompressed, logical, or stored byte limits.
    #[error("home archive exceeded safety limit: {0}")]
    LimitExceeded(String),
    /// Host `e2fsprogs` command (`e2image`, `debugfs`, or `mkfs.ext4`) failed or timed out.
    #[error("ext4 tool failed: {0}")]
    ToolError(String),
    /// Local host filesystem I/O failure.
    #[error("home archive I/O error: {0}")]
    Io(String),
    /// Internal invariant error.
    #[error("internal home archive error: {0}")]
    Internal(String),
}
