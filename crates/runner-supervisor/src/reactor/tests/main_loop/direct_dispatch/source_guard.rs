use super::*;
use crate::home_image_cache::HomeImageCache;
use crate::idle_pool::{ParkResult, ParkedIdleCandidate};
use crate::reactor::tests::support::{
    HomePromotionSeedSpec, TestParkedIdleCandidateSpec, seed_idle_pool_with_history_generation,
    seed_idle_pool_with_home_promotion_for_run, seed_idle_pool_with_overrides_and_source,
    seed_idle_pool_with_timing,
};
use runner_host::paths::RunnerPaths;
use sandbox::SandboxId;
use sandbox_mock::{MockLifecycleGate, MockSandbox, MockSandboxFactory, MockSandboxOverrides};

const WAIT: Duration = Duration::from_secs(5);
const IMAGE_BYTES: u64 = 1024 * 1024;

#[derive(Clone, Copy)]
enum DispatchSourceCase {
    CompletedPredecessorMismatch,
    PreferredHomeCheckoutMismatch,
    CompletedPredecessorMatch,
    MissingHint,
}

#[tokio::test]
async fn http_dispatch_rejects_mismatched_parked_vm_and_keeps_matching_and_unhinted_reuse() {
    for case in [
        DispatchSourceCase::CompletedPredecessorMismatch,
        DispatchSourceCase::PreferredHomeCheckoutMismatch,
        DispatchSourceCase::CompletedPredecessorMatch,
        DispatchSourceCase::MissingHint,
    ] {
        let (mut config, env) = mock_run_config(test_profiles(), 8, 16384, 2);
        config.provider.provider =
            Arc::new(SuppliedProvider(config.provider.provider.clone(), None));
        let budget = config.capacity.budget.clone();
        let peer = super::super::startup::configure_public_ingress(&mut config).await;
        let identity = config.runner.identity;
        let socket = config
            .paths
            .home
            .ingress_dir()
            .join(format!("{}.sock", identity.runner_id()));
        let runner = tokio::spawn(run(config));
        peer.wait_connected().await;
        peer.allow_health();
        wait_status_mode(&env._temp_dir.path().join("status.json"), "running", WAIT).await;

        let reuse_key = "thread:source-guard-repro";
        let run_a = RunId::new_v4();
        let run_b = RunId::new_v4();
        let seeded_a = seed_idle_pool_with_history_generation(
            &env.idle_pool,
            &budget,
            reuse_key,
            "vm0/default",
            2,
            4096,
            run_a,
        )
        .await;

        let run_c = RunId::new_v4();
        let mut body = envelope(&env, identity, run_c);
        body["executionContext"]["reuseKey"] = json!(reuse_key);
        body["executionContext"]["continueSession"] = json!(true);
        match case {
            DispatchSourceCase::CompletedPredecessorMismatch => {
                body["completedPredecessorRunId"] = json!(run_b);
            }
            DispatchSourceCase::PreferredHomeCheckoutMismatch => {
                body["preferredHomeCheckout"] = json!({
                    "predecessorRunId": run_b,
                    "waitUntil": crate::ingress::dispatch::now_ms() + 1_000,
                });
            }
            DispatchSourceCase::CompletedPredecessorMatch => {
                body["completedPredecessorRunId"] = json!(run_a);
            }
            DispatchSourceCase::MissingHint => {}
        }

        assert_eq!(
            client(&socket, identity, run_c, &body.to_string()).await.2["disposition"],
            "accepted"
        );
        let completed = env.handle.wait_completion(run_c, WAIT).await.unwrap();
        assert_eq!(completed.exit_code, 0);
        match case {
            DispatchSourceCase::CompletedPredecessorMismatch
            | DispatchSourceCase::PreferredHomeCheckoutMismatch => {
                assert_ne!(
                    completed.sandbox_id,
                    Some(seeded_a),
                    "mismatched predecessor must never resume parked VM from another producer"
                );
            }
            DispatchSourceCase::CompletedPredecessorMatch | DispatchSourceCase::MissingHint => {
                assert_eq!(
                    completed.sandbox_id,
                    Some(seeded_a),
                    "matching predecessor and unhinted dispatches must keep fast parked reuse"
                );
            }
        }

        peer.shutdown().await;
        shutdown(&env, runner).await;
        wait_cancel_token_removed(&env.run_registry, run_c, WAIT).await;
        wait_budget_count(&budget, 0, WAIT).await;
    }
}

