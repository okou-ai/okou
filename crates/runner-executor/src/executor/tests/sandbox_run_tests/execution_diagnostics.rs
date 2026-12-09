use super::*;
use crate::executor::tests::support::{test_executor_config_with_http, test_executor_http_client};
use crate::executor::{SandboxReuseDisposition, SandboxReuseRejection, SandboxReuseTerminal};
use guest_contracts::diagnostics::{
    EventDeliveryDiagnostic, EventDeliveryFailedBatchDiagnostic, EventDeliveryResponseState,
    HttpAttemptFailureKind, HttpCompletedAttemptDiagnostic, WorkloadResourceLimitDiagnostic,
};
use tracing_test_support::{
    capture_current_thread_events as capture_async_events, find_captured_event,
};

#[tokio::test]
async fn execute_inner_appends_stream_overflow_marker() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut exit = ProcessExit::new(1, 0, Vec::new(), Vec::new());
    exit.stream_overflowed = true;
    overrides.push_wait_process_exit(exit);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let system_stream_log_path = config.log_paths.system_stream_log(ctx.run_id);

    let (exit_code, error_msg) = run_new_sandbox_status(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    assert_eq!(exit_code, 0);
    assert!(error_msg.is_none());
    let system_stream_log = tokio::fs::read(&system_stream_log_path).await.unwrap();
    assert_eq!(system_stream_log, STDOUT_STREAM_OVERFLOW_MARKER);
}

#[tokio::test]
async fn execute_inner_appends_stream_limit_marker() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_start_process_stdout_chunks(vec![ProcessOutputChunk {
        bytes: b"partial stdout".to_vec(),
        truncated: true,
    }]);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let system_stream_log_path = config.log_paths.system_stream_log(ctx.run_id);

    let (exit_code, error_msg) = run_new_sandbox_status(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    assert_eq!(exit_code, 0);
    assert!(error_msg.is_none());
    let system_stream_log = tokio::fs::read(&system_stream_log_path).await.unwrap();
    let mut expected = b"partial stdout\n".to_vec();
    expected.extend_from_slice(STDOUT_STREAM_LIMIT_MARKER);
    assert_eq!(system_stream_log, expected);
}

#[tokio::test]
async fn execute_prepared_marks_stdout_incomplete_when_process_cancel_send_fails() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let wait_gate = MockLifecycleGate::new();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(wait_gate.clone());
    overrides.set_keep_stdout_sender_open(true);
    overrides.push_start_process_stdout_chunks(vec![ProcessOutputChunk {
        bytes: b"partial stdout".to_vec(),
        truncated: true,
    }]);
    overrides.push_process_cancel_error("cancel write failed");
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let ctx = minimal_context();
    let source_ip = sandbox.source_ip().to_string();
    let mut telemetry = test_telemetry(&config, &ctx);
    let network_log_session = register_proxy(&config, &ctx, &source_ip, &mut telemetry)
        .await
        .unwrap();
    let system_stream_log_path = config.log_paths.system_stream_log(ctx.run_id);
    let cancel = tokio_util::sync::CancellationToken::new();
    let run_cancel = cancel.clone();
    let run_task = tokio::spawn(async move {
        execute_prepared_sandbox_run_with_process_cancel_timeouts(
            PreparedSandboxRun {
                sandbox,
                source_ip,
                network_log_session,
                prepared_guest_runtime: None,
            },
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                prev_storage: None,
            },
            &mut telemetry,
            PreparedRunInputs::new(
                RunControls::new(run_cancel, None),
                prepare_run_payload_for_run(&ctx).unwrap(),
            ),
            ProcessCancelTimeouts {
                write: Duration::from_secs(1),
                terminal_grace: Duration::ZERO,
                cooperative_grace: Duration::ZERO,
            },
        )
        .await
    });
    wait_gate
        .wait_entered(1, Duration::from_secs(5))
        .await
        .expect("run should enter process wait before cancellation");
    cancel.cancel();

    let outcome = tokio::time::timeout(Duration::from_secs(5), run_task)
        .await
        .expect("cancel-send failure must not wait for stdout sender drop")
        .unwrap();

    assert_eq!(outcome.exit_code(), EXIT_SIGKILL);
    assert_eq!(overrides.process_cancel_calls().len(), 1);
    let stream_log = tokio::fs::read(&system_stream_log_path).await.unwrap();
    let mut expected = b"partial stdout\n".to_vec();
    expected.extend_from_slice(STDOUT_STREAM_LIMIT_MARKER);
    expected.extend_from_slice(STDOUT_STREAM_INCOMPLETE_MARKER);
    assert_eq!(stream_log, expected);
}

#[tokio::test]
async fn execute_prepared_marks_stdout_incomplete_when_terminal_grace_expires() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let wait_gate = MockLifecycleGate::new();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(wait_gate.clone());
    overrides.set_process_cancel_releases_wait_gate(false);
    overrides.set_keep_stdout_sender_open(true);
    overrides.push_start_process_stdout_chunks(vec![ProcessOutputChunk {
        bytes: b"partial stdout".to_vec(),
        truncated: true,
    }]);
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let ctx = minimal_context();
    let source_ip = sandbox.source_ip().to_string();
    let mut telemetry = test_telemetry(&config, &ctx);
    let network_log_session = register_proxy(&config, &ctx, &source_ip, &mut telemetry)
        .await
        .unwrap();
    let system_stream_log_path = config.log_paths.system_stream_log(ctx.run_id);
    let cancel = tokio_util::sync::CancellationToken::new();
    let run_cancel = cancel.clone();
    let run_task = tokio::spawn(async move {
        execute_prepared_sandbox_run_with_process_cancel_timeouts(
            PreparedSandboxRun {
                sandbox,
                source_ip,
                network_log_session,
                prepared_guest_runtime: None,
            },
            &ctx,
            &config,
            RunStart {
                sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
                restore_guest_state: false,
                reuse_result: SandboxReuseResult::PoolMiss,
                home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
                prev_storage: None,
            },
            &mut telemetry,
            PreparedRunInputs::new(
                RunControls::new(run_cancel, None),
                prepare_run_payload_for_run(&ctx).unwrap(),
            ),
            ProcessCancelTimeouts {
                write: Duration::from_secs(1),
                terminal_grace: Duration::ZERO,
                cooperative_grace: Duration::ZERO,
            },
        )
        .await
    });
    wait_gate
        .wait_entered(1, Duration::from_secs(5))
        .await
        .expect("run should enter process wait before cancellation");
    cancel.cancel();

    let outcome = tokio::time::timeout(Duration::from_secs(5), run_task)
        .await
        .expect("terminal-grace expiry must not wait for stdout sender drop")
        .unwrap();

    assert_eq!(outcome.exit_code(), EXIT_SIGKILL);
    assert_eq!(overrides.process_cancel_calls().len(), 1);
    let stream_log = tokio::fs::read(&system_stream_log_path).await.unwrap();
    let mut expected = b"partial stdout\n".to_vec();
    expected.extend_from_slice(STDOUT_STREAM_LIMIT_MARKER);
    expected.extend_from_slice(STDOUT_STREAM_INCOMPLETE_MARKER);
    assert_eq!(stream_log, expected);
}

#[tokio::test]
async fn execute_inner_preserves_raw_sigkill_with_unrelated_kernel_tail() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_start_process_stdout_chunks(vec![ProcessOutputChunk {
        bytes: b"partial stdout".to_vec(),
        truncated: true,
    }]);
    overrides.push_wait_process_exit(ProcessExit::new(1, EXIT_SIGKILL, Vec::new(), Vec::new()));
    overrides.add_exec_matcher(sandbox_mock::ExecMatcher {
        pattern: "dmesg".to_string(),
        exit_code: 0,
        stdout: b"Out of memory: Killed process 1234".to_vec(),
        stderr: Vec::new(),
    });
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let system_stream_log_path = config.log_paths.system_stream_log(ctx.run_id);

    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected signal failure");
    assert_eq!(outcome.exit_code(), EXIT_SIGKILL);
    assert_eq!(failure.error.as_str(), "Agent exited with code 137");
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Eligible(SandboxReuseTerminal::NonzeroExit),
    );
    assert!(failure.resource_diagnostics.is_none());
    let system_stream_log = tokio::fs::read(&system_stream_log_path).await.unwrap();
    let mut expected = b"partial stdout\n".to_vec();
    expected.extend_from_slice(STDOUT_STREAM_LIMIT_MARKER);
    assert_eq!(system_stream_log, expected);
}

