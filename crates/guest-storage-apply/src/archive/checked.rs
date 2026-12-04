use crate::files::{create_replacing, initial_mode, remove_existing};
#[cfg(target_os = "linux")]
use std::fs::OpenOptions;
use std::fs::{self, FileTimes, Permissions};
use std::io::{self, Read};
#[cfg(target_os = "linux")]
use std::os::fd::AsRawFd;
use std::os::unix::ffi::OsStrExt;
#[cfg(target_os = "linux")]
use std::os::unix::fs::OpenOptionsExt;
use std::os::unix::fs::PermissionsExt;
use std::path::{Component, Path};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tar::EntryType;

pub(super) fn legacy_directory(path: &Path, header: &tar::Header) -> bool {
    header.as_ustar().is_none() && path.as_os_str().as_bytes().ends_with(b"/")
}

pub(super) enum UnpackError {
    Io(io::Error),
    ArchiveMetadata(io::Error),
}

impl From<io::Error> for UnpackError {
    fn from(error: io::Error) -> Self {
        Self::Io(error)
    }
}

pub(super) fn unpack<R: Read>(
    entry: &mut tar::Entry<'_, R>,
    relative: &Path,
    target: &Path,
) -> Result<(), UnpackError> {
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
        return entry.unpack_in(target).map(|_| ()).map_err(UnpackError::Io);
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
        return Err(io::Error::other("archive parent resolves outside target").into());
    }
    fs::create_dir_all(parent)?;
    if !parent.canonicalize()?.starts_with(target) {
        return Err(io::Error::other("archive parent resolves outside target").into());
    }

    if kind.is_gnu_sparse() {
        return unpack_sparse(entry, &path, parent).map_err(UnpackError::Io);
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
        )
        .into());
    }
    if let Ok(seconds) = modified {
        let modified = archive_time(seconds).map_err(UnpackError::ArchiveMetadata)?;
        file.set_times(
            FileTimes::new()
                .set_accessed(modified)
                .set_modified(modified),
        )?;
    }
    let mode = mode.map_err(UnpackError::ArchiveMetadata)?;
    file.set_permissions(Permissions::from_mode(mode))
        .map_err(UnpackError::Io)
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
    const STAGE_PREFIX: &str = ".guest-storage-";
    const RANDOM_BYTES: usize = 6;
    const STAGED_LEAF: &str = "file";

    // The scratch name must not reduce the maximum supported output path.
    // Keep this descriptor until the temporary directory has been cleaned up.
    #[cfg(target_os = "linux")]
    let parent_descriptor =
        if parent.as_os_str().len() + STAGE_PREFIX.len() + RANDOM_BYTES + STAGED_LEAF.len() + 2
            >= libc::PATH_MAX as usize
        {
            Some(
                OpenOptions::new()
                    .read(true)
                    .custom_flags(libc::O_PATH | libc::O_DIRECTORY)
                    .open(parent)?,
            )
        } else {
            None
        };
    #[cfg(target_os = "linux")]
    let short_parent = parent_descriptor
        .as_ref()
        .map(|directory| format!("/proc/self/fd/{}", directory.as_raw_fd()));
    #[cfg(target_os = "linux")]
    let parent = short_parent.as_deref().map_or(parent, Path::new);

    // tar's sparse writer owns the validated extent stream. Prevent access to
    // its output until tar or the error path below has applied the file mode.
    let stage = tempfile::Builder::new()
        .prefix(STAGE_PREFIX)
        .rand_bytes(RANDOM_BYTES)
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
    // Keep existing directory conflicts and unlink errors ahead of payload IO.
    remove_existing(path)?;
    let staged = stage.path().join(STAGED_LEAF);
    let result = entry.unpack(&staged).map(|_| ());
    if result.is_err() {
        let metadata = match fs::metadata(&staged) {
            Ok(metadata) => metadata,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return result,
            Err(error) => return Err(error),
        };
        let mode = initial_mode(entry.header().mode().unwrap_or(0));
        let permissions = metadata.permissions().mode() & 0o777;
        if permissions & !mode != 0 {
            fs::set_permissions(&staged, Permissions::from_mode(permissions & mode))?;
        }
    }
    fs::rename(&staged, path)?;
    result
}
