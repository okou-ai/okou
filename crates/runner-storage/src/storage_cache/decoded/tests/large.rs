use super::*;
use std::fs;
use std::os::unix::fs::MetadataExt;

pub(super) fn fixture_files(
    count: usize,
    bytes: usize,
    random_bytes: usize,
    long_paths: bool,
) -> Vec<StorageFile> {
    let random_bytes = random_bytes.min(bytes);
    let directory = if long_paths {
        "a".repeat(110)
    } else {
        String::new()
    };
    (0..count)
        .map(|index| {
            let mut content = vec![b'x'; bytes];
            let mut state = index as u64 + 1;
            for byte in &mut content[..random_bytes] {
                state ^= state << 13;
                state ^= state >> 7;
                state ^= state << 17;
                *byte = state as u8;
            }
            StorageFile {
                path: if long_paths {
                    format!("rollouts/{directory}/{index:04}.md")
                } else {
                    format!("file-{index:04}")
                },
                mode: 0o640,
                mtime: 1234567890,
                content,
            }
        })
        .collect()
}

pub(super) fn archive_files(files: &[StorageFile]) -> Vec<u8> {
    // Use fast fixture compression while callers enforce the real admission bounds.
    let encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
    let mut builder = tar::Builder::new(std::io::BufWriter::new(encoder));
    for file in files {
        let mut header = tar::Header::new_gnu();
        header.set_size(file.content.len() as u64);
        header.set_mode(file.mode);
        header.set_mtime(file.mtime);
        builder
            .append_data(&mut header, &file.path, &file.content[..])
            .unwrap();
    }
    // Flush all tar bytes before finishing the gzip stream.
    builder
        .into_inner()
        .unwrap()
        .into_inner()
        .unwrap()
        .finish()
        .unwrap()
}

#[tokio::test]
async fn production_warming_survives_restart_and_full_guest_delivery() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().join("host"));
    let mut files = fixture_files(storage_files::MAX_FILES, 2048, 512, true);
    for file in &mut files {
        file.mtime = 1;
    }
    assert_eq!(
        files.iter().map(|f| f.content.len()).sum::<usize>(),
        storage_files::MAX_STORAGE_BYTES
    );
    assert!(files.iter().map(|f| f.path.len()).sum::<usize>() > 128 * 1024);
    let archive = archive_files(&files);
    assert!(archive.len() > 2 * 1024 * 1024);
    assert!(archive.len() <= MAX_ADMITTED_COMPRESSED_BYTES);
    let source = home.storage_cache_dir("memory-fixture", "v1");
    fs::create_dir_all(&source).unwrap();
    fs::write(source.join("archive.tar.gz"), archive).unwrap();
    drop(
        runner_host::lock::try_acquire_or_busy_blocking(&home.storage_lock("memory-fixture", "v1"))
            .unwrap(),
    );
    let cache = DecodedCache::new(home.clone());
    cache
        .warm_from_archive("memory-fixture", "v1")
        .await
        .unwrap();
    let entry = disk::paths(&home, "memory-fixture", "v1").0;
    let index = fs::read(entry.join("index.json")).unwrap();
    assert!(index.len() > 256 * 1024);
    assert!(index.len() <= MAX_ADMITTED_INDEX_BYTES);
    cache.shutdown().await;
    assert_eq!(fs::read(entry.join("index.json")).unwrap(), index);

    let restarted = DecodedCache::new(home);
    let ready = restarted
        .get_ready("memory-fixture", "v1")
        .await
        .unwrap()
        .unwrap();
    assert_eq!(ready.files, files);
    let target = root.path().join("guest-memory");
    let manifest = serde_json::to_vec(&serde_json::json!({
        "storageMounts": [{"mountPath": target, "archiveUrl": "file:///must-not-be-opened"}]
    }))
    .unwrap();
    let input = storage_files::encode_input(&manifest, &[(target.to_str().unwrap(), &ready.files)])
        .unwrap();
    assert!(guest_storage_apply::run_storage_files_bytes(&input));
    drop(input);
    for file in &files {
        let path = target.join(&file.path);
        assert_eq!(fs::read(&path).unwrap(), file.content);
        let metadata = fs::metadata(path).unwrap();
        assert_eq!(metadata.mode() & 0o777, file.mode);
        assert_eq!(metadata.mtime() as u64, file.mtime);
    }
    drop(ready);
    restarted.shutdown().await;
    assert_eq!(restarted.0.memory.available_permits(), CAPACITY);
}

