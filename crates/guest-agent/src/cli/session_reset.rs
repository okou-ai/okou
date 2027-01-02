//! Clear native framework session state before starting a non-continuing Run.
//!
//! When `continue_session` is false and no explicit local `resume_session_id`
//! is requested, stale session files and local session indexes for the target
//! framework are removed before spawning its CLI so it starts cleanly without
//! carrying prior-account or prior-framework session artifacts on a reused Home.

use std::ffi::{OsStr, OsString};
use std::io;
use std::path::Path;

use guest_telemetry::log_info;

use super::{CliRuntimeConfig, LOG_TAG};
use crate::env::Framework;
use crate::error::AgentError;
use crate::nofollow_fs::Dir;
use crate::paths;

const CODEX_SESSION_ENTRIES: &[&str] = &["sessions", "archived_sessions", "history.jsonl"];
const ANTIGRAVITY_SESSION_ENTRIES: &[&str] = &[
    "conversations",
    "conversation_summaries.db",
    "conversation_summaries.db-wal",
    "conversation_summaries.db-shm",
    "conversation_summaries.db-journal",
];

pub(super) fn clear_framework_session_state(
    runtime: &CliRuntimeConfig<'_>,
) -> Result<(), AgentError> {
    if runtime.continue_session || !runtime.resume_session_id.is_empty() {
        return Ok(());
    }

    let removed = match runtime.framework {
        Framework::ClaudeCode => {
            clear_claude_sessions(Path::new(runtime.claude_config_dir.as_ref()))
        }
        Framework::Codex => clear_codex_sessions(Path::new(runtime.codex_home_dir.as_ref())),
        Framework::Antigravity => {
            clear_antigravity_sessions(&paths::antigravity_config_dir(runtime.home_dir.as_ref()))
        }
        Framework::Grok => {
            guest_contracts::session_files::grok::clear(Path::new(runtime.home_dir.as_ref()))
                .map(u64::from)
        }
        Framework::Pi => clear_pi_sessions(&Path::new(runtime.home_dir.as_ref()).join(".pi/agent")),
    }
    .map_err(|error| {
        AgentError::Execution(format!(
            "failed to clear {} session state before fresh launch: {error}",
            runtime.framework.agent_type()
        ))
    })?;

    if removed > 0 {
        log_info!(
            LOG_TAG,
            "Cleared {} stale {} session entries before clean start",
            removed,
            runtime.framework.agent_type()
        );
    }
    Ok(())
}

