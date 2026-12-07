use super::*;
use guest_contracts::diagnostics::{
    AgentFramework, CliTerminationDiagnostic, FailureClass, HeartbeatFailureDiagnostic,
    PromptMetadata,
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
fn eligible_failures_use_precise_independent_filesystem_evidence() {
    let diagnostic = diagnostic().with_cli_termination(CliTerminationDiagnostic::new(
        CliTerminationReason::PostResultReap,
    ));
    let healthy = observation(FULL_AVAILABLE_BYTES + 1, 100);
    let full_bytes = observation(0, 100);
    let low_bytes = observation(FULL_AVAILABLE_BYTES, 100);
    let full_inodes = observation(8 * 1024 * 1024, 0);
    let root_full = Some(FailureReason::GuestRootFilesystemFull);
    let home_full = Some(FailureReason::GuestHomeFilesystemFull);

    for (rootfs, home, expected) in [
        (Some(healthy), Some(full_bytes), home_full),
        (Some(healthy), Some(low_bytes), home_full),
        (Some(healthy), Some(full_inodes), home_full),
        (Some(full_bytes), Some(healthy), root_full),
        (Some(full_inodes), Some(healthy), root_full),
        (Some(full_bytes), Some(full_inodes), root_full),
        (None, Some(full_bytes), home_full),
        (Some(full_bytes), None, root_full),
        (Some(healthy), Some(healthy), None),
        (Some(healthy), None, None),
        (None, None, None),
    ] {
        assert_eq!(
            resolve_disk_full_failure_reason(
                1,
                DiskEvidence::LocalErrorOrDisconnect,
                &diagnostic,
                || (rootfs, home)
            ),
            expected,
            "rootfs={rootfs:?}, home={home:?}",
        );
    }
}

#[test]
fn cli_pipe_failure_remains_eligible_when_guest_reaps_the_child() {
    for reason in [
        CliTerminationReason::InitialPromptStdin,
        CliTerminationReason::StdoutIngestion,
    ] {
        let diagnostic = diagnostic().with_cli_termination(CliTerminationDiagnostic::new(reason));
        let full_home = observation(0, 100);
        assert_eq!(
            resolve_disk_full_failure_reason(
                1,
                DiskEvidence::LocalErrorOrDisconnect,
                &diagnostic,
                || (None, Some(full_home))
            ),
            Some(FailureReason::GuestHomeFilesystemFull),
            "{reason:?}"
        );
        assert_eq!(
            resolve_disk_full_failure_reason(1, DiskEvidence::None, &diagnostic, || panic!(
                "cleanup without a qualifying CLI failure must not probe: {reason:?}"
            )),
            None,
        );
    }
}

#[test]
fn explicit_disk_full_message_matches_whole_error_tokens() {
    for positive in [
        "ENOSPC",
        "write failed: ENOSPC",
        "write failed:\\nENOSPC",
        "No space left on device",
        "os error 28",
        "io error:\\nos error 28",
        "retry after os error 280: write failed (OS error 28)",
        "database or disk is full",
        "SQLITE_FULL: cannot commit",
        "commit failed:\\r\\nSQLITE_FULL",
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
        "c:\\\\nenospc",
    ] {
        assert!(!is_explicit_disk_full_message(negative), "{negative}");
    }
}

#[test]
fn only_unclassified_eligible_failures_trigger_a_disk_probe() {
    let base = diagnostic();
    let provider = diagnostic().with_failure_reason(FailureReason::ProviderRateLimited);
    let timeout = diagnostic().with_failure_reason(FailureReason::ExecutionTimeout);
    let heartbeat = diagnostic().with_heartbeat(HeartbeatFailureDiagnostic {
        failed_cycles: Vec::new(),
    });
    for (exit_code, evidence, diagnostic) in [
        (0, DiskEvidence::LocalErrorOrDisconnect, &base),
        (1, DiskEvidence::None, &base),
        (1, DiskEvidence::LocalErrorOrDisconnect, &provider),
        (124, DiskEvidence::LocalErrorOrDisconnect, &timeout),
        (1, DiskEvidence::LocalErrorOrDisconnect, &heartbeat),
    ] {
        assert_eq!(
            resolve_disk_full_failure_reason(exit_code, evidence, diagnostic, || panic!(
                "unexpected disk probe: {diagnostic:?}"
            )),
            None,
        );
    }

    for reason in [
        CliTerminationReason::UserCancellation,
        CliTerminationReason::ExecutionTimeout,
        CliTerminationReason::StuckToolWatchdog,
        CliTerminationReason::HeartbeatError,
        CliTerminationReason::HeartbeatPanic,
        CliTerminationReason::EventDelivery,
    ] {
        let diagnostic = diagnostic().with_cli_termination(CliTerminationDiagnostic::new(reason));
        assert_eq!(
            resolve_disk_full_failure_reason(
                1,
                DiskEvidence::LocalErrorOrDisconnect,
                &diagnostic,
                || panic!("guest-control termination {reason:?} triggered a disk probe")
            ),
            None,
        );
    }
}
