use super::*;

mod encoded_input;

impl ResolvedSessionHistory {
    fn into_decoded_reader(
        self,
        max_bytes: u64,
    ) -> Result<DecodedSessionHistoryReader, AgentError> {
        DecodedSessionHistoryReader::open(self.path, self.file, max_bytes)
    }
}

const TEST_CLAUDE_SESSION_ID: &str = "session-history-source-test";

fn claude_source(config_dir: &Path) -> SessionHistorySourceRef {
    SessionHistorySourceRef::ClaudeCode {
        config_dir: config_dir.to_string_lossy().into_owned(),
        working_dir: crate::paths::CANONICAL_WORKING_DIR.to_string(),
        session_id: TEST_CLAUDE_SESSION_ID.to_string(),
    }
}

fn claude_history_path(config_dir: &Path) -> PathBuf {
    config_dir
        .join("projects/-home-user-workspace")
        .join(format!("{TEST_CLAUDE_SESSION_ID}.jsonl"))
}

fn codex_source(sessions_dir: &Path, thread_id: &str) -> SessionHistorySourceRef {
    SessionHistorySourceRef::Codex {
        sessions_dir: sessions_dir.to_string_lossy().into_owned(),
        thread_id: thread_id.to_string(),
    }
}

fn resolve_test_payload(payload: &str) -> Result<ResolvedSessionHistory, AgentError> {
    let path = Path::new(payload);
    let parent_path = path.parent().ok_or_else(|| {
        AgentError::Finalization("test session history has no parent".to_string())
    })?;
    let leaf_name = path.file_name().ok_or_else(|| {
        AgentError::Finalization("test session history has no file name".to_string())
    })?;
    #[cfg(target_os = "linux")]
    {
        let parent = Dir::open_absolute(parent_path)
            .map_err(|error| read_history_error(parent_path, error))?;
        let file = parent
            .open_child_file(leaf_name)
            .map_err(|error| read_history_error(path, error))?;
        let is_zstd = is_zstd_session_history(path);
        Ok(ResolvedSessionHistory {
            location: SessionHistoryLocation {
                parent,
                parent_path: parent_path.to_path_buf(),
                leaf_name: leaf_name.to_os_string(),
            },
            path: path.to_path_buf(),
            file,
            is_zstd,
            is_sqlite: false,
        })
    }
    #[cfg(not(target_os = "linux"))]
    Err(AgentError::Finalization(
        "Safe session history resolution is unsupported on this platform".to_string(),
    ))
}

fn read_session_history_from_payload_bounded(
    payload: &str,
    max_bytes: u64,
) -> Result<Vec<u8>, AgentError> {
    match resolve_test_payload(payload)?.into_content_bounded(max_bytes)? {
        SessionHistoryContent::Decoded(bytes) => Ok(bytes),
        SessionHistoryContent::CodexZstd { encoded } => {
            let decoder = zstd::stream::read::Decoder::new(encoded.as_slice())
                .map_err(zstd_session_history_error)?;
            read_history_reader(decoder, Some(max_bytes), zstd_session_history_error)
        }
    }
}

fn read_session_history_from_source_for_test_bounded(
    source: &SessionHistorySourceRef,
    max_bytes: u64,
) -> Result<Vec<u8>, AgentError> {
    match resolve_session_history_from_source(source)?.into_content_bounded(max_bytes)? {
        SessionHistoryContent::Decoded(bytes) => Ok(bytes),
        SessionHistoryContent::CodexZstd { encoded } => {
            let decoder = zstd::stream::read::Decoder::new(encoded.as_slice())
                .map_err(zstd_session_history_error)?;
            read_history_reader(decoder, Some(max_bytes), zstd_session_history_error)
        }
    }
}

fn write_history_file(dir: &tempfile::TempDir, name: &str, bytes: &[u8]) -> PathBuf {
    let path = dir.path().join(name);
    std::fs::write(&path, bytes).unwrap();
    path
}

fn assert_over_limit(error: AgentError, max_bytes: u64) {
    match error {
        AgentError::SessionHistoryTooLarge {
            max_bytes: actual_max_bytes,
        } => assert_eq!(actual_max_bytes, max_bytes),
        other => panic!("expected typed over-limit error, got: {other}"),
    }
}

