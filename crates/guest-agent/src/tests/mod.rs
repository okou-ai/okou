use super::*;
use guest_contracts::diagnostics::{
    AGENT_EXECUTION_TIMEOUT_EXIT_CODE, AgentFramework, CliObservedExitDiagnostic,
    CliTerminationDiagnostic, CliTerminationSignal, FailureDetailSource, PromptMetadata,
    SessionHistoryStatus,
};
use guest_telemetry::test_support::SandboxOpsOverrideGuard;
use httpmock::prelude::*;
use serde_json::json;
use std::sync::LazyLock;

#[cfg(target_os = "linux")]
mod disk_failure;

static TEST_STATE_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

#[test]
fn dns_prewarm_target_maps_each_framework() {
    assert_eq!(
        dns_prewarm_target(env::Framework::ClaudeCode),
        Some("api.anthropic.com:443")
    );
    assert_eq!(
        dns_prewarm_target(env::Framework::Codex),
        Some("api.openai.com:443")
    );
    assert_eq!(
        dns_prewarm_target(env::Framework::Antigravity),
        Some("daily-cloudcode-pa.googleapis.com:443")
    );
    assert_eq!(dns_prewarm_target(env::Framework::Pi), None);
}

static COMPLETE_EXECUTION_MOCK_SERVER: LazyLock<MockServer> = LazyLock::new(MockServer::start);
static MAIN_TEST_RUNTIME_ROOT: LazyLock<std::path::PathBuf> = LazyLock::new(|| {
    let timestamp_nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or_default();
    std::env::temp_dir().join(format!(
        "vm0-guest-agent-main-tests-{}-{timestamp_nanos}",
        std::process::id()
    ))
});
fn lock_test_state() -> std::sync::MutexGuard<'static, ()> {
    TEST_STATE_LOCK
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn test_http_client(server: &MockServer) -> HttpClient {
    HttpClient::with_api_config(
        server.base_url(),
        "test-token",
        "test-run-001",
        Duration::ZERO,
    )
    .unwrap()
}

fn test_guest_config(server: &MockServer, prompt: Option<&str>) -> env::GuestConfig {
    env::GuestConfig::from_raw(env::GuestConfigRaw {
        run_id: "main-recovery-finalization".to_string(),
        api_url: server.base_url(),
        api_token: "test-token".to_string(),
        home: Some("/home/vm0".to_string()),
        run_payload_file: write_test_run_payload(prompt)
            .to_string_lossy()
            .into_owned(),
        guest_runtime_dir: Some(test_runtime_dir()),
        ..env::GuestConfigRaw::default()
    })
    .unwrap()
}

fn test_guest_runtime(config: env::GuestConfig, http: HttpClient) -> GuestRuntime {
    GuestRuntime {
        config,
        paths: paths::GuestPaths::from_runtime_dir(test_runtime_dir()),
        http,
        workload_containment: None,
        process_control_endpoint: None,
    }
}

fn test_runtime_dir() -> std::path::PathBuf {
    MAIN_TEST_RUNTIME_ROOT.join("main-recovery-finalization")
}

fn write_test_run_payload(prompt: Option<&str>) -> std::path::PathBuf {
    let dir = test_runtime_dir().join(guest_contracts::env::RUN_PAYLOAD_PRIVATE_DIR_NAME);
    let create_result = std::fs::create_dir_all(&dir);
    assert!(
        create_result.is_ok(),
        "create test run payload dir: {create_result:?}"
    );
    let path = dir.join(guest_contracts::env::RUN_PAYLOAD_FILENAME);
    let payload = guest_contracts::env::RunPayload {
        prompt: prompt.unwrap_or_default().to_string(),
        ..guest_contracts::env::RunPayload::default()
    };
    let bytes_result = serde_json::to_vec(&payload);
    assert!(
        bytes_result.is_ok(),
        "serialize test run payload: {bytes_result:?}"
    );
    let write_result = std::fs::write(&path, bytes_result.unwrap_or_default());
    assert!(
        write_result.is_ok(),
        "write test run payload: {write_result:?}"
    );
    path
}

fn test_guest_paths() -> paths::GuestPaths {
    paths::GuestPaths::from_runtime_dir(test_runtime_dir())
}

fn run_scoped_cleanup_paths(paths: &paths::GuestPaths) -> Vec<String> {
    vec![
        paths.failure_report_file().to_string(),
        paths.sandbox_ops_file().to_string(),
        paths.telemetry_system_log_pos_file().to_string(),
        paths.telemetry_metrics_pos_file().to_string(),
        paths.telemetry_sandbox_ops_pos_file().to_string(),
    ]
}

struct TestRuntimeRootGuard;

impl TestRuntimeRootGuard {
    fn new() -> Self {
        let _ = std::fs::remove_dir_all(&*MAIN_TEST_RUNTIME_ROOT);
        Self
    }
}

impl Drop for TestRuntimeRootGuard {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&*MAIN_TEST_RUNTIME_ROOT);
    }
}

struct SystemLogOverrideGuard {
    _override: guest_telemetry::test_support::SystemLogOverrideGuard,
}

impl SystemLogOverrideGuard {
    fn set(path: &std::path::Path) -> Self {
        Self {
            _override: guest_telemetry::test_support::SystemLogOverrideGuard::set(
                path.to_string_lossy().as_ref(),
            ),
        }
    }
}