#[tokio::test]
async fn execute_inner_preserves_workload_oom_diagnostic_and_exit_code() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, EXIT_SIGKILL, Vec::new(), Vec::new()));
    let workload_resource_limit = WorkloadResourceLimitDiagnostic {
        memory_max_events: 3,
        memory_oom_events: 2,
        memory_oom_kill_events: 1,
        memory_oom_group_kill_events: 0,
        pids_max_events: 0,
    };
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("consume memory"),
    )
    .with_cli_exit_code(EXIT_SIGKILL)
    .with_cli_observed_exit(CliObservedExitDiagnostic::from_signal(libc::SIGKILL))
    .with_failure_detail_source(FailureDetailSource::FallbackExitCode)
    .with_workload_resource_limit(workload_resource_limit);
    overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
    let guest_error = "Process killed by signal 9; workload resource limit reached";
    overrides.push_read_file_result(Ok(Some(guest_error.as_bytes().to_vec())));
    overrides.add_exec_matcher(sandbox_mock::ExecMatcher {
        pattern: "dmesg".to_string(),
        exit_code: 0,
        stdout: b"Out of memory: Killed process 1234".to_vec(),
        stderr: Vec::new(),
    });
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));

    let outcome = run_new_sandbox_outcome(&factory, &minimal_context(), &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected workload failure");
    assert_eq!(failure.exit_code, EXIT_SIGKILL);
    assert_eq!(failure.error, guest_error);
    assert_eq!(failure.diagnostic, Some(diagnostic));
    assert!(failure.resource_diagnostics.is_none());
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Eligible(SandboxReuseTerminal::NonzeroExit),
    );
    assert!(
        overrides
            .exec_calls()
            .iter()
            .all(|call| !call.cmd.contains("dmesg") && !call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_preserves_system_stream_log_after_nonzero_exit_guest_copy() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_start_process_stdout_chunks(vec![ProcessOutputChunk {
        bytes: b"bootstrap diagnostic\n".to_vec(),
        truncated: false,
    }]);
    overrides.push_wait_process_exit(ProcessExit::new(1, 126, Vec::new(), Vec::new()));
    overrides.push_copy_file_result(Ok(b"guest system log\n".to_vec()));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let ctx = minimal_context();
    let source_ip = sandbox.source_ip().to_string();
    let mut telemetry = test_telemetry(&config, &ctx);
    let network_log_session = register_proxy(&config, &ctx, &source_ip, &mut telemetry)
        .await
        .unwrap();
    let system_log_path = config.log_paths.system_log(ctx.run_id);
    let system_stream_log_path = config.log_paths.system_stream_log(ctx.run_id);

    let (outcome, events) = capture_async_events(execute_prepared_sandbox_run(
        PreparedSandboxRun {
            sandbox,
            source_ip,
            network_log_session,
            prepared_guest_runtime: None,
        },
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::new(tokio_util::sync::CancellationToken::new(), None),
            prepare_run_payload_for_run(&ctx).unwrap(),
        ),
    ))
    .await;

    assert_eq!(outcome.exit_code(), 126);
    assert_eq!(outcome.error(), Some("Agent exited with code 126"));
    assert!(outcome.sandbox.is_some());
    assert_proxy_registry_empty(dir.path()).await;
    let system_log = tokio::fs::read(&system_log_path).await.unwrap();
    assert_eq!(system_log, b"guest system log\n");
    let system_stream_log = tokio::fs::read(&system_stream_log_path).await.unwrap();
    assert_eq!(system_stream_log, b"bootstrap diagnostic\n");
    for message in [
        "agent bootstrap abnormal exit diagnostics",
        "agent abnormal exit env diagnostics",
        "agent abnormal exit in-vm diagnostics",
    ] {
        assert_eq!(captured_event(&events, message).level, tracing::Level::WARN);
    }
    let bootstrap_event = captured_event(&events, "agent bootstrap abnormal exit diagnostics");
    assert_eq!(
        bootstrap_event
            .fields
            .get("stdout_stream_bytes")
            .map(String::as_str),
        Some("21")
    );
}

#[tokio::test(flavor = "current_thread")]
async fn execute_prepared_sandbox_run_logs_discovered_guest_session_id() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let raw_session_id = "sess-sensitive-first-run-17975";
    overrides.push_wait_process_exit(ProcessExit::new(1, 0, Vec::new(), Vec::new()));
    overrides.push_read_file_result(Ok(None));
    overrides.push_read_file_result(Ok(Some(raw_session_id.as_bytes().to_vec())));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let ctx = minimal_context();
    let source_ip = sandbox.source_ip().to_string();
    let mut telemetry = test_telemetry(&config, &ctx);
    let network_log_session = register_proxy(&config, &ctx, &source_ip, &mut telemetry)
        .await
        .unwrap();

    let (outcome, events) = capture_async_events(execute_prepared_sandbox_run(
        PreparedSandboxRun {
            sandbox,
            source_ip,
            network_log_session,
            prepared_guest_runtime: None,
        },
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::new(tokio_util::sync::CancellationToken::new(), None),
            prepare_run_payload_for_run(&ctx).unwrap(),
        ),
    ))
    .await;

    assert_eq!(outcome.exit_code(), 0);
    assert_eq!(
        outcome.discovered_cli_agent_session_id.as_deref(),
        Some(raw_session_id)
    );
    let event = captured_event(&events, "read guest CLI agent session ID after execution");
    assert_eq!(
        event.fields.get("session_id").map(String::as_str),
        Some(raw_session_id)
    );
}

#[tokio::test(flavor = "current_thread")]
async fn execute_prepared_sandbox_run_discovers_guest_session_id_after_nonzero_exit() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let raw_session_id = "sess-failed-first-run";
    overrides.push_wait_process_exit(ProcessExit::new(1, 7, Vec::new(), Vec::new()));
    overrides.push_read_file_result(Ok(None));
    overrides.push_read_file_result(Ok(None));
    overrides.push_read_file_result(Ok(Some(raw_session_id.as_bytes().to_vec())));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let ctx = minimal_context();
    let source_ip = sandbox.source_ip().to_string();
    let mut telemetry = test_telemetry(&config, &ctx);
    let network_log_session = register_proxy(&config, &ctx, &source_ip, &mut telemetry)
        .await
        .unwrap();

    let (outcome, events) = capture_async_events(execute_prepared_sandbox_run(
        PreparedSandboxRun {
            sandbox,
            source_ip,
            network_log_session,
            prepared_guest_runtime: None,
        },
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::new(tokio_util::sync::CancellationToken::new(), None),
            prepare_run_payload_for_run(&ctx).unwrap(),
        ),
    ))
    .await;

    assert_eq!(outcome.exit_code(), 7);
    assert_eq!(
        outcome.home_reuse_result,
        Some(runner_types::types::HomeReuseResult::NotConfigured),
    );
    assert_eq!(outcome.error(), Some("Agent exited with code 7"));
    assert_eq!(
        outcome.discovered_cli_agent_session_id.as_deref(),
        Some(raw_session_id)
    );
    let event = captured_event(&events, "read guest CLI agent session ID after execution");
    assert_eq!(
        event.fields.get("session_id").map(String::as_str),
        Some(raw_session_id)
    );
}

#[tokio::test(flavor = "current_thread")]
async fn execute_prepared_sandbox_run_canonicalizes_codex_discovered_cli_agent_session_id() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let raw_session_id = "019E9154C30470F0ADDE36EFB1BE1701";
    let canonical_session_id = "019e9154-c304-70f0-adde-36efb1be1701";
    overrides.push_wait_process_exit(ProcessExit::new(1, 0, Vec::new(), Vec::new()));
    overrides.push_read_file_result(Ok(None));
    overrides.push_read_file_result(Ok(Some(raw_session_id.as_bytes().to_vec())));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut ctx = minimal_context();
    ctx.cli_agent_type = "codex".into();
    let source_ip = sandbox.source_ip().to_string();
    let mut telemetry = test_telemetry(&config, &ctx);
    let network_log_session = register_proxy(&config, &ctx, &source_ip, &mut telemetry)
        .await
        .unwrap();

    let (outcome, events) = capture_async_events(execute_prepared_sandbox_run(
        PreparedSandboxRun {
            sandbox,
            source_ip,
            network_log_session,
            prepared_guest_runtime: None,
        },
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::new(tokio_util::sync::CancellationToken::new(), None),
            prepare_run_payload_for_run(&ctx).unwrap(),
        ),
    ))
    .await;

    assert_eq!(outcome.exit_code(), 0);
    assert_eq!(
        outcome.discovered_cli_agent_session_id.as_deref(),
        Some(canonical_session_id)
    );
    let event = captured_event(&events, "read guest CLI agent session ID after execution");
    assert_eq!(
        event.fields.get("session_id").map(String::as_str),
        Some(canonical_session_id)
    );
}

