use std::fs::{self, File, OpenOptions};
use std::io::{Cursor, Seek, SeekFrom, Write};
use std::path::Path;
use std::process::Command;
use std::time::Duration;

use guest_contracts::home_mount::HOME_DEFAULTS;
use guest_contracts::session_source::SessionSource;
use runner_storage::session_archive::{
    ArchiveEncoding, HomeOwnerPolicy, SessionArchiveError, SessionArchiveLimits,
    SessionExportRequest, SessionImportRequest, export_ext4_session_archive,
    import_session_archive_to_ext4_image,
};
use runner_types::ids::RunId;
use serde_json::json;

use super::super::*;
use super::support::{CWD, Fixture, PROFILE, ROOTFS};
use crate::storage_fingerprints::StorageFingerprints;

const EXT4_SIZE: u64 = 16 * 1024 * 1024;
const LARGER_EXT4_SIZE: u64 = 32 * 1024 * 1024;
const CLAUDE_ID: &str = "11111111-1111-4111-8111-111111111111";

fn owner() -> HomeOwnerPolicy {
    HomeOwnerPolicy::current_process()
}

fn build_real_home_ext4(img_path: &Path, size_bytes: u64, prompt_body: &str) {
    let stage = tempfile::tempdir().unwrap();
    let claude_path = stage.path().join(format!(
        ".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"
    ));
    fs::create_dir_all(claude_path.parent().unwrap()).unwrap();
    let line1 = json!({
        "type": "user",
        "sessionId": CLAUDE_ID,
        "cwd": "/home/user/workspace",
        "message": {"role": "user", "content": prompt_body}
    });
    let line2 = json!({
        "type": "assistant",
        "sessionId": CLAUDE_ID,
        "message": {"role": "assistant", "content": [{"type": "text", "text": "ok"}]}
    });
    fs::write(&claude_path, format!("{line1}\n{line2}\n")).unwrap();

    let note_path = stage.path().join("workspace/note.txt");
    fs::create_dir_all(note_path.parent().unwrap()).unwrap();
    fs::write(&note_path, b"local-workspace-only").unwrap();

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

async fn promote_real_ext4(fixture: &Fixture, reuse: &str, prompt_body: &str) -> RunId {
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
    build_real_home_ext4(&active_img, EXT4_SIZE, prompt_body);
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

fn import_request(scratch_dir: &Path, size_bytes: u64) -> SessionImportRequest {
    SessionImportRequest {
        target_image_size_bytes: size_bytes,
        owner_policy: owner(),
        limits: SessionArchiveLimits::default(),
        scratch_dir: scratch_dir.to_path_buf(),
    }
}

#[tokio::test]
async fn isolated_snapshot_survives_concurrent_move_handoff_and_in_place_mutation() {
    let fixture = Fixture::new().await;
    let reuse = "thread-handoff";
    let original_run = promote_real_ext4(&fixture, reuse, "point-in-time-session-turn").await;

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

    // 4. Export offline Session archive from the isolated snapshot: must still succeed intact!
    let mut archive = Vec::new();
    let exported = export_ext4_session_archive(
        snapshot.path(),
        &SessionExportRequest {
            selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
            encoding: ArchiveEncoding::default(),
            scratch_dir: scratch_dir.clone(),
        },
        &mut archive,
    )
    .unwrap();
    assert_eq!(exported.compressed_bytes, archive.len() as u64);

    let restored = fixture.dir.path().join("restored.ext4");
    let imported = import_session_archive_to_ext4_image(
        Cursor::new(&archive),
        &restored,
        &import_request(&scratch_dir, LARGER_EXT4_SIZE),
    )
    .unwrap();
    assert_eq!(imported.session_sha256, exported.session_sha256);
    assert_eq!(imported.logical_image_size_bytes, LARGER_EXT4_SIZE);
    let restored_session = debugfs_cat(
        &restored,
        &format!("/.claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"),
    )
    .expect("session file must exist in restored ext4");
    assert!(
        String::from_utf8_lossy(&restored_session).contains("point-in-time-session-turn"),
        "restored session must match isolated snapshot"
    );
    assert!(debugfs_cat(&restored, "/workspace/note.txt").is_none());

    // 5. Dropping snapshot deletes its private staging image.
    drop(snapshot);
    assert!(!snapshot_path.exists());
}

#[tokio::test]
async fn snapshot_enforces_entry_lock_generation_and_format_version() {
    let fixture = Fixture::new().await;
    let reuse = "thread-guard";
    let committed_run = promote_real_ext4(&fixture, reuse, "guard-test").await;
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
    let committed_run = promote_real_ext4(&fixture, reuse, "fallback-payload").await;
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
async fn cache_session_archive_round_trip_supports_cross_size_restore_and_guards() {
    let source_fixture = Fixture::new().await;
    let dest_fixture = Fixture::new().await;
    let reuse = "thread-transfer";
    let source_run = promote_real_ext4(&source_fixture, reuse, "transferred-session-turn").await;

    let staging_dir = source_fixture.dir.path().join("snap");
    let scratch_dir = source_fixture.dir.path().join("scratch");
    fs::create_dir_all(&staging_dir).unwrap();
    fs::create_dir_all(&scratch_dir).unwrap();

    // Export a versionless Session archive from a 16 MiB source cache entry.
    let (exported, archive_bytes) = source_fixture
        .cache
        .export_session_archive(
            &snapshot_target(
                reuse,
                Some(source_run),
                &staging_dir,
                HomeSnapshotPolicy::default(),
            ),
            SessionExportRequest {
                selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
                encoding: ArchiveEncoding::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Vec::new(),
        )
        .await
        .unwrap();
    assert_eq!(exported.compressed_bytes, archive_bytes.len() as u64);

    // Corrupt archive must fail with zero partial Home or entry dir created.
    let err = dest_fixture
        .cache
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: LARGER_EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(b"not-a-zstd-archive".to_vec()),
        )
        .await
        .unwrap_err();
    assert!(matches!(
        err,
        HomeSnapshotError::Archive(SessionArchiveError::CorruptArchive(_))
    ));

    let dest_key = dest_fixture
        .cache
        .scoped_cache_key(PROFILE, reuse, LARGER_EXT4_SIZE);
    let dest_entry_dir = dest_fixture
        .cache
        .entry_paths(&dest_key)
        .entry_dir()
        .to_path_buf();
    assert!(!dest_entry_dir.exists());

    // Restore into a DIFFERENT 32 MiB target cache entry (decoupled from 16 MiB source!).
    let imported = dest_fixture
        .cache
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: LARGER_EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
        )
        .await
        .unwrap();
    assert_eq!(imported.session_sha256, exported.session_sha256);
    assert_eq!(imported.logical_image_size_bytes, LARGER_EXT4_SIZE);

    // Verify restored cached ext4 includes cold-Home defaults and the validated Session.
    let committed_img = dest_fixture
        .cache
        .entry_paths(&dest_key)
        .image(&source_run.to_string())
        .unwrap();
    for (name, bytes) in HOME_DEFAULTS {
        assert_eq!(
            debugfs_cat(&committed_img, &format!("/{name}")).as_deref(),
            Some(bytes)
        );
    }

    // Re-importing the exact same committed generation is idempotent.
    let reimported = dest_fixture
        .cache
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: LARGER_EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
        )
        .await
        .unwrap();
    assert_eq!(reimported.session_sha256, exported.session_sha256);

    // Importing an older different generation must preserve the newer committed local Home.
    let older_run = RunId::new_v4();
    let older_err = dest_fixture
        .cache
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: older_run,
                image_size_bytes: LARGER_EXT4_SIZE,
                completed_at: "2026-12-18T00:30:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes),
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
            LARGER_EXT4_SIZE,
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
                    image_size_bytes: LARGER_EXT4_SIZE,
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
    let source_run = promote_real_ext4(&source_fixture, reuse, "import-guard-payload").await;

    let staging_dir = source_fixture.dir.path().join("snap");
    let scratch_dir = source_fixture.dir.path().join("scratch");
    fs::create_dir_all(&staging_dir).unwrap();
    fs::create_dir_all(&scratch_dir).unwrap();

    let (exported, archive_bytes) = source_fixture
        .cache
        .export_session_archive(
            &snapshot_target(
                reuse,
                Some(source_run),
                &staging_dir,
                HomeSnapshotPolicy::default(),
            ),
            SessionExportRequest {
                selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
                encoding: ArchiveEncoding::default(),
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
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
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
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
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
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes),
        )
        .await
        .unwrap();
    assert_eq!(imported.session_sha256, exported.session_sha256);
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

#[test]
fn cancelled_import_cleans_up_staging_image_in_scratch_dir() {
    use std::future::Future;
    use std::io::Read;
    use std::sync::mpsc;

    struct GatedReader {
        inner: Cursor<Vec<u8>>,
        started: Option<mpsc::SyncSender<()>>,
        release: Option<mpsc::Receiver<()>>,
    }

    impl Read for GatedReader {
        fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
            if let Some(tx) = self.started.take() {
                let _ = tx.send(());
            }
            if let Some(rx) = self.release.take() {
                let _ = rx.recv();
            }
            self.inner.read(buf)
        }
    }

    // Single blocking worker lets a follow-up `spawn_blocking` synchronize causally
    // after the cancelled import's blocking task completes and drops its return value.
    let rt = tokio::runtime::Builder::new_current_thread()
        .max_blocking_threads(1)
        .enable_all()
        .build()
        .unwrap();

    rt.block_on(async {
        let source_fixture = Fixture::new().await;
        let dest_fixture = Fixture::new().await;
        let reuse = "thread-cancel-import";
        let source_run = promote_real_ext4(&source_fixture, reuse, "cancel-import-payload").await;

        let staging_dir = source_fixture.dir.path().join("snap");
        let scratch_dir = dest_fixture.dir.path().join("scratch");
        fs::create_dir_all(&staging_dir).unwrap();
        fs::create_dir_all(&scratch_dir).unwrap();

        let (_exported, archive_bytes) = source_fixture
            .cache
            .export_session_archive(
                &snapshot_target(
                    reuse,
                    Some(source_run),
                    &staging_dir,
                    HomeSnapshotPolicy::default(),
                ),
                SessionExportRequest {
                    selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
                    encoding: ArchiveEncoding::default(),
                    scratch_dir: scratch_dir.clone(),
                },
                Vec::new(),
            )
            .await
            .unwrap();

        let (started_tx, started_rx) = mpsc::sync_channel(1);
        let (release_tx, release_rx) = mpsc::sync_channel(1);
        let reader = GatedReader {
            inner: Cursor::new(archive_bytes),
            started: Some(started_tx),
            release: Some(release_rx),
        };

        let mut import_fut = Box::pin(dest_fixture.cache.import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            reader,
        ));

        // Poll once to spawn the blocking import task, wait until it enters `read()`, then cancel.
        let waker = futures_util::task::noop_waker();
        let mut cx = std::task::Context::from_waker(&waker);
        assert!(import_fut.as_mut().poll(&mut cx).is_pending());
        started_rx.recv().unwrap();
        drop(import_fut);

        // Allow the blocking task to finish building `staging_image_path` after cancellation.
        release_tx.send(()).unwrap();
        tokio::task::spawn_blocking(|| ()).await.unwrap();

        assert_eq!(
            fs::read_dir(&scratch_dir).unwrap().count(),
            0,
            "cancelled import must not leak staged ext4 image in scratch_dir"
        );
    });
}

