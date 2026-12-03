//! Ensure a reused Home cannot alias the archive staging directory.

#[cfg(target_os = "linux")]
pub(super) fn on_home_filesystem<'a>(paths: impl Iterator<Item = &'a str>) -> bool {
    use guest_contracts::storage_files::STAGED_ARCHIVE_DIR;
    use std::path::Path;

    let home = Path::new("/home/user");
    // The runner ordinarily creates the staging directory under /tmp. A
    // redirected staging directory could have reached a replacement target.
    stage_is_separate(home, Path::new(STAGED_ARCHIVE_DIR))
        && on_filesystem(home, paths.map(Path::new))
}

#[cfg(not(target_os = "linux"))]
pub(super) fn on_home_filesystem<'a>(_paths: impl Iterator<Item = &'a str>) -> bool {
    false
}

#[cfg(target_os = "linux")]
fn on_filesystem<'a>(
    home: &std::path::Path,
    paths: impl Iterator<Item = &'a std::path::Path>,
) -> bool {
    use rustix::fs::{CWD, Mode, OFlags, ResolveFlags, openat2};
    use rustix::io::Errno;
    use std::os::unix::ffi::OsStrExt;
    use std::path::Component;
    use std::path::Path;

    let Ok(root) = openat2(
        CWD,
        home,
        OFlags::PATH | OFlags::DIRECTORY | OFlags::CLOEXEC,
        Mode::empty(),
        ResolveFlags::NO_SYMLINKS,
    ) else {
        return false;
    };
    let mut checked = std::collections::HashSet::new();
    for path in paths {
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
            match openat2(
                &root,
                ancestor,
                OFlags::PATH | OFlags::CLOEXEC,
                Mode::empty(),
                ResolveFlags::BENEATH | ResolveFlags::NO_SYMLINKS | ResolveFlags::NO_XDEV,
            ) {
                Ok(_) => break,
                Err(Errno::NOENT) => continue,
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
fn stage_is_separate(home: &std::path::Path, stage: &std::path::Path) -> bool {
    use rustix::fs::{CWD, Mode, OFlags, ResolveFlags, fstat, openat2};
    use rustix::io::Errno;

    let Some(parent) = stage.parent() else {
        return false;
    };
    let flags = OFlags::PATH | OFlags::DIRECTORY | OFlags::CLOEXEC;
    let resolve = ResolveFlags::NO_SYMLINKS;
    let Ok(home) = openat2(CWD, home, flags, Mode::empty(), resolve).and_then(|fd| fstat(&fd))
    else {
        return false;
    };
    let stage_dev = match openat2(CWD, stage, flags, Mode::empty(), resolve) {
        Ok(fd) => fstat(&fd),
        Err(Errno::NOENT) => {
            openat2(CWD, parent, flags, Mode::empty(), resolve).and_then(|fd| fstat(&fd))
        }
        Err(_) => return false,
    };
    stage_dev.is_ok_and(|stage| stage.st_dev != home.st_dev)
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;

    #[test]
    fn rejects_aliases_even_when_the_target_does_not_exist() {
        let root = tempfile::tempdir().unwrap();
        let home = root.path().join("home");
        std::fs::create_dir(&home).unwrap();
        let link = home.join("alias");
        std::os::unix::fs::symlink(root.path(), &link).unwrap();

        assert!(on_filesystem(
            &home,
            [home.join("absent/name").as_path()].into_iter()
        ));
        assert!(!on_filesystem(
            &home,
            [link.join("absent/name").as_path()].into_iter()
        ));
        assert!(!on_filesystem(&home, [home.as_path()].into_iter()));
    }
}
