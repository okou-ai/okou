//! First-completion attribution with a genuinely exhausted private home mount.

use super::*;
use guest_agent::cli::codex_app_server::{CodexAppServerError, JsonRpcError, JsonRpcId};
use guest_agent::error::CliDiskProbe;
use guest_agent::failure_diagnostics::DiskEvidence;
use std::fs::File;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::Arc;

type TestResult<T = ()> = Result<T, Box<dyn std::error::Error>>;

const CHILD_ENV: &str = "OKOU_TEST_FULL_HOME_COMPLETION_CHILD";
const TEST_NAME: &str =
    "tests::disk_failure::first_completion_attributes_disk_full_without_writable_diagnostics";
const HOME_BYTES: u64 = 8 * 1024 * 1024;
const TMPFS_MAGIC: rustix::fs::FsWord = 0x0102_1994;
const ENOSPC_MESSAGE: &str = "ENOSPC: no space left on device, write";
const SESSION_ID: &str = "48210000-0000-4000-8000-000000000001";

// The mounts exist only in the child namespace. Preserve the original home
// first because Cargo may have placed this test executable below /home/user.
const PRIVATE_HOME_CHILD: &str = r#"
set -eu
/usr/bin/mount --make-rprivate /
/usr/bin/mount --bind /home/user "$OKOU_TEST_ORIGINAL_HOME"
/usr/bin/mount -t tmpfs -o size=8m,nr_inodes=256 tmpfs /home/user
/usr/bin/mount -t tmpfs -o size=2m tmpfs /dev/shm
exec "$OKOU_TEST_BINARY" --ignored --exact "$OKOU_TEST_NAME" --test-threads=1 --nocapture
"#;

