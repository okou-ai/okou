//! A supported Codex notification above the former stdout cap must complete
//! execution and retain full local output while bounding its webhook copy.

mod codex_large_stdout;

use codex_large_stdout::LocalItem;
use guest_agent::masker::SecretMasker;
use guest_agent_tests as common;
use serde_json::Value;
use std::time::Duration;

#[derive(serde::Deserialize)]
struct LocalEvent<'a> {
    #[serde(rename = "type")]
    kind: String,
    #[serde(borrow)]
    item: Option<LocalItem<'a>>,
    #[serde(flatten)]
    _remaining: serde::de::IgnoredAny,
}

#[tokio::test]
async fn codex_app_server_delivers_notification_above_former_stdout_limit()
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
    let result = tokio::time::timeout(
        Duration::from_secs(30),
        common::execute_cli_for_runtime(&runtime, &masker, common::spawn_dummy_heartbeat()),
    )
    .await
    .expect("large notification must allow turn completion")?;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert!(result.control_error.is_none());
    assert!(result.event_delivery.is_none());

    let log = std::fs::read_to_string(runtime.paths.agent_log_file())?;
    let mut saw_command = false;
    let mut saw_completion = false;
    for line in log.lines() {
        let event: LocalEvent<'_> = serde_json::from_str(line)?;
        if let Some(item) = event.item
            && item.id == "large-command"
        {
            let output = item.aggregated_output;
            assert_eq!(output.len(), 65 * 1024 * 1024 + 22);
            assert!(output.starts_with("large-head-"));
            assert!(output.ends_with("-large-tail"));
            const EXPECTED_CHUNK: [u8; 8192] = [b'x'; 8192];
            assert!(
                output.as_bytes()[11..output.len() - 11]
                    .chunks(EXPECTED_CHUNK.len())
                    .all(|chunk| chunk == &EXPECTED_CHUNK[..chunk.len()])
            );
            saw_command = true;
        }
        saw_completion |= event.kind == "turn.completed";
    }
    assert!(saw_command && saw_completion);
    drop(log);

    let requests = server.into_requests()?;
    let mut delivered_command = false;
    let mut delivered_completion = false;
    for request in requests {
        if request.path != "/api/webhooks/run/events" {
            continue;
        }
        assert!(request.body.len() <= 4 * 1024 * 1024);
        let payload: Value = serde_json::from_str(&request.body)?;
        for event in payload["events"]
            .as_array()
            .ok_or("missing delivered events")?
        {
            if event.pointer("/item/id").and_then(Value::as_str) == Some("large-command") {
                let output = event
                    .pointer("/item/aggregated_output")
                    .and_then(Value::as_str)
                    .ok_or("delivered command output missing")?;
                assert!(output.starts_with("large-head-"));
                assert!(output.ends_with("-large-tail"));
                assert!(output.contains("bytes truncated for delivery"));
                delivered_command = true;
            }
            delivered_completion |= event["type"] == "turn.completed";
        }
    }
    assert!(delivered_command && delivered_completion);
    Ok(())
}
