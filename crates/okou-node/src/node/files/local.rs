//! Local changes shared by native hosts and Android's pinned local directories.
use super::{Conflict, Error, Result, WriteMode};
use rustix::fs::{
    AtFlags, CWD, FileType, Mode, RenameFlags, fchmod, fstat, renameat, renameat_with, statat,
};
use sha2::{Digest, Sha256};
use std::{
    fs, io,
    os::{
        fd::{AsFd, BorrowedFd},
        unix::fs::MetadataExt,
    },
    path::Path,
    sync::Mutex,
};

// Serialize the last version check and publication across competing PUTs.
// Uploading, syncing, and copying access rules stay outside the critical section.
static PUBLICATION: Mutex<()> = Mutex::new(());

/// Android supplies the same fields from Os.fstat on its open read descriptor.
#[derive(Clone, Copy, serde::Deserialize, PartialEq, Eq)]
pub struct FileVersion {
    dev: i64,
    ino: i64,
    pub(super) size: u64,
    pub(super) mtime: i64,
    pub(super) mtime_ns: i64,
    ctime: i64,
    ctime_ns: i64,
}

impl From<&fs::Metadata> for FileVersion {
    fn from(meta: &fs::Metadata) -> Self {
        Self {
            dev: meta.dev() as i64,
            ino: meta.ino() as i64,
            size: meta.len(),
            mtime: meta.mtime(),
            mtime_ns: meta.mtime_nsec(),
            ctime: meta.ctime(),
            ctime_ns: meta.ctime_nsec(),
        }
    }
}

impl From<&rustix::fs::Stat> for FileVersion {
    fn from(meta: &rustix::fs::Stat) -> Self {
        Self {
            dev: meta.st_dev as _,
            ino: meta.st_ino as _,
            size: meta.st_size as u64,
            mtime: meta.st_mtime,
            mtime_ns: meta.st_mtime_nsec as _,
            ctime: meta.st_ctime,
            ctime_ns: meta.st_ctime_nsec as _,
        }
    }
}

impl FileVersion {
    pub fn identity(&self) -> (i64, i64) {
        (self.dev, self.ino)
    }

    pub fn token(&self) -> String {
        let digest = Sha256::new()
            .chain_update(self.dev.to_le_bytes())
            .chain_update(self.ino.to_le_bytes())
            .chain_update(self.size.to_le_bytes())
            .chain_update(self.mtime.to_le_bytes())
            .chain_update(self.mtime_ns.to_le_bytes())
            .chain_update(self.ctime.to_le_bytes())
            .chain_update(self.ctime_ns.to_le_bytes())
            .finalize();
        hex::encode(digest)
    }
}

impl From<io::Error> for Error {
    fn from(err: io::Error) -> Self {
        match err.kind() {
            io::ErrorKind::NotFound => Self::NotFound("File does not exist"),
            io::ErrorKind::PermissionDenied | io::ErrorKind::ReadOnlyFilesystem => {
                Self::PermissionDenied
            }
            io::ErrorKind::AlreadyExists => Self::Conflict(Conflict::AlreadyExists),
            io::ErrorKind::DirectoryNotEmpty => Self::Conflict(Conflict::DirectoryNotEmpty),
            io::ErrorKind::CrossesDevices | io::ErrorKind::Unsupported => Self::Unsupported,
            io::ErrorKind::InvalidFilename | io::ErrorKind::InvalidInput => {
                Self::BadRequest("Invalid file name or move")
            }
            io::ErrorKind::NotADirectory => Self::NotDirectory,
            io::ErrorKind::IsADirectory => Self::IsDirectory,
            io::ErrorKind::StorageFull | io::ErrorKind::QuotaExceeded => Self::InsufficientSpace,
            _ => Self::Internal(err.to_string()),
        }
    }
}

impl From<rustix::io::Errno> for Error {
    fn from(err: rustix::io::Errno) -> Self {
        io::Error::from(err).into()
    }
}