#[test]
#[ignore = "requires private mount namespaces; selected by guest-home-cleanup-test CI"]
fn first_completion_attributes_disk_full_without_writable_diagnostics() -> TestResult {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    if std::env::var_os(CHILD_ENV).is_some() {
        let _test_state_guard = lock_test_state();
        return runtime.block_on(assert_full_home_completions());
    }

    let output = runtime.block_on(run_private_home_child())?;
    assert!(
        output.status.success(),
        "private-home completion failed: {}\nstdout: {}\nstderr: {}",
        output.status,
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    Ok(())
}

async fn run_private_home_child() -> TestResult<std::process::Output> {
    // The preserved binary alias must survive replacement of /home/user even
    // when the caller puts its ordinary temporary files on that home mount.
    let root = tempfile::tempdir_in("/tmp")?;
    let home = Path::new("/home/user");
    std::fs::create_dir_all(home)?;
    let original_home = root.path().join("original-home");
    std::fs::create_dir(&original_home)?;
    let binary = std::env::current_exe()?;
    let child_binary = match binary.strip_prefix(home) {
        Ok(relative) => original_home.join(relative),
        Err(_) => binary,
    };
    let mut command = tokio::process::Command::new("/usr/bin/unshare");
    command
        .env_clear()
        .current_dir(root.path())
        .env("PATH", "/usr/bin:/bin")
        .env(CHILD_ENV, "1")
        .env("OKOU_TEST_ORIGINAL_HOME", &original_home)
        .env("OKOU_TEST_BINARY", child_binary)
        .env("OKOU_TEST_NAME", TEST_NAME)
        .args([
            "--user",
            "--map-root-user",
            "--mount",
            "/bin/sh",
            "-c",
            PRIVATE_HOME_CHILD,
        ]);
    Ok(cli_test_support::command::command_output_with_timeout(
        &mut command,
        Duration::from_secs(30),
        "private-home completion exceeded its test budget",
    )
    .await?)
}

async fn assert_full_home_completions() -> TestResult {
    let server = &*COMPLETE_EXECUTION_MOCK_SERVER;
    server.reset_async().await;
    let _runtime_root_guard = TestRuntimeRootGuard::new();
    let scratch = tempfile::tempdir()?;
    let _system_log = SystemLogOverrideGuard::set(&scratch.path().join("system.log"));
    let _sandbox_ops = SandboxOpsOverrideGuard::set(scratch.path().join("sandbox-ops.jsonl"));

    let home_probe = "/home/user/.vm0/guest-agent/runs/enospc-probe";
    paths::write_private(home_probe, "")?;
    let session_path = native_pi_history()?;
    let native_history = std::fs::read(&session_path)?;
    let metadata = session_metadata::CapturedSessionMetadata::for_test(SESSION_ID);
    let mut config = test_guest_config(server, Some("continue after the tool failure"));
    config.framework = env::Framework::Pi;
    config.cli_agent_type = "pi".to_string();
    fill_private_home()?;

    // Home writes fail with ENOSPC, while the volatile failure report in
    // `/dev/shm/.okou-run-failure` stays writable off both disks.
    let error = paths::write_private(home_probe, ENOSPC_MESSAGE)
        .err()
        .ok_or_else(|| io::Error::other("full-home probe write unexpectedly succeeded"))?;
    assert_eq!(error.raw_os_error(), Some(libc::ENOSPC));

    struct FullHomeCase {
        label: &'static str,
        framework: env::Framework,
        exit_code: i32,
        detail_source: FailureDetailSource,
        failure_message: Option<&'static str>,
        explicit_disk_full_signal: bool,
        codex_failure: Option<guest_contracts::codex_failure::CodexFailureEvidence>,
        reason: Option<FailureReason>,
        termination: Option<CliTerminationReason>,
        expected_reason: Option<&'static str>,
    }

    // Reuse this one exhausted filesystem to retain the existing cause
    // precedence and successful/cancelled completion contracts under pressure.
    let native_only_metadata = session_metadata::CapturedSessionMetadata::for_test(SESSION_ID);
    let cases = [
        FullHomeCase {
            label: "disk-full",
            framework: env::Framework::Pi,
            exit_code: 1,
            detail_source: FailureDetailSource::PiResult,
            failure_message: Some(ENOSPC_MESSAGE),
            explicit_disk_full_signal: true,
            codex_failure: None,
            reason: None,
            termination: None,
            expected_reason: Some("guest_home_filesystem_full"),
        },
        FullHomeCase {
            label: "antigravity-fallback-exit",
            framework: env::Framework::Antigravity,
            exit_code: 2,
            detail_source: FailureDetailSource::FallbackExitCode,
            failure_message: Some("Antigravity exited without a terminal result"),
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: None,
            termination: None,
            expected_reason: Some("guest_home_filesystem_full"),
        },
        FullHomeCase {
            label: "antigravity-sanitized-disk-signal",
            framework: env::Framework::Antigravity,
            exit_code: 1,
            detail_source: FailureDetailSource::AntigravityResult,
            failure_message: Some("Antigravity reported an execution error"),
            explicit_disk_full_signal: true,
            codex_failure: None,
            reason: None,
            termination: None,
            expected_reason: Some("guest_home_filesystem_full"),
        },
        FullHomeCase {
            label: "unrecognized-pi-provider-error",
            framework: env::Framework::Pi,
            exit_code: 1,
            detail_source: FailureDetailSource::PiResult,
            failure_message: Some("error"),
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: None,
            termination: None,
            expected_reason: Some("unknown"),
        },
        FullHomeCase {
            label: "pi-partial-answer-mentions-disk",
            framework: env::Framework::Pi,
            exit_code: 1,
            detail_source: FailureDetailSource::PiResult,
            failure_message: Some("SQLITE_FULL"),
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: None,
            termination: None,
            expected_reason: Some("unknown"),
        },
        FullHomeCase {
            label: "post-result-reap-fallback-exit",
            framework: env::Framework::Pi,
            exit_code: 143,
            detail_source: FailureDetailSource::FallbackExitCode,
            failure_message: None,
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: None,
            termination: Some(CliTerminationReason::PostResultReap),
            expected_reason: Some("unknown"),
        },
        FullHomeCase {
            label: "claude-http-400-echoing-disk-keyword",
            framework: env::Framework::ClaudeCode,
            exit_code: 1,
            detail_source: FailureDetailSource::ClaudeResult,
            failure_message: Some(
                r#"API Error: 400 {"type":"error","error":{"type":"invalid_request_error","message":"SQLITE_FULL"}}"#,
            ),
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: None,
            termination: None,
            expected_reason: Some("unknown"),
        },
        FullHomeCase {
            label: "claude-stderr-http-400-echoing-disk-keyword",
            framework: env::Framework::ClaudeCode,
            exit_code: 1,
            detail_source: FailureDetailSource::Stderr,
            failure_message: Some(
                r#"API Error: 400 {"type":"error","error":{"type":"invalid_request_error","message":"SQLITE_FULL"}}"#,
            ),
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: None,
            termination: None,
            expected_reason: Some("unknown"),
        },
        FullHomeCase {
            label: "codex-remote-compaction-echoing-disk-keyword",
            framework: env::Framework::Codex,
            exit_code: 1,
            detail_source: FailureDetailSource::CodexJsonl,
            failure_message: Some(
                "Error running remote compact task: unexpected status 400 Bad Request: SQLITE_FULL",
            ),
            explicit_disk_full_signal: false,
            codex_failure: Some(guest_contracts::codex_failure::CodexFailureEvidence {
                reported_stage: Some(
                    guest_contracts::codex_failure::CodexFailureStage::RemoteCompaction,
                ),
                native_kind: Some(guest_contracts::codex_failure::CodexNativeFailureKind::Other),
                http_status: None,
            }),
            reason: None,
            termination: None,
            expected_reason: Some("unknown"),
        },
        FullHomeCase {
            label: "provider-rate-limit",
            framework: env::Framework::Pi,
            exit_code: 1,
            detail_source: FailureDetailSource::PiResult,
            failure_message: Some("error"),
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: Some(FailureReason::ProviderRateLimited),
            termination: None,
            expected_reason: Some("provider_rate_limited"),
        },
        FullHomeCase {
            label: "timeout",
            framework: env::Framework::Pi,
            exit_code: AGENT_EXECUTION_TIMEOUT_EXIT_CODE,
            detail_source: FailureDetailSource::PiResult,
            failure_message: Some(ENOSPC_MESSAGE),
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: Some(FailureReason::ExecutionTimeout),
            termination: Some(CliTerminationReason::ExecutionTimeout),
            expected_reason: Some("execution_timeout"),
        },
        FullHomeCase {
            label: "cancelled",
            framework: env::Framework::Pi,
            exit_code: 1,
            detail_source: FailureDetailSource::PiResult,
            failure_message: Some(ENOSPC_MESSAGE),
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: None,
            termination: Some(CliTerminationReason::UserCancellation),
            expected_reason: None,
        },
        FullHomeCase {
            label: "completed",
            framework: env::Framework::Pi,
            exit_code: 0,
            detail_source: FailureDetailSource::PiResult,
            failure_message: None,
            explicit_disk_full_signal: false,
            codex_failure: None,
            reason: None,
            termination: None,
            expected_reason: None,
        },
    ];
    for (index, case) in cases.into_iter().enumerate() {
        let mut config = config.clone();
        let run_id = format!("48210000-0000-4000-8000-{index:012}");
        config.run_id.clone_from(&run_id);
        config.framework = case.framework;
        config.cli_agent_type = case.framework.agent_type().to_string();
        let case_metadata = match case.framework {
            env::Framework::Pi => &metadata,
            _ => &native_only_metadata,
        };
        let cli_result = cli::CliExecutionResult {
            exit_code: case.exit_code,
            cli_observed_exit: None,
            stderr_lines: match case.detail_source {
                FailureDetailSource::Stderr => case
                    .failure_message
                    .into_iter()
                    .map(str::to_owned)
                    .collect(),
                _ if case.framework == env::Framework::Pi => {
                    vec![r#"{"type":"pi_preparation_timing","phase":"model_runtime","durationMs":1,"outcome":"success"}"#.into()]
                }
                _ => Vec::new(),
            },
            last_event_sequence: Some(23),
            event_delivery: None,
            heartbeat: None,
            jsonl_result: None,
            post_result_cleanup_jsonl_result: None,
            failure_diagnostic: case
                .failure_message
                .filter(|_| case.detail_source != FailureDetailSource::Stderr)
                .map(|message| cli::CliFailureDiagnostic {
                    message: message.into(),
                    source: case.detail_source,
                    failure_reason: case.reason,
                    codex_failure: case.codex_failure,
                    antigravity_failure: None,
                }),
            control_error: matches!(
                case.termination,
                Some(
                    CliTerminationReason::ExecutionTimeout | CliTerminationReason::UserCancellation
                )
            )
            .then(|| AgentError::NativeCliFailure {
                message: ENOSPC_MESSAGE.into(),
                disk_probe: CliDiskProbe::Always,
            }),
            cli_termination: case.termination.map(CliTerminationDiagnostic::new),
            disk_full_signal: case.explicit_disk_full_signal,
        };
        let case_paths = paths::GuestPaths::from_home(paths::CANONICAL_GUEST_HOME_DIR, &run_id)?;
        assert_eq!(
            case_paths.failure_report_file(),
            guest_contracts::failure_report::failure_report_path()
        );
        let _ = std::fs::remove_file(case_paths.failure_report_file());
        let last_event_sequence = cli_result.last_event_sequence;
        let failure =
            failure_diagnostics::select_cli_failure(&config, Some(case_metadata), &Ok(cli_result));
        let exit_code = failure.as_ref().map_or(0, |failure| failure.exit_code);
        let request = record_first_completion(
            server,
            &case_paths,
            config,
            exit_code,
            CompletionState {
                last_event_sequence,
                failure_message: failure.as_ref().map(|failure| failure.message.as_str()),
                disk_evidence: failure
                    .as_ref()
                    .map_or(DiskEvidence::None, |failure| failure.disk_evidence),
                failure_diagnostic: failure.as_ref().map(|failure| failure.diagnostic.clone()),
                session_metadata: Some(case_metadata),
            },
        )
        .await?;
        assert_eq!(request["runId"], run_id, "{}", case.label);
        assert_eq!(request["exitCode"], case.exit_code, "{}", case.label);
        assert_eq!(
            request
                .get("failureReason")
                .and_then(serde_json::Value::as_str),
            case.expected_reason,
            "{}",
            case.label
        );
        assert!(request["completion"].is_object(), "{}", case.label);
        if exit_code == 0 {
            assert!(
                !Path::new(case_paths.failure_report_file()).exists(),
                "successful run must not write failure report: {}",
                case.label
            );
        } else {
            let report = guest_contracts::failure_report::GuestFailureReport::decode(
                &std::fs::read(case_paths.failure_report_file())?,
                &run_id,
            )
            .ok_or_else(|| {
                io::Error::other(format!(
                    "missing volatile failure report in /dev/shm for {}",
                    case.label
                ))
            })?;
            let diagnostic = report.diagnostic.ok_or_else(|| {
                io::Error::other(format!(
                    "volatile failure report omitted diagnostic for {}",
                    case.label
                ))
            })?;
            let expected_diagnostic_reason =
                case.expected_reason.filter(|reason| *reason != "unknown");
            assert_eq!(
                diagnostic.failure_reason.map(FailureReason::as_str),
                expected_diagnostic_reason,
                "volatile diagnostic reason mismatch for {}",
                case.label
            );
            assert_eq!(
                report.error_message.as_deref(),
                failure.as_ref().map(|failure| failure.message.as_str()),
                "volatile error message mismatch for {}",
                case.label
            );
        }
    }

    // A rejected request can quote arbitrary input. A storage error reported by
    // the server or a lost transport can corroborate this exhausted mount.
    config.framework = env::Framework::Codex;
    config.cli_agent_type = "codex".into();
    let codex_metadata = session_metadata::CapturedSessionMetadata::for_test(SESSION_ID);
    let guest_paths =
        paths::GuestPaths::from_home(paths::CANONICAL_GUEST_HOME_DIR, &config.run_id)?;
    for (error, expected_reason) in [
        (
            CodexAppServerError::Rpc {
                method: "turn/start".into(),
                id: JsonRpcId::Number(3),
                error: Box::new(JsonRpcError {
                    code: -32602,
                    message: "Invalid params: unrecognized model 'SQLITE_FULL'".into(),
                    data: None,
                }),
            },
            "unknown",
        ),
        (
            CodexAppServerError::Rpc {
                method: "turn/start".into(),
                id: JsonRpcId::Number(3),
                error: Box::new(JsonRpcError {
                    code: -32603,
                    message: "Persisting turn failed: SQLITE_FULL".into(),
                    data: None,
                }),
            },
            "guest_home_filesystem_full",
        ),
        (
            CodexAppServerError::Rpc {
                method: "turn/start".into(),
                id: JsonRpcId::Number(3),
                error: Box::new(JsonRpcError {
                    code: -32603,
                    message: "Internal error".into(),
                    data: Some(json!({
                        "detail": "SQLITE_FULL: database or disk is full"
                    })),
                }),
            },
            "guest_home_filesystem_full",
        ),
        (
            CodexAppServerError::Rpc {
                method: "turn/start".into(),
                id: JsonRpcId::Number(3),
                error: Box::new(JsonRpcError {
                    code: -32603,
                    message: "Internal error".into(),
                    data: Some(json!({
                        "params": {"prompt": "Explain SQLITE_FULL"}
                    })),
                }),
            },
            "unknown",
        ),
        (
            CodexAppServerError::Disconnected {
                method: "turn/start".into(),
            },
            "guest_home_filesystem_full",
        ),
    ] {
        let failure = failure_diagnostics::select_cli_failure(&config, None, &Err(error.into()))
            .expect("RPC failure");
        let request = record_first_completion(
            server,
            &guest_paths,
            config.clone(),
            1,
            CompletionState {
                last_event_sequence: None,
                failure_message: Some(&failure.message),
                disk_evidence: failure.disk_evidence,
                failure_diagnostic: Some(failure.diagnostic),
                session_metadata: Some(&codex_metadata),
            },
        )
        .await?;
        assert_eq!(
            request["failureReason"], expected_reason,
            "{}",
            failure.message
        );
    }

    // Corroborate CLI pipe failures whether the child had already exited or
    // Guest still had to reap it. Unrelated cleanup cannot borrow disk evidence.
    for (framework, error, termination, expected_reason) in [
        (
            env::Framework::ClaudeCode,
            AgentError::Io(io::Error::from(io::ErrorKind::BrokenPipe)),
            None,
            "guest_home_filesystem_full",
        ),
        (
            env::Framework::ClaudeCode,
            AgentError::Io(io::Error::from(io::ErrorKind::BrokenPipe)),
            Some(CliTerminationReason::InitialPromptStdin),
            "guest_home_filesystem_full",
        ),
        (
            env::Framework::Pi,
            AgentError::NativeCliFailure {
                message: "Pi RPC stdout closed before the command was acknowledged".into(),
                disk_probe: CliDiskProbe::Always,
            },
            None,
            "guest_home_filesystem_full",
        ),
        (
            env::Framework::Pi,
            AgentError::NativeCliFailure {
                message: "[PI_HANDOFF_BOUNDARY_MISSING] Pi RPC stdout closed before RPC startup"
                    .into(),
                disk_probe: CliDiskProbe::Always,
            },
            Some(CliTerminationReason::StdoutIngestion),
            "guest_home_filesystem_full",
        ),
        (
            env::Framework::Pi,
            AgentError::NativeCliFailure {
                message:
                    "[PI_HANDOFF_BOUNDARY_INVALID] Pi RPC stdout was not JSON before RPC startup"
                        .into(),
                disk_probe: CliDiskProbe::IfStderrExplicit,
            },
            Some(CliTerminationReason::StdoutIngestion),
            "unknown",
        ),
        (
            env::Framework::ClaudeCode,
            AgentError::Io(io::Error::from(io::ErrorKind::NotFound)),
            None,
            "unknown",
        ),
    ] {
        let mut execution_config = config.clone();
        execution_config.framework = framework;
        execution_config.cli_agent_type = framework.agent_type().to_string();
        let result = if let Some(reason) = termination {
            Ok(cli::CliExecutionResult {
                exit_code: 1,
                cli_observed_exit: None,
                stderr_lines: Vec::new(),
                last_event_sequence: Some(23),
                event_delivery: None,
                heartbeat: None,
                jsonl_result: None,
                post_result_cleanup_jsonl_result: None,
                failure_diagnostic: None,
                control_error: Some(error),
                cli_termination: Some(CliTerminationDiagnostic::new(reason)),
                disk_full_signal: false,
            })
        } else {
            Err(error)
        };
        let failure = failure_diagnostics::select_cli_failure(&execution_config, None, &result)
            .expect("CLI I/O failure");
        let request = record_first_completion(
            server,
            &guest_paths,
            execution_config,
            1,
            CompletionState {
                last_event_sequence: Some(23),
                failure_message: Some(&failure.message),
                disk_evidence: failure.disk_evidence,
                failure_diagnostic: Some(failure.diagnostic),
                session_metadata: Some(match framework {
                    env::Framework::Pi => &metadata,
                    _ => &native_only_metadata,
                }),
            },
        )
        .await?;
        assert_eq!(
            request["failureReason"], expected_reason,
            "{}",
            failure.message
        );
    }

    assert_deferred_without_writeback(server, &guest_paths, config).await?;
    assert_eq!(std::fs::read(session_path)?, native_history);
    assert!(std::fs::read(home_probe)?.is_empty());
    Ok(())
}

// Neither a failed upload nor a cancellation may release the thread early.
async fn assert_deferred_without_writeback(
    server: &MockServer,
    paths: &paths::GuestPaths,
    mut config: env::GuestConfig,
) -> TestResult {
    use api_contracts::generated::types::webhooks::agent::complete::RequestFailureReason;
    use guest_contracts::deferred_completion::{DeferredCompletion, result_path};
    server.reset_async().await;
    let complete = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/complete");
        then.status(200);
    });
    config.defer_on_home_pressure = true;
    config.artifacts.push(env::ArtifactEnv {
        name: "workspace".into(),
        mount_path: "/home/user/missing-workspace".into(),
        storage_id: "workspace-storage".into(),
        version_id: "parent".into(),
        missing_root_policy: None,
    });
    let runtime = GuestRuntime {
        config,
        paths: paths.clone(),
        http: test_http_client(server),
        workload_containment: None,
        process_control_endpoint: None,
    };
    let config = &runtime.config;
    let telemetry = Telemetry::spawn_for_paths(paths, false);
    let diagnostic = failure_diagnostics::base_failure_diagnostic_for_config(
        config,
        FailureClass::CliExecutionError,
    );
    for (status, diagnostic, expected_exit, expected_reason) in [
        (
            42,
            Some(
                diagnostic
                    .clone()
                    .with_failure_reason(FailureReason::ProviderRateLimited),
            ),
            42,
            Some(RequestFailureReason::ProviderRateLimited),
        ),
        (0, None, 1, Some(RequestFailureReason::FinalizationFailed)),
        (
            1,
            Some(
                diagnostic.with_cli_termination(CliTerminationDiagnostic::new(
                    CliTerminationReason::UserCancellation,
                )),
            ),
            1,
            None,
        ),
    ] {
        let (exit, hints) = complete_execution(
            status,
            status,
            Duration::ZERO,
            CompletionState {
                last_event_sequence: Some(23),
                failure_message: None,
                disk_evidence: DiskEvidence::None,
                failure_diagnostic: diagnostic,
                session_metadata: None,
            },
            &telemetry,
            &runtime,
        )
        .await;
        assert_eq!(exit, expected_exit);
        assert_eq!(hints.owner, Some(CompletionOwner::Runner));
        assert!(!hints.completion_acknowledged);
        let staged = DeferredCompletion::decode(
            &std::fs::read(result_path())?,
            &config.run_id,
            &config.api_token,
        );
        let Some(DeferredCompletion::Guest {
            exit_code,
            failure_reason,
            outputs,
        }) = staged
        else {
            return Err(
                format!("missing Guest outcome for CLI status {status} without writeback").into(),
            );
        };
        assert_eq!(exit_code, expected_exit);
        assert_eq!(failure_reason, expected_reason);
        assert_eq!(outputs.last_event_sequence, Some(23));
        assert!(outputs.completion.is_none());
    }
    telemetry.shutdown().await;
    complete.assert_calls_async(0).await;
    Ok(())
}

