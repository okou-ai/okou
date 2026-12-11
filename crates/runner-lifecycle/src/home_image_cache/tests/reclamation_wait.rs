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
                restored_session_identity: None,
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
