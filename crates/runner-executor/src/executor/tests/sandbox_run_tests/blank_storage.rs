use super::*;
use crate::executor::reused_sandbox::{ReusedStorageRestore, prepare_reused_with_storage};
use crate::executor::tests::support::RUN_IN_SANDBOX_TEST_TIMEOUT;
use crate::executor::{RunnerError, SandboxReuseDisposition, SandboxReuseTerminal};
use crate::idle_pool::IdleSandboxKind;
use guest_contracts::agent_instructions::{InstructionCheck, RestoredInstructionCheck};
use runner_provider::RunCancellationHandle;
use runner_types::storage_manifest::InstructionFile;
use runner_types::types::{HomeReuseResult, SandboxStartupPath};
use sandbox_mock::MockSandboxOverrides;
use tokio::sync::oneshot;
use tokio_util::sync::CancellationToken;

fn blank_start() -> RunStart<'static> {
    RunStart {
        restore_guest_state: true,
        reuse_result: SandboxReuseResult::PoolMiss,
        home_reuse_result: HomeReuseResult::NotConfigured,
        sandbox_startup_path: SandboxStartupPath::Blank,
        prev_storage: None,
    }
}

fn blank_run<'a>(
    factory: &'a MockSandboxFactory,
    params: &'a JobParams,
    sandbox: Box<dyn Sandbox>,
) -> ReusedSandboxRun<'a> {
    ReusedSandboxRun {
        sandbox_id: sandbox.id().parse().unwrap(),
        factory,
        params,
        source_ip: sandbox.source_ip().to_owned(),
        sandbox,
        home_image: None,
        kind: IdleSandboxKind::Blank,
    }
}

fn blank_storage_context() -> runner_types::types::ExecutionContext {
    let mut context = minimal_context();
    context.storage_manifest = Some(StorageManifest {
        storages: vec![api_storage(
            "blank-storage",
            "/data",
            "v1",
            "https://storage.example/blank.tar.gz",
        )],
        artifacts: Vec::new(),
    });
    context
}

#[tokio::test]
async fn blank_with_decoded_storage_restores_once_and_launches() {
    reused_with_decoded_storage_restores_once_and_launches(IdleSandboxKind::Blank).await;
}

#[tokio::test]
async fn exact_with_decoded_storage_consumes_fused_instruction_check() {
    reused_with_decoded_storage_restores_once_and_launches(IdleSandboxKind::Exact).await;
}

async fn reused_with_decoded_storage_restores_once_and_launches(kind: IdleSandboxKind) {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(MockSandboxOverrides::new());
    let factory = MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let archive = config.home.storage_cache_dir("blank-storage", "v1");
    std::fs::create_dir_all(&archive).unwrap();
    std::fs::write(
        archive.join("archive.tar.gz"),
        storage_archive(b"blank data"),
    )
    .unwrap();
    drop(
        runner_host::lock::acquire(config.home.storage_lock("blank-storage", "v1"))
            .await
            .unwrap(),
    );
    config
        .decoded_cache
        .warm_from_archive("blank-storage", "v1")
        .await
        .unwrap();
    std::fs::remove_file(archive.join("archive.tar.gz")).unwrap();

    let mut context = blank_storage_context();
    let exact = kind == IdleSandboxKind::Exact;
    if exact {
        let mount = "/home/user/.vm0/agent-instructions/codex";
        context.cli_agent_type = "codex".into();
        context.instruction_file = Some(InstructionFile {
            storage_mount: mount.into(),
        });
        context
            .storage_manifest
            .as_mut()
            .unwrap()
            .storages
            .push(api_storage(
                "instructions",
                mount,
                "v1",
                "https://storage.example/instructions.tar.gz",
            ));
        overrides.push_guest_state_restore_result(Ok(ExecResult::new(
            RestoredInstructionCheck::Current as i32,
            Vec::new(),
            Vec::new(),
        )));
    }
    let mut previous = context.storage_fingerprints();
    previous.storages.remove("/data");
    let start = if exact {
        RunStart {
            restore_guest_state: true,
            reuse_result: SandboxReuseResult::Reused,
            home_reuse_result: HomeReuseResult::SandboxReused,
            sandbox_startup_path: SandboxStartupPath::Sandbox,
            prev_storage: Some(&previous),
        }
    } else {
        blank_start()
    };
    let mut telemetry = test_telemetry(&config, &context);
    let params = default_params();
    let mut run = blank_run(&factory, &params, sandbox);
    run.kind = kind;
    let outcome = execute_reused_sandbox(
        run,
        &context,
        &config,
        start,
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::new(CancellationToken::new(), None),
            prepare_run_payload_for_run(&context).unwrap(),
        ),
    )
    .await;

    assert_eq!(outcome.exit_code(), 0, "{:?}", outcome.error());
    assert_eq!(overrides.home_drive_mount_calls(), u32::from(!exact));
    let restores = overrides.guest_state_restore_calls();
    let [restore] = restores.as_slice() else {
        panic!("expected one Guest restore");
    };
    assert_eq!(restore.instruction_check.is_some(), exact);
    assert!(overrides.agent_instructions_calls().is_empty());
    assert_eq!(overrides.start_agent_process_calls().len(), 1);
    let manifests = overrides.storage_manifest_calls();
    let [manifest] = manifests.as_slice() else {
        panic!("expected one Storage apply");
    };
    let (_, payload) =
        guest_contracts::storage_files::split_input(&manifest.manifest_json).unwrap();
    let files = guest_contracts::storage_files::decode(payload).unwrap();
    assert_eq!(files[0].files[0].content, b"blank data");
    assert_proxy_registry_empty(dir.path()).await;
}

