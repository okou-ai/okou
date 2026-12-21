use super::*;
use raw_http_test_support::clock::advance_timer_phase;
use runner_types::types::MAX_HELD_HOME_STATES;
use std::time::Duration;

async fn seed_recent_homes(fixture: &Fixture, count: usize) {
    let mut metadata = fixture
        .commit("recent", b"home", "2026-12-19T00:00:00Z")
        .await;
    let mut bytes = Vec::new();
    for i in 1..count {
        metadata.reuse_key = format!("recent-{i}");
        fixture.seed_inventory_image(&mut metadata, &mut bytes);
    }
}

async fn wait_for_stall(cache: &HomeImageCache) {
    tokio::time::timeout(
        Duration::from_secs(5),
        cache.inner.pressure_batch_stalled.notified(),
    )
    .await
    .expect("a stalled backup batch must pause");
}

// Report actual removals to the simulated filesystem. Unlinked images do
// not necessarily free their full allocation, or even any blocks at all.
fn recovering_space(cache: &HomeImageCache, initial: u64, per_removal: u64) -> HomeImageCache {
    use runner_host::home_observation::{HomeObservationKind, HomeObservationOutcome};

    space(cache, initial);
    let disk = cache.clone();
    let reporter = SandboxOpReporter::new(|_| async {}).with_record(move |record| {
        if let Some(home) = record.home
            && home.kind == HomeObservationKind::Removal
            && home.outcome == HomeObservationOutcome::Deleted
        {
            disk.inner.fs_stats_override.lock().unwrap().available_bytes += per_removal * GIB;
        }
    });
    cache.clone().with_telemetry(reporter)
}

#[tokio::test]
async fn routine_collection_reaches_later_homes_after_a_full_batch_of_failures() {
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let cache = collector(&fixture.cache, server.base_url());
    let valid = server.mock(|when, then| {
        when.path(ROUTE).body_includes(&THREAD[7..]);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let rejected = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(404);
    });
    let mut retained = Vec::new();
    for second in 0..8 {
        let reuse = format!("thread:{}", Uuid::new_v4());
        promote_real_ext4_at(&fixture, &reuse, "superseded", second).await;
        retained.push(
            cache
                .entry_paths(&cache.scoped_cache_key(PROFILE, &reuse, EXT4_SIZE))
                .metadata(),
        );
    }
    promote_real_ext4_at(&fixture, THREAD, "current", 8).await;
    // Only one count eviction is required. Do not let the oldest failures
    // starve a later generation even when the backoff expires between runs.
    seed_recent_homes(&fixture, MAX_HELD_HOME_STATES - 8).await;
    space(&cache, 150);
    for _ in 0..2 {
        cache.try_routine_gc(Duration::ZERO).await.unwrap();
        assert!(entry(&cache).metadata().exists());
        // Routine passes can be farther apart than the failure backoff.
        advance_timer_phase(Duration::from_secs(61)).await;
    }
    cache.try_routine_gc(Duration::ZERO).await.unwrap();
    assert!(!entry(&cache).metadata().exists());
    assert!(retained.iter().all(|path| path.exists()));
    rejected.assert_calls(8);
    valid.assert_calls(1);
}

