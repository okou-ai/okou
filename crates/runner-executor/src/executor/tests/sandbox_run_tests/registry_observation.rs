use std::os::unix::fs::PermissionsExt;

use raw_http_test_support::clock::advance_timer_phase;
use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{UnixListener, UnixStream};
use tokio_util::sync::CancellationToken;
use tokio_util::task::AbortOnDropHandle;

use super::*;
use crate::idle_pool::IdleSandboxKind;
use runner_types::types::HomeReuseResult;

const WAIT: Duration = Duration::from_secs(2);

pub(super) async fn accept_application(listener: &UnixListener) -> UnixStream {
    read_application(listener).await.0
}

async fn read_application(listener: &UnixListener) -> (UnixStream, Value) {
    tokio::time::timeout(WAIT, async {
        let (mut stream, _) = listener.accept().await.unwrap();
        let size = stream.read_u32().await.unwrap();
        let mut bytes = vec![0; size as usize];
        stream.read_exact(&mut bytes).await.unwrap();
        let request: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(request["method"], "registry.apply");
        (stream, request)
    })
    .await
    .expect("registry application request")
}

fn control_listener() -> (tempfile::TempDir, UnixListener) {
    let control_dir = tempfile::Builder::new()
        .permissions(std::fs::Permissions::from_mode(0o700))
        .tempdir()
        .unwrap();
    let listener = UnixListener::bind(control_dir.path().join("control.sock")).unwrap();
    (control_dir, listener)
}

async fn assert_spawn_before_receipt(kind: Option<IdleSandboxKind>) {
    let dir = tempfile::tempdir().unwrap();
    let (control_dir, listener) = control_listener();
    let (mut config, _startup_api) = test_executor_config_with_startup_api(dir.path()).await;
    config
        .registry
        .set_control_target_for_test(control_dir.path().to_path_buf(), "generation-1".into());
    let mut context = minimal_context();
    let params = JobParams {
        home_disk_mb: 16,
        ..default_params()
    };
    if kind.is_none() {
        let runner_paths = RunnerPaths::new(dir.path().join("runner"));
        let cache = HomeImageCache::new(runner_paths.clone());
        let session_id = "registry-observation-home";
        context.reuse_key = Some(format!("thread:home-cache-{session_id}"));
        context.local_resume_session_id = Some(session_id.into());
        seed_home_image_cache(&cache, &runner_paths, session_id, params.home_disk_mb).await;
        config.home_cache = Some(cache);
    }
    let config = Arc::new(config);
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let wait = MockLifecycleGate::new();
    overrides.set_wait_process_lifecycle_gate(wait.clone());
    let task = AbortOnDropHandle::new(tokio::spawn({
        let config = Arc::clone(&config);
        let overrides = Arc::clone(&overrides);
        async move {
            let factory = MockSandboxFactory::with_overrides(Arc::clone(&overrides));
            let mut telemetry = test_telemetry(&config, &context);
            let outcome = if let Some(kind) = kind {
                let sandbox = create_overridden_sandbox(overrides).await;
                execute_reused_sandbox(
                    ReusedSandboxRun {
                        sandbox_id: sandbox.id().parse().unwrap(),
                        factory: &factory,
                        params: &params,
                        source_ip: sandbox.source_ip().to_string(),
                        sandbox,
                        home_image: None,
                        kind,
                    },
                    &context,
                    &config,
                    RunStart {
                        sandbox_startup_path: match kind {
                            IdleSandboxKind::Exact => {
                                runner_types::types::SandboxStartupPath::Sandbox
                            }
                            IdleSandboxKind::Blank => {
                                runner_types::types::SandboxStartupPath::Blank
                            }
                        },
                        restore_guest_state: true,
                        reuse_result: match kind {
                            IdleSandboxKind::Exact => SandboxReuseResult::Reused,
                            IdleSandboxKind::Blank => SandboxReuseResult::PoolMiss,
                        },
                        home_reuse_result: match kind {
                            IdleSandboxKind::Exact => HomeReuseResult::SandboxReused,
                            IdleSandboxKind::Blank => HomeReuseResult::NotConfigured,
                        },
                        prev_storage: None,
                    },
                    &mut telemetry,
                    PreparedRunInputs::new(
                        RunControls::new(CancellationToken::new(), None),
                        prepare_run_payload_for_run(&context).unwrap(),
                    ),
                )
                .await
            } else {
                execute_new_sandbox(
                    &factory,
                    &context,
                    NewSandboxDispatch {
                        id: SandboxId::new_v4(),
                        reuse_result: SandboxReuseResult::PoolMiss,
                    },
                    &config,
                    &params,
                    &mut telemetry,
                    CancellationToken::new(),
                )
                .await
                .unwrap()
            };
            (outcome, telemetry)
        }
    }));

    let mut registration = accept_application(&listener).await;
    wait.wait_entered(1, WAIT)
        .await
        .expect("guest process must start before the registration receipt");
    assert_eq!(overrides.start_agent_process_calls().len(), 1);
    assert!(
        registration.read(&mut [0]).now_or_never().is_none(),
        "spawn must not depend on the receipt exchange timing out"
    );

    // Cleanup keeps its existing synchronous observation; finish it independently.
    drop(registration);
    wait.release_one();
    drop(accept_application(&listener).await);
    let (outcome, telemetry) = tokio::time::timeout(WAIT, task).await.unwrap().unwrap();
    assert_eq!(outcome.exit_code(), 0);
    assert_telemetry_action(
        &telemetry,
        "runner_host_cleanup_addon_observation",
        false,
        None,
    );
    assert_telemetry_action(&telemetry, "runner_host_cleanup", true, None);
    if kind.is_none() {
        assert_eq!(outcome.home_reuse_result, Some(HomeReuseResult::Reused));
    }
    assert_proxy_registry_empty(dir.path()).await;
}

