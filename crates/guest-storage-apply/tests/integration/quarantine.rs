#![cfg(target_os = "linux")]

use crate::binary_logging::BinaryLoggingFixture;
use crate::process::CommandExecution;
use crate::support::create_tar_gz;
use guest_contracts::{runtime_paths, storage_files};
use serde_json::{Value, json};
use std::fs;
use std::io;
use std::os::unix::fs::{MetadataExt, symlink};
use std::path::PathBuf;

fn fixture() -> io::Result<BinaryLoggingFixture> {
    let mut fixture = BinaryLoggingFixture::new("memory-isolation")?;
    let runtime =
        runtime_paths::run_dir_for_home(fixture.dir.path(), "current").map_err(io::Error::other)?;
    fixture.logs.system_log = runtime_paths::system_log_file(&runtime);
    fixture.logs.ops_log = runtime_paths::sandbox_ops_log_file(&runtime);
    fixture.logs.runtime_dir = runtime;
    Ok(fixture)
}

fn target(fixture: &BinaryLoggingFixture) -> PathBuf {
    fixture.dir.path().join(".codex/memories")
}

fn manifest(fixture: &BinaryLoggingFixture) -> io::Result<Value> {
    let archive = fixture.dir.path().join("new.tar.gz");
    fs::write(&archive, create_tar_gz(&[("new.md", b"new memory")])?)?;
    Ok(json!({
        "storageMounts": [{
            "name": "memory", "storageId": "memory-id", "versionId": "new-version",
            "mountPath": target(fixture), "archiveUrl": format!("file://{}", archive.display()),
            "writeback": true
        }],
        "cleanupPaths": [target(fixture)]
    }))
}

fn discarded(fixture: &BinaryLoggingFixture) -> io::Result<Vec<PathBuf>> {
    let parent = fixture
        .logs
        .runtime_dir
        .parent()
        .ok_or_else(|| io::Error::other("missing runtime parent"))?;
    let mut roots = Vec::new();
    for entry in fs::read_dir(parent)? {
        let path = entry?.path();
        if path != fixture.logs.runtime_dir {
            roots.push(path);
        }
    }
    Ok(roots)
}

#[test]
fn replacement_isolates_the_exact_old_tree_for_later_owned_cleanup() {
    for (decoded, writeback) in [(false, false), (true, false), (false, true), (true, true)] {
        let fixture = fixture().unwrap();
        let memory = target(&fixture);
        fs::create_dir_all(memory.join("nested/deeper")).unwrap();
        fs::write(memory.join("nested/deeper/old.md"), b"old memory").unwrap();
        let outside = fixture.dir.path().join("outside");
        fs::create_dir(&outside).unwrap();
        fs::write(outside.join("keep"), b"outside content").unwrap();
        symlink(&outside, memory.join("outside-link")).unwrap();
        let original = fs::metadata(&memory).unwrap().ino();
        let mut input = manifest(&fixture).unwrap();
        input["storageMounts"][0]["name"] = json!("project-files");
        input["storageMounts"][0]["writeback"] = json!(writeback);
        let manifest = serde_json::to_vec(&input).unwrap();
        let output = if decoded {
            let files = vec![storage_files::StorageFile {
                path: "new.md".into(),
                mode: 0o640,
                mtime: 1234,
                content: b"new memory".to_vec(),
            }];
            let input = storage_files::encode_input(
                &manifest,
                &[(memory.to_str().unwrap(), files.as_slice())],
            )
            .unwrap();
            CommandExecution::spawn(fixture.command().arg("--storage-files-stdin"), Some(&input))
                .unwrap()
                .wait()
                .unwrap()
        } else {
            fixture.run_manifest_stdin(&manifest).unwrap()
        };
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert_eq!(fs::read(memory.join("new.md")).unwrap(), b"new memory");
        assert_eq!(fs::read_dir(&memory).unwrap().count(), 1);
        assert_ne!(fs::metadata(&memory).unwrap().ino(), original);
        let discarded = discarded(&fixture).unwrap();
        assert_eq!(discarded.len(), 1);
        let old = discarded.first().unwrap();
        assert_eq!(fs::metadata(old).unwrap().ino(), original);
        assert_eq!(
            fs::read(old.join("nested/deeper/old.md")).unwrap(),
            b"old memory"
        );
        assert!(
            fs::symlink_metadata(old.join("outside-link"))
                .unwrap()
                .file_type()
                .is_symlink()
        );
        assert_eq!(fs::read(outside.join("keep")).unwrap(), b"outside content");
        if decoded {
            assert_eq!(
                fs::metadata(memory.join("new.md")).unwrap().mode() & 0o777,
                0o640
            );
            assert_eq!(fs::metadata(memory.join("new.md")).unwrap().mtime(), 1234);
        }
    }
}