#[tokio::test]
async fn pressure_keeps_the_high_watermark_across_backup_batches_and_stops_before_count_gc() {
    for routine in [false, true] {
        let fixture = Fixture::new().await;
        let server = MockServer::start();
        let grants = server.mock(|when, then| {
            when.path(ROUTE);
            then.status(200).json_body(json!({"action":"exists"}));
        });
        let cache = collector(&fixture.cache, server.base_url());
        let mut paths = Vec::new();
        for second in 0..8 {
            let reuse = format!("thread:{}", Uuid::new_v4());
            promote_real_ext4_at(&fixture, &reuse, "cold", second).await;
            let key = cache.scoped_cache_key(PROFILE, &reuse, EXT4_SIZE);
            paths.push(cache.entry_paths(&key).metadata());
        }
        if routine {
            // The same space sweep must stop at high water even if two
            // surplus commits remain. Only a fresh inventory can evict them.
            seed_recent_homes(&fixture, MAX_HELD_HOME_STATES).await;
        }
        cache.reset_gc_root_scan_count();
        let cache = recovering_space(&cache, 74, 5);
        if routine {
            cache.try_routine_gc(Duration::ZERO).await.unwrap().unwrap();
        } else {
            cache.probe_home_cache_pressure().await.unwrap();
        }
        // Four successes leave 94 GiB. Keep the fifth candidate and stop
        // after the sixth, without a count scan after each upload.
        assert_eq!(cache.fs_stats().await.unwrap().available_bytes, 104 * GIB);
        assert!(paths[..6].iter().all(|path| !path.exists()));
        assert!(paths[6..].iter().all(|path| path.exists()));
        grants.assert_calls(6);
        space(&cache, 94);
        cache.probe_home_cache_pressure().await.unwrap();
        assert_eq!(cache.gc_root_scan_count(), 1);
        if routine {
            cache.try_routine_gc(Duration::ZERO).await.unwrap().unwrap();
            assert!(paths[6..].iter().all(|path| !path.exists()));
            grants.assert_calls(8);
        }
    }
}

#[tokio::test]
async fn a_probe_arriving_during_routine_inventory_reuses_the_completed_scan() {
    // By the end of discovery free space can still be low, be between the
    // watermarks, or already satisfy the probe's target.
    for available in [65, 94, 100] {
        check_queued_probe(available).await;
    }
}

async fn check_queued_probe(available: u64) {
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let grant = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let cold = format!("thread:{}", Uuid::new_v4());
    promote_real_ext4_at(&fixture, &cold, "cold", 0).await;
    promote_real_ext4_at(&fixture, THREAD, "previous", 1).await;
    let cache = collector(&fixture.cache, server.base_url());
    space(&cache, 65);
    cache.reset_gc_root_scan_count();
    let entered = Arc::new(tokio::sync::Notify::new());
    let release = Arc::new(tokio::sync::Semaphore::new(0));
    let routine = cache
        .clone()
        .with_gc_inventory_test_gate(2, entered.clone(), release.clone());
    let worker = tokio::spawn(async move { routine.try_routine_gc(Duration::from_secs(60)).await });
    tokio::time::timeout(Duration::from_secs(5), entered.notified())
        .await
        .unwrap();
    let mut probe = std::pin::pin!(cache.probe_home_cache_pressure());
    assert!(futures_util::poll!(&mut probe).is_pending());
    // A new publication after both observations is outside this sweep.
    space(&cache, 150);
    let replacement = promote_real_ext4_at(&fixture, THREAD, "new", 2).await;
    space(&cache, available);
    release.add_permits(1);
    probe.await.unwrap();
    let freed = worker.await.unwrap().unwrap().unwrap();
    let needs_space = available < 100;
    let cold_key = cache.scoped_cache_key(PROFILE, &cold, EXT4_SIZE);
    assert_eq!(
        cache.entry_paths(&cold_key).metadata().exists(),
        !needs_space
    );
    assert!(
        entry(&cache).metadata().exists(),
        "new generation evicted at {available} GiB after {} scans and {} grant requests",
        cache.gc_root_scan_count(),
        grant.calls(),
    );
    assert_eq!(
        cache
            .read_metadata_file(&entry(&cache).metadata())
            .await
            .unwrap()
            .image_generation,
        replacement.to_string()
    );
    grant.assert_calls(usize::from(needs_space));
    assert_eq!(freed > 0, needs_space);
    assert_eq!(cache.gc_root_scan_count(), 1);
    assert_eq!(fs::metadata(cache.routine_gc_lock_path()).unwrap().len(), 1);
}

