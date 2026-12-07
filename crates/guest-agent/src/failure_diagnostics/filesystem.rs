//! Resolve terminal disk-exhaustion failures without writing a diagnostic file.

use crate::filesystem::{self, FilesystemObservation};
use guest_contracts::diagnostics::{CliTerminationReason, FailureDiagnostic, FailureReason};

// Match Runner's available-byte diagnostic threshold. Cache admission reserves
// are deliberately larger and do not prove that a failed write exhausted space.
const FULL_AVAILABLE_BYTES: u64 = 1024 * 1024;

/// Refine an unclassified terminal failure from fresh rootfs/home observations.
///
/// Check the mounts when the selected failure reports disk exhaustion or the CLI
/// disappears without a terminal result. Frameworks can pass private evidence
/// without exposing raw errors. The reason remains available to `/complete`
/// even when neither diagnostic file can be written.
pub fn refine_disk_full_failure(
    exit_code: i32,
    probe_disk: bool,
    diagnostic: &mut FailureDiagnostic,
) {
    let Some(reason) =
        resolve_disk_full_failure_reason(exit_code, probe_disk, diagnostic, filesystem::observe)
    else {
        return;
    };

    diagnostic.failure_reason = Some(reason);
}

fn resolve_disk_full_failure_reason(
    exit_code: i32,
    probe_disk: bool,
    diagnostic: &FailureDiagnostic,
    observe: impl FnOnce() -> (Option<FilesystemObservation>, Option<FilesystemObservation>),
) -> Option<FailureReason> {
    if !probe_disk
        || exit_code == 0
        || diagnostic.failure_reason.is_some()
        || diagnostic.heartbeat.is_some()
        || has_unrelated_termination(diagnostic)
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

fn has_unrelated_termination(diagnostic: &FailureDiagnostic) -> bool {
    diagnostic
        .cli_termination
        .as_ref()
        .is_some_and(|termination| {
            // The Guest may be reaping in response to the CLI failure that
            // made the caller request a probe.
            !matches!(
                termination.reason,
                CliTerminationReason::PostResultReap
                    | CliTerminationReason::InitialPromptStdin
                    | CliTerminationReason::StdoutIngestion
            )
        })
}

/// Whether a bounded CLI error or stderr line explicitly reports disk exhaustion.
pub(crate) fn is_explicit_disk_full_message(message: &str) -> bool {
    let mut message = message.to_ascii_lowercase();
    if message.contains('\\') {
        message = message
            .replace("\\\\", " ")
            .replace("\\r", " ")
            .replace("\\n", " ")
            .replace("\\t", " ");
    }
    message.contains("no space left on device")
        || contains_os_error_28(&message)
        || message.contains("database or disk is full")
        || message
            .split(|character: char| !character.is_ascii_alphanumeric() && character != '_')
            .any(|word| matches!(word, "enospc" | "sqlite_full"))
}

fn contains_os_error_28(message: &str) -> bool {
    let is_word = |byte: u8| byte.is_ascii_alphanumeric() || byte == b'_';
    message
        .match_indices("os error 28")
        .any(|(start, matched)| {
            !message[..start].bytes().next_back().is_some_and(is_word)
                && !message[start + matched.len()..]
                    .bytes()
                    .next()
                    .is_some_and(is_word)
        })
}

fn exhausted(observation: FilesystemObservation) -> bool {
    observation.available_bytes <= FULL_AVAILABLE_BYTES || observation.available_inodes == 0
}

#[cfg(test)]
mod tests;
