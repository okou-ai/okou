use guest_contracts::storage_files::{self, StorageFile};
use serde_json::json;
use std::fs;
use std::os::unix::fs::{MetadataExt, PermissionsExt, symlink};
use std::path::Path;

fn files() -> Vec<StorageFile> {
    vec![
        StorageFile {
            path: "nested/tool".into(),
            mode: 0o751,
            mtime: 1234567890,
            content: b"final-content".to_vec(),
        },
        StorageFile {
            path: "empty".into(),
            mode: 0o640,
            mtime: 0,
            content: vec![],
        },
    ]
}

fn input(target: &Path, cleanup: bool, files: &[StorageFile]) -> std::io::Result<Vec<u8>> {
    let manifest = json!({"storageMounts": [{"mountPath":target,"archiveUrl":"file:///not-staged.tar.gz","name":"test","versionId":"v1"}],
        "cleanupPaths": if cleanup { vec![target] } else { vec![] }});
    storage_files::encode_input(
        &serde_json::to_vec(&manifest)?,
        &[(
            target
                .to_str()
                .ok_or_else(|| std::io::Error::other("non-UTF-8 target"))?,
            files,
        )],
    )
}

fn artifact_input(
    target: &Path,
    cleanup: bool,
    archive_url: &str,
    files: &[StorageFile],
) -> std::io::Result<Vec<u8>> {
    let manifest = json!({"storageMounts": [{
        "mountPath": target,
        "archiveUrl": archive_url,
        "name": "artifact",
        "storageId": "artifact-id",
        "versionId": "v1",
        "writeback": true,
        "missingRootPolicy": "preserveParentVersion"
    }], "cleanupPaths": if cleanup { vec![target] } else { vec![] }});
    storage_files::encode_input(
        &serde_json::to_vec(&manifest)?,
        &[(
            target
                .to_str()
                .ok_or_else(|| std::io::Error::other("non-UTF-8 target"))?,
            files,
        )],
    )
}

#[test]
fn writes_final_files_after_cleanup_with_archive_metadata() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("mount");
    fs::create_dir(&target).unwrap();
    fs::write(target.join("stale"), b"obsolete").unwrap();
    assert!(guest_storage_apply::run_storage_files_bytes(
        &input(&target, true, &files()).unwrap()
    ));
    assert!(!target.join("stale").exists());
    let metadata = fs::metadata(target.join("nested/tool")).unwrap();
    assert_eq!(metadata.permissions().mode() & 0o7777, 0o751);
    assert_eq!(metadata.mtime(), 1234567890);
    assert_eq!(metadata.uid(), fs::metadata(root.path()).unwrap().uid());
    assert_eq!(
        fs::read(target.join("nested/tool")).unwrap(),
        b"final-content"
    );
    assert_eq!(fs::metadata(target.join("empty")).unwrap().mtime(), 1);
    assert_eq!(fs::read_dir(&target).unwrap().count(), 2);
}

#[test]
fn writes_fresh_artifact_files_without_opening_its_archive() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("artifact");
    fs::create_dir(&target).unwrap();
    fs::write(target.join("stale"), b"obsolete").unwrap();
    assert!(guest_storage_apply::run_storage_files_bytes(
        &artifact_input(
            &target,
            true,
            "file:///archive-must-not-be-opened.tar.gz",
            &files(),
        )
        .unwrap()
    ));
    assert!(!target.join("stale").exists());
    assert_eq!(
        fs::read(target.join("nested/tool")).unwrap(),
        b"final-content"
    );
    let metadata = fs::metadata(target.join("nested/tool")).unwrap();
    assert_eq!(metadata.permissions().mode() & 0o7777, 0o751);
    assert_eq!(metadata.mtime(), 1234567890);
}

