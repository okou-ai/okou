//! Real ext4 filesystem tests for compact sparse-ext4 Home archives (`full` and `session`).

use std::fs::{self, File, OpenOptions};
use std::io::{Cursor, Seek, SeekFrom, Write};
use std::os::unix::fs::{MetadataExt, PermissionsExt, symlink};
use std::path::{Path, PathBuf};
use std::process::Command;

use guest_contracts::home_mount::HOME_DEFAULTS;
use guest_contracts::session_source::SessionSource;
use runner_types::ids::RunId;
use rusqlite::Connection;
use serde_json::json;
use tempfile::TempDir;

use super::*;

const CLAUDE_ID: &str = "11111111-1111-4111-8111-111111111111";
const CODEX_PLAIN_ID: &str = "22222222-2222-4222-8222-222222222222";
const CODEX_ZST_ID: &str = "33333333-3333-4333-8333-333333333333";
const PI_ID: &str = "44444444-4444-4444-8444-444444444444";
const AGY_ID: &str = "55555555-5555-4555-8555-555555555555";
const STAMP: &str = "2026-12-14T10:00:00.000Z";

fn run_id_a() -> RunId {
    "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa".parse().unwrap()
}

fn run_id_b() -> RunId {
    "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb".parse().unwrap()
}

fn owner() -> HomeOwnerPolicy {
    HomeOwnerPolicy::current_process()
}

fn write_file(root: &Path, rel: &str, bytes: &[u8]) -> PathBuf {
    let path = root.join(rel);
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).unwrap();
    }
    fs::write(&path, bytes).unwrap();
    path
}

fn build_ext4_image(src_dir: &Path, img_path: &Path, size_bytes: u64, policy: HomeOwnerPolicy) {
    let f = File::create(img_path).unwrap();
    f.set_len(size_bytes).unwrap();
    drop(f);
    let opts = format!(
        "lazy_journal_init=1,root_owner={}:{},no_copy_xattrs",
        policy.uid, policy.gid
    );
    let output = Command::new("mkfs.ext4")
        .args(["-F", "-q", "-d"])
        .arg(src_dir)
        .args(["-E", &opts])
        .arg(img_path)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "mkfs.ext4 failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
}

fn assert_e2fsck_clean(img_path: &Path) {
    let output = Command::new("e2fsck")
        .args(["-f", "-n"])
        .arg(img_path)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "e2fsck failed on {}: stdout={} stderr={}",
        img_path.display(),
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
}

