//! Native CLI deadline and terminal outcome settlement policy.

use std::fmt::{self, Display};
use std::future::Future;
use std::time::Duration;

use guest_contracts::diagnostics::{
    AGENT_EXECUTION_TIMEOUT_EXIT_CODE, CliTerminationDiagnostic, CliTerminationReason,
};
use guest_telemetry::log_warn;
use tokio_util::sync::CancellationToken;

use crate::active_input::ActiveInputController;
use crate::constants::ACTIVE_INPUT_SINK_QUIESCENCE_TIMEOUT_SECS;
use crate::error::AgentError;

use super::heartbeat_monitor::{NativeHeartbeatFailure, NativeHeartbeatOutcome};
use super::{AgentExecutionDeadline, CliExecutionResult, CliFailureDiagnostic, LOG_TAG};

pub(super) const CODEX_APP_SERVER_LABEL: &str = "codex app-server";
pub(super) const ANTIGRAVITY_ACP_LABEL: &str = "antigravity acp";

pub(super) enum NativeRunError {
    Execution(AgentError),
    Heartbeat(NativeHeartbeatFailure),
}

impl NativeRunError {
    pub(super) fn from_heartbeat(outcome: NativeHeartbeatOutcome, backend: &str) -> Self {
        match outcome {
            NativeHeartbeatOutcome::Failed(failure) => Self::Heartbeat(failure),
            NativeHeartbeatOutcome::Stopped => Self::Execution(AgentError::Execution(format!(
                "heartbeat stopped before {backend} completed"
            ))),
        }
    }
}

impl From<AgentError> for NativeRunError {
    fn from(error: AgentError) -> Self {
        Self::Execution(error)
    }
}

impl Display for NativeRunError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Execution(error) => error.fmt(formatter),
            Self::Heartbeat(failure) => failure.error.fmt(formatter),
        }
    }
}

pub(super) enum NativeRunOutcome {
    Completed(Box<Result<CliExecutionResult, NativeRunError>>),
    ExecutionTimedOut { timeout_secs: u64 },
    UserCancelled,
}

pub(super) enum NativeRunOutput {
    CodexAppServer { stderr: Vec<String> },
    AntigravityAcp,
    GrokAcp,
}

impl NativeRunOutcome {
    pub(super) fn is_timeout_or_cancellation(&self) -> bool {
        matches!(self, Self::ExecutionTimedOut { .. } | Self::UserCancelled)
    }

    /// Apply the run's retirement policy through the client's own close operations.
    pub(super) async fn retire_child<Client, Error: Display>(
        &self,
        client: &mut Client,
        protocol_stop_confirmed: bool,
        shutdown: impl AsyncFnOnce(&mut Client) -> Result<(), Error>,
        terminate: impl AsyncFnOnce(&mut Client) -> Result<(), Error>,
        shutdown_failure_warning: &str,
    ) -> Result<(), Error> {
        match self {
            Self::Completed(result) if result.is_ok() => shutdown(client).await,
            Self::ExecutionTimedOut { .. } | Self::UserCancelled if protocol_stop_confirmed => {
                match shutdown(client).await {
                    Ok(()) => Ok(()),
                    Err(error) => {
                        log_warn!(LOG_TAG, "{shutdown_failure_warning}: {error}");
                        terminate(client).await
                    }
                }
            }
            Self::Completed(_) | Self::ExecutionTimedOut { .. } | Self::UserCancelled => {
                terminate(client).await
            }
        }
    }

    pub(super) async fn finalize_active_input_after_shutdown(
        &self,
        active_input: &ActiveInputController,
        shutdown_succeeded: bool,
    ) -> Result<(), AgentError> {
        if shutdown_succeeded && self.is_timeout_or_cancellation() && active_input.sink_in_flight()
        {
            active_input.mark_sink_stopped_after_consumer_exit();
        }
        active_input.finalize_steered_declarations().await
    }