#[tokio::test(flavor = "current_thread")]
async fn execute_prepared_sandbox_run_ignores_non_uuid_codex_discovered_cli_agent_session_id() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let raw_session_id = "codex-safe-but-not-uuid";
    overrides.push_wait_process_exit(ProcessExit::new(1, 0, Vec::new(), Vec::new()));
    overrides.push_read_file_result(Ok(None));
    overrides.push_read_file_result(Ok(Some(raw_session_id.as_bytes().to_vec())));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut ctx = minimal_context();
    ctx.cli_agent_type = "codex".into();
    let source_ip = sandbox.source_ip().to_string();
    let mut telemetry = test_telemetry(&config, &ctx);
    let network_log_session = register_proxy(&config, &ctx, &source_ip, &mut telemetry)
        .await
        .unwrap();

    let (outcome, events) = capture_async_events(execute_prepared_sandbox_run(
        PreparedSandboxRun {
            sandbox,
            source_ip,
            network_log_session,
            prepared_guest_runtime: None,
        },
        &ctx,
        &config,
        RunStart {
            sandbox_startup_path: runner_types::types::SandboxStartupPath::Cold,
            restore_guest_state: false,
            reuse_result: SandboxReuseResult::PoolMiss,
            home_reuse_result: runner_types::types::HomeReuseResult::NotConfigured,
            prev_storage: None,
        },
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::new(tokio_util::sync::CancellationToken::new(), None),
            prepare_run_payload_for_run(&ctx).unwrap(),
        ),
    ))
    .await;

    assert_eq!(outcome.exit_code(), 0);
    assert!(outcome.discovered_cli_agent_session_id.is_none());
    let event = captured_event(&events, "ignoring invalid guest session ID for framework");
    assert_eq!(
        event.fields.get("framework").map(String::as_str),
        Some("codex")
    );
    assert_eq!(
        event.fields.get("session_id").map(String::as_str),
        Some(raw_session_id)
    );
}

#[tokio::test]
async fn execute_inner_marks_stdout_incomplete_on_wait_process_error() {
    // Simulate wait_process timeout: stdout channel stays open (sender held
    // alive by MockSandbox), wait_process returns error.
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::with_wait_process_error(
        "wait timeout",
    ));
    overrides.push_start_process_stdout_chunks(vec![ProcessOutputChunk {
        bytes: b"wait error stdout".to_vec(),
        truncated: false,
    }]);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let system_stream_log_path = config.log_paths.system_stream_log(ctx.run_id);
    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    assert_eq!(outcome.exit_code(), 124);
    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(failure.exit_code, 124);
    assert!(failure.error.contains("wait timeout"), "got: {failure:?}");
    match failure.kind {
        ExecutionFailureKind::RunnerJobTimeout {
            timeout_ms,
            elapsed_ms: _,
            guest_duration_ms,
        } => {
            assert_eq!(timeout_ms, 7_200_000);
            assert_eq!(guest_duration_ms, None);
        }
        ExecutionFailureKind::Generic => panic!("expected runner job timeout failure kind"),
    }
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Ineligible(SandboxReuseRejection::UnconfirmedTimeout),
    );
    assert!(
        outcome.sandbox.is_some(),
        "sandbox must be returned on post-start execution failure"
    );
    assert!(
        outcome.network_log_session.is_some(),
        "network log session must be returned on post-start execution failure"
    );
    let stream_log = tokio::fs::read(&system_stream_log_path).await.unwrap();
    let mut expected = b"wait error stdout\n".to_vec();
    expected.extend_from_slice(STDOUT_STREAM_INCOMPLETE_MARKER);
    assert_eq!(stream_log, expected);
    assert_proxy_registry_empty(dir.path()).await;
}

#[tokio::test]
async fn execute_inner_preserves_incomplete_stdout_on_backend_crash() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(
        sandbox_mock::MockSandboxOverrides::with_wait_process_error_reason(
            SandboxOperationReason::BackendCrashed,
            "firecracker process crashed",
        ),
    );
    overrides.push_start_process_stdout_chunks(vec![ProcessOutputChunk {
        bytes: b"crash stdout".to_vec(),
        truncated: false,
    }]);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let system_stream_log_path = config.log_paths.system_stream_log(ctx.run_id);

    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    assert_eq!(outcome.exit_code(), 1);
    assert!(
        outcome
            .error()
            .is_some_and(|error| error.contains("firecracker process crashed"))
    );
    let stream_log = tokio::fs::read(&system_stream_log_path).await.unwrap();
    let mut expected = b"crash stdout\n".to_vec();
    expected.extend_from_slice(STDOUT_STREAM_INCOMPLETE_MARKER);
    assert_eq!(stream_log, expected);
    assert_proxy_registry_empty(dir.path()).await;
}

fn captured_event<'a>(events: &'a [CapturedEvent], message: &str) -> &'a CapturedEvent {
    find_captured_event(events, message)
        .unwrap_or_else(|| panic!("missing event {message:?}; captured={events:#?}"))
}

#[tokio::test]
async fn execute_inner_nonzero_without_guest_error_returns_failure_message() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::with_wait_process_code(
        7,
    ));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);

    let (exit_code, error) =
        run_new_sandbox_status(&factory, &minimal_context(), &config, &default_params())
            .await
            .unwrap();

    assert_eq!(exit_code, 7);
    assert_eq!(error.as_deref(), Some("Agent exited with code 7"));
}

#[tokio::test]
async fn execute_inner_codex_backfill_timeout_rejects_sandbox_reuse() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 1, Vec::new(), Vec::new()));
    overrides.push_read_file_result(Ok(None));
    let guest_error = "execution: codex app-server child exited while waiting for initialize: exit status: 1; stderr tail: Error: failed to initialize sqlite state runtime under /home/user/.codex: timed out waiting for state db backfill at /home/user/.codex after 30s (status: running)";
    overrides.push_read_file_result(Ok(Some(guest_error.as_bytes().to_vec())));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let mut context = minimal_context();
    context.cli_agent_type = "codex".to_string();

    let outcome = run_new_sandbox_outcome(&factory, &context, &config, &default_params())
        .await
        .unwrap();

    assert_eq!(outcome.exit_code(), 1);
    assert_eq!(outcome.error(), Some(guest_error));
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Ineligible(SandboxReuseRejection::CodexStateBackfillTimeout),
    );
}