#[tokio::test]
async fn previous_policy_rejection_allows_current_warming_and_delivery_after_restart() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    // This count exceeded the previous 1,024-file producer policy.
    let files = fixture_files(1025, 64, 32, false);
    let archive = archive_files(&files);
    for name in ["retained", "fresh"] {
        let source = home.storage_cache_dir(name, "v1");
        fs::create_dir_all(&source).unwrap();
        fs::write(source.join("archive.tar.gz"), &archive).unwrap();
        drop(
            runner_host::lock::try_acquire_or_busy_blocking(&home.storage_lock(name, "v1"))
                .unwrap(),
        );
    }
    use runner_host::paths::short_digest;
    let rejected = home
        .storages_dir()
        .join(short_digest("retained"))
        .join(format!("decoded-v1-rejected-{}", short_digest("v1")));
    fs::create_dir_all(&rejected).unwrap();
    let index = serde_json::to_vec(&serde_json::json!({
        "name": "retained", "version": "v1", "compressed_bytes": archive.len(), "files": null
    }))
    .unwrap();
    fs::write(rejected.join("index.json"), &index).unwrap();
    for pass in 0..2 {
        let cache = DecodedCache::new(home.clone());
        cache.warm_from_archive("retained", "v1").await.unwrap();
        let ready = cache.get_ready("retained", "v1").await.unwrap().unwrap();
        assert_eq!(ready.files, files);
        let target = root.path().join(format!("guest-memory-{pass}"));
        let manifest = serde_json::to_vec(&serde_json::json!({
            "storageMounts": [{"mountPath": target, "archiveUrl": "file:///must-not-be-opened"}]
        }))
        .unwrap();
        let input =
            storage_files::encode_input(&manifest, &[(target.to_str().unwrap(), &ready.files)])
                .unwrap();
        assert!(guest_storage_apply::run_storage_files_bytes(&input));
        for file in &files {
            let path = target.join(&file.path);
            assert_eq!(fs::read(&path).unwrap(), file.content);
            let metadata = fs::metadata(path).unwrap();
            assert_eq!(metadata.mode() & 0o777, file.mode);
            assert_eq!(metadata.mtime() as u64, file.mtime);
        }
        drop(ready);
        cache.warm_from_archive("fresh", "v1").await.unwrap();
        assert_eq!(
            cache.get_ready("fresh", "v1").await.unwrap().unwrap().files,
            files
        );
        cache.shutdown().await;
        assert_eq!(cache.0.memory.available_permits(), CAPACITY);
        assert_eq!(fs::read(rejected.join("index.json")).unwrap(), index);
        assert_eq!(
            fs::read(
                home.storage_cache_dir("retained", "v1")
                    .join("archive.tar.gz")
            )
            .unwrap(),
            archive
        );
        assert!(disk::paths(&home, "retained", "v1").0.exists());
    }
}

#[test]
fn content_boundaries_are_independent_of_gzip_size() {
    let cancel = CancellationToken::new();
    let files = fixture_files(
        MAX_ADMITTED_STORAGE_BYTES / storage_files::MAX_FILE_BYTES,
        storage_files::MAX_FILE_BYTES,
        storage_files::MAX_FILE_BYTES / 3,
        false,
    );
    let gzip = archive_files(&files);
    assert!(gzip.len() <= MAX_COMPRESSED_BYTES);
    assert_eq!(decode(&gzip, &cancel).unwrap().unwrap(), files);
    drop(gzip);
    let mut overflow = files;
    overflow.push(StorageFile {
        path: "extra".into(),
        mode: 0o640,
        mtime: 1,
        content: vec![1],
    });
    assert!(
        decode(&archive_files(&overflow), &cancel)
            .unwrap()
            .is_none()
    );
}

