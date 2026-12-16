//! In-memory correlation for legacy completion callbacks and failure diagnostics.
use std::sync::{Arc, OnceLock};

/// First valid CLI identifier reported during this execution.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct CapturedSessionMetadata(String);

impl CapturedSessionMetadata {
    /// Identifier expected by the previous API.
    pub fn cli_agent_session_id(&self) -> &str {
        &self.0
    }
    #[doc(hidden)]
    pub fn for_test(id: impl Into<String>) -> Self {
        Self(id.into())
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

    pub(crate) fn capture(&self, id: String) {
        if guest_contracts::cli_agent_session_id::is_valid_cli_agent_session_id(&id) {
            let _ = self.0.set(CapturedSessionMetadata(id));
        }
    }
}
