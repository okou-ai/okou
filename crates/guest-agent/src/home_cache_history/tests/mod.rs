use super::*;
use crate::session_history_identity::SessionHistoryIdentityVerifyError;
use guest_contracts::session_history_identity::{
    SessionHistoryFramework, SessionHistoryIdentity, SessionHistoryIdentityExpectation,
    SessionHistoryRefKind, SessionHistorySourceRef,
};
use std::io::{Seek, SeekFrom, Write};

fn owned_home_fixture() -> tempfile::TempDir {
    // The canonical Guest home need not exist in a host/CI test container.
    // Only the UUID-owned child is removed; concurrent tests never remove
    // the shared parent. Canonical history files are separately UUID-owned.
    std::fs::create_dir_all("/home/user").unwrap();
    tempfile::tempdir_in("/home/user").unwrap()
}

#[test]
fn retained_codex_proof_checks_raw_and_zstd_history_and_read_limits() {
    let dir = owned_home_fixture();
    let runtime = dir.path().join("runtime/current");
    let proof_path = dir.path().join("cache/proof.json");
    let thread = uuid::Uuid::new_v4().to_string();
    let day = Path::new("/home/user/.codex/sessions/2026/10/09");
    std::fs::create_dir_all(day).unwrap();
    let raw = day.join(format!("rollout-{}.jsonl", thread.replace('-', "")));
    let encoded = raw.with_extension("jsonl.zst");
    struct OwnedHistories(Vec<PathBuf>);
    impl Drop for OwnedHistories {
        fn drop(&mut self) {
            for path in &self.0 {
                let _ = std::fs::remove_file(path);
            }
        }
    }
    let _owned = OwnedHistories(vec![raw.clone(), encoded.clone()]);
    let history = br#"{"type":"session_meta","timestamp":"2026-10-09T00:00:00Z"}"#;
    let identity = SessionHistoryIdentity::new(
        SessionHistoryFramework::Codex,
        hex::encode(Sha256::digest(thread.as_bytes())),
        SessionHistoryRefKind::Blob,
        hex::encode(Sha256::digest(history)),
        history.len() as u64,
        SessionHistorySourceRef::Codex {
            sessions_dir: "/home/user/.codex/sessions".into(),
            thread_id: thread,
        },
    )
    .unwrap();
    let metadata = guest_contracts::runtime_paths::final_session_history_identity_file(&runtime);
    guest_contracts::runtime_paths::write_private(&metadata, identity.to_json_vec().unwrap())
        .unwrap();
    let compressed = zstd::encode_all(history.as_slice(), 0).unwrap();
    for zstd in [false, true] {
        let _ = std::fs::remove_file(&raw);
        let _ = std::fs::remove_file(&encoded);
        if zstd {
            std::fs::write(&encoded, &compressed).unwrap();
        } else {
            std::fs::write(&raw, history).unwrap();
        }
        let binding = capture_at_path(
            Some(&runtime),
            None,
            "74b68da0-6e0a-4adc-a68e-65a04c4885c4",
            &proof_path,
        )
        .persist()
        .unwrap()
        .unwrap();
        let request = HomeCacheHistoryVerifyRequest {
            expected: SessionHistoryIdentityExpectation::new(
                identity.framework,
                identity.session_id_hash.clone(),
                identity.history_ref_kind,
                identity.history_hash.clone(),
                identity.history_size_bytes,
            )
            .unwrap(),
            source: identity.history_source.clone(),
            binding,
        };
        assert!(verify_at_path(&request, &proof_path));
        if zstd {
            let mut corrupt = std::fs::read(&encoded).unwrap();
            corrupt.pop().unwrap();
            std::fs::write(&encoded, corrupt).unwrap();
            assert!(!verify_at_path(&request, &proof_path));

            let mut expanded = history.to_vec();
            expanded.push(b'\n');
            std::fs::write(&encoded, zstd::encode_all(expanded.as_slice(), 0).unwrap()).unwrap();
            assert!(matches!(
                verify_retained_home_identity(&identity),
                Err(SessionHistoryIdentityVerifyError::HistoryMismatch)
            ));
            assert!(!verify_at_path(&request, &proof_path));

            // The skippable frame inflates the encoded size without changing decoded bytes.
            let mut file = std::fs::File::create(&encoded).unwrap();
            let padding = 256 * 1024 * 1024u32;
            file.write_all(&0x184D2A50u32.to_le_bytes()).unwrap();
            file.write_all(&padding.to_le_bytes()).unwrap();
            file.seek(SeekFrom::Current(i64::from(padding))).unwrap();
            file.write_all(&compressed).unwrap();
            drop(file);
            assert!(matches!(
                verify_retained_home_identity(&identity),
                Err(SessionHistoryIdentityVerifyError::HistoryTooLarge)
            ));
            assert!(!verify_at_path(&request, &proof_path));
            std::fs::write(&encoded, &compressed).unwrap();
        }
        std::fs::write(
            if zstd { &raw } else { &encoded },
            if zstd {
                history.as_slice()
            } else {
                compressed.as_slice()
            },
        )
        .unwrap();
        assert!(!verify_at_path(&request, &proof_path));
        assert!(
            capture_at_path(
                Some(&runtime),
                None,
                "74b68da0-6e0a-4adc-a68e-65a04c4885c4",
                &proof_path
            )
            .persist()
            .unwrap()
            .is_none()
        );
        assert!(!proof_path.exists());
    }
}