#[tokio::test]
async fn execute_inner_non_exited_zero_code_is_failure() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut exit = ProcessExit::new(1, 0, Vec::new(), Vec::new());
    exit.termination = ExecTermination::WaitFailed;
    overrides.push_wait_process_exit(exit);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let ctx = minimal_context();
    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(outcome.exit_code(), 1);
    assert_eq!(failure.exit_code, 1);
    assert_eq!(failure.error, "Agent exited with code 1");
    assert_eq!(failure.kind, ExecutionFailureKind::Generic);
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Ineligible(SandboxReuseRejection::ExecutionUncertain),
    );
    assert!(outcome.discovered_cli_agent_session_id.is_none());
    assert!(
        overrides
            .exec_calls()
            .iter()
            .any(|call| call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_non_exited_diagnostic_is_user_visible() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut exit = ProcessExit::new(1, 0, Vec::new(), Vec::new());
    exit.termination = ExecTermination::WaitFailed;
    exit.diagnostic = "wait failed inside provider".to_string();
    overrides.push_wait_process_exit(exit);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let ctx = minimal_context();
    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(outcome.exit_code(), 1);
    assert_eq!(failure.exit_code, 1);
    assert_eq!(failure.error, "wait failed inside provider");
    assert!(
        overrides
            .exec_calls()
            .iter()
            .all(|call| !call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_guest_process_timeout_marks_failure_kind() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut exit = ProcessExit::new(1, 124, Vec::new(), b"Timeout".to_vec());
    exit.termination = ExecTermination::TimedOut;
    exit.guest_duration_ms = Some(7_200_084);
    overrides.push_wait_process_exit(exit);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected timeout failure");
    assert_eq!(failure.exit_code, 124);
    assert_eq!(failure.error, "Timeout");
    match failure.kind {
        ExecutionFailureKind::RunnerJobTimeout {
            timeout_ms,
            elapsed_ms: _,
            guest_duration_ms,
        } => {
            assert_eq!(timeout_ms, 7_200_000);
            assert_eq!(guest_duration_ms, Some(7_200_084));
        }
        ExecutionFailureKind::Generic => panic!("expected runner job timeout failure kind"),
    }
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Ineligible(SandboxReuseRejection::UnconfirmedTimeout),
    );
}

#[tokio::test]
async fn execute_inner_guest_process_timeout_waits_for_terminal_grace_and_copies_logs() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut exit = ProcessExit::new(1, 124, Vec::new(), b"Timeout".to_vec());
    exit.termination = ExecTermination::TimedOut;
    exit.guest_duration_ms = Some(7_200_084);
    overrides.push_wait_process_exit(exit);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let ctx = minimal_context();
    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let start_calls = overrides.start_agent_process_calls();
    assert_eq!(start_calls.len(), 1);
    assert_eq!(start_calls[0].timeout, job_supervisor_timeout());

    let wait_calls = overrides.wait_process_calls();
    assert_eq!(wait_calls.len(), 1);
    assert_eq!(wait_calls[0].timeout, job_terminal_wait_timeout());

    let failure = outcome.failure.as_ref().expect("expected timeout failure");
    match failure.kind {
        ExecutionFailureKind::RunnerJobTimeout {
            timeout_ms,
            elapsed_ms: _,
            guest_duration_ms,
        } => {
            assert_eq!(timeout_ms, JOB_TIMEOUT.as_millis());
            assert_eq!(guest_duration_ms, Some(7_200_084));
        }
        ExecutionFailureKind::Generic => panic!("expected runner job timeout failure kind"),
    }

    let copy_calls = overrides.copy_file_calls();
    assert_eq!(copy_calls.len(), 3);
    assert!(
        copy_calls[0].path.ends_with("/system.log"),
        "unexpected copy calls: {copy_calls:#?}"
    );
    assert!(
        copy_calls[1].path.ends_with("/metrics.jsonl"),
        "unexpected copy calls: {copy_calls:#?}"
    );
    assert!(
        copy_calls[2].path.ends_with("/sandbox-ops.jsonl"),
        "unexpected copy calls: {copy_calls:#?}"
    );
}

#[tokio::test]
async fn execute_inner_timeout_without_stderr_uses_timeout_message() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut exit = ProcessExit::new(1, 0, Vec::new(), Vec::new());
    exit.termination = ExecTermination::TimedOut;
    exit.guest_duration_ms = Some(7_200_084);
    overrides.push_wait_process_exit(exit);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let ctx = minimal_context();
    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected timeout failure");
    assert_eq!(outcome.exit_code(), 124);
    assert_eq!(failure.exit_code, 124);
    assert_eq!(failure.error, "Timeout");
    match failure.kind {
        ExecutionFailureKind::RunnerJobTimeout {
            timeout_ms,
            elapsed_ms: _,
            guest_duration_ms,
        } => {
            assert_eq!(timeout_ms, 7_200_000);
            assert_eq!(guest_duration_ms, Some(7_200_084));
        }
        ExecutionFailureKind::Generic => panic!("expected runner job timeout failure kind"),
    }
    assert!(
        overrides
            .exec_calls()
            .iter()
            .all(|call| !call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_ordinary_124_timeout_text_is_generic_failure() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 124, Vec::new(), b"Timeout".to_vec()));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(failure.exit_code, 124);
    assert_eq!(failure.error, "Timeout");
    assert_eq!(failure.kind, ExecutionFailureKind::Generic);
}

#[tokio::test]
async fn execute_inner_structured_guest_execution_timeout_marks_failure_kind() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 124, Vec::new(), Vec::new()));
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("/help"),
    )
    .with_cli_exit_code(143)
    .with_cli_termination(guest_contracts::diagnostics::CliTerminationDiagnostic::new(
        guest_contracts::diagnostics::CliTerminationReason::ExecutionTimeout,
    ));
    overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
    overrides.push_read_file_result(Ok(Some(b"Agent execution timed out".to_vec())));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(failure.exit_code, 124);
    assert_eq!(failure.error, "Agent execution timed out");
    match failure.kind {
        ExecutionFailureKind::RunnerJobTimeout {
            timeout_ms,
            elapsed_ms: _,
            guest_duration_ms,
        } => {
            assert_eq!(timeout_ms, JOB_TIMEOUT.as_millis());
            assert_eq!(guest_duration_ms, None);
        }
        ExecutionFailureKind::Generic => panic!("expected runner job timeout failure kind"),
    }
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Eligible(SandboxReuseTerminal::ExecutionTimeout),
    );
}

#[tokio::test]
async fn execute_inner_abnormal_exit_collects_guest_diagnostics() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 126, Vec::new(), Vec::new()));
    overrides.add_exec_matcher(sandbox_mock::ExecMatcher {
        pattern: "guest-agent-binary".to_string(),
        exit_code: 0,
        stdout: format!(
            "/dev/root       7.8G  7.4G   20K 100% /\n/dev/vdb         24G   24K   23G   1% /home/user\nMem:            3934        3310         255           0         552         624\n{}\n== rootfs-usage ==\n/tmp bytes=4194304 entries=4096 status=partial reason=entries\n== processes ==\n73\n",
            "x".repeat(5000)
        ).into_bytes(),
        stderr: Vec::new(),
    });
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let ctx = minimal_context();
    let (outcome, events) = capture_async_events(run_new_sandbox_outcome(
        &factory,
        &ctx,
        &config,
        &default_params(),
    ))
    .await;
    let outcome = outcome.unwrap();

    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(failure.exit_code, 126);
    assert_eq!(failure.error, "Agent exited with code 126");
    let resource_diagnostics = failure
        .resource_diagnostics
        .expect("expected resource diagnostics");
    assert_eq!(
        resource_diagnostics.failure_kind,
        Some(ResourceFailureKind::GuestRootFilesystemFull)
    );
    assert_eq!(resource_diagnostics.guest_root_fs_used_percent, Some(100));
    assert_eq!(resource_diagnostics.guest_root_fs_available_kb, Some(20));
    assert_eq!(resource_diagnostics.guest_home_fs_used_percent, Some(1));
    assert_eq!(resource_diagnostics.guest_memory_available_mb, Some(624));
    let calls = overrides.exec_calls();
    let diagnostic_calls: Vec<&sandbox_mock::ExecCall> = calls
        .iter()
        .filter(|call| call.cmd.contains("guest-agent-binary"))
        .collect();
    assert_eq!(diagnostic_calls.len(), 1);
    let call = diagnostic_calls[0];
    assert!(call.cmd.contains("guest-agent-binary"));
    let active_diagnostic_cmd = call
        .cmd
        .lines()
        .map(str::trim_start)
        .filter(|line| !line.starts_with('#'))
        .collect::<Vec<_>>()
        .join("\n");
    for forbidden in ["environ", "printenv", "ps aux", "ps -ef", "ps e"] {
        assert!(
            !active_diagnostic_cmd.contains(forbidden),
            "diagnostic command must not collect environment values via {forbidden}"
        );
    }
    assert!(
        !active_diagnostic_cmd
            .lines()
            .any(|line| line == "env" || line.starts_with("env ")),
        "diagnostic command must not collect raw environment output"
    );
    assert!(active_diagnostic_cmd.contains("df -P -k / /home/user"));
    assert!(active_diagnostic_cmd.contains("df -P -i / /home/user"));
    for command in ["ls -l", "stat", "file", "sha256sum"] {
        let expected = format!(
            "{command} {} 2>&1",
            guest_contracts::guest_binary::AGENT_PATH
        );
        assert!(
            active_diagnostic_cmd.lines().any(|line| line == expected),
            "diagnostic command must inspect the canonical Guest Agent path with {command}"
        );
    }
    assert!(active_diagnostic_cmd.contains("section rootfs-usage"));
    let mut syntax_check = std::process::Command::new("sh")
        .arg("-n")
        .stdin(std::process::Stdio::piped())
        .spawn()
        .unwrap();
    std::io::Write::write_all(&mut syntax_check.stdin.take().unwrap(), call.cmd.as_bytes())
        .unwrap();
    assert!(syntax_check.wait().unwrap().success());
    for message in [
        "agent bootstrap abnormal exit diagnostics",
        "agent abnormal exit env diagnostics",
        "agent abnormal exit in-vm diagnostics",
    ] {
        let event = captured_event(&events, message);
        assert_eq!(event.level, tracing::Level::INFO);
        assert_eq!(
            event
                .fields
                .get("resource_failure_kind")
                .map(String::as_str),
            Some("guest_root_filesystem_full")
        );
    }
    let event = captured_event(&events, "agent abnormal exit in-vm diagnostics");
    assert_eq!(
        event.fields.get("guest_root_fs_usage").map(String::as_str),
        Some("/tmp bytes=4194304 entries=4096 status=partial reason=entries")
    );
    assert_eq!(call.timeout, AGENT_ABNORMAL_EXIT_DIAGNOSTIC_TIMEOUT);
    assert!(call.env_keys.is_empty());
    assert!(call.sudo);
    assert!(call.stdin_bytes.is_none());
    assert_eq!(call.output_limits, EXEC_OUTPUT_LIMIT_64_KIB);
}

