use super::*;
use crate::SandboxOpReporter;

fn symlink_tarball_bytes() -> Vec<u8> {
    let mut bytes = Vec::new();
    {
        let encoder = flate2::write::GzEncoder::new(&mut bytes, flate2::Compression::default());
        let mut builder = tar::Builder::new(encoder);
        let mut header = tar::Header::new_gnu();
        header.set_entry_type(tar::EntryType::Symlink);
        header.set_size(0);
        header.set_mode(0o777);
        header.set_cksum();
        builder
            .append_link(&mut header, "link.txt", "target.txt")
            .unwrap();
        let encoder = builder.into_inner().unwrap();
        encoder.finish().unwrap();
    }
    bytes
}

fn memory_artifact_plan(url: &str, version: &str, archive_size: u64) -> StoragePlan {
    let mut entry = artifact_entry("/home/user/memory".into(), url.into(), "memory", version);
    entry.archive_size = Some(archive_size);
    plan_from_entries(Vec::new(), vec![entry], None)
}

async fn hold_archive_reader(home: &HomePaths, version: &str) -> nix::fcntl::Flock<std::fs::File> {
    let lock::TryLock::Acquired(reader) =
        lock::try_acquire_shared_or_busy(home.storage_lock("memory", version))
            .await
            .unwrap()
    else {
        panic!("foreground reader should be able to pin the resident archive");
    };
    reader
}

#[tokio::test]
async fn committed_memory_download_leaves_foreground_writer_available() {
    for (foreground_wins, foreground_reads) in [(false, false), (true, false), (true, true)] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let decoded = decoded::DecodedCache::new(home.clone());
        let version = "committed-version";
        let committed_file = b"complete committed memory archive";
        let content = tarball_with_contents(committed_file);
        let mut server = gated_archive_server(content.clone(), 1).await;
        let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
        let (reports, mut observations) = tokio::sync::mpsc::unbounded_channel();
        let reporter = SandboxOpReporter::new(move |records| {
            let _ = reports.send(records);
            std::future::ready(())
        });
        coordinator.warm_committed_memory(
            home.clone(),
            version,
            &server.url,
            content.len() as u64,
            decoded.clone(),
            reporter,
        );
        tokio::time::timeout(Duration::from_secs(5), server.requests.recv())
            .await
            .unwrap()
            .unwrap();
        let cache_dir = home.storage_cache_dir("memory", version);
        let archive = cache_dir.join("archive.tar.gz");
        assert!(!archive.exists());
        let lock::TryLock::Acquired(writer) =
            lock::try_acquire_or_busy(home.storage_lock("memory", version))
                .await
                .unwrap()
        else {
            panic!("the pending warm fetch must leave the foreground writer available");
        };
        let winner_file = b"archive already published by the foreground writer";
        let winner = tarball_with_contents(winner_file);
        let (expected_archive, expected_file): (&[u8], &[u8]) = if foreground_wins {
            write_to_cache(&cache_dir, &winner).await.unwrap();
            (&winner, winner_file)
        } else {
            (&content, committed_file)
        };
        drop(writer);
        let reader = if foreground_reads {
            Some(hold_archive_reader(&home, version).await)
        } else {
            None
        };
        server.release.add_permits(1);

        let records = tokio::time::timeout(Duration::from_secs(5), observations.recv())
            .await
            .unwrap()
            .unwrap();
        assert_background_op(
            &records,
            if foreground_reads {
                STORAGE_CACHE_BACKGROUND_FILL_BUSY
            } else if foreground_wins {
                STORAGE_CACHE_BACKGROUND_FILL_SKIPPED
            } else {
                "storage_cache_committed_memory_warm_published"
            },
            true,
        );
        assert_eq!(fs::read(archive).await.unwrap(), expected_archive);
        assert!(!staging_dir(&cache_dir).exists());
        let cached = decoded
            .get_ready("memory", version)
            .await
            .unwrap()
            .expect("committed memory warming should populate DecodedCache");
        assert_eq!(cached.files.len(), 1);
        assert_eq!(cached.files[0].path, "file.txt");
        assert_eq!(cached.files[0].content, expected_file);
        drop(reader);
        coordinator.shutdown().await;
        decoded.shutdown().await;
        server.task.await.unwrap().unwrap();
    }
}

