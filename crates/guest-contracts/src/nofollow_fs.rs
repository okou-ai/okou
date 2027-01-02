//! Linux fd-based no-follow filesystem primitives.
//!
//! This module owns the low-level invariant for opening directory trees
//! without following symlinks: root directories are opened with
//! `O_NOFOLLOW`, children are opened relative to their parent fd with
//! `openat`, and standard-library directory reads are anchored through
//! `/proc/self/fd/{fd}`.
//!
//! Recursive removal copies one bounded `getdents64` chunk at a time from the
//! live directory descriptor. A continuing cursor avoids rescanning removed
//! slots, and full passes restart from offset zero until one removes nothing.
//! Optional reclamation can stop cooperatively between filesystem operations;
//! it retains immediate-child progress on error and leaves unfinished directories
//! linked. Mandatory cleanup retains its complete-or-error behavior.
//! Callers still own business error handling. This module owns the no-follow
//! filesystem primitives and bounded recursive removal needed by those callers.

use std::ffi::{CString, OsStr, OsString};
use std::fs::{self, File, OpenOptions};
use std::io;
use std::mem::MaybeUninit;
use std::os::fd::AsRawFd;
use std::os::unix::ffi::{OsStrExt, OsStringExt};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};

use rustix::fs::{AtFlags, RawDir, SeekFrom, StatxFlags};

const REMOVE_RAW_DIR_BUFFER_BYTES: usize = 4 * 1024;
const REMOVE_ENTRY_CHUNK_MAX_NAMES: usize = 256;
const REMOVE_ENTRY_CHUNK_MAX_NAME_BYTES: usize = REMOVE_RAW_DIR_BUFFER_BYTES;
const REMOVE_DIRECTORY_MAX_DEPTH: usize = 256;

/// Device, inode, and Linux mount identity for a pinned open descriptor.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FileIdentity {
    device: (u32, u32),
    inode: u64,
    mount_id: u64,
}

impl FileIdentity {
    /// Reject any filesystem or mount boundary crossing relative to `expected`.
    pub fn ensure_same_mount(self, expected: Self) -> io::Result<()> {
        if self.device == expected.device && self.mount_id == expected.mount_id {
            Ok(())
        } else {
            Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "refusing to cross a mount or filesystem boundary during cleanup",
            ))
        }
    }
}

/// Pinned directory descriptor opened with `O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC`.
pub struct Dir(File);

/// Result of a cooperative recursive removal pass.
pub struct RemovalOutcome {
    /// Count of immediate entries removed before completion or error.
    pub removed_entries: u64,
    /// First fatal error encountered, if any.
    pub error: Option<io::Error>,
}

struct RemovalPolicy<'a> {
    filesystem: FileIdentity,
    protected: &'a [FileIdentity],
}

impl Dir {
    /// Open `path` directly as a directory without following a final symlink.
    pub fn open(path: &Path) -> io::Result<Self> {
        OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(path)
            .map(Self)
    }

    /// Iterate directory entries through `/proc/self/fd/{fd}` anchored on this descriptor.
    pub fn read_dir(&self) -> io::Result<fs::ReadDir> {
        fs::read_dir(proc_fd_path(&self.0))
    }

    /// Duplicate the underlying pinned directory descriptor.
    pub fn try_clone(&self) -> io::Result<Self> {
        self.0.try_clone().map(Self)
    }

