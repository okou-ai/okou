//! Guest-side `/webhooks/run/complete` caller.
//!
//! The guest sends native history metadata and published file versions to
//! `/complete` after execution or recovery. The API saves those outputs and the
//! terminal state together before final telemetry and shutdown work.
//!
//! After the executor returns, the API-backed runner posts a finalization-less
//! fallback concurrently with sandbox park-or-destroy finalization
//! (`ConcurrentWithFinalization`). A subsequent call for an already-terminal run
//! is idempotent. The VM may remain alive for reuse, and a parked sandbox retains
//! capacity. Completion alone does not prove that sandbox ownership or active
//! status has settled, or that capacity has been released.
//!
//! `LocalProvider` instead reports after finalization (`AfterFinalization`) so an
//! immediate local submission can safely depend on reuse. See the [runner timing
//! contract] on `JobProvider::completion_report_timing` for the provider distinction.
//!
//! [runner timing contract]: https://github.com/okou-ai/okou/blob/main/crates/runner-provider/src/provider/mod.rs
//!
//! Completion with output metadata uses the finalization retry budget and returns
//! failures to the caller. Metadata-free cancellation fallback remains
//! fire-and-forget because the runner is its correctness guarantee.
//!
//! Trust model: the sandbox identifier is relayed from runner-set env vars
//! and included in the payload for diagnostics only. The
//! guest is semi-trusted under the normal threat model, and the runner's
//! fallback call is idempotency-short-circuited, so a compromised guest
//! could skew this value with no way for the runner to correct it. Do
//! not treat the reported identifier as authoritative for security decisions.
//! Startup attribution is reported independently by the Runner.

use crate::constants;
use crate::error::AgentError;
use crate::finalization::PreparedFinalization;
use crate::http::HttpClient;
use crate::run_context::GuestRuntime;
use api_contracts::generated::types::webhooks::agent::complete;
use guest_contracts::diagnostics::FailureReason;
use guest_telemetry::{log_info, log_warn};
use serde::Serialize;
use std::time::Instant;

const LOG_TAG: &str = "sandbox:guest-agent";

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct CompletePayload<'a> {
    run_id: &'a str,
    exit_code: i32,
    #[serde(skip_serializing_if = "Option::is_none")]
    failure_reason: Option<complete::RequestFailureReason>,
    #[serde(skip_serializing_if = "Option::is_none")]
    last_event_sequence: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    sandbox_id: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    diagnostics: Option<serde_json::Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    completion: Option<&'a complete::RequestCompletion>,
}

// Snapshot independently of viewer presence. Older runners and failed reads
// must not delay or prevent the ordinary completion callback.
async fn read_diagnostics() -> std::io::Result<Option<serde_json::Value>> {
    use runner_rpc_proto::{Request, Response, ResponseReader, VERSION};
    let mut stream = runner_rpc_client::connect_vsock().await?;
    runner_rpc_proto::write_request(
        &mut stream,
        &Request {
            version: VERSION,
            method: "run.diagnostics".into(),
            params: serde_json::value::to_raw_value(&serde_json::json!({}))?,
            remaining_ms: None,
        },
    )
    .await?;
    let mut responses = ResponseReader::new(stream);
    if let Some(Response::Result { data }) = responses.next().await? {
        let value: serde_json::Value = serde_json::from_str(data.get())?;
        if value.get("usage").is_some() || value.get("context").is_some() {
            return Ok(Some(value));
        }
    }
    Ok(None)
}

async fn final_diagnostics(enabled: bool) -> Option<serde_json::Value> {
    if !enabled {
        return None;
    }
    tokio::time::timeout(std::time::Duration::from_millis(500), read_diagnostics())
        .await
        .ok()
        .and_then(Result::ok)
        .flatten()
}

fn as_optional(value: &str) -> Option<&str> {
    if value.is_empty() { None } else { Some(value) }
}

