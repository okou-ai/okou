use super::*;
use crate::lifecycle::RunnerMode;
use base64::Engine;
use httpmock::prelude::*;
use raw_http_test_support::raw_http::{RawHttpAction, RawHttpTestServer, json_response};
use runner_host::lock::{TryLock, try_acquire_or_busy};
use runner_host::runner_process_identity::RunnerProcessIdentity;
use runner_provider::{ApiClient, HttpClient, HttpClientConfig, SessionBackupReader};
use serde_json::Value;
use std::sync::atomic::{AtomicUsize, Ordering};
use tokio::sync::{oneshot, watch};
use tracing_test_support::{capture_current_thread_events, find_captured_event};
use uuid::Uuid;

mod batches;

const STAGING_WARNING: &str = "home cache session staging skipped";
const THREAD: &str = "thread:41ccddda-2c9d-401c-98a8-333a83bbc5ef";
const COLLECTOR: &str = "b503a0ca-0b2c-44cb-b545-b42950b45cdf";
const ROUTE: &str = "/api/runners/session-backups";

fn disk_stats(gib: u64) -> FsStats {
    FsStats {
        total_bytes: 1024 * GIB,
        available_bytes: gib * GIB,
        ..FsStats::default()
    }
}

fn space(cache: &HomeImageCache, gib: u64) {
    cache.set_fs_stats_for_test(disk_stats(gib));
}

fn collector(cache: &HomeImageCache, api_url: String) -> HomeImageCache {
    let client = HttpClient::new(HttpClientConfig {
        api_url,
        vercel_bypass: None,
        client_session_id: "collector".into(),
        runner_version: env!("CARGO_PKG_VERSION"),
    })
    .unwrap();
    let reader = SessionBackupReader::new(
        ApiClient::new(client, "collector-token".into()),
        RunnerProcessIdentity::new(Uuid::parse_str(COLLECTOR).unwrap(), 27).unwrap(),
    );
    cache
        .clone()
        .with_session_backup(reader.writer_for_test().unwrap())
}

fn entry(cache: &HomeImageCache) -> CacheEntryPaths {
    cache.entry_paths(&cache.scoped_cache_key(PROFILE, THREAD, EXT4_SIZE))
}

#[tokio::test]
async fn parked_home_uses_the_terminal_report_without_a_separate_guest_read() {
    use crate::home_promotion::prepare_home_image_from_parked_sandbox;
    use crate::home_promotion::test_support::{HomePromotionFixture, TEST_HOME_IMAGE_SIZE_BYTES};
    use guest_contracts::home_cache_history::TerminalHomeCachePreparationReport;
    use sandbox::{ExecResult, Sandbox};
    use sandbox_mock::{MockSandbox, MockSandboxOverrides};

    let server = MockServer::start();
    for (source, valid) in [
        (SessionSource::ClaudeCode(CLAUDE_ID.into()), true),
        (SessionSource::Codex("invalid".into()), false),
    ] {
        let fixture = Fixture::new().await;
        let cache = collector(&fixture.cache, server.base_url());
        let home =
            HomePromotionFixture::new_with_cache(Arc::new(fixture.dir), cache.clone(), THREAD)
                .await;
        let report = TerminalHomeCachePreparationReport {
            cleanup: crate::idle_reuse_preparation::healthy_reuse_preparation_report(),
            session_source: Some(source.clone()),
        };
        let overrides = Arc::new(MockSandboxOverrides::new());
        overrides.add_exec_result_matcher(
            "prepare-for-cache",
            ExecResult::new(0, serde_json::to_vec(&report).unwrap(), vec![]),
        );
        let mut sandbox = MockSandbox::with_overrides(home.sandbox_id.to_string(), overrides);
        let prepared =
            prepare_home_image_from_parked_sandbox(&mut sandbox, Some(home.promotion), "test")
                .await
                .unwrap();
        assert!(sandbox.read_file_calls().is_empty());
        sandbox.stop().await.unwrap();
        assert!(prepared.publish().await);
        let key = cache.scoped_cache_key(PROFILE, THREAD, TEST_HOME_IMAGE_SIZE_BYTES);
        let metadata = metadata::MetadataReader::Single
            .read(&cache.entry_paths(&key).metadata())
            .await
            .unwrap();
        assert_eq!(metadata.business.session_source, valid.then_some(source));
        let lease = cache
            .prepare(prepare_req(THREAD, TEST_HOME_IMAGE_SIZE_BYTES))
            .await;
        assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
    }
}