#[tokio::test]
async fn execute_inner_keeps_partial_resource_output_when_diagnostic_helper_fails() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 126, Vec::new(), Vec::new()));
    overrides.add_exec_result_matcher(
        "guest-agent-binary",
        ExecResult {
            termination: ExecTermination::WaitFailed,
            guest_duration_ms: None,
            stdout: b"/dev/root       7.8G  7.4G   20K 100% /\n/dev/vdb         24G   24K   23G   1% /home/user\nMem:            3934        3310         255           0         552         624\n\n== rootfs-usage ==\n/tmp status=started\n".to_vec(),
            stderr: b"wait failed".to_vec(),
            diagnostic: String::new(),
            stdout_truncated: false,
            stderr_truncated: false,
        },
    );
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let (outcome, events) = capture_async_events(run_new_sandbox_outcome(
        &factory,
        &ctx,
        &config,
        &default_params(),
    ))
    .await;
    let outcome = outcome.unwrap();

    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(failure.exit_code, 126);
    assert_eq!(failure.error, "Agent exited with code 126");
    assert_eq!(
        failure
            .resource_diagnostics
            .expect("valid partial resource output should be retained")
            .failure_kind,
        Some(ResourceFailureKind::GuestRootFilesystemFull)
    );
    let event = captured_event(&events, "agent abnormal exit in-vm diagnostics");
    assert_eq!(
        event.fields.get("guest_root_fs_usage").map(String::as_str),
        Some("/tmp status=started")
    );
    assert_eq!(event.level, tracing::Level::INFO);
}

#[tokio::test]
async fn execute_inner_success_skips_abnormal_exit_diagnostics() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));

    let (exit_code, error) =
        run_new_sandbox_status(&factory, &minimal_context(), &config, &default_params())
            .await
            .unwrap();

    assert_eq!(exit_code, 0);
    assert!(error.is_none());
    assert!(
        overrides
            .exec_calls()
            .iter()
            .all(|call| !call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_nonzero_with_stderr_skips_abnormal_exit_diagnostics() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 7, Vec::new(), b"guest stderr".to_vec()));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));

    let (exit_code, error) =
        run_new_sandbox_status(&factory, &minimal_context(), &config, &default_params())
            .await
            .unwrap();

    assert_eq!(exit_code, 7);
    assert_eq!(error.as_deref(), Some("guest stderr"));
    assert!(
        overrides
            .exec_calls()
            .iter()
            .all(|call| !call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_nonzero_with_stderr_and_guest_error_skips_bootstrap_diagnostics() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 7, Vec::new(), b"guest stderr".to_vec()));
    overrides.push_read_file_result(Ok(None));
    overrides.push_read_file_result(Ok(Some(b"guest transcript error".to_vec())));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));

    let (result, events) = capture_async_events(run_new_sandbox_status(
        &factory,
        &minimal_context(),
        &config,
        &default_params(),
    ))
    .await;
    let (exit_code, error) = result.unwrap();

    assert_eq!(exit_code, 7);
    assert_eq!(error.as_deref(), Some("guest stderr"));
    assert!(
        events.iter().all(|event| {
            event.fields.get("message").map(String::as_str)
                != Some("agent bootstrap abnormal exit diagnostics")
        }),
        "guest error file should suppress bootstrap diagnostics: {events:#?}"
    );
    assert!(
        overrides
            .exec_calls()
            .iter()
            .all(|call| !call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_nonzero_with_process_diagnostic_skips_abnormal_exit_diagnostics() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut exit = ProcessExit::new(1, 126, Vec::new(), Vec::new());
    exit.diagnostic = "guest-agent bootstrap diagnostic".to_string();
    overrides.push_wait_process_exit(exit);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));

    let (exit_code, error) =
        run_new_sandbox_status(&factory, &minimal_context(), &config, &default_params())
            .await
            .unwrap();

    assert_eq!(exit_code, 126);
    assert_eq!(error.as_deref(), Some("Agent exited with code 126"));
    assert!(
        overrides
            .exec_calls()
            .iter()
            .all(|call| !call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_nonzero_with_failure_diagnostic_skips_abnormal_exit_diagnostics() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 126, Vec::new(), Vec::new()));
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("/help"),
    )
    .with_event_delivery(EventDeliveryDiagnostic {
        total_events: 1,
        total_batches: 1,
        failed_batches: 1,
        last_acknowledged_sequence: None,
        first_failed_batch: Some(EventDeliveryFailedBatchDiagnostic {
            first_sequence: 0,
            last_sequence: 0,
            event_count: 1,
            conservative_bytes: 128,
            response_state: EventDeliveryResponseState::Incomplete,
            attempts: vec![HttpCompletedAttemptDiagnostic {
                attempt: 1,
                client_request_id: "11111111-1111-4111-8111-111111111111".to_string(),
                elapsed_ms: 10_000,
                failure_kind: HttpAttemptFailureKind::Timeout,
                http_status: None,
                timeout_observed: None,
                connect_observed: None,
            }],
        }),
        drain_timeout: None,
    });
    overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
    overrides.push_read_file_result(Ok(None));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));

    let outcome = run_new_sandbox_outcome(&factory, &minimal_context(), &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.expect("expected execution failure");
    assert_eq!(failure.exit_code, 126);
    assert_eq!(failure.error, "Agent exited with code 126");
    assert_eq!(failure.diagnostic, Some(diagnostic));
    assert!(
        overrides
            .exec_calls()
            .iter()
            .all(|call| !call.cmd.contains("guest-agent-binary"))
    );
}

#[tokio::test]
async fn execute_inner_codex_enospc_preserves_structured_failure_and_collects_resources() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 1, Vec::new(), Vec::new()));
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(1)
    .with_failure_detail_source(FailureDetailSource::CodexJsonl);
    overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
    let guest_error = "thread store initialization failed: No space left on device (os error 28)";
    overrides.push_read_file_result(Ok(Some(guest_error.as_bytes().to_vec())));
    overrides.add_exec_matcher(sandbox_mock::ExecMatcher {
        pattern: "guest-agent-binary".into(),
        exit_code: 0,
        stdout: b"VM0_DF_BLOCKS_V1\n/dev/root 8388608 8388608 0 100% /\nVM0_DF_INODES_V1\n/dev/root 524288 524288 0 100% /\n".to_vec(),
        stderr: Vec::new(),
    });
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));

    let outcome = run_new_sandbox_outcome(&factory, &minimal_context(), &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(failure.exit_code, 1);
    assert_eq!(failure.error, guest_error);
    let retained_diagnostic = failure
        .diagnostic
        .as_ref()
        .expect("structured Codex diagnostic should be retained");
    assert_eq!(retained_diagnostic.failure_class, FailureClass::CliNonzero);
    assert_eq!(retained_diagnostic.framework, AgentFramework::Codex);
    assert_eq!(retained_diagnostic.cli_exit_code, Some(1));
    assert_eq!(
        failure
            .resource_diagnostics
            .expect("expected ENOSPC resource diagnostics")
            .failure_kind,
        Some(ResourceFailureKind::GuestRootFilesystemFull)
    );
    assert_eq!(overrides.start_agent_process_calls().len(), 1);
    assert_eq!(
        overrides
            .exec_calls()
            .iter()
            .filter(|call| call.cmd.contains("guest-agent-binary"))
            .count(),
        1
    );
}

