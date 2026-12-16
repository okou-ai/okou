#![cfg(target_os = "linux")]

use crate::common;
use api_contracts::generated::constants::runners::NATIVE_CONTEXT_RECOVERY_PROMPT;
use cli_test_support::json_fixture::read_json_lines;

use guest_agent::env::{GuestConfig, GuestConfigRaw};
use guest_agent::http::HttpClient;
use guest_agent::paths::GuestPaths;
use guest_agent::run_context::GuestRuntime;
use guest_contracts::env::RunPayload;
use serde_json::{Value, json};
use shell_quote::quote_shell_arg;
use std::collections::HashMap;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::time::Duration;

type TestResult = Result<(), Box<dyn std::error::Error>>;
const BASE_PROMPT: &str = "Your name is Okou.";
fn executable(path: &Path, text: &str) -> TestResult {
    std::fs::write(path, text)?;
    std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o700))?;
    Ok(())
}

fn runtime(
    home: &Path,
    server: &common::RecordingServer,
    framework: &str,
    binary: &Path,
    continue_session: bool,
    pi_id: &str,
    user_env: HashMap<String, String>,
) -> Result<GuestRuntime, Box<dyn std::error::Error>> {
    let memory = home.join(".agents/memory");
    std::fs::create_dir_all(&memory)?;
    let run_id = uuid::Uuid::new_v4().to_string();
    let paths = GuestPaths::from_home(home, &run_id)?;
    let payload = common::write_run_payload_file_for_test(
        paths.runtime_dir(),
        &RunPayload {
            prompt: "true".into(),
            artifacts: json!([{"name":"memory", "storageId":"shared", "versionId":"v1", "mountPath": memory}]).to_string(),
            append_system_prompt: BASE_PROMPT.into(),
            continue_session,
            pi_launch_config: "{\"schemaVersion\":2}".into(),
            pi_model_config: "{}".into(),
            pi_session_id: pi_id.into(),
            ..RunPayload::default()
        },
    )?;
    let env_dir = paths
        .runtime_dir()
        .join(guest_contracts::env::USER_ENV_PRIVATE_DIR_NAME);
    std::fs::create_dir_all(&env_dir)?;
    let env_path = env_dir.join(guest_contracts::env::USER_ENV_FILENAME);
    std::fs::write(&env_path, serde_json::to_vec(&user_env)?)?;
    let config = GuestConfig::from_raw(GuestConfigRaw {
        run_id,
        api_url: server.base_url.clone(),
        api_token: "test-token".into(),
        sandbox_id: uuid::Uuid::new_v4().to_string(),
        cli_agent_type: framework.into(),
        use_mock_claude: (framework == "claude-code").to_string(),
        mock_claude_path: Some(binary.to_string_lossy().into_owned()),
        use_mock_codex: (framework == "codex").to_string(),
        mock_codex_path: Some(binary.to_string_lossy().into_owned()),
        home: Some(home.to_string_lossy().into_owned()),
        test_claude_config_dir: Some(home.join(".claude")),
        test_codex_home_dir: Some(home.join(".codex")),
        test_pi_cli_path: Some(binary.to_string_lossy().into_owned()),
        run_payload_file: payload.to_string_lossy().into_owned(),
        user_env_file: env_path.to_string_lossy().into_owned(),
        ..GuestConfigRaw::default()
    })?;
    Ok(GuestRuntime {
        http: HttpClient::for_config(&config)?,
        config,
        paths,
        workload_containment: None,
        process_control_endpoint: None,
    })
}

async fn execute(runtime: &GuestRuntime) -> TestResult {
    let result = tokio::time::timeout(
        Duration::from_secs(10),
        common::execute_cli_for_runtime(runtime, None),
    )
    .await??;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    Ok(())
}

#[tokio::test]
async fn claude_uses_continue_only_for_same_family() -> TestResult {
    common::ensure_canonical_workspace_for_test()?;
    let mock = common::build_and_locate_mock()?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    for same_family in [false, true] {
        let home = tempfile::tempdir()?;
        let argv = home.path().join("argv");
        let binary = home.path().join("claude");
        executable(
            &binary,
            &format!(
                "#!/bin/sh\nset -eu\nprintf '%s\\n' \"$@\" > {}\nexec {} \"$@\"\n",
                quote_shell_arg(&argv.to_string_lossy()),
                quote_shell_arg(&mock.to_string_lossy()),
            ),
        )?;
        let run = runtime(
            home.path(),
            &server,
            "claude-code",
            &binary,
            same_family,
            "",
            HashMap::new(),
        )?;
        execute(&run).await?;
        let args = std::fs::read_to_string(argv)?;
        assert_eq!(args.lines().any(|arg| arg == "--continue"), same_family);
        let settings = args
            .lines()
            .skip_while(|a| *a != "--settings")
            .nth(1)
            .unwrap();
        let settings: Value = serde_json::from_str(settings)?;
        let hooks = &settings["hooks"]["SessionStart"];
        if same_family {
            let hook = &hooks[0];
            assert_eq!(hook["matcher"], "startup");
            let action = &hook["hooks"][0];
            assert_eq!(action["type"], "command");
            let output = std::process::Command::new("sh")
                .arg("-c")
                .arg(action["command"].as_str().unwrap())
                .output()?;
            assert!(output.status.success());
            let response: Value = serde_json::from_slice(&output.stdout)?;
            assert_eq!(
                response["hookSpecificOutput"],
                json!({"hookEventName": "SessionStart", "additionalContext": NATIVE_CONTEXT_RECOVERY_PROMPT})
            );
        } else {
            assert!(hooks.is_null());
        }
        assert_eq!(
            settings["autoMemoryDirectory"],
            home.path()
                .join(".agents/memory")
                .to_string_lossy()
                .as_ref()
        );
    }
    Ok(())
}

