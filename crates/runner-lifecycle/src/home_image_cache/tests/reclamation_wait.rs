use super::super::*;
use super::support::*;
use crate::storage_fingerprints::StorageFingerprints;
use std::time::Duration;
use tokio::time::Instant;

const LOCAL_WAIT: HomeImagePreparePolicy = HomeImagePreparePolicy::TryCacheWaitForLocalReclamation;

fn request(reuse_key: &str) -> HomeImagePrepareRequest<'_> {
    Fixture::prepare_request(reuse_key, ROOTFS)
}

async fn predecessor(fixture: &Fixture) -> HomeImagePromotionContext {
    fixture
        .context(
            "thread",
            b"predecessor-home",
            "2026-12-04T00:00:00Z",
            HomeCacheTerminalStatus::Success,
            StorageFingerprints::default(),
        )
        .await
}

fn assert_busy(lease: &HomeImageLease, reason: &str) {
    assert_eq!(lease.result(), HomeCacheCheckoutResult::LockBusy);
    assert_eq!(
        lease.checkout_observation().unwrap().reason.as_deref(),
        Some(reason)
    );
}

#[tokio::test(start_paused = true)]
async fn replacement_checks_out_the_published_generation_within_the_original_window() {
    for delay_ms in [84, 545, 900] {
        let fixture = Fixture::new().await;
        let producer = predecessor(&fixture).await;
        let source = producer.run_id();
        let gate = HomeImagePrepareLockTestGate::default();
        // Independent cache owners share only the physical lock and image directory.
        let receiver = fixture
            .cache_under_pressure()
            .with_prepare_lock_test_gate(gate.clone());
        let started = Instant::now();
        let mut checkout = Box::pin(receiver.prepare_with_policy(
            request("thread"),
            HomeImagePreparePolicy::TryCacheUntil(started + Duration::from_secs(1)),
            Some(source),
        ));
        tokio::select! {
            () = gate.wait_entered(Duration::from_secs(2)) => {}
            _ = &mut checkout => panic!("checkout finished before publication"),
        }
        gate.release();
        assert!(futures_util::poll!(checkout.as_mut()).is_pending());
        tokio::time::advance(Duration::from_millis(delay_ms)).await;
        assert!(futures_util::poll!(checkout.as_mut()).is_pending());
        assert_eq!(
            producer.promote().await.unwrap(),
            HomeImagePromotionOutcome::Promoted
        );
        drop(producer);
        let lease = checkout.await;
        assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
        assert_eq!(
            lease.source_identity().unwrap().image_generation,
            source.to_string()
        );
        assert!(started.elapsed() < Duration::from_secs(1));
    }
}

#[tokio::test(start_paused = true)]
async fn contended_checkout_honors_elapsed_budget_and_cancellation() {
    let fixture = Fixture::new().await;
    let path = fixture.cache.entry_lock_path(&fixture.key("external"));
    let owner = runner_host::lock::try_acquire(path).await.unwrap();
    for cancel_early in [true, false] {
        let cancel = tokio_util::sync::CancellationToken::new();
        let gate = HomeImagePrepareLockTestGate::default();
        let cache = fixture
            .cache
            .clone()
            .with_prepare_lock_test_gate(gate.clone());
        let started = Instant::now();
        let policy = HomeImagePreparePolicy::TryCacheUntil(started + Duration::from_secs(1));
        tokio::time::advance(Duration::from_millis(650)).await;
        let mut checkout = Box::pin(cache.prepare_for_run(
            request("external"),
            policy,
            Some(runner_types::ids::RunId::new_v4()),
            &cancel,
        ));
        tokio::select! {
            () = gate.wait_entered(Duration::from_secs(2)) => {}
            _ = &mut checkout => panic!("checkout did not observe the external owner"),
        }
        gate.release();
        assert!(futures_util::poll!(checkout.as_mut()).is_pending());
        if cancel_early {
            cancel.cancel();
        }
        assert_busy(&checkout.await, "unknown");
        assert_eq!(
            started.elapsed(),
            Duration::from_millis(if cancel_early { 650 } else { 1_000 })
        );
    }
    drop(owner);
    assert_eq!(
        fixture.lease("external").await.result(),
        HomeCacheCheckoutResult::Miss
    );
}

#[tokio::test(start_paused = true)]
async fn local_reclamation_cannot_extend_a_replacement_deadline() {
    let fixture = Fixture::new().await;
    let predecessor = predecessor(&fixture).await;
    let _reclamation = predecessor.begin_reclamation().unwrap();
    for budget in [Duration::ZERO, Duration::from_millis(75)] {
        let started = Instant::now();
        let lease = fixture
            .cache
            .prepare_with_policy(
                request("thread"),
                HomeImagePreparePolicy::TryCacheUntil(started + budget),
                Some(predecessor.run_id()),
            )
            .await;
        assert_busy(&lease, "finalizing");
        assert_eq!(started.elapsed(), budget);
    }
}

