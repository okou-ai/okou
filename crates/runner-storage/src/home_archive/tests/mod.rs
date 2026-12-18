//! Comprehensive offline Home archive tests on real ext4 and host filesystem fixtures.

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Cursor, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::{FileExt, MetadataExt, PermissionsExt, symlink};
use std::path::{Path, PathBuf};
use std::process::Command;

use guest_contracts::session_source::SessionSource;
use runner_types::ids::RunId;
use rusqlite::Connection;
use rustix::fs::{Timespec, Timestamps};
use serde_json::json;
use sha2::{Digest, Sha256};
use tempfile::TempDir;

use super::ext4::Ext4Image;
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

fn write_file(root: &Path, rel: &str, bytes: &[u8]) -> PathBuf {
    let path = root.join(rel);
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).unwrap();
    }
    fs::write(&path, bytes).unwrap();
    path
}

fn claude_jsonl(id: &str) -> Vec<u8> {
    let line1 = json!({
        "type": "user",
        "sessionId": id,
        "cwd": "/home/user/workspace",
        "message": {"role": "user", "content": "hello claude"}
    });
    let line2 = json!({
        "type": "assistant",
        "sessionId": id,
        "message": {"role": "assistant", "content": [{"type": "text", "text": "world"}]}
    });
    format!("{line1}\n{line2}\n").into_bytes()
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
        "payload": {
            "type": "user_message",
            "message": "hello codex",
            "images": [],
            "local_images": [],
            "text_elements": []
        }
    });
    format!("{header}\n{msg}\n").into_bytes()
}

