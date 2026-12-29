use super::*;
use raw_http_test_support::clock::advance_timer_phase;
use runner_types::types::MAX_HELD_HOME_STATES;
use std::time::Duration;

fn high_water_gib() -> u64 {
    HomeCachePressureThresholds::from_fs_stats(disk_stats(0)).high_free_bytes / GIB
}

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
async fn routine_collection_reaches_later_homes_after_repeated_staging_failures() {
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
        let run = promote_real_ext4_at(&fixture, &reuse, "unreadable", second).await;
        let path = cache
            .entry_paths(&cache.scoped_cache_key(PROFILE, &reuse, EXT4_SIZE))
            .image(&run.to_string())
            .unwrap();
        fs::set_permissions(path, std::os::unix::fs::PermissionsExt::from_mode(0o400)).unwrap();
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
    cache.drain_pressure_reclamation().await;
    rejected.assert_calls(0);
    valid.assert_calls(1);
}

#[tokio::test]
async fn invalid_files_preserve_the_count_budget_and_allow_necessary_reserve_eviction() {
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE).body_includes(&THREAD[7..]);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let cache = collector(&fixture.cache, server.base_url());
    let mut retained = Vec::new();
    for second in 0..4 {
        let reuse = format!("thread:{}", Uuid::new_v4());
        promote_session_image(
            &fixture,
            &reuse,
            second,
            EXT4_SIZE,
            claude_source(),
            |path| {
                if second % 2 == 0 {
                    File::create(path).unwrap();
                } else {
                    fs::create_dir(path).unwrap();
                }
            },
        )
        .await;
        let key = cache.scoped_cache_key(PROFILE, &reuse, EXT4_SIZE);
        retained.push(cache.entry_paths(&key).metadata());
    }
    space(&cache, 65);
    let (result, events) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    let reasons: Vec<_> = events
        .iter()
        .filter_map(|event| event.fields.get("open_reason").map(String::as_str))
        .collect();
    assert_eq!(reasons, ["Empty", "NotRegular", "Empty", "NotRegular"]);

    // Spending the four attempts on these same entries would strand the valid fifth Home.
    space(&cache, 150);
    promote_real_ext4_at(&fixture, THREAD, "current", 4).await;
    seed_recent_homes(&fixture, MAX_HELD_HOME_STATES - 4).await;
    advance_timer_phase(Duration::from_secs(61)).await;
    cache.try_routine_gc(Duration::ZERO).await.unwrap();
    assert!(!entry(&cache).metadata().exists());
    assert!(retained.iter().all(|path| path.exists()));
    cache.drain_pressure_reclamation().await;
    grants.assert_calls(1);

    let cache = recovering_space(&cache, 49, high_water_gib() - 49);
    let (result, events) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    assert!(find_captured_event(&events, STAGING_WARNING).is_none());
    let alert = find_captured_event(
        &events,
        "home cache pressure eviction without a confirmed session backup",
    )
    .unwrap();
    assert_eq!(alert.level, tracing::Level::ERROR);
    assert!(!retained[0].exists());
    assert!(retained[1..].iter().all(|path| path.exists()));
    grants.assert_calls(1);
}

#[tokio::test]
async fn pressure_keeps_the_high_watermark_across_evictions_and_stops_before_count_gc() {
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
        // Start below the trigger and reach the target on the sixth removal.
        let high = high_water_gib();
        let cache = recovering_space(&cache, high - 6 * 5, 5);
        if routine {
            cache.try_routine_gc(Duration::ZERO).await.unwrap().unwrap();
        } else {
            cache.probe_home_cache_pressure().await.unwrap();
        }
        assert_eq!(cache.fs_stats().await.unwrap().available_bytes, high * GIB);
        assert!(paths[..6].iter().all(|path| !path.exists()));
        assert!(paths[6..].iter().all(|path| path.exists()));
        cache.drain_pressure_reclamation().await;
        grants.assert_calls(6);
        space(&cache, high - 1);
        cache.probe_home_cache_pressure().await.unwrap();
        assert_eq!(cache.gc_root_scan_count(), 1);
        if routine {
            cache.try_routine_gc(Duration::ZERO).await.unwrap().unwrap();
            assert!(paths[6..].iter().all(|path| !path.exists()));
            cache.drain_pressure_reclamation().await;
            grants.assert_calls(8);
        }
    }
}

#[tokio::test]
async fn a_probe_arriving_during_routine_inventory_reuses_the_completed_scan() {
    // By the end of discovery free space can still be low, be between the
    // watermarks, or already satisfy the probe's target.
    let high = high_water_gib();
    for (available, needs_space) in [(65, true), (high - 1, true), (high, false)] {
        check_queued_probe(available, needs_space).await;
    }
}