#[tokio::test]
async fn production_warming_enforces_activated_count_content_and_longname_admission() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let cache = DecodedCache::new(home.clone());
    let check = async |name: &str, files: &[StorageFile], admitted: bool| {
        let gzip = archive_files(files);
        assert!(gzip.len() <= MAX_ADMITTED_COMPRESSED_BYTES);
        let source = home.storage_cache_dir(name, "v1");
        fs::create_dir_all(&source).unwrap();
        fs::write(source.join("archive.tar.gz"), &gzip).unwrap();
        drop(
            runner_host::lock::try_acquire_or_busy_blocking(&home.storage_lock(name, "v1"))
                .unwrap(),
        );
        cache.warm_from_archive(name, "v1").await.unwrap();
        assert_eq!(
            cache
                .get_ready(name, "v1")
                .await
                .unwrap()
                .as_ref()
                .map(|ready| ready.files.as_slice()),
            admitted.then_some(files)
        );
        assert_eq!(fs::read(source.join("archive.tar.gz")).unwrap(), gzip);
    };
    {
        let files = fixture_files(MAX_ADMITTED_FILES + 1, 64, 32, false);
        check("small", &files[..MAX_ADMITTED_FILES], true).await;
        check("count", &files, false).await;
    }
    check(
        "content",
        &fixture_files(
            MAX_ADMITTED_STORAGE_BYTES / storage_files::MAX_FILE_BYTES + 1,
            storage_files::MAX_FILE_BYTES,
            storage_files::MAX_FILE_BYTES / 3,
            false,
        ),
        false,
    )
    .await;
    check("longnames", &fixture_files(1, 256, 128, true), true).await;
    cache.shutdown().await;
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);
}

#[test]
fn gzip_optional_metadata_retains_the_locked_decoder_field_bounds() {
    let cancel = CancellationToken::new();
    for extra in [0, 1] {
        let encoder = flate2::GzBuilder::new()
            .extra(vec![b'c'; u16::MAX as usize])
            .filename(vec![b'a'; u16::MAX as usize])
            .comment(vec![b'b'; u16::MAX as usize + extra])
            .write(Vec::new(), flate2::Compression::none());
        let mut builder = tar::Builder::new(encoder);
        let mut header = tar::Header::new_gnu();
        header.set_size(1);
        header.set_mode(0o640);
        header.set_cksum();
        builder.append_data(&mut header, "file", &b"x"[..]).unwrap();
        let gzip = builder.into_inner().unwrap().finish().unwrap();
        assert!(gzip.len() <= MAX_COMPRESSED_BYTES);
        let result = decode(&gzip, &cancel);
        if extra == 0 {
            assert!(result.unwrap().is_some());
        } else {
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::InvalidInput);
        }
    }
}

#[tokio::test]
async fn large_ready_read_ahead_skips_a_body_that_does_not_fit_but_keeps_small_hits() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let cancel = CancellationToken::new();
    for (name, count) in [("big", 16), ("medium", 10), ("small", 1)] {
        disk::publish(
            &home,
            name,
            "v1",
            MAX_COMPRESSED_BYTES,
            Some(&fixture_files(
                count,
                storage_files::MAX_FILE_BYTES,
                storage_files::MAX_FILE_BYTES / 2,
                false,
            )),
            &cancel,
        )
        .unwrap();
    }
    let cache = DecodedCache::new(home);
    let keys = ["big", "big", "big", "medium", "big", "small"];
    let ready = cache
        .get_ready_batch(&keys.map(|name| Some((name, "v1"))))
        .await
        .unwrap();
    assert_eq!(
        ready.iter().map(Option::is_some).collect::<Vec<_>>(),
        [true, true, true, true, false, true]
    );
    let bytes: usize = ready
        .iter()
        .flatten()
        .flat_map(|f| &f.files)
        .map(|f| f.content.len())
        .sum();
    assert_eq!(bytes, 59 * storage_files::MAX_FILE_BYTES);
    assert!(bytes < READ_AHEAD_BYTES);
    drop(ready);
    cache.shutdown().await;
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);
}

