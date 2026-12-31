//! Guest and Runner diagnostics share fixed host-owned destinations.
mod events;
mod evidence;
mod host;
mod network;
#[cfg(test)]
mod tests;

pub use host::HostSink;

use crate::guest_rpc::{Scope, standard_request_deadline};
use runner_network::axiom_ingest::{
    AXIOM_EDGE_ORIGIN, AxiomIngest, IngestFailure, IngestGuard, IngestItem, edge_ingest_url,
};
use runner_rpc_proto::{Delivery, ErrorCode, Request, Response, ResponseWriter};
use runner_types::{ids::RunId, types::ExecutionContext};
use sandbox::GuestRpcStream;
use serde_json::value::{RawValue, to_raw_value};
use std::{sync::Arc, time::Duration};
use tokio::{
    sync::{OwnedSemaphorePermit, Semaphore, mpsc},
    time::Instant,
};

const INGEST_MAX_BYTES: usize = 4 * 1024 * 1024;
const GUEST_QUEUE_BATCHES: usize = 256;
const GUEST_QUEUE_BYTES: usize = 4 * 1024 * 1024;
const GUEST_FLUSH_INTERVAL: Duration = Duration::from_secs(1);

struct QueuedBatch {
    rows: Vec<Vec<u8>>,
    _budget: OwnedSemaphorePermit,
}

impl IngestItem for QueuedBatch {
    fn events(&mut self) -> impl Iterator<Item = Vec<u8>> + Send {
        std::mem::take(&mut self.rows).into_iter()
    }
}

pub(super) struct GuestQueue {
    tx: mpsc::Sender<QueuedBatch>,
    budget: Arc<Semaphore>,
}

impl GuestQueue {
    fn spawn(ingest: AxiomIngest) -> (Self, IngestGuard) {
        let (tx, guard) = ingest.spawn(GUEST_QUEUE_BATCHES, GUEST_FLUSH_INTERVAL);
        (
            Self {
                tx,
                budget: Arc::new(Semaphore::new(GUEST_QUEUE_BYTES)),
            },
            guard,
        )
    }

    fn enqueue(&self, rows: &[serde_json::Value]) -> Result<(), ErrorCode> {
        let mut encoded = Vec::with_capacity(rows.len());
        let mut total_bytes = 0usize;
        for row in rows {
            let bytes = serde_json::to_vec(row).map_err(|_| ErrorCode::InvalidRequest)?;
            if bytes.len() + 2 > INGEST_MAX_BYTES {
                return Err(ErrorCode::InvalidRequest);
            }
            total_bytes = total_bytes
                .checked_add(bytes.len())
                .ok_or(ErrorCode::InvalidRequest)?;
            encoded.push(bytes);
        }
        if total_bytes == 0 || total_bytes > GUEST_QUEUE_BYTES {
            return Err(ErrorCode::InvalidRequest);
        }
        let permit_bytes = u32::try_from(total_bytes).map_err(|_| ErrorCode::InvalidRequest)?;
        let budget = Arc::clone(&self.budget)
            .try_acquire_many_owned(permit_bytes)
            .map_err(|_| ErrorCode::ResourceExhausted)?;
        self.tx
            .try_send(QueuedBatch {
                rows: encoded,
                _budget: budget,
            })
            .map_err(|_| ErrorCode::ResourceExhausted)
    }
}

/// Owns the Runner-wide background workers for queued ordinary Guest telemetry.
pub struct Guard {
    system: IngestGuard,
    metrics: IngestGuard,
    operations: IngestGuard,
}

impl Guard {
    /// Close admission and attempt to drain and flush all ordinary Guest telemetry queues.
    pub async fn shutdown(self) {
        tokio::join!(
            self.system.shutdown(),
            self.metrics.shutdown(),
            self.operations.shutdown(),
        );
    }
}

#[derive(Clone)]
pub struct Sink(Arc<Destinations>);

struct Destinations {
    session_id: String,
    guest_system: GuestQueue,
    guest_metrics: GuestQueue,
    guest_operations: GuestQueue,
    metrics: AxiomIngest,
    operations: AxiomIngest,
    network: AxiomIngest,
}

struct Job {
    run: RunId,
    debug_run: bool,
    user: String,
    framework: String,
    subscription: Option<String>,
}

struct Assignment {
    job: Job,
    sandbox: String,
    // One synchronous, time-sensitive OOM evidence upload at a time.
    incident: Semaphore,
}

#[derive(Clone)]
pub(crate) struct RunSink {
    destinations: Arc<Destinations>,
    assignment: Arc<Assignment>,
}

impl Sink {
    #[cfg(feature = "test-support")]
    pub fn for_test(origin: &str) -> Result<(Self, Guard), reqwest::Error> {
        Self::new(origin, "host-only", "dev", "session".into())
    }

    pub fn from_env(session_id: String) -> Option<(Self, Guard)> {
        let token = std::env::var("AXIOM_TOKEN_TELEMETRY").unwrap_or_default();
        let suffix = std::env::var("AXIOM_DATASET_SUFFIX").unwrap_or_default();
        if token.trim().is_empty() || !matches!(suffix.as_str(), "prod" | "dev") {
            tracing::warn!("direct telemetry disabled: missing or invalid Axiom configuration");
            return None;
        }
        Self::new(AXIOM_EDGE_ORIGIN, &token, &suffix, session_id)
            .map_err(|_| {
                tracing::warn!("telemetry Axiom client initialization failed");
            })
            .ok()
    }

