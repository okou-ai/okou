//! Isolated Antigravity CLI subscription-usage probe.
//!
//! Spawns `/usr/local/bin/agy usage --json` in an isolated `HOME`/`TMPDIR`/cwd
//! with synthetic placeholder credentials, disabled auto-update, and trusted
//! proxy CA environment so the host MITM proxy observes and captures the
//! upstream Cloud Code `loadCodeAssist` and `retrieveUserQuotaSummary`
//! responses. Enforces strict wall-clock bounds, discards all child output so
//! the helper emits nothing on stdout, and guarantees process-group termination
//! and workspace removal on every exit.

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use guest_contracts::runtime_environment::SYSTEM_PATH;
use serde_json::json;
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::{Child, Command};
use tokio::task::JoinHandle;
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

use crate::cli::antigravity::config::write_launch_config;
use crate::cli::process_group::ChildProcessGroup;

use super::AntigravitySubscriptionUsageRequest;
use super::workspace::IsolatedWorkspace;

const TRUSTED_ANTIGRAVITY_BINARY: &str = "/usr/local/bin/agy";
const DEFAULT_TEMP_PARENT: &str = "/tmp";
const DRAIN_CHUNK_BYTES: usize = 4 * 1024;
const CHILD_REAP_GRACE: Duration = Duration::from_secs(2);
const PIPE_DRAIN_GRACE: Duration = Duration::from_millis(250);

#[cfg(debug_assertions)]
const TEST_ANTIGRAVITY_BIN_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_ANTIGRAVITY_BIN";
#[cfg(debug_assertions)]
const TEST_ANTIGRAVITY_HTTPS_PROXY_ENV: &str =
    "OKOU_TEST_SUBSCRIPTION_USAGE_ANTIGRAVITY_HTTPS_PROXY";
#[cfg(debug_assertions)]
const TEST_TEMP_PARENT_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT";

struct ManagedAntigravityChild {
    child: Child,
    group: Option<ChildProcessGroup>,
    stdout_task: Option<JoinHandle<()>>,
    stderr_task: Option<JoinHandle<()>>,
    reaped: bool,
}

impl ManagedAntigravityChild {
    async fn finish_drains(&mut self) {
        for task in [self.stdout_task.take(), self.stderr_task.take()]
            .into_iter()
            .flatten()
        {
            let mut task = task;
            if tokio::time::timeout(PIPE_DRAIN_GRACE, &mut task)
                .await
                .is_err()
            {
                task.abort();
                let _ = task.await;
            }
        }
    }

    async fn shutdown(mut self) {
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

impl Drop for ManagedAntigravityChild {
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

pub(super) async fn trigger(
    request: &AntigravitySubscriptionUsageRequest,
    cancel: CancellationToken,
) -> bool {
    if cancel.is_cancelled() {
        return false;
    }

    let temp_parent = resolve_temp_parent();
    let Ok(workspace) = IsolatedWorkspace::create(&temp_parent) else {
        return false;
    };

    if prepare_antigravity_files(&workspace).is_err() || cancel.is_cancelled() {
        let _ = workspace.remove();
        return false;
    }

    let deadline = Instant::now() + request.timeout;
    let outcome = run_isolated_probe(&workspace, request, deadline, &cancel).await;
    let _ = workspace.remove();
    outcome
}

fn prepare_antigravity_files(workspace: &IsolatedWorkspace) -> Result<(), ()> {
    let home_dir = workspace.home_dir().to_str().ok_or(())?;
    write_launch_config(home_dir, &json!({ "autoUpdate": false })).map_err(|_| ())
}

fn resolve_antigravity_binary() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) = std::env::var_os(TEST_ANTIGRAVITY_BIN_ENV).filter(|v| !v.is_empty()) {
        return PathBuf::from(path);
    }
    PathBuf::from(TRUSTED_ANTIGRAVITY_BINARY)
}

fn resolve_test_https_proxy() -> Option<String> {
    #[cfg(debug_assertions)]
    {
        std::env::var(TEST_ANTIGRAVITY_HTTPS_PROXY_ENV)
            .ok()
            .filter(|value| !value.trim().is_empty())
    }
    #[cfg(not(debug_assertions))]
    {
        None
    }
}

fn resolve_temp_parent() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) = std::env::var_os(TEST_TEMP_PARENT_ENV).filter(|v| !v.is_empty()) {
        return PathBuf::from(path);
    }
    Path::new(DEFAULT_TEMP_PARENT).to_path_buf()
}

async fn run_isolated_probe(
    workspace: &IsolatedWorkspace,
    request: &AntigravitySubscriptionUsageRequest,
    deadline: Instant,
    cancel: &CancellationToken,
) -> bool {
    let binary = resolve_antigravity_binary();
    let mut command = Command::new(&binary);
    command
        .args(["usage", "--json"])
        .current_dir(workspace.cwd_dir())
        .env_clear()
        .env("PATH", SYSTEM_PATH)
        .env("HOME", workspace.home_dir())
        .env("TMPDIR", workspace.tmp_dir())
        .env("LANG", "C.UTF-8")
        .env("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
        // Keep loadCodeAssist on Cloud Code rather than AI Code endpoints that
        // the ephemeral egress allowlist does not admit.
        .env("USE_AICODE", "false")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .process_group(0)
        .kill_on_drop(true);
    for (name, value) in request.proxy_ca_env.entries() {
        command.env(name, value);
    }
    if let Some(proxy_url) = resolve_test_https_proxy() {
        command.env("HTTPS_PROXY", proxy_url);
    }

    let Ok(mut child) = command.spawn() else {
        return false;
    };
    let group = ChildProcessGroup::from_group_leader_child(&child);
    let stdout_task = child
        .stdout
        .take()
        .map(|stdout| tokio::spawn(drain_discard(stdout)));
    let stderr_task = child
        .stderr
        .take()
        .map(|stderr| tokio::spawn(drain_discard(stderr)));
    let mut managed_child = ManagedAntigravityChild {
        child,
        group,
        stdout_task,
        stderr_task,
        reaped: false,
    };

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

async fn drain_discard<R>(mut reader: R)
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
