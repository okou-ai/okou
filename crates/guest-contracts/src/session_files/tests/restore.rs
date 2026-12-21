use super::*;

const CONTENT: &[u8] = br#"{"sessionId":"current"}"#;

fn tar_bytes(path: &str, payload: &[u8], mode: u32, kind: tar::EntryType, count: usize) -> Vec<u8> {
    let mut tar = tar::Builder::new(Vec::new());
    let mut header = tar::Header::new_ustar();
    header.set_mode(mode);
    header.set_size(payload.len() as u64);
    header.set_mtime(1234);
    header.set_entry_type(kind);
    for _ in 0..count {
        // A PAX path is allowed to carry arbitrary bytes, including traversal.
        tar.append_pax_extensions([("path", path.as_bytes())])
            .unwrap();
        tar.append_data(&mut header, "session", payload).unwrap();
    }
    tar.into_inner().unwrap()
}

fn compress(tar: &[u8]) -> Vec<u8> {
    zstd::encode_all(tar, 1).unwrap()
}

fn assert_miss(home: &Path, bytes: &[u8], length: u64, framework: &str) {
    let result = restore_session_archive(bytes, length, framework, home).unwrap();
    assert!(!result.restored);
}

#[test]
fn restore_rejects_invalid_files_and_incomplete_or_extra_frames_before_publication() {
    use tar::EntryType::{Regular, Symlink};
    let home = tempfile::tempdir().unwrap();
    let tar = tar_bytes(CLAUDE, CONTENT, 0o600, Regular, 1);
    let valid = compress(&tar);
    let mut oversized = tar.clone();
    let mut header = tar::Header::from_byte_slice(&oversized[1024..1536]).clone();
    header.set_size(crate::session_source::SESSION_BACKUP_MAX_EXTRACTED_BYTES + 1);
    header.set_cksum();
    oversized[1024..1536].copy_from_slice(header.as_bytes());
    let mut high_window = valid.clone();
    // A streaming frame has a separate window descriptor. 0x90 means 2^28.
    if high_window[4] & 0x20 != 0 {
        high_window[4] &= !0x20;
        high_window.insert(5, 0);
    }
    high_window[5] = 0x90;
    for bytes in [
        compress(&tar_bytes("../escape", CONTENT, 0o600, Regular, 1)),
        compress(&tar_bytes(CLAUDE, CONTENT, 0o644, Regular, 1)),
        compress(&tar_bytes(CLAUDE, CONTENT, 0o600, Symlink, 1)),
        compress(&tar_bytes(CLAUDE, CONTENT, 0o600, Regular, 2)),
        compress(&tar_bytes(CLAUDE, b"{}", 0o600, Regular, 1)),
        compress(&tar_bytes(
            CLAUDE,
            br#"{"sessionId":"other"}"#,
            0o600,
            Regular,
            1,
        )),
        compress(&oversized),
        high_window,
        compress(&tar[..tar.len() - 512]),
        valid[..valid.len() - 1].to_vec(),
        [valid.as_slice(), &valid].concat(),
        [valid.as_slice(), b"junk"].concat(),
    ] {
        assert_miss(home.path(), &bytes, bytes.len() as u64, "claude-code");
    }
    let size = valid.len() as u64;
    assert_miss(home.path(), &valid, size + 1, "claude-code");
    assert_miss(home.path(), &valid, size - 1, "claude-code");
    assert_miss(home.path(), &valid, size, "pi");
    assert_eq!(home.path().read_dir().unwrap().count(), 0);
}

#[test]
fn restore_cannot_replace_an_existing_file_or_follow_a_home_symlink() {
    let bytes = compress(&tar_bytes(
        CLAUDE,
        CONTENT,
        0o600,
        tar::EntryType::Regular,
        1,
    ));
    let home = tempfile::tempdir().unwrap();
    let outside = tempfile::tempdir().unwrap();
    symlink(outside.path(), home.path().join(".claude")).unwrap();
    assert_miss(home.path(), &bytes, bytes.len() as u64, "claude-code");
    assert_eq!(outside.path().read_dir().unwrap().count(), 0);
    let home = tempfile::tempdir().unwrap();
    let file = home.path().join(CLAUDE);
    fs::create_dir_all(file.parent().unwrap()).unwrap();
    fs::write(&file, "keep").unwrap();
    assert_miss(home.path(), &bytes, bytes.len() as u64, "claude-code");
    assert_eq!(fs::read(file).unwrap(), b"keep");
}