#[tokio::test]
async fn a_probe_joins_the_space_sweep_started_by_routine_maintenance() {
    let fixture = Fixture::new().await;
    promote_real_ext4(&fixture, THREAD, "cold").await;
    let (release, gate) = oneshot::channel();
    let mut server = RawHttpTestServer::spawn(vec![RawHttpAction::WaitThenRespond {
        release: gate,
        response: json_response("200 OK", r#"{"action":"exists"}"#),
    }])
    .await;
    let cache = collector(&fixture.cache, server.url());
    space(&cache, 65);
    cache.reset_gc_root_scan_count();
    let routine = cache.clone();
    let worker = tokio::spawn(async move { routine.try_routine_gc(Duration::ZERO).await });
    server.next_request("authorization").await;
    let mut probe = std::pin::pin!(cache.probe_home_cache_pressure());
    assert!(futures_util::poll!(&mut probe).is_pending());
    assert_eq!(fs::metadata(cache.routine_gc_lock_path()).unwrap().len(), 0);
    release.send(()).unwrap();
    probe.await.unwrap();
    assert!(worker.await.unwrap().unwrap().unwrap() > 0);
    server.assert_finished().await;
    assert!(!entry(&cache).metadata().exists());
    assert_eq!(cache.gc_root_scan_count(), 1);
    assert_eq!(fs::metadata(cache.routine_gc_lock_path()).unwrap().len(), 1);
}

#[tokio::test]
async fn stalled_sweep_rechecks_the_deferred_home_and_stops_on_drain_or_recovery() {
    enum Change {
        Checkout,
        Drain,
        Recovered,
        Unchanged,
    }
    for change in [
        Change::Checkout,
        Change::Drain,
        Change::Recovered,
        Change::Unchanged,
    ] {
        let fixture = Fixture::new().await;
        let server = MockServer::start();
        let mut paths = Vec::new();
        for second in 0..8 {
            let key = format!("thread:{}", Uuid::new_v4());
            promote_real_ext4_at(&fixture, &key, "cold", second).await;
            let cache_key = fixture.cache.scoped_cache_key(PROFILE, &key, EXT4_SIZE);
            paths.push(fixture.cache.entry_paths(&cache_key).metadata());
        }
        promote_real_ext4_at(&fixture, THREAD, "deferred", 8).await;
        let calls = std::sync::Arc::new(AtomicUsize::new(0));
        let requests = calls.clone();
        server.mock(|when, then| {
            when.path(ROUTE);
            then.respond_with(move |_| {
                let n = requests.fetch_add(1, Ordering::SeqCst);
                httpmock::HttpMockResponse::builder()
                    .status(if (4..8).contains(&n) { 500 } else { 200 })
                    .body(r#"{"action":"exists"}"#)
                    .build()
            });
        });
        let (mode, rx) = watch::channel(RunnerMode::Running);
        let cache = recovering_space(&collector(&fixture.cache, server.base_url()), 74, 5);
        cache.reset_gc_root_scan_count();
        let probe = cache.clone().with_background_gc_lifecycle(rx);
        let worker = tokio::spawn(async move { probe.probe_home_cache_pressure().await });
        wait_for_stall(&cache).await;
        assert_eq!(cache.fs_stats().await.unwrap().available_bytes, 94 * GIB);
        assert_eq!(calls.load(Ordering::SeqCst), 8);
        assert!(paths[..4].iter().all(|path| !path.exists()));
        assert!(paths[4..].iter().all(|path| path.exists()));
        assert!(entry(&cache).metadata().exists());
        match change {
            Change::Checkout => {
                let mut lease = cache
                    .prepare_with_policy(
                        prepare_req(THREAD, EXT4_SIZE),
                        HomeImagePreparePolicy::TryCacheWithoutLockWait,
                        None,
                    )
                    .await;
                assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
                assert!(lease.home_drive_config().await.unwrap().is_some());
            }
            Change::Drain => {
                mode.send(RunnerMode::Draining).unwrap();
                mode.send(RunnerMode::Running).unwrap();
            }
            Change::Recovered => space(&cache, 100),
            Change::Unchanged => {}
        }
        if !matches!(change, Change::Drain) {
            advance_timer_phase(HOME_CACHE_PRESSURE_PERIOD).await;
        }
        tokio::time::timeout(Duration::from_secs(3), worker)
            .await
            .unwrap()
            .unwrap()
            .unwrap();
        assert_eq!(cache.gc_root_scan_count(), 1);
        assert_eq!(
            calls.load(Ordering::SeqCst),
            if matches!(change, Change::Unchanged) {
                9
            } else {
                8
            }
        );
        assert_eq!(
            entry(&cache).metadata().exists(),
            matches!(change, Change::Drain | Change::Recovered)
        );
        assert!(paths[4..].iter().all(|path| path.exists()));
    }
}

#[tokio::test]
async fn writer_contention_pauses_the_batch_and_never_authorizes_deletion_below_reserve() {
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let cache = collector(&fixture.cache, server.base_url());
    let first = format!("thread:{}", Uuid::new_v4());
    promote_real_ext4_at(&fixture, &first, "first", 0).await;
    promote_real_ext4_at(&fixture, THREAD, "next", 1).await;
    let retained = cache.entry_paths(&cache.scoped_cache_key(PROFILE, &first, EXT4_SIZE));
    space(&cache, 49);
    let TryLock::Acquired(slot) =
        try_acquire_or_busy(cache.inner.lock_dir.join("home-session-backup.lock"))
            .await
            .unwrap()
    else {
        panic!("writer must initially be available");
    };
    let probe = cache.clone();
    let worker = tokio::spawn(async move { probe.probe_home_cache_pressure().await });
    wait_for_stall(&cache).await;
    grants.assert_calls(0);
    assert!(retained.metadata().exists() && entry(&cache).metadata().exists());
    drop(slot);
    advance_timer_phase(HOME_CACHE_PRESSURE_PERIOD).await;
    worker.await.unwrap().unwrap();
    grants.assert_calls(1);
    assert!(retained.metadata().exists());
    assert!(!entry(&cache).metadata().exists());
}

#[tokio::test]
async fn burst_limits_backup_attempts_in_victim_order_and_continues_past_failures() {
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let cache = collector(&fixture.cache, server.base_url());
    let outage = server.mock(|when, then| {
        when.path(ROUTE).body_includes(&THREAD[7..]);
        then.status(500);
    });
    let commits = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    promote_real_ext4(&fixture, THREAD, "oldest").await;
    let mut paths = Vec::new();
    for second in 1..=4 {
        let reuse = format!("thread:{}", Uuid::new_v4());
        promote_real_ext4_at(&fixture, &reuse, "burst", second).await;
        paths.push(
            cache
                .entry_paths(&cache.scoped_cache_key(PROFILE, &reuse, EXT4_SIZE))
                .metadata(),
        );
    }
    // No space growth even though three files were unlinked. The fourth
    // successful confirmation belongs to a new batch on the same inventory.
    space(&cache, 65);
    cache.reset_gc_root_scan_count();
    let probe = cache.clone();
    let worker = tokio::spawn(async move { probe.probe_home_cache_pressure().await });
    wait_for_stall(&cache).await;
    assert!(entry(&cache).metadata().exists());
    assert_eq!(
        paths.iter().map(|path| path.exists()).collect::<Vec<_>>(),
        [false, false, false, true]
    );
    commits.assert_calls(3);
    for lock in [
        cache.routine_gc_lock_path(),
        cache.inner.lock_dir.join("home-session-backup.lock"),
    ] {
        assert!(matches!(
            try_acquire_or_busy(lock).await.unwrap(),
            TryLock::Acquired(_)
        ));
    }
    advance_timer_phase(HOME_CACHE_PRESSURE_PERIOD).await;
    worker.await.unwrap().unwrap();
    assert_eq!(cache.gc_root_scan_count(), 1);
    assert!(paths.iter().all(|path| !path.exists()));
    outage.assert_calls(1);
    commits.assert_calls(4);
}