#[tokio::test]
async fn committed_memory_reuses_resident_archive_and_skips_mismatched_download() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let decoded = decoded::DecodedCache::new(home.clone());
    let resident = home.storage_cache_dir("memory", "resident");
    let resident_file = b"complete resident archive bytes";
    let body = tarball_with_contents(resident_file);
    write_to_cache(&resident, &body).await.unwrap();
    let reader = hold_archive_reader(&home, "resident").await;
    let (url, server) = raw_http_url(http_response("200 OK", &body)).await;
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    let (reports, mut observations) = tokio::sync::mpsc::unbounded_channel();
    let reporter = SandboxOpReporter::new(move |records| {
        let _ = reports.send(records);
        std::future::ready(())
    });
    // The resident version leaves the fixture's sole GET for the mismatched
    // download. Neither case can replace a published archive.
    coordinator.warm_committed_memory(
        home.clone(),
        "resident",
        &url,
        body.len() as u64,
        decoded.clone(),
        reporter.clone(),
    );
    let skipped = tokio::time::timeout(Duration::from_secs(5), observations.recv())
        .await
        .unwrap()
        .unwrap();
    assert_background_op(&skipped, STORAGE_CACHE_BACKGROUND_FILL_SKIPPED, true);
    let resident_decoded = decoded
        .get_ready("memory", "resident")
        .await
        .unwrap()
        .expect(
            "committed memory should warm DecodedCache while a foreground reader holds the archive",
        );
    assert_eq!(resident_decoded.files.len(), 1);
    assert_eq!(resident_decoded.files[0].content, resident_file);
    drop(reader);

    coordinator.warm_committed_memory(
        home.clone(),
        "mismatched",
        &url,
        body.len() as u64 + 1,
        decoded.clone(),
        reporter,
    );
    let unavailable = tokio::time::timeout(Duration::from_secs(5), observations.recv())
        .await
        .unwrap()
        .unwrap();
    assert_background_op(
        &unavailable,
        STORAGE_CACHE_BACKGROUND_FILL_UNAVAILABLE,
        true,
    );
    assert_eq!(
        fs::read(resident.join("archive.tar.gz")).await.unwrap(),
        body
    );
    assert!(!home.storage_cache_dir("memory", "mismatched").exists());
    assert!(
        decoded
            .get_ready("memory", "mismatched")
            .await
            .unwrap()
            .is_none()
    );
    coordinator.shutdown().await;
    decoded.shutdown().await;
    await_raw_http_sequence(server).await;
}