fn debugfs_cat(img_path: &Path, abs_in_fs: &str) -> Option<Vec<u8>> {
    let tmp = TempDir::new().unwrap();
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

fn debugfs_rm(img_path: &Path, abs_in_fs: &str) {
    let output = Command::new("debugfs")
        .args(["-w", "-R", &format!("rm {abs_in_fs}")])
        .arg(img_path)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "debugfs rm failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
}

fn claude_jsonl(id: &str) -> Vec<u8> {
    let l1 = json!({"type": "user", "sessionId": id, "cwd": "/home/user/workspace", "message": {"role": "user", "content": "hi"}});
    let l2 = json!({"type": "assistant", "sessionId": id, "message": {"role": "assistant", "content": [{"type": "text", "text": "ok"}]}});
    format!("{l1}\n{l2}\n").into_bytes()
}

fn codex_jsonl(id: &str) -> Vec<u8> {
    let header = json!({
        "timestamp": STAMP,
        "type": "session_meta",
        "payload": {
            "id": id,
            "timestamp": STAMP,
            "cwd": "/home/user/workspace",
            "originator": "codex_cli_rs",
            "cli_version": "0.178.0"
        }
    });
    let msg = json!({
        "timestamp": STAMP,
        "ordinal": 1,
        "type": "event_msg",
        "payload": {"type": "user_message", "message": "hello codex", "images": [], "local_images": [], "text_elements": []}
    });
    format!("{header}\n{msg}\n").into_bytes()
}

fn pi_jsonl(id: &str) -> Vec<u8> {
    let header = json!({"type": "session", "version": 3, "id": id, "timestamp": STAMP, "cwd": "/home/user/workspace"});
    let msg = json!({"type": "message", "id": "m1", "parentId": null, "timestamp": STAMP, "message": {"role": "user", "content": "hello pi"}});
    format!("{header}\n{msg}\n").into_bytes()
}

fn create_antigravity_wal_db(root: &Path, id: &str) -> PathBuf {
    let db_path = root.join(format!(".gemini/antigravity-cli/conversations/{id}.db"));
    fs::create_dir_all(db_path.parent().unwrap()).unwrap();
    let conn = Connection::open(&db_path).unwrap();
    conn.execute_batch(
        "PRAGMA journal_mode = WAL;
         PRAGMA wal_autocheckpoint = 0;
         CREATE TABLE events (id INTEGER PRIMARY KEY, body TEXT NOT NULL);
         INSERT INTO events (body) VALUES ('base-row');",
    )
    .unwrap();
    conn.pragma_update(None, "wal_checkpoint", "TRUNCATE")
        .unwrap();
    conn.execute(
        "INSERT INTO events (body) VALUES (?1)",
        ["wal-only-committed-row"],
    )
    .unwrap();
    let wal_path = PathBuf::from(format!("{}-wal", db_path.display()));
    let shm_path = PathBuf::from(format!("{}-shm", db_path.display()));
    let wal_bytes = fs::read(&wal_path).unwrap();
    assert!(!wal_bytes.is_empty());
    let db_bytes = fs::read(&db_path).unwrap();
    let shm_bytes = fs::read(&shm_path).unwrap_or_default();
    drop(conn);
    fs::write(&db_path, db_bytes).unwrap();
    fs::write(&wal_path, wal_bytes).unwrap();
    if !shm_bytes.is_empty() {
        fs::write(&shm_path, shm_bytes).unwrap();
    }
    db_path
}

fn populate_all_four_sessions(root: &Path) -> Vec<SessionSource> {
    write_file(
        root,
        &format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"),
        &claude_jsonl(CLAUDE_ID),
    );
    write_file(
        root,
        &format!(".codex/sessions/2026/12/14/rollout-2026-12-14T10-00-00-{CODEX_PLAIN_ID}.jsonl"),
        &codex_jsonl(CODEX_PLAIN_ID),
    );
    let codex_zst = zstd::stream::encode_all(Cursor::new(codex_jsonl(CODEX_ZST_ID)), 3).unwrap();
    write_file(
        root,
        &format!(".codex/sessions/2026/12/15/rollout-2026-12-15T11-00-00-{CODEX_ZST_ID}.jsonl.zst"),
        &codex_zst,
    );
    let pi_leaf = format!("2026-12-14T10-00-00_{PI_ID}.jsonl");
    write_file(
        root,
        &format!(".pi/agent/sessions/--home-user-workspace--/{pi_leaf}"),
        &pi_jsonl(PI_ID),
    );
    create_antigravity_wal_db(root, AGY_ID);

    vec![
        SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
        SessionSource::Codex(CODEX_PLAIN_ID.to_owned()),
        SessionSource::Codex(CODEX_ZST_ID.to_owned()),
        SessionSource::Pi {
            id: PI_ID.to_owned(),
            file: PathBuf::from(format!(
                "/home/user/.pi/agent/sessions/--home-user-workspace--/{pi_leaf}"
            )),
        },
        SessionSource::Antigravity(AGY_ID.to_owned()),
    ]
}

fn deterministic_incompressible(len: usize) -> Vec<u8> {
    let mut out = vec![0u8; len];
    let mut state: u64 = 0x9E37_79B9_7F4A_7C15;
    for chunk in out.chunks_mut(8) {
        state = state
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1_442_695_040_888_963_407);
        let bytes = state.to_le_bytes();
        chunk.copy_from_slice(&bytes[..chunk.len()]);
    }
    out
}

#[test]
fn full_ext4_compaction_reclaims_deleted_blocks_and_round_trips_intact() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    populate_all_four_sessions(&src_dir);
    write_file(&src_dir, "workspace/notes.txt", b"live user notes\n");
    let script = write_file(&src_dir, "workspace/run.sh", b"#!/bin/sh\necho ok\n");
    fs::set_permissions(&script, fs::Permissions::from_mode(0o755)).unwrap();

    // Write 20 MiB of incompressible data and unlink it inside ext4 so unallocated blocks bloat the raw image.
    let junk_size = 20 * 1024 * 1024;
    write_file(
        &src_dir,
        "deleted-junk.bin",
        &deterministic_incompressible(junk_size),
    );

    let logical_size = 64 * 1024 * 1024;
    let src_img = work.path().join("source.ext4");
    build_ext4_image(&src_dir, &src_img, logical_size, owner());
    debugfs_rm(&src_img, "/deleted-junk.bin");
    let raw_alloc = fs::metadata(&src_img).unwrap().blocks() * 512;
    assert!(
        raw_alloc >= 20 * 1024 * 1024,
        "raw image should still hold >=20 MiB of deleted blocks before compaction (got {raw_alloc})"
    );

    // Export Full archive: e2image -ra must drop deleted/unallocated blocks into sparse holes.
    let mut archive = Vec::new();
    let exported = export_ext4_home_archive(
        &src_img,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            logical_image_size_bytes: None,
            scratch_dir: scratch.clone(),
        },
        &mut archive,
    )
    .unwrap();

    assert_eq!(exported.header.archive_version, HOME_ARCHIVE_VERSION);
    assert_eq!(exported.header.home_layout, HOME_ARCHIVE_HOME_LAYOUT);
    assert_eq!(
        exported.header.home_format_version,
        HOME_ARCHIVE_HOME_FORMAT_VERSION
    );
    assert_eq!(exported.header.backup_kind, HomeBackupKind::Full);
    assert_eq!(exported.header.source_run_id, run_id_a());
    assert_eq!(exported.header.logical_image_size_bytes, logical_size);
    assert!(exported.header.session_proof.is_none());
    assert!(
        exported.header.stored_image_bytes < 4 * 1024 * 1024,
        "compacted full image should drop deleted blocks (got {} stored bytes)",
        exported.header.stored_image_bytes
    );
    assert!(
        exported.compressed_bytes < 1024 * 1024,
        "compressed full archive should stay compact (got {} bytes)",
        exported.compressed_bytes
    );

    // Restore directly to sparse ext4 without specifying backup kind and without mkfs.ext4.
    let restored_img = work.path().join("restored.ext4");
    let header = import_home_archive_to_ext4_image(
        Cursor::new(&archive),
        &restored_img,
        &HomeImportRequest {
            expected_source_run_id: run_id_a(),
            expected_image_size_bytes: logical_size,
            limits: HomeImportLimits::default(),
        },
    )
    .unwrap();
    assert_eq!(header, exported.header);
    assert_e2fsck_clean(&restored_img);

    let restored_meta = fs::metadata(&restored_img).unwrap();
    assert_eq!(restored_meta.len(), logical_size);
    assert!(
        restored_meta.blocks() * 512 < 4 * 1024 * 1024,
        "restored ext4 must remain sparse"
    );
    assert_eq!(
        debugfs_cat(&restored_img, "/workspace/notes.txt").as_deref(),
        Some(b"live user notes\n".as_slice())
    );
    assert!(
        debugfs_cat(
            &restored_img,
            &format!("/.claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl")
        )
        .is_some()
    );
    assert!(debugfs_cat(&restored_img, "/deleted-junk.bin").is_none());
}