#[test]
fn resolves_claude_history_from_custom_config_root() {
    let dir = tempfile::tempdir().unwrap();
    let config_dir = dir.path().join("custom-claude");
    let history_path = claude_history_path(&config_dir);
    std::fs::create_dir_all(history_path.parent().unwrap()).unwrap();
    std::fs::write(&history_path, b"custom history").unwrap();

    let source = resolve_session_history_from_source(&claude_source(&config_dir)).unwrap();
    let bytes = match source.into_content_bounded(32).unwrap() {
        SessionHistoryContent::Decoded(bytes) => bytes,
        SessionHistoryContent::CodexZstd { .. } => {
            panic!("Claude history must use decoded bytes")
        }
    };

    assert_eq!(bytes, b"custom history");
}

#[cfg(target_os = "linux")]
#[test]
fn rejects_claude_history_through_intermediate_symlink() {
    use std::os::unix::fs::symlink;

    let dir = tempfile::tempdir().unwrap();
    let config_dir = dir.path().join("claude-config");
    let outside_projects = dir.path().join("outside-projects");
    let outside_history = outside_projects
        .join("-home-user-workspace")
        .join(format!("{TEST_CLAUDE_SESSION_ID}.jsonl"));
    std::fs::create_dir_all(outside_history.parent().unwrap()).unwrap();
    std::fs::write(&outside_history, b"parent-only sentinel").unwrap();
    std::fs::create_dir(&config_dir).unwrap();
    symlink(&outside_projects, config_dir.join("projects")).unwrap();

    let error = resolve_session_history_from_source(&claude_source(&config_dir))
        .err()
        .expect("intermediate symlink must be rejected");

    assert!(error.to_string().contains("Failed to read session history"));
}

#[cfg(target_os = "linux")]
#[test]
fn rejects_claude_history_final_symlink() {
    use std::os::unix::fs::symlink;

    let dir = tempfile::tempdir().unwrap();
    let config_dir = dir.path().join("claude-config");
    let history_path = claude_history_path(&config_dir);
    let outside_history = dir.path().join("outside-history.jsonl");
    std::fs::create_dir_all(history_path.parent().unwrap()).unwrap();
    std::fs::write(&outside_history, b"parent-only sentinel").unwrap();
    symlink(&outside_history, &history_path).unwrap();

    let error = resolve_session_history_from_source(&claude_source(&config_dir))
        .err()
        .expect("final symlink must be rejected");

    assert!(error.to_string().contains("Failed to read session history"));
}

#[test]
fn rejects_missing_and_duplicate_codex_matches() {
    let dir = tempfile::tempdir().unwrap();
    let sessions_dir = dir.path().join("sessions");
    let thread_id = "019e9154-c304-70f0-adde-36efb1be1701";
    std::fs::create_dir_all(&sessions_dir).unwrap();
    let source = codex_source(&sessions_dir, thread_id);

    let missing = resolve_session_history_from_source(&source)
        .err()
        .expect("missing Codex source must be unavailable");
    assert!(missing.to_string().contains("not found"));

    for day in ["02", "03"] {
        let day_dir = sessions_dir.join("2026/07").join(day);
        std::fs::create_dir_all(&day_dir).unwrap();
        std::fs::write(
            day_dir.join("rollout-019e9154c30470f0adde36efb1be1701.jsonl"),
            b"history",
        )
        .unwrap();
    }

    let duplicate = resolve_session_history_from_source(&source)
        .err()
        .expect("duplicate Codex source must be unavailable");
    assert!(
        duplicate
            .to_string()
            .contains("Multiple Codex session files")
    );
}

#[cfg(target_os = "linux")]
#[test]
fn rejects_proc_magic_link_source() {
    let source = SessionHistorySourceRef::ClaudeCode {
        config_dir: "/proc/self".to_string(),
        working_dir: crate::paths::CANONICAL_WORKING_DIR.to_string(),
        session_id: TEST_CLAUDE_SESSION_ID.to_string(),
    };

    assert!(resolve_session_history_from_source(&source).is_err());
}

#[test]
fn bounded_read_allows_literal_history_at_limit() {
    let dir = tempfile::tempdir().unwrap();
    let path = write_history_file(&dir, "history.jsonl", b"abcd");

    let bytes = read_session_history_from_payload_bounded(path.to_str().unwrap(), 4).unwrap();

    assert_eq!(bytes, b"abcd");
}

