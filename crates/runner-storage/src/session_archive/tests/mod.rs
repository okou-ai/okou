mod prune;

use std::ffi::OsString;
use std::fs::{self, File};
use std::io::{self, Cursor, Read, Seek, SeekFrom, Write};
use std::os::unix::ffi::OsStringExt;
use std::os::unix::fs::{FileExt, PermissionsExt, symlink};
use std::path::{Path, PathBuf};
use std::process::Command;

use ext4_view::Ext4;
use guest_contracts::session_files::restore_session_archive;
use guest_contracts::session_source::{SESSION_BACKUP_MAX_EXTRACTED_BYTES, SessionSource};
use rusqlite::Connection;
use serde_json::json;
use sha2::{Digest, Sha256};

use super::archive::pack_extracted_session_archive_with_limits;
use super::{
    SessionArchiveError, SessionArchiveExport, create_scratch_dir, extract_ext4_session_files,
    pack_extracted_session_archive,
};

const CLAUDE_ID: &str = "claude-session-01";
const CODEX_PLAIN_ID: &str = "cf2018b1-3f81-43fe-911f-0599b57bfec9";
const CODEX_ZST_ID: &str = "8b1866dc-afc8-46b6-a718-a897379857f7";
const CODEX_ROLLOUT_ID: &str = "11223344-5566-4777-8888-99aabbccddee";
const PI_ID: &str = "pi-native-01";
const AGY_ID: &str = "7f418352-a309-4c5f-b444-16c23b890211";
const GROK_ID: &str = "01a2d534-a687-7371-b877-0c26c709fb84";
const STAMP: &str = "2026-12-18T10:00:00.000Z";

fn export_ext4_session_archive<W: Write>(
    image_path: &Path,
    selected: &SessionSource,
    scratch_dir: &Path,
    writer: W,
) -> Result<SessionArchiveExport, SessionArchiveError> {
    let extract_dir = create_scratch_dir(scratch_dir, ".session-extract-")?;
    extract_ext4_session_files(
        File::open(image_path)?,
        selected,
        extract_dir.path(),
        u64::MAX,
    )
    .map_err(|failure| failure.source)?;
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
    let out = Command::new("mkfs.ext4")
        .args(["-F", "-q", "-d"])
        .arg(src_dir)
        .args(["-E", "lazy_journal_init=1,no_copy_xattrs", "--"])
        .arg(img_path)
        .output()
        .expect("mkfs.ext4 must be installed");
    assert!(
        out.status.success(),
        "mkfs.ext4 failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
}

fn decode_single_entry_tar_zst(archive_bytes: &[u8]) -> (String, u32, u64, Vec<u8>) {
    let decoder = zstd::stream::read::Decoder::new(Cursor::new(archive_bytes))
        .unwrap()
        .single_frame();
    let mut archive = tar::Archive::new(decoder);
    let result = {
        let mut entries = archive.entries().unwrap();
        let mut entry = entries
            .next()
            .expect("archive must contain one entry")
            .unwrap();
        assert_eq!(entry.header().entry_type(), tar::EntryType::Regular);
        let path = std::str::from_utf8(entry.path_bytes().as_ref())
            .unwrap()
            .to_owned();
        let mode = entry.header().mode().unwrap();
        let mtime = entry.header().mtime().unwrap();
        let mut payload = Vec::new();
        entry.read_to_end(&mut payload).unwrap();
        assert!(
            entries.next().is_none(),
            "archive must contain only one entry"
        );
        (path, mode, mtime, payload)
    };
    io::copy(&mut archive.into_inner(), &mut io::sink()).unwrap();
    result
}

fn codex_rollout_bytes(thread_id: &str) -> Vec<u8> {
    format!(
        "{}\n{}\n",
        json!({"timestamp": STAMP, "type": "session_meta", "payload": {"id": thread_id, "timestamp": STAMP, "cwd": "/home/user/workspace", "originator": "codex_cli_rs", "cli_version": "0.178.0"}}),
        json!({"timestamp": STAMP, "type": "response_item", "payload": {"type": "message", "id": null, "role": "user", "content": [{"type": "input_text", "text": "hello codex"}]}})
    )
    .into_bytes()
}

fn populate_cli_sessions(root: &Path) -> (Vec<SessionSource>, Connection) {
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

    // Path > 100 bytes exercises PAX `path`.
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

    let grok = format!(
        "{}\n{}\n{}\n{}\n",
        json!({"sessionId": GROK_ID}),
        json!({"type":"user","prompt_index":0,"content":[{"type":"text","text":"hello"}]}),
        json!({"type":"assistant","content":"hello grok"}),
        json!({"type":"user","prompt_index":1,"content":[{"type":"text","text":"follow up"}]}),
    );
    write_file(root, ".grok/okou-session.jsonl", grok.as_bytes());
    write_file(root, ".grok/auth.json", b"unrelated login");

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
            SessionSource::Grok(GROK_ID.to_owned()),
            SessionSource::Antigravity(AGY_ID.to_owned()),
        ],
        agy_conn,
    )
}

