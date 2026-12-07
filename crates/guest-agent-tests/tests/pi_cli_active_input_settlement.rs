//! Real Pi pipe and execution-deadline outcomes with a steer in flight.

use guest_agent_tests as common;

use std::os::unix::fs::PermissionsExt;
use std::path::PathBuf;
use std::time::{Duration, Instant};

use guest_agent::active_input::{ActiveInputControlOutcome, ActiveInputRuntime};
use guest_agent::cli::{
    CliExecutionControls, CliExecutionResult, JsonlResultStatus,
    execute_cli_with_controls_for_config_started_at,
};
use guest_agent::env::{GuestConfig, GuestConfigRaw};
use guest_agent::error::AgentError;
use guest_agent::http::HttpClient;
use guest_agent::paths::GuestPaths;
use guest_contracts::diagnostics::{CliTerminationReason, CliTerminationSignal};
use tokio_util::sync::CancellationToken;

type TestError = Box<dyn std::error::Error>;

const SESSION_ID: &str = "11111111-1111-4111-8111-111111111146";
const EVENT_ID: &str = "22222222-2222-4222-8222-222222222146";
const EXECUTION_TIMEOUT: Duration = Duration::from_secs(5);

const PI_PEER: &str = r#"#!/bin/sh
set -eu
printf '%s\n' "$$" > "$PI_CHILD_PID_PATH"
IFS= read -r state_command
case "$state_command" in
  *'"type":"get_state"'*) ;;
  *) exit 21 ;;
esac
printf '%s\n' "{\"id\":\"${OKOU_RUN_ID}:pi:get-state\",\"type\":\"response\",\"command\":\"get_state\",\"success\":true,\"data\":{\"sessionId\":\"11111111-1111-4111-8111-111111111146\",\"sessionFile\":\"/home/user/.pi/agent/sessions/--home-user-workspace--/session.jsonl\"}}"
IFS= read -r prompt_command
case "$prompt_command" in
  *'"type":"prompt"'*) ;;
  *) exit 22 ;;
esac
printf '%s\n' "{\"id\":\"${OKOU_RUN_ID}:pi:initial-prompt\",\"type\":\"response\",\"command\":\"prompt\",\"success\":true}"
IFS= read -r steer_command
case "$steer_command" in
  *'"id":"22222222-2222-4222-8222-222222222146"'*'"type":"steer"'*) ;;
  *) exit 23 ;;
esac
printf '%s\n' 'steer-read' > "$PI_CHECKPOINT_PATH"
case "$PI_STEER_OUTCOME" in
  disconnect) exit 2 ;;
  timeout) exec sleep 60 ;;
  settled) ;;
  *) exit 24 ;;
esac
printf '%s\n' '{"id":"22222222-2222-4222-8222-222222222146","type":"response","command":"steer","success":true}' '{"type":"message_end","message":{"role":"assistant","content":[{"type":"text","text":"completed steer"}],"stopReason":"stop","usage":{}}}' '{"type":"agent_settled"}'
if IFS= read -r unexpected; then
  exit 25
fi
printf '%s\n' 'stdin-eof' >> "$PI_CHECKPOINT_PATH"
exec sleep 60
"#;

struct SteerFixture {
    _home: tempfile::TempDir,
    config: GuestConfig,
    paths: GuestPaths,
    http: HttpClient,
    server: common::RecordingServer,
    checkpoint_path: PathBuf,
    child_pid_path: PathBuf,
}

impl SteerFixture {
    async fn new(run_id: &str, outcome: &str) -> Result<Self, TestError> {
        common::ensure_canonical_workspace_for_test()?;
        let home = tempfile::tempdir()?;
        let okou = home.path().join("okou");
        std::fs::write(&okou, PI_PEER)?;
        std::fs::set_permissions(&okou, std::fs::Permissions::from_mode(0o700))?;
        let checkpoint_path = home.path().join("pi-checkpoints");
        let child_pid_path = home.path().join("pi-child.pid");
        let paths = GuestPaths::from_home(home.path(), run_id)?;
        let payload_path = common::write_run_payload_file_for_test(
            paths.runtime_dir(),
            &guest_contracts::env::RunPayload {
                prompt: "begin a Pi turn".into(),
                pi_launch_config: r#"{"schemaVersion":2}"#.into(),
                pi_model_config: "{}".into(),
                pi_session_id: SESSION_ID.into(),
                ..Default::default()
            },
        )?;
        let server = common::RecordingServer::start(200, Duration::ZERO).await?;
        let mut config = GuestConfig::from_raw(GuestConfigRaw {
            run_id: run_id.into(),
            api_url: server.base_url.clone(),
            api_token: "test-token".into(),
            sandbox_id: "00000000-0000-4000-8000-000000000abc".into(),
            cli_agent_type: "pi".into(),
            test_pi_cli_path: Some(okou.to_string_lossy().into_owned()),
            home: Some(home.path().to_string_lossy().into_owned()),
            guest_runtime_dir: Some(paths.runtime_dir().into()),
            run_payload_file: payload_path.to_string_lossy().into_owned(),
            agent_execution_timeout_secs: EXECUTION_TIMEOUT.as_secs().to_string(),
            post_result_sigterm_grace_secs: "60".into(),
            ..Default::default()
        })?;
        config.user_env.extend([
            ("PI_STEER_OUTCOME".into(), outcome.into()),
            (
                "PI_CHECKPOINT_PATH".into(),
                checkpoint_path.to_string_lossy().into_owned(),
            ),
            (
                "PI_CHILD_PID_PATH".into(),
                child_pid_path.to_string_lossy().into_owned(),
            ),
        ]);
        let http = HttpClient::for_config(&config)?;
        Ok(Self {
            _home: home,
            config,
            paths,
            http,
            server,
            checkpoint_path,
            child_pid_path,
        })
    }