#[test]
fn bounded_read_allows_empty_literal_history_with_zero_limit() {
    let dir = tempfile::tempdir().unwrap();
    let path = write_history_file(&dir, "history.jsonl", b"");

    let bytes = read_session_history_from_payload_bounded(path.to_str().unwrap(), 0).unwrap();

    assert_eq!(bytes, b"");
}

#[test]
fn bounded_read_rejects_nonempty_literal_history_with_zero_limit() {
    let dir = tempfile::tempdir().unwrap();
    let path = write_history_file(&dir, "history.jsonl", b"a");

    let err = read_session_history_from_payload_bounded(path.to_str().unwrap(), 0)
        .expect_err("bounded literal read must reject nonempty history when cap is zero");

    assert_over_limit(err, 0);
}

#[test]
fn bounded_read_rejects_nonempty_zstd_history_with_zero_limit() {
    let dir = tempfile::tempdir().unwrap();
    let compressed = zstd::encode_all(b"a".as_slice(), 0).unwrap();
    let path = write_history_file(&dir, "history.jsonl.zst", &compressed);

    let err = read_session_history_from_payload_bounded(path.to_str().unwrap(), 0)
        .expect_err("bounded zstd read must reject nonempty history when cap is zero");

    assert_over_limit(err, 0);
}

#[test]
fn bounded_read_rejects_literal_history_over_limit_before_reading() {
    let dir = tempfile::tempdir().unwrap();
    let path = write_history_file(&dir, "history.jsonl", b"abcde");
    let resolved = resolve_test_payload(path.to_str().unwrap()).unwrap();
    let mut observed_file = resolved.file.try_clone().unwrap();

    let err = resolved
        .into_content_bounded(4)
        .err()
        .expect("bounded literal read must reject over-limit history");

    assert_over_limit(err, 4);
    assert_eq!(observed_file.stream_position().unwrap(), 0);
}

#[test]
fn bounded_read_rejects_codex_history_over_limit() {
    let dir = tempfile::tempdir().unwrap();
    let sessions_dir = dir.path().join("sessions");
    let day_dir = sessions_dir.join("2026").join("07").join("02");
    std::fs::create_dir_all(&day_dir).unwrap();
    let thread_id = "019e9154-c304-70f0-adde-36efb1be1701";
    let path = day_dir.join("rollout-019e9154c30470f0adde36efb1be1701.jsonl");
    std::fs::write(path, b"abcde").unwrap();
    let source = codex_source(&sessions_dir, thread_id);

    let err = read_session_history_from_source_for_test_bounded(&source, 4)
        .expect_err("bounded Codex read must reject over-limit history");

    assert_over_limit(err, 4);
}

#[cfg(target_os = "linux")]
#[test]
fn codex_history_lookup_shares_budget_across_date_and_file_entries() {
    let dir = tempfile::tempdir().unwrap();
    let sessions_dir = dir.path().join("sessions");
    let day_dir = sessions_dir.join("2026/06/18");
    std::fs::create_dir_all(&day_dir).unwrap();

    let thread_id = "0193abcd-ef01-7234-89ab-cdef01234567";
    let filename = format!("rollout-2026-06-18T00-00-00-{thread_id}.jsonl");
    let history = br#"{"type":"system"}"#;
    let expected_path = day_dir.join(&filename);
    std::fs::write(&expected_path, history).unwrap();
    std::fs::write(sessions_dir.join(&filename), b"wrong-depth history").unwrap();
    // Three date directories, both history files and these entries fill the budget.
    for index in 0..16_379 {
        std::fs::write(day_dir.join(format!("ignored-{index}.txt")), b"").unwrap();
    }

    let source = codex_source(&sessions_dir, thread_id);
    let resolved = resolve_session_history_from_source(&source).unwrap();
    assert_eq!(resolved.path, expected_path);
    assert!(matches!(
        resolved.into_content_bounded(history.len() as u64),
        Ok(SessionHistoryContent::Decoded(bytes)) if bytes == history
    ));

    std::fs::create_dir(day_dir.join("ignored-directory")).unwrap();
    assert!(matches!(
        resolve_session_history_from_source(&source),
        Err(AgentError::SessionHistoryLookupBudgetExceeded { framework: "Codex" })
    ));
}

