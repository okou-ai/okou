//! A subscription reminder must reach an active turn even if it never calls a tool.
use guest_agent::http::HttpClient;
use guest_agent_tests as common;
use httpmock::prelude::*;
use serde_json::json;
use std::path::Path;
use std::time::Duration;

#[tokio::test]
async fn low_subscription_steers_codex_without_a_user_message_or_chat_event()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let home = tempfile::tempdir()?;
    let run_id = "codex-subscription-usage";
    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            home.path(),
            common::CodexAppServerEnvConfig {
                run_id,
                prompt: "Review a release",
                scenario: Some("runtime-turn-started-before-steer"),
                resume_session_id: None,
            },
        )?;
    }
    let mut runtime = common::guest_runtime_from_process_env()?;
    let _files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let server = MockServer::start();
    let hint = "Okou Inner Voice. Wrap up now.";
    let reminder = server.mock(|when, then| {
        when.method(POST)
            .path("/api/runs/current/inner-voice/subscription-usage")
            .header("Authorization", "Bearer test-token")
            .json_body(json!({}));
        then.status(200).json_body(json!({ "prompt": hint }));
    });
    let declarations = server.mock(|when, then| {
        when.method(POST).path_includes("steerable-inputs");
        then.status(200);
    });
    for source in ["connectors", "suggestions"] {
        server.mock(|when, then| {
            when.method(POST)
                .path(format!("/api/runs/current/inner-voice/{source}"));
            then.status(200).json_body(json!({ "prompt": null }));
        });
    }
    server.mock(|when, then| {
        when.method(POST).path_includes("/api/webhooks/");
        then.status(200);
    });
    runtime.http =
        HttpClient::with_api_config(server.base_url(), "test-token", run_id, Duration::ZERO)?;
    runtime
        .config
        .feature_flags
        .insert("subscriptionUsageReminder".into(), true);
    let ready = Path::new(&runtime.config.codex_home_dir)
        .join(common::MOCK_CODEX_SESSION_HISTORY_READY_FILE);
    let period = Duration::from_secs(300);
    let checkpoints = [common::VirtualTimeCheckpoint::new(
        ready.to_str().ok_or("invalid readiness path")?,
        common::MOCK_CODEX_SESSION_HISTORY_READY_EVENT,
        period,
    )];
    let result = tokio::time::timeout(
        period + Duration::from_secs(5),
        common::execute_with_virtual_time_checkpoints(
            common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
            &checkpoints,
        ),
    )
    .await???;
    assert_eq!(result.exit_code, common::CLEAN_EXIT);
    reminder.assert_calls(1);
    declarations.assert_calls(0);
    let steers = common::read_codex_session_history_events_for_runtime(&runtime)?
        .into_iter()
        .filter(|event| event["kind"] == "steered")
        .collect::<Vec<_>>();
    assert_eq!(steers.len(), 1);
    assert_eq!(steers[0]["text"], hint);
    assert!(steers[0]["turn_request_client_user_message_id"].is_null());
    Ok(())
}
