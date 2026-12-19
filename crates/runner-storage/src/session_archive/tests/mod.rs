use std::fs::{self, File};
use std::io::{Cursor, Seek, SeekFrom, Write};
use std::os::unix::fs::{MetadataExt, symlink};
use std::path::{Path, PathBuf};
use std::process::Command;

use ext4_view::Ext4;
use guest_contracts::home_mount::HOME_DEFAULTS;
use guest_contracts::session_source::SessionSource;
use rusqlite::Connection;
use serde_json::json;

use super::{
    ArchiveEncoding, HomeOwnerPolicy, MAX_SESSION_ARCHIVE_PAX_BYTES, SessionArchiveError,
    SessionArchiveLimits, SessionExportRequest, SessionImportRequest, export_ext4_session_archive,
    import_session_archive_to_ext4_image, pack_extracted_session_archive,
};

const CLAUDE_ID: &str = "claude-session-01";
const CODEX_PLAIN_ID: &str = "cf2018b1-3f81-43fe-911f-0599b57bfec9";
const CODEX_ZST_ID: &str = "8b1866dc-afc8-46b6-a718-a897379857f7";
const CODEX_ROLLOUT_ID: &str = "11223344-5566-4777-8888-99aabbccddee";
const PI_ID: &str = "pi-native-01";
const AGY_ID: &str = "7f418352-a309-4c5f-b444-16c23b890211";
const STAMP: &str = "2026-12-18T10:00:00.000Z";

fn owner() -> HomeOwnerPolicy {
    HomeOwnerPolicy::current_process()
}

fn write_file(root: &Path, rel: &str, bytes: &[u8]) -> PathBuf {
    let p = root.join(rel);
    if let Some(parent) = p.parent() {
        fs::create_dir_all(parent).unwrap();
    }
    fs::write(&p, bytes).unwrap();
    p
}

