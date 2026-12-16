//! Integration coverage for Claude Code transient session-output streaming.

use std::collections::{BTreeMap, HashMap};
use std::time::Duration;

use guest_agent_tests as common;
use serde_json::{Value, json};

const RUN_ID: &str = "11111111-1111-4111-8111-111111111121";
const THREAD_ID: &str = "22222222-2222-4222-8222-222222222221";
const SESSION_ID: &str = "33333333-3333-4333-8333-333333333321";

#[tokio::test]
async fn claude_streams_text_deltas_and_links_durable_run_event_id()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    let mut server = common::ControlledHttpServer::start().await?;

    let source_events = [
        json!({
            "type": "system",
            "subtype": "init",
            "session_id": SESSION_ID,
            "model": "mock-claude"
        }),
        json!({
            "type": "stream_event",
            "parent_tool_use_id": null,
            "api_message_id": "msg_stream_1",
            "event": {
                "type": "message_start",
                "message": { "id": "msg_stream_1", "role": "assistant" }
            }
        }),
        json!({
            "type": "stream_event",
            "parent_tool_use_id": null,
            "api_message_id": "msg_stream_1",
            "event": {
                "type": "content_block_delta",
                "index": 0,
                "delta": { "type": "thinking_delta", "thinking": "internal thought" }
            }
        }),
        json!({
            "type": "stream_event",
            "parent_tool_use_id": "toolu_subagent",
            "api_message_id": "msg_subagent",
            "event": {
                "type": "content_block_delta",
                "index": 0,
                "delta": { "type": "text_delta", "text": "subagent ignored" }
            }
        }),
        json!({
            "type": "assistant",
            "parent_tool_use_id": "toolu_subagent",
            "message": {
                "id": "msg_subagent",
                "role": "assistant",
                "content": [{ "type": "text", "text": "subagent ignored" }]
            }
        }),
        json!({
            "type": "stream_event",
            "parent_tool_use_id": null,
            "api_message_id": "msg_stream_1",
            "event": {
                "type": "content_block_delta",
                "index": 1,
                "delta": { "type": "text_delta", "text": "Hello " }
            }
        }),
        json!({
            "type": "stream_event",
            "parent_tool_use_id": null,
            "api_message_id": "msg_stream_1",
            "event": {
                "type": "content_block_delta",
                "index": 1,
                "delta": { "type": "text_delta", "text": "world!" }
            }
        }),
        json!({
            "type": "assistant",
            "parent_tool_use_id": null,
            "session_id": SESSION_ID,
            "message": {
                "id": "msg_stream_1",
                "role": "assistant",
                "content": [{ "type": "text", "text": "Hello world!" }]
            }
        }),
        json!({
            "type": "result",
            "subtype": "success",
            "is_error": false,
            "session_id": SESSION_ID,
            "result": "Hello world!"
        }),
    ];
    let prompt = format!(
        "@ECHO@\n{}",
        source_events
            .iter()
            .map(Value::to_string)
            .collect::<Vec<_>>()
            .join("\n")
    );

    unsafe {
        common::setup_env(&mock, tmp.path(), &prompt, 3, 1)?;
        std::env::set_var(guest_contracts::env::RUN_ID_ENV, RUN_ID);
        std::env::set_var(
            guest_contracts::env::CANONICAL_API_URL_ENV,
            &server.base_url,
        );
        std::env::set_var(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token");
        let runtime_dir = guest_contracts::runtime_paths::run_dir_for_home(tmp.path(), RUN_ID)
            .map_err(|error| format!("resolve runtime dir: {error}"))?;
        common::set_run_payload_file_env_for_test(
            &runtime_dir,
            &guest_contracts::env::RunPayload {
                prompt,
                ..guest_contracts::env::RunPayload::default()
            },
        )?;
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
    let mut saw_result = false;
    while !saw_result || preview_by_id.values().all(|text| text != "Hello world!") {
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
                    if data["type"] == "assistant" {
                        assert_eq!(data["message"]["id"], "msg_stream_1");
                        durable_text_id = data["runEventId"].as_str().map(str::to_string);
                        assert!(data.pointer("/message/content/0/runEventId").is_none());
                    }
                    if data["type"] == "result" {
                        saw_result = true;
                    }
                }
                request.respond(200)?;
            }
            other => return Err(format!("unexpected webhook path: {other}").into()),
        }
    }

    let result = tokio::time::timeout(Duration::from_secs(5), execution)
        .await
        .expect("Claude run should finish promptly")??;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    assert!(result.control_error.is_none());

    let durable_id = durable_text_id.expect("durable assistant event should carry runEventId");
    assert_eq!(preview_by_id.len(), 1);
    assert_eq!(
        preview_by_id.get(&durable_id).map(String::as_str),
        Some("Hello world!")
    );
    Ok(())
}