/// Atomically persist a prepared finalization and complete the run.
///
/// Sandbox and home reuse fields are relayed analytics values;
/// empty strings are serialized as absent so an unset env var is equivalent
/// to omitting the field.
///
/// `last_event_sequence` is the highest agent event sequence whose events webhook
/// POST succeeded. Missing earlier events are permitted. The host persists this
/// upper bound for selecting delivered output after observing terminal status.
///
/// This uses the finalization request's retry budget and propagates failure so a
/// successful execution can return nonzero rather than silently lose
/// persistence. Recovery callers may handle the same error as best-effort.
pub async fn report_finalization_for_run(
    runtime: &GuestRuntime,
    exit_code: i32,
    failure_reason: Option<FailureReason>,
    cancelled: bool,
    last_event_sequence: Option<u32>,
    finalization: PreparedFinalization,
) -> Result<(), AgentError> {
    let api_started_at = Instant::now();
    let mut payload = payload_for_runtime(
        runtime,
        exit_code,
        failure_reason,
        cancelled,
        last_event_sequence,
        Some(finalization.request()),
    );
    payload.diagnostics = final_diagnostics(
        runtime
            .config
            .user_env
            .get("OKOU_LIVE_AGENT_CONTEXT")
            .is_some_and(|v| v == "1"),
    )
    .await;
    let result = report_payload(&runtime.http, payload, constants::HTTP_MAX_ATTEMPTS).await;
    let api_elapsed = api_started_at.elapsed();
    match result {
        Ok(()) => {
            finalization.acknowledge(api_elapsed);
            log_info!(LOG_TAG, "Complete webhook acknowledged");
            Ok(())
        }
        Err(error) => {
            finalization.record_persistence_failure(api_elapsed);
            Err(error)
        }
    }
}

/// Report an explicit user cancellation after its recovery-finalization attempt.
///
/// Fire-and-forget. A failed request is logged and swallowed so runner
/// completion remains the fallback.
pub async fn report_user_cancellation_for_run(
    http: &HttpClient,
    run_id: &str,
    sandbox_id: &str,
    last_event_sequence: Option<u32>,
    diagnostics_enabled: bool,
) {
    if !http.has_api() {
        return;
    }

    let mut payload = metadata_free_payload_for_run(run_id, 1, sandbox_id, last_event_sequence);
    payload.diagnostics = final_diagnostics(diagnostics_enabled).await;
    if let Err(error) = report_payload(http, payload, 1).await {
        log_warn!(
            LOG_TAG,
            "Complete webhook failed (runner will retry): {error}"
        );
        return;
    }
    log_info!(LOG_TAG, "Complete webhook acknowledged");
}

fn payload_for_runtime<'a>(
    runtime: &'a GuestRuntime,
    exit_code: i32,
    failure_reason: Option<FailureReason>,
    cancelled: bool,
    last_event_sequence: Option<u32>,
    completion: Option<&'a complete::RequestCompletion>,
) -> CompletePayload<'a> {
    let config = &runtime.config;
    CompletePayload {
        run_id: &config.run_id,
        exit_code,
        failure_reason: if exit_code == 0 || cancelled {
            None
        } else {
            Some(
                failure_reason
                    .map(Into::into)
                    .unwrap_or(complete::RequestFailureReason::Unknown),
            )
        },
        last_event_sequence,
        sandbox_id: as_optional(&config.sandbox_id),
        diagnostics: None,
        completion,
    }
}

fn metadata_free_payload_for_run<'a>(
    run_id: &'a str,
    exit_code: i32,
    sandbox_id: &'a str,
    last_event_sequence: Option<u32>,
) -> CompletePayload<'a> {
    CompletePayload {
        run_id,
        exit_code,
        failure_reason: None,
        last_event_sequence,
        sandbox_id: as_optional(sandbox_id),
        diagnostics: None,
        completion: None,
    }
}

async fn report_payload(
    http: &HttpClient,
    payload: CompletePayload<'_>,
    max_attempts: u32,
) -> Result<(), AgentError> {
    let url = http.complete_url()?;
    http.post_json(url, &payload, max_attempts).await?;
    Ok(())
}

#[cfg(test)]
mod tests;