#[tokio::test]
async fn cancelled_blank_with_storage_keeps_cooperative_cancellation_outcome() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(MockSandboxOverrides::new());
    let factory = MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let context = blank_storage_context();
    let mut telemetry = test_telemetry(&config, &context);
    let params = default_params();
    let cancellation = RunCancellationHandle::new();
    cancellation.request_cooperative_user_cancellation().await;

    let outcome = execute_reused_sandbox(
        blank_run(&factory, &params, sandbox),
        &context,
        &config,
        blank_start(),
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::from_cancellation(cancellation.signals(), None),
            prepare_run_payload_for_run(&context).unwrap(),
        ),
    )
    .await;

    assert_eq!(outcome.exit_code(), EXIT_SIGKILL);
    assert_eq!(
        outcome.sandbox_reuse_disposition,
        SandboxReuseDisposition::Eligible(SandboxReuseTerminal::CooperativeCancellation)
    );
    assert!(overrides.guest_state_restore_calls().is_empty());
    assert!(overrides.storage_manifest_calls().is_empty());
    assert!(overrides.start_agent_process_calls().is_empty());
    assert_proxy_registry_empty(dir.path()).await;
}

#[tokio::test]
async fn invalid_blank_storage_is_rejected_before_proxy_registration() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(MockSandboxOverrides::new());
    let factory = MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let mut context = minimal_context();
    let mut artifact = api_artifact(
        "blank-memory",
        "/data",
        "storage-id-1",
        "v1",
        "https://storage.example/blank.tar.gz",
    );
    artifact.archive_url = None;
    context.storage_manifest = Some(StorageManifest {
        storages: Vec::new(),
        artifacts: vec![artifact],
    });
    let mut telemetry = test_telemetry(&config, &context);
    let params = default_params();
    let outcome = execute_reused_sandbox(
        blank_run(&factory, &params, sandbox),
        &context,
        &config,
        blank_start(),
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::new(CancellationToken::new(), None),
            prepare_run_payload_for_run(&context).unwrap(),
        ),
    )
    .await;

    assert!(outcome.error().unwrap().contains("missing archiveUrl"));
    assert_no_telemetry_action(&telemetry, "runner_reused_sandbox_proxy_register");
    assert!(overrides.guest_state_restore_calls().is_empty());
    assert!(overrides.start_agent_process_calls().is_empty());
    let registry: serde_json::Value =
        serde_json::from_slice(&std::fs::read(dir.path().join("proxy-registry.json")).unwrap())
            .unwrap();
    assert_eq!(registry["updatedAt"], 0);
    assert!(registry["sandboxes"].as_object().unwrap().is_empty());
}