#[tokio::test]
async fn only_real_pressure_on_an_eligible_v4_home_can_request_a_grant() {
    let mut fixture = Fixture::new().await;
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    fixture.cache = collector(&fixture.cache, server.base_url());
    let cache = fixture.cache.clone();
    space(&cache, 150);
    for i in 0..12 {
        promote_real_ext4_at(&fixture, THREAD, &format!("turn-{i}"), i).await;
        cache.probe_home_cache_pressure().await.unwrap();
    }
    let path = entry(&cache).metadata();
    let mut metadata: Value = serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();
    assert_eq!(metadata["formatVersion"], 4);
    assert_eq!(
        metadata["business"]["sessionSource"],
        json!({"ClaudeCode":CLAUDE_ID})
    );
    space(&cache, 65);
    assert!(cache.gc(true).await.unwrap() > 0);
    assert!(path.exists());
    for hint in [Some(json!({"ClaudeCode":"../../escape"})), None] {
        if let Some(value) = hint {
            metadata["business"]["sessionSource"] = value;
        } else {
            metadata["business"]
                .as_object_mut()
                .unwrap()
                .remove("sessionSource");
        }
        fs::write(&path, serde_json::to_vec(&metadata).unwrap()).unwrap();
        assert!(
            metadata::MetadataReader::Single
                .read(&path)
                .await
                .unwrap()
                .business
                .session_source
                .is_none()
        );
    }
    cache.probe_home_cache_pressure().await.unwrap();
    assert!(!path.exists());
    grants.assert_calls(0);
}

fn signed_headers(body: &Value, create: bool) -> Value {
    let mut headers = json!({
        "content-type": "application/zstd",
        "content-length": body["bytes"].to_string(),
        "x-amz-checksum-sha256": base64::engine::general_purpose::STANDARD.encode(
            hex::decode(body["sha256"].as_str().unwrap()).unwrap()),
        "x-amz-meta-source-run-id": body["sourceRunId"]
    });
    if create {
        headers["if-none-match"] = json!("*");
    } else {
        headers["if-match"] = json!("\"first\"");
    }
    headers
}

#[tokio::test]
async fn takeover_uses_collector_generation_and_exact_cold_producer_for_conditional_puts() {
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let cache = collector(&fixture.cache, server.base_url());
    let url = server.url("/one-object");
    let generation = AtomicUsize::new(0);
    let (requests, grants) = std::sync::mpsc::channel();
    let authorize = server.mock(|when, then| {
        when.method(POST).path(ROUTE).header_exists("authorization");
        then.respond_with(move |request| {
            let body: Value = serde_json::from_slice(request.body_ref()).unwrap();
            let headers = signed_headers(&body, generation.fetch_add(1, Ordering::SeqCst) == 0);
            requests.send(body).unwrap();
            httpmock::HttpMockResponse::builder()
                .status(200)
                .body(json!({"action": "upload", "url": url, "headers": headers}).to_string())
                .build()
        });
    });
    let (store, uploaded) = std::sync::mpsc::channel();
    let puts = server.mock(|when, then| {
        when.method(PUT)
            .path("/one-object")
            .header_missing("authorization")
            .header("content-type", "application/zstd");
        then.respond_with(move |request| {
            store.send((request.headers(), request.body_vec())).unwrap();
            httpmock::HttpMockResponse::builder().status(200).build()
        });
    });
    for (prompt, condition, expected) in [
        ("one", "if-none-match", "*"),
        ("two", "if-match", "\"first\""),
    ] {
        space(&cache, 150);
        let producer = promote_real_ext4(&fixture, THREAD, prompt).await;
        space(&cache, 65);
        cache
            .try_routine_gc(std::time::Duration::ZERO)
            .await
            .unwrap();
        cache.drain_pressure_reclamation().await;
        let grant = grants.try_recv().unwrap();
        let (headers, archive) = uploaded.try_recv().unwrap();
        assert!(archive.starts_with(&ZSTD_FRAME_MAGIC));
        let digest = Sha256::digest(&archive);
        assert_eq!(
            grant,
            json!({
                "action":"upload", "runnerId": COLLECTOR, "heartbeatGeneration":27,
                "threadId": &THREAD[7..], "sourceRunId":producer, "profile":PROFILE,
                "bytes":archive.len(), "sha256":hex::encode(digest),
            })
        );
        assert_eq!(headers[condition], expected);
        assert_eq!(headers["x-amz-meta-source-run-id"], producer.to_string());
        assert_eq!(headers["content-length"], archive.len().to_string());
        assert_eq!(
            headers["x-amz-checksum-sha256"],
            base64::engine::general_purpose::STANDARD.encode(digest)
        );
        assert!(!entry(&cache).metadata().exists());
        let home = tempfile::tempdir().unwrap();
        let restored = guest_contracts::session_files::restore_session_archive(
            &archive[..],
            archive.len() as u64,
            "claude-code",
            home.path(),
        )
        .unwrap();
        assert!(restored.restored);
        assert_eq!(
            fs::read_to_string(home.path().join(claude_rel_path())).unwrap(),
            claude_session_body(prompt)
        );
    }
    authorize.assert_calls(2);
    puts.assert_calls(2);
}