#[test]
fn reordered_decoded_groups_keep_their_storage_and_artifact_targets() {
    let root = tempfile::tempdir().unwrap();
    let storage = root.path().join("storage");
    let artifact = root.path().join("artifact");
    let manifest = serde_json::to_vec(&json!({"storageMounts": [
        {"mountPath": storage, "archiveUrl": "file:///unavailable-storage.tar.gz"},
        {"mountPath": artifact, "archiveUrl": "file:///unavailable-artifact.tar.gz",
         "name": "artifact", "storageId": "artifact-id", "versionId": "v1", "writeback": true}
    ]}))
    .unwrap();
    let file = |content: &[u8]| StorageFile {
        path: "data".into(),
        mode: 0o644,
        mtime: 1,
        content: content.to_vec(),
    };
    let input = storage_files::encode_input(
        &manifest,
        &[
            (artifact.to_str().unwrap(), &[file(b"artifact")]),
            (storage.to_str().unwrap(), &[file(b"storage")]),
        ],
    )
    .unwrap();

    assert!(guest_storage_apply::run_storage_files_bytes(&input));
    assert_eq!(fs::read(storage.join("data")).unwrap(), b"storage");
    assert_eq!(fs::read(artifact.join("data")).unwrap(), b"artifact");
}

#[test]
fn malformed_bulk_or_invalid_binding_does_not_run_cleanup() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("mount");
    fs::create_dir(&target).unwrap();
    fs::write(target.join("stale"), b"keep").unwrap();
    let valid = input(&target, true, &files()).unwrap();
    for end in [0, 7, 8, 16, valid.len() - 1] {
        assert!(!guest_storage_apply::run_storage_files_bytes(&valid[..end]));
        assert_eq!(fs::read(target.join("stale")).unwrap(), b"keep");
    }
    for extra in [json!({"cached":true}), json!({"writeback":true})] {
        let mut mount = json!({"mountPath":target,"archiveUrl":"file:///unused.tar.gz"});
        mount
            .as_object_mut()
            .unwrap()
            .extend(extra.as_object().unwrap().clone());
        let manifest =
            serde_json::to_vec(&json!({"storageMounts":[mount],"cleanupPaths":[target]})).unwrap();
        let data = storage_files::encode_input(&manifest, &[(target.to_str().unwrap(), &files())])
            .unwrap();
        assert!(!guest_storage_apply::run_storage_files_bytes(&data));
        assert_eq!(fs::read(target.join("stale")).unwrap(), b"keep");
    }
}

#[test]
fn over_budget_groups_are_rejected_before_guest_cleanup() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("mount");
    fs::create_dir(&target).unwrap();
    fs::write(target.join("stale"), b"keep").unwrap();
    let manifest = serde_json::to_vec(&json!({
        "storageMounts": [{"mountPath": target, "archiveUrl": "file:///unused"}],
        "cleanupPaths": [target]
    }))
    .unwrap();
    let mount = target.to_str().unwrap();
    let make = |path: String, content: Vec<u8>| StorageFile {
        path,
        mode: 0o640,
        mtime: 1,
        content,
    };
    for (files, extra) in [
        (
            (0..storage_files::MAX_STORAGE_BYTES / storage_files::MAX_FILE_BYTES)
                .map(|i| make(format!("file-{i}"), vec![0; storage_files::MAX_FILE_BYTES]))
                .collect::<Vec<_>>(),
            make("overflow".into(), vec![0]),
        ),
        (
            (0..storage_files::MAX_FILES - 1)
                .map(|i| make(format!("{i:04}-{}", "a".repeat(123)), Vec::new()))
                .collect::<Vec<_>>(),
            make(format!("last-{}", "a".repeat(124)), Vec::new()),
        ),
    ] {
        let mut payload = storage_files::encode(&[(mount, &files)]).unwrap();
        let extra = storage_files::encode(&[(mount, &[extra])]).unwrap();
        // One group, a length-prefixed mount, and its file count. Append the
        // separately valid file to forge an over-budget group below wire limits.
        let count_offset = 4 + 4 + mount.len();
        let files_offset = count_offset + 4;
        payload[count_offset..files_offset]
            .copy_from_slice(&((files.len() + 1) as u32).to_be_bytes());
        payload.extend_from_slice(&extra[files_offset..]);
        assert!(payload.len() < storage_files::MAX_PAYLOAD_BYTES);
        let mut input = storage_files::INPUT_MAGIC.to_vec();
        input.extend_from_slice(&(manifest.len() as u32).to_be_bytes());
        input.extend_from_slice(&manifest);
        input.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        input.extend_from_slice(&payload);
        assert!(!guest_storage_apply::run_storage_files_bytes(&input));
        assert_eq!(fs::read(target.join("stale")).unwrap(), b"keep");
        assert_eq!(fs::read_dir(&target).unwrap().count(), 1);
    }
}

