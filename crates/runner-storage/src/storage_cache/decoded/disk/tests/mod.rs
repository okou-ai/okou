use super::*;

mod bounded;
mod packed;

fn files() -> Vec<StorageFile> {
    vec![StorageFile {
        path: "nested/file".into(),
        mode: 0o751,
        mtime: 1234,
        content: b"hello".to_vec(),
    }]
}

#[test]
fn rejection_classification_requires_current_locked_source_and_valid_record() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let cancel = CancellationToken::new();
    let source = home.storage_cache_dir("name", "v1");
    fs::create_dir_all(&source).unwrap();
    fs::write(source.join("archive.tar.gz"), b"source").unwrap();
    publish(&home, "name", "v1", 6, None, &cancel).unwrap();
    assert!(!rejected_archive(&home, "name", "v1", &cancel).unwrap());
    let lock_path = home.storage_lock("name", "v1");
    let source_lock = lock::try_acquire_or_busy_blocking(&lock_path).unwrap();
    assert!(matches!(source_lock, TryLock::Acquired(_)));
    assert!(!rejected_archive(&home, "name", "v1", &cancel).unwrap());
    drop(source_lock);
    assert!(rejected_archive(&home, "name", "v1", &cancel).unwrap());

    let (record, record_lock) = persisted_paths(&home, "name", "v1", true);
    let writer = lock::try_acquire_or_busy_blocking(&record_lock).unwrap();
    assert!(!rejected_archive(&home, "name", "v1", &cancel).unwrap());
    drop(writer);
    fs::remove_file(&record_lock).unwrap();
    assert!(rejected_archive(&home, "name", "v1", &cancel).unwrap());
    assert!(record_lock.exists());
    fs::write(record.join("index.json"), b"{}").unwrap();
    assert!(rejected_archive(&home, "name", "v1", &cancel).is_err());
    fs::remove_dir_all(&record).unwrap();
    assert!(!rejected_archive(&home, "name", "v1", &cancel).unwrap());
    publish(&home, "name", "v1", 6, None, &cancel).unwrap();
    assert!(rejected_archive(&home, "name", "v1", &cancel).unwrap());
    fs::remove_file(source.join("archive.tar.gz")).unwrap();
    assert!(!rejected_archive(&home, "name", "v1", &cancel).unwrap());
}

#[test]
fn rejection_classification_never_accepts_invalid_or_linked_archive_sources() {
    #[derive(Debug)]
    enum Source {
        Empty,
        Oversized,
        Symlink,
        Hardlink,
        Directory,
    }
    for case in [
        Source::Empty,
        Source::Oversized,
        Source::Symlink,
        Source::Hardlink,
        Source::Directory,
    ] {
        let root = tempfile::tempdir().unwrap();
        let home = HomePaths::with_root(root.path().to_owned());
        let cancel = CancellationToken::new();
        let directory = home.storage_cache_dir("name", "v1");
        fs::create_dir_all(&directory).unwrap();
        let path = directory.join("archive.tar.gz");
        let outside = root.path().join("outside");
        fs::write(&outside, b"contents").unwrap();
        match case {
            Source::Empty => fs::write(&path, []).unwrap(),
            Source::Oversized => File::create(&path)
                .unwrap()
                .set_len(crate::storage_cache::CACHE_MAX_SIZE + 1)
                .unwrap(),
            Source::Symlink => std::os::unix::fs::symlink(&outside, &path).unwrap(),
            Source::Hardlink => fs::hard_link(&outside, &path).unwrap(),
            Source::Directory => fs::create_dir(&path).unwrap(),
        }
        drop(lock::try_acquire_or_busy_blocking(&home.storage_lock("name", "v1")).unwrap());
        publish(&home, "name", "v1", 8, None, &cancel).unwrap();
        assert!(
            !matches!(rejected_archive(&home, "name", "v1", &cancel), Ok(true)),
            "{case:?}"
        );
        assert_eq!(fs::read(outside).unwrap(), b"contents");
    }
}

// Model the persisted format and external GC/writer lock without using the
// decoded reader's key helpers, so changing both reader and writer cannot
// silently move existing entries into a different namespace.
fn persisted_paths(
    home: &HomePaths,
    name: &str,
    version: &str,
    rejected: bool,
) -> (PathBuf, PathBuf) {
    let name_hash = hex::encode(Sha256::digest(name.as_bytes()));
    let version_hash = hex::encode(Sha256::digest(version.as_bytes()));
    let name_hash = &name_hash[..16];
    let prefix = if rejected {
        "decoded-rejected-p3-"
    } else {
        "decoded-v3-"
    };
    let key = format!("{prefix}{}", &version_hash[..16]);
    (
        home.storages_dir().join(name_hash).join(&key),
        home.locks_dir()
            .join(format!("storage-{name_hash}-{key}.lock")),
    )
}