#[tokio::test(start_paused = true)]
async fn checkout_waits_for_publication_and_retains_successor_promotion() {
    for policy in [LOCAL_WAIT, HomeImagePreparePolicy::TryCacheWithLockWait] {
        let fixture = Fixture::new().await;
        let predecessor = predecessor(&fixture).await;
        let reclamation = predecessor.begin_reclamation().unwrap();
        let source = predecessor.run_id();
        let request = request("thread");
        let successor = request.identity.clone();
        let mut checkout = Box::pin(fixture.cache.prepare_with_policy(
            request.clone(),
            policy,
            Some(source),
        ));
        fixture
            .cache
            .wait_for_reclamation_checkout(&request, checkout.as_mut(), 1)
            .await;

        // The old contention window would have expired before this publication.
        tokio::time::advance(Duration::from_millis(80)).await;
        assert!(futures_util::poll!(checkout.as_mut()).is_pending());
        assert_eq!(
            predecessor.promote().await.unwrap(),
            HomeImagePromotionOutcome::Promoted
        );
        drop(predecessor);
        let mut lease = checkout.await;
        assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
        assert_eq!(
            lease.source_identity().unwrap().image_generation,
            source.to_string()
        );
        let config = lease.home_drive_config().await.unwrap().unwrap();
        let Some(sandbox::HomeDriveSeedImage::Move(seed)) = config.seed_image else {
            panic!("checkout must provide the committed image to the sandbox");
        };
        tokio::fs::create_dir_all(fixture.paths.workspace_dir(&successor.sandbox_id))
            .await
            .unwrap();
        tokio::fs::rename(seed, fixture.paths.active_home_image(&successor.sandbox_id))
            .await
            .unwrap();
        let promotion = lease
            .into_promotion_context(HomeImagePromotionRequest {
                run_id: successor.run_id,
                sandbox_id: successor.sandbox_id,
                terminal_status: HomeCacheTerminalStatus::Success,
                completed_at: "2026-12-04T00:01:00Z".into(),
                storage_fingerprints: StorageFingerprints::default(),
            })
            .expect("a successor that consumed the image can publish its own generation");
        drop(reclamation);
        assert_eq!(
            promotion.promote().await.unwrap(),
            HomeImagePromotionOutcome::Promoted
        );
    }
}

