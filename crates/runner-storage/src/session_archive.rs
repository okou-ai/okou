//! Offline single-Session `.tar.zst` export, validation, and cold-Home ext4 restore.
//!
//! Each archive is a single-frame `.tar.zst` containing one validated native CLI Session file
//! at its canonical `/home/user`-relative path (preserving `mtime`).
//!
//! - **Export:** extracts the selected Session from an inactive ext4 image via strictly read-only
//!   `debugfs` (or directly from a quiescent directory), validates and consolidates it via shared
//!   `guest_contracts::session_source::SessionSource::copy_to`, and streams that single file into
//!   a `.tar.zst`.
//! - **Import:** stream-decompresses and parses the bounded 1-file `.tar.zst`, infers and
//!   re-validates the Session via `SessionSource::copy_to`, seeds
//!   `guest_contracts::home_mount::HOME_DEFAULTS` and an empty `workspace/`, formats a fresh
//!   sparse `home.ext4` via `mkfs.ext4 -d` at the caller-selected disk size, and publishes it
//!   atomically.

mod export;
mod format;
mod import;
mod tools;

#[cfg(test)]
mod tests;

use thiserror::Error;

pub use export::{
    SessionExportRequest, export_directory_session_archive, export_ext4_session_archive,
};
pub use format::{
    ArchiveEncoding, CANONICAL_GUEST_GID, CANONICAL_GUEST_UID, DEFAULT_MAX_SESSION_BYTES,
    HomeOwnerPolicy, MAX_SESSION_ARCHIVE_COMPRESSED_BYTES, MAX_SESSION_ARCHIVE_PAX_BYTES,
    MAX_SESSION_ARCHIVE_ZSTD_WINDOW_LOG, SESSION_ARCHIVE_CONTENT_TYPE, SessionArchiveExport,
    SessionArchiveImport, SessionArchiveLimits,
};
pub use import::{SessionImportRequest, import_session_archive_to_ext4_image};

/// Typed failure outcomes for offline Session archive export and cold-Home ext4 restore.
#[derive(Debug, Error)]
pub enum SessionArchiveError {
    /// Caller supplied invalid export or import parameters.
    #[error("invalid session archive request: {0}")]
    InvalidInput(String),
    /// Source or materialized ext4 superblock is corrupt, truncated, or failed checksum validation.
    #[error("corrupt or invalid ext4 home image: {0}")]
    CorruptExt4(String),
    /// Source ext4 image requires journal recovery (`INCOMPAT_RECOVER`).
    #[error("dirty ext4 home image journal: {0}")]
    DirtyExt4Journal(String),
    /// Archive framing, zstd stream, tar header, padding, or trailer failed validation.
    #[error("corrupt session archive: {0}")]
    CorruptArchive(String),
    /// Session path, extraction, or source-format validation failed.
    #[error("session archive validation failed: {0}")]
    SessionValidation(String),
    /// Archive exceeded configured compressed, decompressed, or Session byte limits.
    #[error("session archive exceeded safety limit: {0}")]
    LimitExceeded(String),
    /// Host `e2fsprogs` command (`debugfs` or `mkfs.ext4`) failed or timed out.
    #[error("ext4 tool failed: {0}")]
    ToolError(String),
    /// Local host filesystem I/O failure.
    #[error("session archive I/O error: {0}")]
    Io(String),
    /// Internal invariant error.
    #[error("internal session archive error: {0}")]
    Internal(String),
}
