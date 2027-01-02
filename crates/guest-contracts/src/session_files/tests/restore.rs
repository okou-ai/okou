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
fn grok_restore_requires_a_bound_conversation_at_the_managed_path() {
    let home = tempfile::tempdir().unwrap();
    let path = ".grok/okou-session.jsonl";
    let header = json!({"sessionId": ID});
    let prompt = json!({"type":"user","prompt_index":0,"content":[{"type":"text","text":"ask"}]});
    let reply = json!({"type":"assistant","content":"reply"});
    let call = json!({"type":"assistant","content":"","tool_calls":[{"id":"edit","name":"search_replace","arguments":"{}"}]});
    let denied = json!({"type":"tool_result","tool_call_id":"edit","content":"Hook denied"});
    let valid = format!("{header}\n{prompt}\n{call}\n{denied}\n{reply}\n");
    let partial = json!({"sessionId": ID, "partial": true});
    let invalid_flag = json!({"sessionId": ID, "partial": "true"});
    for (name, payload, framework) in [
        (".grok/auth.json", valid.clone(), "grok"),
        (path, valid.clone(), "claude-code"),
        (path, valid.replace(ID, "../other"), "grok"),
        (path, format!("{header}\n{reply}\n"), "grok"),
        (path, format!("{header}\n"), "grok"),
        (path, format!("{header}\n{prompt}\n{call}\n"), "grok"),
        (path, format!("{partial}\n{prompt}\n"), "grok"),
        (
            path,
            format!("{partial}\n{prompt}\n{call}\n{denied}\n"),
            "grok",
        ),
        (path, format!("{invalid_flag}\n{prompt}\n{reply}\n"), "grok"),
        (
            path,
            valid.replace(
                &prompt.to_string(),
                r#"{"type":"user","prompt_index":0,"content":[]}"#,
            ),
            "grok",
        ),
        (path, valid.replace("\"ask\"", "42"), "grok"),
        (path, valid.replace("ask", ""), "grok"),
        (path, valid.replace("reply", ""), "grok"),
        (
            path,
            valid.replace("\"reply\"", r#""reply","model_id":3"#),
            "grok",
        ),
        (
            path,
            format!("{header}\n{prompt}\n{call}\n{reply}\n"),
            "grok",
        ),
        (path, valid.replacen("edit", "other", 1), "grok"),
        (
            path,
            format!("{header}\n{prompt}\n{{\"type\":\"system\",\"content\":\"stale\"}}\n{reply}\n"),
            "grok",
        ),
        (path, format!("{valid}{{"), "grok"),
    ] {
        let bytes = compress(&tar_bytes(
            name,
            payload.as_bytes(),
            0o600,
            tar::EntryType::Regular,
            1,
        ));
        assert_miss(home.path(), &bytes, bytes.len() as u64, framework);
    }
    assert!(!home.path().join(".grok").exists());
    let marked = format!("{partial}\n{prompt}\n{call}\n{denied}\n{reply}\n");
    let archive = compress(&tar_bytes(
        path,
        marked.as_bytes(),
        0o600,
        tar::EntryType::Regular,
        1,
    ));
    let report =
        restore_session_archive(&archive[..], archive.len() as u64, "grok", home.path()).unwrap();
    assert!(report.restored);
    let restored = grok::open(home.path()).unwrap();
    assert_eq!(restored.id, ID);
    assert!(restored.partial);

    let source = SessionSource::Grok(ID.into());
    for transcript in [
        format!("{header}\n{prompt}\n"),
        format!("{header}\n{prompt}\n{call}\n{denied}\n"),
        valid,
    ] {
        write(&home, path, transcript.as_bytes());
        let history = grok::open(home.path()).unwrap();
        assert_eq!(history.id, ID);
        assert!(!history.partial);
        check_copy(&home, &source, path, transcript.as_bytes());
    }
    let unrelated = SessionSource::Grok(uuid::Uuid::new_v4().to_string());
    assert!(unrelated.copy_to(home.path(), home.path()).is_err());
    fs::hard_link(home.path().join(path), home.path().join("alias")).unwrap();
    assert!(grok::open(home.path()).is_err());
}

#[test]
fn grok_resume_checks_later_prompts_and_preserves_image_tool_results() {
    let home = tempfile::tempdir().unwrap();
    let path = ".grok/okou-session.jsonl";
    let header = json!({"sessionId": ID});
    let first = json!({"type":"user","prompt_index":0,"content":[{"type":"text","text":"first"}]});
    let reply = json!({"type":"assistant","content":"reply"});
    let call = json!({"type":"assistant","content":"","tool_calls":[{"id":"read","name":"read_file","arguments":"{}"}]});
    let history = |index: Value, content: Value, images: Value| {
        let question =
            json!({"type":"user","prompt_index":index,"content":[{"type":"text","text":"read"}]});
        let tool =
            json!({"type":"tool_result","tool_call_id":"read","content":content,"images":images});
        format!("{header}\n{first}\n{reply}\n{question}\n{call}\n{tool}\n{reply}\n")
    };
    let url = format!("data:image/png;base64,{}", "A".repeat(32768));
    let valid = history(
        json!(0),
        json!("Read image file"),
        json!([{"type":"image","url":url}]),
    );
    write(&home, path, valid.as_bytes());
    check_copy(
        &home,
        &SessionSource::Grok(ID.into()),
        path,
        valid.as_bytes(),
    );
    let cold = tempfile::tempdir().unwrap();
    for damaged in [
        history(json!("bad"), json!("ok"), json!([])),
        history(json!(0), json!([{"type":"text","text":"ok"}]), json!([])),
        history(json!(0), json!("ok"), json!([{"type":"image","url":42}])),
        history(json!(0), json!("ok"), Value::Null),
    ] {
        write(&home, path, damaged.as_bytes());
        assert!(grok::open(home.path()).is_err());
        let bytes = compress(&tar_bytes(
            path,
            damaged.as_bytes(),
            0o600,
            tar::EntryType::Regular,
            1,
        ));
        assert_miss(cold.path(), &bytes, bytes.len() as u64, "grok");
    }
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
