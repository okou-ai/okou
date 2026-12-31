//! Guest-side `/webhooks/run/complete` caller.
//!
//! The guest sends its terminal result and published file versions to
//! `/complete` after execution or recovery. The API saves those outputs and the
//! terminal state together. Normally that happens before final telemetry.
//! Under Home pressure only the assigned Runner reports, after publication
//! or abandonment, even if output preparation failed.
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
//! failures to the caller. A cancellation-only report can confirm the terminal
//! state even when recovery fails. The Runner retries unconfirmed completion.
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
use guest_contracts::deferred_completion::{
    DeferredCompletion, GuestOutputs, RESULT_DIR, RESULT_FILE,
};
use guest_contracts::diagnostics::FailureReason;
use guest_contracts::stdout_framing::CompletionOwner;
use guest_telemetry::{log_info, log_warn};
use serde::Serialize;
use std::io::Write;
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
    final_activity_follows: Option<bool>,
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

pub(crate) fn completion_dir() -> std::path::PathBuf {
    crate::disk_cleanup::filesystem_root(
        guest_contracts::disk_cleanup::DiskCleanupFilesystem::Rootfs,
    )
    .join(RESULT_DIR)
}

/// Run outcome passed from `guest-agent` to completion delivery or staging.
pub struct RunCompletion {
    pub exit_code: i32,
    pub failure_reason: Option<FailureReason>,
    pub cancelled: bool,
    pub last_event_sequence: Option<u32>,
    pub defer_for_host_classification: bool,
}

/// Staging can succeed before the API sees the result. Conversely, a cancellation
/// can be acknowledged even when recovery finalization fails.
pub struct CompletionOutcome {
    pub owner: Option<CompletionOwner>,
    pub finalization: Result<(), AgentError>,
    pub acknowledged: bool,
}

/// Choose once for the whole report, including a failed writeback or cancellation.
/// A failed read of Home capacity cannot authorize an early release.
/// Eligible Antigravity and Codex failures also defer so the Runner can use
/// the proxy's auth decision before reporting `/complete`.
pub async fn finish_run(
    runtime: &GuestRuntime,
    completion: RunCompletion,
    prepared: Result<PreparedFinalization, AgentError>,
) -> CompletionOutcome {
    finish_run_in_dir(runtime, completion, prepared, &completion_dir()).await
}

async fn finish_run_in_dir(
    runtime: &GuestRuntime,
    completion: RunCompletion,
    prepared: Result<PreparedFinalization, AgentError>,
    dir: &std::path::Path,
) -> CompletionOutcome {
    let reusable = runtime.config.defer_on_home_pressure;
    let defer_to_runner = completion.defer_for_host_classification
        || (reusable
            && !crate::reuse_preparation::home_capacity()
                .is_ok_and(|home| home.home_rejection_reason().is_none()));
    if defer_to_runner {
        let staged = stage_completion(runtime, &completion, prepared.as_ref().ok(), dir).await;
        return CompletionOutcome {
            owner: Some(CompletionOwner::Runner),
            finalization: prepared.and(staged),
            acknowledged: false,
        };
    }

    let result = match prepared {
        Ok(finalization) => {
            report_finalization_for_run(
                runtime,
                completion.exit_code,
                completion.failure_reason,
                completion.cancelled,
                completion.last_event_sequence,
                finalization,
            )
            .await
        }
        Err(error) => Err(error),
    };
    let acknowledged = if completion.cancelled && result.is_err() {
        report_user_cancellation_for_run(runtime, completion.last_event_sequence).await
    } else {
        result.is_ok()
    };
    CompletionOutcome {
        owner: reusable.then_some(CompletionOwner::Guest),
        finalization: result,
        acknowledged,
    }
}

