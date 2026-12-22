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