#[tokio::test]
async fn committed_memory_warm_serves_next_lookup_from_decoded_cache() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let decoded = decoded::DecodedCache::new(home.clone());
    let version = "committed-decoded-hit";
    let payload = b"warm committed memory contents\n";
    let body = tarball_with_contents(payload);
    let (url, server) = raw_http_url(http_response("200 OK", &body)).await;
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    let (reports, mut observations) = tokio::sync::mpsc::unbounded_channel();
    let reporter = SandboxOpReporter::new(move |records| {
        let _ = reports.send(records);
        std::future::ready(())
    });

    coordinator.warm_committed_memory(
        home.clone(),
        version,
        &url,
        body.len() as u64,
        decoded.clone(),
        reporter,
    );
    let published = tokio::time::timeout(Duration::from_secs(5), observations.recv())
        .await
        .unwrap()
        .unwrap();
    assert_background_op(
        &published,
        "storage_cache_committed_memory_warm_published",
        true,
    );

    let mut plan =
        memory_artifact_plan("https://storage.example/unused", version, body.len() as u64);
    let mut telemetry = new_telemetry();
    let deferred = populate_cache_with_fresh_delivery(
        &mut plan,
        &MockSandbox::new("committed-memory-decoded-hit"),
        &home,
        &mut telemetry,
        None,
        Some(&decoded),
    )
    .await
    .unwrap();

    let ops = telemetry.pending_ops_snapshot();
    assert_op(&ops, STORAGE_CACHE_ARTIFACT_DECODED, true);
    assert_no_op(&ops, STORAGE_CACHE_ARTIFACT_ARCHIVE_HIT);
    let files = plan.take_decoded();
    assert_eq!(files.len(), 1);
    assert_eq!(files[0].1.files.len(), 1);
    assert_eq!(files[0].1.files[0].path, "file.txt");
    assert_eq!(files[0].1.files[0].content, payload);
    let deferred = deferred.expect("decoded hit with resident archive should schedule retirement");
    assert_eq!(deferred.groups.len(), 1);
    assert!(matches!(
        deferred.groups[0].1,
        BackgroundFillAction::RetireArchive(_)
    ));

    coordinator.shutdown().await;
    decoded.shutdown().await;
    await_raw_http_sequence(server).await;
}

#[tokio::test]
async fn committed_memory_ineligible_archive_falls_back_to_archive_hit() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let decoded = decoded::DecodedCache::new(home.clone());
    let version = "committed-ineligible";
    let body = symlink_tarball_bytes();
    let (url, server) = raw_http_url(http_response("200 OK", &body)).await;
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    let (reports, mut observations) = tokio::sync::mpsc::unbounded_channel();
    let reporter = SandboxOpReporter::new(move |records| {
        let _ = reports.send(records);
        std::future::ready(())
    });

    coordinator.warm_committed_memory(
        home.clone(),
        version,
        &url,
        body.len() as u64,
        decoded.clone(),
        reporter,
    );
    let published = tokio::time::timeout(Duration::from_secs(5), observations.recv())
        .await
        .unwrap()
        .unwrap();
    assert_background_op(
        &published,
        "storage_cache_committed_memory_warm_published",
        true,
    );
    let archive_path = home
        .storage_cache_dir("memory", version)
        .join("archive.tar.gz");
    assert_eq!(fs::read(&archive_path).await.unwrap(), body);
    assert!(
        decoded
            .get_ready("memory", version)
            .await
            .unwrap()
            .is_none()
    );

    let mut plan =
        memory_artifact_plan("https://storage.example/unused", version, body.len() as u64);
    let mut telemetry = new_telemetry();
    let _deferred = populate_cache_with_fresh_delivery(
        &mut plan,
        &MockSandbox::new("committed-memory-ineligible-fallback"),
        &home,
        &mut telemetry,
        None,
        Some(&decoded),
    )
    .await
    .unwrap();

    let ops = telemetry.pending_ops_snapshot();
    assert_op(&ops, STORAGE_CACHE_ARTIFACT_ARCHIVE_HIT, true);
    assert_no_op(&ops, STORAGE_CACHE_ARTIFACT_DECODED);
    assert!(plan.take_decoded().is_empty());
    assert!(
        artifact_archive_url(&plan, 0)
            .unwrap()
            .starts_with("file://")
    );
    assert_eq!(fs::read(&archive_path).await.unwrap(), body);

    coordinator.shutdown().await;
    decoded.shutdown().await;
    await_raw_http_sequence(server).await;
}

