use super::*;
use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;

thread_local! {
    // Admission is synchronous. Other libtest workers must not affect the bound.
    static ALLOCATED: Cell<Option<usize>> = const { Cell::new(None) };
}

struct AllocationObserver;

fn observe(size: usize) {
    let _ = ALLOCATED.try_with(|allocated| {
        if let Some(total) = allocated.get() {
            allocated.set(Some(total.saturating_add(size)));
        }
    });
}

// Test-only transparent System delegation; the observation itself cannot allocate.
unsafe impl GlobalAlloc for AllocationObserver {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        observe(layout.size());
        unsafe { System.alloc(layout) }
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        observe(layout.size());
        unsafe { System.alloc_zeroed(layout) }
    }

    unsafe fn realloc(&self, pointer: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        observe(size);
        unsafe { System.realloc(pointer, layout, size) }
    }

    unsafe fn dealloc(&self, pointer: *mut u8, layout: Layout) {
        unsafe { System.dealloc(pointer, layout) }
    }
}

#[global_allocator]
static ALLOCATOR: AllocationObserver = AllocationObserver;

struct Measurement;

impl Measurement {
    fn start() -> Self {
        ALLOCATED.with(|allocated| assert!(allocated.replace(Some(0)).is_none()));
        Self
    }

    fn finish(self) -> Option<usize> {
        ALLOCATED.with(Cell::take)
    }
}

impl Drop for Measurement {
    fn drop(&mut self) {
        ALLOCATED.with(|allocated| allocated.set(None));
    }
}

#[test]
fn retained_history_admission_bounds_json_allocation() {
    let home = tempfile::tempdir().unwrap();
    let claude_dir = home.path().join(".claude");
    let project = claude_dir.join("projects/-home-user-workspace");
    std::fs::create_dir_all(&project).unwrap();
    let id = "allocation-regression";
    // Both an ignored field and inspected content can contain dense JSON trees.
    // Construct/write the small fixture before observing admission allocations.
    let dense = format!("{}{{\"x\":0}}", "{\"x\":0},".repeat(16_384));
    let history = format!(
        "{{\"type\":\"user\",\"sessionId\":\"{id}\",\"message\":{{\"content\":[{dense}]}},\"unused\":[{dense}]}}\n"
    );
    std::fs::write(project.join(format!("{id}.jsonl")), &history).unwrap();

    let measurement = Measurement::start();
    let usable = retained_session_is_usable(
        Framework::ClaudeCode,
        id,
        claude_dir.to_str().unwrap(),
        "",
        "",
    );
    let allocated = measurement.finish().unwrap();

    assert!(usable.unwrap());
    eprintln!("{} input bytes; {allocated} allocated bytes", history.len());
    // Includes real file resolution/reading, not just the parser. This generous
    // envelope rejects node-count amplification without pinning exact allocations.
    // Total allocator requests are not peak live heap or process RSS.
    assert!(allocated < 8 * history.len(), "allocated {allocated} bytes");
}

#[test]
fn retained_codex_history_becomes_unavailable_when_encoded_work_exceeds_budget() {
    use std::io::{Seek, SeekFrom, Write};

    let home = tempfile::tempdir().unwrap();
    let day = home.path().join("sessions/2026/11/03");
    std::fs::create_dir_all(&day).unwrap();
    let thread = "00000000-0000-4000-8000-000000000001";
    let path = day.join("rollout-00000000000040008000000000000001.jsonl.zst");
    let history = format!(
        "{{\"type\":\"session_meta\",\"payload\":{{\"id\":\"{thread}\"}}}}\n{{\"type\":\"response_item\",\"payload\":{{\"role\":\"user\",\"content\":\"context\"}}}}\n"
    );
    let mut writer = std::fs::File::create(path).unwrap();
    writer
        .write_all(&zstd::encode_all(history.as_bytes(), 0).unwrap())
        .unwrap();
    assert!(
        retained_session_is_usable(
            Framework::Codex,
            thread,
            "",
            home.path().to_str().unwrap(),
            "",
        )
        .unwrap()
    );

    let padding = 256 * 1024 * 1024u32;
    writer.write_all(&0x184D2A50u32.to_le_bytes()).unwrap();
    writer.write_all(&padding.to_le_bytes()).unwrap();
    let end = writer.seek(SeekFrom::Current(i64::from(padding))).unwrap();
    writer.set_len(end).unwrap();

    assert!(
        !retained_session_is_usable(
            Framework::Codex,
            thread,
            "",
            home.path().to_str().unwrap(),
            "",
        )
        .unwrap()
    );
}

