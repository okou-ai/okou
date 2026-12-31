//! Desktop and standalone storage for the node file service.

use bytes::Bytes;
use rustix::fs::{FileType, Mode, Stat};
use serde_json::Value;
use std::{
    collections::BTreeSet,
    ffi::OsStr,
    fs,
    io::{self, Read},
    os::{
        fd::{AsFd, BorrowedFd},
        unix::{
            ffi::OsStrExt,
            fs::{MetadataExt, OpenOptionsExt},
        },
    },
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};
use tokio::io::{AsyncSeekExt, AsyncWriteExt};
use tokio_util::sync::CancellationToken;

use super::{
    Backend, ByteRange, Conflict, DirectoryResult, Entry, Error, Kind, Mutation, Page, Reader,
    ResponseBody, Result, Window, WriteMode, Writer, local,
};
use crate::activity_log::{
    ActivityLabels, PipeActivityRecord, append_activity_record, now_iso8601,
};
use crate::directories::DirectoryBrowser;
use crate::node::context::NodeContext;
use crate::node::fs_search::WorkspaceFileIndex;

pub(crate) struct Native<'a> {
    pub ctx: &'a NodeContext,
    pub labels: ActivityLabels,
}

static ACTIVE_UPLOADS: Mutex<BTreeSet<uuid::Uuid>> = Mutex::new(BTreeSet::new());

fn active_uploads() -> std::sync::MutexGuard<'static, BTreeSet<uuid::Uuid>> {
    ACTIVE_UPLOADS.lock().unwrap_or_else(|err| err.into_inner())
}

fn staging_id(name: &str) -> Option<uuid::Uuid> {
    name.strip_prefix(".okou-tmp-")
        .filter(|id| id.len() == 36)
        .and_then(|id| uuid::Uuid::try_parse(id).ok())
}

pub(crate) fn staging(name: &str) -> bool {
    staging_id(name).is_some()
}

fn staging_name_for(id: uuid::Uuid) -> String {
    format!(".okou-tmp-{id}")
}

fn staging_name() -> String {
    staging_name_for(uuid::Uuid::new_v4())
}

fn kind(file_type: fs::FileType) -> Kind {
    if file_type.is_dir() {
        Kind::Directory
    } else if file_type.is_file() {
        Kind::File
    } else if file_type.is_symlink() {
        Kind::Symlink
    } else {
        Kind::Other
    }
}

fn metadata(path: String, local: &Path) -> Result<Entry> {
    let meta = fs::symlink_metadata(local)?;
    // Unix seconds are signed, with a nonnegative fraction even before 1970.
    let modified_ms = i128::from(meta.mtime()) * 1000 + i128::from(meta.mtime_nsec()) / 1_000_000;
    let name = path
        .trim_end_matches('/')
        .rsplit('/')
        .next()
        .filter(|s| !s.is_empty())
        .unwrap_or("/")
        .to_owned();
    Ok(Entry {
        path,
        name,
        kind: kind(meta.file_type()),
        size: meta.is_file().then_some(meta.len()),
        modified_at: modified_ms.try_into().ok(),
        read_only: meta.permissions().readonly(),
    })
}

fn scan(
    path: &str,
    root: &Path,
    page: &Page,
    cached: Option<&str>,
    listing: &mut Window,
) -> Result<Option<String>> {
    use rustix::fs::{Access, AtFlags, CWD, accessat};

    let meta = fs::symlink_metadata(root)?;
    if !meta.is_dir() {
        return Err(Error::NotDirectory);
    }
    accessat(
        CWD,
        root,
        Access::READ_OK | Access::EXEC_OK,
        AtFlags::EACCESS,
    )
    .map_err(io::Error::from)?;
    let stamp = (meta.mtime_nsec() != 0 || meta.ctime_nsec() != 0).then(|| {
        format!(
            "{}:{}:{}:{}:{}:{}",
            meta.dev(),
            meta.ino(),
            meta.mtime(),
            meta.mtime_nsec(),
            meta.ctime(),
            meta.ctime_nsec()
        )
    });
    if cached.is_some() && cached == stamp.as_deref() {
        return Ok(stamp);
    }
    listing.directory = Some((meta.dev(), meta.ino()));
    let prefix_len = root.join("").as_os_str().len();
    for item in fs::read_dir(root)? {
        let item = item?;
        let Ok(name) = item.file_name().into_string() else {
            listing.incomplete = true;
            continue;
        };
        if staging(&name) || prefix_len + name.len() >= libc::PATH_MAX as usize {
            listing.incomplete = true;
            continue;
        }
        listing.push(
            page,
            Entry {
                path: format!("{}/{name}", path.trim_end_matches('/')),
                name,
                kind: kind(item.file_type()?),
                size: None,
                modified_at: None,
                read_only: false,
            },
        );
    }
    Ok(stamp)
}

pub(super) fn resolve(directories: &DirectoryBrowser, address: &str) -> Result<PathBuf> {
    if address.split('/').any(staging) {
        return Err(Error::PermissionDenied);
    }
    directories
        .resolve_path(address)
        .ok_or(Error::BadRequest("path must be an absolute or ~ path"))
}

// Mutations need search permission on the parent, not permission to list it.
fn pin_parent(parent: &Path) -> io::Result<fs::File> {
    #[cfg(target_os = "linux")]
    let flags = libc::O_DIRECTORY | libc::O_PATH;
    #[cfg(target_os = "macos")]
    let flags = libc::O_SEARCH;
    fs::OpenOptions::new()
        .read(true)
        .custom_flags(flags)
        .open(parent)
}

pub(super) fn check_active(cancelled: &CancellationToken) -> Result<()> {
    if cancelled.is_cancelled() {
        return Err(Error::PermissionDenied);
    }
    Ok(())
}

// Dropping a request detaches a blocking task, even if it is still queued.
// Check on the worker and between steps. Once committed, always retire caches.
pub(super) async fn run_change<T: Send + 'static>(
    change: impl FnOnce(&CancellationToken) -> Result<T> + Send + 'static,
) -> Result<T> {
    let cancelled = CancellationToken::new();
    let _stop = cancelled.clone().drop_guard();
    tokio::task::spawn_blocking(move || {
        check_active(&cancelled)?;
        change(&cancelled)
    })
    .await
    .map_err(io::Error::from)?
}

struct RemovalDirectory {
    entries: rustix::fs::Dir,
    opened: rustix::fs::Stat,
}

impl RemovalDirectory {
    fn check_at(&self, fd: BorrowedFd<'_>, name: &OsStr) -> Result<()> {
        use rustix::{
            fs::{AtFlags, statat},
            io::Errno,
        };
        match statat(fd, name, AtFlags::SYMLINK_NOFOLLOW) {
            Ok(now) if (now.st_dev, now.st_ino) == (self.opened.st_dev, self.opened.st_ino) => {
                Ok(())
            }
            Ok(_) | Err(Errno::NOENT | Errno::NOTDIR) => {
                Err(Error::Conflict(Conflict::DirectoryChanged))
            }
            Err(err) => Err(err.into()),
        }
    }

    // A descriptor follows a moved directory. The requested path must still
    // name it before we unlink anything through that descriptor.
    fn check_location<'a>(&'a self, mut path: &Path, mut parents: &'a [Self]) -> Result<()> {
        let mut current = self;
        // Usually one lookup covers every ancestor. Beyond PATH_MAX, verify
        // the extra components relative to their already open parents.
        while path.as_os_str().len() >= libc::PATH_MAX as usize {
            let (parent, rest) = parents.split_last().ok_or(Error::PermissionDenied)?;
            current.check_at(
                parent.entries.fd()?,
                path.file_name().ok_or(Error::PermissionDenied)?,
            )?;
            current = parent;
            parents = rest;
            path = path.parent().ok_or(Error::PermissionDenied)?;
        }
        current.check_at(rustix::fs::CWD, path.as_os_str())
    }
}

// Walk relative to open directories. Check cancellation between deletions and
// never descend into another volume, a link, or the node's home directory.
fn remove_tree(
    path: &Path,
    home: Option<PathBuf>,
    cancelled: &CancellationToken,
    mut record_removal: impl FnMut(),
) -> Result<()> {
    use rustix::fs::{AtFlags, Dir, FileType, Mode, OFlags, fstat, openat, stat, statat, unlinkat};
    let parent = pin_parent(path.parent().ok_or(Error::PermissionDenied)?)?;
    let device = fstat(&parent)?.st_dev;
    let protected = match home.map(stat).transpose() {
        Ok(meta) => meta.map(|m| (m.st_dev, m.st_ino)),
        Err(rustix::io::Errno::NOENT) => None,
        Err(e) => return Err(e.into()),
    };
    let open = |fd: BorrowedFd<'_>, name: &OsStr| -> Result<RemovalDirectory> {
        let child = openat(
            fd,
            name,
            OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::RDONLY,
            Mode::empty(),
        )?;
        let meta = fstat(&child)?;
        if meta.st_dev != device || Some((meta.st_dev, meta.st_ino)) == protected {
            return Err(Error::PermissionDenied);
        }
        Ok(RemovalDirectory {
            entries: Dir::new(child)?,
            opened: meta,
        })
    };
    let name = path.file_name().ok_or(Error::PermissionDenied)?;
    let mut stack = vec![open(parent.as_fd(), name)?];
    let mut location = path.to_owned();
    while let Some((dir, parents)) = stack.split_last_mut() {
        check_active(cancelled)?;
        if let Some(item) = dir.entries.next() {
            let item = item?;
            let name = OsStr::from_bytes(item.file_name().to_bytes());
            if name == "." || name == ".." {
                continue;
            }
            if let Some(id) = name.to_str().and_then(staging_id) {
                return Err(Error::Conflict(if active_uploads().contains(&id) {
                    Conflict::ActiveUpload
                } else {
                    Conflict::StagingConflict
                }));
            }
            let fd = dir.entries.fd()?;
            let meta = statat(fd, name, AtFlags::SYMLINK_NOFOLLOW)?;
            match FileType::from_raw_mode(meta.st_mode) {
                FileType::Directory => {
                    let next = open(fd, name)?;
                    location.push(name);
                    stack.push(next);
                }
                FileType::RegularFile | FileType::Symlink => {
                    dir.check_location(&location, parents)?;
                    unlinkat(fd, name, AtFlags::empty())?;
                    record_removal();
                }
                _ => return Err(Error::Unsupported),
            }
        } else {
            let name = location.file_name().ok_or(Error::PermissionDenied)?;
            let fd = match parents.last() {
                Some(above) => above.entries.fd()?,
                None => parent.as_fd(),
            };
            dir.check_at(fd, name)?;
            dir.check_location(&location, parents)?;
            unlinkat(fd, name, AtFlags::REMOVEDIR)?;
            stack.pop();
            location.pop();
            record_removal();
        }
    }
    Ok(())
}

