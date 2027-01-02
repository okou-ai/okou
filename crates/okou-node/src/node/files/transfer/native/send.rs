use super::{
    Conflict, EntryRef, Error, FD_POOL, FileVersion, HeldFd, LeafArena, LeafRef, MAX_DEPTH,
    MAX_ENTRIES, MAX_HEADER_BYTES, ManifestEncoder, Offer, Requests, ReuseBudget, Stats,
    TransferError, VERIFY_DIRFD_THRESHOLD, block, check_name, data_batches, delta, file_weight,
    files, frame, more_frames, native, open_verify_dir, partition_by_weight, payload_weight,
    read_requests, run_shards, stream,
};
use crate::node::files::transfer::{LocalFile, Plan, Stamp, verify_version};
use rustix::fs::{AtFlags, CWD, FileType, Mode, OFlags, Stat, fstat, openat, readlinkat, statat};
use std::{
    collections::VecDeque,
    ffi::CStr,
    fs, io,
    os::fd::{AsFd, BorrowedFd},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt};

#[cfg(target_os = "linux")]
const GETDENTS_INITIAL_BYTES: usize = 8 * 1024;
#[cfg(target_os = "linux")]
const GETDENTS_MAX_BYTES: usize = 1024 * 1024;

#[cfg(target_os = "linux")]
struct DirScratch {
    getdents_buf: Vec<u8>,
    buf_pool: Vec<Vec<u8>>,
}

#[cfg(target_os = "linux")]
impl DirScratch {
    fn new() -> Self {
        Self {
            getdents_buf: Vec::with_capacity(GETDENTS_INITIAL_BYTES),
            buf_pool: Vec::new(),
        }
    }

    fn take_dir_buf(&mut self) -> Vec<u8> {
        self.buf_pool.pop().unwrap_or_default()
    }

    fn recycle_dir_buf(&mut self, mut buf: Vec<u8>) {
        if self.buf_pool.len() < MAX_DEPTH && buf.capacity() <= 64 * 1024 {
            buf.clear();
            self.buf_pool.push(buf);
        }
    }
}

#[cfg(not(target_os = "linux"))]
struct DirScratch;

#[cfg(not(target_os = "linux"))]
impl DirScratch {
    fn new() -> Self {
        Self
    }
}

#[cfg(target_os = "linux")]
fn encode_file_type(kind: FileType) -> u8 {
    match kind {
        FileType::Directory => 1,
        FileType::RegularFile => 2,
        FileType::Symlink => 3,
        _ => 0,
    }
}

#[cfg(target_os = "linux")]
fn decode_file_type(tag: u8) -> FileType {
    match tag {
        1 => FileType::Directory,
        2 => FileType::RegularFile,
        3 => FileType::Symlink,
        _ => FileType::Unknown,
    }
}

#[cfg(target_os = "linux")]
struct DirEntries {
    fd: fs::File,
    buf: Vec<u8>,
    pos: usize,
    eof: bool,
}

#[cfg(target_os = "linux")]
impl DirEntries {
    fn new(file: fs::File, scratch: &mut DirScratch) -> io::Result<Self> {
        let mut buf = scratch.take_dir_buf();
        buf.clear();
        Ok(Self {
            fd: file,
            buf,
            pos: 0,
            eof: false,
        })
    }

    fn fd(&self) -> io::Result<BorrowedFd<'_>> {
        Ok(self.fd.as_fd())
    }

    fn next_entry(
        &mut self,
        scratch: &mut DirScratch,
        out_leaf: &mut Vec<u8>,
    ) -> io::Result<Option<FileType>> {
        use rustix::{fs::RawDir, io::Errno};

        let getdents_buf = &mut scratch.getdents_buf;
        while self.pos >= self.buf.len() {
            if self.eof {
                return Ok(None);
            }
            self.buf.clear();
            self.pos = 0;
            loop {
                let need_grow = {
                    let mut raw = RawDir::new(&self.fd, getdents_buf.spare_capacity_mut());
                    match raw.next() {
                        None => {
                            self.eof = true;
                            false
                        }
                        Some(Err(Errno::INVAL)) => true,
                        Some(Err(err)) => return Err(err.into()),
                        Some(Ok(first)) => {
                            push_raw_entry(&mut self.buf, &first);
                            while !raw.is_buffer_empty() {
                                match raw.next() {
                                    Some(Ok(entry)) => push_raw_entry(&mut self.buf, &entry),
                                    Some(Err(err)) => return Err(err.into()),
                                    None => {
                                        self.eof = true;
                                        break;
                                    }
                                }
                            }
                            false
                        }
                    }
                };
                if need_grow {
                    if getdents_buf.capacity() >= GETDENTS_MAX_BYTES {
                        return Err(Errno::INVAL.into());
                    }
                    let next_cap = getdents_buf
                        .capacity()
                        .saturating_mul(2)
                        .clamp(GETDENTS_INITIAL_BYTES, GETDENTS_MAX_BYTES);
                    getdents_buf.reserve(next_cap.saturating_sub(getdents_buf.len()));
                    continue;
                }
                break;
            }
        }

        let tag = *self
            .buf
            .get(self.pos)
            .ok_or_else(|| io::Error::other("Corrupt directory buffer"))?;
        let rest = self
            .buf
            .get(self.pos + 1..)
            .ok_or_else(|| io::Error::other("Corrupt directory buffer"))?;
        let nul_rel = rest
            .iter()
            .position(|&byte| byte == 0)
            .ok_or_else(|| io::Error::other("Missing NUL in directory buffer"))?;
        let name_with_nul = rest
            .get(..=nul_rel)
            .ok_or_else(|| io::Error::other("Corrupt directory entry slice"))?;
        out_leaf.clear();
        out_leaf.extend_from_slice(name_with_nul);
        self.pos += 2 + nul_rel;
        Ok(Some(decode_file_type(tag)))
    }

    fn recycle(self, scratch: &mut DirScratch) {
        scratch.recycle_dir_buf(self.buf);
    }
}

#[cfg(target_os = "linux")]
fn push_raw_entry(buf: &mut Vec<u8>, entry: &rustix::fs::RawDirEntry<'_>) {
    let bytes = entry.file_name().to_bytes();
    if bytes == b"." || bytes == b".." {
        return;
    }
    buf.push(encode_file_type(entry.file_type()));
    buf.extend_from_slice(bytes);
    buf.push(0);
}

#[cfg(not(target_os = "linux"))]
struct DirEntries {
    dir: rustix::fs::Dir,
}

#[cfg(not(target_os = "linux"))]
impl DirEntries {
    fn new(file: fs::File, _scratch: &mut DirScratch) -> io::Result<Self> {
        Ok(Self {
            dir: rustix::fs::Dir::new(file)?,
        })
    }

    fn fd(&self) -> io::Result<BorrowedFd<'_>> {
        Ok(self.dir.fd()?)
    }

    fn next_entry(
        &mut self,
        _scratch: &mut DirScratch,
        out_leaf: &mut Vec<u8>,
    ) -> io::Result<Option<FileType>> {
        for entry in self.dir.by_ref() {
            let entry = entry?;
            let bytes = entry.file_name().to_bytes();
            if bytes == b"." || bytes == b".." {
                continue;
            }
            out_leaf.clear();
            out_leaf.extend_from_slice(bytes);
            out_leaf.push(0);
            return Ok(Some(entry.file_type()));
        }
        Ok(None)
    }

    fn recycle(self, _scratch: &mut DirScratch) {}
}

struct Directory {
    entries: DirEntries,
    _held_fd: HeldFd,
    path: Arc<PathBuf>,
    dev: u64,
    ino: u64,
    version: FileVersion,
    window_dir: Option<u32>,
}

struct WindowDir {
    path: Arc<PathBuf>,
    dev: u64,
    ino: u64,
}

#[derive(Default)]
struct WindowStore {
    dirs: Vec<WindowDir>,
    leaves: LeafArena,
}

impl WindowStore {
    fn push_dir(&mut self, path: Arc<PathBuf>, dev: u64, ino: u64) -> files::Result<u32> {
        let idx = u32::try_from(self.dirs.len())
            .map_err(|_| Error::Internal("Too many window directories".into()))?;
        self.dirs.push(WindowDir { path, dev, ino });
        Ok(idx)
    }

    fn resolve_path(&self, target: &ItemTarget) -> files::Result<PathBuf> {
        resolve_target_path(&self.dirs, &self.leaves, target)
    }
}