#[test]
fn successful_post_result_cleanup_preserves_semantic_success_only_for_narrow_case() {
    let _test_state_guard = lock_test_state();
    let success_result = cli::JsonlResultSummary {
        num_turns: Some(1),
        status: cli::JsonlResultStatus::Success,
        model_request: None,
    };
    let make_result = |jsonl_result: cli::JsonlResultSummary,
                       cleanup_result: cli::JsonlResultSummary,
                       termination_reason: CliTerminationReason| {
        let termination = CliTerminationDiagnostic::new(termination_reason)
            .record_signal(CliTerminationSignal::Sigterm, Some(42), Some(1_000))
            .with_observed_exit_code(143);
        Ok(cli::CliExecutionResult {
            exit_code: 143,
            cli_observed_exit: Some(CliObservedExitDiagnostic::from_signal(libc::SIGTERM)),
            stderr_lines: Vec::new(),
            last_event_sequence: None,
            event_delivery: None,
            heartbeat: None,
            jsonl_result: Some(jsonl_result),
            post_result_cleanup_jsonl_result: Some(cleanup_result),
            failure_diagnostic: None,
            control_error: None,
            cli_termination: Some(termination),
            disk_full_signal: false,
        })
    };
    let successful_cleanup = make_result(
        success_result,
        success_result,
        CliTerminationReason::PostResultReap,
    );

    let server = MockServer::start();
    let mut config = test_guest_config(&server, Some("continue"));
    let mut preserves_success = |framework, result| {
        config.framework = framework;
        failure_diagnostics::select_cli_failure(&config, None, result).is_none()
    };
    assert!(preserves_success(
        env::Framework::ClaudeCode,
        &successful_cleanup
    ));
    assert!(!preserves_success(
        env::Framework::Codex,
        &successful_cleanup
    ));

    let late_error_result_after_successful_cleanup = make_result(
        cli::JsonlResultSummary {
            num_turns: Some(1),
            status: cli::JsonlResultStatus::Error,
            model_request: None,
        },
        success_result,
        CliTerminationReason::PostResultReap,
    );
    assert!(preserves_success(
        env::Framework::ClaudeCode,
        &late_error_result_after_successful_cleanup
    ));

    let error_cleanup = make_result(
        success_result,
        cli::JsonlResultSummary {
            num_turns: Some(1),
            status: cli::JsonlResultStatus::Error,
            model_request: None,
        },
        CliTerminationReason::PostResultReap,
    );
    assert!(!preserves_success(
        env::Framework::ClaudeCode,
        &error_cleanup
    ));

    let stronger_termination = make_result(
        success_result,
        success_result,
        CliTerminationReason::StuckToolWatchdog,
    );
    assert!(!preserves_success(
        env::Framework::ClaudeCode,
        &stronger_termination
    ));
}

#[test]
fn success_finalization_follows_semantic_run_success() {
    assert!(should_finalize_success(0));
    assert!(!should_finalize_success(1));
}

#[test]
fn defer_completion_for_host_classification_matches_eligible_failures_only() {
    let _test_state_guard = lock_test_state();
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    let config = test_guest_config(server, Some("continue"));

    let antigravity_unsupported = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Antigravity,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1)
    .with_failure_reason(FailureReason::UnsupportedModel);
    assert!(should_defer_completion_for_host_classification(
        &config,
        1,
        false,
        Some(&antigravity_unsupported),
        Some("Antigravity reported that the selected model is unavailable"),
    ));
    assert!(!should_defer_completion_for_host_classification(
        &config,
        0,
        false,
        Some(&antigravity_unsupported),
        None,
    ));
    assert!(!should_defer_completion_for_host_classification(
        &config,
        1,
        true,
        Some(&antigravity_unsupported),
        None,
    ));
    assert!(!should_defer_completion_for_host_classification(
        &config,
        1,
        false,
        Some(
            &antigravity_unsupported
                .clone()
                .with_cli_termination(CliTerminationDiagnostic::new(
                    CliTerminationReason::ExecutionTimeout,
                )),
        ),
        None,
    ));
    assert!(!should_defer_completion_for_host_classification(
        &config,
        1,
        false,
        Some(
            &FailureDiagnostic::new(
                FailureClass::CliNonzero,
                AgentFramework::Antigravity,
                PromptMetadata::from_prompt("continue"),
            )
            .with_failure_reason(FailureReason::UsageLimit),
        ),
        None,
    ));

    let codex = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1);
    assert!(should_defer_completion_for_host_classification(
        &config,
        1,
        false,
        Some(&codex),
        Some("workspace routing discovery failed"),
    ));
    assert!(!should_defer_completion_for_host_classification(
        &config,
        1,
        false,
        Some(&codex),
        Some("other error"),
    ));

    let claude = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("continue"),
    );
    assert!(!should_defer_completion_for_host_classification(
        &config,
        1,
        false,
        Some(&claude),
        Some("workspace routing discovery failed"),
    ));

    let mut no_token_config = config.clone();
    no_token_config.api_token.clear();
    assert!(!should_defer_completion_for_host_classification(
        &no_token_config,
        1,
        false,
        Some(&antigravity_unsupported),
        None,
    ));

    let mut no_url_config = config;
    no_url_config.api_url.clear();
    assert!(!should_defer_completion_for_host_classification(
        &no_url_config,
        1,
        false,
        Some(&antigravity_unsupported),
        None,
    ));
}

