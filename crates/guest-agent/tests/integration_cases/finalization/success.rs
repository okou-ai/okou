use super::support::*;
use crate::support::*;
use guest_agent::paths::CANONICAL_GUEST_HOME_DIR;
use httpmock::prelude::*;
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use serde_json::json;

const RETAINED_HOME_FIXTURE_ENV: &str = "OKOU_TEST_FINALIZATION_RETAINED_HOME";

#[tokio::test]
async fn other_artifact_and_memory_prepare_conflicts_still_fail_finalization() {
    for name in ["workspace", "memory"] {
        let api = SharedApiMock::new().await;
        let server = api.server();
        let mut runtime = finalization_runtime().unwrap();
        runtime.config.framework = guest_agent::env::Framework::Pi;
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("notes.md"), "Candidate content").unwrap();
        runtime
            .config
            .artifacts
            .push(guest_agent::env::ArtifactEnv {
                name: name.to_string(),
                mount_path: dir.path().to_string_lossy().into_owned(),
                storage_id: "00000000-0000-4000-8000-000000000001".to_string(),
                version_id: "captured-parent".to_string(),
                missing_root_policy: None,
            });
        server.mock(|when, then| {
            when.method(POST).path("/api/webhooks/run/storages/prepare");
            if name == "memory" {
                then.status(409).json_body(json!({
                    "error": {"code": "CONFLICT", "message": "Preparation conflict"},
                }));
            } else {
                then.status(200).json_body(json!({
                    "versionId": "candidate",
                    "existing": true,
                }));
            }
        });
        server.mock(|when, then| {
            when.method(POST).path("/api/webhooks/run/storages/commit");
            then.status(409).json_body(json!({
                "error": {"code": "CONFLICT", "message": "Artifact conflict"},
            }));
        });
        let error = guest_agent::finalization::prepare_finalization_for_runtime(&runtime)
            .await
            .err()
            .expect("preparation and ordinary artifact conflicts must fail finalization");
        assert!(matches!(
            error,
            guest_agent::error::AgentError::HttpStatus { status: 409, .. }
        ));
    }
}

#[tokio::test]
async fn pi_finalization_reports_full_combined_completion_payload() {
    let api = SharedApiMock::new().await;
    let server = api.server();

    let mut runtime = finalization_runtime().unwrap();
    runtime.config.framework = guest_agent::env::Framework::Pi;
    let _files_guard = SessionFinalizationFilesGuard::new();

    let complete = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(
                json!({
                    "runId": "test-run-001",
                    "exitCode": 0,
                    "lastEventSequence": 42,
                    "sandboxId": "00000000-0000-4000-8000-000000000abc",
                    "completion":{}
                })
                .to_string(),
            );
        then.status(200)
            .header("Content-Type", "application/json")
            .json_body(json!({"success": true, "status": "completed"}));
    });

    let finalization = guest_agent::finalization::prepare_finalization_for_runtime(&runtime)
        .await
        .unwrap();
    guest_agent::complete::report_finalization_for_run(
        &runtime,
        0,
        None,
        false,
        Some(42),
        finalization,
    )
    .await
    .unwrap();

    complete.assert_calls_async(1).await;
}

#[tokio::test]
async fn combined_finalization_retries_the_same_payload_after_a_lost_acknowledgement() {
    let _api = SharedApiMock::new().await;
    let server = RawHttpTestServer::spawn(vec![
        RawHttpAction::Disconnect,
        RawHttpAction::Respond(json_response(
            "200 OK",
            r#"{"success":true,"status":"completed"}"#,
        )),
    ])
    .await;
    let mut runtime = finalization_runtime().unwrap();
    runtime.http = guest_agent::http::HttpClient::with_api_config(
        server.url(),
        &runtime.config.api_token,
        &runtime.config.run_id,
        TEST_HTTP_RETRY_DELAY,
    )
    .unwrap();
    runtime.config.framework = guest_agent::env::Framework::Codex;
    let _files_guard = SessionFinalizationFilesGuard::new();
    let home = tempfile::tempdir().unwrap();
    use_test_codex_home(&mut runtime, home.path());

    create_native_finalization(&runtime).await.unwrap();

    let requests = server.assert_finished_with_requests().await;
    let [first, retry] = requests.as_slice() else {
        panic!("expected a completion and one retry");
    };
    for request in [first, retry] {
        assert!(request.starts_with("POST /api/webhooks/run/complete "));
    }
    let body = first.split_once("\r\n\r\n").unwrap().1;
    assert_eq!(retry.split_once("\r\n\r\n").unwrap().1, body);
    let payload: serde_json::Value = serde_json::from_str(body).unwrap();
    assert_eq!(payload["runId"], TEST_RUN_ID);
    assert_eq!(payload["exitCode"], 0);
    assert_eq!(payload["completion"], json!({}));
}

