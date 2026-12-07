use super::*;
use guest_contracts::diagnostics::{
    AgentFramework, CliTerminationDiagnostic, FailureClass, FailureDetailSource,
    HeartbeatFailureDiagnostic, PromptMetadata,
};

fn observation(available_bytes: u64, available_inodes: u64) -> FilesystemObservation {
    FilesystemObservation {
        used_bytes: 24 * 1024 * 1024 - available_bytes,
        total_bytes: 24 * 1024 * 1024,
        available_bytes,
        used_inodes: 1024 - available_inodes,
        total_inodes: 1024,
        available_inodes,
    }
}

fn diagnostic() -> FailureDiagnostic {
    FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Pi,
        PromptMetadata::from_prompt("continue"),
    )
}

#[test]
fn selected_terminal_enospc_uses_precise_independent_filesystem_evidence() {
    let diagnostic = diagnostic();
    let healthy = observation(FULL_AVAILABLE_BYTES + 1, 100);
    let full_bytes = observation(0, 100);
    let low_bytes = observation(FULL_AVAILABLE_BYTES, 100);
    let full_inodes = observation(8 * 1024 * 1024, 0);

    for message in [
        "ENOSPC: no space left on device, write",
        "No space left on device (os error 28)",
        "write failed: ENOSPC",
        "SQLiteError: database or disk is full",
        "write failed: SQLITE_FULL",
    ] {
        for (rootfs, home, expected) in [
            (
                Some(healthy),
                Some(full_bytes),
                Some(FailureReason::GuestHomeFilesystemFull),
            ),
            (
                Some(healthy),
                Some(low_bytes),
                Some(FailureReason::GuestHomeFilesystemFull),
            ),
            (
                Some(healthy),
                Some(full_inodes),
                Some(FailureReason::GuestHomeFilesystemFull),
            ),
            (
                Some(full_bytes),
                Some(healthy),
                Some(FailureReason::GuestRootFilesystemFull),
            ),
            (
                Some(full_inodes),
                Some(healthy),
                Some(FailureReason::GuestRootFilesystemFull),
            ),
            (
                Some(full_bytes),
                Some(full_inodes),
                Some(FailureReason::GuestRootFilesystemFull),
            ),
            (
                None,
                Some(full_bytes),
                Some(FailureReason::GuestHomeFilesystemFull),
            ),
            (Some(healthy), Some(healthy), None),
            (Some(healthy), None, None),
            (None, None, None),
        ] {
            assert_eq!(
                resolve_disk_full_failure_reason(1, Some(message), false, &diagnostic, || {
                    (rootfs, home)
                }),
                expected,
                "message={message}, rootfs={rootfs:?}, home={home:?}"
            );
        }
    }
}

#[test]
fn unexplained_abnormal_exits_and_explicit_signals_classify_exhausted_filesystems() {
    let healthy = observation(FULL_AVAILABLE_BYTES + 1, 100);
    let full_bytes = observation(0, 100);
    let full_inodes = observation(8 * 1024 * 1024, 0);

    let antigravity_fallback = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(2)
    .with_failure_detail_source(FailureDetailSource::FallbackExitCode);
    let generic_fallback = diagnostic()
        .with_cli_exit_code(2)
        .with_failure_detail_source(FailureDetailSource::FallbackExitCode);
    let execution_error = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    );
    let antigravity_sanitized_result = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::AntigravityResult);
    let post_result_reap_enospc = diagnostic()
        .with_failure_detail_source(FailureDetailSource::PiResult)
        .with_cli_termination(CliTerminationDiagnostic::new(
            CliTerminationReason::PostResultReap,
        ));

    for (label, exit_code, message, explicit_signal, diagnostic) in [
        (
            "antigravity-fallback-exit",
            2,
            Some("Antigravity exited without a terminal result"),
            false,
            &antigravity_fallback,
        ),
        (
            "generic-fallback-exit",
            2,
            Some("Agent exited with code 2"),
            false,
            &generic_fallback,
        ),
        (
            "lost-cli-transport",
            1,
            Some("execution: antigravity acp process failed"),
            true,
            &execution_error,
        ),
        (
            "observed-cli-exit-without-message",
            1,
            None,
            true,
            &execution_error,
        ),
        (
            "sanitized-antigravity-explicit-signal",
            1,
            Some("Antigravity reported an execution error"),
            true,
            &antigravity_sanitized_result,
        ),
        (
            "post-result-reap-with-enospc",
            1,
            Some("ENOSPC: no space left on device, write"),
            false,
            &post_result_reap_enospc,
        ),
    ] {
        for (rootfs, home, expected) in [
            (
                Some(healthy),
                Some(full_bytes),
                Some(FailureReason::GuestHomeFilesystemFull),
            ),
            (
                Some(healthy),
                Some(full_inodes),
                Some(FailureReason::GuestHomeFilesystemFull),
            ),
            (
                Some(full_bytes),
                Some(healthy),
                Some(FailureReason::GuestRootFilesystemFull),
            ),
            (Some(healthy), Some(healthy), None),
            (None, None, None),
        ] {
            assert_eq!(
                resolve_disk_full_failure_reason(
                    exit_code,
                    message,
                    explicit_signal,
                    diagnostic,
                    || (rootfs, home),
                ),
                expected,
                "{label}: rootfs={rootfs:?}, home={home:?}"
            );
        }
    }
}

