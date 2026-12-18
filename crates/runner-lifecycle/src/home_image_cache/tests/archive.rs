use std::fs::{self, File, OpenOptions};
use std::io::{Cursor, Seek, SeekFrom, Write};
use std::path::Path;
use std::process::Command;
use std::time::Duration;

use guest_contracts::session_source::SessionSource;
use runner_storage::home_archive::{
    ArchiveEncoding, ExportExclusions, HomeArchiveError, HomeBackupKind, HomeExportRequest,
    HomeImportLimits, HomeImportRequest, HomeOwnerPolicy, export_ext4_home_archive,
    import_home_archive_to_clean_dir,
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

    let cred_path = stage.path().join(".codex/auth.json");
    fs::create_dir_all(cred_path.parent().unwrap()).unwrap();
    fs::write(&cred_path, b"SECRET_CREDENTIAL_MUST_NOT_LEAK").unwrap();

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
            selected_session: Some(SessionSource::ClaudeCode(CLAUDE_ID.to_owned())),
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: None,
            scratch_dir: scratch_dir.clone(),
        },
        &mut archive,
    )
    .unwrap();
    assert_eq!(exported.header.source_run_id, original_run);
    assert_eq!(exported.manifest.sessions.len(), 1);

    let restored = fixture.dir.path().join("restored");
    import_home_archive_to_clean_dir(
        Cursor::new(&archive),
        &restored,
        &HomeImportRequest {
            expected_source_run_id: original_run,
            expected_kind: Some(HomeBackupKind::Full),
            owner_policy: owner(),
            limits: HomeImportLimits::default(),
            scratch_dir,
        },
    )
    .unwrap();
    assert_eq!(
        fs::read(restored.join("workspace/note.txt")).unwrap(),
        b"point-in-time-payload"
    );
    assert!(!restored.join(".codex/auth.json").exists());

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
async fn cache_export_import_round_trip_and_failed_import_leaves_no_partial_home() {
    let source_fixture = Fixture::new().await;
    let dest_fixture = Fixture::new().await;
    let reuse = "thread-transfer";
    let source_run = promote_real_ext4(&source_fixture, reuse, b"transferred-home-bytes").await;

    let staging_dir = source_fixture.dir.path().join("snap");
    let scratch_dir = source_fixture.dir.path().join("scratch");
    fs::create_dir_all(&staging_dir).unwrap();
    fs::create_dir_all(&scratch_dir).unwrap();

    // Export from source cache.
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
                backup_kind: HomeBackupKind::Full,
                selected_session: Some(SessionSource::ClaudeCode(CLAUDE_ID.to_owned())),
                owner_policy: owner(),
                encoding: ArchiveEncoding::default(),
                exclusions: ExportExclusions::default(),
                logical_image_size_bytes: None,
                scratch_dir: scratch_dir.clone(),
            },
            Vec::new(),
        )
        .await
        .unwrap();
    assert_eq!(exported.header.source_run_id, source_run);

    // Import with wrong expected_source_run_id into destination cache -> must fail with zero partial Home.
    let err = dest_fixture
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
            },
            Cursor::new(archive_bytes.clone()),
            HomeImportRequest {
                expected_source_run_id: RunId::new_v4(),
                expected_kind: Some(HomeBackupKind::Full),
                owner_policy: owner(),
                limits: HomeImportLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
        )
        .await
        .unwrap_err();
    assert!(matches!(
        err,
        HomeSnapshotError::Archive(HomeArchiveError::SourceRunMismatch { .. })
    ));

    // Destination cache must not create an entry directory or expose any partial Home after failed import.
    let dest_key = dest_fixture
        .cache
        .scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let dest_entry_dir = dest_fixture
        .cache
        .entry_paths(&dest_key)
        .entry_dir()
        .to_path_buf();
    assert!(
        !dest_entry_dir.exists(),
        "failed import must not create cache entry dir {}",
        dest_entry_dir.display()
    );
    let miss_lease = dest_fixture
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
    assert_eq!(miss_lease.result(), HomeCacheCheckoutResult::Miss);
    drop(miss_lease);

    // Import with matching expected_source_run_id -> succeeds and becomes reusable via prepare().
    let (header, manifest) = dest_fixture
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
            },
            Cursor::new(archive_bytes.clone()),
            HomeImportRequest {
                expected_source_run_id: source_run,
                expected_kind: Some(HomeBackupKind::Full),
                owner_policy: owner(),
                limits: HomeImportLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
        )
        .await
        .unwrap();
    assert_eq!(header.source_run_id, source_run);
    assert_eq!(manifest.sessions.len(), 1);

    // Re-importing the exact same committed generation is idempotent.
    let (reimported_header, _) = dest_fixture
        .cache
        .import_home_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
            },
            Cursor::new(archive_bytes.clone()),
            HomeImportRequest {
                expected_source_run_id: source_run,
                expected_kind: Some(HomeBackupKind::Full),
                owner_policy: owner(),
                limits: HomeImportLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
        )
        .await
        .unwrap();
    assert_eq!(reimported_header.source_run_id, source_run);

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
                selected_session: Some(SessionSource::ClaudeCode(CLAUDE_ID.to_owned())),
                owner_policy: owner(),
                encoding: ArchiveEncoding::default(),
                exclusions: ExportExclusions::default(),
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
            },
            Cursor::new(older_archive),
            HomeImportRequest {
                expected_source_run_id: older_run,
                expected_kind: Some(HomeBackupKind::Full),
                owner_policy: owner(),
                limits: HomeImportLimits::default(),
                scratch_dir: scratch_dir.clone(),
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
    // and still points to the newer `source_run` generation.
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