#[tokio::test]
async fn invalid_image_permissions_are_not_repaired_and_collection_resumes_after_backoff() {
    use raw_http_test_support::clock::advance_timer_phase;
    use std::os::unix::fs::PermissionsExt;

    let fixture = Fixture::new().await;
    let producer = promote_real_ext4(&fixture, THREAD, "private").await;
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let cache = collector(&fixture.cache, server.base_url());
    let image = entry(&cache).image(&producer.to_string()).unwrap();
    fs::set_permissions(&image, fs::Permissions::from_mode(0o400)).unwrap();
    space(&cache, 65);
    let (result, events) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    let warning = find_captured_event(&events, STAGING_WARNING).unwrap();
    assert_eq!(warning.level, tracing::Level::WARN);
    assert_eq!(warning.fields["step"], "open_image");
    assert_eq!(warning.fields["error_kind"], "InvalidData");
    assert_eq!(
        fs::metadata(&image).unwrap().permissions().mode() & 0o777,
        0o400
    );
    fs::set_permissions(&image, fs::Permissions::from_mode(0o600)).unwrap();
    advance_timer_phase(std::time::Duration::from_secs(30)).await;
    let (result, events) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    assert!(find_captured_event(&events, STAGING_WARNING).is_none());
    assert!(image.exists());
    grants.assert_calls(0);
    advance_timer_phase(std::time::Duration::from_secs(31)).await;
    collect_and_check_delivery(&cache, "Committed", false).await;
    grants.assert_calls(1);
}

