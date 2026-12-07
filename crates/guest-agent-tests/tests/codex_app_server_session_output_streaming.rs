//! Integration coverage for Codex app-server transient session-output streaming.

use std::collections::{BTreeMap, HashMap};
use std::time::Duration;

use guest_agent_tests as common;
use serde_json::Value;

const RUN_ID: &str = "11111111-1111-4111-8111-111111111131";
const THREAD_ID: &str = "22222222-2222-4222-8222-222222222231";

#[tokio::test]
async fn codex_streams_agent_message_deltas_and_links_completed_run_event_id()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let tmp = tempfile::tempdir()?;
    let mut server = common::ControlledHttpServer::start().await?;

    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            tmp.path(),
            common::CodexAppServerEnvConfig {
                run_id: RUN_ID,
                prompt: "stream codex agent message",
                scenario: Some("runtime-agent-message-delta"),
                resume_session_id: None,
            },
        )?;
        std::env::set_var(
            guest_contracts::env::CANONICAL_API_URL_ENV,
            &server.base_url,
        );
        std::env::set_var(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token");
        let runtime_dir = guest_contracts::runtime_paths::run_dir_for_home(tmp.path(), RUN_ID)
            .map_err(|error| format!("resolve runtime dir: {error}"))?;
        common::set_user_env_file_env_for_test(
            &runtime_dir,
            &HashMap::from([("OKOU_CHAT_THREAD_ID".to_string(), THREAD_ID.to_string())]),
        )?;
    }

    let mut runtime = common::guest_runtime_from_process_env()?;
    runtime.http = guest_agent::http::HttpClient::with_api_config(
        &server.base_url,
        "test-token",
        RUN_ID,
        Duration::ZERO,
    )?;
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);

    let execution = tokio::spawn(async move {
        common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()).await
    });

    let mut preview_by_id = BTreeMap::<String, String>::new();
    let mut durable_text_id: Option<String> = None;
    while durable_text_id.is_none() || preview_by_id.values().all(|text| text != "Hello world!") {
        let request = server.next_request(Duration::from_secs(5)).await?;
        let body: Value = serde_json::from_str(&request.request.body)?;
        match request.request.path.as_str() {
            "/api/webhooks/run/session-output" => {
                assert_eq!(body["runId"], RUN_ID);
                assert_eq!(body["threadId"], THREAD_ID);
                let id = body["runEventId"].as_str().ok_or("missing runEventId")?;
                let delta = body["delta"].as_str().ok_or("missing delta")?;
                preview_by_id
                    .entry(id.to_string())
                    .or_default()
                    .push_str(delta);
                request.respond(204)?;
            }
            "/api/webhooks/run/events" => {
                let events = body["events"].as_array().ok_or("missing events")?;
                for data in events {
                    if data["type"] == "item.completed"
                        && data.pointer("/item/type").and_then(Value::as_str)
                            == Some("agent_message")
                    {
                        durable_text_id = data["runEventId"].as_str().map(str::to_string);
                    }
                }
                request.respond(200)?;
            }
            other => return Err(format!("unexpected webhook path: {other}").into()),
        }
    }

    let result = tokio::time::timeout(Duration::from_secs(5), execution)
        .await
        .expect("Codex run should finish promptly")??;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert!(result.control_error.is_none());

    let durable_id =
        durable_text_id.expect("durable Codex agent_message event should carry runEventId");
    assert_eq!(preview_by_id.len(), 1);
    assert_eq!(
        preview_by_id.get(&durable_id).map(String::as_str),
        Some("Hello world!")
    );
    Ok(())
}