#[test]
fn final_telemetry_waits_for_background_producers_before_upload() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                let tmp = tempfile::tempdir().unwrap();
                let guest_paths = paths::GuestPaths::from_runtime_dir(tmp.path());
                let system_log_path = Path::new(guest_paths.system_log_file());
                paths::write_private(system_log_path, "").unwrap();
                let _system_log_guard = SystemLogOverrideGuard::set(system_log_path);
                let _sandbox_ops_guard = SandboxOpsOverrideGuard::set(std::path::Path::new(
                    guest_paths.sandbox_ops_file(),
                ));

                let marker = "producer_after_shutdown_before_final_upload";

                let shutdown = CancellationToken::new();
                let producer_shutdown = shutdown.clone();
                let (producer_cancelled_tx, producer_cancelled_rx) = tokio::sync::oneshot::channel();
                let (release_producer_tx, release_producer_rx) = tokio::sync::oneshot::channel();
                let metrics_handle = tokio::spawn(async move {
                    producer_shutdown.cancelled().await;
                    producer_cancelled_tx.send(()).unwrap();
                    release_producer_rx.await.unwrap();
                    record_sandbox_op(marker, Duration::from_millis(1), true, None);
                });
                let (heartbeat_done_tx, heartbeat_done_rx) = tokio::sync::oneshot::channel();
                let heartbeat_handle = tokio::spawn(async move {
                    heartbeat_done_tx.send(()).unwrap();
                });
                let telemetry = Telemetry::spawn_for_paths(&guest_paths, false);

                tokio::time::timeout(Duration::from_secs(5), async {
                    // On this current-thread runtime the sender's task finishes
                    // before we resume. Heartbeat cleanup must not mask the join
                    // under test by providing another pending await first.
                    heartbeat_done_rx.await.unwrap();
                    assert!(heartbeat_handle.is_finished());
                    let finalization = stop_background_and_flush_final_telemetry(
                        shutdown,
                        None,
                        metrics_handle,
                        heartbeat_handle,
                        telemetry,
                    );
                    // Exclude cooperative-budget yields from both explicit polls.
                    let finalization = tokio::task::unconstrained(finalization);
                    tokio::pin!(finalization);
                    assert!(futures_util::poll!(&mut finalization).is_pending());
                    producer_cancelled_rx.await.unwrap();

                    // Poll past already-settled heartbeat cleanup while the
                    // producer is acknowledged but still blocked on release.
                    let finalization_poll = futures_util::poll!(&mut finalization);
                    // This log is synchronously persisted before final_telemetry's
                    // first await, unlike an eventually dispatched HTTP request.
                    let final_upload_log = "Performing final telemetry upload...";
                    assert!(
                        !std::fs::read_to_string(system_log_path)
                            .unwrap()
                            .contains(final_upload_log),
                        "final telemetry started before the producer was released"
                    );
                    assert!(finalization_poll.is_pending());

                    release_producer_tx.send(()).unwrap();
                    finalization.await;
                    assert!(
                        std::fs::read_to_string(system_log_path)
                            .unwrap()
                            .contains(final_upload_log),
                        "completed shutdown must exercise the final-upload log boundary"
                    );
                })
                .await
                .expect(
                    "final telemetry producer shutdown and final upload completion should finish within 5 seconds",
                );

            });
}

#[test]
fn stop_heartbeat_aborts_pending_task_promptly() {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(async {
            let heartbeat_handle = tokio::spawn(async {
                std::future::pending::<()>().await;
            });
            tokio::time::timeout(Duration::from_secs(1), stop_heartbeat(heartbeat_handle))
                .await
                .expect("stop_heartbeat should not wait for the heartbeat loop");
        });
}