#[test]
fn explicit_disk_full_message_matches_whole_error_tokens() {
    for positive in [
        "ENOSPC",
        "write failed: ENOSPC",
        "No space left on device",
        "os error 28",
        "retry after os error 280: write failed (OS error 28)",
        "database or disk is full",
        "SQLITE_FULL: cannot commit",
        "sqlite_full",
    ] {
        assert!(is_explicit_disk_full_message(positive), "{positive}");
    }
    for negative in [
        "provider stream interrupted",
        "Antigravity reported an execution error",
        "enospc_wrapper_name",
        "my_sqlite_fullness_metric",
        "os error 280",
        "os error 28_private_marker",
    ] {
        assert!(!is_explicit_disk_full_message(negative), "{negative}");
    }
}

#[test]
fn only_unclassified_eligible_failures_trigger_a_disk_probe() {
    let base = diagnostic();
    let pi_result = diagnostic().with_failure_detail_source(FailureDetailSource::PiResult);
    let claude_result = diagnostic().with_failure_detail_source(FailureDetailSource::ClaudeResult);
    let codex_result = diagnostic().with_failure_detail_source(FailureDetailSource::CodexJsonl);
    let antigravity_result = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    )
    .with_failure_detail_source(FailureDetailSource::AntigravityResult);
    let stderr_result = diagnostic().with_failure_detail_source(FailureDetailSource::Stderr);
    let rejected_request = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("continue"),
    );
    let known_provider = diagnostic()
        .with_failure_detail_source(FailureDetailSource::FallbackExitCode)
        .with_failure_reason(FailureReason::ProviderRateLimited);
    let timeout = diagnostic()
        .with_failure_detail_source(FailureDetailSource::FallbackExitCode)
        .with_failure_reason(FailureReason::ExecutionTimeout);
    let heartbeat_without_termination = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    )
    .with_heartbeat(HeartbeatFailureDiagnostic {
        failed_cycles: Vec::new(),
    });

    for (exit_code, message, explicit_signal, diagnostic) in [
        (0, Some("tool failed with ENOSPC; recovered"), true, &base),
        (1, None, false, &base),
        (1, Some("provider stream interrupted"), false, &base),
        (1, Some("provider stream interrupted"), false, &pi_result),
        (1, Some("provider error"), false, &claude_result),
        (1, Some("turn failed"), false, &codex_result),
        (
            1,
            Some("Antigravity reported an execution error"),
            false,
            &antigravity_result,
        ),
        (1, Some("network error"), false, &stderr_result),
        (
            1,
            Some("codex app-server RPC error for turn/start: invalid params"),
            false,
            &rejected_request,
        ),
        (1, Some("ENOSPC"), true, &known_provider),
        (124, Some("ENOSPC"), true, &timeout),
        (1, Some("ENOSPC"), true, &heartbeat_without_termination),
    ] {
        assert_eq!(
            resolve_disk_full_failure_reason(
                exit_code,
                message,
                explicit_signal,
                diagnostic,
                || panic!("this terminal outcome must not trigger a disk probe"),
            ),
            None,
            "exit_code={exit_code}, message={message:?}, explicit_signal={explicit_signal}, diagnostic={diagnostic:?}"
        );
    }

    for reason in [
        CliTerminationReason::UserCancellation,
        CliTerminationReason::ExecutionTimeout,
        CliTerminationReason::StuckToolWatchdog,
        CliTerminationReason::HeartbeatError,
        CliTerminationReason::HeartbeatPanic,
        CliTerminationReason::InitialPromptStdin,
        CliTerminationReason::EventDelivery,
        CliTerminationReason::StdoutIngestion,
    ] {
        let control_diagnostic = FailureDiagnostic::new(
            FailureClass::CliExecutionError,
            AgentFramework::Antigravity,
            PromptMetadata::from_prompt("continue"),
        )
        .with_failure_detail_source(FailureDetailSource::FallbackExitCode)
        .with_cli_termination(CliTerminationDiagnostic::new(reason));
        assert_eq!(
            resolve_disk_full_failure_reason(
                1,
                Some("ENOSPC: no space left on device"),
                true,
                &control_diagnostic,
                || panic!("guest-control termination {reason:?} must not trigger a disk probe"),
            ),
            None,
            "reason={reason:?}"
        );
    }
}