fn resolve_target_path(
    dirs: &[WindowDir],
    leaves: &LeafArena,
    target: &ItemTarget,
) -> files::Result<PathBuf> {
    match target {
        ItemTarget::Child { dir, leaf } => {
            let parent = dirs
                .get(*dir as usize)
                .ok_or_else(|| Error::Internal("Invalid window directory index".into()))?;
            Ok(parent.path.join(leaves.as_str(*leaf)?))
        }
        ItemTarget::Dir(dir) => Ok(dirs
            .get(*dir as usize)
            .ok_or_else(|| Error::Internal("Invalid window directory index".into()))?
            .path
            .as_ref()
            .clone()),
        ItemTarget::Path(path) => Ok(path.clone()),
    }
}

fn push_u64(out: &mut Vec<u8>, mut n: u64) {
    let mut buf = [0u8; 20];
    let mut pos = buf.len();
    loop {
        pos -= 1;
        if let Some(slot) = buf.get_mut(pos) {
            *slot = b'0' + (n % 10) as u8;
        }
        n /= 10;
        if n == 0 {
            break;
        }
    }
    if let Some(slice) = buf.get(pos..) {
        out.extend_from_slice(slice);
    }
}

fn push_i64(out: &mut Vec<u8>, n: i64) {
    if n < 0 {
        out.push(b'-');
    }
    push_u64(out, n.unsigned_abs());
}

