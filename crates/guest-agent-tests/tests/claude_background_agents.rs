//! Exercise Claude's user result and post-result cleanup with the live publisher disabled.

use guest_agent::cli::JsonlResultStatus::{Error, Success};
use guest_agent::failure_diagnostics::select_cli_failure;
use guest_agent_tests as common;
use guest_contracts::diagnostics::CliTerminationReason;
use serde_json::json;
use std::time::Duration;

#[tokio::test]
async fn background_agents_preserve_the_user_result_and_wait_for_idle_within_the_cap()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    unsafe {
        common::setup_env(&mock, tmp.path(), "@ECHO-HANG@", 1, 1)?;
        std::env::set_var(
            guest_contracts::env::CANONICAL_POST_RESULT_TOTAL_CAP_SECS_ENV,
            "4",
        );
    }
    let mut runtime = common::guest_runtime_from_process_env()?;
    let agents = json!({"type":"system","subtype":"background_tasks_changed",
        "tasks":[{"task_type":"local_agent","task_id":"a"}]});
    let other = json!({"type":"system","subtype":"background_tasks_changed",
        "tasks":[{"task_type":"local_bash"},{"task_type":"local_agent","ambient":true}]});
    let empty = json!({"type":"system","subtype":"background_tasks_changed","tasks":[]});
    let idle = json!({"type":"system","subtype":"session_state_changed","state":"idle"});
    let result = json!({"type":"result","subtype":"success","num_turns":2});
    let failure = json!({"type":"result","subtype":"success","is_error":true,
        "result":"Parent request failed","num_turns":2});
    let follow_up = json!({"type":"result","origin":{"kind":"task-notification"},
        "subtype":"success","num_turns":1});

    let files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    // Claude can exit zero after a successful notification turn even though
    // the user command failed. Keep both the failure and the raw exit.
    runtime.config.prompt = format!("@ECHO@\n{agents}\n{failure}\n{empty}\n{follow_up}\n{idle}");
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

    let mut offset = 0;
    for (events, trigger, status) in [
        (vec![&agents, &result], "total_cap", Success),
        // Claude can report the parent idle while a background agent is still running.
        (vec![&agents, &result, &idle], "total_cap", Success),
        // The parent can still be processing a notification after the last agent exits.
        (vec![&agents, &result, &empty], "total_cap", Success),
        (
            vec![&agents, &result, &idle, &empty, &follow_up, &idle],
            "quiet_timeout",
            Success,
        ),
        (
            vec![&agents, &result, &empty, &follow_up, &idle],
            "quiet_timeout",
            Success,
        ),
        (
            vec![&agents, &empty, &idle, &result],
            "quiet_timeout",
            Success,
        ),
        (vec![&other, &result], "quiet_timeout", Success),
        (vec![&agents, &failure], "quiet_timeout", Error),
    ] {
        let home = tempfile::tempdir_in(tmp.path())?;
        runtime.config.home_dir = home.path().to_string_lossy().into_owned();
        runtime.config.prompt = format!(
            "@ECHO-HANG@\n{}",
            events
                .iter()
                .map(ToString::to_string)
                .collect::<Vec<_>>()
                .join("\n")
        );
        let fences = common::mock_stdout_fence_file(home.path());
        let checkpoint = common::VirtualTimeCheckpoint::new(
            &fences,
            common::MOCK_ECHO_OUTPUT_CONSUMED_EVENT,
            if trigger == "total_cap" {
                runtime.config.post_result_total_cap
            } else {
                runtime.config.post_result_sigterm_grace
            },
        );
        let outcome = tokio::time::timeout(
            Duration::from_secs(8),
            common::execute_with_virtual_time_checkpoints(
                common::execute_cli_for_runtime(&runtime, common::spawn_dummy_heartbeat()),
                &[checkpoint],
            ),
        )
        .await
        .expect("the post-result reaper should stop the hung CLI")??;
        assert_eq!(outcome.exit_code, common::SIGTERM_EXIT);
        assert_eq!(
            outcome.cli_termination.as_ref().unwrap().reason,
            CliTerminationReason::PostResultReap
        );
        let original = outcome.post_result_cleanup_jsonl_result.unwrap();
        assert_eq!(original.num_turns, Some(2));
        assert_eq!(outcome.jsonl_result, Some(original));
        assert_eq!(original.status, status);
        assert_eq!(
            select_cli_failure(&runtime.config, None, &Ok(outcome)).is_some(),
            status == Error
        );
        let ops = std::fs::read_to_string(files.sandbox_ops_file())?;
        assert!(
            ops.get(offset..)
                .unwrap()
                .contains(&format!("trigger={trigger}")),
            "{events:?}: {ops}"
        );
        offset = ops.len();
    }
    Ok(())
}
