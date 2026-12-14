//! API client handle and wire types for running-sandbox subscription usage
//! status checks and host-observed publication.

use std::time::Duration;

use runner_types::ids::RunId;
use runner_types::subscription_usage::ObservedSubscriptionUsageBody;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::api::ApiClient;
use crate::error::ProviderResult;

const STATUS_TIMEOUT: Duration = Duration::from_secs(5);
const PUBLISH_TIMEOUT: Duration = Duration::from_secs(5);

/// Response body for `GET /api/runners/runs/:runId/subscription-usage`.
#[derive(Clone, Debug, Eq, PartialEq, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum SubscriptionUsageStatusResponse {
    Collect {},
    #[serde(rename_all = "camelCase")]
    Skip {
        next_check_at_ms: u64,
    },
    Stop {},
}

/// Request body for `POST /api/runners/runs/:runId/subscription-usage`.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PublishSubscriptionUsageRequest {
    pub account_id: Uuid,
    pub observed_at_ms: u64,
    pub http_status: u16,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub body: Option<ObservedSubscriptionUsageBody>,
}

/// Response body for `POST /api/runners/runs/:runId/subscription-usage`.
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

    pub async fn status(&self, run_id: RunId) -> ProviderResult<SubscriptionUsageStatusResponse> {
        self.api
            .get_subscription_usage_status(run_id, STATUS_TIMEOUT)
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
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::http::{HttpClient, HttpClientConfig};
    use httpmock::prelude::{GET, MockServer, POST};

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
    async fn status_decodes_collect_skip_and_stop_responses() {
        let server = MockServer::start_async().await;
        let handle = test_handle(&server);
        let run_id = RunId::new_v4();
        let status_path = format!("/api/runners/runs/{run_id}/subscription-usage");

        for (body, expected) in [
            (
                serde_json::json!({ "action": "collect" }),
                SubscriptionUsageStatusResponse::Collect {},
            ),
            (
                serde_json::json!({
                    "action": "skip",
                    "nextCheckAtMs": 1_800_000_300_000_u64
                }),
                SubscriptionUsageStatusResponse::Skip {
                    next_check_at_ms: 1_800_000_300_000,
                },
            ),
            (
                serde_json::json!({ "action": "stop" }),
                SubscriptionUsageStatusResponse::Stop {},
            ),
        ] {
            let mock = server
                .mock_async(|when, then| {
                    when.method(GET)
                        .path(&status_path)
                        .header("authorization", "Bearer vm0_official_test");
                    then.status(200).json_body(body);
                })
                .await;
            assert_eq!(handle.status(run_id).await.unwrap(), expected);
            mock.delete_async().await;
        }
    }

    #[tokio::test]
    async fn publish_sends_expected_wire_payload() {
        let server = MockServer::start_async().await;
        let handle = test_handle(&server);
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();
        let publish_path = format!("/api/runners/runs/{run_id}/subscription-usage");

        let mock = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(&publish_path)
                    .header("authorization", "Bearer vm0_official_test")
                    .json_body(serde_json::json!({
                        "accountId": account_id,
                        "observedAtMs": 1_800_000_000_000_u64,
                        "httpStatus": 401
                    }));
                then.status(200).json_body(serde_json::json!({
                    "status": "auth_rejected",
                    "nextCheckAtMs": 1_800_003_600_000_u64
                }));
            })
            .await;

        let response = handle
            .publish(
                run_id,
                &PublishSubscriptionUsageRequest {
                    account_id,
                    observed_at_ms: 1_800_000_000_000,
                    http_status: 401,
                    body: None,
                },
            )
            .await
            .unwrap();
        assert_eq!(
            response,
            PublishSubscriptionUsageResponse {
                next_check_at_ms: 1_800_003_600_000,
            }
        );
        mock.assert_calls_async(1).await;
    }
}
