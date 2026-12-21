use super::*;
use crate::executor::tests::support::RUN_IN_SANDBOX_TEST_TIMEOUT;
use crate::executor::{ExecutionHooks, execute_job_with_prepared_notifier};
use crate::idle_pool::{
    IdlePool, IdlePoolConfig, IdleUnparkResult, ParkResult, ParkedIdleCandidate,
};
use guest_contracts::session_backup::RestoreRequest;
use httpmock::prelude::*;
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::{ApiClient, RunCancellationHandle, SessionBackupReader};
use runner_types::types::HomeReuseResult;
use serde_json::json;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

const ROUTE: &str = "/api/runners/session-backups";

#[derive(Debug, Clone, Copy, PartialEq)]
enum Start {
    Cold,
    Blank,
    Exact,
    LocalHome,
    First,
    Switched,
    NoFlags,
    MissingSwitch,
    Disabled,
    NoReader,
    Stale,
    Unpinned,
    Missing,
    Replaced,
    LostReport,
    BlankTimeout,
    Discarded,
    CancelledDuringGrant,
    Cancelled,
    CancelledLostReport,
}

#[tokio::test]
async fn session_restore_runs_once_only_on_a_continuing_double_miss() {
    use Start::*;
    for (case, reads, gets, expected) in [
        (Cold, 1, 1, HomeReuseResult::SessionRestored),
        (Blank, 1, 1, HomeReuseResult::SessionRestored),
        (Exact, 0, 0, HomeReuseResult::SandboxReused),
        (LocalHome, 0, 0, HomeReuseResult::Reused),
        (First, 0, 0, HomeReuseResult::CacheMiss),
        (Switched, 0, 0, HomeReuseResult::CacheMiss),
        (NoFlags, 0, 0, HomeReuseResult::CacheMiss),
        (MissingSwitch, 0, 0, HomeReuseResult::CacheMiss),
        (Disabled, 0, 0, HomeReuseResult::CacheMiss),
        (NoReader, 0, 0, HomeReuseResult::CacheMiss),
        (Stale, 1, 0, HomeReuseResult::CacheMiss),
        (Unpinned, 1, 0, HomeReuseResult::CacheMiss),
        (Missing, 1, 0, HomeReuseResult::CacheMiss),
        (Replaced, 1, 1, HomeReuseResult::CacheMiss),
        (LostReport, 1, 1, HomeReuseResult::CacheMiss),
        (BlankTimeout, 1, 1, HomeReuseResult::CacheMiss),
        (Discarded, 1, 1, HomeReuseResult::SandboxPrepareFallback),
        (CancelledDuringGrant, 1, 0, HomeReuseResult::CacheMiss),
        (Cancelled, 1, 1, HomeReuseResult::CacheMiss),
        (CancelledLostReport, 1, 1, HomeReuseResult::CacheMiss),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let (mut config, server) = test_executor_config_with_startup_api(dir.path()).await;
        let paths = RunnerPaths::new(dir.path().join("runner"));
        let cache = HomeImageCache::new(paths.clone());
        let mut context = minimal_context();
        context.reuse_key = Some("thread:home-cache-restore".into());
        context.is_first_run = Some(case == First);
        context.continue_session = !matches!(case, First | Switched);
        context.feature_flags = match case {
            NoFlags => None,
            MissingSwitch => Some(HashMap::from([("agentLiveProgress".into(), true)])),
            _ => Some(HashMap::from([("sessionRestore".into(), case != Disabled)])),
        };
        context.cli_agent_type = "claude-code".into();
        context.api_start_time = Some(chrono::Utc::now().timestamp_millis() as u64);
        let producer = Uuid::new_v4();
        let identity = RunnerProcessIdentity::new(Uuid::new_v4(), 7).unwrap();
        let params = JobParams {
            required_home_source_run_id: (case == Stale).then(RunId::new_v4),
            home_disk_mb: if case == Cold { 64 } else { 16 },
            ..default_params()
        };
        if case == LocalHome {
            seed_home_image_cache(&cache, &paths, "restore", params.home_disk_mb).await;
        }
        config.home_cache = Some(cache);
        if case != NoReader {
            config.session_backup_reader = Some(SessionBackupReader::new(
                ApiClient::new(config.http.clone(), "official".into()),
                identity,
            ));
        }
        let cancellation = RunCancellationHandle::new();
        let grant = server.mock(|when, then| {
            when.method(POST)
                .path(ROUTE)
                .header("authorization", "Bearer official")
                .json_body(json!({
                    "action":"read", "runId":context.run_id, "profile":params.profile_name,
                    "runnerId":identity.runner_id(), "heartbeatGeneration":7
                }));
            if case == Missing {
                then.status(404);
            } else {
                let etag = if case == Unpinned { "*" } else { "\"one\"" };
                let body = json!({
                    "action":"read", "url":"https://r2.example/one",
                    "headers":{"if-match":etag}, "metadata":{"sourceRunId":producer},
                });
                if case == CancelledDuringGrant {
                    let cancellation = cancellation.clone();
                    then.respond_with(move |_| {
                        // The POST reached the API, but the Runner has no grant yet.
                        assert_eq!(
                            cancellation
                                .request_cooperative_user_cancellation()
                                .now_or_never(),
                            Some(true)
                        );
                        httpmock::HttpMockResponse::builder()
                            .status(200)
                            .body(body.to_string())
                            .build()
                    });
                } else {
                    then.status(200).json_body(body);
                }
            }
        });
        let unexpected = server.mock(|when, then| {
            when.path(ROUTE);
            then.status(400);
        });
        let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
        let result = match case {
            LostReport | CancelledLostReport => ExecResult::new(0, vec![], vec![]),
            BlankTimeout => ExecResult {
                termination: ExecTermination::TimedOut,
                ..ExecResult::new(0, vec![], vec![])
            },
            _ => ExecResult::new(
                0,
                serde_json::to_vec(&json!({"restored":case != Replaced,"downloaded_bytes":42}))
                    .unwrap(),
                vec![],
            ),
        };
        overrides.add_exec_result_matcher("restore-session", result);
        if case == Discarded {
            let (completion, backing) = sandbox_mock::MockBackingProcess::channel();
            completion.confirm_exit();
            overrides.push_create_backing(backing);
            overrides.push_private_write_files_result(Err(sandbox_write_file_error(
                "No space left on device (os error 28)",
            )));
            super::disk_cleanup::full_filesystem(
                &overrides,
                guest_contracts::disk_cleanup::DiskCleanupFilesystem::Home,
            );
            super::disk_cleanup::cleanup_report(
                &overrides,
                guest_contracts::disk_cleanup::DiskCleanupFilesystem::Home,
                1024,
            );
        }
        let factory = MockSandboxFactory::with_overrides(overrides.clone());
        let id = SandboxId::new_v4();
        let cancel = CancellationToken::new();
        let (mut outcome, telemetry) = match case {
            Cancelled | CancelledLostReport => {
                let gate = MockLifecycleGate::new();
                overrides.set_exec_lifecycle_gate(gate.clone());
                let execution = execute_job_with_prepared_notifier(
                    &factory,
                    context,
                    NewSandboxDispatch {
                        id,
                        reuse_result: SandboxReuseResult::PoolMiss,
                    },
                    &config,
                    &params,
                    cancellation.signals(),
                    ExecutionHooks::none(),
                );
                tokio::pin!(execution);
                tokio::select! {
                    _ = &mut execution => panic!("Run finished before Session restore"),
                    entered = gate.wait_entered(1, RUN_IN_SANDBOX_TEST_TIMEOUT) => entered.unwrap(),
                };
                assert!(overrides.exec_calls()[0].cmd.ends_with(" restore-session"));
                cancellation.request_cooperative_user_cancellation().await;
                assert!(execution.as_mut().now_or_never().is_none());
                gate.release_one();
                tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, execution)
                    .await
                    .unwrap()
            }
            Exact => {
                let sandbox = create_overridden_sandbox(overrides.clone()).await;
                let ip = sandbox.source_ip().to_string();
                let (idle, _lease) = make_reusable_idle_sandbox(sandbox, ip, "restore").await;
                execute_job_reuse(idle, context, &config, &params, cancel).await
            }
            Blank | BlankTimeout => {
                let mut pool = IdlePool::new(IdlePoolConfig { max_idle: 0 });
                let candidate = ParkedIdleCandidate::blank(
                    Box::new(MockSandbox::with_overrides(
                        id.to_string(),
                        overrides.clone(),
                    )),
                    Arc::new(Box::new(factory)),
                    test_budget_lease(),
                    id,
                    params.profile_name.clone(),
                    params.rootfs_hash.clone(),
                    None,
                );
                assert!(matches!(pool.park(candidate), ParkResult::Parked));
                let blank = pool.reserve_blank(&params.profile_name, &None).unwrap();
                let IdleUnparkResult::Reused {
                    sandbox,
                    budget_lease: _lease,
                } = blank.try_unpark_for_run(context.run_id).await
                else {
                    panic!("unpark blank")
                };
                execute_job_reuse(*sandbox, context, &config, &params, cancel).await
            }
            _ => {
                execute_job_with_prepared_notifier(
                    &factory,
                    context,
                    NewSandboxDispatch {
                        id,
                        reuse_result: SandboxReuseResult::PoolMiss,
                    },
                    &config,
                    &params,
                    cancellation.signals(),
                    ExecutionHooks::none(),
                )
                .await
            }
        };
        let rows = telemetry.pending_rows();
        let rows = rows.as_array().unwrap();
        let restores: Vec<_> = rows
            .iter()
            .filter(|row| row["action_type"] == "runner_session_restore")
            .collect();
        assert_eq!(restores.len(), reads, "{case:?}");
        if case == CancelledDuringGrant {
            assert_eq!(restores[0]["outcome"], "cancelled");
            assert_eq!(restores[0]["session_backup_get_attempts"], 0);
        }
        if matches!(case, LostReport | BlankTimeout | CancelledLostReport) {
            assert_eq!(restores[0]["outcome"], "uncertain");
            assert_eq!(overrides.destroy_call_count(), 0, "{case:?}");
            assert_eq!(outcome.sandbox.as_ref().unwrap().id(), id.to_string());
        }
        let starts: Vec<_> = rows
            .iter()
            .filter(|row| row["action_type"] == "runner_sandbox_startup")
            .collect();
        if matches!(case, CancelledDuringGrant | Cancelled | CancelledLostReport) {
            assert!(starts.is_empty());
            assert_eq!(outcome.exit_code(), EXIT_SIGKILL);
            assert!(outcome.home_reuse_result.is_none());
            assert!(outcome.startup_report.is_none());
            assert!(overrides.start_agent_process_calls().is_empty());
        } else {
            assert_eq!(outcome.exit_code(), 0, "{case:?} {:?}", outcome.error());
            assert_eq!(starts.len(), 1, "{case:?}");
            assert_eq!(starts[0]["home_reuse_result"], expected.as_wire());
            if expected == HomeReuseResult::SessionRestored {
                assert!(starts[0].get("reason").is_none());
            }
            if matches!(case, Cold | Blank | LostReport | BlankTimeout) {
                let path = if matches!(case, Blank | BlankTimeout) {
                    "blank"
                } else {
                    "cold"
                };
                assert_eq!(starts[0]["runner_startup_path"], path);
            }
            assert_eq!(outcome.home_reuse_result, Some(expected), "{case:?}");
            assert_eq!(overrides.start_agent_process_calls().len(), 1, "{case:?}");
            outcome.startup_report.take().unwrap().finish().await;
        }
        assert_eq!(overrides.home_drive_replacements().len(), 0);
        if case == Cold {
            assert_eq!(
                overrides.create_configs()[0]
                    .home_drive
                    .as_ref()
                    .unwrap()
                    .size_mb,
                64
            );
        }
        let calls: Vec<_> = overrides
            .exec_calls()
            .into_iter()
            .filter(|call| call.cmd.ends_with(" restore-session"))
            .collect();
        assert_eq!(calls.len(), gets, "{case:?}");
        if let Some(call) = calls.first() {
            assert!(!call.sudo);
            let input = call.stdin_bytes.as_deref().unwrap();
            let request: RestoreRequest = serde_json::from_slice(input).unwrap();
            assert_eq!(request.source_run_id, producer);
            assert_eq!(request.if_match, "\"one\"");
            assert_eq!(request.framework, "claude-code");
            assert!(!std::str::from_utf8(input).unwrap().contains("official"));
        }
        grant.assert_calls_async(reads).await;
        unexpected.assert_calls_async(0).await;
        telemetry.flush().await;
        config.background_fill.shutdown().await;
        config.decoded_cache.shutdown().await;
    }
}
