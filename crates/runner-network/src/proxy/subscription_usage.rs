//! Best-effort delivery of per-inference subscription usage and host MITM
//! Codex quota observations from the addon stderr pipe.

use std::time::Duration;

use runner_types::subscription_usage::MitmSubscriptionUsageObservation;
use tokio::sync::mpsc;

use crate::axiom_ingest::{AxiomIngest, IngestFailure, IngestGuard, IngestItem};

const PREFIX: &str = "VM0_SUBSCRIPTION_LLM_USAGE_V1 ";
const OBSERVATION_PREFIX: &str = "VM0_SUBSCRIPTION_USAGE_OBSERVATION_V1 ";
const MAX_RECORD_BYTES: usize = 4096;
const MAX_QUANTITY: u64 = (1 << 53) - 1;

struct UsageRecord(Vec<u8>);

impl IngestItem for UsageRecord {
    fn events(&mut self) -> impl Iterator<Item = Vec<u8>> + Send {
        std::iter::once(std::mem::take(&mut self.0))
    }
}

pub(super) struct SubscriptionUsageSink {
    queue: mpsc::Sender<UsageRecord>,
    guard: IngestGuard,
    queue_full: bool,
}

impl SubscriptionUsageSink {
    pub(super) fn from_env() -> Option<Self> {
        let token = std::env::var("AXIOM_TOKEN_TELEMETRY").ok()?;
        let suffix = std::env::var("AXIOM_DATASET_SUFFIX").ok()?;
        if token.is_empty() || !matches!(suffix.as_str(), "prod" | "dev") {
            return None;
        }
        let url =
            format!("https://api.axiom.co/v1/datasets/vm0-subscription-llm-usage-{suffix}/ingest");
        let Ok(ingest) = AxiomIngest::new(url, token, 256 * 1024, 256, report_ingest_failure)
        else {
            tracing::warn!("subscription usage Axiom client initialization failed");
            return None;
        };
        let (queue, guard) = ingest.spawn(1024, Duration::from_secs(1));
        Some(Self {
            queue,
            guard,
            queue_full: false,
        })
    }

    /// Consume this envelope even when delivery is disabled to keep attribution
    /// out of the general-purpose mitmdump logs.
    pub(super) fn strip_envelope(line: &str) -> Option<&str> {
        line.strip_prefix(PREFIX)
    }

    pub(super) fn enqueue(&mut self, record: &str) {
        if record.len() + PREFIX.len() + 1 > MAX_RECORD_BYTES
            || serde_json::from_str::<serde_json::Map<String, serde_json::Value>>(record).is_err()
        {
            return;
        }
        let result = self.queue.try_send(UsageRecord(record.as_bytes().to_vec()));
        let full = matches!(result, Err(mpsc::error::TrySendError::Full(_)));
        if full && !self.queue_full {
            tracing::warn!("subscription usage Axiom queue exhausted; dropping records");
        }
        self.queue_full = full;
    }

    pub(super) async fn shutdown(self) {
        self.guard.shutdown().await;
    }
}

fn report_ingest_failure(failure: IngestFailure) {
    tracing::warn!(?failure, "subscription usage Axiom batch delivery failed");
}

/// Strip and validate a host MITM Codex subscription-usage observation envelope.
///
/// Returns `Some(Some(obs))` for a valid envelope, `Some(None)` for a malformed
/// or oversized envelope (still consumed so it never leaks into general logs),
/// and `None` when the line does not carry this envelope prefix.
pub(super) fn parse_observation_envelope(
    line: &str,
) -> Option<Option<MitmSubscriptionUsageObservation>> {
    let payload = line.strip_prefix(OBSERVATION_PREFIX)?;
    if line.len() + 1 > MAX_RECORD_BYTES {
        return Some(None);
    }
    let Ok(observation) = serde_json::from_str::<MitmSubscriptionUsageObservation>(payload) else {
        return Some(None);
    };
    let valid = observation.observed_at_ms > 0
        && observation.observed_at_ms <= MAX_QUANTITY
        && matches!(
            (observation.http_status, observation.body.is_some()),
            (200, true) | (401, false)
        );
    Some(valid.then_some(observation))
}

