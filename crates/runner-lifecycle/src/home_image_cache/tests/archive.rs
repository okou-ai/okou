use std::fs::{self, File, OpenOptions};
use std::io::{Seek, SeekFrom, Write};
use std::path::Path;
use std::process::Command;

use guest_contracts::session_source::SessionSource;
use runner_storage::session_archive::pack_extracted_session_archive;
use runner_types::ids::RunId;
use serde_json::json;
use sha2::{Digest, Sha256};

use super::super::*;
use super::support::{CWD, Fixture, PROFILE, ROOTFS};
use crate::storage_fingerprints::StorageFingerprints;

mod backup;

const EXT4_SIZE: u64 = 16 * 1024 * 1024;
const CLAUDE_ID: &str = "11111111-1111-4111-8111-111111111111";
const ZSTD_FRAME_MAGIC: [u8; 4] = [0x28, 0xB5, 0x2F, 0xFD];

fn claude_rel_path() -> String {
    format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl")
}

fn claude_source() -> SessionSource {
    SessionSource::ClaudeCode(CLAUDE_ID.to_owned())
}

fn claude_session_body(prompt_body: &str) -> String {
    format!(
        "{}\n{}\n",
        json!({"type": "user", "sessionId": CLAUDE_ID, "cwd": "/home/user/workspace", "message": {"role": "user", "content": prompt_body}}),
        json!({"type": "assistant", "sessionId": CLAUDE_ID, "message": {"role": "assistant", "content": [{"type": "text", "text": "ok"}]}})
    )
}

fn build_real_home_ext4(
    img_path: &Path,
    size_bytes: u64,
    source: &SessionSource,
    write_session: impl FnOnce(&Path),
) {
    let stage = tempfile::tempdir().unwrap();
    let relative = guest_contracts::session_files::canonical_session_relative_path(source)
        .unwrap()
        .unwrap();
    let file = stage.path().join(relative);
    fs::create_dir_all(file.parent().unwrap()).unwrap();
    write_session(&file);
    fs::create_dir_all(img_path.parent().unwrap()).unwrap();
    File::create(img_path).unwrap().set_len(size_bytes).unwrap();
    let out = Command::new("mkfs.ext4")
        .args(["-F", "-q", "-d"])
        .arg(stage.path())
        .args(["-E", "lazy_journal_init=1,no_copy_xattrs", "--"])
        .arg(img_path)
        .output()
        .unwrap();
    assert!(
        out.status.success(),
        "mkfs.ext4 failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
}

fn prepare_req(reuse: &str, image_size_bytes: u64) -> HomeImagePrepareRequest<'_> {
    let mut req = Fixture::prepare_request(reuse, ROOTFS);
    req.identity.image_size_bytes = image_size_bytes;
    req
}

async fn promote_real_ext4(fixture: &Fixture, reuse: &str, prompt_body: &str) -> RunId {
    promote_real_ext4_at(fixture, reuse, prompt_body, 0).await
}

async fn promote_real_ext4_at(
    fixture: &Fixture,
    reuse: &str,
    prompt_body: &str,
    second: u8,
) -> RunId {
    promote_session_file(fixture, reuse, &claude_session_body(prompt_body), second).await
}

async fn promote_session_file(fixture: &Fixture, reuse: &str, session: &str, second: u8) -> RunId {
    promote_session_image(fixture, reuse, second, EXT4_SIZE, claude_source(), |path| {
        fs::write(path, session).unwrap();
    })
    .await
}

async fn promote_session_image(
    fixture: &Fixture,
    reuse: &str,
    second: u8,
    image_size_bytes: u64,
    source: SessionSource,
    write_session: impl FnOnce(&Path),
) -> RunId {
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
                image_size_bytes,
            },
            home_drive_available: true,
        })
        .await;
    build_real_home_ext4(
        &fixture.paths.active_home_image(&sandbox_id),
        image_size_bytes,
        &source,
        write_session,
    );
    let mut ctx = lease
        .into_promotion_context(HomeImagePromotionRequest {
            run_id,
            sandbox_id,
            terminal_status: HomeCacheTerminalStatus::Success,
            completed_at: format!("2026-12-18T00:{:02}:{:02}Z", second / 60, second % 60),
            storage_fingerprints: StorageFingerprints::default(),
        })
        .unwrap();
    // The collector may run in a different process from the producing Runner.
    ctx.business.session_source = Some(source);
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
        selected_session: claude_source(),
        scratch_dir: scratch_dir.to_path_buf(),
    }
}

#[tokio::test]
async fn extracted_session_survives_concurrent_move_handoff_and_in_place_mutation() {
    let fixture = Fixture::new().await;
    let reuse = "thread-handoff";
    let prompt = "point-in-time-session-turn";
    let expected_body = claude_session_body(prompt);
    let original_run = promote_real_ext4(&fixture, reuse, prompt).await;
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

    let extracted_body = fs::read_to_string(extract_dir.path().join(claude_rel_path())).unwrap();
    assert_eq!(extracted_body, expected_body);

    let mut archive = Vec::new();
    let exported = pack_extracted_session_archive(
        extract_dir.path(),
        &SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
        &scratch,
        &mut archive,
    )
    .unwrap();
    assert!(archive.starts_with(&ZSTD_FRAME_MAGIC));
    assert_eq!(exported.relative_path, claude_rel_path());
    assert_eq!(exported.stored_bytes, expected_body.len() as u64);
    assert_eq!(
        exported.session_sha256,
        hex::encode(Sha256::digest(expected_body.as_bytes()))
    );
    assert_eq!(exported.compressed_bytes, archive.len() as u64);
    assert_eq!(
        exported.compressed_sha256,
        hex::encode(Sha256::digest(&archive))
    );

    let extract_path = extract_dir.path().to_path_buf();
    drop(extract_dir);
    assert!(!extract_path.exists());
}

#[tokio::test]
async fn export_streams_session_archive_and_enforces_guards() {
    let fixture = Fixture::new().await;
    let reuse = "thread-guard";
    let prompt = "guard-test";
    let expected_body = claude_session_body(prompt);
    let committed_run = promote_real_ext4(&fixture, reuse, prompt).await;
    let scratch = fixture.dir.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let (exported, archive) = fixture
        .cache
        .export_session_archive(
            &export_target(reuse, Some(committed_run), &scratch),
            Vec::new(),
        )
        .await
        .unwrap();
    assert!(archive.starts_with(&ZSTD_FRAME_MAGIC));
    assert_eq!(exported.relative_path, claude_rel_path());
    assert_eq!(exported.stored_bytes, expected_body.len() as u64);
    assert_eq!(
        exported.session_sha256,
        hex::encode(Sha256::digest(expected_body.as_bytes()))
    );
    assert_eq!(exported.compressed_bytes, archive.len() as u64);
    assert_eq!(
        exported.compressed_sha256,
        hex::encode(Sha256::digest(&archive))
    );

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

    assert!(matches!(
        fixture
            .cache
            .export_session_archive(&export_target("missing-reuse", None, &scratch), Vec::new())
            .await
            .unwrap_err(),
        HomeArchiveError::NotFound
    ));
}
