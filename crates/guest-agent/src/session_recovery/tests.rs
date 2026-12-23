use super::*;
use crate::env::Framework;
use crate::session_metadata::SessionMetadataStore;
use sha2::{Digest, Sha256};
use std::fs::File;
use std::os::unix::fs::symlink;
use tempfile::tempdir;

const HISTORY: &str = ".claude/projects/-home-user-workspace/current.jsonl";

#[test]
fn recovery_uses_only_the_current_observation_and_preserves_native_metadata() {
    let memory = tempdir().unwrap();
    let old = tempdir().unwrap();
    let clean = tempdir().unwrap();
    let recovery = memory.path().join("recovery");
    let observations = SessionMetadataStore::default();
    observations.capture(Framework::ClaudeCode, "current".into());
    let source = observations.captured().unwrap().source().unwrap();
    save_source(memory.path(), "previous", source).unwrap();
    assert!(load_source(memory.path(), "run").is_err());
    save_source(memory.path(), "run", source).unwrap();
    let source = load_source(memory.path(), "run").unwrap();
    let file = old.path().join(HISTORY);
    fs::create_dir_all(file.parent().unwrap()).unwrap();
    let content = br#"{"sessionId":"current","message":"intact"}"#;
    fs::write(&file, content).unwrap();
    fs::write(file.with_file_name("other.jsonl"), b"unrelated").unwrap();
    fs::write(old.path().join("secret"), b"private").unwrap();
    let stamp = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1000);
    File::open(&file).unwrap().set_modified(stamp).unwrap();

    // No final identity file exists on the source volume.
    stage(old.path(), &recovery, "run", source).unwrap();
    drop(old);
    assert!(install(clean.path(), &recovery, "other-run").is_err());
    install(clean.path(), &recovery, "run").unwrap();
    let restored = clean.path().join(HISTORY);
    assert_eq!(fs::read(&restored).unwrap(), content);
    assert_eq!(restored.metadata().unwrap().modified().unwrap(), stamp);
    assert_eq!(
        restored.metadata().unwrap().uid(),
        clean.path().metadata().unwrap().uid()
    );
    assert!(!restored.with_file_name("other.jsonl").exists());
    assert!(!clean.path().join("secret").exists());
}

#[test]
fn rejects_unsafe_sources_bad_snapshots_and_existing_targets() {
    let scratch = tempdir().unwrap();
    let old = tempdir().unwrap();
    let clean = tempdir().unwrap();
    let recovery = scratch.path().join("recovery");
    let source = SessionSource::ClaudeCode("current".into());
    assert!(check_scratch(old.path(), &old.path().join("snapshot")).is_err());
    assert_eq!(
        stage(
            old.path(),
            &scratch.path().join("missing"),
            "run",
            source.clone()
        ),
        Err(exit::FILE_MISSING)
    );
    let file = old.path().join(HISTORY);
    fs::create_dir_all(file.parent().unwrap()).unwrap();
    fs::write(&file, b"private malformed record").unwrap();
    assert_eq!(
        stage(
            old.path(),
            &scratch.path().join("invalid"),
            "run",
            source.clone()
        ),
        Err(exit::SESSION_REJECTED)
    );
    fs::write(&file, br#"{"sessionId":"current","data":"A"}"#).unwrap();
    symlink(&file, scratch.path().join(OBSERVATION)).unwrap();
    assert!(load_source(scratch.path(), "run").is_err());
    stage(old.path(), &recovery, "run", source).unwrap();
    fs::create_dir(clean.path().join(".claude")).unwrap();
    assert_eq!(
        install(clean.path(), &recovery, "run"),
        Err(exit::PLACEMENT_FAILED)
    );
    assert!(!clean.path().join(HISTORY).exists());

    // Valid equal-length history with a different digest must fail too.
    fs::write(
        recovery.join("home").join(HISTORY),
        br#"{"sessionId":"current","data":"B"}"#,
    )
    .unwrap();
    let fresh = tempdir().unwrap();
    assert_eq!(
        install(fresh.path(), &recovery, "run"),
        Err(exit::SNAPSHOT_FAILED)
    );
    assert_eq!(fresh.path().read_dir().unwrap().count(), 0);
}

#[test]
fn staging_distinguishes_copy_io_from_a_rejected_database() {
    let old = tempdir().unwrap();
    let scratch = tempdir().unwrap();
    let id = uuid::Uuid::new_v4().to_string();
    let db = old
        .path()
        .join(format!(".gemini/antigravity-cli/conversations/{id}.db"));
    fs::create_dir_all(db.parent().unwrap()).unwrap();
    fs::write(&db, b"private malformed database").unwrap();
    let source = SessionSource::Antigravity(id);
    let recovery = scratch.path().join("recovery");
    assert_eq!(
        stage(old.path(), &recovery, "run", source.clone()),
        Err(exit::DATABASE_REJECTED)
    );
    assert!(!recovery.join("snapshot").exists());

    // The no-follow open of a symlink fails before database validation.
    symlink(&db, db.with_extension("db-wal")).unwrap();
    assert_eq!(
        stage(old.path(), &scratch.path().join("unsafe"), "run", source),
        Err(exit::COPY_FAILED)
    );
}

#[test]
fn entire_session_larger_than_128_mib_survives_drive_replacement() {
    let old = tempdir().unwrap();
    let scratch = tempdir().unwrap();
    let clean = tempdir().unwrap();
    let id = uuid::Uuid::new_v4().to_string();
    let relative = format!(".gemini/antigravity-cli/conversations/{id}.db");
    let original = old.path().join(&relative);
    fs::create_dir_all(original.parent().unwrap()).unwrap();
    let db = rusqlite::Connection::open(&original).unwrap();
    db.execute_batch(
        "CREATE TABLE messages(body BLOB);
         WITH RECURSIVE rows(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM rows WHERE n<2049)
         INSERT INTO messages SELECT zeroblob(65536) FROM rows;",
    )
    .unwrap();
    drop(db);
    fn digest(path: &Path) -> (u64, [u8; 32]) {
        let mut hash = Sha256::new();
        use std::io::BufRead;
        let mut reader = io::BufReader::new(File::open(path).unwrap());
        let mut bytes = 0;
        loop {
            let buf = reader.fill_buf().unwrap();
            if buf.is_empty() {
                break;
            }
            let n = buf.len();
            hash.update(buf);
            bytes += n as u64;
            reader.consume(n);
        }
        (bytes, hash.finalize().into())
    }
    let expected = digest(&original);
    assert!(expected.0 > 128 * 1024 * 1024);
    let recovery = scratch.path().join("recovery");
    stage(old.path(), &recovery, "run", SessionSource::Antigravity(id)).unwrap();
    drop(old);
    install(clean.path(), &recovery, "run").unwrap();
    assert_eq!(digest(&clean.path().join(relative)), expected);
}
