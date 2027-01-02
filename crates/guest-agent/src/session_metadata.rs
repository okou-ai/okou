//! Session facts kept in memory, independent of writes to the Guest Home.
use crate::env::Framework;
use guest_contracts::cli_agent_session_id::is_valid_cli_agent_session_id;
pub use guest_contracts::session_source::SessionSource;
use guest_contracts::session_source::pi_session_file_name;
use std::path::Path;
use std::sync::{Arc, OnceLock};

/// First valid CLI identifier reported during this execution.
#[derive(Clone, Eq, PartialEq)]
pub struct CapturedSessionMetadata {
    id: String,
    source: Option<SessionSource>,
}

impl std::fmt::Debug for CapturedSessionMetadata {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("CapturedSessionMetadata")
            .finish_non_exhaustive()
    }
}

impl CapturedSessionMetadata {
    /// Event ID used for local diagnostics. Pi's event carries its correlation ID.
    pub fn cli_agent_session_id(&self) -> &str {
        &self.id
    }

    /// The native source may be absent even with a valid API correlation ID.
    pub fn source(&self) -> Option<&SessionSource> {
        self.source.as_ref()
    }

    #[doc(hidden)]
    pub fn for_test(id: impl Into<String>) -> Self {
        Self {
            id: id.into(),
            source: None,
        }
    }
}

/// First observation wins even when a stream repeats its init event.
#[derive(Clone, Default)]
pub struct SessionMetadataStore(Arc<OnceLock<CapturedSessionMetadata>>);

impl SessionMetadataStore {
    /// Read the observation without consulting workload-writable files.
    pub fn captured(&self) -> Option<&CapturedSessionMetadata> {
        self.0.get()
    }

    pub(crate) fn capture(&self, framework: Framework, id: String) {
        if is_valid_cli_agent_session_id(&id) {
            self.0.get_or_init(|| {
                let source = match framework {
                    Framework::ClaudeCode => Some(SessionSource::ClaudeCode(id.clone())),
                    Framework::Codex => Some(SessionSource::Codex(id.clone())),
                    Framework::Antigravity => Some(SessionSource::Antigravity(id.clone())),
                    Framework::Grok => Some(SessionSource::Grok(id.clone())),
                    // The public init event carries the correlation ID only.
                    Framework::Pi => None,
                };
                CapturedSessionMetadata { id, source }
            });
        }
    }

    pub(crate) fn capture_pi(&self, correlation: &str, id: &str, file: &str) {
        if is_valid_cli_agent_session_id(correlation)
            && is_valid_cli_agent_session_id(id)
            && pi_session_file_name(Path::new(file)).is_some()
        {
            self.0.get_or_init(|| CapturedSessionMetadata {
                id: correlation.to_owned(),
                source: Some(SessionSource::Pi {
                    id: id.to_owned(),
                    file: file.into(),
                }),
            });
        }
    }
}
