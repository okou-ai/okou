//! Best-effort delivery of per-inference subscription usage from the addon.

use std::time::Duration;

use tokio::sync::mpsc;

use crate::axiom_ingest::{
    AXIOM_EDGE_ORIGIN, AxiomIngest, FailedBatch, IngestGuard, IngestItem, edge_ingest_url,
};

const PREFIX: &str = "VM0_SUBSCRIPTION_LLM_USAGE_V1 ";
const MAX_RECORD_BYTES: usize = 4096;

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
        let url = edge_ingest_url(
            AXIOM_EDGE_ORIGIN,
            &format!("vm0-subscription-llm-usage-{suffix}"),
        );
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

fn report_ingest_failure(batch: FailedBatch) {
    tracing::warn!(
        sink = "subscription-llm-usage",
        delivery_mode = batch.mode,
        event_count = batch.event_count,
        body_bytes = batch.body_bytes,
        elapsed_ms = batch.elapsed_ms,
        outcome = batch.outcome(),
        failure = ?batch.failure,
        "subscription usage Axiom batch delivery failed"
    );
}

#[cfg(test)]
mod tests {
    use super::*;
    use httpmock::prelude::{MockServer, POST};

    #[tokio::test]
    async fn incomplete_usage_receipt_reports_batch_counts_without_row_or_failure_details() {
        let server = MockServer::start_async().await;
        let row = r#"{"run_id":"private-run"}"#;
        let body = format!("[{row},{row}]");
        let endpoint = server
            .mock_async(|when, then| {
                when.method(POST).path("/ingest").body(&body);
                then.status(200).json_body(serde_json::json!({
                    "ingested":1,"failed":1,"failures":[{"error":"private-response"}]
                }));
            })
            .await;
        let mut ingest = AxiomIngest::new(
            server.url("/ingest"),
            "private-token".into(),
            4096,
            10,
            report_ingest_failure,
        )
        .unwrap();
        ingest.push(row.as_bytes().to_vec()).await;
        ingest.push(row.as_bytes().to_vec()).await;
        let ((), events) = tracing_test_support::capture_future_events(ingest.flush()).await;
        endpoint.assert_calls_async(1).await;
        let fields = &tracing_test_support::find_captured_event(
            &events,
            "subscription usage Axiom batch delivery failed",
        )
        .unwrap()
        .fields;
        assert_eq!(fields["sink"], "subscription-llm-usage");
        assert_eq!(fields["delivery_mode"], "queued");
        assert_eq!(fields["event_count"], "2");
        assert_eq!(fields["body_bytes"], body.len().to_string());
        assert_eq!(fields["outcome"], "incomplete_receipt");
        assert!(fields["failure"].contains("ingested: 1, failed: 1"));
        assert!(fields.values().all(|field| !field.contains("private-")));
    }

    #[tokio::test]
    async fn flushes_subscription_envelope_as_an_axiom_event() {
        let server = MockServer::start_async().await;
        let row =
            r#"{"run_id":"run-1","subscription_account_id":"account-1","cache_write_tokens":null}"#;
        let ingest_endpoint = "/v1/ingest/vm0-subscription-llm-usage-dev";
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
            edge_ingest_url(&server.base_url(), "vm0-subscription-llm-usage-dev"),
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
}