#[test]
fn session_only_round_trips_all_four_clis_from_ext4_and_directory_and_restores_directly() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let sessions = populate_all_four_sessions(&src_dir);
    write_file(&src_dir, "workspace/unrelated.txt", b"must not be included");
    // Stamp a deterministic past mtime on Claude's session file to verify `debugfs dump -p`
    // preserves source timestamps across ext4 -> clean session-only ext4 export.
    let claude_src = src_dir.join(format!(
        ".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"
    ));
    let expected_mtime = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_000);
    File::options()
        .write(true)
        .open(&claude_src)
        .unwrap()
        .set_modified(expected_mtime)
        .unwrap();

    let logical_size = 32 * 1024 * 1024;
    let src_img = work.path().join("source.ext4");
    build_ext4_image(&src_dir, &src_img, logical_size, owner());

    for (idx, session) in sessions.iter().enumerate() {
        let mut archive = Vec::new();
        let exported = export_ext4_home_archive(
            &src_img,
            &HomeExportRequest {
                source_run_id: run_id_a(),
                backup_kind: HomeBackupKind::Session,
                selected_session: Some(session.clone()),
                owner_policy: owner(),
                encoding: ArchiveEncoding::default(),
                logical_image_size_bytes: None,
                scratch_dir: scratch.clone(),
            },
            &mut archive,
        )
        .unwrap();

        assert_eq!(exported.header.backup_kind, HomeBackupKind::Session);
        let proof = exported
            .header
            .session_proof
            .as_ref()
            .expect("session export must embed sessionProof");
        assert!(proof.source == *session);
        if proof.relative_path.ends_with(".jsonl.zst") {
            assert!(proof.decoded_bytes > proof.stored_bytes);
        } else {
            assert_eq!(proof.decoded_bytes, proof.stored_bytes);
        }

        // Import through the exact same unified path without branching on backup kind.
        let restored = work.path().join(format!("restored-session-{idx}.ext4"));
        let imported_hdr = import_home_archive_to_ext4_image(
            Cursor::new(&archive),
            &restored,
            &HomeImportRequest {
                expected_source_run_id: run_id_a(),
                expected_image_size_bytes: logical_size,
                limits: HomeImportLimits::default(),
            },
        )
        .unwrap();
        assert_eq!(imported_hdr, exported.header);
        assert_e2fsck_clean(&restored);

        // Selected session must exist inside restored ext4; unrelated user file must not.
        let abs_session = format!("/{}", proof.relative_path);
        let restored_bytes =
            debugfs_cat(&restored, &abs_session).expect("restored session file must exist in ext4");
        assert_eq!(restored_bytes.len() as u64, proof.stored_bytes);
        assert!(debugfs_cat(&restored, "/workspace/unrelated.txt").is_none());

        // Clean session-only ext4 matches cold sandbox home defaults + empty workspace dir.
        for (name, expected_bytes) in HOME_DEFAULTS {
            let abs_default = format!("/{name}");
            assert_eq!(
                debugfs_cat(&restored, &abs_default).as_deref(),
                Some(expected_bytes),
                "session-only home must include default {abs_default}"
            );
            let default_stat = Command::new("debugfs")
                .args(["-R", &format!("stat \"{abs_default}\"")])
                .arg(&restored)
                .output()
                .unwrap();
            assert!(default_stat.status.success());
            let default_stat_text = String::from_utf8_lossy(&default_stat.stdout);
            assert!(
                default_stat_text.contains("Mode:  0644"),
                "expected 0644 on {abs_default}, got:\n{default_stat_text}"
            );
        }
        let ws_stat = Command::new("debugfs")
            .args(["-R", "stat \"/workspace\""])
            .arg(&restored)
            .output()
            .unwrap();
        assert!(ws_stat.status.success());
        let ws_stat_text = String::from_utf8_lossy(&ws_stat.stdout);
        assert!(
            ws_stat_text.contains("Type: directory") && ws_stat_text.contains("Mode:  0755"),
            "expected 0755 directory /workspace, got:\n{ws_stat_text}"
        );

        // For Claude, verify source mtime survived ext4 session extraction via `debugfs dump -p`.
        if matches!(session, SessionSource::ClaudeCode(_)) {
            let stat_out = Command::new("debugfs")
                .args(["-R", &format!("stat \"{abs_session}\"")])
                .arg(&restored)
                .output()
                .unwrap();
            assert!(stat_out.status.success());
            let stat_text = String::from_utf8_lossy(&stat_out.stdout);
            assert!(
                stat_text.contains("0x6553f100:"),
                "expected preserved mtime 0x6553f100 in restored ext4 stat output, got:\n{stat_text}"
            );
        }

        // For Antigravity, verify WAL-committed row was consolidated into the standalone .db.
        if matches!(session, SessionSource::Antigravity(_)) {
            let check_db = work.path().join("check-agy.db");
            fs::write(&check_db, &restored_bytes).unwrap();
            let conn = Connection::open(&check_db).unwrap();
            let count: i64 = conn
                .query_row(
                    "SELECT COUNT(*) FROM events WHERE body = 'wal-only-committed-row'",
                    [],
                    |r| r.get(0),
                )
                .unwrap();
            assert_eq!(count, 1);
            assert!(debugfs_cat(&restored, &format!("{abs_session}-wal")).is_none());
        }
    }

    // Also verify direct directory-sourced session export (for staged #57033 / #57035 dirs).
    let mut dir_archive = Vec::new();
    let dir_exported = export_session_directory_home_archive(
        &src_dir,
        &HomeExportRequest {
            source_run_id: run_id_b(),
            backup_kind: HomeBackupKind::Session,
            selected_session: Some(SessionSource::ClaudeCode(CLAUDE_ID.to_owned())),
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            logical_image_size_bytes: Some(logical_size),
            scratch_dir: scratch,
        },
        &mut dir_archive,
    )
    .unwrap();
    let dir_restored = work.path().join("dir-restored.ext4");
    let dir_hdr = import_home_archive_to_ext4_image(
        Cursor::new(&dir_archive),
        &dir_restored,
        &HomeImportRequest {
            expected_source_run_id: run_id_b(),
            expected_image_size_bytes: logical_size,
            limits: HomeImportLimits::default(),
        },
    )
    .unwrap();
    assert_eq!(dir_hdr, dir_exported.header);
    assert_e2fsck_clean(&dir_restored);
    for (name, expected_bytes) in HOME_DEFAULTS {
        assert_eq!(
            debugfs_cat(&dir_restored, &format!("/{name}")).as_deref(),
            Some(expected_bytes)
        );
    }
    assert!(debugfs_cat(&dir_restored, "/workspace/unrelated.txt").is_none());
}