#[test]
fn existing_hardlink_is_replaced_without_modifying_its_other_name() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("mount");
    fs::create_dir_all(target.join("nested")).unwrap();
    fs::write(root.path().join("outside"), b"keep").unwrap();
    fs::hard_link(root.path().join("outside"), target.join("nested/tool")).unwrap();
    assert!(guest_storage_apply::run_storage_files_bytes(
        &input(&target, false, &files()).unwrap()
    ));
    assert_eq!(fs::read(root.path().join("outside")).unwrap(), b"keep");
    assert_ne!(
        fs::metadata(root.path().join("outside")).unwrap().ino(),
        fs::metadata(target.join("nested/tool")).unwrap().ino()
    );
}

#[test]
pub(super) fn shared_and_wide_parents_preserve_complete_decoded_outputs() {
    let root = tempfile::tempdir().unwrap();
    for directories in [4, 80] {
        let target = root.path().join(format!("mount-{directories}"));
        let entries = (0..directories * 2)
            .map(|index| StorageFile {
                path: format!("parent-{}/nested/file-{index}", index % directories),
                mode: if index % 2 == 0 { 0o751 } else { 0o640 },
                mtime: index as u64,
                content: if index % 3 == 0 {
                    Vec::new()
                } else {
                    format!("file-{index}").into_bytes()
                },
            })
            .collect::<Vec<_>>();
        for _ in 0..2 {
            assert!(guest_storage_apply::run_storage_files_bytes(
                &input(&target, true, &entries).unwrap()
            ));
            for entry in &entries {
                let path = target.join(&entry.path);
                assert_eq!(fs::read(&path).unwrap(), entry.content);
                let metadata = fs::metadata(path).unwrap();
                assert_eq!(metadata.mode() & 0o777, entry.mode);
                assert_eq!(metadata.mtime() as u64, entry.mtime.max(1));
            }
        }
    }
}

#[test]
fn allowed_parent_links_and_replaced_leaves_keep_later_writes_contained() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("mount");
    fs::create_dir_all(target.join("actual")).unwrap();
    symlink("actual", target.join("nested")).unwrap();
    fs::write(root.path().join("outside"), b"keep").unwrap();
    symlink(root.path().join("outside"), target.join("empty")).unwrap();
    let mut entries = files();
    entries.push(StorageFile {
        path: "actual/after".into(),
        mode: 0o644,
        mtime: 2,
        content: b"after".to_vec(),
    });
    assert!(guest_storage_apply::run_storage_files_bytes(
        &input(&target, false, &entries).unwrap()
    ));
    assert_eq!(
        fs::read(target.join("actual/tool")).unwrap(),
        b"final-content"
    );
    assert_eq!(fs::read(target.join("actual/after")).unwrap(), b"after");
    assert_eq!(fs::read(target.join("empty")).unwrap(), b"");
    assert!(
        !fs::symlink_metadata(target.join("empty"))
            .unwrap()
            .file_type()
            .is_symlink()
    );
    assert_eq!(fs::read(root.path().join("outside")).unwrap(), b"keep");
}

