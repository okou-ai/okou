//! Bounded best-effort transport for transient assistant text.
//!
//! This path is deliberately independent from durable agent-event delivery:
//! it never allocates a public event sequence, never retries an uncertain transport
//! result, and never reports failure into the Run lifecycle. A failed block is
//! abandoned until its authoritative `message_end` event reconciles the UI.

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

pub(super) use runner_rpc_proto::SESSION_OUTPUT_DELTA_MAX_BYTES;
use runner_rpc_proto::{
    Response, SESSION_OUTPUT_METHOD, SESSION_OUTPUT_TIMEOUT, SessionOutputDelta,
};
use serde::Serialize;
use tokio::sync::mpsc;

use crate::error::AgentError;
use crate::http::HttpClient;
use crate::timing;
use guest_telemetry::log_warn;
use guest_telemetry::telemetry::record_sandbox_op;

use super::LOG_TAG;

const MAX_STREAM_CONTENT_INDEX: usize = 1024;
const SESSION_OUTPUT_QUEUE_CAPACITY: usize = 256;
const SESSION_OUTPUT_INTERVAL: Duration = Duration::from_millis(50);

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SessionOutputRequest<'a> {
    run_id: &'a str,
    thread_id: &'a str,
    #[serde(flatten)]
    chunk: SessionOutputDelta,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Transport {
    Webhook,
    Runner,
    Disabled,
}

impl Transport {
    pub(super) fn from_flags(flags: &HashMap<String, bool>) -> Self {
        if flags.get("skipSessionOutput") == Some(&true) {
            Self::Disabled
        } else if flags.get("sessionOutputRpc") == Some(&true) {
            Self::Runner
        } else {
            Self::Webhook
        }
    }
}

async fn publish_rpc<F: std::future::Future<Output = std::io::Result<tokio::net::UnixStream>>>(
    chunk: &SessionOutputDelta,
    connect: impl FnOnce() -> F,
) -> Result<(), AgentError> {
    let call =
        runner_rpc_client::call(SESSION_OUTPUT_METHOD, serde_json::to_value(chunk)?, connect);
    match tokio::time::timeout(SESSION_OUTPUT_TIMEOUT, call).await {
        Ok(Response::Result { data }) if data.get() == "null" => Ok(()),
        _ => Err(AgentError::Execution("session output RPC failed".into())),
    }
}

pub(super) struct SessionOutputChunk {
    pub(super) run_event_id: String,
    pub(super) delta: String,
}

/// Boundaries for the run's first published chunk: `pi_first_session_output`
/// from the Pi startup boundary, and `api_to_first_session_output` from the
/// API start time.
#[derive(Default)]
pub(super) struct FirstSessionOutputTiming {
    pub(super) pi_startup_succeeded_at: Option<Arc<OnceLock<Instant>>>,
    pub(super) api_start_time: String,
}

impl FirstSessionOutputTiming {
    fn record(&self, sent_at: Instant, sent_at_epoch_ms: u64, success: bool) {
        if let Some(startup) = self
            .pi_startup_succeeded_at
            .as_ref()
            .and_then(|boundary| boundary.get())
        {
            record_sandbox_op(
                "pi_first_session_output",
                sent_at.saturating_duration_since(*startup),
                success,
                None,
            );
        }
        timing::record_e2e_from_api_start_at(
            "api_to_first_session_output",
            &self.api_start_time,
            sent_at_epoch_ms,
        );
    }
}

#[derive(Default)]
struct SessionOutputState {
    disabled: AtomicBool,
    failed_blocks: Mutex<HashSet<String>>,
}

impl SessionOutputState {
    fn is_disabled(&self) -> bool {
        self.disabled.load(Ordering::Relaxed)
    }

    fn disable(&self) {
        self.disabled.store(true, Ordering::Relaxed);
    }

    fn block_failed(&self, run_event_id: &str) -> bool {
        self.failed_blocks
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .contains(run_event_id)
    }

    fn fail_block(&self, run_event_id: &str) {
        self.failed_blocks
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .insert(run_event_id.to_string());
    }
}