#[tokio::test]
async fn missing_native_file_is_attributed_without_leaking_the_session_or_losing_the_home() {
    let fixture = Fixture::new().await;
    let producer =
        promote_session_image(&fixture, THREAD, 0, EXT4_SIZE, claude_source(), |_| {}).await;
    let server = MockServer::start();
    let cache = collector(&fixture.cache, server.base_url());
    space(&cache, 65);
    let (result, events) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    let warning = find_captured_event(&events, STAGING_WARNING).unwrap();
    assert_eq!(warning.fields["step"], "open_session");
    assert_eq!(warning.fields["error_kind"], "InvalidData");
    assert_eq!(warning.fields["framework"], "claude-code");
    assert_eq!(warning.fields["open_reason"], "Missing");
    assert_eq!(
        warning.fields["cache_key"],
        cache.scoped_cache_key(PROFILE, THREAD, EXT4_SIZE)
    );
    assert!(
        warning
            .fields
            .values()
            .all(|v| !v.contains(CLAUDE_ID) && !v.contains(THREAD))
    );
    assert_eq!(
        fs::read_dir(cache.home_image_cache_dir().join(".session-backup"))
            .unwrap()
            .count(),
        0
    );
    assert!(entry(&cache).image(&producer.to_string()).unwrap().exists());
    let lease = cache
        .prepare_with_policy(
            prepare_req(THREAD, EXT4_SIZE),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
}

#[tokio::test]
async fn missing_pi_file_skips_repeat_extraction_but_allows_a_new_generation() {
    use raw_http_test_support::clock::advance_timer_phase;

    const PI_ID: &str = "pi-private";
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let cache = collector(&fixture.cache, server.base_url());
    let source = SessionSource::Pi {
        id: PI_ID.into(),
        file: "/home/user/.pi/agent/sessions/--home-user-workspace--/selected.jsonl".into(),
    };
    // Pi can report a path before the first message creates the file.
    promote_session_image(&fixture, THREAD, 0, EXT4_SIZE, source.clone(), |_| {}).await;
    space(&cache, 65);
    let (result, first) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    let warning = find_captured_event(&first, STAGING_WARNING).unwrap();
    assert_eq!(warning.fields["step"], "open_session");
    assert_eq!(warning.fields["framework"], "pi");
    assert_eq!(warning.fields["file_role"], "main");
    assert_eq!(warning.fields["open_reason"], "Missing");
    assert!(
        warning
            .fields
            .values()
            .all(|v| !v.contains(PI_ID) && !v.contains(".pi/") && !v.contains("selected.jsonl"))
    );

    advance_timer_phase(std::time::Duration::from_secs(61)).await;
    let (result, repeat) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    assert!(find_captured_event(&repeat, STAGING_WARNING).is_none());
    assert!(entry(&cache).metadata().exists());
    grants.assert_calls(0);

    space(&cache, 150);
    promote_session_image(&fixture, THREAD, 1, EXT4_SIZE, source, |path| {
        let session = format!(
            "{}\n{}\n",
            json!({"type":"session","id":PI_ID,"version":3,"cwd":"/home/user/workspace"}),
            json!({"type":"message","id":"m1","parentId":null,"message":{"role":"user","content":"hello"}}),
        );
        fs::write(path, session).unwrap();
    })
    .await;
    collect_and_check_delivery(&cache, "Committed", false).await;
    grants.assert_calls(1);
}

#[tokio::test]
async fn changing_the_selected_session_retries_the_same_image_immediately() {
    let fixture = Fixture::new().await;
    promote_real_ext4(&fixture, THREAD, "available").await;
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let cache = collector(&fixture.cache, server.base_url());
    let path = entry(&cache).metadata();
    let original = fs::read(&path).unwrap();
    let mut metadata: Value = serde_json::from_slice(&original).unwrap();
    metadata["business"]["sessionSource"] = json!({"ClaudeCode":"other-session"});
    fs::write(&path, serde_json::to_vec(&metadata).unwrap()).unwrap();
    space(&cache, 65);
    let (result, events) = capture_current_thread_events(cache.probe_home_cache_pressure()).await;
    result.unwrap();
    let warning = find_captured_event(&events, STAGING_WARNING).unwrap();
    assert_eq!(warning.fields["open_reason"], "Missing");
    assert!(path.exists());
    grants.assert_calls(0);

    fs::write(path, original).unwrap();
    collect_and_check_delivery(&cache, "Committed", false).await;
    grants.assert_calls(1);
}

#[tokio::test]
async fn extraction_failure_keeps_the_home_until_actual_reserve_demand() {
    let fixture = Fixture::new().await;
    let producer = promote_real_ext4(&fixture, THREAD, "outage").await;
    let image = entry(&fixture.cache).image(&producer.to_string()).unwrap();
    fs::set_permissions(image, std::os::unix::fs::PermissionsExt::from_mode(0o400)).unwrap();
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(500);
    });
    let cache = collector(&fixture.cache, server.base_url());
    space(&cache, 65);
    for _ in 0..2 {
        cache.probe_home_cache_pressure().await.unwrap();
        assert!(entry(&cache).metadata().exists());
    }
    space(&cache, 49);
    cache.probe_home_cache_pressure().await.unwrap();
    assert!(!entry(&cache).metadata().exists());
    grants.assert_calls(0);
}

