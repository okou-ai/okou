//! Heartbeat race coverage for Codex app-server execution.
//!
//! This test lives in its own binary to isolate process env, working directory,
//! and guest runtime path overrides used during setup.

use guest_agent_tests as common;

use guest_agent::error::AgentError;
use guest_contracts::diagnostics::CliTerminationReason;
use std::time::Duration;

#[tokio::test]
async fn codex_app_server_backend_heartbeat_interrupts_hung_turn_start()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock_codex()?;
    let tmp = tempfile::tempdir()?;

    unsafe {
        common::setup_codex_app_server_env(
            &mock,
            tmp.path(),
            common::CodexAppServerEnvConfig {
                run_id: "codex-app-server-backend-heartbeat-test",
                prompt: "drive the app-server backend heartbeat path",
                scenario: Some("hang-on-turn-start"),
                resume_session_id: None,
            },
        )?;
    }
    let runtime = common::guest_runtime_from_process_env()?;
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let ready_file = tmp.path().join(common::MOCK_CODEX_TURN_START_READY_FILE);
    let heartbeat = common::spawn_heartbeat_monitor(async move {
        common::wait_for_file_contains(
            &ready_file,
            common::MOCK_CODEX_TURN_START_READY_EVENT,
            Duration::from_millis(1500),
        )
        .await
        .map_err(|error| AgentError::Execution(error.to_string()))?;
        Err(AgentError::Execution(
            "heartbeat failed during app-server turn/start".to_string(),
        ))
    });

    let result = tokio::time::timeout(
        Duration::from_millis(1500),
        guest_agent::cli::execute_cli_with_controls_for_config_started_at(
            heartbeat,
            runtime.http.clone(),
            guest_agent::cli::CliExecutionControls::new(
                common::active_input_runtime(&runtime)?.into_writer(),
                tokio_util::sync::CancellationToken::new(),
                None,
            ),
            &runtime.config,
            &runtime.paths,
            std::time::Instant::now(),
        ),
    )
    .await
    .expect("execute_cli should return promptly");

    let result = result.expect("heartbeat failure should return a controlled result");
    assert_eq!(result.exit_code, 1);
    let error = result
        .control_error
        .as_ref()
        .expect("heartbeat failure should retain the control error");
    let message = error.to_string();
    assert!(
        message.contains("heartbeat failed during app-server turn/start"),
        "unexpected error: {message}"
    );
    assert_eq!(
        result
            .cli_termination
            .expect("heartbeat failure should attach termination details")
            .reason,
        CliTerminationReason::HeartbeatError
    );
    assert_eq!(
        result
            .heartbeat
            .expect("heartbeat failure should retain HTTP evidence"),
        common::test_heartbeat_failure_diagnostic()
    );

    Ok(())
}
