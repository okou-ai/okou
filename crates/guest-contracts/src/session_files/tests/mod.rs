use super::*;
use rusqlite::Connection;
use serde_json::{Value, json};
use std::fs;
use std::os::unix::fs::symlink;

mod restore;

const ID: &str = "cf2018b1-3f81-43fe-911f-0599b57bfec9";
const CODEX: &str =
    ".codex/sessions/2026/12/14/rollout-2026-12-14T10-00-00-cf2018b13f8143fe911f0599b57bfec9.jsonl";
const STAMP: &str = "2026-12-14T10:00:00.000Z";
const CLAUDE: &str = ".claude/projects/-home-user-workspace/current.jsonl";
const PI: &str = ".pi/agent/sessions/--home-user-workspace--/active.jsonl";
const DB: &str = ".gemini/antigravity-cli/conversations/cf2018b1-3f81-43fe-911f-0599b57bfec9.db";

fn codex_header(id: &str) -> Value {
    json!({
        "timestamp": STAMP,
        "type": "session_meta",
        "payload": {
            "id": id,
            "timestamp": STAMP,
            "cwd": "/home/user/workspace",
            "originator": "codex_cli_rs",
            "cli_version": "0.178.0"
        }
    })
}

fn codex_user_event() -> Value {
    json!({
        "timestamp": STAMP, "ordinal": 1, "type":"event_msg",
        "payload": {"type":"user_message","message":"hello","images":[],"local_images":[],"text_elements":[]}
    })
}

fn codex_message() -> Value {
    json!({
        "timestamp": STAMP, "type": "response_item",
        "payload": {
            "type": "message", "id": null, "role": "user",
            "content": [{"type": "input_text", "text": "hello"}]
        }
    })
}

fn codex_rollout() -> String {
    format!(
        "{}\n{}\n{}\n",
        codex_header(ID),
        codex_user_event(),
        codex_message()
    )
}

fn write(home: &TempDir, path: &str, bytes: &[u8]) -> PathBuf {
    let file = home.path().join(path);
    fs::create_dir_all(file.parent().unwrap()).unwrap();
    fs::write(&file, bytes).unwrap();
    file
}

fn check_copy(home: &TempDir, source: &SessionSource, path: &str, expected: &[u8]) {
    let destination = tempfile::tempdir().unwrap();
    let file = home.path().join(path);
    let modified = file.metadata().unwrap().modified().unwrap();
    let copy = source.copy_to(home.path(), destination.path()).unwrap();
    assert_eq!(copy.relative_path, Path::new(path));
    assert_eq!(copy.bytes, expected.len() as u64);
    assert_eq!(copy.sha256, <[u8; 32]>::from(Sha256::digest(expected)));
    let staged = copy.home.path().join(path);
    assert_eq!(staged.metadata().unwrap().modified().unwrap(), modified);
    assert_eq!(copy.home.path().metadata().unwrap().mode() & 0o077, 0);
    assert_eq!(copy.home.path().read_dir().unwrap().count(), 1);
    assert_eq!(fs::read(&staged).unwrap(), expected);
    assert_eq!(fs::read(&file).unwrap(), expected);
    assert_ne!(
        staged.metadata().unwrap().ino(),
        file.metadata().unwrap().ino()
    );
    assert_eq!(staged.parent().unwrap().read_dir().unwrap().count(), 1);
    drop(copy);
    assert_eq!(destination.path().read_dir().unwrap().count(), 0);
}

#[test]
fn codex_matches_the_thread_in_a_discoverable_rollout_name() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let rollout = codex_rollout();
    let day = ".codex/sessions/2026/12/14";
    let other = "8b1866dc-afc8-46b6-a718-a897379857f7";
    write(
        &home,
        &format!("{day}/backup-{ID}.jsonl"),
        rollout.as_bytes(),
    );
    assert!(source.copy_to(home.path(), out.path()).is_err());

    let prefix = format!("{day}/rollout-2026-12-14T10-00-00");
    write(
        &home,
        &format!("{prefix}-{other}_{ID}.jsonl"),
        rollout.as_bytes(),
    );
    let active = format!("{prefix}-{ID}_{other}.jsonl");
    write(&home, &active, rollout.as_bytes());
    check_copy(&home, &source, &active, rollout.as_bytes());
}

