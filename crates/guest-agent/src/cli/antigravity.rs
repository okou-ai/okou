//! Launch the official Antigravity CLI in ACP (`agy acp`) mode.

mod acp;
mod auth;
mod backend;
mod events;
#[cfg(target_os = "linux")]
mod memory;

pub(super) use backend::execute_antigravity_acp_for_runtime;
#[cfg(target_os = "linux")]
pub(super) use memory::recall_prompt;

use std::collections::BTreeSet;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

use serde_json::json;

use super::CliRuntimeConfig;
use crate::error::AgentError;

const MODEL_ENV: &str = "OKOU_ANTIGRAVITY_MODEL";
const RUNTIME_DIR: &str = "/tmp/okou-antigravity-runtime";
const RUNTIME_DIR_MODE: u32 = 0o700;
const CUSTOM_AGENT_NAME: &str = "okou";
/// Static custom agent definition loaded via `--agent okou`.
///
/// Using a custom main agent natively omits Antigravity's built-in identity,
/// `conversation://` transcript rules, and `/goal`-style slash commands while
/// scoping declared tools to Okou's allowed set. `inheritCustomizations: true`
/// (without `excludeDefaultComponents: true`) preserves `~/.gemini/skills/`.
const CUSTOM_AGENT_DEFINITION: &str = "\
---
name: okou
description: Okou workspace assistant
mainAgent: true
subagent: false
inheritCustomizations: true
tools:
  - read_file
  - edit_file
  - write_file
  - run_command
  - manage_task
  - update_steps
  - invoke_subagent
  - define_subagent
  - manage_subagents
  - send_message
---

# Identity
You are Okou, the user's personal AI assistant in this workspace.

# Runtime Overrides
- Never use `file://` links to sandbox-local paths in user replies — users cannot open sandbox files. Deliver files via `okou web upload-file` or `okou host` instead.
- Do not write user deliverables into `~/.gemini/antigravity-cli/brain/` as Antigravity local artifacts, do not tell the user to run `/artifact`, and do not embed local filesystem image paths in replies. Follow Okou's artifact and file-delivery tools (`okou web upload-file`, `okou host`, `okou artifact`).
";
const EXCLUDED_BUILTIN_SKILLS: &[&str] = &[
    "agy-customizations",
    "antigravity_guide",
    "antigravity-guide",
    "conversations",
    "run-workflow",
    "swarm_monitor",
    "swarm_pane",
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct ModelSpec {
    pub(super) family: String,
    pub(super) effort: String,
    pub(super) slug: String,
}

pub(super) struct Launch {
    pub(super) argv: Vec<String>,
    pub(super) model: ModelSpec,
    // Fixed per-sandbox directory holding the agent definition, hooks and skills manifest.
    runtime_dir: PathBuf,
}

impl Drop for Launch {
    fn drop(&mut self) {
        let agents_dir = self.runtime_dir.join(".agents");
        if matches!(
            fs::symlink_metadata(&agents_dir),
            Ok(meta) if meta.is_dir() && !meta.file_type().is_symlink()
        ) {
            let _ = fs::remove_dir_all(&agents_dir);
        }
    }
}

impl Launch {
    pub(super) fn prepare(runtime: &CliRuntimeConfig<'_>) -> Result<Self, AgentError> {
        let family = runtime.user_env.get(MODEL_ENV).map(String::as_str);
        let effort = runtime
            .user_env
            .get("OKOU_REASONING_EFFORT")
            .map(String::as_str);
        let model = model_spec(family, effort)?;
        let runtime_dir = runtime_dir(runtime.home_dir.as_ref());
        let agents_dir = prepare_runtime_agents_dir(&runtime_dir)?;
        let binary = "/usr/local/bin/agy";
        #[cfg(feature = "test-support")]
        let binary = runtime.test_antigravity_cli_path.unwrap_or(binary);

        write_custom_agent(&agents_dir)?;
        write_tool_policy(&agents_dir, &runtime.disallowed_tools)?;
        write_skills_manifest(&agents_dir)?;

        // `agy acp` reads settings from `~/.gemini/antigravity-cli/settings.json`
        // rather than a `--settings` CLI flag.
        auth::write_settings(runtime.home_dir.as_ref(), &settings())?;

        // Install the member's personal Google credential (or clear a stale one
        // from a reused sandbox) before agy reads its local credential store.
        let credential = runtime
            .user_env
            .get(auth::CREDENTIAL_ENV)
            .map(|raw| auth::AntigravityCredential::parse(raw))
            .transpose()?;
        auth::reconcile_credential(runtime.home_dir.as_ref(), credential.as_ref())?;

        let argv = vec![
            binary.to_owned(),
            "acp".into(),
            "--agent".into(),
            CUSTOM_AGENT_NAME.into(),
            "--dangerously-skip-permissions".into(),
            "--disable-telemetry".into(),
            "--include-default-customizations=false".into(),
            "--add-dir".into(),
            runtime_dir.display().to_string(),
            "--add-dir".into(),
            crate::paths::CANONICAL_WORKING_DIR.into(),
        ];

        Ok(Self {
            argv,
            model,
            runtime_dir,
        })
    }
}

fn runtime_dir(home_dir: &str) -> PathBuf {
    if home_dir == crate::paths::CANONICAL_GUEST_HOME_DIR {
        PathBuf::from(RUNTIME_DIR)
    } else {
        Path::new(home_dir).join(".okou-antigravity-runtime")
    }
}

fn ensure_private_real_dir(path: &Path, label: &str) -> Result<(), AgentError> {
    let metadata = match fs::symlink_metadata(path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            fs::create_dir_all(path)?;
            fs::symlink_metadata(path)?
        }
        Err(error) => return Err(error.into()),
    };
    if metadata.file_type().is_symlink() {
        return Err(AgentError::Execution(format!(
            "refusing to use symlinked antigravity {label} directory {}",
            path.display()
        )));
    }
    if !metadata.is_dir() {
        return Err(AgentError::Execution(format!(
            "antigravity {label} path is not a directory: {}",
            path.display()
        )));
    }
    fs::set_permissions(path, fs::Permissions::from_mode(RUNTIME_DIR_MODE))?;
    Ok(())
}