#[test]
fn persisted_entries_keep_their_identity_and_external_writer_lock() {
    use std::os::unix::ffi::OsStringExt;

    for (name, version) in [
        (String::new(), String::new()),
        ("../nested/name".into(), "../nested/version".into()),
        ("存储/文件".into(), "版本/一".into()),
        ("n".repeat(4096), "v".repeat(4096)),
    ] {
        for rejected in [false, true] {
            let root = tempfile::tempdir().unwrap();
            let home = HomePaths::with_root(
                root.path()
                    .join(std::ffi::OsString::from_vec(b"cache-\xff".to_vec())),
            );
            let (entry, lock_path) = persisted_paths(&home, &name, &version, rejected);
            fs::create_dir_all(&entry).unwrap();
            if !rejected {
                fs::write(entry.join("data.bin"), b"hello").unwrap();
            }
            let metadata = (!rejected).then(|| {
                serde_json::json!([{
                    "path": "nested/file", "mode": 0o751, "mtime": 1234,
                    "size": 5, "sha256": hex::encode(Sha256::digest(b"hello"))
                }])
            });
            fs::write(
                entry.join("index.json"),
                serde_json::to_vec(&serde_json::json!({
                    "name": name, "version": version,
                    "compressed_bytes": 100, "files": metadata
                }))
                .unwrap(),
            )
            .unwrap();
            File::open(&entry)
                .unwrap()
                .set_modified(std::time::UNIX_EPOCH)
                .unwrap();
            let modified = || fs::metadata(&entry).unwrap().modified().unwrap();
            let stale_mtime = modified();
            let writer = lock::try_acquire_or_busy_blocking(&lock_path).unwrap();
            assert!(matches!(writer, TryLock::Acquired(_)));
            let cancel = CancellationToken::new();
            if rejected {
                assert!(!is_rejected(&home, &name, &version, &cancel).unwrap());
            } else {
                assert!(read(&home, &name, &version, &cancel).unwrap().is_none());
            }
            assert_eq!(modified(), stale_mtime);
            drop(writer);
            if rejected {
                assert!(is_rejected(&home, &name, &version, &cancel).unwrap());
                assert!(read(&home, &name, &version, &cancel).unwrap().is_none());
            } else {
                assert_eq!(
                    read(&home, &name, &version, &cancel).unwrap().unwrap(),
                    files()
                );
            }
            assert!(modified() > stale_mtime);
        }
    }
}

#[test]
fn a_missing_entry_can_be_published_under_its_existing_writer_lock() {
    for rejected in [false, true] {
        let root = tempfile::tempdir().unwrap();
        let home = HomePaths::with_root(root.path().to_owned());
        let name = "nested/存储";
        let version = "version/一";
        let kind = if rejected {
            EntryKind::Rejection
        } else {
            EntryKind::Positive
        };
        let (entry, lock_path) = entry_paths(&home, name, version, kind);
        let cancel = CancellationToken::new();
        assert!(read(&home, name, version, &cancel).unwrap().is_none());
        assert!(!is_rejected(&home, name, version, &cancel).unwrap());
        assert!(!home.storages_dir().exists());
        assert!(!home.locks_dir().exists());
        let payload = files();
        let files = (!rejected).then_some(payload.as_slice());
        let writer = lock::try_acquire_or_busy_blocking(&lock_path).unwrap();
        assert!(matches!(writer, TryLock::Acquired(_)));
        publish(&home, name, version, 100, files, &cancel).unwrap();
        assert!(!entry.exists());
        drop(writer);
        publish(&home, name, version, 100, files, &cancel).unwrap();
        assert!(entry.join("index.json").is_file());
        if rejected {
            assert!(is_rejected(&home, name, version, &cancel).unwrap());
        } else {
            assert_eq!(
                read(&home, name, version, &cancel).unwrap().unwrap(),
                payload
            );
        }
    }
}

fn setup() -> (tempfile::TempDir, HomePaths, PathBuf, PathBuf) {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    publish(
        &home,
        "name",
        "v1",
        100,
        Some(&files()),
        &CancellationToken::new(),
    )
    .unwrap();
    let (entry, lock) = paths(&home, "name", "v1");
    (root, home, entry, lock)
}

fn seed_retirement_archive(home: &HomePaths) -> PathBuf {
    let dir = home.storage_cache_dir("name", "v1");
    fs::create_dir_all(&dir).unwrap();
    let archive = dir.join("archive.tar.gz");
    fs::write(&archive, b"retained compressed source").unwrap();
    drop(lock::open_lock_file(&home.storage_lock("name", "v1")).unwrap());
    archive
}

