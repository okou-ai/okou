use std::fs::{self, File, OpenOptions};
use std::io::{Cursor, Seek, SeekFrom, Write};
use std::path::Path;
use std::process::Command;
use std::time::Duration;

use guest_contracts::session_source::SessionSource;
use runner_storage::home_archive::{
    ArchiveEncoding, HomeArchiveError, HomeBackupKind, HomeExportRequest, HomeImportLimits,
    HomeImportRequest, HomeOwnerPolicy, export_ext4_home_archive,
    import_home_archive_to_ext4_image,
};
use runner_types::ids::RunId;
use serde_json::json;

use super::super::*;
use super::support::{CWD, Fixture, PROFILE, ROOTFS};
use crate::storage_fingerprints::StorageFingerprints;

const EXT4_SIZE: u64 = 16 * 1024 * 1024;
const CLAUDE_ID: &str = "11111111-1111-4111-8111-111111111111";

fn owner() -> HomeOwnerPolicy {
    HomeOwnerPolicy::current_process()
}

fn build_real_home_ext4(img_path: &Path, size_bytes: u64, note_body: &[u8]) {
    let stage = tempfile::tempdir().unwrap();
    let claude_path = stage.path().join(format!(
        ".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"
    ));
    fs::create_dir_all(claude_path.parent().unwrap()).unwrap();
    let line1 = json!({
        "type": "user",
        "sessionId": CLAUDE_ID,
        "cwd": "/home/user/workspace",
        "message": {"role": "user", "content": "hello from cache"}
    });
    let line2 = json!({
        "type": "assistant",
        "sessionId": CLAUDE_ID,
        "message": {"role": "assistant", "content": [{"type": "text", "text": "ok"}]}
    });
    fs::write(&claude_path, format!("{line1}\n{line2}\n")).unwrap();

    let note_path = stage.path().join("workspace/note.txt");
    fs::create_dir_all(note_path.parent().unwrap()).unwrap();
    fs::write(&note_path, note_body).unwrap();

    fs::create_dir_all(img_path.parent().unwrap()).unwrap();
    let f = File::create(img_path).unwrap();
    f.set_len(size_bytes).unwrap();
    drop(f);
    let policy = owner();
    let opts = format!(
        "lazy_journal_init=1,root_owner={}:{},no_copy_xattrs",
        policy.uid, policy.gid
    );
    let out = Command::new("mkfs.ext4")
        .args(["-F", "-q", "-d"])
        .arg(stage.path())
        .args(["-E", &opts])
        .arg(img_path)
        .output()
        .unwrap();
    assert!(
        out.status.success(),
        "mkfs.ext4 failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
}

fn debugfs_cat(img_path: &Path, abs_in_fs: &str) -> Option<Vec<u8>> {
    let tmp = tempfile::tempdir().unwrap();
    let dst = tmp.path().join("out");
    let cmd = format!("dump \"{abs_in_fs}\" \"{}\"", dst.display());
    let output = Command::new("debugfs")
        .args(["-R", &cmd])
        .arg(img_path)
        .output()
        .unwrap();
    assert!(output.status.success());
    dst.is_file().then(|| fs::read(&dst).unwrap())
}

async fn promote_real_ext4(fixture: &Fixture, reuse: &str, note_body: &[u8]) -> RunId {
    let run_id = RunId::new_v4();
    let sandbox_id = sandbox::SandboxId::new_v4();
    let lease = fixture
        .cache
        .lease_active(HomeImageLeaseRequest {
            identity: HomeImageLeaseIdentity {
                run_id,
                sandbox_id,
                profile_name: PROFILE,
                rootfs_hash: ROOTFS,
                reuse_key: Some(reuse),
                working_dir: CWD,
                image_size_bytes: EXT4_SIZE,
            },
            home_drive_available: true,
        })
        .await;
    let active_img = fixture.paths.active_home_image(&sandbox_id);
    build_real_home_ext4(&active_img, EXT4_SIZE, note_body);
    let ctx = lease
        .into_promotion_context(HomeImagePromotionRequest {
            run_id,
            sandbox_id,
            terminal_status: HomeCacheTerminalStatus::Success,
            completed_at: "2026-12-18T00:00:00Z".into(),
            storage_fingerprints: StorageFingerprints::default(),
        })
        .unwrap();
    assert_eq!(
        ctx.promote().await.unwrap(),
        HomeImagePromotionOutcome::Promoted
    );
    run_id
}

fn snapshot_target(
    reuse: &str,
    expected_source_run_id: Option<RunId>,
    staging_dir: &Path,
    policy: HomeSnapshotPolicy,
) -> HomeCacheSnapshotTarget {
    HomeCacheSnapshotTarget {
        profile_name: PROFILE.into(),
        reuse_key: reuse.into(),
        image_size_bytes: EXT4_SIZE,
        expected_source_run_id,
        staging_dir: staging_dir.to_path_buf(),
        policy,
    }
}

#[tokio::test]
async fn isolated_snapshot_survives_concurrent_move_handoff_and_in_place_mutation() {
    let fixture = Fixture::new().await;
    let reuse = "thread-handoff";
    let original_run = promote_real_ext4(&fixture, reuse, b"point-in-time-payload").await;

    let staging_dir = fixture.dir.path().join("snapshots");
    let scratch_dir = fixture.dir.path().join("scratch");
    fs::create_dir_all(&staging_dir).unwrap();
    fs::create_dir_all(&scratch_dir).unwrap();

    // 1. Capture isolated snapshot (entry lock is released on return).
    let snapshot = fixture
        .cache
        .capture_isolated_snapshot(&snapshot_target(
            reuse,
            Some(original_run),
            &staging_dir,
            HomeSnapshotPolicy::default(),
        ))
        .await
        .unwrap();
    let snapshot_path = snapshot.path().to_path_buf();
    assert!(snapshot_path.exists());
    assert_eq!(snapshot.source_run_id(), original_run);
    assert_eq!(snapshot.format_version(), CACHE_FORMAT_VERSION);
    assert_eq!(snapshot.logical_image_size_bytes(), EXT4_SIZE);

    // 2. Immediately perform a concurrent checkout + `Move` handoff on the same cache entry.
    let mut lease = fixture
        .cache
        .prepare_with_policy(
            HomeImagePrepareRequest {
                identity: HomeImageLeaseIdentity {
                    run_id: RunId::new_v4(),
                    sandbox_id: sandbox::SandboxId::new_v4(),
                    profile_name: PROFILE,
                    rootfs_hash: ROOTFS,
                    reuse_key: Some(reuse),
                    working_dir: CWD,
                    image_size_bytes: EXT4_SIZE,
                },
                home_drive_required: true,
            },
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
    let drive_cfg = lease.home_drive_config().await.unwrap().unwrap();
    let moved_path = match drive_cfg.seed_image {
        Some(sandbox::HomeDriveSeedImage::Move(path)) => path,
        other => panic!("expected Move handoff, got {other:?}"),
    };

    // 3. Simulate a Firecracker guest overwriting the moved ext4 image in place.
    {
        let mut f = OpenOptions::new().write(true).open(&moved_path).unwrap();
        f.seek(SeekFrom::Start(0)).unwrap();
        f.write_all(&vec![0xDDu8; 64 * 1024]).unwrap();
        f.sync_all().unwrap();
    }

    // 4. Export offline archive from the isolated snapshot: must still succeed with intact data!
    let mut archive = Vec::new();
    let exported = export_ext4_home_archive(
        snapshot.path(),
        &HomeExportRequest {
            source_run_id: snapshot.source_run_id(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            logical_image_size_bytes: None,
            scratch_dir,
        },
        &mut archive,
    )
    .unwrap();
    assert_eq!(exported.header.source_run_id, original_run);

    let restored = fixture.dir.path().join("restored.ext4");
    import_home_archive_to_ext4_image(
        Cursor::new(&archive),
        &restored,
        &HomeImportRequest {
            expected_source_run_id: original_run,
            expected_image_size_bytes: EXT4_SIZE,
            limits: HomeImportLimits::default(),
        },
    )
    .unwrap();
    assert_eq!(
        debugfs_cat(&restored, "/workspace/note.txt").as_deref(),
        Some(b"point-in-time-payload".as_slice())
    );

    // 5. Dropping snapshot deletes its private staging image.
    drop(snapshot);
    assert!(!snapshot_path.exists());
}

#[tokio::test]
async fn snapshot_enforces_entry_lock_generation_and_format_version() {
    let fixture = Fixture::new().await;
    let reuse = "thread-guard";
    let committed_run = promote_real_ext4(&fixture, reuse, b"guard-test").await;
    let staging_dir = fixture.dir.path().join("snapshots");
    fs::create_dir_all(&staging_dir).unwrap();

    // Active lease holds entry lock -> snapshot must fail fast with EntryBusy.
    let lease = fixture
        .cache
        .prepare_with_policy(
            HomeImagePrepareRequest {
                identity: HomeImageLeaseIdentity {
                    run_id: RunId::new_v4(),
                    sandbox_id: sandbox::SandboxId::new_v4(),
                    profile_name: PROFILE,
                    rootfs_hash: ROOTFS,
                    reuse_key: Some(reuse),
                    working_dir: CWD,
                    image_size_bytes: EXT4_SIZE,
                },
                home_drive_required: true,
            },
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
    let err = fixture
        .cache
        .capture_isolated_snapshot(&snapshot_target(
            reuse,
            Some(committed_run),
            &staging_dir,
            HomeSnapshotPolicy::default(),
        ))
        .await
        .err()
        .expect("busy entry lock must reject snapshot");
    assert!(matches!(err, HomeSnapshotError::EntryBusy));
    drop(lease);

    // Wrong expected generation -> GenerationMismatch.
    let wrong_run = RunId::new_v4();
    let err = fixture
        .cache
        .capture_isolated_snapshot(&snapshot_target(
            reuse,
            Some(wrong_run),
            &staging_dir,
            HomeSnapshotPolicy::default(),
        ))
        .await
        .err()
        .expect("generation mismatch must fail");
    assert!(matches!(err, HomeSnapshotError::GenerationMismatch { .. }));

    // Incompatible formatVersion -> IncompatibleFormat.
    let key = fixture.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let meta_path = fixture.cache.entry_paths(&key).metadata();
    let mut raw: serde_json::Value =
        serde_json::from_slice(&fs::read(&meta_path).unwrap()).unwrap();
    raw["formatVersion"] = json!(3);
    fs::write(&meta_path, serde_json::to_vec(&raw).unwrap()).unwrap();

    let err = fixture
        .cache
        .capture_isolated_snapshot(&snapshot_target(
            reuse,
            None,
            &staging_dir,
            HomeSnapshotPolicy::default(),
        ))
        .await
        .err()
        .expect("incompatible formatVersion must fail");
    assert!(matches!(
        err,
        HomeSnapshotError::IncompatibleFormat {
            expected: 4,
            actual: 3
        }
    ));
}

#[tokio::test]
async fn snapshot_clone_only_and_bounded_copy_fallback_enforce_policy_and_cleanup() {
    let fixture = Fixture::new().await;
    let reuse = "thread-fallback";
    let committed_run = promote_real_ext4(&fixture, reuse, b"fallback-payload").await;
    let staging_dir = fixture.dir.path().join("snapshots");
    fs::create_dir_all(&staging_dir).unwrap();

    // 1. CloneOnly fails closed when FICLONE is unavailable.
    let err = fixture
        .cache
        .capture_isolated_snapshot_forcing_fallback_for_test(&snapshot_target(
            reuse,
            Some(committed_run),
            &staging_dir,
            HomeSnapshotPolicy::CloneOnly,
        ))
        .await
        .err()
        .expect("CloneOnly must fail when FICLONE unavailable");
    assert!(matches!(err, HomeSnapshotError::CloneUnsupported(_)));
    assert_eq!(fs::read_dir(&staging_dir).unwrap().count(), 0);

    // 2. Fallback budget exceeded fails closed and cleans up staging file.
    let err = fixture
        .cache
        .capture_isolated_snapshot_forcing_fallback_for_test(&snapshot_target(
            reuse,
            Some(committed_run),
            &staging_dir,
            HomeSnapshotPolicy::CloneOrBoundedCopy {
                max_allocated_bytes: 1024,
                timeout: Duration::from_secs(10),
            },
        ))
        .await
        .err()
        .expect("tight budget must reject fallback copy");
    assert!(matches!(err, HomeSnapshotError::CopyBudgetExceeded { .. }));
    assert_eq!(fs::read_dir(&staging_dir).unwrap().count(), 0);

    // 3. Fallback timeout fails closed and cleans up staging file.
    let err = fixture
        .cache
        .capture_isolated_snapshot_forcing_fallback_for_test(&snapshot_target(
            reuse,
            Some(committed_run),
            &staging_dir,
            HomeSnapshotPolicy::CloneOrBoundedCopy {
                max_allocated_bytes: EXT4_SIZE,
                timeout: Duration::ZERO,
            },
        ))
        .await
        .err()
        .expect("zero timeout must reject fallback copy");
    assert!(matches!(err, HomeSnapshotError::CopyTimedOut { .. }));
    assert_eq!(fs::read_dir(&staging_dir).unwrap().count(), 0);

    // 4. Bounded sparse copy succeeds and preserves exact logical size and sparse allocation.
    let snap = fixture
        .cache
        .capture_isolated_snapshot_forcing_fallback_for_test(&snapshot_target(
            reuse,
            Some(committed_run),
            &staging_dir,
            HomeSnapshotPolicy::CloneOrBoundedCopy {
                max_allocated_bytes: EXT4_SIZE,
                timeout: Duration::from_secs(30),
            },
        ))
        .await
        .unwrap();
    assert_eq!(
        snap.isolation_mode(),
        SnapshotIsolationMode::BoundedSparseCopy
    );
    assert_eq!(fs::metadata(snap.path()).unwrap().len(), EXT4_SIZE);
    assert!(snap.allocated_bytes() < EXT4_SIZE);
    let path = snap.path().to_path_buf();
    drop(snap);
    assert!(!path.exists());
}

#[tokio::test]
async fn cache_export_import_round_trip_supports_full_and_session_transparently_with_guards() {
    let source_fixture = Fixture::new().await;
    let dest_fixture = Fixture::new().await;
    let reuse = "thread-transfer";
    let source_run = promote_real_ext4(&source_fixture, reuse, b"transferred-home-bytes").await;

    let staging_dir = source_fixture.dir.path().join("snap");
    let scratch_dir = source_fixture.dir.path().join("scratch");
    fs::create_dir_all(&staging_dir).unwrap();
    fs::create_dir_all(&scratch_dir).unwrap();

    // Export a Session-only archive from source cache; destination imports it without knowing its kind.
    let (exported, archive_bytes) = source_fixture
        .cache
        .export_home_archive(
            &snapshot_target(
                reuse,
                Some(source_run),
                &staging_dir,
                HomeSnapshotPolicy::default(),
            ),
            HomeExportRequest {
                source_run_id: RunId::new_v4(), // overridden with snapshot's verified source_run_id
                backup_kind: HomeBackupKind::Session,
                selected_session: Some(SessionSource::ClaudeCode(CLAUDE_ID.to_owned())),
                owner_policy: owner(),
                encoding: ArchiveEncoding::default(),
                logical_image_size_bytes: None,
                scratch_dir: scratch_dir.clone(),
            },
            Vec::new(),
        )
        .await
        .unwrap();
    assert_eq!(exported.header.source_run_id, source_run);
    assert_eq!(exported.header.backup_kind, HomeBackupKind::Session);
    assert!(exported.header.session_proof.is_some());

    // Import with wrong expected_source_run_id -> must fail with zero partial Home or entry dir.
    let err = dest_fixture
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
            HomeImportRequest {
                expected_source_run_id: RunId::new_v4(),
                expected_image_size_bytes: EXT4_SIZE,
                limits: HomeImportLimits::default(),
            },
        )
        .await
        .unwrap_err();
    assert!(matches!(
        err,
        HomeSnapshotError::Archive(HomeArchiveError::SourceRunMismatch { .. })
    ));

    let dest_key = dest_fixture
        .cache
        .scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let dest_entry_dir = dest_fixture
        .cache
        .entry_paths(&dest_key)
        .entry_dir()
        .to_path_buf();
    assert!(!dest_entry_dir.exists());

    // Import with matching expected_source_run_id -> succeeds directly without distinguishing kind.
    let header = dest_fixture
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
            HomeImportRequest {
                expected_source_run_id: source_run,
                expected_image_size_bytes: EXT4_SIZE,
                limits: HomeImportLimits::default(),
            },
        )
        .await
        .unwrap();
    assert_eq!(header.source_run_id, source_run);

    // Re-importing the exact same committed generation is idempotent.
    let reimported = dest_fixture
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes),
            HomeImportRequest {
                expected_source_run_id: source_run,
                expected_image_size_bytes: EXT4_SIZE,
                limits: HomeImportLimits::default(),
            },
        )
        .await
        .unwrap();
    assert_eq!(reimported.source_run_id, source_run);

    // Importing an older different generation must preserve the newer committed local Home.
    let older_source_fixture = Fixture::new().await;
    let older_run = promote_real_ext4(&older_source_fixture, reuse, b"older-home").await;
    let (_, older_archive) = older_source_fixture
        .cache
        .export_home_archive(
            &snapshot_target(
                reuse,
                Some(older_run),
                &staging_dir,
                HomeSnapshotPolicy::default(),
            ),
            HomeExportRequest {
                source_run_id: older_run,
                backup_kind: HomeBackupKind::Full,
                selected_session: None,
                owner_policy: owner(),
                encoding: ArchiveEncoding::default(),
                logical_image_size_bytes: None,
                scratch_dir: scratch_dir.clone(),
            },
            Vec::new(),
        )
        .await
        .unwrap();
    let older_err = dest_fixture
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T00:30:00Z".into(),
                scratch_dir,
            },
            Cursor::new(older_archive),
            HomeImportRequest {
                expected_source_run_id: older_run,
                expected_image_size_bytes: EXT4_SIZE,
                limits: HomeImportLimits::default(),
            },
        )
        .await
        .unwrap_err();
    assert!(matches!(
        older_err,
        HomeSnapshotError::NewerGenerationPresent {
            ref existing_generation,
            ..
        } if existing_generation == &source_run.to_string()
    ));

    // Verify metadata committed with empty storageFingerprints and valid formatVersion 4,
    // and is immediately reusable via prepare().
    let committed = dest_fixture
        .cache
        .read_valid_metadata(
            &dest_fixture.cache.entry_paths(&dest_key).metadata(),
            PROFILE,
            reuse,
            EXT4_SIZE,
        )
        .await
        .unwrap()
        .unwrap();
    assert_eq!(committed.format_version, CACHE_FORMAT_VERSION);
    assert_eq!(committed.image_generation, source_run.to_string());
    assert_eq!(
        committed.storage_fingerprints,
        StorageFingerprints::default()
    );

    let hit_lease = dest_fixture
        .cache
        .prepare_with_policy(
            HomeImagePrepareRequest {
                identity: HomeImageLeaseIdentity {
                    run_id: RunId::new_v4(),
                    sandbox_id: sandbox::SandboxId::new_v4(),
                    profile_name: PROFILE,
                    rootfs_hash: ROOTFS,
                    reuse_key: Some(reuse),
                    working_dir: CWD,
                    image_size_bytes: EXT4_SIZE,
                },
                home_drive_required: true,
            },
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(hit_lease.result(), HomeCacheCheckoutResult::Hit);
    assert_eq!(
        hit_lease.source_identity().unwrap().image_generation,
        source_run.to_string()
    );
}