#[tokio::test]
async fn committed_memory_corrupt_archive_reports_failure_and_preserves_archive() {
    let temp = tempfile::tempdir().unwrap();
    let home = home_at(&temp);
    let decoded = decoded::DecodedCache::new(home.clone());
    let version = "committed-corrupt";
    let body = b"corrupt non-gzip committed memory payload";
    let (url, server) = raw_http_url(http_response("200 OK", body)).await;
    let coordinator = StorageCacheBackgroundFillCoordinator::new().unwrap();
    let (reports, mut observations) = tokio::sync::mpsc::unbounded_channel();
    let reporter = SandboxOpReporter::new(move |records| {
        let _ = reports.send(records);
        std::future::ready(())
    });

    coordinator.warm_committed_memory(
        home.clone(),
        version,
        &url,
        body.len() as u64,
        decoded.clone(),
        reporter,
    );
    let failed = tokio::time::timeout(Duration::from_secs(5), observations.recv())
        .await
        .unwrap()
        .unwrap();
    assert_background_op(&failed, STORAGE_CACHE_BACKGROUND_FILL_FAILED, false);
    assert_eq!(
        fs::read(
            home.storage_cache_dir("memory", version)
                .join("archive.tar.gz")
        )
        .await
        .unwrap(),
        body
    );
    assert!(
        decoded
            .get_ready("memory", version)
            .await
            .unwrap()
            .is_none()
    );

    coordinator.shutdown().await;
    decoded.shutdown().await;
    await_raw_http_sequence(server).await;
}

#[tokio::test]
async fn queued_committed_memory_and_fill_deduplication_preserves_decoded_cache() {
    for fill_first in [false, true] {
        let temp = tempfile::tempdir().unwrap();
        let home = home_at(&temp);
        let decoded = decoded::DecodedCache::new(home.clone());
        let payload = b"promoted committed memory payload";
        let bytes = tarball_with_contents(payload);
        let mut server = gated_archive_server(bytes.clone(), 2).await;
        let coordinator = StorageCacheBackgroundFillCoordinator::new_with_limits(1, 8).unwrap();
        let reporter = SandboxOpReporter::new(|_| std::future::ready(()));
        let group = |name: &str, version: &str| {
            let target = cache_target_from_entry(
                ArchiveHandle::artifact(0),
                &server.url.replace("archive.tar.gz", name),
                name,
                version,
                Some(bytes.len() as u64),
            )
            .unwrap();
            CacheTargetGroup {
                representative: target,
                additional_targets: Vec::new(),
                archive_size: Some(bytes.len() as u64),
                decoded_ready_observed: false,
            }
        };

        assert_eq!(
            coordinator.submit(
                group("anchor", "v1"),
                home.clone(),
                reporter.clone(),
                BackgroundFillAction::Fill(None),
            ),
            BackgroundFillAdmission::Accepted
        );
        tokio::time::timeout(Duration::from_secs(5), server.requests.recv())
            .await
            .unwrap()
            .unwrap();

        let version = if fill_first {
            "fill-first"
        } else {
            "warm-first"
        };
        let mut actions = [
            BackgroundFillAction::WarmCommittedMemory(decoded.clone()),
            BackgroundFillAction::Fill(None),
        ];
        if fill_first {
            actions.reverse();
        }
        for (index, action) in actions.into_iter().enumerate() {
            assert_eq!(
                coordinator.submit(
                    group("memory", version),
                    home.clone(),
                    reporter.clone(),
                    action,
                ),
                if index == 0 {
                    BackgroundFillAdmission::Accepted
                } else {
                    BackgroundFillAdmission::Deduplicated
                }
            );
        }

        server.release.add_permits(2);
        tokio::time::timeout(Duration::from_secs(5), coordinator.wait_idle_for_test())
            .await
            .expect("queued fill and committed memory promotion should finish");

        assert_eq!(
            fs::read(
                home.storage_cache_dir("memory", version)
                    .join("archive.tar.gz")
            )
            .await
            .unwrap(),
            bytes
        );
        let cached = decoded
            .get_ready("memory", version)
            .await
            .unwrap()
            .expect("promoted Fill should preserve DecodedCache from WarmCommittedMemory");
        assert_eq!(cached.files.len(), 1);
        assert_eq!(cached.files[0].content, payload);

        coordinator.shutdown().await;
        decoded.shutdown().await;
        server.task.await.unwrap().unwrap();
    }
}