#[tokio::test]
async fn stopping_heartbeat_monitor_closes_inflight_request() {
    use tokio::io::AsyncReadExt;

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let http = HttpClient::with_api_config(
        format!("http://{}", listener.local_addr().unwrap()),
        "test-token",
        "heartbeat-monitor-cancel",
        Duration::ZERO,
    )
    .unwrap();
    let (status_tx, status_rx) = tokio::sync::oneshot::channel();
    let monitor = tokio_util::task::AbortOnDropHandle::new(spawn_heartbeat(
        "heartbeat-monitor-cancel".to_string(),
        CancellationToken::new(),
        http,
        heartbeat::HeartbeatOptions::default(),
        status_tx,
    ));

    let (mut peer, _) = tokio::time::timeout(Duration::from_secs(5), listener.accept())
        .await
        .expect("heartbeat should connect to the loopback peer")
        .unwrap();
    let mut first_byte = [0u8; 1];
    tokio::time::timeout(Duration::from_secs(5), peer.read_exact(&mut first_byte))
        .await
        .expect("heartbeat should send request bytes before monitor cancellation")
        .unwrap();
    tokio::time::timeout(Duration::from_secs(5), stop_heartbeat(monitor.detach()))
        .await
        .expect("heartbeat monitor should abort and join");

    // No response is sent: EOF proves the inner request's IO has retired,
    // beyond the outer monitor's completed join. Runtime teardown owns tasks
    // if an assertion fails.
    let mut request = Vec::from(first_byte);
    let closed = tokio::time::timeout(Duration::from_secs(5), peer.read_to_end(&mut request)).await;
    drop(peer);
    closed
        .expect("stopping heartbeat monitor should close its in-flight request")
        .unwrap();
    let request = String::from_utf8(request).unwrap();
    assert!(request.starts_with("POST /api/webhooks/run/heartbeat HTTP/1.1\r\n"));
    assert!(request.ends_with(r#"{"runId":"heartbeat-monitor-cancel"}"#));
    assert!(status_rx.await.is_err());
}

#[test]
fn complete_execution_creates_recovery_finalization_after_cli_failure() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(complete_execution_after_cli_failure_inner(
            200,
            1,
            1,
            "You've hit your usage limit.",
            FailureReason::UsageLimit,
        ));
}

#[test]
fn cancelled_run_uses_the_cancellation_receipt_when_recovery_is_rejected() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(async {
            for (status, acknowledged) in [(500, false), (200, true)] {
                let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
                server.reset_async().await;
                let _runtime_root_guard = TestRuntimeRootGuard::new();
                let runtime = test_guest_runtime(
                    test_guest_config(server, Some("/cancel")),
                    test_http_client(server),
                );
                let recovery = server.mock(|when, then| {
                    when.method(POST)
                        .path("/api/webhooks/run/complete")
                        .json_body_includes(r#"{"exitCode":1,"completion":{}}"#);
                    then.status(400);
                });
                let cancellation = server.mock(|when, then| {
                    when.method(POST)
                        .path("/api/webhooks/run/complete")
                        .json_body(json!({
                            "runId": runtime.config.run_id,
                            "exitCode": 1,
                            "lastEventSequence": 7
                        }));
                    then.status(status);
                });
                let telemetry = Telemetry::spawn_for_paths(&runtime.paths, false);
                let diagnostic = FailureDiagnostic::new(
                    FailureClass::CliNonzero,
                    AgentFramework::ClaudeCode,
                    PromptMetadata::from_prompt("/cancel"),
                )
                .with_cli_termination(CliTerminationDiagnostic::new(
                    CliTerminationReason::UserCancellation,
                ));
                let (exit_code, hints) = complete_execution(
                    1,
                    1,
                    Duration::ZERO,
                    CompletionState {
                        last_event_sequence: Some(7),
                        failure_message: None,
                        disk_evidence: failure_diagnostics::DiskEvidence::None,
                        failure_diagnostic: Some(diagnostic),
                        session_metadata: None,
                    },
                    &telemetry,
                    &runtime,
                )
                .await;
                telemetry.shutdown().await;
                recovery.assert_calls_async(1).await;
                cancellation.assert_calls_async(1).await;
                assert_eq!(exit_code, 1);
                assert!(!hints.memory_published);
                assert_eq!(hints.completion_acknowledged, acknowledged);
            }
        });
}

#[test]
fn complete_execution_keeps_cli_failure_when_recovery_report_fails() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(complete_execution_after_cli_failure_inner(
            500,
            3,
            1,
            "You've hit your usage limit.",
            FailureReason::UsageLimit,
        ));
}

#[test]
fn complete_execution_reports_timeout_reason_with_recovery_finalization() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(complete_execution_after_cli_failure_inner(
            200,
            1,
            AGENT_EXECUTION_TIMEOUT_EXIT_CODE,
            "execution: Agent execution timed out after 7200 seconds",
            FailureReason::ExecutionTimeout,
        ));
}

#[test]
#[cfg(feature = "test-support")]
fn complete_execution_posts_while_a_live_telemetry_reply_is_outstanding() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(async {
            for already_uploading in [false, true] {
                let case = complete_with_pending_telemetry(already_uploading);
                assert!(
                    tokio::time::timeout(Duration::from_secs(5), case).await.is_ok(),
                    "expected live telemetry and completion before the receipt (already_uploading={already_uploading})"
                );
            }
        });
}

#[cfg(feature = "test-support")]
async fn complete_with_pending_telemetry(already_uploading: bool) {
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    server.reset_async().await;
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let runtime = test_guest_runtime(
        test_guest_config(server, Some("/help")),
        test_http_client(server),
    );
    let complete = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(r#"{"exitCode":0,"completion":{}}"#);
        then.status(200)
            .json_body(json!({"success":true,"status":"completed"}));
    });
    let dir = tempfile::tempdir().unwrap();
    let socket = dir.path().join("runner.sock");
    let listener = tokio::net::UnixListener::bind(&socket).unwrap();
    let paths = paths::GuestPaths::from_runtime_dir(dir.path());
    paths::write_private(paths.metrics_log_file(), "{\"cpu\":3}\n").unwrap();
    let telemetry = Telemetry::spawn_for_test(&paths, socket);
    let receive = async {
        let (mut host, _) = listener.accept().await.unwrap();
        let request = runner_rpc_proto::read_request(&mut host).await.unwrap();
        assert_eq!(request.method, "run.telemetry");
        assert_eq!(
            serde_json::from_str::<serde_json::Value>(request.params.get()).unwrap(),
            json!({"metrics":[{"cpu":3}]})
        );
        host
    };
    let finish = complete_execution(
        0,
        0,
        Duration::ZERO,
        CompletionState {
            last_event_sequence: None,
            failure_message: None,
            disk_evidence: failure_diagnostics::DiskEvidence::None,
            failure_diagnostic: None,
            session_metadata: None,
        },
        &telemetry,
        &runtime,
    );
    let (host, (exit_code, _)) = if already_uploading {
        telemetry.flush_if_idle();
        (receive.await, finish.await)
    } else {
        // Only the production completion path can wake the idle uploader.
        tokio::join!(receive, finish)
    };
    assert_eq!(exit_code, 0);
    complete.assert_calls_async(1).await;
    // The peer received the frame but the response was lost. The final pass
    // must finish without opening another socket to repeat that frame.
    drop(host);
    assert!(!telemetry.final_flush_and_shutdown().await.unwrap().uploaded);
}