#[test]
fn retirement_removes_only_redundant_archive_and_preserves_replacement() {
    for extra_file in [false, true] {
        let (_root, home, _, _) = setup();
        let archive = seed_retirement_archive(&home);
        let source_lock = home.storage_lock("name", "v1");
        let extra = archive.with_file_name("unrelated");
        if extra_file {
            fs::write(&extra, b"keep").unwrap();
        }
        assert!(retire_archive(&home, "name", "v1", &CancellationToken::new()).unwrap());
        assert!(!archive.exists());
        assert_eq!(archive.parent().unwrap().exists(), extra_file);
        assert_eq!(
            source_lock.exists(),
            extra_file,
            "source lock should be removed only when the archive directory is fully removed"
        );
        if extra_file {
            assert_eq!(fs::read(extra).unwrap(), b"keep");
        }
        assert_eq!(
            read(&home, "name", "v1", &CancellationToken::new())
                .unwrap()
                .unwrap(),
            files()
        );
        assert!(!retire_archive(&home, "name", "v1", &CancellationToken::new()).unwrap());
    }
}

#[test]
fn retirement_recreates_an_orphaned_source_lock_only_for_observed_data() {
    let (_root, home, _, _) = setup();
    let archive = seed_retirement_archive(&home);
    let source_lock = home.storage_lock("name", "v1");
    fs::remove_file(&source_lock).unwrap();
    assert!(retire_archive(&home, "name", "v1", &CancellationToken::new()).unwrap());
    assert!(!archive.exists());
    assert!(
        !source_lock.exists(),
        "successful archive retirement must remove the recreated source lock"
    );
    assert!(!retire_archive(&home, "name", "v1", &CancellationToken::new()).unwrap());
    assert!(!source_lock.exists());
}

#[test]
fn retirement_requires_available_source_and_replacement_locks() {
    for locked in ["source-reader", "source-writer", "replacement-writer"] {
        let (_root, home, _, replacement_lock) = setup();
        let archive = seed_retirement_archive(&home);
        let lock_path = if locked == "replacement-writer" {
            replacement_lock
        } else {
            home.storage_lock("name", "v1")
        };
        let held = if locked == "source-reader" {
            lock::try_acquire_existing_shared_or_missing_blocking(&lock_path).unwrap()
        } else {
            lock::try_acquire_existing_or_missing_blocking(&lock_path).unwrap()
        };
        assert!(matches!(&held, ExistingTryLock::Acquired(_)));
        assert!(
            !retire_archive(&home, "name", "v1", &CancellationToken::new()).unwrap(),
            "{locked}"
        );
        assert!(archive.is_file());
        drop(held);
        assert!(retire_archive(&home, "name", "v1", &CancellationToken::new()).unwrap());
    }
}

#[test]
fn retirement_preserves_archive_without_complete_valid_replacement() {
    for mutation in [
        "missing",
        "missing-lock",
        "corrupt-content",
        "corrupt-index",
        "wrong-identity",
        "wrong-kind",
        "cancelled",
    ] {
        let (root, home, entry, replacement_lock) = setup();
        let archive = seed_retirement_archive(&home);
        let cancel = CancellationToken::new();
        match mutation {
            "missing" => fs::rename(&entry, root.path().join("evicted")).unwrap(),
            "missing-lock" => fs::remove_file(replacement_lock).unwrap(),
            "corrupt-content" => fs::write(entry.join("data.bin"), b"world").unwrap(),
            "corrupt-index" => fs::write(entry.join("index.json"), b"{").unwrap(),
            "wrong-identity" | "wrong-kind" => {
                let path = entry.join("index.json");
                let mut index: Index = serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();
                if mutation == "wrong-kind" {
                    index.files = None;
                } else {
                    index.version = "other".into();
                }
                fs::write(path, serde_json::to_vec(&index).unwrap()).unwrap();
            }
            "cancelled" => cancel.cancel(),
            _ => panic!("unexpected replacement mutation: {mutation}"),
        }
        let result = retire_archive(&home, "name", "v1", &cancel);
        if mutation.starts_with("missing") {
            assert!(!result.unwrap());
        } else if mutation == "wrong-kind" {
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::InvalidData);
        } else {
            assert!(result.is_err(), "{mutation}");
        }
        assert_eq!(fs::read(archive).unwrap(), b"retained compressed source");
    }
}