#[test]
fn source_run_id_uniqueness_and_encoding_independence() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    write_file(
        &src_dir,
        &format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"),
        &claude_jsonl(CLAUDE_ID),
    );
    let logical_size = 16 * 1024 * 1024;
    let img = work.path().join("src.ext4");
    build_ext4_image(&src_dir, &img, logical_size, owner());

    // Identical source image with different sourceRunId must produce different archive bytes & SHA-256.
    let mut a_bytes = Vec::new();
    let a = export_ext4_home_archive(
        &img,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding {
                zstd_level: 3,
                zstd_workers: 1,
            },
            logical_image_size_bytes: None,
            scratch_dir: scratch.clone(),
        },
        &mut a_bytes,
    )
    .unwrap();

    let mut b_bytes = Vec::new();
    let b = export_ext4_home_archive(
        &img,
        &HomeExportRequest {
            source_run_id: run_id_b(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding {
                zstd_level: 3,
                zstd_workers: 1,
            },
            logical_image_size_bytes: None,
            scratch_dir: scratch.clone(),
        },
        &mut b_bytes,
    )
    .unwrap();

    assert_ne!(a_bytes, b_bytes);
    assert_ne!(a.compressed_sha256, b.compressed_sha256);

    // Same snapshot with different compression settings decodes to identical header & ext4 image.
    let mut a_fast_bytes = Vec::new();
    let a_fast = export_ext4_home_archive(
        &img,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding {
                zstd_level: 1,
                zstd_workers: 1,
            },
            logical_image_size_bytes: None,
            scratch_dir: scratch.clone(),
        },
        &mut a_fast_bytes,
    )
    .unwrap();
    let mut a_high_bytes = Vec::new();
    let a_high = export_ext4_home_archive(
        &img,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding {
                zstd_level: 9,
                zstd_workers: 2,
            },
            logical_image_size_bytes: None,
            scratch_dir: scratch,
        },
        &mut a_high_bytes,
    )
    .unwrap();

    assert_eq!(a_fast.header, a_high.header);
    let out_fast = work.path().join("fast.ext4");
    let out_high = work.path().join("high.ext4");
    import_home_archive_to_ext4_image(
        Cursor::new(&a_fast_bytes),
        &out_fast,
        &HomeImportRequest {
            expected_source_run_id: run_id_a(),
            expected_image_size_bytes: logical_size,
            limits: HomeImportLimits::default(),
        },
    )
    .unwrap();
    import_home_archive_to_ext4_image(
        Cursor::new(&a_high_bytes),
        &out_high,
        &HomeImportRequest {
            expected_source_run_id: run_id_a(),
            expected_image_size_bytes: logical_size,
            limits: HomeImportLimits::default(),
        },
    )
    .unwrap();
    assert_eq!(fs::read(&out_fast).unwrap(), fs::read(&out_high).unwrap());
}