#[test]
fn complete_execution_keeps_success_when_history_is_unavailable() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(complete_execution_keeps_success_when_history_is_unavailable_inner());
}

#[test]
fn complete_execution_writes_finalization_failure_diagnostic() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(complete_execution_writes_finalization_failure_diagnostic_inner());
}

#[test]
fn complete_execution_treats_combined_report_failure_as_finalization_failure() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(
            complete_execution_treats_combined_report_failure_as_finalization_failure_inner(),
        );
}

#[test]
fn complete_execution_keeps_workload_resource_counters_out_of_messages() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(complete_execution_keeps_workload_resource_counters_out_of_messages_inner());
}

async fn complete_execution_keeps_workload_resource_counters_out_of_messages_inner() {
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let hard_limit = WorkloadResourceLimitDiagnostic {
        memory_max_events: 1_882_956,
        memory_oom_events: 3,
        memory_oom_kill_events: 3,
        memory_oom_group_kill_events: 0,
        pids_max_events: 0,
    };
    let provider_message = "Selected model is at capacity. Please try a different model.";
    let provider_diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::CodexJsonl)
    .with_failure_reason(FailureReason::ProviderOverloaded);

    let (exit_code, error, diagnostic) = complete_after_workload_resource_limit(
        server,
        1,
        provider_message,
        Some(provider_diagnostic),
        hard_limit,
        None,
        None,
    )
    .await;

    assert_eq!(exit_code, 1);
    assert_eq!(error.as_deref(), Some(provider_message));
    let diagnostic = diagnostic.expect("expected classified failure diagnostic");
    assert_eq!(
        diagnostic.failure_reason,
        Some(FailureReason::ProviderOverloaded)
    );
    assert_eq!(diagnostic.workload_resource_limit, Some(hard_limit));

    let generic_message = "Agent exited with code 137";
    let generic_diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(137)
    .with_cli_observed_exit(CliObservedExitDiagnostic::from_signal(libc::SIGKILL))
    .with_failure_detail_source(FailureDetailSource::FallbackExitCode);

    let (exit_code, error, diagnostic) = complete_after_workload_resource_limit(
        server,
        137,
        generic_message,
        Some(generic_diagnostic),
        hard_limit,
        None,
        None,
    )
    .await;

    assert_eq!(exit_code, 137);
    assert_eq!(error.as_deref(), Some(generic_message));
    let diagnostic = diagnostic.expect("expected generic failure diagnostic");
    assert_eq!(diagnostic.failure_reason, None);
    assert_eq!(diagnostic.workload_resource_limit, Some(hard_limit));

    let timeout_message = "Agent execution timed out after 7200 seconds";
    let timeout_termination = CliTerminationDiagnostic::new(CliTerminationReason::ExecutionTimeout);
    let timeout_diagnostic = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(AGENT_EXECUTION_TIMEOUT_EXIT_CODE)
    .with_cli_termination(timeout_termination);

    let (exit_code, error, diagnostic) = complete_after_workload_resource_limit(
        server,
        AGENT_EXECUTION_TIMEOUT_EXIT_CODE,
        timeout_message,
        Some(timeout_diagnostic),
        hard_limit,
        None,
        None,
    )
    .await;

    assert_eq!(exit_code, AGENT_EXECUTION_TIMEOUT_EXIT_CODE);
    assert_eq!(error.as_deref(), Some(timeout_message));
    let diagnostic = diagnostic.expect("expected timeout failure diagnostic");
    assert_eq!(diagnostic.cli_termination, Some(timeout_termination));
    assert_eq!(diagnostic.workload_resource_limit, Some(hard_limit));

    let (exit_code, error, diagnostic) =
        complete_after_workload_resource_limit(server, 0, "", None, hard_limit, None, None).await;

    assert_eq!(exit_code, 0);
    assert_eq!(error, None);
    assert_eq!(diagnostic, None);
}

async fn complete_after_workload_resource_limit(
    server: &MockServer,
    cli_exit_code: i32,
    initial_error_message: &str,
    mut failure_diagnostic: Option<FailureDiagnostic>,
    hard_limit: WorkloadResourceLimitDiagnostic,
    evidence: Option<&guest_contracts::oom_evidence::OomEvidence>,
    session_metadata: Option<&session_metadata::CapturedSessionMetadata>,
) -> (i32, Option<String>, Option<FailureDiagnostic>) {
    let guest_paths = test_guest_paths();
    let cleanup_paths = run_scoped_cleanup_paths(&guest_paths);
    for path in &cleanup_paths {
        let _ = std::fs::remove_file(path);
    }

    let mut config = test_guest_config(server, Some("plain prompt"));
    config.framework = match failure_diagnostic
        .as_ref()
        .map(|diagnostic| diagnostic.framework)
    {
        Some(AgentFramework::Pi) => env::Framework::Pi,
        _ => env::Framework::Codex,
    };
    config.cli_agent_type = config.framework.agent_type().to_string();
    let http = if session_metadata.is_some() {
        test_http_client(server)
    } else {
        HttpClient::new().unwrap()
    };
    let telemetry = Telemetry::spawn_for_paths(&guest_paths, false);
    let runtime = test_guest_runtime(config, http);
    let mut error_message = initial_error_message.to_string();
    apply_workload_resource_limit(&mut failure_diagnostic, hard_limit);
    attribute_cli_oom(
        cli_exit_code,
        &mut error_message,
        failure_diagnostic.as_mut(),
        evidence,
    );
    let (exit_code, _) = complete_execution(
        cli_exit_code,
        cli_exit_code,
        Duration::ZERO,
        CompletionState {
            last_event_sequence: None,
            failure_message: (cli_exit_code != 0).then_some(error_message.as_str()),
            disk_evidence: failure_diagnostics::DiskEvidence::None,
            failure_diagnostic,
            session_metadata,
        },
        &telemetry,
        &runtime,
    )
    .await;
    telemetry.shutdown().await;

    let report_path = std::path::Path::new(guest_paths.failure_report_file());
    let written_report = report_path.exists().then(|| {
        guest_contracts::failure_report::GuestFailureReport::decode(
            &std::fs::read(report_path).unwrap(),
            &runtime.config.run_id,
        )
        .unwrap()
    });
    let written_error = written_report
        .as_ref()
        .and_then(|report| report.error_message.clone());
    let written_diagnostic = written_report.and_then(|report| report.diagnostic);

    for path in cleanup_paths {
        let _ = std::fs::remove_file(path);
    }
    (exit_code, written_error, written_diagnostic)
}