fn push_offer_entry(
    out: &mut Vec<u8>,
    tag: &[u8],
    name: &str,
    offer: Offer,
    fallback: EntryRef<'_>,
) -> io::Result<()> {
    if name.bytes().any(|b| b < 0x20 || b == b'"' || b == b'\\') {
        return serde_json::to_writer(out, &fallback).map_err(io::Error::other);
    }
    out.extend_from_slice(tag);
    out.extend_from_slice(name.as_bytes());
    out.extend_from_slice(br#"",["#);
    push_u64(out, offer.stamp.size);
    out.push(b',');
    push_i64(out, offer.stamp.mtime);
    out.push(b',');
    push_u64(out, u64::from(offer.stamp.mtime_ns));
    out.push(b',');
    push_u64(out, u64::from(offer.mode));
    out.extend_from_slice(b"]]}");
    Ok(())
}

#[derive(Clone, Copy)]
enum ItemKind {
    File(Stamp),
    Directory,
    Link,
    Leave,
}

enum ItemTarget {
    Child { dir: u32, leaf: LeafRef },
    Dir(u32),
    Path(PathBuf),
}

struct Item {
    kind: ItemKind,
    target: ItemTarget,
    version: FileVersion,
}

struct PendingItem {
    encoded: Vec<u8>,
    kind: ItemKind,
    path: PathBuf,
    version: FileVersion,
}

struct CopyItem {
    target: ItemTarget,
    version: FileVersion,
}

fn target_dir_index(target: &ItemTarget) -> Option<u32> {
    match target {
        ItemTarget::Child { dir, .. } => Some(*dir),
        ItemTarget::Dir(_) | ItemTarget::Path(_) => None,
    }
}

fn open_copy_item_cached(
    target: &ItemTarget,
    version: FileVersion,
    dirs: &[WindowDir],
    leaves: &LeafArena,
    use_dir_fd: bool,
    next_dir: Option<u32>,
    cached_dir: &mut Option<(u32, rustix::fd::OwnedFd)>,
) -> files::Result<(fs::File, fs::Metadata)> {
    if let ItemTarget::Child { dir, leaf } = target {
        if use_dir_fd && let Some(window_dir) = dirs.get(*dir as usize) {
            if cached_dir.as_ref().is_some_and(|(idx, _)| idx != dir) {
                *cached_dir = None;
            }
            if cached_dir.is_none()
                && next_dir == Some(*dir)
                && let Ok((Some(fd), current)) = open_verify_dir(&window_dir.path)
                && FileType::from_raw_mode(current.st_mode) == FileType::Directory
                && native::stat_id(&current) == (window_dir.dev, window_dir.ino)
            {
                *cached_dir = Some((*dir, fd));
            }
            if let Some((_, fd)) = cached_dir.as_ref() {
                return open_verified(fd.as_fd(), leaves.cstr(*leaf)?, version);
            }
        }
        let path = resolve_target_path(dirs, leaves, target)?;
        return open_verified(CWD, &path, version);
    }
    *cached_dir = None;
    let path = resolve_target_path(dirs, leaves, target)?;
    open_verified(CWD, &path, version)
}

fn open_verified<P: rustix::path::Arg>(
    parent: BorrowedFd<'_>,
    path: P,
    version: FileVersion,
) -> files::Result<(fs::File, fs::Metadata)> {
    // Never read a replacement file, link or FIFO while waiting for the peer.
    let file: fs::File = openat(
        parent,
        path,
        OFlags::RDONLY | OFlags::NONBLOCK | OFlags::NOFOLLOW | OFlags::CLOEXEC,
        Mode::empty(),
    )?
    .into();
    let current = file.metadata()?;
    verify_version(version, &current)?;
    Ok((file, current))
}

async fn open_source(path: PathBuf, version: FileVersion) -> files::Result<LocalFile> {
    tokio::task::spawn_blocking(move || {
        let (file, meta) = open_verified(CWD, &path, version)?;
        Ok(LocalFile {
            file: tokio::fs::File::from_std(file),
            meta,
        })
    })
    .await
    .map_err(io::Error::other)?
}

struct Walk {
    root: Option<PathBuf>,
    stack: Vec<Directory>,
    pending: Option<PendingItem>,
    encoded: Vec<u8>,
    window_wire: Vec<u8>,
    encoder: ManifestEncoder,
    dir_scratch: DirScratch,
}

impl From<&Stat> for Offer {
    fn from(meta: &Stat) -> Self {
        Self {
            stamp: Stamp::from(meta),
            mode: (meta.st_mode & 0o777) as _,
        }
    }
}

impl Walk {
    fn new(path: PathBuf) -> io::Result<Self> {
        Ok(Self {
            root: Some(path),
            stack: Vec::new(),
            pending: None,
            encoded: Vec::with_capacity(16 * 1024),
            window_wire: Vec::with_capacity(32 * 1024),
            encoder: ManifestEncoder::new()?,
            dir_scratch: DirScratch::new(),
        })
    }

    fn begin_window(&mut self) {
        for dir in &mut self.stack {
            dir.window_dir = None;
        }
    }

    fn push_directory(
        &mut self,
        name: &str,
        path: PathBuf,
        opened: fs::File,
        meta: &Stat,
        store: &mut WindowStore,
    ) -> files::Result<Item> {
        let entries = DirEntries::new(opened, &mut self.dir_scratch)?;
        let held_fd = FD_POOL.hold_fd();
        let version = FileVersion::from(meta);
        let (dev, ino) = native::stat_id(meta);
        let shared_path = Arc::new(path);
        let dir_idx = store.push_dir(shared_path.clone(), dev, ino)?;
        let offer = Offer::from(meta);
        push_offer_entry(
            &mut self.encoded,
            br#"{"directory":[""#,
            name,
            offer,
            EntryRef::Directory(name, offer),
        )?;
        self.stack.push(Directory {
            entries,
            _held_fd: held_fd,
            path: shared_path,
            dev,
            ino,
            version,
            window_dir: Some(dir_idx),
        });
        Ok(Item {
            kind: ItemKind::Directory,
            target: ItemTarget::Dir(dir_idx),
            version,
        })
    }

    fn next_encoded(
        &mut self,
        leaf_scratch: &mut Vec<u8>,
        store: &mut WindowStore,
    ) -> files::Result<Option<Item>> {
        if let Some(path) = self.root.take() {
            return self.open_root(path, store).map(Some);
        }
        let Some(top) = self.stack.last_mut() else {
            return Ok(None);
        };
        let next = top
            .entries
            .next_entry(&mut self.dir_scratch, leaf_scratch)?;
        if let Some(d_type) = next {
            let parent_dir_idx = match top.window_dir {
                Some(idx) => idx,
                None => {
                    let idx = store.push_dir(top.path.clone(), top.dev, top.ino)?;
                    top.window_dir = Some(idx);
                    idx
                }
            };
            return self
                .open_child(parent_dir_idx, d_type, leaf_scratch, store)
                .map(Some);
        }
        let dir = self.stack.pop().ok_or(Error::NotDirectory)?;
        let dir_idx = match dir.window_dir {
            Some(idx) => idx,
            None => store.push_dir(dir.path.clone(), dir.dev, dir.ino)?,
        };
        dir.entries.recycle(&mut self.dir_scratch);
        self.encoded.extend_from_slice(br#""leave""#);
        Ok(Some(Item {
            kind: ItemKind::Leave,
            target: ItemTarget::Dir(dir_idx),
            version: dir.version,
        }))
    }

    fn open_root(&mut self, path: PathBuf, store: &mut WindowStore) -> files::Result<Item> {
        let root_parent = native::pin_destination(&path)?;
        let leaf = path.file_name().ok_or(Error::PermissionDenied)?;
        let meta = statat(root_parent.as_fd(), leaf, AtFlags::SYMLINK_NOFOLLOW)?;
        let version = FileVersion::from(&meta);
        match FileType::from_raw_mode(meta.st_mode) {
            FileType::Symlink => {
                let target = readlinkat(root_parent.as_fd(), leaf, Vec::new())?
                    .into_string()
                    .map_err(|_| Error::BadRequest("Non-UTF-8 link target"))?;
                serde_json::to_writer(&mut self.encoded, &EntryRef::Link("", &target))
                    .map_err(io::Error::other)?;
                Ok(Item {
                    kind: ItemKind::Link,
                    target: ItemTarget::Path(path),
                    version,
                })
            }
            FileType::Directory => {
                let (opened, current) =
                    open_verified(root_parent.as_fd(), Path::new(leaf), version)?;
                native::check_location(&fs::symlink_metadata(&path)?, &current)?;
                self.push_directory("", path, opened, &meta, store)
            }
            FileType::RegularFile => {
                if meta.st_size == 0 {
                    let (mut opened, current) =
                        open_verified(root_parent.as_fd(), Path::new(leaf), version)?;
                    native::check_location(&fs::symlink_metadata(&path)?, &current)?;
                    if std::io::Read::read(&mut opened, &mut [0])? != 0 {
                        return Err(Error::Unsupported);
                    }
                }
                let offer = Offer::from(&meta);
                push_offer_entry(
                    &mut self.encoded,
                    br#"{"file":[""#,
                    "",
                    offer,
                    EntryRef::File("", offer),
                )?;
                Ok(Item {
                    kind: ItemKind::File(Stamp::from(&meta)),
                    target: ItemTarget::Path(path),
                    version,
                })
            }
            _ => Err(Error::BadRequest("Unsupported entry in transfer")),
        }
    }

    fn open_child(
        &mut self,
        parent_dir_idx: u32,
        d_type: FileType,
        leaf: &[u8],
        store: &mut WindowStore,
    ) -> files::Result<Item> {
        let leaf_cstr = CStr::from_bytes_with_nul(leaf)
            .map_err(|_| Error::BadRequest("Invalid or reserved transfer entry name"))?;
        let name = leaf_cstr
            .to_str()
            .map_err(|_| Error::BadRequest("Non-UTF-8 entry name"))?;
        check_name(name)?;

        let parent = self
            .stack
            .last()
            .ok_or_else(|| Error::Internal("Missing parent directory on walk stack".into()))?;
        let parent_fd = parent.entries.fd()?;

        if d_type == FileType::Directory && self.stack.len() < MAX_DEPTH {
            match openat(
                parent_fd,
                leaf_cstr,
                OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC,
                Mode::empty(),
            ) {
                Ok(opened_fd) => {
                    let opened = fs::File::from(opened_fd);
                    let meta = fstat(&opened)?;
                    let child_path = parent.path.join(name);
                    return self.push_directory(name, child_path, opened, &meta, store);
                }
                Err(rustix::io::Errno::NOTDIR | rustix::io::Errno::LOOP) => {
                    // Entry changed type after readdir; inspect via statat below.
                }
                Err(err) => return Err(err.into()),
            }
        }

        // A path lookup alone could offer a replacement ancestor's children.
        let meta = statat(parent_fd, leaf_cstr, AtFlags::SYMLINK_NOFOLLOW)?;
        let version = FileVersion::from(&meta);
        match FileType::from_raw_mode(meta.st_mode) {
            FileType::RegularFile => {
                if meta.st_size == 0 {
                    let path = parent.path.join(name);
                    let (mut opened, current) = open_verified(parent_fd, leaf_cstr, version)?;
                    native::check_location(&fs::symlink_metadata(&path)?, &current)?;
                    if std::io::Read::read(&mut opened, &mut [0])? != 0 {
                        return Err(Error::Unsupported);
                    }
                }
                let leaf_ref = store.leaves.push_bytes(name.as_bytes())?;
                let offer = Offer::from(&meta);
                push_offer_entry(
                    &mut self.encoded,
                    br#"{"file":[""#,
                    name,
                    offer,
                    EntryRef::File(name, offer),
                )?;
                Ok(Item {
                    kind: ItemKind::File(Stamp::from(&meta)),
                    target: ItemTarget::Child {
                        dir: parent_dir_idx,
                        leaf: leaf_ref,
                    },
                    version,
                })
            }
            FileType::Symlink => {
                let target = readlinkat(parent_fd, leaf_cstr, Vec::new())?
                    .into_string()
                    .map_err(|_| Error::BadRequest("Non-UTF-8 link target"))?;
                let leaf_ref = store.leaves.push_bytes(name.as_bytes())?;
                serde_json::to_writer(&mut self.encoded, &EntryRef::Link(name, &target))
                    .map_err(io::Error::other)?;
                Ok(Item {
                    kind: ItemKind::Link,
                    target: ItemTarget::Child {
                        dir: parent_dir_idx,
                        leaf: leaf_ref,
                    },
                    version,
                })
            }
            FileType::Directory => {
                if self.stack.len() >= MAX_DEPTH {
                    return Err(Error::BadRequest("Directory tree exceeds depth limit"));
                }
                let (opened, _) = open_verified(parent_fd, leaf_cstr, version)?;
                let child_path = parent.path.join(name);
                self.push_directory(name, child_path, opened, &meta, store)
            }
            _ => Err(Error::BadRequest("Unsupported entry in transfer")),
        }
    }

    fn frame(
        &mut self,
        leaf_scratch: &mut Vec<u8>,
        items: &mut Vec<Item>,
        store: &mut WindowStore,
    ) -> files::Result<()> {
        let first = items.len();
        self.encoded.clear();
        self.encoded.push(b'[');
        if let Some(pending) = self.pending.take() {
            self.encoded.extend_from_slice(&pending.encoded);
            if self.encoded.len() >= MAX_HEADER_BYTES {
                return Err(Error::BadRequest("Transfer entry too large"));
            }
            items.push(Item {
                kind: pending.kind,
                target: ItemTarget::Path(pending.path),
                version: pending.version,
            });
        }
        while items.len() - first < MAX_ENTRIES {
            let start = self.encoded.len();
            if items.len() > first {
                self.encoded.push(b',');
            }
            let entry_start = self.encoded.len();
            let Some(item) = self.next_encoded(leaf_scratch, store)? else {
                self.encoded.truncate(start);
                break;
            };
            // Reserve the closing bracket.
            if self.encoded.len() >= MAX_HEADER_BYTES {
                if items.len() == first {
                    return Err(Error::BadRequest("Transfer entry too large"));
                }
                let encoded = self
                    .encoded
                    .get(entry_start..)
                    .ok_or_else(|| Error::Internal("Invalid manifest frame offset".into()))?
                    .to_vec();
                self.encoded.truncate(start);
                let path = store.resolve_path(&item.target)?;
                self.pending = Some(PendingItem {
                    encoded,
                    kind: item.kind,
                    path,
                    version: item.version,
                });
                break;
            }
            items.push(item);
        }
        self.encoded.push(b']');
        Ok(())
    }

    fn build_window(&mut self) -> files::Result<(Vec<Item>, WindowStore, u64)> {
        self.begin_window();
        self.window_wire.clear();
        let mut items = Vec::new();
        let mut store = WindowStore::default();
        let mut leaf_scratch = Vec::with_capacity(256);
        let mut frames = 0;
        loop {
            let first = items.len();
            self.frame(&mut leaf_scratch, &mut items, &mut store)?;
            self.encoder
                .append_framed(&self.encoded, &mut self.window_wire)?;
            frames += 1;
            let open = !self.stack.is_empty() || self.pending.is_some();
            if !more_frames(items.len() - first, items.len(), open) {
                return Ok((items, store, frames));
            }
        }
    }

    async fn advance_window(
        mut self,
    ) -> Result<(Self, Vec<Item>, WindowStore, u64), TransferError> {
        Ok(tokio::task::spawn_blocking(move || {
            self.build_window()
                .map(|(items, store, frames)| (self, items, store, frames))
        })
        .await
        .map_err(io::Error::other)??)
    }
}

async fn compare(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    manifest: &Window,
    requests: Requests,
    stats: &mut Stats,
) -> Result<Vec<Plan>, TransferError> {
    let files = manifest.items.iter().filter_map(|item| match item.kind {
        ItemKind::File(stamp) => Some((item, stamp)),
        _ => None,
    });
    let count = files.clone().count();
    let decisions = requests.decisions(count)?;
    let mut hashes = Vec::new();
    for ((item, stamp), decision) in files.zip(&decisions) {
        if decision.needs_digest(stamp)? {
            let path = resolve_target_path(&manifest.dirs, &manifest.leaves, &item.target)?;
            let mut source = open_source(path, item.version).await?;
            let hash = stream::scan_while_connected(
                io,
                stream::digest(&mut source.file, source.meta.len()),
            )
            .await?;
            hashes.extend_from_slice(&hash);
        }
    }
    if hashes.is_empty() {
        return Ok(decisions);
    }
    stats.comparison_batches += 1;
    io.write_all(&hashes).await?;
    io.flush().await?;
    Ok(read_requests(io).await?.after_comparison(&decisions)?)
}

#[derive(Clone, Default)]
struct WirePool(Arc<Mutex<Vec<Vec<u8>>>>);

impl WirePool {
    fn take(&self) -> Vec<u8> {
        self.0
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .pop()
            .unwrap_or_default()
    }

    fn put(&self, mut buf: Vec<u8>) {
        if buf.capacity() == 0 {
            return;
        }
        buf.clear();
        let mut pool = self.0.lock().unwrap_or_else(|err| err.into_inner());
        if pool.len() < 2 {
            pool.push(buf);
        }
    }
}

struct PackedWire {
    buf: Vec<u8>,
    sent: usize,
    pool: WirePool,
}

impl PackedWire {
    fn new(buf: Vec<u8>, pool: WirePool) -> Self {
        Self { buf, sent: 0, pool }
    }

    // Write bounded <= 64 KiB slices while advancing `sent` after each single
    // poll_write so write-ahead cancellation resumes at the exact next byte.
    async fn write_to(&mut self, writer: &mut (impl AsyncWrite + Unpin)) -> io::Result<()> {
        while self.sent < self.buf.len() {
            let end = (self.sent + stream::STREAM_WRITE_SLICE).min(self.buf.len());
            let chunk = self
                .buf
                .get(self.sent..end)
                .ok_or_else(|| io::Error::other("Packed wire buffer out of bounds"))?;
            let n = writer.write(chunk).await?;
            if n == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::WriteZero,
                    "Failed to write packed transfer frame",
                ));
            }
            self.sent += n;
        }
        Ok(())
    }
}