// Try the leaf first so existing ancestors need no extra lookups. Record
// each successful mkdir, including parents left behind on a later failure.
fn mkdir(
    path: &Path,
    parents: bool,
    cancelled: &CancellationToken,
    changed: &mut bool,
) -> Result<bool> {
    let mut pending = Vec::new();
    let mut dir = path;
    loop {
        check_active(cancelled)?;
        match fs::create_dir(dir) {
            Ok(()) => *changed = true,
            Err(e) if parents && e.kind() == io::ErrorKind::NotFound => {
                pending.push(dir);
                dir = dir.parent().ok_or(e)?;
                continue;
            }
            Err(e) if parents && e.kind() == io::ErrorKind::AlreadyExists => {
                if dir == path {
                    return Ok(false);
                }
                if !fs::metadata(dir)?.is_dir() {
                    return Err(Error::NotDirectory);
                }
            }
            Err(e) => return Err(e.into()),
        }
        let Some(child) = pending.pop() else {
            return Ok(true);
        };
        dir = child;
    }
}

fn apply_change(
    directories: &DirectoryBrowser,
    change: Mutation,
    cancelled: &CancellationToken,
    changed: &mut bool,
) -> Result<Option<DirectoryResult>> {
    let target = |address: &str| {
        let path = resolve(directories, address)?;
        if Some(&path) == directories.resolve_path("~").as_ref() {
            return Err(Error::PermissionDenied);
        }
        Ok(path)
    };
    match change {
        Mutation::Mkdir { path, parents } => {
            let dir = target(&path)?;
            let created = mkdir(&dir, parents, cancelled, changed)?;
            let entry = metadata(path, &dir)?;
            if !matches!(entry.kind, Kind::Directory) {
                return Err(Error::Conflict(Conflict::AlreadyExists));
            }
            return Ok(Some(DirectoryResult { entry, created }));
        }
        Mutation::Remove { path, recursive } => {
            let path = target(&path)?;
            let meta = fs::symlink_metadata(&path)?;
            check_active(cancelled)?;
            if recursive && meta.is_dir() {
                remove_tree(&path, directories.resolve_path("~"), cancelled, || {
                    *changed = true;
                })?;
            } else if meta.is_dir() {
                fs::remove_dir(path)?;
            } else if meta.is_file() || meta.is_symlink() {
                fs::remove_file(path)?;
            } else {
                return Err(Error::Unsupported);
            }
        }
        Mutation::Rename {
            source,
            destination,
            overwrite,
        } => {
            local::rename(&target(&source)?, &target(&destination)?, overwrite)?;
        }
    }
    *changed = true;
    Ok(None)
}

impl Backend for Native<'_> {
    type Reader = LocalFile;
    type Writer = Upload;

    async fn list(self, path: String) -> Result<Value> {
        let path = resolve(&self.ctx.directories, &path)?;
        let directories = self.ctx.directories.clone();
        tokio::task::spawn_blocking(move || directories.list(path))
            .await
            .map_err(|_| Error::Internal("Directory listing failed".into()))?
            .map_err(Error::from)
    }

    async fn search(self, path: String, query: String, limit: usize) -> Result<Value> {
        let root = resolve(&self.ctx.directories, &path)?;
        let result = self.ctx.fs_index.search(&root, &query, limit).await?;
        serde_json::to_value(result).map_err(|err| Error::Internal(err.to_string()))
    }

    async fn stat(self, path: String) -> Result<Entry> {
        let local = resolve(&self.ctx.directories, &path)?;
        tokio::task::spawn_blocking(move || metadata(path, &local))
            .await
            .map_err(io::Error::from)?
    }

    async fn entries(self, path: String, page: Page) -> Result<Value> {
        let root = resolve(&self.ctx.directories, &path)?;
        let cache = self.ctx.directory_pages.clone();
        tokio::task::spawn_blocking(move || {
            page.read(&path, &cache, |cached, listing| {
                scan(&path, &root, &page, cached, listing)
                    .map(|stamp| stamp.map(super::ListingKey::Stamp))
            })
        })
        .await
        .map_err(io::Error::from)?
    }

    async fn mutate(self, change: Mutation) -> Result<Option<DirectoryResult>> {
        let directories = self.ctx.directories.clone();
        let index = self.ctx.fs_index.clone();
        let pages = self.ctx.directory_pages.clone();
        run_change(move |cancelled| {
            let mut changed = false;
            let result = apply_change(&directories, change, cancelled, &mut changed);
            if changed {
                index.invalidate();
                pages.invalidate();
            }
            result.map_err(|err| err.with_partial(changed))
        })
        .await
    }

    async fn open_read(self, path: String) -> Result<LocalFile> {
        let path = resolve(&self.ctx.directories, &path)?;
        LocalFile::open(&path).await
    }

    async fn open_write(self, path: String, mode: WriteMode) -> Result<Upload> {
        let path = resolve(&self.ctx.directories, &path)?;
        let host = HostUpload::from(self);
        tokio::task::spawn_blocking(move || {
            Upload::create(WriteDirectory::pin(&path)?, path, mode, Some(host))
        })
        .await
        .map_err(io::Error::from)?
    }
}

pub(crate) struct LocalFile {
    pub(super) file: tokio::fs::File,
    pub(super) meta: fs::Metadata,
}

impl LocalFile {
    pub(super) async fn open(path: &Path) -> Result<Self> {
        let path = path.to_owned();
        tokio::task::spawn_blocking(move || Self::open_blocking(&path))
            .await
            .map_err(io::Error::from)?
    }

    fn open_blocking(path: &Path) -> Result<Self> {
        let opened = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NONBLOCK)
            .open(path)
            .map_err(Error::from);
        // A socket can fail to open before we get a descriptor to inspect.
        if matches!(opened, Err(Error::Internal(_)))
            && fs::metadata(path).is_ok_and(|meta| !meta.is_file())
        {
            return Err(Error::BadRequest("Path is not a file"));
        }
        let mut file = opened?;
        let meta = file.metadata()?;
        if meta.is_dir() {
            return Err(Error::IsDirectory);
        }
        if !meta.is_file() {
            return Err(Error::BadRequest("Path is not a file"));
        }
        // Some virtual files report zero length but yield data. Confirm EOF
        // before serving an empty body or offering an empty transfer.
        if meta.len() == 0 && file.read(&mut [0])? != 0 {
            return Err(Error::Unsupported);
        }
        Ok(Self {
            file: tokio::fs::File::from_std(file),
            meta,
        })
    }
}

impl Reader for LocalFile {
    fn size(&self) -> Option<u64> {
        Some(self.meta.len())
    }

    fn version(&self) -> Option<String> {
        Some(local::FileVersion::from(&self.meta).token())
    }

    async fn into_body(mut self, range: Option<ByteRange>) -> Result<ResponseBody> {
        let length = if let Some(range) = range {
            if range.start > 0 {
                self.file.seek(io::SeekFrom::Start(range.start)).await?;
            }
            range.length
        } else {
            self.meta.len()
        };
        Ok(ResponseBody::file(self.file, length))
    }
}

// A blocking upload can outlive a cancelled receiver. Keep the directory
// writable until its last stage has been published or unlinked.
pub(super) struct WriteDirectory {
    pub handle: fs::File,
    dev: u64,
    ino: u64,
    pending_mode: Option<Mode>,
}

impl WriteDirectory {
    fn from_handle(handle: fs::File, pending_mode: Option<Mode>) -> io::Result<Self> {
        let meta = rustix::fs::fstat(&handle)?;
        Ok(Self {
            handle,
            dev: meta.st_dev as _,
            ino: meta.st_ino as _,
            pending_mode,
        })
    }

    pub fn pin(path: &Path) -> Result<Arc<Self>> {
        Ok(Arc::new(Self::from_handle(pin_destination(path)?, None)?))
    }

    #[cfg(target_os = "macos")]
    pub fn dev(&self) -> u64 {
        self.dev
    }

    pub fn open_existing_child(&self, name: &OsStr) -> Result<Option<(Self, Stat)>> {
        use rustix::{
            fs::{OFlags, fstat, openat},
            io::Errno,
        };
        let handle = match openat(
            &self.handle,
            name,
            OFlags::RDONLY | OFlags::CLOEXEC | OFlags::DIRECTORY | OFlags::NOFOLLOW,
            Mode::empty(),
        ) {
            Ok(fd) => fs::File::from(fd),
            Err(Errno::NOENT) => return Ok(None),
            Err(Errno::NOTDIR | Errno::LOOP) => return Err(Error::NotDirectory),
            Err(err) => return Err(err.into()),
        };
        let meta = fstat(&handle)?;
        let wd = Self {
            handle,
            dev: meta.st_dev as _,
            ino: meta.st_ino as _,
            pending_mode: None,
        };
        Ok(Some((wd, meta)))
    }

    pub fn open_child(&self, name: &OsStr, pending_mode: Option<Mode>) -> Result<Self> {
        use rustix::fs::{OFlags, openat};
        let handle = openat(
            &self.handle,
            name,
            OFlags::RDONLY | OFlags::CLOEXEC | OFlags::DIRECTORY | OFlags::NOFOLLOW,
            Mode::empty(),
        )?;
        Ok(Self::from_handle(handle.into(), pending_mode)?)
    }

    pub fn create_child(&self, name: &OsStr, mode: Mode) -> Result<Self> {
        use rustix::fs::{AtFlags, mkdirat, unlinkat};
        if mode.contains(Mode::RWXU) {
            mkdirat(&self.handle, name, mode)?;
            return self.open_child(name, Some(mode));
        }

        // Never leave temporary owner access at the destination if open fails.
        // Only publish once the handle owns permission cleanup.
        let stage = staging_name();
        mkdirat(&self.handle, &stage, mode | Mode::RWXU)?;
        self.open_child(stage.as_ref(), Some(mode))
            .and_then(|child| {
                local::rename_exclusive(self.handle.as_fd(), Path::new(&stage), Path::new(name))?;
                Ok(child)
            })
            .inspect_err(|_| {
                let _ = unlinkat(&self.handle, &stage, AtFlags::REMOVEDIR);
            })
    }

    pub fn finish(self: Arc<Self>, modified: std::time::SystemTime) -> Result<()> {
        let mut dir = Arc::into_inner(self)
            .ok_or_else(|| Error::Internal("Directory still has pending writes".into()))?;
        dir.handle.set_modified(modified)?;
        dir.apply_mode()
    }

    fn apply_mode(&mut self) -> Result<()> {
        if let Some(mode) = self.pending_mode.take() {
            // Retain the receiver's umask when removing temporary owner access.
            let allowed = Mode::from_raw_mode(self.handle.metadata()?.mode() as _);
            rustix::fs::fchmod(&self.handle, mode & allowed)?;
        }
        Ok(())
    }
}