#[tokio::test]
async fn mismatched_parked_vm_releases_home_entry_lock_without_promoting_stale_home() {
    let execution = MockLifecycleGate::new();
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(execution.clone());
    runner_lifecycle::home_promotion::test_support::add_healthy_cache_preparation_matcher(
        &overrides,
    );
    let mut profiles = test_profiles();
    profiles.get_mut("vm0/default").unwrap().home_disk_mb = 1;
    let (mut config, env) =
        mock_run_config_with_overrides(profiles, 8, 16384, 2, overrides.clone());
    config.provider.provider = Arc::new(SuppliedProvider(config.provider.provider.clone(), None));
    let budget = config.capacity.budget.clone();
    let paths = RunnerPaths::new(config.paths.base_dir.clone());
    let cache = HomeImageCache::shared(paths.clone(), &config.paths.home, &config.runner.group);
    Arc::get_mut(&mut config.exec_config).unwrap().home_cache = Some(cache.clone());

    let reuse_key = "thread:source-guard-home-lock";
    let run_a = RunId::new_v4();
    let run_b = RunId::new_v4();
    let seeded_a = seed_idle_pool_with_home_promotion_for_run(
        &env.idle_pool,
        &budget,
        &cache,
        &paths,
        run_a,
        HomePromotionSeedSpec {
            reuse_key,
            profile_name: "vm0/default",
            vcpu: 2,
            memory_mb: 4096,
            image_size_bytes: IMAGE_BYTES,
        },
    )
    .await;

    let peer = super::super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(&env._temp_dir.path().join("status.json"), "running", WAIT).await;

    let run_c = RunId::new_v4();
    let mut body = envelope(&env, identity, run_c);
    body["executionContext"]["reuseKey"] = json!(reuse_key);
    body["executionContext"]["continueSession"] = json!(true);
    body["completedPredecessorRunId"] = json!(run_b);

    assert_eq!(
        client(&socket, identity, run_c, &body.to_string()).await.2["disposition"],
        "accepted"
    );
    execution.wait_entered(1, WAIT).await.unwrap();

    let created = overrides
        .create_configs()
        .last()
        .cloned()
        .expect("fresh sandbox created for C");
    assert_ne!(created.id, seeded_a);
    assert!(
        created
            .home_drive
            .as_ref()
            .and_then(|drive| drive.seed_image.as_ref())
            .is_none(),
        "C must see a clean Home miss rather than mounting stale A"
    );

    // Populate C's active home image so shutdown drain can promote C if and only
    // if C acquired the HomeEntryLock released by retiring stale A.
    let active_image = paths.active_home_image(&created.id);
    tokio::fs::create_dir_all(active_image.parent().unwrap())
        .await
        .unwrap();
    tokio::fs::write(&active_image, vec![0x42; IMAGE_BYTES as usize])
        .await
        .unwrap();

    execution.release_one();
    let completed = env.handle.wait_completion(run_c, WAIT).await.unwrap();
    assert_eq!(completed.exit_code, 0);
    assert_eq!(completed.sandbox_id, Some(created.id));

    peer.shutdown().await;
    shutdown(&env, runner).await;
    wait_cancel_token_removed(&env.run_registry, run_c, WAIT).await;
    wait_budget_count(&budget, 0, WAIT).await;

    let held = cache.held_home_states().await;
    assert_eq!(held.len(), 1);
    assert_eq!(held[0].reuse_key, reuse_key);
    assert_eq!(
        held[0].home_caches[0].source_run_id, run_c,
        "releasing stale A's HomeEntryLock must let C acquire the lock and publish C's Home"
    );
}