#[test]
fn preserves_70_mib_session_in_100_mib_and_exact_128_mib_homes() {
    let work = TempDir::new().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    // Build a real >70 MiB Antigravity SQLite Session database (fast via zeroblob rows).
    let src_dir = work.path().join("src");
    let db_path = src_dir.join(format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db"));
    fs::create_dir_all(db_path.parent().unwrap()).unwrap();
    let conn = Connection::open(&db_path).unwrap();
    conn.execute_batch(
        "PRAGMA journal_mode = OFF;
         PRAGMA synchronous = OFF;
         CREATE TABLE chunks (id INTEGER PRIMARY KEY, payload BLOB NOT NULL);",
    )
    .unwrap();
    let mut stmt = conn
        .prepare("INSERT INTO chunks (payload) VALUES (zeroblob(65536))")
        .unwrap();
    for _ in 0..1150 {
        stmt.execute([]).unwrap();
    }
    drop(stmt);
    drop(conn);
    let session_len = fs::metadata(&db_path).unwrap().len();
    assert!(
        session_len > 70 * 1024 * 1024,
        "expected >70 MiB session, got {session_len}"
    );

    let session_source = SessionSource::Antigravity(AGY_ID.to_owned());

    for (label, image_size) in [
        ("100mib", 100 * 1024 * 1024u64),
        ("128mib", 128 * 1024 * 1024u64),
    ] {
        let src_img = work.path().join(format!("home-{label}.ext4"));
        build_ext4_image(&src_dir, &src_img, image_size, owner());

        for kind in [HomeBackupKind::Full, HomeBackupKind::Session] {
            let mut archive = Vec::new();
            let exported = export_ext4_home_archive(
                &src_img,
                &HomeExportRequest {
                    source_run_id: run_id_a(),
                    backup_kind: kind,
                    selected_session: (kind == HomeBackupKind::Session)
                        .then(|| session_source.clone()),
                    owner_policy: owner(),
                    encoding: ArchiveEncoding {
                        zstd_level: 1,
                        zstd_workers: 1,
                    },
                    logical_image_size_bytes: None,
                    scratch_dir: scratch.clone(),
                },
                &mut archive,
            )
            .unwrap();
            assert_eq!(exported.header.logical_image_size_bytes, image_size);

            let restored = work.path().join(format!("restored-{label}-{kind:?}.ext4"));
            import_home_archive_to_ext4_image(
                Cursor::new(&archive),
                &restored,
                &HomeImportRequest {
                    expected_source_run_id: run_id_a(),
                    expected_image_size_bytes: image_size,
                    limits: HomeImportLimits::default(),
                },
            )
            .unwrap();
            assert_e2fsck_clean(&restored);
            let restored_db = debugfs_cat(
                &restored,
                &format!("/.gemini/antigravity-cli/conversations/{AGY_ID}.db"),
            )
            .expect("70 MiB session must survive restore intact");
            assert_eq!(restored_db.len() as u64, session_len);
        }
    }
}

#[test]
fn rejects_corrupt_dirty_ext4_and_malformed_archives_with_zero_leftovers() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    let scratch = work.path().join("scratch");
    let targets = work.path().join("targets");
    fs::create_dir_all(&scratch).unwrap();
    fs::create_dir_all(&targets).unwrap();

    write_file(&src_dir, "workspace/hello.txt", b"hello");
    let logical_size = 16 * 1024 * 1024;
    let base_img = work.path().join("base.ext4");
    build_ext4_image(&src_dir, &base_img, logical_size, owner());

    let export_req = HomeExportRequest {
        source_run_id: run_id_a(),
        backup_kind: HomeBackupKind::Full,
        selected_session: None,
        owner_policy: owner(),
        encoding: ArchiveEncoding::default(),
        logical_image_size_bytes: None,
        scratch_dir: scratch.clone(),
    };

    // 1. Corrupt superblock CRC32C -> CorruptExt4.
    let bad_csum = work.path().join("bad-csum.ext4");
    fs::copy(&base_img, &bad_csum).unwrap();
    {
        let mut f = OpenOptions::new()
            .read(true)
            .write(true)
            .open(&bad_csum)
            .unwrap();
        f.seek(SeekFrom::Start(1024 + 0x78)).unwrap();
        f.write_all(&[0xFF]).unwrap();
    }
    assert!(matches!(
        export_ext4_home_archive(&bad_csum, &export_req, &mut Vec::new()).unwrap_err(),
        HomeArchiveError::CorruptExt4(_)
    ));

    // 2. Dirty journal (INCOMPAT_RECOVER) -> DirtyExt4Journal.
    let dirty = work.path().join("dirty.ext4");
    fs::copy(&base_img, &dirty).unwrap();
    {
        let mut raw = fs::read(&dirty).unwrap();
        let incompat = u32::from_le_bytes(raw[1024 + 0x60..1024 + 0x64].try_into().unwrap());
        raw[1024 + 0x60..1024 + 0x64].copy_from_slice(&(incompat | 0x0004).to_le_bytes());
        fs::write(&dirty, raw).unwrap();
    }
    assert!(matches!(
        export_ext4_home_archive(&dirty, &export_req, &mut Vec::new()).unwrap_err(),
        HomeArchiveError::DirtyExt4Journal(_)
    ));

    // 3. Symlinked canonical session dir on Session export -> SessionValidation.
    let symlink_dir = work.path().join("symlink-src");
    fs::create_dir_all(symlink_dir.join(".claude/projects")).unwrap();
    fs::create_dir_all(symlink_dir.join("workspace")).unwrap();
    symlink(
        "../../workspace",
        symlink_dir.join(".claude/projects/-home-user-workspace"),
    )
    .unwrap();
    let symlink_img = work.path().join("symlink.ext4");
    build_ext4_image(&symlink_dir, &symlink_img, logical_size, owner());
    let mut sess_req = export_req.clone();
    sess_req.backup_kind = HomeBackupKind::Session;
    sess_req.selected_session = Some(SessionSource::ClaudeCode(CLAUDE_ID.to_owned()));
    assert!(matches!(
        export_ext4_home_archive(&symlink_img, &sess_req, &mut Vec::new()).unwrap_err(),
        HomeArchiveError::SessionValidation(_)
    ));

    // 4. Non-empty Antigravity rollback -journal on Session export -> SessionValidation.
    let journal_dir = work.path().join("journal-src");
    create_antigravity_wal_db(&journal_dir, AGY_ID);
    write_file(
        &journal_dir,
        &format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db-journal"),
        b"non-empty-rollback-journal",
    );
    let journal_img = work.path().join("journal.ext4");
    build_ext4_image(&journal_dir, &journal_img, logical_size, owner());
    sess_req.selected_session = Some(SessionSource::Antigravity(AGY_ID.to_owned()));
    assert!(matches!(
        export_ext4_home_archive(&journal_img, &sess_req, &mut Vec::new()).unwrap_err(),
        HomeArchiveError::SessionValidation(_)
    ));

    // Export one valid archive to test import failure cases.
    let mut valid = Vec::new();
    let exported = export_ext4_home_archive(&base_img, &export_req, &mut valid).unwrap();
    let base_import = HomeImportRequest {
        expected_source_run_id: run_id_a(),
        expected_image_size_bytes: logical_size,
        limits: HomeImportLimits::default(),
    };

    let assert_rejected = |label: &str,
                           bytes: &[u8],
                           req: &HomeImportRequest,
                           pred: fn(&HomeArchiveError) -> bool| {
        let target = targets.join(format!("{label}.ext4"));
        let err = import_home_archive_to_ext4_image(Cursor::new(bytes), &target, req).unwrap_err();
        assert!(pred(&err), "{label}: unexpected error {err:?}");
        assert!(!target.exists(), "{label}: target must remain absent");
        assert_eq!(
            fs::read_dir(&targets).unwrap().count(),
            0,
            "{label}: temp files leaked in target dir"
        );
    };

    // 5. Wrong sourceRunId -> SourceRunMismatch.
    let mut wrong_run = base_import.clone();
    wrong_run.expected_source_run_id = run_id_b();
    assert_rejected("wrong-run", &valid, &wrong_run, |e| {
        matches!(e, HomeArchiveError::SourceRunMismatch { .. })
    });

    // 6. Wrong expected image size -> ImageSizeMismatch.
    let mut wrong_size = base_import.clone();
    wrong_size.expected_image_size_bytes = 32 * 1024 * 1024;
    assert_rejected("wrong-size", &valid, &wrong_size, |e| {
        matches!(e, HomeArchiveError::ImageSizeMismatch { .. })
    });

    // 7. Trailing zstd frame -> CorruptArchive.
    let mut trailing = valid.clone();
    trailing.extend_from_slice(&zstd::stream::encode_all(Cursor::new(b"junk"), 1).unwrap());
    assert_rejected("trailing-frame", &trailing, &base_import, |e| {
        matches!(e, HomeArchiveError::CorruptArchive(_))
    });

    // 8. Compressed limit exceeded -> LimitExceeded.
    let mut tight_limit = base_import.clone();
    tight_limit.limits.max_compressed_bytes = 16;
    assert_rejected("compressed-limit", &valid, &tight_limit, |e| {
        matches!(e, HomeArchiveError::LimitExceeded(_))
    });

    // 9. Stored bytes limit exceeded -> LimitExceeded.
    let mut tight_stored = base_import.clone();
    tight_stored.limits.max_stored_bytes = 64;
    assert_rejected("stored-limit", &valid, &tight_stored, |e| {
        matches!(e, HomeArchiveError::LimitExceeded(_))
    });

    // 10. Incompatible archiveVersion -> IncompatibleArchive.
    let mut bad_ver_hdr = exported.header.clone();
    bad_ver_hdr.archive_version = 99;
    let bad_ver_archive = build_header_only_archive(&bad_ver_hdr);
    assert_rejected("bad-version", &bad_ver_archive, &base_import, |e| {
        matches!(e, HomeArchiveError::IncompatibleArchive(_))
    });

    // 11. Tampered imageSha256 in header -> CorruptArchive.
    let mut raw_tar = zstd::stream::decode_all(Cursor::new(&valid)).unwrap();
    let sha_bytes = exported.header.image_sha256.as_bytes();
    let pos = raw_tar
        .windows(sha_bytes.len())
        .position(|w| w == sha_bytes)
        .unwrap();
    raw_tar[pos] = if raw_tar[pos] == b'0' { b'1' } else { b'0' };
    let bad_sha = zstd::stream::encode_all(Cursor::new(raw_tar), 3).unwrap();
    assert_rejected("tampered-sha", &bad_sha, &base_import, |e| {
        matches!(e, HomeArchiveError::CorruptArchive(_))
    });

    // 12. Padded ext4 image (trailing bytes beyond superblock geometry) -> CorruptExt4.
    let padded_img = work.path().join("padded.ext4");
    fs::copy(&base_img, &padded_img).unwrap();
    {
        let mut f = OpenOptions::new().append(true).open(&padded_img).unwrap();
        f.write_all(&[0u8; 4096]).unwrap();
    }
    assert!(matches!(
        export_ext4_home_archive(&padded_img, &export_req, &mut Vec::new()).unwrap_err(),
        HomeArchiveError::CorruptExt4(_)
    ));

    // 13. Corrupt ext4 group descriptor (valid superblock) during session export -> CorruptExt4
    // (must not silently misclassify debugfs stderr error as "file absent").
    let corrupt_gd = work.path().join("corrupt-gd.ext4");
    fs::copy(&journal_img, &corrupt_gd).unwrap();
    {
        let mut f = OpenOptions::new()
            .read(true)
            .write(true)
            .open(&corrupt_gd)
            .unwrap();
        f.seek(SeekFrom::Start(4096)).unwrap();
        f.write_all(&[0xFFu8; 64]).unwrap();
    }
    sess_req.selected_session = Some(SessionSource::Antigravity(AGY_ID.to_owned()));
    assert!(matches!(
        export_ext4_home_archive(&corrupt_gd, &sess_req, &mut Vec::new()).unwrap_err(),
        HomeArchiveError::CorruptExt4(_)
    ));

    // 14. Oversized PAX XHeader (> MAX_HOME_ARCHIVE_PAX_BYTES) before Entry #1 -> CorruptArchive
    // without attempting to allocate the declared size.
    let oversized_pax = build_header_plus_giant_pax_archive(&exported.header);
    assert_rejected("oversized-pax", &oversized_pax, &base_import, |e| {
        matches!(e, HomeArchiveError::CorruptArchive(_))
    });

    // 15. Unexpected trailing PAX header replacing the 2-block zero trailer -> CorruptArchive.
    let mut raw_tar_with_extra = zstd::stream::decode_all(Cursor::new(&valid)).unwrap();
    let trailer_start = raw_tar_with_extra.len() - 1024;
    let mut fake_pax = tar::Header::new_ustar();
    fake_pax.set_entry_type(tar::EntryType::XHeader);
    fake_pax.set_path("pax").unwrap();
    fake_pax.set_size(1024 * 1024 * 1024);
    fake_pax.set_cksum();
    raw_tar_with_extra[trailer_start..trailer_start + 512].copy_from_slice(fake_pax.as_bytes());
    let extra_entry_archive = zstd::stream::encode_all(Cursor::new(raw_tar_with_extra), 3).unwrap();
    assert_rejected(
        "trailing-pax-entry",
        &extra_entry_archive,
        &base_import,
        |e| matches!(e, HomeArchiveError::CorruptArchive(_)),
    );

    // 16. Default import limits permit 16 GiB logical/stored images plus tar framing headroom.
    let defaults = HomeImportLimits::default();
    assert_eq!(defaults.max_logical_bytes, DEFAULT_MAX_LOGICAL_BYTES);
    assert_eq!(defaults.max_stored_bytes, DEFAULT_MAX_LOGICAL_BYTES);
    assert!(defaults.max_decompressed_bytes > DEFAULT_MAX_LOGICAL_BYTES);

    // 17. Ambiguous Codex rollouts in ext4 fail closed with SessionValidation.
    let dup_codex_dir = work.path().join("dup-codex");
    write_file(
        &dup_codex_dir,
        &format!(".codex/sessions/2026/12/14/rollout-2026-12-14T10-00-00-{CODEX_PLAIN_ID}.jsonl"),
        &codex_jsonl(CODEX_PLAIN_ID),
    );
    write_file(
        &dup_codex_dir,
        &format!(".codex/sessions/2026/12/15/rollout-2026-12-15T10-00-00-{CODEX_PLAIN_ID}.jsonl"),
        &codex_jsonl(CODEX_PLAIN_ID),
    );
    let dup_codex_img = work.path().join("dup-codex.ext4");
    build_ext4_image(&dup_codex_dir, &dup_codex_img, logical_size, owner());
    sess_req.selected_session = Some(SessionSource::Codex(CODEX_PLAIN_ID.to_owned()));
    assert!(matches!(
        export_ext4_home_archive(&dup_codex_img, &sess_req, &mut Vec::new()).unwrap_err(),
        HomeArchiveError::SessionValidation(_)
    ));

    // 18. PAX `size` extension accepted when matching ustar payload size and rejected on mismatch.
    let raw_valid = zstd::stream::decode_all(Cursor::new(&valid)).unwrap();
    let header_blocks = 512
        + serde_json::to_vec(&exported.header)
            .unwrap()
            .len()
            .div_ceil(512)
            * 512;
    let pax_hdr = tar::Header::from_byte_slice(&raw_valid[header_blocks..header_blocks + 512]);
    let pax_len = pax_hdr.entry_size().unwrap() as usize;
    let pax_blocks = 512 + pax_len.div_ceil(512) * 512;
    let img_start = header_blocks + pax_blocks;
    let img_hdr = tar::Header::from_byte_slice(&raw_valid[img_start..img_start + 512]);
    let img_payload_size = img_hdr.entry_size().unwrap();
    let img_tail = &raw_valid[img_start..];

    let rebuild_with_pax_size = |pax_size_val: u64| -> Vec<u8> {
        let mut tar_buf = Vec::new();
        tar_buf.extend_from_slice(&raw_valid[..header_blocks]);
        let real_str = exported.header.logical_image_size_bytes.to_string();
        let size_str = pax_size_val.to_string();
        {
            let mut pax_builder = tar::Builder::new(&mut tar_buf);
            pax_builder
                .append_pax_extensions([
                    ("GNU.sparse.major", b"1".as_slice()),
                    ("GNU.sparse.minor", b"0".as_slice()),
                    ("GNU.sparse.realsize", real_str.as_bytes()),
                    ("GNU.sparse.name", HOME_ARCHIVE_IMAGE_ENTRY.as_bytes()),
                    ("size", size_str.as_bytes()),
                ])
                .unwrap();
        }
        // Strip the zero trailer written by `pax_builder::drop`, then append original image entry + trailer.
        tar_buf.truncate(tar_buf.len() - 1024);
        tar_buf.extend_from_slice(img_tail);
        zstd::stream::encode_all(Cursor::new(tar_buf), 3).unwrap()
    };

    let matching_pax_size = rebuild_with_pax_size(img_payload_size);
    let ok_target = targets.join("pax-size-ok.ext4");
    let ok_hdr = import_home_archive_to_ext4_image(
        Cursor::new(&matching_pax_size),
        &ok_target,
        &base_import,
    )
    .unwrap();
    assert_eq!(ok_hdr, exported.header);
    fs::remove_file(&ok_target).unwrap();

    let mismatch_pax_size = rebuild_with_pax_size(img_payload_size + 512);
    assert_rejected("pax-size-mismatch", &mismatch_pax_size, &base_import, |e| {
        matches!(e, HomeArchiveError::CorruptArchive(_))
    });
}

