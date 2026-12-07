//! Notifications before an RPC response must preserve output and allow the
//! response and turn to finish without exhausting a local protocol queue.

use guest_agent::cli::test_support::capture_debug_event_payloads;
use guest_agent::masker::SecretMasker;
use guest_agent_tests as common;
use serde_json::Value;
use std::time::Duration;

#[tokio::test]
async fn codex_app_server_preserves_notifications_before_turn_start_response()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let tmp = tempfile::tempdir()?;
    let server = common::RecordingServer::start(200, Duration::ZERO).await?;
    let run_id = "codex-buffered-notifications-test";
    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            tmp.path(),
            common::CodexAppServerEnvConfig {
                run_id,
                prompt: "complete a turn with notifications preceding its start response",
                scenario: Some("runtime-buffered-notifications"),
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
    let result = result.expect("buffered notifications must allow response and turn completion")?;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert!(result.control_error.is_none());
    assert!(result.event_delivery.is_none());

    let mut expected_order = vec!["thread.started", "turn.started"];
    expected_order.extend(std::iter::repeat_n("warning", 129));
    expected_order.extend(["item.completed", "turn.completed"]);

    assert_eq!(
        common::webhook_event_sequences(&server.into_requests()?)?,
        [0]
    );
    let mut debug_order = Vec::new();
    let mut debug_warnings = 0;
    for payload in debug_payloads {
        assert!(payload.len() < 4 * 1024 * 1024);
        let event: Value = serde_json::from_slice(&payload)?;
        let kind = event["type"]
            .as_str()
            .ok_or("missing diagnostic event type")?;
        debug_order.push(kind.to_owned());
        if kind == "warning" {
            assert_eq!(
                event["message"],
                format!("codex-mock warning {debug_warnings}")
            );
            debug_warnings += 1;
        }
        if kind == "item.completed" {
            assert_eq!(event["item"]["id"], "large-command");
            let output = event
                .pointer("/item/aggregated_output")
                .and_then(Value::as_str)
                .ok_or("diagnostic command output missing")?;
            assert!(output.starts_with("large-head-"));
            assert!(output.ends_with("-large-tail"));
            assert!(output.contains("bytes truncated for delivery"));
        }
    }
    assert_eq!(debug_warnings, 129);
    assert_eq!(debug_order, expected_order);
    Ok(())
}
