//! Best-effort agent diagnostics owned by the Runner process.

mod reduce;

use std::sync::Arc;
use std::time::Duration;

use reqwest::{Client, redirect::Policy};
use runner_rpc_proto::debug_events::{MAX_BATCH_BYTES, MAX_BATCH_EVENTS, RPC_TIMEOUT, read_batch};
use runner_rpc_proto::{ErrorCode, Response, ResponseWriter};
use runner_types::ids::RunId;
use serde::{Deserialize, Serialize, de::IgnoredAny};
use serde_json::value::RawValue;
use tokio::{
    sync::{OwnedSemaphorePermit, Semaphore, mpsc},
    time::{Instant, MissedTickBehavior, interval},
};
use tokio_util::{sync::CancellationToken, task::AbortOnDropHandle};

use crate::guest_rpc::Scope;

const QUEUE_BYTES: usize = 8 * MAX_BATCH_BYTES;
const QUEUE_BATCHES: usize = 128;
const INGEST_BYTES: usize = 4 * 1024 * 1024;
const INGEST_EVENTS: usize = 50;
const INGEST_RECEIPT_BYTES: usize = 64 * 1024;
const FLUSH_INTERVAL: Duration = Duration::from_secs(5);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(15);

struct Batch {
    run_id: RunId,
    user_id: Arc<str>,
    data: Vec<u8>,
    _budget: OwnedSemaphorePermit,
}

#[derive(Clone)]
pub struct Sink {
    queue: mpsc::Sender<Batch>,
    budget: Arc<Semaphore>,
}

#[derive(Clone)]
pub(crate) struct RunSink {
    sink: Sink,
    run_id: RunId,
    user_id: Arc<str>,
}

pub struct Guard {
    close: CancellationToken,
    worker: AbortOnDropHandle<()>,
}

impl Guard {
    pub async fn shutdown(mut self) {
        self.close.cancel();
        let _ = tokio::time::timeout(SHUTDOWN_TIMEOUT, &mut self.worker).await;
    }
}

impl Sink {
    pub fn from_env() -> Option<(Self, Guard)> {
        let token = std::env::var("AXIOM_TOKEN_SESSIONS").ok()?;
        let suffix = std::env::var("AXIOM_DATASET_SUFFIX").ok()?;
        if token.is_empty() || !matches!(suffix.as_str(), "prod" | "dev") {
            return None;
        }
        let url = format!("https://api.axiom.co/v1/datasets/vm0-agent-run-events-{suffix}/ingest");
        match Self::start(url, token) {
            Ok(runtime) => Some(runtime),
            Err(_) => {
                tracing::warn!("debug event Axiom client initialization failed");
                None
            }
        }
    }

    pub(crate) fn start(url: String, token: String) -> Result<(Self, Guard), reqwest::Error> {
        let client = Client::builder()
            .timeout(REQUEST_TIMEOUT)
            .redirect(Policy::none())
            .build()?;
        let (queue, receiver) = mpsc::channel(QUEUE_BATCHES);
        let close = CancellationToken::new();
        let worker = AbortOnDropHandle::new(tokio::spawn(dispatcher(
            client,
            url,
            token,
            receiver,
            close.clone(),
        )));
        Ok((
            Self {
                queue,
                budget: Arc::new(Semaphore::new(QUEUE_BYTES)),
            },
            Guard { close, worker },
        ))
    }

    pub(crate) fn for_run(&self, run_id: RunId, sandbox_token: &str) -> Option<RunSink> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Claims {
            scope: String,
            run_id: RunId,
            user_id: String,
        }

        let claims = crate::guest_rpc::decode_published_token_claims::<Claims>(sandbox_token)?;
        if claims.scope != "sandbox" || claims.run_id != run_id || claims.user_id.is_empty() {
            return None;
        }
        Some(RunSink {
            sink: self.clone(),
            run_id,
            user_id: claims.user_id.into(),
        })
    }
}

impl RunSink {
    fn enqueue(
        &self,
        mut data: Vec<u8>,
        mut reservation: OwnedSemaphorePermit,
    ) -> Result<(), ErrorCode> {
        if data.pop() != Some(b'\n') {
            return Err(ErrorCode::InvalidRequest);
        }
        if data
            .split(|&byte| byte == b'\n')
            .enumerate()
            .any(|(index, row)| index >= MAX_BATCH_EVENTS || row.first() != Some(&b'{'))
        {
            return Err(ErrorCode::InvalidRequest);
        }
        let budget = reservation
            .split(data.len())
            .ok_or(ErrorCode::ResourceExhausted)?;
        self.sink
            .queue
            .try_send(Batch {
                run_id: self.run_id,
                user_id: self.user_id.clone(),
                data,
                _budget: budget,
            })
            .map_err(|_| ErrorCode::ResourceExhausted)
    }