pub(super) fn rename_exclusive_between(
    from_dir: BorrowedFd<'_>,
    source: &Path,
    to_dir: BorrowedFd<'_>,
    destination: &Path,
) -> Result<()> {
    match renameat_with(
        from_dir,
        source,
        to_dir,
        destination,
        RenameFlags::NOREPLACE,
    ) {
        Ok(()) => Ok(()),
        Err(rustix::io::Errno::NOSYS | rustix::io::Errno::OPNOTSUPP) => Err(Error::Unsupported),
        Err(err) => Err(io::Error::from(err).into()),
    }
}

pub(super) fn rename_exclusive(
    dir: BorrowedFd<'_>,
    source: &Path,
    destination: &Path,
) -> Result<()> {
    rename_exclusive_between(dir, source, dir, destination)
}

/// An existing user file is not an upload stage. Never chmod it or transfer an
/// ACL to it in preparation for a move which could still fail.
pub fn rename(source: &Path, destination: &Path, overwrite: bool) -> Result<()> {
    let from = fs::symlink_metadata(source)?;
    if !overwrite {
        if !from.is_dir() && !from.is_file() && !from.is_symlink() {
            return Err(Error::Unsupported);
        }
        return rename_exclusive(CWD, source, destination);
    }
    if from.is_dir() {
        return Err(Error::IsDirectory);
    }
    if !from.is_file() {
        return Err(Error::BadRequest(
            "Only a regular file can replace another file",
        ));
    }
    let to = match fs::symlink_metadata(destination) {
        Ok(meta) => meta,
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            return rename_exclusive(CWD, source, destination);
        }
        Err(e) => return Err(e.into()),
    };
    if !to.is_file() || (from.dev(), from.ino()) == (to.dev(), to.ino()) {
        return Err(Error::Conflict(Conflict::InvalidReplacement));
    }
    if from.dev() != to.dev() {
        return Err(Error::Unsupported);
    }
    if from.uid() != to.uid() || from.gid() != to.gid() || to.permissions().readonly() {
        return Err(Error::PermissionDenied);
    }
    if from.mode() != to.mode() {
        return Err(Error::Conflict(Conflict::InvalidReplacement));
    }
    for path in [source, destination] {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        require_no_acl(rustix::fs::lgetxattr_query(path, "system.posix_acl_access"))?;
        #[cfg(target_os = "macos")]
        {
            use std::os::unix::ffi::OsStrExt;
            let name = std::ffi::CString::new(path.as_os_str().as_bytes())
                .map_err(|_| Error::BadRequest("Invalid path"))?;
            // SAFETY: CHECK only queries the null-terminated source. No destination is used.
            let result = unsafe {
                libc::copyfile(
                    name.as_ptr(),
                    std::ptr::null(),
                    std::ptr::null_mut(),
                    libc::COPYFILE_ACL | libc::COPYFILE_CHECK | libc::COPYFILE_NOFOLLOW_SRC,
                )
            };
            if result < 0 {
                return Err(io::Error::last_os_error().into());
            }
            if result != 0 {
                return Err(Error::Unsupported);
            }
        }
    }
    let _guard = PUBLICATION.lock().unwrap_or_else(|err| err.into_inner());
    fs::rename(source, destination)?;
    Ok(())
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn require_no_acl(acl: rustix::io::Result<usize>) -> Result<()> {
    use rustix::io::Errno;
    match acl {
        Err(Errno::NODATA | Errno::OPNOTSUPP) => Ok(()),
        Ok(_) => Err(Error::Unsupported),
        Err(err) => Err(io::Error::from(err).into()),
    }
}

fn check_stage_and_owner(
    stage: BorrowedFd<'_>,
    old: &rustix::fs::Stat,
) -> Result<rustix::fs::Stat> {
    let new = fstat(stage).map_err(io::Error::from)?;
    if FileType::from_raw_mode(new.st_mode) != FileType::RegularFile
        || old.st_uid != new.st_uid
        || old.st_gid != new.st_gid
        || (old.st_mode & 0o222) == 0
    {
        return Err(Error::PermissionDenied);
    }
    Ok(new)
}

fn apply_preserved_mode(
    stage: BorrowedFd<'_>,
    new: &rustix::fs::Stat,
    old: &rustix::fs::Stat,
) -> Result<()> {
    let mode = Mode::from_raw_mode(old.st_mode & 0o777);
    if Mode::from_raw_mode(new.st_mode) != mode {
        fchmod(stage, mode).map_err(io::Error::from)?;
        let updated = fstat(stage).map_err(io::Error::from)?;
        if Mode::from_raw_mode(updated.st_mode) != mode {
            return Err(Error::Unsupported);
        }
    }
    Ok(())
}

