//! Resume-path integration coverage for Codex app-server execution.
//!
//! This is separate from `codex_app_server_backend.rs` because `guest_agent::env`
//! uses resume-session process env setup that must stay isolated.

use guest_agent_tests as common;

use guest_agent::cli::test_support::capture_debug_event_payloads;
use serde_json::Value;
use std::time::Duration;

#[tokio::test]
async fn codex_app_server_backend_resumes_existing_thread_with_current_image_model()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let tmp = tempfile::tempdir()?;
    let resume_thread_id = "0193ABCDEF01723489ABCDEF01234567";
    let canonical_resume_thread_id = "0193abcd-ef01-7234-89ab-cdef01234567";

    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            tmp.path(),
            common::CodexAppServerEnvConfig {
                run_id: "codex-app-server-backend-resume-test",
                prompt: "drive the app-server resume backend",
                scenario: Some("runtime-turn-usage-resume-replay"),
                resume_session_id: Some(resume_thread_id),
            },
        )?;
        std::env::set_var(guest_contracts::env::CANONICAL_DEBUG_RUN_ENV, "1");
        std::env::set_var(
            guest_contracts::env::CANONICAL_RESUME_SESSION_ID_ENV,
            resume_thread_id,
        );
    }
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let mut runtime = common::guest_runtime_from_process_env()?;
    let image_model = "nano-banana-2.1";
    runtime
        .config
        .user_env
        .insert("OKOU_RUN_IMAGE_MODEL".to_string(), image_model.to_string());
    runtime.config.user_env.insert(
        "OKOU_CODEX_IMAGE_MODEL_CHANGED".to_string(),
        "1".to_string(),
    );
    common::deliver_events_to_recording_server(&mut runtime, &server)?;
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);

    let (cli_result, debug_payloads) = capture_debug_event_payloads(tokio::time::timeout(
        Duration::from_secs(5),
        common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
    ))
    .await;
    let cli_result = cli_result.expect("execute_cli should return promptly")?;

    assert_eq!(cli_result.exit_code, common::CLEAN_EXIT);
    assert!(cli_result.failure_diagnostic.is_none());

    let events = common::debug_payload_events(&debug_payloads)?;
    assert_eq!(
        events[0].get("type").and_then(Value::as_str),
        Some("thread.started")
    );
    assert_eq!(
        events[0].get("thread_id").and_then(Value::as_str),
        Some(canonical_resume_thread_id)
    );
    let completed = events
        .iter()
        .find(|event| event.get("type").and_then(Value::as_str) == Some("turn.completed"))
        .ok_or("missing turn.completed event")?;
    assert_eq!(completed["usage"], common::expected_codex_turn_usage());

    let stored_id = std::fs::read_to_string(runtime.paths.session_id_file())?;
    assert_eq!(stored_id, canonical_resume_thread_id);

    let session_events = common::read_codex_session_history_events_for_runtime(&runtime)?;
    let image_model_event = session_events
        .iter()
        .position(|event| {
            event["type"] == "response_item"
                && event["payload"]["role"] == "developer"
                && event["payload"]["content"][0]["type"] == "input_text"
                && event["payload"]["content"][0]["text"]
                    .as_str()
                    .is_some_and(|text| text.contains(&format!("changed to `{image_model}`")))
        })
        .ok_or("missing developer image model instruction")?;
    let input_event = session_events
        .iter()
        .position(|event| event["type"] == "mock.app_server.input")
        .ok_or("missing mock app-server input event")?;
    assert!(image_model_event < input_event);
    assert_eq!(
        session_events[input_event]["child_env_run_image_model"],
        image_model
    );
    assert_eq!(
        session_events[input_event]
            .get("thread_request_excludes_turns")
            .and_then(Value::as_bool),
        Some(true)
    );

    Ok(())
}