impl Drop for WriteDirectory {
    fn drop(&mut self) {
        // Interrupted transfers can leave new directories behind.
        let _ = self.apply_mode();
    }
}

// Another request can rename the parent while bytes are still arriving.
// Create and discard the temporary name in the same directory, even then.
struct StagedFile {
    directory: Arc<WriteDirectory>,
    id: uuid::Uuid,
    name: String,
    published: bool,
}

impl StagedFile {
    fn create(directory: Arc<WriteDirectory>, mode: Mode) -> io::Result<(Self, fs::File)> {
        use rustix::fs::{OFlags, openat};
        // The destination name may already use the entire component length.
        let id = uuid::Uuid::new_v4();
        let name = staging_name_for(id);
        active_uploads().insert(id);
        let file = openat(
            &directory.handle,
            &name,
            OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::CLOEXEC,
            mode,
        )
        .inspect_err(|_| {
            active_uploads().remove(&id);
        })?;
        Ok((
            Self {
                directory,
                id,
                name,
                published: false,
            },
            file.into(),
        ))
    }

    fn probe_creation_mask(target_dir: &Arc<WriteDirectory>, requested: Mode) -> io::Result<Mode> {
        // Let the kernel apply the receiving directory's defaults and umask
        // to an empty sibling. The data stage stays private during transfer,
        // and we never change the process-wide umask on a worker thread.
        let (_probe, empty) = Self::create(target_dir.clone(), requested)?;
        Ok(Mode::from_raw_mode(empty.metadata()?.mode() as _))
    }

    fn apply_creation_mode(
        target_dir: &Arc<WriteDirectory>,
        file: &fs::File,
        requested: Mode,
    ) -> io::Result<()> {
        let allowed = Self::probe_creation_mask(target_dir, requested)?;
        rustix::fs::fchmod(file, requested & allowed)?;
        Ok(())
    }

    fn publish(
        mut self,
        file: &fs::File,
        target: &Path,
        mode: WriteMode,
        attributes: Option<FileAttributes>,
        cancelled: &CancellationToken,
    ) -> Result<Option<String>> {
        if let Some(attrs) = &attributes {
            file.set_modified(attrs.modified)?;
        }
        file.sync_all()?;
        check_active(cancelled)?;
        // The wire path must still reach this directory. The temporary name
        // can exceed PATH_MAX when joined to it, even if the target fits.
        check_parent(target, &self.directory)?;
        // As with PUT replacements, only grant access after syncing the bytes
        // and checking that the destination directory is still current.
        if matches!(mode, WriteMode::Create)
            && let Some(requested) = attributes.map(|a| a.mode)
        {
            Self::apply_creation_mode(&self.directory, file, requested)?;
        }
        // A restrictive umask can prevent reopening the staging name for writing.
        let version = local::publish_in(
            Some(self.directory.handle.as_fd()),
            Path::new(&self.name),
            file,
            target,
            mode,
        )?;
        self.published = true;
        Ok(version)
    }

    fn publish_tree_synced(
        mut self,
        file: &fs::File,
        target: &Path,
        existing: Option<&local::FileVersion>,
        attributes: FileAttributes,
        creation_mask: Option<Mode>,
        cancelled: &CancellationToken,
    ) -> Result<()> {
        check_active(cancelled)?;
        check_parent(target, &self.directory)?;
        if existing.is_none() {
            if let Some(allowed) = creation_mask {
                rustix::fs::fchmod(file, attributes.mode & allowed)?;
            } else {
                Self::apply_creation_mode(&self.directory, file, attributes.mode)?;
            }
        }
        local::publish_tree(
            self.directory.handle.as_fd(),
            Path::new(&self.name),
            file,
            target,
            existing,
        )?;
        self.published = true;
        Ok(())
    }

    #[cfg(target_os = "linux")]
    fn publish_tree_prepared_synced(
        mut self,
        target: &Path,
        expected: &local::FileVersion,
        cancelled: &CancellationToken,
    ) -> Result<()> {
        check_active(cancelled)?;
        check_parent(target, &self.directory)?;
        local::publish_tree_prepared(
            self.directory.handle.as_fd(),
            Path::new(&self.name),
            target,
            expected,
        )?;
        self.published = true;
        Ok(())
    }

    fn publish_tree(
        self,
        file: &fs::File,
        target: &Path,
        existing: Option<&local::FileVersion>,
        attributes: FileAttributes,
        creation_mask: Option<Mode>,
        cancelled: &CancellationToken,
    ) -> Result<()> {
        file.set_modified(attributes.modified)?;
        // On macOS, File::sync_all() calls F_FULLFSYNC (~3–4 ms/file). Tree waves
        // flush each staged file to APFS with POSIX fsync before rename and issue
        // one F_FULLFSYNC per destination volume before acknowledging the commit.
        #[cfg(target_os = "macos")]
        rustix::fs::fsync(file)?;
        #[cfg(not(target_os = "macos"))]
        file.sync_all()?;
        self.publish_tree_synced(file, target, existing, attributes, creation_mask, cancelled)
    }

    fn publish_into(
        mut self,
        target_dir: &Arc<WriteDirectory>,
        file: &fs::File,
        target: &Path,
        attributes: FileAttributes,
        cancelled: &CancellationToken,
    ) -> Result<()> {
        file.set_modified(attributes.modified)?;
        file.sync_all()?;
        check_active(cancelled)?;
        check_parent(target, target_dir)?;
        Self::apply_creation_mode(target_dir, file, attributes.mode)?;
        let name = target
            .file_name()
            .ok_or(Error::BadRequest("Expected a file name"))?;
        local::rename_exclusive_between(
            self.directory.handle.as_fd(),
            Path::new(&self.name),
            target_dir.handle.as_fd(),
            Path::new(name),
        )?;
        self.published = true;
        Ok(())
    }
}

impl Drop for StagedFile {
    fn drop(&mut self) {
        if !self.published {
            let _ = rustix::fs::unlinkat(
                &self.directory.handle,
                &self.name,
                rustix::fs::AtFlags::empty(),
            );
        }
        active_uploads().remove(&self.id);
    }
}

pub(super) struct FileAttributes {
    pub modified: std::time::SystemTime,
    pub mode: Mode,
}

pub(super) struct HostUpload {
    index: Arc<WorkspaceFileIndex>,
    pages: Arc<super::DirectoryPages>,
    started_at: String,
    labels: ActivityLabels,
}

pub(crate) struct Upload {
    host: Option<HostUpload>,
    stage: StagedFile,
    file: tokio::fs::File,
    mode: WriteMode,
    path: PathBuf,
    written: u64,
}

impl Writer for Upload {
    async fn append(&mut self, chunk: Bytes) -> Result<()> {
        self.write(&chunk).await
    }

    async fn commit(self) -> Result<Option<String>> {
        self.finish(None).await
    }
}

impl From<Native<'_>> for HostUpload {
    fn from(native: Native<'_>) -> Self {
        Self {
            index: native.ctx.fs_index.clone(),
            pages: native.ctx.directory_pages.clone(),
            started_at: now_iso8601(),
            labels: native.labels,
        }
    }
}

pub(super) fn check_location(current: &fs::Metadata, pinned: &fs::Metadata) -> Result<()> {
    if (current.dev(), current.ino()) != (pinned.dev(), pinned.ino()) {
        return Err(Error::Conflict(Conflict::DirectoryChanged));
    }
    Ok(())
}

pub(super) fn stat_id(meta: &Stat) -> (u64, u64) {
    (meta.st_dev as _, meta.st_ino as _)
}

pub(super) fn check_stat_location(current: &Stat, dev: u64, ino: u64) -> Result<()> {
    if FileType::from_raw_mode(current.st_mode) != FileType::Directory
        || stat_id(current) != (dev, ino)
    {
        return Err(Error::Conflict(Conflict::DirectoryChanged));
    }
    Ok(())
}

pub(super) fn check_parent(target: &Path, directory: &WriteDirectory) -> Result<()> {
    let parent = target
        .parent()
        .ok_or(Error::BadRequest("Expected a parent"))?;
    // Like pin_parent, resolve parent links but never follow the target itself.
    let current = rustix::fs::stat(parent)?;
    if (current.st_dev as u64, current.st_ino as u64) != (directory.dev, directory.ino) {
        return Err(Error::Conflict(Conflict::DirectoryChanged));
    }
    Ok(())
}

pub(super) fn pin_destination(path: &Path) -> Result<fs::File> {
    // A relative rename must not create a path that stat and read cannot use.
    if path.as_os_str().len() >= libc::PATH_MAX as usize {
        return Err(Error::BadRequest("File path is too long"));
    }
    let parent = path
        .parent()
        .ok_or(Error::BadRequest("path must name a file"))?;
    Ok(pin_parent(parent)?)
}

// Pin before negotiation, but create a stage only when the peer will send data.
pub(super) struct Destination {
    pub path: PathBuf,
    pub existing: Option<Stat>,
    pub directory: Arc<WriteDirectory>,
}

impl Destination {
    #[cfg(test)]
    pub async fn inspect(path: PathBuf) -> Result<Self> {
        tokio::task::spawn_blocking(move || {
            let directory = WriteDirectory::pin(&path)?;
            Self::inspect_in(path, directory)?.regular_file()
        })
        .await
        .map_err(io::Error::from)?
    }

    pub fn inspect_in(path: PathBuf, directory: Arc<WriteDirectory>) -> Result<Self> {
        use rustix::fs::{AtFlags, statat};
        let leaf = path.file_name().ok_or(Error::PermissionDenied)?;
        let existing = match statat(&directory.handle, leaf, AtFlags::SYMLINK_NOFOLLOW) {
            Ok(meta) => Some(meta),
            Err(rustix::io::Errno::NOENT) => None,
            Err(e) => return Err(e.into()),
        };
        Ok(Self {
            path,
            existing,
            directory,
        })
    }

    pub fn file_type(&self) -> Option<FileType> {
        self.existing
            .as_ref()
            .map(|meta| FileType::from_raw_mode(meta.st_mode))
    }

    pub fn regular_file(self) -> Result<Self> {
        match self.file_type() {
            Some(FileType::Directory) => Err(Error::IsDirectory),
            Some(FileType::RegularFile) | None => Ok(self),
            _ => Err(Error::BadRequest("Destination is not a regular file")),
        }
    }

    fn mode(&self) -> WriteMode {
        match &self.existing {
            None => WriteMode::Create,
            Some(meta) => WriteMode::IfVersion(local::FileVersion::from(meta).token()),
        }
    }

