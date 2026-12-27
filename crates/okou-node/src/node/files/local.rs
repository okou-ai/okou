//! Local changes shared by native hosts and Android's pinned local directories.
use super::{Error, Result};
use rustix::fs::{CWD, FileType, Mode, RenameFlags, fchmod, fstat, renameat, renameat_with};
use std::{
    fs, io,
    os::{
        fd::{AsFd, BorrowedFd},
        unix::fs::MetadataExt,
    },
    path::Path,
};

impl From<io::Error> for Error {
    fn from(err: io::Error) -> Self {
        match err.kind() {
            io::ErrorKind::NotFound => Self::NotFound("File does not exist"),
            io::ErrorKind::PermissionDenied | io::ErrorKind::ReadOnlyFilesystem => {
                Self::PermissionDenied
            }
            io::ErrorKind::AlreadyExists | io::ErrorKind::DirectoryNotEmpty => {
                Self::Conflict("Destination exists or directory is not empty")
            }
            io::ErrorKind::CrossesDevices | io::ErrorKind::Unsupported => Self::Unsupported,
            io::ErrorKind::InvalidFilename | io::ErrorKind::InvalidInput => {
                Self::BadRequest("Invalid file name or move")
            }
            io::ErrorKind::NotADirectory | io::ErrorKind::IsADirectory => {
                Self::BadRequest("Unexpected file type")
            }
            _ => Self::Internal(err.to_string()),
        }
    }
}

fn rename_exclusive(dir: BorrowedFd<'_>, source: &Path, destination: &Path) -> Result<()> {
    match renameat_with(dir, source, dir, destination, RenameFlags::NOREPLACE) {
        Ok(()) => Ok(()),
        Err(rustix::io::Errno::NOSYS | rustix::io::Errno::OPNOTSUPP) => Err(Error::Unsupported),
        Err(err) => Err(io::Error::from(err).into()),
    }
}

/// Preserve ordinary permissions, never setuid/setgid. Changing owners or
/// silently discarding access rules could make a private file readable.
fn preserve_access(target: &Path, stage: BorrowedFd<'_>, old: &fs::Metadata) -> Result<()> {
    let new = fstat(stage).map_err(io::Error::from)?;
    if FileType::from_raw_mode(new.st_mode) != FileType::RegularFile
        || old.uid() != new.st_uid
        || old.gid() != new.st_gid
        || old.permissions().readonly()
    {
        return Err(Error::PermissionDenied);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    for acl in [
        rustix::fs::lgetxattr_query(target, "system.posix_acl_access"),
        rustix::fs::fgetxattr_query(stage, "system.posix_acl_access"),
    ] {
        use rustix::io::Errno;
        match acl {
            Err(Errno::NODATA | Errno::OPNOTSUPP) => {}
            Ok(_) => return Err(Error::Unsupported),
            Err(err) => return Err(io::Error::from(err).into()),
        }
    }

    #[cfg(target_os = "macos")]
    {
        use std::os::{fd::AsRawFd, unix::fs::OpenOptionsExt};
        let from = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(target)?;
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
    let mode = Mode::from_raw_mode((old.mode() & 0o777) as _);
    if Mode::from_raw_mode(new.st_mode) != mode {
        fchmod(stage, mode).map_err(io::Error::from)?;
        let updated = fstat(stage).map_err(io::Error::from)?;
        if Mode::from_raw_mode(updated.st_mode) != mode {
            return Err(Error::Unsupported);
        }
    }
    Ok(())
}

/// Both paths must already be resolved under the backend's live grant.
pub fn publish(source: &Path, target: &Path, overwrite: bool) -> Result<()> {
    publish_in(None, source, target, overwrite)
}

pub(super) struct PinnedStage<'a> {
    pub directory: BorrowedFd<'a>,
    pub file: BorrowedFd<'a>,
}

/// Native uploads keep both handles open and pass a relative staging name.
/// The full target path stays available for the existing file's access rules.
pub(super) fn publish_in(
    pinned: Option<PinnedStage<'_>>,
    source: &Path,
    target: &Path,
    overwrite: bool,
) -> Result<()> {
    use rustix::fs::{OFlags, openat};
    let (dir, destination) = match &pinned {
        Some(stage) => {
            let name = target
                .file_name()
                .ok_or(Error::BadRequest("Expected a file name"))?;
            (stage.directory, Path::new(name))
        }
        None => (CWD, target),
    };
    if !overwrite {
        return rename_exclusive(dir, source, destination);
    }
    match fs::symlink_metadata(target) {
        Ok(meta) if !meta.is_file() => Err(Error::BadRequest("Destination is not a regular file")),
        Ok(meta) => {
            let opened;
            let file = match pinned {
                Some(stage) => stage.file,
                None => {
                    let flags =
                        OFlags::WRONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK;
                    opened = openat(dir, source, flags, Mode::empty()).map_err(io::Error::from)?;
                    opened.as_fd()
                }
            };
            preserve_access(target, file, &meta)?;
            renameat(dir, source, dir, destination).map_err(io::Error::from)?;
            Ok(())
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            rename_exclusive(dir, source, destination)
        }
        Err(err) => Err(err.into()),
    }
}