#[test]
fn codex_zstd_copies_compressed_rollout() {
    let home = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let rollout = codex_rollout();
    let zstd = zstd::stream::encode_all(rollout.as_bytes(), 3).unwrap();
    let compressed = format!("{CODEX}.zst");
    write(&home, &compressed, &zstd);
    check_copy(&home, &source, &compressed, &zstd);
}

#[test]
fn codex_preserves_embedded_fork_history_only_for_the_observed_thread() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let parent = "8b1866dc-afc8-46b6-a718-a897379857f7";
    let mut header = codex_header(ID);
    header["payload"]["session_id"] = json!(parent);
    header["payload"]["forked_from_id"] = json!(parent);
    header["payload"]["history_mode"] = json!("legacy");
    let mut inherited = codex_header(parent);
    inherited["payload"]["cwd"] = json!("/parent");
    let event = json!({"timestamp":STAMP,"type":"event_msg","payload":{"type":"task_complete"}});
    let history = format!("{header}\n{event}\n{inherited}\n");
    write(&home, CODEX, history.as_bytes());
    check_copy(&home, &source, CODEX, history.as_bytes());

    let other = codex_header("cda6f446-fafe-4c2a-96f1-3a90355ed1b5");
    for bad in [
        format!("{inherited}\n{header}\n"),
        format!("{header}\n{other}\n"),
    ] {
        write(&home, CODEX, bad.as_bytes());
        assert!(source.copy_to(home.path(), out.path()).is_err());
    }
    header["payload"]["forked_from_id"] = json!("broken");
    write(&home, CODEX, header.to_string().as_bytes());
    assert!(source.copy_to(home.path(), out.path()).is_err());
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn codex_rejects_malformed_headers() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let reject = |header: Value| {
        write(&home, CODEX, header.to_string().as_bytes());
        assert!(source.copy_to(home.path(), out.path()).is_err(), "{header}");
        assert_eq!(out.path().read_dir().unwrap().count(), 0);
    };
    for key in ["timestamp", "cwd", "originator", "cli_version"] {
        let mut header = codex_header(ID);
        header["payload"].as_object_mut().unwrap().remove(key);
        reject(header);
    }
    let mut header = codex_header(ID);
    header.as_object_mut().unwrap().remove("timestamp");
    reject(header);
    for (key, value) in [
        ("session_id", json!("invalid")),
        ("session_id", Value::Null),
        ("cwd", json!(false)),
        ("model_provider", json!(42)),
        ("originator", json!(123)),
    ] {
        let mut header = codex_header(ID);
        header["payload"][key] = value;
        reject(header);
    }
    let mut header = codex_header(ID);
    header["ordinal"] = json!("0");
    reject(header);
}

#[test]
fn codex_copy_uses_the_observed_thread_independently_of_list_filters() {
    let home = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let mut header = codex_header(ID);
    header["payload"]["cwd"] = json!("/home/user/workspace/other");
    let event = json!({
        "timestamp": STAMP, "type": "event_msg",
        "payload": {"type": "custom", "id": null, "model_provider": 3, "cwd": false}
    });
    let bytes = format!("{header}\n{event}\n");
    write(&home, CODEX, bytes.as_bytes());
    check_copy(&home, &source, CODEX, bytes.as_bytes());
}

