use std::fs;
use std::os::unix::fs::symlink;
use std::path::Path;

use guest_contracts::storage_manifest::MEMORY_STORAGE_NAME;

use super::recall_prompt;
use crate::env::ArtifactEnv;

#[test]
fn recall_prompt_enforces_mount_and_summary_bounds() {
    let dir = tempfile::tempdir().unwrap();
    let mount = dir.path().join("memory");
    let summary_path = mount.join("memory_summary.md");
    let outside = dir.path().join("outside.md");
    fs::write(&outside, "Outside symlink target").unwrap();

    let artifact = |name: &str, path: &Path| ArtifactEnv {
        name: name.into(),
        mount_path: path.display().to_string(),
        storage_id: "storage-1".into(),
        version_id: "version-1".into(),
        missing_root_policy: None,
    };
    fn extract_excerpt(prompt: &str) -> Option<&str> {
        prompt
            .split_once("<personal_memory_summary>\n")
            .and_then(|(_, rest)| rest.split_once("\n</personal_memory_summary>"))
            .map(|(excerpt, _)| excerpt)
    }

    assert_eq!(recall_prompt(&[]), None);
    assert_eq!(recall_prompt(&[artifact("other", &mount)]), None);
    assert_eq!(
        recall_prompt(&[artifact(MEMORY_STORAGE_NAME, &mount)]),
        None
    );

    fs::create_dir(&mount).unwrap();
    let linked_mount = dir.path().join("linked-memory");
    symlink(&mount, &linked_mount).unwrap();
    assert_eq!(
        recall_prompt(&[artifact(MEMORY_STORAGE_NAME, &linked_mount)]),
        None
    );

    let selected = [artifact(MEMORY_STORAGE_NAME, &mount)];
    let expected_index = mount.join("MEMORY.md").display().to_string();

    // Missing summary on an empty mount keeps on-demand MEMORY.md guidance.
    let missing_prompt = recall_prompt(&selected).unwrap();
    assert!(missing_prompt.contains(&expected_index));
    assert_eq!(extract_excerpt(&missing_prompt), None);

    // Symlinked, non-regular, oversized, invalid-UTF-8, and control-byte files are rejected.
    symlink(&outside, &summary_path).unwrap();
    let symlink_prompt = recall_prompt(&selected).unwrap();
    assert_eq!(extract_excerpt(&symlink_prompt), None);
    assert!(!symlink_prompt.contains("Outside symlink target"));
    fs::remove_file(&summary_path).unwrap();

    fs::create_dir(&summary_path).unwrap();
    assert_eq!(extract_excerpt(&recall_prompt(&selected).unwrap()), None);
    fs::remove_dir(&summary_path).unwrap();

    for invalid in [
        b" \xef\xbb\xbf \n".as_slice(),
        &vec![b'x'; 64 * 1024 + 1],
        b"\xff",
        b"bad\0summary",
        b"bad\x7fsummary",
    ] {
        fs::write(&summary_path, invalid).unwrap();
        let prompt = recall_prompt(&selected).unwrap();
        assert!(prompt.contains(&expected_index));
        assert_eq!(extract_excerpt(&prompt), None);
    }

    // Valid BOM, tabs/CRLF, exact 2,500-byte boundary, and 64 KiB source ceiling succeed.
    fs::write(&summary_path, " \u{feff}v1\r\n\tKeep concise replies.\n").unwrap();
    let valid_prompt = recall_prompt(&selected).unwrap();
    assert!(valid_prompt.contains("excerpt of memory_summary.md"));
    assert_eq!(
        extract_excerpt(&valid_prompt),
        Some("v1\r\n\tKeep concise replies.")
    );

    let exact_budget = "a".repeat(2500);
    fs::write(&summary_path, &exact_budget).unwrap();
    assert_eq!(
        extract_excerpt(&recall_prompt(&selected).unwrap()),
        Some(exact_budget.as_str())
    );

    let max_source = "🦊".repeat(16 * 1024);
    assert_eq!(max_source.len(), 64 * 1024);
    fs::write(&summary_path, &max_source).unwrap();
    let truncated = recall_prompt(&selected).unwrap();
    let excerpt = extract_excerpt(&truncated).unwrap();
    assert!(excerpt.contains("[truncated:"));
    assert!((2497..=2500).contains(&excerpt.len()));
}