#[tokio::test]
async fn foreground_demand_survives_a_background_scan_with_backups_enabled() {
    use super::super::support::reclamation_deadline;
    use std::os::unix::fs::MetadataExt;
    use std::time::Duration;

    for routine in [false, true] {
        let fixture = Fixture::new().await;
        let active = format!("thread:{}", Uuid::new_v4());
        promote_real_ext4_at(&fixture, &active, "active", 0).await;
        promote_real_ext4_at(&fixture, THREAD, "available", 1).await;
        let server = MockServer::start();
        let cache = collector(&fixture.cache, server.base_url());
        space(&cache, 65);
        let entered = Arc::new(tokio::sync::Notify::new());
        let release = Arc::new(tokio::sync::Semaphore::new(0));
        let (mode, rx) = watch::channel(RunnerMode::Running);
        let background = cache
            .clone()
            .with_background_gc_lifecycle(rx)
            .with_gc_inventory_test_gate(2, entered.clone(), release.clone());
        let worker = tokio::spawn(async move {
            if routine {
                assert!(
                    background
                        .try_routine_gc(Duration::ZERO)
                        .await
                        .unwrap()
                        .is_none()
                );
            } else {
                background.probe_home_cache_pressure().await.unwrap();
            }
        });
        tokio::time::timeout(Duration::from_secs(5), entered.notified())
            .await
            .unwrap();

        let device = fs::metadata(cache.home_image_cache_dir()).unwrap().dev();
        let foreground = cache.clone();
        let demand = tokio::spawn(async move {
            foreground
                .reclaim_home_image_headroom(device, 66 * GIB, reclamation_deadline())
                .await
        });
        tokio::time::timeout(
            Duration::from_secs(5),
            cache.inner.pressure_demand_accepted.notified(),
        )
        .await
        .unwrap();
        let lease = cache
            .prepare_with_policy(
                prepare_req(&active, EXT4_SIZE),
                HomeImagePreparePolicy::TryCacheWithoutLockWait,
                None,
            )
            .await;
        assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
        mode.send(RunnerMode::Draining).unwrap();
        release.add_permits(1);
        worker.await.unwrap();
        let outcome = demand.await.unwrap().unwrap();
        cache.drain_pressure_reclamation().await;
        assert_ne!(outcome.status, HomeCacheReclaimStatus::Contended);
        assert!(!entry(&cache).metadata().exists());
    }
}

#[tokio::test]
async fn staged_copy_never_overrides_checkout_or_changed_authority() {
    enum Change {
        Checkout,
        Replaced,
        ChangedSource,
        Relieved,
        Drained,
        Urgent,
        None,
    }
    for change in [
        Change::Checkout,
        Change::Replaced,
        Change::ChangedSource,
        Change::Relieved,
        Change::Drained,
        Change::Urgent,
        Change::None,
    ] {
        let fixture = Fixture::new().await;
        let old = promote_real_ext4(&fixture, THREAD, "old").await;
        let server = MockServer::start();
        let grants = server.mock(|when, then| {
            when.path(ROUTE);
            then.status(200).json_body(json!({"action":"exists"}));
        });
        let mut cache = collector(&fixture.cache, server.base_url());
        let gate = HomeImagePrepareLockTestGate::default();
        cache.backup_staged_test_gate = Some(gate.clone());
        space(&cache, 65);
        let (mode, rx) = watch::channel(RunnerMode::Running);
        let background = cache.clone().with_background_gc_lifecycle(rx);
        let worker = tokio::spawn(async move { background.probe_home_cache_pressure().await });
        gate.wait_entered(std::time::Duration::from_secs(5)).await;
        let key = cache.scoped_cache_key(PROFILE, THREAD, EXT4_SIZE);
        for lock in [cache.routine_gc_lock_path(), cache.entry_lock_path(&key)] {
            assert!(matches!(
                try_acquire_or_busy(lock).await.unwrap(),
                TryLock::Acquired(_)
            ));
        }
        let path = entry(&cache).metadata();
        let mut lease = None;
        match change {
            Change::Checkout => {
                let hit = cache
                    .prepare_with_policy(
                        prepare_req(THREAD, EXT4_SIZE),
                        HomeImagePreparePolicy::TryCacheWithoutLockWait,
                        None,
                    )
                    .await;
                assert_eq!(hit.result(), HomeCacheCheckoutResult::Hit);
                lease = Some(hit);
            }
            Change::Replaced => {
                space(&cache, 150);
                promote_real_ext4_at(&fixture, THREAD, "new", 1).await;
                space(&cache, 65);
            }
            Change::ChangedSource => {
                let mut metadata: Value =
                    serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();
                metadata["business"]["sessionSource"] = json!({"ClaudeCode":"different-session"});
                fs::write(&path, serde_json::to_vec(&metadata).unwrap()).unwrap();
            }
            Change::Relieved => space(&cache, 140),
            Change::Drained => mode.send(RunnerMode::Draining).unwrap(),
            Change::Urgent => {
                cache.reclaim_foreground_for_test(66 * GIB).await.unwrap();
                assert!(!path.exists());
            }
            Change::None => {}
        }
        gate.release();
        worker.await.unwrap().unwrap();
        cache.drain_pressure_reclamation().await;
        grants.assert_calls(usize::from(matches!(change, Change::None)));
        match change {
            Change::Checkout => {
                assert!(lease.unwrap().home_drive_config().await.unwrap().is_some())
            }
            Change::Replaced => assert_ne!(
                metadata::MetadataReader::Single
                    .read(&path)
                    .await
                    .unwrap()
                    .image_generation,
                old.to_string()
            ),
            Change::ChangedSource | Change::Relieved | Change::Drained => assert!(path.exists()),
            Change::Urgent | Change::None => assert!(!path.exists()),
        }
        assert_eq!(
            fs::read_dir(cache.home_image_cache_dir().join(".session-backup"))
                .unwrap()
                .count(),
            0
        );
    }
}