#[test]
fn projected_context_preserves_framework_content_rules() {
    for (framework, line, expected) in [
        (
            Framework::ClaudeCode,
            r#"{"type":"user","message":{"content":"Earlier context"}}"#,
            true,
        ),
        (
            Framework::ClaudeCode,
            r#"{"type":"assistant","message":{"content":" \t\n\u2003"}}"#,
            false,
        ),
        (
            Framework::ClaudeCode,
            r#"{"type":"user","message":{"content":[null]}}"#,
            true,
        ),
        (
            Framework::ClaudeCode,
            r#"{"type":"user","message":{"content":[]}}"#,
            false,
        ),
        (
            Framework::ClaudeCode,
            r#"{"type":"user","message":{"content":{"text":"context"}}}"#,
            false,
        ),
        (
            Framework::ClaudeCode,
            r#"{"summary":"context","type":"summary"}"#,
            true,
        ),
        (
            Framework::ClaudeCode,
            r#"{"type":"user","mess\u0061ge":{"content":"context"}}"#,
            true,
        ),
        (
            Framework::ClaudeCode,
            r#"{"type":"user","message":{"content":"context","content":null}}"#,
            false,
        ),
        (
            Framework::ClaudeCode,
            r#"{"type":"user","message":{"content":"context"},"message":{}}"#,
            false,
        ),
        (
            Framework::ClaudeCode,
            r#"{"type":"summary","summary":"context","summary":false}"#,
            false,
        ),
        (
            Framework::Pi,
            r#"{"type":"message","message":{"role":"toolResult","content":[{}]}}"#,
            true,
        ),
        (
            Framework::Pi,
            r#"{"type":"message","message":{"role":"system","content":"context"}}"#,
            false,
        ),
        (
            Framework::Pi,
            r#"{"type":"branch_summary","summary":"context"}"#,
            true,
        ),
        (
            Framework::Pi,
            r#"{"type":"compaction","summary":[]}"#,
            false,
        ),
        (
            Framework::Codex,
            r#"{"type":"response_item","payload":{"role":"assistant","content":[null]}}"#,
            true,
        ),
        (
            Framework::Codex,
            r#"{"type":"response_item","payload":{"arguments":"{}"}}"#,
            true,
        ),
        (
            Framework::Codex,
            r#"{"type":"response_item","payload":{"output":"tool output"}}"#,
            true,
        ),
        (
            Framework::Codex,
            r#"{"type":"response_item","payload":{"content":"context"}}"#,
            false,
        ),
        (
            Framework::Codex,
            r#"{"type":"compacted","payload":{"replacement_history":[{}]}}"#,
            true,
        ),
        (
            Framework::Codex,
            r#"{"type":"compacted","payload":{"message":"compacted context"}}"#,
            true,
        ),
        (
            Framework::Codex,
            r#"{"type":"event_msg","payload":{"type":"agent_message","message":"context"}}"#,
            true,
        ),
        (
            Framework::Codex,
            r#"{"type":"event_msg","payload":{"type":"other","message":"context"}}"#,
            false,
        ),
        (
            Framework::Codex,
            r#"{"type":"response_item","payload":{"role":"user","content":"context"},"payload":{"content":"context"}}"#,
            false,
        ),
    ] {
        let record = record::parse(line).unwrap();
        assert_eq!(
            native_context_record(framework, &record),
            expected,
            "{line}"
        );
    }
}