#[test]
fn codex_zstd_read_and_digest_are_consistent() {
    let dir = tempfile::tempdir().unwrap();
    let sessions_dir = dir.path().join("sessions");
    let day_dir = sessions_dir.join("2026").join("07").join("02");
    std::fs::create_dir_all(&day_dir).unwrap();
    let thread_id = "019e9154-c304-70f0-adde-36efb1be1701";
    let history = br#"{"type":"session_meta","timestamp":"2026-07-02T10:00:00Z"}"#;
    let compressed = zstd::encode_all(history.as_slice(), 0).unwrap();
    let path = day_dir.join("rollout-019e9154c30470f0adde36efb1be1701.jsonl.zst");
    std::fs::write(path, &compressed).unwrap();
    let source = codex_source(&sessions_dir, thread_id);

    let bytes =
        read_session_history_from_source_for_test_bounded(&source, history.len() as u64).unwrap();
    let max_bytes = history.len() as u64;
    let digest = resolve_session_history_from_source(&source)
        .unwrap()
        .into_decoded_reader(max_bytes)
        .unwrap()
        .digest(max_bytes)
        .unwrap();

    assert_eq!(bytes, history);
    assert_eq!(digest.size_bytes, history.len() as u64);
    assert_eq!(digest.sha256_hex, hex::encode(Sha256::digest(history)));
}

#[test]
fn codex_zstd_finalization_source_falls_back_to_decoded_when_encoded_exceeds_cap() {
    let dir = tempfile::tempdir().unwrap();
    let sessions_dir = dir.path().join("sessions");
    let day_dir = sessions_dir.join("2026").join("07").join("02");
    std::fs::create_dir_all(&day_dir).unwrap();
    let thread_id = "019e9154-c304-70f0-adde-36efb1be1701";
    let history = b"a";
    let compressed = zstd::encode_all(history.as_slice(), 0).unwrap();
    assert!(
        compressed.len() > history.len(),
        "fixture must be larger when encoded"
    );
    let path = day_dir.join("rollout-019e9154c30470f0adde36efb1be1701.jsonl.zst");
    std::fs::write(path, compressed).unwrap();
    let source = codex_source(&sessions_dir, thread_id);

    let source = resolve_session_history_from_source(&source)
        .unwrap()
        .into_content_bounded(history.len() as u64)
        .unwrap();

    match source {
        SessionHistoryContent::Decoded(bytes) => assert_eq!(bytes, history),
        SessionHistoryContent::CodexZstd { .. } => {
            panic!("oversized encoded body should fall back to decoded history")
        }
    }
}

#[test]
fn bounded_read_allows_literal_history_with_u64_max_limit() {
    let dir = tempfile::tempdir().unwrap();
    let path = write_history_file(&dir, "history.jsonl", b"abcde");

    let bytes =
        read_session_history_from_payload_bounded(path.to_str().unwrap(), u64::MAX).unwrap();

    assert_eq!(bytes, b"abcde");
}

#[test]
fn bounded_read_allows_zstd_history_at_decoded_limit() {
    let dir = tempfile::tempdir().unwrap();
    let max_bytes = 1024;
    let history = vec![b'a'; max_bytes as usize];
    let compressed = zstd::encode_all(history.as_slice(), 0).unwrap();
    let path = write_history_file(&dir, "history.jsonl.zst", &compressed);

    let bytes = read_session_history_from_payload_bounded(path.to_str().unwrap(), max_bytes)
        .expect("bounded zstd read must allow history exactly at the decoded cap");

    assert_eq!(bytes, history);
}

#[test]
fn bounded_read_rejects_truncated_zstd_history_at_decoded_limit() {
    let dir = tempfile::tempdir().unwrap();
    let max_bytes = 1024;
    let history = vec![b'a'; max_bytes as usize];
    let mut compressed = zstd::encode_all(history.as_slice(), 0).unwrap();
    compressed.pop().expect("encoded fixture must not be empty");
    let path = write_history_file(&dir, "history.jsonl.zst", &compressed);

    let err = read_session_history_from_payload_bounded(path.to_str().unwrap(), max_bytes)
        .expect_err("bounded zstd read must reject truncated history at the decoded cap");

    let message = err.to_string();
    assert!(
        message.contains("Failed to decompress zstd session history"),
        "expected decompression error for truncated zstd history, got: {message}"
    );
}

