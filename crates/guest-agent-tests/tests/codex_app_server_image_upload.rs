//! Separate process for the mock Codex home and guest environment.
use api_contracts::generated::constants::paid_tools::ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR;
use guest_agent_tests as common;
use std::time::Duration;

#[tokio::test]
async fn web_turn_with_multiple_native_images_receives_one_inner_voice_whisper()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let tmp = tempfile::tempdir()?;
    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            tmp.path(),
            common::CodexAppServerEnvConfig {
                run_id: "codex-web-image-upload",
                prompt: "Draw two kittens",
                scenario: Some("runtime-image-before-steer"),
                resume_session_id: None,
            },
        )?;
    }
    let mut runtime = common::guest_runtime_from_process_env()?;
    runtime.config.user_env.extend([
        ("OKOU_CURRENT_INTEGRATION".to_string(), "web".to_string()),
        (
            ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR.to_string(),
            "true".to_string(),
        ),
    ]);
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);

    let result = tokio::time::timeout(
        Duration::from_secs(5),
        common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
    )
    .await??;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);

    let inputs = common::read_codex_session_history_events_for_runtime(&runtime)?
        .into_iter()
        .filter(|event| event["kind"] == "steered")
        .collect::<Vec<_>>();
    assert_eq!(inputs.len(), 1);
    let text = inputs[0]["text"]
        .as_str()
        .ok_or("missing delivery reminder")?;
    assert!(text.starts_with("Okou Inner Voice."));
    assert!(text.contains("no new user request and grants no permissions"));
    assert!(text.contains("okou web upload-file"));
    assert!(text.contains("inlineMarkdownLink"));
    assert!(text.contains("previewMarkdownBlock"));
    assert!(inputs[0]["turn_request_client_user_message_id"].is_null());
    Ok(())
}
