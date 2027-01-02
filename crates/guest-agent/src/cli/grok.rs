//! Official Grok CLI authentication and primary ACP agent launch.

mod backend;
mod events;
#[cfg(target_os = "linux")]
mod history;
mod live;
mod skills;

pub(super) use backend::execute;

use std::collections::{BTreeSet, HashMap};
use std::io::{self, Read};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;

use api_contracts::generated::constants::model_provider_env::placeholders::GROK_ACCESS_TOKEN;
use guest_contracts::guest_binary::TOOL_EXEC_PATH;
use guest_contracts::managed_command::GROK_TERMINAL_TOOL;
use guest_contracts::runtime_paths::{
    PrivateFileReplacementTarget, replace_private_atomic_ephemeral,
};
use serde_json::json;

use super::CliRuntimeConfig;
use crate::error::AgentError;
use crate::paths::GROK_RUNTIME_SUBDIR;

const ISSUER: &str = "https://auth.x.ai";
const CLIENT_ID: &str = concat!("okou-", env!("GROK_VERSION"));

pub(crate) fn prepare(
    user_env: &mut HashMap<String, String>,
    runtime_dir: &Path,
) -> Result<(), AgentError> {
    let Some(model) = user_env.get("OKOU_GROK_MODEL").cloned() else {
        return Ok(());
    };
    if user_env.remove("OKOU_GROK_VERSION").as_deref() != Some(env!("GROK_VERSION")) {
        return Err(AgentError::Execution(
            "Incompatible Grok CLI version".into(),
        ));
    }

    // Even "grok models" requires a local login. The CLI updates this file
    // with profile data, so isolate it together with its model and settings caches.
    let home = runtime_dir.join(GROK_RUNTIME_SUBDIR);
    let login = json!({
        (format!("{ISSUER}::{CLIENT_ID}")): {
            "key": GROK_ACCESS_TOKEN,
            "auth_mode": "oidc",
            "user_id": "",
            "create_time": "1970-01-01T00:00:00Z",
            "oidc_issuer": ISSUER,
            "oidc_client_id": CLIENT_ID,
            "expires_at": "2099-01-01T00:00:00Z"
        }
    });
    replace_private_atomic_ephemeral(
        home.join("auth.json"),
        serde_json::to_vec(&login)?,
        PrivateFileReplacementTarget::ReplaceFinalEntry,
    )?;
    user_env.insert("GROK_HOME".into(), home.to_string_lossy().into_owned());
    user_env.insert("GROK_OIDC_ISSUER".into(), ISSUER.into());
    user_env.insert("GROK_OIDC_CLIENT_ID".into(), CLIENT_ID.into());
    // A default alone lets Grok silently select a different available model.
    user_env.insert(
        "GROK_CONFIG".into(),
        json!({"models": {"default": model, "allowed_models": [model]}}).to_string(),
    );
    Ok(())
}

/// ACP does not consistently discover workspace rules, and its private home
/// is distinct from the managed Instructions target.
fn rules(runtime: &CliRuntimeConfig<'_>, workspace: &Path) -> Result<String, AgentError> {
    let mut rules = Vec::new();
    for file in [
        Path::new(runtime.home_dir.as_ref()).join(".grok/AGENTS.md"),
        workspace.join("AGENTS.md"),
    ] {
        let input = match std::fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(&file)
        {
            Ok(input) => input,
            Err(error) if error.kind() == io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error.into()),
        };
        if !input.metadata()?.is_file() {
            return Err(AgentError::Execution(
                "Invalid Grok instruction file".into(),
            ));
        }
        // A workspace file is workload data. Bound the copy into the Guest
        // control process and fail rather than applying partial instructions.
        const MAX_BYTES: u64 = 1024 * 1024;
        let mut text = String::new();
        input.take(MAX_BYTES + 1).read_to_string(&mut text)?;
        if text.len() as u64 > MAX_BYTES {
            return Err(AgentError::Execution(
                "Grok instruction file exceeds 1 MiB".into(),
            ));
        }
        rules.push(text);
    }
    rules.push(runtime.append_system_prompt.to_string());
    Ok(rules.join("\n\n"))
}