#[test]
fn captured_live_bytes_and_surviving_proof_are_both_required() {
    // A real home-contained temp tree, not an overridden source reader.
    let dir = owned_home_fixture();
    let config = dir.path().join("claude");
    let history = config.join("projects/-home-user-workspace/session-1.jsonl");
    std::fs::create_dir_all(history.parent().unwrap()).unwrap();
    std::fs::write(&history, b"history").unwrap();
    let runtime = dir.path().join("runtime/current");
    let metadata = guest_contracts::runtime_paths::final_session_history_identity_file(&runtime);
    let identity = SessionHistoryIdentity::new(
        SessionHistoryFramework::ClaudeCode,
        hex::encode(Sha256::digest(b"session-1")),
        SessionHistoryRefKind::Blob,
        hex::encode(Sha256::digest(b"history")),
        7,
        SessionHistorySourceRef::ClaudeCode {
            config_dir: config.to_string_lossy().into_owned(),
            working_dir: "/home/user/workspace".into(),
            session_id: "session-1".into(),
        },
    )
    .unwrap();
    guest_contracts::runtime_paths::write_private(&metadata, identity.to_json_vec().unwrap())
        .unwrap();
    let proof_path = dir.path().join("cache/proof.json");
    let binding = capture_at_path(
        Some(&runtime),
        None,
        "74b68da0-6e0a-4adc-a68e-65a04c4885c4",
        &proof_path,
    )
    .persist()
    .unwrap()
    .unwrap();
    let mut request = HomeCacheHistoryVerifyRequest {
        expected: SessionHistoryIdentityExpectation::new(
            identity.framework,
            identity.session_id_hash,
            identity.history_ref_kind,
            identity.history_hash,
            7,
        )
        .unwrap(),
        source: identity.history_source,
        binding,
    };
    assert!(verify_at_path(&request, &proof_path));
    std::fs::remove_dir_all(&runtime).unwrap();
    assert!(verify_at_path(&request, &proof_path));
    request.binding.proof.generation = uuid::Uuid::new_v4().to_string();
    assert!(!verify_at_path(&request, &proof_path));
    request.binding = HomeCacheHistoryProofBinding {
        proof: HomeCacheHistoryProof::from_json_slice(&std::fs::read(&proof_path).unwrap())
            .unwrap(),
        sha256: hex::encode(Sha256::digest(std::fs::read(&proof_path).unwrap())),
    };
    request.binding.sha256 = "f".repeat(64);
    assert!(!verify_at_path(&request, &proof_path));
    request.binding.sha256 = hex::encode(Sha256::digest(std::fs::read(&proof_path).unwrap()));
    std::fs::write(&history, b"changed").unwrap();
    assert!(!verify_at_path(&request, &proof_path));
    std::fs::write(&proof_path, b"corrupt").unwrap();
    assert!(!verify_at_path(&request, &proof_path));
    assert!(
        capture_at_path(
            Some(&runtime),
            None,
            "74b68da0-6e0a-4adc-a68e-65a04c4885c4",
            &proof_path
        )
        .persist()
        .unwrap()
        .is_none()
    );
    assert!(!proof_path.exists());
}

