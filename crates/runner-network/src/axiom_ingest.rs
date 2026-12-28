//! Bounded Axiom delivery for Runner diagnostic sinks.

use std::{sync::Arc, time::Duration};

use reqwest::{Client, StatusCode, redirect::Policy};
use serde::{Deserialize, de::IgnoredAny};
use tokio::{
    sync::mpsc,
    time::{Instant, MissedTickBehavior, interval_at, timeout, timeout_at},
};
use tokio_util::{sync::CancellationToken, task::AbortOnDropHandle};

const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(15);
const RECEIPT_BYTES: usize = 64 * 1024;

/// Axiom US East 1 regional edge origin used for direct dataset ingestion.
pub const AXIOM_EDGE_ORIGIN: &str = "https://us-east-1.aws.edge.axiom.co";

/// Build an Axiom regional edge ingest endpoint URL for a dataset.
pub fn edge_ingest_url(origin: &str, dataset: &str) -> String {
    format!("{}/v1/ingest/{dataset}", origin.trim_end_matches('/'))
}

/// Safe metadata for reporting an unsuccessful diagnostic batch.
#[derive(Clone, Copy, Debug)]
pub enum IngestFailure {
    /// The supplied batch is empty, unserializable or exceeds a local limit.
    InvalidBatch,
    /// The server rejected the request with a non-success status.
    Rejected(StatusCode),
    /// The request failed before receiving a response.
    Request {
        /// Whether the request timed out.
        timeout: bool,
    },
    /// The caller's deadline expired while waiting for the upload or receipt.
    DeadlineExceeded,
    /// The caller stopped awaiting a send before its outcome was known.
    Interrupted,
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

/// Safe counters for one failed attempt. Never pass URLs, bodies or errors from
/// the HTTP client to the logging callback.
#[derive(Debug)]
pub struct FailedBatch {
    pub failure: IngestFailure,
    pub event_count: usize,
    pub body_bytes: usize,
    pub elapsed_ms: u128,
    pub mode: &'static str,
}

impl FailedBatch {
    /// A missing or unreadable reply does not establish rejection.
    pub fn outcome(&self) -> &'static str {
        match self.failure {
            IngestFailure::InvalidBatch => "invalid_batch",
            IngestFailure::Rejected(_) => "rejected",
            IngestFailure::DeadlineExceeded
            | IngestFailure::Interrupted
            | IngestFailure::Request { .. }
            | IngestFailure::UnverifiedReceipt { .. } => "unconfirmed",
            IngestFailure::IncompleteReceipt { .. } => "incomplete_receipt",
        }
    }
}

// An outer timeout or cancellation can drop the send after Axiom has read the POST.
// Keep the attempt unconfirmed until the send supplies a final result.
struct BatchAttempt<F: Fn(IngestFailure)> {
    report: F,
    failure: Option<IngestFailure>,
}

