//! Resolve terminal disk-exhaustion failures without writing a diagnostic file.

use crate::filesystem::{self, FilesystemObservation};
use guest_contracts::diagnostics::{
    CliTerminationReason, FailureClass, FailureDetailSource, FailureDiagnostic, FailureReason,
};

// Match Runner's available-byte diagnostic threshold. Cache admission reserves
// are deliberately larger and do not prove that a failed write exhausted space.
const FULL_AVAILABLE_BYTES: u64 = 1024 * 1024;

/// Refine an unclassified terminal failure from fresh rootfs/home observations.
///
/// The selected execution failure (or an internal framework-owned disk-full
/// signal that preserves raw error privacy) and unexplained abnormal exits
/// (`FallbackExitCode` or non-control `CliExecutionError`) trigger fresh
/// no-write filesystem measurements. Tool output and Agent prose never enter
/// this boundary. The reason remains in memory even when the filesystem cannot
/// persist either diagnostic file before `/complete`.
pub fn refine_disk_full_failure(
    exit_code: i32,
    selected_failure_message: Option<&str>,
    explicit_disk_full_signal: bool,
    diagnostic: &mut FailureDiagnostic,
) {
    let Some(reason) = resolve_disk_full_failure_reason(
        exit_code,
        selected_failure_message,
        explicit_disk_full_signal,
        diagnostic,
        filesystem::observe,
    ) else {
        return;
    };

    diagnostic.failure_reason = Some(reason);
}

fn resolve_disk_full_failure_reason(
    exit_code: i32,
    selected_failure_message: Option<&str>,
    explicit_disk_full_signal: bool,
    diagnostic: &FailureDiagnostic,
    observe: impl FnOnce() -> (Option<FilesystemObservation>, Option<FilesystemObservation>),
) -> Option<FailureReason> {
    if exit_code == 0
        || diagnostic.failure_reason.is_some()
        || diagnostic.heartbeat.is_some()
        || is_guest_control_termination(diagnostic)
        || !should_probe_disk_full(
            selected_failure_message,
            explicit_disk_full_signal,
            diagnostic,
        )
    {
        return None;
    }

    let (rootfs, home) = observe();
    if rootfs.is_some_and(exhausted) {
        Some(FailureReason::GuestRootFilesystemFull)
    } else if home.is_some_and(exhausted) {
        Some(FailureReason::GuestHomeFilesystemFull)
    } else {
        None
    }
}

fn is_guest_control_termination(diagnostic: &FailureDiagnostic) -> bool {
    diagnostic
        .cli_termination
        .as_ref()
        .is_some_and(|termination| {
            !matches!(termination.reason, CliTerminationReason::PostResultReap)
        })
}

fn should_probe_disk_full(
    selected_failure_message: Option<&str>,
    explicit_disk_full_signal: bool,
    diagnostic: &FailureDiagnostic,
) -> bool {
    explicit_disk_full_signal
        || selected_failure_message.is_some_and(is_explicit_disk_full_message)
        || diagnostic.failure_detail_source == Some(FailureDetailSource::FallbackExitCode)
        || diagnostic.failure_class == FailureClass::CliExecutionError
}

/// Whether a bounded CLI error or stderr line explicitly reports disk exhaustion.
pub(crate) fn is_explicit_disk_full_message(message: &str) -> bool {
    let message = message.to_ascii_lowercase();
    message.contains("no space left on device")
        || contains_os_error_28(&message)
        || message.contains("database or disk is full")
        || message
            .split(|character: char| !character.is_ascii_alphanumeric() && character != '_')
            .any(|word| matches!(word, "enospc" | "sqlite_full"))
}

fn contains_os_error_28(message: &str) -> bool {
    const NEEDLE: &str = "os error 28";
    let mut remainder = message;
    while let Some(index) = remainder.find(NEEDLE) {
        let after = &remainder[index + NEEDLE.len()..];
        if !after.as_bytes().first().is_some_and(u8::is_ascii_digit) {
            return true;
        }
        remainder = after;
    }
    false
}

fn exhausted(observation: FilesystemObservation) -> bool {
    observation.available_bytes <= FULL_AVAILABLE_BYTES || observation.available_inodes == 0
}

#[cfg(test)]
mod tests;