fn pi_jsonl(id: &str) -> Vec<u8> {
    let header = json!({
        "type": "session",
        "version": 3,
        "id": id,
        "timestamp": STAMP,
        "cwd": "/home/user/workspace"
    });
    let msg = json!({
        "type": "message",
        "id": "m1",
        "parentId": null,
        "timestamp": STAMP,
        "message": {"role": "user", "content": "hello pi"}
    });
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
    // Write a WAL-only commit that has NOT been checkpointed back into `.db`.
    conn.execute(
        "INSERT INTO events (body) VALUES (?1)",
        ["wal-only-committed-row"],
    )
    .unwrap();
    // Leave -wal non-empty by intentionally cloning the raw WAL before dropping `conn`
    // (dropping the last SQLite connection auto-checkpoints on close!).
    let wal_path = PathBuf::from(format!("{}-wal", db_path.display()));
    let shm_path = PathBuf::from(format!("{}-shm", db_path.display()));
    let wal_bytes = fs::read(&wal_path).unwrap();
    assert!(!wal_bytes.is_empty(), "WAL must contain uncommitted frames");
    let db_bytes_before_close = fs::read(&db_path).unwrap();
    let shm_bytes = fs::read(&shm_path).unwrap_or_default();
    drop(conn);
    // Restore the pre-close raw `.db` + `-wal` + `-shm` pair to simulate an uncheckpointed WAL.
    fs::write(&db_path, db_bytes_before_close).unwrap();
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
    let codex_zst_plain = codex_jsonl(CODEX_ZST_ID);
    let codex_zst_compressed = zstd::stream::encode_all(Cursor::new(&codex_zst_plain), 3).unwrap();
    write_file(
        root,
        &format!(".codex/sessions/2026/12/15/rollout-2026-12-15T11-00-00-{CODEX_ZST_ID}.jsonl.zst"),
        &codex_zst_compressed,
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

fn contains_bytes(haystack: &[u8], needle: &[u8]) -> bool {
    haystack.windows(needle.len()).any(|w| w == needle)
}

fn set_mtime(path: &Path, secs: i64, nanos: u32) {
    let f = File::open(path).unwrap();
    let ts = Timespec {
        tv_sec: secs,
        tv_nsec: i64::from(nanos),
    };
    rustix::fs::futimens(
        &f,
        &Timestamps {
            last_access: ts,
            last_modification: ts,
        },
    )
    .unwrap();
}

fn decompress_zstd(bytes: &[u8]) -> Vec<u8> {
    zstd::stream::decode_all(Cursor::new(bytes)).unwrap()
}

fn build_custom_archive(
    header: &HomeArchiveHeader,
    manifest: Option<&HomeArchiveManifest>,
    write_entries: impl FnOnce(&mut tar::Builder<&mut Vec<u8>>),
) -> Vec<u8> {
    let mut tar_buf = Vec::new();
    {
        let mut builder = tar::Builder::new(&mut tar_buf);
        let h_bytes = serde_json::to_vec(header).unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path(HOME_ARCHIVE_HEADER_ENTRY).unwrap();
        h.set_mode(0o444);
        h.set_uid(0);
        h.set_gid(0);
        h.set_mtime(0);
        h.set_size(h_bytes.len() as u64);
        h.set_cksum();
        builder.append(&h, h_bytes.as_slice()).unwrap();

        write_entries(&mut builder);

        if let Some(m) = manifest {
            let m_bytes = serde_json::to_vec(m).unwrap();
            let mut mh = tar::Header::new_ustar();
            mh.set_entry_type(tar::EntryType::Regular);
            mh.set_path(HOME_ARCHIVE_MANIFEST_ENTRY).unwrap();
            mh.set_mode(0o444);
            mh.set_uid(0);
            mh.set_gid(0);
            mh.set_mtime(0);
            mh.set_size(m_bytes.len() as u64);
            mh.set_cksum();
            builder.append(&mh, m_bytes.as_slice()).unwrap();
        }
        builder.finish().unwrap();
    }
    zstd::stream::encode_all(Cursor::new(tar_buf), 3).unwrap()
}

fn default_header(kind: HomeBackupKind, run_id: RunId) -> HomeArchiveHeader {
    HomeArchiveHeader {
        archive_version: HOME_ARCHIVE_VERSION,
        home_layout: HOME_ARCHIVE_HOME_LAYOUT.to_owned(),
        home_format_version: HOME_ARCHIVE_HOME_FORMAT_VERSION,
        backup_kind: kind,
        source_run_id: run_id,
        logical_image_size_bytes: 32 * 1024 * 1024,
    }
}

fn assert_dir_has_no_leftovers(dir: &Path, expected_names: &[&str]) {
    let mut actual: Vec<String> = fs::read_dir(dir)
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .collect();
    actual.sort();
    let mut expected: Vec<String> = expected_names.iter().map(|s| (*s).to_owned()).collect();
    expected.sort();
    assert_eq!(
        actual,
        expected,
        "unexpected leftover files in {}",
        dir.display()
    );
}

#[test]
fn full_ext4_round_trip_preserves_files_sparse_links_mtimes_sanitization_and_all_four_clis() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    fs::create_dir_all(&src_dir).unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    // 1. All four CLIs (5 total Sessions including compressed Codex + WAL Antigravity).
    populate_all_four_sessions(&src_dir);

    // 2. User files, executable permissions, nanosecond mtime, read-only dir, hardlink, symlinks.
    let notes = write_file(&src_dir, "workspace/notes.txt", b"important user notes\n");
    set_mtime(&notes, 1_734_170_400, 123_456_789);
    let script = write_file(&src_dir, "workspace/run.sh", b"#!/bin/sh\necho hi\n");
    fs::set_permissions(&script, fs::Permissions::from_mode(0o755)).unwrap();
    fs::hard_link(&notes, src_dir.join("workspace/notes-hardlink.txt")).unwrap();

    // Relative symlink inside Home and managed v4 absolute symlink inside /home/user.
    fs::create_dir_all(src_dir.join(".agents/memory")).unwrap();
    write_file(&src_dir, ".agents/memory/MEMORY.md", b"# Memory\n");
    symlink("../notes.txt", src_dir.join("workspace/sub-link")).unwrap();
    fs::create_dir_all(src_dir.join(".codex")).unwrap();
    symlink("/home/user/.agents/memory", src_dir.join(".codex/memories")).unwrap();

    // Read-only directory containing a file.
    write_file(&src_dir, "readonly/immutable.txt", b"frozen");
    fs::set_permissions(src_dir.join("readonly"), fs::Permissions::from_mode(0o555)).unwrap();

    // Large HTree directory (> 1,100 entries) to verify ext4 dir_index multi-block traversal.
    let many_dir = src_dir.join("many");
    fs::create_dir_all(&many_dir).unwrap();
    for i in 0..1100u32 {
        fs::write(many_dir.join(format!("item-{i:04}.txt")), format!("v{i}")).unwrap();
    }

    // Sparse regular file (20 MiB logical, only 8 KiB written across two extents) + all-hole file (8 MiB).
    let sparse_path = src_dir.join("workspace/sparse.bin");
    {
        let mut f = File::create(&sparse_path).unwrap();
        f.write_all(b"SPARSE-HEAD-DATA").unwrap();
        f.seek(SeekFrom::Start(16 * 1024 * 1024)).unwrap();
        f.write_all(b"SPARSE-TAIL-DATA").unwrap();
        f.set_len(20 * 1024 * 1024).unwrap();
    }
    let all_hole_path = src_dir.join("workspace/all-holes.bin");
    {
        let f = File::create(&all_hole_path).unwrap();
        f.set_len(8 * 1024 * 1024).unwrap();
    }

    // 3. Forbidden managed sentinels + deleted-file sentinel + excluded mount sentinel.
    let deleted_sentinel = b"DELETED_EXT4_BLOCK_SENTINEL_9f3c2a1b";
    let codex_auth_sentinel = b"CODEX_AUTH_SECRET_SENTINEL_4e8d1a0c";
    let agy_oauth_sentinel = b"AGY_OAUTH_SECRET_SENTINEL_7b2e6f9d";
    let run_input_sentinel = b"PRIVATE_RUN_INPUT_SENTINEL_3c9a5e1f";
    let mount_sentinel = b"UNRELATED_MOUNT_SENTINEL_8d4b2c7e";

    write_file(&src_dir, "deleted-secret.txt", deleted_sentinel);
    write_file(&src_dir, ".codex/auth.json", codex_auth_sentinel);
    write_file(
        &src_dir,
        ".gemini/antigravity-cli/antigravity-oauth-token",
        agy_oauth_sentinel,
    );
    write_file(
        &src_dir,
        ".vm0/guest-agent/runs/run-xyz/secret.json",
        run_input_sentinel,
    );
    write_file(&src_dir, "extra-mount/secret.txt", mount_sentinel);

    let src_img = work.path().join("source.ext4");
    build_ext4_image(&src_dir, &src_img, 64 * 1024 * 1024, owner());
    // Restore writable perm on src_dir/readonly so TempDir drop cleans up cleanly.
    fs::set_permissions(src_dir.join("readonly"), fs::Permissions::from_mode(0o755)).unwrap();

    // Unlink deleted-secret.txt via debugfs while keeping its literal bytes in raw unallocated blocks,
    // and populate sub-second mtime_extra on notes.txt (e2fsprogs 1.47 mkfs.ext4 -d zeroes mtime_extra).
    debugfs_rm(&src_img, "/deleted-secret.txt");
    let mtime_extra_val = 123_456_789u32 << 2;
    let set_mtime_out = Command::new("debugfs")
        .args([
            "-w",
            "-R",
            &format!("set_inode_field /workspace/notes.txt mtime_extra {mtime_extra_val}"),
        ])
        .arg(&src_img)
        .output()
        .unwrap();
    assert!(
        set_mtime_out.status.success(),
        "debugfs set_inode_field failed: {}",
        String::from_utf8_lossy(&set_mtime_out.stderr)
    );
    let raw_src_img = fs::read(&src_img).unwrap();
    assert!(
        contains_bytes(&raw_src_img, deleted_sentinel),
        "test fixture must retain deleted sentinel in raw unallocated ext4 blocks"
    );

    // 4. Export Full archive directly from ext4 image.
    let mut archive_bytes = Vec::new();
    let export_req = HomeExportRequest {
        source_run_id: run_id_a(),
        backup_kind: HomeBackupKind::Full,
        selected_session: Some(SessionSource::Antigravity(AGY_ID.to_owned())),
        owner_policy: owner(),
        encoding: ArchiveEncoding::default(),
        exclusions: ExportExclusions {
            excluded_mounts: vec![PathBuf::from("/home/user/extra-mount")],
        },
        logical_image_size_bytes: None,
        scratch_dir: scratch.clone(),
    };
    let exported = export_ext4_home_archive(&src_img, &export_req, &mut archive_bytes).unwrap();

    assert_eq!(exported.header.archive_version, HOME_ARCHIVE_VERSION);
    assert_eq!(exported.header.home_layout, HOME_ARCHIVE_HOME_LAYOUT);
    assert_eq!(
        exported.header.home_format_version,
        HOME_ARCHIVE_HOME_FORMAT_VERSION
    );
    assert_eq!(exported.header.backup_kind, HomeBackupKind::Full);
    assert_eq!(exported.header.source_run_id, run_id_a());
    assert_eq!(exported.manifest.sessions.len(), 5);
    // Compressed archive must stay small despite 28 MiB of sparse logical files.
    assert!(
        exported.compressed_bytes < 2 * 1024 * 1024,
        "sparse files should not bloat archive (got {} bytes)",
        exported.compressed_bytes
    );

    // Verify compressed Codex rollout reports decoded_bytes > stored_bytes.
    let codex_zst_proof = exported
        .manifest
        .sessions
        .iter()
        .find(|p| p.relative_path.ends_with(".jsonl.zst"))
        .unwrap();
    assert!(codex_zst_proof.decoded_bytes > codex_zst_proof.stored_bytes);

    // Verify NONE of the forbidden or deleted sentinels leaked into the decompressed archive stream.
    let raw_tar = decompress_zstd(&archive_bytes);
    for (label, sentinel) in [
        ("deleted", deleted_sentinel.as_slice()),
        ("codex auth", codex_auth_sentinel.as_slice()),
        ("agy oauth", agy_oauth_sentinel.as_slice()),
        ("run input", run_input_sentinel.as_slice()),
        ("excluded mount", mount_sentinel.as_slice()),
    ] {
        assert!(
            !contains_bytes(&raw_tar, sentinel),
            "forbidden {label} sentinel leaked into archive bytes"
        );
    }

    // 5. Import to a fresh ext4 image and verify with e2fsck + raw sentinel scan + Ext4Image readback.
    let restored_img = work.path().join("restored.ext4");
    let import_req = HomeImportRequest {
        expected_source_run_id: run_id_a(),
        expected_kind: Some(HomeBackupKind::Full),
        owner_policy: owner(),
        limits: HomeImportLimits::default(),
        scratch_dir: scratch.clone(),
    };
    let (imp_header, imp_manifest) = import_home_archive_to_ext4_image(
        Cursor::new(&archive_bytes),
        &restored_img,
        None,
        &import_req,
    )
    .unwrap();
    assert_eq!(imp_header, exported.header);
    assert_eq!(imp_manifest, exported.manifest);
    assert_e2fsck_clean(&restored_img);

    let raw_restored_img = fs::read(&restored_img).unwrap();
    assert!(!contains_bytes(&raw_restored_img, deleted_sentinel));
    assert!(!contains_bytes(&raw_restored_img, codex_auth_sentinel));
    assert!(!contains_bytes(&raw_restored_img, agy_oauth_sentinel));
    assert!(!contains_bytes(&raw_restored_img, run_input_sentinel));
    assert!(!contains_bytes(&raw_restored_img, mount_sentinel));

    // Also import to a clean directory and inspect every restored attribute directly.
    let restored_dir = work.path().join("restored-dir");
    import_home_archive_to_clean_dir(Cursor::new(&archive_bytes), &restored_dir, &import_req)
        .unwrap();

    // Check nanosecond mtime, executable mode, read-only dir mode, hardlink inode equality, symlinks.
    let notes_meta = fs::symlink_metadata(restored_dir.join("workspace/notes.txt")).unwrap();
    let hardlink_meta =
        fs::symlink_metadata(restored_dir.join("workspace/notes-hardlink.txt")).unwrap();
    assert_eq!(notes_meta.ino(), hardlink_meta.ino());
    assert_eq!(notes_meta.nlink(), 2);
    assert_eq!(notes_meta.mtime(), 1_734_170_400);
    assert_eq!(notes_meta.mtime_nsec(), 123_456_789);

    let script_meta = fs::symlink_metadata(restored_dir.join("workspace/run.sh")).unwrap();
    assert_eq!(script_meta.mode() & 0o7777, 0o755);

    let ro_meta = fs::symlink_metadata(restored_dir.join("readonly")).unwrap();
    assert_eq!(ro_meta.mode() & 0o7777, 0o555);
    assert_eq!(
        fs::read(restored_dir.join("readonly/immutable.txt")).unwrap(),
        b"frozen"
    );
    fs::set_permissions(
        restored_dir.join("readonly"),
        fs::Permissions::from_mode(0o755),
    )
    .unwrap();

    assert_eq!(
        fs::read_link(restored_dir.join("workspace/sub-link")).unwrap(),
        PathBuf::from("../notes.txt")
    );
    assert_eq!(
        fs::read_link(restored_dir.join(".codex/memories")).unwrap(),
        PathBuf::from("/home/user/.agents/memory")
    );

    // Verify all 1,100 HTree directory items survived intact.
    for i in [0u32, 549, 1099] {
        assert_eq!(
            fs::read_to_string(restored_dir.join(format!("many/item-{i:04}.txt"))).unwrap(),
            format!("v{i}")
        );
    }

    // Verify sparse files preserved logical size, exact bytes, AND sparse disk allocation.
    let restored_sparse = restored_dir.join("workspace/sparse.bin");
    let sparse_meta = fs::symlink_metadata(&restored_sparse).unwrap();
    assert_eq!(sparse_meta.len(), 20 * 1024 * 1024);
    assert!(
        sparse_meta.blocks() * 512 < 1024 * 1024,
        "restored sparse file should stay sparse (allocated {} bytes)",
        sparse_meta.blocks() * 512
    );
    let f = File::open(&restored_sparse).unwrap();
    let mut head = [0u8; 16];
    let mut mid = [0u8; 16];
    let mut tail = [0u8; 16];
    f.read_exact_at(&mut head, 0).unwrap();
    f.read_exact_at(&mut mid, 8 * 1024 * 1024).unwrap();
    f.read_exact_at(&mut tail, 16 * 1024 * 1024).unwrap();
    assert_eq!(&head, b"SPARSE-HEAD-DATA");
    assert_eq!(&mid, &[0u8; 16]);
    assert_eq!(&tail, b"SPARSE-TAIL-DATA");

    let all_hole_meta = fs::symlink_metadata(restored_dir.join("workspace/all-holes.bin")).unwrap();
    assert_eq!(all_hole_meta.len(), 8 * 1024 * 1024);
    assert_eq!(all_hole_meta.blocks(), 0);

    // Verify Antigravity WAL-only row survived in standalone DB without -wal/-shm sidecars.
    let agy_db = restored_dir.join(format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db"));
    assert!(agy_db.exists());
    assert!(!PathBuf::from(format!("{}-wal", agy_db.display())).exists());
    assert!(!PathBuf::from(format!("{}-shm", agy_db.display())).exists());
    let conn = Connection::open(&agy_db).unwrap();
    let rows: Vec<String> = conn
        .prepare("SELECT body FROM events ORDER BY id")
        .unwrap()
        .query_map([], |row| row.get(0))
        .unwrap()
        .map(Result::unwrap)
        .collect();
    assert_eq!(rows, vec!["base-row", "wal-only-committed-row"]);
}

#[test]
fn session_only_ext4_round_trip_for_all_four_clis() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    fs::create_dir_all(&src_dir).unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let sessions = populate_all_four_sessions(&src_dir);
    write_file(
        &src_dir,
        "workspace/user-file.txt",
        b"must not appear in session backup",
    );
    write_file(&src_dir, ".codex/auth.json", b"secret-token");

    let src_img = work.path().join("source.ext4");
    build_ext4_image(&src_dir, &src_img, 32 * 1024 * 1024, owner());

    for (idx, session) in sessions.into_iter().enumerate() {
        let mut archive = Vec::new();
        let export_req = HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Session,
            selected_session: Some(session.clone()),
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: None,
            scratch_dir: scratch.clone(),
        };
        let exported = export_ext4_home_archive(&src_img, &export_req, &mut archive).unwrap();
        assert_eq!(exported.header.backup_kind, HomeBackupKind::Session);
        assert_eq!(exported.manifest.sessions.len(), 1);

        let restored_img = work.path().join(format!("session-{idx}.ext4"));
        let import_req = HomeImportRequest {
            expected_source_run_id: run_id_a(),
            expected_kind: Some(HomeBackupKind::Session),
            owner_policy: owner(),
            limits: HomeImportLimits::default(),
            scratch_dir: scratch.clone(),
        };
        let (_, manifest) = import_home_archive_to_ext4_image(
            Cursor::new(&archive),
            &restored_img,
            None,
            &import_req,
        )
        .unwrap();
        assert_e2fsck_clean(&restored_img);
        assert_eq!(manifest.sessions.len(), 1);

        // Inspect restored ext4 directly: must contain ONLY the selected Session + ancestor dirs (plus lost+found from mkfs).
        let img = Ext4Image::open(File::open(&restored_img).unwrap()).unwrap();
        let live = img
            .walk_live_entries(|p| p == Path::new("lost+found"))
            .unwrap();
        let reg_paths: Vec<PathBuf> = live
            .iter()
            .filter(|e| matches!(e.kind, super::ext4::Ext4LiveKind::Regular { .. }))
            .map(|e| e.relative_path.clone())
            .collect();
        assert_eq!(
            reg_paths,
            vec![PathBuf::from(&manifest.sessions[0].relative_path)]
        );
    }
}