#[cfg(target_os = "macos")]
fn has_no_acl(file: BorrowedFd<'_>) -> bool {
    use std::os::fd::AsRawFd;

    let mut attrs = libc::attrlist {
        bitmapcount: libc::ATTR_BIT_MAP_COUNT,
        reserved: 0,
        commonattr: libc::ATTR_CMN_EXTENDED_SECURITY,
        volattr: 0,
        dirattr: 0,
        fileattr: 0,
        forkattr: 0,
    };
    // getattrlist returns a byte count followed by an attrreference_t
    // (offset, length). Request the full size so truncation cannot look empty.
    let mut reply = [0_u32; 3];
    let size = std::mem::size_of_val(&reply);
    // SAFETY: the descriptor is borrowed and both pointers cover the supplied sizes.
    let result = unsafe {
        libc::fgetattrlist(
            file.as_raw_fd(),
            (&raw mut attrs).cast(),
            reply.as_mut_ptr().cast(),
            size,
            libc::FSOPT_REPORT_FULLSIZE,
        )
    };
    let [reported, _, length] = reply;
    result == 0 && reported as usize == size && length == 0
}

/// Preserve ordinary permissions, never setuid/setgid. Changing owners or
/// silently discarding access rules could make a private file readable.
fn preserve_access(target: &Path, stage: BorrowedFd<'_>, old: &rustix::fs::Stat) -> Result<()> {
    let new = check_stage_and_owner(stage, old)?;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    for acl in [
        rustix::fs::lgetxattr_query(target, "system.posix_acl_access"),
        rustix::fs::fgetxattr_query(stage, "system.posix_acl_access"),
    ] {
        require_no_acl(acl)?;
    }

    #[cfg(target_os = "macos")]
    {
        use std::os::{fd::AsRawFd, unix::fs::OpenOptionsExt};
        let from = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(target)?;
        // COPYFILE_ACL also considers inherited entries on the stage. Leave
        // either ACL and any inconclusive query to the original descriptor copy.
        if has_no_acl(from.as_fd()) && has_no_acl(stage) {
            return apply_preserved_mode(stage, &new, old);
        }
        // SAFETY: both descriptors live for this call. fcopyfile accepts a null
        // state and COPYFILE_ACL copies neither data nor special mode bits.
        if unsafe {
            libc::fcopyfile(
                from.as_raw_fd(),
                stage.as_raw_fd(),
                std::ptr::null_mut(),
                libc::COPYFILE_ACL,
            )
        } != 0
        {
            return Err(io::Error::last_os_error().into());
        }
    }
    apply_preserved_mode(stage, &new, old)
}

/// Apply access preservation against the inspected destination before `fsync()`
/// on Linux tree overwrites so `fchmod` is flushed in the same journal commit.
/// Final publication still rechecks the full `FileVersion` (including `ctime`)
/// under `PUBLICATION`.
#[cfg(target_os = "linux")]
pub(super) fn preserve_access_for_tree(
    target: &Path,
    stage: BorrowedFd<'_>,
    old: &rustix::fs::Stat,
) -> Result<()> {
    let new = check_stage_and_owner(stage, old)?;
    match rustix::fs::lgetxattr_query(target, "system.posix_acl_access") {
        Err(rustix::io::Errno::NOENT) => {
            return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
        }
        other => require_no_acl(other)?,
    }
    require_no_acl(rustix::fs::fgetxattr_query(
        stage,
        "system.posix_acl_access",
    ))?;
    apply_preserved_mode(stage, &new, old)
}