    /// Resolve the terminal result after declaration finalization.
    pub(super) fn finish(
        self,
        shutdown_result: Result<(), impl Display>,
        active_input_result: Result<(), AgentError>,
        output: NativeRunOutput,
        failure_diagnostic: impl FnOnce() -> Option<CliFailureDiagnostic>,
    ) -> Result<CliExecutionResult, AgentError> {
        let (backend, active_input_backend, stderr_lines) = match output {
            NativeRunOutput::CodexAppServer { stderr } => {
                (CODEX_APP_SERVER_LABEL, "Codex", Some(stderr))
            }
            NativeRunOutput::GrokAcp => ("grok acp", "Grok", None),
            NativeRunOutput::AntigravityAcp => (ANTIGRAVITY_ACP_LABEL, "Antigravity", None),
        };
        if let Err(active_input_error) = active_input_result {
            if matches!(&self, Self::Completed(result) if matches!(result.as_ref(), Err(NativeRunError::Heartbeat(_))))
            {
                log_warn!(
                    LOG_TAG,
                    "{active_input_backend} active-input cleanup failed after heartbeat failure: {active_input_error}"
                );
            } else if let Err(shutdown_error) = &shutdown_result {
                return Err(AgentError::Execution(format!(
                    "{backend} cleanup failed before active-input quiescence: {shutdown_error}"
                )));
            } else {
                return Err(active_input_error);
            }
        }

        let (exit_code, heartbeat, control_error, termination_reason, failure_context) = match self
        {
            Self::Completed(result) => match *result {
                Ok(mut result) => {
                    shutdown_result.map_err(|error| {
                        AgentError::Execution(format!("{backend} shutdown failed: {error}"))
                    })?;
                    if let Some(stderr_lines) = stderr_lines {
                        result.stderr_lines = stderr_lines;
                    }
                    return Ok(result);
                }
                Err(NativeRunError::Execution(error)) => {
                    if let Err(shutdown_error) = shutdown_result {
                        log_warn!(
                            LOG_TAG,
                            "{backend} shutdown failed after run error: {shutdown_error}"
                        );
                    }
                    return Err(match stderr_lines {
                        Some(lines) => with_stderr_tail(error, &lines),
                        None => error,
                    });
                }
                Err(NativeRunError::Heartbeat(failure)) => (
                    1,
                    failure.diagnostic,
                    failure.error,
                    failure.termination_reason,
                    "heartbeat failure",
                ),
            },
            Self::ExecutionTimedOut { timeout_secs } => (
                AGENT_EXECUTION_TIMEOUT_EXIT_CODE,
                None,
                AgentError::Execution(format!(
                    "Agent execution timed out after {timeout_secs} seconds"
                )),
                CliTerminationReason::ExecutionTimeout,
                "execution timeout",
            ),
            Self::UserCancelled => (
                1,
                None,
                AgentError::Execution("Run cancelled by user".to_string()),
                CliTerminationReason::UserCancellation,
                "user cancellation",
            ),
        };

        if let Err(shutdown_error) = shutdown_result {
            log_warn!(
                LOG_TAG,
                "{backend} termination failed after {failure_context}: {shutdown_error}"
            );
        }
        Ok(CliExecutionResult {
            stderr_lines: stderr_lines.unwrap_or_default(),
            heartbeat,
            control_error: Some(control_error),
            cli_termination: Some(CliTerminationDiagnostic::new(termination_reason)),
            ..native_execution_result(exit_code, failure_diagnostic())
        })
    }
}

pub(super) fn native_execution_result(
    exit_code: i32,
    failure_diagnostic: Option<CliFailureDiagnostic>,
) -> CliExecutionResult {
    CliExecutionResult {
        exit_code,
        cli_observed_exit: None,
        stderr_lines: Vec::new(),
        last_event_sequence: None,
        event_delivery: None,
        heartbeat: None,
        jsonl_result: None,
        post_result_cleanup_jsonl_result: None,
        failure_diagnostic,
        control_error: None,
        cli_termination: None,
        disk_full_signal: false,
    }
}