fn capture_codex_rpc(home: &Path) -> Result<(PathBuf, PathBuf), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let capture = home.join("rpc");
    let binary = home.join("codex");
    executable(
        &binary,
        &format!(
            "#!/bin/sh\nset -eu\ntee {} | {} \"$@\"\n",
            quote_shell_arg(&capture.to_string_lossy()),
            quote_shell_arg(&mock.to_string_lossy()),
        ),
    )?;
    Ok((binary, capture))
}

#[tokio::test]
async fn codex_continues_a_first_turn_from_the_same_retained_home() -> TestResult {
    common::ensure_canonical_workspace_for_test()?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let home = tempfile::tempdir()?;
    let (binary, capture) = capture_codex_rpc(home.path())?;
    let user_env = HashMap::from([(
        "MOCK_CODEX_SESSION_TIMESTAMP".to_owned(),
        "2026-10-14T00:00:00Z".to_owned(),
    )]);
    let first = runtime(
        home.path(),
        &server,
        "codex",
        &binary,
        false,
        "",
        user_env.clone(),
    )?;
    let memory_file = home.path().join(".agents/memory/MEMORY.md");
    std::fs::write(&memory_file, "earlier framework")?;
    execute(&first).await?;
    assert!(!std::fs::read_to_string(&capture)?.contains("thread/inject_items"));
    let alias = home.path().join(".codex/memories");
    assert!(alias.is_symlink());
    assert_eq!(
        std::fs::read_to_string(alias.join("MEMORY.md"))?,
        "earlier framework"
    );
    std::fs::write(alias.join("MEMORY.md"), "Codex edit")?;
    assert_eq!(std::fs::read_to_string(&memory_file)?, "Codex edit");
    let sessions = home.path().join(".codex/sessions/2026/10/14");
    let history_path = std::fs::read_dir(sessions)?
        .next()
        .ok_or("native history absent")??
        .path();
    let text = std::fs::read_to_string(history_path)?;
    let header: Value = serde_json::from_str(text.lines().next().ok_or("native header absent")?)?;
    let id = header["payload"]["id"]
        .as_str()
        .ok_or("native identity absent")?;
    // The lexically first rollout is older. An even newer one belongs to a different cwd.
    for (name, cwd, modified) in [
        (
            "000-old.jsonl",
            "/home/user/workspace",
            std::time::UNIX_EPOCH,
        ),
        (
            "999-elsewhere.jsonl",
            "/other",
            std::time::SystemTime::now() + Duration::from_secs(30),
        ),
    ] {
        let path = home.path().join(".codex/sessions").join(name);
        std::fs::write(&path,json!({"type":"session_meta","payload":{"id":uuid::Uuid::new_v4().to_string(),"cwd":cwd}}).to_string())?;
        std::fs::File::open(path)?.set_modified(modified)?;
    }
    let second = runtime(home.path(), &server, "codex", &binary, true, "", user_env)?;
    execute(&second).await?;
    let messages = read_json_lines(capture)?;
    assert!(
        messages
            .iter()
            .all(|m| m["method"] != "thread/inject_items")
    );
    let resumed = messages
        .iter()
        .find(|message| message["method"] == "thread/resume")
        .ok_or("second turn did not resume native history")?;
    assert_eq!(resumed["params"]["threadId"], id);
    let list = messages
        .iter()
        .find(|m| m["method"] == "thread/list")
        .unwrap();
    assert_eq!(
        list["params"],
        json!({"cwd":"/home/user/workspace","sortKey":"updated_at","sortDirection":"desc","limit":1})
    );
    Ok(())
}

#[tokio::test]
async fn codex_injects_history_before_the_turn_when_continuation_starts_fresh() -> TestResult {
    common::ensure_canonical_workspace_for_test()?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let home = tempfile::tempdir()?;
    let (binary, capture) = capture_codex_rpc(home.path())?;
    // First the list is empty. Then the listed rollout disappears before resume.
    for missing_rollout in [false, true] {
        let mut env = HashMap::new();
        if missing_rollout {
            env.insert(
                "MOCK_CODEX_APP_SERVER_SCENARIO".into(),
                "resume-rollout-missing".into(),
            );
        }
        let run = runtime(home.path(), &server, "codex", &binary, true, "", env)?;
        execute(&run).await?;
        let messages = read_json_lines(&capture)?;
        let methods: Vec<_> = messages
            .iter()
            .filter_map(|m| m["method"].as_str())
            .collect();
        assert_eq!(methods.contains(&"thread/resume"), missing_rollout);
        let start = methods.iter().position(|m| *m == "thread/start").unwrap();
        assert_eq!(
            &methods[start..start + 3],
            ["thread/start", "thread/inject_items", "turn/start"]
        );
        let inject = messages
            .iter()
            .find(|m| m["method"] == "thread/inject_items")
            .unwrap();
        assert_eq!(
            inject["params"]["items"],
            json!([{
                "type": "message", "role": "developer",
                "content": [{"type":"input_text", "text":NATIVE_CONTEXT_RECOVERY_PROMPT}]
            }])
        );
    }
    Ok(())
}