impl<F: Fn(IngestFailure)> Drop for BatchAttempt<F> {
    fn drop(&mut self) {
        if let Some(failure) = self.failure {
            (self.report)(failure);
        }
    }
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
    report_failure: Arc<dyn Fn(FailedBatch) + Send + Sync>,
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
        report_failure: impl Fn(FailedBatch) + Send + Sync + 'static,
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
            report_failure: Arc::new(report_failure),
            body: Vec::new(),
            events: 0,
        })
    }

    /// Share the connection pool and destination without copying pending events.
    pub fn new_batcher(&self) -> Self {
        Self {
            client: self.client.clone(),
            url: self.url.clone(),
            token: self.token.clone(),
            max_bytes: self.max_bytes,
            max_events: self.max_events,
            report_failure: self.report_failure.clone(),
            body: Vec::new(),
            events: 0,
        }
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
        let body = std::mem::take(&mut self.body);
        let _ = self.send_reported(Ok(body), expected, "queued", None).await;
    }

    /// Send a complete batch now. RPC callers may acknowledge only a matching receipt.
    pub async fn ingest_confirmed(&self, events: &[serde_json::Value]) -> bool {
        self.send_reported(self.encode(events), events.len(), "receipt_required", None)
            .await
            .is_ok()
    }

    /// Apply the RPC work deadline inside the same accounting boundary as HTTP.
    /// The caller retains its terminal response budget.
    ///
    /// # Errors
    /// Returns the failure, including expiry of the caller's own deadline.
    pub async fn ingest_confirmed_until(
        &self,
        events: &[serde_json::Value],
        deadline: Instant,
    ) -> Result<(), IngestFailure> {
        self.send_reported(
            self.encode(events),
            events.len(),
            "receipt_required",
            Some(deadline),
        )
        .await
    }

    async fn send_reported(
        &self,
        body: Result<Vec<u8>, IngestFailure>,
        event_count: usize,
        mode: &'static str,
        deadline: Option<Instant>,
    ) -> Result<(), IngestFailure> {
        let started = Instant::now();
        let body_bytes = body.as_ref().map_or(0, Vec::len);
        let mut attempt = BatchAttempt {
            failure: Some(IngestFailure::Interrupted),
            report: |failure| {
                (self.report_failure)(FailedBatch {
                    failure,
                    event_count,
                    body_bytes,
                    elapsed_ms: started.elapsed().as_millis(),
                    mode,
                })
            },
        };
        let send = async { self.send(body?, event_count).await.map(|_| ()) };
        let result = match deadline {
            Some(deadline) => timeout_at(deadline, send)
                .await
                .unwrap_or(Err(IngestFailure::DeadlineExceeded)),
            None => send.await,
        };
        attempt.failure = result.err();
        result
    }

    /// Return the HTTP status only after verifying the full receipt.
    pub async fn ingest_batch(
        &self,
        events: &[serde_json::Value],
    ) -> Result<StatusCode, IngestFailure> {
        self.send(self.encode(events)?, events.len()).await
    }

    fn encode(&self, events: &[serde_json::Value]) -> Result<Vec<u8>, IngestFailure> {
        if events.is_empty() || events.len() > self.max_events {
            return Err(IngestFailure::InvalidBatch);
        }
        let body = serde_json::to_vec(events).map_err(|_| IngestFailure::InvalidBatch)?;
        if body.len() > self.max_bytes {
            return Err(IngestFailure::InvalidBatch);
        }
        Ok(body)
    }

    async fn send(&self, body: Vec<u8>, expected: usize) -> Result<StatusCode, IngestFailure> {
        let result = self
            .client
            .post(&self.url)
            .bearer_auth(&self.token)
            .header(reqwest::header::CONTENT_TYPE, "application/json")
            .body(body)
            .send()
            .await;
        let mut response = match result {
            Ok(response) if response.status().is_success() => response,
            Ok(response) => {
                return Err(IngestFailure::Rejected(response.status()));
            }
            Err(error) => {
                return Err(IngestFailure::Request {
                    timeout: error.is_timeout(),
                });
            }
        };
        let Some(receipt) = read_receipt(&mut response).await else {
            return Err(IngestFailure::UnverifiedReceipt { expected });
        };
        if receipt.ingested != expected || receipt.failed != 0 || !receipt.failures.is_empty() {
            return Err(IngestFailure::IncompleteReceipt {
                expected,
                ingested: receipt.ingested,
                failed: receipt.failed,
                failure_details: receipt.failures.len(),
            });
        }
        Ok(response.status())
    }
}

#[derive(Deserialize)]
struct Receipt {
    ingested: usize,
    failed: usize,
    #[serde(default)]
    failures: Vec<IgnoredAny>,
}