fn native_pi_history() -> TestResult<PathBuf> {
    let directory =
        Path::new(api_contracts::generated::constants::runners::paths::CANONICAL_PI_SESSION_DIR);
    std::fs::create_dir_all(directory)?;
    let path = directory.join(format!("{SESSION_ID}.jsonl"));
    let header = json!({
        "type": "session",
        "version": 3,
        "id": SESSION_ID,
        "timestamp": "2026-11-17T07:02:27Z",
        "cwd": paths::CANONICAL_WORKING_DIR,
    });
    std::fs::write(&path, format!("{header}\n"))?;
    Ok(path)
}

fn fill_private_home() -> TestResult {
    let root_capacity = rustix::fs::fstatvfs(File::open("/")?)?;
    assert!(root_capacity.f_bavail * root_capacity.f_frsize > 1024 * 1024);
    let home = File::open("/home/user")?;
    assert_eq!(rustix::fs::fstatfs(&home)?.f_type, TMPFS_MAGIC);
    let capacity = rustix::fs::fstatvfs(&home)?;
    assert_eq!(capacity.f_blocks * capacity.f_frsize, HOME_BYTES);
    let mut filler = File::create("/home/user/pressure")?;
    let block = [0u8; 4096];
    for _ in 0..=HOME_BYTES / 4096 {
        if let Err(error) = filler.write_all(&block) {
            assert_eq!(error.raw_os_error(), Some(libc::ENOSPC));
            assert_eq!(rustix::fs::fstatvfs(&home)?.f_bavail, 0);
            return Ok(());
        }
    }
    Err(io::Error::other("private home did not reach ENOSPC within its size bound").into())
}

