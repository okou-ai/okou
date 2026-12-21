//! Opt-in, run-scoped fixtures for native CLI integration tests.

use std::cell::RefCell;

use bytes::Bytes;
use runner_rpc_proto::SessionOutputDelta;
use tokio::sync::{mpsc, oneshot};

use super::HeartbeatMonitor;
use crate::error::AgentError;

tokio::task_local! {
    static DEBUG_EVENT_PAYLOADS: RefCell<Vec<Bytes>>;
    pub(super) static SESSION_OUTPUT_CAPTURE: mpsc::UnboundedSender<SessionOutputDelta>;
}

/// Capture the deltas a CLI execution offers to the Runner, including queued
/// chunks that the preview worker finishes after the CLI process exits.
pub async fn capture_session_output<T>(
    execution: impl Future<Output = T>,
) -> (T, Vec<SessionOutputDelta>) {
    let (tx, mut rx) = mpsc::unbounded_channel();
    let result = SESSION_OUTPUT_CAPTURE.scope(tx, Box::pin(execution)).await;
    let mut previews = Vec::new();
    while let Some(chunk) = rx.recv().await {
        previews.push(chunk);
    }
    (result, previews)
}

/// Collect the diagnostic payloads offered by one CLI execution. This records
/// the producer's output independently of best-effort transport admission.
pub fn capture_debug_event_payloads<T>(
    execution: impl Future<Output = T>,
) -> impl Future<Output = (T, Vec<Bytes>)> {
    // Keep the native CLI future out of the capture scope's stack frame.
    let execution = Box::pin(execution);
    DEBUG_EVENT_PAYLOADS.scope(RefCell::new(Vec::new()), async move {
        let result = execution.await;
        (result, DEBUG_EVENT_PAYLOADS.with(|events| events.take()))
    })
}

pub(super) fn record_debug_event_payload(data: &Bytes) {
    let _ = DEBUG_EVENT_PAYLOADS.try_with(|events| events.borrow_mut().push(data.clone()));
}

/// Suspend execution after `turn/start` and before event/heartbeat arbitration.
///
/// This observes the real client FIFO and heartbeat receiver without consuming
/// either input. The test peer supplies protocol output and heartbeat status.
pub struct CodexTurnStartGate {
    /// Reports whether the client buffered a successful completion for this turn.
    pub terminal_buffered: oneshot::Sender<bool>,
    /// The test acknowledges delivery of its heartbeat status.
    pub heartbeat_delivered: oneshot::Receiver<()>,
    /// Reports receiver readiness while arbitration remains paused.
    pub heartbeat_ready: oneshot::Sender<bool>,
    /// Resume only after the test has checked both readiness witnesses.
    pub resume: oneshot::Receiver<()>,
}

impl CodexTurnStartGate {
    pub(crate) async fn wait(
        self,
        terminal_buffered: bool,
        heartbeat_monitor: &HeartbeatMonitor,
    ) -> Result<(), AgentError> {
        self.terminal_buffered
            .send(terminal_buffered)
            .map_err(|_| AgentError::Execution("Codex turn-start gate observer dropped".into()))?;
        self.heartbeat_delivered.await.map_err(|_| {
            AgentError::Execution("Codex heartbeat delivery acknowledgement dropped".into())
        })?;
        let heartbeat_ready = heartbeat_monitor
            .as_ref()
            .is_some_and(|receiver| !receiver.is_empty());
        self.heartbeat_ready.send(heartbeat_ready).map_err(|_| {
            AgentError::Execution("Codex heartbeat readiness observer dropped".into())
        })?;
        self.resume
            .await
            .map_err(|_| AgentError::Execution("Codex turn-start gate resume dropped".into()))?;
        Ok(())
    }
}