#[tokio::test]
async fn execute_inner_disk_diagnostics_distinguish_home_rootfs_and_missing_evidence() {
    let http = test_executor_http_client();
    for (sample, expected) in [
        (
            "VM0_DF_BLOCKS_V1\n/dev/root 10000 100 9900 1% /\n/dev/vdb 20000 20000 0 100% /home/user\n",
            Some(ResourceFailureKind::GuestHomeFilesystemFull),
        ),
        (
            "VM0_DF_BLOCKS_V1\n/dev/root 10000 100 9900 1% /\n/dev/vdb 20000 100 19900 1% /home/user\nVM0_DF_INODES_V1\n/dev/vdb 1000 1000 0 100% /home/user\n",
            Some(ResourceFailureKind::GuestHomeFilesystemFull),
        ),
        (
            "VM0_DF_BLOCKS_V1\n/dev/root 10000 10000 0 100% /\n/dev/vdb 20000 20000 0 100% /home/user\n",
            Some(ResourceFailureKind::GuestRootFilesystemFull),
        ),
        (
            "VM0_DF_BLOCKS_V1\n/dev/root 10000 100 9900 1% /\nVM0_DF_INODES_V1\n/dev/root 1000 1000 0 100% /\n",
            Some(ResourceFailureKind::GuestRootFilesystemFull),
        ),
        ("df: unavailable\n", None),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config_with_http(dir.path(), http.clone()).await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        overrides.push_wait_process_exit(ProcessExit::new(1, 1, Vec::new(), Vec::new()));
        let diagnostic = FailureDiagnostic::new(
            FailureClass::CliNonzero,
            AgentFramework::Codex,
            PromptMetadata::from_prompt("continue"),
        )
        .with_cli_exit_code(1)
        .with_failure_detail_source(FailureDetailSource::CodexJsonl);
        overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
        overrides
            .push_read_file_result(Ok(Some(b"No space left on device (os error 28)".to_vec())));
        overrides.add_exec_matcher(sandbox_mock::ExecMatcher {
            pattern: "guest-agent-binary".into(),
            exit_code: 0,
            stdout: sample.as_bytes().to_vec(),
            stderr: Vec::new(),
        });
        let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));
        let outcome =
            run_new_sandbox_outcome(&factory, &minimal_context(), &config, &default_params())
                .await
                .unwrap();
        let failure = outcome.failure.expect("execution failed");
        assert_eq!(
            failure.resource_diagnostics.and_then(|d| d.failure_kind),
            expected,
            "{sample}"
        );
        assert_eq!(failure.diagnostic, Some(diagnostic));
        assert_eq!(failure.exit_code, 1);
        assert_eq!(overrides.start_agent_process_calls().len(), 1);
        if expected == Some(ResourceFailureKind::GuestHomeFilesystemFull) {
            let observed = failure.resource_diagnostics.unwrap();
            assert_eq!(observed.guest_root_fs_used_percent, Some(1));
            assert!(
                observed.guest_home_fs_available_kb == Some(0)
                    || observed.guest_home_fs_available_inodes == Some(0)
            );
        }
    }
}

#[tokio::test]
async fn execute_inner_unattributed_sigkill_failure_collects_resource_diagnostics() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.push_wait_process_exit(ProcessExit::new(1, 137, Vec::new(), Vec::new()));
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliNonzero,
        AgentFramework::ClaudeCode,
        PromptMetadata::from_prompt("/help"),
    )
    .with_cli_exit_code(137)
    .with_cli_observed_exit(CliObservedExitDiagnostic::from_signal(libc::SIGKILL))
    .with_failure_detail_source(FailureDetailSource::FallbackExitCode);
    overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
    overrides.push_read_file_result(Ok(Some(b"Agent exited with code 137".to_vec())));
    overrides.add_exec_matcher(sandbox_mock::ExecMatcher {
        pattern: "guest-agent-binary".to_string(),
        exit_code: 0,
        stdout: b"/dev/root       7.8G  7.4G   20K 100% /\nMem:            3934        3310         255           0         552         624\n".to_vec(),
        stderr: Vec::new(),
    });
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(Arc::clone(&overrides));

    let outcome = run_new_sandbox_outcome(&factory, &minimal_context(), &config, &default_params())
        .await
        .unwrap();

    let failure = outcome.failure.as_ref().expect("expected failure");
    assert_eq!(failure.exit_code, 137);
    assert_eq!(failure.error.as_str(), "Agent exited with code 137");
    let resource_diagnostics = failure
        .resource_diagnostics
        .expect("expected resource diagnostics");
    assert_eq!(
        resource_diagnostics.failure_kind,
        Some(ResourceFailureKind::GuestRootFilesystemFull)
    );
    assert_eq!(resource_diagnostics.guest_root_fs_used_percent, Some(100));
    assert_eq!(resource_diagnostics.guest_memory_available_mb, Some(624));
    let diagnostic_calls: Vec<sandbox_mock::ExecCall> = overrides
        .exec_calls()
        .into_iter()
        .filter(|call| call.cmd.contains("guest-agent-binary"))
        .collect();
    assert_eq!(diagnostic_calls.len(), 1);
    assert_eq!(
        diagnostic_calls[0].timeout,
        AGENT_ABNORMAL_EXIT_DIAGNOSTIC_TIMEOUT
    );
}

#[tokio::test]
async fn execute_inner_nonzero_records_agent_execute_error() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::with_wait_process_code(
        7,
    ));
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();
    let mut telemetry = test_telemetry(&config, &ctx);
    let cancel = tokio_util::sync::CancellationToken::new();

    let outcome = execute_new_sandbox(
        &factory,
        &ctx,
        NewSandboxDispatch {
            id: SandboxId::new_v4(),
            reuse_result: SandboxReuseResult::PoolMiss,
        },
        &config,
        &default_params(),
        &mut telemetry,
        cancel,
    )
    .await
    .unwrap();

    assert_eq!(outcome.exit_code(), 7);
    assert_eq!(
        outcome.home_reuse_result,
        Some(runner_types::types::HomeReuseResult::NotConfigured),
    );
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Eligible(SandboxReuseTerminal::NonzeroExit),
    );
    let ops = telemetry.pending_ops_snapshot();
    let agent_execute = ops
        .iter()
        .find(|op| op.0 == "agent_execute")
        .expect("agent_execute telemetry should be recorded");
    assert!(!agent_execute.1);
    assert_eq!(agent_execute.2.as_deref(), Some("Agent exited with code 7"));
}

#[tokio::test]
async fn execute_inner_reports_a_broken_oom_evidence_envelope_without_leaking_it() {
    use guest_contracts::oom_evidence::OomEvidence;

    let evidence: OomEvidence = serde_json::from_str(include_str!(
        "../../../../../guest-contracts/tests/fixtures/oom-evidence-v1.json"
    ))
    .unwrap();
    let json = serde_json::to_string(&evidence).unwrap();
    // Valid JSON isolates the byte guard from deserialization failures.
    let oversized = format!("{json}{}", " ".repeat(49_153 - json.len()));
    assert_eq!(oversized.len(), 49_153);
    assert_eq!(
        serde_json::from_str::<OomEvidence>(&oversized).unwrap(),
        evidence
    );
    let diagnostic = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(EXIT_SIGKILL)
    .with_cli_observed_exit(CliObservedExitDiagnostic::from_signal(libc::SIGKILL));
    let http = test_executor_http_client();
    for payload in ["not json".to_string(), oversized] {
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config_with_http(dir.path(), http.clone()).await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        let mut exit = ProcessExit::new(1, 1, Vec::new(), Vec::new());
        exit.diagnostic = format!(
            "{}{payload}",
            guest_contracts::oom_evidence::EVIDENCE_PREFIX
        );
        overrides.push_wait_process_exit(exit);
        overrides.push_read_file_result(Ok(Some(serde_json::to_vec(&diagnostic).unwrap())));
        let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
        let ctx = minimal_context();
        let evidence_path = config.log_paths.oom_evidence_log(ctx.run_id);

        let (outcome, events) = capture_async_events(run_new_sandbox_outcome(
            &factory,
            &ctx,
            &config,
            &default_params(),
        ))
        .await;
        let outcome = outcome.unwrap();

        // A broken envelope is still metadata: it is dropped from the
        // diagnostic, never retained, and never shown to the user.
        assert_eq!(outcome.exit_code(), 1);
        let failure = outcome.failure.as_ref().unwrap();
        assert_eq!(failure.diagnostic.as_ref(), Some(&diagnostic));
        assert_ne!(
            failure.resource_diagnostics.and_then(|d| d.failure_kind),
            Some(ResourceFailureKind::GuestMemoryOomKilled)
        );
        assert!(!tokio::fs::try_exists(&evidence_path).await.unwrap());
        assert!(
            !outcome
                .failure
                .as_ref()
                .unwrap()
                .error
                .as_str()
                .contains("OKOU_OOM_EVIDENCE")
        );
        let event = captured_event(&events, "guest oom evidence envelope malformed");
        assert_eq!(event.level, Level::WARN);
        assert_eq!(
            event.fields.get("malformed_lines").map(String::as_str),
            Some("1")
        );
    }
}

