//! A terminal result the Runner reads after the supervised Guest exits.

use api_contracts::generated::types::webhooks::agent::complete::{
    RequestCompletion, RequestFailureReason,
};
use hmac::{Hmac, KeyInit, Mac};
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::io;

/// Set only for API assignments with a reusable Home.
pub const HOME_COMPLETION_ENV: &str = "OKOU_HOME_COMPLETION";

/// Volatile directory relative to the Guest root, separate from both disks.
pub const RESULT_DIR: &str = "dev/shm";
/// One slot per VM, consumed before the VM can be reused.
pub const RESULT_FILE: &str = ".okou-home-completion";

/// Absolute path for the Runner's bounded Guest read.
pub fn result_path() -> String {
    format!("/{RESULT_DIR}/{RESULT_FILE}")
}

/// Bound the entire read, including its authentication tag.
pub const MAX_RESULT_BYTES: usize = 400 * 1024;

/// Which result to send when Home publication or abandonment finishes.
/// The Runner supplies the Run and sandbox IDs in both cases.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
pub enum DeferredCompletion {
    /// No verified Guest report was available. Use the Runner's own evidence.
    Runner,
    /// The Guest prepared a webhook and delegates its delivery.
    Guest {
        /// Terminal status before sandbox cleanup.
        exit_code: i32,
        /// Absent on success and explicit cancellation.
        failure_reason: Option<RequestFailureReason>,
        /// The remaining webhook fields.
        outputs: Box<GuestOutputs>,
    },
}

// The workload can write to shared memory. Authenticate the exact bytes and
// assignment without putting the sandbox bearer token in the Guest file.
fn result_mac(run_id: &str, token: &str) -> io::Result<Hmac<Sha256>> {
    if token.is_empty() {
        return Err(io::Error::other("missing completion credential"));
    }
    let mut mac = Hmac::<Sha256>::new_from_slice(token.as_bytes()).map_err(io::Error::other)?;
    mac.update(b"okou-home-completion\0");
    mac.update(run_id.as_bytes());
    mac.update(b"\0");
    Ok(mac)
}

impl DeferredCompletion {
    /// Encode a bounded final result for this assignment only.
    pub fn encode(&self, run_id: &str, token: &str) -> io::Result<Vec<u8>> {
        let mut bytes = serde_json::to_vec(self)?;
        let mut mac = result_mac(run_id, token)?;
        mac.update(&bytes);
        bytes.extend_from_slice(&mac.finalize().into_bytes());
        if bytes.len() > MAX_RESULT_BYTES {
            return Err(io::Error::other(
                "Home completion exceeds the terminal read limit",
            ));
        }
        Ok(bytes)
    }

    /// Verify the assignment before interpreting any Guest-provided fields.
    pub fn decode(bytes: &[u8], run_id: &str, token: &str) -> Option<Self> {
        if bytes.len() > MAX_RESULT_BYTES {
            return None;
        }
        let (body, tag) = bytes.split_last_chunk::<32>()?;
        let mut mac = result_mac(run_id, token).ok()?;
        mac.update(body);
        mac.verify_slice(tag).ok()?;
        serde_json::from_slice(body).ok()
    }
}

/// Fields that only the Guest can provide to the completion webhook.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct GuestOutputs {
    /// Absent if preparing writeback failed, including during cancellation.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub completion: Option<RequestCompletion>,
    /// Highest event sequence acknowledged by the events webhook.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_event_sequence: Option<u32>,
    /// Optional diagnostics from the local Runner snapshot.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub diagnostics: Option<serde_json::Value>,
}
