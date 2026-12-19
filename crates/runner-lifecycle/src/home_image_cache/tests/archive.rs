use std::fs::{self, File, OpenOptions};
use std::io::{Cursor, Seek, SeekFrom, Write};
use std::path::Path;
use std::process::Command;
use std::sync::atomic::Ordering;

use guest_contracts::session_source::SessionSource;
use runner_storage::session_archive::{
    DEFAULT_MAX_SESSION_BYTES, HomeOwnerPolicy, SessionArchiveError, SessionImportRequest,
    extract_ext4_session_files, import_session_archive_to_ext4_image,
    pack_extracted_session_archive,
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
    let claude = stage.path().join(format!(
        ".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"
    ));
    fs::create_dir_all(claude.parent().unwrap()).unwrap();
    fs::write(
        &claude,
        format!(
            "{}\n{}\n",
            json!({"type": "user", "sessionId": CLAUDE_ID, "cwd": "/home/user/workspace", "message": {"role": "user", "content": prompt_body}}),
            json!({"type": "assistant", "sessionId": CLAUDE_ID, "message": {"role": "assistant", "content": [{"type": "text", "text": "ok"}]}})
        ),
    )
    .unwrap();
    fs::create_dir_all(img_path.parent().unwrap()).unwrap();
    File::create(img_path).unwrap().set_len(size_bytes).unwrap();
    let opts = format!(
        "lazy_journal_init=1,root_owner={}:{},no_copy_xattrs",
        owner().uid,
        owner().gid
    );
    let out = Command::new("mkfs.ext4")
        .args(["-F", "-q", "-d"])
        .arg(stage.path())
        .args(["-E", &opts, "--"])
        .arg(img_path)
        .output()
        .unwrap();
    assert!(
        out.status.success(),
        "mkfs.ext4 failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
}

fn read_claude_session(img_path: &Path, scratch: &Path) -> String {
    let extracted = tempfile::tempdir_in(scratch).unwrap();
    extract_ext4_session_files(
        File::open(img_path).unwrap(),
        &SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
        extracted.path(),
    )
    .unwrap();
    fs::read_to_string(extracted.path().join(format!(
        ".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"
    )))
    .unwrap()
}

fn prepare_req(reuse: &str, image_size_bytes: u64) -> HomeImagePrepareRequest<'_> {
    let mut req = Fixture::prepare_request(reuse, ROOTFS);
    req.identity.image_size_bytes = image_size_bytes;
    req
}

