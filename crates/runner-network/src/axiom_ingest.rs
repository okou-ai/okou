//! Bounded Axiom delivery for Runner diagnostic sinks.

use std::time::Duration;

use reqwest::{Client, StatusCode, redirect::Policy};
use serde::{Deserialize, de::IgnoredAny};

const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
const RECEIPT_BYTES: usize = 64 * 1024;

/// Safe metadata for reporting an unsuccessful diagnostic batch.
#[derive(Debug)]
pub enum IngestFailure {
    /// The server rejected the request with a non-success status.
    Rejected(StatusCode),
    /// The request failed before receiving a response.
    Request {
        /// Whether the request timed out.
        timeout: bool,
    },
    /// The response body could not be read as a bounded receipt.
    UnverifiedReceipt {
        /// Event count in the submitted batch.
        expected: usize,
    },
    /// The receipt reported a delivery problem.
    IncompleteReceipt {
        /// Event count in the submitted batch.
        expected: usize,
        /// Number of accepted events reported by Axiom.
        ingested: usize,
        /// Number of rejected events reported by Axiom.
        failed: usize,
        /// Number of entries in the failure details array.
        failure_details: usize,
    },
}

/// Sends pre-serialized JSON events in bounded, best-effort batches.
pub struct AxiomIngest {
    client: Client,
    url: String,
    token: String,
    max_bytes: usize,
    max_events: usize,
    report_failure: fn(IngestFailure),
    body: Vec<u8>,
    events: usize,
}

impl AxiomIngest {
    /// Build an uploader with the sink's batch limits and failure reporter.
    ///
    /// # Errors
    ///
    /// Returns the client initialization error when reqwest cannot build the client.
    pub fn new(
        url: String,
        token: String,
        max_bytes: usize,
        max_events: usize,
        report_failure: fn(IngestFailure),
    ) -> Result<Self, reqwest::Error> {
        let client = Client::builder()
            .timeout(REQUEST_TIMEOUT)
            .redirect(Policy::none())
            .build()?;
        Ok(Self {
            client,
            url,
            token,
            max_bytes,
            max_events,
            report_failure,
            body: Vec::new(),
            events: 0,
        })
    }

    /// Append one serialized event, flushing the current batch at the configured limits.
    pub async fn push(&mut self, event: Vec<u8>) {
        if self.body.len() + event.len() + 2 > self.max_bytes {
            self.flush().await;
        }
        if event.len() + 2 > self.max_bytes {
            return;
        }
        self.body.push(if self.events == 0 { b'[' } else { b',' });
        self.body.extend_from_slice(&event);
        self.events += 1;
        if self.events == self.max_events {
            self.flush().await;
        }
    }

    /// Attempt delivery of the current batch and report any failure.
    pub async fn flush(&mut self) {
        if self.events == 0 {
            return;
        }
        let expected = std::mem::take(&mut self.events);
        self.body.push(b']');
        let result = self
            .client
            .post(&self.url)
            .bearer_auth(&self.token)
            .header(reqwest::header::CONTENT_TYPE, "application/json")
            .body(std::mem::take(&mut self.body))
            .send()
            .await;
        let response = match result {
            Ok(response) if response.status().is_success() => response,
            Ok(response) => {
                (self.report_failure)(IngestFailure::Rejected(response.status()));
                return;
            }
            Err(error) => {
                (self.report_failure)(IngestFailure::Request {
                    timeout: error.is_timeout(),
                });
                return;
            }
        };
        let Some(receipt) = read_receipt(response).await else {
            (self.report_failure)(IngestFailure::UnverifiedReceipt { expected });
            return;
        };
        if receipt.ingested != expected || receipt.failed != 0 || !receipt.failures.is_empty() {
            (self.report_failure)(IngestFailure::IncompleteReceipt {
                expected,
                ingested: receipt.ingested,
                failed: receipt.failed,
                failure_details: receipt.failures.len(),
            });
        }
    }
}

#[derive(Deserialize)]
struct Receipt {
    ingested: usize,
    failed: usize,
    #[serde(default)]
    failures: Vec<IgnoredAny>,
}

async fn read_receipt(mut response: reqwest::Response) -> Option<Receipt> {
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        if chunk.len() > RECEIPT_BYTES - body.len() {
            return None;
        }
        body.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&body).ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use httpmock::prelude::{MockServer, POST};
    use serde_json::json;

    #[tokio::test]
    async fn flushes_at_event_and_byte_limits() {
        let server = MockServer::start_async().await;
        let count_flush = server
            .mock_async(|when, then| {
                when.method(POST).path("/ingest").body("[0,1]");
                then.status(200)
                    .json_body(json!({"ingested": 2, "failed": 0}));
            })
            .await;
        let byte_flush = server
            .mock_async(|when, then| {
                when.method(POST).path("/ingest").body("[123456]");
                then.status(200)
                    .json_body(json!({"ingested": 1, "failed": 0}));
            })
            .await;
        let pending_flush = server
            .mock_async(|when, then| {
                when.method(POST).path("/ingest").body("[2]");
                then.status(200)
                    .json_body(json!({"ingested": 1, "failed": 0}));
            })
            .await;
        let mut ingest = AxiomIngest::new(
            server.url("/ingest"),
            "test-token".into(),
            8,
            2,
            |failure| {
                panic!("unexpected ingest failure: {failure:?}");
            },
        )
        .unwrap();

        ingest.push(b"0".to_vec()).await;
        ingest.push(b"1".to_vec()).await;
        count_flush.assert_calls_async(1).await;

        ingest.push(b"123456".to_vec()).await;
        ingest.push(b"2".to_vec()).await;
        byte_flush.assert_calls_async(1).await;

        ingest.push(b"1234567".to_vec()).await;
        ingest.flush().await;
        pending_flush.assert_calls_async(1).await;
    }
}
