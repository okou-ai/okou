//! Isolated Antigravity CLI subscription-usage probe.
//!
//! Spawns `/usr/local/bin/agy usage --json` in an isolated `HOME`/`TMPDIR`/cwd
//! with synthetic placeholder credentials, disabled auto-update, and trusted
//! proxy CA environment so the host MITM proxy observes and captures the
//! upstream Cloud Code `loadCodeAssist` and `retrieveUserQuotaSummary`
//! responses. Enforces strict wall-clock bounds, discards all child output so
//! the helper emits nothing on stdout, and guarantees process-group termination
//! and workspace removal on every exit.

use std::process::Stdio;

use serde_json::json;
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

use crate::cli::antigravity::config::write_launch_config;

use super::AntigravitySubscriptionUsageRequest;
use super::process::{
    base_probe_command, resolve_probe_binary, resolve_temp_parent, resolve_test_env_var,
    run_one_shot_probe,
};
use super::workspace::IsolatedWorkspace;

const TRUSTED_ANTIGRAVITY_BINARY: &str = "/usr/local/bin/agy";
const TEST_ANTIGRAVITY_BIN_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_ANTIGRAVITY_BIN";
const TEST_ANTIGRAVITY_HTTPS_PROXY_ENV: &str =
    "OKOU_TEST_SUBSCRIPTION_USAGE_ANTIGRAVITY_HTTPS_PROXY";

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

async fn run_isolated_probe(
    workspace: &IsolatedWorkspace,
    request: &AntigravitySubscriptionUsageRequest,
    deadline: Instant,
    cancel: &CancellationToken,
) -> bool {
    let binary = resolve_probe_binary(TRUSTED_ANTIGRAVITY_BINARY, TEST_ANTIGRAVITY_BIN_ENV);
    let mut command = base_probe_command(&binary, workspace, &request.proxy_ca_env, Stdio::null());
    command
        .args(["usage", "--json"])
        .env("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
        // Keep loadCodeAssist on Cloud Code rather than AI Code endpoints that
        // the ephemeral egress allowlist does not admit.
        .env("USE_AICODE", "false");
    if let Some(proxy_url) = resolve_test_env_var(TEST_ANTIGRAVITY_HTTPS_PROXY_ENV) {
        command.env("HTTPS_PROXY", proxy_url);
    }

    run_one_shot_probe(command, None, deadline, cancel).await
}
