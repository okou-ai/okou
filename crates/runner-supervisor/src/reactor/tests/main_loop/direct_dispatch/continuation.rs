use super::*;
use crate::home_image_cache::HomeImageCache;
use crate::idle_pool::{ParkResult, ParkedIdleCandidate};
use runner_host::paths::RunnerPaths;
use sandbox::{SandboxFinalExecParkHandoffPoint, SandboxId};
use sandbox_mock::{MockLifecycleGate, MockSandbox, MockSandboxFactory, MockSandboxOverrides};

const WAIT: Duration = Duration::from_secs(5);

enum Successor {
    Continue,
    Cancel,
    NewSession,
    EarlyWithBlank,
    EarlyWithColdCapacity,
}

#[tokio::test]
async fn supplied_http_early_handoff_preserves_home_over_blank_and_older_idle_vms() {
    assert_finalizing_home(Successor::EarlyWithBlank).await;
}

#[tokio::test]
async fn supplied_http_early_handoff_preserves_home_over_cold_capacity() {
    assert_finalizing_home(Successor::EarlyWithColdCapacity).await;
}

#[tokio::test]
async fn supplied_http_continuation_preserves_finalizing_home_with_a_blank_available() {
    assert_finalizing_home(Successor::Continue).await;
}

#[tokio::test]
async fn supplied_http_cancellation_releases_a_waiting_continuation_without_a_sandbox() {
    assert_finalizing_home(Successor::Cancel).await;
}

#[tokio::test]
async fn supplied_http_new_session_reuses_home_after_local_finalization() {
    assert_finalizing_home(Successor::NewSession).await;
}