async fn collect_and_check_delivery(cache: &HomeImageCache, result: &str, alerts: bool) {
    space(cache, 65);
    let (_, events) = capture_current_thread_events(async {
        cache.probe_home_cache_pressure().await.unwrap();
        cache.drain_pressure_reclamation().await;
    })
    .await;
    assert!(!entry(cache).metadata().exists());
    assert_eq!(
        fs::read_dir(cache.home_image_cache_dir().join(".session-backup"))
            .unwrap()
            .count(),
        0
    );
    let completion = find_captured_event(&events, "home cache session backup completed").unwrap();
    assert_eq!(completion.fields["result"], result);
    let failure = find_captured_event(&events, "evicted home session backup was not confirmed");
    assert_eq!(
        failure.map(|e| e.fields["result"].as_str()),
        alerts.then_some(result)
    );
}

#[tokio::test]
async fn only_an_explicit_obsolete_grant_ends_delivery_without_an_alert() {
    let obsolete = json!({"error":{"code":"SESSION_BACKUP_OBSOLETE","message":"unavailable"}});
    for (status, response, result, alerts) in [
        (404, obsolete.clone(), "Obsolete", false),
        (
            404,
            json!({"error":{"code":"NOT_FOUND","message":"unavailable"}}),
            "GrantFailed(Http(404))",
            true,
        ),
        (
            404,
            json!({"error":{"code":"SESSION_BACKUP_OBSOLETE"}}),
            "GrantFailed(Http(404))",
            true,
        ),
        (403, obsolete, "GrantFailed(Http(403))", true),
    ] {
        let fixture = Fixture::new().await;
        promote_real_ext4(&fixture, THREAD, "obsolete").await;
        let server = MockServer::start();
        let grants = server.mock(|when, then| {
            when.path(ROUTE);
            then.status(status).json_body(response);
        });
        let puts = server.mock(|when, then| {
            when.method(PUT);
            then.status(200);
        });
        let cache = collector(&fixture.cache, server.base_url());
        collect_and_check_delivery(&cache, result, alerts).await;
        grants.assert_calls(1);
        puts.assert_calls(0);
    }
}