#[test]
fn complete_execution_attributes_proven_codex_child_oom_without_changing_wrapper_exit() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                use guest_contracts::diagnostics::GUEST_MEMORY_OOM_KILLED_ERROR;
                use guest_contracts::oom_evidence::OomEvidence;
                let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
                let _runtime_root_guard = TestRuntimeRootGuard::new();
                let runtime_oom: OomEvidence = serde_json::from_str(include_str!(
                    "../../../guest-contracts/tests/fixtures/runtime-counter-oom.json"
                ))
                .unwrap();
                let tool_oom: OomEvidence = serde_json::from_str(include_str!(
                    "../../../guest-contracts/tests/fixtures/contained-tool-oom.json"
                ))
                .unwrap();
                let mut unproven = runtime_oom.clone();
                unproven.groups[1].local_baseline.oom_kill = None;
                for incident in &mut unproven.incidents {
                    incident.groups[1].local_baseline.oom_kill = None;
                }
                let diagnostic = FailureDiagnostic::new(
                    FailureClass::CliExecutionError,
                    AgentFramework::Codex,
                    PromptMetadata::from_prompt("plain prompt"),
                )
                .with_cli_exit_code(137)
                .with_cli_observed_exit(CliObservedExitDiagnostic::from_signal(libc::SIGKILL));
                let hard_limit = WorkloadResourceLimitDiagnostic {
                    memory_max_events: 0,
                    memory_oom_events: 0,
                    memory_oom_kill_events: 1,
                    memory_oom_group_kill_events: 0,
                    pids_max_events: 0,
                };
                let original = "execution: codex app-server child exited while waiting for initialize: signal: 9 (SIGKILL)";
                let session_metadata = session_metadata::CapturedSessionMetadata::for_test("11111111-1111-4111-8111-111111111111");
                for (evidence, expected, reason) in [
                    (Some(&runtime_oom), GUEST_MEMORY_OOM_KILLED_ERROR, Some(FailureReason::GuestMemoryOomKilled)),
                    (Some(&tool_oom), original, None),
                    (Some(&unproven), original, None),
                    (None, original, None),
                ] {
                    server.reset_async().await;
                    let complete = server.mock(|when, then| {
                        when.method(POST)
                            .path("/api/webhooks/run/complete")
                            .json_body_includes(json!({"exitCode": 1, "failureReason": reason.map_or("unknown", FailureReason::as_str)}).to_string());
                        then.status(200)
                            .json_body(json!({"success": true, "status": "failed"}));
                    });
                    let (exit, error, retained) = complete_after_workload_resource_limit(
                        server,
                        1,
                        original,
                        Some(diagnostic.clone()),
                        hard_limit,
                        evidence,
                        Some(&session_metadata),
                    )
                    .await;
                    assert_eq!(exit, 1);
                    assert_eq!(error.as_deref(), Some(expected));
                    let mut expected_diagnostic = diagnostic.clone().with_workload_resource_limit(hard_limit);
                    expected_diagnostic.failure_reason = reason;
                    assert_eq!(retained, Some(expected_diagnostic));
                    complete.assert_calls(1);
                }
            });
}

#[test]
fn first_completion_classifies_proven_cli_oom_and_preserves_terminal_ownership() {
    let _test_state_guard = lock_test_state();
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(first_completion_classifies_proven_cli_oom_inner());
}

