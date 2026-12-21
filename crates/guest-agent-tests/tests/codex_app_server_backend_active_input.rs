//! Active-input success coverage for Codex app-server execution.
//!
//! This test lives in its own binary to isolate process env, working directory,
//! and guest runtime path overrides used during setup.

use guest_agent_tests as common;

use guest_agent::active_input::{ActiveInputControlOutcome, ActiveInputRuntime};
use guest_agent::http::HttpClient;
use httpmock::prelude::*;
use serde_json::{Value, json};
use std::time::Duration;

const RUN_ID: &str = "codex-app-server-backend-active-input-test";
const EVENT_ID: &str = "6bd71939-58df-48f2-81d4-468da3c788a5";

#[tokio::test(flavor = "multi_thread", worker_threads = 1)]
async fn codex_app_server_backend_steers_active_input_into_active_turn()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    for inner_voice in [false, true] {
        check_delivery(&mock, inner_voice).await?;
    }
    Ok(())
}

async fn check_delivery(
    mock: &std::path::Path,
    inner_voice: bool,
) -> Result<(), Box<dyn std::error::Error>> {
    let tmp = tempfile::tempdir()?;
    let server = MockServer::start();

    unsafe {
        common::setup_codex_app_server_env(
            mock,
            tmp.path(),
            common::CodexAppServerEnvConfig {
                run_id: RUN_ID,
                prompt: "drive the app-server backend with active input",
                scenario: Some("runtime-turn-started-before-steer"),
                resume_session_id: None,
            },
        )?;
    }
    let runtime = common::guest_runtime_from_process_env()?;
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);

    let steered = server.mock(|when, then| {
        when.method(POST)
            .path(format!(
                "/api/runners/runs/{RUN_ID}/steerable-inputs/{EVENT_ID}/steered"
            ))
            .header("Authorization", "Bearer test-token")
            .json_body(json!({}));
        then.status(200)
            .header("Content-Type", "application/json")
            .json_body(json!({ "outcome": "steered" }));
    });
    let active_input = ActiveInputRuntime::new(
        &runtime.config.run_id,
        &runtime.config.prompt,
        HttpClient::with_api_config(server.base_url(), "test-token", RUN_ID, Duration::ZERO)?,
    );
    let controller = active_input.controller();
    // Only the server-provided origin can turn this text into a whisper.
    let text = "Okou Inner Voice. Available credits are running low.";
    let user_payload = guest_contracts::active_input::encode_active_input(EVENT_ID, text)?;
    let payload = if inner_voice {
        guest_contracts::active_input::encode_inner_voice(EVENT_ID, text)?
    } else {
        user_payload.clone()
    };
    assert_eq!(
        controller.handle_control_payload(&payload),
        ActiveInputControlOutcome::Accepted
    );
    assert_eq!(
        controller.handle_control_payload(&payload),
        ActiveInputControlOutcome::Accepted,
        "the same delivery must not create a second steer"
    );

    if inner_voice {
        assert!(matches!(
            controller.handle_control_payload(&user_payload),
            ActiveInputControlOutcome::Rejected { .. }
        ));
    }

    let cli_result = tokio::time::timeout(
        Duration::from_secs(5),
        common::execute_cli_with_active_input_for_runtime(
            &runtime,
            common::spawn_dummy_heartbeat(),
            active_input.into_writer(),
        ),
    )
    .await??;

    assert_eq!(cli_result.exit_code, common::CLEAN_EXIT);
    assert!(cli_result.failure_diagnostic.is_none());
    steered.assert_calls(1);

    let input_events = common::read_codex_session_history_events_for_runtime(&runtime)?
        .into_iter()
        .filter(|event| event.get("type").and_then(Value::as_str) == Some("mock.app_server.input"))
        .collect::<Vec<_>>();
    let [initial, steered] = input_events.as_slice() else {
        return Err(format!(
            "expected one initial input and one steer, got {}",
            input_events.len()
        )
        .into());
    };
    assert_eq!(initial.get("kind"), Some(&json!("initial")));
    assert_eq!(
        initial.get("text"),
        Some(&json!("drive the app-server backend with active input"))
    );
    assert_eq!(steered.get("kind"), Some(&json!("steered")));
    assert_eq!(steered.get("text"), Some(&json!(text)));
    let client_id = steered.get("turn_request_client_user_message_id");
    if inner_voice {
        assert!(client_id.is_none_or(Value::is_null));
    } else {
        assert_eq!(client_id, Some(&json!(EVENT_ID)));
    }
    Ok(())
}
