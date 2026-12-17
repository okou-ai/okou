//! A successful notification can leave Claude with a clean exit after a failed user command.

use guest_agent::failure_diagnostics::select_cli_failure;
use guest_agent_tests as common;
use serde_json::json;
use std::time::Duration;

#[tokio::test]
async fn failed_user_command_survives_a_successful_notification_and_clean_exit()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    let failure = json!({"type":"result","subtype":"success","is_error":true,
        "result":"Parent request failed","num_turns":2});
    let follow_up = json!({"type":"result","origin":{"kind":"task-notification"},
        "subtype":"success","num_turns":1});

    let prompt = format!("@ECHO@\n{failure}\n{follow_up}");
    unsafe {
        common::setup_env(&mock, tmp.path(), &prompt, 1, 1)?;
    }
    let runtime = common::guest_runtime_from_process_env()?;
    let _files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let outcome = tokio::time::timeout(
        Duration::from_secs(8),
        common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
    )
    .await??;
    let selected = select_cli_failure(&runtime.config, None, &Ok(outcome))
        .expect("a successful notification must not mask the failed user command");
    assert_eq!(selected.exit_code, 1);
    assert_eq!(selected.message, "Parent request failed");
    assert_eq!(
        selected.diagnostic.cli_observed_exit.unwrap().exit_code,
        Some(0)
    );
    Ok(())
}