#[test]
fn absent_wal_is_optional_but_a_non_regular_wal_fails_before_copying_the_database() {
    let work = tempfile::tempdir().unwrap();
    let src = work.path().join("src");
    let db = format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db");
    let wal = format!("{db}-wal");
    let session = SessionSource::Antigravity(AGY_ID.to_owned());
    write_file(&src, &db, b"db");
    let image = work.path().join("home.ext4");
    let extract = |dest: &Path| {
        build_ext4_image(&src, &image, 16 * 1024 * 1024);
        extract_ext4_session_files(File::open(&image).unwrap(), &session, dest, 2)
    };
    let clean = tempfile::tempdir().unwrap();
    assert_eq!(extract(clean.path()).unwrap(), 2);
    assert!(!clean.path().join(&wal).exists());

    fs::create_dir(src.join(&wal)).unwrap();
    let rejected = tempfile::tempdir().unwrap();
    let error = extract(rejected.path()).unwrap_err();
    assert_eq!(error.step, "open_session");
    assert_eq!(
        error.open_failure,
        Some(super::SessionOpenFailure {
            file_role: "wal",
            reason: super::SessionOpenReason::NotRegular,
        })
    );
    assert!(!rejected.path().join(&db).exists());
}

#[test]
fn staging_budget_covers_both_the_database_and_its_wal() {
    let work = tempfile::tempdir().unwrap();
    let src = work.path().join("src");
    let (sessions, _conn) = populate_cli_sessions(&src);
    let image = work.path().join("home.ext4");
    build_ext4_image(&src, &image, 32 * 1024 * 1024);
    let session = sessions.last().unwrap();
    let db = format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db");
    let wal = format!("{db}-wal");
    let bytes =
        fs::metadata(src.join(&db)).unwrap().len() + fs::metadata(src.join(&wal)).unwrap().len();
    let short = tempfile::tempdir().unwrap();
    assert!(matches!(
        extract_ext4_session_files(
            File::open(&image).unwrap(),
            session,
            short.path(),
            bytes - 1
        ),
        Err(super::SessionExtractionError {
            source: SessionArchiveError::StagingFull,
            ..
        })
    ));
    assert!(!short.path().join(&db).exists());
    assert!(!short.path().join(&wal).exists());
    let exact = tempfile::tempdir().unwrap();
    assert_eq!(
        extract_ext4_session_files(File::open(&image).unwrap(), session, exact.path(), bytes)
            .unwrap(),
        bytes
    );
    assert_eq!(
        fs::read(exact.path().join(&wal)).unwrap(),
        fs::read(src.join(&wal)).unwrap()
    );
}