#[tokio::test]
async fn blank_with_changed_device_limits_releases_stale_home_entry_lock() {
    let execution = MockLifecycleGate::new();
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(execution.clone());
    runner_lifecycle::home_promotion::test_support::add_healthy_cache_preparation_matcher(
        &overrides,
    );
    let mut profiles = test_profiles();
    profiles.get_mut("vm0/default").unwrap().home_disk_mb = 1;
    let rootfs_hash = profiles["vm0/default"].rootfs_hash.clone();
    let rate_limits = sandbox::DeviceRateLimits {
        block: sandbox::BlockRateLimits {
            bandwidth_bytes_per_sec: 100 * 1024 * 1024,
            ops_per_sec: 10_000,
        },
        network: sandbox::NetworkRateLimits {
            rx_bytes_per_sec: 50 * 1024 * 1024,
            tx_bytes_per_sec: 25 * 1024 * 1024,
        },
    };
    let (mut config, env) =
        mock_run_config_with_overrides(profiles, 8, 16384, 2, overrides.clone());
    config.capacity.device_rate_limits = Some(rate_limits.clone());
    config.provider.provider = Arc::new(SuppliedProvider(config.provider.provider.clone(), None));
    let budget = config.capacity.budget.clone();
    let paths = RunnerPaths::new(config.paths.base_dir.clone());
    let cache = HomeImageCache::shared(paths.clone(), &config.paths.home, &config.runner.group);
    Arc::get_mut(&mut config.exec_config).unwrap().home_cache = Some(cache.clone());

    let reuse_key = "thread:source-guard-blank-rate-limits";
    let run_a = RunId::new_v4();
    let run_b = RunId::new_v4();
    // Stale A was parked with device_rate_limits=None while holding HomeEntryLock.
    let stale_a = seed_idle_pool_with_home_promotion_for_run(
        &env.idle_pool,
        &budget,
        &cache,
        &paths,
        run_a,
        HomePromotionSeedSpec {
            reuse_key,
            profile_name: "vm0/default",
            vcpu: 2,
            memory_mb: 4096,
            image_size_bytes: IMAGE_BYTES,
        },
    )
    .await;

    // A Blank VM matches C's new device_rate_limits so admission picks Blank directly.
    let blank_id = SandboxId::new_v4();
    let blank = ParkedIdleCandidate::blank(
        Box::new(MockSandbox::with_overrides(
            blank_id.to_string(),
            overrides.clone(),
        )),
        Arc::new(Box::new(MockSandboxFactory::with_overrides(
            overrides.clone(),
        ))),
        ResourceBudget::try_reserve_lease(&budget, 2, 4096).unwrap(),
        blank_id,
        "vm0/default".into(),
        rootfs_hash,
        Some(rate_limits),
    );
    assert!(matches!(
        env.idle_pool.lock().await.park(blank),
        ParkResult::Parked
    ));

    let peer = super::super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(&env._temp_dir.path().join("status.json"), "running", WAIT).await;

    let run_c = RunId::new_v4();
    let mut body = envelope(&env, identity, run_c);
    body["executionContext"]["reuseKey"] = json!(reuse_key);
    body["executionContext"]["continueSession"] = json!(true);
    body["completedPredecessorRunId"] = json!(run_b);

    assert_eq!(
        client(&socket, identity, run_c, &body.to_string()).await.2["disposition"],
        "accepted"
    );
    execution.wait_entered(1, WAIT).await.unwrap();

    assert_ne!(blank_id, stale_a);
    let active_image = paths.active_home_image(&blank_id);
    tokio::fs::create_dir_all(active_image.parent().unwrap())
        .await
        .unwrap();
    tokio::fs::write(&active_image, vec![0x42; IMAGE_BYTES as usize])
        .await
        .unwrap();

    execution.release_one();
    let completed = env.handle.wait_completion(run_c, WAIT).await.unwrap();
    assert_eq!(completed.exit_code, 0);
    assert_eq!(completed.sandbox_id, Some(blank_id));

    peer.shutdown().await;
    shutdown(&env, runner).await;
    wait_cancel_token_removed(&env.run_registry, run_c, WAIT).await;
    wait_budget_count(&budget, 0, WAIT).await;

    let held = cache.held_home_states().await;
    assert_eq!(held.len(), 1);
    assert_eq!(held[0].reuse_key, reuse_key);
    assert_eq!(
        held[0].home_caches[0].source_run_id, run_c,
        "Blank selection with changed device_rate_limits must still release stale A's HomeEntryLock"
    );
}