#[test]
fn retirement_refuses_archive_links_and_symlinked_parents() {
    for mutation in ["symlink", "hardlink", "directory", "parent"] {
        let (root, home, _, _) = setup();
        let archive = seed_retirement_archive(&home);
        let outside = root.path().join("outside");
        if mutation == "parent" {
            fs::rename(archive.parent().unwrap(), &outside).unwrap();
            std::os::unix::fs::symlink(&outside, archive.parent().unwrap()).unwrap();
        } else {
            fs::rename(&archive, &outside).unwrap();
            match mutation {
                "symlink" => std::os::unix::fs::symlink(&outside, &archive).unwrap(),
                "hardlink" => fs::hard_link(&outside, &archive).unwrap(),
                "directory" => fs::create_dir(&archive).unwrap(),
                _ => panic!("unexpected archive mutation: {mutation}"),
            }
        }
        assert!(
            retire_archive(&home, "name", "v1", &CancellationToken::new()).is_err(),
            "{mutation}"
        );
        assert_eq!(
            fs::read(if mutation == "parent" {
                outside.join("archive.tar.gz")
            } else {
                outside
            })
            .unwrap(),
            b"retained compressed source"
        );
        assert!(fs::symlink_metadata(archive).is_ok());
    }
}

#[test]
fn real_files_survive_new_home_owner_without_an_archive() {
    let (root, _, entry, _) = setup();
    assert_eq!(fs::read(entry.join("data.bin")).unwrap(), b"hello");
    assert!(!entry.join("archive.tar.gz").exists());
    let home = HomePaths::with_root(root.path().to_owned());
    assert_eq!(
        read(&home, "name", "v1", &CancellationToken::new())
            .unwrap()
            .unwrap(),
        files()
    );
}

#[test]
fn admission_rejections_have_no_foreground_entry_and_are_validated_only_for_fill() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    publish(&home, "name", "v1", 100, None, &CancellationToken::new()).unwrap();
    assert!(!paths(&home, "name", "v1").0.exists());
    assert!(is_rejected(&home, "name", "v1", &CancellationToken::new()).unwrap());
    let (rejected, _) = entry_paths(&home, "name", "v1", EntryKind::Rejection);
    fs::write(rejected.join("index.json"), b"{").unwrap();
    // Ordinary Guest delivery does not depend on unrelated admission metadata.
    assert!(
        read(&home, "name", "v1", &CancellationToken::new())
            .unwrap()
            .is_none()
    );
    assert!(is_rejected(&home, "name", "v1", &CancellationToken::new()).is_err());
}

#[test]
fn entry_kind_cannot_be_swapped_between_positive_and_rejected_keys() {
    let (_root, home, positive, _) = setup();
    let (rejected, _) = entry_paths(&home, "name", "v1", EntryKind::Rejection);
    fs::rename(&positive, &rejected).unwrap();
    assert_eq!(
        is_rejected(&home, "name", "v1", &CancellationToken::new())
            .unwrap_err()
            .kind(),
        io::ErrorKind::InvalidData
    );
    publish(&home, "other", "v1", 100, None, &CancellationToken::new()).unwrap();
    let (positive, _) = paths(&home, "other", "v1");
    let (rejected, _) = entry_paths(&home, "other", "v1", EntryKind::Rejection);
    fs::rename(rejected, positive).unwrap();
    let cancel = CancellationToken::new();
    assert_eq!(
        read(&home, "other", "v1", &cancel).unwrap_err().kind(),
        io::ErrorKind::InvalidData
    );
    // Invalid kind metadata remains an error even when no bodies could fit.
    assert_eq!(
        BatchReader::new(&home, &cancel)
            .read("other", "v1", 0, 0)
            .unwrap_err()
            .kind(),
        io::ErrorKind::InvalidData
    );
}

#[test]
fn orphaned_lock_collection_does_not_make_persistent_files_unreachable() {
    let (_root, home, _, lock_path) = setup();
    let cancel = CancellationToken::new();
    let mut reader = BatchReader::new(&home, &cancel);
    assert!(
        reader
            .read(
                "name",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES
            )
            .unwrap()
            .is_some()
    );

    fs::remove_file(&lock_path).unwrap();
    assert_eq!(
        reader
            .read(
                "name",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES
            )
            .unwrap()
            .unwrap()
            .files,
        files()
    );
    assert!(lock_path.is_file());
    let (missing, missing_lock) = paths(&home, "missing", "v1");
    assert!(
        read(&home, "missing", "v1", &CancellationToken::new())
            .unwrap()
            .is_none()
    );
    assert!(!missing.exists());
    assert!(!missing_lock.exists());
}