#[test]
fn source_run_id_uniqueness_and_encoding_independence() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    fs::create_dir_all(&src_dir).unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    write_file(
        &src_dir,
        &format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl"),
        &claude_jsonl(CLAUDE_ID),
    );
    write_file(&src_dir, "workspace/hello.txt", b"same content across runs");
    let src_img = work.path().join("source.ext4");
    build_ext4_image(&src_dir, &src_img, 16 * 1024 * 1024, owner());

    for kind in [HomeBackupKind::Full, HomeBackupKind::Session] {
        let mut bytes_run_a = Vec::new();
        let mut bytes_run_b = Vec::new();
        let mut bytes_run_a_alt_encoding = Vec::new();

        let selected = Some(SessionSource::ClaudeCode(CLAUDE_ID.to_owned()));
        let exp_a = export_ext4_home_archive(
            &src_img,
            &HomeExportRequest {
                source_run_id: run_id_a(),
                backup_kind: kind,
                selected_session: selected.clone(),
                owner_policy: owner(),
                encoding: ArchiveEncoding {
                    zstd_level: 1,
                    zstd_workers: 1,
                },
                exclusions: ExportExclusions::default(),
                logical_image_size_bytes: None,
                scratch_dir: scratch.clone(),
            },
            &mut bytes_run_a,
        )
        .unwrap();

        let exp_b = export_ext4_home_archive(
            &src_img,
            &HomeExportRequest {
                source_run_id: run_id_b(),
                backup_kind: kind,
                selected_session: selected.clone(),
                owner_policy: owner(),
                encoding: ArchiveEncoding {
                    zstd_level: 1,
                    zstd_workers: 1,
                },
                exclusions: ExportExclusions::default(),
                logical_image_size_bytes: None,
                scratch_dir: scratch.clone(),
            },
            &mut bytes_run_b,
        )
        .unwrap();

        let exp_a_alt = export_ext4_home_archive(
            &src_img,
            &HomeExportRequest {
                source_run_id: run_id_a(),
                backup_kind: kind,
                selected_session: selected,
                owner_policy: owner(),
                encoding: ArchiveEncoding {
                    zstd_level: 9,
                    zstd_workers: 4,
                },
                exclusions: ExportExclusions::default(),
                logical_image_size_bytes: None,
                scratch_dir: scratch.clone(),
            },
            &mut bytes_run_a_alt_encoding,
        )
        .unwrap();

        // Identical files & Session ID from different Runs must produce different archive bytes.
        assert_ne!(bytes_run_a, bytes_run_b);
        assert_ne!(exp_a.compressed_sha256, exp_b.compressed_sha256);

        // Wrong expected sourceRunId must be rejected with zero partial target.
        let bad_target_dir = work.path().join(format!("bad-run-{kind:?}"));
        fs::create_dir_all(&bad_target_dir).unwrap();
        let bad_img = bad_target_dir.join("out.ext4");
        let err = import_home_archive_to_ext4_image(
            Cursor::new(&bytes_run_a),
            &bad_img,
            None,
            &HomeImportRequest {
                expected_source_run_id: run_id_b(),
                expected_kind: Some(kind),
                owner_policy: owner(),
                limits: HomeImportLimits::default(),
                scratch_dir: scratch.clone(),
            },
        )
        .unwrap_err();
        assert!(matches!(err, HomeArchiveError::SourceRunMismatch { .. }));
        assert_dir_has_no_leftovers(&bad_target_dir, &[]);

        // Re-export with different zstd level/workers decodes to identical header, manifest, and files.
        let dir1 = work.path().join(format!("enc1-{kind:?}"));
        let dir2 = work.path().join(format!("enc2-{kind:?}"));
        let req = HomeImportRequest {
            expected_source_run_id: run_id_a(),
            expected_kind: Some(kind),
            owner_policy: owner(),
            limits: HomeImportLimits::default(),
            scratch_dir: scratch.clone(),
        };
        let (h1, m1) =
            import_home_archive_to_clean_dir(Cursor::new(&bytes_run_a), &dir1, &req).unwrap();
        let (h2, m2) =
            import_home_archive_to_clean_dir(Cursor::new(&bytes_run_a_alt_encoding), &dir2, &req)
                .unwrap();
        assert_eq!(h1, h2);
        assert_eq!(m1, m2);
        assert_eq!(exp_a.manifest, exp_a_alt.manifest);
    }
}

