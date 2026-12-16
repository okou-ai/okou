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

use std::process::Stdio;

use api_contracts::generated::constants::model_provider_env::placeholders::CLAUDE_CODE_OAUTH_TOKEN;
use chrono::{DateTime, Utc};
use guest_contracts::runtime_paths;
use serde_json::json;
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

use crate::workload_containment::WorkloadContainment;

use super::ClaudeSubscriptionUsageRequest;
use super::process::{
    base_probe_command, resolve_probe_binary, resolve_temp_parent, resolve_test_env_var,
    run_one_shot_probe,
};
use super::workspace::IsolatedWorkspace;

const TRUSTED_CLAUDE_BINARY: &str = "/usr/local/bin/claude";
const PLACEHOLDER_TOKEN_TTL_MS: i64 = 24 * 60 * 60 * 1000;

pub(super) const TEST_CLAUDE_BIN_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_BIN";
const TEST_CLAUDE_HTTPS_PROXY_ENV: &str = "OKOU_TEST_SUBSCRIPTION_USAGE_CLAUDE_HTTPS_PROXY";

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

async fn run_isolated_probe(
    workspace: &IsolatedWorkspace,
    request: &ClaudeSubscriptionUsageRequest,
    containment: Option<&WorkloadContainment>,
    deadline: Instant,
    cancel: &CancellationToken,
) -> bool {
    let binary = resolve_probe_binary(TRUSTED_CLAUDE_BINARY, TEST_CLAUDE_BIN_ENV);
    let mut command = base_probe_command(&binary, workspace, &request.proxy_ca_env, Stdio::null());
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
        .env("CLAUDE_CONFIG_DIR", workspace.claude_config_dir())
        .env("DISABLE_AUTOUPDATER", "1")
        .env("DISABLE_TELEMETRY", "1")
        .env("DISABLE_ERROR_REPORTING", "1")
        .env("DISABLE_INSTALLATION_CHECKS", "1")
        .env("CLAUDE_CODE_DISABLE_BACKGROUND_TASKS", "1")
        .env("CLAUDE_CODE_DISABLE_FEEDBACK_SURVEY", "1")
        .env("CLAUDE_CODE_DISABLE_TERMINAL_TITLE", "1");
    if let Some(proxy_url) = resolve_test_env_var(TEST_CLAUDE_HTTPS_PROXY_ENV) {
        command.env("HTTPS_PROXY", proxy_url);
    }

    run_one_shot_probe(command, containment, deadline, cancel).await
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