#[test]
fn cached_descendant_keeps_its_root_identity_and_local_content() {
    let fixture = fixture().unwrap();
    let memory = target(&fixture);
    let keep = memory.join("keep");
    fs::create_dir_all(&keep).unwrap();
    fs::write(keep.join("local.md"), b"local edit").unwrap();
    fs::write(memory.join("stale"), b"stale").unwrap();
    let old = memory.join("old-tree");
    fs::create_dir_all(old.join("nested")).unwrap();
    fs::write(old.join("nested/file"), b"retired").unwrap();
    let old_inode = fs::metadata(&old).unwrap().ino();
    let keep_inode = fs::metadata(&keep).unwrap().ino();
    symlink(&keep, memory.join("stale-link")).unwrap();
    let original = fs::metadata(&memory).unwrap().ino();
    let mut manifest = manifest(&fixture).unwrap();
    manifest["storageMounts"]
        .as_array_mut()
        .unwrap()
        .push(json!({
            "mountPath": keep, "cached": true, "writeback": false
        }));
    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&manifest).unwrap())
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert_eq!(fs::metadata(&memory).unwrap().ino(), original);
    assert_eq!(fs::metadata(&keep).unwrap().ino(), keep_inode);
    assert_eq!(fs::read(keep.join("local.md")).unwrap(), b"local edit");
    assert_eq!(fs::read(memory.join("new.md")).unwrap(), b"new memory");
    assert_eq!(fs::read_dir(&memory).unwrap().count(), 2);
    let retired = discarded(&fixture).unwrap();
    assert_eq!(retired.len(), 1);
    assert_eq!(fs::metadata(&retired[0]).unwrap().ino(), old_inode);
    assert_eq!(
        fs::read(retired[0].join("nested/file")).unwrap(),
        b"retired"
    );
}

#[test]
fn final_memory_symlink_is_replaced_without_touching_its_referent() {
    let fixture = fixture().unwrap();
    let memory = target(&fixture);
    fs::create_dir_all(memory.parent().unwrap()).unwrap();
    let outside = fixture.dir.path().join("outside");
    fs::create_dir(&outside).unwrap();
    fs::write(outside.join("keep"), b"keep").unwrap();
    symlink(&outside, &memory).unwrap();
    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&manifest(&fixture).unwrap()).unwrap())
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert!(fs::symlink_metadata(&memory).unwrap().is_dir());
    assert_eq!(fs::read(memory.join("new.md")).unwrap(), b"new memory");
    assert_eq!(fs::read(outside.join("keep")).unwrap(), b"keep");
    assert!(discarded(&fixture).unwrap().is_empty());
}

#[test]
fn wide_cleanup_keeps_ordered_isolation_and_stops_at_an_unsafe_parent() {
    for fail in [false, true] {
        let fixture = fixture().unwrap();
        let home = fixture.dir.path();
        let skills = home.join("skills");
        let keep = skills.join("keep");
        fs::create_dir_all(&keep).unwrap();
        fs::write(keep.join("data"), b"keep").unwrap();
        let mut paths = vec![keep.clone()];
        let mut old = Vec::new();
        for i in 0..80 {
            let path = skills.join(i.to_string());
            fs::create_dir(&path).unwrap();
            fs::write(path.join("data"), i.to_string()).unwrap();
            old.push((fs::metadata(&path).unwrap().ino(), i.to_string()));
            paths.push(path);
        }
        let later = skills.join("later");
        fs::create_dir(&later).unwrap();
        fs::write(later.join("data"), b"later").unwrap();
        if fail {
            symlink(&skills, home.join("alias")).unwrap();
            paths.push(home.join("alias/later"));
        } else {
            old.push((fs::metadata(&later).unwrap().ino(), "later".into()));
        }
        paths.push(later.clone());
        let memory = home.join("memory");
        fs::create_dir(&memory).unwrap();
        fs::write(memory.join("data"), b"memory").unwrap();
        old.push((fs::metadata(&memory).unwrap().ino(), "memory".into()));
        paths.push(memory);

        let mut input = manifest(&fixture).unwrap();
        input["cleanupPaths"] = json!(paths);
        input["storageMounts"][0]["mountPath"] = json!(skills.join("0"));
        input["storageMounts"]
            .as_array_mut()
            .unwrap()
            .push(json!({"mountPath": keep, "cached": true}));
        let output = fixture
            .run_manifest_stdin(&serde_json::to_vec(&input).unwrap())
            .unwrap();
        assert_eq!(output.status.success(), !fail);
        assert_eq!(fs::read(keep.join("data")).unwrap(), b"keep");
        if fail {
            assert_eq!(fs::read(later.join("data")).unwrap(), b"later");
            assert!(!skills.join("0").exists());
        } else {
            assert!(!later.exists());
            assert_eq!(fs::read(skills.join("0/new.md")).unwrap(), b"new memory");
        }
        assert_eq!(fs::read_dir(&skills).unwrap().count(), 2);
        let mut isolated = discarded(&fixture)
            .unwrap()
            .into_iter()
            .map(|path| {
                (
                    fs::metadata(&path).unwrap().ino(),
                    fs::read_to_string(path.join("data")).unwrap(),
                )
            })
            .collect::<Vec<_>>();
        isolated.sort_unstable();
        old.sort_unstable();
        assert_eq!(isolated, old);
    }
}

