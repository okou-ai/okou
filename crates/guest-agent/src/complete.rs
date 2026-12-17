//! Guest-side `/webhooks/run/complete` caller.
//!
//! The guest sends its terminal result and published file versions to
//! `/complete` after execution or recovery. The API saves those outputs and the
//! terminal state together. Normally that happens before final telemetry.
//! Under Home pressure, ask the assigned Runner to report after publication,
//! even if output preparation failed.
//!
//! After the executor returns, the API-backed runner posts a finalization-less
//! fallback concurrently with sandbox park-or-destroy finalization
//! (`ConcurrentWithFinalization`). A subsequent call for an already-terminal run
//! is idempotent. A deferred report waits for
//! finalization. The VM may remain alive for reuse, and a parked sandbox retains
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
use crate::run_context::GuestRuntime;
use api_contracts::generated::types::webhooks::agent::complete;
use guest_contracts::deferred_completion::{DeferredCompletion, GuestOutputs};
use guest_contracts::diagnostics::FailureReason;
use guest_telemetry::{log_info, log_warn};
use serde::Serialize;
use std::io;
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
async fn read_diagnostics<F: Future<Output = std::io::Result<tokio::net::UnixStream>>>(
    connect: impl FnOnce() -> F,
) -> Option<serde_json::Value> {
    let rpc = runner_rpc_client::call("run.diagnostics", serde_json::json!({}), connect);
    // Stop waiting for this optional snapshot without changing the RPC transport budget.
    let response = tokio::time::timeout(std::time::Duration::from_millis(500), rpc)
        .await
        .ok()?;
    let runner_rpc_proto::Response::Result { data } = response else {
        return None;
    };
    let value: serde_json::Value = serde_json::from_str(data.get()).ok()?;
    (value.get("usage").is_some() || value.get("context").is_some()).then_some(value)
}

async fn final_diagnostics(enabled: bool) -> Option<serde_json::Value> {
    if !enabled {
        return None;
    }
    read_diagnostics(runner_rpc_client::connect_vsock).await
}

fn as_optional(value: &str) -> Option<&str> {
    if value.is_empty() { None } else { Some(value) }
}

/// Only the terminal owner can clean private files, switch drives and
/// publish. Probe after writeback so a full Home never depends on another
/// write there. If the Runner cannot accept the outputs, keep the ordinary
/// idempotent webhook as the persistence path.
async fn defer_for_home_recovery<F: Future<Output = io::Result<tokio::net::UnixStream>>>(
    capacity: io::Result<guest_contracts::reuse_preparation::FilesystemCapacity>,
    token: &str,
    payload: Option<&CompletePayload<'_>>,
    connect: impl FnOnce() -> F,
) -> bool {
    if !capacity.is_ok_and(|home| home.home_rejection_reason().is_some()) {
        return false;
    }
    let result = match payload {
        Some(payload) => DeferredCompletion::Guest {
            exit_code: payload.exit_code,
            failure_reason: payload.failure_reason,
            outputs: Box::new(GuestOutputs {
                completion: payload.completion.cloned(),
                last_event_sequence: payload.last_event_sequence,
                diagnostics: payload.diagnostics.clone(),
            }),
        },
        None => DeferredCompletion::Runner,
    };
    let params = serde_json::json!({"token": token, "result": result});
    let handoff = runner_rpc_client::call("run.deferCompletion", params, connect);
    matches!(
        tokio::time::timeout(std::time::Duration::from_millis(500), handoff).await,
        Ok(runner_rpc_proto::Response::Result { data }) if data.get() == "true"
    )
}

async fn defer_completion(runtime: &GuestRuntime, payload: Option<&CompletePayload<'_>>) -> bool {
    defer_for_home_recovery(
        crate::reuse_preparation::home_capacity(),
        &runtime.config.api_token,
        payload,
        runner_rpc_client::connect_vsock,
    )
    .await
}

/// Output preparation failed. The Runner already owns the report. Home
/// pressure changes its timing without changing the failure it will report.
pub async fn defer_runner_completion_for_run(runtime: &GuestRuntime) {
    if defer_completion(runtime, None).await {
        log_info!(
            LOG_TAG,
            "Runner deferred its report pending Home finalization"
        );
    }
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
    let payload = payload_for_runtime(
        runtime,
        exit_code,
        failure_reason,
        cancelled,
        last_event_sequence,
        Some(finalization.request()),
    );
    let result = report_payload(runtime, payload, constants::HTTP_MAX_ATTEMPTS).await;
    let api_elapsed = api_started_at.elapsed();
    match result {
        Ok(Delivery::Delegated) => Ok(()),
        Ok(Delivery::Acknowledged) => {
            finalization.acknowledge(api_elapsed);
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
    runtime: &GuestRuntime,
    last_event_sequence: Option<u32>,
) {
    if !runtime.http.has_api() {
        return;
    }

    let payload = payload_for_runtime(runtime, 1, None, true, last_event_sequence, None);
    if let Err(error) = report_payload(runtime, payload, 1).await {
        log_warn!(
            LOG_TAG,
            "Complete webhook failed (runner will retry): {error}"
        );
    }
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

enum Delivery {
    Delegated,
    Acknowledged,
}

// Even a cancellation without prepared outputs releases the active thread
// slot. Give it the same Home publication ordering as a normal writeback.
async fn report_payload(
    runtime: &GuestRuntime,
    mut payload: CompletePayload<'_>,
    max_attempts: u32,
) -> Result<Delivery, AgentError> {
    payload.diagnostics = final_diagnostics(
        runtime
            .config
            .user_env
            .get("OKOU_LIVE_AGENT_CONTEXT")
            .is_some_and(|v| v == "1"),
    )
    .await;
    if defer_completion(runtime, Some(&payload)).await {
        log_info!(
            LOG_TAG,
            "Runner accepted completion pending Home finalization"
        );
        return Ok(Delivery::Delegated);
    }
    let url = runtime.http.complete_url()?;
    runtime.http.post_json(url, &payload, max_attempts).await?;
    log_info!(LOG_TAG, "Complete webhook acknowledged");
    Ok(Delivery::Acknowledged)
}

#[cfg(test)]
mod tests;