#[test]
fn bounded_read_rejects_zstd_history_over_decoded_limit() {
    let dir = tempfile::tempdir().unwrap();
    let max_bytes = 1024;
    let history = vec![b'a'; max_bytes as usize + 1];
    let compressed = zstd::encode_all(history.as_slice(), 0).unwrap();
    assert!(
        compressed.len() <= max_bytes as usize,
        "test fixture should be smaller than the decoded cap"
    );
    let path = write_history_file(&dir, "history.jsonl.zst", &compressed);

    let err = read_session_history_from_payload_bounded(path.to_str().unwrap(), max_bytes)
        .expect_err("bounded zstd read must reject over-limit decoded history");

    assert_over_limit(err, max_bytes);
}

#[cfg(target_os = "linux")]
pub(crate) fn test_sqlite_db_bytes(page_size: u32, total_len: usize) -> Vec<u8> {
    assert!(total_len >= SQLITE_MIN_DATABASE_BYTES as usize);
    let mut db = vec![0u8; total_len];
    db[..SQLITE_HEADER_MAGIC.len()].copy_from_slice(SQLITE_HEADER_MAGIC);
    let raw_page_size: u16 = if page_size == 65_536 {
        1
    } else {
        u16::try_from(page_size).unwrap()
    };
    db[16..18].copy_from_slice(&raw_page_size.to_be_bytes());
    db[18] = 2;
    db[19] = 2;
    db
}

#[cfg(target_os = "linux")]
pub(crate) fn test_sqlite_wal_bytes(
    page_size: u32,
    little_endian: bool,
    payload: &[u8],
) -> Vec<u8> {
    let magic = if little_endian {
        SQLITE_WAL_MAGIC_LE
    } else {
        SQLITE_WAL_MAGIC_BE
    };
    test_sqlite_wal_with_header(page_size, magic, SQLITE_WAL_FORMAT_VERSION, payload)
}

#[cfg(target_os = "linux")]
pub(crate) fn test_sqlite_wal_with_header(
    page_size: u32,
    magic: u32,
    format_version: u32,
    payload: &[u8],
) -> Vec<u8> {
    // Use the checksum byte order bit even for an unrecognized magic.
    let little_endian = magic & 1 == 0;
    let mut header = [0u8; SQLITE_WAL_HEADER_BYTES];
    header[0..4].copy_from_slice(&magic.to_be_bytes());
    header[4..8].copy_from_slice(&format_version.to_be_bytes());
    header[8..12].copy_from_slice(&page_size.to_be_bytes());
    header[12..16].copy_from_slice(&1u32.to_be_bytes());
    header[16..20].copy_from_slice(&0x1122_3344u32.to_be_bytes());
    header[20..24].copy_from_slice(&0x5566_7788u32.to_be_bytes());
    let (mut s0, mut s1) = (0u32, 0u32);
    for chunk in header[..24].as_chunks::<8>().0 {
        let (x0, x1) = if little_endian {
            (
                u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]),
                u32::from_le_bytes([chunk[4], chunk[5], chunk[6], chunk[7]]),
            )
        } else {
            (
                u32::from_be_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]),
                u32::from_be_bytes([chunk[4], chunk[5], chunk[6], chunk[7]]),
            )
        };
        s0 = s0.wrapping_add(x0).wrapping_add(s1);
        s1 = s1.wrapping_add(x1).wrapping_add(s0);
    }
    header[24..28].copy_from_slice(&s0.to_be_bytes());
    header[28..32].copy_from_slice(&s1.to_be_bytes());
    let mut wal = header.to_vec();
    wal.extend_from_slice(payload);
    wal
}