#[tokio::test]
async fn import_preserves_higher_format_version_and_recovers_from_uncommitted_orphan_image() {
    let source_fixture = Fixture::new().await;
    let reuse = "thread-import-guards";
    let source_run = promote_real_ext4(&source_fixture, reuse, b"import-guard-payload").await;

    let staging_dir = source_fixture.dir.path().join("snap");
    let scratch_dir = source_fixture.dir.path().join("scratch");
    fs::create_dir_all(&staging_dir).unwrap();
    fs::create_dir_all(&scratch_dir).unwrap();

    let (_, archive_bytes) = source_fixture
        .cache
        .export_home_archive(
            &snapshot_target(
                reuse,
                Some(source_run),
                &staging_dir,
                HomeSnapshotPolicy::default(),
            ),
            HomeExportRequest {
                source_run_id: source_run,
                backup_kind: HomeBackupKind::Full,
                selected_session: None,
                owner_policy: owner(),
                encoding: ArchiveEncoding::default(),
                logical_image_size_bytes: None,
                scratch_dir: scratch_dir.clone(),
            },
            Vec::new(),
        )
        .await
        .unwrap();

    // 1. Existing higher formatVersion (v5) local cache entry must fail closed without clobbering.
    let v5_dest = Fixture::new().await;
    let v5_key = v5_dest.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let v5_paths = v5_dest.cache.entry_paths(&v5_key);
    fs::create_dir_all(v5_paths.entry_dir()).unwrap();
    let v5_meta_bytes = serde_json::to_vec(&json!({
        "formatVersion": CACHE_FORMAT_VERSION + 1,
        "cacheScope": "v5-scope",
        "profileName": PROFILE,
        "reuseKey": reuse,
        "imageGeneration": RunId::new_v4().to_string(),
        "lastCompletedAt": "2026-12-18T02:00:00Z",
        "currentImage": { "dev": 1, "ino": 1, "len": EXT4_SIZE, "modifiedSeconds": 1, "modifiedNanoseconds": 0 }
    }))
    .unwrap();
    fs::write(v5_paths.metadata(), &v5_meta_bytes).unwrap();

    let err = v5_dest
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
            HomeImportRequest {
                expected_source_run_id: source_run,
                expected_image_size_bytes: EXT4_SIZE,
                limits: HomeImportLimits::default(),
            },
        )
        .await
        .unwrap_err();
    assert!(matches!(
        err,
        HomeSnapshotError::IncompatibleFormat {
            expected: CACHE_FORMAT_VERSION,
            actual,
        } if actual == CACHE_FORMAT_VERSION + 1
    ));
    assert_eq!(fs::read(v5_paths.metadata()).unwrap(), v5_meta_bytes);

    // 2. Unreadable/non-regular metadata.json (for example directory -> EISDIR) must fail closed.
    let bad_meta_dest = Fixture::new().await;
    let bad_key = bad_meta_dest
        .cache
        .scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let bad_paths = bad_meta_dest.cache.entry_paths(&bad_key);
    fs::create_dir_all(bad_paths.metadata()).unwrap();
    let err = bad_meta_dest
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
            HomeImportRequest {
                expected_source_run_id: source_run,
                expected_image_size_bytes: EXT4_SIZE,
                limits: HomeImportLimits::default(),
            },
        )
        .await
        .unwrap_err();
    assert!(matches!(err, HomeSnapshotError::Lifecycle(_)));
    assert!(bad_paths.metadata().is_dir());

    // 3. Uncommitted orphan image-{source_run}.ext4 (left by an interrupted prior import without
    // metadata.json) must not permanently wedge retries on EEXIST.
    let orphan_dest = Fixture::new().await;
    let orphan_key = orphan_dest
        .cache
        .scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let orphan_paths = orphan_dest.cache.entry_paths(&orphan_key);
    fs::create_dir_all(orphan_paths.entry_dir()).unwrap();
    let orphan_img = orphan_paths.image(&source_run.to_string()).unwrap();
    fs::write(&orphan_img, b"stale-uncommitted-orphan").unwrap();

    let imported = orphan_dest
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                scratch_dir,
            },
            Cursor::new(archive_bytes),
            HomeImportRequest {
                expected_source_run_id: source_run,
                expected_image_size_bytes: EXT4_SIZE,
                limits: HomeImportLimits::default(),
            },
        )
        .await
        .unwrap();
    assert_eq!(imported.source_run_id, source_run);
    assert_eq!(fs::metadata(&orphan_img).unwrap().len(), EXT4_SIZE);
    assert!(
        orphan_dest
            .cache
            .read_valid_metadata(&orphan_paths.metadata(), PROFILE, reuse, EXT4_SIZE)
            .await
            .unwrap()
            .is_some()
    );
}
