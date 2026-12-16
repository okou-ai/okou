//! Codex recovery completion with a retained native session.

use crate::common;

use httpmock::prelude::*;
use serde_json::json;
use std::path::PathBuf;
use std::time::Duration;

type TestResult<T = ()> = Result<T, Box<dyn std::error::Error>>;

struct CodexResumeFixture {
    home: tempfile::TempDir,
    run_id: String,
    runtime_dir: PathBuf,
    paths: guest_agent::paths::GuestPaths,
}

impl CodexResumeFixture {
    fn new() -> TestResult<Self> {
        let home = tempfile::Builder::new()
            .prefix("codex-resume-home-")
            .tempdir()?;
        let run_id = "codex-resume-test".to_string();
        let runtime_dir = home
            .path()
            .join(".vm0")
            .join("guest-agent")
            .join("runs")
            .join(&run_id);
        let paths = guest_agent::paths::GuestPaths::from_runtime_dir(&runtime_dir);

        Ok(Self {
            home,
            run_id,
            runtime_dir,
            paths,
        })
    }

    fn paths(&self) -> &guest_agent::paths::GuestPaths {
        &self.paths
    }

    fn codex_home(&self) -> PathBuf {
        self.home.path().join("codex-home")
    }

    fn config(&self, api_url: &str, api_token: &str) -> TestResult<guest_agent::env::GuestConfig> {
        let run_payload_file = common::write_run_payload_file_for_test(
            &self.runtime_dir,
            &guest_contracts::env::RunPayload {
                prompt: "test prompt".to_string(),
                ..guest_contracts::env::RunPayload::default()
            },
        )
        .map_err(std::io::Error::other)?;
        let mut config =
            guest_agent::env::GuestConfig::from_raw(guest_agent::env::GuestConfigRaw {
                run_id: self.run_id.clone(),
                api_url: api_url.to_string(),
                api_token: api_token.to_string(),
                sandbox_id: "00000000-0000-4000-8000-000000000abc".to_string(),
                cli_agent_type: "codex".to_string(),
                home: Some(self.home.path().to_string_lossy().into_owned()),
                run_payload_file: run_payload_file.to_string_lossy().into_owned(),
                guest_runtime_dir: Some(self.runtime_dir.clone()),
                ..Default::default()
            })
            .map_err(std::io::Error::other)?;
        config.codex_home_dir = self.codex_home().to_string_lossy().into_owned();
        Ok(config)
    }

    fn write_codex_session_file(&self, thread_id: &str, history: &str) -> TestResult {
        let id_no_dashes = thread_id.replace('-', "");
        let path = self
            .codex_home()
            .join("sessions")
            .join("2026")
            .join("06")
            .join("18")
            .join(format!("rollout-2026-06-18T10-00-00-{id_no_dashes}.jsonl"));
        let parent = path.parent().ok_or_else(|| {
            std::io::Error::other(format!("session path has no parent: {}", path.display()))
        })?;
        std::fs::create_dir_all(parent)?;
        std::fs::write(&path, history)?;
        Ok(())
    }
}

fn finalization_http_client(
    server: &MockServer,
) -> Result<guest_agent::http::HttpClient, guest_agent::error::AgentError> {
    guest_agent::http::HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        "test-run-001",
        Duration::ZERO,
    )
}

#[test]
fn recovery_finalization_resolves_history_from_codex_sessions_root() -> TestResult {
    let fixture = CodexResumeFixture::new()?;
    let thread_id = "0193abcd-ef01-7234-89ab-cdef01234567";
    let history = r#"{"type":"thread.started"}"#.to_string() + "\n";
    fixture.write_codex_session_file(thread_id, &history)?;

    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let server = MockServer::start();

    let complete_mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(format!(
                r#"{{"exitCode":1,"completion":{{"cliAgentSessionId":"{thread_id}"}}}}"#
            ));
        then.status(200)
            .header("Content-Type", "application/json")
            .json_body(json!({"success": true, "status": "failed"}));
    });

    let config = fixture.config(&server.base_url(), "test-token")?;
    let http = finalization_http_client(&server)?;
    let guest_runtime = guest_agent::run_context::GuestRuntime {
        config,
        paths: fixture.paths().clone(),
        http,
        workload_containment: None,
        process_control_endpoint: None,
    };
    let session_metadata =
        guest_agent::session_metadata::CapturedSessionMetadata::for_test(thread_id);
    runtime.block_on(async {
        let finalization = guest_agent::finalization::prepare_recovery_finalization_for_runtime(
            &guest_runtime,
            &session_metadata,
        )
        .await?;
        guest_agent::complete::report_finalization_for_run(
            &guest_runtime,
            1,
            None,
            false,
            None,
            finalization,
        )
        .await
    })?;

    complete_mock.assert_calls(1);
    Ok(())
}
