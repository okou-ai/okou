use super::*;

const VERSION: &str = "v1";

fn entry_dir(home: &HomePaths, name: &str, rejected: bool) -> PathBuf {
    home.storages_dir().join(short_digest(name)).join(format!(
        "{}{}",
        if rejected {
            "decoded-rejected-p3-"
        } else {
            "decoded-v3-"
        },
        short_digest(VERSION),
    ))
}

fn rejection_archive() -> Vec<u8> {
    tarball_with_contents(&vec![
        b'x';
        guest_contracts::storage_files::MAX_FILE_BYTES + 1
    ])
}

async fn seed_rejection_from_archive(
    home: &HomePaths,
    cache: &decoded::DecodedCache,
    name: &str,
    bytes: &[u8],
) {
    write_cached_archive(home, name, VERSION, bytes);
    write_storage_lock(home, name, VERSION);
    cache.warm_from_archive(name, VERSION).await.unwrap();
    assert!(entry_dir(home, name, true).join("index.json").exists());
}

async fn seed_rejection(home: &HomePaths, cache: &decoded::DecodedCache, name: &str) -> Vec<u8> {
    let bytes = rejection_archive();
    seed_rejection_from_archive(home, cache, name, &bytes).await;
    bytes
}

async fn prepare(
    home: &HomePaths,
    cache: &decoded::DecodedCache,
    names: &[&str],
    url: &str,
    size: usize,
    telemetry: &mut JobTelemetry,
) -> DeferredBackgroundFill {
    let entries = names
        .iter()
        .enumerate()
        .map(|(index, name)| {
            storage_entry_with_archive_size(
                format!("/mnt/{index}"),
                url.to_owned(),
                name,
                VERSION,
                Some(size as u64),
            )
        })
        .collect();
    let mut plan = plan_from_entries(entries, Vec::new(), None);
    populate_cache_with_fresh_delivery(
        &mut plan,
        &MockSandbox::new("rejected-observation"),
        home,
        telemetry,
        None,
        Some(cache),
    )
    .await
    .unwrap()
    .expect("archive hits or misses select optional background work")
}

async fn idle(coordinator: &StorageCacheBackgroundFillCoordinator) {
    tokio::time::timeout(Duration::from_secs(5), coordinator.wait_idle_for_test())
        .await
        .expect("all owned background work should finish");
}

async fn telemetry_server() -> MockServer {
    let server = MockServer::start_async().await;
    server
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST)
                .path("/api/webhooks/run/telemetry");
            then.status(200)
                .json_body(serde_json::json!({"success": true}));
        })
        .await;
    server
}

#[tokio::test]
async fn background_warming_reconsiders_legacy_rejection_and_keeps_ready_data_after_restart() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let name = "previous-policy";
    let bytes = tarball_bytes();
    write_cached_archive(&home, name, VERSION, &bytes);
    write_storage_lock(&home, name, VERSION);
    let legacy = home
        .storages_dir()
        .join(short_digest(name))
        .join(format!("decoded-v1-rejected-{}", short_digest(VERSION)));
    std::fs::create_dir_all(&legacy).unwrap();
    let index = serde_json::to_vec(&serde_json::json!({
        "name": name, "version": VERSION, "compressed_bytes": bytes.len(), "files": null
    }))
    .unwrap();
    std::fs::write(legacy.join("index.json"), &index).unwrap();
    let cache = decoded::DecodedCache::new(home.clone());
    let api = telemetry_server().await;
    let mut telemetry = new_telemetry_for_api_url(&api.base_url());
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    prepare(
        &home,
        &cache,
        &[name],
        "https://storage.example/unused",
        bytes.len(),
        &mut telemetry,
    )
    .await
    .start(&coordinator, &mut telemetry);
    idle(&coordinator).await;
    let ready = cache.get_ready(name, VERSION).await.unwrap().unwrap();
    assert_eq!(ready.files[0].content, b"storage cache test file\n");
    assert_eq!(
        std::fs::read(home.storage_cache_dir(name, VERSION).join("archive.tar.gz")).unwrap(),
        bytes
    );
    assert_eq!(std::fs::read(legacy.join("index.json")).unwrap(), index);
    coordinator.shutdown().await;
    cache.shutdown().await;
    let restarted = decoded::DecodedCache::new(home);
    assert_eq!(
        restarted
            .get_ready(name, VERSION)
            .await
            .unwrap()
            .unwrap()
            .files,
        ready.files
    );
    restarted.shutdown().await;
}