enum PublishTarget<'a> {
    Create,
    Replace,
    IfToken(&'a str),
    #[cfg(not(target_os = "android"))]
    IfVersion(&'a FileVersion),
}

fn publish_entry(
    directory: Option<BorrowedFd<'_>>,
    source: &Path,
    file: &fs::File,
    target: &Path,
    mode: PublishTarget<'_>,
) -> Result<()> {
    let (dir, destination) = match directory {
        Some(dir) => {
            let name = target
                .file_name()
                .ok_or(Error::BadRequest("Expected a file name"))?;
            (dir, Path::new(name))
        }
        None => (CWD, target),
    };
    if matches!(mode, PublishTarget::Create) {
        rename_exclusive(dir, source, destination)?;
        return Ok(());
    }
    let meta = match statat(dir, destination, AtFlags::SYMLINK_NOFOLLOW) {
        Ok(meta) => match FileType::from_raw_mode(meta.st_mode) {
            FileType::Directory => return Err(Error::IsDirectory),
            FileType::RegularFile => meta,
            _ => return Err(Error::BadRequest("Destination is not a regular file")),
        },
        Err(rustix::io::Errno::NOENT) => match mode {
            PublishTarget::IfToken(_) => {
                return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
            }
            #[cfg(not(target_os = "android"))]
            PublishTarget::IfVersion(_) => {
                return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
            }
            PublishTarget::Replace | PublishTarget::Create => {
                rename_exclusive(dir, source, destination)?;
                return Ok(());
            }
        },
        Err(err) => return Err(err.into()),
    };
    preserve_access(target, file.as_fd(), &meta)?;
    let _guard = PUBLICATION.lock().unwrap_or_else(|err| err.into_inner());
    match mode {
        PublishTarget::IfToken(expected) => {
            match statat(dir, destination, AtFlags::SYMLINK_NOFOLLOW) {
                Ok(current)
                    if FileType::from_raw_mode(current.st_mode) == FileType::RegularFile
                        && FileVersion::from(&current).token() == expected => {}
                Err(e) if e != rustix::io::Errno::NOENT => return Err(e.into()),
                _ => return Err(Error::PreconditionFailed(Conflict::VersionMismatch)),
            }
        }
        #[cfg(not(target_os = "android"))]
        PublishTarget::IfVersion(expected) => {
            match statat(dir, destination, AtFlags::SYMLINK_NOFOLLOW) {
                Ok(current)
                    if FileType::from_raw_mode(current.st_mode) == FileType::RegularFile
                        && &FileVersion::from(&current) == expected => {}
                Err(e) if e != rustix::io::Errno::NOENT => return Err(e.into()),
                _ => return Err(Error::PreconditionFailed(Conflict::VersionMismatch)),
            }
        }
        PublishTarget::Replace | PublishTarget::Create => {}
    }
    renameat(dir, source, dir, destination)?;
    Ok(())
}

/// Both paths must already be resolved under the backend's live grant.
pub fn publish(source: &Path, target: &Path, mode: WriteMode) -> Result<Option<String>> {
    use rustix::fs::{OFlags, openat};
    let flags = OFlags::WRONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK;
    let file = fs::File::from(openat(CWD, source, flags, Mode::empty())?);
    publish_in(None, source, &file, target, mode)
}

/// Native uploads keep both handles open and pass a relative staging name.
/// The full target path stays available for the existing file's access rules.
pub(super) fn publish_in(
    directory: Option<BorrowedFd<'_>>,
    source: &Path,
    file: &fs::File,
    target: &Path,
    mode: WriteMode,
) -> Result<Option<String>> {
    let publish_mode = match &mode {
        WriteMode::Create => PublishTarget::Create,
        WriteMode::Replace => PublishTarget::Replace,
        WriteMode::IfVersion(expected) => PublishTarget::IfToken(expected),
    };
    publish_entry(directory, source, file, target, publish_mode)?;
    // Rename changes ctime. Always sample the published handle afterwards,
    // even if a competing writer has already taken over the destination name.
    Ok(file
        .metadata()
        .ok()
        .map(|meta| FileVersion::from(&meta).token()))
}

/// Tree publication compares the pinned destination's `FileVersion` directly
/// and skips post-rename version hashing when callers do not return an ETag.
#[cfg(not(target_os = "android"))]
pub(super) fn publish_tree(
    directory: BorrowedFd<'_>,
    source: &Path,
    file: &fs::File,
    target: &Path,
    existing: Option<&FileVersion>,
) -> Result<()> {
    let publish_mode = match existing {
        None => PublishTarget::Create,
        Some(expected) => PublishTarget::IfVersion(expected),
    };
    publish_entry(Some(directory), source, file, target, publish_mode)
}

/// Publish a Linux tree overwrite whose stage has already had
/// `preserve_access_for_tree` applied and synced before publication.
#[cfg(target_os = "linux")]
pub(super) fn publish_tree_prepared(
    directory: BorrowedFd<'_>,
    source: &Path,
    target: &Path,
    expected: &FileVersion,
) -> Result<()> {
    let name = target
        .file_name()
        .ok_or(Error::BadRequest("Expected a file name"))?;
    let destination = Path::new(name);
    let _guard = PUBLICATION.lock().unwrap_or_else(|err| err.into_inner());
    match statat(directory, destination, AtFlags::SYMLINK_NOFOLLOW) {
        Ok(current)
            if FileType::from_raw_mode(current.st_mode) == FileType::RegularFile
                && &FileVersion::from(&current) == expected => {}
        Err(e) if e != rustix::io::Errno::NOENT => return Err(e.into()),
        _ => return Err(Error::PreconditionFailed(Conflict::VersionMismatch)),
    }
    renameat(directory, source, directory, destination)?;
    Ok(())
}

/// Update `mtime` in place on an existing non-hardlinked regular file once its
/// bytes have been verified unchanged, preserving destination mode, owner, and ACLs.
pub(super) fn update_tree_mtime(
    directory: BorrowedFd<'_>,
    leaf: &Path,
    expected: &FileVersion,
    modified: std::time::SystemTime,
) -> Result<()> {
    use rustix::fs::{OFlags, openat};
    // Open, verify, and update under PUBLICATION; drop the guard before closing the fd.
    let file = {
        let _guard = PUBLICATION.lock().unwrap_or_else(|err| err.into_inner());
        let file = match openat(
            directory,
            leaf,
            OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
            Mode::empty(),
        ) {
            Ok(fd) => fs::File::from(fd),
            Err(rustix::io::Errno::NOENT | rustix::io::Errno::LOOP) => {
                return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
            }
            Err(err) => return Err(err.into()),
        };
        let current = fstat(&file).map_err(io::Error::from)?;
        if FileType::from_raw_mode(current.st_mode) != FileType::RegularFile
            || &FileVersion::from(&current) != expected
            || current.st_nlink != 1
        {
            return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
        }
        if (current.st_mode & 0o222) == 0 {
            return Err(Error::PermissionDenied);
        }
        file.set_modified(modified)?;
        file
    };
    drop(file);
    Ok(())
}

#[cfg(all(test, target_os = "macos"))]
#[test]
fn overwrite_preserves_mode_and_acl_entries() {
    use std::{os::unix::fs::PermissionsExt, process::Command};

    let dir = tempfile::tempdir().unwrap();
    let target = dir.path().join("target");
    let stage = dir.path().join("stage");
    let entries = || {
        let output = Command::new("/bin/ls")
            .arg("-led")
            .arg(&target)
            .output()
            .unwrap();
        assert!(output.status.success());
        String::from_utf8(output.stdout)
            .unwrap()
            .lines()
            .skip(1)
            .collect::<Vec<_>>()
            .join("\n")
    };
    fs::write(&target, b"initial").unwrap();
    fs::set_permissions(&target, fs::Permissions::from_mode(0o750)).unwrap();
    for with_acl in [false, true] {
        if with_acl {
            for entry in ["everyone deny execute", "everyone allow readattr"] {
                assert!(
                    Command::new("/bin/chmod")
                        .args(["+a", entry])
                        .arg(&target)
                        .status()
                        .unwrap()
                        .success()
                );
            }
        }
        let before = entries();
        assert_eq!(!before.is_empty(), with_acl);
        assert_eq!(
            has_no_acl(fs::File::open(&target).unwrap().as_fd()),
            !with_acl
        );
        let data = if with_acl { b"second" } else { b"first!" };
        fs::write(&stage, data).unwrap();
        publish(&stage, &target, WriteMode::Replace).unwrap();
        assert_eq!(fs::read(&target).unwrap(), data);
        assert_eq!(target.metadata().unwrap().mode() & 0o777, 0o750);
        assert_eq!(entries(), before);
    }
}