#[test]
fn message_ids_do_not_have_a_thread_id_limit_in_either_field_order() {
    let home = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let mut message = codex_message();
    message["payload"]["id"] = json!("m".repeat(256 * 1024));
    let payload = &message["payload"];
    for record in [
        format!(r#"{{"payload":{payload},"timestamp":"{STAMP}","type":"response_item"}}"#),
        format!(r#"{{"type":"response_item","timestamp":"{STAMP}","payload":{payload}}}"#),
    ] {
        let history = format!("{}\n{}\n{record}\n", codex_header(ID), codex_user_event());
        write(&home, CODEX, history.as_bytes());
        check_copy(&home, &source, CODEX, history.as_bytes());
    }
}

#[test]
fn codex_requires_a_readable_envelope_for_user_messages() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let path = format!("{CODEX}.zst");
    let mut message = codex_user_event();
    let stage = |event: &Value| {
        let contents = format!("{}\n{event}\n", codex_header(ID));
        let bytes = zstd::stream::encode_all(contents.as_bytes(), 1).unwrap();
        write(&home, &path, &bytes);
        bytes
    };
    let bytes = stage(&message);
    check_copy(&home, &source, &path, &bytes);
    message.as_object_mut().unwrap().remove("timestamp");
    stage(&message);
    assert!(source.copy_to(home.path(), out.path()).is_err());
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn codex_rejects_an_unknown_history_mode() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let mut header = codex_header(ID);
    header["payload"]["history_mode"] = json!("paginated");
    header["payload"]["history_base"] = Value::Null;
    let valid = header.to_string();
    write(&home, CODEX, valid.as_bytes());
    check_copy(&home, &source, CODEX, valid.as_bytes());
    header["payload"]["history_mode"] = json!("future");
    write(&home, CODEX, header.to_string().as_bytes());
    assert!(source.copy_to(home.path(), out.path()).is_err());
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn codex_does_not_publish_a_rollout_missing_its_inherited_history() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let mut header = codex_header(ID);
    header["payload"]["history_mode"] = json!("paginated");
    header["payload"]["history_base"] = json!({
        "thread_id": "8b1866dc-afc8-46b6-a718-a897379857f7",
        "end_ordinal_exclusive": 2,
        "end_byte_offset": 512
    });
    write(&home, CODEX, header.to_string().as_bytes());
    assert!(
        SessionSource::Codex(ID.into())
            .copy_to(home.path(), out.path())
            .is_err()
    );
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn pi_copy_matches_the_runtime_history_fixtures() {
    #[derive(serde::Deserialize)]
    struct History {
        name: String,
        valid: bool,
        lines: Vec<String>,
    }
    let cases: Vec<History> = serde_json::from_str(include_str!(
        "../../../../../turbo/packages/pi-agent-runtime/src/test/fixtures/retained-pi-history.json"
    ))
    .unwrap();
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let source = SessionSource::Pi {
        id: "native".into(),
        file: format!("/home/user/{PI}").into(),
    };
    for case in cases {
        let bytes = case.lines.join("\n").replace("SESSION_ID", "native");
        write(&home, PI, bytes.as_bytes());
        if case.valid {
            check_copy(&home, &source, PI, bytes.as_bytes());
        } else {
            assert!(
                source.copy_to(home.path(), out.path()).is_err(),
                "{}",
                case.name
            );
            assert_eq!(out.path().read_dir().unwrap().count(), 0);
        }
    }
}

#[test]
fn pi_copies_the_observed_file_independently_of_header_offset_and_checks_versions() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let source = SessionSource::Pi {
        id: "native".into(),
        file: format!("/home/user/{PI}").into(),
    };
    let header = r#"{"type":"session","id":"native"}"#;
    let prefix = " ".repeat(1024 * 1024);
    let legacy = format!("{prefix}{header}\n{{\"type\":\"custom\"}}");
    write(&home, PI, legacy.as_bytes());
    check_copy(&home, &source, PI, legacy.as_bytes());
    let v2 = br#"{"type":"session","id":"native","version":2}
{"type":"custom","id":"entry","parentId":null,"version":"extension"}"#;
    write(&home, PI, v2);
    check_copy(&home, &source, PI, v2);
    for bad in [
        r#"{"type":"session","id":"native","version":4}"#,
        r#"{"type":"session","id":"native","version":2}
{"type":"custom"}"#,
    ] {
        write(&home, PI, bad.as_bytes());
        assert!(source.copy_to(home.path(), out.path()).is_err());
    }
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn jsonl_requires_line_feeds_between_records_even_after_decompression() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let source = SessionSource::Codex(ID.into());
    let path = format!("{CODEX}.zst");
    let rollout = codex_rollout();
    let history = rollout.trim_end();
    let crlf = zstd::stream::encode_all(history.replace('\n', "\r\n").as_bytes(), 1).unwrap();
    write(&home, &path, &crlf);
    check_copy(&home, &source, &path, &crlf);
    let cr = zstd::stream::encode_all(history.replace('\n', "\r").as_bytes(), 1).unwrap();
    write(&home, &path, &cr);
    assert!(source.copy_to(home.path(), out.path()).is_err());
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn malformed_or_unrelated_history_never_returns_a_partial_copy() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let claude = SessionSource::ClaudeCode("current".into());
    for bad in [
        "",
        "{}",
        "[]",
        r#"{"sessionId":"other"}"#,
        "{\"sessionId\":\"current\"}\n{\"sessionId\":\"other\"}",
        "{\"sessionId\":\"current\"}\n{\"unfinished\":",
        "{\"sessionId\":\"current\"}{}",
    ] {
        write(&home, CLAUDE, bad.as_bytes());
        assert!(claude.copy_to(home.path(), out.path()).is_err(), "{bad}");
    }
    write(&home, CODEX, codex_header("wrong").to_string().as_bytes());
    assert!(
        SessionSource::Codex(ID.into())
            .copy_to(home.path(), out.path())
            .is_err()
    );
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn limits_metadata_allocations_without_a_record_size_cutoff() {
    let long = "x".repeat(256 * 1024);
    let valid = format!(r#"{{"sessionId":"current","content":"{long}"}}"#);
    assert!(jsonl::validate_claude(valid.as_bytes(), "current").is_ok());
    let key = format!(r#"{{"sessionId":"current","{long}":true}}"#);
    assert!(jsonl::validate_claude(key.as_bytes(), "current").is_err());
    let id = format!(r#"{{"sessionId":"{long}"}}"#);
    let mut input = id.as_bytes();
    assert!(jsonl::validate_claude(&mut input, "current").is_err());
    assert!(input.len() > long.len() / 2);
}

#[test]
fn rejects_unsafe_sources_and_changed_files() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let file = write(&home, CLAUDE, br#"{"sessionId":"current"}"#);
    let source = SessionSource::ClaudeCode("current".into());
    assert!(source.copy_to(home.path(), &file).is_err());
    assert_eq!(fs::read(&file).unwrap(), br#"{"sessionId":"current"}"#);
    let pinned = SourceFiles::open(home.path(), &source).unwrap();
    let other = home.path().join("other");
    fs::rename(&file, &other).unwrap();
    fs::copy(&other, &file).unwrap();
    assert!(pinned.recheck(home.path(), &source).is_err());
    fs::remove_file(&file).unwrap();
    fs::hard_link(&other, &file).unwrap();
    assert!(source.copy_to(home.path(), out.path()).is_err());
    fs::remove_file(&file).unwrap();
    symlink(&other, &file).unwrap();
    assert!(source.copy_to(home.path(), out.path()).is_err());
    fs::remove_file(&file).unwrap();
    fs::create_dir(&file).unwrap();
    assert!(source.copy_to(home.path(), out.path()).is_err());
    fs::remove_dir(&file).unwrap();
    fs::copy(&other, &file).unwrap();
    let alias = tempfile::tempdir().unwrap();
    symlink(home.path().join(".claude"), alias.path().join(".claude")).unwrap();
    assert!(source.copy_to(alias.path(), out.path()).is_err());
    for bad in [
        SessionSource::ClaudeCode("../current".into()),
        SessionSource::Pi {
            id: "native".into(),
            file: other,
        },
        SessionSource::Codex("invalid".into()),
        SessionSource::Antigravity("invalid".into()),
    ] {
        assert!(bad.copy_to(home.path(), out.path()).is_err());
    }
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn antigravity_observations_require_the_exact_database_id() {
    let source = SessionSource::Antigravity(ID.into());
    assert!(source.is_valid());
    assert_eq!(
        canonical_session_relative_path(&source).unwrap(),
        Some(DB.into())
    );
    for id in [ID.to_ascii_uppercase(), ID.replace('-', "")] {
        let source = SessionSource::Antigravity(id);
        assert!(canonical_session_relative_path(&source).is_err());
        assert!(!source.is_valid());
    }
}

#[test]
fn rejects_a_database_whose_index_disagrees_with_the_table() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let path = write(&home, DB, &[]);
    Connection::open(&path)
        .unwrap()
        .execute_batch(
            "CREATE TABLE messages(id TEXT PRIMARY KEY, body TEXT);
             INSERT INTO messages VALUES ('message-123', 'hello');",
        )
        .unwrap();
    let source = SessionSource::Antigravity(ID.into());
    let mut bytes = fs::read(&path).unwrap();
    check_copy(&home, &source, DB, &bytes);

    let key = b"message-123";
    let offset = bytes.windows(key.len()).position(|w| w == key).unwrap();
    bytes[offset] ^= 1;
    fs::write(&path, &bytes).unwrap();
    assert!(source.copy_to(home.path(), out.path()).is_err());
    assert_eq!(fs::read(path).unwrap(), bytes);
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn sqlite_page_exhaustion_survives_session_validation() {
    let db = Connection::open_in_memory().unwrap();
    db.execute_batch("PRAGMA max_page_count=1;").unwrap();
    let error = db
        .execute_batch("CREATE TABLE entries(id TEXT);")
        .unwrap_err();
    assert_eq!(
        sqlite::validation_error(error).kind(),
        io::ErrorKind::StorageFull
    );
}

#[test]
fn empty_wal_does_not_invalidate_a_standalone_database() {
    let home = tempfile::tempdir().unwrap();
    let path = write(&home, DB, &[]);
    Connection::open(&path)
        .unwrap()
        .execute_batch("PRAGMA journal_mode=DELETE; CREATE TABLE messages(text TEXT);")
        .unwrap();
    let wal = write(&home, &format!("{DB}-wal"), b"");
    let source = SessionSource::Antigravity(ID.into());
    check_copy(&home, &source, DB, &fs::read(&path).unwrap());
    assert_eq!(wal.metadata().unwrap().len(), 0);
}

#[test]
fn rolled_back_wal_pages_do_not_hide_committed_rows() {
    let source = SessionSource::Antigravity(ID.into());
    for setup in ["active", "restart", "reopen"] {
        let home = tempfile::tempdir().unwrap();
        let out = tempfile::tempdir().unwrap();
        let path = write(&home, DB, &[]);
        let mut db = Connection::open(&path).unwrap();
        db.execute_batch(
            "PRAGMA page_size=4096; PRAGMA journal_mode=WAL;
             CREATE TABLE messages(body BLOB);
             INSERT INTO messages VALUES ('before');",
        )
        .unwrap();
        if setup == "restart" {
            db.execute_batch("PRAGMA wal_checkpoint(RESTART)").unwrap();
        } else if setup == "reopen" {
            drop(db);
            db = Connection::open(&path).unwrap();
        }
        db.execute_batch("PRAGMA wal_autocheckpoint=0; PRAGMA cache_size=8;")
            .unwrap();
        let wal = sidecar(&path, "-wal");
        let initial_len = wal.metadata().map_or(0, |m| m.len());
        db.execute_batch("BEGIN; INSERT INTO messages VALUES (zeroblob(524288)); ROLLBACK;")
            .unwrap();
        assert!(wal.metadata().unwrap().len() > initial_len);
        let verify = |expected: &str| {
            let original = fs::read(&wal).unwrap();
            let copy = source.copy_to(home.path(), out.path()).unwrap();
            assert_eq!(fs::read(&wal).unwrap(), original);
            let snapshot = copy.home.path().join(DB);
            assert_eq!(snapshot.parent().unwrap().read_dir().unwrap().count(), 1);
            let restored = Connection::open(snapshot).unwrap();
            let rows: String = restored
                .query_row(
                    "SELECT group_concat(body ORDER BY rowid) FROM messages",
                    [],
                    |r| r.get(0),
                )
                .unwrap();
            assert_eq!(rows, expected, "{setup}");
        };
        verify("before");
        if setup == "reopen" {
            let broken = tempfile::tempdir().unwrap();
            write(&broken, DB, &fs::read(&path).unwrap());
            let mut log = fs::read(&wal).unwrap();
            log[24] ^= 1;
            write(&broken, &format!("{DB}-wal"), &log);
            assert!(source.copy_to(broken.path(), out.path()).is_err());
        }
        db.execute("INSERT INTO messages VALUES ('after')", [])
            .unwrap();
        verify("before,after");
        assert_eq!(out.path().read_dir().unwrap().count(), 0);
    }
}

#[test]
fn a_damaged_transaction_cannot_silently_drop_a_later_wal_commit() {
    let source = SessionSource::Antigravity(ID.into());
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let path = write(&home, DB, &[]);
    let db = Connection::open(&path).unwrap();
    db.execute_batch(
        "PRAGMA page_size=4096; PRAGMA journal_mode=WAL; PRAGMA wal_autocheckpoint=0;
         CREATE TABLE messages(body BLOB); INSERT INTO messages VALUES ('before');",
    )
    .unwrap();
    let wal = sidecar(&path, "-wal");
    let start = fs::metadata(&wal).unwrap().len() as usize;
    db.execute("INSERT INTO messages VALUES (zeroblob(65536))", [])
        .unwrap();
    let main = fs::read(&path).unwrap();
    let frames = fs::read(&wal).unwrap();
    drop(db);
    write(&home, DB, &main);
    let wal_path = format!("{DB}-wal");
    assert_eq!(&frames[start + 4..start + 8], &[0; 4]);
    let mut damaged = frames.clone();
    damaged[start + 24] ^= 1;
    write(&home, &wal_path, &damaged);
    assert!(source.copy_to(home.path(), out.path()).is_err());
    let mut erased = frames;
    let last = erased.len() - (4096 + 24);
    assert_ne!(&erased[last + 4..last + 8], &[0; 4]);
    erased[last + 4..last + 8].fill(0);
    write(&home, &wal_path, &erased);
    assert!(source.copy_to(home.path(), out.path()).is_err());
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn has_present_files_verifies_presence_type_and_sidecars() {
    let home = tempfile::tempdir().unwrap();
    let pi_source = SessionSource::Pi {
        id: "native".into(),
        file: format!("/home/user/{PI}").into(),
    };
    let pi_file = home.path().join(PI);
    // Reproduces Pi SDK lazy creation: session directory exists before the file is flushed.
    fs::create_dir_all(pi_file.parent().unwrap()).unwrap();
    assert!(!pi_source.has_present_files(home.path()));

    fs::write(&pi_file, b"").unwrap();
    assert!(!pi_source.has_present_files(home.path()));

    fs::remove_file(&pi_file).unwrap();
    fs::create_dir(&pi_file).unwrap();
    assert!(!pi_source.has_present_files(home.path()));

    fs::remove_dir(&pi_file).unwrap();
    let other = home.path().join("other.jsonl");
    fs::write(&other, b"non-empty").unwrap();
    symlink(&other, &pi_file).unwrap();
    assert!(!pi_source.has_present_files(home.path()));

    fs::remove_file(&pi_file).unwrap();
    fs::hard_link(&other, &pi_file).unwrap();
    assert!(!pi_source.has_present_files(home.path()));

    fs::remove_file(&pi_file).unwrap();
    fs::write(&pi_file, br#"{"type":"session","id":"native"}"#).unwrap();
    assert!(pi_source.has_present_files(home.path()));

    let claude = SessionSource::ClaudeCode("current".into());
    assert!(!claude.has_present_files(home.path()));
    write(&home, CLAUDE, br#"{"sessionId":"current"}"#);
    assert!(claude.has_present_files(home.path()));

    let codex = SessionSource::Codex(ID.into());
    assert!(!codex.has_present_files(home.path()));
    write(&home, CODEX, codex_rollout().as_bytes());
    assert!(codex.has_present_files(home.path()));
    let duplicate = format!(
        ".codex/sessions/2026/12/15/rollout-2026-12-15T10-00-00-{}.jsonl",
        ID.replace('-', "")
    );
    write(&home, &duplicate, codex_rollout().as_bytes());
    assert!(!codex.has_present_files(home.path()));

    let antigravity = SessionSource::Antigravity(ID.into());
    assert!(!antigravity.has_present_files(home.path()));
    write(&home, DB, b"sqlite-bytes");
    assert!(antigravity.has_present_files(home.path()));
    let journal = write(&home, &format!("{DB}-journal"), b"");
    let wal = write(&home, &format!("{DB}-wal"), b"wal-bytes");
    assert!(antigravity.has_present_files(home.path()));
    fs::write(&journal, b"pending").unwrap();
    assert!(!antigravity.has_present_files(home.path()));
    fs::remove_file(&journal).unwrap();
    fs::remove_file(&wal).unwrap();
    symlink(&other, &wal).unwrap();
    assert!(!antigravity.has_present_files(home.path()));
}
