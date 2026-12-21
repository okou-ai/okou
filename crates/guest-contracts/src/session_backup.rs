//! Single-use cold startup transfer between the paired Runner and Guest.

use serde::{Deserialize, Serialize};

/// Sent only on helper stdin. Never log the grant or pass it to the CLI.
#[derive(Serialize, Deserialize)]
pub struct RestoreRequest {
    /// Short-lived signed URL for one object.
    pub url: String,
    /// Exact signed If-Match value from the read grant.
    pub if_match: String,
    /// Predecessor authorized by the API for this Run.
    pub source_run_id: uuid::Uuid,
    /// CLI that will consume the Session.
    pub framework: String,
}

/// Result of one GET, with no private paths, IDs or URLs.
#[derive(Serialize, Deserialize)]
pub struct RestoreReport {
    /// True only after the validated file has been installed.
    pub restored: bool,
    /// Compressed object bytes consumed, including incomplete downloads.
    pub downloaded_bytes: u64,
}