    // With O_TMPFILE the kernel applies this directory's creation permissions
    // to the real file without exposing a staging name. linkat is exclusive.
    #[cfg(target_os = "linux")]
    fn stage_unnamed(&self, data: &[u8], attrs: &FileAttributes) -> Result<Option<fs::File>> {
        use rustix::fs::{OFlags, openat};
        use rustix::io::Errno;
        let mut file = match openat(
            &self.directory.handle,
            ".",
            OFlags::WRONLY | OFlags::TMPFILE | OFlags::CLOEXEC,
            attrs.mode,
        ) {
            Ok(fd) => fs::File::from(fd),
            // Linux filesystems differ in anonymous inode support.
            Err(Errno::OPNOTSUPP | Errno::INVAL | Errno::ISDIR | Errno::NOENT) => return Ok(None),
            Err(error) => return Err(error.into()),
        };
        std::io::Write::write_all(&mut file, data)?;
        file.set_modified(attrs.modified)?;
        Ok(Some(file))
    }

    #[cfg(target_os = "linux")]
    fn link_unnamed(&self, file: fs::File, cancelled: &CancellationToken) -> Result<bool> {
        use rustix::fs::{AtFlags, linkat};
        use rustix::io::Errno;
        let dir = &self.directory.handle;
        check_active(cancelled)?;
        check_parent(&self.path, &self.directory)?;
        let name = self.path.file_name().ok_or(Error::PermissionDenied)?;
        match linkat(&file, "", dir, name, AtFlags::EMPTY_PATH) {
            Ok(()) => Ok(true),
            // Some kernels allow O_TMPFILE but restrict AT_EMPTY_PATH. The
            // anonymous file was never linked, so named staging is still safe.
            Err(Errno::NOENT | Errno::PERM | Errno::OPNOTSUPP | Errno::INVAL) => Ok(false),
            Err(error) => Err(error.into()),
        }
    }

    fn publish_named(
        self,
        data: &[u8],
        attrs: FileAttributes,
        creation_mask: Option<Mode>,
        cancelled: &CancellationToken,
    ) -> Result<()> {
        check_active(cancelled)?;
        let existing = self.existing.as_ref().map(local::FileVersion::from);
        let (stage, mut file) = StagedFile::create(self.directory, Mode::RUSR | Mode::WUSR)?;
        std::io::Write::write_all(&mut file, data)?;
        stage.publish_tree(
            &file,
            &self.path,
            existing.as_ref(),
            attrs,
            creation_mask,
            cancelled,
        )?;
        Ok(())
    }

    pub(super) fn update_mtime(
        self,
        modified: std::time::SystemTime,
        cancelled: &CancellationToken,
    ) -> Result<()> {
        check_active(cancelled)?;
        check_parent(&self.path, &self.directory)?;
        let existing = self
            .existing
            .as_ref()
            .map(local::FileVersion::from)
            .ok_or(Error::BadRequest("Cannot update mtime of a missing file"))?;
        let leaf = self
            .path
            .file_name()
            .ok_or(Error::BadRequest("Expected a file name"))?;
        local::update_tree_mtime(
            self.directory.handle.as_fd(),
            Path::new(leaf),
            &existing,
            modified,
        )
    }

    pub async fn stage(self, host: Option<HostUpload>) -> Result<Upload> {
        let mode = self.mode();
        tokio::task::spawn_blocking(move || Upload::create(self.directory, self.path, mode, host))
            .await
            .map_err(io::Error::from)?
    }
}

#[cfg(target_os = "linux")]
fn start_writeback(file: &fs::File) -> io::Result<()> {
    use std::os::fd::AsRawFd;

    // SAFETY: file owns the descriptor for this call. Zero length covers the
    // entire file from offset zero. WRITE only starts I/O, never replaces fsync.
    let rc = unsafe { libc::sync_file_range(file.as_raw_fd(), 0, 0, libc::SYNC_FILE_RANGE_WRITE) };
    if rc == 0 {
        return Ok(());
    }
    let error = io::Error::last_os_error();
    match error.raw_os_error() {
        // The hint can be unavailable on a filesystem or blocked by seccomp.
        Some(libc::ENOSYS | libc::EOPNOTSUPP | libc::EPERM) => Ok(()),
        _ => Err(error),
    }
}

#[cfg(target_os = "macos")]
pub(super) fn probe_creation_mask(
    directory: &Arc<WriteDirectory>,
    requested: Mode,
) -> Result<Mode> {
    if requested.is_empty() {
        return Ok(Mode::empty());
    }
    Ok(StagedFile::probe_creation_mask(directory, requested)?)
}

#[cfg(target_os = "macos")]
pub(super) fn sync_volumes(
    directories: Vec<fs::File>,
    cancelled: &CancellationToken,
) -> Result<()> {
    for dir in directories {
        check_active(cancelled)?;
        dir.sync_all()?;
    }
    Ok(())
}

pub(super) type BufferedFile = (Destination, FileAttributes, Bytes);
pub(super) type TouchFile = (Destination, std::time::SystemTime);

pub(super) fn touch_group(
    files: impl ExactSizeIterator<Item = TouchFile>,
    cancelled: &CancellationToken,
) -> Result<()> {
    for (dest, modified) in files {
        dest.update_mtime(modified, cancelled)?;
    }
    Ok(())
}

#[cfg(target_os = "linux")]
enum StagedGroupItem {
    Unnamed {
        file: fs::File,
        dest: Destination,
        attrs: FileAttributes,
        bytes: Bytes,
    },
    Named {
        // Close the open write descriptor before StagedFile::drop unlinks it.
        file: fs::File,
        stage: StagedFile,
        path: PathBuf,
        existing: Option<local::FileVersion>,
        attrs: FileAttributes,
    },
}

#[cfg(target_os = "linux")]
impl StagedGroupItem {
    fn file(&self) -> &fs::File {
        match self {
            Self::Unnamed { file, .. } | Self::Named { file, .. } => file,
        }
    }
}

pub(super) fn publish_group(
    files: impl ExactSizeIterator<Item = BufferedFile>,
    creation_mask: Option<Mode>,
    cancelled: &CancellationToken,
) -> Result<()> {
    #[cfg(target_os = "linux")]
    {
        let grouped = files.len() > 1;
        let mut staged = Vec::with_capacity(files.len());
        for (dest, attrs, bytes) in files {
            check_active(cancelled)?;
            let item = if dest.existing.is_none()
                && let Some(file) = dest.stage_unnamed(&bytes, &attrs)?
            {
                StagedGroupItem::Unnamed {
                    file,
                    dest,
                    attrs,
                    bytes,
                }
            } else {
                let existing = dest.existing.as_ref().map(local::FileVersion::from);
                let (stage, mut file) =
                    StagedFile::create(dest.directory, Mode::RUSR | Mode::WUSR)?;
                std::io::Write::write_all(&mut file, &bytes)?;
                if let Some(old_stat) = dest.existing.as_ref()
                    && let Err(err) =
                        local::preserve_access_for_tree(&dest.path, file.as_fd(), old_stat)
                {
                    check_parent(&dest.path, &stage.directory)?;
                    return Err(err);
                }
                file.set_modified(attrs.modified)?;
                StagedGroupItem::Named {
                    file,
                    stage,
                    path: dest.path,
                    existing,
                    attrs,
                }
            };
            if grouped {
                start_writeback(item.file())?;
            }
            staged.push(item);
        }
        // Finish the group's syncs before links or renames dirty the directories again.
        for item in &staged {
            check_active(cancelled)?;
            item.file().sync_all()?;
        }
        for item in staged {
            match item {
                StagedGroupItem::Unnamed {
                    file,
                    dest,
                    attrs,
                    bytes,
                } => {
                    if !dest.link_unnamed(file, cancelled)? {
                        dest.publish_named(&bytes, attrs, creation_mask, cancelled)?;
                    }
                }
                StagedGroupItem::Named {
                    file,
                    stage,
                    path,
                    existing,
                    attrs,
                } => {
                    if let Some(expected) = existing {
                        drop(file);
                        stage.publish_tree_prepared_synced(&path, &expected, cancelled)?;
                    } else {
                        stage.publish_tree_synced(
                            &file,
                            &path,
                            None,
                            attrs,
                            creation_mask,
                            cancelled,
                        )?;
                    }
                }
            }
        }
        Ok(())
    }
    #[cfg(not(target_os = "linux"))]
    {
        for (dest, attrs, bytes) in files {
            check_active(cancelled)?;
            dest.publish_named(&bytes, attrs, creation_mask, cancelled)?;
        }
        Ok(())
    }
}

impl Upload {
    fn create(
        directory: Arc<WriteDirectory>,
        path: PathBuf,
        mode: WriteMode,
        host: Option<HostUpload>,
    ) -> Result<Self> {
        let (stage, file) = StagedFile::create(directory, Mode::RUSR | Mode::WUSR)?;
        Ok(Self {
            host,
            stage,
            file: tokio::fs::File::from_std(file),
            mode,
            path,
            written: 0,
        })
    }

    pub(super) async fn write(&mut self, chunk: &[u8]) -> Result<()> {
        self.file.write_all(chunk).await?;
        self.written += chunk.len() as u64;
        Ok(())
    }

    pub(super) async fn finish(
        mut self,
        attributes: Option<FileAttributes>,
    ) -> Result<Option<String>> {
        // Tokio may defer the final write error until flush.
        self.file.flush().await?;
        let file = self.file.into_std().await;
        run_change(move |cancelled| {
            let parent = (self.stage.directory.dev, self.stage.directory.ino);
            let version = self
                .stage
                .publish(&file, &self.path, self.mode, attributes, cancelled)?;
            let Some(host) = self.host else {
                return Ok(version);
            };
            host.index.invalidate_upload(&self.path, parent);
            host.pages.invalidate_upload(parent);
            append_activity_record(&PipeActivityRecord {
                id: uuid::Uuid::new_v4().to_string(),
                kind: "upload",
                status: "succeeded",
                reason: host.labels.reason,
                thread_id: host.labels.thread_id,
                thread_title: host.labels.thread_title,
                destination: Some(self.path.display().to_string()),
                bytes_transferred: Some(self.written),
                started_at: host.started_at,
                finished_at: Some(now_iso8601()),
                ..Default::default()
            });
            Ok(version)
        })
        .await
    }

    pub(super) async fn finish_into(
        mut self,
        target_dir: Arc<WriteDirectory>,
        attributes: FileAttributes,
    ) -> Result<()> {
        self.file.flush().await?;
        let file = self.file.into_std().await;
        run_change(move |cancelled| {
            self.stage
                .publish_into(&target_dir, &file, &self.path, attributes, cancelled)
        })
        .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::node::{
        context::{NodeContextOptions, NodeKind},
        ticket::TicketKeys,
    };
    use std::os::unix::fs::PermissionsExt;

    fn context(home: &Path) -> Arc<NodeContext> {
        NodeContext::new(NodeContextOptions {
            kind: NodeKind::Standalone,
            desktop_version: None,
            keys: TicketKeys::from_static(Default::default()),
            directories: Arc::new(DirectoryBrowser::new(home.to_owned())),
            node_id: None,
        })
    }

    fn native(ctx: &NodeContext) -> Native<'_> {
        Native {
            ctx,
            labels: ActivityLabels::default(),
        }
    }

