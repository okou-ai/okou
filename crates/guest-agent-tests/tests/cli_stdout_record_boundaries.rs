//! Accepted Claude Code stdout records at the exact line limit, with CRLF
//! termination, and at EOF without a terminator complete cleanly through the
//! production execution entry point.

use guest_agent_tests as common;

use std::time::Duration;

#[tokio::test]
async fn accepted_stdout_record_boundaries_complete_cleanly()
-> Result<(), Box<dyn std::error::Error>> {
    let mock = common::build_and_locate_mock()?;
    let tmp = tempfile::tempdir()?;
    unsafe {
        common::setup_env(&mock, tmp.path(), "@stdout-record-boundaries", 3, 1)?;
    }

    let runtime = common::guest_runtime_from_process_env()?;
    let _run_files = common::RunFilesGuard::new_for_paths(&runtime.paths);
    let masker = guest_agent::masker::SecretMasker::from_raw("");
    let execution = tokio::time::timeout(
        Duration::from_secs(10),
        common::execute_cli_for_runtime(&runtime, &masker, common::spawn_dummy_heartbeat()),
    )
    .await
    .expect("accepted stdout boundary records should complete promptly")?;

    assert_eq!(execution.exit_code, common::CLEAN_EXIT);
    assert!(execution.control_error.is_none());
    assert!(execution.cli_termination.is_none());
    assert_eq!(execution.last_event_sequence, None);

    Ok(())
}