#[test]
fn retained_history_validates_ignored_values_and_later_identities() {
    let home = tempfile::tempdir().unwrap();
    let project = home.path().join("projects/-home-user-workspace");
    std::fs::create_dir_all(&project).unwrap();
    let context = r#"{"sessionId":"retained","type":"user","message":{"content":"context"}}"#;
    let deep = format!("{}0{}", "[".repeat(128), "]".repeat(128));
    for (tail, expected) in [
        (
            r#"{"sessionId":"foreign","sessionId":"retained"}"#.to_owned(),
            true,
        ),
        (
            r#"{"sessionId":"retained","sessionId":"foreign"}"#.to_owned(),
            false,
        ),
        (
            r#"{"sessionId":"foreign","sessionId":null}"#.to_owned(),
            true,
        ),
        (r#"{"unused":{"sessionId":"foreign"}}"#.to_owned(), true),
        (r#"[null,3,true,"ignored"]"#.to_owned(), true),
        (r#"{"unused":[0,]}"#.to_owned(), false),
        (r#"{"unused":"\ud800"}"#.to_owned(), false),
        (r#"{"unused":1e400}"#.to_owned(), false),
        (
            r#"{"type":"user","message":{"content":[{},0,]}}"#.to_owned(),
            false,
        ),
        (r#"{} {}"#.to_owned(), false),
        (format!("{{\"unused\":{deep}}}"), false),
    ] {
        std::fs::write(
            project.join("retained.jsonl"),
            format!("{context}\n{tail}\n"),
        )
        .unwrap();
        assert_eq!(
            retained_session_is_usable(
                Framework::ClaudeCode,
                "retained",
                home.path().to_str().unwrap(),
                "",
                ""
            )
            .unwrap(),
            expected,
            "{tail}"
        );
    }
}

#[test]
fn retained_antigravity_history_validates_sqlite_database_file() {
    let home = tempfile::tempdir().unwrap();
    let conversations = home.path().join(".gemini/antigravity-cli/conversations");
    std::fs::create_dir_all(&conversations).unwrap();
    let session_id = "ec30d0a7-1690-4e41-9da9-34dbca47bb8a";
    let home_str = home.path().to_str().unwrap();

    // Missing file
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // Truncated header (< 100 bytes)
    let db_path = conversations.join(format!("{session_id}.db"));
    std::fs::write(&db_path, b"SQLite format 3\0").unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // Non-SQLite content (>= 100 bytes)
    std::fs::write(&db_path, vec![b'x'; 256]).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // SQLite 3 magic with invalid zero page size (>= 100 bytes) must be rejected
    let mut zero_page_db = b"SQLite format 3\0".to_vec();
    zero_page_db.resize(512, 0);
    std::fs::write(&db_path, &zero_page_db).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // Valid SQLite 3 database header (>= 100 bytes, valid power-of-two page size)
    let valid_db = crate::session_history::test_sqlite_db_bytes(4096, 512);
    std::fs::write(&db_path, &valid_db).unwrap();
    assert!(
        retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // The same database is unusable under a non-UUID session ID.
    let non_uuid = "not-a-uuid";
    std::fs::write(conversations.join(format!("{non_uuid}.db")), &valid_db).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, non_uuid, "", "", home_str).unwrap()
    );

    // Symlink must not be accepted
    let target = home.path().join("elsewhere.db");
    std::fs::write(&target, &valid_db).unwrap();
    std::fs::remove_file(&db_path).unwrap();
    std::os::unix::fs::symlink(&target, &db_path).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );
}

#[test]
fn retained_antigravity_history_validates_sqlite_wal_and_sidecars() {
    use crate::session_history::{
        test_sqlite_db_bytes, test_sqlite_wal_bytes, test_sqlite_wal_with_header,
    };
    use std::os::unix::fs::symlink;

    let home = tempfile::tempdir().unwrap();
    let conversations = home.path().join(".gemini/antigravity-cli/conversations");
    std::fs::create_dir_all(&conversations).unwrap();
    let session_id = "ec30d0a7-1690-4e41-9da9-34dbca47bb8a";
    let home_str = home.path().to_str().unwrap();
    let db_path = conversations.join(format!("{session_id}.db"));
    let wal_path = conversations.join(format!("{session_id}.db-wal"));
    let shm_path = conversations.join(format!("{session_id}.db-shm"));
    let journal_path = conversations.join(format!("{session_id}.db-journal"));

    let valid_db = test_sqlite_db_bytes(32_768, 512);
    let valid_wal_le = test_sqlite_wal_bytes(32_768, true, b"frame-payload");
    let valid_wal_be = test_sqlite_wal_bytes(32_768, false, b"frame-payload");

    // Valid .db + real SQLite-generated WAL header + valid LE/BE -wal + regular -shm are usable.
    const REAL_SQLITE_WAL_HEADER: [u8; 32] = [
        0x37, 0x7f, 0x06, 0x82, 0x00, 0x2d, 0xe2, 0x18, 0x00, 0x00, 0x80, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x2a, 0x0f, 0xdd, 0xb8, 0x53, 0x16, 0x9d, 0x17, 0x8e, 0xa4, 0x12, 0x3d, 0x5e, 0x99,
        0x00, 0x35,
    ];
    std::fs::write(&db_path, &valid_db).unwrap();
    std::fs::write(&wal_path, REAL_SQLITE_WAL_HEADER).unwrap();
    std::fs::write(&shm_path, vec![0u8; 4096]).unwrap();
    assert!(
        retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    std::fs::write(&wal_path, &valid_wal_le).unwrap();
    assert!(
        retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    std::fs::write(&wal_path, &valid_wal_be).unwrap();
    assert!(
        retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // Valid .db + empty 0-byte -wal (truncated after checkpoint) is usable.
    std::fs::write(&wal_path, b"").unwrap();
    assert!(
        retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // < 100-byte .db even with valid -wal is NOT usable (SQLite cannot replay -wal without a 100-byte .db header).
    std::fs::write(&db_path, b"SQLite format 3\0").unwrap();
    std::fs::write(&wal_path, &valid_wal_le).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );
    std::fs::write(&db_path, &valid_db).unwrap();

    // Reject a truncated WAL header (< 32 bytes).
    std::fs::write(&wal_path, &valid_wal_le[..16]).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // Vary only the magic or format version and keep the header checksum valid.
    for (magic, version) in [(0x377f_0680, 3_007_000), (0x377f_0682, 3_007_001)] {
        let wal = test_sqlite_wal_with_header(32_768, magic, version, b"frame-payload");
        std::fs::write(&wal_path, wal).unwrap();
        assert!(
            !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str)
                .unwrap(),
            "accepted WAL with magic {magic:#x} and format version {version}"
        );
    }

    let wrong_page_wal = test_sqlite_wal_bytes(4096, true, b"frame-payload");
    std::fs::write(&wal_path, &wrong_page_wal).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    let mut bad_checksum = valid_wal_le.clone();
    bad_checksum[31] ^= 0x01;
    std::fs::write(&wal_path, &bad_checksum).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );

    // Symlinked -wal, -shm, or -journal are rejected.
    let outside = home.path().join("outside-wal");
    std::fs::write(&outside, &valid_wal_le).unwrap();
    std::fs::remove_file(&wal_path).unwrap();
    symlink(&outside, &wal_path).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );
    std::fs::remove_file(&wal_path).unwrap();

    std::fs::remove_file(&shm_path).unwrap();
    symlink(&outside, &shm_path).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );
    std::fs::remove_file(&shm_path).unwrap();

    symlink(&outside, &journal_path).unwrap();
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );
    std::fs::remove_file(&journal_path).unwrap();

    // Combined .db + -wal size exceeding MAX_NATIVE_BYTES is rejected.
    let mut oversized_wal = std::fs::File::create(&wal_path).unwrap();
    std::io::Write::write_all(&mut oversized_wal, &valid_wal_le).unwrap();
    oversized_wal.set_len(MAX_NATIVE_BYTES).unwrap();
    drop(oversized_wal);
    assert!(
        !retained_session_is_usable(Framework::Antigravity, session_id, "", "", home_str).unwrap()
    );
}