/// Retain stderr on the existing execution-error path without replacing typed
/// failures or changing heartbeat/cancellation precedence.
pub(super) fn with_stderr_tail(error: AgentError, stderr: &[String]) -> AgentError {
    const MAX_TAIL_BYTES: usize = 4096;
    const TRUNCATED: &str = "[truncated] ";

    // Freeze the evidence before appending the escaped, display-only tail.
    let mut error = match error {
        AgentError::Execution(message) if !stderr.is_empty() => {
            use crate::error::CliDiskProbe;
            use crate::failure_diagnostics::{
                is_explicit_disk_full_message, is_upstream_http_error_message,
            };
            let disk_probe = if is_upstream_http_error_message(&message) {
                CliDiskProbe::Never
            } else if is_explicit_disk_full_message(&message) {
                CliDiskProbe::Always
            } else {
                CliDiskProbe::IfStderrExplicit
            };
            AgentError::NativeCliFailure {
                message,
                disk_probe,
            }
        }
        error => error,
    };
    error.apply_stderr_disk_evidence(stderr);
    let message = match &mut error {
        AgentError::Execution(message)
        | AgentError::NativeCliFailure { message, .. }
        | AgentError::CliProcessExited { message, .. } => message,
        _ => return error,
    };
    let stderr = stderr.join("\n");

    // Keep whole escaped characters from the end, bounding the rendered bytes
    // (not just the raw input) and preventing stderr from injecting log lines.
    let mut tail = std::collections::VecDeque::new();
    let mut bytes = 0;
    for character in stderr.chars().rev() {
        let escaped = character.escape_debug().to_string();
        if bytes + escaped.len() > MAX_TAIL_BYTES - TRUNCATED.len() {
            tail.push_front(TRUNCATED.to_string());
            break;
        }
        bytes += escaped.len();
        tail.push_front(escaped);
    }
    if !stderr.is_empty() {
        message.push_str("; stderr tail: ");
    }
    for fragment in tail {
        message.push_str(&fragment);
    }
    error
}

pub(super) async fn run_with_execution_deadline(
    run: impl Future<Output = Result<CliExecutionResult, NativeRunError>>,
    deadline: Option<AgentExecutionDeadline>,
    user_cancellation: &CancellationToken,
    active_input: &ActiveInputController,
) -> NativeRunOutcome {
    tokio::pin!(run);

    let deadline = deadline.map(|deadline| {
        let at = tokio::time::Instant::from_std(deadline.at);
        (tokio::time::sleep_until(at), deadline.timeout_secs)
    });
    let deadline_elapsed = async move {
        match deadline {
            Some((sleep, timeout_secs)) => {
                sleep.await;
                timeout_secs
            }
            None => std::future::pending().await,
        }
    };
    tokio::pin!(deadline_elapsed);

    let stopped = tokio::select! {
        biased;
        result = &mut run => return NativeRunOutcome::Completed(Box::new(result)),
        () = user_cancellation.cancelled() => NativeRunOutcome::UserCancelled,
        timeout_secs = &mut deadline_elapsed => NativeRunOutcome::ExecutionTimedOut {
            timeout_secs,
        },
    };
    active_input.close_terminal();
    if active_input.sink_in_flight() {
        // Let an in-flight sink settle while retaining the selected stop reason.
        // Poll sink-idle first so clearing `sink_in_flight` and yielding exits
        // immediately without driving another run iteration after stop fired.
        let settle = async {
            tokio::select! {
                biased;
                _ = active_input.wait_for_sink_idle() => {}
                _ = &mut run => {}
            }
        };
        let _ = tokio::time::timeout(
            Duration::from_secs(ACTIVE_INPUT_SINK_QUIESCENCE_TIMEOUT_SECS),
            settle,
        )
        .await;
    }
    stopped
}