#[tokio::test]
async fn import_metadata_commit_faults_remove_uncommitted_and_preserve_committed_candidates() {
    use std::sync::atomic::Ordering;

    let source_fixture = Fixture::new().await;
    let reuse = "thread-commit-fault";
    let source_run = promote_real_ext4(&source_fixture, reuse, "commit-fault-payload").await;

    let staging_dir = source_fixture.dir.path().join("snap");
    let scratch_dir = source_fixture.dir.path().join("scratch");
    fs::create_dir_all(&staging_dir).unwrap();
    fs::create_dir_all(&scratch_dir).unwrap();

    let (_exported, archive_bytes) = source_fixture
        .cache
        .export_session_archive(
            &snapshot_target(
                reuse,
                Some(source_run),
                &staging_dir,
                HomeSnapshotPolicy::default(),
            ),
            SessionExportRequest {
                selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
                encoding: ArchiveEncoding::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Vec::new(),
        )
        .await
        .unwrap();

    // 1. Fault BEFORE metadata rename proves uncommitted -> candidate image is removed.
    let pre_dest = Fixture::new().await;
    pre_dest.cache.inner.publication_fault.store(
        PublicationFault::BeforeMetadataRename as usize,
        Ordering::SeqCst,
    );
    let err = pre_dest
        .cache
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes.clone()),
        )
        .await
        .unwrap_err();
    assert!(matches!(err, HomeSnapshotError::Lifecycle(_)));
    let pre_key = pre_dest.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let pre_paths = pre_dest.cache.entry_paths(&pre_key);
    assert!(
        !pre_paths.image(&source_run.to_string()).unwrap().exists(),
        "uncommitted candidate image must be cleaned up on pre-rename failure"
    );

    // 2. Fault AFTER metadata rename -> committed candidate image must be preserved and reusable.
    let post_dest = Fixture::new().await;
    post_dest.cache.inner.publication_fault.store(
        PublicationFault::AfterMetadataRename as usize,
        Ordering::SeqCst,
    );
    let err = post_dest
        .cache
        .import_session_archive(
            HomeCacheImportTarget {
                profile_name: PROFILE.into(),
                reuse_key: reuse.into(),
                source_run_id: source_run,
                image_size_bytes: EXT4_SIZE,
                completed_at: "2026-12-18T01:00:00Z".into(),
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch_dir.clone(),
            },
            Cursor::new(archive_bytes),
        )
        .await
        .unwrap_err();
    assert!(matches!(err, HomeSnapshotError::Lifecycle(_)));
    let post_key = post_dest.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let post_paths = post_dest.cache.entry_paths(&post_key);
    assert!(
        post_paths.image(&source_run.to_string()).unwrap().exists(),
        "committed candidate image must be preserved on post-rename error"
    );
    assert_eq!(
        post_dest
            .cache
            .read_valid_metadata(&post_paths.metadata(), PROFILE, reuse, EXT4_SIZE)
            .await
            .unwrap()
            .expect("committed metadata must remain valid")
            .image_generation,
        source_run.to_string()
    );
}