#[tokio::test]
async fn rejected_prefix_leaves_room_for_useful_first_warming() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let cache = decoded::DecodedCache::new(home.clone());
    let rejected = (0..40)
        .map(|index| format!("rejected-prefix-{index}"))
        .collect::<Vec<_>>();
    let rejected_archive = rejection_archive();
    // One warm verifies that the shared archive is rejected by the active policy.
    // The remaining names start with the same persisted decision.
    seed_rejection_from_archive(&home, &cache, &rejected[0], &rejected_archive).await;
    for name in &rejected[1..] {
        write_cached_archive(&home, name, VERSION, &rejected_archive);
        write_storage_lock(&home, name, VERSION);
        decoded::publish_rejection_fixture(&home, name, VERSION, rejected_archive.len());
        assert!(entry_dir(&home, name, true).join("index.json").exists());
    }
    let api = telemetry_server().await;
    let bytes = tarball_bytes();
    let mut server = gated_archive_server(bytes.clone(), 8).await;
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    for pass in 0..2 {
        let mut telemetry = new_telemetry_for_api_url(&api.base_url());
        for index in 0..4 {
            let name = format!("active-{pass}-{index}");
            prepare(
                &home,
                &cache,
                &[&name],
                &server.url,
                bytes.len(),
                &mut telemetry,
            )
            .await
            .start(&coordinator, &mut telemetry);
            tokio::time::timeout(Duration::from_secs(5), server.requests.recv())
                .await
                .unwrap()
                .unwrap();
        }
        let useful = format!("useful-tail-{pass}");
        write_cached_archive(&home, &useful, VERSION, &bytes);
        write_storage_lock(&home, &useful, VERSION);
        let mut names = rejected.iter().map(String::as_str).collect::<Vec<_>>();
        names.push(&useful);
        let mut deferred = prepare(
            &home,
            &cache,
            &names,
            &server.url,
            bytes.len(),
            &mut telemetry,
        )
        .await;
        // Preparation completes groups concurrently. Set this workload's
        // rejected-prefix order at the actual post-spawn admission boundary.
        deferred
            .groups
            .sort_by_key(|(group, _)| group.representative.name == useful);
        deferred.start(&coordinator, &mut telemetry);
        // Leave three network workers occupied. One maintenance worker then
        // proves useful admission without racing the optional decoder budget.
        server.release.add_permits(1);
        tokio::time::timeout(Duration::from_secs(5), async {
            while !entry_dir(&home, &useful, false).join("index.json").exists() {
                tokio::time::sleep(Duration::from_millis(1)).await;
            }
        })
        .await
        .expect("rejected prefixes must not repeatedly starve useful warming");
        server.release.add_permits(3);
        idle(&coordinator).await;
        let ready = cache.get_ready(&useful, VERSION).await.unwrap().unwrap();
        assert_eq!(ready.files[0].content, b"storage cache test file\n");
    }
    coordinator.shutdown().await;
    join_raw_http_task(server.task, "released missing archives")
        .await
        .unwrap();
    assert!(server.max_active.load(Ordering::SeqCst) <= 4);
    cache.shutdown().await;
}

#[tokio::test]
async fn eviction_after_warm_selection_preserves_missing_and_same_key_archive_demand() {
    for same_key_consumer in [false, true] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let cache = decoded::DecodedCache::new(home.clone());
        let name = "evicted-rejected-source";
        let bytes = seed_rejection(&home, &cache, name).await;
        let server = MockServer::start_async().await;
        let get = server
            .mock_async(|when, then| {
                when.method(GET).path("/archive");
                then.status(200).body(bytes.clone());
            })
            .await;
        let api = telemetry_server().await;
        let mut telemetry = new_telemetry_for_api_url(&api.base_url());
        let warm = prepare(
            &home,
            &cache,
            &[name],
            &server.url("/archive"),
            bytes.len(),
            &mut telemetry,
        )
        .await;
        let archive = home.storage_cache_dir(name, VERSION).join("archive.tar.gz");
        std::fs::remove_file(&archive).unwrap();
        let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
        if same_key_consumer {
            // This second plan observes a real compressed miss. Its demand
            // remains independent of the earlier plan's rejected decoded form.
            prepare(
                &home,
                &cache,
                &[name],
                &server.url("/archive"),
                bytes.len(),
                &mut telemetry,
            )
            .await
            .start(&coordinator, &mut telemetry);
        }
        warm.start(&coordinator, &mut telemetry);
        idle(&coordinator).await;
        coordinator.shutdown().await;
        assert_eq!(std::fs::read(archive).unwrap(), bytes);
        get.assert_calls_async(1).await;
        assert!(cache.get_ready(name, VERSION).await.unwrap().is_none());
        cache.shutdown().await;
    }
}