/// Store the prepared result away from both full volumes. Never race the
/// Runner with a direct webhook, even if writing this file fails.
async fn stage_completion(
    runtime: &GuestRuntime,
    completion: &RunCompletion,
    prepared: Option<&PreparedFinalization>,
    dir: &std::path::Path,
) -> Result<(), AgentError> {
    // A full Home can prevent the Runner from reading diagnostics. Preserve
    // the outcome and delivered event sequence even without writeback.
    let payload = payload_for_runtime(
        runtime,
        completion.exit_code,
        completion.failure_reason,
        completion.cancelled,
        completion.last_event_sequence,
        prepared.map(PreparedFinalization::request),
    );
    let result = DeferredCompletion::Guest {
        exit_code: payload.exit_code,
        failure_reason: payload.failure_reason,
        outputs: Box::new(GuestOutputs {
            completion: payload.completion.cloned(),
            last_event_sequence: completion.last_event_sequence,
            diagnostics: run_diagnostics(runtime).await,
        }),
    };
    let config = &runtime.config;
    let bytes = result.encode(&config.run_id, &config.api_token)?;
    let mut file = tempfile::NamedTempFile::new_in(dir)?;
    file.write_all(&bytes)?;
    file.persist(dir.join(RESULT_FILE))
        .map_err(|error| error.error)?;
    Ok(())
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
        Ok(()) => {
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
/// Return whether the API acknowledged cancellation. Leave any retry to the Runner.
pub async fn report_user_cancellation_for_run(
    runtime: &GuestRuntime,
    last_event_sequence: Option<u32>,
) -> bool {
    if !runtime.http.has_api() {
        return false;
    }

    let payload = payload_for_runtime(runtime, 1, None, true, last_event_sequence, None);
    if let Err(error) = report_payload(runtime, payload, 1).await {
        log_warn!(
            LOG_TAG,
            "Complete webhook failed (runner will retry): {error}"
        );
        return false;
    }
    true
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
    // Writeback failure changes a successful execution into a persistence
    // failure. It must never replace a CLI failure or a cancellation.
    let (exit_code, failure_reason) = match exit_code {
        _ if cancelled => (exit_code, None),
        0 if completion.is_none() => (1, Some(complete::RequestFailureReason::FinalizationFailed)),
        0 => (0, None),
        code => (
            code,
            Some(
                failure_reason
                    .map(Into::into)
                    .unwrap_or(complete::RequestFailureReason::Unknown),
            ),
        ),
    };
    CompletePayload {
        run_id: &config.run_id,
        exit_code,
        failure_reason,
        last_event_sequence,
        sandbox_id: as_optional(&config.sandbox_id),
        diagnostics: None,
        final_activity_follows: config
            .user_env
            .get("OKOU_RUN_ACTIVITY")
            .is_some_and(|flag| flag == "1")
            .then_some(true),
        completion,
    }
}

async fn run_diagnostics(runtime: &GuestRuntime) -> Option<serde_json::Value> {
    final_diagnostics(
        runtime
            .config
            .user_env
            .get("OKOU_LIVE_AGENT_CONTEXT")
            .is_some_and(|v| v == "1"),
    )
    .await
}

async fn report_payload(
    runtime: &GuestRuntime,
    mut payload: CompletePayload<'_>,
    max_attempts: u32,
) -> Result<(), AgentError> {
    payload.diagnostics = run_diagnostics(runtime).await;
    let url = runtime.http.complete_url()?;
    let response = runtime.http.post_json(url, &payload, max_attempts).await?;
    log_info!(LOG_TAG, "Complete webhook acknowledged");
    if payload.final_activity_follows == Some(true) {
        // The terminal row now exists. Never wait for inference or extend Guest shutdown.
        let http = runtime.http.clone();
        let run_id = runtime.config.run_id.clone();
        let path = runtime.paths.activity_snapshot_file().to_owned();
        tokio::spawn(async move {
            if send_final_activity(http, run_id, path, response)
                .await
                .is_err()
            {
                log_warn!(LOG_TAG, "Final activity submission failed");
            }
        });
    }
    Ok(())
}

async fn send_final_activity(
    http: crate::http::HttpClient,
    run_id: String,
    path: String,
    response: Option<serde_json::Value>,
) -> Result<(), AgentError> {
    use crate::activity_snapshot::{ACTIVITY_BYTE_LIMIT, ActivitySnapshot};
    use guest_contracts::runtime_paths::read_private_bounded;

    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct FinalActivity<'a> {
        run_id: String,
        entries: Vec<crate::activity_snapshot::ActivityEntry>,
        #[serde(skip_serializing_if = "Option::is_none")]
        provisional_activity: Option<&'a serde_json::Value>,
    }

    // Allow room for the revision and JSON envelope. The completion write
    // already cleared provisional tasks if no evidence can be read.
    let entries = read_private_bounded(path, ACTIVITY_BYTE_LIMIT + 1024)
        .ok()
        .flatten()
        .and_then(|bytes| serde_json::from_slice::<ActivitySnapshot>(&bytes).ok())
        .map(|snapshot| snapshot.entries)
        .unwrap_or_default();
    let body = FinalActivity {
        run_id,
        entries,
        provisional_activity: response
            .as_ref()
            .and_then(|value| value.get("provisionalActivity")),
    };
    http.post_json(&http.activity_url()?, &body, 1).await?;
    Ok(())
}

#[cfg(test)]
mod tests;