fn build_ext4_image(src_dir: &Path, img_path: &Path, size_bytes: u64, owner: HomeOwnerPolicy) {
    let f = File::create(img_path).unwrap();
    f.set_len(size_bytes).unwrap();
    drop(f);
    let ext_opts = format!(
        "lazy_journal_init=1,root_owner={}:{},no_copy_xattrs",
        owner.uid, owner.gid
    );
    let out = Command::new("mkfs.ext4")
        .args(["-F", "-q", "-d"])
        .arg(src_dir)
        .args(["-E", &ext_opts, "--"])
        .arg(img_path)
        .output()
        .expect("mkfs.ext4 must be installed");
    assert!(
        out.status.success(),
        "mkfs.ext4 failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
}

fn assert_e2fsck_clean(img_path: &Path) {
    let out = Command::new("e2fsck")
        .args(["-f", "-n", "--"])
        .arg(img_path)
        .output()
        .expect("e2fsck must be installed");
    assert!(
        out.status.success(),
        "e2fsck -f -n failed on {}:\nstdout: {}\nstderr: {}",
        img_path.display(),
        String::from_utf8_lossy(&out.stdout),
        String::from_utf8_lossy(&out.stderr)
    );
}

fn ext4_read_optional(img_path: &Path, abs_in_fs: &str) -> Option<Vec<u8>> {
    let fs = Ext4::load_from_path(img_path).unwrap();
    match fs.read(abs_in_fs) {
        Ok(bytes) => Some(bytes),
        Err(ext4_view::Ext4Error::NotFound) => None,
        Err(err) => panic!("unexpected ext4 read error for {abs_in_fs}: {err}"),
    }
}

fn codex_rollout_bytes(thread_id: &str) -> Vec<u8> {
    let header = json!({
        "timestamp": STAMP,
        "type": "session_meta",
        "payload": {
            "id": thread_id,
            "timestamp": STAMP,
            "cwd": "/home/user/workspace",
            "originator": "codex_cli_rs",
            "cli_version": "0.178.0"
        }
    });
    let msg = json!({
        "timestamp": STAMP,
        "type": "response_item",
        "payload": {
            "type": "message",
            "id": null,
            "role": "user",
            "content": [{"type": "input_text", "text": "hello from codex"}]
        }
    });
    format!("{header}\n{msg}\n").into_bytes()
}

fn populate_all_four_cli_sessions(root: &Path) -> (Vec<SessionSource>, Connection) {
    // 1. Claude Code
    let claude_jsonl = format!(
        "{}\n{}\n",
        json!({"type": "file-history-snapshot"}),
        json!({"type": "user", "sessionId": CLAUDE_ID, "message": {"role": "user", "content": "hello claude"}})
    );
    write_file(
        root,
        &format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"),
        claude_jsonl.as_bytes(),
    );

    // 2a. Codex uncompressed rollout
    let codex_plain = codex_rollout_bytes(CODEX_PLAIN_ID);
    let plain_nodash = CODEX_PLAIN_ID.replace('-', "");
    write_file(
        root,
        &format!(".codex/sessions/2026/12/18/rollout-2026-12-18T10-00-00-{plain_nodash}.jsonl"),
        &codex_plain,
    );

    // 2b. Codex zstd-compressed reverted rollout (leaf > 100 bytes exercises PAX `path`)
    let codex_zst_plain = codex_rollout_bytes(CODEX_ZST_ID);
    let codex_zst = zstd::stream::encode_all(Cursor::new(&codex_zst_plain), 1).unwrap();
    let zst_nodash = CODEX_ZST_ID.replace('-', "");
    let rollout_nodash = CODEX_ROLLOUT_ID.replace('-', "");
    write_file(
        root,
        &format!(
            ".codex/sessions/2026/12/18/rollout-2026-12-18T10-05-00-{zst_nodash}_{rollout_nodash}.jsonl.zst"
        ),
        &codex_zst,
    );

    // 3. Pi v3 session with >100-byte leaf filename (exercises PAX `path`) and leading BOM/blank line
    let long_pi_leaf = format!("2026-12-18T10-00-00-000Z_{}_{PI_ID}.jsonl", "a".repeat(90));
    let pi_rel = format!(".pi/agent/sessions/--home-user-workspace--/{long_pi_leaf}");
    let pi_jsonl = format!(
        "\u{feff}\n{}\n{}\n",
        json!({"type": "session", "id": PI_ID, "version": 3, "cwd": "/home/user/workspace"}),
        json!({"type": "message", "id": "m1", "parentId": null, "message": {"role": "user", "content": "hello pi"}})
    );
    write_file(root, &pi_rel, pi_jsonl.as_bytes());

    // 4. Antigravity SQLite database with active WAL frames (keep connection open so SQLite
    // does not auto-checkpoint and delete the `-wal` sidecar before `build_ext4_image` runs).
    let db_path = root.join(format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db"));
    fs::create_dir_all(db_path.parent().unwrap()).unwrap();
    let agy_conn = Connection::open(&db_path).unwrap();
    agy_conn
        .execute_batch(
            "PRAGMA journal_mode=WAL;
             PRAGMA wal_autocheckpoint=0;
             CREATE TABLE events(id INTEGER PRIMARY KEY, body TEXT);
             INSERT INTO events(body) VALUES ('wal-only-committed-row');",
        )
        .unwrap();
    assert!(
        root.join(format!(
            ".gemini/antigravity-cli/conversations/{AGY_ID}.db-wal"
        ))
        .metadata()
        .unwrap()
        .len()
            > 32
    );

    // Unrelated user file that must not appear in restored Homes
    write_file(
        root,
        "workspace/unrelated.txt",
        b"do not include in session archive",
    );

    (
        vec![
            SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
            SessionSource::Codex(CODEX_PLAIN_ID.to_owned()),
            SessionSource::Codex(CODEX_ZST_ID.to_owned()),
            SessionSource::Pi {
                id: PI_ID.to_owned(),
                file: PathBuf::from(format!("/home/user/{pi_rel}")),
            },
            SessionSource::Antigravity(AGY_ID.to_owned()),
        ],
        agy_conn,
    )
}

fn assert_cold_home_defaults(img_path: &Path) {
    let fs = Ext4::load_from_path(img_path).unwrap();
    for (name, expected_bytes) in HOME_DEFAULTS {
        let abs_default = format!("/{name}");
        assert_eq!(
            fs.read(abs_default.as_str()).unwrap().as_slice(),
            expected_bytes,
            "restored home must include default {abs_default}"
        );
        let meta = fs.symlink_metadata(abs_default.as_str()).unwrap();
        assert_eq!(meta.mode(), 0o644, "expected 0644 on {abs_default}");
    }
    let ws_meta = fs.symlink_metadata("/workspace").unwrap();
    assert!(ws_meta.is_dir());
    assert_eq!(ws_meta.mode(), 0o755);
    assert!(ext4_read_optional(img_path, "/workspace/unrelated.txt").is_none());
}

#[test]
fn session_archive_round_trips_all_four_clis_across_disk_sizes_and_encodings() {
    let work = tempfile::tempdir().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let src_dir = work.path().join("src");
    let (sessions, _agy_conn) = populate_all_four_cli_sessions(&src_dir);

    // Stamp Claude session with a deterministic mtime and verify it survives ext4 -> tar.zst -> ext4.
    let claude_src = src_dir.join(format!(
        ".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"
    ));
    let expected_mtime_secs = 1_700_000_000i64;
    let expected_mtime =
        std::time::UNIX_EPOCH + std::time::Duration::from_secs(expected_mtime_secs as u64);
    File::options()
        .write(true)
        .open(&claude_src)
        .unwrap()
        .set_modified(expected_mtime)
        .unwrap();

    // Source ext4 is 32 MiB; restore into a DIFFERENT 64 MiB target ext4 to prove disk-size independence.
    let source_size = 32 * 1024 * 1024;
    let target_size = 64 * 1024 * 1024;
    let src_img = work.path().join("source-32m.ext4");
    build_ext4_image(&src_dir, &src_img, source_size, owner());

    for (idx, session) in sessions.iter().enumerate() {
        let mut archive = Vec::new();
        let exported = export_ext4_session_archive(
            &src_img,
            &SessionExportRequest {
                selected_session: session.clone(),
                encoding: ArchiveEncoding::default(),
                scratch_dir: scratch.clone(),
            },
            &mut archive,
        )
        .unwrap();

        assert_eq!(exported.compressed_bytes, archive.len() as u64);
        if exported.relative_path.ends_with(".jsonl.zst") {
            assert!(exported.decoded_bytes > exported.stored_bytes);
        } else {
            assert_eq!(exported.decoded_bytes, exported.stored_bytes);
        }

        if matches!(session, SessionSource::Pi { .. }) {
            // Verify PAX-path fallback ustar header uses a clean `"session"` path with zeroed prefix.
            let raw_tar = zstd::stream::decode_all(Cursor::new(&archive)).unwrap();
            let pax_hdr = tar::Header::from_byte_slice(&raw_tar[..512]);
            assert_eq!(pax_hdr.entry_type(), tar::EntryType::XHeader);
            let pax_blocks = (pax_hdr.entry_size().unwrap() as usize).div_ceil(512);
            let entry_offset = (1 + pax_blocks) * 512;
            let entry_hdr =
                tar::Header::from_byte_slice(&raw_tar[entry_offset..entry_offset + 512]);
            assert_eq!(entry_hdr.entry_type(), tar::EntryType::Regular);
            assert_eq!(entry_hdr.path_bytes().as_ref(), b"session");
        }

        let restored = work.path().join(format!("restored-64m-{idx}.ext4"));
        let imported = import_session_archive_to_ext4_image(
            Cursor::new(&archive),
            &restored,
            &SessionImportRequest {
                target_image_size_bytes: target_size,
                owner_policy: owner(),
                limits: SessionArchiveLimits::default(),
                scratch_dir: scratch.clone(),
            },
        )
        .unwrap();

        assert!(imported.source == *session);
        assert_eq!(imported.relative_path, exported.relative_path);
        assert_eq!(imported.stored_bytes, exported.stored_bytes);
        assert_eq!(imported.decoded_bytes, exported.decoded_bytes);
        assert_eq!(imported.session_sha256, exported.session_sha256);
        assert_eq!(imported.logical_image_size_bytes, target_size);
        assert_eq!(restored.metadata().unwrap().len(), target_size);
        assert_e2fsck_clean(&restored);
        assert_cold_home_defaults(&restored);

        let abs_session = format!("/{}", imported.relative_path);
        let restored_bytes = ext4_read_optional(&restored, &abs_session)
            .expect("restored session file must exist in ext4");
        assert_eq!(restored_bytes.len() as u64, imported.stored_bytes);

        if matches!(session, SessionSource::ClaudeCode(_)) {
            let fs = Ext4::load_from_path(&restored).unwrap();
            let meta = fs.symlink_metadata(abs_session.as_str()).unwrap();
            assert_eq!(meta.modified().seconds(), expected_mtime_secs);
        }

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
            assert!(ext4_read_optional(&restored, &format!("{abs_session}-wal")).is_none());
        }
    }

    // Verify encoding independence across zstd levels/workers via `pack_extracted_session_archive`.
    let mut fast_archive = Vec::new();
    let fast_exp = pack_extracted_session_archive(
        &src_dir,
        &SessionExportRequest {
            selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
            encoding: ArchiveEncoding {
                zstd_level: 1,
                zstd_workers: 1,
            },
            scratch_dir: scratch.clone(),
        },
        &mut fast_archive,
    )
    .unwrap();

    let mut dense_archive = Vec::new();
    let dense_exp = pack_extracted_session_archive(
        &src_dir,
        &SessionExportRequest {
            selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
            encoding: ArchiveEncoding {
                zstd_level: 9,
                zstd_workers: 2,
            },
            scratch_dir: scratch.clone(),
        },
        &mut dense_archive,
    )
    .unwrap();
    assert_eq!(fast_exp.session_sha256, dense_exp.session_sha256);

    let dir_restored_a = work.path().join("dir-restored-a.ext4");
    let dir_restored_b = work.path().join("dir-restored-b.ext4");
    let target_48m = 48 * 1024 * 1024;
    let imp_a = import_session_archive_to_ext4_image(
        Cursor::new(&fast_archive),
        &dir_restored_a,
        &SessionImportRequest {
            target_image_size_bytes: target_48m,
            owner_policy: owner(),
            limits: SessionArchiveLimits::default(),
            scratch_dir: scratch.clone(),
        },
    )
    .unwrap();
    let imp_b = import_session_archive_to_ext4_image(
        Cursor::new(&dense_archive),
        &dir_restored_b,
        &SessionImportRequest {
            target_image_size_bytes: target_48m,
            owner_policy: owner(),
            limits: SessionArchiveLimits::default(),
            scratch_dir: scratch.clone(),
        },
    )
    .unwrap();
    assert_eq!(imp_a, imp_b);
    assert_e2fsck_clean(&dir_restored_a);
    assert_cold_home_defaults(&dir_restored_a);

    // Leading-dash image filenames must be handled safely by both `ext4-view` and `mkfs.ext4 --`.
    let dash_src_img = work.path().join("-dash-source.ext4");
    build_ext4_image(&src_dir, &dash_src_img, source_size, owner());
    let mut dash_archive = Vec::new();
    let dash_exp = export_ext4_session_archive(
        &dash_src_img,
        &SessionExportRequest {
            selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
            encoding: ArchiveEncoding::default(),
            scratch_dir: scratch.clone(),
        },
        &mut dash_archive,
    )
    .unwrap();
    let dash_restored = work.path().join("-dash-restored.ext4");
    let dash_imp = import_session_archive_to_ext4_image(
        Cursor::new(&dash_archive),
        &dash_restored,
        &SessionImportRequest {
            target_image_size_bytes: target_48m,
            owner_policy: owner(),
            limits: SessionArchiveLimits::default(),
            scratch_dir: scratch,
        },
    )
    .unwrap();
    assert_eq!(dash_imp.session_sha256, dash_exp.session_sha256);
    assert_e2fsck_clean(&dash_restored);
}

#[test]
fn preserves_70_mib_session_intact_without_pruning() {
    let work = tempfile::tempdir().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let src_dir = work.path().join("src");
    let session_rel = format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl");
    let line = format!(
        "{}\n",
        json!({
            "type": "user",
            "sessionId": CLAUDE_ID,
            "message": {"role": "user", "content": "x".repeat(4000)}
        })
    );
    let target_session_bytes = 70 * 1024 * 1024;
    let session_path = src_dir.join(&session_rel);
    fs::create_dir_all(session_path.parent().unwrap()).unwrap();
    {
        let mut f = File::create(&session_path).unwrap();
        let mut written = 0usize;
        while written < target_session_bytes {
            f.write_all(line.as_bytes()).unwrap();
            written += line.len();
        }
    }
    let actual_session_len = session_path.metadata().unwrap().len();
    assert!(actual_session_len >= target_session_bytes as u64);

    let src_img = work.path().join("home-100m.ext4");
    build_ext4_image(&src_dir, &src_img, 100 * 1024 * 1024, owner());

    let mut archive = Vec::new();
    let exported = export_ext4_session_archive(
        &src_img,
        &SessionExportRequest {
            selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
            encoding: ArchiveEncoding::default(),
            scratch_dir: scratch.clone(),
        },
        &mut archive,
    )
    .unwrap();
    assert_eq!(exported.stored_bytes, actual_session_len);
    assert_eq!(exported.decoded_bytes, actual_session_len);
    assert!(exported.compressed_bytes < 5 * 1024 * 1024);

    let restored = work.path().join("home-128m.ext4");
    let imported = import_session_archive_to_ext4_image(
        Cursor::new(&archive),
        &restored,
        &SessionImportRequest {
            target_image_size_bytes: 128 * 1024 * 1024,
            owner_policy: owner(),
            limits: SessionArchiveLimits::default(),
            scratch_dir: scratch,
        },
    )
    .unwrap();
    assert_eq!(imported.stored_bytes, actual_session_len);
    assert_eq!(imported.session_sha256, exported.session_sha256);
    assert_e2fsck_clean(&restored);
    assert!(restored.metadata().unwrap().blocks() * 512 < 110 * 1024 * 1024);
}

fn build_custom_tar_zst(build_fn: impl FnOnce(&mut tar::Builder<Vec<u8>>)) -> Vec<u8> {
    let mut builder = tar::Builder::new(Vec::new());
    build_fn(&mut builder);
    let raw_tar = builder.into_inner().unwrap();
    zstd::stream::encode_all(Cursor::new(&raw_tar), 1).unwrap()
}

#[test]
fn rejects_corrupt_dirty_ext4_and_adversarial_archives_with_zero_leftovers() {
    let work = tempfile::tempdir().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let src_dir = work.path().join("src");
    let claude_rel = format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl");
    let claude_body = format!(
        "{}\n",
        json!({"type": "user", "sessionId": CLAUDE_ID, "message": {"role": "user", "content": "ok"}})
    );
    write_file(&src_dir, &claude_rel, claude_body.as_bytes());
    let base_img = work.path().join("base.ext4");
    let size = 32 * 1024 * 1024;
    build_ext4_image(&src_dir, &base_img, size, owner());

    let export_req = SessionExportRequest {
        selected_session: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
        encoding: ArchiveEncoding::default(),
        scratch_dir: scratch.clone(),
    };

    // 1. Corrupt ext4 superblock checksum (verified by `ext4-view`)
    let bad_csum = work.path().join("bad-csum.ext4");
    fs::copy(&base_img, &bad_csum).unwrap();
    {
        let mut f = File::options().write(true).open(&bad_csum).unwrap();
        f.seek(SeekFrom::Start(1024 + 0x3FC)).unwrap();
        f.write_all(&[0xDE, 0xAD, 0xBE, 0xEF]).unwrap();
    }
    assert!(matches!(
        export_ext4_session_archive(&bad_csum, &export_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::CorruptExt4(_)
    ));

    // 2. Dirty ext4 journal (INCOMPAT_RECOVER bit 0x0004)
    let dirty = work.path().join("dirty.ext4");
    fs::copy(&base_img, &dirty).unwrap();
    {
        let mut f = File::options().read(true).write(true).open(&dirty).unwrap();
        let mut sb = [0u8; 1024];
        std::io::Read::read_exact(
            &mut {
                f.seek(SeekFrom::Start(1024)).unwrap();
                &f
            },
            &mut sb,
        )
        .unwrap();
        let incompat = u32::from_le_bytes(sb[0x60..0x64].try_into().unwrap()) | 0x0004;
        sb[0x60..0x64].copy_from_slice(&incompat.to_le_bytes());
        f.seek(SeekFrom::Start(1024)).unwrap();
        f.write_all(&sb).unwrap();
    }
    assert!(matches!(
        export_ext4_session_archive(&dirty, &export_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::DirtyExt4Journal(_)
    ));

    // 3. Padded ext4 (geometry != file length)
    let padded_img = work.path().join("padded.ext4");
    fs::copy(&base_img, &padded_img).unwrap();
    File::options()
        .write(true)
        .open(&padded_img)
        .unwrap()
        .set_len(size + 4096)
        .unwrap();
    assert!(matches!(
        export_ext4_session_archive(&padded_img, &export_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::CorruptExt4(_)
    ));

    // 4. Symlink session file and non-directory ancestor inside ext4 rejected
    let symlink_src = work.path().join("symlink-src");
    write_file(&symlink_src, "target.jsonl", claude_body.as_bytes());
    let link_path = symlink_src.join(&claude_rel);
    fs::create_dir_all(link_path.parent().unwrap()).unwrap();
    symlink("/target.jsonl", &link_path).unwrap();
    let symlink_img = work.path().join("symlink.ext4");
    build_ext4_image(&symlink_src, &symlink_img, size, owner());
    assert!(matches!(
        export_ext4_session_archive(&symlink_img, &export_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::SessionValidation(_)
    ));

    let fake_dir_src = work.path().join("fake-dir-src");
    write_file(&fake_dir_src, ".claude", b"not-a-directory");
    let fake_dir_img = work.path().join("fake-dir.ext4");
    build_ext4_image(&fake_dir_src, &fake_dir_img, size, owner());
    assert!(matches!(
        export_ext4_session_archive(&fake_dir_img, &export_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::SessionValidation(_)
    ));

    // 5. Pending Antigravity rollback journal rejected
    let journal_src = work.path().join("journal-src");
    let agy_db = journal_src.join(format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db"));
    fs::create_dir_all(agy_db.parent().unwrap()).unwrap();
    Connection::open(&agy_db)
        .unwrap()
        .execute_batch("CREATE TABLE t(x INT); INSERT INTO t VALUES (1);")
        .unwrap();
    write_file(
        &journal_src,
        &format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db-journal"),
        b"pending-rollback",
    );
    let journal_img = work.path().join("journal.ext4");
    build_ext4_image(&journal_src, &journal_img, size, owner());
    let agy_req = SessionExportRequest {
        selected_session: SessionSource::Antigravity(AGY_ID.to_owned()),
        encoding: ArchiveEncoding::default(),
        scratch_dir: scratch.clone(),
    };
    assert!(matches!(
        export_ext4_session_archive(&journal_img, &agy_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::SessionValidation(_)
    ));

    // 6. Corrupt group descriptor fails closed as CorruptExt4
    let corrupt_gd = work.path().join("corrupt-gd.ext4");
    fs::copy(&base_img, &corrupt_gd).unwrap();
    {
        let mut f = File::options().write(true).open(&corrupt_gd).unwrap();
        f.seek(SeekFrom::Start(4096)).unwrap();
        f.write_all(&[0xFF; 4096]).unwrap();
    }
    assert!(matches!(
        export_ext4_session_archive(&corrupt_gd, &export_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::CorruptExt4(_)
    ));

    // 7. Ambiguous Codex rollouts inside ext4 rejected
    let dup_codex_src = work.path().join("dup-codex");
    let plain_nodash = CODEX_PLAIN_ID.replace('-', "");
    let rollout = codex_rollout_bytes(CODEX_PLAIN_ID);
    write_file(
        &dup_codex_src,
        &format!(".codex/sessions/2026/12/18/rollout-2026-12-18T10-00-00-{plain_nodash}.jsonl"),
        &rollout,
    );
    write_file(
        &dup_codex_src,
        &format!(".codex/sessions/2026/12/18/rollout-2026-12-18T10-01-00-{plain_nodash}.jsonl"),
        &rollout,
    );
    let dup_codex_img = work.path().join("dup-codex.ext4");
    build_ext4_image(&dup_codex_src, &dup_codex_img, size, owner());
    let codex_req = SessionExportRequest {
        selected_session: SessionSource::Codex(CODEX_PLAIN_ID.to_owned()),
        encoding: ArchiveEncoding::default(),
        scratch_dir: scratch.clone(),
    };
    assert!(matches!(
        export_ext4_session_archive(&dup_codex_img, &codex_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::SessionValidation(_)
    ));

    // 7b. Oversized sparse Session file and huge sparse Antigravity rollback journal rejected
    // immediately without expanding sparse holes onto host scratch_dir.
    let sparse_session_src = work.path().join("sparse-session-src");
    let sparse_session_file = sparse_session_src.join(&claude_rel);
    fs::create_dir_all(sparse_session_file.parent().unwrap()).unwrap();
    {
        let f = File::create(&sparse_session_file).unwrap();
        f.set_len(128 * 1024 * 1024).unwrap();
    }
    let sparse_session_img = work.path().join("sparse-session.ext4");
    build_ext4_image(&sparse_session_src, &sparse_session_img, size, owner());
    assert!(matches!(
        export_ext4_session_archive(&sparse_session_img, &export_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::LimitExceeded(_)
    ));
    assert_eq!(fs::read_dir(&scratch).unwrap().count(), 0);

    let sparse_journal_src = work.path().join("sparse-journal-src");
    let sparse_agy_db =
        sparse_journal_src.join(format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db"));
    fs::create_dir_all(sparse_agy_db.parent().unwrap()).unwrap();
    Connection::open(&sparse_agy_db)
        .unwrap()
        .execute_batch("CREATE TABLE t(x INT); INSERT INTO t VALUES (1);")
        .unwrap();
    let sparse_journal_file = sparse_journal_src.join(format!(
        ".gemini/antigravity-cli/conversations/{AGY_ID}.db-journal"
    ));
    File::create(&sparse_journal_file)
        .unwrap()
        .set_len(128 * 1024 * 1024)
        .unwrap();
    let sparse_journal_img = work.path().join("sparse-journal.ext4");
    build_ext4_image(&sparse_journal_src, &sparse_journal_img, size, owner());
    assert!(matches!(
        export_ext4_session_archive(&sparse_journal_img, &agy_req, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::SessionValidation(_)
    ));
    assert_eq!(fs::read_dir(&scratch).unwrap().count(), 0);

    // Build one valid archive for mutation tests.
    let mut valid = Vec::new();
    export_ext4_session_archive(&base_img, &export_req, &mut valid).unwrap();

    let out_dir = work.path().join("out");
    fs::create_dir_all(&out_dir).unwrap();
    let assert_rejects =
        |bytes: Vec<u8>, req: &SessionImportRequest, check: fn(&SessionArchiveError) -> bool| {
            let target = out_dir.join(format!("rejected-{}.ext4", uuid::Uuid::new_v4()));
            let err =
                import_session_archive_to_ext4_image(Cursor::new(bytes), &target, req).unwrap_err();
            assert!(check(&err), "unexpected error variant: {err:?}");
            assert!(!target.exists());
            assert_eq!(fs::read_dir(&out_dir).unwrap().count(), 0);
        };

    let base_import_req = SessionImportRequest {
        target_image_size_bytes: size,
        owner_policy: owner(),
        limits: SessionArchiveLimits::default(),
        scratch_dir: scratch.clone(),
    };

    // 8. Truncated zstd stream
    assert_rejects(valid[..valid.len() / 2].to_vec(), &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // 9. Concatenated second zstd frame
    let mut concat = valid.clone();
    concat.extend_from_slice(&zstd::stream::encode_all(Cursor::new(b"extra"), 1).unwrap());
    assert_rejects(concat, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // 10. Non-canonical / unsupported path (including non-digit Codex month/day)
    let unsupported_path = build_custom_tar_zst(|b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("workspace/note.txt").unwrap();
        h.set_mode(0o600);
        h.set_size(5);
        h.set_cksum();
        b.append(&h, &b"hello"[..]).unwrap();
    });
    assert_rejects(unsupported_path, &base_import_req, |e| {
        matches!(e, SessionArchiveError::SessionValidation(_))
    });

    let non_digit_codex_date = build_custom_tar_zst(|b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(format!(
            ".codex/sessions/2026/0z/1z/rollout-2026-12-18T10-00-00-{plain_nodash}.jsonl"
        ))
        .unwrap();
        h.set_mode(0o600);
        h.set_size(rollout.len() as u64);
        h.set_cksum();
        b.append(&h, rollout.as_slice()).unwrap();
    });
    assert_rejects(non_digit_codex_date, &base_import_req, |e| {
        matches!(e, SessionArchiveError::SessionValidation(_))
    });

    // 11. Path traversal via PAX `path`
    let traversal = build_custom_tar_zst(|b| {
        b.append_pax_extensions([("path", b"../escape.jsonl".as_slice())])
            .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("session").unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(traversal, &base_import_req, |e| {
        matches!(e, SessionArchiveError::SessionValidation(_))
    });

    // 12. Symlink entry in tar rejected
    let symlink_tar = build_custom_tar_zst(|b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Symlink);
        h.set_path(&claude_rel).unwrap();
        h.set_link_name("/etc/passwd").unwrap();
        h.set_size(0);
        h.set_cksum();
        b.append(&h, io_empty()).unwrap();
    });
    assert_rejects(symlink_tar, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // 13. Extra second entry in tar rejected
    let extra_entry = build_custom_tar_zst(|b| {
        let mut h1 = tar::Header::new_ustar();
        h1.set_entry_type(tar::EntryType::Regular);
        h1.set_path(&claude_rel).unwrap();
        h1.set_mode(0o600);
        h1.set_size(claude_body.len() as u64);
        h1.set_cksum();
        b.append(&h1, claude_body.as_bytes()).unwrap();

        let mut h2 = tar::Header::new_ustar();
        h2.set_entry_type(tar::EntryType::Regular);
        h2.set_path("extra.txt").unwrap();
        h2.set_mode(0o600);
        h2.set_size(3);
        h2.set_cksum();
        b.append(&h2, &b"bad"[..]).unwrap();
    });
    assert_rejects(extra_entry, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // 14. Invalid Claude Session payload (mismatched sessionId inside JSONL)
    let bad_session = build_custom_tar_zst(|b| {
        let bad_body = b"{\"type\":\"user\",\"sessionId\":\"wrong-id\"}\n";
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(bad_body.len() as u64);
        h.set_cksum();
        b.append(&h, &bad_body[..]).unwrap();
    });
    assert_rejects(bad_session, &base_import_req, |e| {
        matches!(e, SessionArchiveError::SessionValidation(_))
    });

    // 15. Oversized PAX extended header (> 4 KiB) and chained PAX + GNU long-name bomb rejected
    let huge_pax = build_custom_tar_zst(|b| {
        let big = vec![b'x'; (MAX_SESSION_ARCHIVE_PAX_BYTES + 128) as usize];
        b.append_pax_extensions([("comment", big.as_slice())])
            .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(huge_pax, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    let chained_gnu_longname = build_custom_tar_zst(|b| {
        b.append_pax_extensions([("mtime", b"1700000000".as_slice())])
            .unwrap();
        let mut long_h = tar::Header::new_gnu();
        long_h.set_entry_type(tar::EntryType::GNULongName);
        let mut name_bytes = claude_rel.as_bytes().to_vec();
        name_bytes.push(0);
        long_h.set_size(name_bytes.len() as u64);
        long_h.set_cksum();
        b.append(&long_h, name_bytes.as_slice()).unwrap();

        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("session").unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(chained_gnu_longname, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // Chained XHeader(path) + GNULongName(same path) and XHeader + GNULongLink must be rejected.
    let chained_same_path_longname = build_custom_tar_zst(|b| {
        b.append_pax_extensions([("path", claude_rel.as_bytes())])
            .unwrap();
        let mut long_h = tar::Header::new_gnu();
        long_h.set_entry_type(tar::EntryType::GNULongName);
        let mut name_bytes = claude_rel.as_bytes().to_vec();
        name_bytes.push(0);
        long_h.set_size(name_bytes.len() as u64);
        long_h.set_cksum();
        b.append(&long_h, name_bytes.as_slice()).unwrap();

        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("session").unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(chained_same_path_longname, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    let chained_gnu_longlink = build_custom_tar_zst(|b| {
        b.append_pax_extensions([("mtime", b"1700000000".as_slice())])
            .unwrap();
        let mut link_h = tar::Header::new_gnu();
        link_h.set_entry_type(tar::EntryType::GNULongLink);
        let link_bytes = b"/etc/passwd\0";
        link_h.set_size(link_bytes.len() as u64);
        link_h.set_cksum();
        b.append(&link_h, &link_bytes[..]).unwrap();

        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(chained_gnu_longlink, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // Non-ustar (GNU) regular header and regular header with linkname must be rejected.
    let gnu_regular = build_custom_tar_zst(|b| {
        let mut h = tar::Header::new_gnu();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(gnu_regular, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    let regular_with_linkname = build_custom_tar_zst(|b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_link_name("ignored-link").unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(regular_with_linkname, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // Valid POSIX PAX `size` override with ustar octal size `0` must be accepted cleanly.
    let pax_size_zero_ustar = build_custom_tar_zst(|b| {
        let size_str = claude_body.len().to_string();
        b.append_pax_extensions([("size", size_str.as_bytes())])
            .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(0);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    let pax_size_target = out_dir.join("pax-size-ok.ext4");
    let pax_imp = import_session_archive_to_ext4_image(
        Cursor::new(pax_size_zero_ustar),
        &pax_size_target,
        &base_import_req,
    )
    .unwrap();
    assert_eq!(pax_imp.stored_bytes, claude_body.len() as u64);
    fs::remove_file(&pax_size_target).unwrap();

    // 16. Unsupported and duplicate PAX extensions rejected
    let unsupported_pax = build_custom_tar_zst(|b| {
        b.append_pax_extensions([("linkpath", b"/etc/passwd".as_slice())])
            .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(unsupported_pax, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    let duplicate_pax = build_custom_tar_zst(|b| {
        b.append_pax_extensions([
            ("mtime", b"1700000000".as_slice()),
            ("mtime", b"1700000001".as_slice()),
        ])
        .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(duplicate_pax, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // 17. LimitExceeded on max_compressed_bytes, max_decompressed_bytes, and max_session_bytes
    let mut small_comp = base_import_req.clone();
    small_comp.limits.max_compressed_bytes = 8;
    assert_rejects(valid.clone(), &small_comp, |e| {
        matches!(e, SessionArchiveError::LimitExceeded(_))
    });

    let mut small_decomp = base_import_req.clone();
    small_decomp.limits.max_decompressed_bytes = 512;
    assert_rejects(valid.clone(), &small_decomp, |e| {
        matches!(e, SessionArchiveError::LimitExceeded(_))
    });

    let mut small_sess = base_import_req.clone();
    small_sess.limits.max_session_bytes = 8;
    assert_rejects(valid.clone(), &small_sess, |e| {
        matches!(e, SessionArchiveError::LimitExceeded(_))
    });

    // 18. Overflowing and malformed fractional PAX mtime rejected without panicking
    let overflow_mtime = build_custom_tar_zst(|b| {
        b.append_pax_extensions([("mtime", b"18446744073709551615".as_slice())])
            .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(overflow_mtime, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    let bad_frac_mtime = build_custom_tar_zst(|b| {
        b.append_pax_extensions([("mtime", b"1700000000.abc".as_slice())])
            .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(&claude_rel).unwrap();
        h.set_mode(0o600);
        h.set_size(claude_body.len() as u64);
        h.set_cksum();
        b.append(&h, claude_body.as_bytes()).unwrap();
    });
    assert_rejects(bad_frac_mtime, &base_import_req, |e| {
        matches!(e, SessionArchiveError::CorruptArchive(_))
    });

    // 19. Empty-parent relative target_image and relative scratch_dir/extracted_home rejected as InvalidInput
    let err = import_session_archive_to_ext4_image(
        Cursor::new(&valid),
        Path::new("bare.ext4"),
        &base_import_req,
    )
    .unwrap_err();
    assert!(matches!(err, SessionArchiveError::InvalidInput(_)));

    let mut rel_scratch_import = base_import_req.clone();
    rel_scratch_import.scratch_dir = PathBuf::from("relative-scratch");
    assert_rejects(valid, &rel_scratch_import, |e| {
        matches!(e, SessionArchiveError::InvalidInput(_))
    });

    let mut rel_scratch_export = export_req.clone();
    rel_scratch_export.scratch_dir = PathBuf::from("relative-scratch");
    assert!(matches!(
        export_ext4_session_archive(&base_img, &rel_scratch_export, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::InvalidInput(_)
    ));
    assert!(matches!(
        pack_extracted_session_archive(Path::new("relative-home"), &export_req, &mut Vec::new())
            .unwrap_err(),
        SessionArchiveError::InvalidInput(_)
    ));
}

fn io_empty() -> &'static [u8] {
    &[]
}