#[test]
fn rejects_corrupt_content_and_index_without_returning_partial_files() {
    for target in [
        "content",
        "uppercase-digest",
        "size",
        "identity",
        "truncated-index",
        "path",
        "mode",
        "mtime",
        "count",
        "expansion",
    ] {
        let (_root, home, entry, _) = setup();
        let index_path = entry.join("index.json");
        let mut index: serde_json::Value =
            serde_json::from_slice(&fs::read(&index_path).unwrap()).unwrap();
        match target {
            "content" => fs::write(entry.join("data.bin"), b"world").unwrap(),
            "truncated-index" => fs::write(&index_path, b"{").unwrap(),
            mutation => {
                match mutation {
                    "size" => index["files"][0]["size"] = 4.into(),
                    "uppercase-digest" => {
                        let digest = &mut index["files"][0]["sha256"];
                        *digest = digest.as_str().unwrap().to_ascii_uppercase().into();
                    }
                    "identity" => index["version"] = "v2".into(),
                    "path" => index["files"][0]["path"] = "../outside".into(),
                    "mode" => index["files"][0]["mode"] = 0o4755.into(),
                    "mtime" => index["files"][0]["mtime"] = u64::MAX.into(),
                    "count" => index["files"] = serde_json::json!([]),
                    "expansion" => index["compressed_bytes"] = 1.into(),
                    _ => panic!("unexpected cache mutation fixture: {mutation}"),
                }
                fs::write(&index_path, serde_json::to_vec(&index).unwrap()).unwrap();
            }
        }
        assert!(
            read(&home, "name", "v1", &CancellationToken::new()).is_err(),
            "accepted {target}"
        );
    }
}

#[test]
fn positive_entry_cannot_claim_an_empty_compressed_source() {
    let (_root, home, entry, _) = setup();
    let index_path = entry.join("index.json");
    let mut index: serde_json::Value =
        serde_json::from_slice(&fs::read(&index_path).unwrap()).unwrap();
    index["compressed_bytes"] = 0.into();
    index["files"][0]["size"] = 0.into();
    index["files"][0]["sha256"] = hex::encode(Sha256::digest([])).into();
    fs::write(entry.join("data.bin"), []).unwrap();
    fs::write(&index_path, serde_json::to_vec(&index).unwrap()).unwrap();
    assert!(read(&home, "name", "v1", &CancellationToken::new()).is_err());
}

#[test]
fn refuses_payload_and_index_symlinks_and_hardlinks() {
    for target in ["data.bin", "index.json"] {
        let (root, home, entry, _) = setup();
        let path = entry.join(target);
        let outside = root.path().join("outside");
        fs::rename(&path, &outside).unwrap();
        std::os::unix::fs::symlink(&outside, &path).unwrap();
        assert!(
            read(&home, "name", "v1", &CancellationToken::new()).is_err(),
            "followed {target}"
        );
    }
    let (root, home, entry, _) = setup();
    fs::hard_link(entry.join("data.bin"), root.path().join("link")).unwrap();
    assert!(read(&home, "name", "v1", &CancellationToken::new()).is_err());
}

#[test]
fn rejects_symlinks_in_the_storage_cache_namespace() {
    for component in ["storages", "name", "version"] {
        let (root, home, entry, _) = setup();
        let target = match component {
            "storages" => home.storages_dir(),
            "name" => entry.parent().unwrap().to_path_buf(),
            "version" => entry,
            _ => panic!("unexpected namespace fixture: {component}"),
        };
        let moved = root.path().join("moved-cache");
        fs::rename(&target, &moved).unwrap();
        std::os::unix::fs::symlink(&moved, &target).unwrap();
        assert!(
            read(&home, "name", "v1", &CancellationToken::new()).is_err(),
            "followed {component}"
        );
    }
}

#[test]
fn oversized_index_and_missing_file_are_errors_not_cache_misses() {
    let (_root, home, entry, _) = setup();
    let file = OpenOptions::new()
        .write(true)
        .open(entry.join("index.json"))
        .unwrap();
    file.set_len(INDEX_LIMIT as u64 + 1).unwrap();
    assert!(read(&home, "name", "v1", &CancellationToken::new()).is_err());
    let (_root, home, entry, _) = setup();
    fs::remove_file(entry.join("data.bin")).unwrap();
    assert!(read(&home, "name", "v1", &CancellationToken::new()).is_err());
}