#[test]
fn wide_manifest_retains_siblings_and_isolates_the_changed_artifact() {
    let fixture = fixture().unwrap();
    let memory = target(&fixture);
    fs::create_dir_all(&memory).unwrap();
    fs::write(memory.join("old.md"), b"old memory").unwrap();
    let original = fs::metadata(&memory).unwrap().ino();

    let skills = fixture.dir.path().join(".codex/skills");
    let retained = skills.join("retained");
    fs::create_dir_all(&retained).unwrap();
    fs::write(retained.join("SKILL.md"), b"retained skill").unwrap();
    let retained_inode = fs::metadata(&retained).unwrap().ino();
    let mut input = manifest(&fixture).unwrap();
    let mounts = input["storageMounts"].as_array_mut().unwrap();
    for index in 0..64 {
        let existing = skills.join(format!("skill-{index}"));
        fs::create_dir(&existing).unwrap();
        mounts.push(json!({ "mountPath": existing, "cached": true }));
    }
    for index in 0..6 {
        mounts.push(json!({
            "mountPath": skills.join(format!("absent-{index}")), "cached": true
        }));
    }
    mounts.push(json!({ "mountPath": retained, "cached": true }));
    let absent_parent = fixture.dir.path().join("absent-parent");
    for name in ["a", "b"] {
        mounts.push(json!({ "mountPath": absent_parent.join(name), "cached": true }));
    }

    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&input).unwrap())
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert_eq!(
        fs::read(retained.join("SKILL.md")).unwrap(),
        b"retained skill"
    );
    assert_eq!(fs::metadata(&retained).unwrap().ino(), retained_inode);
    assert_eq!(fs::read_dir(&skills).unwrap().count(), 65);
    assert!(!absent_parent.exists());
    assert_eq!(fs::read(memory.join("new.md")).unwrap(), b"new memory");
    assert!(!memory.join("old.md").exists());
    let quarantined = discarded(&fixture).unwrap();
    assert_eq!(quarantined.len(), 1);
    assert_eq!(fs::metadata(&quarantined[0]).unwrap().ino(), original);
    assert_eq!(
        fs::read(quarantined[0].join("old.md")).unwrap(),
        b"old memory"
    );
}

#[test]
fn wide_manifest_with_an_aliased_cached_target_uses_synchronous_cleanup() {
    let fixture = fixture().unwrap();
    let memory = target(&fixture);
    fs::create_dir_all(&memory).unwrap();
    fs::write(memory.join("old.md"), b"old memory").unwrap();

    let home = fixture.dir.path();
    let cached = home.join("cached");
    let outside = home.join("outside");
    fs::create_dir(&cached).unwrap();
    fs::create_dir(&outside).unwrap();
    fs::write(outside.join("keep"), b"keep").unwrap();
    let alias = cached.join("alias");
    symlink(&outside, &alias).unwrap();

    let mut input = manifest(&fixture).unwrap();
    let mounts = input["storageMounts"].as_array_mut().unwrap();
    for index in 0..64 {
        let sibling = cached.join(index.to_string());
        fs::create_dir(&sibling).unwrap();
        mounts.push(json!({ "mountPath": sibling, "cached": true }));
    }
    mounts.push(json!({ "mountPath": alias, "cached": true }));
    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&input).unwrap())
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert_eq!(fs::read(memory.join("new.md")).unwrap(), b"new memory");
    assert!(!memory.join("old.md").exists());
    assert_eq!(fs::read(outside.join("keep")).unwrap(), b"keep");
    assert_eq!(fs::read_link(alias).unwrap(), outside);
    assert!(discarded(&fixture).unwrap().is_empty());
}

#[test]
fn unsafe_runtime_alias_does_not_grant_isolation_authority() {
    let fixture = fixture().unwrap();
    let memory = target(&fixture);
    fs::create_dir_all(&memory).unwrap();
    fs::write(memory.join("old.md"), b"old memory").unwrap();
    let parent = fixture.logs.runtime_dir.parent().unwrap();
    fs::create_dir_all(parent.parent().unwrap()).unwrap();
    let outside = fixture.dir.path().join("outside");
    fs::create_dir(&outside).unwrap();
    fs::write(outside.join("keep"), b"outside").unwrap();
    symlink(&outside, parent).unwrap();
    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&manifest(&fixture).unwrap()).unwrap())
        .unwrap();
    assert!(!output.status.success());
    assert_eq!(fs::read(memory.join("old.md")).unwrap(), b"old memory");
    assert_eq!(fs::read(outside.join("keep")).unwrap(), b"outside");
    assert_eq!(fs::read_dir(&outside).unwrap().count(), 1);
}