#[tokio::test]
async fn tight_capacity_retires_mismatched_vm_before_unrelated_thread_and_handles_cancellation() {
    let execution = MockLifecycleGate::new();
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(execution.clone());
    // Usable capacity fits exactly two 2-vCPU / 4096-MiB sandboxes (1 vCPU reserved for host).
    let (mut config, env) =
        mock_run_config_with_overrides(test_profiles(), 5, 8192, 2, overrides.clone());
    config.provider.provider = Arc::new(SuppliedProvider(config.provider.provider.clone(), None));
    let budget = config.capacity.budget.clone();

    let now = std::time::Instant::now();
    let unrelated_key = "thread:healthy-unrelated";
    let target_key = "thread:stale-target";
    let run_a = RunId::new_v4();
    let run_b = RunId::new_v4();
    seed_idle_pool_with_timing(
        &env.idle_pool,
        &budget,
        TestParkedIdleCandidateSpec {
            reuse_key: unrelated_key,
            profile_name: "vm0/default",
            vcpu: 2,
            memory_mb: 4096,
            source_run_id: None,
            parked_at: now - Duration::from_secs(60),
        },
    )
    .await;
    let stale_a = seed_idle_pool_with_overrides_and_source(
        &env.idle_pool,
        &budget,
        &overrides,
        target_key,
        "vm0/default",
        (2, 4096),
        run_a,
    )
    .await;
    assert_eq!(budget.allocated(), (4, 8192, 2));

    let peer = super::super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(&env._temp_dir.path().join("status.json"), "running", WAIT).await;

    let run_c = RunId::new_v4();
    let mut body = envelope(&env, identity, run_c);
    body["executionContext"]["reuseKey"] = json!(target_key);
    body["executionContext"]["continueSession"] = json!(true);
    body["completedPredecessorRunId"] = json!(run_b);

    assert_eq!(
        client(&socket, identity, run_c, &body.to_string()).await.2["disposition"],
        "accepted"
    );
    execution.wait_entered(1, WAIT).await.unwrap();

    assert_eq!(
        env.idle_pool.lock().await.held_reuse_keys(),
        vec![unrelated_key],
        "stale A must be retired for capacity before evicting older healthy threads"
    );
    let active_id = overrides.create_configs().last().unwrap().id;
    assert_ne!(active_id, stale_a);

    env.run_registry
        .handle(run_c)
        .await
        .expect("running C registered")
        .request_hard_cancellation()
        .await;
    execution.release_one();
    let completed = env.handle.wait_completion(run_c, WAIT).await.unwrap();
    assert_eq!(completed.sandbox_id, Some(active_id));

    peer.shutdown().await;
    shutdown(&env, runner).await;
    wait_cancel_token_removed(&env.run_registry, run_c, WAIT).await;
    wait_budget_count(&budget, 0, WAIT).await;
}

#[derive(Clone, Copy)]
enum LateParkCase {
    FreshRecheckMismatch,
    BlankUpgradeMismatch,
    BlankUpgradeMatch,
}