#[test]
fn preserves_70_mib_session_in_100_mib_and_exact_128_mib_homes() {
    let work = TempDir::new().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    // Build a real valid >70 MiB Antigravity SQLite Session (matching #57033's large-session
    // fixture pattern: no size cap or pruning, fast C integrity_check even in debug builds).
    let target_session_bytes: u64 = 70 * 1024 * 1024;
    let session_rel = format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db");
    let src_dir = work.path().join("src-70m");
    let session_path = src_dir.join(&session_rel);
    fs::create_dir_all(session_path.parent().unwrap()).unwrap();
    {
        let conn = Connection::open(&session_path).unwrap();
        conn.execute_batch(
            "CREATE TABLE messages(body BLOB);
             WITH RECURSIVE rows(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM rows WHERE n<1130)
             INSERT INTO messages SELECT zeroblob(65536) FROM rows;",
        )
        .unwrap();
    }
    let expected_session_len = fs::metadata(&session_path).unwrap().len();
    assert!(
        expected_session_len >= target_session_bytes,
        "expected >= 70 MiB session, got {expected_session_len}"
    );
    let mut session_hasher = Sha256::new();
    let mut f = File::open(&session_path).unwrap();
    let mut buf = vec![0u8; 64 * 1024];
    loop {
        let n = f.read(&mut buf).unwrap();
        if n == 0 {
            break;
        }
        session_hasher.update(&buf[..n]);
    }
    let expected_session_sha = hex::encode(session_hasher.finalize());
    write_file(
        &src_dir,
        "workspace/readme.txt",
        b"alongside 70 MiB session",
    );

    for (label, home_size_bytes) in [
        ("100mib", 100 * 1024 * 1024u64),
        ("128mib", 128 * 1024 * 1024u64),
    ] {
        let src_img = work.path().join(format!("home-{label}.ext4"));
        build_ext4_image(&src_dir, &src_img, home_size_bytes, owner());
        assert_eq!(fs::metadata(&src_img).unwrap().len(), home_size_bytes);

        for kind in [HomeBackupKind::Full, HomeBackupKind::Session] {
            let mut archive = Vec::new();
            let exported = export_ext4_home_archive(
                &src_img,
                &HomeExportRequest {
                    source_run_id: run_id_a(),
                    backup_kind: kind,
                    selected_session: Some(SessionSource::Antigravity(AGY_ID.to_owned())),
                    owner_policy: owner(),
                    encoding: ArchiveEncoding {
                        zstd_level: 1,
                        zstd_workers: 2,
                    },
                    exclusions: ExportExclusions::default(),
                    logical_image_size_bytes: None,
                    scratch_dir: scratch.clone(),
                },
                &mut archive,
            )
            .unwrap();

            assert_eq!(exported.header.logical_image_size_bytes, home_size_bytes);
            assert_eq!(exported.manifest.sessions.len(), 1);
            assert_eq!(
                exported.manifest.sessions[0].stored_bytes,
                expected_session_len
            );
            assert_eq!(
                exported.manifest.sessions[0].decoded_bytes,
                expected_session_len
            );
            assert_eq!(exported.manifest.sessions[0].sha256, expected_session_sha);

            let restored_img = work.path().join(format!("restored-{label}-{kind:?}.ext4"));
            let (_, manifest) = import_home_archive_to_ext4_image(
                Cursor::new(&archive),
                &restored_img,
                None,
                &HomeImportRequest {
                    expected_source_run_id: run_id_a(),
                    expected_kind: Some(kind),
                    owner_policy: owner(),
                    limits: HomeImportLimits::default(),
                    scratch_dir: scratch.clone(),
                },
            )
            .unwrap();

            assert_e2fsck_clean(&restored_img);
            assert_eq!(fs::metadata(&restored_img).unwrap().len(), home_size_bytes);
            assert_eq!(manifest.sessions[0].stored_bytes, expected_session_len);
            assert_eq!(manifest.sessions[0].sha256, expected_session_sha);
        }
    }

    // Also verify a Home containing exact 128 MiB of live file data (70+ MiB Session + user filler).
    let exact_128m_dir = work.path().join("src-exact-128m-live");
    let exact_session_dst = exact_128m_dir.join(&session_rel);
    fs::create_dir_all(exact_session_dst.parent().unwrap()).unwrap();
    fs::copy(&session_path, &exact_session_dst).unwrap();
    let filler_bytes = (128 * 1024 * 1024u64) - expected_session_len;
    let filler_path = exact_128m_dir.join("workspace/filler.bin");
    fs::create_dir_all(filler_path.parent().unwrap()).unwrap();
    {
        let mut filler = File::create(&filler_path).unwrap();
        let block = vec![0xA5u8; 64 * 1024];
        let mut remaining = filler_bytes;
        while remaining > 0 {
            let chunk = usize::try_from(remaining)
                .unwrap_or(block.len())
                .min(block.len());
            filler.write_all(&block[..chunk]).unwrap();
            remaining -= chunk as u64;
        }
    }
    let mut exact_archive = Vec::new();
    let exact_exported = export_directory_home_archive(
        &exact_128m_dir,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: Some(SessionSource::Antigravity(AGY_ID.to_owned())),
            owner_policy: owner(),
            encoding: ArchiveEncoding {
                zstd_level: 1,
                zstd_workers: 2,
            },
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: Some(256 * 1024 * 1024),
            scratch_dir: scratch.clone(),
        },
        &mut exact_archive,
    )
    .unwrap();
    assert_eq!(
        exact_exported.manifest.total_logical_bytes,
        128 * 1024 * 1024
    );
    assert_eq!(
        exact_exported.manifest.sessions[0].stored_bytes,
        expected_session_len
    );
    assert_eq!(
        exact_exported.manifest.sessions[0].sha256,
        expected_session_sha
    );
    let exact_restored = work.path().join("restored-exact-128m-live");
    let (_, exact_manifest) = import_home_archive_to_clean_dir(
        Cursor::new(&exact_archive),
        &exact_restored,
        &HomeImportRequest {
            expected_source_run_id: run_id_a(),
            expected_kind: Some(HomeBackupKind::Full),
            owner_policy: owner(),
            limits: HomeImportLimits::default(),
            scratch_dir: scratch,
        },
    )
    .unwrap();
    assert_eq!(exact_manifest.total_logical_bytes, 128 * 1024 * 1024);
    assert_eq!(
        exact_manifest.sessions[0].stored_bytes,
        expected_session_len
    );
    assert_eq!(exact_manifest.sessions[0].sha256, expected_session_sha);
}

