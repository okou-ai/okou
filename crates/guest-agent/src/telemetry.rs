//! Telemetry uploader — single-writer ownership of position files.
//!
//! All reads of the log files and writes to the position files happen
//! on one tokio task (`run`). The periodic tick and any caller-driven
//! flushes both flow through the same `tokio::select!`, so uploads are
//! serialized — eliminating the tick-vs-final race that used to regress
//! the position file (#11008).
//!
//! Callers interact via [`Telemetry`]: spawn the task with
//! [`Telemetry::spawn_for_paths`] for explicit runtime paths, request uploads
//! with [`Telemetry::flush_if_idle`], and release with [`Telemetry::shutdown`] or
//! [`Telemetry::final_flush_and_shutdown`].

mod delta;
mod rpc;

use crate::constants;
use crate::error::AgentError;
use crate::paths::{self, GuestPaths};
use guest_telemetry::log_warn;
use std::path::Path;
use std::time::Duration;
use tokio::net::UnixStream;
use tokio::sync::{mpsc, oneshot, watch};
use tokio::task::JoinHandle;
use tokio::time::MissedTickBehavior;

const LOG_TAG: &str = "sandbox:guest-agent";

/// Buffer size for the command channel. Only one flush is in flight at a
/// time during cleanup, so a small bounded queue is plenty.
const COMMAND_CHANNEL_CAPACITY: usize = 8;

/// Bounded incident delivery shared with the aggregate shutdown budget.
const INCIDENT_ATTEMPTS: u64 =
    api_contracts::generated::constants::runners::AGENT_TELEMETRY_INCIDENT_ATTEMPTS;
const INCIDENT_UPLOAD_TIMEOUT: Duration = Duration::from_millis(
    api_contracts::generated::constants::runners::AGENT_TELEMETRY_INCIDENT_TIMEOUT_MS,
);

/// Latest-value handoff to the existing uploader; there is no diagnostic queue.
#[derive(Clone, Debug)]
pub struct IncidentReporter {
    tx: watch::Sender<Option<guest_contracts::oom_evidence::OomEvidence>>,
}

impl IncidentReporter {
    /// Retain the newest bounded incident set without blocking a producer.
    pub fn record(&self, evidence: guest_contracts::oom_evidence::OomEvidence) {
        if !evidence.incidents.is_empty() {
            self.tx.send_replace(Some(evidence));
        }
    }
}

struct IncidentUploads {
    rx: watch::Receiver<Option<guest_contracts::oom_evidence::OomEvidence>>,
    last: Option<Vec<guest_contracts::oom_evidence::OomIncident>>,
    path: String,
}

impl IncidentUploads {
    async fn flush(&mut self, enabled: bool) {
        let Some(evidence) = self.rx.borrow_and_update().clone() else {
            return;
        };
        if self.last.as_ref() == Some(&evidence.incidents) {
            return;
        }
        self.last = Some(evidence.incidents.clone());
        let Ok(encoded) = serde_json::to_vec(&evidence) else {
            return;
        };
        if encoded.len() > guest_contracts::oom_evidence::MAX_EVIDENCE_BYTES {
            return;
        }
        // Keep the bounded payload even after successful delivery. The Runner
        // independently receives the same IDs from containment cleanup.
        if paths::write_private(&self.path, &encoded).is_err() {
            log_warn!(LOG_TAG, "OOM evidence local persistence unavailable");
        }
        if !enabled {
            return;
        }
        for _ in 0..INCIDENT_ATTEMPTS {
            let result =
                tokio::time::timeout(INCIDENT_UPLOAD_TIMEOUT, rpc::incident(&evidence)).await;
            if let Ok(Ok(body)) = result
                && body
                    .get("oomEvidenceVersion")
                    .and_then(serde_json::Value::as_u64)
                    == Some(1)
            {
                return;
            }
        }
        log_warn!(
            LOG_TAG,
            "OOM evidence upload unacknowledged; bounded local evidence retained"
        );
    }
}