#[tokio::test]
async fn success_finalization_uses_explicit_runtime_with_conflicting_process_env() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tempfile::tempdir_in(CANONICAL_GUEST_HOME_DIR).unwrap();
    let mut command = finalization_child_command(
        "integration_cases::finalization::success::explicit_runtime_with_conflicting_process_env_child",
    )
    .unwrap();
    command
        .env("TMPDIR", tmp.path())
        .env(RETAINED_HOME_FIXTURE_ENV, home.path())
        .env(guest_contracts::env::RUN_ID_ENV, "stale-run")
        .env(
            guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV,
            tmp.path().join("stale-runtime"),
        );
    run_finalization_child(&mut command).await.unwrap();
}

#[tokio::test]
#[ignore = "launched by the parent with conflicting startup environment"]
async fn explicit_runtime_with_conflicting_process_env_child() {
    let api = SharedApiMock::new().await;
    let server = api.server();

    let tmp = tempfile::tempdir().unwrap();
    let runtime_dir = tmp.path().join("captured-runtime");
    let stale_runtime_dir = std::path::PathBuf::from(
        std::env::var_os(guest_contracts::runtime_paths::CANONICAL_GUEST_RUNTIME_DIR_ENV).unwrap(),
    );
    assert_ne!(runtime_dir, stale_runtime_dir);
    assert_eq!(
        std::env::var(guest_contracts::env::RUN_ID_ENV).unwrap(),
        "stale-run"
    );
    let home_dir = std::path::PathBuf::from(std::env::var_os(RETAINED_HOME_FIXTURE_ENV).unwrap());
    let paths = guest_agent::paths::GuestPaths::from_runtime_dir(&runtime_dir);
    let run_payload_file = crate::common::write_run_payload_file_for_test(
        &runtime_dir,
        &guest_contracts::env::RunPayload::default(),
    )
    .unwrap();
    let config = guest_agent::env::GuestConfig::from_raw(guest_agent::env::GuestConfigRaw {
        run_id: "captured-run".to_string(),
        api_url: server.base_url(),
        api_token: "test-token-abc123".to_string(),
        cli_agent_type: "claude-code".to_string(),
        home: Some(home_dir.to_string_lossy().into_owned()),
        test_claude_config_dir: Some(home_dir.join(".claude")),
        run_payload_file: run_payload_file.to_string_lossy().into_owned(),
        guest_runtime_dir: Some(runtime_dir.clone()),
        ..guest_agent::env::GuestConfigRaw::default()
    })
    .unwrap();

    let history = r#"{"type":"system"}"#.to_string() + "\n";
    let history_path = claude_history_path(&home_dir.join(".claude"), "captured-session");
    std::fs::create_dir_all(history_path.parent().unwrap()).unwrap();
    std::fs::write(&history_path, &history).unwrap();

    let runtime = guest_agent::run_context::GuestRuntime {
        config,
        paths,
        http: http_client!(),
        workload_containment: None,
        process_control_endpoint: None,
    };

    let complete_mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(r#"{"runId":"captured-run"}"#)
            .json_body_includes(r#"{"completion":{}}"#);
        then.status(200)
            .header("Content-Type", "application/json")
            .json_body(json!({"success": true, "status": "completed"}));
    });

    let result = guest_agent::finalization::prepare_finalization_for_runtime(&runtime).await;

    let finalization = result.unwrap();
    report_prepared_finalization(&runtime, 0, finalization)
        .await
        .unwrap();
    complete_mock.assert_calls_async(1).await;
    assert_eq!(std::fs::read_to_string(history_path).unwrap(), history);
}
