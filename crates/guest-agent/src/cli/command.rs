//! Claude Code command construction.
//!
//! This module owns argv shape and mock binary selection. Runtime process
//! spawning stays in the shared CLI execution path.

use api_contracts::generated::constants::runners::NATIVE_CONTEXT_RECOVERY_PROMPT;
use guest_telemetry::log_info;
use serde_json::{Map, Value, json};
use shell_quote::quote_shell_arg;

#[cfg(test)]
use crate::env;

use super::{CliRuntimeConfig, LOG_TAG};

pub(super) fn build_claude_command_for_runtime(runtime: &CliRuntimeConfig<'_>) -> Vec<String> {
    let mut command = build_claude_command_with_config(
        runtime.use_mock_claude,
        runtime.mock_claude_path.as_ref(),
        ClaudeArgsConfig {
            model: runtime.anthropic_model.as_ref(),
            effort: runtime.reasoning_effort,
            resume_id: runtime.resume_session_id.as_ref(),
            append_system_prompt_file: (!runtime.append_system_prompt.is_empty())
                .then_some(runtime.claude_append_system_prompt_file.as_ref()),
            disallowed_tools: runtime.disallowed_tools.as_ref(),
        },
    );
    let memory = std::path::Path::new(runtime.home_dir.as_ref()).join(".agents/memory");
    let mut settings = Map::from_iter([("autoMemoryDirectory".into(), json!(memory))]);
    let mut hooks = Map::new();
    if runtime.continue_session {
        command.push("--continue".into());
        // Claude reports startup when --continue finds no session, and resume on a hit.
        let output = json!({
            "hookSpecificOutput": {
                "hookEventName": "SessionStart",
                "additionalContext": NATIVE_CONTEXT_RECOVERY_PROMPT,
            },
        });
        hooks.insert(
            "SessionStart".into(),
            json!([{
                "matcher": "startup",
                "hooks": [{
                    "type": "command",
                    "command": format!("printf '%s\\n' {}", quote_shell_arg(&output.to_string())),
                }],
            }]),
        );
    }
    if runtime.passive_voice.is_some() {
        for event in ["UserPromptSubmit", "PostToolBatch"] {
            hooks.insert(event.into(), json!([{"hooks": [{
                "type": "command",
                "command": format!("{} inner-voice", guest_contracts::guest_binary::TOOL_EXEC_PATH),
                "timeout": 1,
            }]}]));
        }
    }
    if !hooks.is_empty() {
        settings.insert("hooks".into(), Value::Object(hooks));
    }
    command.push("--settings".into());
    command.push(Value::Object(settings).to_string());
    command
}

fn push_disallowed_tools(args: &mut Vec<String>, values: &str) {
    args.push("--disallowed-tools".to_string());
    args.extend(
        values
            .split(',')
            .map(str::trim)
            .filter(|value| !value.is_empty())
            // Claude's background-task flag only removes run_in_background
            // from Bash and Agent. These tools always run in the background.
            .chain(["Monitor", "Workflow"])
            .map(str::to_owned),
    );
}

/// Build the argument list from explicit parameters (testable).
struct ClaudeArgsConfig<'a> {
    model: &'a str,
    effort: Option<&'a str>,
    resume_id: &'a str,
    append_system_prompt_file: Option<&'a str>,
    disallowed_tools: &'a str,
}

fn build_claude_args(config: ClaudeArgsConfig<'_>) -> Vec<String> {
    let mut args = vec![
        "--print".to_string(),
        "--verbose".to_string(),
        "--input-format".to_string(),
        "stream-json".to_string(),
        "--output-format".to_string(),
        "stream-json".to_string(),
        "--include-partial-messages".to_string(),
        "--dangerously-skip-permissions".to_string(),
        "--replay-user-messages".to_string(),
    ];

    if !config.resume_id.is_empty() {
        log_info!(LOG_TAG, "Resuming session");
        args.push("--resume".to_string());
        args.push(config.resume_id.to_string());
    } else {
        log_info!(LOG_TAG, "Starting new session");
    }

    if let Some(path) = config.append_system_prompt_file {
        args.push("--append-system-prompt-file".to_string());
        args.push(path.to_string());
    }

    push_disallowed_tools(&mut args, config.disallowed_tools);

    if let Some(effort) = config
        .effort
        .or_else(|| default_claude_effort_for_model(config.model))
    {
        args.push("--effort".to_string());
        args.push(effort.to_string());
    }

    args
}

/// Per-model default for Claude Code's `--effort` flag.
fn default_claude_effort_for_model(model: &str) -> Option<&'static str> {
    match model {
        "claude-fable-5-1" => Some("max"),
        "claude-opus-5-5" => Some("medium"),
        _ => None,
    }
}

fn build_claude_command_with_config(
    use_mock: bool,
    mock_claude_path: &str,
    config: ClaudeArgsConfig<'_>,
) -> Vec<String> {
    let args = build_claude_args(config);
    let bin = if use_mock {
        log_info!(LOG_TAG, "Using mock-claude for testing");
        // Tests can override the path so they target a cargo-built
        // artifact rather than the sandbox's baked-in `/usr/local/bin`.
        mock_claude_path.to_string()
    } else {
        "claude".to_string()
    };

    let mut cmd = vec![bin];
    cmd.extend(args);
    cmd
}

#[cfg(test)]
mod tests;