#[tokio::test]
async fn evicted_rejections_are_recreated_with_current_and_restarted_cache_owners() {
    for restart in [false, true] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let mut cache = decoded::DecodedCache::new(home.clone());
        let name = "recreated-rejection";
        let bytes = seed_rejection(&home, &cache, name).await;
        let api = telemetry_server().await;
        let mut telemetry = new_telemetry_for_api_url(&api.base_url());
        let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
        prepare(
            &home,
            &cache,
            &[name],
            "https://storage.example/unused",
            bytes.len(),
            &mut telemetry,
        )
        .await
        .start(&coordinator, &mut telemetry);
        idle(&coordinator).await;
        if restart {
            cache.shutdown().await;
            cache = decoded::DecodedCache::new(home.clone());
        }
        std::fs::remove_dir_all(entry_dir(&home, name, true)).unwrap();
        prepare(
            &home,
            &cache,
            &[name],
            "https://storage.example/unused",
            bytes.len(),
            &mut telemetry,
        )
        .await
        .start(&coordinator, &mut telemetry);
        idle(&coordinator).await;
        let record: serde_json::Value = serde_json::from_slice(
            &std::fs::read(entry_dir(&home, name, true).join("index.json")).unwrap(),
        )
        .unwrap();
        assert_eq!(record["name"], name);
        assert_eq!(record["version"], VERSION);
        assert!(record["files"].is_null());
        assert_eq!(
            std::fs::read(home.storage_cache_dir(name, VERSION).join("archive.tar.gz")).unwrap(),
            bytes
        );
        coordinator.shutdown().await;
        cache.shutdown().await;
    }
}

#[tokio::test]
async fn missing_source_lock_is_recreated_and_busy_source_keeps_its_background_outcome() {
    for busy in [false, true] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let cache = decoded::DecodedCache::new(home.clone());
        let name = "rejection-source-lock";
        let bytes = seed_rejection(&home, &cache, name).await;
        let (api_url, api) = telemetry_capture_server(1).await;
        let mut telemetry = new_telemetry_for_api_url(&api_url);
        let deferred = prepare(
            &home,
            &cache,
            &[name],
            "https://storage.example/unused",
            bytes.len(),
            &mut telemetry,
        )
        .await;
        let writer = if busy {
            Some(
                lock::acquire(home.storage_lock(name, VERSION))
                    .await
                    .unwrap(),
            )
        } else {
            std::fs::remove_file(home.storage_lock(name, VERSION)).unwrap();
            None
        };
        let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
        deferred.start(&coordinator, &mut telemetry);
        idle(&coordinator).await;
        coordinator.shutdown().await;
        let requests = api.assert_finished_with_requests().await;
        let outcome = if busy {
            STORAGE_CACHE_BACKGROUND_FILL_BUSY
        } else {
            STORAGE_CACHE_BACKGROUND_FILL_ALREADY_CACHED
        };
        assert_eq!(requests.len(), 1);
        assert!(requests[0].contains("storage_cache_background_fill_scheduled_count_1"));
        assert!(requests[0].contains(outcome));
        assert!(home.storage_lock(name, VERSION).exists());
        assert_eq!(
            std::fs::read(home.storage_cache_dir(name, VERSION).join("archive.tar.gz")).unwrap(),
            bytes
        );
        drop(writer);
        cache.shutdown().await;
    }
}