async fn check_queued_probe(available: u64, needs_space: bool) {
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
        metadata::MetadataReader::Single
            .read(&entry(&cache).metadata())
            .await
            .unwrap()
            .image_generation,
        replacement.to_string()
    );
    cache.drain_pressure_reclamation().await;
    grant.assert_calls(usize::from(needs_space));
    assert_eq!(freed > 0, needs_space);
    assert_eq!(cache.gc_root_scan_count(), 1);
    assert_eq!(fs::metadata(cache.routine_gc_lock_path()).unwrap().len(), 1);
}

#[tokio::test]
async fn a_probe_joins_the_space_sweep_started_by_routine_maintenance() {
    let fixture = Fixture::new().await;
    promote_real_ext4(&fixture, THREAD, "cold").await;
    let server = MockServer::start();
    let grant = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let mut cache = collector(&fixture.cache, server.base_url());
    let gate = HomeImagePrepareLockTestGate::default();
    cache.backup_pinned_test_gate = Some(gate.clone());
    space(&cache, 65);
    cache.reset_gc_root_scan_count();
    let routine = cache.clone();
    let worker = tokio::spawn(async move { routine.try_routine_gc(Duration::ZERO).await });
    gate.wait_entered(Duration::from_secs(5)).await;
    let mut probe = std::pin::pin!(cache.probe_home_cache_pressure());
    assert!(futures_util::poll!(&mut probe).is_pending());
    assert_eq!(fs::metadata(cache.routine_gc_lock_path()).unwrap().len(), 0);
    gate.release();
    probe.await.unwrap();
    assert!(worker.await.unwrap().unwrap().unwrap() > 0);
    cache.drain_pressure_reclamation().await;
    grant.assert_calls(1);
    assert!(!entry(&cache).metadata().exists());
    assert_eq!(cache.gc_root_scan_count(), 1);
    assert_eq!(fs::metadata(cache.routine_gc_lock_path()).unwrap().len(), 1);
}

#[tokio::test]
async fn another_process_owns_staging_but_unrelated_eviction_can_continue() {
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let cache = collector(&fixture.cache, server.base_url());
    promote_real_ext4(&fixture, THREAD, "live snapshot").await;
    let other = fixture
        .commit("unrelated", b"home", "2026-12-19T00:00:00Z")
        .await;
    let path = cache
        .entry_paths(&cache.scoped_cache_key(
            &other.profile_name,
            &other.reuse_key,
            other.current_image.len,
        ))
        .metadata();
    assert!(path.exists());
    space(&cache, 49);
    let TryLock::Acquired(slot) =
        try_acquire_or_busy(cache.inner.lock_dir.join("home-session-backup.lock"))
            .await
            .unwrap()
    else {
        panic!("writer must initially be available");
    };
    let (result, events) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    assert!(find_captured_event(&events, STAGING_WARNING).is_none());
    assert!(entry(&cache).metadata().exists());
    assert!(!path.exists());
    grants.assert_calls(0);
    drop(slot);
    cache.probe_home_cache_pressure().await.unwrap();
    cache.drain_pressure_reclamation().await;
    grants.assert_calls(1);
    assert!(!entry(&cache).metadata().exists());
}

