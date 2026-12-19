//! Launch the official Antigravity CLI in ACP (`agy acp`) mode.

mod acp;
mod backend;
mod config;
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
const BACKGROUND_TASK_IDLE_NUDGE_SECONDS_ENV: &str = "AGY_CLI_BACKGROUND_TASK_IDLE_NUDGE_SECONDS";
/// Bound how long `agy` may sit `IDLE` waiting on non-daemon background tasks
/// before its built-in `idleNudger` wakes the turn. `180s` avoids nudging
/// normal <3m commands while recovering stalled tasks within minutes and
/// ensuring at least one wakeup lands inside the 5-minute (`115m -> 120m`)
/// execution-budget window.
const BACKGROUND_TASK_IDLE_NUDGE_SECONDS: &str = "180";
const RUNTIME_DIR: &str = "/tmp/okou-antigravity-runtime";
const RUNTIME_DIR_MODE: u32 = 0o700;
const CUSTOM_AGENT_NAME: &str = "okou";
/// Base tools declared by the custom `--agent okou` definition.
///
/// Using a custom main agent natively omits Antigravity's built-in identity,
/// `conversation://` transcript rules, and `/goal`-style slash commands while
/// scoping declared tools to Okou's allowed set. `inheritCustomizations: true`
/// (without `excludeDefaultComponents: true`) preserves inherited skills.
/// `search_web` and `generate_image` are appended only when native web search
/// or native image generation are enabled for the Run.
const CUSTOM_AGENT_BASE_TOOLS: &[&str] = &[
    "read_file",
    "edit_file",
    "write_file",
    "run_command",
    "manage_task",
    "update_steps",
    "invoke_subagent",
    "define_subagent",
    "manage_subagents",
    "send_message",
];
/// Antigravity built-in capabilities always denied via `.agents/hooks.json`
/// `PreToolUse` across both the main agent and runtime-defined subagents.
const DEFAULT_DISALLOWED_TOOL_PATTERNS: &[&str] = &[
    "browser_.*",
    "capture_browser_console_logs",
    "capture_browser_screenshot",
    "click_browser_pixel",
    "execute_browser_javascript",
    "list_browser_pages",
    "open_browser_url",
    "read_browser_page",
    "run_workflow",
    "swarm",
];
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

        let enable_web_search = !runtime.disable_builtin_web_search
            && !is_tool_disallowed(&runtime.disallowed_tools, "WebSearch");
        let enable_image_generation = runtime.framework_image_generation_enabled();
        write_custom_agent(&agents_dir, enable_web_search, enable_image_generation)?;
        write_tool_policy(
            &agents_dir,
            &runtime.disallowed_tools,
            enable_image_generation,
            runtime.passive_voice.is_some(),
        )?;
        write_skills_manifest(&agents_dir, Path::new(runtime.home_dir.as_ref()))?;

        config::write_launch_config(runtime.home_dir.as_ref(), &settings())?;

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

fn is_tool_disallowed(disallowed: &str, target: &str) -> bool {
    disallowed
        .split(',')
        .map(str::trim)
        .any(|tool| tool == target)
}

fn write_tool_policy(
    agents_dir: &Path,
    disallowed: &str,
    enable_image_generation: bool,
    passive_voice: bool,
) -> Result<(), AgentError> {
    let mut names: BTreeSet<&str> = DEFAULT_DISALLOWED_TOOL_PATTERNS.iter().copied().collect();
    if !enable_image_generation {
        names.insert("generate_image");
    }
    for tool in disallowed
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let targets: &[&str] = match tool {
            "CronCreate" | "CronList" | "CronDelete" | "ScheduleWakeup" => &["schedule"],
            "AskUserQuestion" => &["ask_question"],
            "WebSearch" => &["search_web"],
            "WebFetch" => &["read_url_content", "view_content_chunk"],
            "Bash" => &["run_command", "send_command_input", "manage_task"],
            "Read" => &["read_file"],
            "Write" => &["write_file"],
            "Edit" | "MultiEdit" => &["edit_file"],
            // Claude-only restrictions (for example `Skill(loop)`, `NotebookEdit`,
            // `TodoWrite`, `EnterPlanMode`, `ExitPlanMode`) have no Antigravity
            // equivalent and are ignored safely instead of aborting Run startup.
            _ => &[],
        };
        names.extend(targets.iter().copied());
    }
    let matcher = names.into_iter().collect::<Vec<_>>().join("|");
    let mut policy = serde_json::Map::new();
    policy.insert("okou-tool-policy".into(), json!({"PreToolUse": [{
        "matcher": format!("^({matcher})$"),
        "hooks": [{"type": "command", "command": "echo '{\"decision\":\"deny\",\"reason\":\"This tool is disabled for this Run.\"}'"}]
    }]}));
    if passive_voice {
        policy.insert(
            "okou-inner-voice".into(),
            json!({"PreInvocation": [{
                "type": "command",
                "command": format!("{} inner-voice", guest_contracts::guest_binary::TOOL_EXEC_PATH),
                "timeout": 1,
            }]}),
        );
    }
    fs::write(agents_dir.join("hooks.json"), serde_json::to_vec(&policy)?)?;
    Ok(())
}