#[tokio::test]
async fn execute_inner_retains_trusted_oom_evidence_and_attributes_agent_domain_sigkill() {
    let evidence =
        include_str!("../../../../../guest-contracts/tests/fixtures/oom-evidence-v1.json");
    let parsed: guest_contracts::oom_evidence::OomEvidence =
        serde_json::from_str(evidence).unwrap();
    let http = test_executor_http_client();
    for (code, termination) in [
        (0, ExecTermination::Exited { exit_code: 0 }),
        (137, ExecTermination::Exited { exit_code: 137 }),
        (124, ExecTermination::TimedOut),
        (1, ExecTermination::Cancelled),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config_with_http(dir.path(), http.clone()).await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        let mut exit = ProcessExit::new(1, code, Vec::new(), Vec::new());
        exit.termination = termination;
        exit.diagnostic = format!(
            "{}{}",
            guest_contracts::oom_evidence::EVIDENCE_PREFIX,
            serde_json::to_string(&parsed).unwrap()
        );
        overrides.push_wait_process_exit(exit);
        let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
        let ctx = minimal_context();
        let outcome = tokio::time::timeout(
            Duration::from_secs(10),
            run_new_sandbox_outcome(&factory, &ctx, &config, &default_params()),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(outcome.exit_code(), code);
        let retained = tokio::fs::read(config.log_paths.oom_evidence_log(ctx.run_id))
            .await
            .unwrap();
        assert_eq!(
            serde_json::from_slice::<guest_contracts::oom_evidence::OomEvidence>(&retained)
                .unwrap(),
            parsed
        );
        if code == 0 {
            assert!(
                outcome.failure.is_none(),
                "recovered tool OOM must preserve success"
            );
        } else {
            let failure = outcome.failure.as_ref().unwrap();
            assert!(!failure.error.as_str().contains("OKOU_OOM_EVIDENCE"));
            if matches!(
                termination,
                ExecTermination::Exited {
                    exit_code: EXIT_SIGKILL
                }
            ) {
                assert_eq!(
                    failure.error,
                    "The agent process ran out of memory and was terminated by the sandbox out-of-memory killer"
                );
                assert_eq!(
                    failure
                        .resource_diagnostics
                        .and_then(|diagnostics| diagnostics.failure_kind),
                    Some(ResourceFailureKind::GuestMemoryOomKilled)
                );
                assert_eq!(
                    outcome.sandbox_reuse_disposition,
                    SandboxReuseDisposition::Ineligible(SandboxReuseRejection::ResourceFailure)
                );
            }
        }
        if termination == ExecTermination::TimedOut {
            assert!(matches!(
                outcome.failure.as_ref().unwrap().kind,
                ExecutionFailureKind::RunnerJobTimeout { .. }
            ));
        }
    }
}

#[tokio::test]
async fn execute_inner_attributes_nested_codex_sigkill_only_with_main_domain_oom() {
    use guest_contracts::diagnostics::{
        CliTerminationDiagnostic, CliTerminationReason, FailureReason,
        GUEST_MEMORY_OOM_KILLED_ERROR,
    };
    use guest_contracts::oom_evidence::{EVIDENCE_PREFIX, OomEvidence};

    let kernel: OomEvidence = serde_json::from_str(include_str!(
        "../../../../../guest-contracts/tests/fixtures/oom-evidence-v1.json"
    ))
    .unwrap();
    let runtime: OomEvidence = serde_json::from_str(include_str!(
        "../../../../../guest-contracts/tests/fixtures/runtime-counter-oom.json"
    ))
    .unwrap();
    let tools: OomEvidence = serde_json::from_str(include_str!(
        "../../../../../guest-contracts/tests/fixtures/contained-tool-oom.json"
    ))
    .unwrap();
    let mut unproven = runtime.clone();
    unproven.groups[1].local_baseline.oom_kill = None;
    for incident in &mut unproven.incidents {
        incident.groups[1].local_baseline.oom_kill = None;
    }
    let native = FailureDiagnostic::new(
        FailureClass::CliExecutionError,
        AgentFramework::Codex,
        PromptMetadata::from_prompt("continue"),
    )
    .with_cli_exit_code(EXIT_SIGKILL)
    .with_cli_observed_exit(CliObservedExitDiagnostic::from_signal(libc::SIGKILL));
    let mut normal_exit = native.clone();
    normal_exit.cli_observed_exit = Some(CliObservedExitDiagnostic::from_exit_code(137));
    let mut inconsistent = native.clone();
    inconsistent
        .cli_observed_exit
        .as_mut()
        .unwrap()
        .mapped_exit_code = 1;
    let mut mixed_exit = native.clone();
    mixed_exit.cli_observed_exit.as_mut().unwrap().exit_code = Some(137);
    let mut missing_raw = native.clone();
    missing_raw.cli_observed_exit = None;
    let mut other_framework = native.clone();
    other_framework.framework = AgentFramework::ClaudeCode;
    let mut other_class = native.clone();
    other_class.failure_class = FailureClass::CliNonzero;
    let mut conflicting_cli_code = native.clone();
    conflicting_cli_code.cli_exit_code = Some(1);
    let secondary_delivery = native.clone().with_event_delivery(EventDeliveryDiagnostic {
        total_events: 1,
        total_batches: 1,
        failed_batches: 1,
        last_acknowledged_sequence: None,
        first_failed_batch: Some(EventDeliveryFailedBatchDiagnostic {
            first_sequence: 0,
            last_sequence: 0,
            event_count: 1,
            conservative_bytes: 128,
            response_state: EventDeliveryResponseState::AllHttpErrors,
            attempts: vec![HttpCompletedAttemptDiagnostic {
                attempt: 1,
                client_request_id: "11111111-1111-4111-8111-111111111111".to_string(),
                elapsed_ms: 1,
                failure_kind: HttpAttemptFailureKind::HttpStatus,
                http_status: Some(400),
                timeout_observed: None,
                connect_observed: None,
            }],
        }),
        drain_timeout: None,
    });
    let wrapper_exit = ExecTermination::Exited { exit_code: 1 };
    let mut cases = vec![
        (
            "kernel",
            Some(&kernel),
            Some(native.clone()),
            wrapper_exit,
            true,
        ),
        (
            "runtime counters",
            Some(&runtime),
            Some(native.clone()),
            wrapper_exit,
            true,
        ),
        (
            "secondary delivery failure",
            Some(&kernel),
            Some(secondary_delivery),
            wrapper_exit,
            true,
        ),
        (
            "tools",
            Some(&tools),
            Some(native.clone()),
            wrapper_exit,
            false,
        ),
        (
            "unproven",
            Some(&unproven),
            Some(native.clone()),
            wrapper_exit,
            false,
        ),
        (
            "missing evidence",
            None,
            Some(native.clone()),
            wrapper_exit,
            false,
        ),
        (
            "missing diagnostic",
            Some(&kernel),
            None,
            wrapper_exit,
            false,
        ),
        (
            "normal 137",
            Some(&kernel),
            Some(normal_exit),
            wrapper_exit,
            false,
        ),
        (
            "inconsistent mapping",
            Some(&kernel),
            Some(inconsistent),
            wrapper_exit,
            false,
        ),
        (
            "mixed signal and exit",
            Some(&kernel),
            Some(mixed_exit),
            wrapper_exit,
            false,
        ),
        (
            "missing raw exit",
            Some(&kernel),
            Some(missing_raw),
            wrapper_exit,
            false,
        ),
        (
            "other framework",
            Some(&kernel),
            Some(other_framework),
            wrapper_exit,
            false,
        ),
        (
            "other class",
            Some(&kernel),
            Some(other_class),
            wrapper_exit,
            false,
        ),
        (
            "conflicting CLI code",
            Some(&kernel),
            Some(conflicting_cli_code),
            wrapper_exit,
            false,
        ),
        (
            "provider failure",
            Some(&kernel),
            Some(
                native
                    .clone()
                    .with_failure_reason(FailureReason::ProviderOverloaded),
            ),
            wrapper_exit,
            false,
        ),
        (
            "Guest classified OOM before completion",
            Some(&runtime),
            Some(
                native
                    .clone()
                    .with_failure_reason(FailureReason::GuestMemoryOomKilled),
            ),
            wrapper_exit,
            true,
        ),
        (
            "timeout",
            Some(&kernel),
            Some(native.clone()),
            ExecTermination::TimedOut,
            false,
        ),
        (
            "cancelled",
            Some(&kernel),
            Some(native.clone()),
            ExecTermination::Cancelled,
            false,
        ),
        (
            "success",
            Some(&kernel),
            Some(native.clone()),
            ExecTermination::Exited { exit_code: 0 },
            false,
        ),
        (
            "other wrapper exit",
            Some(&kernel),
            Some(native.clone()),
            ExecTermination::Exited { exit_code: 2 },
            false,
        ),
    ];
    for reason in [
        CliTerminationReason::ExecutionTimeout,
        CliTerminationReason::UserCancellation,
        CliTerminationReason::HeartbeatError,
        CliTerminationReason::StdoutIngestion,
    ] {
        cases.push((
            "Guest termination",
            Some(&kernel),
            Some(
                native
                    .clone()
                    .with_cli_termination(CliTerminationDiagnostic::new(reason)),
            ),
            wrapper_exit,
            false,
        ));
    }
    let http = test_executor_http_client();
    for (case, evidence, diagnostic, termination, expected_oom) in cases {
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config_with_http(dir.path(), http.clone()).await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        let mut exit = ProcessExit::new(1, 1, Vec::new(), Vec::new());
        exit.termination = termination;
        if let Some(evidence) = evidence {
            exit.diagnostic = format!(
                "{EVIDENCE_PREFIX}{}",
                serde_json::to_string(evidence).unwrap()
            );
        }
        overrides.push_wait_process_exit(exit);
        overrides.push_read_file_result(Ok(diagnostic
            .as_ref()
            .map(|d| serde_json::to_vec(d).unwrap())));
        let original = "execution: codex app-server child exited while waiting for turn notification: signal: 9 (SIGKILL)";
        overrides.push_read_file_result(Ok(Some(original.as_bytes().to_vec())));
        let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
        let ctx = minimal_context();
        let outcome = tokio::time::timeout(
            Duration::from_secs(10),
            run_new_sandbox_outcome(&factory, &ctx, &config, &default_params()),
        )
        .await
        .unwrap()
        .unwrap();
        let retained_path = config.log_paths.oom_evidence_log(ctx.run_id);
        if let Some(evidence) = evidence {
            let retained: OomEvidence =
                serde_json::from_slice(&tokio::fs::read(retained_path).await.unwrap()).unwrap();
            assert_eq!(&retained, evidence, "{case}");
        } else {
            assert!(
                !tokio::fs::try_exists(retained_path).await.unwrap(),
                "{case}"
            );
        }
        if termination == (ExecTermination::Exited { exit_code: 0 }) {
            assert!(outcome.failure.is_none(), "{case}");
            continue;
        }
        let failure = outcome.failure.as_ref().unwrap();
        let is_oom = failure.resource_diagnostics.and_then(|d| d.failure_kind)
            == Some(ResourceFailureKind::GuestMemoryOomKilled);
        assert_eq!(is_oom, expected_oom, "{case}");
        if termination == wrapper_exit {
            assert_eq!(outcome.exit_code(), 1, "{case}");
            assert_eq!(failure.diagnostic, diagnostic, "{case}");
            assert_eq!(
                failure.error,
                if expected_oom {
                    GUEST_MEMORY_OOM_KILLED_ERROR
                } else {
                    original
                },
                "{case}"
            );
            if expected_oom {
                assert_eq!(
                    outcome.sandbox_reuse_disposition,
                    SandboxReuseDisposition::Ineligible(SandboxReuseRejection::ResourceFailure),
                    "{case}"
                );
            } else if diagnostic
                .as_ref()
                .is_none_or(|d| d.cli_termination.is_none())
            {
                assert_eq!(
                    outcome.sandbox_reuse_disposition,
                    SandboxReuseDisposition::Eligible(SandboxReuseTerminal::NonzeroExit),
                    "{case}"
                );
            }
        }
    }
}

#[tokio::test]
async fn execute_inner_keeps_tool_domain_oom_out_of_agent_terminal_attribution() {
    let evidence =
        include_str!("../../../../../guest-contracts/tests/fixtures/contained-tool-oom.json");
    let mut parsed: guest_contracts::oom_evidence::OomEvidence =
        serde_json::from_str(evidence).unwrap();
    let workload = parsed.groups[0].cgroup.clone();
    parsed.incidents[0].kernel_events[0].task_cgroup = format!("{workload}/tools/tool-281-10-3-1");

    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut exit = ProcessExit::new(1, EXIT_SIGKILL, Vec::new(), Vec::new());
    exit.diagnostic = format!(
        "{}{}",
        guest_contracts::oom_evidence::EVIDENCE_PREFIX,
        serde_json::to_string(&parsed).unwrap()
    );
    overrides.push_wait_process_exit(exit);
    let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
    let ctx = minimal_context();

    let outcome = run_new_sandbox_outcome(&factory, &ctx, &config, &default_params())
        .await
        .unwrap();

    let failure = outcome
        .failure
        .as_ref()
        .expect("tool OOM must retain the failed run");
    assert_eq!(failure.error, "Agent exited with code 137");
    assert_ne!(
        failure
            .resource_diagnostics
            .and_then(|diagnostics| diagnostics.failure_kind),
        Some(ResourceFailureKind::GuestMemoryOomKilled)
    );
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Eligible(SandboxReuseTerminal::NonzeroExit)
    );
}