#[tokio::test]
async fn empty_files_preserve_ready_file_read_ahead_and_allow_later_small_hits() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let cancel = CancellationToken::new();
    let files = fixture_files(1024, 0, 0, false);
    for (name, count) in [
        ("wide", 1024),
        ("medium", 1000),
        ("small", 24),
        ("single", 1),
    ] {
        disk::publish(
            &home,
            name,
            "v1",
            MAX_COMPRESSED_BYTES,
            Some(files.get(..count).unwrap()),
            &cancel,
        )
        .unwrap();
    }
    let cache = DecodedCache::new(home);
    drop(files);
    let keys = ["wide", "wide", "wide", "medium", "wide", "small", "single"];
    let ready = cache
        .get_ready_batch(&keys.map(|name| Some((name, "v1"))))
        .await
        .unwrap();
    assert_eq!(
        ready.iter().map(Option::is_some).collect::<Vec<_>>(),
        [true, true, true, true, false, true, false]
    );
    let mut files = ready.iter().flatten().flat_map(|entry| &entry.files);
    assert_eq!(files.clone().count(), 4096);
    assert!(files.all(|file| file.content.is_empty()));
    drop(ready);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);
    // This is a per-batch optional budget, not persistent rejection of a valid entry.
    assert!(cache.get_ready("wide", "v1").await.unwrap().is_some());
    cache.shutdown().await;
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);
}

#[tokio::test]
async fn exhausted_file_read_ahead_does_not_hide_later_invalid_metadata() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let cancel = CancellationToken::new();
    let files = fixture_files(1024, 0, 0, false);
    for (name, count) in [
        ("first", 1024),
        ("second", 1024),
        ("third", 1024),
        ("fourth", 1024),
        ("invalid", 1),
    ] {
        disk::publish(
            &home,
            name,
            "v1",
            MAX_COMPRESSED_BYTES,
            Some(files.get(..count).unwrap()),
            &cancel,
        )
        .unwrap();
    }
    drop(files);
    let index_path = disk::paths(&home, "invalid", "v1").0.join("index.json");
    let mut index: serde_json::Value =
        serde_json::from_slice(&fs::read(&index_path).unwrap()).unwrap();
    index["files"][0]["mode"] = serde_json::json!(0o1000);
    fs::write(index_path, serde_json::to_vec(&index).unwrap()).unwrap();

    let cache = DecodedCache::new(home);
    let keys = ["first", "second", "third", "fourth", "invalid"];
    let error = cache
        .get_ready_batch(&keys.map(|name| Some((name, "v1"))))
        .await
        .expect_err("invalid metadata must not be skipped when the file budget is full");
    assert_eq!(error.kind(), io::ErrorKind::InvalidData);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);
    cache.shutdown().await;
}

#[tokio::test]
async fn retained_large_hits_exhaust_optional_budget_without_leaking_permits() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let cancel = CancellationToken::new();
    let files = fixture_files(
        storage_files::MAX_STORAGE_BYTES / storage_files::MAX_FILE_BYTES,
        storage_files::MAX_FILE_BYTES,
        storage_files::MAX_FILE_BYTES / 2,
        false,
    );
    disk::publish(
        &home,
        "large",
        "v1",
        MAX_COMPRESSED_BYTES,
        Some(&files),
        &cancel,
    )
    .unwrap();
    disk::publish(
        &home,
        "tiny",
        "v1",
        1024,
        Some(&fixture_files(1, 64, 32, false)),
        &cancel,
    )
    .unwrap();
    let cache = DecodedCache::new(home);
    let mut held = Vec::new();
    for _ in 0..=CAPACITY / files.iter().map(|file| file.content.len()).sum::<usize>() {
        let Some(ready) = cache.get_ready("large", "v1").await.unwrap() else {
            break;
        };
        assert_eq!(ready.files, files);
        held.push(ready);
    }
    assert!(!held.is_empty());
    assert!(cache.0.memory.available_permits() < FILL_RESERVATION as usize);
    assert!(cache.get_ready("large", "v1").await.unwrap().is_none());
    // Uniform reservation deliberately makes even a valid tiny entry optional
    // under pressure; budget exhaustion must not corrupt it or queue work.
    assert!(cache.get_ready("tiny", "v1").await.unwrap().is_none());
    drop(held);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);
    let ready = cache.get_ready("large", "v1").await.unwrap().unwrap();
    assert_eq!(ready.files, files);
    drop(ready);
    let tiny = cache.get_ready("tiny", "v1").await.unwrap().unwrap();
    assert_eq!(tiny.files[0].content.len(), 64);
    drop(tiny);
    cache.shutdown().await;
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);
}