    pub(crate) fn new(
        origin: &str,
        token: &str,
        suffix: &str,
        session_id: String,
    ) -> Result<(Self, Guard), reqwest::Error> {
        let destination = |dataset: &'static str| {
            AxiomIngest::new(
                edge_ingest_url(origin, &format!("vm0-{dataset}-{suffix}")),
                token.to_owned(),
                INGEST_MAX_BYTES,
                runner_network::network_logs::NETWORK_LOG_UPLOAD_MAX_BATCH_ENTRIES + 1,
                move |batch| {
                    tracing::warn!(
                        sink = dataset,
                        delivery_mode = batch.mode,
                        event_count = batch.event_count,
                        body_bytes = batch.body_bytes,
                        elapsed_ms = batch.elapsed_ms,
                        outcome = batch.outcome(),
                        failure = ?batch.failure,
                        "telemetry ingest failed"
                    )
                },
            )
        };
        let system = destination("sandbox-telemetry-system")?;
        let metrics = destination("sandbox-telemetry-metrics")?;
        let operations = destination("sandbox-op-log")?;
        let network = destination("sandbox-telemetry-network")?;
        let (guest_system, system_guard) = GuestQueue::spawn(system);
        let (guest_metrics, metrics_guard) = GuestQueue::spawn(metrics.new_batcher());
        let (guest_operations, operations_guard) = GuestQueue::spawn(operations.new_batcher());
        Ok((
            Self(Arc::new(Destinations {
                session_id,
                guest_system,
                guest_metrics,
                guest_operations,
                metrics,
                operations,
                network,
            })),
            Guard {
                system: system_guard,
                metrics: metrics_guard,
                operations: operations_guard,
            },
        ))
    }

    /// Independent batching for dispatches, including attempts without an assigned job.
    pub fn operation_batcher(&self) -> AxiomIngest {
        self.0.operations.new_batcher()
    }

    pub(crate) fn for_run(&self, context: &ExecutionContext, sandbox: &str) -> Option<RunSink> {
        Some(RunSink {
            destinations: self.0.clone(),
            assignment: Arc::new(Assignment {
                job: Job::from_context(context)?,
                sandbox: sandbox.to_owned(),
                incident: Semaphore::new(1),
            }),
        })
    }
}

impl RunSink {
    pub(crate) async fn dispatch(
        &self,
        input: Box<dyn GuestRpcStream>,
        request: Request,
        started: Instant,
        scope: Scope,
    ) {
        let Some(deadline) =
            standard_request_deadline(request.remaining_ms, started, scope.deadline)
        else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        let scope = Scope { deadline, ..scope };
        let Ok(batch) = serde_json::from_str::<events::Batch>(request.params.get()) else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        let work_deadline =
            deadline - Duration::from_millis(runner_rpc_proto::STANDARD_TERMINAL_RESERVE_MS);
        match batch {
            events::Batch::OomEvidence(raw) => {
                self.dispatch_incident(input, &raw, started, work_deadline, scope)
                    .await;
            }
            ordinary => {
                self.dispatch_ordinary(input, ordinary, work_deadline, scope)
                    .await;
            }
        }
    }

    async fn dispatch_ordinary(
        &self,
        input: Box<dyn GuestRpcStream>,
        batch: events::Batch,
        work_deadline: Instant,
        scope: Scope,
    ) {
        let Some((queue, rows)) = batch.prepare_ordinary(&self.destinations, &self.assignment)
        else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        if Instant::now() >= work_deadline {
            scope.error(input, ErrorCode::TimedOut).await;
            return;
        }
        if scope.cancelled.is_cancelled() || scope.sandbox_cancelled.is_cancelled() {
            return;
        }
        if let Err(code) = queue.enqueue(&rows) {
            scope.error(input, code).await;
            return;
        }
        let Ok(data) = to_raw_value(&serde_json::json!({"ingested": true})) else {
            return;
        };
        let _ = scope
            .wait(ResponseWriter::new(input).send(&Response::Result { data }))
            .await;
    }

    async fn dispatch_incident(
        &self,
        input: Box<dyn GuestRpcStream>,
        raw: &RawValue,
        started: Instant,
        work_deadline: Instant,
        scope: Scope,
    ) {
        let Ok(_permit) = self.assignment.incident.try_acquire() else {
            scope.error(input, ErrorCode::ResourceExhausted).await;
            return;
        };
        let Some(rows) = events::prepare_incident(raw, &self.assignment) else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        // An incident has a shorter independent Guest timeout. Release its
        // slot before another bounded evidence attempt can arrive.
        let budget = Duration::from_millis(
            api_contracts::generated::constants::runners::AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS,
        );
        let work_deadline = work_deadline.min(started + budget - Duration::from_millis(100));
        if Instant::now() >= work_deadline {
            scope.error(input, ErrorCode::TimedOut).await;
            return;
        }
        let Some(result) = scope
            .wait(
                self.destinations
                    .metrics
                    .ingest_confirmed_until(&rows, work_deadline),
            )
            .await
        else {
            return;
        };
        let response = match result {
            Ok(()) => {
                let Ok(data) = to_raw_value(&serde_json::json!({"oomEvidenceVersion": 1})) else {
                    return;
                };
                Response::Result { data }
            }
            Err(IngestFailure::DeadlineExceeded) => {
                Response::error(ErrorCode::TimedOut, Delivery::Unknown)
            }
            Err(_) => Response::error(ErrorCode::Unavailable, Delivery::Unknown),
        };
        let _ = scope.wait(ResponseWriter::new(input).send(&response)).await;
    }
}
