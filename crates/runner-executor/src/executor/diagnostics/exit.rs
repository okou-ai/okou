use api_contracts::generated::types::webhooks::agent::complete::RequestFailureReason;
use guest_contracts::diagnostics::{
    CliObservedExitDiagnostic, FailureClass, FailureDetailSource, FailureDiagnostic, FailureReason,
};
use sandbox::ExecTermination;
use tracing::info;

use super::super::{EXIT_SIGKILL, EXIT_SIGNAL_KILL, ResourceFailureKind, SandboxReuseResult};
use super::environment::{AgentEnvDiagnostics, AgentEnvKeyDiagnostics};
use super::stdout_stream::AgentStdoutStreamDiagnostics;
use runner_types::ids::RunId;

pub(in crate::executor) fn should_collect_agent_abnormal_exit_diagnostics(
    wait_cancelled: bool,
    exit: &sandbox::ProcessExit,
    stderr: &str,
    failure_diagnostic: Option<&FailureDiagnostic>,
    guest_error: Option<&str>,
    deferred_guest_failure_reason: Option<RequestFailureReason>,
) -> bool {
    let has_classified_guest_completion =
        deferred_guest_failure_reason.is_some_and(|reason| reason != RequestFailureReason::Unknown);
    let unexplained_failure = exit.diagnostic.is_empty()
        && stderr.is_empty()
        && failure_diagnostic.is_none()
        && guest_error.is_none()
        && !has_classified_guest_completion;
    let explicit_enospc = explicit_enospc_evidence([
        stderr,
        exit.diagnostic.as_str(),
        guest_error.unwrap_or_default(),
    ]);
    let guest_disk_full =
        is_guest_filesystem_full(failure_diagnostic, deferred_guest_failure_reason);

    !wait_cancelled
        && process_failed(exit)
        && (unexplained_failure || explicit_enospc || guest_disk_full)
}

pub(in crate::executor) fn is_guest_filesystem_full(
    failure_diagnostic: Option<&FailureDiagnostic>,
    deferred_guest_failure_reason: Option<RequestFailureReason>,
) -> bool {
    failure_diagnostic
        .and_then(|diagnostic| diagnostic.failure_reason)
        .is_some_and(FailureReason::is_filesystem_full)
        || deferred_guest_failure_reason
            .and_then(|reason| FailureReason::try_from(reason).ok())
            .is_some_and(FailureReason::is_filesystem_full)
}

pub(in crate::executor) fn explicit_enospc_evidence<'a>(
    values: impl IntoIterator<Item = &'a str>,
) -> bool {
    values.into_iter().any(|value| {
        let value = value.to_ascii_lowercase();
        value.contains("no space left on device") || value.contains("os error 28")
    })
}

pub(in crate::executor) fn should_collect_unattributed_sigkill_resource_diagnostics(
    wait_cancelled: bool,
    exit: &sandbox::ProcessExit,
    failure_diagnostic: Option<&FailureDiagnostic>,
) -> bool {
    let ExecTermination::Exited { exit_code } = exit.termination else {
        return false;
    };

    !wait_cancelled
        && exit_code != 0
        && exit.diagnostic.is_empty()
        && failure_diagnostic
            .is_some_and(|diagnostic| unattributed_sigkill_cli_failure(diagnostic, exit_code))
}

pub(in crate::executor) fn failure_diagnostic_reports_workload_memory_oom(
    diagnostic: Option<&FailureDiagnostic>,
) -> bool {
    diagnostic
        .and_then(|diagnostic| diagnostic.workload_resource_limit.as_ref())
        .is_some_and(|limit| {
            limit.memory_oom_events > 0
                || limit.memory_oom_kill_events > 0
                || limit.memory_oom_group_kill_events > 0
        })
}