#[tokio::test(start_paused = true)]
async fn reclamation_policy_does_not_wait_for_parked_active_or_external_owners() {
    let fixture = Fixture::new().await;
    let parked = predecessor(&fixture).await;
    let active = fixture.lease("active").await;
    let external =
        runner_host::lock::try_acquire(fixture.cache.entry_lock_path(&fixture.key("external")))
            .await
            .unwrap();
    let started = Instant::now();
    for (key, reason) in [
        ("thread", "finalizing"),
        ("active", "active"),
        ("external", "unknown"),
    ] {
        let lease = fixture
            .cache
            .prepare_with_policy(request(key), LOCAL_WAIT, None)
            .await;
        assert_busy(&lease, reason);
    }
    {
        let owners = fixture.cache.inner.entry_lock_owners.lock().unwrap();
        assert!(owners[&fixture.key("thread")].reclamation_wait.is_none());
        assert!(owners[&fixture.key("active")].reclamation_wait.is_none());
    }
    let reclamation = parked.begin_reclamation().unwrap();
    let nonwaiting = fixture
        .cache
        .prepare_with_policy(
            request("thread"),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_busy(&nonwaiting, "finalizing");
    assert!(
        fixture
            .cache
            .inner
            .entry_lock_owners
            .lock()
            .unwrap()
            .get(&fixture.key("thread"))
            .unwrap()
            .reclamation_wait
            .is_none()
    );
    assert_eq!(started.elapsed(), Duration::ZERO);
    let legacy = fixture
        .cache
        .prepare_with_policy(
            request("external"),
            HomeImagePreparePolicy::TryCacheWithLockWait,
            None,
        )
        .await;
    assert_busy(&legacy, "unknown");
    assert_eq!(started.elapsed(), Duration::from_millis(50));
    drop((parked, reclamation, active, external));
}

#[tokio::test(start_paused = true)]
async fn retained_lock_wakes_waiters_when_reclamation_stops_and_can_rearm() {
    let fixture = Fixture::new().await;
    let predecessor = predecessor(&fixture).await;
    let request = request("thread");
    for _ in 0..2 {
        let reclamation = predecessor.begin_reclamation().unwrap();
        let started = Instant::now();
        let mut checkout = Box::pin(fixture.cache.prepare_with_policy(
            request.clone(),
            LOCAL_WAIT,
            None,
        ));
        fixture
            .cache
            .wait_for_reclamation_checkout(&request, checkout.as_mut(), 1)
            .await;
        drop(reclamation);
        assert_busy(&checkout.await, "finalizing");
        assert_eq!(started.elapsed(), Duration::ZERO);
    }
}

#[tokio::test(start_paused = true)]
async fn timeout_and_cancellation_leave_the_home_entry_available_after_release() {
    let fixture = Fixture::new().await;
    let predecessor = predecessor(&fixture).await;
    let reclamation = predecessor.begin_reclamation().unwrap();
    let request = request("thread");
    let mut cancelled = Box::pin(fixture.cache.prepare_with_policy(
        request.clone(),
        LOCAL_WAIT,
        None,
    ));
    fixture
        .cache
        .wait_for_reclamation_checkout(&request, cancelled.as_mut(), 1)
        .await;
    drop(cancelled);
    assert_eq!(
        fixture
            .cache
            .inner
            .entry_lock_owners
            .lock()
            .unwrap()
            .get(&fixture.key("thread"))
            .unwrap()
            .reclamation_wait
            .as_ref()
            .unwrap()
            .receiver_count(),
        0
    );

    let started = Instant::now();
    let mut checkout = Box::pin(fixture.cache.prepare_with_policy(
        request.clone(),
        LOCAL_WAIT,
        None,
    ));
    fixture
        .cache
        .wait_for_reclamation_checkout(&request, checkout.as_mut(), 1)
        .await;
    tokio::time::advance(Duration::from_millis(499)).await;
    assert!(futures_util::poll!(checkout.as_mut()).is_pending());
    assert_busy(&checkout.await, "finalizing");
    assert_eq!(started.elapsed(), Duration::from_millis(500));

    assert_eq!(
        predecessor.promote().await.unwrap(),
        HomeImagePromotionOutcome::Promoted
    );
    drop(predecessor);
    drop(reclamation);
    assert!(fixture.lease("thread").await.is_cache_hit());
}

#[tokio::test(start_paused = true)]
async fn two_waiters_share_release_and_the_first_holds_checkout_ownership() {
    let fixture = Fixture::new().await;
    let predecessor = predecessor(&fixture).await;
    let reclamation = predecessor.begin_reclamation().unwrap();
    let request = request("thread");
    let mut first = Box::pin(
        fixture
            .cache
            .prepare_with_policy(request.clone(), LOCAL_WAIT, None),
    );
    let mut second = Box::pin(fixture.cache.prepare_with_policy(
        request.clone(),
        HomeImagePreparePolicy::TryCacheWithLockWait,
        None,
    ));
    fixture
        .cache
        .wait_for_reclamation_checkout(&request, first.as_mut(), 1)
        .await;
    fixture
        .cache
        .wait_for_reclamation_checkout(&request, second.as_mut(), 2)
        .await;
    assert_eq!(
        predecessor.promote().await.unwrap(),
        HomeImagePromotionOutcome::Promoted
    );
    drop(predecessor);
    let started = Instant::now();
    let first = first.await;
    assert_eq!(first.result(), HomeCacheCheckoutResult::Hit);
    assert_busy(&second.await, "active");
    assert_eq!(started.elapsed(), Duration::ZERO);
    drop((first, reclamation));
}

#[tokio::test(start_paused = true)]
async fn release_at_deadline_boundary_acquires_without_cancelling_flock_probe() {
    let fixture = Fixture::new().await;
    let predecessor = predecessor(&fixture).await;
    let reclamation = predecessor.begin_reclamation().unwrap();
    let request = request("thread");
    let mut checkout = Box::pin(fixture.cache.prepare_with_policy(
        request.clone(),
        LOCAL_WAIT,
        Some(predecessor.run_id()),
    ));
    fixture
        .cache
        .wait_for_reclamation_checkout(&request, checkout.as_mut(), 1)
        .await;

    tokio::time::advance(Duration::from_millis(499)).await;
    assert!(futures_util::poll!(checkout.as_mut()).is_pending());
    assert_eq!(
        predecessor.promote().await.unwrap(),
        HomeImagePromotionOutcome::Promoted
    );
    drop(predecessor);
    drop(reclamation);
    // Advance across the 500 ms boundary after release is already published so
    // `wait_for` returns `Released` right at expiry and runs `try_acquire_or_busy`.
    tokio::time::advance(Duration::from_millis(1)).await;
    let lease = checkout.await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
}

#[tokio::test(start_paused = true)]
async fn second_reclaiming_owner_after_deadline_does_not_extend_wait_or_allocate_watch() {
    let fixture = Fixture::new().await;
    let first = predecessor(&fixture).await;
    let first_reclamation = first.begin_reclamation().unwrap();
    let request = request("thread");
    let started = Instant::now();
    let mut checkout = Box::pin(fixture.cache.prepare_with_policy(
        request.clone(),
        LOCAL_WAIT,
        None,
    ));
    fixture
        .cache
        .wait_for_reclamation_checkout(&request, checkout.as_mut(), 1)
        .await;

    tokio::time::advance(Duration::from_millis(499)).await;
    assert!(futures_util::poll!(checkout.as_mut()).is_pending());
    drop(first);
    drop(first_reclamation);
    let second = predecessor(&fixture).await;
    let second_reclamation = second.begin_reclamation().unwrap();
    tokio::time::advance(Duration::from_millis(1)).await;

    let lease = checkout.await;
    assert_busy(&lease, "finalizing");
    assert_eq!(started.elapsed(), Duration::from_millis(500));
    assert!(
        fixture
            .cache
            .inner
            .entry_lock_owners
            .lock()
            .unwrap()
            .get(&fixture.key("thread"))
            .unwrap()
            .reclamation_wait
            .is_none()
    );
    drop((second, second_reclamation));
}