impl Drop for PackedWire {
    fn drop(&mut self) {
        self.pool.put(std::mem::take(&mut self.buf));
    }
}

#[derive(Default)]
struct ReuseWorkerScratch {
    delta: delta::DeltaScratch,
    out: Vec<u8>,
}

#[derive(Default)]
struct BlockScratch {
    budget: ReuseBudget,
    raw: Vec<u8>,
    primary: ReuseWorkerScratch,
    helpers: [ReuseWorkerScratch; super::MAX_REUSE_WORKERS - 1],
    compressor: Option<zstd::bulk::Compressor<'static>>,
    decompressor: Option<zstd::bulk::Decompressor<'static>>,
    wire_pool: WirePool,
}

struct BatchFile {
    item: CopyItem,
    reuse: bool,
}

struct PackedInput {
    batch: Vec<BatchFile>,
    raw: Vec<u8>,
    digests: Vec<[u8; delta::DIGEST_LEN]>,
}

impl PackedInput {
    async fn read(
        batch: Vec<BatchFile>,
        size: u64,
        mut raw: Vec<u8>,
        budget: ReuseBudget,
        dirs: Arc<Vec<WindowDir>>,
        leaves: Arc<LeafArena>,
    ) -> files::Result<Self> {
        native::run_change(move |cancelled| {
            block::ensure_scratch_len(&mut raw, size as usize);
            let (workers, use_dir_fd, _lease) =
                FD_POOL.reuse_workers_with_dir(budget.io_workers(batch.len(), size));
            let read = |entries: &[BatchFile], mut buf: &mut [u8]| -> files::Result<Vec<_>> {
                let mut digests = Vec::with_capacity(entries.len());
                let mut cached_dir: Option<(u32, rustix::fd::OwnedFd)> = None;
                for (idx, entry) in entries.iter().enumerate() {
                    native::check_active(cancelled)?;
                    let item = &entry.item;
                    let next_dir = entries
                        .get(idx + 1)
                        .and_then(|next| target_dir_index(&next.item.target));
                    let (mut file, _) = open_copy_item_cached(
                        &item.target,
                        item.version,
                        &dirs,
                        &leaves,
                        use_dir_fd,
                        next_dir,
                        &mut cached_dir,
                    )?;
                    let (src, rest) = buf.split_at_mut(item.version.size as usize);
                    std::io::Read::read_exact(&mut file, src)?;
                    if entry.reuse {
                        digests.push(delta::digest_bytes(src));
                    }
                    buf = rest;
                }
                Ok(digests)
            };
            let digests = if workers == 1 {
                read(&batch, &mut raw)?
            } else {
                // Fill disjoint slices of the same prefetched batch. Join in file
                // order so only reuse entries consume a digest and a signature.
                let ranges = partition_by_weight(&batch, workers, |file| {
                    file_weight(file.item.version.size)
                });
                let mut files = batch.as_slice();
                let mut remaining = raw.as_mut_slice();
                let mut jobs = Vec::with_capacity(workers);
                for range in ranges {
                    let (entries, tail) = files.split_at(range.len());
                    files = tail;
                    let len = entries.iter().map(|e| e.item.version.size as usize).sum();
                    let (buf, rest) = remaining.split_at_mut(len);
                    remaining = rest;
                    jobs.push((entries, buf));
                }
                run_shards(
                    jobs,
                    Some(cancelled),
                    |(entries, buf)| read(entries, buf),
                    Vec::extend,
                )?
            };
            Ok(Self {
                batch,
                raw,
                digests,
            })
        })
        .await
    }
}

