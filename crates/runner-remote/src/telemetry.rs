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
    AXIOM_EDGE_ORIGIN, AxiomIngest, IngestFailure, edge_ingest_url,
};
use runner_rpc_proto::{Delivery, ErrorCode, Request, Response, ResponseWriter};
use runner_types::{ids::RunId, types::ExecutionContext};
use sandbox::GuestRpcStream;
use serde_json::value::to_raw_value;
use std::{sync::Arc, time::Duration};
use tokio::{sync::Semaphore, time::Instant};

#[derive(Clone)]
pub struct Sink(Arc<Destinations>);

struct Destinations {
    session_id: String,
    system: AxiomIngest,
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
    // One ordinary flush plus an independent, time-sensitive OOM upload.
    ordinary: Semaphore,
    incident: Semaphore,
}

#[derive(Clone)]
pub(crate) struct RunSink {
    destinations: Arc<Destinations>,
    assignment: Arc<Assignment>,
}

impl Sink {
    #[cfg(feature = "test-support")]
    pub fn for_test(origin: &str) -> Result<Self, reqwest::Error> {
        Self::new(origin, "host-only", "dev", "session".into())
    }

    pub fn from_env(session_id: String) -> Option<Self> {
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
    ) -> Result<Self, reqwest::Error> {
        let destination = |dataset: &'static str| {
            AxiomIngest::new(
                edge_ingest_url(origin, &format!("vm0-{dataset}-{suffix}")),
                token.to_owned(),
                4 * 1024 * 1024,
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
        Ok(Self(Arc::new(Destinations {
            session_id,
            system: destination("sandbox-telemetry-system")?,
            metrics: destination("sandbox-telemetry-metrics")?,
            operations: destination("sandbox-op-log")?,
            network: destination("sandbox-telemetry-network")?,
        })))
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
                ordinary: Semaphore::new(1),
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
        let incident = matches!(batch, events::Batch::OomEvidence(_));
        let admission = if incident {
            &self.assignment.incident
        } else {
            &self.assignment.ordinary
        };
        let Ok(_permit) = admission.try_acquire() else {
            scope.error(input, ErrorCode::ResourceExhausted).await;
            return;
        };
        let Some((destination, rows)) = batch.prepare(&self.destinations, &self.assignment) else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        let mut work_deadline =
            deadline - Duration::from_millis(runner_rpc_proto::STANDARD_TERMINAL_RESERVE_MS);
        // An incident has a shorter independent Guest timeout. Release its
        // slot before another bounded evidence attempt can arrive.
        if incident {
            let budget = Duration::from_millis(
                api_contracts::generated::constants::runners::AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS,
            );
            work_deadline = work_deadline.min(started + budget - Duration::from_millis(100));
        }
        if Instant::now() >= work_deadline {
            scope.error(input, ErrorCode::TimedOut).await;
            return;
        }
        let Some(result) = scope
            .wait(destination.ingest_confirmed_until(&rows, work_deadline))
            .await
        else {
            return;
        };
        let response = match result {
            Ok(()) => {
                let receipt = if incident {
                    serde_json::json!({"oomEvidenceVersion": 1})
                } else {
                    serde_json::json!({"ingested": true})
                };
                let Ok(data) = to_raw_value(&receipt) else {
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