#[cfg(target_os = "linux")]
#[test]
fn concurrent_mounts_remain_writable_with_limited_descriptors() {
    const CHILD: &str = "OKOU_GUEST_DECODED_CONCURRENT_LOW_FD_CHILD";
    if std::env::var_os(CHILD).is_none() {
        use std::os::unix::process::CommandExt;
        for low_limit in [true, false] {
            let mut child = std::process::Command::new(std::env::current_exe().unwrap());
            child
                .args([
                    "--exact",
                    "decoded_files::concurrent_mounts_remain_writable_with_limited_descriptors",
                    "--nocapture",
                ])
                .env(CHILD, if low_limit { "low-limit" } else { "held" });
            // SAFETY: only async-signal-safe resource-limit syscalls run in the
            // child before exec. Neither the parent nor its hard limit changes.
            unsafe {
                child.pre_exec(move || {
                    use nix::sys::resource::{Resource, getrlimit, setrlimit};

                    let (soft_limit, hard_limit) =
                        getrlimit(Resource::RLIMIT_NOFILE).map_err(std::io::Error::from)?;
                    let soft_limit = soft_limit.min(if low_limit { 32 } else { 1024 });
                    setrlimit(Resource::RLIMIT_NOFILE, soft_limit, hard_limit)
                        .map_err(std::io::Error::from)?;
                    Ok(())
                });
            }
            let output = crate::process::CommandExecution::spawn(&mut child, None)
                .unwrap()
                .wait()
                .unwrap();
            assert!(
                output.status.success(),
                "child failed: {}\n{}",
                String::from_utf8_lossy(&output.stdout),
                String::from_utf8_lossy(&output.stderr)
            );
            assert!(String::from_utf8_lossy(&output.stdout).contains("1 passed"));
        }
        return;
    }

    let mut held = Vec::new();
    if std::env::var_os(CHILD).as_deref() == Some(std::ffi::OsStr::new("held")) {
        loop {
            match fs::File::open("/dev/null") {
                Ok(file) => held.push(file),
                Err(error) => {
                    assert_eq!(error.raw_os_error(), Some(libc::EMFILE));
                    break;
                }
            }
        }
        for _ in 0..16 {
            assert!(held.pop().is_some());
        }
    }
    let root = tempfile::tempdir().unwrap();
    let mounts = (0..4)
        .map(|index| root.path().join(format!("mount-{index}")))
        .collect::<Vec<_>>();
    let entries = (0..80)
        .map(|index| StorageFile {
            path: format!("parent-{}/nested/file-{index}", index % 16),
            mode: if index % 2 == 0 { 0o751 } else { 0o640 },
            mtime: index,
            content: format!("file-{index}").into_bytes(),
        })
        .collect::<Vec<_>>();
    let manifest = json!({"storageMounts": mounts.iter().map(|mount| json!({
        "mountPath":mount,"archiveUrl":"file:///must-not-open","name":"test","versionId":"v1"
    })).collect::<Vec<_>>()});
    let groups = mounts
        .iter()
        .map(|mount| (mount.to_str().unwrap(), entries.as_slice()))
        .collect::<Vec<_>>();
    let data =
        storage_files::encode_input(&serde_json::to_vec(&manifest).unwrap(), &groups).unwrap();
    let success = guest_storage_apply::run_storage_files_bytes(&data);
    drop(held);
    assert!(success);
    for mount in mounts {
        for entry in &entries {
            let path = mount.join(&entry.path);
            assert_eq!(fs::read(&path).unwrap(), entry.content);
            let metadata = fs::metadata(path).unwrap();
            assert_eq!(metadata.mode() & 0o777, entry.mode);
            assert_eq!(metadata.mtime() as u64, entry.mtime.max(1));
        }
    }
}

#[test]
fn escaping_parent_is_skipped_like_archive_extraction() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("mount");
    let outside = root.path().join("outside");
    fs::create_dir(&target).unwrap();
    fs::create_dir(&outside).unwrap();
    symlink(&outside, target.join("nested")).unwrap();
    assert!(guest_storage_apply::run_storage_files_bytes(
        &input(&target, false, &files()).unwrap()
    ));
    assert!(!outside.join("tool").exists());
    assert!(target.join("empty").is_file());
}

#[test]
fn batch_rejects_traversal_duplicate_and_parent_child_file_paths() {
    for path in [
        "../escape",
        "/absolute",
        "nested/../escape",
        "nested/tool",
        "nested",
    ] {
        let mut entries = files();
        entries[1].path = path.into();
        assert!(
            storage_files::encode(&[("/mount", &entries)]).is_err(),
            "{path}"
        );
    }
}

