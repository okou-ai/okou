//! Guest filesystem paths and derived runtime-file paths.
//!
//! [`GuestPaths`] is the owned path model for one guest-agent run. It is built
//! from the runtime directory captured at bootstrap and then passed explicitly
//! through callers. Avoid adding zero-argument facade readers that derive paths
//! from process-global environment state.
//!
//! Naming conventions:
//! - "system log" = guest-agent's own stderr (matches TS `SYSTEM_LOG_FILE` and API `systemLog`)
//! - "metrics" = periodic CPU/memory/disk snapshots
//! - "sandbox ops" = operation timing records (defined in guest-telemetry, re-exported here)
//! - runtime-file paths are scoped to the current run ID

pub use api_contracts::generated::constants::runners::paths::{
    CANONICAL_CODEX_HOME_DIR, CANONICAL_GUEST_HOME_DIR, CANONICAL_WORKING_DIR,
};
#[doc(inline)]
pub use guest_contracts::runtime_paths::{ensure_parent_dir, write_private};
use std::path::{Path, PathBuf};

/// File backing `agy`'s `standalone-oauth-token` item on Linux guests without a system keyring.
pub(crate) const ANTIGRAVITY_CREDENTIAL_FILE: &str = "antigravity-oauth-token";

/// Directory shared by Antigravity's native login, settings and conversations.
pub(crate) fn antigravity_config_dir(home: impl AsRef<Path>) -> PathBuf {
    home.as_ref().join(".gemini/antigravity-cli")
}

/// Disposable Grok CLI home under the Run directory, including its login and account caches.
pub(crate) const GROK_RUNTIME_SUBDIR: &str = "grok";

/// Immutable run-scoped guest paths derived from one runtime directory.
#[derive(Clone, Debug)]
pub struct GuestPaths {
    runtime_dir: PathBuf,
    failure_report_file: String,
    activity_snapshot_file: String,
    claude_append_system_prompt_file: String,
    pi_launch_payload_file: String,
    system_log_file: String,
    metrics_log_file: String,
    sandbox_ops_file: String,
    telemetry_system_log_pos_file: String,
    telemetry_metrics_pos_file: String,
    telemetry_sandbox_ops_pos_file: String,
}

impl GuestPaths {
    /// Build all run-scoped paths from an explicit runtime directory.
    pub fn from_runtime_dir(runtime_dir: impl Into<PathBuf>) -> Self {
        Self::from_runtime_dir_for_run(runtime_dir.into(), None)
    }

    fn from_runtime_dir_for_run(runtime_dir: PathBuf, run_id: Option<&str>) -> Self {
        let failure_report_file = failure_report_path_for_runtime(run_id, &runtime_dir);
        Self {
            failure_report_file: path_to_string(failure_report_file),
            activity_snapshot_file: path_to_string(
                guest_contracts::runtime_paths::activity_snapshot_file(&runtime_dir),
            ),
            claude_append_system_prompt_file: path_to_string(
                guest_contracts::runtime_paths::claude_append_system_prompt_file(&runtime_dir),
            ),
            pi_launch_payload_file: path_to_string(
                guest_contracts::runtime_paths::pi_launch_payload_file(&runtime_dir),
            ),
            system_log_file: path_to_string(guest_contracts::runtime_paths::system_log_file(
                &runtime_dir,
            )),
            metrics_log_file: path_to_string(guest_contracts::runtime_paths::metrics_log_file(
                &runtime_dir,
            )),
            sandbox_ops_file: path_to_string(guest_contracts::runtime_paths::sandbox_ops_log_file(
                &runtime_dir,
            )),
            telemetry_system_log_pos_file: path_to_string(
                guest_contracts::runtime_paths::telemetry_system_log_pos_file(&runtime_dir),
            ),
            telemetry_metrics_pos_file: path_to_string(
                guest_contracts::runtime_paths::telemetry_metrics_pos_file(&runtime_dir),
            ),
            telemetry_sandbox_ops_pos_file: path_to_string(
                guest_contracts::runtime_paths::telemetry_sandbox_ops_pos_file(&runtime_dir),
            ),
            runtime_dir,
        }
    }