    /// Traverse an absolute path component-by-component without following symlinks.
    pub fn open_absolute(path: &Path) -> io::Result<Self> {
        if !path.is_absolute() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "directory path must be absolute",
            ));
        }

        let mut current = Self::open(Path::new("/"))?;
        for component in path.components() {
            match component {
                std::path::Component::RootDir => {}
                std::path::Component::Normal(name) => {
                    current = current.open_child_dir(name)?;
                }
                std::path::Component::CurDir
                | std::path::Component::ParentDir
                | std::path::Component::Prefix(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidInput,
                        "directory path must contain only normal components",
                    ));
                }
            }
        }
        Ok(current)
    }

    /// Query device, inode, and mount identity for this directory descriptor.
    pub fn identity(&self) -> io::Result<FileIdentity> {
        file_identity(&self.0)
    }

    /// Query user-available bytes and inodes on the filesystem backing this descriptor.
    pub fn available_capacity(&self) -> io::Result<(u64, u64)> {
        let stats = rustix::fs::fstatvfs(&self.0)?;
        Ok((
            stats.f_bavail.saturating_mul(stats.f_frsize),
            stats.f_favail,
        ))
    }

    /// Check the pinned filesystem is tmpfs and measure its allocated bytes.
    pub fn tmpfs_used_bytes(&self) -> io::Result<u64> {
        let stats = rustix::fs::fstatfs(&self.0)?;
        if stats.f_type != libc::TMPFS_MAGIC {
            return Err(io::Error::other("expected a tmpfs mount"));
        }
        Ok(stats
            .f_blocks
            .saturating_sub(stats.f_bfree)
            .saturating_mul(stats.f_bsize as u64))
    }

    /// Open a direct child directory without following symlinks.
    pub fn open_child_dir(&self, name: &OsStr) -> io::Result<Self> {
        open_child(
            &self.0,
            name,
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
        .map(Self)
    }

    /// Open a direct child file read-only without following symlinks or blocking on FIFOs.
    pub fn open_child_file(&self, name: &OsStr) -> io::Result<File> {
        open_child(
            &self.0,
            name,
            libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK,
        )
    }

    /// Create or open a direct child directory with mode `0700` without following symlinks.
    pub fn create_child_dir(&self, name: &OsStr) -> io::Result<Self> {
        let child = child_name_c_string(name)?;
        match rustix::fs::mkdirat(&self.0, child.as_c_str(), rustix::fs::Mode::RWXU) {
            Ok(()) | Err(rustix::io::Errno::EXIST) => self.open_child_dir(name),
            Err(error) => Err(error.into()),
        }
    }

    /// Atomically publish a private staged file under this pinned parent, without replacement.
    pub(crate) fn install_child_file(&self, staged: &Path, name: &OsStr) -> io::Result<()> {
        rustix::fs::renameat_with(
            rustix::fs::CWD,
            staged,
            &self.0,
            child_name_c_string(name)?.as_c_str(),
            rustix::fs::RenameFlags::NOREPLACE,
        )?;
        Ok(())
    }

    /// Create a fresh regular file without following or truncating an existing leaf.
    pub fn create_child_file(&self, name: &OsStr) -> io::Result<File> {
        use rustix::fs::{Mode, OFlags, openat};

        let name = child_name_c_string(name)?;
        openat(
            &self.0,
            name.as_c_str(),
            OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC,
            Mode::RUSR | Mode::WUSR,
        )
        .map(File::from)
        .map_err(Into::into)
    }

    /// Stream into a private sibling, then replace the leaf under the same pinned parent.
    pub(crate) fn replace_child_file(
        &self,
        name: &OsStr,
        write: impl FnOnce(&mut File) -> io::Result<()>,
    ) -> io::Result<()> {
        child_name_c_string(name)?;
        let parent = proc_fd_path(&self.0);
        let mut staged = tempfile::NamedTempFile::new_in(&parent)?;
        write(staged.as_file_mut())?;
        staged.persist(parent.join(name)).map_err(|e| e.error)?;
        Ok(())
    }

    /// Create or verify a direct child symlink relative to this pinned directory.
    pub fn ensure_symlink(&self, name: &OsStr, target: &Path) -> io::Result<()> {
        let path = proc_fd_path(&self.0).join(name);
        match std::os::unix::fs::symlink(target, &path) {
            Err(e)
                if e.kind() == io::ErrorKind::AlreadyExists && fs::read_link(path)? == target =>
            {
                Ok(())
            }
            result => result,
        }
    }

    /// Unlink a direct non-directory child relative to this pinned directory.
    pub fn unlink_child_file(&self, name: &OsStr) -> io::Result<()> {
        unlink_child(&self.0, name, AtFlags::empty())
    }

    /// Remove one direct child (recursively if a directory, or unlink if a file
    /// or symlink) without following symlinks or crossing mount boundaries.
    /// Missing entries return `Ok(false)`.
    pub fn remove_child_entry_if_present(
        &self,
        name: &OsStr,
        filesystem: FileIdentity,
    ) -> io::Result<bool> {
        let mut raw_dir_buffer = [MaybeUninit::<u8>::uninit(); REMOVE_RAW_DIR_BUFFER_BYTES];
        let mut removed = 0;
        let policy = RemovalPolicy {
            filesystem,
            protected: &[],
        };
        let mut keep_going = || Ok(true);
        self.remove_child_chunk(
            vec![name.to_os_string()],
            &policy,
            0,
            &mut raw_dir_buffer,
            &mut removed,
            &mut keep_going,
        )?;
        Ok(removed > 0)
    }

    /// Recursively remove all children except `excluded_names`, refusing mount crossings
    /// or deletion of any `protected` directory identity.
    pub fn remove_children_except(
        &self,
        excluded_names: &[OsString],
        filesystem: FileIdentity,
        protected: &[FileIdentity],
    ) -> io::Result<u64> {
        let outcome =
            self.remove_children_except_while(excluded_names, filesystem, protected, &mut || {
                Ok(true)
            });
        match outcome.error {
            Some(error) => Err(error),
            None => Ok(outcome.removed_entries),
        }
    }

    /// Stop cooperatively without unlinking an unfinished directory. Progress
    /// counts immediate children even if a later entry or stop check fails.
    pub fn remove_children_except_while(
        &self,
        excluded_names: &[OsString],
        filesystem: FileIdentity,
        protected: &[FileIdentity],
        keep_going: &mut impl FnMut() -> io::Result<bool>,
    ) -> RemovalOutcome {
        let mut raw_dir_buffer = [MaybeUninit::<u8>::uninit(); REMOVE_RAW_DIR_BUFFER_BYTES];
        let mut removed_entries = 0;
        let policy = RemovalPolicy {
            filesystem,
            protected,
        };
        let mut stopped = false;
        let mut continue_removal = || {
            if stopped {
                return Ok(false);
            }
            let proceed = keep_going()?;
            stopped = !proceed;
            Ok(proceed)
        };
        let result = self.remove_children(
            excluded_names,
            &policy,
            0,
            &mut raw_dir_buffer,
            &mut removed_entries,
            &mut continue_removal,
        );
        RemovalOutcome {
            removed_entries,
            error: result.err(),
        }
    }

    fn remove_children(
        &self,
        excluded_names: &[OsString],
        policy: &RemovalPolicy<'_>,
        depth: usize,
        raw_dir_buffer: &mut [MaybeUninit<u8>],
        removed: &mut u64,
        keep_going: &mut impl FnMut() -> io::Result<bool>,
    ) -> io::Result<()> {
        loop {
            if !keep_going()? {
                return Ok(());
            }
            rustix::fs::seek(&self.0, SeekFrom::Start(0))?;
            let before = *removed;
            self.remove_children_pass(
                excluded_names,
                policy,
                depth,
                raw_dir_buffer,
                removed,
                keep_going,
            )?;
            if *removed == before {
                return Ok(());
            }
        }
    }

    fn remove_children_pass(
        &self,
        excluded_names: &[OsString],
        policy: &RemovalPolicy<'_>,
        depth: usize,
        raw_dir_buffer: &mut [MaybeUninit<u8>],
        removed: &mut u64,
        keep_going: &mut impl FnMut() -> io::Result<bool>,
    ) -> io::Result<()> {
        while let Some(names) = self.read_child_chunk(excluded_names, raw_dir_buffer, keep_going)? {
            self.remove_child_chunk(names, policy, depth, raw_dir_buffer, removed, keep_going)?;
        }
        Ok(())
    }

    fn read_child_chunk(
        &self,
        excluded_names: &[OsString],
        raw_dir_buffer: &mut [MaybeUninit<u8>],
        keep_going: &mut impl FnMut() -> io::Result<bool>,
    ) -> io::Result<Option<Vec<OsString>>> {
        loop {
            if !keep_going()? {
                return Ok(None);
            }
            let (mut names, reached_end) = {
                let mut entries = RawDir::new(&self.0, raw_dir_buffer);
                let mut names = Vec::new();
                let mut name_bytes = 0usize;
                let reached_end = loop {
                    let Some(entry) = entries.next() else {
                        break true;
                    };
                    let entry = entry?;
                    let bytes = entry.file_name().to_bytes();
                    if bytes != b"."
                        && bytes != b".."
                        && !excluded_names
                            .iter()
                            .any(|excluded| excluded.as_bytes() == bytes)
                    {
                        if names.len() >= REMOVE_ENTRY_CHUNK_MAX_NAMES {
                            return Err(entry_chunk_budget_error());
                        }
                        let mut name = OsString::from_vec(bytes.to_vec());
                        name.shrink_to_fit();
                        name_bytes = name_bytes
                            .checked_add(name.capacity())
                            .filter(|bytes| *bytes <= REMOVE_ENTRY_CHUNK_MAX_NAME_BYTES)
                            .ok_or_else(entry_chunk_budget_error)?;
                        names.push(name);
                    }
                    if entries.is_buffer_empty() {
                        break false;
                    }
                };
                (names, reached_end)
            };
            if !names.is_empty() {
                names.shrink_to_fit();
                return Ok(Some(names));
            }
            if reached_end {
                return Ok(None);
            }
        }
    }

    fn remove_child_chunk(
        &self,
        names: Vec<OsString>,
        policy: &RemovalPolicy<'_>,
        depth: usize,
        raw_dir_buffer: &mut [MaybeUninit<u8>],
        removed: &mut u64,
        keep_going: &mut impl FnMut() -> io::Result<bool>,
    ) -> io::Result<()> {
        for name in names {
            if !keep_going()? {
                return Ok(());
            }
            match self.open_child_dir(&name) {
                Ok(child) => {
                    let child_depth = depth
                        .checked_add(1)
                        .filter(|depth| *depth <= REMOVE_DIRECTORY_MAX_DEPTH)
                        .ok_or_else(|| {
                            io::Error::new(
                                io::ErrorKind::InvalidData,
                                "runtime cleanup directory depth exceeds limit",
                            )
                        })?;
                    let identity = child.identity()?;
                    identity.ensure_same_mount(policy.filesystem)?;
                    if policy.protected.contains(&identity) {
                        return Err(io::Error::new(
                            io::ErrorKind::PermissionDenied,
                            "refusing to remove a protected runtime directory",
                        ));
                    }
                    let mut removed_children = 0;
                    child.remove_children(
                        &[],
                        policy,
                        child_depth,
                        raw_dir_buffer,
                        &mut removed_children,
                        keep_going,
                    )?;
                    if !keep_going()? {
                        return Ok(());
                    }
                    if unlink_child_if_present(&self.0, &name, AtFlags::REMOVEDIR)? {
                        *removed = removed.saturating_add(1);
                    }
                }
                Err(error)
                    if matches!(
                        error.raw_os_error(),
                        Some(libc::ENOTDIR) | Some(libc::ELOOP)
                    ) =>
                {
                    if !keep_going()? {
                        return Ok(());
                    }
                    if unlink_child_if_present(&self.0, &name, AtFlags::empty())? {
                        *removed = removed.saturating_add(1);
                    }
                }
                Err(error) if error.raw_os_error() == Some(libc::ENOENT) => {}
                Err(error) => return Err(error),
            }
        }
        Ok(())
    }
}