#[test]
fn session_archive_round_trips_all_clis_from_ext4_into_fresh_homes() {
    let work = tempfile::tempdir().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let src_dir = work.path().join("src");
    let (sessions, _agy_conn) = populate_cli_sessions(&src_dir);

    let expected_mtime_secs = 1_700_000_000u64;
    let claude_src = src_dir.join(format!(
        ".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"
    ));
    File::options()
        .write(true)
        .open(&claude_src)
        .unwrap()
        .set_modified(std::time::UNIX_EPOCH + std::time::Duration::from_secs(expected_mtime_secs))
        .unwrap();

    let src_img = work.path().join("source-32m.ext4");
    build_ext4_image(&src_dir, &src_img, 32 * 1024 * 1024);

    for session in &sessions {
        let mut archive = Vec::new();
        let exported =
            export_ext4_session_archive(&src_img, session, &scratch, &mut archive).unwrap();
        assert_eq!(exported.compressed_bytes, archive.len() as u64);
        assert_eq!(
            exported.compressed_sha256,
            hex::encode(Sha256::digest(&archive))
        );

        let (entry_path, mode, mtime, payload) = decode_single_entry_tar_zst(&archive);
        assert_eq!(entry_path, exported.relative_path);
        assert_eq!(mode, 0o600);
        assert_eq!(payload.len() as u64, exported.stored_bytes);
        assert_eq!(
            exported.session_sha256,
            hex::encode(Sha256::digest(&payload))
        );

        // A second Runner sees only the object. Its mounted Home has its own
        // capacity and defaults, independent of the 32 MiB source image.
        let home = tempfile::tempdir().unwrap();
        write_file(home.path(), ".bashrc", b"local defaults");
        fs::create_dir(home.path().join("workspace")).unwrap();
        let report = restore_session_archive(
            archive.as_slice(),
            exported.compressed_bytes,
            session.framework_name(),
            home.path(),
        )
        .unwrap();
        assert!(report.restored, "{session:?}");
        assert_eq!(report.downloaded_bytes, exported.compressed_bytes);
        let restored = home.path().join(&entry_path);
        assert_eq!(fs::read(&restored).unwrap(), payload);
        let metadata = restored.metadata().unwrap();
        assert_eq!(metadata.permissions().mode() & 0o7777, 0o600);
        assert_eq!(
            metadata
                .modified()
                .unwrap()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_secs(),
            mtime
        );
        assert_eq!(
            fs::read(home.path().join(".bashrc")).unwrap(),
            b"local defaults"
        );
        assert_eq!(
            fs::read_dir(home.path().join("workspace")).unwrap().count(),
            0
        );

        match session {
            SessionSource::ClaudeCode(_) => assert_eq!(mtime, expected_mtime_secs),
            SessionSource::Codex(id) if id == CODEX_ZST_ID => assert!(entry_path.len() > 100),
            SessionSource::Pi { .. } => assert!(entry_path.len() > 100),
            SessionSource::Grok(id) => {
                let mut history = guest_contracts::session_files::grok::open(home.path()).unwrap();
                assert_eq!(&history.id, id);
                let mut text = String::new();
                history.file.read_to_string(&mut text).unwrap();
                assert!(text.contains("hello grok"));
                assert!(text.contains("follow up"));
                assert!(!home.path().join(".grok/auth.json").exists());
            }
            SessionSource::Antigravity(_) => {
                let count: i64 = Connection::open(&restored)
                    .unwrap()
                    .query_row(
                        "SELECT COUNT(*) FROM events WHERE body = 'wal-only-committed-row'",
                        [],
                        |r| r.get(0),
                    )
                    .unwrap();
                assert_eq!(count, 1);
            }
            _ => {}
        }
    }

    let claude = SessionSource::ClaudeCode(CLAUDE_ID.to_owned());
    let direct =
        pack_extracted_session_archive(&src_dir, &claude, &scratch, &mut Vec::new()).unwrap();
    let from_ext4 =
        export_ext4_session_archive(&src_img, &claude, &scratch, &mut Vec::new()).unwrap();
    assert_eq!(direct.session_sha256, from_ext4.session_sha256);
    assert_eq!(fs::read_dir(&scratch).unwrap().count(), 0);
}