#[tokio::test]
async fn compressed_source_limit_refuses_fill_without_creating_a_positive_entry() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let source = home.storage_cache_dir("large", "v1");
    fs::create_dir_all(&source).unwrap();
    fs::File::create(source.join("archive.tar.gz"))
        .unwrap()
        .set_len(MAX_ADMITTED_COMPRESSED_BYTES as u64 + 1)
        .unwrap();
    drop(
        runner_host::lock::try_acquire_or_busy_blocking(&home.storage_lock("large", "v1")).unwrap(),
    );
    let cache = DecodedCache::new(home);
    cache.warm_from_archive("large", "v1").await.unwrap();
    assert!(cache.get_ready("large", "v1").await.unwrap().is_none());
    cache.shutdown().await;
}

#[tokio::test]
async fn parallel_batch_lookup_matches_serial_budgets_order_and_errors() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let cancel = CancellationToken::new();

    // Seed entries of varying sizes to exercise MAX_PAYLOAD_BYTES stop,
    // SpeculativeBudget DeferredForOrder recovery, duplicate keys, misses,
    // and archive_retirement_candidate across >= LOOKUP_PARALLEL_MIN_KEYS keys.
    for (name, count, with_archive) in [
        ("big-a", 16usize, true),
        ("big-b", 16, false),
        ("big-c", 16, true),
        ("medium", 10, false),
        ("small", 1, true),
    ] {
        disk::publish(
            &home,
            name,
            "v1",
            MAX_COMPRESSED_BYTES,
            Some(&fixture_files(
                count,
                storage_files::MAX_FILE_BYTES,
                storage_files::MAX_FILE_BYTES / 2,
                false,
            )),
            &cancel,
        )
        .unwrap();
        if with_archive {
            let archive_dir = home.storage_cache_dir(name, "v1");
            fs::create_dir_all(&archive_dir).unwrap();
            fs::write(archive_dir.join("archive.tar.gz"), b"archive").unwrap();
        }
    }

    let cache = DecodedCache::new(home.clone());
    let keys: Vec<Option<(&str, &str)>> = vec![
        Some(("big-a", "v1")),
        None,
        Some(("missing", "v1")),
        Some(("big-b", "v1")),
        Some(("big-c", "v1")),
        Some(("medium", "v1")),
        Some(("big-a", "v1")),
        Some(("small", "v1")),
        Some(("small", "v1")),
        Some(("small", "v1")),
        Some(("small", "v1")),
    ];
    assert!(keys.iter().flatten().count() >= LOOKUP_PARALLEL_MIN_KEYS);

    let serial = cache.get_ready_batch_with_workers(&keys, 1).await.unwrap();
    let parallel = cache.get_ready_batch_with_workers(&keys, 4).await.unwrap();
    assert_eq!(serial.len(), parallel.len());
    for (s, p) in serial.iter().zip(parallel.iter()) {
        assert_eq!(s.is_some(), p.is_some());
        if let (Some(s), Some(p)) = (s, p) {
            assert_eq!(s.files, p.files);
            assert_eq!(
                s.archive_retirement_candidate,
                p.archive_retirement_candidate
            );
        }
    }
    // big-a(16) + big-b(16) + big-c(16) + medium(10) = 58 * 256 KiB = 14.5 MiB.
    // The repeated big-a(16) does not fit remaining READ_AHEAD_BYTES, while the
    // next two small(1) entries reach storage_files::MAX_PAYLOAD_BYTES (15 MiB)
    // and stop further reads deterministically.
    assert_eq!(
        parallel.iter().map(Option::is_some).collect::<Vec<_>>(),
        [
            true, false, false, true, true, true, false, true, true, false, false
        ]
    );
    drop(serial);
    drop(parallel);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);

    // Duplicate keys must still succeed concurrently even when the orphan lock was removed.
    let (_, small_lock) = disk::paths(&home, "small", "v1");
    fs::remove_file(&small_lock).unwrap();
    let dup_keys = vec![Some(("small", "v1")); 16];
    let dup_hits = cache
        .get_ready_batch_with_workers(&dup_keys, 4)
        .await
        .unwrap();
    assert!(dup_hits.iter().all(Option::is_some));
    assert!(small_lock.is_file());
    drop(dup_hits);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);

    // Under tight memory pressure (only one FILL_RESERVATION available), parallel
    // lookup must match serial admission and return zero leaks.
    let pressure = Arc::clone(&cache.0.memory)
        .try_acquire_many_owned((CAPACITY - FILL_RESERVATION as usize) as u32)
        .unwrap();
    let pressured_serial = cache.get_ready_batch_with_workers(&keys, 1).await.unwrap();
    let pressured_serial_mask: Vec<bool> = pressured_serial.iter().map(Option::is_some).collect();
    drop(pressured_serial);
    let pressured = cache.get_ready_batch_with_workers(&keys, 4).await.unwrap();
    assert_eq!(
        pressured.iter().map(Option::is_some).collect::<Vec<_>>(),
        pressured_serial_mask
    );
    assert!(pressured[0].is_some());
    assert!(pressured[1..].iter().all(Option::is_none));
    drop(pressured);
    drop(pressure);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);

    // Partial pressure: enough room for two 4 MiB entries plus FILL_RESERVATION
    // must admit the exact same prefix in parallel as in serial without prematurely
    // releasing uncommitted reservation permits while speculative slots remain live.
    let partial_pressure = Arc::clone(&cache.0.memory)
        .try_acquire_many_owned((CAPACITY - FILL_RESERVATION as usize - 5 * 1024 * 1024) as u32)
        .unwrap();
    let partial_serial = cache.get_ready_batch_with_workers(&keys, 1).await.unwrap();
    let partial_serial_mask: Vec<bool> = partial_serial.iter().map(Option::is_some).collect();
    drop(partial_serial);
    let partial_parallel = cache.get_ready_batch_with_workers(&keys, 4).await.unwrap();
    assert_eq!(
        partial_parallel
            .iter()
            .map(Option::is_some)
            .collect::<Vec<_>>(),
        partial_serial_mask
    );
    assert_eq!(
        partial_parallel
            .iter()
            .map(Option::is_some)
            .collect::<Vec<_>>(),
        [
            true, false, false, true, false, false, false, false, false, false, false
        ]
    );
    drop(partial_parallel);
    drop(partial_pressure);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);

    // Concurrent parallel batches under tight pressure must never oversubscribe
    // CAPACITY or leak permits.
    let tight_pressure = Arc::clone(&cache.0.memory)
        .try_acquire_many_owned((CAPACITY - FILL_RESERVATION as usize - 1024 * 1024) as u32)
        .unwrap();
    let (batch_a, batch_b) = tokio::join!(
        cache.get_ready_batch_with_workers(&keys, 4),
        cache.get_ready_batch_with_workers(&keys, 4)
    );
    let batch_a = batch_a.unwrap();
    let batch_b = batch_b.unwrap();
    let hits_a = batch_a.iter().filter(|entry| entry.is_some()).count();
    let hits_b = batch_b.iter().filter(|entry| entry.is_some()).count();
    assert!(hits_a + hits_b >= 1);
    assert!(cache.0.memory.available_permits() <= CAPACITY);
    drop(batch_a);
    drop(batch_b);
    drop(tight_pressure);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);

    // Exhausted READ_AHEAD_FILES in a parallel batch must not hide later invalid metadata,
    // and earliest-index errors take precedence deterministically.
    let empty_files = fixture_files(1024, 0, 0, false);
    for name in [
        "wide-0",
        "wide-1",
        "wide-2",
        "wide-3",
        "bad-early",
        "bad-late",
    ] {
        let count = if name.starts_with("wide-") { 1024 } else { 1 };
        disk::publish(
            &home,
            name,
            "v1",
            MAX_COMPRESSED_BYTES,
            Some(empty_files.get(..count).unwrap()),
            &cancel,
        )
        .unwrap();
    }
    let early_index = disk::paths(&home, "bad-early", "v1").0.join("index.json");
    let mut early_json: serde_json::Value =
        serde_json::from_slice(&fs::read(&early_index).unwrap()).unwrap();
    early_json["files"][0]["mode"] = serde_json::json!(0o1000);
    fs::write(early_index, serde_json::to_vec(&early_json).unwrap()).unwrap();
    fs::write(
        disk::paths(&home, "bad-late", "v1").0.join("index.json"),
        b"{",
    )
    .unwrap();

    let err_keys = [
        Some(("wide-0", "v1")),
        Some(("wide-1", "v1")),
        Some(("wide-2", "v1")),
        Some(("wide-3", "v1")),
        Some(("missing-a", "v1")),
        Some(("missing-b", "v1")),
        Some(("missing-c", "v1")),
        Some(("bad-early", "v1")),
        Some(("bad-late", "v1")),
    ];
    let serial_err = cache
        .get_ready_batch_with_workers(&err_keys, 1)
        .await
        .expect_err("serial lookup must reject invalid metadata past full file budget");
    let parallel_err = cache
        .get_ready_batch_with_workers(&err_keys, 4)
        .await
        .expect_err("parallel lookup must reject invalid metadata past full file budget");
    assert_eq!(serial_err.kind(), io::ErrorKind::InvalidData);
    assert_eq!(parallel_err.kind(), io::ErrorKind::InvalidData);
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);

    // Budget-exceeded entries with damaged data.bin must deterministically
    // miss in parallel just like serial (regardless of worker scheduling order),
    // while entries that fit remaining budgets still fail closed.
    for (name, count) in [("body-oversized", 16usize), ("body-small", 1)] {
        disk::publish(
            &home,
            name,
            "v1",
            MAX_COMPRESSED_BYTES,
            Some(&fixture_files(
                count,
                storage_files::MAX_FILE_BYTES,
                storage_files::MAX_FILE_BYTES / 2,
                false,
            )),
            &cancel,
        )
        .unwrap();
        fs::remove_file(disk::paths(&home, name, "v1").0.join("data.bin")).unwrap();
    }
    // 14.5 MiB ready (< MAX_PAYLOAD_BYTES 15 MiB) leaves 1.5 MiB of READ_AHEAD_BYTES:
    // body-oversized (4 MiB) exceeds remaining budget and must miss deterministically.
    let byte_budget_keys = [
        Some(("big-a", "v1")),
        Some(("big-b", "v1")),
        Some(("big-c", "v1")),
        Some(("medium", "v1")),
        Some(("missing-1", "v1")),
        Some(("missing-2", "v1")),
        Some(("missing-3", "v1")),
        Some(("body-oversized", "v1")),
    ];
    for _ in 0..8 {
        let serial_budget = cache
            .get_ready_batch_with_workers(&byte_budget_keys, 1)
            .await
            .unwrap();
        let parallel_budget = cache
            .get_ready_batch_with_workers(&byte_budget_keys, 4)
            .await
            .unwrap();
        assert_eq!(
            serial_budget
                .iter()
                .map(Option::is_some)
                .collect::<Vec<_>>(),
            [true, true, true, true, false, false, false, false]
        );
        assert_eq!(
            parallel_budget
                .iter()
                .map(Option::is_some)
                .collect::<Vec<_>>(),
            [true, true, true, true, false, false, false, false]
        );
    }
    // Same 14.5 MiB ready + body-small (256 KiB) fits remaining budget and must error.
    let fitting_err_keys = [
        Some(("big-a", "v1")),
        Some(("big-b", "v1")),
        Some(("big-c", "v1")),
        Some(("medium", "v1")),
        Some(("missing-1", "v1")),
        Some(("missing-2", "v1")),
        Some(("missing-3", "v1")),
        Some(("body-small", "v1")),
    ];
    assert_eq!(
        cache
            .get_ready_batch_with_workers(&fitting_err_keys, 1)
            .await
            .unwrap_err()
            .kind(),
        io::ErrorKind::NotFound
    );
    assert_eq!(
        cache
            .get_ready_batch_with_workers(&fitting_err_keys, 4)
            .await
            .unwrap_err()
            .kind(),
        io::ErrorKind::NotFound
    );
    // Exhausted READ_AHEAD_FILES (4096 files, 0 bytes) + valid index with missing data.bin
    // must also miss deterministically in both serial and parallel.
    let file_budget_keys = [
        Some(("wide-0", "v1")),
        Some(("wide-1", "v1")),
        Some(("wide-2", "v1")),
        Some(("wide-3", "v1")),
        Some(("missing-1", "v1")),
        Some(("missing-2", "v1")),
        Some(("missing-3", "v1")),
        Some(("body-small", "v1")),
    ];
    for _ in 0..8 {
        let serial_files = cache
            .get_ready_batch_with_workers(&file_budget_keys, 1)
            .await
            .unwrap();
        let parallel_files = cache
            .get_ready_batch_with_workers(&file_budget_keys, 4)
            .await
            .unwrap();
        assert_eq!(
            serial_files.iter().map(Option::is_some).collect::<Vec<_>>(),
            [true, true, true, true, false, false, false, false]
        );
        assert_eq!(
            parallel_files
                .iter()
                .map(Option::is_some)
                .collect::<Vec<_>>(),
            [true, true, true, true, false, false, false, false]
        );
    }
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);

    // Shutdown cancels parallel lookup cleanly without leaking permits.
    cache.shutdown().await;
    assert_eq!(
        cache
            .get_ready_batch_with_workers(&keys, 4)
            .await
            .unwrap_err()
            .kind(),
        io::ErrorKind::Interrupted
    );
    assert_eq!(cache.0.memory.available_permits(), CAPACITY);
}