#[tokio::test]
async fn recheck_and_blank_upgrade_enforce_required_source_run_id() {
    for case in [
        LateParkCase::FreshRecheckMismatch,
        LateParkCase::BlankUpgradeMismatch,
        LateParkCase::BlankUpgradeMatch,
    ] {
        let overrides = Arc::new(MockSandboxOverrides::new());
        let bind_gate = StartLoopTestGate::default();
        let profiles = test_profiles();
        let rootfs_hash = profiles["vm0/default"].rootfs_hash.clone();
        let (mut config, env) =
            mock_run_config_with_overrides(profiles, 8, 16384, 2, overrides.clone());
        config.provider.provider = Arc::new(SuppliedProvider(
            config.provider.provider.clone(),
            Some(bind_gate.clone()),
        ));
        let budget = config.capacity.budget.clone();

        let blank_id = if matches!(
            case,
            LateParkCase::BlankUpgradeMismatch | LateParkCase::BlankUpgradeMatch
        ) {
            let id = SandboxId::new_v4();
            let blank = ParkedIdleCandidate::blank(
                Box::new(MockSandbox::with_overrides(
                    id.to_string(),
                    overrides.clone(),
                )),
                Arc::new(Box::new(MockSandboxFactory::with_overrides(
                    overrides.clone(),
                ))),
                ResourceBudget::try_reserve_lease(&budget, 2, 4096).unwrap(),
                id,
                "vm0/default".into(),
                rootfs_hash,
                None,
            );
            assert!(matches!(
                env.idle_pool.lock().await.park(blank),
                ParkResult::Parked
            ));
            Some(id)
        } else {
            None
        };

        let peer = super::super::startup::configure_public_ingress(&mut config).await;
        let identity = config.runner.identity;
        let socket = config
            .paths
            .home
            .ingress_dir()
            .join(format!("{}.sock", identity.runner_id()));
        let runner = tokio::spawn(run(config));
        peer.wait_connected().await;
        peer.allow_health();
        wait_status_mode(&env._temp_dir.path().join("status.json"), "running", WAIT).await;

        let reuse_key = "thread:source-guard-late-park";
        let run_a = RunId::new_v4();
        let run_b = RunId::new_v4();
        let run_c = RunId::new_v4();
        let mut body = envelope(&env, identity, run_c);
        body["executionContext"]["reuseKey"] = json!(reuse_key);
        body["executionContext"]["continueSession"] = json!(true);
        body["completedPredecessorRunId"] = json!(run_b);
        let body_str = body.to_string();

        let socket_for_req = socket.clone();
        let dispatch_task =
            tokio::spawn(async move { client(&socket_for_req, identity, run_c, &body_str).await });
        // `bind_supplied` runs after resource selection (Fresh or Blank) and
        // before `prepare_accepted_job` runs `try_reuse_from_pool` / `activate_reserved_idle`.
        bind_gate
            .wait_entered(WAIT, "bind_supplied after admission selection")
            .await;

        let late_source = match case {
            LateParkCase::FreshRecheckMismatch | LateParkCase::BlankUpgradeMismatch => run_a,
            LateParkCase::BlankUpgradeMatch => run_b,
        };
        let late_sandbox_id = seed_idle_pool_with_overrides_and_source(
            &env.idle_pool,
            &budget,
            &overrides,
            reuse_key,
            "vm0/default",
            (2, 4096),
            late_source,
        )
        .await;

        bind_gate.release();
        let (_, _, response) = dispatch_task.await.unwrap();
        assert_eq!(response["disposition"], "accepted");

        let completed = env.handle.wait_completion(run_c, WAIT).await.unwrap();
        assert_eq!(completed.exit_code, 0);
        match case {
            LateParkCase::FreshRecheckMismatch => {
                assert_ne!(
                    completed.sandbox_id,
                    Some(late_sandbox_id),
                    "fresh pre-activation recheck must reject late-parked mismatched VM"
                );
            }
            LateParkCase::BlankUpgradeMismatch => {
                assert_eq!(
                    completed.sandbox_id, blank_id,
                    "blank activation must reject late-parked mismatched VM and keep blank"
                );
            }
            LateParkCase::BlankUpgradeMatch => {
                assert_eq!(
                    completed.sandbox_id,
                    Some(late_sandbox_id),
                    "blank activation must upgrade to late-parked matching predecessor VM"
                );
            }
        }

        peer.shutdown().await;
        shutdown(&env, runner).await;
        wait_cancel_token_removed(&env.run_registry, run_c, WAIT).await;
        wait_budget_count(&budget, 0, WAIT).await;
    }
}

#[tokio::test]
async fn mismatched_active_producer_does_not_hand_off_to_different_predecessor() {
    let (mut config, env) = mock_run_config(test_profiles(), 8, 16384, 2);
    config.provider.provider = Arc::new(SuppliedProvider(config.provider.provider.clone(), None));
    let budget = config.capacity.budget.clone();
    let peer = super::super::startup::configure_public_ingress(&mut config).await;
    let identity = config.runner.identity;
    let socket = config
        .paths
        .home
        .ingress_dir()
        .join(format!("{}.sock", identity.runner_id()));
    let runner = tokio::spawn(run(config));
    peer.wait_connected().await;
    peer.allow_health();
    wait_status_mode(&env._temp_dir.path().join("status.json"), "running", WAIT).await;

    let reuse_key = "thread:source-guard-active-producer";
    let run_a = RunId::new_v4();
    let run_b = RunId::new_v4();
    let stale_producer = finalizing_producer(&env, run_a, reuse_key);

    let run_c = RunId::new_v4();
    let mut body = envelope(&env, identity, run_c);
    body["executionContext"]["reuseKey"] = json!(reuse_key);
    body["executionContext"]["continueSession"] = json!(true);
    body["completedPredecessorRunId"] = json!(run_b);

    assert_eq!(
        client(&socket, identity, run_c, &body.to_string()).await.2["disposition"],
        "accepted"
    );
    let completed = env.handle.wait_completion(run_c, WAIT).await.unwrap();
    assert_eq!(completed.exit_code, 0);
    assert!(
        !stale_producer
            .reuse_publisher()
            .handoff_signal()
            .accept_if_requested(),
        "stale active producer A must never receive a handoff request when B is expected"
    );

    drop(stale_producer);
    peer.shutdown().await;
    shutdown(&env, runner).await;
    wait_cancel_token_removed(&env.run_registry, run_c, WAIT).await;
    wait_budget_count(&budget, 0, WAIT).await;
}