#[tokio::test]
async fn execute_inner_attributes_runtime_counter_oom_with_truncated_tool_records() {
    use guest_contracts::oom_evidence::{EVIDENCE_PREFIX, OomEvidence};
    let fixture: OomEvidence = serde_json::from_str(include_str!(
        "../../../../../guest-contracts/tests/fixtures/runtime-counter-oom.json"
    ))
    .unwrap();
    let http = test_executor_http_client();
    for (known_counter, termination) in [
        (
            true,
            ExecTermination::Exited {
                exit_code: EXIT_SIGKILL,
            },
        ),
        (
            false,
            ExecTermination::Exited {
                exit_code: EXIT_SIGKILL,
            },
        ),
        (true, ExecTermination::Exited { exit_code: 0 }),
        (true, ExecTermination::Exited { exit_code: 1 }),
        (true, ExecTermination::TimedOut),
        (true, ExecTermination::Cancelled),
    ] {
        let mut evidence = fixture.clone();
        if !known_counter {
            evidence.groups[1].local_baseline.oom_kill = None;
            for incident in &mut evidence.incidents {
                incident.groups[1].local_baseline.oom_kill = None;
            }
        }
        let dir = tempfile::tempdir().unwrap();
        let config = test_executor_config_with_http(dir.path(), http.clone()).await;
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        let mut exit = ProcessExit::new(1, 0, Vec::new(), Vec::new());
        exit.termination = termination;
        exit.diagnostic = format!(
            "{EVIDENCE_PREFIX}{}",
            serde_json::to_string(&evidence).unwrap()
        );
        overrides.push_wait_process_exit(exit);
        let factory = sandbox_mock::MockSandboxFactory::with_overrides(overrides);
        let outcome =
            run_new_sandbox_outcome(&factory, &minimal_context(), &config, &default_params())
                .await
                .unwrap();
        if termination == (ExecTermination::Exited { exit_code: 0 }) {
            assert!(outcome.failure.is_none());
            continue;
        }
        let failure = outcome.failure.as_ref().unwrap();
        let is_oom = failure
            .resource_diagnostics
            .and_then(|diagnostics| diagnostics.failure_kind)
            == Some(ResourceFailureKind::GuestMemoryOomKilled);
        assert_eq!(
            is_oom,
            known_counter
                && termination
                    == (ExecTermination::Exited {
                        exit_code: EXIT_SIGKILL
                    }),
            "known_counter={known_counter}, termination={termination:?}"
        );
        if is_oom {
            assert_eq!(
                outcome.sandbox_reuse_disposition,
                SandboxReuseDisposition::Ineligible(SandboxReuseRejection::ResourceFailure)
            );
        } else if termination
            == (ExecTermination::Exited {
                exit_code: EXIT_SIGKILL,
            })
        {
            assert_eq!(failure.error, "Agent exited with code 137");
        }
        if termination == ExecTermination::TimedOut {
            assert!(matches!(
                failure.kind,
                ExecutionFailureKind::RunnerJobTimeout { .. }
            ));
        }
    }
}
