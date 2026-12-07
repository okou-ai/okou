//! A supported Codex notification above the former stdout cap must complete
//! execution and bound its diagnostic copy.

use guest_agent::cli::test_support::capture_debug_event_payloads;
use guest_agent::masker::SecretMasker;
use guest_agent_tests as common;
use serde_json::Value;
use std::time::Duration;

#[tokio::test]
async fn codex_app_server_preserves_notification_above_former_stdout_limit()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let tmp = tempfile::tempdir()?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let run_id = "codex-large-stdout-test";
    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            tmp.path(),
            common::CodexAppServerEnvConfig {
                run_id,
                prompt: "complete a turn containing a large command result",
                scenario: Some("runtime-large-stdout"),
                resume_session_id: None,
            },
        )?;
        std::env::set_var(guest_contracts::env::CANONICAL_DEBUG_RUN_ENV, "1");
    }
    let mut runtime = common::guest_runtime_from_process_env()?;
    runtime.http = guest_agent::http::HttpClient::with_api_config(
        &server.base_url,
        "test-token",
        run_id,
        Duration::ZERO,
    )?;
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let masker = SecretMasker::from_raw("");
    let (result, debug_payloads) = capture_debug_event_payloads(tokio::time::timeout(
        Duration::from_secs(30),
        common::execute_cli_for_runtime(&runtime, &masker, common::spawn_dummy_heartbeat()),
    ))
    .await;
    let result = result.expect("large notification must allow turn completion")?;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert!(result.control_error.is_none());
    assert!(result.event_delivery.is_none());

    assert_eq!(
        common::webhook_event_sequences(&server.into_requests()?)?,
        [0]
    );
    let mut saw_debug_command = false;
    let mut saw_debug_completion = false;
    for payload in debug_payloads {
        assert!(payload.len() < 4 * 1024 * 1024);
        let event: Value = serde_json::from_slice(&payload)?;
        if event.pointer("/item/id").and_then(Value::as_str) == Some("large-command") {
            let output = event
                .pointer("/item/aggregated_output")
                .and_then(Value::as_str)
                .ok_or("diagnostic command output missing")?;
            assert!(output.starts_with("large-head-"));
            assert!(output.ends_with("-large-tail"));
            assert!(output.contains("bytes truncated for delivery"));
            saw_debug_command = true;
        }
        saw_debug_completion |= event["type"] == "turn.completed";
    }
    assert!(saw_debug_command && saw_debug_completion);
    Ok(())
}
