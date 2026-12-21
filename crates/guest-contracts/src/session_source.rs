//! Native CLI session identities shared across Guest recovery and Runner offline backups.

use std::ffi::OsStr;
use std::path::{Path, PathBuf};

use api_contracts::generated::constants::runners::paths::CANONICAL_PI_SESSION_DIR;

/// Maximum uncompressed single Session file size (`256 MiB`) packed into an R2 Session backup
/// or unpacked during Guest cold restore.
///
/// Shared between Host offline export (`runner-storage`) and Guest cold restore (`guest-agent`).
/// Compressed `.tar.zst` archives are not capped below R2's single-`PutObject` platform limit.
pub const SESSION_BACKUP_MAX_EXTRACTED_BYTES: u64 = 256 * 1024 * 1024;

/// R2 single-PutObject limit, shared by the archive writer and reader.
pub const SESSION_BACKUP_MAX_COMPRESSED_BYTES: u64 = 5 * 1024 * 1024 * 1024 - 5 * 1024 * 1024;

/// Native file identity for a specific CLI execution. Contains no history bytes.
#[derive(Clone, Eq, PartialEq, serde::Deserialize, serde::Serialize)]
#[serde(deny_unknown_fields)]
pub enum SessionSource {
    /// Claude Code project session ID.
    ClaudeCode(String),
    /// Codex thread ID.
    Codex(String),
    /// Pi's SDK identity and the canonical session file path it opened.
    Pi {
        /// SDK session ID from the session header record.
        id: String,
        /// Canonical path to the Pi session file inside the Guest Home.
        file: PathBuf,
    },
    /// Antigravity conversation UUID.
    Antigravity(String),
}

impl std::fmt::Debug for SessionSource {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_tuple("SessionSource")
            .field(&self.framework_name())
            .finish()
    }
}

impl SessionSource {
    /// Stable framework name for diagnostics without leaking Session IDs.
    #[must_use]
    pub const fn framework_name(&self) -> &'static str {
        match self {
            Self::ClaudeCode(_) => "claude-code",
            Self::Codex(_) => "codex",
            Self::Pi { .. } => "pi",
            Self::Antigravity(_) => "antigravity",
        }
    }
}

/// Extract the validated single filename for a canonical Pi session path.
///
/// Rejects relative paths, extra separators, trailing slashes, `.` or `..`,
/// names longer than 255 bytes, and non-`.jsonl` extensions.
#[must_use]
pub fn pi_session_file_name(file: &Path) -> Option<&OsStr> {
    let name = file.file_name()?;
    (name.len() <= 255
        && file.extension() == Some(OsStr::new("jsonl"))
        // Path equality ignores a trailing slash or `/.`, both of which require a directory.
        && file.as_os_str() == Path::new(CANONICAL_PI_SESSION_DIR).join(name).as_os_str())
    .then_some(name)
}
