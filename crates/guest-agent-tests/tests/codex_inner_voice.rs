//! Isolated process environment for a real Guest to mock app-server round trip.
use guest_agent::http::HttpClient;
use guest_agent_tests as common;
use httpmock::prelude::*;
use serde_json::json;
use std::time::Duration;

#[tokio::test]
async fn passive_discoveries_complete_with_one_codex_prompt()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let home = tempfile::tempdir()?;
    let run_id = "codex-inner-voice";
    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            home.path(),
            common::CodexAppServerEnvConfig {
                run_id,
                prompt: "Read a release",
                scenario: Some("runtime-turn-complete"),
                resume_session_id: None,
            },
        )?;
    }
    let mut runtime = common::guest_runtime_from_process_env()?;
    let _files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let server = MockServer::start();
    let hint = "Connected skills that may help: github.";
    let selector = server.mock(|when, then| {
        when.method(POST)
            .path("/api/runs/current/inner-voice/connectors")
            .header("Authorization", "Bearer test-token")
            .json_body(json!({}));
        then.status(200).json_body(json!({ "prompt": hint }));
    });
    let suggestions = server.mock(|when, then| {
        when.method(POST)
            .path("/api/runs/current/inner-voice/suggestions")
            .header("Authorization", "Bearer test-token")
            .json_body(json!({}));
        then.status(200)
            .json_body(json!({ "prompt": "Check For You." }));
    });
    let declarations = server.mock(|when, then| {
        when.method(POST).path_includes("steerable-inputs");
        then.status(200);
    });
    server.mock(|when, then| {
        when.method(POST).path_includes("/api/webhooks/");
        then.status(200);
    });
    runtime
        .config
        .feature_flags
        .insert("onDemandConnectorSkills".into(), true);
    runtime
        .config
        .feature_flags
        .insert("forYouInnerVoice".into(), true);
    runtime.http =
        HttpClient::with_api_config(server.base_url(), "test-token", run_id, Duration::ZERO)?;
    let result = tokio::time::timeout(
        Duration::from_secs(5),
        common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
    )
    .await??;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    selector.assert_calls(1);
    suggestions.assert_calls(1);
    declarations.assert_calls(0);
    let inputs = common::read_codex_session_history_events_for_runtime(&runtime)?
        .into_iter()
        .filter(|event| event["type"] == "mock.app_server.input")
        .collect::<Vec<_>>();
    assert_eq!(inputs.len(), 1);
    assert_eq!(inputs[0]["text"], "Read a release");
    Ok(())
}
