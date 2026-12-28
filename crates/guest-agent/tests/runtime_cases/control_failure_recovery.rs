//! Control failures must keep their cause through the first recovery completion.

use crate::common;

use guest_contracts::diagnostics::{
    AGENT_EXECUTION_TIMEOUT_EXIT_CODE, CliTerminationReason, FailureDiagnostic, FailureReason,
};
use httpmock::prelude::*;
use serde_json::json;
use std::time::Duration;
use tokio::process::Command;

const RUN_ID: &str = "control-failure-recovery";
const THREAD_ID: &str = "019fac13-2355-74d3-8414-b467fbb80c60";

#[tokio::test]
async fn execution_timeout_preserves_the_resumable_session_before_exit()
-> Result<(), Box<dyn std::error::Error>> {
    let diagnostic = run_until_control_failure(
        200,
        "1",
        AGENT_EXECUTION_TIMEOUT_EXIT_CODE,
        FailureReason::ExecutionTimeout,
    )
    .await?;
    assert_eq!(
        diagnostic.cli_termination.unwrap().reason,
        CliTerminationReason::ExecutionTimeout
    );
    Ok(())
}

#[tokio::test]
async fn exhausted_initial_heartbeat_reaches_completion_and_runner_diagnostics()
-> Result<(), Box<dyn std::error::Error>> {
    let diagnostic =
        run_until_control_failure(502, "60", 1, FailureReason::HeartbeatFailed).await?;
    assert_eq!(
        diagnostic.cli_termination.unwrap().reason,
        CliTerminationReason::HeartbeatError
    );
    let heartbeat = diagnostic.heartbeat.unwrap();
    assert_eq!(heartbeat.failed_cycles.len(), 1);
    let attempts = &heartbeat.failed_cycles[0].attempts;
    assert_eq!(attempts.len(), 3);
    assert!(
        attempts
            .iter()
            .all(|attempt| attempt.http_status == Some(502))
    );
    Ok(())
}

async fn run_until_control_failure(
    heartbeat_status: u16,
    timeout_secs: &str,
    exit_code: i32,
    reason: FailureReason,
) -> Result<FailureDiagnostic, Box<dyn std::error::Error>> {
    common::ensure_canonical_workspace_for_test()?;
    let server = MockServer::start();
    let tmp = tempfile::tempdir()?;
    let home = tmp.path().join("home");
    let runtime_dir = tmp.path().join("runtime");
    std::fs::create_dir_all(&home)?;
    let mock_codex = common::build_and_locate_mock_codex()?;
    let run_payload_file = common::write_run_payload_file_for_test(
        &runtime_dir,
        &guest_contracts::env::RunPayload {
            prompt: "keep working until stopped".to_string(),
            ..guest_contracts::env::RunPayload::default()
        },
    )?;

    let _heartbeat = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/heartbeat")
            .json_body_includes(format!(r#"{{"runId":"{RUN_ID}"}}"#));
        then.status(heartbeat_status)
            .header("Content-Type", "application/json")
            .json_body(json!({}));
    });
    let _events = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/events");
        then.status(200)
            .header("Content-Type", "application/json")
            .json_body(json!({}));
    });

    let complete = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(
                json!({"exitCode": exit_code, "failureReason": reason, "completion": {}})
                    .to_string(),
            );
        then.status(200)
            .header("Content-Type", "application/json")
            .json_body(json!({"success": true, "status": "failed"}));
    });

    let output = common::command_output_with_timeout(
        Command::new(env!("CARGO_BIN_EXE_guest-agent"))
            .env_clear()
            .env("OKOU_TEST_DISABLE_HTTP_RETRY_DELAY", "1")
            .env(
                "PATH",
                std::env::var("PATH")
                    .unwrap_or_else(|_| "/usr/local/bin:/usr/bin:/bin".to_string()),
            )
            .env("SHELL", "/bin/sh")
            .env("HOME", &home)
            .env(
                guest_contracts::env::CANONICAL_API_URL_ENV,
                server.base_url(),
            )
            .env(guest_contracts::env::CANONICAL_API_TOKEN_ENV, "test-token")
            .env(guest_contracts::env::RUN_ID_ENV, RUN_ID)
            .env(
                guest_contracts::env::CANONICAL_SANDBOX_ID_ENV,
                "00000000-0000-4000-8000-000000000abc",
            )
            .env(guest_contracts::env::CLI_AGENT_TYPE_ENV, "codex")
            .env("OKOU_TEST_CODEX_HOME_DIR", home.join(".codex"))
            .env(guest_contracts::env::USE_MOCK_CODEX_ENV, "true")
            .env(
                guest_contracts::env::CANONICAL_MOCK_CODEX_PATH_ENV,
                &mock_codex,
            )
            .env(
                guest_contracts::env::CANONICAL_RESUME_SESSION_ID_ENV,
                THREAD_ID,
            )
            .env(
                "MOCK_CODEX_APP_SERVER_SCENARIO",
                "runtime-turn-started-before-steer",
            )
            .env(
                guest_contracts::env::CANONICAL_AGENT_EXECUTION_TIMEOUT_SECS_ENV,
                timeout_secs,
            )
            .env(
                guest_contracts::env::CANONICAL_POST_RESULT_SIGKILL_GRACE_SECS_ENV,
                "1",
            )
            .env(
                guest_contracts::env::CANONICAL_RUN_PAYLOAD_FILE_ENV,
                &run_payload_file,
            )
            .env(
                guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV,
                &runtime_dir,
            ),
        Duration::from_secs(20),
        "guest-agent did not finish within its finalization budget",
    )
    .await?;

    assert_eq!(
        output.status.code(),
        Some(exit_code),
        "guest-agent output:\nstdout:\n{}\nstderr:\n{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );

    complete.assert_calls_async(1).await;

    let paths = guest_agent::paths::GuestPaths::from_runtime_dir(runtime_dir);
    let report = guest_contracts::failure_report::GuestFailureReport::decode(
        &std::fs::read(paths.failure_report_file())?,
        RUN_ID,
    )
    .ok_or_else(|| std::io::Error::other("missing control failure report"))?;
    let diagnostic = report
        .diagnostic
        .ok_or_else(|| std::io::Error::other("control failure report omitted diagnostic"))?;
    assert_eq!(diagnostic.failure_reason, Some(reason));
    Ok(diagnostic)
}
