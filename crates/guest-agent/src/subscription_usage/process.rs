//! Shared child-process lifecycle, pipe draining, debug-only override
//! resolution, and one-shot execution helpers for isolated subscription-usage
//! probes.

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use guest_contracts::runtime_environment::SYSTEM_PATH;
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::{Child, Command};
use tokio::task::JoinHandle;
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

use crate::cli::process_group::ChildProcessGroup;
use crate::workload_containment::WorkloadContainment;

use super::ProxyCaEnv;
use super::workspace::IsolatedWorkspace;

const DEFAULT_TEMP_PARENT: &str = "/tmp";
const DRAIN_CHUNK_BYTES: usize = 4 * 1024;
const CHILD_REAP_GRACE: Duration = Duration::from_secs(2);
const PIPE_DRAIN_GRACE: Duration = Duration::from_millis(250);

#[cfg(debug_assertions)]
const TEST_TEMP_PARENT_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT";

/// Managed probe child with process-group termination and bounded pipe drain
/// cleanup on every exit path.
pub(super) struct ManagedProbeChild {
    child: Child,
    group: Option<ChildProcessGroup>,
    stdout_task: Option<JoinHandle<()>>,
    stderr_task: Option<JoinHandle<()>>,
    reaped: bool,
}

impl ManagedProbeChild {
    pub(super) fn new(
        child: Child,
        stdout_task: Option<JoinHandle<()>>,
        stderr_task: Option<JoinHandle<()>>,
    ) -> Self {
        let group = ChildProcessGroup::from_group_leader_child(&child);
        Self {
            child,
            group,
            stdout_task,
            stderr_task,
            reaped: false,
        }
    }

    async fn finish_drains(&mut self) {
        for mut task in [self.stdout_task.take(), self.stderr_task.take()]
            .into_iter()
            .flatten()
        {
            if tokio::time::timeout(PIPE_DRAIN_GRACE, &mut task)
                .await
                .is_err()
            {
                task.abort();
                let _ = task.await;
            }
        }
    }

    pub(super) async fn shutdown(mut self) {
        self.terminate_group();
        if !self.reaped {
            let _ = tokio::time::timeout(CHILD_REAP_GRACE, self.child.wait()).await;
            self.reaped = true;
        }
        self.finish_drains().await;
    }

    fn terminate_group(&mut self) {
        if let Some(group) = self.group {
            group.sigkill();
        }
        let _ = self.child.start_kill();
    }
}

impl Drop for ManagedProbeChild {
    fn drop(&mut self) {
        if !self.reaped {
            self.terminate_group();
        }
        if let Some(task) = self.stdout_task.take() {
            task.abort();
        }
        if let Some(task) = self.stderr_task.take() {
            task.abort();
        }
    }
}

pub(super) async fn drain_discard<R>(mut reader: R)
where
    R: AsyncRead + Unpin,
{
    let mut buf = [0u8; DRAIN_CHUNK_BYTES];
    while let Ok(read) = reader.read(&mut buf).await {
        if read == 0 {
            break;
        }
    }
}

pub(super) fn resolve_temp_parent() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) = std::env::var_os(TEST_TEMP_PARENT_ENV).filter(|v| !v.is_empty()) {
        return PathBuf::from(path);
    }
    Path::new(DEFAULT_TEMP_PARENT).to_path_buf()
}

pub(super) fn has_test_binary_override(test_env_var: &str) -> bool {
    #[cfg(debug_assertions)]
    {
        std::env::var_os(test_env_var).is_some_and(|v| !v.is_empty())
    }
    #[cfg(not(debug_assertions))]
    {
        let _ = test_env_var;
        false
    }
}

pub(super) fn resolve_probe_binary(trusted_binary: &str, test_env_var: &str) -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) = std::env::var_os(test_env_var).filter(|v| !v.is_empty()) {
        return PathBuf::from(path);
    }
    #[cfg(not(debug_assertions))]
    let _ = test_env_var;
    PathBuf::from(trusted_binary)
}

pub(super) fn resolve_test_env_var(test_env_var: &str) -> Option<String> {
    #[cfg(debug_assertions)]
    {
        std::env::var(test_env_var)
            .ok()
            .filter(|value| !value.trim().is_empty())
    }
    #[cfg(not(debug_assertions))]
    {
        let _ = test_env_var;
        None
    }
}

/// Build an isolated probe `Command` with cleared environment, allowlisted base
/// variables, trusted proxy CA entries, dedicated process group, and piped
/// stdout/stderr.
pub(super) fn base_probe_command(
    binary: &Path,
    workspace: &IsolatedWorkspace,
    proxy_ca_env: &ProxyCaEnv,
    stdin: Stdio,
) -> Command {
    let mut command = Command::new(binary);
    command
        .current_dir(workspace.cwd_dir())
        .env_clear()
        .env("PATH", SYSTEM_PATH)
        .env("HOME", workspace.home_dir())
        .env("TMPDIR", workspace.tmp_dir())
        .env("LANG", "C.UTF-8")
        .stdin(stdin)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .process_group(0)
        .kill_on_drop(true);
    for (name, value) in proxy_ca_env.entries() {
        command.env(name, value);
    }
    command
}

/// Run a non-interactive one-shot probe CLI until exit, deadline, or
/// cancellation, discarding all stdout/stderr output and terminating the child
/// process group on timeout or cancellation.
pub(super) async fn run_one_shot_probe(
    mut command: Command,
    containment: Option<&WorkloadContainment>,
    deadline: Instant,
    cancel: &CancellationToken,
) -> bool {
    if let Some(containment) = containment
        && containment.configure_command(&mut command).is_err()
    {
        return false;
    }

    let Ok(mut child) = command.spawn() else {
        return false;
    };
    let stdout_task = child
        .stdout
        .take()
        .map(|stdout| tokio::spawn(drain_discard(stdout)));
    let stderr_task = child
        .stderr
        .take()
        .map(|stderr| tokio::spawn(drain_discard(stderr)));
    let mut managed_child = ManagedProbeChild::new(child, stdout_task, stderr_task);

    let status = tokio::select! {
        biased;
        () = cancel.cancelled() => None,
        () = tokio::time::sleep_until(deadline) => None,
        result = managed_child.child.wait() => {
            managed_child.reaped = true;
            result.ok()
        }
    };

    if let Some(exit_status) = status {
        managed_child.finish_drains().await;
        exit_status.success()
    } else {
        managed_child.shutdown().await;
        false
    }
}