async fn read_receipt(response: &mut reqwest::Response) -> Option<Receipt> {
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
    use std::sync::atomic::{AtomicUsize, Ordering};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;
    use tokio::sync::oneshot;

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

    struct NotifyingItem {
        payload: Vec<u8>,
        on_read: Option<oneshot::Sender<()>>,
    }

    impl IngestItem for NotifyingItem {
        fn events(&mut self) -> impl Iterator<Item = Vec<u8>> + Send {
            if let Some(on_read) = self.on_read.take() {
                let _ = on_read.send(());
            }
            std::iter::once(std::mem::take(&mut self.payload))
        }
    }

    // Pause and advance the Tokio timer inline before resuming so awakened
    // reqwest I/O runs on the live clock.
    async fn advance_timer_phase(duration: Duration) {
        tokio::time::pause();
        let before = Instant::now();
        let mut advance = std::pin::pin!(tokio::time::advance(duration));
        let advanced =
            std::future::poll_fn(|cx| std::task::Poll::Ready(advance.as_mut().poll(cx))).await;
        let elapsed = before.elapsed();
        tokio::time::resume();
        assert_eq!(
            elapsed, duration,
            "the timer phase must advance before yielding"
        );
        if advanced.is_pending() {
            advance.await;
        }
    }

    async fn read_one_post(listener: &TcpListener, expected_ingested: usize) -> String {
        let (mut stream, _) = listener.accept().await.unwrap();
        let mut raw = Vec::new();
        let mut buf = [0u8; 4096];
        loop {
            let n = stream.read(&mut buf).await.unwrap();
            assert!(n > 0, "connection closed before complete HTTP POST");
            raw.extend_from_slice(&buf[..n]);
            if let Some(header_end) = raw.windows(4).position(|window| window == b"\r\n\r\n") {
                let headers = String::from_utf8_lossy(&raw[..header_end]);
                let content_len = headers
                    .lines()
                    .find_map(|line| {
                        let (name, value) = line.split_once(':')?;
                        name.eq_ignore_ascii_case("content-length")
                            .then(|| value.trim().parse::<usize>().ok())
                            .flatten()
                    })
                    .expect("HTTP POST should include Content-Length");
                if raw.len() >= header_end + 4 + content_len {
                    let body = String::from_utf8(
                        raw[header_end + 4..header_end + 4 + content_len].to_vec(),
                    )
                    .unwrap();
                    let receipt = format!(r#"{{"ingested":{expected_ingested},"failed":0}}"#);
                    let response = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{receipt}",
                        receipt.len(),
                    );
                    stream.write_all(response.as_bytes()).await.unwrap();
                    return body;
                }
            }
        }
    }

    #[tokio::test]
    async fn spawn_defers_first_interval_tick_and_flushes_at_interval() {
        static FAILURES: AtomicUsize = AtomicUsize::new(0);
        fn record_failure(failure: FailedBatch) {
            FAILURES.fetch_add(1, Ordering::SeqCst);
            panic!("unexpected ingest failure: {failure:?}");
        }

        FAILURES.store(0, Ordering::SeqCst);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let ingest = AxiomIngest::new(
            format!("http://{addr}/ingest"),
            "test-token".into(),
            64,
            10,
            record_failure,
        )
        .unwrap();
        let flush_interval = Duration::from_secs(60);
        let (first_seen_tx, first_seen_rx) = oneshot::channel();
        let (second_seen_tx, second_seen_rx) = oneshot::channel();
        let (queue, guard) = ingest.spawn(4, flush_interval);

        queue
            .try_send(NotifyingItem {
                payload: b"1".to_vec(),
                on_read: Some(first_seen_tx),
            })
            .unwrap();
        first_seen_rx.await.unwrap();
        tokio::task::yield_now().await;

        queue
            .try_send(NotifyingItem {
                payload: b"2".to_vec(),
                on_read: Some(second_seen_tx),
            })
            .unwrap();
        second_seen_rx.await.unwrap();
        tokio::task::yield_now().await;

        advance_timer_phase(flush_interval).await;

        let body = timeout(Duration::from_secs(5), read_one_post(&listener, 2))
            .await
            .expect("periodic interval tick should flush buffered items");
        assert_eq!(body, "[1,2]");

        guard.shutdown().await;
        assert_eq!(FAILURES.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn edge_ingest_url_formats_edge_path() {
        assert_eq!(
            edge_ingest_url(AXIOM_EDGE_ORIGIN, "vm0-sandbox-op-log-prod"),
            "https://us-east-1.aws.edge.axiom.co/v1/ingest/vm0-sandbox-op-log-prod"
        );
        assert_eq!(
            edge_ingest_url("http://127.0.0.1:8080/", "vm0-web-logs-dev"),
            "http://127.0.0.1:8080/v1/ingest/vm0-web-logs-dev"
        );
    }
}