#[test]
fn directory_export_round_trip_and_rejects_fifo_and_setuid() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    fs::create_dir_all(&src_dir).unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    populate_all_four_sessions(&src_dir);
    let data_file = write_file(&src_dir, "workspace/data.txt", b"hello dir export");
    set_mtime(&data_file, 1_734_170_400, 987_654_321);
    write_file(&src_dir, ".codex/auth.json", b"secret-must-exclude");
    let sparse_path = src_dir.join("workspace/dir-sparse.bin");
    {
        let mut f = File::create(&sparse_path).unwrap();
        f.write_all(b"DIR-SPARSE").unwrap();
        f.set_len(4 * 1024 * 1024).unwrap();
    }

    let mut archive = Vec::new();
    let exported = export_directory_home_archive(
        &src_dir,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: Some(32 * 1024 * 1024),
            scratch_dir: scratch.clone(),
        },
        &mut archive,
    )
    .unwrap();
    assert_eq!(exported.manifest.sessions.len(), 5);

    let out_dir = work.path().join("out");
    import_home_archive_to_clean_dir(
        Cursor::new(&archive),
        &out_dir,
        &HomeImportRequest {
            expected_source_run_id: run_id_a(),
            expected_kind: Some(HomeBackupKind::Full),
            owner_policy: owner(),
            limits: HomeImportLimits::default(),
            scratch_dir: scratch.clone(),
        },
    )
    .unwrap();
    assert!(!out_dir.join(".codex/auth.json").exists());
    let restored_data_meta = fs::symlink_metadata(out_dir.join("workspace/data.txt")).unwrap();
    assert_eq!(restored_data_meta.mtime(), 1_734_170_400);
    assert_eq!(restored_data_meta.mtime_nsec(), 987_654_321);
    assert_eq!(
        fs::symlink_metadata(out_dir.join("workspace/dir-sparse.bin"))
            .unwrap()
            .len(),
        4 * 1024 * 1024
    );

    // Reject FIFO without silent data loss.
    let fifo_dir = work.path().join("fifo-src");
    fs::create_dir_all(&fifo_dir).unwrap();
    nix::unistd::mkfifo(
        &fifo_dir.join("pipe"),
        nix::sys::stat::Mode::from_bits_truncate(0o600),
    )
    .unwrap();
    let err = export_directory_home_archive(
        &fifo_dir,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: Some(16 * 1024 * 1024),
            scratch_dir: scratch.clone(),
        },
        &mut Vec::new(),
    )
    .unwrap_err();
    assert!(matches!(err, HomeArchiveError::UnsupportedEntry(_)));

    // Reject setuid bit.
    let suid_dir = work.path().join("suid-src");
    let suid_file = write_file(&suid_dir, "bin", b"elf");
    fs::set_permissions(&suid_file, fs::Permissions::from_mode(0o4755)).unwrap();
    let err = export_directory_home_archive(
        &suid_dir,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: Some(16 * 1024 * 1024),
            scratch_dir: scratch,
        },
        &mut Vec::new(),
    )
    .unwrap_err();
    assert!(matches!(err, HomeArchiveError::UnsupportedEntry(_)));
}

#[test]
fn malformed_archives_fail_closed_with_zero_partial_home() {
    let work = TempDir::new().unwrap();
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();
    let base_req = HomeImportRequest {
        expected_source_run_id: run_id_a(),
        expected_kind: None,
        owner_policy: owner(),
        limits: HomeImportLimits::default(),
        scratch_dir: scratch.clone(),
    };

    let make_valid_header = || default_header(HomeBackupKind::Full, run_id_a());
    let policy = owner();

    // Helper to assert rejection leaves target directory completely empty.
    let assert_rejected = |name: &str,
                           bytes: &[u8],
                           req: &HomeImportRequest,
                           check: fn(&HomeArchiveError) -> bool| {
        let target_parent = work.path().join(format!("reject-{name}"));
        fs::create_dir_all(&target_parent).unwrap();
        let target_img = target_parent.join("out.ext4");
        let err = import_home_archive_to_ext4_image(Cursor::new(bytes), &target_img, None, req)
            .expect_err(&format!("case {name} must fail"));
        assert!(
            check(&err),
            "case {name} returned unexpected error: {err:?}"
        );
        assert_dir_has_no_leftovers(&target_parent, &[]);
    };

    // 1. Incompatible archiveVersion
    let mut bad_ver = make_valid_header();
    bad_ver.archive_version = 99;
    let a = build_custom_archive(&bad_ver, None, |_| {});
    assert_rejected("version", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::IncompatibleArchive(_))
    });

    // 2. Incompatible homeLayout
    let mut bad_layout = make_valid_header();
    bad_layout.home_layout = "home-drive-v99".into();
    let a = build_custom_archive(&bad_layout, None, |_| {});
    assert_rejected("layout", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::IncompatibleArchive(_))
    });

    // 3. Incompatible homeFormatVersion
    let mut bad_fmt = make_valid_header();
    bad_fmt.home_format_version = 3;
    let a = build_custom_archive(&bad_fmt, None, |_| {});
    assert_rejected("format-version", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::IncompatibleArchive(_))
    });

    // 4. Backup kind mismatch
    let a = build_custom_archive(&make_valid_header(), None, |_| {});
    let mut session_req = base_req.clone();
    session_req.expected_kind = Some(HomeBackupKind::Session);
    assert_rejected("kind-mismatch", &a, &session_req, |e| {
        matches!(e, HomeArchiveError::BackupKindMismatch { .. })
    });

    // 5. Path traversal via PAX path (`home/../escape.txt`)
    let a = build_custom_archive(&make_valid_header(), None, |b| {
        b.append_pax_extensions([("path", b"home/../escape.txt".as_slice())])
            .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("home/placeholder").unwrap();
        h.set_mode(0o644);
        h.set_uid(u64::from(policy.uid));
        h.set_gid(u64::from(policy.gid));
        h.set_size(3);
        h.set_cksum();
        b.append(&h, b"bad".as_slice()).unwrap();
    });
    assert_rejected("traversal", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::InvalidPath(_))
    });

    // 6. Escaping absolute symlink (`home/evil -> /etc/passwd`)
    let a = build_custom_archive(&make_valid_header(), None, |b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Symlink);
        h.set_path("home/evil").unwrap();
        h.set_link_name("/etc/passwd").unwrap();
        h.set_mode(0o777);
        h.set_uid(u64::from(policy.uid));
        h.set_gid(u64::from(policy.gid));
        h.set_size(0);
        h.set_cksum();
        b.append(&h, io::empty()).unwrap();
    });
    assert_rejected("abs-symlink-escape", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::InvalidLink(_))
    });

    // 7. Escaping relative symlink (`home/a/b -> ../../outside`)
    let a = build_custom_archive(&make_valid_header(), None, |b| {
        let mut d = tar::Header::new_ustar();
        d.set_entry_type(tar::EntryType::Directory);
        d.set_path("home/a").unwrap();
        d.set_mode(0o755);
        d.set_uid(u64::from(policy.uid));
        d.set_gid(u64::from(policy.gid));
        d.set_size(0);
        d.set_cksum();
        b.append(&d, io::empty()).unwrap();

        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Symlink);
        h.set_path("home/a/b").unwrap();
        h.set_link_name("../../outside").unwrap();
        h.set_mode(0o777);
        h.set_uid(u64::from(policy.uid));
        h.set_gid(u64::from(policy.gid));
        h.set_size(0);
        h.set_cksum();
        b.append(&h, io::empty()).unwrap();
    });
    assert_rejected("rel-symlink-escape", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::InvalidLink(_))
    });

    // 8. Symlink targeting forbidden credential
    let a = build_custom_archive(&make_valid_header(), None, |b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Symlink);
        h.set_path("home/cred-link").unwrap();
        h.set_link_name("/home/user/.codex/auth.json").unwrap();
        h.set_mode(0o777);
        h.set_uid(u64::from(policy.uid));
        h.set_gid(u64::from(policy.gid));
        h.set_size(0);
        h.set_cksum();
        b.append(&h, io::empty()).unwrap();
    });
    assert_rejected("symlink-forbidden-cred", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::ForbiddenPath(_))
    });

    // 9. Forbidden managed path directly inside archive (`home/.codex/auth.json`)
    let a = build_custom_archive(&make_valid_header(), None, |b| {
        let mut d = tar::Header::new_ustar();
        d.set_entry_type(tar::EntryType::Directory);
        d.set_path("home/.codex").unwrap();
        d.set_mode(0o700);
        d.set_uid(u64::from(policy.uid));
        d.set_gid(u64::from(policy.gid));
        d.set_size(0);
        d.set_cksum();
        b.append(&d, io::empty()).unwrap();

        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("home/.codex/auth.json").unwrap();
        h.set_mode(0o600);
        h.set_uid(u64::from(policy.uid));
        h.set_gid(u64::from(policy.gid));
        h.set_size(2);
        h.set_cksum();
        b.append(&h, b"{}".as_slice()).unwrap();
    });
    assert_rejected("forbidden-cred-path", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::ForbiddenPath(_))
    });

    // 10. Two-step symlink directory attack (`home/sub -> .`, then `home/sub/pwn.txt`)
    let a = build_custom_archive(&make_valid_header(), None, |b| {
        let mut s = tar::Header::new_ustar();
        s.set_entry_type(tar::EntryType::Symlink);
        s.set_path("home/sub").unwrap();
        s.set_link_name(".").unwrap();
        s.set_mode(0o777);
        s.set_uid(u64::from(policy.uid));
        s.set_gid(u64::from(policy.gid));
        s.set_size(0);
        s.set_cksum();
        b.append(&s, io::empty()).unwrap();

        let mut f = tar::Header::new_ustar();
        f.set_entry_type(tar::EntryType::Regular);
        f.set_path("home/sub/pwn.txt").unwrap();
        f.set_mode(0o644);
        f.set_uid(u64::from(policy.uid));
        f.set_gid(u64::from(policy.gid));
        f.set_size(1);
        f.set_cksum();
        b.append(&f, b"x".as_slice()).unwrap();
    });
    assert_rejected("two-step-symlink", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::InvalidPath(_))
    });

    // 11. Unsupported entry types: FIFO and unknown PAX extension
    let a = build_custom_archive(&make_valid_header(), None, |b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Fifo);
        h.set_path("home/pipe").unwrap();
        h.set_mode(0o600);
        h.set_uid(u64::from(policy.uid));
        h.set_gid(u64::from(policy.gid));
        h.set_size(0);
        h.set_cksum();
        b.append(&h, io::empty()).unwrap();
    });
    assert_rejected("fifo", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::UnsupportedEntry(_))
    });

    let a = build_custom_archive(&make_valid_header(), None, |b| {
        b.append_pax_extensions([("SCHILY.xattr.user.foo", b"bar".as_slice())])
            .unwrap();
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("home/x.txt").unwrap();
        h.set_mode(0o644);
        h.set_uid(u64::from(policy.uid));
        h.set_gid(u64::from(policy.gid));
        h.set_size(1);
        h.set_cksum();
        b.append(&h, b"x".as_slice()).unwrap();
    });
    assert_rejected("unknown-pax", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::UnsupportedEntry(_))
    });

    // 12. Wrong UID/GID and setuid mode
    let a = build_custom_archive(&make_valid_header(), None, |b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("home/wrong-owner.txt").unwrap();
        h.set_mode(0o644);
        h.set_uid(u64::from(policy.uid.wrapping_add(1)));
        h.set_gid(u64::from(policy.gid));
        h.set_size(1);
        h.set_cksum();
        b.append(&h, b"x".as_slice()).unwrap();
    });
    assert_rejected("ownership", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::OwnershipMismatch { .. })
    });

    let a = build_custom_archive(&make_valid_header(), None, |b| {
        let mut h = tar::Header::new_ustar();
        h.set_entry_type(tar::EntryType::Regular);
        h.set_path("home/suid").unwrap();
        h.set_mode(0o4755);
        h.set_uid(u64::from(policy.uid));
        h.set_gid(u64::from(policy.gid));
        h.set_size(1);
        h.set_cksum();
        b.append(&h, b"x".as_slice()).unwrap();
    });
    assert_rejected("setuid", &a, &base_req, |e| {
        matches!(e, HomeArchiveError::UnsupportedEntry(_))
    });

    // 13. Trailing compressed bytes (concatenated second zstd frame) on a valid archive
    let src_dir = work.path().join("valid-src");
    write_file(&src_dir, "workspace/ok.txt", b"ok");
    let mut valid_archive = Vec::new();
    export_directory_home_archive(
        &src_dir,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: policy,
            encoding: ArchiveEncoding::default(),
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: Some(16 * 1024 * 1024),
            scratch_dir: scratch.clone(),
        },
        &mut valid_archive,
    )
    .unwrap();

    let mut with_second_frame = valid_archive.clone();
    with_second_frame
        .extend_from_slice(&zstd::stream::encode_all(Cursor::new(b"extra"), 1).unwrap());
    assert_rejected("trailing-zstd-frame", &with_second_frame, &base_req, |e| {
        matches!(e, HomeArchiveError::CorruptArchive(_))
    });

    // 14. Compressed byte limit exceeded
    let mut tiny_limit_req = base_req.clone();
    tiny_limit_req.limits.max_compressed_bytes = 16;
    assert_rejected("limit-exceeded", &valid_archive, &tiny_limit_req, |e| {
        matches!(e, HomeArchiveError::LimitExceeded(_))
    });

    // 15. Tampered payload byte breaks entriesSha256
    let mut raw_tar = decompress_zstd(&valid_archive);
    let pos = raw_tar.windows(2).position(|w| w == b"ok").unwrap();
    // Flip inside the tar file data block (not header) by flipping the last occurrence of "ok".
    let last_pos = raw_tar.windows(2).rposition(|w| w == b"ok").unwrap();
    assert!(last_pos >= pos);
    raw_tar[last_pos] = b'X';
    let tampered_archive = zstd::stream::encode_all(Cursor::new(raw_tar), 3).unwrap();
    assert_rejected("tampered-payload", &tampered_archive, &base_req, |e| {
        matches!(e, HomeArchiveError::CorruptArchive(_))
    });
}