async fn first_completion_classifies_proven_cli_oom_inner() {
    use guest_contracts::diagnostics::GUEST_MEMORY_OOM_KILLED_ERROR;
    use guest_contracts::oom_evidence::OomEvidence;
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let runtime_oom: OomEvidence = serde_json::from_str(include_str!(
        "../../../guest-contracts/tests/fixtures/runtime-counter-oom.json"
    ))
    .unwrap();
    let tool_oom: OomEvidence = serde_json::from_str(include_str!(
        "../../../guest-contracts/tests/fixtures/contained-tool-oom.json"
    ))
    .unwrap();
    let natural = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Pi,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(137)
    .with_cli_observed_exit(CliObservedExitDiagnostic::from_signal(libc::SIGKILL))
    .with_failure_detail_source(FailureDetailSource::Stderr);
    let mut explicit_exit = natural.clone();
    explicit_exit.cli_observed_exit = Some(CliObservedExitDiagnostic::from_exit_code(137));
    let hard_limit = WorkloadResourceLimitDiagnostic {
        memory_max_events: 0,
        memory_oom_events: 0,
        memory_oom_kill_events: 1,
        memory_oom_group_kill_events: 0,
        pids_max_events: 0,
    };
    let session_metadata =
        session_metadata::CapturedSessionMetadata::for_test("11111111-1111-4111-8111-111111111111");
    for (diagnostic, evidence, reason) in [
        (
            natural.clone(),
            Some(&runtime_oom),
            Some(FailureReason::GuestMemoryOomKilled),
        ),
        (natural.clone(), Some(&tool_oom), None),
        (natural.clone(), None, None),
        (explicit_exit, Some(&runtime_oom), None),
        (
            natural
                .clone()
                .with_failure_reason(FailureReason::ProviderOverloaded),
            Some(&runtime_oom),
            Some(FailureReason::ProviderOverloaded),
        ),
        (
            natural
                .clone()
                .with_cli_termination(CliTerminationDiagnostic::new(
                    CliTerminationReason::ExecutionTimeout,
                )),
            Some(&runtime_oom),
            None,
        ),
        (
            natural.with_cli_termination(CliTerminationDiagnostic::new(
                CliTerminationReason::UserCancellation,
            )),
            Some(&runtime_oom),
            None,
        ),
    ] {
        server.reset_async().await;
        let cancelled = diagnostic
            .cli_termination
            .as_ref()
            .is_some_and(|termination| {
                termination.reason == CliTerminationReason::UserCancellation
            });
        let complete = server.mock(|when, then| {
            let when = when
                .method(POST)
                .path("/api/webhooks/run/complete")
                .json_body_includes(json!({"exitCode":137}).to_string());
            if !cancelled {
                when.json_body_includes(
                    json!({"failureReason":reason.map_or("unknown", FailureReason::as_str)})
                        .to_string(),
                );
            }
            then.status(200)
                .json_body(json!({"success":true,"status":"failed"}));
        });
        let (exit, error, retained) = complete_after_workload_resource_limit(
            server,
            137,
            "selected stderr tail",
            Some(diagnostic),
            hard_limit,
            evidence,
            Some(&session_metadata),
        )
        .await;
        assert_eq!(exit, 137);
        assert_eq!(
            error.as_deref(),
            Some(if reason == Some(FailureReason::GuestMemoryOomKilled) {
                GUEST_MEMORY_OOM_KILLED_ERROR
            } else {
                "selected stderr tail"
            })
        );
        assert_eq!(retained.unwrap().failure_reason, reason);
        complete.assert_calls(1);
    }
}

async fn complete_execution_writes_finalization_failure_diagnostic_inner() {
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    server.reset_async().await;
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let guest_paths = test_guest_paths();

    let cleanup_paths = run_scoped_cleanup_paths(&guest_paths);
    for path in &cleanup_paths {
        let _ = std::fs::remove_file(path);
    }

    let mut config = test_guest_config(server, Some("/finalization-failure"));
    config.artifacts.push(env::ArtifactEnv {
        name: "workspace".into(),
        mount_path: test_runtime_dir()
            .join("missing-mount")
            .to_string_lossy()
            .into_owned(),
        storage_id: "workspace-storage".into(),
        version_id: "parent".into(),
        missing_root_policy: None,
    });
    let http = test_http_client(server);
    let telemetry = Telemetry::spawn_for_paths(&guest_paths, false);
    let runtime = test_guest_runtime(config, http.clone());
    let (exit_code, _) = complete_execution(
        0,
        0,
        Duration::ZERO,
        CompletionState {
            last_event_sequence: None,
            failure_message: None,
            disk_evidence: failure_diagnostics::DiskEvidence::None,
            failure_diagnostic: None,
            session_metadata: None,
        },
        &telemetry,
        &runtime,
    )
    .await;
    telemetry.shutdown().await;

    assert_eq!(exit_code, 1);
    let report = guest_contracts::failure_report::GuestFailureReport::decode(
        &std::fs::read(guest_paths.failure_report_file()).unwrap(),
        &runtime.config.run_id,
    )
    .unwrap();
    let error = report.error_message.unwrap();
    assert!(error.contains("Finalization failed"), "got: {error}");
    let diagnostic = report.diagnostic.unwrap();
    assert_eq!(diagnostic.failure_class, FailureClass::FinalizationFailed);
    assert_eq!(diagnostic.cli_exit_code, Some(0));
    assert_eq!(
        diagnostic.session_history_status,
        SessionHistoryStatus::Missing
    );
    for path in cleanup_paths {
        let _ = std::fs::remove_file(path);
    }
}

async fn complete_execution_treats_combined_report_failure_as_finalization_failure_inner() {
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    server.reset_async().await;
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let guest_paths = test_guest_paths();

    let cleanup_paths = run_scoped_cleanup_paths(&guest_paths);
    for path in &cleanup_paths {
        let _ = std::fs::remove_file(path);
    }

    let complete_mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(r#"{"exitCode":0,"completion":{}}"#);
        then.status(500).body("private response details");
    });

    let config = test_guest_config(server, Some("/combined-finalization-failure"));
    let http = test_http_client(server);
    let telemetry = Telemetry::spawn_for_paths(&guest_paths, false);
    let runtime = test_guest_runtime(config, http);
    let session_metadata =
        session_metadata::CapturedSessionMetadata::for_test("combined-failure-session");
    let (exit_code, hints) = complete_execution(
        0,
        0,
        Duration::ZERO,
        CompletionState {
            last_event_sequence: None,
            failure_message: None,
            disk_evidence: failure_diagnostics::DiskEvidence::None,
            failure_diagnostic: None,
            session_metadata: Some(&session_metadata),
        },
        &telemetry,
        &runtime,
    )
    .await;
    telemetry.shutdown().await;

    assert_eq!(exit_code, 1);
    assert!(!hints.completion_acknowledged);
    complete_mock.assert_calls_async(3).await;
    let report = guest_contracts::failure_report::GuestFailureReport::decode(
        &std::fs::read(guest_paths.failure_report_file()).unwrap(),
        &runtime.config.run_id,
    )
    .unwrap();
    let error = report.error_message.unwrap();
    assert_eq!(
        error,
        format!(
            "Finalization failed: http: POST failed after 3 attempts to {}/api/webhooks/run/complete (last attempt: HTTP 500)",
            server.base_url()
        )
    );
    let diagnostic = report.diagnostic.unwrap();
    assert_eq!(diagnostic.failure_class, FailureClass::FinalizationFailed);
    assert_eq!(diagnostic.cli_exit_code, Some(0));

    for path in cleanup_paths {
        let _ = std::fs::remove_file(path);
    }
}

