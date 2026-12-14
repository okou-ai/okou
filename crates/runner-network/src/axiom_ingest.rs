//! Bounded Axiom delivery for Runner diagnostic sinks.

use std::time::Duration;

use reqwest::{Client, StatusCode, redirect::Policy};
use serde::{Deserialize, de::IgnoredAny};
use tokio::{
    sync::mpsc,
    time::{Instant, MissedTickBehavior, interval_at, timeout},
};
use tokio_util::{sync::CancellationToken, task::AbortOnDropHandle};

const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(15);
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

/// An accepted diagnostic item that the worker owns through all its event pushes.
pub trait IngestItem: Send + 'static {
    /// Yield the item's serialized events in delivery order.
    fn events(&mut self) -> impl Iterator<Item = Vec<u8>> + Send;
}

/// Owns a direct diagnostic worker and aborts it on drop.
pub struct IngestGuard {
    close: CancellationToken,
    worker: AbortOnDropHandle<()>,
}

impl IngestGuard {
    /// Close admission and attempt to drain and flush for up to 15 seconds.
    pub async fn shutdown(mut self) {
        self.close.cancel();
        let _ = timeout(SHUTDOWN_TIMEOUT, &mut self.worker).await;
    }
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

    /// Start a bounded queue that flushes using the sink's positive interval.
    ///
    /// # Panics
    /// Panics outside a Tokio runtime or for an invalid channel capacity.
    pub fn spawn<T: IngestItem>(
        self,
        capacity: usize,
        flush_interval: Duration,
    ) -> (mpsc::Sender<T>, IngestGuard) {
        let (queue, receiver) = mpsc::channel(capacity);
        let close = CancellationToken::new();
        let worker = AbortOnDropHandle::new(tokio::spawn(self.dispatch(
            receiver,
            close.clone(),
            flush_interval,
        )));
        (queue, IngestGuard { close, worker })
    }

    async fn dispatch<T: IngestItem>(
        mut self,
        mut queue: mpsc::Receiver<T>,
        close: CancellationToken,
        flush_interval: Duration,
    ) {
        let mut tick = interval_at(Instant::now() + flush_interval, flush_interval);
        tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
        let mut draining = false;
        loop {
            let item = tokio::select! {
                () = close.cancelled(), if !draining => {
                    queue.close();
                    draining = true;
                    continue;
                }
                _ = tick.tick(), if !draining => {
                    self.flush().await;
                    continue;
                }
                item = queue.recv() => item,
            };
            let Some(mut item) = item else {
                self.flush().await;
                return;
            };
            for event in item.events() {
                self.push(event).await;
            }
        }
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

    struct RawItem(Vec<u8>);

    impl IngestItem for RawItem {
        fn events(&mut self) -> impl Iterator<Item = Vec<u8>> + Send {
            std::iter::once(std::mem::take(&mut self.0))
        }
    }

    #[tokio::test]
    async fn spawn_defers_first_interval_tick_so_initial_items_batch_together() {
        let server = MockServer::start_async().await;
        let combined = server
            .mock_async(|when, then| {
                when.method(POST).path("/ingest").body("[1,2]");
                then.status(200)
                    .json_body(json!({"ingested": 2, "failed": 0}));
            })
            .await;
        let ingest = AxiomIngest::new(
            server.url("/ingest"),
            "test-token".into(),
            64,
            10,
            |failure| {
                panic!("unexpected ingest failure: {failure:?}");
            },
        )
        .unwrap();
        let (queue, guard) = ingest.spawn(4, Duration::from_secs(60));
        queue.try_send(RawItem(b"1".to_vec())).unwrap();
        queue.try_send(RawItem(b"2".to_vec())).unwrap();
        guard.shutdown().await;
        combined.assert_calls_async(1).await;
    }
}