#[tokio::test]
async fn warm_decoded_and_cached_fill_use_shared_archive_lock_without_blocking_foreground_readers()
{
    for already_cached_before_prepare in [true, false] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let cache = decoded::DecodedCache::new(home.clone());
        let name = if already_cached_before_prepare {
            "warm-decoded-shared-lock"
        } else {
            "cached-fill-shared-lock"
        };
        let bytes = tarball_bytes();
        if already_cached_before_prepare {
            write_cached_archive(&home, name, VERSION, &bytes);
            write_storage_lock(&home, name, VERSION);
        }
        let (api_url, api) = telemetry_capture_server(1).await;
        let mut telemetry = new_telemetry_for_api_url(&api_url);
        let deferred = prepare(
            &home,
            &cache,
            &[name],
            "https://storage.example/unused",
            bytes.len(),
            &mut telemetry,
        )
        .await;
        if !already_cached_before_prepare {
            // Simulate a concurrent writer publishing the archive before the
            // queued background Fill runs.
            write_cached_archive(&home, name, VERSION, &bytes);
            write_storage_lock(&home, name, VERSION);
        }

        let cache_dir = home.storage_cache_dir(name, VERSION);
        let old_mtime = std::time::SystemTime::UNIX_EPOCH;
        std::fs::File::open(&cache_dir)
            .unwrap()
            .set_times(std::fs::FileTimes::new().set_modified(old_mtime))
            .unwrap();

        // Hold a foreground shared flock while background work runs. If the
        // worker attempted an exclusive flock, flock(2) would deterministically
        // report Busy and skip decoded warming.
        let lock_path = home.storage_lock(name, VERSION);
        let reader =
            match lock::try_acquire_existing_shared_or_missing_blocking(&lock_path).unwrap() {
                lock::ExistingTryLock::Acquired(lock) => lock,
                _ => panic!("expected shared lock on existing storage_lock"),
            };

        let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
        deferred.start(&coordinator, &mut telemetry);
        idle(&coordinator).await;
        coordinator.shutdown().await;

        assert!(
            std::fs::metadata(&cache_dir).unwrap().modified().unwrap() > old_mtime,
            "shared-lock background cache probe should refresh cache_dir mtime"
        );

        // Foreground archive reads still hit under the same shared lock without
        // degrading to LockBusyPassthrough.
        let plan = fresh_storage_plan("https://storage.example/unused".into(), name, VERSION);
        let targets = collect_targets(plan.cache_candidates());
        let mut metrics = CacheProcessMetrics::default();
        let foreground = process_one_hit_or_passthrough(&targets[0], &home, &mut metrics)
            .await
            .unwrap();
        assert!(matches!(foreground.outcome, TargetOutcome::Hit));
        assert_eq!(
            foreground.stage_write.unwrap().bytes.as_ref(),
            bytes.as_slice()
        );

        drop(reader);
        assert!(
            matches!(
                lock::try_acquire_existing_or_missing_blocking(&lock_path).unwrap(),
                lock::ExistingTryLock::Acquired(_)
            ),
            "background shared-lock probe should not retain storage_lock after finishing"
        );

        let requests = api.assert_finished_with_requests().await;
        assert_eq!(requests.len(), 1);
        if already_cached_before_prepare {
            assert!(
                requests[0].contains("storage_cache_background_fill_scheduled_count_1"),
                "expected classified WarmDecoded admission marker in combined batch: {requests:?}"
            );
        }
        assert!(
            requests[0].contains(STORAGE_CACHE_BACKGROUND_FILL_ALREADY_CACHED),
            "expected AlreadyCached outcome while foreground shared lock was held, got: {requests:?}"
        );
        assert!(
            !requests[0].contains(STORAGE_CACHE_BACKGROUND_FILL_BUSY),
            "background fill should not report Busy under a foreground shared lock: {requests:?}"
        );
        let files = cache
            .get_ready(name, VERSION)
            .await
            .unwrap()
            .expect("decoded cache should warm while foreground shared lock is held");
        assert_eq!(files.files[0].content, b"storage cache test file\n");
        cache.shutdown().await;
    }
}