#[test]
fn large_session_restores_intact_without_a_pruning_boundary() {
    let producer = tempfile::tempdir().unwrap();
    let consumer = tempfile::tempdir().unwrap();
    let scratch = tempfile::tempdir().unwrap();
    let source = SessionSource::Antigravity(AGY_ID.to_owned());
    let relative = format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db");
    let db = producer.path().join(&relative);
    fs::create_dir_all(db.parent().unwrap()).unwrap();
    Connection::open(&db)
        .unwrap()
        .execute_batch(
            "CREATE TABLE events(body BLOB);
         INSERT INTO events VALUES (zeroblob(70 * 1024 * 1024));",
        )
        .unwrap();
    let mut archive = Vec::new();
    let export =
        pack_extracted_session_archive(producer.path(), &source, scratch.path(), &mut archive)
            .unwrap();
    let report = restore_session_archive(
        archive.as_slice(),
        export.compressed_bytes,
        source.framework_name(),
        consumer.path(),
    )
    .unwrap();
    assert!(report.restored);
    let mut restored = File::open(consumer.path().join(relative)).unwrap();
    let mut hash = Sha256::new();
    let bytes = restored.metadata().unwrap().len();
    let mut buffer = vec![0u8; 64 * 1024];
    loop {
        let n = restored.read(&mut buffer).unwrap();
        if n == 0 {
            break;
        }
        hash.update(&buffer[..n]);
    }
    assert!(bytes > 70 * 1024 * 1024);
    assert_eq!(bytes, db.metadata().unwrap().len());
    assert_eq!(hex::encode(hash.finalize()), export.session_sha256);
}

