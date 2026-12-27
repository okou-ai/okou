//! Local changes shared by native hosts and Android's pinned local directories.
use super::{Error, Result};
use std::{
    fs, io,
    os::unix::fs::{MetadataExt, PermissionsExt},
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

/// Both paths must already be resolved under the backend's live grant.
pub fn rename_exclusive(source: &Path, destination: &Path) -> Result<()> {
    use rustix::fs::{CWD, RenameFlags, renameat_with};
    match renameat_with(CWD, source, CWD, destination, RenameFlags::NOREPLACE) {
        Ok(()) => Ok(()),
        Err(rustix::io::Errno::NOSYS | rustix::io::Errno::OPNOTSUPP) => Err(Error::Unsupported),
        Err(err) => Err(io::Error::from(err).into()),
    }
}

/// Preserve ordinary permissions, never setuid/setgid. Changing owners or
/// silently discarding access rules could make a private file readable.
fn preserve_access(target: &Path, stage: &Path, old: &fs::Metadata) -> Result<()> {
    let new = fs::symlink_metadata(stage)?;
    if !new.is_file()
        || old.uid() != new.uid()
        || old.gid() != new.gid()
        || old.permissions().readonly()
    {
        return Err(Error::PermissionDenied);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    for path in [target, stage] {
        use rustix::io::Errno;
        match rustix::fs::lgetxattr_query(path, "system.posix_acl_access") {
            Err(Errno::NODATA | Errno::OPNOTSUPP) => {}
            Ok(_) => return Err(Error::Unsupported),
            Err(err) => return Err(io::Error::from(err).into()),
        }
    }

    #[cfg(target_os = "macos")]
    {
        use std::{ffi::CString, os::unix::ffi::OsStrExt};
        let c_path = |p: &Path| {
            CString::new(p.as_os_str().as_bytes()).map_err(|_| Error::BadRequest("Invalid path"))
        };
        let from = c_path(target)?;
        let to = c_path(stage)?;
        // SAFETY: both terminated paths live for this call. No data or special
        // mode bits are copied. copyfile accepts a null state.
        if unsafe {
            libc::copyfile(
                from.as_ptr(),
                to.as_ptr(),
                std::ptr::null_mut(),
                libc::COPYFILE_ACL | libc::COPYFILE_NOFOLLOW,
            )
        } != 0
        {
            return Err(io::Error::last_os_error().into());
        }
    }
    let mode = old.mode() & 0o777;
    if new.mode() & 0o7777 != mode {
        fs::set_permissions(stage, fs::Permissions::from_mode(mode))?;
        if fs::symlink_metadata(stage)?.mode() & 0o7777 != mode {
            return Err(Error::Unsupported);
        }
    }
    Ok(())
}

pub fn publish(stage: &Path, target: &Path, overwrite: bool) -> Result<()> {
    if !overwrite {
        return rename_exclusive(stage, target);
    }
    match fs::symlink_metadata(target) {
        Ok(meta) if !meta.is_file() => Err(Error::BadRequest("Destination is not a regular file")),
        Ok(meta) => {
            preserve_access(target, stage, &meta)?;
            fs::rename(stage, target)?;
            Ok(())
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => rename_exclusive(stage, target),
        Err(err) => Err(err.into()),
    }
}