#[tokio::test]
async fn reused_storage_failure_settles_admitted_fused_restore_and_unregisters() {
    let dir = tempfile::tempdir().unwrap();
    let config = test_executor_config(dir.path()).await;
    let overrides = Arc::new(MockSandboxOverrides::new());
    let restore_gate = MockLifecycleGate::new();
    overrides.set_guest_state_restore_lifecycle_gate(restore_gate.clone());
    let factory = MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let context = minimal_context();
    let mut controls = RunControls::new(CancellationToken::new(), None);
    let mut telemetry = test_telemetry(&config, &context);
    let params = default_params();
    let mut run = blank_run(&factory, &params, sandbox);
    run.kind = IdleSandboxKind::Exact;
    let (release_lookup, lookup_pending) = oneshot::channel();
    let (failed_lookup, failure_ready) = oneshot::channel();

    let result = tokio::time::timeout(RUN_IN_SANDBOX_TEST_TIMEOUT, async {
        let preparation = prepare_reused_with_storage(
            &run,
            &context,
            &config,
            ReusedStorageRestore::Concurrent(Some(InstructionCheck {
                framework: "codex".into(),
                check_memory_root: false,
            })),
            &mut controls,
            &mut telemetry,
            async |_, _| {
                lookup_pending.await.unwrap();
                failed_lookup.send(()).unwrap();
                Err(RunnerError::Internal("Storage lookup failed".into()))
            },
        );
        tokio::pin!(preparation);
        tokio::select! {
            _ = &mut preparation => panic!("preparation exited before Guest restore"),
            entered = restore_gate.wait_entered(1, RUN_IN_SANDBOX_TEST_TIMEOUT) => {
                entered.unwrap();
            }
        }
        release_lookup.send(()).unwrap();
        tokio::select! {
            _ = &mut preparation => panic!("accepted Guest restore was abandoned"),
            observed = failure_ready => observed.unwrap(),
        }
        assert!(futures_util::poll!(&mut preparation).is_pending());
        let registry: serde_json::Value =
            serde_json::from_slice(&std::fs::read(dir.path().join("proxy-registry.json")).unwrap())
                .unwrap();
        assert_eq!(registry["sandboxes"].as_object().unwrap().len(), 1);
        assert!(overrides.storage_manifest_calls().is_empty());
        assert!(overrides.start_agent_process_calls().is_empty());
        restore_gate.release_one();
        preparation.await
    })
    .await
    .unwrap();

    assert!(matches!(
        result,
        Err(RunnerError::Internal(error)) if error == "Storage lookup failed"
    ));
    assert!(controls.prepared_storage.is_none());
    assert_eq!(overrides.guest_state_restore_calls().len(), 1);
    assert_proxy_registry_empty(dir.path()).await;
}

#[tokio::test]
async fn blank_with_storage_mount_failure_retires_proxy_and_drops_home_lease() {
    let dir = tempfile::tempdir().unwrap();
    let paths = RunnerPaths::new(dir.path().join("runner"));
    let cache = HomeImageCache::new(paths);
    let mut config = test_executor_config(dir.path()).await;
    config.home_cache = Some(cache.clone());
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.push_home_drive_mount_result(Ok(ExecResult::new(
        64,
        Vec::new(),
        b"simulated overlap blank mount failure".to_vec(),
    )));
    let factory = MockSandboxFactory::with_overrides(Arc::clone(&overrides));
    let sandbox = create_overridden_sandbox(Arc::clone(&overrides)).await;
    let archive = config.home.storage_cache_dir("blank-storage", "v1");
    std::fs::create_dir_all(&archive).unwrap();
    std::fs::write(
        archive.join("archive.tar.gz"),
        storage_archive(b"blank data"),
    )
    .unwrap();
    drop(
        runner_host::lock::acquire(config.home.storage_lock("blank-storage", "v1"))
            .await
            .unwrap(),
    );
    config
        .decoded_cache
        .warm_from_archive("blank-storage", "v1")
        .await
        .unwrap();
    std::fs::remove_file(archive.join("archive.tar.gz")).unwrap();

    let mut context = blank_storage_context();
    context.reuse_key = Some("thread:blank-overlap-mount-fail".into());
    let params = default_params();
    let sandbox_id = sandbox.id().parse().unwrap();
    let home_image = Some(
        cache
            .lease_active(crate::home_image_cache::HomeImageLeaseRequest {
                identity: HomeImageLeaseIdentity {
                    rootfs_hash: "test-rootfs",
                    run_id: context.run_id,
                    sandbox_id,
                    profile_name: "vm0/default",
                    reuse_key: context.reuse_key(),
                    working_dir: CANONICAL_WORKING_DIR,
                    image_size_bytes: u64::from(params.home_disk_mb) * 1024 * 1024,
                },
                home_drive_available: true,
            })
            .await,
    );
    let mut run = blank_run(&factory, &params, sandbox);
    run.home_image = home_image;
    let mut telemetry = test_telemetry(&config, &context);
    let outcome = execute_reused_sandbox(
        run,
        &context,
        &config,
        blank_start(),
        &mut telemetry,
        PreparedRunInputs::new(
            RunControls::new(CancellationToken::new(), None),
            prepare_run_payload_for_run(&context).unwrap(),
        ),
    )
    .await;

    assert_ne!(outcome.exit_code(), 0);
    assert_eq!(overrides.home_drive_mount_calls(), 1);
    assert!(outcome.home_image.is_none());
    assert!(!outcome.sandbox_reuse_disposition.is_eligible());
    assert!(overrides.start_agent_process_calls().is_empty());
    assert_proxy_registry_empty(dir.path()).await;
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
}