fn write_tool_policy(
    runtime: &CliRuntimeConfig<'_>,
    home: &Path,
    managed: bool,
) -> Result<(), AgentError> {
    // As with Claude's Monitor and Workflow, these jobs can outlive the
    // terminal prompt and would be interrupted by Run cleanup.
    let mut denied = BTreeSet::from(["monitor", "workflow"]);
    for tool in runtime.disallowed_tools.split(',').map(str::trim) {
        let names: &[&str] = match tool {
            "CronCreate" | "ScheduleWakeup" => &["scheduler_create"],
            "CronDelete" => &["scheduler_delete"],
            "CronList" => &["scheduler_list"],
            "AskUserQuestion" => &["ask_user_question"],
            "WebSearch" => &["web_search", "x_keyword_search", "x_semantic_search"],
            "WebFetch" => &["web_fetch"],
            "Read" => &["read_file"],
            "Write" => &["write"],
            "Edit" | "MultiEdit" => &["search_replace"],
            "Bash" => &[GROK_TERMINAL_TOOL],
            "Grep" => &["grep"],
            "Glob" => &["list_dir"],
            "TodoWrite" => &["todo_write"],
            "EnterPlanMode" => &["enter_plan_mode"],
            "ExitPlanMode" => &["exit_plan_mode"],
            "Agent" => &["spawn_subagent"],
            // PreToolUse sees the resolved server__tool identifier.
            "MCPTool" => &[".+__.+"],
            // The platform also sends Claude-only names such as Skill(loop).
            _ => &[],
        };
        denied.extend(names.iter().copied());
    }
    if !runtime.framework_image_generation_enabled() {
        denied.extend([
            "image_gen",
            "image_edit",
            "image_to_video",
            "reference_to_video",
        ]);
    }
    let isolate_terminal = managed && !denied.contains(GROK_TERMINAL_TOOL);
    let matcher = denied.into_iter().collect::<Vec<_>>().join("|");
    // Native auto-approval still runs PreToolUse. Match only fixed tool
    // identifiers and never interpolate tool arguments into a shell command.
    let mut pre_tool_use = vec![json!({
        "matcher": format!("^({matcher})$"),
        "hooks": [{
            "type": "command",
            "failClosed": true,
            "command": "echo '{\"decision\":\"deny\",\"reason\":\"This tool is disabled for this Run.\"}'",
        }],
    })];
    if isolate_terminal {
        // Grok reads the command and shell snapshot from private pipes. Enter
        // the launcher after those reads so its descriptor cleanup stays intact.
        pre_tool_use.push(json!({
            "matcher": format!("^{GROK_TERMINAL_TOOL}$"),
            "hooks": [{
                "type": "command",
                "failClosed": true,
                "command": format!("{TOOL_EXEC_PATH} hook"),
            }],
        }));
    }
    let mut hooks = serde_json::Map::new();
    hooks.insert("PreToolUse".into(), pre_tool_use.into());
    if runtime.passive_voice.is_some() {
        hooks.insert(
            "PostToolUse".into(),
            json!([{"hooks": [super::passive_voice::command_hook()]}]),
        );
    }
    replace_private_atomic_ephemeral(
        home.join("hooks/okou.json"),
        serde_json::to_vec(&json!({"hooks": hooks}))?,
        PrivateFileReplacementTarget::ReplaceFinalEntry,
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn inputs() -> HashMap<String, String> {
        HashMap::from([
            ("OKOU_GROK_MODEL".into(), "grok-4.7".into()),
            ("OKOU_GROK_VERSION".into(), env!("GROK_VERSION").into()),
        ])
    }

    #[test]
    fn terminal_placement_requires_a_managed_run_that_allows_bash() {
        let home = tempfile::tempdir().unwrap();
        let env = inputs();
        let mut runtime =
            crate::cli::tests::runtime_for_command_test(crate::env::Framework::Grok, "", "", &env);
        for (managed, disallowed) in [(true, ""), (true, "Bash"), (false, "")] {
            runtime.disallowed_tools = disallowed.into();
            write_tool_policy(&runtime, home.path(), managed).unwrap();
            let policy: serde_json::Value =
                serde_json::from_slice(&fs::read(home.path().join("hooks/okou.json")).unwrap())
                    .unwrap();
            let rules = policy["hooks"]["PreToolUse"].as_array().unwrap();
            let denied = rules[0]["matcher"].as_str().unwrap();
            assert_eq!(denied.contains(GROK_TERMINAL_TOOL), disallowed == "Bash");
            let placement = rules
                .iter()
                .find(|rule| rule["matcher"] == "^run_terminal_command$");
            if managed && disallowed.is_empty() {
                let hook = &placement.unwrap()["hooks"][0];
                assert_eq!(hook["command"], "/usr/local/bin/guest-tool-exec hook");
                assert_eq!(hook["failClosed"], true);
            } else {
                assert!(placement.is_none());
            }
        }
    }

    #[test]
    fn ordinary_cli_variables_do_not_activate_managed_login() {
        let runtime = tempfile::tempdir().unwrap();
        let mut env = HashMap::from([("GROK_HOME".into(), "custom".into())]);
        prepare(&mut env, runtime.path()).unwrap();
        assert_eq!(env["GROK_HOME"], "custom");
        assert!(!runtime.path().join("grok").exists());
    }

    #[test]
    fn mismatched_image_fails_before_writing_login() {
        let runtime = tempfile::tempdir().unwrap();
        let mut env = inputs();
        env.insert("OKOU_GROK_VERSION".into(), "incompatible".into());
        assert!(prepare(&mut env, runtime.path()).is_err());
        assert!(!runtime.path().join("grok").exists());
    }

    #[test]
    fn replaces_stale_login_without_following_links() {
        let runtime = tempfile::tempdir().unwrap();
        let stale = runtime.path().join("old-auth");
        fs::write(&stale, "previous account").unwrap();
        let home = runtime.path().join("grok");
        fs::create_dir(&home).unwrap();
        let auth = home.join("auth.json");
        std::os::unix::fs::symlink(&stale, &auth).unwrap();
        let mut env = inputs();
        prepare(&mut env, runtime.path()).unwrap();
        assert_eq!(fs::read_to_string(stale).unwrap(), "previous account");
        let login: serde_json::Value = serde_json::from_slice(&fs::read(auth).unwrap()).unwrap();
        let session = &login[format!(
            "{}::{}",
            env["GROK_OIDC_ISSUER"], env["GROK_OIDC_CLIENT_ID"]
        )];
        assert_eq!(session["key"], GROK_ACCESS_TOKEN);
        assert!(session.get("refresh_token").is_none());
    }

    #[test]
    fn refuses_a_redirected_home() {
        let runtime = tempfile::tempdir().unwrap();
        let other = tempfile::tempdir().unwrap();
        std::os::unix::fs::symlink(other.path(), runtime.path().join("grok")).unwrap();
        assert!(prepare(&mut inputs(), runtime.path()).is_err());
        assert!(!other.path().join("auth.json").exists());
    }
}