    #[tokio::test]
    async fn uploads_refresh_aliases_and_inherited_rules_but_keep_independent_searches() {
        let Some(home) = okou_node_test_support::search_test_home().unwrap() else {
            return;
        };
        fs::write(
            home.join(".gitconfig"),
            "[core]\nexcludesfile = ~/rules/global\n",
        )
        .unwrap();
        let ctx = context(&home);
        fs::create_dir_all(home.join("a/sub")).unwrap();
        fs::create_dir(home.join("b")).unwrap();
        std::os::unix::fs::symlink(home.join("a"), home.join("alias")).unwrap();
        let search = async |path: &str| {
            native(&ctx)
                .search(path.into(), "note".into(), 10)
                .await
                .unwrap()["items"]
                .clone()
        };
        let upload = async |path: &str, contents| {
            let mut file = native(&ctx)
                .open_write(path.into(), WriteMode::Replace)
                .await
                .unwrap();
            file.append(Bytes::from_static(contents)).await.unwrap();
            file.commit().await.unwrap();
        };
        for root in ["~/a", "~/a/sub", "~/alias/sub", "~/b"] {
            assert_eq!(search(root).await, serde_json::json!([]));
        }
        let check_b = async || {
            let before = ctx.fs_index.scans();
            assert_eq!(search("~/b").await, serde_json::json!([]));
            assert_eq!(ctx.fs_index.scans(), before);
        };
        upload("~/alias/sub/note", b"hello").await;
        assert_eq!(search("~/a").await[0]["path"], "sub/note");
        assert_eq!(search("~/a/sub").await[0]["path"], "note");
        assert_eq!(search("~/alias/sub").await[0]["path"], "note");
        check_b().await;

        // Another application can create a directory after the walk. The
        // next node upload there must be visible even through a root alias.
        fs::create_dir(home.join("a/sub/new")).unwrap();
        upload("~/a/sub/new/note", b"hello").await;
        assert_eq!(search("~/alias/sub").await.as_array().unwrap().len(), 2);

        // Moving the same workspace into a replacement parent preserves the
        // workspace inode, but the new parent's rules still apply to it.
        fs::rename(home.join("a"), home.join("previous")).unwrap();
        fs::create_dir(home.join("a")).unwrap();
        fs::rename(home.join("previous/sub"), home.join("a/sub")).unwrap();
        upload("~/a/.gitignore", b"note\n").await;
        assert_eq!(search("~/alias/sub").await, serde_json::json!([]));
        check_b().await;

        // A deployment can switch the workspace link between two releases.
        fs::create_dir_all(home.join("next/sub")).unwrap();
        std::os::unix::fs::symlink(home.join("next"), home.join("switch")).unwrap();
        fs::rename(home.join("switch"), home.join("alias")).unwrap();
        upload("~/next/sub/new-note", b"").await;
        assert_eq!(search("~/alias/sub").await[0]["path"], "new-note");

        fs::write(home.join("b/note"), "").unwrap();
        upload("~/b/another-note", b"").await;
        assert_eq!(search("~/b").await.as_array().unwrap().len(), 2);

        // Move the project and leave a link at its old address. Both the
        // requested path and the opened directory identity stay the same.
        fs::create_dir(home.join("archive")).unwrap();
        fs::rename(home.join("b"), home.join("archive/b")).unwrap();
        std::os::unix::fs::symlink(home.join("archive/b"), home.join("b")).unwrap();
        upload("~/archive/.gitignore", b"note\n").await;
        assert_eq!(
            search("~/b").await,
            serde_json::json!([{"path":"another-note","kind":"file"}])
        );
        upload("~/archive/.gitignore", b"").await;
        assert_eq!(search("~/b").await.as_array().unwrap().len(), 2);

        // The configured parent did not exist during the last scan. Write
        // through a different name both before and after it has been indexed.
        fs::create_dir(home.join("rules")).unwrap();
        std::os::unix::fs::symlink(home.join("rules"), home.join("other")).unwrap();
        upload("~/other/global", b"*note\n").await;
        assert_eq!(search("~/b").await, serde_json::json!([]));
        upload("~/other/global", b"").await;
        assert_eq!(search("~/b").await.as_array().unwrap().len(), 2);

        // Neither a sibling nor a namesake of a Git input changes the rules.
        let before = ctx.fs_index.scans();
        for path in [
            "~/other/sidecar",
            "~/next/config",
            "~/next/global",
            "~/next/exclude",
        ] {
            upload(path, b"").await;
            assert_eq!(search("~/b").await.as_array().unwrap().len(), 2, "{path}");
            assert_eq!(ctx.fs_index.scans(), before, "{path}");
        }

        // A config sync can replace an existing rule directory between uploads.
        fs::rename(home.join("rules"), home.join("old-rules")).unwrap();
        fs::create_dir(home.join("rules")).unwrap();
        upload("~/other/global", b"*note\n").await;
        assert_eq!(search("~/b").await, serde_json::json!([]));

        // Another process can redirect core.excludesFile before the next PUT.
        upload("~/other/global", b"").await;
        assert_eq!(search("~/b").await.as_array().unwrap().len(), 2);
        fs::write(
            home.join(".gitconfig"),
            "[core]\nexcludesfile = ~/rules/team\n",
        )
        .unwrap();
        upload("~/other/team", b"*note\n").await;
        // A later, unrelated PUT must not hide the change to the active rules.
        upload("~/next/sidecar", b"").await;
        assert_eq!(search("~/b").await, serde_json::json!([]));
    }

    #[tokio::test]
    async fn uploads_follow_project_rule_links_installed_after_a_search() {
        let Some(tmp) = crate::node::fs_search::search_test_dir() else {
            return;
        };
        let home = tmp.path();
        let ctx = context(home);
        let rules = home.join("shared/rules");
        for dir in [
            "project/src",
            "outer/sub",
            "repo/.git/info",
            "worktree",
            "shared/info",
            "other",
        ] {
            fs::create_dir_all(home.join(dir)).unwrap();
        }
        fs::write(&rules, "").unwrap();
        let search = async |root: &str| {
            native(&ctx)
                .search(format!("~/{root}"), "note".into(), 10)
                .await
                .unwrap()["items"]
                .clone()
        };
        let roots = ["project", "outer/sub", "repo", "worktree"];
        for (root, path) in roots.into_iter().zip(["src/note", "note", "note", "note"]) {
            fs::write(home.join(root).join(path), "").unwrap();
            assert_eq!(search(root).await[0]["path"], path);
        }
        assert_eq!(search("other").await, serde_json::json!([]));
        // A checkout links the same empty rules before the file service writes them.
        for link in [
            "project/src/.ignore",
            "outer/.gitignore",
            "repo/.git/info/exclude",
            "shared/info/exclude",
        ] {
            std::os::unix::fs::symlink(&rules, home.join(link)).unwrap();
        }
        fs::write(home.join("worktree/.git"), "gitdir: ../shared\n").unwrap();
        let mut file = native(&ctx)
            .open_write("~/shared/rules".into(), WriteMode::Replace)
            .await
            .unwrap();
        file.append(Bytes::from_static(b"note\n")).await.unwrap();
        file.commit().await.unwrap();
        // Reusing one snapshot cannot validate the other workspaces' local rules.
        let before = ctx.fs_index.scans();
        assert_eq!(search("other").await, serde_json::json!([]));
        assert_eq!(ctx.fs_index.scans(), before);
        for root in roots {
            assert_eq!(search(root).await, serde_json::json!([]), "{root}");
        }
    }

    #[tokio::test]
    async fn uploads_can_change_rules_outside_the_walk() {
        let Some(tmp) = crate::node::fs_search::search_test_dir() else {
            return;
        };
        let home = tmp.path();
        let ctx = context(home);
        for dir in ["linked", "repo/.git/info", "repo/src", "parent/sub"] {
            fs::create_dir_all(home.join(dir)).unwrap();
        }
        fs::write(home.join("rules"), "").unwrap();
        std::os::unix::fs::symlink(home.join("rules"), home.join("linked/.ignore")).unwrap();
        for (root, rule) in [
            ("linked", "rules"),
            // Both repositories are outside the workspace. Only one exists at warm-up.
            ("repo/src", "repo/.git/info/exclude"),
            ("parent/sub", "parent/.git/info/exclude"),
        ] {
            fs::write(home.join(root).join("note"), "").unwrap();
            let search = async || {
                native(&ctx)
                    .search(format!("~/{root}"), "note".into(), 10)
                    .await
                    .unwrap()
            };
            assert_eq!(search().await["items"][0]["path"], "note");
            // Git can initialize a repository above a warm workspace.
            fs::create_dir_all(home.join(rule).parent().unwrap()).unwrap();
            let mut file = native(&ctx)
                .open_write(format!("~/{rule}"), WriteMode::Replace)
                .await
                .unwrap();
            file.append(Bytes::from_static(b"note\n")).await.unwrap();
            file.commit().await.unwrap();
            assert_eq!(search().await["items"], serde_json::json!([]));
        }
    }

    fn deep_home(tmp: &Path) -> PathBuf {
        let mut home = tmp.canonicalize().unwrap();
        // Leave six bytes for a name, the separator and the terminating NUL.
        let length = libc::PATH_MAX as usize - 8;
        while length - home.as_os_str().len() > 240 {
            home.push("d".repeat(199));
        }
        home.push("d".repeat(length - home.as_os_str().len() - 1));
        fs::create_dir_all(&home).unwrap();
        home
    }

    #[test]
    fn recursive_removal_stops_when_an_open_directory_moves() {
        for relative in ["parent", "parent/tree", "parent/tree/child"] {
            let tmp = tempfile::tempdir().unwrap();
            let root = tmp.path();
            let tree = root.join("parent/tree");
            let child = tree.join("child");
            fs::create_dir_all(&child).unwrap();
            for name in ["a", "b"] {
                fs::write(child.join(name), "original").unwrap();
            }
            let moving = root.join(relative);
            let saved = root.join("saved");
            let mut removed = 0;
            let result = remove_tree(&tree, None, &CancellationToken::new(), || {
                removed += 1;
                if removed == 1 {
                    fs::rename(&moving, &saved).unwrap();
                    fs::create_dir_all(&child).unwrap();
                    fs::write(child.join("new"), "replacement").unwrap();
                }
            });
            assert_eq!(removed, 1, "moved {relative}");
            assert!(matches!(
                result,
                Err(Error::Conflict(Conflict::DirectoryChanged))
            ));
            let retained = saved.join(child.strip_prefix(&moving).unwrap());
            let file = fs::read_dir(retained).unwrap().next().unwrap().unwrap();
            assert_eq!(fs::read(file.path()).unwrap(), b"original");
            assert_eq!(fs::read(child.join("new")).unwrap(), b"replacement");
        }
    }