#[test]
fn writer_lock_prevents_reads_and_publication_and_readers_can_share() {
    let (_root, home, entry, lock_path) = setup();
    let writer = lock::try_acquire_or_busy_blocking(&lock_path).unwrap();
    assert!(matches!(writer, TryLock::Acquired(_)));
    assert!(
        read(&home, "name", "v1", &CancellationToken::new())
            .unwrap()
            .is_none()
    );
    // A busy cache writer is optional, with no staging side effects.
    publish(
        &home,
        "name",
        "v1",
        100,
        Some(&files()),
        &CancellationToken::new(),
    )
    .unwrap();
    assert!(!entry.with_extension("tmp").exists());
    drop(writer);
    let reader = lock::try_acquire_existing_shared_or_missing_blocking(&lock_path).unwrap();
    assert!(matches!(reader, ExistingTryLock::Acquired(_)));
    assert!(
        read(&home, "name", "v1", &CancellationToken::new())
            .unwrap()
            .is_some()
    );
    assert!(matches!(
        lock::try_acquire_or_busy_blocking(&lock_path).unwrap(),
        TryLock::Busy
    ));
}

#[test]
fn cancelled_and_failed_publications_leave_no_ready_entry() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let (entry, _) = paths(&home, "name", "v1");
    let cancel = CancellationToken::new();
    cancel.cancel();
    assert_eq!(
        publish(&home, "name", "v1", 100, Some(&files()), &cancel)
            .unwrap_err()
            .kind(),
        io::ErrorKind::Interrupted
    );
    assert!(!entry.exists());
    let mut invalid = files();
    invalid[0].path = "../escape".into();
    assert!(
        publish(
            &home,
            "name",
            "v1",
            100,
            Some(&invalid),
            &CancellationToken::new()
        )
        .is_err()
    );
    assert!(!entry.exists());
    assert!(!entry.with_extension("tmp").exists());
    publish(
        &home,
        "name",
        "v1",
        100,
        Some(&files()),
        &CancellationToken::new(),
    )
    .unwrap();
    assert!(
        read(&home, "name", "v1", &CancellationToken::new())
            .unwrap()
            .is_some()
    );
}

#[test]
fn incomplete_staging_is_not_readable_and_next_fill_replaces_it() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let (entry, lock_path) = paths(&home, "name", "v1");
    drop(lock::try_acquire_or_busy_blocking(&lock_path).unwrap());
    let staging = entry.with_extension("tmp");
    fs::create_dir_all(&staging).unwrap();
    fs::write(staging.join("partial"), b"unfinished").unwrap();
    assert!(
        read(&home, "name", "v1", &CancellationToken::new())
            .unwrap()
            .is_none()
    );
    publish(
        &home,
        "name",
        "v1",
        100,
        Some(&files()),
        &CancellationToken::new(),
    )
    .unwrap();
    assert!(!staging.exists());
    assert!(!entry.join("partial").exists());
    assert_eq!(
        read(&home, "name", "v1", &CancellationToken::new())
            .unwrap()
            .unwrap(),
        files()
    );
}

#[test]
fn directory_and_component_limits_bound_real_disk_inodes() {
    let mut files = files();
    files[0].path = format!("{}file", "d/".repeat(64));
    assert!(admitted_paths(&files));
    files[0].path = format!("{}file", "d/".repeat(65));
    assert!(!admitted_paths(&files));
    files[0].path = "a".repeat(256);
    assert!(!admitted_paths(&files));
}

#[test]
fn batch_reader_skips_content_sha256_while_read_and_retire_archive_enforce_it() {
    let (_root, home, entry, _) = setup();
    let archive = seed_retirement_archive(&home);
    // Same-length byte mutation in data.bin: foreground BatchReader trusts
    // atomic publication and size/metadata bounds, while full read and
    // destructive archive retirement still verify per-file SHA-256.
    fs::write(entry.join("data.bin"), b"world").unwrap();
    let cancel = CancellationToken::new();
    let mut reader = BatchReader::new(&home, &cancel);
    let ready = reader
        .read(
            "name",
            "v1",
            storage_files::MAX_STORAGE_BYTES,
            storage_files::MAX_FILES,
        )
        .unwrap()
        .unwrap();
    assert_eq!(ready.files[0].content, b"world");
    assert!(ready.archive_retirement_candidate);

    assert_eq!(
        read(&home, "name", "v1", &cancel).unwrap_err().kind(),
        io::ErrorKind::InvalidData
    );
    assert_eq!(
        retire_archive(&home, "name", "v1", &cancel)
            .unwrap_err()
            .kind(),
        io::ErrorKind::InvalidData
    );
    assert_eq!(fs::read(archive).unwrap(), b"retained compressed source");
}

