//! Shared allowlisted Codex subscription-usage payload types observed by
//! the host MITM proxy and forwarded by Runner to the API.

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::ids::RunId;

/// Allowlisted rate-limit window fields observed from upstream Codex usage JSON.
#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ObservedSubscriptionUsageWindow {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub used_percent: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub limit_window_seconds: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_at_epoch_seconds: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_after_seconds: Option<u64>,
}

/// Allowlisted credits fields observed from upstream Codex usage JSON.
#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ObservedSubscriptionUsageCredits {
    pub unlimited: bool,
    // Omitted by the MITM addon when invalid/absent, serialized as `null`
    // for the API publish contract (`balance: number().nonnegative().nullable()`).
    #[serde(default)]
    pub balance: Option<f64>,
}

/// Allowlisted upstream body fields observed from `GET /backend-api/wham/usage`.
#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ObservedSubscriptionUsageBody {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plan_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub primary_window: Option<ObservedSubscriptionUsageWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub secondary_window: Option<ObservedSubscriptionUsageWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub credits: Option<ObservedSubscriptionUsageCredits>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_credits_available_count: Option<u64>,
}

/// Allowlisted reset-credit expiry metadata observed from
/// `GET /backend-api/wham/rate-limit-reset-credits`.
#[derive(Clone, Debug, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ObservedResetCreditDetails {
    #[serde(default)]
    pub next_expires_at: Option<String>,
}

/// Host MITM observation emitted over the addon stderr pipe for a Codex
/// subscription usage response (`GET https://chatgpt.com/backend-api/wham/usage`).
#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct MitmSubscriptionUsageObservation {
    pub run_id: RunId,
    pub account_id: Uuid,
    pub observed_at_ms: u64,
    pub http_status: u16,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub body: Option<ObservedSubscriptionUsageBody>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn credits_deserializes_omitted_balance_and_serializes_null() {
        let credits: ObservedSubscriptionUsageCredits =
            serde_json::from_str(r#"{"unlimited":false}"#).unwrap();
        assert_eq!(
            credits,
            ObservedSubscriptionUsageCredits {
                unlimited: false,
                balance: None,
            }
        );
        assert_eq!(
            serde_json::to_value(&credits).unwrap(),
            serde_json::json!({ "unlimited": false, "balance": null })
        );
    }
}
