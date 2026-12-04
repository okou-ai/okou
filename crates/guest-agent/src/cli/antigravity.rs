//! Launch the official Antigravity CLI in ACP (`agy acp`) mode.

mod acp;
mod auth;
mod backend;
mod events;

pub(super) use backend::execute_antigravity_acp_for_runtime;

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
/// Antigravity truncates single rule files above 24,000 bytes; keep a 4 KB margin.
const MAX_RULE_FILE_BYTES: usize = 20_000;
const RULE_FRONTMATTER_RESERVE_BYTES: usize = 256;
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
    // Fixed per-sandbox directory holding `.agents/{hooks.json,skills.json,rules/}`.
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
        write_system_prompt_rules(&agents_dir, runtime.append_system_prompt.as_ref())?;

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

    pub(super) fn sync_system_prompt_rules(&self, prompt: &str) -> Result<(), AgentError> {
        write_system_prompt_rules(&self.runtime_dir.join(".agents"), prompt)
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

fn write_system_prompt_rules(agents_dir: &Path, prompt: &str) -> Result<(), AgentError> {
    let rules_dir = agents_dir.join("rules");
    ensure_private_real_dir(&rules_dir, "rules")?;
    for entry in fs::read_dir(&rules_dir)? {
        let entry = entry?;
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        if name.starts_with("okou-") && name.ends_with(".md") {
            let path = entry.path();
            if fs::symlink_metadata(&path)?.file_type().is_file() {
                fs::remove_file(path)?;
            }
        }
    }

    if prompt.trim().is_empty() {
        return Ok(());
    }

    // Escape `@[` so literal text cannot trigger Antigravity's `@[label](path)` rule include.
    let sanitized = prompt.replace("@[", "@\\[");
    let max_body_bytes = MAX_RULE_FILE_BYTES - RULE_FRONTMATTER_RESERVE_BYTES;
    let chunks = split_system_prompt_chunks(&sanitized, max_body_bytes);
    let total = chunks.len();
    let width = total.to_string().len().max(2);
    for (idx, chunk) in chunks.iter().enumerate() {
        let part = idx + 1;
        let frontmatter = format!(
            "---\ntrigger: always_on\ndescription: \"Okou runtime instructions (part {part}/{total})\"\n---\n\n"
        );
        let content = format!("{frontmatter}{chunk}");
        debug_assert!(content.len() <= MAX_RULE_FILE_BYTES);
        let filename = format!("okou-{part:0width$}.md");
        fs::write(rules_dir.join(filename), content)?;
    }
    Ok(())
}

/// Split `prompt` into chunks of at most `max_bytes` UTF-8 bytes each:
/// 1. Prefer top-level Markdown heading boundaries (`\n# `).
/// 2. Fall back to line boundaries (`\n`) when a single heading section exceeds `max_bytes`.
/// 3. Fall back to UTF-8 character boundaries when a single line exceeds `max_bytes`.
pub(super) fn split_system_prompt_chunks(prompt: &str, max_bytes: usize) -> Vec<String> {
    assert!(max_bytes > 0, "max_bytes must be positive");
    if prompt.is_empty() {
        return Vec::new();
    }
    if prompt.len() <= max_bytes {
        return vec![prompt.to_owned()];
    }

    let mut chunks = Vec::new();
    let mut current = String::new();

    for section in split_top_level_sections(prompt) {
        if section.len() <= max_bytes {
            append_piece(&mut chunks, &mut current, section, "\n", max_bytes);
            continue;
        }
        for line in section.split('\n') {
            if line.len() <= max_bytes {
                append_piece(&mut chunks, &mut current, line, "\n", max_bytes);
                continue;
            }
            if !current.is_empty() {
                chunks.push(std::mem::take(&mut current));
            }
            let mut rest = line;
            while rest.len() > max_bytes {
                let split_at = floor_char_boundary(rest, max_bytes);
                let Some((head, tail)) = rest.split_at_checked(split_at) else {
                    break;
                };
                chunks.push(head.to_owned());
                rest = tail;
            }
            if !rest.is_empty() {
                current.push_str(rest);
            }
        }
    }

    if !current.is_empty() {
        chunks.push(current);
    }
    chunks
}

fn split_top_level_sections(prompt: &str) -> Vec<&str> {
    let mut sections = Vec::new();
    let mut start = 0;
    for (idx, _) in prompt.match_indices("\n# ") {
        if let Some(section) = prompt.get(start..idx) {
            sections.push(section);
        }
        start = idx + 1;
    }
    if let Some(tail) = prompt.get(start..) {
        sections.push(tail);
    }
    sections
}

fn append_piece(
    chunks: &mut Vec<String>,
    current: &mut String,
    piece: &str,
    separator: &str,
    max_bytes: usize,
) {
    if current.is_empty() {
        current.push_str(piece);
    } else if current.len() + separator.len() + piece.len() <= max_bytes {
        current.push_str(separator);
        current.push_str(piece);
    } else {
        chunks.push(std::mem::take(current));
        current.push_str(piece);
    }
}

fn floor_char_boundary(text: &str, max_bytes: usize) -> usize {
    let mut end = max_bytes.min(text.len());
    while end > 0 && !text.is_char_boundary(end) {
        end -= 1;
    }
    if end == 0 && !text.is_empty() {
        // Fallback for degenerate tiny limits smaller than one multi-byte char.
        text.chars().next().map_or(0, char::len_utf8)
    } else {
        end
    }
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