fn custom_agent_definition(enable_web_search: bool, enable_image_generation: bool) -> String {
    let mut definition = String::from(
        "---\n\
name: okou\n\
description: Okou workspace assistant\n\
mainAgent: true\n\
subagent: false\n\
inheritCustomizations: true\n\
tools:\n",
    );
    for tool in CUSTOM_AGENT_BASE_TOOLS {
        definition.push_str("  - ");
        definition.push_str(tool);
        definition.push('\n');
    }
    if enable_web_search {
        definition.push_str("  - search_web\n");
    }
    if enable_image_generation {
        definition.push_str("  - generate_image\n");
    }
    definition.push_str(
        "---\n\n\
# Identity\n\
You are Okou, the user's personal AI assistant in this workspace.\n",
    );
    definition
}

fn write_custom_agent(
    agents_dir: &Path,
    enable_web_search: bool,
    enable_image_generation: bool,
) -> Result<(), AgentError> {
    let custom_agents_dir = agents_dir.join("agents");
    ensure_private_real_dir(&custom_agents_dir, "agents")?;
    fs::write(
        custom_agents_dir.join(format!("{CUSTOM_AGENT_NAME}.md")),
        custom_agent_definition(enable_web_search, enable_image_generation),
    )?;
    Ok(())
}

fn write_skills_manifest(agents_dir: &Path, home: &Path) -> Result<(), AgentError> {
    let manifest = json!({
        "entries": [{"path": home.join(guest_contracts::storage_manifest::SHARED_SKILLS_DIR)}],
        "exclude": EXCLUDED_BUILTIN_SKILLS,
    });
    fs::write(
        agents_dir.join("skills.json"),
        serde_json::to_vec(&manifest)?,
    )?;
    Ok(())
}

pub(super) fn configure_env(values: &mut Vec<(String, String)>) {
    values.retain(|(key, _)| {
        // Strip gateway, custom-endpoint, and alternate-auth overrides so
        // model generation stays on the firewall-managed Cloud Code path.
        !key.starts_with("AGY_LLM_GATEWAY_")
            && !key.starts_with("BAICODE_")
            && !matches!(
                key.as_str(),
                "GEMINI_API_KEY"
                    | "GOOGLE_API_KEY"
                    | "GOOGLE_GEMINI_BASE_URL"
                    | "GOOGLE_APPLICATION_CREDENTIALS"
                    | "GOOGLE_GENAI_USE_VERTEXAI"
                    | "CLOUD_CODE_URL"
                    | "AICODE_ENDPOINT_URL"
                    | "AGY_ADC_AUTH"
                    | "AGY_ACP_ENABLE_GATEWAY_AUTH"
                    | "AGY_CDE_ENTERPRISE_AUTH"
                    | "AGY_CDE_SEAMLESS_AUTH"
                    | "AGY_CLI_DISABLE_AUTO_UPDATE"
                    | BACKGROUND_TASK_IDLE_NUDGE_SECONDS_ENV
                    | "USE_AICODE"
            )
    });
    values.push(("AGY_CLI_DISABLE_AUTO_UPDATE".into(), "true".into()));
    // Enable agy's built-in idleNudger so IDLE turns blocked on stalled >10s
    // background tasks wake periodically without affecting normal runs.
    values.push((
        BACKGROUND_TASK_IDLE_NUDGE_SECONDS_ENV.into(),
        BACKGROUND_TASK_IDLE_NUDGE_SECONDS.into(),
    ));
    // Keep loadCodeAssist and model generation on Cloud Code. agy's
    // inference-traffic-migration experiment can otherwise move them to AI
    // Code endpoints that the model-provider firewall does not admit.
    values.push(("USE_AICODE".into(), "false".into()));
}

#[cfg(test)]
mod tests;