    pub(crate) async fn receive(
        &self,
        mut input: Box<dyn sandbox::GuestRpcStream>,
        params: &RawValue,
        started: Instant,
        scope: Scope,
    ) {
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Params {}

        let scope = Scope {
            deadline: scope.deadline.min(started + RPC_TIMEOUT),
            ..scope
        };
        if serde_json::from_str::<Params>(params.get()).is_err() {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        }
        // Reserve capacity before reading an untrusted stream, including across
        // assignments. Admission releases the unused portion of the reservation.
        let Ok(reservation) =
            Arc::clone(&self.sink.budget).try_acquire_many_owned(MAX_BATCH_BYTES as u32)
        else {
            scope.error(input, ErrorCode::ResourceExhausted).await;
            return;
        };
        let admission = match scope.wait(read_batch(&mut input)).await {
            Some(Ok(data)) => self.enqueue(data, reservation),
            Some(Err(_)) => Err(ErrorCode::InvalidRequest),
            None => return,
        };
        if let Err(error) = admission {
            scope.error(input, error).await;
            return;
        }
        let mut writer = ResponseWriter::new(input);
        let response = Response::Result {
            data: RawValue::NULL.to_owned(),
        };
        let _ = scope.wait(writer.send(&response)).await;
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct EventMetadata {
    #[serde(rename = "type")]
    event_type: String,
    sequence_number: u32,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct AxiomEvent<'a> {
    run_id: RunId,
    user_id: &'a str,
    sequence_number: u32,
    event_type: &'a str,
    event_data: &'a RawValue,
}

fn axiom_event(run_id: RunId, user_id: &str, event: &[u8]) -> Option<Vec<u8>> {
    let raw: &RawValue = serde_json::from_slice(event).ok()?;
    let metadata: EventMetadata = serde_json::from_str(raw.get()).ok()?;
    // Run detail and its pagination cursors use the webhook's signed integer range.
    if metadata.sequence_number > i32::MAX as u32
        || metadata.event_type.is_empty()
        || metadata.event_type.len() > 256
    {
        return None;
    }
    let reduced = reduce::event_data(raw, &metadata).ok()?;
    serde_json::to_vec(&AxiomEvent {
        run_id,
        user_id,
        sequence_number: metadata.sequence_number,
        event_type: &metadata.event_type,
        event_data: reduced.as_deref().unwrap_or(raw),
    })
    .ok()
}

struct Ingest {
    client: Client,
    url: String,
    token: String,
    body: Vec<u8>,
    events: usize,
}

#[derive(Deserialize)]
struct IngestReceipt {
    ingested: usize,
    failed: usize,
    #[serde(default)]
    failures: Vec<IgnoredAny>,
}

async fn read_ingest_receipt(mut response: reqwest::Response) -> Option<IngestReceipt> {
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        if chunk.len() > INGEST_RECEIPT_BYTES - body.len() {
            return None;
        }
        body.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&body).ok()
}

impl Ingest {
    async fn push(&mut self, event: Vec<u8>) {
        if self.body.len() + event.len() + 2 > INGEST_BYTES {
            self.flush().await;
        }
        if event.len() + 2 > INGEST_BYTES {
            return;
        }
        self.body.push(if self.events == 0 { b'[' } else { b',' });
        self.body.extend_from_slice(&event);
        self.events += 1;
        if self.events == INGEST_EVENTS {
            self.flush().await;
        }
    }

    async fn flush(&mut self) {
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
                tracing::warn!(status = %response.status(), "debug event Axiom ingest rejected");
                return;
            }
            Err(error) => {
                tracing::warn!(
                    timeout = error.is_timeout(),
                    "debug event Axiom ingest failed"
                );
                return;
            }
        };
        let Some(receipt) = read_ingest_receipt(response).await else {
            tracing::warn!(
                expected,
                "debug event Axiom ingest receipt could not be verified"
            );
            return;
        };
        if receipt.ingested != expected || receipt.failed != 0 || !receipt.failures.is_empty() {
            tracing::warn!(
                expected,
                ingested = receipt.ingested,
                failed = receipt.failed,
                failure_details = receipt.failures.len(),
                "debug event Axiom ingest receipt reported incomplete delivery"
            );
        }
    }
}

async fn dispatcher(
    client: Client,
    url: String,
    token: String,
    mut queue: mpsc::Receiver<Batch>,
    close: CancellationToken,
) {
    let mut ingest = Ingest {
        client,
        url,
        token,
        body: Vec::new(),
        events: 0,
    };
    let mut tick = interval(FLUSH_INTERVAL);
    tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
    let mut draining = false;
    loop {
        let batch = tokio::select! {
            () = close.cancelled(), if !draining => {
                queue.close();
                draining = true;
                continue;
            }
            _ = tick.tick(), if !draining => {
                ingest.flush().await;
                continue;
            }
            batch = queue.recv() => batch,
        };
        let Some(batch) = batch else {
            ingest.flush().await;
            return;
        };
        for event in batch.data.split(|&byte| byte == b'\n') {
            if let Some(event) = axiom_event(batch.run_id, &batch.user_id, event) {
                ingest.push(event).await;
            }
        }
    }
}