    fn execute(
        &self,
    ) -> Result<impl Future<Output = Result<CliExecutionResult, AgentError>>, TestError> {
        let input =
            ActiveInputRuntime::new(&self.config.run_id, &self.config.prompt, self.http.clone());
        let payload =
            guest_contracts::active_input::encode_active_input(EVENT_ID, "finish this turn")?;
        assert_eq!(
            input.controller().handle_control_payload(&payload),
            ActiveInputControlOutcome::Accepted
        );
        Ok(execute_cli_with_controls_for_config_started_at(
            common::spawn_dummy_heartbeat(),
            self.http.clone(),
            CliExecutionControls::new(input.into_writer(), CancellationToken::new(), None),
            &self.config,
            &self.paths,
            Instant::now(),
        ))
    }

    async fn execute_at_deadline(&self, after: &str) -> Result<CliExecutionResult, TestError> {
        let checkpoints = [common::VirtualTimeCheckpoint::new(
            self.checkpoint_path
                .to_str()
                .ok_or("non-UTF-8 checkpoint path")?,
            after,
            EXECUTION_TIMEOUT,
        )];
        let result = tokio::time::timeout(
            Duration::from_secs(10),
            common::execute_with_virtual_time_checkpoints(self.execute()?, &checkpoints),
        )
        .await??;
        Ok(result?)
    }

    fn assert_reaped(&self) -> Result<(), TestError> {
        let pid = std::fs::read_to_string(&self.child_pid_path)?
            .trim()
            .parse::<u32>()?;
        assert!(
            !std::path::Path::new(&format!("/proc/{pid}")).exists(),
            "Pi child must be reaped before execution returns"
        );
        Ok(())
    }

    fn steered_declarations(&self) -> Result<usize, TestError> {
        let path = format!(
            "/api/runners/runs/{}/steerable-inputs/{EVENT_ID}/steered",
            self.config.run_id
        );
        Ok(self
            .server
            .requests()?
            .iter()
            .filter(|request| request.path == path)
            .count())
    }
}

#[tokio::test]
async fn pi_disconnect_settles_an_unacknowledged_steer() -> Result<(), TestError> {
    let fixture = SteerFixture::new("00000000-0000-4000-8000-000000000147", "disconnect").await?;
    let error = tokio::time::timeout(Duration::from_secs(3), fixture.execute()?)
        .await
        .expect("Pi must settle before the 5s sink-quiescence timeout")
        .expect_err("unacknowledged steer after child exit must fail execution");
    assert_eq!(
        std::fs::read_to_string(&fixture.checkpoint_path)?,
        "steer-read\n"
    );
    assert!(
        error
            .to_string()
            .contains("Pi RPC stdout closed before the command was acknowledged"),
        "{error}"
    );
    assert!(error.warrants_disk_probe(), "{error}");
    assert_eq!(fixture.steered_declarations()?, 0);
    Ok(())
}

#[tokio::test]
async fn pi_settled_steer_preserves_cleanup_at_execution_deadline() -> Result<(), TestError> {
    let fixture = SteerFixture::new("00000000-0000-4000-8000-000000000146", "settled").await?;
    let result = fixture.execute_at_deadline("stdin-eof").await?;
    assert!(
        result.control_error.is_none(),
        "completed execution must retain its result: {:?}",
        result.control_error
    );
    assert_eq!(
        result.jsonl_result.as_ref().map(|result| result.status),
        Some(JsonlResultStatus::Success)
    );
    assert_eq!(
        result
            .post_result_cleanup_jsonl_result
            .as_ref()
            .map(|result| result.status),
        Some(JsonlResultStatus::Success)
    );
    let termination = result
        .cli_termination
        .ok_or("missing post-result termination")?;
    assert_eq!(termination.reason, CliTerminationReason::PostResultReap);
    assert_eq!(termination.signal_sent, Some(CliTerminationSignal::Sigterm));
    fixture.assert_reaped()?;
    assert_eq!(fixture.steered_declarations()?, 1);
    Ok(())
}

#[tokio::test]
async fn pi_execution_timeout_wins_over_pipe_close_during_steer() -> Result<(), TestError> {
    let fixture = SteerFixture::new("00000000-0000-4000-8000-000000000148", "timeout").await?;
    // The peer has read the steer and is blocked before sending any response.
    // Reaping the child closes the response channel while the writer waits.
    let result = fixture.execute_at_deadline("steer-read").await?;
    let termination = result
        .cli_termination
        .ok_or("missing timeout termination")?;
    assert_eq!(termination.reason, CliTerminationReason::ExecutionTimeout);
    assert_eq!(termination.signal_sent, Some(CliTerminationSignal::Sigterm));
    let error = result
        .control_error
        .ok_or("missing timeout control error")?;
    assert!(
        error
            .to_string()
            .contains("Agent execution timed out after 5 seconds"),
        "{error}"
    );
    assert!(!error.warrants_disk_probe());
    fixture.assert_reaped()?;
    assert_eq!(fixture.steered_declarations()?, 0);
    Ok(())
}