#[tokio::test]
async fn blocked_delivery_does_not_delay_the_next_eviction_and_drain_joins_both() {
    let fixture = Fixture::new().await;
    let first = promote_real_ext4_at(&fixture, THREAD, "first", 0).await;
    let other = format!("thread:{}", Uuid::new_v4());
    let second = promote_real_ext4_at(&fixture, &other, "second", 1).await;
    let (release, gate) = oneshot::channel();
    let mut server = RawHttpTestServer::spawn(vec![
        RawHttpAction::WaitThenRespond {
            release: gate,
            response: json_response("200 OK", r#"{"action":"exists"}"#),
        },
        RawHttpAction::Respond(json_response("200 OK", r#"{"action":"exists"}"#)),
    ])
    .await;
    let cache = collector(&fixture.cache, server.url());
    space(&cache, 65);
    let probe = cache.clone();
    let worker = tokio::spawn(async move { probe.probe_home_cache_pressure().await });
    let grant = server.next_request("first authorization").await;
    assert!(grant.contains(&first.to_string()));
    assert!(!entry(&cache).metadata().exists());
    tokio::time::timeout(Duration::from_secs(5), worker)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    let key = cache.scoped_cache_key(PROFILE, &other, EXT4_SIZE);
    assert!(!cache.entry_paths(&key).metadata().exists());
    let mut drain = std::pin::pin!(cache.drain_pressure_reclamation());
    assert!(futures_util::poll!(&mut drain).is_pending());
    space(&cache, 150);
    let replacement = promote_real_ext4_at(&fixture, THREAD, "replacement", 2).await;
    release.send(()).unwrap();
    assert!(
        server
            .next_request("second authorization")
            .await
            .contains(&second.to_string())
    );
    drain.await;
    server.assert_finished().await;
    assert_eq!(
        metadata::MetadataReader::Single
            .read(&entry(&cache).metadata())
            .await
            .unwrap()
            .image_generation,
        replacement.to_string()
    );
    assert_eq!(
        fs::read_dir(cache.home_image_cache_dir().join(".session-backup"))
            .unwrap()
            .count(),
        0
    );
}

#[tokio::test]
async fn stalled_put_bounds_private_copies_and_leaves_the_next_home_reusable() {
    let fixture = Fixture::new().await;
    let mut paths = Vec::new();
    let large = format!("thread:{}", Uuid::new_v4());
    const LARGE_IMAGE: u64 = 256 * 1024 * 1024;
    // After 63 small snapshots one slot is free. The next file needs two
    // slots, but the smaller Home following it must still fit.
    promote_session_image(&fixture, &large, 63, LARGE_IMAGE, claude_source(), |path| {
        File::create(path)
            .unwrap()
            .set_len(128 * 1024 * 1024 + 1)
            .unwrap();
    })
    .await;
    for second in (0..63).chain([64]) {
        let key = format!("thread:{}", Uuid::new_v4());
        promote_real_ext4_at(&fixture, &key, "cold", second).await;
        paths.push(
            fixture
                .cache
                .entry_paths(&fixture.cache.scoped_cache_key(PROFILE, &key, EXT4_SIZE))
                .metadata(),
        );
    }
    promote_real_ext4_at(&fixture, THREAD, "deferred", 65).await;
    // A probe on the deferred Home would recreate its entry lock file.
    let deferred_key = fixture.cache.scoped_cache_key(PROFILE, THREAD, EXT4_SIZE);
    let deferred_lock = fixture.cache.entry_lock_path(&deferred_key);
    fs::remove_file(&deferred_lock).unwrap();
    let later = fixture
        .commit("unrelated", b"home", "2026-12-19T00:00:00Z")
        .await;
    let api = MockServer::start();
    let object = MockServer::start();
    let url = object.url("/archive");
    let grants = api.mock(|when, then| {
        when.method(POST).path(ROUTE);
        let first = std::sync::atomic::AtomicBool::new(true);
        then.respond_with(move |request| {
            let response = if first.swap(false, Ordering::SeqCst) {
                let body = serde_json::from_slice(request.body_ref()).unwrap();
                json!({"action":"upload","url":url,"headers":signed_headers(&body,true)})
            } else {
                json!({"action":"exists"})
            };
            httpmock::HttpMockResponse::builder()
                .status(200)
                .body(response.to_string())
                .build()
        });
    });
    let (started, mut put) = tokio::sync::mpsc::unbounded_channel();
    let (release, gate) = std::sync::mpsc::channel();
    let gate = Arc::new(std::sync::Mutex::new(gate));
    let uploads = object.mock(|when, then| {
        when.method(PUT).path("/archive");
        then.respond_with(move |request| {
            started.send(request.body_vec()).unwrap();
            gate.lock()
                .unwrap()
                .recv_timeout(Duration::from_secs(10))
                .unwrap();
            httpmock::HttpMockResponse::builder().status(200).build()
        });
    });
    let cache = collector(&fixture.cache, api.base_url());
    space(&cache, 49);
    let probe = cache.clone();
    let worker = tokio::spawn(async move { probe.probe_home_cache_pressure().await });
    let archive = tokio::time::timeout(Duration::from_secs(5), put.recv())
        .await
        .unwrap()
        .unwrap();
    assert!(archive.starts_with(&ZSTD_FRAME_MAGIC));
    tokio::time::timeout(Duration::from_secs(5), worker)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert!(paths.iter().all(|p| !p.exists()));
    let scratch = cache.home_image_cache_dir().join(".session-backup");
    assert_eq!(fs::read_dir(&scratch).unwrap().count(), 64);
    grants.assert_calls(1);
    // Exhausted staging is not a damaged source, even below reserve.
    let key = cache.scoped_cache_key(PROFILE, &large, LARGE_IMAGE);
    assert!(cache.entry_paths(&key).metadata().exists());
    assert!(entry(&cache).metadata().exists());
    assert!(!fixture.image("unrelated", &later).exists());
    assert!(!deferred_lock.exists());
    space(&cache, 65);
    let held = cache.prepare(prepare_req(&large, LARGE_IMAGE)).await;
    assert_eq!(held.result(), HomeCacheCheckoutResult::Hit);
    let hit = cache
        .prepare_with_policy(
            prepare_req(THREAD, EXT4_SIZE),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(hit.result(), HomeCacheCheckoutResult::Hit);
    drop(hit);
    release.send(()).unwrap();
    cache.drain_pressure_reclamation().await;
    uploads.assert_calls(1);
    grants.assert_calls(64);
    assert_eq!(fs::read_dir(&scratch).unwrap().count(), 0);
    cache.probe_home_cache_pressure().await.unwrap();
    cache.drain_pressure_reclamation().await;
    assert!(!entry(&cache).metadata().exists());
    grants.assert_calls(65);
}
