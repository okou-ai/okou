//! Ordinary uploads keep one bounded read per source until every part has
//! either been acknowledged or attempted with uncertain delivery.
use super::{AgentError, FlushReport, GuestPaths, LOG_TAG, UploadMode, delta, save_position};
use guest_telemetry::log_warn;
use runner_rpc_proto::{Delivery, MAX_REQUEST_BYTES, Response, TELEMETRY_METHOD};
use serde_json::{Value, json};
use std::{collections::VecDeque, io, path::PathBuf, time::Duration};
use tokio::{net::UnixStream, time::Instant};

const FLUSH_BUDGET: Duration = Duration::from_millis(
    api_contracts::generated::constants::runners::AGENT_TELEMETRY_RPC_FLUSH_TIMEOUT_MS,
);

fn has_work_budget(deadline: Instant) -> bool {
    deadline
        .saturating_duration_since(Instant::now())
        .as_millis()
        > u128::from(runner_rpc_proto::STANDARD_TERMINAL_RESERVE_MS)
}

pub(super) async fn incident(
    evidence: &guest_contracts::oom_evidence::OomEvidence,
) -> Result<Value, AgentError> {
    let response = runner_rpc_client::call(
        TELEMETRY_METHOD,
        json!({"oomEvidence": evidence}),
        runner_rpc_client::connect_vsock,
    )
    .await;
    let Response::Result { data } = response else {
        return Err(AgentError::Execution("telemetry RPC failed".into()));
    };
    Ok(serde_json::from_str(data.get())?)
}

// The standard client adds a bounded envelope including remaining_ms. Measure
// escaped JSON, not source bytes: a control character can expand sixfold.
fn batches(key: &str, data: Value) -> Result<Vec<Value>, AgentError> {
    const PARAMS_LIMIT: usize = MAX_REQUEST_BYTES - 128;
    let mut pending = vec![data];
    let mut batches = Vec::new();
    while let Some(mut value) = pending.pop() {
        let params = json!({(key): value});
        if serde_json::to_vec(&params)?.len() <= PARAMS_LIMIT {
            batches.push(params);
            continue;
        }
        let tail = match &mut value {
            Value::String(text) => {
                let at = text.floor_char_boundary(text.len() / 2);
                Value::String(text.split_off(at))
            }
            Value::Array(entries) if entries.len() > 1 => {
                Value::Array(entries.split_off(entries.len() / 2))
            }
            _ => return Err(AgentError::Execution("oversized telemetry entry".into())),
        };
        pending.push(tail);
        pending.push(value);
    }
    Ok(batches)
}

pub(super) struct Source {
    key: &'static str,
    file: PathBuf,
    cursor: PathBuf,
    position: Option<u64>,
    pending: VecDeque<Value>,
}

pub(super) fn sources(paths: &GuestPaths) -> [Source; 3] {
    [
        Source::new(
            "systemLog",
            paths.system_log_file(),
            paths.telemetry_system_log_pos_file(),
        ),
        Source::new(
            "metrics",
            paths.metrics_log_file(),
            paths.telemetry_metrics_pos_file(),
        ),
        Source::new(
            "sandboxOperations",
            paths.sandbox_ops_file(),
            paths.telemetry_sandbox_ops_pos_file(),
        ),
    ]
}

impl Source {
    fn new(key: &'static str, file: impl Into<PathBuf>, cursor: impl Into<PathBuf>) -> Self {
        Self {
            key,
            file: file.into(),
            cursor: cursor.into(),
            position: None,
            pending: VecDeque::new(),
        }
    }

    // Freeze split boundaries across passes. Appending to the file must never
    // turn a previously attempted prefix into part of a different request.
    fn read(&mut self, mode: UploadMode) -> Result<bool, AgentError> {
        let position = *self
            .position
            .get_or_insert_with(|| delta::read_position(&self.cursor));
        let (data, next) = if self.key == "systemLog" {
            let delta = delta::read_file_delta(&self.file, position, mode);
            if !delta.made_progress {
                return Ok(false);
            }
            (
                (!delta.content.is_empty()).then_some(Value::String(delta.content)),
                delta.new_pos,
            )
        } else {
            let delta = delta::read_jsonl_delta(&self.file, position, mode);
            if !delta.made_progress {
                return Ok(false);
            }
            (
                (!delta.entries.is_empty()).then_some(Value::Array(delta.entries)),
                delta.new_pos,
            )
        };
        if let Some(data) = data {
            self.pending = batches(self.key, data)?.into();
        }
        self.position = Some(next);
        Ok(true)
    }

    async fn send_pending<F: Future<Output = io::Result<UnixStream>>>(
        &mut self,
        connect: &impl Fn() -> F,
        deadline: Instant,
        report: &mut FlushReport,
    ) -> Result<(), AgentError> {
        while let Some(params) = self.pending.front() {
            if !has_work_budget(deadline) {
                return Err(AgentError::Execution("telemetry RPC timed out".into()));
            }
            let response =
                runner_rpc_client::call_until(TELEMETRY_METHOD, params, connect, deadline).await;
            if let Response::Error {
                delivery: Delivery::NotDispatched,
                ..
            } = response
            {
                return Err(AgentError::Execution("telemetry RPC not dispatched".into()));
            }
            // Drop just this attempted part, even on a missing or partial receipt.
            self.pending.pop_front();
            let Response::Result { data } = response else {
                return Err(AgentError::Execution(
                    "telemetry RPC delivery unknown".into(),
                ));
            };
            let receipt: Value = serde_json::from_str(data.get())?;
            if receipt.get("ingested").and_then(Value::as_bool) != Some(true) {
                return Err(AgentError::Execution("unconfirmed telemetry batch".into()));
            }
            report.uploaded = true;
        }
        if let Some(position) = self.position
            && let Err(error) = save_position(&self.cursor, position)
        {
            log_warn!(LOG_TAG, "Telemetry position persistence failed: {error}");
            report.position_persisted = false;
        }
        Ok(())
    }

    async fn flush<F: Future<Output = io::Result<UnixStream>>>(
        &mut self,
        mode: UploadMode,
        connect: &impl Fn() -> F,
        deadline: Instant,
        report: &mut FlushReport,
    ) -> Result<(), AgentError> {
        if !self.pending.is_empty() {
            self.send_pending(connect, deadline, report).await?;
        }
        if self.read(mode)? {
            self.send_pending(connect, deadline, report).await?;
        }
        Ok(())
    }
}

pub(super) async fn upload<F: Future<Output = io::Result<UnixStream>>>(
    sources: &mut [Source],
    mode: UploadMode,
    connect: impl Fn() -> F,
) -> Result<FlushReport, AgentError> {
    let deadline = Instant::now() + FLUSH_BUDGET;
    let mut report = FlushReport {
        uploaded: false,
        position_persisted: true,
    };
    // A failed pass itself writes to systemLog. Don't let a failing first
    // destination starve the other two, including on the final pass.
    let mut first_error = None;
    for source in sources {
        if let Err(error) = source.flush(mode, &connect, deadline, &mut report).await {
            first_error.get_or_insert(error);
            if !has_work_budget(deadline) {
                break;
            }
        }
    }
    first_error.map_or(Ok(report), Err)
}

#[cfg(test)]
mod tests;
