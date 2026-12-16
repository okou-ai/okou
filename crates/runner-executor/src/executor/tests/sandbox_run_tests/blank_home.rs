use super::registry_observation::accept_application;
use super::*;
use crate::executor::tests::support::RUN_IN_SANDBOX_TEST_TIMEOUT;
use crate::idle_pool::{
    IdlePool, IdlePoolConfig, IdleUnparkResult, ParkResult, ParkedIdleCandidate,
};
use crate::test_fixtures::raw_http::{RawHttpAction, RawHttpTestServer, http_response};
use httpmock::prelude::*;
use runner_types::types::HomeReuseResult;
use std::os::unix::fs::PermissionsExt;
use tokio::net::UnixListener;
use tokio_util::sync::CancellationToken;

#[tokio::test]
async fn blank_reuses_selected_home_and_preserves_vm_identity() {
    exercise(false, false).await;
}

#[tokio::test]
async fn failed_blank_home_replacement_cancels_delivery_and_retires_proxy() {
    exercise(true, false).await;
}

#[tokio::test]
async fn invalid_blank_storage_preserves_unconsumed_home() {
    exercise(false, true).await;
}

async fn exercise(fail_replacement: bool, invalid_storage: bool) {
    let dir = tempfile::tempdir().unwrap();
    let paths = RunnerPaths::new(dir.path().join("runner"));
    let cache = HomeImageCache::new(paths.clone());
    let mut config = test_executor_config(dir.path()).await;
    config.home_cache = Some(cache.clone());
    let session = "blank-cached-home";
    let server = MockServer::start_async().await;
    let archive_get = server
        .mock_async(|when, then| {
            when.method(GET).path("/retained-storage.tar.gz");
            then.status(500);
        })
        .await;
    let mut manifest = StorageManifest {
        storages: vec![api_storage(
            "retained-storage",
            "/home/user/workspace/data",
            "v1",
            &server.url("/retained-storage.tar.gz"),
        )],
        artifacts: Vec::new(),
    };
    let fingerprints = crate::storage_fingerprints::StorageFingerprints::from_manifest(&manifest);
    let seed =
        seed_home_image_cache_with_fingerprints(&cache, &paths, session, 16, &fingerprints).await;
    let metadata = seed.parent().unwrap().join("metadata.json");
    let original_metadata = tokio::fs::read(&metadata).await.unwrap();
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let registration = if fail_replacement {
        overrides.push_home_drive_mount_result(Ok(ExecResult::new(
            64,
            Vec::new(),
            b"busy Home".to_vec(),
        )));
        let gate = MockLifecycleGate::new();
        overrides.set_home_drive_mount_lifecycle_gate(gate.clone());
        let control_dir = tempfile::Builder::new()
            .permissions(std::fs::Permissions::from_mode(0o700))
            .tempdir()
            .unwrap();
        let listener = UnixListener::bind(control_dir.path().join("control.sock")).unwrap();
        config.registry.set_control_target_for_test(
            control_dir.path().to_path_buf(),
            "blank-home-rebind".into(),
        );
        let body = storage_archive(b"fresh Storage awaiting application");
        let delivery =
            RawHttpTestServer::spawn(vec![RawHttpAction::Respond(http_response("200 OK", &body))])
                .await;
        let mut storage = api_storage(
            "fresh-storage",
            "/home/user/workspace/fresh",
            "v1",
            &format!("{}/fresh-storage.tar.gz", delivery.url()),
        );
        storage.archive_size = Some(body.len() as u64);
        manifest.storages.push(storage);
        Some((gate, control_dir, listener, delivery))
    } else {
        None
    };
    let factory = Arc::new(
        Box::new(MockSandboxFactory::with_overrides(overrides.clone())) as Box<dyn SandboxFactory>,
    );
    let id = SandboxId::new_v4();
    let candidate = ParkedIdleCandidate::blank(
        Box::new(MockSandbox::with_overrides(
            id.to_string(),
            overrides.clone(),
        )),
        factory,
        test_budget_lease(),
        id,
        "vm0/default".into(),
        "test-rootfs".into(),
        None,
    );
    let mut pool = IdlePool::new(IdlePoolConfig { max_idle: 0 });
    assert!(matches!(pool.park(candidate), ParkResult::Parked));
    let entry = pool.reserve_blank("vm0/default", &None).unwrap();
    let mut context = minimal_context();
    context.reuse_key = Some(format!("thread:home-cache-{session}"));
    context.is_first_run = Some(false);
    context.api_start_time = Some(chrono::Utc::now().timestamp_millis() as u64);
    context.storage_manifest = Some(manifest);
    if invalid_storage {
        let mut artifact = api_artifact(
            "invalid",
            "/home/user/data",
            "invalid-storage",
            "v1",
            "https://archive.invalid/test",
        );
        artifact.archive_url = None;
        context
            .storage_manifest
            .as_mut()
            .unwrap()
            .artifacts
            .push(artifact);
    }

    let IdleUnparkResult::Reused {
        sandbox,
        budget_lease: _lease,
    } = entry.try_unpark_for_run(context.run_id).await
    else {
        panic!("blank must unpark");
    };
    let params = JobParams {
        home_disk_mb: 16,
        ..default_params()
    };
    let execute = execute_job_reuse(
        *sandbox,
        context,
        &config,
        &params,
        CancellationToken::new(),
    );
    let ((outcome, telemetry), ()) = tokio::join!(execute, async {
        if let Some((gate, _control_dir, listener, mut delivery)) = registration {
            gate.wait_entered(1, Duration::from_secs(2)).await.unwrap();
            drop(accept_application(&listener).await);
            assert!(overrides.start_agent_process_calls().is_empty());
            let request = delivery
                .next_request("fresh Storage request before rebind failure")
                .await;
            assert!(request.starts_with("GET /fresh-storage.tar.gz HTTP/1.1\r\n"));
            delivery.assert_finished().await;
            let storage_lock = config.home.storage_lock("fresh-storage", "v1");
            assert!(matches!(
                runner_host::lock::try_acquire_or_busy(storage_lock.clone())
                    .await
                    .unwrap(),
                runner_host::lock::TryLock::Busy
            ));
            let registry_lock =
                runner_host::lock::acquire(dir.path().join("proxy-registry.json.lock"))
                    .await
                    .unwrap();
            gate.release_one();
            drop(
                tokio::time::timeout(
                    RUN_IN_SANDBOX_TEST_TIMEOUT,
                    runner_host::lock::acquire(storage_lock),
                )
                .await
                .expect("Storage must release its cache lock before proxy cleanup can finish")
                .unwrap(),
            );
            drop(registry_lock);
            drop(accept_application(&listener).await);
        }
    });
    assert_eq!(outcome.sandbox.as_ref().unwrap().id(), id.to_string());
    assert!(
        overrides.create_configs().is_empty(),
        "combining resources must not allocate another VM"
    );
    let replacements = overrides.home_drive_replacements();
    if invalid_storage {
        assert!(replacements.is_empty());
        assert_ne!(outcome.exit_code(), 0);
        assert!(overrides.start_agent_process_calls().is_empty());
        assert_eq!(tokio::fs::read(metadata).await.unwrap(), original_metadata);
        let registry = tokio::fs::read_to_string(dir.path().join("proxy-registry.json"))
            .await
            .unwrap();
        assert_eq!(registry, r#"{"sandboxes":{},"updatedAt":0}"#);
    } else {
        assert_eq!(replacements.len(), 1);
        assert!(
            matches!(&replacements[0].seed_image, Some(sandbox::HomeDriveSeedImage::Move(path)) if path == &seed)
        );
        assert!(
            !metadata.exists(),
            "cache discoverability must be revoked before image consumption"
        );
        if fail_replacement {
            assert_ne!(outcome.exit_code(), 0);
            assert!(overrides.start_agent_process_calls().is_empty());
            assert!(outcome.home_image.is_none());
            assert!(!outcome.sandbox_reuse_disposition.is_eligible());
            assert!(outcome.network_log_session.is_none());
            assert!(
                !config
                    .network_log_manager
                    .append_for_ip(
                        &outcome.source_ip,
                        serde_json::json!({"event": "after-failed-rebind"}),
                    )
                    .await
            );
        } else {
            assert_eq!(outcome.exit_code(), 0);
            assert_eq!(outcome.home_reuse_result, Some(HomeReuseResult::Reused));
            assert_eq!(overrides.start_agent_process_calls().len(), 1);
            assert!(
                telemetry
                    .pending_ops_with_runner_startup_snapshot()
                    .iter()
                    .any(|op| op.action_type == "api_to_spawn"
                        && op.runner_startup_path
                            == Some(crate::telemetry::RunnerStartupPath::Home))
            );
        }
        assert_proxy_registry_empty(dir.path()).await;
    }
    archive_get.assert_calls_async(0).await;
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
}

#[tokio::test]
async fn blank_without_cached_home_mounts_once_and_records_home_drive_mount() {
    exercise_blank_allocation_mount(false).await;
}

#[tokio::test]
async fn failed_blank_allocation_mount_cancels_delivery_retires_proxy_and_drops_lease() {
    exercise_blank_allocation_mount(true).await;
}

async fn exercise_blank_allocation_mount(fail_mount: bool) {
    let dir = tempfile::tempdir().unwrap();
    let paths = RunnerPaths::new(dir.path().join("runner"));
    let cache = HomeImageCache::new(paths);
    let mut config = test_executor_config(dir.path()).await;
    config.home_cache = Some(cache);
    let overrides = Arc::new(sandbox_mock::MockSandboxOverrides::new());
    let mut manifest = None;
    let registration = if fail_mount {
        overrides.push_home_drive_mount_result(Ok(ExecResult::new(
            64,
            Vec::new(),
            b"simulated blank mount failure".to_vec(),
        )));
        let gate = MockLifecycleGate::new();
        overrides.set_home_drive_mount_lifecycle_gate(gate.clone());
        let control_dir = tempfile::Builder::new()
            .permissions(std::fs::Permissions::from_mode(0o700))
            .tempdir()
            .unwrap();
        let listener = UnixListener::bind(control_dir.path().join("control.sock")).unwrap();
        config.registry.set_control_target_for_test(
            control_dir.path().to_path_buf(),
            "blank-home-mount".into(),
        );
        let body = storage_archive(b"fresh Storage awaiting blank mount");
        let delivery =
            RawHttpTestServer::spawn(vec![RawHttpAction::Respond(http_response("200 OK", &body))])
                .await;
        let mut storage = api_storage(
            "fresh-storage",
            "/home/user/workspace/fresh",
            "v1",
            &format!("{}/fresh-storage.tar.gz", delivery.url()),
        );
        storage.archive_size = Some(body.len() as u64);
        manifest = Some(StorageManifest {
            storages: vec![storage],
            artifacts: Vec::new(),
        });
        Some((gate, control_dir, listener, delivery))
    } else {
        None
    };

    let factory = Arc::new(
        Box::new(MockSandboxFactory::with_overrides(overrides.clone())) as Box<dyn SandboxFactory>,
    );
    let id = SandboxId::new_v4();
    let candidate = ParkedIdleCandidate::blank(
        Box::new(MockSandbox::with_overrides(
            id.to_string(),
            overrides.clone(),
        )),
        factory,
        test_budget_lease(),
        id,
        "vm0/default".into(),
        "test-rootfs".into(),
        None,
    );
    let mut pool = IdlePool::new(IdlePoolConfig { max_idle: 0 });
    assert!(matches!(pool.park(candidate), ParkResult::Parked));
    let entry = pool.reserve_blank("vm0/default", &None).unwrap();
    let mut context = minimal_context();
    context.reuse_key = Some("thread:blank-allocation-mount".into());
    context.storage_manifest = manifest;

    let IdleUnparkResult::Reused {
        sandbox,
        budget_lease: _lease,
    } = entry.try_unpark_for_run(context.run_id).await
    else {
        panic!("blank must unpark");
    };
    let params = JobParams {
        home_disk_mb: 16,
        restore_guest_state: false,
        ..default_params()
    };
    let execute = execute_job_reuse(
        *sandbox,
        context,
        &config,
        &params,
        CancellationToken::new(),
    );
    let ((outcome, telemetry), ()) = tokio::join!(execute, async {
        if let Some((gate, _control_dir, listener, mut delivery)) = registration {
            gate.wait_entered(1, Duration::from_secs(2)).await.unwrap();
            drop(accept_application(&listener).await);
            assert!(overrides.start_agent_process_calls().is_empty());
            let request = delivery
                .next_request("fresh Storage request before blank mount failure")
                .await;
            assert!(request.starts_with("GET /fresh-storage.tar.gz HTTP/1.1\r\n"));
            delivery.assert_finished().await;
            let storage_lock = config.home.storage_lock("fresh-storage", "v1");
            assert!(matches!(
                runner_host::lock::try_acquire_or_busy(storage_lock.clone())
                    .await
                    .unwrap(),
                runner_host::lock::TryLock::Busy
            ));
            let registry_lock =
                runner_host::lock::acquire(dir.path().join("proxy-registry.json.lock"))
                    .await
                    .unwrap();
            gate.release_one();
            drop(
                tokio::time::timeout(
                    RUN_IN_SANDBOX_TEST_TIMEOUT,
                    runner_host::lock::acquire(storage_lock),
                )
                .await
                .expect("Storage must release its cache lock before proxy cleanup can finish")
                .unwrap(),
            );
            drop(registry_lock);
            drop(accept_application(&listener).await);
        }
    });

    assert_eq!(outcome.sandbox.as_ref().unwrap().id(), id.to_string());
    assert_eq!(overrides.home_drive_mount_calls(), 1);
    assert!(overrides.home_drive_replacements().is_empty());
    if fail_mount {
        assert_ne!(outcome.exit_code(), 0);
        assert!(overrides.start_agent_process_calls().is_empty());
        assert!(outcome.home_image.is_none());
        assert!(!outcome.sandbox_reuse_disposition.is_eligible());
        assert!(outcome.network_log_session.is_none());
        assert!(
            telemetry
                .pending_ops_snapshot()
                .iter()
                .any(|(action, success, _)| action == "home_drive_mount" && !*success)
        );
    } else {
        assert_eq!(outcome.exit_code(), 0);
        assert_eq!(overrides.start_agent_process_calls().len(), 1);
        assert!(outcome.home_image.is_some());
        assert!(
            telemetry
                .pending_ops_snapshot()
                .iter()
                .any(|(action, success, _)| action == "home_drive_mount" && *success)
        );
    }
    assert_proxy_registry_empty(dir.path()).await;
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
}