#[test]
fn batch_reader_still_rejects_uppercase_digest_missing_truncated_extended_and_links() {
    let cancel = CancellationToken::new();
    for mutation in [
        "uppercase-digest",
        "missing-data",
        "truncated-data",
        "extended-data",
        "symlink-data",
        "hardlink-data",
        "symlink-index",
        "symlink-version",
    ] {
        let (root, home, entry, _) = setup();
        match mutation {
            "uppercase-digest" => {
                let index_path = entry.join("index.json");
                let mut index: serde_json::Value =
                    serde_json::from_slice(&fs::read(&index_path).unwrap()).unwrap();
                let digest = &mut index["files"][0]["sha256"];
                *digest = digest.as_str().unwrap().to_ascii_uppercase().into();
                fs::write(&index_path, serde_json::to_vec(&index).unwrap()).unwrap();
            }
            "missing-data" => fs::remove_file(entry.join("data.bin")).unwrap(),
            "truncated-data" => fs::write(entry.join("data.bin"), b"hell").unwrap(),
            "extended-data" => fs::write(entry.join("data.bin"), b"hello!").unwrap(),
            "symlink-data" | "symlink-index" | "symlink-version" => {
                let target = match mutation {
                    "symlink-data" => entry.join("data.bin"),
                    "symlink-index" => entry.join("index.json"),
                    _ => entry.clone(),
                };
                let outside = root.path().join("outside");
                fs::rename(&target, &outside).unwrap();
                std::os::unix::fs::symlink(&outside, &target).unwrap();
            }
            "hardlink-data" => {
                fs::hard_link(entry.join("data.bin"), root.path().join("link")).unwrap();
            }
            _ => panic!("unexpected mutation: {mutation}"),
        }
        let mut reader = BatchReader::new(&home, &cancel);
        assert!(
            reader
                .read(
                    "name",
                    "v1",
                    storage_files::MAX_STORAGE_BYTES,
                    storage_files::MAX_FILES,
                )
                .is_err(),
            "BatchReader accepted {mutation}"
        );
    }
}

#[test]
fn batch_reader_reuses_storages_dir_rejects_mid_batch_symlink_and_handles_missing_root() {
    let cancel = CancellationToken::new();
    let empty_root = tempfile::tempdir().unwrap();
    let empty_home = HomePaths::with_root(empty_root.path().to_owned());
    let cancelled = CancellationToken::new();
    cancelled.cancel();
    assert_eq!(
        read(&empty_home, "missing", "v1", &cancelled)
            .unwrap_err()
            .kind(),
        io::ErrorKind::Interrupted
    );
    assert_eq!(
        is_rejected(&empty_home, "missing", "v1", &cancelled)
            .unwrap_err()
            .kind(),
        io::ErrorKind::Interrupted
    );
    assert_eq!(
        BatchReader::new(&empty_home, &cancelled)
            .read(
                "missing",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES,
            )
            .unwrap_err()
            .kind(),
        io::ErrorKind::Interrupted
    );
    let mut empty_reader = BatchReader::new(&empty_home, &cancel);
    assert!(
        empty_reader
            .read(
                "missing",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES,
            )
            .unwrap()
            .is_none()
    );
    assert!(!empty_home.storages_dir().exists());
    assert!(!empty_home.locks_dir().exists());

    let (root, home, _, _) = setup();
    let mut reader = BatchReader::new(&home, &cancel);
    assert_eq!(
        reader
            .read(
                "name",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES,
            )
            .unwrap()
            .unwrap()
            .files,
        files()
    );
    let moved = root.path().join("moved-storages");
    fs::rename(home.storages_dir(), &moved).unwrap();
    std::os::unix::fs::symlink(&moved, home.storages_dir()).unwrap();
    assert!(
        reader
            .read(
                "name",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES,
            )
            .is_err(),
        "BatchReader must detect a mid-batch storages directory symlink replacement"
    );
}

#[test]
fn touch_throttles_fresh_entries_and_refreshes_stale_entries_within_gc_min_age() {
    let (_root, home, entry, _) = setup();
    let key = EntryKey::new("name", "v1", EntryKind::Positive);
    let interval = key.touch_interval();
    assert!(interval >= Duration::from_secs(4 * 60));
    assert!(interval <= Duration::from_secs(8 * 60));
    assert!(interval < Duration::from_secs(10 * 60));

    // Verify deterministic jitter spreads distinct entries across the window.
    let distinct: std::collections::HashSet<Duration> = (0..32)
        .map(|i| EntryKey::new(&format!("skill-{i}"), "v1", EntryKind::Positive).touch_interval())
        .collect();
    assert!(distinct.len() > 8);

    let dir = open_directory(&entry).unwrap();
    let base = std::time::UNIX_EPOCH + Duration::from_secs(1_700_000_000);
    dir.set_modified(base).unwrap();

    // Fresh entry (age < interval): must not write mtime.
    key.touch_at(&home, &dir, base + interval - Duration::from_secs(1));
    assert_eq!(fs::metadata(&entry).unwrap().modified().unwrap(), base);

    // Future mtime (wall-clock step backward): must not write mtime.
    key.touch_at(&home, &dir, base - Duration::from_secs(30));
    assert_eq!(fs::metadata(&entry).unwrap().modified().unwrap(), base);

    // Stale entry (age >= interval): must refresh mtime.
    let stale_now = base + interval;
    key.touch_at(&home, &dir, stale_now);
    assert_eq!(fs::metadata(&entry).unwrap().modified().unwrap(), stale_now);
}