    /// Build paths by resolving the current process runtime-dir contract.
    pub fn from_process_env(
        run_id: &str,
    ) -> Result<Self, guest_contracts::runtime_paths::RuntimePathError> {
        guest_contracts::runtime_paths::run_dir_from_env(run_id)
            .map(|dir| Self::from_runtime_dir_for_run(dir, Some(run_id)))
    }

    /// Build paths from values captured during bootstrap without rereading env.
    pub fn from_captured_env(
        run_id: &str,
        runtime_dir: Option<&Path>,
        process_home: Option<&Path>,
    ) -> Result<Self, guest_contracts::runtime_paths::RuntimePathError> {
        guest_contracts::runtime_paths::run_dir_from_captured_env(run_id, runtime_dir, process_home)
            .map(|dir| Self::from_runtime_dir_for_run(dir, Some(run_id)))
    }

    /// Build paths from a guest home and run id using the default layout.
    pub fn from_home(
        guest_home: impl AsRef<Path>,
        run_id: &str,
    ) -> Result<Self, guest_contracts::runtime_paths::RuntimePathError> {
        guest_contracts::runtime_paths::run_dir_for_home(guest_home, run_id)
            .map(|dir| Self::from_runtime_dir_for_run(dir, Some(run_id)))
    }

    /// Return the runtime directory captured when these paths were built.
    ///
    /// This returns the run root as a borrowed [`Path`]. The accessor only
    /// returns the captured path; it does not create, validate, or otherwise
    /// access filesystem entries.
    pub fn runtime_dir(&self) -> &Path {
        &self.runtime_dir
    }

    /// Return the volatile `GuestFailureReport` path for this run.
    ///
    /// Under the canonical Firecracker Home runtime layout this resolves to
    /// `/dev/shm/.okou-run-failure`, independent of both `/` and `/home/user`.
    /// Custom test runtime directories store `.okou-run-failure` inside
    /// `runtime_dir` so parallel host tests never collide on `/dev/shm`.
    /// This accessor returns a borrowed `&str` and only derives the path; it
    /// does not create, validate, or otherwise access the file.
    pub fn failure_report_file(&self) -> &str {
        &self.failure_report_file
    }

    /// Return the run-root `activity-snapshot.json` path.
    pub fn activity_snapshot_file(&self) -> &str {
        &self.activity_snapshot_file
    }

    /// Return the private run-root `claude-append-system-prompt` path.
    ///
    /// This transient plain-text file carries an appended system prompt to the
    /// Claude CLI child without putting the prompt in its argument vector.
    /// This accessor returns a borrowed `&str` and only derives the path; it
    /// does not create, validate, or otherwise access the file. See the
    /// canonical [Claude prompt path helper][claude_append_system_prompt_file]
    /// for the shared runtime layout.
    ///
    /// [claude_append_system_prompt_file]:
    ///     guest_contracts::runtime_paths::claude_append_system_prompt_file
    pub fn claude_append_system_prompt_file(&self) -> &str {
        &self.claude_append_system_prompt_file
    }

    /// Return the private `pi-launch-payload/payload.json` path.
    ///
    /// This transient JSON file carries launch inputs to the Pi CLI child.
    /// This accessor returns a borrowed `&str` and only derives the path; it
    /// does not create, validate, or otherwise access the file. See the
    /// canonical [Pi launch payload path helper][pi_launch_payload_file] for
    /// the shared runtime layout.
    ///
    /// [pi_launch_payload_file]: guest_contracts::runtime_paths::pi_launch_payload_file
    pub fn pi_launch_payload_file(&self) -> &str {
        &self.pi_launch_payload_file
    }

    /// Return the `logs/system.log` path.
    ///
    /// This stream contains structured guest system-log text, one line per
    /// emitted log entry; it is not a JSONL stream. This accessor returns a
    /// borrowed `&str` and only derives the path; it does not create, validate,
    /// or otherwise access the file. See the canonical [system log path helper][system_log_file]
    /// for the shared runtime layout.
    ///
    /// [system_log_file]: guest_contracts::runtime_paths::system_log_file
    pub fn system_log_file(&self) -> &str {
        &self.system_log_file
    }