#[cfg(target_os = "linux")]
#[test]
fn retained_antigravity_proof_covers_wal_and_clears_on_sidecar_tampering() {
    use crate::session_history::{
        resolve_session_history_from_source, test_sqlite_db_bytes, test_sqlite_wal_bytes,
    };

    let dir = owned_home_fixture();
    let conversations = Path::new("/home/user/.gemini/antigravity-cli/conversations");
    std::fs::create_dir_all(conversations).unwrap();
    let session_id = uuid::Uuid::new_v4().to_string();
    let db_path = conversations.join(format!("{session_id}.db"));
    let wal_path = conversations.join(format!("{session_id}.db-wal"));
    let shm_path = conversations.join(format!("{session_id}.db-shm"));
    let journal_path = conversations.join(format!("{session_id}.db-journal"));
    struct OwnedFiles(Vec<PathBuf>);
    impl Drop for OwnedFiles {
        fn drop(&mut self) {
            for path in &self.0 {
                let _ = std::fs::remove_file(path);
            }
        }
    }
    let _owned = OwnedFiles(vec![
        db_path.clone(),
        wal_path.clone(),
        shm_path.clone(),
        journal_path,
    ]);
    let source = SessionHistorySourceRef::Antigravity {
        conversations_dir: conversations.to_string_lossy().into_owned(),
        session_id: session_id.clone(),
    };

    let db_bytes = test_sqlite_db_bytes(32_768, 512);
    let wal_bytes = test_sqlite_wal_bytes(32_768, true, b"turn-2-wal-payload");
    std::fs::write(&db_path, &db_bytes).unwrap();
    std::fs::write(&wal_path, &wal_bytes).unwrap();
    std::fs::write(&shm_path, vec![0u8; 4096]).unwrap();

    let digest = resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(64 * 1024 * 1024)
        .unwrap();
    let identity = SessionHistoryIdentity::new(
        SessionHistoryFramework::Antigravity,
        hex::encode(Sha256::digest(session_id.as_bytes())),
        SessionHistoryRefKind::LocalHome,
        digest.sha256_hex,
        digest.size_bytes,
        source,
    )
    .unwrap();

    let runtime = dir.path().join("runtime/current");
    let metadata = guest_contracts::runtime_paths::final_session_history_identity_file(&runtime);
    guest_contracts::runtime_paths::write_private(&metadata, identity.to_json_vec().unwrap())
        .unwrap();
    let proof_path = dir.path().join("cache/proof.json");

    let binding = capture_at_path(
        Some(&runtime),
        None,
        "74b68da0-6e0a-4adc-a68e-65a04c4885c4",
        &proof_path,
    )
    .persist()
    .unwrap()
    .unwrap();
    let request = HomeCacheHistoryVerifyRequest {
        expected: SessionHistoryIdentityExpectation::new(
            identity.framework,
            identity.session_id_hash.clone(),
            identity.history_ref_kind,
            identity.history_hash.clone(),
            identity.history_size_bytes,
        )
        .unwrap(),
        source: identity.history_source.clone(),
        binding,
    };

    assert!(verify_at_path(&request, &proof_path));

    // Removing volatile -shm preserves proof validity.
    std::fs::remove_file(&shm_path).unwrap();
    assert!(verify_at_path(&request, &proof_path));

    // Tampering with -wal invalidates verification and makes capture clear the surviving proof.
    let tampered_wal = test_sqlite_wal_bytes(32_768, true, b"turn-2-wal-TAMPERD");
    std::fs::write(&wal_path, &tampered_wal).unwrap();
    assert!(!verify_at_path(&request, &proof_path));
    assert!(
        capture_at_path(
            Some(&runtime),
            None,
            "74b68da0-6e0a-4adc-a68e-65a04c4885c4",
            &proof_path,
        )
        .persist()
        .unwrap()
        .is_none()
    );
    assert!(!proof_path.exists());
}