#[test]
fn rejects_corrupt_dirty_ext4_and_invalid_sources_with_zero_leftovers() {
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

    // A valid source can still fail when the private destination already exists.
    {
        let dest = create_scratch_dir(&scratch, ".session-extract-").unwrap();
        let existing = dest.path().join(&claude_rel);
        fs::create_dir_all(existing.parent().unwrap()).unwrap();
        fs::write(&existing, b"existing").unwrap();
        let failure =
            extract_ext4_session_files(File::open(&base_img).unwrap(), &claude, dest.path(), size)
                .unwrap_err();
        assert_eq!(failure.step, "copy_session");
        assert!(matches!(
            failure.source,
            SessionArchiveError::Io(e) if e.kind() == io::ErrorKind::AlreadyExists
        ));
        assert_eq!(fs::read(existing).unwrap(), b"existing");
    }

    // 1. Corrupt superblock checksum
    let bad_csum = work.path().join("bad-csum.ext4");
    fs::copy(&base_img, &bad_csum).unwrap();
    File::options()
        .write(true)
        .open(&bad_csum)
        .unwrap()
        .write_all_at(&[0xDE, 0xAD, 0xBE, 0xEF], 1024 + 0x3FC)
        .unwrap();
    let failure =
        extract_ext4_session_files(File::open(&bad_csum).unwrap(), &claude, &scratch, size)
            .unwrap_err();
    assert_eq!(failure.step, "load_ext4");
    assert!(matches!(failure.source, SessionArchiveError::Invalid(_)));

    // 1a. Hostile superblock geometry (huge block size / unbounded block groups) and truncated
    // images fail fast with `Invalid` without triggering unbounded `ext4-view` allocations or `Io`
    let truncated_sb = work.path().join("truncated-sb.ext4");
    File::create(&truncated_sb).unwrap().set_len(1500).unwrap();
    assert!(matches!(
        export_ext4_session_archive(&truncated_sb, &claude, &scratch, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::Invalid(_)
    ));

    let truncated_bgd = work.path().join("truncated-bgd.ext4");
    File::create(&truncated_bgd).unwrap().set_len(3072).unwrap();
    {
        let mut sb = [0u8; 1024];
        sb[0x04..0x08].copy_from_slice(&3u32.to_le_bytes()); // 3 * 1 KiB == 3072 bytes
        sb[0x14..0x18].copy_from_slice(&1u32.to_le_bytes());
        sb[0x18..0x1C].copy_from_slice(&0u32.to_le_bytes()); // 1 KiB blocks
        sb[0x20..0x24].copy_from_slice(&1u32.to_le_bytes()); // 2 block groups
        sb[0x28..0x2C].copy_from_slice(&1u32.to_le_bytes());
        sb[0x38..0x3A].copy_from_slice(&0xEF53u16.to_le_bytes());
        sb[0x58..0x5A].copy_from_slice(&256u16.to_le_bytes());
        sb[0x60..0x64].copy_from_slice(&0x0082u32.to_le_bytes()); // IS_64BIT | FILE_TYPE_IN_DIR_ENTRY
        sb[0xFE..0x100].copy_from_slice(&1024u16.to_le_bytes()); // 1 BGD/block -> group 1 hits EOF
        File::options()
            .write(true)
            .open(&truncated_bgd)
            .unwrap()
            .write_all_at(&sb, 1024)
            .unwrap();
    }
    let truncated_bgd_err =
        export_ext4_session_archive(&truncated_bgd, &claude, &scratch, &mut Vec::new())
            .unwrap_err();
    assert!(
        matches!(&truncated_bgd_err, SessionArchiveError::Invalid(msg) if msg.contains("truncated ext4 image")),
        "unexpected truncated-bgd error: {truncated_bgd_err:?}"
    );

    let oom_groups = work.path().join("oom-groups.ext4");
    File::create(&oom_groups)
        .unwrap()
        .set_len(4 * 1024 * 1024)
        .unwrap();
    {
        let mut sb = [0u8; 1024];
        sb[0x04..0x08].copy_from_slice(&u32::MAX.to_le_bytes());
        sb[0x18..0x1C].copy_from_slice(&2u32.to_le_bytes()); // 4 KiB blocks
        sb[0x20..0x24].copy_from_slice(&1u32.to_le_bytes()); // 1 block/group
        sb[0x28..0x2C].copy_from_slice(&1u32.to_le_bytes());
        sb[0x38..0x3A].copy_from_slice(&0xEF53u16.to_le_bytes());
        sb[0x58..0x5A].copy_from_slice(&256u16.to_le_bytes());
        sb[0x60..0x64].copy_from_slice(&0x0002u32.to_le_bytes()); // FILE_TYPE_IN_DIR_ENTRY
        File::options()
            .write(true)
            .open(&oom_groups)
            .unwrap()
            .write_all_at(&sb, 1024)
            .unwrap();
    }
    assert!(matches!(
        export_ext4_session_archive(&oom_groups, &claude, &scratch, &mut Vec::new()).unwrap_err(),
        SessionArchiveError::Invalid(_)
    ));

    let oom_block_size = work.path().join("oom-block-size.ext4");
    fs::copy(&base_img, &oom_block_size).unwrap();
    File::options()
        .write(true)
        .open(&oom_block_size)
        .unwrap()
        .write_all_at(&21u32.to_le_bytes(), 1024 + 0x18)
        .unwrap();
    assert!(matches!(
        export_ext4_session_archive(&oom_block_size, &claude, &scratch, &mut Vec::new())
            .unwrap_err(),
        SessionArchiveError::Invalid(_)
    ));

    let many_groups_in_bounds = work.path().join("many-groups-in-bounds.ext4");
    File::create(&many_groups_in_bounds)
        .unwrap()
        .set_len(68 * 1024 * 1024)
        .unwrap();
    {
        let mut sb = [0u8; 1024];
        sb[0x04..0x08].copy_from_slice(&65_538u32.to_le_bytes());
        sb[0x14..0x18].copy_from_slice(&1u32.to_le_bytes());
        sb[0x18..0x1C].copy_from_slice(&0u32.to_le_bytes()); // 1 KiB blocks (65_538 KiB < 68 MiB)
        sb[0x20..0x24].copy_from_slice(&1u32.to_le_bytes()); // 65_537 groups > MAX_EXT4_BLOCK_GROUPS
        sb[0x28..0x2C].copy_from_slice(&1u32.to_le_bytes());
        sb[0x38..0x3A].copy_from_slice(&0xEF53u16.to_le_bytes());
        sb[0x58..0x5A].copy_from_slice(&256u16.to_le_bytes());
        sb[0x60..0x64].copy_from_slice(&0x0002u32.to_le_bytes());
        File::options()
            .write(true)
            .open(&many_groups_in_bounds)
            .unwrap()
            .write_all_at(&sb, 1024)
            .unwrap();
    }
    let many_groups_err =
        export_ext4_session_archive(&many_groups_in_bounds, &claude, &scratch, &mut Vec::new())
            .unwrap_err();
    assert!(
        matches!(&many_groups_err, SessionArchiveError::Invalid(msg) if msg.contains("block group count")),
        "unexpected many-groups error: {many_groups_err:?}"
    );

    // 1b. Missing session errors must not leak the raw Session ID
    let missing_err = export_ext4_session_archive(
        &base_img,
        &SessionSource::ClaudeCode("secret-session-id-99".into()),
        &scratch,
        &mut Vec::new(),
    )
    .unwrap_err();
    assert!(
        matches!(&missing_err, SessionArchiveError::Invalid(msg) if !msg.contains("secret-session-id-99")),
        "missing session error leaked session id: {missing_err:?}"
    );

    // 1c. Corrupt ext4 file extent hit during `io::copy` maps to `Invalid`, not `Io`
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

    // 2. Dirty journal (`INCOMPAT_RECOVER`) and filesystem error flag (`EXT4_ERROR_FS`)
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

    let err_fs = work.path().join("error-fs.ext4");
    fs::copy(&base_img, &err_fs).unwrap();
    {
        let mut f = File::options()
            .read(true)
            .write(true)
            .open(&err_fs)
            .unwrap();
        let mut sb = [0u8; 1024];
        f.read_exact_at(&mut sb, 1024).unwrap();
        let state = u16::from_le_bytes(sb[0x3A..0x3C].try_into().unwrap()) | 0x0002;
        sb[0x3A..0x3C].copy_from_slice(&state.to_le_bytes());
        f.seek(SeekFrom::Start(1024)).unwrap();
        f.write_all(&sb).unwrap();
    }
    let err_fs_err =
        export_ext4_session_archive(&err_fs, &claude, &scratch, &mut Vec::new()).unwrap_err();
    assert!(
        matches!(&err_fs_err, SessionArchiveError::Invalid(msg) if msg.contains("EXT4_ERROR_FS")),
        "unexpected EXT4_ERROR_FS error: {err_fs_err:?}"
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
}

#[test]
fn enforces_session_backup_size_limits() {
    assert_eq!(SESSION_BACKUP_MAX_EXTRACTED_BYTES, 256 * 1024 * 1024);

    let work = tempfile::tempdir().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let claude_rel = format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl");
    let claude = SessionSource::ClaudeCode(CLAUDE_ID.to_owned());

    // Post-`copy_to` uncompressed limit (`SESSION_BACKUP_MAX_EXTRACTED_BYTES`) and streaming
    // `.tar.zst` platform ceiling enforce exact inclusive boundaries and clean up scratch on error.
    let pack_src = work.path().join("pack-src");
    let claude_body = format!(
        "{}\n",
        json!({"type": "user", "sessionId": CLAUDE_ID, "message": {"role": "user", "content": "limit boundary payload"}})
    );
    write_file(&pack_src, &claude_rel, claude_body.as_bytes());
    let baseline =
        pack_extracted_session_archive(&pack_src, &claude, &scratch, &mut Vec::new()).unwrap();
    assert_eq!(baseline.stored_bytes, claude_body.len() as u64);

    let exact = pack_extracted_session_archive_with_limits(
        &pack_src,
        &claude,
        &scratch,
        &mut Vec::new(),
        baseline.stored_bytes,
        baseline.compressed_bytes,
    )
    .unwrap();
    assert_eq!(exact, baseline);

    let extracted_cap_err = pack_extracted_session_archive_with_limits(
        &pack_src,
        &claude,
        &scratch,
        &mut Vec::new(),
        baseline.stored_bytes - 1,
        baseline.compressed_bytes,
    )
    .unwrap_err();
    assert!(
        matches!(&extracted_cap_err, SessionArchiveError::LimitExceeded(_)),
        "unexpected post-copy_to limit error: {extracted_cap_err:?}"
    );

    let compressed_cap_err = pack_extracted_session_archive_with_limits(
        &pack_src,
        &claude,
        &scratch,
        &mut Vec::new(),
        baseline.stored_bytes,
        baseline.compressed_bytes - 1,
    )
    .unwrap_err();
    assert!(
        matches!(&compressed_cap_err, SessionArchiveError::LimitExceeded(msg) if msg.contains("compressed session archive")),
        "unexpected compressed-limit error: {compressed_cap_err:?}"
    );
    assert_eq!(fs::read_dir(&scratch).unwrap().count(), 0);
}
