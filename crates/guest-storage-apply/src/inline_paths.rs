//! Ensure a reused Home cannot alias the archive staging directory.

use crate::plan::RunPlan;
#[cfg(target_os = "linux")]
use guest_contracts::storage_paths::normalize_path;
#[cfg(target_os = "linux")]
use rustix::fs::{CWD, Mode, OFlags, ResolveFlags, fstat, openat2};
#[cfg(target_os = "linux")]
use rustix::io::Errno;
#[cfg(target_os = "linux")]
use std::os::fd::OwnedFd;
#[cfg(target_os = "linux")]
use std::path::Path;

#[cfg(target_os = "linux")]
pub(super) fn on_home_filesystem(plan: &RunPlan<'_>) -> bool {
    use guest_contracts::storage_files::STAGED_ARCHIVE_DIR;

    let home = Path::new("/home/user");
    let Ok(root) = open_directory(home) else {
        return false;
    };
    // The runner ordinarily creates the staging directory under /tmp. A
    // redirected staging directory could have reached a replacement target.
    stage_is_separate(&root, Path::new(STAGED_ARCHIVE_DIR)) && on_filesystem(home, &root, plan)
}

#[cfg(not(target_os = "linux"))]
pub(super) fn on_home_filesystem(_plan: &RunPlan<'_>) -> bool {
    false
}

#[cfg(target_os = "linux")]
fn on_filesystem(home: &Path, root: &OwnedFd, plan: &RunPlan<'_>) -> bool {
    use std::os::unix::ffi::OsStrExt;
    use std::path::Component;

    let paths = plan.cleanup_paths.iter().map(String::as_str).chain(
        plan.download_tasks
            .iter()
            .map(crate::download::DownloadTask::mount_path),
    );
    let mut checked = std::collections::HashSet::new();
    let flags = OFlags::PATH | OFlags::CLOEXEC;
    let resolve = ResolveFlags::BENEATH | ResolveFlags::NO_SYMLINKS | ResolveFlags::NO_XDEV;
    for path in paths.map(Path::new) {
        let Ok(relative) = path.strip_prefix(home) else {
            return false;
        };
        if relative.as_os_str().is_empty()
            || !relative
                .components()
                .all(|part| matches!(part, Component::Normal(_)))
        {
            return false;
        }
        if !checked.insert(path) {
            continue;
        }
        // Cleanup can replace a missing leaf. Prove the longest existing
        // ancestor without creating intermediate directories.
        for ancestor in relative
            .ancestors()
            .take_while(|path| !path.as_os_str().is_empty())
        {
            match openat2(root, ancestor, flags, Mode::empty(), resolve) {
                Ok(_) => break,
                Err(Errno::NOENT) => continue,
                Err(Errno::LOOP) if ancestor == relative && cleanup_unlinks_leaf(plan, path) => {
                    // O_PATH | O_NOFOLLOW opens a final symlink itself. Keep
                    // rejecting symlinks in its parents and mount crossings.
                    if openat2(
                        root,
                        relative,
                        flags | OFlags::NOFOLLOW,
                        Mode::empty(),
                        resolve,
                    )
                    .is_err()
                    {
                        return false;
                    }
                    break;
                }
                Err(_) => return false,
            }
        }
    }
    // Recursive cleanup can cross a mount below a checked destination even
    // when opening the destination itself stays on the Home filesystem.
    let Ok(mountinfo) = std::fs::read("/proc/self/mountinfo") else {
        return false;
    };
    linux_mountinfo::parse(&mountinfo).all(|mount| {
        mount.is_ok_and(|mount| {
            let target = Path::new(std::ffi::OsStr::from_bytes(&mount.target));
            !checked.iter().any(|path| target.starts_with(path))
        })
    })
}

#[cfg(target_os = "linux")]
fn cleanup_unlinks_leaf(plan: &RunPlan<'_>, path: &Path) -> bool {
    // Whole-root removal unlinks a final symlink. Cached ancestors and
    // descendants can cause cleanup to skip the root or clean it in place.
    plan.cleanup_paths
        .iter()
        .any(|cleanup| Path::new(cleanup) == path)
        && plan.preserved_paths.iter().all(|preserved| {
            let preserved = normalize_path(Path::new(preserved));
            !path.starts_with(&preserved) && !preserved.starts_with(path)
        })
        && plan
            .empty_artifacts
            .iter()
            .all(|artifact| !normalize_path(Path::new(&artifact.mount_path)).starts_with(path))
}

#[cfg(target_os = "linux")]
fn open_directory(path: &Path) -> rustix::io::Result<OwnedFd> {
    openat2(
        CWD,
        path,
        OFlags::PATH | OFlags::DIRECTORY | OFlags::CLOEXEC,
        Mode::empty(),
        ResolveFlags::NO_SYMLINKS,
    )
}

#[cfg(target_os = "linux")]
fn stage_is_separate(root: &OwnedFd, stage: &Path) -> bool {
    let Some(parent) = stage.parent() else {
        return false;
    };
    let Ok(home) = fstat(root) else {
        return false;
    };
    let stage_dev = match open_directory(stage) {
        Ok(fd) => fstat(&fd),
        Err(Errno::NOENT) => open_directory(parent).and_then(|fd| fstat(&fd)),
        Err(_) => return false,
    };
    stage_dev.is_ok_and(|stage| stage.st_dev != home.st_dev)
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;

    fn test_plan(path: &Path) -> RunPlan<'static> {
        RunPlan {
            cleanup_paths: vec![path.to_string_lossy().into_owned()],
            preserved_paths: vec![],
            empty_artifacts: vec![],
            download_tasks: vec![],
        }
    }

    #[test]
    fn rejects_aliases_even_when_the_target_does_not_exist() {
        let root = tempfile::tempdir().unwrap();
        let home = root.path().join("home");
        std::fs::create_dir(&home).unwrap();
        let root_fd = open_directory(&home).unwrap();
        let link = home.join("alias");
        std::os::unix::fs::symlink(root.path(), &link).unwrap();

        let missing = test_plan(&home.join("absent/name"));
        let redirected = test_plan(&link.join("absent/name"));
        assert!(on_filesystem(&home, &root_fd, &missing));
        assert!(!on_filesystem(&home, &root_fd, &redirected));
        assert!(!on_filesystem(&home, &root_fd, &test_plan(&home)));
    }

    #[test]
    fn allows_a_final_symlink_only_when_cleanup_unlinks_the_whole_root() {
        let root = tempfile::tempdir().unwrap();
        let home = root.path().join("home");
        let link = home.join("replace");
        std::fs::create_dir(&home).unwrap();
        std::os::unix::fs::symlink(root.path(), &link).unwrap();
        let root_fd = open_directory(&home).unwrap();
        let mut plan = test_plan(&link);
        assert!(on_filesystem(&home, &root_fd, &plan));
        assert!(link.symlink_metadata().unwrap().is_symlink());

        plan.preserved_paths
            .push(link.join("keep").to_str().unwrap().into());
        assert!(!on_filesystem(&home, &root_fd, &plan));
        plan.preserved_paths.clear();
        plan.empty_artifacts
            .push(crate::plan::EmptyArtifactPreparation {
                label: "retained root".into(),
                mount_path: link.to_str().unwrap().into(),
            });
        assert!(!on_filesystem(&home, &root_fd, &plan));
    }
}