#[tokio::test]
async fn warm_decoded_recreates_missing_storage_lock_and_populates_decoded_cache() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let cache = decoded::DecodedCache::new(home.clone());
    let name = "warm-decoded-missing-lock";
    let bytes = tarball_bytes();
    write_cached_archive(&home, name, VERSION, &bytes);
    write_storage_lock(&home, name, VERSION);

    let (api_url, api) = telemetry_capture_server(1).await;
    let mut telemetry = new_telemetry_for_api_url(&api_url);
    let deferred = prepare(
        &home,
        &cache,
        &[name],
        "https://storage.example/unused",
        bytes.len(),
        &mut telemetry,
    )
    .await;

    let lock_path = home.storage_lock(name, VERSION);
    std::fs::remove_file(&lock_path).unwrap();
    assert!(!lock_path.exists());

    let cache_dir = home.storage_cache_dir(name, VERSION);
    let old_mtime = std::time::SystemTime::UNIX_EPOCH;
    std::fs::File::open(&cache_dir)
        .unwrap()
        .set_times(std::fs::FileTimes::new().set_modified(old_mtime))
        .unwrap();

    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    deferred.start(&coordinator, &mut telemetry);
    idle(&coordinator).await;
    coordinator.shutdown().await;

    assert!(lock_path.exists());
    assert!(
        matches!(
            lock::try_acquire_existing_or_missing_blocking(&lock_path).unwrap(),
            lock::ExistingTryLock::Acquired(_)
        ),
        "recreated storage_lock should not remain locked after warming finishes"
    );
    assert!(
        std::fs::metadata(&cache_dir).unwrap().modified().unwrap() > old_mtime,
        "missing-lock background cache probe should refresh cache_dir mtime"
    );

    let requests = api.assert_finished_with_requests().await;
    assert_eq!(requests.len(), 1);
    assert!(requests[0].contains("storage_cache_background_fill_scheduled_count_1"));
    assert!(
        requests[0].contains(STORAGE_CACHE_BACKGROUND_FILL_ALREADY_CACHED),
        "expected AlreadyCached outcome after recreating missing storage_lock, got: {requests:?}"
    );
    let files = cache
        .get_ready(name, VERSION)
        .await
        .unwrap()
        .expect("decoded cache should populate after missing storage_lock is recreated");
    assert_eq!(files.files[0].content, b"storage cache test file\n");
    cache.shutdown().await;
}

#[tokio::test]
async fn background_fill_invalid_cached_archives_escalate_to_exclusive_lock() {
    for oversized in [false, true] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let name = if oversized {
            "oversized-archive-escalation"
        } else {
            "empty-archive-escalation"
        };
        let valid_bytes = tarball_bytes();
        write_cached_archive(&home, name, VERSION, b"");
        if oversized {
            let archive_path = home.storage_cache_dir(name, VERSION).join("archive.tar.gz");
            std::fs::OpenOptions::new()
                .write(true)
                .open(&archive_path)
                .unwrap()
                .set_len(CACHE_MAX_SIZE + 1)
                .unwrap();
        }
        write_storage_lock(&home, name, VERSION);

        let server = MockServer::start_async().await;
        let get = server
            .mock_async(|when, then| {
                when.method(GET).path("/archive").header_missing("range");
                then.status(200).body(valid_bytes.clone());
            })
            .await;

        let plan = plan_from_entries(
            vec![storage_entry_with_archive_size(
                "/mnt/storage".into(),
                server.url("/archive"),
                name,
                VERSION,
                Some(valid_bytes.len() as u64),
            )],
            Vec::new(),
            None,
        );
        let targets = collect_targets(plan.cache_candidates());
        let http = Client::new();

        // While a foreground reader holds a shared lock, invalid entries must
        // escalate to exclusive locking and report Busy rather than evicting
        // under a shared lock.
        let lock_path = home.storage_lock(name, VERSION);
        let reader =
            match lock::try_acquire_existing_shared_or_missing_blocking(&lock_path).unwrap() {
                lock::ExistingTryLock::Acquired(lock) => lock,
                _ => panic!("expected shared lock on existing storage_lock"),
            };
        let busy =
            process_one_background_fill(&targets[0], Some(valid_bytes.len() as u64), &http, &home)
                .await
                .unwrap();
        assert!(matches!(busy, BackgroundFillOutcome::Busy));
        get.assert_calls_async(0).await;
        drop(reader);

        // Once the shared reader releases the lock, exclusive escalation evicts
        // the invalid entry and publishes the replacement archive.
        let filled =
            process_one_background_fill(&targets[0], Some(valid_bytes.len() as u64), &http, &home)
                .await
                .unwrap();
        assert!(matches!(
            filled,
            BackgroundFillOutcome::Filled { size } if size == valid_bytes.len() as u64
        ));
        get.assert_calls_async(1).await;
        assert_eq!(
            std::fs::read(home.storage_cache_dir(name, VERSION).join("archive.tar.gz")).unwrap(),
            valid_bytes
        );
    }
}

