//! Curated environment for CLI children.

use std::collections::{BTreeMap, HashMap};

use guest_contracts::runtime_environment::{SYSTEM_PATH, TRUSTED_ROOTFS_ENVIRONMENT};

use super::CliRuntimeConfig;

const DEFAULT_SHELL: &str = "/bin/bash";
// The sandbox CLI needs the same API origin as the guest-agent in local
// development. The managed-CLI reader floor is complete, so expose only the
// canonical spelling. Tokens and all other bootstrap controls must stay private
// to the guest-agent.
const RUNNER_VISIBLE_API_URL_ENV_KEY: &str = guest_contracts::env::CANONICAL_API_URL_ENV;
const OPTIONAL_BASE_ENV_KEYS: &[&str] = &["USER", "LOGNAME", "LC_ALL", "LC_CTYPE", "TERM"];

pub(super) fn values_for_runtime(runtime: &CliRuntimeConfig<'_>) -> Vec<(String, String)> {
    let user_env = runtime.child_user_env();
    values_with_inputs(
        runtime.home_dir.as_ref(),
        user_env.as_ref(),
        runtime.api_url.as_ref(),
    )
}

pub(super) fn values_with_inputs(
    home_dir: &str,
    user_env: &HashMap<String, String>,
    api_url: &str,
) -> Vec<(String, String)> {
    let mut values = Vec::new();
    for (key, value) in base_child_env(home_dir) {
        values.push((key.to_string(), value));
    }
    for (key, value) in user_env {
        if key == guest_contracts::env::CANONICAL_API_URL_ENV {
            continue;
        }
        values.push((key.clone(), value.clone()));
    }
    apply_runner_visible_env(api_url, |key, value| {
        values.push((key.to_string(), value));
    });
    normalize_values(values)
}

pub(super) fn normalize_values(values: Vec<(String, String)>) -> Vec<(String, String)> {
    let mut final_values = BTreeMap::new();
    for (key, value) in values {
        final_values.insert(key, value);
    }
    final_values.into_iter().collect()
}

pub(super) fn apply_values_to_tokio_command(
    cmd: &mut tokio::process::Command,
    values: &[(String, String)],
) {
    cmd.env_clear();
    for (key, value) in values {
        cmd.env(key, value);
    }
}

fn base_child_env(home_dir: &str) -> Vec<(&'static str, String)> {
    let mut base =
        Vec::with_capacity(OPTIONAL_BASE_ENV_KEYS.len() + TRUSTED_ROOTFS_ENVIRONMENT.len() + 4);
    base.push(("HOME", home_dir.to_string()));
    // The launcher ships with this Runner. Register only a command plugin,
    // without modifying a user's persisted agent-browser configuration.
    base.push((
        "AGENT_BROWSER_PLUGINS",
        serde_json::json!([{
            "name": "okou",
            "command": guest_contracts::okou_cli::OKOU_CLI_LAUNCHER_PATH,
            "args": ["browser", "__plugin"],
            "capabilities": ["command.run"],
        }])
        .to_string(),
    ));
    base.push((
        "PATH",
        std::env::var("PATH")
            .ok()
            .filter(|value| !value.is_empty())
            .unwrap_or_else(|| SYSTEM_PATH.to_string()),
    ));
    base.push((
        "SHELL",
        std::env::var("SHELL")
            .ok()
            .filter(|value| !value.is_empty())
            .unwrap_or_else(|| DEFAULT_SHELL.to_string()),
    ));

    // Inherit runtime settings, not their compiled defaults. Missing or empty
    // values stay absent, and explicit user settings are applied afterward.
    for key in OPTIONAL_BASE_ENV_KEYS
        .iter()
        .copied()
        .chain(TRUSTED_ROOTFS_ENVIRONMENT.iter().map(|&(key, _)| key))
    {
        if let Ok(value) = std::env::var(key)
            && !value.is_empty()
        {
            base.push((key, value));
        }
    }

    base
}

fn apply_runner_visible_env(api_url: &str, mut apply: impl FnMut(&'static str, String)) {
    if !api_url.is_empty() {
        apply(RUNNER_VISIBLE_API_URL_ENV_KEY, api_url.to_string());
    }
}

#[cfg(test)]
mod tests;
