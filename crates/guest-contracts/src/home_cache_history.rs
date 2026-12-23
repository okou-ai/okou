//! Terminal preparation for a whole Home image.
use crate::reuse_preparation::{FilesystemCapacity, ReusePreparationReport};
use crate::session_source::SessionSource;
use serde::{Deserialize, Serialize};
/// Bound the cleanup helper response.
pub const HOME_CACHE_HISTORY_HELPER_MAX_BYTES: usize = 64 * 1024;
/// Terminal-only preparation after all private runtime readers have finished.
#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct TerminalHomeCachePreparationRequest {
    /// Current run's canonical runtime path, which may be absent after an early failure.
    pub current_runtime_dir: String,
    /// Earlier runtime anchor still owning legitimate finalized metadata; must exist if supplied.
    pub retained_runtime_dir: Option<String>,
}

/// Successful namespace cleanup.
#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct TerminalHomeCachePreparationReport {
    /// Existing cleanup contract (not idle-capacity admission).
    pub cleanup: ReusePreparationReport,
    /// The publishing Run's validated native identity, without Session contents.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_source: Option<SessionSource>,
}

/// Evidence emitted by fixed terminal helpers on opposite sides of the drive switch.
#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub enum SessionRecoveryReport {
    /// A validated private copy is available off the original Home.
    Staged,
    /// The selected Session is intact on the replacement mount.
    Installed(FilesystemCapacity),
}

/// Nonzero helper exits. Only exit zero carries a [`SessionRecoveryReport`].
/// Keep 1 (unspecified failure) and 2 (invalid invocation) unassigned.
pub mod session_recovery_exit {
    /// Process containment could not be verified.
    pub const CONTAINMENT_FAILED: i32 = 10;
    /// Separate, private staging storage could not be established.
    pub const SCRATCH_FAILED: i32 = 11;
    /// No observation was found in shared memory.
    pub const SOURCE_MISSING: i32 = 12;
    /// The observation was unreadable, invalid or belonged to another Run.
    pub const SOURCE_REJECTED: i32 = 13;
    /// A required file or directory was missing during copy.
    pub const FILE_MISSING: i32 = 14;
    /// The filesystem or SQLite reported exhausted storage.
    pub const STORAGE_FULL: i32 = 15;
    /// The database source or its journal/WAL failed validation.
    pub const DATABASE_REJECTED: i32 = 16;
    /// The non-database Session failed validation.
    pub const SESSION_REJECTED: i32 = 17;
    /// The Session copy failed for another I/O reason.
    pub const COPY_FAILED: i32 = 18;
    /// The staged snapshot could not be saved, loaded or verified.
    pub const SNAPSHOT_FAILED: i32 = 19;
    /// Failed to set ownership or move the verified tree into place.
    pub const PLACEMENT_FAILED: i32 = 20;
    /// The replacement Home could not be inspected after installation.
    pub const CAPACITY_FAILED: i32 = 21;
}
