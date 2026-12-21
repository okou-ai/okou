use crate::env::Framework;
use crate::events::capture_session;
use crate::session_metadata::{SessionMetadataStore, SessionSource};
use rusqlite::Connection;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::fs;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use tempfile::TempDir;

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
fn observed_id_selects_raw_or_zstd_rollout_without_an_identity_file() {
    let metadata = SessionMetadataStore::default();
    for id in [ID, "8b1866dc-afc8-46b6-a718-a897379857f7"] {
        capture_session(
            &metadata,
            Framework::Codex,
            &json!({"type":"thread.started","thread_id":id}),
        );
    }
    let source = metadata.captured().unwrap().source().unwrap();
    let home = tempfile::tempdir().unwrap();
    let rollout = codex_rollout();
    let raw = write(&home, CODEX, rollout.as_bytes());
    write(
        &home,
        ".codex/sessions/2026/12/14/newer.jsonl",
        b"unrelated",
    );
    check_copy(&home, source, CODEX, rollout.as_bytes());
    let zstd = zstd::stream::encode_all(rollout.as_bytes(), 1).unwrap();
    let compressed = format!("{CODEX}.zst");
    write(&home, &compressed, &zstd);
    let out = tempfile::tempdir().unwrap();
    assert!(source.copy_to(home.path(), out.path()).is_err());
    fs::remove_file(raw).unwrap();
    check_copy(&home, source, &compressed, &zstd);
    write(&home, &compressed, &zstd[..zstd.len() - 1]);
    assert!(source.copy_to(home.path(), out.path()).is_err());
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn claude_and_pi_use_the_observed_project_file_and_native_id() {
    let home = tempfile::tempdir().unwrap();
    let claude = SessionSource::ClaudeCode("current".into());
    let history = br#"{"type":"file-history-snapshot"}
{"type":"user","sessionId":"current","message":{"content":"prompt"}}"#;
    write(&home, CLAUDE, history);
    check_copy(&home, &claude, CLAUDE, history);

    let metadata = SessionMetadataStore::default();
    metadata.capture_pi("correlation", "native", &format!("/home/user/{PI}"));
    metadata.capture(Framework::Pi, "correlation".into());
    let source = metadata.captured().unwrap().source().unwrap();
    let history = br#"{"type":"session","id":"native","version":3}
{"type":"message","id":"entry","parentId":null,"message":{"role":"user","content":"hello"}}"#;
    write(&home, PI, history);
    write(&home, &PI.replace("active", "newer"), b"unrelated");
    check_copy(&home, source, PI, history);
    let out = tempfile::tempdir().unwrap();
    write(&home, PI, br#"{"type":"session","id":"correlation"}"#);
    assert!(source.copy_to(home.path(), out.path()).is_err());
}

#[test]
fn pi_requires_the_exact_reported_file() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    write(
        &home,
        PI,
        br#"{"type":"session","id":"native","version":3}"#,
    );
    let path = format!("/home/user/{PI}");
    for file in [
        format!("{path}/"),
        format!("{path}/."),
        format!("/home/user/./{PI}"),
        format!("/home/user//{PI}"),
    ] {
        let metadata = SessionMetadataStore::default();
        metadata.capture_pi("correlation", "native", &file);
        assert!(metadata.captured().is_none());

        let source = SessionSource::Pi {
            id: "native".into(),
            file: file.into(),
        };
        assert!(source.copy_to(home.path(), out.path()).is_err());
    }
    assert_eq!(out.path().read_dir().unwrap().count(), 0);
}

#[test]
fn wal_only_commits_survive_without_modifying_the_original() {
    let home = tempfile::tempdir().unwrap();
    let out = tempfile::tempdir().unwrap();
    let path = write(&home, DB, &[]);
    let db = Connection::open(&path).unwrap();
    db.execute_batch(
        "PRAGMA journal_mode=WAL; PRAGMA wal_autocheckpoint=0;
        CREATE TABLE messages(text TEXT); INSERT INTO messages VALUES ('committed');",
    )
    .unwrap();
    let wal = home.path().join(format!("{DB}-wal"));
    let db_bytes = fs::read(&path).unwrap();
    let wal_bytes = fs::read(&wal).unwrap();
    assert!(wal_bytes.len() > 32);
    let metadata = SessionMetadataStore::default();
    capture_session(
        &metadata,
        Framework::Antigravity,
        &json!({"type":"system","subtype":"init","session_id":ID}),
    );
    let source = metadata.captured().unwrap().source().unwrap();
    let copy = source.copy_to(home.path(), out.path()).unwrap();
    assert_eq!(fs::read(&path).unwrap(), db_bytes);
    assert_eq!(fs::read(&wal).unwrap(), wal_bytes);
    let snapshot = copy.home.path().join(DB);
    assert_eq!(snapshot.parent().unwrap().read_dir().unwrap().count(), 1);
    let restored = Connection::open(&snapshot).unwrap();
    let value: String = restored
        .query_row("SELECT text FROM messages", [], |r| r.get(0))
        .unwrap();
    assert_eq!(value, "committed");
    db.execute_batch("PRAGMA wal_checkpoint(RESTART)").unwrap();
    db.execute("INSERT INTO messages VALUES ('later')", [])
        .unwrap();
    assert_eq!(wal.metadata().unwrap().len(), wal_bytes.len() as u64);
    let restarted = source.copy_to(home.path(), out.path()).unwrap();
    let second = Connection::open(restarted.home.path().join(DB)).unwrap();
    let count: i64 = second
        .query_row("SELECT count(*) FROM messages", [], |r| r.get(0))
        .unwrap();
    assert_eq!(count, 2);
    drop(db);
    assert!(source.copy_to(home.path(), out.path()).is_ok());
    let journal = write(&home, &format!("{DB}-journal"), b"pending");
    assert!(source.copy_to(home.path(), out.path()).is_err());
    fs::remove_file(journal).unwrap();
    write(
        &home,
        &format!("{DB}-wal"),
        &wal_bytes[..wal_bytes.len() - 1],
    );
    assert!(source.copy_to(home.path(), out.path()).is_err());
    fs::remove_file(&wal).unwrap();
    write(&home, DB, b"not sqlite");
    assert!(source.copy_to(home.path(), out.path()).is_err());
}

// Compare native behavior on two independent Homes. Only the packaged CLI
// decides what is visible in its workspace listing.
#[tokio::test]
#[ignore = "requires the packaged /usr/bin/codex"]
async fn packaged_codex_preserves_listing_and_readback() -> Result<(), Box<dyn std::error::Error>> {
    use crate::cli::codex_app_server::{CodexAppServerClient, CodexAppServerConfig};
    use api_contracts::generated::constants::runners::paths::CANONICAL_WORKING_DIR;
    use tokio::time::{Duration, timeout};

    const CLIENT_TIMEOUT: Duration = Duration::from_secs(5);

    async fn inspect(home: &Path) -> Result<(bool, Value), Box<dyn std::error::Error>> {
        let config = CodexAppServerConfig::new("/usr/bin/codex", home.join(".codex"))
            .with_child_env(
                home.to_str().unwrap(),
                &Default::default(),
                "http://127.0.0.1",
            )
            .with_current_dir(home)
            .with_env("TMPDIR", home.to_str().unwrap())
            .with_env("HTTPS_PROXY", "http://127.0.0.1:1")
            .with_env("HTTP_PROXY", "http://127.0.0.1:1")
            .with_config_overrides([
                "analytics.enabled=false",
                "check_for_update_on_startup=false",
            ]);
        let mut client = CodexAppServerClient::spawn(config)?;
        client.initialize().await?;
        let params = json!({
            "cwd": CANONICAL_WORKING_DIR, "sortKey": "updated_at", "sortDirection":"desc", "limit": 1
        });
        let list = client.request_value("thread/list", params).await?;
        let mut read = client
            .request_value("thread/read", json!({"threadId": ID, "includeTurns": true}))
            .await?;
        client.shutdown().await?;
        assert_eq!(read["thread"]["id"], ID);
        let listed = list["data"]
            .as_array()
            .unwrap()
            .first()
            .is_some_and(|row| row["id"] == ID);
        Ok((listed, read["thread"]["turns"].take()))
    }

    let source = SessionSource::Codex(ID.into());
    let out = tempfile::tempdir()?;
    let header = codex_header(ID);
    let message = codex_message();
    let event = codex_user_event();
    let late = |n| {
        format!(
            "{header}\n{}{event}\n{message}\n",
            format!("{message}\n").repeat(n)
        )
    };
    let standard = codex_rollout();
    let mut relocated = codex_header(ID);
    relocated["payload"]["cwd"] = json!("/another/workspace");
    for history in [
        standard.clone(),
        format!("{relocated}\n{event}\n{message}\n"),
        format!("{header}\n{message}\n"),
        late(208),
        late(209),
    ] {
        for (path, bytes) in [
            (CODEX.to_string(), history.as_bytes().to_vec()),
            (
                format!("{CODEX}.zst"),
                zstd::stream::encode_all(history.as_bytes(), 1)?,
            ),
        ] {
            let home = tempfile::tempdir()?;
            write(&home, &path, &bytes);
            let copy = source.copy_to(home.path(), out.path())?;
            let original = timeout(CLIENT_TIMEOUT, inspect(home.path())).await??;
            if history == standard {
                assert!(original.0);
                assert_eq!(original.1[0]["items"][0]["content"][0]["text"], "hello");
            }
            let copied = timeout(CLIENT_TIMEOUT, inspect(copy.home.path())).await??;
            assert_eq!(copied, original);
        }
    }
    Ok(())
}