    #[tokio::test]
    async fn recursive_removal_checks_descendants_beyond_the_path_limit() {
        use rustix::fs::{Mode, OFlags, mkdirat, openat};

        let tmp = tempfile::tempdir().unwrap();
        let home = deep_home(tmp.path());
        let tree = home.join("tree");
        fs::create_dir(&tree).unwrap();
        let dir = fs::File::open(&tree).unwrap();
        mkdirat(&dir, "child", Mode::RWXU).unwrap();
        openat(
            &dir,
            "child/note",
            OFlags::CREATE | OFlags::WRONLY,
            Mode::RWXU,
        )
        .unwrap();

        let ctx = context(&home);
        native(&ctx)
            .mutate(Mutation::Remove {
                path: "~/tree".into(),
                recursive: true,
            })
            .await
            .unwrap();
        assert!(!tree.exists());
    }

    #[tokio::test]
    async fn recursive_changes_protect_home_and_active_uploads() {
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path().join("home");
        let work = home.join("work");
        fs::create_dir_all(&work).unwrap();
        let ctx = context(&home);
        let mut upload = native(&ctx)
            .open_write("~/work/note".into(), WriteMode::Create)
            .await
            .unwrap();
        upload.append(Bytes::from_static(b"new")).await.unwrap();
        for (path, status) in [
            (dir.path().display().to_string(), 403),
            ("~/work".to_owned(), 409),
        ] {
            let error = native(&ctx)
                .mutate(Mutation::Remove {
                    path,
                    recursive: true,
                })
                .await
                .err()
                .unwrap();
            if status == 409 {
                assert!(matches!(error, Error::Conflict(Conflict::ActiveUpload)));
            }
            assert_eq!(error.response().status(), status);
        }
        let stage = upload.stage.id;
        upload.commit().await.unwrap();
        assert!(!active_uploads().contains(&stage));
        assert_eq!(fs::read(work.join("note")).unwrap(), b"new");
    }

    #[test]
    fn cancelled_requests_leave_queued_file_changes_untouched() {
        let home = tempfile::tempdir().unwrap();
        let note = home.path().join("note");
        let draft = home.path().join("draft");
        let saved = home.path().join("saved");
        fs::write(&note, "keep").unwrap();
        fs::write(&draft, "draft").unwrap();
        fs::write(&saved, "original").unwrap();
        let runtime = tokio::runtime::Builder::new_current_thread()
            .max_blocking_threads(1)
            .build()
            .unwrap();
        runtime.block_on(async {
            let ctx = context(home.path());
            let upload = native(&ctx)
                .open_write("~/saved".into(), WriteMode::Replace)
                .await
                .unwrap();
            // Hold the only blocking worker until all request futures are dropped.
            let (release, gate) = std::sync::mpsc::channel();
            let worker = tokio::task::spawn_blocking(move || gate.recv());
            assert!(futures_util::poll!(Box::pin(upload.commit())).is_pending());
            for change in [
                Mutation::Mkdir {
                    path: "~/new/sub".into(),
                    parents: true,
                },
                Mutation::Remove {
                    path: "~/note".into(),
                    recursive: false,
                },
                Mutation::Rename {
                    source: "~/draft".into(),
                    destination: "~/moved".into(),
                    overwrite: false,
                },
            ] {
                assert!(futures_util::poll!(Box::pin(native(&ctx).mutate(change))).is_pending());
            }
            release.send(()).unwrap();
            worker.await.unwrap().unwrap();
            tokio::task::spawn_blocking(|| ()).await.unwrap();
        });
        assert_eq!(fs::read(saved).unwrap(), b"original");
        assert_eq!(fs::read(note).unwrap(), b"keep");
        assert_eq!(fs::read(draft).unwrap(), b"draft");
        assert_eq!(fs::read_dir(home.path()).unwrap().count(), 3);
    }

    #[tokio::test]
    async fn entries_omit_names_that_exceed_the_path_limit_after_home_expansion() {
        use rustix::fs::{Mode, OFlags, openat};

        let tmp = tempfile::tempdir().unwrap();
        let home = deep_home(tmp.path());
        // A directory can contain names that fit only when opened relative to it.
        let dir = fs::File::open(&home).unwrap();
        for name in ["abcdef", "abcdefg"] {
            openat(
                &dir,
                name,
                OFlags::CREATE | OFlags::WRONLY,
                Mode::RUSR | Mode::WUSR,
            )
            .unwrap();
        }

        let ctx = context(&home);
        let page = super::Page::parse(&"/v1/fs/entries?path=~".parse().unwrap()).unwrap();
        let listing = native(&ctx).entries("~".into(), page).await.unwrap();
        assert_eq!(listing["incomplete"], true);
        assert_eq!(listing["entries"].as_array().unwrap().len(), 1);
        let path = listing["entries"][0]["path"].as_str().unwrap();
        assert_eq!(path, "~/abcdef");
        assert_eq!(
            native(&ctx).stat(path.to_owned()).await.unwrap().name,
            "abcdef"
        );
    }

    #[tokio::test]
    async fn uploads_use_the_destination_length_even_when_the_staging_name_is_longer() {
        let tmp = tempfile::tempdir().unwrap();
        let home = deep_home(tmp.path());
        let ctx = context(&home);
        let path = home.join("abcdef");
        let write = async |name: &str, mode, data| {
            let mut upload = native(&ctx).open_write(name.into(), mode).await?;
            upload.append(Bytes::from_static(data)).await?;
            upload.commit().await
        };

        write("~/abcdef", WriteMode::Create, b"old").await.unwrap();
        assert!(matches!(
            write("~/abcdef", WriteMode::Create, b"other").await,
            Err(Error::Conflict(_))
        ));
        assert_eq!(fs::read(&path).unwrap(), b"old");
        fs::set_permissions(&path, fs::Permissions::from_mode(0o750)).unwrap();
        write("~/abcdef", WriteMode::Replace, b"new").await.unwrap();
        assert_eq!(fs::read(&path).unwrap(), b"new");
        assert_eq!(path.metadata().unwrap().mode() & 0o777, 0o750);
        assert!(matches!(
            write("~/abcdefg", WriteMode::Create, b"too long").await,
            Err(Error::BadRequest(_))
        ));
        assert_eq!(fs::read_dir(home).unwrap().count(), 1);
    }