#[test]
fn rejects_corrupt_and_dirty_journal_ext4_images_and_non_empty_sqlite_journal() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();
    write_file(&src_dir, "workspace/hello.txt", b"hello");

    let base_img = work.path().join("base.ext4");
    build_ext4_image(&src_dir, &base_img, 16 * 1024 * 1024, owner());

    let req = HomeExportRequest {
        source_run_id: run_id_a(),
        backup_kind: HomeBackupKind::Full,
        selected_session: None,
        owner_policy: owner(),
        encoding: ArchiveEncoding::default(),
        exclusions: ExportExclusions::default(),
        logical_image_size_bytes: None,
        scratch_dir: scratch.clone(),
    };

    // 1. Corrupt superblock byte -> CRC32C checksum mismatch.
    let bad_csum_img = work.path().join("bad-csum.ext4");
    fs::copy(&base_img, &bad_csum_img).unwrap();
    {
        let mut f = OpenOptions::new()
            .read(true)
            .write(true)
            .open(&bad_csum_img)
            .unwrap();
        f.seek(SeekFrom::Start(1024 + 0x78)).unwrap();
        f.write_all(&[0xFF]).unwrap();
    }
    let err = export_ext4_home_archive(&bad_csum_img, &req, &mut Vec::new()).unwrap_err();
    assert!(matches!(err, HomeArchiveError::CorruptExt4(_)));

    // 2. Dirty JBD2 journal (`s_start != 0` inside journal inode 8 block 0).
    let dirty_jbd2_img = work.path().join("dirty-jbd2.ext4");
    fs::copy(&base_img, &dirty_jbd2_img).unwrap();
    {
        let img = Ext4Image::open(File::open(&dirty_jbd2_img).unwrap()).unwrap();
        let j_inode = img.read_inode(8).unwrap();
        let j_extents = img.read_inode_extents(&j_inode).unwrap();
        let jsb_offset = j_extents[0].physical_offset;
        drop(img);
        let mut f = OpenOptions::new()
            .read(true)
            .write(true)
            .open(&dirty_jbd2_img)
            .unwrap();
        // s_start is big-endian u32 at offset 32 of JBD2 superblock.
        f.seek(SeekFrom::Start(jsb_offset + 32)).unwrap();
        f.write_all(&1u32.to_be_bytes()).unwrap();
    }
    let err = export_ext4_home_archive(&dirty_jbd2_img, &req, &mut Vec::new()).unwrap_err();
    assert!(matches!(err, HomeArchiveError::DirtyExt4Journal(_)));

    // 3. Non-empty Antigravity rollback `-journal` must fail closed.
    let journal_dir = work.path().join("agy-journal-src");
    create_antigravity_wal_db(&journal_dir, AGY_ID);
    write_file(
        &journal_dir,
        &format!(".gemini/antigravity-cli/conversations/{AGY_ID}.db-journal"),
        b"non-empty-rollback-journal",
    );
    let journal_img = work.path().join("agy-journal.ext4");
    build_ext4_image(&journal_dir, &journal_img, 16 * 1024 * 1024, owner());
    let err = export_ext4_home_archive(&journal_img, &req, &mut Vec::new()).unwrap_err();
    assert!(matches!(err, HomeArchiveError::SessionValidation(_)));

    // 4. Symlinked canonical session directory in ext4 must fail closed.
    let symlink_session_dir = work.path().join("symlink-session-src");
    fs::create_dir_all(symlink_session_dir.join(".claude/projects")).unwrap();
    fs::create_dir_all(symlink_session_dir.join("workspace")).unwrap();
    symlink(
        "../../workspace",
        symlink_session_dir.join(".claude/projects/-home-user-workspace"),
    )
    .unwrap();
    let symlink_session_img = work.path().join("symlink-session.ext4");
    build_ext4_image(
        &symlink_session_dir,
        &symlink_session_img,
        16 * 1024 * 1024,
        owner(),
    );
    let err = export_ext4_home_archive(&symlink_session_img, &req, &mut Vec::new()).unwrap_err();
    assert!(matches!(err, HomeArchiveError::SessionValidation(_)));

    // 5. Hardlinked Antigravity transient `-shm` sidecar must fail closed (never emit dangling hardlink).
    let hardlink_shm_dir = work.path().join("hardlink-shm-src");
    create_antigravity_wal_db(&hardlink_shm_dir, AGY_ID);
    let shm_path = hardlink_shm_dir.join(format!(
        ".gemini/antigravity-cli/conversations/{AGY_ID}.db-shm"
    ));
    if !shm_path.exists() {
        fs::write(&shm_path, b"shm-placeholder").unwrap();
    }
    fs::create_dir_all(hardlink_shm_dir.join("workspace")).unwrap();
    fs::hard_link(&shm_path, hardlink_shm_dir.join("workspace/shm-alias")).unwrap();
    let hardlink_shm_img = work.path().join("hardlink-shm.ext4");
    build_ext4_image(
        &hardlink_shm_dir,
        &hardlink_shm_img,
        16 * 1024 * 1024,
        owner(),
    );
    let err = export_ext4_home_archive(&hardlink_shm_img, &req, &mut Vec::new()).unwrap_err();
    assert!(matches!(err, HomeArchiveError::SessionValidation(_)));
}