#[tokio::test]
async fn uncertain_put_reauthorizes_once_and_terminal_delivery_failures_release_scratch() {
    for (status, exists, retry_status, grants, transfers, result) in [
        (504, true, 200, 2, 1, "Committed"),
        (504, false, 200, 2, 2, "Committed"),
        (408, false, 504, 2, 2, "PutFailed(Uncertain(Some(504)))"),
        (412, false, 200, 1, 1, "PutFailed(Http(412))"),
        (503, false, 200, 1, 1, "PutFailed(Http(503))"),
        (0, false, 200, 1, 0, "GrantFailed(InvalidGrant)"),
    ] {
        let fixture = Fixture::new().await;
        promote_real_ext4(&fixture, THREAD, "conditional").await;
        let server = MockServer::start();
        let cache = collector(&fixture.cache, server.base_url());
        let attempt = AtomicUsize::new(0);
        let url = server.base_url();
        let authorize = server.mock(|when, then| {
            when.path(ROUTE);
            then.respond_with(move |request| {
                let first = attempt.fetch_add(1, Ordering::SeqCst) == 0;
                let response = if !first && exists {
                    json!({"action":"exists"})
                } else {
                    let body = serde_json::from_slice(request.body_ref()).unwrap();
                    let mut headers = signed_headers(&body, first);
                    if status == 0 {
                        headers.as_object_mut().unwrap().remove("if-none-match");
                    }
                    let path = if first { "first" } else { "fresh" };
                    json!({"action":"upload","headers":headers,"url":format!("{url}/{path}")})
                };
                httpmock::HttpMockResponse::builder()
                    .status(200)
                    .body(response.to_string())
                    .build()
            });
        });
        let first = server.mock(|when, then| {
            when.method(PUT).path("/first");
            then.status(if status == 0 { 200 } else { status });
        });
        let fresh = server.mock(|when, then| {
            when.method(PUT)
                .path("/fresh")
                .header("if-match", "\"first\"");
            then.status(retry_status);
        });
        collect_and_check_delivery(&cache, result, result != "Committed").await;
        authorize.assert_calls(grants);
        first.assert_calls(transfers.min(1));
        fresh.assert_calls(usize::from(transfers == 2));
    }
}

#[tokio::test]
async fn checkout_wins_while_export_holds_a_pinned_descriptor() {
    let fixture = Fixture::new().await;
    promote_real_ext4(&fixture, THREAD, "handoff").await;
    let server = MockServer::start();
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let mut cache = collector(&fixture.cache, server.base_url());
    let gate = HomeImagePrepareLockTestGate::default();
    cache.backup_pinned_test_gate = Some(gate.clone());
    space(&cache, 65);
    let worker = tokio::spawn(async move { cache.probe_home_cache_pressure().await });
    gate.wait_entered(std::time::Duration::from_secs(5)).await;
    let mut lease = fixture
        .cache
        .prepare_with_policy(
            prepare_req(THREAD, EXT4_SIZE),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
    let Some(sandbox::HomeDriveSeedImage::Move(path)) =
        lease.home_drive_config().await.unwrap().unwrap().seed_image
    else {
        panic!("expected move handoff");
    };
    let moved = fixture.dir.path().join("active.ext4");
    fs::rename(path, &moved).unwrap();
    let (_, events) = capture_current_thread_events(async {
        gate.release();
        worker.await.unwrap().unwrap();
    })
    .await;
    assert!(find_captured_event(&events, STAGING_WARNING).is_none());
    fixture.cache.drain_pressure_reclamation().await;
    assert!(moved.exists());
    grants.assert_calls(0);
}

#[tokio::test]
async fn busy_homes_do_not_consume_the_backup_budget() {
    let fixture = Fixture::new().await;
    let server = MockServer::start();
    let cache = collector(&fixture.cache, server.base_url());
    let grants = server.mock(|when, then| {
        when.path(ROUTE);
        then.status(200).json_body(json!({"action":"exists"}));
    });
    let mut held = Vec::new();
    for second in 0..4 {
        let reuse = format!("thread:{}", Uuid::new_v4());
        promote_real_ext4_at(&fixture, &reuse, "busy", second).await;
        let key = cache.scoped_cache_key(PROFILE, &reuse, EXT4_SIZE);
        let lock = runner_host::lock::acquire(cache.entry_lock_path(&key))
            .await
            .unwrap();
        held.push((lock, cache.entry_paths(&key).metadata()));
    }
    promote_real_ext4_at(&fixture, THREAD, "available", 4).await;
    space(&cache, 65);
    cache.probe_home_cache_pressure().await.unwrap();
    cache.drain_pressure_reclamation().await;
    assert!(held.iter().all(|(_, path)| path.exists()));
    assert!(!entry(&cache).metadata().exists());
    grants.assert_calls(1);
}

#[tokio::test]
async fn invalid_native_session_is_rejected_after_removal_without_a_grant() {
    let fixture = Fixture::new().await;
    promote_session_file(&fixture, THREAD, "invalid JSONL", 0).await;
    let api = MockServer::start();
    let grants = api.mock(|when, then| {
        when.path(ROUTE);
        then.status(500);
    });
    let cache = collector(&fixture.cache, api.base_url());
    collect_and_check_delivery(&cache, "PackFailed", true).await;
    grants.assert_calls(0);
}
