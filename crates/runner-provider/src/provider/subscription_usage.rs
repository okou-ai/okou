//! API client handle and wire types for running-sandbox subscription usage
//! claim and host-observed publication.

use std::time::Duration;

use runner_types::ids::RunId;
use runner_types::subscription_usage::ObservedSubscriptionUsageBody;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::api::ApiClient;
use crate::error::ProviderResult;

const CLAIM_TIMEOUT: Duration = Duration::from_secs(5);
const PUBLISH_TIMEOUT: Duration = Duration::from_secs(5);
const CANCEL_TIMEOUT: Duration = Duration::from_secs(2);

/// Request body for `POST /api/runners/runs/:runId/subscription-usage/claim`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ClaimSubscriptionUsageRequest {
    pub account_id: Uuid,
}

/// Response body for `POST /api/runners/runs/:runId/subscription-usage/claim`.
#[derive(Clone, Debug, Eq, PartialEq, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum ClaimSubscriptionUsageResponse {
    #[serde(rename_all = "camelCase")]
    Collect {
        read_id: Uuid,
        timeout_ms: u64,
        expires_at_ms: u64,
    },
    #[serde(rename_all = "camelCase")]
    Skip {
        next_check_at_ms: u64,
    },
    Stop {},
}

/// Terminal outcome for `POST /api/runners/runs/:runId/subscription-usage/publish`.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum PublishSubscriptionUsageOutcome {
    Collected,
    Cancelled,
    Failed,
}

/// Trusted host MITM observation attached to a publish request.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostObservationPayload {
    pub observed_at_ms: u64,
    pub http_status: u16,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub body: Option<ObservedSubscriptionUsageBody>,
}

/// Request body for `POST /api/runners/runs/:runId/subscription-usage/publish`.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PublishSubscriptionUsageRequest {
    pub read_id: Uuid,
    pub account_id: Uuid,
    pub outcome: PublishSubscriptionUsageOutcome,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub host_observation: Option<HostObservationPayload>,
}

/// Response body for `POST /api/runners/runs/:runId/subscription-usage/publish`.
#[derive(Clone, Debug, Eq, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PublishSubscriptionUsageResponse {
    pub next_check_at_ms: u64,
}

/// Runner-owned API client handle for running-sandbox subscription usage.
#[derive(Clone)]
pub struct SubscriptionUsageHandle {
    api: ApiClient,
}

impl SubscriptionUsageHandle {
    pub fn new(api: ApiClient) -> Self {
        Self { api }
    }

    pub async fn claim(
        &self,
        run_id: RunId,
        request: &ClaimSubscriptionUsageRequest,
    ) -> ProviderResult<ClaimSubscriptionUsageResponse> {
        self.api
            .claim_subscription_usage(run_id, request, CLAIM_TIMEOUT)
            .await
    }

    pub async fn publish(
        &self,
        run_id: RunId,
        request: &PublishSubscriptionUsageRequest,
    ) -> ProviderResult<PublishSubscriptionUsageResponse> {
        self.api
            .publish_subscription_usage(run_id, request, PUBLISH_TIMEOUT)
            .await
    }

    /// Best-effort bounded cancellation release invoked on Run shutdown/drop.
    pub async fn cancel(
        &self,
        run_id: RunId,
        request: &PublishSubscriptionUsageRequest,
    ) -> ProviderResult<PublishSubscriptionUsageResponse> {
        self.api
            .publish_subscription_usage(run_id, request, CANCEL_TIMEOUT)
            .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::http::{HttpClient, HttpClientConfig};
    use httpmock::prelude::{MockServer, POST};

    fn test_handle(server: &MockServer) -> SubscriptionUsageHandle {
        let http = HttpClient::new(HttpClientConfig {
            api_url: server.base_url(),
            vercel_bypass: None,
            client_session_id: "test-session".to_string(),
            runner_version: "0.0.0-test",
        })
        .unwrap();
        SubscriptionUsageHandle::new(ApiClient::new(http, "vm0_official_test".to_string()))
    }

    #[tokio::test]
    async fn claim_decodes_collect_skip_and_stop_responses() {
        let server = MockServer::start_async().await;
        let handle = test_handle(&server);
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let read_id = Uuid::new_v4();
        let claim_path = format!("/api/runners/runs/{run_id}/subscription-usage/claim");
        let req = ClaimSubscriptionUsageRequest { account_id };

        for (body, expected) in [
            (
                serde_json::json!({
                    "action": "collect",
                    "readId": read_id,
                    "timeoutMs": 15000,
                    "expiresAtMs": 1_800_000_000_000_u64
                }),
                ClaimSubscriptionUsageResponse::Collect {
                    read_id,
                    timeout_ms: 15_000,
                    expires_at_ms: 1_800_000_000_000,
                },
            ),
            (
                serde_json::json!({
                    "action": "skip",
                    "reason": "fresh",
                    "nextCheckAtMs": 1_800_000_300_000_u64
                }),
                ClaimSubscriptionUsageResponse::Skip {
                    next_check_at_ms: 1_800_000_300_000,
                },
            ),
            (
                serde_json::json!({
                    "action": "stop",
                    "reason": "feature_disabled"
                }),
                ClaimSubscriptionUsageResponse::Stop {},
            ),
        ] {
            let mock = server
                .mock_async(|when, then| {
                    when.method(POST)
                        .path(&claim_path)
                        .header("authorization", "Bearer vm0_official_test")
                        .json_body(serde_json::json!({ "accountId": account_id }));
                    then.status(200).json_body(body);
                })
                .await;
            assert_eq!(handle.claim(run_id, &req).await.unwrap(), expected);
            mock.delete_async().await;
        }
    }

    #[tokio::test]
    async fn publish_and_cancel_send_expected_wire_payload() {
        let server = MockServer::start_async().await;
        let handle = test_handle(&server);
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let read_id = Uuid::new_v4();
        let publish_path = format!("/api/runners/runs/{run_id}/subscription-usage/publish");

        let mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(&publish_path)
                    .header("authorization", "Bearer vm0_official_test")
                    .json_body(serde_json::json!({
                        "readId": read_id,
                        "accountId": account_id,
                        "outcome": "cancelled"
                    }));
                then.status(200).json_body(serde_json::json!({
                    "reason": "cancelled",
                    "nextCheckAtMs": 1_800_000_060_000_u64
                }));
            })
            .await;

        let response = handle
            .cancel(
                run_id,
                &PublishSubscriptionUsageRequest {
                    read_id,
                    account_id,
                    outcome: PublishSubscriptionUsageOutcome::Cancelled,
                    host_observation: None,
                },
            )
            .await
            .unwrap();
        assert_eq!(
            response,
            PublishSubscriptionUsageResponse {
                next_check_at_ms: 1_800_000_060_000,
            }
        );
        mock.assert_calls_async(1).await;
    }
}