#[cfg(target_os = "linux")]
#[test]
fn antigravity_sqlite_digest_keeps_clean_db_compatible_and_covers_wal_and_journal() {
    use std::os::unix::fs::symlink;

    std::fs::create_dir_all("/home/user").unwrap();
    let home = tempfile::tempdir_in("/home/user").unwrap();
    let conversations = home.path().join("conversations");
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

    // Clean .db keeps exact plain SHA-256 and length compatibility.
    let db_bytes = test_sqlite_db_bytes(32_768, 512);
    std::fs::write(&db_path, &db_bytes).unwrap();
    let clean = resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(64 * 1024)
        .unwrap();
    assert_eq!(clean.size_bytes, db_bytes.len() as u64);
    assert_eq!(clean.sha256_hex, hex::encode(Sha256::digest(&db_bytes)));

    // Empty 0-byte -wal and a regular -shm do not alter the clean digest.
    std::fs::write(&wal_path, b"").unwrap();
    std::fs::write(&shm_path, vec![0u8; 4096]).unwrap();
    let with_empty_wal = resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(64 * 1024)
        .unwrap();
    assert_eq!(with_empty_wal.size_bytes, clean.size_bytes);
    assert_eq!(with_empty_wal.sha256_hex, clean.sha256_hex);

    // Non-empty valid -wal produces a composite digest covering .db + -wal.
    let wal_bytes = test_sqlite_wal_bytes(32_768, true, b"turn-2-wal-frame");
    std::fs::write(&wal_path, &wal_bytes).unwrap();
    let with_wal = resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(64 * 1024)
        .unwrap();
    assert_eq!(
        with_wal.size_bytes,
        (db_bytes.len() + wal_bytes.len()) as u64
    );
    assert_ne!(with_wal.sha256_hex, clean.sha256_hex);

    // Removing or recreating volatile -shm preserves the composite digest.
    std::fs::remove_file(&shm_path).unwrap();
    let without_shm = resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(64 * 1024)
        .unwrap();
    assert_eq!(without_shm.size_bytes, with_wal.size_bytes);
    assert_eq!(without_shm.sha256_hex, with_wal.sha256_hex);

    // Combined db + wal size exceeding max_bytes fails with ExceedsMaxBytes.
    let over_limit = resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(with_wal.size_bytes - 1);
    assert!(matches!(
        over_limit,
        Err(SessionHistoryDigestError::ExceedsMaxBytes)
    ));

    // Mutating WAL bytes changes the composite digest.
    let wal_mutated = test_sqlite_wal_bytes(32_768, true, b"turn-2-wal-MODIF");
    std::fs::write(&wal_path, &wal_mutated).unwrap();
    let mutated = resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(64 * 1024)
        .unwrap();
    assert_eq!(mutated.size_bytes, with_wal.size_bytes);
    assert_ne!(mutated.sha256_hex, with_wal.sha256_hex);

    // Non-empty -journal is also included in size and digest.
    std::fs::write(&wal_path, &wal_bytes).unwrap();
    std::fs::write(&journal_path, b"journal-bytes").unwrap();
    let with_journal = resolve_session_history_from_source(&source)
        .unwrap()
        .digest_retained_home(64 * 1024)
        .unwrap();
    assert_eq!(
        with_journal.size_bytes,
        (db_bytes.len() + wal_bytes.len() + b"journal-bytes".len()) as u64
    );
    assert_ne!(with_journal.sha256_hex, with_wal.sha256_hex);
    std::fs::remove_file(&journal_path).unwrap();

    // Corrupt WAL header fails closed.
    let mut bad_wal = wal_bytes.clone();
    bad_wal[24] ^= 0xff;
    std::fs::write(&wal_path, &bad_wal).unwrap();
    assert!(matches!(
        resolve_session_history_from_source(&source)
            .unwrap()
            .digest_retained_home(64 * 1024),
        Err(SessionHistoryDigestError::Read(_))
    ));

    // Symlinked -wal, -shm, and -journal fail closed.
    let outside = home.path().join("outside-sidecar");
    std::fs::write(&outside, &wal_bytes).unwrap();
    std::fs::remove_file(&wal_path).unwrap();
    symlink(&outside, &wal_path).unwrap();
    assert!(matches!(
        resolve_session_history_from_source(&source)
            .unwrap()
            .digest_retained_home(64 * 1024),
        Err(SessionHistoryDigestError::Read(_))
    ));
    std::fs::remove_file(&wal_path).unwrap();

    symlink(&outside, &shm_path).unwrap();
    assert!(matches!(
        resolve_session_history_from_source(&source)
            .unwrap()
            .digest_retained_home(64 * 1024),
        Err(SessionHistoryDigestError::Read(_))
    ));
    std::fs::remove_file(&shm_path).unwrap();

    symlink(&outside, &journal_path).unwrap();
    assert!(matches!(
        resolve_session_history_from_source(&source)
            .unwrap()
            .digest_retained_home(64 * 1024),
        Err(SessionHistoryDigestError::Read(_))
    ));
}