#[cfg(test)]
mod tests {
    use super::*;
    use httpmock::prelude::{MockServer, POST};
    use runner_types::ids::RunId;
    use uuid::Uuid;

    #[tokio::test]
    async fn flushes_subscription_envelope_as_an_axiom_event() {
        let server = MockServer::start_async().await;
        let row =
            r#"{"run_id":"run-1","subscription_account_id":"account-1","cache_write_tokens":null}"#;
        let ingest_endpoint = "/v1/datasets/vm0-subscription-llm-usage-dev/ingest";
        let receipt = server
            .mock_async(|when, then| {
                when.method(POST)
                    .path(ingest_endpoint)
                    .header("authorization", "Bearer test-token")
                    .body(format!("[{row}]"));
                then.status(200).json_body(serde_json::json!({
                    "ingested": 1,
                    "failed": 0
                }));
            })
            .await;
        let ingest = AxiomIngest::new(
            server.url(ingest_endpoint),
            "test-token".to_owned(),
            4096,
            10,
            report_ingest_failure,
        )
        .unwrap();
        let (queue, guard) = ingest.spawn(4, Duration::from_secs(60));
        let mut sink = SubscriptionUsageSink {
            queue,
            guard,
            queue_full: false,
        };
        let envelope = format!("{PREFIX}{row}");
        sink.enqueue(SubscriptionUsageSink::strip_envelope(&envelope).unwrap());
        sink.enqueue("malformed");
        sink.shutdown().await;

        receipt.assert_calls_async(1).await;
    }

    #[test]
    fn parses_valid_observation_envelopes_and_consumes_invalid_ones() {
        let run_id = RunId::new_v4();
        let account_id = Uuid::new_v4();

        assert_eq!(parse_observation_envelope("ordinary stderr line"), None);

        let ok_line = format!(
            "{OBSERVATION_PREFIX}{}",
            serde_json::json!({
                "runId": run_id,
                "accountId": account_id,
                "observedAtMs": 1_700_000_000_000_u64,
                "httpStatus": 200,
                "body": {
                    "planType": "pro",
                    "primaryWindow": {
                        "usedPercent": 42.5,
                        "limitWindowSeconds": 18000,
                        "resetAtEpochSeconds": 1_800_000_000_u64,
                        "resetAfterSeconds": 9000
                    },
                    "credits": { "unlimited": false, "balance": 12.5 },
                    "resetCreditsAvailableCount": 1
                }
            })
        );
        let parsed = parse_observation_envelope(&ok_line).unwrap().unwrap();
        assert_eq!(parsed.run_id, run_id);
        assert_eq!(parsed.account_id, account_id);
        assert_eq!(parsed.http_status, 200);
        assert_eq!(parsed.body.unwrap().plan_type.as_deref(), Some("pro"));

        let auth_line = format!(
            "{OBSERVATION_PREFIX}{}",
            serde_json::json!({
                "runId": run_id,
                "accountId": account_id,
                "observedAtMs": 1_700_000_000_000_u64,
                "httpStatus": 401
            })
        );
        let parsed_auth = parse_observation_envelope(&auth_line).unwrap().unwrap();
        assert_eq!(parsed_auth.http_status, 401);
        assert!(parsed_auth.body.is_none());

        // Invalid combinations are consumed (`Some(None)`) rather than logged raw.
        for invalid in [
            format!("{OBSERVATION_PREFIX}not-json"),
            format!(
                "{OBSERVATION_PREFIX}{}",
                serde_json::json!({
                    "runId": run_id,
                    "accountId": account_id,
                    "observedAtMs": 1_700_000_000_000_u64,
                    "httpStatus": 200
                })
            ),
            format!(
                "{OBSERVATION_PREFIX}{}",
                serde_json::json!({
                    "runId": run_id,
                    "accountId": account_id,
                    "observedAtMs": 1_700_000_000_000_u64,
                    "httpStatus": 401,
                    "body": { "planType": "pro" }
                })
            ),
            format!(
                "{OBSERVATION_PREFIX}{}",
                serde_json::json!({
                    "runId": run_id,
                    "accountId": account_id,
                    "observedAtMs": 1_700_000_000_000_u64,
                    "httpStatus": 500
                })
            ),
        ] {
            assert_eq!(parse_observation_envelope(&invalid), Some(None));
        }
    }
}