#[derive(Clone)]
pub(super) struct SessionOutputSender {
    tx: mpsc::Sender<SessionOutputChunk>,
    state: Arc<SessionOutputState>,
    run_id: Arc<str>,
}

impl SessionOutputSender {
    /// Admit one already-bounded chunk without waiting for network or capacity.
    ///
    /// `false` permanently closes this block's preview. Durable projection is
    /// intentionally unaffected.
    pub(super) fn try_send(&self, run_event_id: &str, delta: String) -> bool {
        if delta.is_empty() {
            return true;
        }
        if self.state.is_disabled() || self.state.block_failed(run_event_id) {
            return false;
        }
        if delta.len() > SESSION_OUTPUT_DELTA_MAX_BYTES {
            self.state.fail_block(run_event_id);
            log_warn!(
                LOG_TAG,
                "Session output block exceeded its chunk bound: run_id={} run_event_id={run_event_id}",
                self.run_id
            );
            return false;
        }

        let chunk = SessionOutputChunk {
            run_event_id: run_event_id.to_string(),
            delta,
        };
        match self.tx.try_send(chunk) {
            Ok(()) => true,
            Err(mpsc::error::TrySendError::Full(_)) => {
                self.state.fail_block(run_event_id);
                log_warn!(
                    LOG_TAG,
                    "Session output queue full; stopped block preview: run_id={} run_event_id={run_event_id}",
                    self.run_id
                );
                false
            }
            Err(mpsc::error::TrySendError::Closed(_)) => {
                self.state.disable();
                log_warn!(
                    LOG_TAG,
                    "Session output worker unavailable; stopped run preview: run_id={}",
                    self.run_id
                );
                false
            }
        }
    }
}

#[cfg(test)]
pub(super) fn test_channel(
    capacity: usize,
    run_id: &str,
) -> (SessionOutputSender, mpsc::Receiver<SessionOutputChunk>) {
    let (tx, rx) = mpsc::channel(capacity);
    let state = Arc::new(SessionOutputState::default());
    (
        SessionOutputSender {
            tx,
            state,
            run_id: Arc::from(run_id),
        },
        rx,
    )
}

pub(super) fn start(
    transport: Transport,
    http: HttpClient,
    run_id: &str,
    thread_id: &str,
    first_output: FirstSessionOutputTiming,
) -> Option<SessionOutputSender> {
    if transport == Transport::Disabled
        || !http.has_api()
        || uuid::Uuid::parse_str(run_id).is_err()
        || uuid::Uuid::parse_str(thread_id).is_err()
    {
        return None;
    }

    let (tx, rx) = mpsc::channel(SESSION_OUTPUT_QUEUE_CAPACITY);
    let state = Arc::new(SessionOutputState::default());
    let sender = SessionOutputSender {
        tx,
        state: Arc::clone(&state),
        run_id: Arc::from(run_id),
    };
    let run_id = run_id.to_string();
    let thread_id = thread_id.to_string();
    tokio::spawn(async move {
        run_worker(transport, http, run_id, thread_id, rx, state, first_output).await;
    });
    Some(sender)
}