fn build_header_plus_giant_pax_archive(header: &HomeArchiveHeader) -> Vec<u8> {
    let mut tar_buf = Vec::new();
    {
        let mut builder = tar::Builder::new(&mut tar_buf);
        let bytes = serde_json::to_vec(header).unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(HOME_ARCHIVE_HEADER_ENTRY).unwrap();
        h.set_mode(0o444);
        h.set_uid(0);
        h.set_gid(0);
        h.set_mtime(0);
        h.set_size(bytes.len() as u64);
        h.set_cksum();
        builder.append(&h, bytes.as_slice()).unwrap();
    }
    // Truncate tar::Builder's zero trailer and splice a crafted 1 GiB XHeader directly.
    tar_buf.truncate(tar_buf.len() - 1024);
    let mut giant_pax = tar::Header::new_ustar();
    giant_pax.set_entry_type(tar::EntryType::XHeader);
    giant_pax.set_path("PaxHeader/home.ext4").unwrap();
    giant_pax.set_size(1024 * 1024 * 1024);
    giant_pax.set_cksum();
    tar_buf.extend_from_slice(giant_pax.as_bytes());
    zstd::stream::encode_all(Cursor::new(tar_buf), 3).unwrap()
}

fn build_header_only_archive(header: &HomeArchiveHeader) -> Vec<u8> {
    let mut tar_buf = Vec::new();
    {
        let mut builder = tar::Builder::new(&mut tar_buf);
        let bytes = serde_json::to_vec(header).unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(HOME_ARCHIVE_HEADER_ENTRY).unwrap();
        h.set_mode(0o444);
        h.set_uid(0);
        h.set_gid(0);
        h.set_mtime(0);
        h.set_size(bytes.len() as u64);
        h.set_cksum();
        builder.append(&h, bytes.as_slice()).unwrap();
        builder.finish().unwrap();
    }
    zstd::stream::encode_all(Cursor::new(tar_buf), 3).unwrap()
}