#[test]
fn direct_and_http_mounts_coexist() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("direct");
    let remote = root.path().join("remote");
    let server = httpmock::MockServer::start();
    let archive = super::support::create_tar_gz(&[("other", b"http-content")]).unwrap();
    let response = server.mock(|when, then| {
        when.path("/archive");
        then.status(200).body(&archive);
    });
    let manifest = serde_json::to_vec(&json!({"storageMounts":[
        {"mountPath":target,"archiveUrl":"file:///not-staged"},
        {"mountPath":remote,"archiveUrl":server.url("/archive")}
    ]}))
    .unwrap();
    let data =
        storage_files::encode_input(&manifest, &[(target.to_str().unwrap(), &files())]).unwrap();
    assert!(guest_storage_apply::run_storage_files_bytes(&data));
    assert_eq!(fs::read(remote.join("other")).unwrap(), b"http-content");
    response.assert_calls(1);
}

#[test]
fn overlapping_mount_is_rejected_before_stale_cleanup() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("mount");
    fs::create_dir(&target).unwrap();
    fs::write(target.join("stale"), b"keep").unwrap();
    for other in [
        target.clone(),
        target.join("nested"),
        target.join("child/../nested"),
    ] {
        let manifest = serde_json::to_vec(&json!({"storageMounts":[
            {"mountPath":target,"archiveUrl":"file:///not-staged"},
            {"mountPath":other,"archiveUrl":"file:///other"}
        ], "cleanupPaths":[target]}))
        .unwrap();
        let data = storage_files::encode_input(&manifest, &[(target.to_str().unwrap(), &files())])
            .unwrap();
        assert!(!guest_storage_apply::run_storage_files_bytes(&data));
        assert_eq!(fs::read(target.join("stale")).unwrap(), b"keep");
    }
}

#[test]
fn packed_files_require_manifest_order_and_stop_after_a_batch_fails() {
    let root = tempfile::tempdir().unwrap();
    let first = root.path().join("first");
    let second = root.path().join("second");
    let manifest = serde_json::to_vec(&json!({"storageMounts": [
        {"mountPath":first,"archiveUrl":storage_files::PACKED_BATCH_START_URL},
        {"mountPath":second,"archiveUrl":storage_files::PACKED_BATCH_START_URL}
    ]}))
    .unwrap();
    let files = files();
    let first_group = (first.to_str().unwrap(), files.as_slice());
    let second_group = (second.to_str().unwrap(), files.as_slice());
    let reversed = storage_files::encode_input(&manifest, &[second_group, first_group]).unwrap();
    assert!(!guest_storage_apply::run_storage_files_bytes(&reversed));
    assert!(!first.exists());
    assert!(!second.exists());

    fs::create_dir_all(first.join("empty/child")).unwrap();
    let ordered = storage_files::encode_input(&manifest, &[first_group, second_group]).unwrap();
    assert!(!guest_storage_apply::run_storage_files_bytes(&ordered));
    assert_eq!(
        fs::read(first.join("nested/tool")).unwrap(),
        b"final-content"
    );
    assert!(!second.exists());
}

#[test]
fn failed_final_write_is_failure_without_rollback_or_archive_retry() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("mount");
    fs::create_dir_all(target.join("empty/child")).unwrap();
    assert!(!guest_storage_apply::run_storage_files_bytes(
        &input(&target, false, &files()).unwrap()
    ));
    assert_eq!(
        fs::read(target.join("nested/tool")).unwrap(),
        b"final-content"
    );
    assert!(target.join("empty/child").is_dir());
}

#[cfg(target_os = "linux")]
pub(super) fn assert_private_partial_files(root: &Path, payload: &[u8]) -> std::io::Result<()> {
    let original = root.join("decoded-original");
    fs::write(&original, b"keep")?;
    let (prefix, _) = payload.split_at(8192);
    let entries = [
        StorageFile {
            path: "nested/tool".into(),
            mode: 0o600,
            mtime: 1,
            content: payload.to_vec(),
        },
        StorageFile {
            path: "empty".into(),
            mode: 0o640,
            mtime: 1,
            content: vec![],
        },
    ];
    for mount_name in ["fresh-decoded", "replacement-decoded"] {
        let target = root.join(mount_name);
        let limited = target.join("nested/tool");
        if mount_name == "replacement-decoded" {
            fs::create_dir_all(target.join("nested"))?;
            fs::hard_link(&original, &limited)?;
        }
        assert!(!guest_storage_apply::run_storage_files_bytes(&input(
            &target, false, &entries
        )?));
        assert_eq!(fs::read(&limited)?, prefix);
        assert_eq!(fs::metadata(limited)?.mode() & 0o777, 0o600);
        assert!(!target.join("empty").exists());
    }
    assert_eq!(fs::read(original)?, b"keep");
    Ok(())
}

