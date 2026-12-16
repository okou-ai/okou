//! Isolated Claude Code CLI subscription-usage probe.
//!
//! Spawns `/usr/local/bin/claude -p /usage --output-format stream-json --verbose
//! --no-session-persistence` in an isolated `HOME`/`CLAUDE_CONFIG_DIR`/`TMPDIR`/cwd
//! with a synthetic placeholder `.credentials.json` (omitting `subscriptionType`
//! and `refreshToken`) and trusted proxy CA environment so the host MITM proxy
//! observes and captures `GET https://api.anthropic.com/api/oauth/usage`.
//!
//! Enforces strict wall-clock bounds, discards all child output so the helper
//! emits nothing on stdout, and guarantees process-group termination and
//! workspace removal on every exit.

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use api_contracts::generated::constants::model_provider_env::placeholders::CLAUDE_CODE_OAUTH_TOKEN;
use chrono::{DateTime, Utc};
use guest_contracts::runtime_environment::SYSTEM_PATH;
use guest_contracts::runtime_paths;
use serde_json::json;
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::{Child, Command};
use tokio::task::JoinHandle;
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

use crate::cli::process_group::ChildProcessGroup;
use crate::workload_containment::WorkloadContainment;

use super::ClaudeSubscriptionUsageRequest;
use super::workspace::IsolatedWorkspace;

const TRUSTED_CLAUDE_BINARY: &str = "/usr/local/bin/claude";
const DEFAULT_TEMP_PARENT: &str = "/tmp";
const PLACEHOLDER_TOKEN_TTL_MS: i64 = 24 * 60 * 60 * 1000;
const DRAIN_CHUNK_BYTES: usize = 4 * 1024;
const CHILD_REAP_GRACE: Duration = Duration::from_secs(2);
const PIPE_DRAIN_GRACE: Duration = Duration::from_millis(250);

#[cfg(debug_assertions)]
const TEST_CLAUDE_BIN_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_BIN";
#[cfg(debug_assertions)]
const TEST_CLAUDE_HTTPS_PROXY_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_HTTPS_PROXY";
#[cfg(debug_assertions)]
const TEST_TEMP_PARENT_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_TEMP_PARENT";

struct ManagedClaudeChild {
    child: Child,
    group: Option<ChildProcessGroup>,
    stdout_task: Option<JoinHandle<()>>,
    stderr_task: Option<JoinHandle<()>>,
    reaped: bool,
}

impl ManagedClaudeChild {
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

impl Drop for ManagedClaudeChild {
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
    request: &ClaudeSubscriptionUsageRequest,
    containment: Option<&WorkloadContainment>,
    cancel: CancellationToken,
) -> bool {
    if cancel.is_cancelled() {
        return false;
    }

    let now = Utc::now();
    let temp_parent = resolve_temp_parent();
    let Ok(workspace) = IsolatedWorkspace::create(&temp_parent) else {
        return false;
    };

    if prepare_claude_files(&workspace, now).is_err() || cancel.is_cancelled() {
        let _ = workspace.remove();
        return false;
    }

    let deadline = Instant::now() + request.timeout;
    let outcome = run_isolated_probe(&workspace, request, containment, deadline, &cancel).await;
    let _ = workspace.remove();
    outcome
}

fn build_credentials_json(now: DateTime<Utc>) -> Result<Vec<u8>, ()> {
    let expires_at_ms = now
        .timestamp_millis()
        .saturating_add(PLACEHOLDER_TOKEN_TTL_MS);
    serde_json::to_vec(&json!({
        "claudeAiOauth": {
            "accessToken": CLAUDE_CODE_OAUTH_TOKEN,
            "expiresAt": expires_at_ms,
            "scopes": ["user:inference", "user:profile"],
        }
    }))
    .map_err(|_| ())
}

fn prepare_claude_files(workspace: &IsolatedWorkspace, now: DateTime<Utc>) -> Result<(), ()> {
    let credentials = build_credentials_json(now)?;
    let credentials_path = workspace.claude_config_dir().join(".credentials.json");
    runtime_paths::write_private_new(&credentials_path, credentials).map_err(|_| ())?;
    Ok(())
}

#[cfg(debug_assertions)]
pub(super) fn has_test_claude_binary_override() -> bool {
    std::env::var_os(TEST_CLAUDE_BIN_ENV).is_some_and(|v| !v.is_empty())
}

fn resolve_claude_binary() -> PathBuf {
    #[cfg(debug_assertions)]
    if let Some(path) = std::env::var_os(TEST_CLAUDE_BIN_ENV).filter(|v| !v.is_empty()) {
        return PathBuf::from(path);
    }
    PathBuf::from(TRUSTED_CLAUDE_BINARY)
}

fn resolve_test_https_proxy() -> Option<String> {
    #[cfg(debug_assertions)]
    {
        std::env::var(TEST_CLAUDE_HTTPS_PROXY_ENV)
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
    request: &ClaudeSubscriptionUsageRequest,
    containment: Option<&WorkloadContainment>,
    deadline: Instant,
    cancel: &CancellationToken,
) -> bool {
    let binary = resolve_claude_binary();
    let mut command = Command::new(&binary);
    // Explicitly omit CLAUDE_CODE_OAUTH_TOKEN (env overrides .credentials.json
    // and suppresses GET /api/oauth/usage) and CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC
    // (which disables /usage network reads).
    command
        .args([
            "-p",
            "/usage",
            "--output-format",
            "stream-json",
            "--verbose",
            "--no-session-persistence",
        ])
        .current_dir(workspace.cwd_dir())
        .env_clear()
        .env("PATH", SYSTEM_PATH)
        .env("HOME", workspace.home_dir())
        .env("CLAUDE_CONFIG_DIR", workspace.claude_config_dir())
        .env("TMPDIR", workspace.tmp_dir())
        .env("LANG", "C.UTF-8")
        .env("DISABLE_AUTOUPDATER", "1")
        .env("DISABLE_TELEMETRY", "1")
        .env("DISABLE_ERROR_REPORTING", "1")
        .env("DISABLE_INSTALLATION_CHECKS", "1")
        .env("CLAUDE_CODE_DISABLE_BACKGROUND_TASKS", "1")
        .env("CLAUDE_CODE_DISABLE_FEEDBACK_SURVEY", "1")
        .env("CLAUDE_CODE_DISABLE_TERMINAL_TITLE", "1")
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
    if let Some(containment) = containment
        && containment.configure_command(&mut command).is_err()
    {
        return false;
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
    let mut managed_child = ManagedClaudeChild {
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

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    #[test]
    fn credentials_json_uses_placeholder_and_omits_plan_and_refresh_token() {
        let now = DateTime::from_timestamp_millis(1_800_000_000_000).unwrap();
        let bytes = build_credentials_json(now).unwrap();
        let value: Value = serde_json::from_slice(&bytes).unwrap();
        let oauth = value["claudeAiOauth"].as_object().unwrap();

        assert_eq!(oauth["accessToken"], CLAUDE_CODE_OAUTH_TOKEN);
        assert_eq!(
            oauth["expiresAt"],
            1_800_000_000_000_i64 + PLACEHOLDER_TOKEN_TTL_MS
        );
        assert_eq!(oauth["scopes"], json!(["user:inference", "user:profile"]));
        assert!(!oauth.contains_key("subscriptionType"));
        assert!(!oauth.contains_key("refreshToken"));
    }
}