fn unattributed_sigkill_cli_failure(diagnostic: &FailureDiagnostic, exit_code: i32) -> bool {
    diagnostic.failure_class == FailureClass::CliNonzero
        && diagnostic.cli_exit_code == Some(exit_code)
        && diagnostic.cli_termination.is_none()
        && diagnostic.failure_detail_source == Some(FailureDetailSource::FallbackExitCode)
        && diagnostic
            .cli_observed_exit
            .as_ref()
            .is_some_and(|observed_exit| {
                observed_sigkill_matches_exit_code(observed_exit, exit_code)
            })
        && !failure_diagnostic_reports_workload_memory_oom(Some(diagnostic))
}

fn observed_sigkill_matches_exit_code(
    observed_exit: &CliObservedExitDiagnostic,
    exit_code: i32,
) -> bool {
    observed_exit.is_sigkill()
        && observed_exit.exit_code.is_none()
        && observed_exit.signal_number == Some(EXIT_SIGNAL_KILL)
        && observed_exit.mapped_exit_code == EXIT_SIGKILL
        && exit_code == EXIT_SIGKILL
}

pub(in crate::executor) fn should_log_agent_bootstrap_abnormal_exit_diagnostics(
    wait_cancelled: bool,
    exit: &sandbox::ProcessExit,
    failure_diagnostic: Option<&FailureDiagnostic>,
    guest_error: Option<&str>,
    has_verified_guest_completion: bool,
) -> bool {
    !wait_cancelled
        && process_exited_nonzero(exit)
        && failure_diagnostic.is_none()
        && guest_error.is_none()
        && !has_verified_guest_completion
}

fn process_failed(exit: &sandbox::ProcessExit) -> bool {
    !matches!(exit.termination, ExecTermination::Exited { exit_code: 0 })
}

fn process_exited_nonzero(exit: &sandbox::ProcessExit) -> bool {
    matches!(exit.termination, ExecTermination::Exited { exit_code } if exit_code != 0)
}

/// Projects an actual process exit code for executor diagnostics.
pub(in crate::executor) fn process_exit_code(termination: ExecTermination) -> Option<i32> {
    match termination {
        ExecTermination::Exited { exit_code } => Some(exit_code),
        ExecTermination::TimedOut
        | ExecTermination::Cancelled
        | ExecTermination::StartFailed
        | ExecTermination::WaitFailed => None,
    }
}

pub(in crate::executor) fn log_agent_process_exit_summary(
    run_id: RunId,
    sandbox_id: &str,
    reuse_result: SandboxReuseResult,
    exit: &sandbox::ProcessExit,
    env_diagnostics: &AgentEnvDiagnostics,
    stdout_stream_diagnostics: AgentStdoutStreamDiagnostics,
) {
    info!(
        run_id = %run_id,
        sandbox_id = %sandbox_id,
        sandbox_reuse_result = reuse_result.as_wire(),
        termination = ?exit.termination,
        exit_code = ?process_exit_code(exit.termination),
        stdout_len = exit.stdout.len(),
        stderr_len = exit.stderr.len(),
        stdout_truncated = exit.stdout_truncated,
        stderr_truncated = exit.stderr_truncated,
        stdout_stream_bytes = stdout_stream_diagnostics.bytes_written,
        stdout_stream_incomplete = stdout_stream_diagnostics.stream_incomplete,
        diagnostic_present = !exit.diagnostic.is_empty(),
        stream_overflowed = exit.stream_overflowed,
        env_count = env_diagnostics.env_count,
        env_bytes = env_diagnostics.env_bytes,
        largest_env_value_lengths = %env_diagnostics.largest_entries_csv(),
        suspicious_env_keys = %env_diagnostics.suspicious_keys_csv(),
        "agent process exit summary"
    );
}

pub(in crate::executor) struct AgentAbnormalExitLogContext<'a> {
    pub(in crate::executor) run_id: RunId,
    pub(in crate::executor) sandbox_id: &'a str,
    pub(in crate::executor) reuse_result: SandboxReuseResult,
    pub(in crate::executor) exit: &'a sandbox::ProcessExit,
    pub(in crate::executor) env_diagnostics: &'a AgentEnvDiagnostics,
    pub(in crate::executor) env_key_diagnostics: &'a AgentEnvKeyDiagnostics,
    pub(in crate::executor) stdout_stream_diagnostics: AgentStdoutStreamDiagnostics,
    pub(in crate::executor) resource_failure_kind: Option<ResourceFailureKind>,
    pub(in crate::executor) guest_filesystem_full: bool,
}

