//! Volatile single-run failure handoff written by `guest-agent` outside both disks.
//!
//! When either the root filesystem or `/home/user` is exhausted, runtime files
//! under `/home/user/.vm0/guest-agent/runs/<run-id>` cannot be written. Storing
//! the structured failure diagnostic and user-visible error message together in
//! `/dev/shm` keeps them writable off both disks, cuts Runner reads to one
//! bounded JSON read, binds the record to `run_id`, and prevents symlinked
//! plain-text reads from exposing arbitrary guest files.

use std::io;

use serde::{Deserialize, Serialize};

use crate::diagnostics::FailureDiagnostic;

/// Volatile directory relative to the Guest root, separate from both disks.
pub const FAILURE_REPORT_DIR: &str = "dev/shm";

/// One volatile failure-report slot per VM, removed before VM reuse or caching.
pub const FAILURE_REPORT_FILE: &str = ".okou-run-failure";

/// Maximum serialized byte size of the volatile failure report.
pub const MAX_FAILURE_REPORT_BYTES: usize = 128 * 1024;

/// Absolute Guest path read by Runner after an abnormal agent exit.
#[must_use]
pub fn failure_report_path() -> String {
    format!("/{FAILURE_REPORT_DIR}/{FAILURE_REPORT_FILE}")
}

/// Structured Guest failure handoff carrying the error text and diagnostic together.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GuestFailureReport {
    /// Run identifier this failure report belongs to.
    pub run_id: String,
    /// Optional trimmed user-visible failure message produced by `guest-agent`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error_message: Option<String>,
    /// Optional structured failure diagnostic produced by `guest-agent`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub diagnostic: Option<FailureDiagnostic>,
}

impl GuestFailureReport {
    /// Build a non-empty failure report, trimming whitespace from `error_message`.
    ///
    /// Returns `None` when `run_id` is empty or neither `error_message` nor
    /// `diagnostic` is present.
    #[must_use]
    pub fn new(
        run_id: impl Into<String>,
        error_message: Option<&str>,
        diagnostic: Option<FailureDiagnostic>,
    ) -> Option<Self> {
        let run_id = run_id.into();
        if run_id.is_empty() {
            return None;
        }
        let error_message = normalize_error_message(error_message);
        if error_message.is_none() && diagnostic.is_none() {
            return None;
        }
        Some(Self {
            run_id,
            error_message,
            diagnostic,
        })
    }

    /// Serialize the failure report within [`MAX_FAILURE_REPORT_BYTES`].
    ///
    /// When an oversized `error_message` would push the JSON payload past the
    /// read cap, `error_message` is truncated on a UTF-8 boundary so the
    /// structured `diagnostic` is preserved.
    ///
    /// # Errors
    ///
    /// Returns an error if serialization fails or the report exceeds
    /// [`MAX_FAILURE_REPORT_BYTES`] even without `error_message`.
    pub fn encode(&self) -> io::Result<Vec<u8>> {
        let mut report = Self {
            run_id: self.run_id.clone(),
            error_message: normalize_error_message(self.error_message.as_deref()),
            diagnostic: self.diagnostic.clone(),
        };
        if report.run_id.is_empty()
            || (report.error_message.is_none() && report.diagnostic.is_none())
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "guest failure report requires a run_id and at least one payload field",
            ));
        }

        let bytes = serde_json::to_vec(&report)?;
        if bytes.len() <= MAX_FAILURE_REPORT_BYTES {
            return Ok(bytes);
        }

        let Some(full_message) = report.error_message.take() else {
            return Err(io::Error::other(
                "guest failure report exceeds the maximum size limit",
            ));
        };

        let base_bytes = serde_json::to_vec(&report)?;
        if base_bytes.len() > MAX_FAILURE_REPORT_BYTES {
            return Err(io::Error::other(
                "guest failure diagnostic exceeds the maximum size limit",
            ));
        }

        let mut low = 0usize;
        let mut high = full_message.len();
        let mut best_bytes = base_bytes;

        while low < high {
            let mid = low + (high - low).div_ceil(2);
            let floor = full_message.floor_char_boundary(mid);
            let (boundary, stepped_up) = if floor > low {
                (floor, false)
            } else {
                let ceil = full_message.ceil_char_boundary(mid);
                if ceil > high {
                    break;
                }
                (ceil, true)
            };
            report.error_message = normalize_error_message(Some(&full_message[..boundary]));
            let candidate = serde_json::to_vec(&report)?;
            if candidate.len() <= MAX_FAILURE_REPORT_BYTES {
                best_bytes = candidate;
                low = boundary;
            } else if stepped_up {
                break;
            } else {
                high = boundary - 1;
            }
        }

        if low == 0 && report.diagnostic.is_none() {
            return Err(io::Error::other(
                "guest failure report exceeds the maximum size limit",
            ));
        }

        Ok(best_bytes)
    }

    /// Decode and validate a bounded failure report for `expected_run_id`.
    ///
    /// Returns `None` when the payload exceeds [`MAX_FAILURE_REPORT_BYTES`], is
    /// not valid JSON, belongs to a different run, or contains neither an error
    /// message nor a structured diagnostic.
    #[must_use]
    pub fn decode(bytes: &[u8], expected_run_id: &str) -> Option<Self> {
        if expected_run_id.is_empty()
            || bytes.len() > MAX_FAILURE_REPORT_BYTES
            || bytes.iter().all(u8::is_ascii_whitespace)
        {
            return None;
        }
        let mut report: Self = serde_json::from_slice(bytes).ok()?;
        if report.run_id != expected_run_id {
            return None;
        }
        report.error_message = normalize_error_message(report.error_message.as_deref());
        if report.error_message.is_none() && report.diagnostic.is_none() {
            return None;
        }
        Some(report)
    }
}

