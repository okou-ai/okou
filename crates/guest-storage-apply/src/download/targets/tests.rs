use super::*;
use std::fs;
use std::os::unix::fs::symlink;

fn decoded(path: &Path) -> DownloadTask<'static> {
    let mut task = DownloadTask::storage(
        "test decoded".into(),
        "decoded://".into(),
        path.to_str().unwrap().into(),
        false,
    );
    task.set_files(Vec::new());
    task
}

#[test]
fn prepares_real_siblings_and_resolves_a_leaf_alias() {
    let root = tempfile::tempdir().unwrap();
    let parent = root.path().join("skills");
    let external = fs::canonicalize(root.path()).unwrap().join("external");
    fs::create_dir(&parent).unwrap();
    fs::create_dir(&external).unwrap();
    fs::create_dir(parent.join("existing")).unwrap();
    fs::write(parent.join("existing/keep"), b"keep").unwrap();
    symlink(&external, parent.join("alias")).unwrap();

    let mounts = ["first", "fresh", "existing", "alias", "last"].map(|name| parent.join(name));
    let prepared = prepare(mounts.iter().map(|path| decoded(path)).collect()).unwrap();
    for (task, mount) in prepared.iter().zip(mounts) {
        assert_eq!(task.logical_mount_path(), mount);
        assert_eq!(task.effective_mount_path(), mount.canonicalize().unwrap());
    }
    assert_eq!(fs::read(parent.join("existing/keep")).unwrap(), b"keep");
    assert_eq!(fs::read_link(parent.join("alias")).unwrap(), external);
}

#[test]
fn resolves_siblings_below_a_parent_alias() {
    let root = tempfile::tempdir().unwrap();
    let real = fs::canonicalize(root.path()).unwrap().join("real");
    let parent = root.path().join("alias");
    fs::create_dir(&real).unwrap();
    symlink(&real, &parent).unwrap();

    let mounts = ["first", "second", "last"].map(|name| parent.join(name));
    let prepared = prepare(mounts.iter().map(|path| decoded(path)).collect()).unwrap();
    for (task, mount) in prepared.iter().zip(mounts) {
        assert_eq!(task.logical_mount_path(), mount);
        let effective = real.join(mount.file_name().unwrap());
        assert_eq!(task.effective_mount_path(), effective);
        assert!(effective.is_dir());
    }
}

#[test]
fn a_sibling_failure_stops_preparation_at_the_same_target() {
    let root = tempfile::tempdir().unwrap();
    fs::write(root.path().join("blocked"), b"file").unwrap();
    let mounts = ["first", "fresh", "blocked", "later"].map(|name| root.path().join(name));
    let expected = decoded(&root.path().join("blocked"))
        .prepare()
        .err()
        .unwrap();

    let error = prepare(mounts.iter().map(|path| decoded(path)).collect())
        .err()
        .unwrap();
    assert_eq!(error.message, expected.message);
    assert_eq!(error.failure, expected.failure);
    assert!(root.path().join("first").is_dir());
    assert!(root.path().join("fresh").is_dir());
    assert!(!root.path().join("later").exists());
}