#[test]
fn rejects_session_proof_tampering_and_stray_files_in_session_archive() {
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    let rel = format!(".claude/projects/-home-user-workspace/{CLAUDE_ID}.jsonl");
    write_file(&src_dir, &rel, &claude_jsonl(CLAUDE_ID));
    let src_img = work.path().join("source.ext4");
    build_ext4_image(&src_dir, &src_img, 16 * 1024 * 1024, owner());

    let mut archive = Vec::new();
    let exported = export_ext4_home_archive(
        &src_img,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Session,
            selected_session: Some(SessionSource::ClaudeCode(CLAUDE_ID.to_owned())),
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: None,
            scratch_dir: scratch.clone(),
        },
        &mut archive,
    )
    .unwrap();

    // Tamper `decodedBytes` in meta/manifest.json while keeping tar framing valid.
    let raw_tar = decompress_zstd(&archive);
    let mut bad_manifest = exported.manifest.clone();
    bad_manifest.sessions[0].decoded_bytes += 1;
    let re_packed = rebuild_with_replaced_manifest(&raw_tar, &bad_manifest);
    let import_req = HomeImportRequest {
        expected_source_run_id: run_id_a(),
        expected_kind: Some(HomeBackupKind::Session),
        owner_policy: owner(),
        limits: HomeImportLimits::default(),
        scratch_dir: scratch.clone(),
    };
    let err = import_home_archive_to_staged_home(Cursor::new(&re_packed), &import_req)
        .err()
        .expect("wrong decodedBytes must fail");
    assert!(matches!(err, HomeArchiveError::SessionValidation(_)));

    // Build a Session archive with a corrupt JSONL file (valid entriesSha256, invalid Claude JSONL).
    let policy = owner();
    let corrupt_bytes = b"not valid json at all\n";
    let corrupt_sha = hex::encode(Sha256::digest(corrupt_bytes));
    let mut entries_hasher = super::format::EntriesHasher::new();
    let dirs = [
        ".claude",
        ".claude/projects",
        ".claude/projects/-home-user-workspace",
    ];
    for d in dirs {
        entries_hasher
            .update(&super::format::CanonicalEntryRecord {
                path: d.as_bytes(),
                kind: super::format::CanonicalEntryKind::Directory,
                mode: 0o755,
                uid: policy.uid,
                gid: policy.gid,
                mtime_secs: 0,
                mtime_nanos: 0,
                logical_size: 0,
                stored_size: 0,
                content_or_target: &[],
            })
            .unwrap();
    }
    let sha_arr: [u8; 32] = Sha256::digest(corrupt_bytes).into();
    entries_hasher
        .update(&super::format::CanonicalEntryRecord {
            path: rel.as_bytes(),
            kind: super::format::CanonicalEntryKind::Regular,
            mode: 0o600,
            uid: policy.uid,
            gid: policy.gid,
            mtime_secs: 0,
            mtime_nanos: 0,
            logical_size: corrupt_bytes.len() as u64,
            stored_size: corrupt_bytes.len() as u64,
            content_or_target: &sha_arr,
        })
        .unwrap();
    let hdr = default_header(HomeBackupKind::Session, run_id_a());
    let corrupt_manifest = HomeArchiveManifest {
        archive_version: hdr.archive_version,
        home_layout: hdr.home_layout.clone(),
        home_format_version: hdr.home_format_version,
        backup_kind: hdr.backup_kind,
        source_run_id: hdr.source_run_id,
        logical_image_size_bytes: hdr.logical_image_size_bytes,
        entry_count: entries_hasher.entry_count,
        total_logical_bytes: entries_hasher.total_logical_bytes,
        total_stored_bytes: entries_hasher.total_stored_bytes,
        entries_sha256: entries_hasher.finalize_hex(),
        sessions: vec![SessionProof {
            source: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
            relative_path: rel.clone(),
            stored_bytes: corrupt_bytes.len() as u64,
            decoded_bytes: corrupt_bytes.len() as u64,
            sha256: corrupt_sha,
            sidecars: vec![],
        }],
    };
    let corrupt_session_archive = build_custom_archive(&hdr, Some(&corrupt_manifest), |b| {
        for d in dirs {
            let mut h = tar::Header::new_ustar();
            h.set_entry_type(tar::EntryType::Directory);
            h.set_path(format!("home/{d}")).unwrap();
            h.set_mode(0o755);
            h.set_uid(u64::from(policy.uid));
            h.set_gid(u64::from(policy.gid));
            h.set_mtime(0);
            h.set_size(0);
            h.set_cksum();
            b.append(&h, io::empty()).unwrap();
        }
        let mut f = tar::Header::new_ustar();
        f.set_entry_type(tar::EntryType::Regular);
        f.set_path(format!("home/{rel}")).unwrap();
        f.set_mode(0o600);
        f.set_uid(u64::from(policy.uid));
        f.set_gid(u64::from(policy.gid));
        f.set_mtime(0);
        f.set_size(corrupt_bytes.len() as u64);
        f.set_cksum();
        b.append(&f, corrupt_bytes.as_slice()).unwrap();
    });
    let err =
        import_home_archive_to_staged_home(Cursor::new(&corrupt_session_archive), &import_req)
            .err()
            .expect("corrupt Claude JSONL must fail offline validation");
    assert!(matches!(err, HomeArchiveError::SessionValidation(_)));

    // Stray file in Session-only archive must be rejected even with matching manifest digest.
    let valid_claude = claude_jsonl(CLAUDE_ID);
    let valid_sha_arr: [u8; 32] = Sha256::digest(&valid_claude).into();
    let stray = b"extra";
    let stray_sha_arr: [u8; 32] = Sha256::digest(stray).into();
    let mut eh2 = super::format::EntriesHasher::new();
    for d in dirs {
        eh2.update(&super::format::CanonicalEntryRecord {
            path: d.as_bytes(),
            kind: super::format::CanonicalEntryKind::Directory,
            mode: 0o755,
            uid: policy.uid,
            gid: policy.gid,
            mtime_secs: 0,
            mtime_nanos: 0,
            logical_size: 0,
            stored_size: 0,
            content_or_target: &[],
        })
        .unwrap();
    }
    eh2.update(&super::format::CanonicalEntryRecord {
        path: rel.as_bytes(),
        kind: super::format::CanonicalEntryKind::Regular,
        mode: 0o600,
        uid: policy.uid,
        gid: policy.gid,
        mtime_secs: 0,
        mtime_nanos: 0,
        logical_size: valid_claude.len() as u64,
        stored_size: valid_claude.len() as u64,
        content_or_target: &valid_sha_arr,
    })
    .unwrap();
    eh2.update(&super::format::CanonicalEntryRecord {
        path: b"stray.txt",
        kind: super::format::CanonicalEntryKind::Regular,
        mode: 0o600,
        uid: policy.uid,
        gid: policy.gid,
        mtime_secs: 0,
        mtime_nanos: 0,
        logical_size: stray.len() as u64,
        stored_size: stray.len() as u64,
        content_or_target: &stray_sha_arr,
    })
    .unwrap();
    let stray_manifest = HomeArchiveManifest {
        archive_version: hdr.archive_version,
        home_layout: hdr.home_layout.clone(),
        home_format_version: hdr.home_format_version,
        backup_kind: hdr.backup_kind,
        source_run_id: hdr.source_run_id,
        logical_image_size_bytes: hdr.logical_image_size_bytes,
        entry_count: eh2.entry_count,
        total_logical_bytes: eh2.total_logical_bytes,
        total_stored_bytes: eh2.total_stored_bytes,
        entries_sha256: eh2.finalize_hex(),
        sessions: vec![SessionProof {
            source: SessionSource::ClaudeCode(CLAUDE_ID.to_owned()),
            relative_path: rel.clone(),
            stored_bytes: valid_claude.len() as u64,
            decoded_bytes: valid_claude.len() as u64,
            sha256: hex::encode(valid_sha_arr),
            sidecars: vec![],
        }],
    };
    let stray_archive = build_custom_archive(&hdr, Some(&stray_manifest), |b| {
        for d in dirs {
            let mut h = tar::Header::new_ustar();
            h.set_entry_type(tar::EntryType::Directory);
            h.set_path(format!("home/{d}")).unwrap();
            h.set_mode(0o755);
            h.set_uid(u64::from(policy.uid));
            h.set_gid(u64::from(policy.gid));
            h.set_mtime(0);
            h.set_size(0);
            h.set_cksum();
            b.append(&h, io::empty()).unwrap();
        }
        let mut f = tar::Header::new_ustar();
        f.set_entry_type(tar::EntryType::Regular);
        f.set_path(format!("home/{rel}")).unwrap();
        f.set_mode(0o600);
        f.set_uid(u64::from(policy.uid));
        f.set_gid(u64::from(policy.gid));
        f.set_mtime(0);
        f.set_size(valid_claude.len() as u64);
        f.set_cksum();
        b.append(&f, valid_claude.as_slice()).unwrap();

        let mut sf = tar::Header::new_ustar();
        sf.set_entry_type(tar::EntryType::Regular);
        sf.set_path("home/stray.txt").unwrap();
        sf.set_mode(0o600);
        sf.set_uid(u64::from(policy.uid));
        sf.set_gid(u64::from(policy.gid));
        sf.set_mtime(0);
        sf.set_size(stray.len() as u64);
        sf.set_cksum();
        b.append(&sf, stray.as_slice()).unwrap();
    });
    let err = import_home_archive_to_staged_home(Cursor::new(&stray_archive), &import_req)
        .err()
        .expect("stray file in session archive must fail");
    assert!(matches!(err, HomeArchiveError::SessionValidation(_)));
}