fn proc_fd_path(file: &File) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", file.as_raw_fd()))
}

fn entry_chunk_budget_error() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "runtime cleanup directory-entry chunk exceeds limit",
    )
}

/// Read the device, inode, and Linux mount ID of an open file descriptor.
pub fn file_identity(file: &File) -> io::Result<FileIdentity> {
    let mask = StatxFlags::INO | StatxFlags::MNT_ID;
    let stat = rustix::fs::statx(file, c"", AtFlags::EMPTY_PATH, mask)?;
    if !StatxFlags::from_bits_retain(stat.stx_mask).contains(mask) {
        return Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "filesystem identity is unavailable",
        ));
    }
    Ok(FileIdentity {
        device: (stat.stx_dev_major, stat.stx_dev_minor),
        inode: stat.stx_ino,
        mount_id: stat.stx_mnt_id,
    })
}

fn open_child(parent: &File, name: &OsStr, flags: i32) -> io::Result<File> {
    let name = child_name_c_string(name)?;
    let fd = nix::fcntl::openat(
        parent,
        name.as_c_str(),
        nix::fcntl::OFlag::from_bits_retain(flags),
        nix::sys::stat::Mode::empty(),
    )?;
    Ok(File::from(fd))
}

fn child_name_c_string(name: &OsStr) -> io::Result<CString> {
    let bytes = name.as_bytes();
    if bytes.is_empty() || bytes == b"." || bytes == b".." || bytes.contains(&b'/') {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "child name must be a non-empty basename",
        ));
    }
    CString::new(bytes).map_err(|error| io::Error::new(io::ErrorKind::InvalidInput, error))
}

fn unlink_child(parent: &File, name: &OsStr, flags: AtFlags) -> io::Result<()> {
    let name = child_name_c_string(name)?;
    rustix::fs::unlinkat(parent, name.as_c_str(), flags).map_err(Into::into)
}

fn unlink_child_if_present(parent: &File, name: &OsStr, flags: AtFlags) -> io::Result<bool> {
    match unlink_child(parent, name, flags) {
        Ok(()) => Ok(true),
        Err(error) if error.raw_os_error() == Some(libc::ENOENT) => Ok(false),
        Err(error) => Err(error),
    }
}

#[cfg(test)]
mod tests;