async fn assert_finalizing_home(successor: Successor) {
    let execution = MockLifecycleGate::new();
    let parking = MockLifecycleGate::new();
    let overrides = Arc::new(MockSandboxOverrides::new());
    overrides.set_wait_process_lifecycle_gate(execution.clone());
    let early = matches!(
        successor,
        Successor::EarlyWithBlank | Successor::EarlyWithColdCapacity
    );
    if !early {
        overrides.set_park_lifecycle_gate(parking.clone());
    }
    let mut profiles = test_profiles();
    profiles.get_mut("vm0/default").unwrap().home_disk_mb = 1;
    let rootfs_hash = profiles["vm0/default"].rootfs_hash.clone();
    let (mut config, env) = mock_run_config_with_overrides(
        profiles,
        8,
        16384,
        if early { 3 } else { 2 },
        overrides.clone(),
    );
    // Leave room for an explicit blank and an older VM with the same reuse key.
    config.provider.provider = Arc::new(SuppliedProvider(config.provider.provider.clone(), None));
    let budget = config.capacity.budget.clone();
    let paths = RunnerPaths::new(config.paths.base_dir.clone());
    let cache = HomeImageCache::shared(paths.clone(), &config.paths.home, &config.runner.group);
    Arc::get_mut(&mut config.exec_config).unwrap().home_cache = Some(cache.clone());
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

    let reuse_key = "thread:direct-finalizing-home";
    let source = RunId::new_v4();
    let mut first = envelope(&env, identity, source);
    first["executionContext"]["reuseKey"] = json!(reuse_key);
    assert_eq!(
        client(&socket, identity, source, &first.to_string())
            .await
            .2["disposition"],
        "accepted"
    );
    execution.wait_entered(1, WAIT).await.unwrap();
    let source_sandbox = overrides.create_configs()[0].id;
    // The external sandbox mock does not allocate disks. Supply its writable
    // home at the production path; the real cache owns its entry lock.
    let image = paths.active_home_image(&source_sandbox);
    tokio::fs::create_dir_all(image.parent().unwrap())
        .await
        .unwrap();
    let mut home_bytes = vec![0x5a; 1024 * 1024];
    tokio::fs::write(&image, &home_bytes).await.unwrap();
    if !early {
        execution.release_one();
        parking.wait_entered(1, WAIT).await.unwrap();
    }

    if !matches!(successor, Successor::EarlyWithColdCapacity) {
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
            None,
        );
        assert!(matches!(
            env.idle_pool.lock().await.park(blank),
            ParkResult::Parked
        ));
    }

    if early {
        let mut predecessor = source;
        for turn in 2..=3 {
            let next_id = RunId::new_v4();
            let mut next = envelope(&env, identity, next_id);
            next["executionContext"]["reuseKey"] = json!(reuse_key);
            next["executionContext"]["continueSession"] = json!(turn == 2);
            if turn == 2 {
                next["completedPredecessorRunId"] = json!(predecessor);
            }
            if turn == 3 {
                // An older VM for this key must not displace the latest producer.
                seed_idle_pool(&env.idle_pool, &budget, reuse_key, "vm0/default", 2, 4096).await;
            } else if matches!(successor, Successor::EarlyWithColdCapacity) {
                // The producer holds the entry lock. Prefer its live VM to a disk probe.
                next["preferredHomeCheckout"] = json!({
                    "predecessorRunId": predecessor,
                    "waitUntil": crate::ingress::dispatch::now_ms() + 1_000,
                });
            }
            overrides.push_final_exec_park_handoff_point(
                SandboxFinalExecParkHandoffPoint::BeforeBalloon,
            );
            assert_eq!(
                client(&socket, identity, next_id, &next.to_string())
                    .await
                    .2["disposition"],
                "accepted"
            );
            // Keep the previous run in Pending until its successor requests the VM.
            env.start_observer
                .wait_finalizing_handoff_requested(predecessor, next_id, WAIT)
                .await;
            if turn == 2 {
                // The API has accepted completion, but the Guest has not exited yet.
                raw_http_test_support::clock::advance_timer_phase(Duration::from_millis(1360))
                    .await;
            }
            execution.release_one();
            execution.wait_entered(turn, WAIT).await.unwrap();
            let completed = env.handle.wait_completion(predecessor, WAIT).await.unwrap();
            assert_eq!(completed.sandbox_id, Some(source_sandbox));
            assert_eq!(completed.exit_code, 0);
            assert_eq!(
                overrides.completed_final_exec_park_handoff_points().len(),
                usize::try_from(turn - 1).unwrap(),
                "the successor must take the writable Home before the predecessor parks"
            );
            assert_eq!(tokio::fs::read(&image).await.unwrap(), home_bytes);
            home_bytes[0] += 1;
            tokio::fs::write(&image, &home_bytes).await.unwrap();
            predecessor = next_id;
        }
        execution.release_one();
        let last = env.handle.wait_completion(predecessor, WAIT).await.unwrap();
        assert_eq!(last.sandbox_id, Some(source_sandbox));
        assert_eq!(last.exit_code, 0);
        peer.shutdown().await;
        shutdown(&env, runner).await;
        wait_budget_count(&budget, 0, WAIT).await;
        let held = cache.held_home_states().await;
        assert_eq!(held.len(), 1);
        assert_eq!(held[0].home_caches[0].source_run_id, predecessor);
        return;
    }

    let run_id = RunId::new_v4();
    let mut next = envelope(&env, identity, run_id);
    next["executionContext"]["reuseKey"] = json!(reuse_key);
    next["executionContext"]["continueSession"] =
        json!(!matches!(successor, Successor::NewSession));
    let next = next.to_string();
    assert_eq!(
        client(&socket, identity, run_id, &next).await.2["disposition"],
        "accepted"
    );

    // Either causal event lets the baseline finish: before the repair the
    // second process starts on the blank, and the completion identity below
    // exposes the lost home continuity. No elapsed delay creates the race.
    tokio::select! {
        () = env.start_observer.wait_finalizing_handoff_requested(source, run_id, WAIT) => {}
        entered = execution.wait_entered(2, WAIT) => { entered.unwrap(); }
    }

    if matches!(successor, Successor::Cancel) {
        env.cancel_tokens
            .handle(run_id)
            .await
            .unwrap()
            .request_hard_cancellation()
            .await;
        let cancelled = env.handle.wait_completion(run_id, WAIT).await.unwrap();
        assert_ne!(cancelled.exit_code, 0);
        assert_eq!(cancelled.sandbox_id, None);
        wait_cancel_token_removed(&env.cancel_tokens, run_id, WAIT).await;
        parking.release_one();
    } else {
        assert_eq!(
            client(&socket, identity, run_id, &next).await.2["disposition"],
            "accepted"
        );
        parking.release_one();
        execution.wait_entered(2, WAIT).await.unwrap();
        assert_eq!(tokio::fs::read(&image).await.unwrap(), home_bytes);
        execution.release_one();
        parking.wait_entered(2, WAIT).await.unwrap();
        parking.release_one();
    }
    let first = env.handle.wait_completion(source, WAIT).await.unwrap();
    let second = env.handle.wait_completion(run_id, WAIT).await.unwrap();
    assert_eq!(first.exit_code, 0);
    assert_eq!(first.sandbox_id, Some(source_sandbox));
    if !matches!(successor, Successor::Cancel) {
        assert_eq!(second.exit_code, 0);
        assert_eq!(
            second.sandbox_id,
            Some(source_sandbox),
            "the successor must use the selected sandbox"
        );
    }
    assert_eq!(
        env.handle
            .completions
            .lock()
            .unwrap()
            .iter()
            .filter(|completion| completion.run_id == run_id)
            .count(),
        1
    );
    peer.shutdown().await;
    shutdown(&env, runner).await;
    wait_cancel_token_removed(&env.cancel_tokens, run_id, WAIT).await;
    wait_budget_count(&budget, 0, WAIT).await;
}
