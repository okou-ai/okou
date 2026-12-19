use std::ffi::OsString;
use std::fs::{self, File};
use std::io::{Cursor, Seek, SeekFrom, Write};
use std::os::unix::ffi::OsStringExt;
use std::os::unix::fs::{FileExt, symlink};
use std::path::{Path, PathBuf};
use std::process::Command;

use ext4_view::Ext4;
use guest_contracts::home_mount::HOME_DEFAULTS;
use guest_contracts::session_source::SessionSource;
use rusqlite::Connection;
use serde_json::json;

use super::{
    DEFAULT_MAX_SESSION_BYTES, HomeOwnerPolicy, SessionArchiveError, SessionArchiveExport,
    SessionImportRequest, create_scratch_dir, extract_ext4_session_files,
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

fn export_ext4_session_archive<W: Write>(
    image_path: &Path,
    selected: &SessionSource,
    scratch_dir: &Path,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    let extract_dir = create_scratch_dir(scratch_dir, ".session-extract-")?;
    extract_ext4_session_files(File::open(image_path)?, selected, extract_dir.path())?;
    pack_extracted_session_archive(extract_dir.path(), selected, scratch_dir, writer)
}

fn write_file(root: &Path, rel: &str, bytes: &[u8]) {
    let p = root.join(rel);
    if let Some(parent) = p.parent() {
        fs::create_dir_all(parent).unwrap();
    }
    fs::write(&p, bytes).unwrap();
}

fn build_ext4_image(src_dir: &Path, img_path: &Path, size_bytes: u64) {
    File::create(img_path).unwrap().set_len(size_bytes).unwrap();
    let policy = owner();
    let opts = format!(
        "lazy_journal_init=1,root_owner={}:{},no_copy_xattrs",
        policy.uid, policy.gid
    );
    let out = Command::new("mkfs.ext4")
        .args(["-F", "-q", "-d"])
        .arg(src_dir)
        .args(["-E", &opts, "--"])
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
        "e2fsck failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
}

fn ext4_read_optional(img_path: &Path, abs_in_fs: &str) -> Option<Vec<u8>> {
    match Ext4::load_from_path(img_path).unwrap().read(abs_in_fs) {
        Ok(bytes) => Some(bytes),
        Err(ext4_view::Ext4Error::NotFound) => None,
        Err(err) => panic!("unexpected ext4 read error for {abs_in_fs}: {err}"),
    }
}

fn codex_rollout_bytes(thread_id: &str) -> Vec<u8> {
    format!(
        "{}\n{}\n",
        json!({"timestamp": STAMP, "type": "session_meta", "payload": {"id": thread_id, "timestamp": STAMP, "cwd": "/home/user/workspace", "originator": "codex_cli_rs", "cli_version": "0.178.0"}}),
        json!({"timestamp": STAMP, "type": "response_item", "payload": {"type": "message", "id": null, "role": "user", "content": [{"type": "input_text", "text": "hello codex"}]}})
    )
    .into_bytes()
}

fn populate_all_four_cli_sessions(root: &Path) -> (Vec<SessionSource>, Connection) {
    let claude = format!(
        "{}\n{}\n",
        json!({"type": "file-history-snapshot"}),
        json!({"type": "user", "sessionId": CLAUDE_ID, "message": {"role": "user", "content": "hello claude"}})
    );
    write_file(
        root,
        &format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"),
        claude.as_bytes(),
    );

    let plain_nodash = CODEX_PLAIN_ID.replace('-', "");
    write_file(
        root,
        &format!(".codex/sessions/2026/12/18/rollout-2026-12-18T10-00-00-{plain_nodash}.jsonl"),
        &codex_rollout_bytes(CODEX_PLAIN_ID),
    );

    // Leaf > 100 bytes exercises PAX `path`.
    let codex_zst =
        zstd::stream::encode_all(Cursor::new(codex_rollout_bytes(CODEX_ZST_ID)), 1).unwrap();
    let (zst_nodash, rollout_nodash) = (
        CODEX_ZST_ID.replace('-', ""),
        CODEX_ROLLOUT_ID.replace('-', ""),
    );
    write_file(
        root,
        &format!(
            ".codex/sessions/2026/12/18/rollout-2026-12-18T10-05-00-{zst_nodash}_{rollout_nodash}.jsonl.zst"
        ),
        &codex_zst,
    );

    let long_pi_leaf = format!("2026-12-18T10-00-00-000Z_{}_{PI_ID}.jsonl", "a".repeat(90));
    let pi_rel = format!(".pi/agent/sessions/--home-user-workspace--/{long_pi_leaf}");
    let pi_jsonl = format!(
        "\u{feff}\n{}\n{}\n",
        json!({"type": "session", "id": PI_ID, "version": 3, "cwd": "/home/user/workspace"}),
        json!({"type": "message", "id": "m1", "parentId": null, "message": {"role": "user", "content": "hello pi"}})
    );
    write_file(root, &pi_rel, pi_jsonl.as_bytes());

    // Keep SQLite connection open so WAL frames stay in `-wal` until `build_ext4_image` runs.
    let db_path = root.join(format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db"));
    fs::create_dir_all(db_path.parent().unwrap()).unwrap();
    let agy_conn = Connection::open(&db_path).unwrap();
    agy_conn
        .execute_batch(
            "PRAGMA journal_mode=WAL; PRAGMA wal_autocheckpoint=0;
             CREATE TABLE events(id INTEGER PRIMARY KEY, body TEXT);
             INSERT INTO events(body) VALUES ('wal-only-committed-row');",
        )
        .unwrap();

    write_file(root, "workspace/unrelated.txt", b"do not include");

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

fn import_req(target_size: u64, scratch_dir: &Path) -> SessionImportRequest {
    SessionImportRequest {
        target_image_size_bytes: target_size,
        owner_policy: owner(),
        max_session_bytes: DEFAULT_MAX_SESSION_BYTES,
        scratch_dir: scratch_dir.to_path_buf(),
    }
}

fn tar_zst(build_fn: impl FnOnce(&mut tar::Builder<Vec<u8>>)) -> Vec<u8> {
    let mut builder = tar::Builder::new(Vec::new());
    build_fn(&mut builder);
    zstd::stream::encode_all(Cursor::new(builder.into_inner().unwrap()), 1).unwrap()
}

fn append_tar_entry(
    b: &mut tar::Builder<Vec<u8>>,
    kind: tar::EntryType,
    path: &str,
    link: Option<&str>,
    data: &[u8],
) {
    let mut h = tar::Header::new_ustar();
    h.set_entry_type(kind);
    h.set_path(path).unwrap();
    if let Some(target) = link {
        h.set_link_name(target).unwrap();
    }
    h.set_mode(0o600);
    h.set_size(data.len() as u64);
    h.set_cksum();
    b.append(&h, data).unwrap();
}

#[tokio::test]
async fn session_archive_round_trips_all_four_clis_across_disk_sizes() {
    let work = tempfile::tempdir().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let src_dir = work.path().join("src");
    let (sessions, _agy_conn) = populate_all_four_cli_sessions(&src_dir);

    let expected_mtime_secs = 1_700_000_000i64;
    let claude_src = src_dir.join(format!(
        ".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"
    ));
    File::options()
        .write(true)
        .open(&claude_src)
        .unwrap()
        .set_modified(
            std::time::UNIX_EPOCH + std::time::Duration::from_secs(expected_mtime_secs as u64),
        )
        .unwrap();

    let src_img = work.path().join("source-32m.ext4");
    build_ext4_image(&src_dir, &src_img, 32 * 1024 * 1024);
    let target_size = 64 * 1024 * 1024;

    for (idx, session) in sessions.iter().enumerate() {
        let mut archive = Vec::new();
        let exported =
            export_ext4_session_archive(&src_img, session, &scratch, &mut archive).unwrap();
        assert_eq!(exported.compressed_bytes, archive.len() as u64);

        let restored = work.path().join(format!("restored-64m-{idx}.ext4"));
        let imported = import_session_archive_to_ext4_image(
            Cursor::new(archive),
            &restored,
            &import_req(target_size, &scratch),
        )
        .await
        .unwrap();
        assert!(imported.source == *session);
        assert_eq!(imported.relative_path, exported.relative_path);
        assert_eq!(imported.stored_bytes, exported.stored_bytes);
        assert_eq!(imported.session_sha256, exported.session_sha256);
        assert_eq!(restored.metadata().unwrap().len(), target_size);
        assert_e2fsck_clean(&restored);

        let fs = Ext4::load_from_path(&restored).unwrap();
        for (name, expected_bytes) in HOME_DEFAULTS {
            let abs = format!("/{name}");
            assert_eq!(fs.read(abs.as_str()).unwrap().as_slice(), expected_bytes);
            assert_eq!(fs.symlink_metadata(abs.as_str()).unwrap().mode(), 0o644);
        }
        let ws = fs.symlink_metadata("/workspace").unwrap();
        assert!(ws.is_dir() && ws.mode() == 0o755);
        assert!(ext4_read_optional(&restored, "/workspace/unrelated.txt").is_none());

        let abs_session = format!("/{}", imported.relative_path);
        let restored_bytes = ext4_read_optional(&restored, &abs_session).unwrap();
        assert_eq!(restored_bytes.len() as u64, imported.stored_bytes);

        if matches!(session, SessionSource::ClaudeCode(_)) {
            assert_eq!(
                fs.symlink_metadata(abs_session.as_str())
                    .unwrap()
                    .modified()
                    .seconds(),
                expected_mtime_secs
            );
        }
        if matches!(session, SessionSource::Antigravity(_)) {
            let check_db = work.path().join("check-agy.db");
            fs::write(&check_db, &restored_bytes).unwrap();
            let count: i64 = Connection::open(&check_db)
                .unwrap()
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

    let claude = SessionSource::ClaudeCode(CLAUDE_ID.to_owned());
    let direct =
        pack_extracted_session_archive(&src_dir, &claude, &scratch, &mut Vec::new()).unwrap();
    let from_ext4 =
        export_ext4_session_archive(&src_img, &claude, &scratch, &mut Vec::new()).unwrap();
    assert_eq!(direct.session_sha256, from_ext4.session_sha256);
}

#[tokio::test]
async fn rejects_corrupt_dirty_ext4_and_invalid_archives_with_zero_leftovers() {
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
    let size = 32 * 1024 * 1024;
    let base_img = work.path().join("base.ext4");
    build_ext4_image(&src_dir, &base_img, size);
    let claude = SessionSource::ClaudeCode(CLAUDE_ID.to_owned());

    // 1. Corrupt superblock checksum
    let bad_csum = work.path().join("bad-csum.ext4");
    fs::copy(&base_img, &bad_csum).unwrap();
    File::options()
        .write(true)
        .open(&bad_csum)
        .unwrap()
        .write_all_at(&[0xDE, 0xAD, 0xBE, 0xEF], 1024 + 0x3FC)
        .unwrap();
    assert!(matches!(
        export_ext4_session_archive(&bad_csum, &claude, &scratch, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::Invalid(_)
    ));

    // 1b. Corrupt ext4 file extent hit during `io::copy` maps to `Invalid`, not `Io`
    let bad_block = work.path().join("bad-block.ext4");
    File::create(&bad_block)
        .unwrap()
        .set_len(4 * 1024 * 1024)
        .unwrap();
    let bad_block_out = Command::new("mkfs.ext4")
        .args(["-F", "-q", "-b", "4096", "-O", "^metadata_csum", "-d"])
        .arg(&src_dir)
        .arg(&bad_block)
        .output()
        .expect("mkfs.ext4 must be installed");
    assert!(bad_block_out.status.success());
    let img_bytes = fs::read(&bad_block).unwrap();
    let file_offset = img_bytes
        .windows(claude_body.len())
        .position(|w| w == claude_body.as_bytes())
        .expect("session payload block must exist in ext4 image");
    let file_block = u32::try_from(file_offset / 4096).unwrap();
    let mut extent_needle = Vec::with_capacity(24);
    extent_needle.extend_from_slice(&[
        0x0A, 0xF3, 0x01, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x01, 0x00, 0x00, 0x00,
    ]);
    extent_needle.extend_from_slice(&file_block.to_le_bytes());
    let extent_offset = img_bytes
        .windows(extent_needle.len())
        .position(|w| w == extent_needle.as_slice())
        .expect("inline extent for session file must exist in inode table");
    File::options()
        .write(true)
        .open(&bad_block)
        .unwrap()
        .write_all_at(&u32::MAX.to_le_bytes(), (extent_offset + 20) as u64)
        .unwrap();
    assert!(
        Ext4::load_from_path(&bad_block)
            .unwrap()
            .open(format!("/{claude_rel}").as_str())
            .is_ok(),
        "open must succeed so corruption is exercised during file body copy"
    );
    let bad_block_err =
        export_ext4_session_archive(&bad_block, &claude, &scratch, &mut Vec::new()).unwrap_err();
    assert!(
        matches!(&bad_block_err, SessionArchiveError::Invalid(msg) if msg.contains("corrupt filesystem")),
        "unexpected corrupt-block error: {bad_block_err:?}"
    );

    // 2. Dirty journal (`INCOMPAT_RECOVER`)
    let dirty = work.path().join("dirty.ext4");
    fs::copy(&base_img, &dirty).unwrap();
    {
        let mut f = File::options().read(true).write(true).open(&dirty).unwrap();
        let mut sb = [0u8; 1024];
        f.read_exact_at(&mut sb, 1024).unwrap();
        let incompat = u32::from_le_bytes(sb[0x60..0x64].try_into().unwrap()) | 0x0004;
        sb[0x60..0x64].copy_from_slice(&incompat.to_le_bytes());
        f.seek(SeekFrom::Start(1024)).unwrap();
        f.write_all(&sb).unwrap();
    }
    let dirty_err =
        export_ext4_session_archive(&dirty, &claude, &scratch, &mut Vec::new()).unwrap_err();
    assert!(
        matches!(&dirty_err, SessionArchiveError::Invalid(msg) if msg.contains("INCOMPAT_RECOVER")),
        "unexpected dirty journal error: {dirty_err:?}"
    );

    // 3. Symlink session file inside ext4
    let symlink_src = work.path().join("symlink-src");
    write_file(&symlink_src, "target.jsonl", claude_body.as_bytes());
    let link_path = symlink_src.join(&claude_rel);
    fs::create_dir_all(link_path.parent().unwrap()).unwrap();
    symlink("/target.jsonl", &link_path).unwrap();
    let symlink_img = work.path().join("symlink.ext4");
    build_ext4_image(&symlink_src, &symlink_img, size);
    assert!(matches!(
        export_ext4_session_archive(&symlink_img, &claude, &scratch, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::Invalid(_)
    ));

    // 4. Pending Antigravity rollback `-journal`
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
        b"pending",
    );
    let journal_img = work.path().join("journal.ext4");
    build_ext4_image(&journal_src, &journal_img, size);
    assert!(matches!(
        export_ext4_session_archive(
            &journal_img,
            &SessionSource::Antigravity(AGY_ID.to_owned()),
            &scratch,
            &mut Vec::new(),
        )
        .unwrap_err(),
        SessionArchiveError::Invalid(_)
    ));

    // 5. Ambiguous Codex rollouts
    let dup_src = work.path().join("dup-codex");
    let nodash = CODEX_PLAIN_ID.replace('-', "");
    let rollout = codex_rollout_bytes(CODEX_PLAIN_ID);
    for ts in ["10-00-00", "10-01-00"] {
        write_file(
            &dup_src,
            &format!(".codex/sessions/2026/12/18/rollout-2026-12-18T{ts}-{nodash}.jsonl"),
            &rollout,
        );
    }
    let dup_img = work.path().join("dup-codex.ext4");
    build_ext4_image(&dup_src, &dup_img, size);
    assert!(matches!(
        export_ext4_session_archive(
            &dup_img,
            &SessionSource::Codex(CODEX_PLAIN_ID.to_owned()),
            &scratch,
            &mut Vec::new(),
        )
        .unwrap_err(),
        SessionArchiveError::Invalid(_)
    ));

    // 5b. Non-UTF-8 directory entries still count against `MAX_CODEX_SCAN_ENTRIES`
    let flood_src = work.path().join("flood-codex");
    let flood_day = flood_src.join(".codex/sessions/2026/12/18");
    fs::create_dir_all(&flood_day).unwrap();
    write_file(
        &flood_src,
        &format!(".codex/sessions/2026/12/18/rollout-2026-12-18T10-00-00-{nodash}.jsonl"),
        &rollout,
    );
    let mut link_target = PathBuf::new();
    for i in 0..16_385usize {
        if i % 1000 == 0 {
            link_target = flood_src.join(format!("seed-{i}"));
            File::create(&link_target).unwrap();
        }
        let mut raw = vec![0xFFu8, b'_'];
        raw.extend_from_slice(i.to_string().as_bytes());
        fs::hard_link(&link_target, flood_day.join(OsString::from_vec(raw))).unwrap();
    }
    let flood_img = work.path().join("flood-codex.ext4");
    build_ext4_image(&flood_src, &flood_img, size);
    let flood_err = export_ext4_session_archive(
        &flood_img,
        &SessionSource::Codex(CODEX_PLAIN_ID.to_owned()),
        &scratch,
        &mut Vec::new(),
    )
    .unwrap_err();
    assert!(
        matches!(&flood_err, SessionArchiveError::Invalid(msg) if msg.contains("scan limit exceeded")),
        "unexpected Codex scan-limit error: {flood_err:?}"
    );

    // 6. Oversized sparse session file rejected without filling scratch
    let sparse_src = work.path().join("sparse-src");
    let sparse_file = sparse_src.join(&claude_rel);
    fs::create_dir_all(sparse_file.parent().unwrap()).unwrap();
    File::create(&sparse_file)
        .unwrap()
        .set_len(128 * 1024 * 1024)
        .unwrap();
    let sparse_img = work.path().join("sparse.ext4");
    build_ext4_image(&sparse_src, &sparse_img, size);
    assert!(matches!(
        export_ext4_session_archive(&sparse_img, &claude, &scratch, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::LimitExceeded(_)
    ));
    assert_eq!(fs::read_dir(&scratch).unwrap().count(), 0);

    // 7–11. Import rejections leave `out_dir` empty.
    let mut valid = Vec::new();
    export_ext4_session_archive(&base_img, &claude, &scratch, &mut valid).unwrap();
    let out_dir = work.path().join("out");
    fs::create_dir_all(&out_dir).unwrap();
    let base_req = import_req(size, &scratch);

    type ImportCase = (
        Vec<u8>,
        SessionImportRequest,
        fn(&SessionArchiveError) -> bool,
    );
    let cases: Vec<ImportCase> = vec![
        (valid[..valid.len() / 2].to_vec(), base_req.clone(), |e| {
            matches!(e, SessionArchiveError::Invalid(_))
        }),
        (
            tar_zst(|b| {
                b.append_pax_extensions([("path", b"../escape.jsonl".as_slice())])
                    .unwrap();
                append_tar_entry(
                    b,
                    tar::EntryType::Regular,
                    "session",
                    None,
                    claude_body.as_bytes(),
                );
            }),
            base_req.clone(),
            |e| matches!(e, SessionArchiveError::Invalid(_)),
        ),
        (
            tar_zst(|b| {
                append_tar_entry(
                    b,
                    tar::EntryType::Symlink,
                    &claude_rel,
                    Some("/etc/passwd"),
                    &[],
                );
            }),
            base_req.clone(),
            |e| matches!(e, SessionArchiveError::Invalid(_)),
        ),
        (
            tar_zst(|b| {
                append_tar_entry(
                    b,
                    tar::EntryType::Regular,
                    &claude_rel,
                    None,
                    claude_body.as_bytes(),
                );
                append_tar_entry(b, tar::EntryType::Regular, "extra.txt", None, b"bad");
            }),
            base_req.clone(),
            |e| matches!(e, SessionArchiveError::Invalid(_)),
        ),
        (
            valid,
            SessionImportRequest {
                max_session_bytes: 8,
                ..base_req
            },
            |e| matches!(e, SessionArchiveError::LimitExceeded(_)),
        ),
    ];

    for (idx, (bytes, req, check)) in cases.into_iter().enumerate() {
        let target = out_dir.join(format!("rejected-{idx}.ext4"));
        let err = import_session_archive_to_ext4_image(Cursor::new(bytes), &target, &req)
            .await
            .unwrap_err();
        assert!(check(&err), "case {idx}: unexpected error {err:?}");
        assert!(!target.exists());
        assert_eq!(fs::read_dir(&out_dir).unwrap().count(), 0);
    }
}