#[test]
fn required_input_failure_keeps_the_discarded_tree_in_post_run_custody() {
    let fixture = fixture().unwrap();
    let memory = target(&fixture);
    fs::create_dir_all(memory.join("nested")).unwrap();
    fs::write(memory.join("nested/old.md"), b"old memory").unwrap();
    let mut manifest = manifest(&fixture).unwrap();
    manifest["storageMounts"]
        .as_array_mut()
        .unwrap()
        .push(json!({
            "mountPath": fixture.dir.path().join("other"),
            "archiveUrl": "file:///missing-other-input.tar.gz"
        }));
    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&manifest).unwrap())
        .unwrap();
    assert!(!output.status.success());
    assert_eq!(fs::read(memory.join("new.md")).unwrap(), b"new memory");
    let discarded = discarded(&fixture).unwrap();
    assert_eq!(discarded.len(), 1);
    assert_eq!(
        fs::read(discarded.first().unwrap().join("nested/old.md")).unwrap(),
        b"old memory"
    );
}

#[test]
fn removed_parent_and_child_share_the_exact_discarded_parent_tree() {
    let fixture = fixture().unwrap();
    let root = fixture.dir.path().join("removed-input");
    let child = root.join("nested");
    fs::create_dir_all(&child).unwrap();
    fs::write(child.join("old"), b"removed content").unwrap();
    let original = fs::metadata(&root).unwrap().ino();
    let input = json!({"storageMounts": [], "cleanupPaths": [child, root]});
    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&input).unwrap())
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert!(!root.exists());
    let discarded = discarded(&fixture).unwrap();
    assert_eq!(discarded.len(), 1);
    assert_eq!(fs::metadata(&discarded[0]).unwrap().ino(), original);
    assert_eq!(
        fs::read(discarded[0].join("nested/old")).unwrap(),
        b"removed content"
    );
}

#[test]
fn overlapping_replacements_restore_both_inputs_after_parent_isolation() {
    let fixture = fixture().unwrap();
    let root = target(&fixture);
    let child = root.join("nested");
    fs::create_dir_all(&child).unwrap();
    fs::write(child.join("old"), b"stale").unwrap();
    let original = fs::metadata(&root).unwrap().ino();
    let archive = fixture.dir.path().join("child.tar.gz");
    fs::write(
        &archive,
        create_tar_gz(&[("child.md", b"child input")]).unwrap(),
    )
    .unwrap();
    let mut input = manifest(&fixture).unwrap();
    input["storageMounts"][0]["name"] = json!("parent-input");
    input["storageMounts"][0]["writeback"] = json!(false);
    input["storageMounts"].as_array_mut().unwrap().push(json!({
        "name": "child-input", "mountPath": child,
        "archiveUrl": format!("file://{}", archive.display())
    }));
    input["cleanupPaths"] = json!([child, root]);
    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&input).unwrap())
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert_eq!(fs::read(root.join("new.md")).unwrap(), b"new memory");
    assert_eq!(fs::read(child.join("child.md")).unwrap(), b"child input");
    assert_eq!(fs::read_dir(&child).unwrap().count(), 1);
    let discarded = discarded(&fixture).unwrap();
    assert_eq!(discarded.len(), 1);
    assert_eq!(fs::metadata(&discarded[0]).unwrap().ino(), original);
    assert_eq!(fs::read(discarded[0].join("nested/old")).unwrap(), b"stale");
}

#[test]
fn an_input_alias_of_the_private_parent_keeps_cleanup_synchronous() {
    let fixture = fixture().unwrap();
    let memory = target(&fixture);
    fs::create_dir_all(&memory).unwrap();
    fs::write(memory.join("old"), b"old").unwrap();
    let alias = fixture.dir.path().join("private-alias");
    symlink(fixture.logs.runtime_dir.parent().unwrap(), &alias).unwrap();
    let mut input = manifest(&fixture).unwrap();
    input["storageMounts"].as_array_mut().unwrap().push(json!({
        "mountPath": alias, "cached": true
    }));
    let output = fixture
        .run_manifest_stdin(&serde_json::to_vec(&input).unwrap())
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert_eq!(fs::read(memory.join("new.md")).unwrap(), b"new memory");
    assert!(
        fs::symlink_metadata(alias)
            .unwrap()
            .file_type()
            .is_symlink()
    );
    assert!(discarded(&fixture).unwrap().is_empty());
}