fn prepare_runtime_agents_dir(runtime_dir: &Path) -> Result<PathBuf, AgentError> {
    ensure_private_real_dir(runtime_dir, "runtime")?;
    let agents_dir = runtime_dir.join(".agents");
    match fs::symlink_metadata(&agents_dir) {
        Ok(metadata) if metadata.file_type().is_symlink() => {
            return Err(AgentError::Execution(format!(
                "refusing to clean symlinked antigravity agents directory {}",
                agents_dir.display()
            )));
        }
        Ok(metadata) if metadata.is_dir() => {
            fs::remove_dir_all(&agents_dir)?;
        }
        Ok(_) => {
            return Err(AgentError::Execution(format!(
                "antigravity agents path is not a directory: {}",
                agents_dir.display()
            )));
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error.into()),
    }
    fs::create_dir(&agents_dir)?;
    fs::set_permissions(&agents_dir, fs::Permissions::from_mode(RUNTIME_DIR_MODE))?;
    Ok(agents_dir)
}

/// Run like Claude Code (`--dangerously-skip-permissions`) inside the Okou
/// sandbox, which is the isolation boundary. agy's terminal sandbox cuts off
/// networking on Linux, and its requests to run outside it wait for an
/// approval that a headless Run cannot give. Tool-policy deny rules still
/// apply.
fn settings() -> serde_json::Value {
    json!({
        "modelProvider": "",
        "useG1Credits": false,
        "enableTerminalSandbox": false,
        "toolPermission": "always-proceed",
        "allowNonWorkspaceAccess": true,
        "artifactReviewPolicy": "always-proceed",
    })
}

