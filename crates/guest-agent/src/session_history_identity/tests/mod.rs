use super::*;

const LARGE_SESSION_HISTORY_SIZE_BYTES: usize = 1024 * 1024 + 1;
const PREVIOUS_GUEST_VERIFY_CAP_BYTES: u64 = 32 * 1024 * 1024;
const CLAUDE_SESSION_ID: &str = "session-identity-test";

fn home_fixture() -> tempfile::TempDir {
    std::fs::create_dir_all("/home/user").unwrap();
    tempfile::tempdir_in("/home/user").unwrap()
}

fn session_hash(session_id: &str) -> String {
    hex::encode(Sha256::digest(session_id.as_bytes()))
}

fn claude_history_source(dir: &tempfile::TempDir) -> (std::path::PathBuf, SessionHistorySourceRef) {
    let config_dir = dir.path().join("claude-config");
    let history_path = config_dir
        .join("projects")
        .join("-home-user-workspace")
        .join(format!("{CLAUDE_SESSION_ID}.jsonl"));
    std::fs::create_dir_all(history_path.parent().unwrap()).unwrap();
    (
        history_path,
        SessionHistorySourceRef::ClaudeCode {
            config_dir: config_dir.to_string_lossy().into_owned(),
            working_dir: crate::paths::CANONICAL_WORKING_DIR.to_string(),
            session_id: CLAUDE_SESSION_ID.to_string(),
        },
    )
}

fn claude_identity(
    source: SessionHistorySourceRef,
    history_hash: impl Into<String>,
    history_size: u64,
) -> SessionHistoryIdentity {
    SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        session_hash(CLAUDE_SESSION_ID),
        SessionHistoryRefKind::Blob,
        history_hash,
        history_size,
        source,
    )
    .unwrap()
}

#[test]
fn builds_pi_jsonl_history_identity() {
    let session_id = "00000000-0000-4000-8000-000000000001";
    let history = br#"{"type":"session","id":"00000000-0000-4000-8000-000000000001"}"#;
    let history_path = format!(
        "{}/restored-{session_id}.jsonl",
        api_contracts::generated::constants::runners::paths::CANONICAL_PI_SESSION_DIR,
    );
    let history_source = SessionHistorySourceRef::Pi {
        session_path: history_path,
        session_id: session_id.to_string(),
    };
    let identity = build_final_session_history_identity(
        env::Framework::Pi,
        session_id,
        &hex::encode(Sha256::digest(history)),
        history.len() as u64,
        &history_source,
    )
    .unwrap();

    assert_eq!(identity.framework, SessionHistoryFramework::Pi);
    assert_eq!(identity.history_ref_kind, SessionHistoryRefKind::LocalHome);
    assert_eq!(identity.history_source, history_source);
    assert_eq!(
        identity.session_id_hash,
        hex::encode(Sha256::digest(session_id.as_bytes()))
    );
}

#[test]
fn rejects_history_mismatch() {
    let dir = home_fixture();
    let (history_path, source) = claude_history_source(&dir);
    std::fs::write(&history_path, b"changed").unwrap();
    let identity = claude_identity(source, "b".repeat(64), 7);
    let err = verify_retained_home_identity(&identity).unwrap_err();
    assert!(matches!(
        err,
        SessionHistoryIdentityVerifyError::HistoryMismatch
    ));
}

#[test]
fn rejects_oversized_metadata_file() {
    let dir = tempfile::tempdir().unwrap();
    let metadata_path = dir.path().join("identity.json");
    crate::paths::write_private(
        &metadata_path,
        vec![b'x'; FINAL_SESSION_HISTORY_IDENTITY_MAX_BYTES as usize + 1],
    )
    .unwrap();

    let err = read_final_session_history_identity(metadata_path).unwrap_err();
    assert!(matches!(
        err,
        SessionHistoryIdentityVerifyError::InvalidMetadata(
            SessionHistoryIdentityError::MetadataTooLarge
        )
    ));
}

#[test]
fn build_allows_large_history_metadata() {
    let identity = claude_identity(
        SessionHistorySourceRef::ClaudeCode {
            config_dir: "/claude-config".to_string(),
            working_dir: crate::paths::CANONICAL_WORKING_DIR.to_string(),
            session_id: CLAUDE_SESSION_ID.to_string(),
        },
        "b".repeat(64),
        LARGE_SESSION_HISTORY_SIZE_BYTES as u64,
    );

    assert_eq!(
        identity.history_size_bytes,
        LARGE_SESSION_HISTORY_SIZE_BYTES as u64
    );
}

#[test]
fn verifies_history_above_previous_guest_verify_cap() {
    let history_size = PREVIOUS_GUEST_VERIFY_CAP_BYTES + 1;
    assert!(history_size < RESUME_SESSION_HISTORY_MAX_BYTES);

    let dir = home_fixture();
    let (history_path, source) = claude_history_source(&dir);
    std::fs::File::create(&history_path)
        .unwrap()
        .set_len(history_size)
        .unwrap();
    // head -c 33554433 /dev/zero | sha256sum
    let identity = claude_identity(
        source,
        "bdf7fbb54387c24608fd757a1b31c32cabcd7b6bee8ff3345c897139fffc072a",
        history_size,
    );
    verify_retained_home_identity(&identity).unwrap();
}