#[tokio::test]
async fn malformed_rejection_fails_background_work_without_failing_archive_preparation() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let cache = decoded::DecodedCache::new(home.clone());
    let name = "malformed-rejection";
    let bytes = seed_rejection(&home, &cache, name).await;
    std::fs::write(entry_dir(&home, name, true).join("index.json"), b"{").unwrap();
    let (api_url, api) = telemetry_capture_server(1).await;
    let mut telemetry = new_telemetry_for_api_url(&api_url);
    let deferred = prepare(
        &home,
        &cache,
        &[name],
        "https://storage.example/unused",
        bytes.len(),
        &mut telemetry,
    )
    .await;
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    deferred.start(&coordinator, &mut telemetry);
    idle(&coordinator).await;
    coordinator.shutdown().await;
    let requests = api.assert_finished_with_requests().await;
    assert_eq!(requests.len(), 1);
    assert!(requests[0].contains("storage_cache_background_fill_scheduled_count_1"));
    assert!(requests[0].contains(STORAGE_CACHE_BACKGROUND_FILL_FAILED));
    assert_eq!(
        std::fs::read(home.storage_cache_dir(name, VERSION).join("archive.tar.gz")).unwrap(),
        bytes
    );
    assert!(cache.get_ready(name, VERSION).await.unwrap().is_none());
    cache.shutdown().await;
}

#[tokio::test]
async fn shutdown_joins_classified_work_and_reporting_before_rejecting_later_warming() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let cache = decoded::DecodedCache::new(home.clone());
    let bytes = tarball_bytes();
    for name in ["first-warm", "after-shutdown"] {
        write_cached_archive(&home, name, VERSION, &bytes);
        write_storage_lock(&home, name, VERSION);
    }
    let (release, released) = tokio::sync::oneshot::channel();
    let mut api = RawHttpTestServer::spawn(vec![RawHttpAction::WaitThenRespond {
        release: released,
        response: json_response("200 OK", r#"{"success":true}"#),
    }])
    .await;
    let mut telemetry = new_telemetry_for_api_url(&api.url());
    let first = prepare(
        &home,
        &cache,
        &["first-warm"],
        "https://storage.example/unused",
        bytes.len(),
        &mut telemetry,
    )
    .await;
    let later = prepare(
        &home,
        &cache,
        &["after-shutdown"],
        "https://storage.example/unused",
        bytes.len(),
        &mut telemetry,
    )
    .await;
    // A positive publication after preparation must remain valid when the
    // delayed classification/worker observes it.
    cache
        .warm_from_archive("first-warm", VERSION)
        .await
        .unwrap();
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    first.start(&coordinator, &mut telemetry);
    api.next_request("background result awaiting telemetry response")
        .await;
    let shutdown = coordinator.shutdown();
    tokio::pin!(shutdown);
    assert!(futures_util::poll!(shutdown.as_mut()).is_pending());
    release.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(5), shutdown)
        .await
        .unwrap();
    api.assert_finished().await;
    later.start(&coordinator, &mut telemetry);
    let files = cache
        .get_ready("first-warm", VERSION)
        .await
        .unwrap()
        .unwrap();
    assert_eq!(files.files[0].content, b"storage cache test file\n");
    cache.shutdown().await;
    assert!(!entry_dir(&home, "after-shutdown", false).exists());
}

#[tokio::test]
async fn dropping_last_coordinator_owner_does_not_schedule_classified_work() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let cache = decoded::DecodedCache::new(home.clone());
    let name = "owner-dropped-before-classification";
    let bytes = tarball_bytes();
    write_cached_archive(&home, name, VERSION, &bytes);
    write_storage_lock(&home, name, VERSION);
    let (api_url, api) = telemetry_capture_server(1).await;
    let mut telemetry = new_telemetry_for_api_url(&api_url);
    let deferred = prepare(
        &home,
        &cache,
        &[name],
        "https://storage.example/unused",
        bytes.len(),
        &mut telemetry,
    )
    .await;
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    let classified_work = coordinator.lifecycle.inner.classifiers.clone();
    // This current-thread runtime cannot poll either async callback between
    // synchronous start and drop, even if the blocking disk probe completes.
    deferred.start(&coordinator, &mut telemetry);
    drop(coordinator);
    let requests = api.assert_finished_with_requests().await;
    tokio::time::timeout(Duration::from_secs(5), classified_work.wait())
        .await
        .expect("owner drop closes and releases all classifier ownership");
    cache.shutdown().await;
    assert!(requests[0].contains(STORAGE_CACHE_BACKGROUND_FILL_SHUTDOWN_CANCELLED));
    assert!(!requests[0].contains("storage_cache_background_fill_scheduled_count"));
    assert!(!entry_dir(&home, name, false).exists());
    assert_eq!(
        std::fs::read(home.storage_cache_dir(name, VERSION).join("archive.tar.gz")).unwrap(),
        bytes,
    );
}