async fn promote_real_ext4(fixture: &Fixture, reuse: &str, prompt_body: &str) -> RunId {
    let (run_id, sandbox_id) = (RunId::new_v4(), sandbox::SandboxId::new_v4());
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
    build_real_home_ext4(
        &fixture.paths.active_home_image(&sandbox_id),
        EXT4_SIZE,
        prompt_body,
    );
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

fn export_target(
    reuse: &str,
    expected_source_run_id: Option<RunId>,
    scratch_dir: &Path,
) -> HomeCacheExportTarget {
    HomeCacheExportTarget {
        profile_name: PROFILE.into(),
        reuse_key: reuse.into(),
        image_size_bytes: EXT4_SIZE,
        expected_source_run_id,
        selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
        scratch_dir: scratch_dir.to_path_buf(),
    }
}

fn import_target(
    reuse: &str,
    source_run_id: RunId,
    image_size_bytes: u64,
    completed_at: &str,
    scratch_dir: &Path,
) -> HomeCacheImportTarget {
    HomeCacheImportTarget {
        profile_name: PROFILE.into(),
        reuse_key: reuse.into(),
        source_run_id,
        image_size_bytes,
        completed_at: completed_at.into(),
        owner_policy: owner(),
        max_session_bytes: DEFAULT_MAX_SESSION_BYTES,
        scratch_dir: scratch_dir.to_path_buf(),
    }
}

#[tokio::test]
async fn extracted_session_survives_concurrent_move_handoff_and_in_place_mutation() {
    let fixture = Fixture::new().await;
    let reuse = "thread-handoff";
    let original_run = promote_real_ext4(&fixture, reuse, "point-in-time-session-turn").await;
    let scratch = fixture.dir.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let extract_dir = fixture
        .cache
        .extract_cached_session_under_lock(&export_target(reuse, Some(original_run), &scratch))
        .await
        .unwrap();

    let mut lease = fixture
        .cache
        .prepare_with_policy(
            prepare_req(reuse, EXT4_SIZE),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
    let Some(sandbox::HomeDriveSeedImage::Move(moved_path)) =
        lease.home_drive_config().await.unwrap().unwrap().seed_image
    else {
        panic!("expected Move handoff");
    };
    {
        let mut f = OpenOptions::new().write(true).open(&moved_path).unwrap();
        f.seek(SeekFrom::Start(0)).unwrap();
        f.write_all(&vec![0xDDu8; 64 * 1024]).unwrap();
        f.sync_all().unwrap();
    }

    let mut archive = Vec::new();
    let exported = pack_extracted_session_archive(
        extract_dir.path(),
        &SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
        &scratch,
        &mut archive,
    )
    .unwrap();
    let restored = fixture.dir.path().join("restored.ext4");
    let imported = import_session_archive_to_ext4_image(
        Cursor::new(archive),
        &restored,
        &SessionImportRequest {
            target_image_size_bytes: LARGER_EXT4_SIZE,
            owner_policy: owner(),
            max_session_bytes: DEFAULT_MAX_SESSION_BYTES,
            scratch_dir: scratch.clone(),
        },
    )
    .await
    .unwrap();
    assert_eq!(imported.session_sha256, exported.session_sha256);
    assert!(read_claude_session(&restored, &scratch).contains("point-in-time-session-turn"));

    let extract_path = extract_dir.path().to_path_buf();
    drop(extract_dir);
    assert!(!extract_path.exists());
}

#[tokio::test]
async fn export_enforces_entry_lock_generation_and_format_version() {
    let fixture = Fixture::new().await;
    let reuse = "thread-guard";
    let committed_run = promote_real_ext4(&fixture, reuse, "guard-test").await;
    let scratch = fixture.dir.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let lease = fixture
        .cache
        .prepare_with_policy(
            prepare_req(reuse, EXT4_SIZE),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(lease.result(), HomeCacheCheckoutResult::Hit);
    assert!(matches!(
        fixture
            .cache
            .export_session_archive(
                &export_target(reuse, Some(committed_run), &scratch),
                Vec::new()
            )
            .await
            .unwrap_err(),
        HomeArchiveError::EntryBusy
    ));
    drop(lease);

    assert!(matches!(
        fixture
            .cache
            .export_session_archive(
                &export_target(reuse, Some(RunId::new_v4()), &scratch),
                Vec::new()
            )
            .await
            .unwrap_err(),
        HomeArchiveError::GenerationMismatch { .. }
    ));

    let key = fixture.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE);
    let meta_path = fixture.cache.entry_paths(&key).metadata();
    let mut raw: serde_json::Value =
        serde_json::from_slice(&fs::read(&meta_path).unwrap()).unwrap();
    raw["formatVersion"] = json!(3);
    fs::write(&meta_path, serde_json::to_vec(&raw).unwrap()).unwrap();
    assert!(matches!(
        fixture
            .cache
            .export_session_archive(&export_target(reuse, None, &scratch), Vec::new())
            .await
            .unwrap_err(),
        HomeArchiveError::IncompatibleFormat {
            expected: 4,
            actual: 3
        }
    ));
}

#[tokio::test]
async fn cache_session_archive_round_trip_supports_cross_size_restore_and_guards() {
    let (source, dest) = (Fixture::new().await, Fixture::new().await);
    let reuse = "thread-transfer";
    let source_run = promote_real_ext4(&source, reuse, "transferred-session-turn").await;
    let scratch = source.dir.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let (exported, archive_bytes) = source
        .cache
        .export_session_archive(
            &export_target(reuse, Some(source_run), &scratch),
            Vec::new(),
        )
        .await
        .unwrap();

    let target_32m = |run, ts| import_target(reuse, run, LARGER_EXT4_SIZE, ts, &scratch);

    // Corrupt archive leaves zero entry dir behind.
    assert!(matches!(
        dest.cache
            .import_session_archive(
                target_32m(source_run, "2026-12-18T01:00:00Z"),
                Cursor::new(b"bad-zstd".to_vec()),
            )
            .await
            .unwrap_err(),
        HomeArchiveError::Archive(SessionArchiveError::CorruptArchive(_))
    ));
    let dest_key = dest
        .cache
        .scoped_cache_key(PROFILE, reuse, LARGER_EXT4_SIZE);
    assert!(!dest.cache.entry_paths(&dest_key).entry_dir().exists());

    // Cross-size restore (16 MiB -> 32 MiB) commits reusable Home.
    let imported = dest
        .cache
        .import_session_archive(
            target_32m(source_run, "2026-12-18T01:00:00Z"),
            Cursor::new(archive_bytes.clone()),
        )
        .await
        .unwrap();
    assert_eq!(imported.session_sha256, exported.session_sha256);
    let committed_img = dest
        .cache
        .entry_paths(&dest_key)
        .image(&source_run.to_string())
        .unwrap();
    assert!(read_claude_session(&committed_img, &scratch).contains("transferred-session-turn"));
    assert!(
        Command::new("e2fsck")
            .args(["-f", "-n", "--"])
            .arg(&committed_img)
            .output()
            .unwrap()
            .status
            .success()
    );

    // Same-generation reimport is idempotent.
    dest.cache
        .import_session_archive(
            target_32m(source_run, "2026-12-18T01:00:00Z"),
            Cursor::new(archive_bytes.clone()),
        )
        .await
        .unwrap();

    // Newer sub-second timestamp replaces older (`.500Z` > `.000Z`), then older whole-second rejects.
    let newer_run = RunId::new_v4();
    dest.cache
        .import_session_archive(
            target_32m(newer_run, "2026-12-18T01:00:00.500Z"),
            Cursor::new(archive_bytes.clone()),
        )
        .await
        .unwrap();
    assert!(matches!(
        dest.cache
            .import_session_archive(
                target_32m(RunId::new_v4(), "2026-12-18T01:00:00Z"),
                Cursor::new(archive_bytes),
            )
            .await
            .unwrap_err(),
        HomeArchiveError::NewerGenerationPresent { ref existing_generation, .. }
            if existing_generation == &newer_run.to_string()
    ));

    let committed = dest
        .cache
        .read_valid_metadata(
            &dest.cache.entry_paths(&dest_key).metadata(),
            PROFILE,
            reuse,
            LARGER_EXT4_SIZE,
        )
        .await
        .unwrap()
        .unwrap();
    assert_eq!(committed.format_version, CACHE_FORMAT_VERSION);
    assert_eq!(committed.last_completed_at, "2026-12-18T01:00:00.500Z");
    assert_eq!(
        committed.storage_fingerprints,
        StorageFingerprints::default()
    );

    let hit = dest
        .cache
        .prepare_with_policy(
            prepare_req(reuse, LARGER_EXT4_SIZE),
            HomeImagePreparePolicy::TryCacheWithoutLockWait,
            None,
        )
        .await;
    assert_eq!(hit.result(), HomeCacheCheckoutResult::Hit);
    assert_eq!(
        hit.source_identity().unwrap().image_generation,
        newer_run.to_string()
    );
}

#[tokio::test]
async fn import_guards_higher_format_version_orphans_and_commit_faults() {
    let source = Fixture::new().await;
    let reuse = "thread-import-guards";
    let source_run = promote_real_ext4(&source, reuse, "import-guard-payload").await;
    let scratch = source.dir.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let (exported, archive_bytes) = source
        .cache
        .export_session_archive(
            &export_target(reuse, Some(source_run), &scratch),
            Vec::new(),
        )
        .await
        .unwrap();
    let target_16m = || {
        import_target(
            reuse,
            source_run,
            EXT4_SIZE,
            "2026-12-18T01:00:00Z",
            &scratch,
        )
    };

    // 1. Higher formatVersion (v5) fails closed without clobbering.
    let v5 = Fixture::new().await;
    let v5_paths = v5
        .cache
        .entry_paths(&v5.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE));
    fs::create_dir_all(v5_paths.entry_dir()).unwrap();
    let v5_meta = serde_json::to_vec(&json!({
        "formatVersion": CACHE_FORMAT_VERSION + 1,
        "cacheScope": "v5-scope",
        "profileName": PROFILE,
        "reuseKey": reuse,
        "imageGeneration": RunId::new_v4().to_string(),
        "lastCompletedAt": "2026-12-18T02:00:00Z",
        "currentImage": { "dev": 1, "ino": 1, "len": EXT4_SIZE, "modifiedSeconds": 1, "modifiedNanoseconds": 0 }
    }))
    .unwrap();
    fs::write(v5_paths.metadata(), &v5_meta).unwrap();
    assert!(matches!(
        v5.cache
            .import_session_archive(target_16m(), Cursor::new(archive_bytes.clone()))
            .await
            .unwrap_err(),
        HomeArchiveError::IncompatibleFormat { expected: CACHE_FORMAT_VERSION, actual }
            if actual == CACHE_FORMAT_VERSION + 1
    ));
    assert_eq!(fs::read(v5_paths.metadata()).unwrap(), v5_meta);

    // 2. Uncommitted orphan image + tmp metadata recover cleanly on retry.
    let orphan = Fixture::new().await;
    let orphan_paths = orphan
        .cache
        .entry_paths(&orphan.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE));
    fs::create_dir_all(orphan_paths.entry_dir()).unwrap();
    let orphan_img = orphan_paths.image(&source_run.to_string()).unwrap();
    fs::write(&orphan_img, b"stale-orphan").unwrap();
    fs::write(orphan_paths.tmp_metadata(source_run), b"stale-tmp").unwrap();
    let imported = orphan
        .cache
        .import_session_archive(target_16m(), Cursor::new(archive_bytes.clone()))
        .await
        .unwrap();
    assert_eq!(imported.session_sha256, exported.session_sha256);
    assert_eq!(fs::metadata(&orphan_img).unwrap().len(), EXT4_SIZE);
    assert!(!orphan_paths.tmp_metadata(source_run).exists());

    // 3. BeforeMetadataRename removes uncommitted candidate + tmp metadata so retry succeeds.
    let pre = Fixture::new().await;
    pre.cache.inner.publication_fault.store(
        PublicationFault::BeforeMetadataRename as usize,
        Ordering::SeqCst,
    );
    assert!(matches!(
        pre.cache
            .import_session_archive(target_16m(), Cursor::new(archive_bytes.clone()))
            .await
            .unwrap_err(),
        HomeArchiveError::Lifecycle(_)
    ));
    let pre_paths = pre
        .cache
        .entry_paths(&pre.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE));
    assert!(!pre_paths.image(&source_run.to_string()).unwrap().exists());
    assert!(!pre_paths.tmp_metadata(source_run).exists());
    pre.cache
        .import_session_archive(target_16m(), Cursor::new(archive_bytes.clone()))
        .await
        .expect("retry after pre-rename fault must succeed");

    // 4. AfterMetadataRename preserves the committed candidate image and metadata.
    let post = Fixture::new().await;
    post.cache.inner.publication_fault.store(
        PublicationFault::AfterMetadataRename as usize,
        Ordering::SeqCst,
    );
    assert!(matches!(
        post.cache
            .import_session_archive(target_16m(), Cursor::new(archive_bytes))
            .await
            .unwrap_err(),
        HomeArchiveError::Lifecycle(_)
    ));
    let post_paths = post
        .cache
        .entry_paths(&post.cache.scoped_cache_key(PROFILE, reuse, EXT4_SIZE));
    assert!(post_paths.image(&source_run.to_string()).unwrap().exists());
    assert_eq!(
        post.cache
            .read_valid_metadata(&post_paths.metadata(), PROFILE, reuse, EXT4_SIZE)
            .await
            .unwrap()
            .unwrap()
            .image_generation,
        source_run.to_string()
    );
}