async fn run_worker(
    transport: Transport,
    http: HttpClient,
    run_id: String,
    thread_id: String,
    mut rx: mpsc::Receiver<SessionOutputChunk>,
    state: Arc<SessionOutputState>,
    first_output: FirstSessionOutputTiming,
) {
    let mut first_output = Some(first_output);
    let mut carried = None;
    let mut next_chunk_indices = HashMap::<String, u32>::new();
    loop {
        let mut chunk = match carried.take() {
            Some(chunk) => chunk,
            None => match rx.recv().await {
                Some(chunk) => chunk,
                None => return,
            },
        };
        if state.is_disabled() {
            return;
        }
        if state.block_failed(&chunk.run_event_id) {
            continue;
        }

        while let Ok(next) = rx.try_recv() {
            if next.run_event_id == chunk.run_event_id
                && chunk.delta.len().saturating_add(next.delta.len())
                    <= SESSION_OUTPUT_DELTA_MAX_BYTES
            {
                chunk.delta.push_str(&next.delta);
            } else {
                carried = Some(next);
                break;
            }
        }

        if state.block_failed(&chunk.run_event_id) {
            continue;
        }
        let chunk_index = next_chunk_indices
            .get(&chunk.run_event_id)
            .copied()
            .unwrap_or(0);
        let body = SessionOutputRequest {
            run_id: &run_id,
            thread_id: &thread_id,
            chunk: SessionOutputDelta {
                run_event_id: chunk.run_event_id.clone(),
                chunk_index,
                delta: chunk.delta,
            },
        };
        let sent_at = Instant::now();
        let sent_at_epoch_ms = timing::current_epoch_ms();
        let posted = match transport {
            Transport::Webhook => http.post_session_output(&body).await,
            Transport::Runner => {
                let result = publish_rpc(&body.chunk, runner_rpc_client::connect_vsock).await;
                if chunk_index == 0 {
                    record_sandbox_op(
                        "session_output_first_chunk_publish",
                        sent_at.elapsed(),
                        result.is_ok(),
                        None,
                    );
                }
                result
            }
            Transport::Disabled => return,
        };
        if let Some(first_output) = first_output.take() {
            first_output.record(sent_at, sent_at_epoch_ms, posted.is_ok());
        }
        if let Err(error) = posted {
            state.fail_block(&chunk.run_event_id);
            let status = match error {
                AgentError::HttpStatus { status, .. } => Some(status),
                _ => None,
            };
            if status.is_some_and(|status| (400..500).contains(&status)) {
                state.disable();
            }
            log_warn!(
                LOG_TAG,
                "Session output publication failed; stopped preview: run_id={run_id} run_event_id={} transport={transport:?} http_status={}",
                chunk.run_event_id,
                status.map_or_else(|| "unknown".to_string(), |status| status.to_string())
            );
            tokio::time::sleep(SESSION_OUTPUT_INTERVAL).await;
            continue;
        }
        if chunk_index == u32::MAX {
            state.fail_block(&chunk.run_event_id);
        } else {
            next_chunk_indices.insert(chunk.run_event_id.clone(), chunk_index + 1);
        }

        // For RPC the publish itself counts toward the coalescing interval.
        let delay = if transport == Transport::Runner {
            SESSION_OUTPUT_INTERVAL.saturating_sub(sent_at.elapsed())
        } else {
            SESSION_OUTPUT_INTERVAL
        };
        if !delay.is_zero() {
            tokio::time::sleep(delay).await;
        }
    }
}

pub(super) struct AssistantTextStream {
    event_id_prefix: String,
    started_sources: HashSet<usize>,
    closed_sources: HashSet<usize>,
    output: SessionOutputSender,
}

impl AssistantTextStream {
    pub(super) fn new(output: SessionOutputSender) -> Self {
        Self {
            event_id_prefix: format!("sandbox:{}", uuid::Uuid::new_v4()),
            started_sources: HashSet::new(),
            closed_sources: HashSet::new(),
            output,
        }
    }

    pub(super) fn push(&mut self, source: usize, text: &str) {
        if source > MAX_STREAM_CONTENT_INDEX || text.is_empty() {
            return;
        }
        if self.closed_sources.contains(&source) {
            return;
        }
        let text = if self.started_sources.contains(&source) {
            text
        } else {
            text.trim_start()
        };
        let run_event_id = format!("{}:{source}", self.event_id_prefix);
        let mut remaining = text;
        while !remaining.is_empty() {
            let end =
                remaining.floor_char_boundary(remaining.len().min(SESSION_OUTPUT_DELTA_MAX_BYTES));
            let delta = remaining[..end].to_string();
            if !self.output.try_send(&run_event_id, delta) {
                self.closed_sources.insert(source);
                break;
            }
            self.started_sources.insert(source);
            remaining = &remaining[end..];
        }
    }

    pub(super) fn finish(self) -> String {
        self.event_id_prefix
    }
}

#[cfg(test)]
mod tests;