async fn complete_execution_keeps_success_when_history_is_unavailable_inner() {
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    server.reset_async().await;
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let guest_paths = test_guest_paths();

    let cleanup_paths = run_scoped_cleanup_paths(&guest_paths);
    for path in &cleanup_paths {
        let _ = std::fs::remove_file(path);
    }

    let complete_mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(r#"{"exitCode":0,"completion":{}}"#);
        then.status(200)
            .header("Content-Type", "application/json")
            .json_body(json!({"success": true, "status": "completed"}));
    });

    let config = test_guest_config(server, Some("/help"));
    let http = test_http_client(server);
    let telemetry = Telemetry::spawn_for_paths(&guest_paths, false);
    let runtime = test_guest_runtime(config, http.clone());
    let (exit_code, hints) = complete_execution(
        0,
        0,
        Duration::ZERO,
        CompletionState {
            last_event_sequence: None,
            failure_message: None,
            disk_evidence: failure_diagnostics::DiskEvidence::None,
            failure_diagnostic: None,
            session_metadata: None,
        },
        &telemetry,
        &runtime,
    )
    .await;
    telemetry.shutdown().await;

    assert_eq!(exit_code, 0);
    assert!(!hints.memory_published);
    assert!(hints.completion_acknowledged);
    assert_eq!(complete_mock.calls_async().await, 1);

    for path in cleanup_paths {
        let _ = std::fs::remove_file(path);
    }
}

async fn complete_execution_after_cli_failure_inner(
    completion_status: u16,
    expected_completion_calls: usize,
    failure_exit_code: i32,
    failure_message: &str,
    failure_reason: FailureReason,
) {
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    server.reset_async().await;
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let guest_paths = test_guest_paths();

    let cleanup_paths = run_scoped_cleanup_paths(&guest_paths);
    for path in &cleanup_paths {
        let _ = std::fs::remove_file(path);
    }

    let dir = tempfile::tempdir().unwrap();
    let session_id = "recovery-session-from-main";
    let config_dir = dir.path().join("claude-config");
    let history_path = config_dir
        .join("projects")
        .join("-home-user-workspace")
        .join(format!("{session_id}.jsonl"));
    let history = r#"{"type":"system"}"#.to_string() + "\n" + r#"{"type":"assistant"}"# + "\n";
    std::fs::create_dir_all(history_path.parent().unwrap()).unwrap();
    std::fs::write(&history_path, &history).unwrap();
    let session_metadata = session_metadata::CapturedSessionMetadata::for_test(session_id);

    let complete_mock = server.mock(|when, then| {
        when.method(POST)
            .path("/api/webhooks/run/complete")
            .json_body_includes(
                serde_json::json!({
                    "exitCode": failure_exit_code,
                    "failureReason": failure_reason.as_str(),
                    "completion":{}
                })
                .to_string(),
            );
        then.status(completion_status)
            .header("Content-Type", "application/json")
            .json_body(json!({"success": true, "status": "failed"}));
    });

    let config = test_guest_config(server, Some("plain prompt"));
    let http = test_http_client(server);
    let telemetry = Telemetry::spawn_for_paths(&guest_paths, false);
    let runtime = test_guest_runtime(config, http.clone());
    let failure_diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("plain prompt"),
    )
    .with_cli_exit_code(failure_exit_code)
    .with_failure_reason(failure_reason)
    .with_session_history_status(SessionHistoryStatus::Present);
    let (exit_code, _) = complete_execution(
        failure_exit_code,
        failure_exit_code,
        Duration::ZERO,
        CompletionState {
            last_event_sequence: None,
            failure_message: Some(failure_message),
            disk_evidence: failure_diagnostics::DiskEvidence::None,
            failure_diagnostic: Some(failure_diagnostic.clone()),
            session_metadata: Some(&session_metadata),
        },
        &telemetry,
        &runtime,
    )
    .await;
    telemetry.shutdown().await;

    assert_eq!(exit_code, failure_exit_code);
    let report = guest_contracts::failure_report::GuestFailureReport::decode(
        &std::fs::read(guest_paths.failure_report_file()).unwrap(),
        &runtime.config.run_id,
    )
    .unwrap();
    assert_eq!(report.error_message.as_deref(), Some(failure_message));
    assert_eq!(report.diagnostic, Some(failure_diagnostic));

    complete_mock
        .assert_calls_async(expected_completion_calls)
        .await;

    for path in cleanup_paths {
        let _ = std::fs::remove_file(path);
    }
}