#[test]
fn trim_speculative_tail_demotes_entries_past_projected_budgets() {
    let make_ready = |count: usize, bytes: usize| {
        Mutex::new(Some(Ok(disk::SpeculativeLookup::Ready(disk::ReadyEntry {
            files: fixture_files(count, bytes, 0, false),
            archive_retirement_candidate: false,
        }))))
    };
    let mut slots = vec![
        make_ready(16, storage_files::MAX_FILE_BYTES), // 4 MiB -> fits (8 + 4 = 12 MiB)
        make_ready(16, storage_files::MAX_FILE_BYTES), // 4 MiB -> fits (12 + 4 = 16 MiB)
        make_ready(16, storage_files::MAX_FILE_BYTES), // 4 MiB -> exceeds MAX_PAYLOAD_BYTES / READ_AHEAD_BYTES
        Mutex::new(Some(Ok(disk::SpeculativeLookup::Miss))),
        make_ready(1, storage_files::MAX_FILE_BYTES), // past MAX_PAYLOAD_BYTES -> demoted
    ];
    trim_speculative_tail(&mut slots, 8 * 1024 * 1024, 32);
    assert!(matches!(
        slots[0].get_mut().unwrap(),
        Some(Ok(disk::SpeculativeLookup::Ready(_)))
    ));
    assert!(matches!(
        slots[1].get_mut().unwrap(),
        Some(Ok(disk::SpeculativeLookup::Ready(_)))
    ));
    assert!(matches!(
        slots[2].get_mut().unwrap(),
        Some(Ok(disk::SpeculativeLookup::DeferredForOrder {
            total,
            file_count: 16
        })) if *total == 4 * 1024 * 1024
    ));
    assert!(matches!(
        slots[3].get_mut().unwrap(),
        Some(Ok(disk::SpeculativeLookup::Miss))
    ));
    assert!(matches!(
        slots[4].get_mut().unwrap(),
        Some(Ok(disk::SpeculativeLookup::DeferredForOrder {
            total,
            file_count: 1
        })) if *total == storage_files::MAX_FILE_BYTES
    ));

    // File-count overflow also demotes tail Ready entries.
    let mut file_slots = vec![
        make_ready(10, 0), // exceeds remaining 6 -> demoted
        make_ready(6, 0),  // fits remaining 6 (4090 + 6 = 4096)
        make_ready(1, 0),  // exceeds remaining 0 -> demoted
    ];
    trim_speculative_tail(&mut file_slots, 0, READ_AHEAD_FILES - 6);
    assert!(matches!(
        file_slots[0].get_mut().unwrap(),
        Some(Ok(disk::SpeculativeLookup::DeferredForOrder {
            total: 0,
            file_count: 10
        }))
    ));
    assert!(matches!(
        file_slots[1].get_mut().unwrap(),
        Some(Ok(disk::SpeculativeLookup::Ready(_)))
    ));
    assert!(matches!(
        file_slots[2].get_mut().unwrap(),
        Some(Ok(disk::SpeculativeLookup::DeferredForOrder {
            total: 0,
            file_count: 1
        }))
    ));
}
