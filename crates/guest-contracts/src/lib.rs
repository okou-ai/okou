#![deny(missing_docs)]

//! Shared contracts between the runner and guest binaries.
//!
//! Keep guest-only runtime helpers in `guest-telemetry`. This crate is for names,
//! values, and filesystem conventions both sides must keep in lockstep.

pub mod active_input;
pub mod antigravity_failure;
pub mod cli_agent_session_id;
pub mod cli_stderr_diagnostics;
pub mod codex_failure;
pub mod codex_session_path;
pub mod codex_thread_id;
pub mod connector_account_context;
pub mod deferred_completion;
pub mod diagnostics;
pub mod disk_cleanup;
pub mod dns_readiness;
pub mod env;
pub mod epoch_milliseconds;
pub mod exec_limits;
pub mod exec_terminal;
pub mod failure_report;
pub mod file_write;
pub mod guest_binary;
pub mod guest_timezone;
pub mod home_cache_history;
pub mod home_mount;
pub mod log_append;
pub mod managed_command;
pub mod managed_task;
pub mod memory_snapshot;
pub mod model_transport;
#[cfg(all(target_os = "linux", feature = "session-files"))]
pub mod nofollow_fs;
pub mod okou_cli;
pub mod oom_evidence;
pub mod process_containment;
pub mod reuse_preparation;
pub mod runtime_environment;
pub mod runtime_paths;
pub mod sandbox_startup;
#[cfg(target_os = "linux")]
pub mod sealed_input;
pub mod session_backup;
#[cfg(all(target_os = "linux", feature = "session-files"))]
pub mod session_files;
pub mod session_source;
pub mod stdout_framing;
pub mod storage_files;
pub mod storage_manifest;
pub mod storage_paths;
pub mod storage_resources;

pub mod agent_instructions;