fn open_existing_dir(path: &Path) -> io::Result<Option<Dir>> {
    match Dir::open_absolute(path) {
        Ok(dir) => Ok(Some(dir)),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

fn remove_named_entries(dir: &Dir, names: &[&str]) -> io::Result<u64> {
    let identity = dir.identity()?;
    let mut removed = 0;
    for name in names {
        if dir.remove_child_entry_if_present(OsStr::new(name), identity)? {
            removed += 1;
        }
    }
    Ok(removed)
}

fn clear_claude_sessions(claude_config_dir: &Path) -> io::Result<u64> {
    let Some(claude_dir) = open_existing_dir(claude_config_dir)? else {
        return Ok(0);
    };
    let identity = claude_dir.identity()?;
    let projects_name = OsStr::new("projects");
    let projects_dir = match claude_dir.open_child_dir(projects_name) {
        Ok(dir) => dir,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(0),
        Err(error) if matches!(error.raw_os_error(), Some(libc::ENOTDIR | libc::ELOOP)) => {
            return Ok(u64::from(
                claude_dir.remove_child_entry_if_present(projects_name, identity)?,
            ));
        }
        Err(error) => return Err(error),
    };
    projects_dir.identity()?.ensure_same_mount(identity)?;

    let mut project_entries: Vec<OsString> = Vec::new();
    for entry in projects_dir.read_dir()? {
        project_entries.push(entry?.file_name());
    }

    // Claude Code stores managed per-project memory under projects/<key>/memory.
    // Remove all session transcripts, subagent directories, and indexes while
    // keeping each project's memory directory intact.
    let excluded_memory = [OsString::from("memory")];
    let mut removed = 0;
    for name in project_entries {
        match projects_dir.open_child_dir(&name) {
            Ok(project_dir) => {
                project_dir.identity()?.ensure_same_mount(identity)?;
                removed += project_dir.remove_children_except(&excluded_memory, identity, &[])?;
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) if matches!(error.raw_os_error(), Some(libc::ENOTDIR | libc::ELOOP)) => {
                if projects_dir.remove_child_entry_if_present(&name, identity)? {
                    removed += 1;
                }
            }
            Err(error) => return Err(error),
        }
    }
    Ok(removed)
}

fn is_codex_state_sqlite_entry(name: &OsStr) -> bool {
    name.to_str()
        .is_some_and(|text| text.starts_with("state_") && text.contains(".sqlite"))
}

fn clear_codex_sessions(codex_home_dir: &Path) -> io::Result<u64> {
    let Some(dir) = open_existing_dir(codex_home_dir)? else {
        return Ok(0);
    };
    let identity = dir.identity()?;
    let mut removed = remove_named_entries(&dir, CODEX_SESSION_ENTRIES)?;

    let mut sqlite_entries: Vec<OsString> = Vec::new();
    for entry in dir.read_dir()? {
        let name = entry?.file_name();
        if is_codex_state_sqlite_entry(&name) {
            sqlite_entries.push(name);
        }
    }
    for name in sqlite_entries {
        if dir.remove_child_entry_if_present(&name, identity)? {
            removed += 1;
        }
    }
    Ok(removed)
}

fn clear_antigravity_sessions(antigravity_config_dir: &Path) -> io::Result<u64> {
    let Some(dir) = open_existing_dir(antigravity_config_dir)? else {
        return Ok(0);
    };
    remove_named_entries(&dir, ANTIGRAVITY_SESSION_ENTRIES)
}

fn clear_pi_sessions(pi_agent_dir: &Path) -> io::Result<u64> {
    let Some(dir) = open_existing_dir(pi_agent_dir)? else {
        return Ok(0);
    };
    remove_named_entries(&dir, &["sessions"])
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::borrow::Cow;
    use std::collections::HashMap;
    use std::fs;
    use std::os::unix::fs::symlink;
    use std::time::Duration;

    use crate::cli::termination::PostResultCleanupPolicy;

    fn test_runtime<'a>(
        home: &'a Path,
        framework: Framework,
        continue_session: bool,
        resume_session_id: &'a str,
        user_env: &'a HashMap<String, String>,
    ) -> CliRuntimeConfig<'a> {
        let home_str = home.to_string_lossy().into_owned();
        let claude_dir = home.join(".claude").to_string_lossy().into_owned();
        let codex_dir = home.join(".codex").to_string_lossy().into_owned();
        CliRuntimeConfig {
            passive_voice: None,
            framework,
            run_id: Cow::Borrowed("run-test"),
            prompt: Cow::Borrowed("hello"),
            voice: None,
            resume_session_id: Cow::Borrowed(resume_session_id),
            append_system_prompt: Cow::Borrowed(""),
            continue_session,
            disallowed_tools: Cow::Borrowed(""),
            use_mock_claude: false,
            mock_claude_path: Cow::Borrowed(""),
            use_mock_codex: false,
            mock_codex_path: Cow::Borrowed(""),
            home_dir: Cow::Owned(home_str),
            claude_config_dir: Cow::Owned(claude_dir),
            codex_home_dir: Cow::Owned(codex_dir),
            api_url: Cow::Borrowed(""),
            api_start_time: Cow::Borrowed(""),
            openai_model: Cow::Borrowed(""),
            codex_runtime_config: None,
            codex_oauth_mode: false,
            skip_session_output: false,
            claude_todo_list: false,
            codex_fast_mode: false,
            codex_ultrafast_mode: false,
            reasoning_effort: None,
            disable_builtin_web_search: true,
            agent_execution_deadline: None,
            stuck_tool_timeout_secs: 60,
            post_result_cleanup_policy: PostResultCleanupPolicy::new(
                Duration::from_secs(1),
                Duration::from_secs(2),
                Duration::from_secs(1),
            ),
            activity_snapshot_file: Cow::Borrowed(""),
            debug_run: false,
            claude_append_system_prompt_file: Cow::Borrowed(""),
            pi_session_id: Cow::Borrowed(""),
            pi_launch_config: Cow::Borrowed(""),
            pi_launch_payload_file: Cow::Borrowed(""),
            pi_model_config: Cow::Borrowed(""),
            #[cfg(debug_assertions)]
            test_pi_cli_path: None,
            #[cfg(feature = "test-support")]
            test_acp_cli_path: None,
            user_env,
        }
    }

    #[test]
    fn clears_claude_projects_and_preserves_memory_and_other_config() {
        let home = tempfile::tempdir().unwrap();
        let claude = home.path().join(".claude");
        let project = claude.join("projects/-home-user-workspace");
        let session = project.join("old.jsonl");
        let subagent = project.join("old/subagents/worker.jsonl");
        let index = project.join("sessions-index.json");
        let memory = project.join("memory/MEMORY.md");
        let skill = claude.join("skills/demo/SKILL.md");
        for path in [&session, &subagent, &index, &memory, &skill] {
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(path, "data\n").unwrap();
        }

        let env = HashMap::new();
        let runtime = test_runtime(home.path(), Framework::ClaudeCode, false, "", &env);
        clear_framework_session_state(&runtime).unwrap();

        assert!(!session.exists());
        assert!(!project.join("old").exists());
        assert!(!index.exists());
        assert!(memory.exists());
        assert!(skill.exists());
    }

    #[test]
    fn clears_codex_sessions_and_indexes_while_preserving_auth_and_memories() {
        let home = tempfile::tempdir().unwrap();
        let codex = home.path().join(".codex");
        let rollout = codex.join("sessions/2026/12/17/rollout.jsonl");
        let archived = codex.join("archived_sessions/old.jsonl");
        fs::create_dir_all(rollout.parent().unwrap()).unwrap();
        fs::create_dir_all(archived.parent().unwrap()).unwrap();
        fs::write(&rollout, "{}\n").unwrap();
        fs::write(&archived, "{}\n").unwrap();
        fs::write(codex.join("history.jsonl"), "{}\n").unwrap();
        fs::write(codex.join("state_5.sqlite"), "db").unwrap();
        fs::write(codex.join("state_5.sqlite-wal"), "wal").unwrap();
        fs::write(codex.join("state_5.sqlite-shm"), "shm").unwrap();
        fs::write(codex.join("auth.json"), "{}").unwrap();
        fs::write(codex.join("model_catalog.json"), "{}").unwrap();
        let memory_target = home.path().join(".agents/memory");
        fs::create_dir_all(&memory_target).unwrap();
        symlink(&memory_target, codex.join("memories")).unwrap();

        let env = HashMap::new();
        let runtime = test_runtime(home.path(), Framework::Codex, false, "", &env);
        clear_framework_session_state(&runtime).unwrap();

        assert!(!codex.join("sessions").exists());
        assert!(!codex.join("archived_sessions").exists());
        assert!(!codex.join("history.jsonl").exists());
        assert!(!codex.join("state_5.sqlite").exists());
        assert!(!codex.join("state_5.sqlite-wal").exists());
        assert!(!codex.join("state_5.sqlite-shm").exists());
        assert!(codex.join("auth.json").exists());
        assert!(codex.join("model_catalog.json").exists());
        assert!(codex.join("memories").symlink_metadata().is_ok());
    }

    #[test]
    fn clears_antigravity_conversations_and_summaries_while_preserving_login() {
        let home = tempfile::tempdir().unwrap();
        let agy = home.path().join(".gemini/antigravity-cli");
        let conv = agy.join("conversations/abc.db");
        fs::create_dir_all(conv.parent().unwrap()).unwrap();
        fs::write(&conv, "db").unwrap();
        fs::write(agy.join("conversation_summaries.db"), "db").unwrap();
        fs::write(agy.join("conversation_summaries.db-wal"), "wal").unwrap();
        fs::write(agy.join("conversation_summaries.db-shm"), "shm").unwrap();
        fs::write(agy.join("settings.json"), "{}").unwrap();
        fs::write(agy.join("antigravity-oauth-token"), "{}").unwrap();

        let env = HashMap::new();
        let runtime = test_runtime(home.path(), Framework::Antigravity, false, "", &env);
        clear_framework_session_state(&runtime).unwrap();

        assert!(!agy.join("conversations").exists());
        assert!(!agy.join("conversation_summaries.db").exists());
        assert!(!agy.join("conversation_summaries.db-wal").exists());
        assert!(!agy.join("conversation_summaries.db-shm").exists());
        assert!(agy.join("settings.json").exists());
        assert!(agy.join("antigravity-oauth-token").exists());
    }

    #[test]
    fn clears_pi_sessions_and_preserves_skills() {
        let home = tempfile::tempdir().unwrap();
        let pi_agent = home.path().join(".pi/agent");
        let session = pi_agent.join("sessions/--home-user-workspace--/session.jsonl");
        let skill = pi_agent.join("skills/demo/SKILL.md");
        fs::create_dir_all(session.parent().unwrap()).unwrap();
        fs::create_dir_all(skill.parent().unwrap()).unwrap();
        fs::write(&session, "{}\n").unwrap();
        fs::write(&skill, "# skill\n").unwrap();

        let env = HashMap::new();
        let runtime = test_runtime(home.path(), Framework::Pi, false, "", &env);
        clear_framework_session_state(&runtime).unwrap();

        assert!(!pi_agent.join("sessions").exists());
        assert!(skill.exists());
    }

    #[test]
    fn preserves_sessions_when_continuing_or_explicitly_resuming() {
        let home = tempfile::tempdir().unwrap();
        let session = home
            .path()
            .join(".claude/projects/-home-user-workspace/keep.jsonl");
        fs::create_dir_all(session.parent().unwrap()).unwrap();
        fs::write(&session, "{}\n").unwrap();

        let env = HashMap::new();
        let continuing = test_runtime(home.path(), Framework::ClaudeCode, true, "", &env);
        clear_framework_session_state(&continuing).unwrap();
        assert!(session.exists());

        let resuming = test_runtime(
            home.path(),
            Framework::ClaudeCode,
            false,
            "explicit-session-id",
            &env,
        );
        clear_framework_session_state(&resuming).unwrap();
        assert!(session.exists());
    }

    #[test]
    fn unlinks_symlinked_session_dir_without_touching_target() {
        let home = tempfile::tempdir().unwrap();
        let claude = home.path().join(".claude");
        let outside = home.path().join("outside");
        let protected = outside.join("keep.txt");
        fs::create_dir_all(&claude).unwrap();
        fs::create_dir_all(&outside).unwrap();
        fs::write(&protected, "safe").unwrap();
        symlink(&outside, claude.join("projects")).unwrap();

        let env = HashMap::new();
        let runtime = test_runtime(home.path(), Framework::ClaudeCode, false, "", &env);
        clear_framework_session_state(&runtime).unwrap();

        assert!(claude.join("projects").symlink_metadata().is_err());
        assert!(protected.exists());
    }

    #[test]
    fn refuses_symlinked_framework_config_dir() {
        let home = tempfile::tempdir().unwrap();
        let outside = home.path().join("outside");
        fs::create_dir_all(outside.join("projects")).unwrap();
        fs::write(outside.join("projects/keep.jsonl"), "{}").unwrap();
        symlink(&outside, home.path().join(".claude")).unwrap();

        let env = HashMap::new();
        let runtime = test_runtime(home.path(), Framework::ClaudeCode, false, "", &env);
        let error = clear_framework_session_state(&runtime)
            .expect_err("symlinked config root must fail closed");
        assert!(error.to_string().contains("failed to clear claude-code"));
        assert!(outside.join("projects/keep.jsonl").exists());
    }
}
