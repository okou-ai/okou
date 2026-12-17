//! One authenticated request to report a Run after Home finalization.

use api_contracts::generated::types::webhooks::agent::complete::{
    RequestCompletion, RequestFailureReason,
};
use serde::{Deserialize, Serialize};

/// Which result to send when Home publication or abandonment finishes.
/// The Runner supplies the Run and sandbox IDs in both cases.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
pub enum DeferredCompletion {
    /// Output preparation failed. Keep the Runner's own exit code and diagnostics.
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

/// Fields that only the Guest can provide to the completion webhook.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct GuestOutputs {
    /// Cancellation can release the slot without a prepared writeback.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub completion: Option<RequestCompletion>,
    /// Highest event sequence acknowledged by the events webhook.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_event_sequence: Option<u32>,
    /// Optional diagnostics from the local Runner snapshot.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub diagnostics: Option<serde_json::Value>,
}