#[test]
fn failed_artifact_write_does_not_retry_its_archive() {
    let root = tempfile::tempdir().unwrap();
    let target = root.path().join("artifact");
    fs::create_dir_all(target.join("empty/child")).unwrap();
    let archive = root.path().join("artifact.tar.gz");
    fs::write(
        &archive,
        super::support::create_tar_gz(&[("archive-only", b"must-not-appear")]).unwrap(),
    )
    .unwrap();
    assert!(!guest_storage_apply::run_storage_files_bytes(
        &artifact_input(
            &target,
            false,
            &format!("file://{}", archive.display()),
            &files(),
        )
        .unwrap()
    ));
    assert_eq!(
        fs::read(target.join("nested/tool")).unwrap(),
        b"final-content"
    );
    assert!(!target.join("archive-only").exists());
}

#[test]
fn single_compacted_decoded_batch_repairs_dangling_symlink_ancestor_and_fails_if_unrepaired() {
    use std::os::unix::fs::symlink;

    // 1. Earlier mount in the same compacted batch creates the directory target of a
    //    dangling symlink needed by a later mount.
    {
        let root = tempfile::tempdir().unwrap();
        let bundle = root.path().join("bundle");
        fs::create_dir_all(&bundle).unwrap();
        symlink("generated/nested", bundle.join("published")).unwrap();
        let first = bundle.join("generated");
        let second = bundle.join("published/documents");
        let manifest = serde_json::to_vec(&json!({"storageMounts": [
            {"mountPath": first, "archiveUrl": storage_files::PACKED_BATCH_START_URL},
            {"mountPath": second, "archiveUrl": storage_files::PACKED_BATCH_FILE_URL}
        ]}))
        .unwrap();
        let entries = [StorageFile {
            path: "nested/index.txt".into(),
            mode: 0o644,
            mtime: 1,
            content: b"repaired".to_vec(),
        }];
        let data = storage_files::encode_input(
            &manifest,
            &[
                (first.to_str().unwrap(), entries.as_slice()),
                (second.to_str().unwrap(), entries.as_slice()),
            ],
        )
        .unwrap();
        assert!(guest_storage_apply::run_storage_files_bytes(&data));
        assert_eq!(
            fs::read(first.join("nested/index.txt")).unwrap(),
            b"repaired"
        );
        assert_eq!(
            fs::read(second.join("nested/index.txt")).unwrap(),
            b"repaired"
        );
    }

    // 2. Persistently broken dangling symlink (not repaired by earlier mount) fails cleanly.
    {
        let root = tempfile::tempdir().unwrap();
        let bundle = root.path().join("bundle");
        fs::create_dir_all(&bundle).unwrap();
        symlink("missing/target", bundle.join("broken")).unwrap();
        let first = bundle.join("unrelated");
        let second = bundle.join("broken/documents");
        let manifest = serde_json::to_vec(&json!({"storageMounts": [
            {"mountPath": first, "archiveUrl": storage_files::PACKED_BATCH_START_URL},
            {"mountPath": second, "archiveUrl": storage_files::PACKED_BATCH_FILE_URL}
        ]}))
        .unwrap();
        let entries = [StorageFile {
            path: "a.txt".into(),
            mode: 0o644,
            mtime: 1,
            content: b"ok".to_vec(),
        }];
        let data = storage_files::encode_input(
            &manifest,
            &[
                (first.to_str().unwrap(), entries.as_slice()),
                (second.to_str().unwrap(), entries.as_slice()),
            ],
        )
        .unwrap();
        assert!(!guest_storage_apply::run_storage_files_bytes(&data));
        assert_eq!(fs::read(first.join("a.txt")).unwrap(), b"ok");
    }
}
