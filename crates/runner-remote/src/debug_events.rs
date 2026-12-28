//! Best-effort agent diagnostics owned by the Runner process.

mod reduce;

use std::sync::Arc;
use std::time::Duration;

use chrono::{DateTime, SecondsFormat, Utc};
use runner_network::axiom_ingest::{
    AXIOM_EDGE_ORIGIN, AxiomIngest, IngestFailure, IngestItem, edge_ingest_url,
};
use runner_rpc_proto::debug_events::{MAX_BATCH_BYTES, MAX_BATCH_EVENTS, RPC_TIMEOUT, read_batch};
use runner_rpc_proto::{ErrorCode, Response, ResponseWriter};
use runner_types::ids::RunId;
use serde::{Deserialize, Serialize};
use serde_json::value::RawValue;
use tokio::{
    sync::{OwnedSemaphorePermit, Semaphore, mpsc},
    time::Instant,
};

use crate::guest_rpc::Scope;

pub use runner_network::axiom_ingest::IngestGuard as Guard;

const QUEUE_BYTES: usize = 8 * MAX_BATCH_BYTES;
const QUEUE_BATCHES: usize = 128;
const INGEST_BYTES: usize = 4 * 1024 * 1024;
const INGEST_EVENTS: usize = 50;
const FLUSH_INTERVAL: Duration = Duration::from_secs(5);

struct Batch {
    run_id: RunId,
    user_id: Arc<str>,
    received_at: DateTime<Utc>,
    data: Vec<u8>,
    _budget: OwnedSemaphorePermit,
}

impl IngestItem for Batch {
    fn events(&mut self) -> impl Iterator<Item = Vec<u8>> + Send {
        let run_id = self.run_id;
        let user_id = self.user_id.as_ref();
        let received_at = self.received_at.to_rfc3339_opts(SecondsFormat::Nanos, true);
        self.data
            .split(|&byte| byte == b'\n')
            .filter_map(move |event| axiom_event(run_id, user_id, &received_at, event))
    }
}

#[cfg(test)]
type Clock = Arc<dyn Fn() -> DateTime<Utc> + Send + Sync>;

#[derive(Clone)]
pub struct Sink {
    queue: mpsc::Sender<Batch>,
    budget: Arc<Semaphore>,
    #[cfg(test)]
    clock: Clock,
}

#[derive(Clone)]
pub(crate) struct RunSink {
    sink: Sink,
    run_id: RunId,
    user_id: Arc<str>,
}

impl Sink {
    pub fn from_env() -> Option<(Self, Guard)> {
        let token = std::env::var("AXIOM_TOKEN_SESSIONS").ok()?;
        let suffix = std::env::var("AXIOM_DATASET_SUFFIX").ok()?;
        if token.is_empty() || !matches!(suffix.as_str(), "prod" | "dev") {
            return None;
        }
        let url = edge_ingest_url(AXIOM_EDGE_ORIGIN, &format!("vm0-agent-run-events-{suffix}"));
        match Self::start(url, token) {
            Ok(runtime) => Some(runtime),
            Err(_) => {
                tracing::warn!("debug event Axiom client initialization failed");
                None
            }
        }
    }

    fn spawn_ingest(
        url: String,
        token: String,
    ) -> Result<(mpsc::Sender<Batch>, Guard), reqwest::Error> {
        let ingest = AxiomIngest::new(url, token, INGEST_BYTES, INGEST_EVENTS, |batch| {
            report_ingest_failure(batch.failure)
        })?;
        Ok(ingest.spawn(QUEUE_BATCHES, FLUSH_INTERVAL))
    }

    pub(crate) fn start(url: String, token: String) -> Result<(Self, Guard), reqwest::Error> {
        let (queue, guard) = Self::spawn_ingest(url, token)?;
        Ok((
            Self {
                queue,
                budget: Arc::new(Semaphore::new(QUEUE_BYTES)),
                #[cfg(test)]
                clock: Arc::new(Utc::now),
            },
            guard,
        ))
    }

    #[cfg(test)]
    pub(crate) fn start_with_clock(
        url: String,
        token: String,
        clock: Clock,
    ) -> Result<(Self, Guard), reqwest::Error> {
        let (queue, guard) = Self::spawn_ingest(url, token)?;
        Ok((
            Self {
                queue,
                budget: Arc::new(Semaphore::new(QUEUE_BYTES)),
                clock,
            },
            guard,
        ))
    }

    #[cfg(test)]
    fn now(&self) -> DateTime<Utc> {
        (self.clock)()
    }

    #[cfg(not(test))]
    fn now(&self) -> DateTime<Utc> {
        let _ = self;
        Utc::now()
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
        let received_at = self.sink.now();
        self.sink
            .queue
            .try_send(Batch {
                run_id: self.run_id,
                user_id: self.user_id.clone(),
                received_at,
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
    #[serde(rename = "_time")]
    time: &'a str,
    run_id: RunId,
    user_id: &'a str,
    sequence_number: u32,
    event_type: &'a str,
    event_data: &'a RawValue,
}

fn axiom_event(run_id: RunId, user_id: &str, time: &str, event: &[u8]) -> Option<Vec<u8>> {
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
        time,
        run_id,
        user_id,
        sequence_number: metadata.sequence_number,
        event_type: &metadata.event_type,
        event_data: reduced.as_deref().unwrap_or(raw),
    })
    .ok()
}

fn report_ingest_failure(failure: IngestFailure) {
    match failure {
        IngestFailure::InvalidBatch => tracing::warn!("invalid Axiom batch"),
        IngestFailure::Rejected(status) => {
            tracing::warn!(status = %status, "debug event Axiom ingest rejected");
        }
        IngestFailure::DeadlineExceeded => tracing::warn!("debug event Axiom ingest timed out"),
        IngestFailure::Interrupted => tracing::warn!("debug event Axiom ingest interrupted"),
        IngestFailure::Request { timeout } => {
            tracing::warn!(timeout, "debug event Axiom ingest failed");
        }
        IngestFailure::UnverifiedReceipt { expected } => {
            tracing::warn!(
                expected,
                "debug event Axiom ingest receipt could not be verified"
            );
        }
        IngestFailure::IncompleteReceipt {
            expected,
            ingested,
            failed,
            failure_details,
        } => {
            tracing::warn!(
                expected,
                ingested,
                failed,
                failure_details,
                "debug event Axiom ingest receipt reported incomplete delivery"
            );
        }
    }
}