enum PackedEntry<'a> {
    Copy(&'a [u8]),
    Reuse(delta::PackedReuse<'a>),
}

impl<'a> PackedEntry<'a> {
    fn reuse(src: &'a [u8], sig: delta::Signature, digest: [u8; delta::DIGEST_LEN]) -> Self {
        Self::Reuse(delta::PackedReuse::new(src, sig, Some(digest)))
    }

    // Source reads and hashing are already complete. A match needs only a tag.
    fn work_bytes(&self) -> usize {
        use delta::PackedReuse;
        match self {
            Self::Reuse(PackedReuse::Unchanged) => 0,
            Self::Copy(src)
            | Self::Reuse(PackedReuse::Literal(src) | PackedReuse::Delta(src, ..)) => src.len(),
        }
    }
}

fn encoding_ranges(
    entries: &[PackedEntry<'_>],
    budget: ReuseBudget,
) -> Option<Vec<std::ops::Range<usize>>> {
    let workers = budget.payload_workers(entries.iter().map(PackedEntry::work_bytes));
    (workers > 1)
        .then(|| partition_by_weight(entries, workers, |entry| payload_weight(entry.work_bytes())))
}

enum BlockData {
    Packed(PackedWire),
    RawCopy,
    StreamDelta(delta::Signature),
}

struct Block {
    items: Vec<CopyItem>,
    size: u64,
    data: BlockData,
    encoded_len: u64,
}

fn decode_batch_sigs(
    batch: &[BatchFile],
    raw_sigs: &[u8],
) -> Result<Vec<delta::Signature>, TransferError> {
    let reuse_count = batch.iter().filter(|f| f.reuse).count();
    let mut sig_slice = raw_sigs;
    let mut sigs = Vec::with_capacity(reuse_count);
    for entry in batch.iter().filter(|f| f.reuse) {
        let sig = delta::Signature::decode_from(&mut sig_slice)?;
        if !sig.is_eligible_for(entry.item.version.size) {
            return Err(Error::BadRequest("Ineligible delta signature").into());
        }
        sigs.push(sig);
    }
    if !sig_slice.is_empty() {
        return Err(Error::BadRequest("Trailing bytes in batch signatures").into());
    }
    Ok(sigs)
}

impl Block {
    async fn prepare(
        io: &mut (impl AsyncRead + Unpin),
        batch: Vec<BatchFile>,
        dirs: Arc<Vec<WindowDir>>,
        leaves: Arc<LeafArena>,
        mut scratch: BlockScratch,
    ) -> Result<(Self, BlockScratch), TransferError> {
        let reuse_count = batch.iter().filter(|f| f.reuse).count();
        if reuse_count == 0 {
            return Self::prepare_copy(batch, dirs, leaves, scratch).await;
        }
        let size: u64 = batch.iter().map(|f| f.item.version.size).sum();
        let raw_sigs = delta::read_signature_frame(io, &mut scratch.decompressor).await?;
        let sigs = decode_batch_sigs(&batch, &raw_sigs)?;
        if size > block::MAX_BYTES {
            let sig = sigs
                .into_iter()
                .next()
                .ok_or(Error::BadRequest("Missing large file signature"))?;
            let items = batch.into_iter().map(|f| f.item).collect();
            return Ok((
                Self {
                    items,
                    size,
                    data: BlockData::StreamDelta(sig),
                    encoded_len: 0,
                },
                scratch,
            ));
        }
        let input = PackedInput::read(
            batch,
            size,
            std::mem::take(&mut scratch.raw),
            scratch.budget,
            dirs,
            leaves,
        )
        .await?;
        Self::prepare_reuse_packed(input, sigs, size, scratch).await
    }

    async fn prepare_copy(
        batch: Vec<BatchFile>,
        dirs: Arc<Vec<WindowDir>>,
        leaves: Arc<LeafArena>,
        mut scratch: BlockScratch,
    ) -> Result<(Self, BlockScratch), TransferError> {
        let batch: Vec<CopyItem> = batch.into_iter().map(|f| f.item).collect();
        let size: u64 = batch.iter().map(|item| item.version.size).sum();
        if !block::packed(size) {
            return Ok((
                Self {
                    items: batch,
                    size,
                    data: BlockData::RawCopy,
                    encoded_len: 0,
                },
                scratch,
            ));
        }
        let (items, wire_buf, payload_len, scratch) = tokio::task::spawn_blocking(move || {
            let size_usize = size as usize;
            block::ensure_scratch_len(&mut scratch.raw, size_usize);
            let Some(mut remaining) = scratch.raw.get_mut(..size_usize) else {
                return Err(TransferError::Io(io::Error::other(
                    "Raw transfer block buffer unavailable",
                )));
            };
            let (_, use_dir_fd, _lease) = FD_POOL.reuse_workers_with_dir(1);
            let mut cached_dir: Option<(u32, rustix::fd::OwnedFd)> = None;
            for (idx, item) in batch.iter().enumerate() {
                let next_dir = batch
                    .get(idx + 1)
                    .and_then(|next| target_dir_index(&next.target));
                let (mut file, _) = open_copy_item_cached(
                    &item.target,
                    item.version,
                    &dirs,
                    &leaves,
                    use_dir_fd,
                    next_dir,
                    &mut cached_dir,
                )?;
                let (chunk, rest) = remaining.split_at_mut(item.version.size as usize);
                std::io::Read::read_exact(&mut file, chunk)?;
                remaining = rest;
            }
            drop(cached_dir);
            drop(_lease);
            let Some(data) = scratch.raw.get(..size_usize) else {
                return Err(TransferError::Io(io::Error::other(
                    "Raw transfer block buffer unavailable",
                )));
            };
            let mut wire = scratch.wire_pool.take();
            let compressor = match &mut scratch.compressor {
                Some(compressor) => compressor,
                None => scratch.compressor.insert(zstd::bulk::Compressor::new(-1)?),
            };
            let payload_len = if let Some(written) =
                block::compress_with_prefix(compressor, data, 4, &mut wire)?
            {
                written
            } else {
                wire.clear();
                wire.extend_from_slice(&[0u8; 4]);
                wire.extend_from_slice(data);
                size_usize
            };
            if let Some(slot) = wire.get_mut(0..4) {
                slot.copy_from_slice(&(payload_len as u32).to_be_bytes());
            }
            Ok::<_, TransferError>((batch, wire, payload_len, scratch))
        })
        .await
        .map_err(io::Error::other)??;

        let pool = scratch.wire_pool.clone();
        Ok((
            Self {
                items,
                size,
                encoded_len: payload_len as u64,
                data: BlockData::Packed(PackedWire::new(wire_buf, pool)),
            },
            scratch,
        ))
    }

    async fn prepare_reuse_packed(
        input: PackedInput,
        sigs: Vec<delta::Signature>,
        size: u64,
        mut scratch: BlockScratch,
    ) -> Result<(Self, BlockScratch), TransferError> {
        fn encode_shard<'a>(
            entries: &mut [PackedEntry<'_>],
            worker: &'a mut ReuseWorkerScratch,
            out_limit: usize,
        ) -> Result<&'a mut Vec<u8>, TransferError> {
            let ReuseWorkerScratch {
                delta: delta_scratch,
                out,
            } = worker;
            out.clear();
            for entry in entries {
                // Move the signature into the shared encoder without cloning it.
                match std::mem::replace(entry, PackedEntry::Copy(&[])) {
                    PackedEntry::Reuse(reuse) => {
                        reuse.encode_into(delta_scratch, out, out_limit)?
                    }
                    PackedEntry::Copy(src) => {
                        block::reserve_bounded(out, src.len(), out_limit);
                        out.extend_from_slice(src);
                    }
                }
            }
            Ok(out)
        }

        let (items, wire_buf, wire_len, scratch) = tokio::task::spawn_blocking(move || {
            scratch.raw = input.raw;
            let mut remaining = scratch.raw.as_slice();
            let mut sigs_iter = sigs.into_iter().zip(input.digests);
            let mut items = Vec::with_capacity(input.batch.len());
            let mut paired = Vec::with_capacity(input.batch.len());
            for entry in input.batch {
                let (src, rest) = remaining.split_at(entry.item.version.size as usize);
                remaining = rest;
                let data = if entry.reuse {
                    let (sig, digest) = sigs_iter
                        .next()
                        .ok_or(Error::BadRequest("Missing signature"))?;
                    PackedEntry::reuse(src, sig, digest)
                } else {
                    PackedEntry::Copy(src)
                };
                paired.push(data);
                items.push(entry.item);
            }
            if let Some(ranges) = encoding_ranges(&paired, scratch.budget) {
                let mut remaining = paired.as_mut_slice();
                let mut shards = Vec::with_capacity(ranges.len());
                for range in ranges {
                    let (entries, tail) = remaining.split_at_mut(range.len());
                    remaining = tail;
                    let limit: usize = entries
                        .iter()
                        .map(|entry| entry.work_bytes() + delta::PACKED_ENTRY_OVERHEAD)
                        .sum();
                    shards.push((entries, limit));
                }
                // Keep the largest helper shard on helper[0] so helper[1..]
                // stay bounded when file sizes shift across batches.
                let mut helpers = scratch.helpers.each_mut();
                if let Some((largest, _)) = shards
                    .iter()
                    .skip(1)
                    .enumerate()
                    .max_by_key(|(_, (_, limit))| *limit)
                {
                    helpers.swap(0, largest);
                }
                let buffers = std::iter::once(&mut scratch.primary).chain(helpers);
                run_shards(
                    shards.into_iter().zip(buffers),
                    None,
                    |((entries, limit), worker)| encode_shard(entries, worker, limit),
                    |out, tail| {
                        block::reserve_bounded(out, tail.len(), delta::MAX_PACKED_REUSE_RAW);
                        out.extend_from_slice(tail);
                    },
                )?;
            } else {
                encode_shard(
                    &mut paired,
                    &mut scratch.primary,
                    delta::MAX_PACKED_REUSE_RAW,
                )?;
            }
            let raw = &scratch.primary.out;
            let raw_len = raw.len();
            let mut wire = scratch.wire_pool.take();
            let wire_len = if raw_len >= 128 {
                let compressor = match &mut scratch.compressor {
                    Some(compressor) => compressor,
                    None => scratch.compressor.insert(zstd::bulk::Compressor::new(-1)?),
                };
                if let Some(written) = block::compress_with_prefix(compressor, raw, 8, &mut wire)? {
                    written
                } else {
                    wire.clear();
                    wire.extend_from_slice(&[0u8; 8]);
                    wire.extend_from_slice(raw);
                    raw_len
                }
            } else {
                wire.clear();
                wire.extend_from_slice(&[0u8; 8]);
                wire.extend_from_slice(raw);
                raw_len
            };
            if let Some(slot) = wire.get_mut(0..4) {
                slot.copy_from_slice(&(raw_len as u32).to_be_bytes());
            }
            if let Some(slot) = wire.get_mut(4..8) {
                slot.copy_from_slice(&(wire_len as u32).to_be_bytes());
            }
            Ok::<_, TransferError>((items, wire, wire_len, scratch))
        })
        .await
        .map_err(io::Error::other)??;

        let pool = scratch.wire_pool.clone();
        Ok((
            Self {
                items,
                size,
                encoded_len: wire_len as u64,
                data: BlockData::Packed(PackedWire::new(wire_buf, pool)),
            },
            scratch,
        ))
    }

    async fn send(
        self,
        writer: &mut (impl AsyncWrite + Unpin),
        dirs: &[WindowDir],
        leaves: &LeafArena,
        stats: &mut Stats,
    ) -> Result<Vec<CopyItem>, TransferError> {
        stats.bytes += self.size;
        match self.data {
            BlockData::Packed(mut wire) => {
                stats.payload_bytes += self.encoded_len;
                wire.write_to(writer).await?;
            }
            BlockData::RawCopy => {
                for item in &self.items {
                    let path = resolve_target_path(dirs, leaves, &item.target)?;
                    let source = open_source(path, item.version).await?;
                    stats.payload_bytes +=
                        stream::copy(source.file, source.meta.len(), writer).await?;
                }
            }
            BlockData::StreamDelta(sig) => {
                let item = self
                    .items
                    .first()
                    .ok_or(Error::BadRequest("Missing delta source file"))?;
                let path = resolve_target_path(dirs, leaves, &item.target)?;
                let source = open_source(path, item.version).await?;
                stats.payload_bytes += delta::send_stream(
                    source.file.into_std().await,
                    source.meta.len(),
                    sig,
                    writer,
                )
                .await?;
            }
        }
        Ok(self.items)
    }
}

struct Window {
    items: Vec<Item>,
    dirs: Arc<Vec<WindowDir>>,
    leaves: Arc<LeafArena>,
    frames: u64,
    next: Option<Walk>,
}

async fn offer(mut writer: impl AsyncWrite + Unpin, walk: Walk) -> Result<Window, TransferError> {
    let (walk, items, store, frames) = match walk.advance_window().await {
        Ok(next) => next,
        Err(error) => {
            let failure = serde_json::json!({"scanError": error.to_string()});
            let _ = super::write_manifest(&mut writer, failure.to_string().as_bytes()).await;
            return Err(error);
        }
    };
    writer.write_all(&walk.window_wire).await?;
    writer.flush().await?;
    let open = !walk.stack.is_empty() || walk.pending.is_some();
    Ok(Window {
        items,
        dirs: Arc::new(store.dirs),
        leaves: Arc::new(store.leaves),
        frames,
        next: open.then_some(walk),
    })
}

fn verify_window_dir(
    dir: &WindowDir,
    dir_idx: usize,
    current: &Stat,
    expected_ver: Option<FileVersion>,
    extra_dir_versions: &[(u32, FileVersion)],
) -> files::Result<()> {
    if FileType::from_raw_mode(current.st_mode) != FileType::Directory {
        return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
    }
    if let Some(ver) = expected_ver {
        verify_version(ver, current)?;
        for &(extra_idx, extra_ver) in extra_dir_versions {
            if extra_idx as usize == dir_idx {
                verify_version(extra_ver, current)?;
            }
        }
    } else if native::stat_id(current) != (dir.dev, dir.ino) {
        return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
    }
    Ok(())
}

fn verify_commit_items(
    dirs: &[WindowDir],
    leaves: &LeafArena,
    batch: Vec<CopyItem>,
    skips: Vec<Item>,
    verified_meta: Vec<Item>,
) -> files::Result<()> {
    let mut dir_versions: Vec<Option<FileVersion>> = vec![None; dirs.len()];
    let mut extra_dir_versions: Vec<(u32, FileVersion)> = Vec::new();
    let mut child_checks: Vec<(u32, LeafRef, FileVersion)> =
        Vec::with_capacity(skips.len() + batch.len());
    let mut path_checks: Vec<(PathBuf, FileVersion)> = Vec::new();

    for (target, version) in verified_meta
        .into_iter()
        .chain(skips)
        .map(|item| (item.target, item.version))
        .chain(batch.into_iter().map(|item| (item.target, item.version)))
    {
        match target {
            ItemTarget::Dir(dir_idx) => {
                let idx = dir_idx as usize;
                let slot = dir_versions
                    .get_mut(idx)
                    .ok_or_else(|| Error::Internal("Invalid window directory index".into()))?;
                if slot.is_none() {
                    *slot = Some(version);
                } else {
                    extra_dir_versions.push((dir_idx, version));
                }
            }
            ItemTarget::Child { dir, leaf } => {
                if (dir as usize) >= dirs.len() {
                    return Err(Error::Internal("Invalid window directory index".into()));
                }
                child_checks.push((dir, leaf, version));
            }
            ItemTarget::Path(path) => path_checks.push((path, version)),
        }
    }

    // Group child verifications by directory index so multi-file directories open
    // at most one transient verification descriptor at a time without retaining
    // handles across network round trips.
    let mut counts = vec![0usize; dirs.len()];
    for &(dir_idx, _, _) in &child_checks {
        if let Some(count) = counts.get_mut(dir_idx as usize) {
            *count += 1;
        }
    }
    let mut starts = Vec::with_capacity(dirs.len() + 1);
    let mut total = 0usize;
    for &count in &counts {
        starts.push(total);
        total += count;
    }
    starts.push(total);
    let mut write_pos = starts.get(..dirs.len()).unwrap_or(&[]).to_vec();
    let mut order = vec![0u32; child_checks.len()];
    for (idx, &(dir_idx, _, _)) in child_checks.iter().enumerate() {
        if let Some(pos) = write_pos.get_mut(dir_idx as usize) {
            if let Some(slot) = order.get_mut(*pos) {
                *slot = idx as u32;
            }
            *pos += 1;
        }
    }

    for (dir_idx, dir) in dirs.iter().enumerate() {
        let start = starts.get(dir_idx).copied().unwrap_or(0);
        let end = starts.get(dir_idx + 1).copied().unwrap_or(start);
        let child_indices = order.get(start..end).unwrap_or(&[]);
        let expected_ver = dir_versions.get(dir_idx).copied().flatten();
        if child_indices.len() >= VERIFY_DIRFD_THRESHOLD {
            let (dir_fd, current) = open_verify_dir(&dir.path)?;
            verify_window_dir(dir, dir_idx, &current, expected_ver, &extra_dir_versions)?;
            for &check_idx in child_indices {
                let Some(&(_, leaf, version)) = child_checks.get(check_idx as usize) else {
                    return Err(Error::Internal("Invalid child verification index".into()));
                };
                if let Some(fd) = &dir_fd {
                    super::verify_entry_at(fd.as_fd(), leaves.cstr(leaf)?, version)?;
                } else {
                    let path = dir.path.join(leaves.as_str(leaf)?);
                    super::verify_entry(&path, version)?;
                }
            }
        } else {
            if expected_ver.is_some() || !child_indices.is_empty() {
                let current = statat(CWD, dir.path.as_path(), AtFlags::SYMLINK_NOFOLLOW)?;
                verify_window_dir(dir, dir_idx, &current, expected_ver, &extra_dir_versions)?;
            }
            for &check_idx in child_indices {
                let Some(&(_, leaf, version)) = child_checks.get(check_idx as usize) else {
                    return Err(Error::Internal("Invalid child verification index".into()));
                };
                let path = dir.path.join(leaves.as_str(leaf)?);
                super::verify_entry(&path, version)?;
            }
        }
    }

    for (path, version) in path_checks {
        super::verify_entry(&path, version)?;
    }

    Ok(())
}

/// Commit the current batch while overlapping the next packed (`<= 8 MiB`) reuse
/// batch: receiver may send the next signature frame before `"committed"`, letting
/// the sender encode and stream the next packed reuse payload while awaiting the
/// current commit receipt. Never masks batch `k`'s outcome if preparing batch `k+1` fails.
async fn commit_then_reuse<W: AsyncWrite + Unpin>(
    mut reader: impl AsyncRead + Unpin,
    payload: impl Future<Output = Result<W, TransferError>>,
    next_files: Vec<BatchFile>,
    next_size: u64,
    dirs: Arc<Vec<WindowDir>>,
    leaves: Arc<LeafArena>,
    mut scratch: BlockScratch,
) -> Result<(Block, BlockScratch), TransferError> {
    let writing_commit = std::sync::atomic::AtomicBool::new(false);
    let transmit = async {
        let mut writer = payload.await?;
        writing_commit.store(true, std::sync::atomic::Ordering::Relaxed);
        // Even a failed flush may have delivered the commit.
        frame::write_json(&mut writer, &stream::COMMIT)
            .await
            .map_err(|_| TransferError::UnknownOutcome)?;
        Ok::<_, TransferError>(writer)
    };
    tokio::pin!(transmit);
    // Read and hash at most one packed batch while the peer prepares its signatures.
    // Defer a local read error until the previous commit's outcome is known.
    let load = PackedInput::read(
        next_files,
        next_size,
        std::mem::take(&mut scratch.raw),
        scratch.budget,
        dirs,
        leaves,
    );
    tokio::pin!(load);
    let mut loaded = None;
    let (mut writer, raw_sigs) = {
        let first_reply = async {
            let reply =
                delta::read_signature_frame_or_receipt(&mut reader, &mut scratch.decompressor)
                    .await;
            // A malformed first frame cannot establish whether the previous batch
            // was published. Only the peer's failure receipt can reject it.
            let commit_started = writing_commit.load(std::sync::atomic::Ordering::Relaxed);
            match reply {
                Ok(delta::SignatureOrReceipt::Failure(msg)) => Err(TransferError::Rejected(msg)),
                Err(_) if commit_started => Err(TransferError::UnknownOutcome),
                Err(err) => Err(err),
                Ok(_) if !commit_started => Err(TransferError::Rejected(
                    "Invalid or premature receipt".into(),
                )),
                Ok(delta::SignatureOrReceipt::Committed) => Ok(None),
                Ok(delta::SignatureOrReceipt::Signature(raw)) => Ok(Some(raw)),
            }
        };
        tokio::pin!(first_reply);
        tokio::select! {
            biased;
            reply = &mut first_reply => {
                let reply = reply?;
                (transmit.await?, reply)
            }
            sent = &mut transmit => {
                let writer = sent?;
                let reply = tokio::select! {
                    reply = &mut first_reply => reply?,
                    result = &mut load => {
                        loaded = Some(result);
                        first_reply.await?
                    }
                };
                (writer, reply)
            }
        }
    };
    let input = async {
        match loaded {
            Some(result) => result,
            None => load.await,
        }
        .map_err(TransferError::from)
    };
    let prepare = async move |input: PackedInput, raw: Vec<u8>, scratch: BlockScratch| {
        let sigs = decode_batch_sigs(&input.batch, &raw)?;
        Block::prepare_reuse_packed(input, sigs, next_size, scratch).await
    };
    let Some(raw_sigs) = raw_sigs else {
        // The previous outcome is known. Keep reading the source while waiting
        // for signatures and let either side abort the next batch on error.
        let (raw, input) = tokio::try_join!(
            delta::read_signature_frame(&mut reader, &mut scratch.decompressor),
            input
        )?;
        return prepare(input, raw, scratch).await;
    };
    let receipt = async move {
        let result = frame::read_json::<stream::Receipt>(&mut reader).await;
        (reader, result)
    };
    tokio::pin!(receipt);
    let acknowledged = tokio::sync::Notify::new();
    let stop = acknowledged.notified();
    let write = async {
        let (mut ready, scratch) = prepare(input.await?, raw_sigs, scratch).await?;
        if let BlockData::Packed(wire) = &mut ready.data {
            tokio::select! {
                biased;
                _ = stop => {}
                result = wire.write_to(&mut writer) => result?,
            }
        }
        Ok::<_, TransferError>((ready, scratch))
    };
    tokio::pin!(write);
    tokio::select! {
        biased;
        (_, reply) = &mut receipt => {
            stream::check_receipt(reply)?;
            acknowledged.notify_one();
            write.await
        }
        sent = &mut write => {
            // A broken next batch must not hide the previous commit's outcome.
            let (_, reply) = receipt.await;
            stream::check_receipt(reply)?;
            sent
        }
    }
}

struct OpenMeta {
    items: Vec<Item>,
    has_copy: bool,
}

async fn send_window(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    manifest: Window,
    requests: Requests,
    stats: &mut Stats,
    scratch: BlockScratch,
) -> Result<(Option<(Window, Requests)>, BlockScratch), TransferError> {
    stats.manifest_windows += 1;
    let decisions = compare(io, &manifest, requests, stats).await?;
    let Window {
        items,
        dirs,
        leaves,
        next,
        ..
    } = manifest;
    let mut copies = Vec::new();
    let mut skipped = Vec::new();
    let mut meta_stack = vec![OpenMeta {
        items: Vec::new(),
        has_copy: false,
    }];
    let mut closed_meta = VecDeque::new();
    let mut plans = decisions.into_iter();
    for (pos, item) in items.into_iter().enumerate() {
        match item.kind {
            ItemKind::File(_) => {
                stats.files += 1;
                match plans.next() {
                    Some(Plan::Copy) => {
                        copies.push((
                            pos,
                            BatchFile {
                                item: CopyItem {
                                    target: item.target,
                                    version: item.version,
                                },
                                reuse: false,
                            },
                        ));
                        for open in &mut meta_stack {
                            open.has_copy = true;
                        }
                    }
                    Some(Plan::Reuse) => {
                        copies.push((
                            pos,
                            BatchFile {
                                item: CopyItem {
                                    target: item.target,
                                    version: item.version,
                                },
                                reuse: true,
                            },
                        ));
                        for open in &mut meta_stack {
                            open.has_copy = true;
                        }
                    }
                    Some(Plan::Skip) => skipped.push(item),
                    _ => return Err(Error::BadRequest("Invalid transfer decision").into()),
                }
            }
            ItemKind::Directory => {
                meta_stack.push(OpenMeta {
                    items: vec![item],
                    has_copy: false,
                });
            }
            ItemKind::Link => {
                if let Some(open) = meta_stack.last_mut() {
                    open.items.push(item);
                }
            }
            ItemKind::Leave => {
                if meta_stack.len() > 1 {
                    // This window already owns the opening snapshot. A leave
                    // from a previous window still needs its own check below.
                    if let Some(frame) = meta_stack.pop() {
                        if frame.has_copy {
                            closed_meta.push_back((pos, frame.items));
                        } else if let Some(parent) = meta_stack.last_mut() {
                            parent.items.extend(frame.items);
                        }
                    }
                } else if let Some(root) = meta_stack.first_mut() {
                    let mut items = std::mem::take(&mut root.items);
                    items.push(item);
                    root.has_copy = false;
                    closed_meta.push_back((pos, items));
                }
            }
        }
    }
    let mut tail_meta = Vec::new();
    for open in meta_stack {
        tail_meta.extend(open.items);
    }
    stats.skipped += skipped.len() as u64;
    let mut batches = data_batches(copies, |(_, file)| file.item.version.size).into_iter();
    let take_files = |batch: Vec<(usize, BatchFile)>| -> Vec<BatchFile> {
        batch.into_iter().map(|(_, file)| file).collect()
    };
    let (mut block, mut scratch) = Block::prepare(
        io,
        take_files(batches.next().unwrap_or_default()),
        dirs.clone(),
        leaves.clone(),
        scratch,
    )
    .await?;
    let mut window_dirs = Some(dirs);
    let mut window_leaves = Some(leaves);
    loop {
        let following = batches.next();
        let cutoff = following
            .as_ref()
            .and_then(|next| next.first().map(|(pos, _)| *pos));
        let (reader, mut writer) = tokio::io::split(&mut *io);
        stats.batches += 1;
        let mut verified_meta = Vec::new();
        while closed_meta
            .front()
            .is_some_and(|(pos, _)| cutoff.is_none_or(|limit| *pos < limit))
        {
            if let Some((_, items)) = closed_meta.pop_front() {
                verified_meta.extend(items);
            }
        }
        if cutoff.is_none() {
            verified_meta.append(&mut tail_meta);
        }
        // Move the final Arc references into the last commit before starting
        // the next window's offer.
        let commit_dirs = if cutoff.is_none() {
            window_dirs.take()
        } else {
            window_dirs.clone()
        }
        .ok_or_else(|| Error::Internal("Missing window directories for commit".into()))?;
        let commit_leaves = if cutoff.is_none() {
            window_leaves.take()
        } else {
            window_leaves.clone()
        }
        .ok_or_else(|| Error::Internal("Missing window leaves for commit".into()))?;
        let payload = async {
            let batch = block
                .send(&mut writer, &commit_dirs, &commit_leaves, stats)
                .await?;
            writer.flush().await?;
            // Skips are checked before the first publication. Each directory
            // and its deferred links/subtrees are verified right before the
            // commit that can publish or close them.
            let skips = std::mem::take(&mut skipped);
            tokio::task::spawn_blocking(move || {
                verify_commit_items(&commit_dirs, &commit_leaves, batch, skips, verified_meta)
            })
            .await
            .map_err(io::Error::other)??;
            Ok(writer)
        };
        if let Some(following) = following {
            let next_files = take_files(following);
            let next_has_reuse = next_files.iter().any(|f| f.reuse);
            let next_size: u64 = next_files.iter().map(|f| f.item.version.size).sum();
            let next_dirs = window_dirs
                .clone()
                .ok_or_else(|| Error::Internal("Missing window directories for batch".into()))?;
            let next_leaves = window_leaves
                .clone()
                .ok_or_else(|| Error::Internal("Missing window leaves for batch".into()))?;
            if next_has_reuse && next_size > block::MAX_BYTES {
                stream::commit(reader, payload).await?;
                (block, scratch) =
                    Block::prepare(io, next_files, next_dirs, next_leaves, scratch).await?;
            } else if next_has_reuse {
                (block, scratch) = commit_then_reuse(
                    reader,
                    payload,
                    next_files,
                    next_size,
                    next_dirs,
                    next_leaves,
                    scratch,
                )
                .await?;
            } else {
                // Write ahead until the receipt arrives. write_all_buf advances
                // the cursor even if interrupted, so the next commit resumes at
                // the exact byte while monitoring its own receipt.
                let acknowledged = tokio::sync::Notify::new();
                let stop = acknowledged.notified();
                ((block, scratch), ()) = stream::commit_then(
                    reader,
                    payload,
                    |mut writer| async move {
                        let (mut ready, scratch) =
                            Block::prepare_copy(next_files, next_dirs, next_leaves, scratch)
                                .await?;
                        if let BlockData::Packed(wire) = &mut ready.data {
                            tokio::select! {
                                biased;
                                _ = stop => {}
                                result = wire.write_to(&mut writer) => result?,
                            }
                        }
                        Ok((ready, scratch))
                    },
                    |_| async {
                        acknowledged.notify_one();
                        Ok(())
                    },
                )
                .await?;
            }
            continue;
        }
        if let Some(next) = next {
            return stream::commit_then(
                reader,
                payload,
                |writer| offer(writer, next),
                |mut reader| async move { read_requests(&mut reader).await },
            )
            .await
            .map(|next| (Some(next), scratch));
        }
        stream::commit(reader, payload).await?;
        return Ok((None, scratch));
    }
}

pub(super) async fn run(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    path: PathBuf,
) -> Result<Stats, TransferError> {
    let walk = Walk::new(path)?;
    let mut stats = Stats::default();
    let mut scratch = BlockScratch::default();
    let (mut reader, writer) = tokio::io::split(&mut io);
    let mut exchange = Some(tokio::try_join!(
        offer(writer, walk),
        read_requests(&mut reader)
    )?);
    while let Some((manifest, requests)) = exchange {
        stats.manifest_frames += manifest.frames;
        (exchange, scratch) = send_window(&mut io, manifest, requests, &mut stats, scratch).await?;
    }
    Ok(stats)
}

#[cfg(test)]
mod tests {
    use super::*;
    use bytes::Buf;

    #[test]
    fn packed_encoding_balances_edits_and_skips_parallel_work_for_matches() {
        let src = vec![3; 1152 * 1024];
        let cancelled = tokio_util::sync::CancellationToken::new();
        let signature = delta::Signature::from_slice(&src, true, &cancelled).unwrap();
        let digest = delta::digest_bytes(&src);
        let mut edited = digest;
        edited[0] ^= 1;
        let batch = |edits: &[usize]| {
            (0..6)
                .map(|i| {
                    let hash = if edits.contains(&i) { edited } else { digest };
                    PackedEntry::reuse(&src, signature.clone(), hash)
                })
                .collect::<Vec<_>>()
        };
        for first in 0..6 {
            for second in first + 1..6 {
                let ranges = encoding_ranges(&batch(&[first, second]), ReuseBudget(2)).unwrap();
                assert_eq!(ranges.len(), 2);
                assert!(
                    ranges[0].contains(&first) && ranges[1].contains(&second),
                    "{first}, {second}: {ranges:?}"
                );
            }
        }
        // A long run of one-byte tags must not outweigh either edit.
        let mut prefixed: Vec<_> = (0..512)
            .map(|_| PackedEntry::Reuse(delta::PackedReuse::Unchanged))
            .collect();
        prefixed.extend(batch(&[0, 1]));
        let ranges = encoding_ranges(&prefixed, ReuseBudget(2)).unwrap();
        assert_eq!(ranges[0].end, 513, "{ranges:?}");

        // Empty copy entries also have no file data to encode.
        for entry in &mut prefixed[..512] {
            *entry = PackedEntry::Copy(&[]);
        }
        let ranges = encoding_ranges(&prefixed, ReuseBudget(2)).unwrap();
        assert_eq!(ranges[0].end, 513, "{ranges:?}");

        assert!(encoding_ranges(&batch(&[]), ReuseBudget(4)).is_none());
        assert!(encoding_ranges(&batch(&[1]), ReuseBudget(4)).is_none());
    }

    #[tokio::test]
    async fn packed_sender_bounds_buffers_when_the_large_file_changes_shards() {
        let root = tempfile::tempdir().unwrap();
        let cap = block::MAX_BYTES as usize;
        let small = cap / 16;
        let pair = cap - small;
        let quartet = cap - 3 * small;
        let mut scratch = BlockScratch {
            budget: ReuseBudget(4),
            ..Default::default()
        };
        // Move the large file between helpers, including a copy-only shard.
        for batch in [
            &[(small, true), (pair, true)][..],
            &[(pair, true), (small, true)],
            &[
                (small, true),
                (small, false),
                (small, true),
                (quartet, true),
            ],
            &[
                (small, true),
                (small, false),
                (quartet, true),
                (small, true),
            ],
            &[(cap, true)],
        ] {
            let mut files = Vec::new();
            let mut sigs = Vec::new();
            for (index, &(size, reuse)) in batch.iter().enumerate() {
                let path = root.path().join(index.to_string());
                fs::write(&path, vec![index as u8; size]).unwrap();
                let version = FileVersion::from(&fs::metadata(&path).unwrap());
                if reuse {
                    sigs.push(delta::Signature::missing());
                }
                files.push(BatchFile {
                    item: CopyItem {
                        target: ItemTarget::Path(path),
                        version,
                    },
                    reuse,
                });
            }
            let input = PackedInput::read(
                files,
                block::MAX_BYTES,
                std::mem::take(&mut scratch.raw),
                scratch.budget,
                Arc::default(),
                Arc::default(),
            )
            .await
            .unwrap();
            let mut digests = input.digests.iter();
            for (index, &(len, reuse)) in batch.iter().enumerate() {
                if reuse {
                    let expected = delta::digest_bytes(&vec![index as u8; len]);
                    assert_eq!(digests.next(), Some(&expected));
                }
            }
            assert!(digests.next().is_none());
            let (block, next) = Block::prepare_reuse_packed(input, sigs, block::MAX_BYTES, scratch)
                .await
                .unwrap();
            scratch = next;
            assert!(scratch.raw.capacity() <= cap);
            let BlockData::Packed(wire) = block.data else {
                panic!("expected a packed frame");
            };
            let mut data = wire.buf.as_slice();
            let raw_len = data.get_u32() as usize;
            let wire_len = data.get_u32() as usize;
            let raw = zstd::bulk::decompress(&data[..wire_len], raw_len).unwrap();
            let mut entries = raw.as_slice();
            for (index, &(size, reuse)) in batch.iter().enumerate() {
                if reuse {
                    assert_eq!(entries.get_u8(), delta::PACKED_LITERAL);
                }
                let (body, rest) = entries.split_at(size);
                assert!(body.iter().all(|&b| b == index as u8));
                entries = rest;
            }
            assert!(entries.is_empty());
        }
        let extra: usize = scratch
            .helpers
            .iter()
            .skip(1)
            .map(|worker| worker.out.capacity())
            .sum();
        assert!(
            extra <= delta::MAX_PACKED_REUSE_RAW,
            "retained {extra} extra encoded bytes"
        );
    }

    #[test]
    fn verify_window_dir_rejects_non_directory_even_with_matching_version() {
        let tmp = tempfile::tempdir().unwrap();
        let sub = tmp.path().join("sub");
        let link = tmp.path().join("link");
        fs::create_dir(&sub).unwrap();
        std::os::unix::fs::symlink(&sub, &link).unwrap();

        let dir_stat = statat(CWD, &sub, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let (dir_dev, dir_ino) = native::stat_id(&dir_stat);
        let dir = WindowDir {
            path: Arc::new(sub),
            dev: dir_dev,
            ino: dir_ino,
        };
        let dir_ver = FileVersion::from(&dir_stat);
        assert!(verify_window_dir(&dir, 0, &dir_stat, Some(dir_ver), &[]).is_ok());
        assert!(verify_window_dir(&dir, 0, &dir_stat, None, &[]).is_ok());

        let link_stat = statat(CWD, &link, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let (link_dev, link_ino) = native::stat_id(&link_stat);
        let recycled_dir = WindowDir {
            path: Arc::new(link),
            dev: link_dev,
            ino: link_ino,
        };
        let link_ver = FileVersion::from(&link_stat);
        assert!(matches!(
            verify_window_dir(&recycled_dir, 0, &link_stat, Some(link_ver), &[]),
            Err(Error::PreconditionFailed(Conflict::VersionMismatch))
        ));
        assert!(matches!(
            verify_window_dir(&recycled_dir, 0, &link_stat, None, &[]),
            Err(Error::PreconditionFailed(Conflict::VersionMismatch))
        ));
    }
}