fn normalize_error_message(message: Option<&str>) -> Option<String> {
    message
        .map(str::trim)
        .filter(|message| !message.is_empty())
        .map(str::to_owned)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::diagnostics::{
        AgentFramework, FailureClass, FailureDetailSource, FailureReason, PromptMetadata,
    };

    fn sample_diagnostic() -> FailureDiagnostic {
        FailureDiagnostic::new(
            FailureClass::CliNonzero,
            AgentFramework::Antigravity,
            PromptMetadata::from_prompt("investigate disk usage"),
        )
        .with_cli_exit_code(2)
        .with_failure_detail_source(FailureDetailSource::FallbackExitCode)
        .with_failure_reason(FailureReason::GuestHomeFilesystemFull)
    }

    #[test]
    fn round_trips_valid_report_and_trims_error_message() {
        let report = GuestFailureReport::new(
            "run-123",
            Some("  Antigravity exited without a terminal result \n"),
            Some(sample_diagnostic()),
        )
        .unwrap();

        let encoded = report.encode().unwrap();
        let decoded = GuestFailureReport::decode(&encoded, "run-123").unwrap();

        assert_eq!(decoded.run_id, "run-123");
        assert_eq!(
            decoded.error_message.as_deref(),
            Some("Antigravity exited without a terminal result")
        );
        assert_eq!(decoded.diagnostic, Some(sample_diagnostic()));
    }

    #[test]
    fn rejects_mismatched_run_id_empty_payload_and_oversized_bytes() {
        let report = GuestFailureReport::new("run-1", Some("boom"), None).unwrap();
        let encoded = report.encode().unwrap();

        assert_eq!(GuestFailureReport::decode(&encoded, "run-2"), None);
        assert_eq!(GuestFailureReport::decode(&encoded, ""), None);
        assert_eq!(
            GuestFailureReport::decode(br#"{"runId":"run-1","errorMessage":"   "}"#, "run-1"),
            None
        );
        assert_eq!(
            GuestFailureReport::decode(&vec![b' '; MAX_FAILURE_REPORT_BYTES + 1], "run-1"),
            None
        );
        assert_eq!(GuestFailureReport::new("run-1", Some("  \n "), None), None);
        assert_eq!(GuestFailureReport::new("", Some("boom"), None), None);
    }

    #[test]
    fn decode_tolerates_unknown_fields() {
        let report =
            GuestFailureReport::new("run-1", Some("boom"), Some(sample_diagnostic())).unwrap();
        let mut json = serde_json::to_value(&report).unwrap();
        json["schemaVersion"] = serde_json::json!(999);
        let bytes = serde_json::to_vec(&json).unwrap();

        assert_eq!(GuestFailureReport::decode(&bytes, "run-1"), Some(report));
    }

    #[test]
    fn encode_truncates_oversized_multibyte_error_message_without_dropping_diagnostic() {
        let huge = "满".repeat(MAX_FAILURE_REPORT_BYTES);
        let diagnostic = sample_diagnostic();
        let report =
            GuestFailureReport::new("run-1", Some(&huge), Some(diagnostic.clone())).unwrap();

        let encoded = report.encode().unwrap();
        assert!(encoded.len() <= MAX_FAILURE_REPORT_BYTES);

        let decoded = GuestFailureReport::decode(&encoded, "run-1").unwrap();
        assert_eq!(decoded.diagnostic, Some(diagnostic));
        let truncated = decoded.error_message.expect("truncated message retained");
        assert!(!truncated.is_empty());
        assert!(truncated.len() < huge.len());
        assert!(huge.starts_with(&truncated));
    }

    #[test]
    fn encode_retains_leading_multibyte_char_under_tight_budget_and_rejects_unencodable_error_only()
    {
        // Leave room for a single 4-byte character plus JSON framing.
        let one_char_overhead = serde_json::to_vec(&GuestFailureReport {
            run_id: String::new(),
            error_message: Some("😀".to_string()),
            diagnostic: None,
        })
        .unwrap()
        .len();
        let tight_run_id = "r".repeat(MAX_FAILURE_REPORT_BYTES - one_char_overhead);
        let report = GuestFailureReport::new(
            tight_run_id.clone(),
            Some(&format!("😀{}", "x".repeat(32))),
            None,
        )
        .unwrap();
        let encoded = report.encode().unwrap();
        assert!(encoded.len() <= MAX_FAILURE_REPORT_BYTES);
        let decoded = GuestFailureReport::decode(&encoded, &tight_run_id).unwrap();
        assert_eq!(decoded.error_message.as_deref(), Some("😀"));

        // When even a 1-byte message cannot fit and no diagnostic exists, encode
        // must error rather than emit an undecodable empty payload.
        let no_room_run_id = "r".repeat(MAX_FAILURE_REPORT_BYTES - one_char_overhead + 4);
        let unencodable = GuestFailureReport::new(no_room_run_id, Some("overflow"), None).unwrap();
        assert!(unencodable.encode().is_err());
    }
}
