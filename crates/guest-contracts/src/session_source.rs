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

/// Private tmpfs observation shared by Guest recovery and the Home publisher.
pub const SESSION_OBSERVATION_NAME: &str = ".okou-current-session";
/// Path used by the Host to read the Guest's terminal observation.
#[must_use]
pub fn session_observation_path() -> String {
    format!("/dev/shm/{SESSION_OBSERVATION_NAME}")
}
/// The observation contains one Run ID and native identity, never history.
pub const SESSION_OBSERVATION_MAX_BYTES: usize = 4096;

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
    /// Decode only this Run's observation, even in a reused Guest.
    #[must_use]
    pub fn observed(run_id: &str, bytes: &[u8]) -> Option<Self> {
        if bytes.len() > SESSION_OBSERVATION_MAX_BYTES {
            return None;
        }
        let (producer, source): (String, Self) = serde_json::from_slice(bytes).ok()?;
        (producer == run_id && source.is_valid()).then_some(source)
    }

    /// Screen untrusted identities before retaining them. Archive export also
    /// validates the actual file and its contents against this identity.
    #[must_use]
    pub fn is_valid(&self) -> bool {
        use crate::cli_agent_session_id::is_valid_cli_agent_session_id;
        match self {
            Self::ClaudeCode(id) => is_valid_cli_agent_session_id(id),
            Self::Codex(id) => crate::codex_thread_id::canonical_codex_thread_id(id).is_some(),
            // The UUID text is the database filename stem. Only the exact
            // lowercase hyphenated spelling can be exported and restored.
            Self::Antigravity(id) => {
                uuid::Uuid::try_parse(id).is_ok_and(|parsed| parsed.to_string() == *id)
            }
            Self::Pi { id, file } => {
                is_valid_cli_agent_session_id(id)
                    && pi_session_file_name(file)
                        .is_some_and(|name| !name.as_encoded_bytes().contains(&0))
            }
        }
    }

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
