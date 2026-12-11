//! Private stdin/stdout contract for the Guest Agent's ephemeral exec helper.
//!
//! The helper's decoded file budget exceeds the existing Guest Control stdin
//! frame budget. Callers must also check serialized size against their transport.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};
use uuid::Uuid;

/// Guest Agent helper subcommand.
pub const EPHEMERAL_EXEC_COMMAND: &str = "ephemeral-exec";
/// Maximum bytes accepted by the helper's JSON reader, including base64.
pub const EPHEMERAL_EXEC_MAX_REQUEST_BYTES: usize = 768 * 1024;
/// Maximum number of task input files.
pub const EPHEMERAL_EXEC_MAX_INPUT_FILES: usize = 16;
/// Combined decoded input file budget.
pub const EPHEMERAL_EXEC_MAX_INPUT_FILE_BYTES: usize = 512 * 1024;
/// Maximum retainable raw stdout bytes.
pub const EPHEMERAL_EXEC_MAX_STDOUT_BYTES: usize = 512 * 1024;
/// Maximum retainable raw stderr bytes.
pub const EPHEMERAL_EXEC_MAX_STDERR_BYTES: usize = 64 * 1024;
/// Maximum number of files requested for capture.
pub const EPHEMERAL_EXEC_MAX_CAPTURE_FILES: usize = 8;
/// Combined raw capture file budget, applied in request order.
pub const EPHEMERAL_EXEC_MAX_CAPTURE_FILE_BYTES: usize = 256 * 1024;
/// Shortest accepted workload timeout.
pub const EPHEMERAL_EXEC_MIN_TIMEOUT_MS: u64 = 1_000;
/// Longest accepted workload timeout.
pub const EPHEMERAL_EXEC_MAX_TIMEOUT_MS: u64 = 60_000;

/// A single bounded execution inside an already isolated ephemeral VM.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct EphemeralExecRequest {
    /// Task identity used to create its exclusive working directory.
    pub task_id: Uuid,
    /// Absolute executable and literal arguments in execution order.
    pub argv: Vec<String>,
    /// Additional task environment entries.
    #[serde(default)]
    pub env: BTreeMap<String, String>,
    /// Files to materialize before executing the workload.
    #[serde(default)]
    pub files: Vec<EphemeralExecInputFile>,
    /// Wall-clock budget from workload spawn to exit.
    pub timeout_ms: u64,
    /// Retention budget and paths for the response.
    #[serde(default)]
    pub capture: EphemeralExecCapture,
}

/// One input file to materialize under the working directory.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct EphemeralExecInputFile {
    /// Relative path with normal components only.
    pub path: String,
    /// Standard base64 file bytes.
    pub content_base64: String,
    /// Unix permission bits, restricted to 0600 or 0700.
    pub mode: u32,
}

/// Requested output capture within the helper's hard ceilings.
#[derive(Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase", deny_unknown_fields)]
pub struct EphemeralExecCapture {
    /// Retain this many raw stdout bytes. Zero still drains the stream.
    pub stdout_max_bytes: usize,
    /// Retain this many raw stderr bytes. Zero still drains the stream.
    pub stderr_max_bytes: usize,
    /// Requested task-relative output paths in budget priority order.
    pub files: Vec<String>,
}

impl Default for EphemeralExecCapture {
    fn default() -> Self {
        Self {
            stdout_max_bytes: 64 * 1024,
            stderr_max_bytes: 16 * 1024,
            files: Vec::new(),
        }
    }
}

/// Workload result after the helper captures output and removes its directory.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct EphemeralExecResponse {
    /// Child exit code when it exited normally.
    pub exit_code: Option<i32>,
    /// Whether the workload outlived its deadline.
    pub timed_out: bool,
    /// Retained raw bytes decoded with UTF-8 replacement for invalid sequences.
    pub stdout: String,
    /// Retained raw bytes decoded with UTF-8 replacement for invalid sequences.
    pub stderr: String,
    /// Whether stdout was incomplete or exceeded its retention limit.
    pub stdout_truncated: bool,
    /// Whether stderr was incomplete or exceeded its retention limit.
    pub stderr_truncated: bool,
    /// Captured files in request order.
    pub files: Vec<EphemeralExecCapturedFile>,
    /// Elapsed milliseconds from workload spawn through output capture.
    pub duration_ms: u64,
}

/// One requested output file and its retained content, when present.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct EphemeralExecCapturedFile {
    /// Task-relative path from the capture request.
    pub path: String,
    /// Null when the workload did not produce this file.
    pub content_base64: Option<String>,
    /// Whether the available file exceeded the remaining capture budget.
    pub truncated: bool,
}