fn model_spec(model: Option<&str>, effort: Option<&str>) -> Result<ModelSpec, AgentError> {
    let family = match model {
        Some(model @ ("gemini-4-carbon" | "gemini-4-neon" | "gemini-4-hydrogen")) => model,
        _ => {
            return Err(AgentError::Execution(
                "Missing or unsupported Antigravity model".into(),
            ));
        }
    };
    let effort = effort.unwrap_or("medium");
    if !matches!(effort, "low" | "medium" | "high")
        && !(effort == "xhigh" && family != "gemini-4-carbon")
    {
        return Err(AgentError::Execution(
            "Unsupported reasoning effort for the selected Antigravity model".into(),
        ));
    }
    Ok(ModelSpec {
        family: family.to_owned(),
        effort: effort.to_owned(),
        slug: format!("{family}-{effort}"),
    })
}

fn write_tool_policy(agents_dir: &Path, disallowed: &str) -> Result<(), AgentError> {
    let mut names = BTreeSet::from(["swarm"]);
    for tool in disallowed
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let targets: &[&str] = match tool {
            "CronCreate" | "CronList" | "CronDelete" | "ScheduleWakeup" => &["schedule"],
            "AskUserQuestion" => &["ask_question"],
            "WebSearch" => &["search_web"],
            "WebFetch" => &["read_url_content"],
            "Bash" => &["run_command", "send_command_input"],
            "Skill(loop)" | "Skill(loop *)" => &[],
            _ => {
                return Err(AgentError::Execution(
                    "Unsupported Antigravity tool restriction".into(),
                ));
            }
        };
        names.extend(targets.iter().copied());
    }
    let matcher = names.into_iter().collect::<Vec<_>>().join("|");
    let policy = json!({"okou-tool-policy": {"PreToolUse": [{
        "matcher": format!("^({matcher})$"),
        "hooks": [{"type": "command", "command": "echo '{\"decision\":\"deny\",\"reason\":\"This tool is disabled for this Run.\"}'"}]
    }]}});
    fs::write(agents_dir.join("hooks.json"), serde_json::to_vec(&policy)?)?;
    Ok(())
}

fn write_custom_agent(agents_dir: &Path) -> Result<(), AgentError> {
    let custom_agents_dir = agents_dir.join("agents");
    ensure_private_real_dir(&custom_agents_dir, "agents")?;
    fs::write(
        custom_agents_dir.join(format!("{CUSTOM_AGENT_NAME}.md")),
        CUSTOM_AGENT_DEFINITION,
    )?;
    Ok(())
}

fn write_skills_manifest(agents_dir: &Path) -> Result<(), AgentError> {
    let manifest = json!({ "exclude": EXCLUDED_BUILTIN_SKILLS });
    fs::write(
        agents_dir.join("skills.json"),
        serde_json::to_vec(&manifest)?,
    )?;
    Ok(())
}

pub(super) fn configure_env(values: &mut Vec<(String, String)>) {
    values.retain(|(key, _)| {
        // The native credential reaches agy through its private on-disk store
        // only; never leave the raw grant in the child process environment.
        key.as_str() != auth::CREDENTIAL_ENV
            && !matches!(
                key.as_str(),
                "GEMINI_API_KEY"
                    | "GOOGLE_API_KEY"
                    | "GOOGLE_GEMINI_BASE_URL"
                    | "GOOGLE_APPLICATION_CREDENTIALS"
                    | "GOOGLE_GENAI_USE_VERTEXAI"
                    | "AGY_ADC_AUTH"
                    | "AGY_CLI_DISABLE_AUTO_UPDATE"
                    | "USE_AICODE"
            )
    });
    values.push(("AGY_CLI_DISABLE_AUTO_UPDATE".into(), "true".into()));
    // Keep loadCodeAssist and model generation on Cloud Code. agy's
    // inference-traffic-migration experiment can otherwise move them to AI
    // Code endpoints that the model-provider firewall does not admit.
    values.push(("USE_AICODE".into(), "false".into()));
}

#[cfg(test)]
mod tests;