fn rebuild_with_replaced_manifest(raw_tar: &[u8], new_manifest: &HomeArchiveManifest) -> Vec<u8> {
    let mut out = Vec::new();
    {
        let mut reader = tar::Archive::new(Cursor::new(raw_tar));
        let mut builder = tar::Builder::new(&mut out);
        for entry in reader.entries().unwrap() {
            let mut entry = entry.unwrap();
            let path = entry.path_bytes().into_owned();
            if path == HOME_ARCHIVE_MANIFEST_ENTRY.as_bytes() {
                let bytes = serde_json::to_vec(new_manifest).unwrap();
                let mut h = tar::Header::new_ustar();
                h.set_entry_type(tar::EntryType::Regular);
                h.set_path(HOME_ARCHIVE_MANIFEST_ENTRY).unwrap();
                h.set_mode(0o444);
                h.set_uid(0);
                h.set_gid(0);
                h.set_mtime(0);
                h.set_size(bytes.len() as u64);
                h.set_cksum();
                builder.append(&h, bytes.as_slice()).unwrap();
                continue;
            }
            let pax_items: Vec<(String, Vec<u8>)> = entry
                .pax_extensions()
                .unwrap()
                .map(|iter| {
                    iter.map(|e| {
                        let e = e.unwrap();
                        (e.key().unwrap().to_owned(), e.value_bytes().to_vec())
                    })
                    .collect()
                })
                .unwrap_or_default();
            let header = entry.header().clone();
            let mut body = Vec::new();
            entry.read_to_end(&mut body).unwrap();
            if !pax_items.is_empty() {
                builder
                    .append_pax_extensions(
                        pax_items.iter().map(|(k, v)| (k.as_str(), v.as_slice())),
                    )
                    .unwrap();
            }
            builder.append(&header, body.as_slice()).unwrap();
        }
        builder.finish().unwrap();
    }
    zstd::stream::encode_all(Cursor::new(out), 3).unwrap()
}

#[test]
fn pax_mtime_round_trips_positive_negative_and_nanoseconds() {
    let cases = [
        (0i64, 0u32),
        (1_734_170_400, 0),
        (1_734_170_400, 123_456_789),
        (1_734_170_400, 5),
        (-1, 500_000_000),
        (-1, 0),
        (-100, 999_999_999),
    ];
    for (secs, nanos) in cases {
        let encoded = super::export::format_pax_mtime(secs, nanos);
        let decoded = super::import::parse_pax_mtime(encoded.as_bytes()).unwrap();
        assert_eq!(decoded, (secs, nanos), "encoded={encoded}");
    }
}

#[test]
fn preserves_multi_cli_histories_without_matching_destination_framework() {
    // Verify that an archive created from a Home containing Claude + Codex + Pi + Antigravity
    // validates and restores every Session offline regardless of which framework runs next.
    let work = TempDir::new().unwrap();
    let src_dir = work.path().join("src");
    let scratch = work.path().join("scratch");
    fs::create_dir_all(&scratch).unwrap();

    populate_all_four_sessions(&src_dir);
    let src_img = work.path().join("multi.ext4");
    build_ext4_image(&src_dir, &src_img, 32 * 1024 * 1024, owner());

    let mut archive = Vec::new();
    let exported = export_ext4_home_archive(
        &src_img,
        &HomeExportRequest {
            source_run_id: run_id_a(),
            backup_kind: HomeBackupKind::Full,
            selected_session: None,
            owner_policy: owner(),
            encoding: ArchiveEncoding::default(),
            exclusions: ExportExclusions::default(),
            logical_image_size_bytes: None,
            scratch_dir: scratch.clone(),
        },
        &mut archive,
    )
    .unwrap();

    let frameworks: BTreeMap<&str, usize> =
        exported
            .manifest
            .sessions
            .iter()
            .fold(BTreeMap::new(), |mut acc, proof| {
                *acc.entry(proof.source.framework_name()).or_default() += 1;
                acc
            });
    assert_eq!(frameworks.get("claude-code"), Some(&1));
    assert_eq!(frameworks.get("codex"), Some(&2));
    assert_eq!(frameworks.get("pi"), Some(&1));
    assert_eq!(frameworks.get("antigravity"), Some(&1));

    let restored = work.path().join("restored");
    let (_, manifest) = import_home_archive_to_clean_dir(
        Cursor::new(&archive),
        &restored,
        &HomeImportRequest {
            expected_source_run_id: run_id_a(),
            expected_kind: Some(HomeBackupKind::Full),
            owner_policy: owner(),
            limits: HomeImportLimits::default(),
            scratch_dir: scratch,
        },
    )
    .unwrap();
    assert_eq!(manifest.sessions.len(), 5);
}