async fn record_first_completion(
    server: &MockServer,
    guest_paths: &paths::GuestPaths,
    config: env::GuestConfig,
    exit_code: i32,
    state: CompletionState<'_>,
) -> TestResult<serde_json::Value> {
    server.reset_async().await;
    let requests = Arc::new(std::sync::Mutex::new(Vec::new()));
    let recorded = Arc::clone(&requests);
    let complete = server.mock(|when, then| {
        when.method(POST).path("/api/webhooks/run/complete");
        then.respond_with(move |request| {
            recorded
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .push(request.body_vec());
            HttpMockResponse::builder()
                .status(200)
                .header("Content-Type", "application/json")
                .body(if exit_code == 0 {
                    r#"{"success":true,"status":"completed"}"#
                } else {
                    r#"{"success":true,"status":"failed"}"#
                })
                .build()
        });
    });
    let http = test_http_client(server);
    let telemetry = Telemetry::spawn_for_paths(guest_paths, false);
    let runtime = GuestRuntime {
        config,
        paths: guest_paths.clone(),
        http,
        workload_containment: None,
        process_control_endpoint: None,
    };
    let (actual_exit, _) = complete_execution(
        exit_code,
        exit_code,
        Duration::ZERO,
        state,
        &telemetry,
        &runtime,
    )
    .await;
    telemetry.shutdown().await;
    assert_eq!(actual_exit, exit_code);
    complete.assert_calls_async(1).await;
    let requests = requests
        .lock()
        .map_err(|_| io::Error::other("completion recorder was poisoned"))?;
    let [first] = requests.as_slice() else {
        return Err(io::Error::other("expected exactly the first completion request").into());
    };
    Ok(serde_json::from_slice(first)?)
}