#[test]
fn batch_reader_reports_archive_retirement_candidate_via_relative_stat() {
    let (_root, home, _, _) = setup();
    let cancel = CancellationToken::new();
    let mut reader = BatchReader::new(&home, &cancel);
    let initial = reader
        .read(
            "name",
            "v1",
            storage_files::MAX_STORAGE_BYTES,
            storage_files::MAX_FILES,
        )
        .unwrap()
        .unwrap();
    assert!(!initial.archive_retirement_candidate);

    seed_retirement_archive(&home);
    let with_archive = reader
        .read(
            "name",
            "v1",
            storage_files::MAX_STORAGE_BYTES,
            storage_files::MAX_FILES,
        )
        .unwrap()
        .unwrap();
    assert!(with_archive.archive_retirement_candidate);

    assert!(retire_archive(&home, "name", "v1", &cancel).unwrap());
    let retired = reader
        .read(
            "name",
            "v1",
            storage_files::MAX_STORAGE_BYTES,
            storage_files::MAX_FILES,
        )
        .unwrap()
        .unwrap();
    assert!(!retired.archive_retirement_candidate);
}

#[test]
fn scratch_reader_handles_empty_small_chunk_boundary_and_large_files() {
    let root = tempfile::tempdir().unwrap();
    let home = HomePaths::with_root(root.path().to_owned());
    let cancel = CancellationToken::new();
    let sizes = [
        0usize,
        1,
        13,
        SCRATCH_RETAIN_LIMIT - 1,
        SCRATCH_RETAIN_LIMIT,
        SCRATCH_RETAIN_LIMIT + 1,
        SCRATCH_RETAIN_LIMIT * 2 + 17,
    ];
    let mixed: Vec<StorageFile> = sizes
        .iter()
        .enumerate()
        .map(|(idx, &size)| StorageFile {
            path: format!("f-{idx:02}.bin"),
            mode: 0o640,
            mtime: 1000 + idx as u64,
            content: (0..size)
                .map(|b| ((idx * 31 + b * 17) & 0xff) as u8)
                .collect(),
        })
        .collect();
    let empty_only = vec![StorageFile {
        path: "empty.txt".into(),
        mode: 0o644,
        mtime: 1,
        content: Vec::new(),
    }];
    let large_index_files: Vec<StorageFile> = (0..500)
        .map(|idx| StorageFile {
            path: format!("dir/{}/{idx:04}.txt", "p".repeat(120)),
            mode: 0o640,
            mtime: 2,
            content: vec![b'z'; 4],
        })
        .collect();
    publish(
        &home,
        "large-index",
        "v1",
        200_000,
        Some(&large_index_files),
        &cancel,
    )
    .unwrap();
    publish(&home, "mixed", "v1", 200_000, Some(&mixed), &cancel).unwrap();
    publish(&home, "empty-only", "v1", 100, Some(&empty_only), &cancel).unwrap();
    assert!(
        fs::metadata(paths(&home, "large-index", "v1").0.join("index.json"))
            .unwrap()
            .len() as usize
            > SCRATCH_RETAIN_LIMIT
    );

    let mut reader = BatchReader::new(&home, &cancel);
    assert_eq!(
        reader
            .read(
                "large-index",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES,
            )
            .unwrap()
            .unwrap()
            .files,
        large_index_files
    );
    assert!(reader.scratch.capacity() <= SCRATCH_RETAIN_LIMIT);
    assert_eq!(
        reader
            .read(
                "mixed",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES,
            )
            .unwrap()
            .unwrap()
            .files,
        mixed
    );
    assert_eq!(
        reader
            .read(
                "empty-only",
                "v1",
                storage_files::MAX_STORAGE_BYTES,
                storage_files::MAX_FILES,
            )
            .unwrap()
            .unwrap()
            .files,
        empty_only
    );
    assert!(reader.scratch.capacity() <= SCRATCH_RETAIN_LIMIT);
}