impl AgentAbnormalExitLogContext<'_> {
    fn log_level(&self) -> tracing::Level {
        if self
            .resource_failure_kind
            .is_some_and(ResourceFailureKind::is_filesystem_full)
            || self.guest_filesystem_full
        {
            tracing::Level::INFO
        } else {
            tracing::Level::WARN
        }
    }
}

pub(in crate::executor) fn log_agent_abnormal_exit_env_diagnostics(
    context: &AgentAbnormalExitLogContext<'_>,
) {
    macro_rules! emit_diagnostics {
        ($level:expr) => {
            tracing::event!(
                $level,
                run_id = %context.run_id,
                sandbox_id = %context.sandbox_id,
                sandbox_reuse_result = context.reuse_result.as_wire(),
                termination = ?context.exit.termination,
                exit_code = ?process_exit_code(context.exit.termination),
                env_count = context.env_diagnostics.env_count,
                env_bytes = context.env_diagnostics.env_bytes,
                runner_owned_env_count = context.env_diagnostics.runner_owned_count,
                external_env_count = context.env_diagnostics.external_count,
                largest_env_value_lengths = %context.env_diagnostics.largest_entries_csv(),
                suspicious_env_keys = %context.env_diagnostics.suspicious_keys_csv(),
                env_keys = %context.env_key_diagnostics.logged_keys_csv(),
                omitted_env_key_count = context.env_key_diagnostics.omitted_key_count,
                resource_failure_kind = context.resource_failure_kind.map(ResourceFailureKind::as_str),
                "agent abnormal exit env diagnostics"
            );
        };
    }
    if context.log_level() == tracing::Level::INFO {
        emit_diagnostics!(tracing::Level::INFO);
    } else {
        emit_diagnostics!(tracing::Level::WARN);
    }
}

pub(in crate::executor) fn log_agent_bootstrap_abnormal_exit_diagnostics(
    context: &AgentAbnormalExitLogContext<'_>,
) {
    macro_rules! emit_diagnostics {
        ($level:expr) => {
            tracing::event!(
                $level,
                run_id = %context.run_id,
                sandbox_id = %context.sandbox_id,
                sandbox_reuse_result = context.reuse_result.as_wire(),
                termination = ?context.exit.termination,
                exit_code = ?process_exit_code(context.exit.termination),
                stdout_len = context.exit.stdout.len(),
                stderr_len = context.exit.stderr.len(),
                stdout_truncated = context.exit.stdout_truncated,
                stderr_truncated = context.exit.stderr_truncated,
                stdout_stream_bytes = context.stdout_stream_diagnostics.bytes_written,
                stdout_stream_incomplete = context.stdout_stream_diagnostics.stream_incomplete,
                captured_stderr_present = !context.exit.stderr.is_empty(),
                captured_stderr_truncated = context.exit.stderr_truncated,
                diagnostic_present = !context.exit.diagnostic.is_empty(),
                stream_overflowed = context.exit.stream_overflowed,
                env_count = context.env_diagnostics.env_count,
                env_bytes = context.env_diagnostics.env_bytes,
                runner_owned_env_count = context.env_diagnostics.runner_owned_count,
                external_env_count = context.env_diagnostics.external_count,
                largest_env_value_lengths = %context.env_diagnostics.largest_entries_csv(),
                suspicious_env_keys = %context.env_diagnostics.suspicious_keys_csv(),
                env_keys = %context.env_key_diagnostics.logged_keys_csv(),
                omitted_env_key_count = context.env_key_diagnostics.omitted_key_count,
                resource_failure_kind = context.resource_failure_kind.map(ResourceFailureKind::as_str),
                "agent bootstrap abnormal exit diagnostics"
            );
        };
    }
    if context.log_level() == tracing::Level::INFO {
        emit_diagnostics!(tracing::Level::INFO);
    } else {
        emit_diagnostics!(tracing::Level::WARN);
    }
}