    /// Return the `logs/metrics.jsonl` path.
    ///
    /// This JSONL stream contains periodic CPU, memory, and disk snapshots.
    /// This accessor returns a borrowed `&str` and only derives the path; it
    /// does not create, validate, or otherwise access the file. See the
    /// canonical [metrics log path helper][metrics_log_file] for the shared
    /// runtime layout.
    ///
    /// [metrics_log_file]: guest_contracts::runtime_paths::metrics_log_file
    pub fn metrics_log_file(&self) -> &str {
        &self.metrics_log_file
    }

    /// Return the `logs/sandbox-ops.jsonl` path.
    ///
    /// This JSONL stream contains sandbox-operation timing records. This
    /// accessor returns a borrowed `&str` and only derives the path; it does
    /// not create, validate, or otherwise access the file. See the canonical
    /// [sandbox operations log path helper][sandbox_ops_log_file] for the
    /// shared runtime layout.
    ///
    /// [sandbox_ops_log_file]: guest_contracts::runtime_paths::sandbox_ops_log_file
    pub fn sandbox_ops_file(&self) -> &str {
        &self.sandbox_ops_file
    }

    /// Return the `telemetry/system-log.pos` path.
    ///
    /// This file stores the decimal-text read/upload offset for
    /// [`Self::system_log_file`], separately from the log stream itself. This
    /// accessor returns a borrowed `&str` and only derives the path; it does
    /// not create, validate, or otherwise access the file. See the canonical
    /// [system-log telemetry position helper][telemetry_system_log_pos_file]
    /// for the shared runtime layout.
    ///
    /// [telemetry_system_log_pos_file]:
    ///     guest_contracts::runtime_paths::telemetry_system_log_pos_file
    pub fn telemetry_system_log_pos_file(&self) -> &str {
        &self.telemetry_system_log_pos_file
    }

    /// Return the `telemetry/metrics.pos` path.
    ///
    /// This file stores the decimal-text read/upload offset for
    /// [`Self::metrics_log_file`], separately from the log stream itself. This
    /// accessor returns a borrowed `&str` and only derives the path; it does
    /// not create, validate, or otherwise access the file. See the canonical
    /// [metrics telemetry position helper][telemetry_metrics_pos_file] for the
    /// shared runtime layout.
    ///
    /// [telemetry_metrics_pos_file]:
    ///     guest_contracts::runtime_paths::telemetry_metrics_pos_file
    pub fn telemetry_metrics_pos_file(&self) -> &str {
        &self.telemetry_metrics_pos_file
    }

    /// Return the `telemetry/sandbox-ops.pos` path.
    ///
    /// This file stores the decimal-text read/upload offset for
    /// [`Self::sandbox_ops_file`], separately from the log stream itself. This
    /// accessor returns a borrowed `&str` and only derives the path; it does
    /// not create, validate, or otherwise access the file. See the canonical
    /// [sandbox operations telemetry position helper][telemetry_sandbox_ops_pos_file]
    /// for the shared runtime layout.
    ///
    /// [telemetry_sandbox_ops_pos_file]:
    ///     guest_contracts::runtime_paths::telemetry_sandbox_ops_pos_file
    pub fn telemetry_sandbox_ops_pos_file(&self) -> &str {
        &self.telemetry_sandbox_ops_pos_file
    }
}

fn failure_report_path_for_runtime(run_id: Option<&str>, runtime_dir: &Path) -> PathBuf {
    let is_canonical_home_runtime = run_id.is_some_and(|run_id| {
        guest_contracts::runtime_paths::run_dir_for_home(CANONICAL_GUEST_HOME_DIR, run_id)
            .as_deref()
            == Ok(runtime_dir)
    });
    if is_canonical_home_runtime {
        crate::disk_cleanup::filesystem_root(
            guest_contracts::disk_cleanup::DiskCleanupFilesystem::Rootfs,
        )
        .join(guest_contracts::failure_report::FAILURE_REPORT_DIR)
        .join(guest_contracts::failure_report::FAILURE_REPORT_FILE)
    } else {
        runtime_dir.join(guest_contracts::failure_report::FAILURE_REPORT_FILE)
    }
}

fn path_to_string(path: PathBuf) -> String {
    path.to_string_lossy().into_owned()
}

#[cfg(test)]
mod tests;
