use crate::files::{create_replacing, initial_mode};
use std::fs::{self, FileTimes, Permissions};
use std::io::{self, Read};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::PermissionsExt;
use std::path::{Component, Path};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tar::EntryType;

pub(super) fn legacy_directory(path: &Path, header: &tar::Header) -> bool {
    header.as_ustar().is_none() && path.as_os_str().as_bytes().ends_with(b"/")
}

pub(super) fn unpack<R: Read>(
    entry: &mut tar::Entry<'_, R>,
    relative: &Path,
    target: &Path,
) -> io::Result<()> {
    let kind = entry.header().entry_type();
    // tar treats other types (including contiguous and unknown members) as files.
    if matches!(
        kind,
        EntryType::Directory
            | EntryType::Link
            | EntryType::Symlink
            | EntryType::XGlobalHeader
            | EntryType::XHeader
            | EntryType::GNULongName
            | EntryType::GNULongLink
    ) || legacy_directory(relative, entry.header())
    {
        return entry.unpack_in(target).map(|_| ());
    }

    // Match tar's checked path assembly, including rejecting any parent
    // component and ignoring leading root and current-directory components.
    let mut path = target.to_path_buf();
    for part in relative.components() {
        match part {
            Component::ParentDir => return Ok(()),
            Component::Normal(name) => path.push(name),
            _ => {}
        }
    }
    if path == target {
        return Ok(());
    }
    let Some(parent) = path.parent() else {
        return Ok(());
    };
    // Stripping a leading root can yield a different parent than the outer
    // check inspected. Check the actual destination before creating parents.
    if relative.has_root() && !super::ancestors_within_target(&path, target) {
        return Err(io::Error::other("archive parent resolves outside target"));
    }
    fs::create_dir_all(parent)?;
    if !parent.canonicalize()?.starts_with(target) {
        return Err(io::Error::other("archive parent resolves outside target"));
    }

    if kind.is_gnu_sparse() {
        return unpack_sparse(entry, &path, parent);
    }
    let mode = entry.header().mode().map(|mode| mode & 0o777);
    let modified = entry.header().mtime();
    let size = entry.size();
    // Invalid mode metadata can still leave a partial file, with no access.
    let mut file = create_replacing(&path, mode.as_ref().copied().unwrap_or(0))?;
    if io::copy(entry, &mut file)? != size {
        return Err(io::Error::new(
            io::ErrorKind::UnexpectedEof,
            "failed to write entire tar file",
        ));
    }
    if let Ok(seconds) = modified {
        let modified = archive_time(seconds)?;
        file.set_times(
            FileTimes::new()
                .set_accessed(modified)
                .set_modified(modified),
        )?;
    }
    file.set_permissions(Permissions::from_mode(mode?))
}

fn archive_time(seconds: u64) -> io::Result<SystemTime> {
    // Match tar's epoch-zero normalization and conversion to signed seconds.
    let seconds = seconds.max(1) as i64;
    let duration = Duration::from_secs(seconds.unsigned_abs());
    let time = if seconds.is_negative() {
        UNIX_EPOCH.checked_sub(duration)
    } else {
        UNIX_EPOCH.checked_add(duration)
    };
    time.ok_or_else(|| io::Error::other("archive timestamp out of range"))
}

fn unpack_sparse<R: Read>(
    entry: &mut tar::Entry<'_, R>,
    path: &Path,
    parent: &Path,
) -> io::Result<()> {
    // tar's sparse writer owns the validated extent stream. Prevent access to
    // its output until tar or the error path below has applied the file mode.
    let stage = tempfile::Builder::new()
        .prefix(".guest-storage-")
        .permissions(Permissions::from_mode(0o700))
        .tempdir_in(parent)?;
    let stage_mode = fs::metadata(stage.path())?.permissions().mode();
    if stage_mode & 0o777 != 0o700 {
        fs::set_permissions(
            stage.path(),
            Permissions::from_mode((stage_mode & 0o2000) | 0o700),
        )?;
        if fs::metadata(stage.path())?.permissions().mode() & 0o777 != 0o700 {
            return Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "archive staging directory must be private",
            ));
        }
    }
    let staged = stage.path().join("file");
    let result = entry.unpack(&staged).map(|_| ());
    if result.is_err() {
        let metadata = match fs::metadata(&staged) {
            Ok(metadata) => metadata,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return result,
            Err(error) => return Err(error),
        };
        let mode = initial_mode(entry.header().mode().unwrap_or(0));
        fs::set_permissions(
            &staged,
            Permissions::from_mode(metadata.permissions().mode() & mode),
        )?;
    }
    fs::rename(&staged, path)?;
    result
}