/// Whether an upload pass should defer a trailing fragment to the next
/// pass, or consume it as-is because no next pass is coming.
///
/// `Live` is used while the producer is still actively writing the log
/// files — both periodic ticks and the pre-finalization flush. The trailing
/// bytes after the last newline are left in place so the next pass can
/// pick them up once the producer completes the line.
///
/// `Final` is the very last upload before agent exit. There is no next
/// pass, so the EOF tail is consumed verbatim when it fits in one bounded
/// read after any required line-boundary resync.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum UploadMode {
    Live,
    Final,
}

/// Result of a completed telemetry flush.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct FlushReport {
    /// Whether the Runner acknowledged a non-empty payload over RPC.
    pub uploaded: bool,
    /// Whether all positions changed by the flush were persisted successfully.
    pub position_persisted: bool,
}

/// Persist the current read position for a file.
fn save_position(pos_path: impl AsRef<Path>, pos: u64) -> std::io::Result<()> {
    let pos_path = pos_path.as_ref();
    paths::write_private(pos_path, pos.to_string()).map_err(|error| {
        std::io::Error::new(
            error.kind(),
            format!("persist telemetry position {}: {error}", pos_path.display()),
        )
    })
}

/// Commands accepted by the uploader task.
enum Cmd {
    /// Perform the EOF-consuming final flush, then stop the loop.
    FinalFlushAndShutdown {
        reply: oneshot::Sender<Result<FlushReport, AgentError>>,
    },
    /// Stop the loop. Any in-flight upload completes first.
    Shutdown,
}

/// Owning handle to the uploader task.
///
/// Holds both the command channel and the spawned task's [`JoinHandle`],
/// so callers see one lifecycle object rather than juggling two.
/// Construct with [`Self::spawn_for_paths`]; release with [`Self::shutdown`].
///
/// Dropping this handle, including by cancelling a consuming shutdown, closes
/// the command channel. The worker finishes queued and in-flight uploads under
/// the configured upload timeouts before exiting.
pub struct Telemetry {
    tx: mpsc::Sender<Cmd>,
    live: watch::Sender<()>,
    handle: JoinHandle<()>,
    incident_reporter: IncidentReporter,
}

impl Telemetry {
    /// Enable remote delivery only when the host installed the RPC service.
    /// Incident evidence stays on disk even without a destination.
    pub fn spawn_for_paths(paths: &GuestPaths, enabled: bool) -> Self {
        Self::spawn(paths, enabled, runner_rpc_client::connect_vsock)
    }

    /// Deliver ordinary telemetry to a local Runner RPC fixture.
    #[cfg(feature = "test-support")]
    pub fn spawn_for_test(paths: &GuestPaths, socket: std::path::PathBuf) -> Self {
        Self::spawn(paths, true, move || UnixStream::connect(socket.clone()))
    }

    fn spawn<F: Future<Output = std::io::Result<UnixStream>> + Send + 'static>(
        paths: &GuestPaths,
        enabled: bool,
        connect: impl Fn() -> F + Send + Sync + 'static,
    ) -> Self {
        let (live, wakes) = watch::channel(());
        let (tx, rx) = mpsc::channel(COMMAND_CHANNEL_CAPACITY);
        let (incident_tx, incident_rx) = watch::channel(None);
        let incidents = IncidentUploads {
            rx: incident_rx,
            last: None,
            path: format!("{}.oom-evidence.json", paths.metrics_log_file()),
        };
        let handle = tokio::spawn(run(
            rx,
            wakes,
            rpc::sources(paths),
            enabled,
            incidents,
            connect,
        ));
        Self {
            tx,
            live,
            handle,
            incident_reporter: IncidentReporter { tx: incident_tx },
        }
    }

    /// Nonblocking producer handle for prioritized incident payloads.
    pub fn incident_reporter(&self) -> IncidentReporter {
        self.incident_reporter.clone()
    }

    /// Wake an idle uploader without holding up Run completion.
    pub fn flush_if_idle(&self) {
        self.live.send_replace(());
    }

    /// Stop the uploader and await graceful task termination.
    ///
    /// Consumes `self`, so no further commands can be sent after this
    /// call. Any commands queued before `shutdown` are processed first
    /// (the loop is FIFO); the task exits when it dequeues the
    /// `Shutdown` command.
    pub async fn shutdown(self) {
        let _ = self.tx.send(Cmd::Shutdown).await;
        let _ = self.handle.await;
    }

    /// Perform the final telemetry upload and stop the uploader task.
    ///
    /// Consumes `self`, so no later periodic `Live` tick or caller-driven
    /// flush can run after the EOF-consuming final pass. A completed upload
    /// with a position persistence failure is reported in [`FlushReport`].
    /// The shared aggregate deadline includes any upload already in flight;
    /// expiry aborts and joins the uploader before returning.
    pub async fn final_flush_and_shutdown(mut self) -> Result<FlushReport, AgentError> {
        let budget = Duration::from_millis(
            api_contracts::generated::constants::runners::AGENT_FINAL_TELEMETRY_FLUSH_TIMEOUT_MS,
        );
        // Include a periodic upload already in flight, queueing, the final pass,
        // and worker retirement. Caller cancellation still leaves queued work
        // with the worker; only this owned deadline aborts it.
        let result = tokio::time::timeout(budget, async {
            let (reply_tx, reply_rx) = oneshot::channel();
            let result = if self
                .tx
                .send(Cmd::FinalFlushAndShutdown { reply: reply_tx })
                .await
                .is_err()
            {
                Err(AgentError::TelemetryUnavailable)
            } else {
                reply_rx
                    .await
                    .unwrap_or(Err(AgentError::TelemetryUnavailable))
            };
            let _ = (&mut self.handle).await;
            result
        })
        .await;
        match result {
            Ok(result) => result,
            Err(_) => {
                self.handle.abort();
                let _ = self.handle.await;
                Err(AgentError::TelemetryShutdownTimeout)
            }
        }
    }
}