#[test]
fn rejects_current_history_larger_than_identity_size() {
    let dir = home_fixture();
    let (history_path, source) = claude_history_source(&dir);
    let expected_history = vec![b'a'; LARGE_SESSION_HISTORY_SIZE_BYTES - 1];
    let oversized_history = vec![b'a'; LARGE_SESSION_HISTORY_SIZE_BYTES];
    std::fs::write(&history_path, oversized_history).unwrap();
    let identity = claude_identity(
        source,
        hex::encode(Sha256::digest(&expected_history)),
        expected_history.len() as u64,
    );
    let err = verify_retained_home_identity(&identity).unwrap_err();
    assert!(matches!(
        err,
        SessionHistoryIdentityVerifyError::HistoryMismatch
    ));
}

#[test]
fn rejects_history_above_resume_cap() {
    let dir = tempfile::tempdir().unwrap();
    let (history_path, source) = claude_history_source(&dir);
    std::fs::write(&history_path, b"small").unwrap();
    let identity = claude_identity(source, "b".repeat(64), RESUME_SESSION_HISTORY_MAX_BYTES + 1);
    let err = verify_retained_home_identity(&identity).unwrap_err();
    assert!(matches!(
        err,
        SessionHistoryIdentityVerifyError::HistoryTooLarge
    ));
}

#[test]
fn rejects_history_source_that_does_not_match_the_session_id_hash() {
    let dir = home_fixture();
    let (history_path, source) = claude_history_source(&dir);
    let history = b"history";
    std::fs::write(&history_path, history).unwrap();
    let mut identity = claude_identity(
        source,
        hex::encode(Sha256::digest(history)),
        history.len() as u64,
    );
    verify_retained_home_identity(&identity).unwrap();

    identity.session_id_hash = session_hash("different-session");
    let err = verify_retained_home_identity(&identity).unwrap_err();
    assert!(matches!(
        err,
        SessionHistoryIdentityVerifyError::FrameworkMismatch
    ));
}

#[cfg(target_os = "linux")]
#[test]
fn verifies_antigravity_wal_session_history_and_rejects_sidecar_tampering() {
    use crate::session_history::{test_sqlite_db_bytes, test_sqlite_wal_bytes};
    use std::os::unix::fs::symlink;

    let dir = home_fixture();
    let conversations = dir.path().join("conversations");
    std::fs::create_dir_all(&conversations).unwrap();
    let session_id = "ec30d0a7-1690-4e41-9da9-34dbca47bb8a";
    let db_path = conversations.join(format!("{session_id}.db"));
    let wal_path = conversations.join(format!("{session_id}.db-wal"));
    let journal_path = conversations.join(format!("{session_id}.db-journal"));
    let shm_path = conversations.join(format!("{session_id}.db-shm"));
    let source = SessionHistorySourceRef::Antigravity {
        conversations_dir: conversations.to_string_lossy().into_owned(),
        session_id: session_id.into(),
    };

    // Clean .db proof matches plain Sha256(.db) and rejects newly appended -wal or -journal.
    let db_bytes = test_sqlite_db_bytes(32_768, 512);
    std::fs::write(&db_path, &db_bytes).unwrap();
    let clean_identity = build_final_session_history_identity(
        env::Framework::Antigravity,
        session_id,
        &hex::encode(Sha256::digest(&db_bytes)),
        db_bytes.len() as u64,
        &source,
    )
    .unwrap();
    verify_retained_home_identity(&clean_identity).unwrap();

    let wal_bytes = test_sqlite_wal_bytes(32_768, true, b"uncheckpointed-turn");
    std::fs::write(&wal_path, &wal_bytes).unwrap();
    assert!(matches!(
        verify_retained_home_identity(&clean_identity),
        Err(SessionHistoryIdentityVerifyError::HistoryMismatch)
    ));
    std::fs::remove_file(&wal_path).unwrap();

    std::fs::write(&journal_path, b"rollback-journal").unwrap();
    assert!(matches!(
        verify_retained_home_identity(&clean_identity),
        Err(SessionHistoryIdentityVerifyError::HistoryMismatch)
    ));
    std::fs::remove_file(&journal_path).unwrap();

    // Unclean .db + -wal + -shm proof verifies via composite digest and tolerates -shm churn.
    std::fs::write(&wal_path, &wal_bytes).unwrap();
    std::fs::write(&shm_path, vec![0u8; 4096]).unwrap();
    let digest = session_history::resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(RESUME_SESSION_HISTORY_MAX_BYTES)
        .unwrap();
    let wal_identity = build_final_session_history_identity(
        env::Framework::Antigravity,
        session_id,
        &digest.sha256_hex,
        digest.size_bytes,
        &source,
    )
    .unwrap();
    verify_retained_home_identity(&wal_identity).unwrap();

    std::fs::remove_file(&shm_path).unwrap();
    verify_retained_home_identity(&wal_identity).unwrap();

    // Mutating, deleting, or corrupting -wal invalidates the composite proof.
    let wal_tampered = test_sqlite_wal_bytes(32_768, true, b"uncheckpointed-TAMP");
    std::fs::write(&wal_path, &wal_tampered).unwrap();
    assert!(matches!(
        verify_retained_home_identity(&wal_identity),
        Err(SessionHistoryIdentityVerifyError::HistoryMismatch)
    ));

    std::fs::remove_file(&wal_path).unwrap();
    assert!(matches!(
        verify_retained_home_identity(&wal_identity),
        Err(SessionHistoryIdentityVerifyError::HistoryMismatch)
    ));

    // Symlinked -shm fails closed even when .db and -wal match.
    std::fs::write(&wal_path, &wal_bytes).unwrap();
    let outside = dir.path().join("outside-shm");
    std::fs::write(&outside, vec![0u8; 64]).unwrap();
    symlink(&outside, &shm_path).unwrap();
    assert!(matches!(
        verify_retained_home_identity(&wal_identity),
        Err(SessionHistoryIdentityVerifyError::HistoryRead(_))
    ));
}