#[tokio::test]
async fn host_cleanup_separates_guest_log_delay_from_registry_and_addon_wait() {
    let dir = tempfile::tempdir().unwrap();
    let (control_dir, listener) = control_listener();
    let (config, _startup_api) = test_executor_config_with_startup_api(dir.path()).await;
    config
        .registry
        .set_control_target_for_test(control_dir.path().to_path_buf(), "generation-1".into());
    let copies = MockLifecycleGate::new();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    overrides.set_copy_file_lifecycle_gate(copies.clone());
    let task = AbortOnDropHandle::new(tokio::spawn(async move {
        let mut context = minimal_context();
        // Only the input exceeds 64 KiB. The published registry is empty.
        context.firewall_token = Some("private-registry-value".repeat(4096));
        execute_job(
            &MockSandboxFactory::with_overrides(overrides),
            context,
            NewSandboxDispatch {
                id: SandboxId::new_v4(),
                reuse_result: SandboxReuseResult::PoolMiss,
            },
            &config,
            &default_params(),
            CancellationToken::new(),
        )
        .await
    }));
    drop(accept_application(&listener).await);
    copies.wait_entered(3, WAIT).await.unwrap();
    advance_timer_phase(Duration::from_millis(350)).await;
    copies.release_many(3);

    let (mut peer, request) = read_application(&listener).await;
    assert_proxy_registry_empty(dir.path()).await;
    advance_timer_phase(Duration::from_millis(800)).await;
    assert!(!task.is_finished(), "cleanup still awaits the addon");
    let digest = &request["params"]["digest"];
    let reply = serde_json::to_vec(&json!({
        "type": "result", "generation": request["generation"], "requestId": request["requestId"],
        "data": {
            "expectedDigest": digest, "state": "applied",
            "snapshot": {
                "state": "available", "digest": digest,
                "file": {"device": 1, "inode": 2, "mtimeNs": 3, "size": 4},
                "catalog": {"state": "not_used"},
                "validEntries": 0, "rejectedEntries": 0, "omittedEntries": 0,
                "entries": [], "truncated": false
            }
        }
    }))
    .unwrap();
    peer.write_u32(reply.len() as u32).await.unwrap();
    peer.write_all(&reply).await.unwrap();
    peer.shutdown().await.unwrap();

    let (outcome, telemetry) = tokio::time::timeout(WAIT, task).await.unwrap().unwrap();
    assert_eq!(outcome.exit_code(), 0);
    let rows = telemetry.pending_rows();
    let operations = rows.as_array().unwrap();
    let op = |action: &str| {
        let mut matches = operations.iter().filter(|op| op["action_type"] == action);
        let row = matches.next().unwrap_or_else(|| panic!("missing {action}"));
        assert!(matches.next().is_none(), "duplicate {action}");
        assert_eq!(row["success"], true, "{action}");
        row
    };
    let ms = |action: &str| op(action)["duration_ms"].as_u64().unwrap();
    let logs = ms("runner_host_cleanup_guest_logs");
    let addon = ms("runner_host_cleanup_addon_observation");
    let registry = ms("runner_proxy_unregister");
    assert!(logs >= 350 && addon >= 800);
    assert!(ms("runner_host_cleanup") >= logs + registry + addon);
    let publish = ms("runner_proxy_unregister_publish");
    assert!(
        publish
            >= ms("runner_proxy_unregister_publish_queue")
                + ms("runner_proxy_unregister_publish_write")
    );
    assert!(
        registry
            >= ms("runner_proxy_unregister_lock")
                + ms("runner_proxy_unregister_read")
                + ms("runner_proxy_unregister_parse")
                + ms("runner_proxy_unregister_remove")
                + ms("runner_proxy_unregister_capacity")
                + ms("runner_proxy_unregister_serialize")
                + ms("runner_proxy_unregister_digest")
                + publish
    );
    assert_eq!(
        op("runner_proxy_unregister_registry_bytes")["outcome"],
        "le_1mib"
    );
    assert_eq!(
        op("runner_proxy_unregister_registry_entries")["outcome"],
        "le_1"
    );
    let payload = rows.to_string();
    assert!(!payload.contains("private-registry-value"));
    assert!(!payload.contains(digest.as_str().unwrap()));
    assert_no_telemetry_action(&telemetry, "runner_host_cleanup_guest_rpc_shutdown");
    assert_no_telemetry_action(&telemetry, "runner_host_cleanup_connector_runtime");
}

#[tokio::test]
async fn exact_reuse_spawns_before_registry_receipt() {
    assert_spawn_before_receipt(Some(IdleSandboxKind::Exact)).await;
}

#[tokio::test]
async fn blank_reuse_spawns_before_registry_receipt() {
    assert_spawn_before_receipt(Some(IdleSandboxKind::Blank)).await;
}

#[tokio::test]
async fn home_restore_spawns_before_registry_receipt() {
    assert_spawn_before_receipt(None).await;
}