    #[tokio::test]
    async fn replacement_works_with_read_only_staging_permissions() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("note");
        fs::write(&path, b"previous").unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o750)).unwrap();
        let ctx = context(dir.path());
        let mut upload = native(&ctx)
            .open_write("~/note".into(), WriteMode::Replace)
            .await
            .unwrap();
        // Model a 0222 umask without changing the mask of concurrent tests.
        upload
            .file
            .set_permissions(fs::Permissions::from_mode(0o400))
            .await
            .unwrap();
        upload.append(Bytes::from_static(b"new")).await.unwrap();
        upload.commit().await.unwrap();

        assert_eq!(fs::read(&path).unwrap(), b"new");
        assert_eq!(path.metadata().unwrap().mode() & 0o777, 0o750);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[tokio::test]
    async fn interrupted_uploads_clean_up_after_the_parent_is_renamed() {
        let home = tempfile::tempdir().unwrap();
        let ctx = context(home.path());
        let parent = home.path().join("drafts");
        let moved = home.path().join("archive");
        fs::create_dir(&parent).unwrap();
        fs::write(parent.join("note"), b"original").unwrap();
        let mut upload = native(&ctx)
            .open_write("~/drafts/note".into(), WriteMode::Replace)
            .await
            .unwrap();
        upload.append(Bytes::from_static(b"new")).await.unwrap();
        let cancelled = native(&ctx)
            .open_write("~/drafts/other".into(), WriteMode::Create)
            .await
            .unwrap();
        native(&ctx)
            .mutate(Mutation::Rename {
                source: "~/drafts".into(),
                destination: "~/archive".into(),
                overwrite: false,
            })
            .await
            .unwrap();
        fs::create_dir(&parent).unwrap();

        drop(cancelled);
        assert!(upload.commit().await.is_err());
        assert_eq!(fs::read(moved.join("note")).unwrap(), b"original");
        assert_eq!(fs::read_dir(&parent).unwrap().count(), 0);
        assert_eq!(fs::read_dir(&moved).unwrap().count(), 1);
    }

    #[test]
    fn storage_capacity_errors_have_a_distinct_reason() {
        for code in [libc::ENOSPC, libc::EDQUOT] {
            let err = Error::from(io::Error::from_raw_os_error(code));
            let (status, error) = err.details();
            assert_eq!(status, 507);
            assert_eq!(error["reason"], "insufficient_space");
        }
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn mkdir_tracks_ancestors_created_before_the_leaf_fails() {
        let tmp = tempfile::tempdir().unwrap();
        let ctx = context(tmp.path());
        let path = format!("~/new/{}", "x".repeat(256));
        for partial in [true, false] {
            let err = native(&ctx)
                .mutate(Mutation::Mkdir {
                    path: path.clone(),
                    parents: true,
                })
                .await
                .err()
                .unwrap();
            let (status, error) = err.details();
            assert_eq!(status, 400);
            assert_eq!(error.get("partial").is_some(), partial);
            assert!(tmp.path().join("new").is_dir());
        }
    }

    #[test]
    fn read_only_filesystem_denies_writes() {
        let error = Error::from(io::Error::from_raw_os_error(libc::EROFS));
        assert_eq!(error.response().status(), hyper::StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn only_one_upload_can_replace_the_same_version() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("note");
        fs::write(&path, b"first").unwrap();
        let ctx = context(dir.path());
        let open = async || native(&ctx).open_read("~/note".into()).await.unwrap();
        let original = open().await.version().unwrap();
        let stage = async |tag: String, data| {
            let mut upload = native(&ctx)
                .open_write("~/note".into(), WriteMode::IfVersion(tag))
                .await
                .unwrap();
            upload.append(Bytes::from_static(data)).await.unwrap();
            upload
        };
        let a = stage(original.clone(), b"left!").await;
        let b = stage(original, b"right").await;
        let (left, right) = tokio::join!(a.commit(), b.commit());
        let expected = match (left, right) {
            (Ok(Some(_)), Err(Error::PreconditionFailed(Conflict::VersionMismatch))) => b"left!",
            (Err(Error::PreconditionFailed(Conflict::VersionMismatch)), Ok(Some(_))) => b"right",
            result => panic!("Unexpected conditional commits: {result:?}"),
        };
        assert_eq!(fs::read(&path).unwrap(), expected);

        let saved = open().await;
        let upload = stage(saved.version().unwrap(), b"stale").await;
        fs::write(&path, b"changed locally").unwrap();
        assert_ne!(saved.version(), open().await.version());
        assert!(matches!(
            upload.commit().await,
            Err(Error::PreconditionFailed(Conflict::VersionMismatch))
        ));
        assert_eq!(fs::read(&path).unwrap(), b"changed locally");
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[tokio::test]
    async fn a_competing_create_wins_even_after_the_upload_has_started() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("note");
        let ctx = context(dir.path());
        let mut upload = native(&ctx)
            .open_write("~/note".into(), WriteMode::Create)
            .await
            .unwrap();
        upload.append(Bytes::from_static(b"upload")).await.unwrap();
        std::fs::write(&path, b"competing").unwrap();
        assert!(matches!(upload.commit().await, Err(Error::Conflict(_))));
        assert_eq!(std::fs::read(path).unwrap(), b"competing");
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[tokio::test]
    #[cfg(target_os = "linux")]
    async fn out_of_space_during_transfer_preserves_the_destination() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("note");
        fs::write(&path, b"previous").unwrap();
        let mut stage = Destination::inspect(path.clone())
            .await
            .unwrap()
            .stage(None)
            .await
            .unwrap();
        stage.file = tokio::fs::OpenOptions::new()
            .write(true)
            .open("/dev/full")
            .await
            .unwrap();
        let result = async {
            stage.write(b"data").await?;
            stage
                .finish(Some(FileAttributes {
                    modified: std::time::UNIX_EPOCH,
                    mode: Mode::RUSR | Mode::WUSR,
                }))
                .await
        }
        .await;
        assert!(matches!(result, Err(Error::InsufficientSpace)));
        assert_eq!(fs::read(path).unwrap(), b"previous");
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn put_requires_a_successful_sync_before_publishing() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = context(dir.path());
        let mut upload = native(&ctx)
            .open_write("~/note".into(), WriteMode::Create)
            .await
            .unwrap();
        upload.append(Bytes::from_static(b"new")).await.unwrap();
        upload.file.flush().await.unwrap();

        // The write succeeded. O_PATH still names the stage but fsync fails with EBADF.
        let stage = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_PATH)
            .open(dir.path().join(&upload.stage.name))
            .unwrap();
        upload.file = tokio::fs::File::from_std(stage);
        assert!(matches!(upload.commit().await, Err(Error::Internal(_))));
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 0);
    }

    #[tokio::test]
    async fn a_deferred_write_error_preserves_the_destination() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("note");
        fs::write(&path, b"previous").unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o750)).unwrap();
        let ctx = context(dir.path());
        let mut upload = native(&ctx)
            .open_write("~/note".into(), WriteMode::Replace)
            .await
            .unwrap();
        // A read-only handle makes the OS fail the last asynchronous write.
        upload.file = tokio::fs::File::open(dir.path().join(&upload.stage.name))
            .await
            .unwrap();
        let save = async {
            upload.append(Bytes::from_static(b"new")).await?;
            upload.commit().await
        }
        .await;
        assert!(save.is_err());
        assert_eq!(fs::read(&path).unwrap(), b"previous");
        assert_eq!(path.metadata().unwrap().mode() & 0o777, 0o750);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[test]
    fn publish_tree_rejects_stale_version_and_preserves_existing_permissions() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("note");
        fs::write(&path, b"first").unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o750)).unwrap();
        let wd = WriteDirectory::pin(&path).unwrap();
        let current = Destination::inspect_in(path.clone(), wd.clone()).unwrap();
        let stale = Destination::inspect_in(path.clone(), wd).unwrap();
        let cancelled = CancellationToken::new();
        let attrs = FileAttributes {
            modified: std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_000),
            mode: Mode::from_raw_mode(0o644),
        };

        // Matching version replaces content while preserving existing mode (0o750).
        current
            .publish_named(b"second", attrs, None, &cancelled)
            .unwrap();
        assert_eq!(fs::read(&path).unwrap(), b"second");
        assert_eq!(path.metadata().unwrap().mode() & 0o777, 0o750);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);

        // Stale initial version fails closed without touching the current file or leaking a stage.
        let attrs = FileAttributes {
            modified: std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_001),
            mode: Mode::from_raw_mode(0o644),
        };
        let err = stale
            .publish_named(b"stale", attrs, None, &cancelled)
            .unwrap_err();
        assert!(matches!(
            err,
            Error::PreconditionFailed(Conflict::VersionMismatch)
        ));
        assert_eq!(fs::read(&path).unwrap(), b"second");
        assert_eq!(path.metadata().unwrap().mode() & 0o777, 0o750);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[test]
    fn creation_mask_matches_per_file_probe_across_mixed_modes() {
        let dir = tempfile::tempdir().unwrap();
        let per_file_dir = dir.path().join("per_file");
        let masked_dir = dir.path().join("masked");
        fs::create_dir(&per_file_dir).unwrap();
        fs::create_dir(&masked_dir).unwrap();

        let cases = [
            ("regular", Mode::from_raw_mode(0o644)),
            ("exec", Mode::from_raw_mode(0o755)),
            ("readonly", Mode::from_raw_mode(0o444)),
            ("none", Mode::empty()),
        ];
        let mut union = Mode::empty();
        for (_, mode) in cases {
            union |= mode;
        }
        let wd_per = WriteDirectory::pin(&per_file_dir.join("regular")).unwrap();
        let wd_masked = WriteDirectory::pin(&masked_dir.join("regular")).unwrap();
        let mask = StagedFile::probe_creation_mask(&wd_masked, union).unwrap();
        let cancelled = CancellationToken::new();
        let modified = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_000);

        for (name, mode) in cases {
            let p1 = per_file_dir.join(name);
            Destination {
                path: p1.clone(),
                existing: None,
                directory: wd_per.clone(),
            }
            .publish_named(b"data", FileAttributes { modified, mode }, None, &cancelled)
            .unwrap();

            let p2 = masked_dir.join(name);
            Destination {
                path: p2.clone(),
                existing: None,
                directory: wd_masked.clone(),
            }
            .publish_named(
                b"data",
                FileAttributes { modified, mode },
                Some(mask),
                &cancelled,
            )
            .unwrap();

            assert_eq!(
                p1.metadata().unwrap().mode() & 0o777,
                p2.metadata().unwrap().mode() & 0o777,
                "effective mode mismatch for {name}"
            );
        }
        assert_eq!(fs::read_dir(&per_file_dir).unwrap().count(), cases.len());
        assert_eq!(fs::read_dir(&masked_dir).unwrap().count(), cases.len());
        // Restore write permissions on 0o000/0o444 files so TempDir cleanup succeeds everywhere.
        for (name, _) in cases {
            let _ = fs::set_permissions(per_file_dir.join(name), fs::Permissions::from_mode(0o600));
            let _ = fs::set_permissions(masked_dir.join(name), fs::Permissions::from_mode(0o600));
        }
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn sync_volumes_flushes_pinned_directories_and_honors_cancellation() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("note");
        let wd = WriteDirectory::pin(&path).unwrap();
        let active = CancellationToken::new();
        sync_volumes(vec![wd.handle.try_clone().unwrap()], &active).unwrap();

        let cancelled = CancellationToken::new();
        cancelled.cancel();
        assert!(matches!(
            sync_volumes(vec![wd.handle.try_clone().unwrap()], &cancelled),
            Err(Error::PermissionDenied)
        ));
    }

    #[test]
    fn check_stat_location_rejects_non_directory_even_with_matching_id() {
        use rustix::fs::{AtFlags, CWD, statat};

        let dir = tempfile::tempdir().unwrap();
        let sub = dir.path().join("sub");
        let link = dir.path().join("link");
        fs::create_dir(&sub).unwrap();
        std::os::unix::fs::symlink(&sub, &link).unwrap();

        let dir_stat = statat(CWD, &sub, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let (dir_dev, dir_ino) = stat_id(&dir_stat);
        assert!(check_stat_location(&dir_stat, dir_dev, dir_ino).is_ok());

        let link_stat = statat(CWD, &link, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let (link_dev, link_ino) = stat_id(&link_stat);
        assert!(matches!(
            check_stat_location(&link_stat, link_dev, link_ino),
            Err(Error::Conflict(Conflict::DirectoryChanged))
        ));
    }

    #[test]
    fn publish_group_handles_mixed_new_and_existing_files() {
        let dir = tempfile::tempdir().unwrap();
        let existing_a = dir.path().join("existing-a");
        let existing_b = dir.path().join("existing-b");
        let new_a = dir.path().join("new-a");
        let new_b = dir.path().join("new-b");
        fs::write(&existing_a, b"old-a").unwrap();
        let old_reader = fs::File::open(&existing_a).unwrap();
        fs::set_permissions(&existing_a, fs::Permissions::from_mode(0o750)).unwrap();
        fs::write(&existing_b, b"old-b").unwrap();
        fs::set_permissions(&existing_b, fs::Permissions::from_mode(0o640)).unwrap();

        let wd = WriteDirectory::pin(&existing_a).unwrap();
        let cancelled = CancellationToken::new();
        let modified = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_100);
        let batch = vec![
            (
                Destination::inspect_in(existing_a.clone(), wd.clone()).unwrap(),
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o644),
                },
                Bytes::from_static(b"updated-a"),
            ),
            (
                Destination::inspect_in(new_a.clone(), wd.clone()).unwrap(),
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o644),
                },
                Bytes::from_static(b"created-a"),
            ),
            (
                Destination::inspect_in(existing_b.clone(), wd.clone()).unwrap(),
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o600),
                },
                Bytes::from_static(b"updated-b"),
            ),
            (
                Destination::inspect_in(new_b.clone(), wd).unwrap(),
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o755),
                },
                Bytes::from_static(b"created-b"),
            ),
        ];
        publish_group(batch.into_iter(), None, &cancelled).unwrap();

        assert_eq!(io::read_to_string(old_reader).unwrap(), "old-a");
        assert_eq!(fs::read(&existing_a).unwrap(), b"updated-a");
        assert_eq!(existing_a.metadata().unwrap().mode() & 0o777, 0o750);
        assert_eq!(fs::read(&existing_b).unwrap(), b"updated-b");
        assert_eq!(existing_b.metadata().unwrap().mode() & 0o777, 0o640);
        assert_eq!(fs::read(&new_a).unwrap(), b"created-a");
        assert_eq!(fs::read(&new_b).unwrap(), b"created-b");
        assert_eq!(existing_a.metadata().unwrap().modified().unwrap(), modified);
        assert_eq!(new_a.metadata().unwrap().modified().unwrap(), modified);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 4);
    }

    #[test]
    fn publish_group_cleans_up_unpublished_stages_on_mid_group_failure() {
        let dir = tempfile::tempdir().unwrap();
        let sub = dir.path().join("batch");
        fs::create_dir(&sub).unwrap();
        let first = sub.join("01-first");
        let stale = sub.join("02-stale");
        let readonly = sub.join("03-readonly");
        let trailing = sub.join("04-trailing");
        fs::write(&first, b"v1-first").unwrap();
        fs::write(&stale, b"v1-stale").unwrap();
        fs::write(&readonly, b"v1-ro").unwrap();
        fs::set_permissions(&readonly, fs::Permissions::from_mode(0o444)).unwrap();
        fs::write(&trailing, b"v1-trailing").unwrap();

        let wd = WriteDirectory::pin(&first).unwrap();
        let cancelled = CancellationToken::new();
        let modified = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_200);
        let d_first = Destination::inspect_in(first.clone(), wd.clone()).unwrap();
        let d_stale = Destination::inspect_in(stale.clone(), wd.clone()).unwrap();
        let d_trailing = Destination::inspect_in(trailing.clone(), wd.clone()).unwrap();

        // Mutate `stale` after inspection so Phase 3 rejects it with VersionMismatch.
        fs::write(&stale, b"competing-writer").unwrap();
        let err = publish_group(
            vec![
                (
                    d_first,
                    FileAttributes {
                        modified,
                        mode: Mode::from_raw_mode(0o644),
                    },
                    Bytes::from_static(b"v2-first"),
                ),
                (
                    d_stale,
                    FileAttributes {
                        modified,
                        mode: Mode::from_raw_mode(0o644),
                    },
                    Bytes::from_static(b"v2-stale"),
                ),
                (
                    d_trailing,
                    FileAttributes {
                        modified,
                        mode: Mode::from_raw_mode(0o644),
                    },
                    Bytes::from_static(b"v2-trailing"),
                ),
            ]
            .into_iter(),
            None,
            &cancelled,
        )
        .unwrap_err();
        assert!(matches!(
            err,
            Error::PreconditionFailed(Conflict::VersionMismatch)
        ));
        assert_eq!(fs::read(&first).unwrap(), b"v2-first");
        assert_eq!(fs::read(&stale).unwrap(), b"competing-writer");
        assert_eq!(fs::read(&trailing).unwrap(), b"v1-trailing");
        assert_eq!(fs::read_dir(&sub).unwrap().count(), 4);

        // Read-only existing target must also be rejected cleanly without leaking stages.
        let d_ro = Destination::inspect_in(readonly.clone(), wd.clone()).unwrap();
        let d_trailing_2 = Destination::inspect_in(trailing.clone(), wd).unwrap();
        let err = publish_group(
            vec![
                (
                    d_ro,
                    FileAttributes {
                        modified,
                        mode: Mode::from_raw_mode(0o644),
                    },
                    Bytes::from_static(b"v2-ro"),
                ),
                (
                    d_trailing_2,
                    FileAttributes {
                        modified,
                        mode: Mode::from_raw_mode(0o644),
                    },
                    Bytes::from_static(b"v3-trailing"),
                ),
            ]
            .into_iter(),
            None,
            &cancelled,
        )
        .unwrap_err();
        assert!(matches!(err, Error::PermissionDenied));
        assert_eq!(fs::read(&readonly).unwrap(), b"v1-ro");
        assert_eq!(fs::read(&trailing).unwrap(), b"v1-trailing");
        assert_eq!(fs::read_dir(&sub).unwrap().count(), 4);

        // Restore mode and confirm remove_tree sees no lingering or active staging files.
        fs::set_permissions(&readonly, fs::Permissions::from_mode(0o600)).unwrap();
        remove_tree(&sub, None, &cancelled, || {}).unwrap();
        assert!(!sub.exists());
    }

    #[test]
    fn publish_group_honors_cancellation_without_partial_writes_or_leaked_stages() {
        struct CancelAfterFirst {
            items: std::vec::IntoIter<BufferedFile>,
            cancelled: CancellationToken,
            yielded: usize,
        }

        impl Iterator for CancelAfterFirst {
            type Item = BufferedFile;

            fn next(&mut self) -> Option<Self::Item> {
                if self.yielded == 1 {
                    self.cancelled.cancel();
                }
                self.yielded += 1;
                self.items.next()
            }

            fn size_hint(&self) -> (usize, Option<usize>) {
                self.items.size_hint()
            }
        }

        impl ExactSizeIterator for CancelAfterFirst {}

        let dir = tempfile::tempdir().unwrap();
        let sub = dir.path().join("cancel");
        fs::create_dir(&sub).unwrap();
        let existing = sub.join("existing");
        let fresh = sub.join("fresh");
        fs::write(&existing, b"keep-me").unwrap();
        fs::set_permissions(&existing, fs::Permissions::from_mode(0o750)).unwrap();
        let wd = WriteDirectory::pin(&existing).unwrap();
        let modified = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_300);

        let cancelled = CancellationToken::new();
        let items = vec![
            (
                Destination::inspect_in(existing.clone(), wd.clone()).unwrap(),
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o644),
                },
                Bytes::from_static(b"should-not-publish"),
            ),
            (
                Destination::inspect_in(fresh.clone(), wd).unwrap(),
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o644),
                },
                Bytes::from_static(b"should-not-create"),
            ),
        ];
        // Cancels after item 0 is staged into a StagedFile on Linux, exercising
        // mid-group cancellation cleanup before Phase 2/3 publish.
        let err = publish_group(
            CancelAfterFirst {
                items: items.into_iter(),
                cancelled: cancelled.clone(),
                yielded: 0,
            },
            None,
            &cancelled,
        )
        .unwrap_err();
        assert!(matches!(err, Error::PermissionDenied));
        #[cfg(target_os = "linux")]
        assert_eq!(fs::read(&existing).unwrap(), b"keep-me");
        assert_eq!(existing.metadata().unwrap().mode() & 0o777, 0o750);
        assert!(!fresh.exists());
        assert_eq!(fs::read_dir(&sub).unwrap().count(), 1);
        let active = CancellationToken::new();
        remove_tree(&sub, None, &active, || {}).unwrap();
        assert!(!sub.exists());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn publish_group_pre_fsync_preserve_access_catches_chmod_unlink_and_parent_move() {
        let dir = tempfile::tempdir().unwrap();
        let modified = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_400);
        let cancelled = CancellationToken::new();

        // Case 1: concurrent chmod after inspection changes ctime -> VersionMismatch.
        let sub1 = dir.path().join("chmod_race");
        fs::create_dir(&sub1).unwrap();
        let target1 = sub1.join("file.txt");
        fs::write(&target1, b"original").unwrap();
        fs::set_permissions(&target1, fs::Permissions::from_mode(0o640)).unwrap();
        let wd1 = WriteDirectory::pin(&target1).unwrap();
        let d1 = Destination::inspect_in(target1.clone(), wd1).unwrap();
        fs::set_permissions(&target1, fs::Permissions::from_mode(0o444)).unwrap();
        let err = publish_group(
            vec![(
                d1,
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o644),
                },
                Bytes::from_static(b"overwrite"),
            )]
            .into_iter(),
            None,
            &cancelled,
        )
        .unwrap_err();
        assert!(matches!(
            err,
            Error::PreconditionFailed(Conflict::VersionMismatch)
        ));
        assert_eq!(fs::read(&target1).unwrap(), b"original");
        assert_eq!(target1.metadata().unwrap().mode() & 0o777, 0o444);
        assert_eq!(fs::read_dir(&sub1).unwrap().count(), 1);
        fs::set_permissions(&target1, fs::Permissions::from_mode(0o600)).unwrap();

        // Case 2: concurrent unlink after inspection -> VersionMismatch (not NotFound).
        let sub2 = dir.path().join("unlink_race");
        fs::create_dir(&sub2).unwrap();
        let target2 = sub2.join("gone.txt");
        fs::write(&target2, b"original").unwrap();
        let wd2 = WriteDirectory::pin(&target2).unwrap();
        let d2 = Destination::inspect_in(target2.clone(), wd2).unwrap();
        fs::remove_file(&target2).unwrap();
        let err = publish_group(
            vec![(
                d2,
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o644),
                },
                Bytes::from_static(b"overwrite"),
            )]
            .into_iter(),
            None,
            &cancelled,
        )
        .unwrap_err();
        assert!(matches!(
            err,
            Error::PreconditionFailed(Conflict::VersionMismatch)
        ));
        assert!(!target2.exists());
        assert_eq!(fs::read_dir(&sub2).unwrap().count(), 0);

        // Case 3a: concurrent parent move away without replacement -> NotFound.
        let sub3 = dir.path().join("moved_parent");
        let moved = dir.path().join("moved_elsewhere");
        fs::create_dir(&sub3).unwrap();
        let target3 = sub3.join("note.txt");
        fs::write(&target3, b"original").unwrap();
        let wd3 = WriteDirectory::pin(&target3).unwrap();
        let d3 = Destination::inspect_in(target3.clone(), wd3).unwrap();
        fs::rename(&sub3, &moved).unwrap();
        let err = publish_group(
            vec![(
                d3,
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o644),
                },
                Bytes::from_static(b"overwrite"),
            )]
            .into_iter(),
            None,
            &cancelled,
        )
        .unwrap_err();
        assert!(matches!(err, Error::NotFound(_)));
        assert_eq!(fs::read(moved.join("note.txt")).unwrap(), b"original");
        assert_eq!(fs::read_dir(&moved).unwrap().count(), 1);

        // Case 3b: concurrent parent move and replacement -> DirectoryChanged.
        let sub4 = dir.path().join("replaced_parent");
        let moved4 = dir.path().join("replaced_elsewhere");
        fs::create_dir(&sub4).unwrap();
        let target4 = sub4.join("note.txt");
        fs::write(&target4, b"original").unwrap();
        let wd4 = WriteDirectory::pin(&target4).unwrap();
        let d4 = Destination::inspect_in(target4.clone(), wd4).unwrap();
        fs::rename(&sub4, &moved4).unwrap();
        fs::create_dir(&sub4).unwrap();
        let err = publish_group(
            vec![(
                d4,
                FileAttributes {
                    modified,
                    mode: Mode::from_raw_mode(0o644),
                },
                Bytes::from_static(b"overwrite"),
            )]
            .into_iter(),
            None,
            &cancelled,
        )
        .unwrap_err();
        assert!(matches!(err, Error::Conflict(Conflict::DirectoryChanged)));
        assert_eq!(fs::read(moved4.join("note.txt")).unwrap(), b"original");
        assert_eq!(fs::read_dir(&sub4).unwrap().count(), 0);
        assert_eq!(fs::read_dir(&moved4).unwrap().count(), 1);
    }
}
