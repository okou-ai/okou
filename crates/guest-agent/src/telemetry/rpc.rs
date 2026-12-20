//! Use the standard one-shot client. Position files belong to the uploader,
//! and are advanced per source only after all its receipts have arrived.
use super::{AgentError, FlushReport, save_positions_with_warning};
use runner_rpc_proto::{MAX_REQUEST_BYTES, Response, TELEMETRY_METHOD};
use serde_json::{Value, json};
use std::{io, time::Duration};
use tokio::net::UnixStream;

const FLUSH_BUDGET: Duration = Duration::from_millis(
    api_contracts::generated::constants::runners::AGENT_TELEMETRY_RPC_FLUSH_TIMEOUT_MS,
);

async fn submit<F: Future<Output = io::Result<UnixStream>>>(
    params: Value,
    connect: impl FnOnce() -> F,
) -> Result<Value, AgentError> {
    let response = runner_rpc_client::call(TELEMETRY_METHOD, params, connect).await;
    let Response::Result { data } = response else {
        return Err(AgentError::Execution("telemetry RPC failed".into()));
    };
    Ok(serde_json::from_str(data.get())?)
}

pub(super) async fn incident(
    evidence: &guest_contracts::oom_evidence::OomEvidence,
) -> Result<Value, AgentError> {
    submit(
        json!({"oomEvidence": evidence}),
        runner_rpc_client::connect_vsock,
    )
    .await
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

type Source<'a> = (&'static str, Value, Option<(&'a str, u64)>);

pub(super) async fn upload<F: Future<Output = io::Result<UnixStream>>>(
    sources: [Source<'_>; 3],
    connect: impl Fn() -> F,
) -> Result<FlushReport, AgentError> {
    let upload = async {
        let mut position_persisted = true;
        for (key, value, position) in sources {
            if !value.as_array().is_some_and(Vec::is_empty) && value.as_str() != Some("") {
                for params in batches(key, value)? {
                    let receipt = submit(params, &connect).await?;
                    if receipt.get("ingested").and_then(Value::as_bool) != Some(true) {
                        return Err(AgentError::Execution("unconfirmed telemetry batch".into()));
                    }
                }
            }
            position_persisted &= save_positions_with_warning(
                [position],
                "Telemetry RPC position persistence failed",
            );
        }
        Ok(FlushReport {
            uploaded: true,
            position_persisted,
        })
    };
    tokio::time::timeout(FLUSH_BUDGET, upload)
        .await
        .map_err(|_| AgentError::Execution("telemetry RPC timed out".into()))?
}

#[cfg(test)]
mod tests;