/// Single-writer task. Owns all pos-file mutations.
///
/// Prefer shutdown over a live wake or tick. An in-flight pass finishes first.
async fn run<F: Future<Output = std::io::Result<UnixStream>>>(
    mut rx: mpsc::Receiver<Cmd>,
    mut wakes: watch::Receiver<()>,
    mut sources: [rpc::Source; 3],
    enabled: bool,
    mut incidents: IncidentUploads,
    connect: impl Fn() -> F,
) {
    let mut interval =
        tokio::time::interval(Duration::from_secs(constants::TELEMETRY_INTERVAL_SECS));
    interval.set_missed_tick_behavior(MissedTickBehavior::Skip);
    // `interval`'s first tick is immediately ready. Consume it so periodic
    // uploads start after the first full interval instead of racing explicit
    // startup/final flushes.
    interval.tick().await;

    loop {
        tokio::select! {
            biased;
            cmd = rx.recv() => match cmd {
                Some(Cmd::FinalFlushAndShutdown { reply }) => {
                    let result = upload_with_incidents(
                        enabled,
                        rpc::upload(&mut sources, UploadMode::Final, &connect),
                        &mut incidents,
                    )
                    .await;
                    let _ = reply.send(result);
                    break;
                }
                Some(Cmd::Shutdown) | None => { incidents.flush(enabled).await; break; },
            },
            Ok(()) = incidents.rx.changed() => {
                incidents.flush(enabled).await;
                continue;
            }
            Ok(()) = wakes.changed() => {}
            _ = interval.tick() => {}
        }
        let _ = upload_with_incidents(
            enabled,
            rpc::upload(&mut sources, UploadMode::Live, &connect),
            &mut incidents,
        )
        .await;
        // A tick or live pass already in progress covers concurrent wakes.
        wakes.mark_unchanged();
    }
}

async fn upload_with_incidents(
    enabled: bool,
    upload: impl Future<Output = Result<FlushReport, AgentError>>,
    incidents: &mut IncidentUploads,
) -> Result<FlushReport, AgentError> {
    incidents.flush(enabled).await;
    if !enabled {
        return Ok(FlushReport {
            uploaded: false,
            position_persisted: true,
        });
    }
    tokio::pin!(upload);
    loop {
        tokio::select! {
            biased;
            // Disable this branch on closure. Looping on its ready error can
            // starve the upload and its RPC timeout of cooperative budget.
            Ok(()) = incidents.rx.changed() => {
                incidents.flush(enabled).await;
            }
            result = &mut upload => {
                if let Err(error) = &result {
                    log_warn!(LOG_TAG, "Telemetry upload failed: {error}");
                }
                return result;
            }
        }
    }
}

#[cfg(test)]
mod tests;
