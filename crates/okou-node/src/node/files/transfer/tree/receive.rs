use super::{
    Conflict, Entry, Error, FD_POOL, HeldFd, LeafArena, LeafRef, MAX_DEPTH, MAX_ENTRIES,
    MAX_WINDOW, ManifestDecoder, Requests, Stats, TransferError, VERIFY_DIRFD_THRESHOLD,
    WRITEBACK_GROUP, block, check_location, check_name, cpu_workers, data_batches, delta, files,
    frame, more_frames, native, open_verify_dir, partition_by_weight, stream,
};
use crate::node::files::local::FileVersion;
use crate::node::files::native::WriteDirectory;
use crate::node::files::transfer::{
    Destination, FileAttributes, Offer, Plan, Stamp, Upload, can_reuse_basis, open_basis_sync,
    verify_version,
};
use bytes::Bytes;
use futures_util::future::join_all;
use rustix::fs::{AtFlags, CWD, FileType, Mode, Stat, fstat, readlinkat, statat, symlinkat};
use std::{
    collections::{HashSet, VecDeque},
    fs, io,
    os::{fd::AsFd, unix::fs::MetadataExt},
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite};
use tokio_util::sync::CancellationToken;

const INLINE_NAMES_LIMIT: usize = 12;

enum DirNames {
    Small(Vec<String>),
    Large(HashSet<String>),
}

impl Default for DirNames {
    fn default() -> Self {
        Self::Small(Vec::new())
    }
}

impl DirNames {
    fn contains(&self, name: &str) -> bool {
        match self {
            Self::Small(names) => names.iter().any(|existing| existing == name),
            Self::Large(names) => names.contains(name),
        }
    }

    fn insert_unique(&mut self, name: String) {
        match self {
            Self::Small(names) => {
                if names.len() < INLINE_NAMES_LIMIT {
                    names.push(name);
                    return;
                }
                let mut set = HashSet::with_capacity(names.len() * 2 + 2);
                set.extend(names.drain(..));
                set.insert(name);
                *self = Self::Large(set);
            }
            Self::Large(names) => {
                names.insert(name);
            }
        }
    }
}

struct SkipDir {
    path: PathBuf,
    dev: u64,
    ino: u64,
    verify_unchanged: Option<Stat>,
    file_count: u32,
}

struct SkippedFile {
    dir: u32,
    leaf: LeafRef,
    existing: FileVersion,
}

#[derive(Default)]
struct SkippedFiles {
    dirs: Vec<SkipDir>,
    leaves: LeafArena,
    files: Vec<SkippedFile>,
    fallback: Vec<(PathBuf, FileVersion)>,
}

impl SkippedFiles {
    fn len(&self) -> usize {
        self.files.len() + self.fallback.len()
    }

    fn is_empty(&self) -> bool {
        self.files.is_empty() && self.fallback.is_empty()
    }

    fn push_dir(&mut self, path: PathBuf, dev: u64, ino: u64) -> files::Result<u32> {
        let idx = u32::try_from(self.dirs.len())
            .map_err(|_| Error::Internal("Too many skipped directories".into()))?;
        self.dirs.push(SkipDir {
            path,
            dev,
            ino,
            verify_unchanged: None,
            file_count: 0,
        });
        Ok(idx)
    }

    fn push_file(&mut self, dir: u32, leaf: LeafRef, existing: FileVersion) -> files::Result<()> {
        let slot = self
            .dirs
            .get_mut(dir as usize)
            .ok_or_else(|| Error::Internal("Invalid skipped directory index".into()))?;
        slot.file_count = slot.file_count.saturating_add(1);
        self.files.push(SkippedFile {
            dir,
            leaf,
            existing,
        });
        Ok(())
    }

    fn verify(self, cancelled: &CancellationToken) -> files::Result<()> {
        // Group skipped files by directory index so multi-file directories use
        // one transient verification descriptor at a time without retaining
        // descriptors across network round trips.
        let mut starts = Vec::with_capacity(self.dirs.len() + 1);
        let mut total = 0usize;
        for dir in &self.dirs {
            starts.push(total);
            total += dir.file_count as usize;
        }
        starts.push(total);
        let mut write_pos = starts.get(..self.dirs.len()).unwrap_or(&[]).to_vec();
        let mut order = vec![0u32; self.files.len()];
        for (idx, file) in self.files.iter().enumerate() {
            if let Some(pos) = write_pos.get_mut(file.dir as usize) {
                if let Some(slot) = order.get_mut(*pos) {
                    *slot = idx as u32;
                }
                *pos += 1;
            }
        }

        for (dir_idx, dir) in self.dirs.iter().enumerate() {
            native::check_active(cancelled)?;
            let start = starts.get(dir_idx).copied().unwrap_or(0);
            let end = starts.get(dir_idx + 1).copied().unwrap_or(start);
            let file_indices = order.get(start..end).unwrap_or(&[]);
            if file_indices.len() >= VERIFY_DIRFD_THRESHOLD {
                let (dir_fd, current) = open_verify_dir(&dir.path)?;
                if let Some(initial) = &dir.verify_unchanged {
                    verify_existing_dir(initial, &current)?;
                } else {
                    native::check_stat_location(&current, dir.dev, dir.ino)?;
                }
                for &file_idx in file_indices {
                    native::check_active(cancelled)?;
                    let file = self
                        .files
                        .get(file_idx as usize)
                        .ok_or_else(|| Error::Internal("Invalid skipped file index".into()))?;
                    if let Some(fd) = &dir_fd {
                        super::verify_entry_at(
                            fd.as_fd(),
                            self.leaves.cstr(file.leaf)?,
                            file.existing,
                        )?;
                    } else {
                        let path = dir.path.join(self.leaves.as_str(file.leaf)?);
                        super::verify_entry(&path, file.existing)?;
                    }
                }
            } else {
                if let Some(initial) = &dir.verify_unchanged {
                    verify_unchanged_dir(&dir.path, initial)?;
                } else if !file_indices.is_empty() {
                    let current = statat(CWD, &dir.path, AtFlags::SYMLINK_NOFOLLOW)?;
                    native::check_stat_location(&current, dir.dev, dir.ino)?;
                }
                for &file_idx in file_indices {
                    native::check_active(cancelled)?;
                    let file = self
                        .files
                        .get(file_idx as usize)
                        .ok_or_else(|| Error::Internal("Invalid skipped file index".into()))?;
                    let path = dir.path.join(self.leaves.as_str(file.leaf)?);
                    super::verify_entry(&path, file.existing)?;
                }
            }
        }
        for (path, old) in self.fallback {
            native::check_active(cancelled)?;
            super::verify_entry(&path, old)?;
        }
        Ok(())
    }
}

enum DirParent {
    RootParent(Arc<WriteDirectory>),
    Dir(Arc<DeferredDir>),
}

enum DirKind {
    New { mode: Mode },
    Existing { initial: Stat, mtime_matches: bool },
}

enum DirState {
    Unopened,
    Open(Arc<WriteDirectory>, HeldFd),
    Finished,
}

struct DeferredLink {
    path: PathBuf,
    target: String,
}

fn verify_existing_dir(initial: &Stat, current: &Stat) -> files::Result<()> {
    if FileType::from_raw_mode(current.st_mode) != FileType::Directory
        || (current.st_dev, current.st_ino) != (initial.st_dev, initial.st_ino)
    {
        return Err(Error::Conflict(Conflict::DirectoryChanged));
    }
    verify_version(initial, current)
}

fn verify_unchanged_dir(path: &Path, initial: &Stat) -> files::Result<()> {
    let current = statat(CWD, path, AtFlags::SYMLINK_NOFOLLOW)?;
    verify_existing_dir(initial, &current)
}

fn check_dir_location(path: &Path, initial: &Stat) -> files::Result<Stat> {
    let current = statat(CWD, path, AtFlags::SYMLINK_NOFOLLOW)?;
    let (dev, ino) = native::stat_id(initial);
    native::check_stat_location(&current, dev, ino)?;
    Ok(current)
}

fn check_handle_stat(path: &Path, handle: &fs::File) -> files::Result<Stat> {
    let current = statat(CWD, path, AtFlags::SYMLINK_NOFOLLOW)?;
    let pinned = fstat(handle)?;
    let (dev, ino) = native::stat_id(&pinned);
    native::check_stat_location(&current, dev, ino)?;
    Ok(pinned)
}

fn open_existing_child(
    parent_wd: &WriteDirectory,
    path: &Path,
    initial: &Stat,
) -> files::Result<Arc<WriteDirectory>> {
    let leaf = path.file_name().ok_or(Error::PermissionDenied)?;
    let wd = match parent_wd.open_child(leaf, None) {
        Ok(wd) => Arc::new(wd),
        Err(err) => {
            verify_unchanged_dir(path, initial)?;
            return Err(err);
        }
    };
    verify_existing_dir(initial, &check_handle_stat(path, &wd.handle)?)?;
    Ok(wd)
}

// Owned, parent-less subtree attached to a parent's deferred_children once the
// child leaves the traversal stack without copied files. Removing the upward
// parent reference makes Arc cycles impossible when a transfer cancels or fails.
struct DeferredSubtree {
    path: PathBuf,
    modified: std::time::SystemTime,
    kind: DirKind,
    needs_finish: bool,
    deferred_links: Vec<DeferredLink>,
    deferred_children: Vec<DeferredSubtree>,
    state: DirState,
    needs_parent_wd: bool,
}

impl DeferredSubtree {
    fn finish(
        self,
        parent_path: &Path,
        parent_wd: Option<&WriteDirectory>,
        cancelled: &CancellationToken,
        open_dirs: &AtomicUsize,
    ) -> files::Result<()> {
        native::check_active(cancelled)?;
        let wd = match self.state {
            DirState::Finished => return Ok(()),
            DirState::Open(wd, held) => Some((wd, held)),
            DirState::Unopened if self.needs_parent_wd => {
                let parent_wd = parent_wd.ok_or_else(|| {
                    Error::Internal("Missing open parent for deferred directory".into())
                })?;
                check_location(parent_path, &parent_wd.handle)?;
                let opened = match &self.kind {
                    DirKind::New { mode } => {
                        let leaf = self.path.file_name().ok_or(Error::PermissionDenied)?;
                        let created = Arc::new(parent_wd.create_child(leaf, *mode)?);
                        check_location(&self.path, &created.handle)?;
                        created
                    }
                    DirKind::Existing { initial, .. } => {
                        open_existing_child(parent_wd, &self.path, initial)?
                    }
                };
                open_dirs.fetch_add(1, Ordering::Relaxed);
                Some((opened, FD_POOL.hold_fd()))
            }
            DirState::Unopened => None,
        };
        if let Some((wd, _held)) = wd {
            for link in self.deferred_links {
                native::check_active(cancelled)?;
                check_location(&self.path, &wd.handle)?;
                let name = link.path.file_name().ok_or(Error::PermissionDenied)?;
                symlinkat(link.target.as_str(), &wd.handle, name)?;
            }
            for child in self.deferred_children {
                native::check_active(cancelled)?;
                child.finish(&self.path, Some(&wd), cancelled, open_dirs)?;
            }
            native::check_active(cancelled)?;
            open_dirs.fetch_sub(1, Ordering::Relaxed);
            let current = check_handle_stat(&self.path, &wd.handle)?;
            if self.needs_finish {
                wd.finish(self.modified)?;
            } else if let DirKind::Existing { initial, .. } = &self.kind {
                verify_existing_dir(initial, &current)?;
            }
        } else {
            for child in self.deferred_children {
                native::check_active(cancelled)?;
                child.finish(&self.path, None, cancelled, open_dirs)?;
            }
            native::check_active(cancelled)?;
            if let DirKind::Existing { initial, .. } = &self.kind {
                verify_unchanged_dir(&self.path, initial)?;
            }
        }
        Ok(())
    }
}

// New directories stay uncreated and existing mutated directories stay unopened
// until a publication wave writes inside them or commit finishes empty/link-only
// subtrees. Each directory stays pinned through all mutations and closes as soon
// as its last operation finishes, keeping descriptor use within directory_limit.
struct DeferredDir {
    parent: DirParent,
    path: PathBuf,
    modified: std::time::SystemTime,
    kind: DirKind,
    mutated: AtomicBool,
    counted_in_parent: AtomicBool,
    pending_files: AtomicUsize,
    empty_depth: AtomicUsize,
    deferred_links: Mutex<Vec<DeferredLink>>,
    deferred_children: Mutex<Vec<DeferredSubtree>>,
    state: Mutex<DirState>,
}

impl DeferredDir {
    fn new_dir(parent: DirParent, path: PathBuf, attrs: FileAttributes) -> Arc<Self> {
        Arc::new(Self {
            parent,
            path,
            modified: attrs.modified,
            kind: DirKind::New { mode: attrs.mode },
            mutated: AtomicBool::new(false),
            counted_in_parent: AtomicBool::new(false),
            pending_files: AtomicUsize::new(1),
            empty_depth: AtomicUsize::new(0),
            deferred_links: Mutex::new(Vec::new()),
            deferred_children: Mutex::new(Vec::new()),
            state: Mutex::new(DirState::Unopened),
        })
    }

    fn existing(
        parent: DirParent,
        path: PathBuf,
        initial: Stat,
        offer_stamp: Stamp,
        modified: std::time::SystemTime,
        pinned: Option<(Arc<WriteDirectory>, HeldFd)>,
        open_dirs: &AtomicUsize,
    ) -> Arc<Self> {
        let mtime_matches = (initial.st_mtime, initial.st_mtime_nsec as u32)
            == (offer_stamp.mtime, offer_stamp.mtime_ns);
        let state = match pinned {
            Some((wd, held)) => {
                open_dirs.fetch_add(1, Ordering::Relaxed);
                DirState::Open(wd, held)
            }
            None => DirState::Unopened,
        };
        Arc::new(Self {
            parent,
            path,
            modified,
            kind: DirKind::Existing {
                initial,
                mtime_matches,
            },
            mutated: AtomicBool::new(false),
            counted_in_parent: AtomicBool::new(false),
            pending_files: AtomicUsize::new(1),
            empty_depth: AtomicUsize::new(0),
            deferred_links: Mutex::new(Vec::new()),
            deferred_children: Mutex::new(Vec::new()),
            state: Mutex::new(state),
        })
    }

    fn is_existing(&self) -> bool {
        matches!(self.kind, DirKind::Existing { .. })
    }

    fn initial(&self) -> Option<&Stat> {
        match &self.kind {
            DirKind::Existing { initial, .. } => Some(initial),
            DirKind::New { .. } => None,
        }
    }

    fn mark_mutated(&self) {
        self.mutated.store(true, Ordering::Relaxed);
    }

    fn mark_left(&self) {
        self.pending_files.fetch_sub(1, Ordering::AcqRel);
    }

    fn needs_finish(&self) -> bool {
        match &self.kind {
            DirKind::New { .. } => true,
            DirKind::Existing { mtime_matches, .. } => {
                !*mtime_matches || self.mutated.load(Ordering::Relaxed)
            }
        }
    }

    fn is_unopened(&self) -> bool {
        matches!(
            *self.state.lock().unwrap_or_else(|e| e.into_inner()),
            DirState::Unopened
        )
    }

    fn is_open(&self) -> bool {
        matches!(
            *self.state.lock().unwrap_or_else(|e| e.into_inner()),
            DirState::Open(..)
        )
    }

    fn open_handle(&self) -> Option<Arc<WriteDirectory>> {
        match &*self.state.lock().unwrap_or_else(|e| e.into_inner()) {
            DirState::Open(wd, _) => Some(wd.clone()),
            DirState::Unopened | DirState::Finished => None,
        }
    }

    fn push_link(&self, path: PathBuf, target: String) {
        self.deferred_links
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push(DeferredLink { path, target });
    }

    fn push_child(&self, child: DeferredSubtree) {
        self.deferred_children
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push(child);
    }

    fn into_subtree(self: Arc<Self>) -> files::Result<DeferredSubtree> {
        let dir = Arc::into_inner(self).ok_or_else(|| {
            Error::Internal("Deferred directory still has active references".into())
        })?;
        let mutated = dir.mutated.into_inner();
        let deferred_links = dir
            .deferred_links
            .into_inner()
            .unwrap_or_else(|e| e.into_inner());
        let deferred_children = dir
            .deferred_children
            .into_inner()
            .unwrap_or_else(|e| e.into_inner());
        let state = dir.state.into_inner().unwrap_or_else(|e| e.into_inner());
        let needs_finish = match &dir.kind {
            DirKind::New { .. } => true,
            DirKind::Existing { mtime_matches, .. } => !*mtime_matches || mutated,
        };
        let needs_parent_wd = matches!(state, DirState::Unopened)
            && (needs_finish
                || !deferred_links.is_empty()
                || deferred_children.iter().any(|child| child.needs_parent_wd));
        Ok(DeferredSubtree {
            path: dir.path,
            modified: dir.modified,
            kind: dir.kind,
            needs_finish,
            deferred_links,
            deferred_children,
            state,
            needs_parent_wd,
        })
    }

    fn unopened_chain(self: &Arc<Self>, seen: &HashSet<*const Self>) -> Vec<*const Self> {
        let mut added = Vec::new();
        let mut current = Some(self);
        while let Some(dir) = current {
            let ptr = Arc::as_ptr(dir);
            if seen.contains(&ptr) || !dir.is_unopened() {
                break;
            }
            added.push(ptr);
            current = match &dir.parent {
                DirParent::Dir(parent) => Some(parent),
                DirParent::RootParent(_) => None,
            };
        }
        added
    }

    fn max_ancestor_empty_depth(self: &Arc<Self>) -> usize {
        let mut depth = 0;
        let mut current = Some(self);
        while let Some(dir) = current {
            depth = depth.max(dir.empty_depth.load(Ordering::Relaxed));
            current = match &dir.parent {
                DirParent::Dir(parent) => Some(parent),
                DirParent::RootParent(_) => None,
            };
        }
        depth
    }

    fn materialize(
        self: &Arc<Self>,
        cancelled: &CancellationToken,
        open_dirs: &AtomicUsize,
    ) -> files::Result<Arc<WriteDirectory>> {
        {
            let state = self.state.lock().unwrap_or_else(|e| e.into_inner());
            match &*state {
                DirState::Open(dir, _) => return Ok(dir.clone()),
                DirState::Finished => {
                    return Err(Error::Internal("Directory already finished".into()));
                }
                DirState::Unopened => {}
            }
        }
        let parent_wd = match &self.parent {
            DirParent::RootParent(wd) => {
                native::check_parent(&self.path, wd)?;
                wd.clone()
            }
            DirParent::Dir(parent) => {
                let wd = parent.materialize(cancelled, open_dirs)?;
                check_location(&parent.path, &wd.handle)?;
                wd
            }
        };
        native::check_active(cancelled)?;
        let opened = match &self.kind {
            DirKind::New { mode } => {
                let leaf = self.path.file_name().ok_or(Error::PermissionDenied)?;
                let created = Arc::new(parent_wd.create_child(leaf, *mode)?);
                check_location(&self.path, &created.handle)?;
                created
            }
            DirKind::Existing { initial, .. } => {
                open_existing_child(&parent_wd, &self.path, initial)?
            }
        };
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        *state = DirState::Open(opened.clone(), FD_POOL.hold_fd());
        open_dirs.fetch_add(1, Ordering::Relaxed);
        Ok(opened)
    }

    // Open an existing directory directly without pinning its unopened existing
    // ancestors. Keeps transient traversal handles bounded to two descriptors.
    fn open_leaf_existing(
        self: &Arc<Self>,
        cancelled: &CancellationToken,
        open_dirs: &AtomicUsize,
    ) -> files::Result<Arc<WriteDirectory>> {
        {
            let state = self.state.lock().unwrap_or_else(|e| e.into_inner());
            match &*state {
                DirState::Open(dir, _) => return Ok(dir.clone()),
                DirState::Finished => {
                    return Err(Error::Internal("Directory already finished".into()));
                }
                DirState::Unopened => {}
            }
        }
        let mut chain = Vec::new();
        let mut current = self.clone();
        let mut parent_wd = loop {
            chain.push(current.clone());
            match &current.parent {
                DirParent::RootParent(wd) => {
                    native::check_parent(&current.path, wd)?;
                    break wd.clone();
                }
                DirParent::Dir(parent) => {
                    if let Some(wd) = parent.open_handle() {
                        check_location(&parent.path, &wd.handle)?;
                        break wd;
                    }
                    current = parent.clone();
                }
            }
        };
        chain.reverse();
        for dir in &chain {
            native::check_active(cancelled)?;
            let initial = dir.initial().ok_or_else(|| {
                Error::Internal("Expected existing directory in ancestor chain".into())
            })?;
            parent_wd = open_existing_child(&parent_wd, &dir.path, initial)?;
        }
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        *state = DirState::Open(parent_wd.clone(), FD_POOL.hold_fd());
        open_dirs.fetch_add(1, Ordering::Relaxed);
        Ok(parent_wd)
    }

    // Find or open the deepest existing/open ancestor for staging a large file
    // whose new descendant directories cannot open until early_finish_dirs closes.
    fn staging_anchor(
        self: &Arc<Self>,
        cancelled: &CancellationToken,
        open_dirs: &AtomicUsize,
    ) -> files::Result<Arc<WriteDirectory>> {
        let mut current = self.clone();
        loop {
            match &current.parent {
                DirParent::RootParent(wd) => {
                    native::check_parent(&current.path, wd)?;
                    return Ok(wd.clone());
                }
                DirParent::Dir(parent) => {
                    if let Some(wd) = parent.open_handle() {
                        check_location(&parent.path, &wd.handle)?;
                        return Ok(wd);
                    }
                    if parent.is_existing() {
                        return parent.open_leaf_existing(cancelled, open_dirs);
                    }
                    current = parent.clone();
                }
            }
        }
    }

    fn finish_self(
        self: &Arc<Self>,
        cancelled: &CancellationToken,
        open_dirs: &AtomicUsize,
    ) -> files::Result<()> {
        let links = std::mem::take(
            &mut *self
                .deferred_links
                .lock()
                .unwrap_or_else(|e| e.into_inner()),
        );
        let children = std::mem::take(
            &mut *self
                .deferred_children
                .lock()
                .unwrap_or_else(|e| e.into_inner()),
        );
        if !links.is_empty() || !children.is_empty() {
            let wd = if !links.is_empty() || children.iter().any(|child| child.needs_parent_wd) {
                Some(self.materialize(cancelled, open_dirs)?)
            } else {
                self.open_handle()
            };
            if let Some(wd) = &wd {
                for link in links {
                    native::check_active(cancelled)?;
                    check_location(&self.path, &wd.handle)?;
                    let name = link.path.file_name().ok_or(Error::PermissionDenied)?;
                    symlinkat(link.target.as_str(), &wd.handle, name)?;
                }
            }
            for child in children {
                native::check_active(cancelled)?;
                child.finish(&self.path, wd.as_deref(), cancelled, open_dirs)?;
            }
        }
        native::check_active(cancelled)?;
        if self.needs_finish() {
            if self.is_unopened() {
                let _ = self.materialize(cancelled, open_dirs)?;
            }
            let (dir, _held) = {
                let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
                match std::mem::replace(&mut *state, DirState::Finished) {
                    DirState::Open(dir, held) => (dir, held),
                    DirState::Finished => return Ok(()),
                    DirState::Unopened => {
                        *state = DirState::Unopened;
                        return Err(Error::Internal("Cannot finish unopened directory".into()));
                    }
                }
            };
            open_dirs.fetch_sub(1, Ordering::Relaxed);
            check_location(&self.path, &dir.handle)?;
            dir.finish(self.modified)?;
        } else {
            let prior = {
                let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
                std::mem::replace(&mut *state, DirState::Finished)
            };
            match prior {
                DirState::Open(dir, _held) => {
                    open_dirs.fetch_sub(1, Ordering::Relaxed);
                    let current = check_handle_stat(&self.path, &dir.handle)?;
                    if let Some(initial) = self.initial() {
                        verify_existing_dir(initial, &current)?;
                    }
                    drop(dir);
                }
                DirState::Unopened => {
                    if let Some(initial) = self.initial() {
                        verify_unchanged_dir(&self.path, initial)?;
                    }
                }
                DirState::Finished => return Ok(()),
            }
        }
        if self.counted_in_parent.swap(false, Ordering::AcqRel)
            && let DirParent::Dir(parent) = &self.parent
        {
            parent.complete_file_op(cancelled, open_dirs)?;
        }
        Ok(())
    }

    fn complete_file_op(
        self: &Arc<Self>,
        cancelled: &CancellationToken,
        open_dirs: &AtomicUsize,
    ) -> files::Result<()> {
        if self.pending_files.fetch_sub(1, Ordering::AcqRel) == 1 {
            self.finish_self(cancelled, open_dirs)?;
        }
        Ok(())
    }
}

struct StackEntry {
    dir: Arc<DeferredDir>,
    names: DirNames,
    names_bytes: usize,
    scan_handle: Option<Arc<WriteDirectory>>,
    skip_dir_idx: Option<u32>,
}

// Keep an existing directory open. Its inode can be reused as soon as
// the last reference is dropped, even during the wait for the first offer.
pub(super) struct Target {
    entry: Destination,
    directory: Option<(WriteDirectory, HeldFd)>,
    held_parent: Option<HeldFd>,
}

impl Target {
    pub(super) async fn pin(path: PathBuf) -> files::Result<Self> {
        tokio::task::spawn_blocking(move || {
            let parent = WriteDirectory::pin(&path)?;
            Self::inspect(path, parent)
        })
        .await
        .map_err(io::Error::from)?
    }

    fn inspect(path: PathBuf, parent: Arc<WriteDirectory>) -> files::Result<Self> {
        let held_parent = FD_POOL.hold_fd();
        let entry = Destination::inspect_in(path, parent)?;
        let directory = if entry.file_type() == Some(FileType::Directory) {
            let leaf = entry.path.file_name().ok_or(Error::PermissionDenied)?;
            Some((entry.directory.open_child(leaf, None)?, FD_POOL.hold_fd()))
        } else {
            None
        };
        Ok(Self {
            entry,
            directory,
            held_parent: Some(held_parent),
        })
    }

    fn root_file_in(
        dest: Destination,
        parent: FileParent,
        offer: Offer,
        allow_reuse: bool,
        batch: &mut Prepared,
    ) -> files::Result<()> {
        let dest = dest.regular_file()?;
        let mut decision = offer.stamp.plan(dest.existing.as_ref().map(Stamp::from));
        let index = batch.file_count;
        if decision == Plan::Skip {
            offer.validate()?;
            let existing = dest
                .existing
                .ok_or(Error::BadRequest("Cannot skip a missing file"))?;
            batch
                .skipped
                .fallback
                .push((dest.path, FileVersion::from(&existing)));
            batch.file_count += 1;
            return Ok(());
        }
        let attrs = offer.attributes()?;
        if decision == Plan::Copy
            && allow_reuse
            && can_reuse_basis(offer.stamp.size, dest.existing.as_ref())
        {
            decision = Plan::Reuse;
        }
        batch.active_files.push(ActiveFile {
            index,
            path: dest.path,
            parent,
            existing: dest.existing,
            attrs,
            size: offer.stamp.size,
            decision,
        });
        batch.file_count += 1;
        Ok(())
    }

    fn check_existing_link(dest: &Destination, target: &str) -> files::Result<Option<SkippedLink>> {
        let Some(old) = dest.existing.as_ref() else {
            return Ok(None);
        };
        let name = dest.path.file_name().ok_or(Error::PermissionDenied)?;
        if dest.file_type() != Some(FileType::Symlink)
            || readlinkat(&dest.directory.handle, name, Vec::new())?.as_bytes() != target.as_bytes()
        {
            return Err(Error::Conflict(Conflict::AlreadyExists));
        }
        let pmeta = dest.directory.handle.metadata()?;
        Ok(Some(SkippedLink {
            path: dest.path.clone(),
            existing: FileVersion::from(old),
            parent_id: (pmeta.dev(), pmeta.ino()),
        }))
    }
}

struct Tree {
    root: Option<Target>,
    _root_parent_fd: Option<HeldFd>,
    stack: Vec<StackEntry>,
    names_size: usize,
}

enum FileParent {
    RootParent(Arc<WriteDirectory>),
    Dir(Arc<DeferredDir>),
}

struct ActiveFile {
    index: usize,
    path: PathBuf,
    parent: FileParent,
    existing: Option<Stat>,
    attrs: FileAttributes,
    size: u64,
    decision: Plan,
}

struct CopyFile {
    path: PathBuf,
    parent: FileParent,
    existing: Option<Stat>,
    attrs: FileAttributes,
    size: u64,
    reuse: bool,
}

async fn stage_single_file(
    file: &CopyFile,
    fits_single: bool,
    open_dirs: &Arc<AtomicUsize>,
) -> files::Result<(Upload, Option<Arc<DeferredDir>>, bool)> {
    let (dest, deferred_parent, deferred_target) = match &file.parent {
        FileParent::RootParent(directory) => (
            Destination {
                path: file.path.clone(),
                existing: file.existing,
                directory: directory.clone(),
            },
            None,
            false,
        ),
        FileParent::Dir(parent) => {
            let open = open_dirs.clone();
            let dir = parent.clone();
            let (directory, deferred_target) = if fits_single {
                let directory =
                    native::run_change(move |cancelled| dir.materialize(cancelled, &open)).await?;
                (directory, false)
            } else if parent.is_existing() {
                let directory =
                    native::run_change(move |cancelled| dir.open_leaf_existing(cancelled, &open))
                        .await?;
                (directory, false)
            } else {
                let directory =
                    native::run_change(move |cancelled| dir.staging_anchor(cancelled, &open))
                        .await?;
                (directory, true)
            };
            (
                Destination {
                    path: file.path.clone(),
                    existing: file.existing,
                    directory,
                },
                Some(parent.clone()),
                deferred_target,
            )
        }
    };
    let stage = dest.stage(None).await?;
    Ok((stage, deferred_parent, deferred_target))
}

struct SkippedLink {
    path: PathBuf,
    existing: FileVersion,
    parent_id: (u64, u64),
}

impl SkippedLink {
    fn verify(self) -> files::Result<()> {
        let parent = self
            .path
            .parent()
            .ok_or(Error::BadRequest("Expected a parent"))?;
        let pmeta = fs::metadata(parent)?;
        if (pmeta.dev(), pmeta.ino()) != self.parent_id {
            return Err(Error::Conflict(Conflict::DirectoryChanged));
        }
        // The literal target matched during preparation. Only the original link can be skipped.
        super::verify_entry(&self.path, self.existing)
    }
}

struct TailLink {
    path: PathBuf,
    parent: FileParent,
    target: String,
}

impl TailLink {
    fn publish(self, cancelled: &CancellationToken, open_dirs: &AtomicUsize) -> files::Result<()> {
        let parent_wd = match &self.parent {
            FileParent::RootParent(wd) => {
                native::check_parent(&self.path, wd)?;
                wd.clone()
            }
            FileParent::Dir(dir) => {
                let wd = dir.materialize(cancelled, open_dirs)?;
                check_location(&dir.path, &wd.handle)?;
                wd
            }
        };
        let name = self.path.file_name().ok_or(Error::PermissionDenied)?;
        symlinkat(self.target.as_str(), &parent_wd.handle, name)?;
        Ok(())
    }
}

#[derive(Default)]
struct Prepared {
    prev_stack: Vec<Arc<DeferredDir>>,
    file_count: usize,
    active_files: Vec<ActiveFile>,
    skipped: SkippedFiles,
    skipped_links: Vec<SkippedLink>,
    root_links: Vec<TailLink>,
    left_dirs: Vec<(Arc<DeferredDir>, Option<u32>)>,
}

struct CheckedName {
    #[cfg(target_os = "macos")]
    key: String,
    bytes: usize,
}

impl Tree {
    fn validate_child_name(&self, name: &str) -> files::Result<CheckedName> {
        let dir = self
            .stack
            .last()
            .ok_or(Error::BadRequest("Unexpected second root"))?;
        check_name(name)?;
        let parent_len = dir.dir.path.as_os_str().len();
        if parent_len + 1 + name.len() >= libc::PATH_MAX as usize {
            return Err(Error::BadRequest("Tree path is too long"));
        }
        // macOS volumes can resolve canonically equivalent spellings to
        // the same entry. Keep the original path and normalize only the key.
        #[cfg(target_os = "macos")]
        let key: String = {
            use unicode_normalization::UnicodeNormalization;
            name.to_lowercase().nfc().collect()
        };
        #[cfg(target_os = "macos")]
        let lookup = key.as_str();
        #[cfg(not(target_os = "macos"))]
        let lookup = name;
        let bytes = lookup.len() + 48;
        if self.names_size + bytes > 32 * 1024 * 1024 {
            return Err(Error::BadRequest("Too many names in open directories"));
        }
        if dir.names.contains(lookup) {
            return Err(Error::Conflict(Conflict::AmbiguousName));
        }
        Ok(CheckedName {
            #[cfg(target_os = "macos")]
            key,
            bytes,
        })
    }

    fn record_child_name(&mut self, name: String, checked: CheckedName) -> files::Result<()> {
        let dir = self
            .stack
            .last_mut()
            .ok_or(Error::BadRequest("Unexpected second root"))?;
        #[cfg(target_os = "macos")]
        let key = {
            let _ = name;
            checked.key
        };
        #[cfg(not(target_os = "macos"))]
        let key = name;
        self.names_size += checked.bytes;
        dir.names_bytes += checked.bytes;
        dir.names.insert_unique(key);
        Ok(())
    }

    fn child_path(&mut self, name: String) -> files::Result<PathBuf> {
        let checked = self.validate_child_name(&name)?;
        let path = self
            .stack
            .last()
            .ok_or(Error::BadRequest("Unexpected second root"))?
            .dir
            .path
            .join(&name);
        self.record_child_name(name, checked)?;
        Ok(path)
    }

    fn take_root(&mut self, name: &str) -> files::Result<Option<Target>> {
        let Some(mut root) = self.root.take() else {
            return Ok(None);
        };
        if !name.is_empty() {
            return Err(Error::BadRequest("Expected the transfer root"));
        }
        native::check_parent(&root.entry.path, &root.entry.directory)?;
        self._root_parent_fd = root.held_parent.take();
        Ok(Some(root))
    }

    fn scan_handle_count(&self) -> usize {
        self.stack
            .iter()
            .filter(|entry| entry.scan_handle.is_some())
            .count()
    }

    fn evict_for_scan(&mut self, keep_idx: usize) {
        for (idx, entry) in self.stack.iter_mut().enumerate() {
            if idx != keep_idx && entry.scan_handle.take().is_some() {
                break;
            }
        }
    }

    fn verify_open_locations(&self) -> files::Result<()> {
        for entry in &self.stack {
            if let Some(initial) = entry.dir.initial() {
                check_dir_location(&entry.dir.path, initial)?;
            }
        }
        Ok(())
    }

    fn release_scan_handles(&mut self) {
        for entry in &mut self.stack {
            entry.scan_handle = None;
        }
    }

    // Ensure the top existing directory on the active traversal stack has an
    // open descriptor, returning an owned handle only when using DirState::Open
    // (such as root) so normal subdirectories can borrow `scan_handle` directly.
    fn ensure_top_scan_handle(
        &mut self,
        open_dirs: &AtomicUsize,
        directory_limit: usize,
    ) -> files::Result<Option<Arc<WriteDirectory>>> {
        let top = self
            .stack
            .last()
            .ok_or(Error::BadRequest("Unexpected second root"))?;
        if top.scan_handle.is_some() {
            return Ok(None);
        }
        if let Some(wd) = top.dir.open_handle() {
            return Ok(Some(wd));
        }
        let top_idx = self.stack.len() - 1;
        let (anchor, mut parent_wd) = self
            .stack
            .iter()
            .enumerate()
            .take(top_idx)
            .rev()
            .find_map(|(idx, entry)| {
                entry
                    .dir
                    .open_handle()
                    .or_else(|| entry.scan_handle.clone())
                    .map(|wd| (idx, wd))
            })
            .ok_or_else(|| {
                Error::Internal("Missing pinned ancestor for existing directory".into())
            })?;
        for idx in (anchor + 1)..=top_idx {
            let dir = self
                .stack
                .get(idx)
                .ok_or_else(|| Error::Internal("Missing scan stack entry".into()))?
                .dir
                .clone();
            let initial = dir.initial().ok_or_else(|| {
                Error::Internal("Expected existing directory on scan stack".into())
            })?;
            if open_dirs.load(Ordering::Relaxed) + self.scan_handle_count() >= directory_limit {
                self.evict_for_scan(idx - 1);
            }
            let wd = open_existing_child(&parent_wd, &dir.path, initial)?;
            if let Some(entry) = self.stack.get_mut(idx) {
                entry.scan_handle = Some(wd.clone());
            }
            parent_wd = wd;
        }
        Ok(None)
    }

    fn top_scan_handle(
        &mut self,
        open_dirs: &AtomicUsize,
        directory_limit: usize,
    ) -> files::Result<Arc<WriteDirectory>> {
        if let Some(wd) = self.ensure_top_scan_handle(open_dirs, directory_limit)? {
            return Ok(wd);
        }
        self.stack
            .last()
            .and_then(|entry| entry.scan_handle.clone())
            .ok_or_else(|| Error::Internal("Missing scan handle after ensure".into()))
    }

    fn prepare(
        &mut self,
        frame: Vec<Entry>,
        batch: &mut Prepared,
        open_dirs: &AtomicUsize,
        directory_limit: usize,
        allow_reuse: bool,
        cancelled: &CancellationToken,
    ) -> files::Result<()> {
        for entry in frame {
            native::check_active(cancelled)?;
            match entry {
                Entry::Directory(name, offer) => {
                    let attrs = offer.attributes()?;
                    if self.stack.len() >= MAX_DEPTH {
                        return Err(Error::BadRequest("Directory tree exceeds depth limit"));
                    }
                    if let Some(root) = self.take_root(&name)? {
                        let dir = match root.directory {
                            Some((wd, held)) => {
                                let initial = check_handle_stat(&root.entry.path, &wd.handle)?;
                                DeferredDir::existing(
                                    DirParent::RootParent(root.entry.directory),
                                    root.entry.path,
                                    initial,
                                    offer.stamp,
                                    attrs.modified,
                                    Some((Arc::new(wd), held)),
                                    open_dirs,
                                )
                            }
                            None if root.entry.existing.is_none() => {
                                // Catch a directory created concurrently during negotiation
                                // before requesting any file data.
                                match fs::symlink_metadata(&root.entry.path) {
                                    Ok(_) => return Err(Error::Conflict(Conflict::AlreadyExists)),
                                    Err(err) if err.kind() == io::ErrorKind::NotFound => {}
                                    Err(err) => return Err(err.into()),
                                }
                                DeferredDir::new_dir(
                                    DirParent::RootParent(root.entry.directory),
                                    root.entry.path,
                                    attrs,
                                )
                            }
                            None => return Err(Error::NotDirectory),
                        };
                        self.stack.push(StackEntry {
                            dir,
                            names: DirNames::default(),
                            names_bytes: 0,
                            scan_handle: None,
                            skip_dir_idx: None,
                        });
                        continue;
                    }
                    let entry_bytes = self.validate_child_name(&name)?;
                    let parent_is_existing = self
                        .stack
                        .last()
                        .ok_or(Error::BadRequest("Unexpected second root"))?
                        .dir
                        .is_existing();
                    let (dir, scan_handle) = if parent_is_existing {
                        let owned_parent =
                            self.ensure_top_scan_handle(open_dirs, directory_limit)?;
                        if open_dirs.load(Ordering::Relaxed) + self.scan_handle_count()
                            >= directory_limit
                        {
                            self.evict_for_scan(self.stack.len() - 1);
                        }
                        let top = self
                            .stack
                            .last()
                            .ok_or(Error::BadRequest("Unexpected second root"))?;
                        let parent_wd = owned_parent
                            .as_deref()
                            .or(top.scan_handle.as_deref())
                            .ok_or_else(|| {
                                Error::Internal("Missing parent scan handle for directory".into())
                            })?;
                        let opened = parent_wd.open_existing_child(std::ffi::OsStr::new(&name));
                        let parent_dir = top.dir.clone();
                        let path = parent_dir.path.join(&name);
                        self.record_child_name(name, entry_bytes)?;
                        match opened {
                            Ok(Some((wd, initial))) => {
                                let dir = DeferredDir::existing(
                                    DirParent::Dir(parent_dir),
                                    path,
                                    initial,
                                    offer.stamp,
                                    attrs.modified,
                                    None,
                                    open_dirs,
                                );
                                (dir, Some(Arc::new(wd)))
                            }
                            Ok(None) => {
                                if let Some(pinned) = parent_dir.initial() {
                                    check_dir_location(&parent_dir.path, pinned)?;
                                }
                                parent_dir.mark_mutated();
                                let dir =
                                    DeferredDir::new_dir(DirParent::Dir(parent_dir), path, attrs);
                                (dir, None)
                            }
                            Err(err) => {
                                if let Some(pinned) = parent_dir.initial() {
                                    check_dir_location(&parent_dir.path, pinned)?;
                                }
                                return Err(err);
                            }
                        }
                    } else {
                        let parent_dir = self
                            .stack
                            .last()
                            .ok_or(Error::BadRequest("Unexpected second root"))?
                            .dir
                            .clone();
                        let path = parent_dir.path.join(&name);
                        self.record_child_name(name, entry_bytes)?;
                        let dir = DeferredDir::new_dir(DirParent::Dir(parent_dir), path, attrs);
                        (dir, None)
                    };
                    self.stack.push(StackEntry {
                        dir,
                        names: DirNames::default(),
                        names_bytes: 0,
                        scan_handle,
                        skip_dir_idx: None,
                    });
                }
                Entry::Leave => {
                    let entry = self
                        .stack
                        .pop()
                        .ok_or(Error::BadRequest("Unexpected directory end"))?;
                    self.names_size -= entry.names_bytes;
                    if let Some(initial) = entry.dir.initial() {
                        check_dir_location(&entry.dir.path, initial)?;
                    }
                    drop(entry.scan_handle);
                    entry.dir.mark_left();
                    batch.left_dirs.push((entry.dir, entry.skip_dir_idx));
                }
                Entry::Link(name, target) => {
                    if let Some(root) = self.take_root(&name)? {
                        if let Some(skipped) = Target::check_existing_link(&root.entry, &target)? {
                            batch.skipped_links.push(skipped);
                        } else {
                            batch.root_links.push(TailLink {
                                path: root.entry.path,
                                parent: FileParent::RootParent(root.entry.directory),
                                target,
                            });
                        }
                        continue;
                    }
                    let path = self.child_path(name)?;
                    let parent_dir = self
                        .stack
                        .last()
                        .ok_or(Error::BadRequest("Unexpected second root"))?
                        .dir
                        .clone();
                    if let Some(pinned) = parent_dir.initial() {
                        let parent_wd = self.top_scan_handle(open_dirs, directory_limit)?;
                        check_dir_location(&parent_dir.path, pinned)?;
                        let dest = Destination::inspect_in(path, parent_wd)?;
                        if let Some(skipped) = Target::check_existing_link(&dest, &target)? {
                            batch.skipped_links.push(skipped);
                        } else {
                            parent_dir.mark_mutated();
                            parent_dir.push_link(dest.path, target);
                        }
                    } else {
                        parent_dir.push_link(path, target);
                    }
                }
                Entry::File(name, offer) => {
                    if let Some(root) = self.take_root(&name)? {
                        let parent = FileParent::RootParent(root.entry.directory.clone());
                        Target::root_file_in(root.entry, parent, offer, allow_reuse, batch)?;
                        continue;
                    }
                    let entry_bytes = self.validate_child_name(&name)?;
                    let parent_is_existing = self
                        .stack
                        .last()
                        .ok_or(Error::BadRequest("Unexpected second root"))?
                        .dir
                        .is_existing();
                    if parent_is_existing {
                        let owned_parent =
                            self.ensure_top_scan_handle(open_dirs, directory_limit)?;
                        let top = self
                            .stack
                            .last_mut()
                            .ok_or(Error::BadRequest("Unexpected second root"))?;
                        let parent_wd = owned_parent
                            .as_deref()
                            .or(top.scan_handle.as_deref())
                            .ok_or_else(|| {
                                Error::Internal("Missing parent scan handle for file".into())
                            })?;
                        let stat_res =
                            statat(&parent_wd.handle, name.as_str(), AtFlags::SYMLINK_NOFOLLOW);
                        let existing = match stat_res {
                            Ok(meta) => match FileType::from_raw_mode(meta.st_mode) {
                                FileType::RegularFile => {
                                    if offer.stamp.plan(Some(Stamp::from(&meta))) == Plan::Skip {
                                        offer.validate()?;
                                        let skip_dir_idx = match top.skip_dir_idx {
                                            Some(idx) => idx,
                                            None => {
                                                let initial =
                                                    top.dir.initial().ok_or_else(|| {
                                                        Error::Internal(
                                                            "Expected existing parent dir".into(),
                                                        )
                                                    })?;
                                                let (dev, ino) = native::stat_id(initial);
                                                let idx = batch.skipped.push_dir(
                                                    top.dir.path.clone(),
                                                    dev,
                                                    ino,
                                                )?;
                                                top.skip_dir_idx = Some(idx);
                                                idx
                                            }
                                        };
                                        let leaf =
                                            batch.skipped.leaves.push_bytes(name.as_bytes())?;
                                        batch.skipped.push_file(
                                            skip_dir_idx,
                                            leaf,
                                            FileVersion::from(&meta),
                                        )?;
                                        batch.file_count += 1;
                                        self.record_child_name(name, entry_bytes)?;
                                        continue;
                                    }
                                    Some(meta)
                                }
                                FileType::Directory => {
                                    if let Some(pinned) = top.dir.initial() {
                                        check_dir_location(&top.dir.path, pinned)?;
                                    }
                                    return Err(Error::IsDirectory);
                                }
                                _ => {
                                    if let Some(pinned) = top.dir.initial() {
                                        check_dir_location(&top.dir.path, pinned)?;
                                    }
                                    return Err(Error::BadRequest(
                                        "Destination is not a regular file",
                                    ));
                                }
                            },
                            Err(rustix::io::Errno::NOENT) => None,
                            Err(err) => {
                                if let Some(pinned) = top.dir.initial() {
                                    check_dir_location(&top.dir.path, pinned)?;
                                }
                                return Err(err.into());
                            }
                        };
                        let parent_dir = top.dir.clone();
                        let path = parent_dir.path.join(&name);
                        if let Some(pinned) = parent_dir.initial() {
                            check_dir_location(&parent_dir.path, pinned)?;
                        }
                        self.record_child_name(name, entry_bytes)?;
                        let attrs = offer.attributes()?;
                        let mut decision = offer.stamp.plan(existing.as_ref().map(Stamp::from));
                        if decision == Plan::Copy
                            && allow_reuse
                            && can_reuse_basis(offer.stamp.size, existing.as_ref())
                        {
                            decision = Plan::Reuse;
                        }
                        if matches!(decision, Plan::Copy | Plan::Reuse) {
                            parent_dir.mark_mutated();
                        }
                        let index = batch.file_count;
                        batch.active_files.push(ActiveFile {
                            index,
                            path,
                            parent: FileParent::Dir(parent_dir),
                            existing,
                            attrs,
                            size: offer.stamp.size,
                            decision,
                        });
                        batch.file_count += 1;
                    } else {
                        let parent_dir = self
                            .stack
                            .last()
                            .ok_or(Error::BadRequest("Unexpected second root"))?
                            .dir
                            .clone();
                        let path = parent_dir.path.join(&name);
                        self.record_child_name(name, entry_bytes)?;
                        let attrs = offer.attributes()?;
                        let index = batch.file_count;
                        batch.active_files.push(ActiveFile {
                            index,
                            path,
                            parent: FileParent::Dir(parent_dir),
                            existing: None,
                            attrs,
                            size: offer.stamp.size,
                            decision: Plan::Copy,
                        });
                        batch.file_count += 1;
                    }
                }
            }
        }
        Ok(())
    }
}

struct WindowPlan {
    skipped: SkippedFiles,
    copies: Vec<CopyFile>,
    early_finish_dirs: Vec<Arc<DeferredDir>>,
    skipped_links: Vec<SkippedLink>,
    tail_links: Vec<TailLink>,
    tail_dirs: Vec<Arc<DeferredDir>>,
    unchanged_dirs: Vec<(PathBuf, Stat)>,
}

struct ReceiveContext<'a> {
    caches: Option<&'a super::Caches>,
    directory_limit: usize,
    open_dirs: &'a Arc<AtomicUsize>,
    allow_reuse: bool,
}

#[derive(Clone, Copy)]
struct BasisSlice {
    shard: usize,
    start: usize,
    end: usize,
}

struct SigShard {
    sigs: Vec<delta::Signature>,
    raw_sigs: Vec<u8>,
    basis_cache: Vec<u8>,
    basis_ranges: Vec<Option<BasisSlice>>,
}

#[derive(Default)]
struct ReceiveScratch {
    decoder: block::Decoder,
    sig_compressor: Option<zstd::bulk::Compressor<'static>>,
    basis_pool: Vec<Vec<u8>>,
}

struct PreparedReuseSigs {
    sigs: Vec<delta::Signature>,
    raw_sigs: Vec<u8>,
    basis_caches: Vec<Vec<u8>>,
    basis_ranges: Vec<Option<BasisSlice>>,
}

enum Prefetched {
    Copy(Bytes, u64),
}

fn collect_basis_specs(batch: &[CopyFile]) -> files::Result<Vec<(PathBuf, Stat, u64)>> {
    let mut specs = Vec::new();
    for file in batch {
        if file.reuse {
            let old = file
                .existing
                .ok_or(Error::BadRequest("Missing reuse basis"))?;
            specs.push((file.path.clone(), old, file.size));
        }
    }
    Ok(specs)
}

fn recycle_basis_caches(caches: Vec<Vec<u8>>, pool: &mut Vec<Vec<u8>>) {
    let mut retained: usize = pool.iter().map(Vec::capacity).sum();
    let limit = super::MAX_BYTES as usize;
    for buf in caches {
        let cap = buf.capacity();
        if cap > 0 && retained.saturating_add(cap) <= limit {
            pool.push(buf);
            retained += cap;
        }
    }
}

fn prepare_sig_shard(
    specs: &[(PathBuf, Stat, u64)],
    shard_idx: usize,
    cache_cap: usize,
    mut basis_cache: Vec<u8>,
    cancelled: &CancellationToken,
) -> files::Result<SigShard> {
    // The pool retains initialized storage. Only freshly read ranges belong to this batch.
    let mut used = 0usize;
    let mut sigs = Vec::with_capacity(specs.len());
    let mut raw_sigs = Vec::new();
    let mut basis_ranges = Vec::with_capacity(specs.len());
    for (path, old, source_size) in specs {
        native::check_active(cancelled)?;
        let basis_size = old.st_size as u64;
        let include_whole_digest = *source_size == basis_size;
        let (sig, range) = match open_basis_sync(path, old)? {
            Some(mut basis) => {
                let want_cache =
                    basis_size > 0 && (basis_size >= delta::MIN_DELTA_BYTES || old.st_nlink > 1);
                if want_cache
                    && let Some(len) = usize::try_from(basis_size)
                        .ok()
                        .filter(|&n| used.saturating_add(n) <= cache_cap)
                {
                    let start = used;
                    let end = start + len;
                    // Growing must preserve the earlier files in this shard.
                    if end > basis_cache.len() {
                        let additional = end - basis_cache.len();
                        block::reserve_bounded(&mut basis_cache, additional, cache_cap);
                        basis_cache.resize(end, 0);
                    }
                    let dst = basis_cache.get_mut(start..end).ok_or_else(|| {
                        Error::Internal("Reuse basis cache buffer unavailable".into())
                    })?;
                    std::io::Read::read_exact(&mut basis, dst)?;
                    verify_version(old, &basis.metadata()?)?;
                    drop(basis);
                    let sig = delta::Signature::from_slice(dst, include_whole_digest, cancelled)?;
                    used = end;
                    (
                        sig,
                        Some(BasisSlice {
                            shard: shard_idx,
                            start,
                            end,
                        }),
                    )
                } else {
                    let sig = delta::Signature::from_reader(
                        &mut basis,
                        basis_size,
                        include_whole_digest,
                        cancelled,
                    )?;
                    verify_version(old, &basis.metadata()?)?;
                    (sig, None)
                }
            }
            None => (delta::Signature::missing(), None),
        };
        sig.encode_into(&mut raw_sigs);
        sigs.push(sig);
        basis_ranges.push(range);
    }
    Ok(SigShard {
        sigs,
        raw_sigs,
        basis_cache,
        basis_ranges,
    })
}

async fn prepare_packed_reuse_sigs(
    basis_specs: Vec<(PathBuf, Stat, u64)>,
    allow_parallel: bool,
    mut pool: Vec<Vec<u8>>,
) -> files::Result<PreparedReuseSigs> {
    native::run_change(move |cancelled| {
        let cache_cap = block::MAX_BYTES as usize;
        let total_basis: u64 = basis_specs
            .iter()
            .map(|(_, old, _)| old.st_size as u64)
            .sum();
        let workers = if allow_parallel {
            cpu_workers(basis_specs.len(), total_basis)
        } else {
            1
        };
        if workers == 1 {
            let buf = pool.pop().unwrap_or_default();
            let shard = prepare_sig_shard(&basis_specs, 0, cache_cap, buf, cancelled)?;
            return Ok(PreparedReuseSigs {
                sigs: shard.sigs,
                raw_sigs: shard.raw_sigs,
                basis_caches: vec![shard.basis_cache],
                basis_ranges: shard.basis_ranges,
            });
        }
        let ranges = partition_by_weight(&basis_specs, workers, |(_, old, _)| old.st_size as u64);
        let shard_cap = cache_cap / ranges.len().max(1);
        let specs_slice = basis_specs.as_slice();
        let mut ranges_iter = ranges.into_iter().enumerate();
        let Some((first_idx, first_range)) = ranges_iter.next() else {
            return Ok(PreparedReuseSigs {
                sigs: Vec::new(),
                raw_sigs: Vec::new(),
                basis_caches: Vec::new(),
                basis_ranges: Vec::new(),
            });
        };
        let rest_ranges: Vec<_> = ranges_iter.collect();
        let first_buf = pool.pop().unwrap_or_default();
        let (first_res, rest_res) = std::thread::scope(|scope| {
            let handles: Vec<_> = rest_ranges
                .into_iter()
                .map(|(shard_idx, range)| {
                    let buf = pool.pop().unwrap_or_default();
                    scope.spawn(move || {
                        let slice = specs_slice.get(range).ok_or_else(|| {
                            Error::Internal("Signature shard range out of bounds".into())
                        })?;
                        prepare_sig_shard(slice, shard_idx, shard_cap, buf, cancelled)
                    })
                })
                .collect();
            let first_slice = specs_slice
                .get(first_range)
                .ok_or_else(|| Error::Internal("Signature shard range out of bounds".into()));
            let first_res = first_slice.and_then(|slice| {
                prepare_sig_shard(slice, first_idx, shard_cap, first_buf, cancelled)
            });
            let rest_res: Vec<_> = handles
                .into_iter()
                .map(|handle| {
                    handle
                        .join()
                        .map_err(|_| Error::Internal("Signature worker panicked".into()))?
                })
                .collect();
            (first_res, rest_res)
        });
        let first = first_res?;
        let mut sigs = first.sigs;
        let mut raw_sigs = first.raw_sigs;
        let mut basis_caches = Vec::with_capacity(1 + rest_res.len());
        basis_caches.push(first.basis_cache);
        let mut basis_ranges = first.basis_ranges;
        for res in rest_res {
            let shard = res?;
            sigs.extend(shard.sigs);
            raw_sigs.extend_from_slice(&shard.raw_sigs);
            basis_caches.push(shard.basis_cache);
            basis_ranges.extend(shard.basis_ranges);
        }
        Ok(PreparedReuseSigs {
            sigs,
            raw_sigs,
            basis_caches,
            basis_ranges,
        })
    })
    .await
}

async fn read_packed_reuse_wire(
    reader: &mut (impl AsyncRead + Unpin),
    decoder: &mut block::Decoder,
) -> Result<(usize, usize), TransferError> {
    let raw_len = reader.read_u32().await? as usize;
    let wire_len = reader.read_u32().await? as usize;
    if raw_len == 0 || raw_len > delta::MAX_PACKED_REUSE_RAW || wire_len == 0 || wire_len > raw_len
    {
        return Err(Error::BadRequest("Invalid packed reuse batch length").into());
    }
    decoder
        .read_wire(reader, wire_len, delta::MAX_PACKED_REUSE_RAW)
        .await?;
    Ok((raw_len, wire_len))
}

enum NextBatch {
    Pending(Vec<CopyFile>),
    ReadyReuse {
        ops: Vec<BufferedOp>,
        count: usize,
        size: u64,
        wire_len: u64,
    },
}

async fn apply_packed_reuse(
    batch: Vec<CopyFile>,
    prepared: PreparedReuseSigs,
    raw_len: usize,
    wire_len: usize,
    decoder: &mut block::Decoder,
    allow_parallel: bool,
) -> Result<(Vec<BufferedOp>, Vec<Vec<u8>>), TransferError> {
    let PreparedReuseSigs {
        sigs,
        raw_sigs: _,
        basis_caches,
        basis_ranges,
    } = prepared;

    let mut scratch = std::mem::take(decoder);
    let (ops, scratch, basis_caches) = native::run_change(move |cancelled| {
        enum ParsedEntry<'a> {
            Touch,
            HardlinkUnchanged {
                basis_range: Option<BasisSlice>,
            },
            Delta {
                sig: delta::Signature,
                basis_range: Option<BasisSlice>,
                ops: &'a [u8],
                digest: [u8; delta::DIGEST_LEN],
            },
            Literal(&'a [u8]),
        }

        fn apply_shard(
            items: Vec<(CopyFile, ParsedEntry<'_>)>,
            basis_caches: &[Vec<u8>],
            cancelled: &CancellationToken,
        ) -> files::Result<Vec<BufferedOp>> {
            let planned_bytes: usize = items
                .iter()
                .filter_map(|(file, entry)| match entry {
                    ParsedEntry::Touch => None,
                    _ => Some(file.size as usize),
                })
                .sum();
            let mut buf = Vec::with_capacity(planned_bytes);
            let mut writes = Vec::with_capacity(items.len());
            let mut files_out = Vec::with_capacity(items.len());
            for (file, entry) in items {
                native::check_active(cancelled)?;
                match entry {
                    ParsedEntry::Touch => writes.push(false),
                    ParsedEntry::HardlinkUnchanged { basis_range } => {
                        let old = file
                            .existing
                            .ok_or(Error::BadRequest("Missing reuse basis"))?;
                        let len = usize::try_from(file.size)
                            .map_err(|_| Error::BadRequest("Invalid target file size"))?;
                        if let Some(BasisSlice { shard, start, end }) = basis_range {
                            let cached = basis_caches
                                .get(shard)
                                .and_then(|c| c.get(start..end))
                                .ok_or_else(|| {
                                    Error::Internal("Cached reuse basis slice unavailable".into())
                                })?;
                            if cached.len() != len {
                                return Err(Error::Internal(
                                    "Cached reuse basis length mismatch".into(),
                                ));
                            }
                            buf.extend_from_slice(cached);
                        } else {
                            let mut basis = open_basis_sync(&file.path, &old)?
                                .ok_or(Error::PreconditionFailed(Conflict::VersionMismatch))?;
                            let start = buf.len();
                            buf.resize(start + len, 0);
                            let dst = buf.get_mut(start..).ok_or_else(|| {
                                Error::Internal("Packed reuse output buffer unavailable".into())
                            })?;
                            std::io::Read::read_exact(&mut basis, dst)?;
                            verify_version(&old, &basis.metadata()?)?;
                        }
                        writes.push(true);
                    }
                    ParsedEntry::Delta {
                        sig,
                        basis_range,
                        ops: delta_ops,
                        digest: expected_digest,
                    } => {
                        if let Some(BasisSlice { shard, start, end }) = basis_range {
                            let cached = basis_caches
                                .get(shard)
                                .and_then(|c| c.get(start..end))
                                .ok_or_else(|| {
                                    Error::Internal("Cached reuse basis slice unavailable".into())
                                })?;
                            delta::apply_buffered_from_slice_into(
                                delta_ops,
                                &sig,
                                cached,
                                file.size,
                                &expected_digest,
                                &mut buf,
                            )?;
                        } else {
                            let basis = delta::apply_buffered_into(
                                delta_ops,
                                &sig,
                                || {
                                    let old = file
                                        .existing
                                        .as_ref()
                                        .ok_or(Error::BadRequest("Missing reuse basis"))?;
                                    open_basis_sync(&file.path, old)?
                                        .ok_or(Error::PreconditionFailed(Conflict::VersionMismatch))
                                },
                                file.size,
                                &expected_digest,
                                &mut buf,
                            )?;
                            if let (Some(basis), Some(old)) = (basis, file.existing.as_ref()) {
                                verify_version(old, &basis.metadata()?)?;
                            }
                        }
                        writes.push(true);
                    }
                    ParsedEntry::Literal(raw) => {
                        buf.extend_from_slice(raw);
                        writes.push(true);
                    }
                }
                files_out.push(file);
            }
            let mut data = Bytes::from(buf);
            Ok(files_out
                .into_iter()
                .zip(writes)
                .map(|(file, write)| {
                    if write {
                        let bytes = data.split_to(file.size as usize);
                        BufferedOp::Write(file, bytes)
                    } else {
                        BufferedOp::Touch(file)
                    }
                })
                .collect())
        }

        let decoded_buf;
        let mut cursor = if wire_len == raw_len {
            scratch
                .wire_slice(wire_len)
                .ok_or_else(|| io::Error::other("Wire transfer block buffer unavailable"))?
        } else {
            decoded_buf = scratch.decompress_wire(wire_len, raw_len)?;
            if decoded_buf.len() != raw_len {
                return Err(Error::BadRequest("Incorrect packed reuse batch length"));
            }
            decoded_buf.as_slice()
        };
        let mut sigs_iter = sigs.into_iter().zip(basis_ranges);
        let mut parsed = Vec::with_capacity(batch.len());
        let mut write_bytes = 0u64;
        for file in batch {
            native::check_active(cancelled)?;
            let entry = if file.reuse {
                let (sig, basis_range) = sigs_iter
                    .next()
                    .ok_or_else(|| Error::Internal("Missing batch signature".into()))?;
                let tag = delta::take_bytes(&mut cursor, 1)?
                    .first()
                    .copied()
                    .ok_or(Error::BadRequest("Truncated packed reuse tag"))?;
                match tag {
                    delta::PACKED_UNCHANGED => {
                        if sig.whole_digest().is_none() || sig.basis_size() != file.size {
                            return Err(Error::BadRequest(
                                "Unexpected unchanged tag without matching basis digest",
                            ));
                        }
                        let old = file
                            .existing
                            .ok_or(Error::BadRequest("Missing reuse basis"))?;
                        if old.st_nlink == 1 {
                            ParsedEntry::Touch
                        } else {
                            write_bytes += file.size;
                            ParsedEntry::HardlinkUnchanged { basis_range }
                        }
                    }
                    delta::PACKED_DELTA => {
                        if !sig.is_blocks() {
                            return Err(Error::BadRequest(
                                "Unexpected packed delta for non-block signature",
                            ));
                        }
                        let op_len =
                            delta::read_u32_be(delta::take_bytes(&mut cursor, 4)?, 0)? as usize;
                        let delta_ops = delta::take_bytes(&mut cursor, op_len)?;
                        let digest_slice = delta::take_bytes(&mut cursor, delta::DIGEST_LEN)?;
                        let expected_digest: [u8; delta::DIGEST_LEN] = digest_slice
                            .try_into()
                            .map_err(|_| Error::BadRequest("Truncated delta digest"))?;
                        let _ = usize::try_from(file.size)
                            .map_err(|_| Error::BadRequest("Invalid target file size"))?;
                        write_bytes += file.size;
                        ParsedEntry::Delta {
                            sig,
                            basis_range,
                            ops: delta_ops,
                            digest: expected_digest,
                        }
                    }
                    delta::PACKED_LITERAL => {
                        if sig.is_blocks() {
                            return Err(Error::BadRequest(
                                "Unexpected packed literal for block signature",
                            ));
                        }
                        let len = usize::try_from(file.size)
                            .map_err(|_| Error::BadRequest("Invalid target file size"))?;
                        let raw = delta::take_bytes(&mut cursor, len)?;
                        write_bytes += file.size;
                        ParsedEntry::Literal(raw)
                    }
                    _ => {
                        return Err(Error::BadRequest("Unknown packed reuse entry tag"));
                    }
                }
            } else {
                let len = usize::try_from(file.size)
                    .map_err(|_| Error::BadRequest("Invalid target file size"))?;
                let raw = delta::take_bytes(&mut cursor, len)?;
                write_bytes += file.size;
                ParsedEntry::Literal(raw)
            };
            parsed.push((file, entry));
        }
        if !cursor.is_empty() {
            return Err(Error::BadRequest("Trailing bytes in packed reuse batch"));
        }

        let workers = if allow_parallel {
            cpu_workers(parsed.len(), write_bytes)
        } else {
            1
        };
        let ops = if workers == 1 {
            apply_shard(parsed, &basis_caches, cancelled)?
        } else {
            let ranges = partition_by_weight(&parsed, workers, |(file, entry)| match entry {
                ParsedEntry::Touch => 0,
                _ => file.size,
            });
            let mut chunks: Vec<Vec<(CopyFile, ParsedEntry<'_>)>> =
                Vec::with_capacity(ranges.len());
            let mut iter = parsed.into_iter();
            for range in &ranges {
                chunks.push(iter.by_ref().take(range.len()).collect());
            }
            let mut chunks_iter = chunks.into_iter();
            let first_chunk = chunks_iter.next().unwrap_or_default();
            let rest_chunks: Vec<_> = chunks_iter.collect();
            let caches_ref = basis_caches.as_slice();
            let (first_res, rest_res) = std::thread::scope(|scope| {
                let handles: Vec<_> = rest_chunks
                    .into_iter()
                    .map(|chunk| scope.spawn(move || apply_shard(chunk, caches_ref, cancelled)))
                    .collect();
                let first_res = apply_shard(first_chunk, caches_ref, cancelled);
                let rest_res: Vec<_> = handles
                    .into_iter()
                    .map(|handle| {
                        handle.join().map_err(|_| {
                            Error::Internal("Packed reuse apply worker panicked".into())
                        })?
                    })
                    .collect();
                (first_res, rest_res)
            });
            let mut ops = first_res?;
            for res in rest_res {
                ops.extend(res?);
            }
            ops
        };
        Ok((ops, scratch, basis_caches))
    })
    .await?;
    *decoder = scratch;
    Ok((ops, basis_caches))
}

impl Prepared {
    fn requests(&self) -> files::Result<Requests> {
        let mut requests = Requests::default();
        let mut linked = HashSet::new();
        for file in &self.active_files {
            // A comparison may still turn into a skip. Check only confirmed copies/reuses.
            if matches!(file.decision, Plan::Copy | Plan::Reuse)
                && let Some(old) = &file.existing
            {
                if old.st_mode & 0o222 == 0 {
                    return Err(Error::PermissionDenied);
                }
                // Replacing either name changes the inode's ctime, invalidating
                // the version captured for the other name in this batch.
                if old.st_nlink > 1 && !linked.insert((old.st_dev, old.st_ino)) {
                    return Err(Error::Conflict(Conflict::InvalidReplacement));
                }
            }
            match file.decision {
                Plan::Copy => requests.copy.push(file.index),
                Plan::Compare => requests.compare.push(file.index),
                Plan::Reuse => requests.reuse.push(file.index),
                Plan::Skip => {}
            }
        }
        Ok(requests)
    }

    fn build_plan(mut self, stack_dirs: &[Arc<DeferredDir>]) -> files::Result<WindowPlan> {
        let mut copies = Vec::new();
        for file in self.active_files {
            if file.decision == Plan::Skip {
                let existing = file
                    .existing
                    .ok_or(Error::BadRequest("Cannot skip a missing file"))?;
                self.skipped
                    .fallback
                    .push((file.path, FileVersion::from(&existing)));
            } else {
                if let FileParent::Dir(dir) = &file.parent {
                    dir.mark_mutated();
                }
                copies.push(CopyFile {
                    path: file.path,
                    parent: file.parent,
                    existing: file.existing,
                    attrs: file.attrs,
                    size: file.size,
                    reuse: file.decision == Plan::Reuse,
                });
            }
        }

        let prev_stack: HashSet<*const DeferredDir> =
            self.prev_stack.iter().map(Arc::as_ptr).collect();
        let left_dirs: Vec<(Arc<DeferredDir>, bool, Option<u32>)> = self
            .left_dirs
            .into_iter()
            .map(|(dir, skip_idx)| {
                let was_prev = prev_stack.contains(&Arc::as_ptr(&dir));
                (dir, was_prev, skip_idx)
            })
            .collect();
        drop(self.prev_stack);
        let on_stack: HashSet<*const DeferredDir> = stack_dirs.iter().map(Arc::as_ptr).collect();
        let mut file_bearing: HashSet<*const DeferredDir> = HashSet::new();
        for copy in &copies {
            if let FileParent::Dir(parent) = &copy.parent {
                parent.pending_files.fetch_add(1, Ordering::Relaxed);
                let mut current = Some(parent);
                while let Some(dir) = current {
                    if !file_bearing.insert(Arc::as_ptr(dir)) {
                        break;
                    }
                    current = match &dir.parent {
                        DirParent::Dir(anc) => Some(anc),
                        DirParent::RootParent(_) => None,
                    };
                }
            }
        }

        let mut early_finish_dirs = Vec::new();
        let mut tail_dirs = Vec::new();
        let mut raw_unchanged = Vec::new();

        // left_dirs is in post-order (children before parents).
        for (dir, was_prev, skip_idx) in left_dirs {
            if file_bearing.contains(&Arc::as_ptr(&dir)) {
                if let DirParent::Dir(parent) = &dir.parent {
                    parent.pending_files.fetch_add(1, Ordering::Relaxed);
                    dir.counted_in_parent.store(true, Ordering::Release);
                }
                continue;
            }
            let has_links = !dir
                .deferred_links
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .is_empty();
            let has_children = !dir
                .deferred_children
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .is_empty();
            let open = dir.is_open();
            let needs_work = dir.needs_finish() || has_links || has_children || open;
            if !needs_work {
                if let Some(&initial) = dir.initial() {
                    let path = match Arc::try_unwrap(dir) {
                        Ok(owned) => owned.path,
                        Err(shared) => shared.path.clone(),
                    };
                    raw_unchanged.push((path, initial, skip_idx));
                }
                continue;
            }
            // Any directory that stayed on the stack across a prior window
            // boundary and has no files in this window necessarily received
            // Leave before this window's first Copy file. Finish and close it
            // in the first commit before opening a new branch (matching the
            // sender's Leave verification boundary).
            if (open || was_prev) && !copies.is_empty() {
                early_finish_dirs.push(dir);
                continue;
            }
            let subtree_depth = 1 + dir.empty_depth.load(Ordering::Relaxed);
            match &dir.parent {
                DirParent::Dir(parent) if !on_stack.contains(&Arc::as_ptr(parent)) => {
                    let parent = parent.clone();
                    parent.push_child(dir.into_subtree()?);
                    parent
                        .empty_depth
                        .fetch_max(subtree_depth, Ordering::Relaxed);
                }
                DirParent::Dir(_) | DirParent::RootParent(_) => {
                    tail_dirs.push(dir);
                }
            }
        }

        let mut tail_links = self.root_links;
        for dir in stack_dirs {
            let links =
                std::mem::take(&mut *dir.deferred_links.lock().unwrap_or_else(|e| e.into_inner()));
            for link in links {
                tail_links.push(TailLink {
                    path: link.path,
                    parent: FileParent::Dir(dir.clone()),
                    target: link.target,
                });
            }
        }

        // Any directory in `raw_unchanged` has already left the stack with no
        // mutations, links, or deferred children, so checking it once inside
        // `SkippedFiles::verify` (before `tail_dirs` finishes ancestors like root)
        // avoids double-stating unchanged directories on the final window too.
        let merge_unchanged =
            copies.is_empty() && early_finish_dirs.is_empty() && tail_links.is_empty();
        let mut unchanged_dirs = Vec::new();
        for (path, initial, skip_idx) in raw_unchanged {
            if merge_unchanged
                && let Some(idx) = skip_idx
                && let Some(skip_dir) = self.skipped.dirs.get_mut(idx as usize)
            {
                skip_dir.verify_unchanged = Some(initial);
                continue;
            }
            unchanged_dirs.push((path, initial));
        }

        Ok(WindowPlan {
            skipped: self.skipped,
            copies,
            early_finish_dirs,
            skipped_links: self.skipped_links,
            tail_links,
            tail_dirs,
            unchanged_dirs,
        })
    }

    async fn transfer(
        mut self,
        io: &mut (impl AsyncRead + AsyncWrite + Unpin),
        ctx: &ReceiveContext<'_>,
        stats: &mut Stats,
        stack_dirs: &[Arc<DeferredDir>],
        scratch: &mut ReceiveScratch,
    ) -> Result<(), TransferError> {
        let ReceiveScratch {
            decoder,
            sig_compressor,
            basis_pool,
        } = scratch;
        let caches = ctx.caches;
        let directory_limit = ctx.directory_limit;
        let open_dirs = ctx.open_dirs;
        frame::write_json(io, &self.requests()?).await?;
        // Read every digest before treating further input as a premature payload.
        let mut comparisons = Vec::new();
        for file in &mut self.active_files {
            if file.decision == Plan::Compare {
                let mut hash = [0; 32];
                io.read_exact(&mut hash).await?;
                comparisons.push((
                    file.path.as_path(),
                    file.existing.as_ref(),
                    file.size,
                    &mut file.decision,
                    hash,
                ));
            }
        }
        if !comparisons.is_empty() {
            stats.comparison_batches += 1;
            for (path, existing, size, decision, hash) in comparisons {
                let local =
                    stream::scan_while_connected(io, stream::destination_digest(path, existing))
                        .await?;
                // A missing or unreadable basis requires a staged copy.
                // Whole-second comparison already proved the bytes differ, so `< MIN_DELTA_BYTES`
                // files skip whole-file reuse and stream directly via Plan::Copy.
                *decision = if local == Some(hash) {
                    Plan::Skip
                } else if local.is_some()
                    && ctx.allow_reuse
                    && size >= delta::MIN_DELTA_BYTES
                    && can_reuse_basis(size, existing)
                {
                    Plan::Reuse
                } else {
                    Plan::Copy
                };
            }
            frame::write_json(io, &self.requests()?).await?;
        }

        let mut plan = self.build_plan(stack_dirs)?;
        let mut batches = data_batches(plan.copies, |file| file.size).into_iter();
        let mut current = batches.next().map(NextBatch::Pending);
        let mut prefetched: Option<Prefetched> = None;
        while let Some(step) = current.take() {
            let (pending, count, size) = match step {
                NextBatch::ReadyReuse {
                    ops,
                    count,
                    size,
                    wire_len,
                } => {
                    stats.payload_bytes += wire_len;
                    (Pending::Buffered(ops), count, size)
                }
                NextBatch::Pending(batch) => {
                    let size: u64 = batch.iter().map(|file| file.size).sum();
                    let count = batch.len();
                    let has_reuse = batch.iter().any(|file| file.reuse);
                    let fits_single = match batch.first() {
                        Some(file) if count == 1 && !block::packed(size) => {
                            let unopened = match &file.parent {
                                FileParent::RootParent(_) => 0,
                                FileParent::Dir(parent) => {
                                    parent.unopened_chain(&HashSet::new()).len()
                                }
                            };
                            open_dirs.load(Ordering::Acquire) + unopened <= directory_limit
                        }
                        _ => false,
                    };
                    let pending = if has_reuse && size > super::MAX_BYTES {
                        let file = batch
                            .into_iter()
                            .next()
                            .ok_or(Error::BadRequest("Missing tree file"))?;
                        let old = file
                            .existing
                            .ok_or(Error::BadRequest("Missing reuse basis"))?;
                        let sig_path = file.path.clone();
                        let include_whole_digest = file.size == old.st_size as u64;
                        let (basis, sig, raw_sig) = stream::scan_while_connected(io, async {
                            native::run_change(move |cancelled| {
                                match open_basis_sync(&sig_path, &old)? {
                                    Some(mut basis) => {
                                        let sig = delta::Signature::from_reader(
                                            &mut basis,
                                            old.st_size as u64,
                                            include_whole_digest,
                                            cancelled,
                                        )?;
                                        verify_version(&old, &basis.metadata()?)?;
                                        let mut raw = Vec::new();
                                        sig.encode_into(&mut raw);
                                        Ok((Some(basis), sig, raw))
                                    }
                                    None => {
                                        let sig = delta::Signature::missing();
                                        let mut raw = Vec::new();
                                        sig.encode_into(&mut raw);
                                        Ok((None, sig, raw))
                                    }
                                }
                            })
                            .await
                            .map_err(TransferError::from)
                        })
                        .await?;
                        delta::write_signature_frame(io, &raw_sig, sig_compressor).await?;
                        let allow_in_place = old.st_nlink == 1;
                        let file_ref = &file;
                        let (payload, basis, outcome) = delta::apply_stream(
                            io,
                            || async {
                                let (stage, _, _) =
                                    stage_single_file(file_ref, fits_single, open_dirs).await?;
                                Ok(stage)
                            },
                            &sig,
                            basis,
                            file.size,
                            allow_in_place,
                        )
                        .await?;
                        stats.payload_bytes += payload;
                        if let Some(basis_file) = basis {
                            let meta = tokio::fs::File::from_std(basis_file).metadata().await?;
                            verify_version(&old, &meta)?;
                        }
                        match outcome {
                            delta::StreamOutcome::Unchanged => {
                                Pending::TouchSingle(Box::new(file), fits_single)
                            }
                            delta::StreamOutcome::Written(stage) => {
                                let deferred_parent = match file.parent {
                                    FileParent::RootParent(_) => None,
                                    FileParent::Dir(parent) => Some(parent),
                                };
                                Pending::Single(stage, file.attrs, deferred_parent, false)
                            }
                        }
                    } else if has_reuse {
                        let basis_specs = collect_basis_specs(&batch)?;
                        let pool = std::mem::take(basis_pool);
                        let prepared = stream::scan_while_connected(io, async {
                            prepare_packed_reuse_sigs(basis_specs, true, pool)
                                .await
                                .map_err(TransferError::from)
                        })
                        .await?;
                        delta::write_signature_frame(io, &prepared.raw_sigs, sig_compressor)
                            .await?;
                        let (raw_len, wire_len) = read_packed_reuse_wire(io, decoder).await?;
                        stats.payload_bytes += wire_len as u64;
                        let (ops, used_caches) =
                            apply_packed_reuse(batch, prepared, raw_len, wire_len, decoder, true)
                                .await?;
                        recycle_basis_caches(used_caches, basis_pool);
                        Pending::Buffered(ops)
                    } else if count == 1
                        && !block::packed(size)
                        && (fits_single || size > super::MAX_BYTES)
                    {
                        let file = batch
                            .into_iter()
                            .next()
                            .ok_or(Error::BadRequest("Missing tree file"))?;
                        let (mut stage, deferred_parent, deferred_target) =
                            stage_single_file(&file, fits_single, open_dirs).await?;
                        stats.payload_bytes += stream::read_data(io, &mut stage, file.size).await?;
                        Pending::Single(
                            Box::new(stage),
                            file.attrs,
                            deferred_parent,
                            deferred_target,
                        )
                    } else {
                        let (mut data, encoded_len) = match prefetched.take() {
                            Some(Prefetched::Copy(data, encoded_len)) => (data, encoded_len),
                            None => decoder.read(io, size as usize).await?,
                        };
                        stats.payload_bytes += encoded_len;
                        let files = batch
                            .into_iter()
                            .map(|file| {
                                let bytes = data.split_to(file.size as usize);
                                BufferedOp::Write(file, bytes)
                            })
                            .collect();
                        Pending::Buffered(files)
                    };
                    (pending, count, size)
                }
            };
            if frame::read_json::<String>(io).await? != stream::COMMIT {
                return Err(
                    Error::BadRequest("Expected tree commit after source verification").into(),
                );
            }
            let following = batches.next();
            let last = following.is_none();
            let commit = Commit {
                directory_limit,
                open_dirs: open_dirs.clone(),
                early_finish_dirs: std::mem::take(&mut plan.early_finish_dirs),
                pending,
                skipped: std::mem::take(&mut plan.skipped),
                skipped_links: if last {
                    std::mem::take(&mut plan.skipped_links)
                } else {
                    Vec::new()
                },
                tail_links: if last {
                    std::mem::take(&mut plan.tail_links)
                } else {
                    Vec::new()
                },
                tail_dirs: if last {
                    std::mem::take(&mut plan.tail_dirs)
                } else {
                    Vec::new()
                },
                unchanged_dirs: if last {
                    std::mem::take(&mut plan.unchanged_dirs)
                } else {
                    Vec::new()
                },
            };
            stats.files += count as u64;
            stats.bytes += size;
            if let Some(next_batch) = following {
                let next_count = next_batch.len();
                let next_size: u64 = next_batch.iter().map(|file| file.size).sum();
                let next_has_reuse = next_batch.iter().any(|file| file.reuse);
                if next_has_reuse && next_size <= super::MAX_BYTES {
                    let next_specs = collect_basis_specs(&next_batch);
                    let pool = std::mem::take(basis_pool);
                    let (mut reader, mut writer) = tokio::io::split(&mut *io);
                    let (sig_tx, sig_rx) = tokio::sync::oneshot::channel::<PreparedReuseSigs>();
                    enum ReuseCommit {
                        Sent,
                        SigFailed(TransferError),
                    }
                    let (commit_outcome, received) = tokio::try_join!(
                        async {
                            let specs = match next_specs {
                                Ok(specs) => specs,
                                Err(err) => {
                                    drop(sig_tx);
                                    commit.publish(caches, stats).await?;
                                    frame::write_json(&mut writer, &stream::COMMITTED).await?;
                                    return Ok(ReuseCommit::SigFailed(err.into()));
                                }
                            };
                            let publish = commit.publish(caches, stats);
                            let sig_gen = prepare_packed_reuse_sigs(specs, false, pool);
                            tokio::pin!(publish);
                            tokio::pin!(sig_gen);
                            tokio::select! {
                                pub_res = &mut publish => {
                                    pub_res?;
                                    match sig_gen.await {
                                        Ok(mut prepared) => {
                                            let raw_sigs = std::mem::take(&mut prepared.raw_sigs);
                                            delta::write_signature_frame(
                                                &mut writer,
                                                &raw_sigs,
                                                sig_compressor,
                                            )
                                            .await?;
                                            let _ = sig_tx.send(prepared);
                                            frame::write_json(&mut writer, &stream::COMMITTED).await?;
                                            Ok::<_, TransferError>(ReuseCommit::Sent)
                                        }
                                        Err(sig_err) => {
                                            drop(sig_tx);
                                            frame::write_json(&mut writer, &stream::COMMITTED).await?;
                                            Ok(ReuseCommit::SigFailed(sig_err.into()))
                                        }
                                    }
                                }
                                sig_res = &mut sig_gen => {
                                    match sig_res {
                                        Ok(mut prepared) => {
                                            let raw_sigs = std::mem::take(&mut prepared.raw_sigs);
                                            delta::write_signature_frame(
                                                &mut writer,
                                                &raw_sigs,
                                                sig_compressor,
                                            )
                                            .await?;
                                            let _ = sig_tx.send(prepared);
                                            publish.await?;
                                            frame::write_json(&mut writer, &stream::COMMITTED).await?;
                                            Ok(ReuseCommit::Sent)
                                        }
                                        Err(sig_err) => {
                                            drop(sig_tx);
                                            publish.await?;
                                            frame::write_json(&mut writer, &stream::COMMITTED).await?;
                                            Ok(ReuseCommit::SigFailed(sig_err.into()))
                                        }
                                    }
                                }
                            }
                        },
                        async {
                            let Ok(prepared) = sig_rx.await else {
                                return Ok::<_, TransferError>(None);
                            };
                            let res = async {
                                let (raw_len, wire_len) =
                                    read_packed_reuse_wire(&mut reader, decoder).await?;
                                let (ops, used_caches) = apply_packed_reuse(
                                    next_batch, prepared, raw_len, wire_len, decoder, false,
                                )
                                .await?;
                                Ok::<_, TransferError>((ops, wire_len as u64, used_caches))
                            }
                            .await;
                            Ok(Some(res))
                        }
                    )?;
                    match commit_outcome {
                        ReuseCommit::Sent => {
                            let (ops, wire_len, used_caches) = match received {
                                Some(res) => res?,
                                None => {
                                    return Err(Error::Internal(
                                        "Missing prefetched packed reuse payload".into(),
                                    )
                                    .into());
                                }
                            };
                            recycle_basis_caches(used_caches, basis_pool);
                            current = Some(NextBatch::ReadyReuse {
                                ops,
                                count: next_count,
                                size: next_size,
                                wire_len,
                            });
                        }
                        ReuseCommit::SigFailed(sig_err) => return Err(sig_err),
                    }
                } else {
                    let (mut reader, mut writer) = tokio::io::split(&mut *io);
                    // Receiving a block never authorizes its publication. Finish
                    // and acknowledge this commit even if reading ahead fails.
                    let ((), received) = tokio::try_join!(
                        async {
                            commit.publish(caches, stats).await?;
                            frame::write_json(&mut writer, &stream::COMMITTED).await?;
                            Ok::<_, TransferError>(())
                        },
                        async {
                            Ok::<_, TransferError>(if !next_has_reuse && block::packed(next_size) {
                                Some(decoder.read(&mut reader, next_size as usize).await)
                            } else {
                                None
                            })
                        }
                    )?;
                    prefetched = received
                        .transpose()?
                        .map(|(data, encoded_len)| Prefetched::Copy(data, encoded_len));
                    current = Some(NextBatch::Pending(next_batch));
                }
            } else {
                commit.publish(caches, stats).await?;
            }
        }
        Ok(())
    }
}

enum BufferedOp {
    Write(CopyFile, Bytes),
    Touch(CopyFile),
}

impl BufferedOp {
    fn file(&self) -> &CopyFile {
        match self {
            Self::Write(file, _) | Self::Touch(file) => file,
        }
    }
}

enum Pending {
    Single(Box<Upload>, FileAttributes, Option<Arc<DeferredDir>>, bool),
    TouchSingle(Box<CopyFile>, bool),
    Buffered(Vec<BufferedOp>),
}

impl Pending {
    fn is_empty(&self) -> bool {
        matches!(self, Self::Buffered(files) if files.is_empty())
    }

    async fn publish(
        self,
        directory_limit: usize,
        open_dirs: &Arc<AtomicUsize>,
    ) -> files::Result<()> {
        let mut remaining = match self {
            Self::Single(stage, attrs, deferred_parent, deferred_target) => {
                let _lease = if deferred_target {
                    Some(
                        FD_POOL
                            .acquire_publish(open_dirs.load(Ordering::Acquire), 1, directory_limit)
                            .await,
                    )
                } else {
                    None
                };
                if deferred_target {
                    let parent = deferred_parent.as_ref().ok_or_else(|| {
                        Error::Internal("Missing deferred target directory".into())
                    })?;
                    let open = open_dirs.clone();
                    let dir = parent.clone();
                    let target_dir =
                        native::run_change(move |cancelled| dir.materialize(cancelled, &open))
                            .await?;
                    stage.finish_into(target_dir, attrs).await?;
                } else {
                    stage.finish(Some(attrs)).await?;
                }
                if let Some(parent) = deferred_parent {
                    let open = open_dirs.clone();
                    native::run_change(move |cancelled| parent.complete_file_op(cancelled, &open))
                        .await?;
                }
                drop(_lease);
                return Ok(());
            }
            Self::TouchSingle(file, fits_single) => {
                let open = open_dirs.clone();
                native::run_change(move |cancelled| {
                    let file = *file;
                    let (directory, deferred_parent) = match file.parent {
                        FileParent::RootParent(directory) => (directory, None),
                        FileParent::Dir(parent) => {
                            let directory = if fits_single {
                                parent.materialize(cancelled, &open)?
                            } else {
                                parent.open_leaf_existing(cancelled, &open)?
                            };
                            (directory, Some(parent))
                        }
                    };
                    let dest = Destination {
                        path: file.path,
                        existing: file.existing,
                        directory,
                    };
                    dest.update_mtime(file.attrs.modified, cancelled)?;
                    if let Some(parent) = deferred_parent {
                        parent.complete_file_op(cancelled, &open)?;
                    }
                    Ok(())
                })
                .await?;
                return Ok(());
            }
            Self::Buffered(files) => VecDeque::from(files),
        };
        if remaining.is_empty() {
            return Ok(());
        }
        let lease = FD_POOL
            .acquire_publish(
                open_dirs.load(Ordering::Acquire),
                remaining.len(),
                directory_limit,
            )
            .await;
        let wave_dir_limit = lease.dir_limit;
        let publications = lease.publications;
        #[cfg(target_os = "macos")]
        let mut seen_devs = HashSet::new();
        #[cfg(target_os = "macos")]
        let mut sync_handles = Vec::new();

        while !remaining.is_empty() {
            let wave = {
                let current_open = open_dirs.load(Ordering::Acquire);
                let mut wave = Vec::new();
                let mut wave_dirs = HashSet::new();
                let mut max_empty_depth = 0usize;
                while let Some(op) = remaining.front() {
                    let (added, empty_depth) = match &op.file().parent {
                        FileParent::RootParent(_) => (Vec::new(), 0),
                        FileParent::Dir(parent) => (
                            parent.unopened_chain(&wave_dirs),
                            parent.max_ancestor_empty_depth(),
                        ),
                    };
                    let next_empty_depth = max_empty_depth.max(empty_depth);
                    if !wave.is_empty()
                        && current_open + wave_dirs.len() + added.len() + next_empty_depth
                            > wave_dir_limit
                    {
                        break;
                    }
                    wave_dirs.extend(added);
                    max_empty_depth = next_empty_depth;
                    if let Some(item) = remaining.pop_front() {
                        wave.push(item);
                    }
                }
                wave
            };

            struct PreparedWave {
                writes: Vec<native::BufferedFile>,
                touches: Vec<native::TouchFile>,
                completed_parents: Vec<Arc<DeferredDir>>,
                creation_mask: Option<Mode>,
                #[cfg(target_os = "macos")]
                seen_devs: HashSet<u64>,
                #[cfg(target_os = "macos")]
                sync_handles: Vec<fs::File>,
            }

            let open = open_dirs.clone();
            let PreparedWave {
                writes,
                touches,
                completed_parents,
                creation_mask,
                #[cfg(target_os = "macos")]
                    seen_devs: next_seen_devs,
                #[cfg(target_os = "macos")]
                    sync_handles: next_sync_handles,
            } = native::run_change(move |cancelled| {
                let mut writes = Vec::new();
                let mut touches = Vec::new();
                let mut completed_parents = Vec::new();
                #[cfg(target_os = "macos")]
                let mut new_mode_union = Mode::empty();
                #[cfg(target_os = "macos")]
                let mut probe_dir: Option<Arc<WriteDirectory>> = None;
                #[cfg(target_os = "macos")]
                let mut seen_dirs = HashSet::new();
                for op in wave {
                    let (file, bytes) = match op {
                        BufferedOp::Write(file, bytes) => (file, Some(bytes)),
                        BufferedOp::Touch(file) => (file, None),
                    };
                    let directory = match file.parent {
                        FileParent::RootParent(directory) => directory,
                        FileParent::Dir(parent) => {
                            let directory = parent.materialize(cancelled, &open)?;
                            completed_parents.push(parent);
                            directory
                        }
                    };
                    let dest = Destination {
                        path: file.path,
                        existing: file.existing,
                        directory,
                    };
                    if let Some(bytes) = bytes {
                        #[cfg(target_os = "macos")]
                        {
                            if dest.existing.is_none() {
                                new_mode_union |= file.attrs.mode;
                                if probe_dir.is_none() {
                                    probe_dir = Some(dest.directory.clone());
                                }
                            }
                            if seen_dirs.insert(Arc::as_ptr(&dest.directory))
                                && seen_devs.insert(dest.directory.dev())
                            {
                                sync_handles.push(dest.directory.handle.try_clone()?);
                            }
                        }
                        writes.push((dest, file.attrs, bytes));
                    } else {
                        touches.push((dest, file.attrs.modified));
                    }
                }
                #[cfg(target_os = "macos")]
                let creation_mask = match probe_dir {
                    Some(dir) => Some(native::probe_creation_mask(&dir, new_mode_union)?),
                    None => None,
                };
                #[cfg(not(target_os = "macos"))]
                let creation_mask = None;
                Ok(PreparedWave {
                    writes,
                    touches,
                    completed_parents,
                    creation_mask,
                    #[cfg(target_os = "macos")]
                    seen_devs,
                    #[cfg(target_os = "macos")]
                    sync_handles,
                })
            })
            .await?;
            #[cfg(target_os = "macos")]
            {
                seen_devs = next_seen_devs;
                sync_handles = next_sync_handles;
            }

            if !writes.is_empty() {
                // Group Linux files for writeback across new, overwritten, and mixed waves.
                // Charge the whole group against the open-file budget, even while some of
                // its syncs are still pending.
                #[cfg(target_os = "macos")]
                const MACOS_PUBLISH_WORKERS: usize = 8;

                let group_size = if cfg!(target_os = "linux") {
                    WRITEBACK_GROUP.min(publications)
                } else {
                    1
                };
                let max_workers = publications / group_size;
                #[cfg(target_os = "macos")]
                let max_workers = max_workers.min(MACOS_PUBLISH_WORKERS);
                let workers = writes.len().div_ceil(group_size).min(max_workers);
                // Stop assigning work on the first failure and settle active groups.
                let queue = Arc::new(Mutex::new(VecDeque::from(writes)));
                let jobs = (0..workers).map(|_| {
                    let queue = queue.clone();
                    native::run_change(move |cancelled| {
                        let mut group = Vec::with_capacity(group_size);
                        loop {
                            {
                                let mut queue = queue.lock().unwrap_or_else(|err| err.into_inner());
                                if queue.is_empty() {
                                    return Ok(());
                                }
                                let count = group_size.min(queue.len());
                                group.extend(queue.drain(..count));
                            }
                            if let Err(error) =
                                native::publish_group(group.drain(..), creation_mask, cancelled)
                            {
                                queue.lock().unwrap_or_else(|err| err.into_inner()).clear();
                                return Err(error);
                            }
                        }
                    })
                });
                join_all(jobs)
                    .await
                    .into_iter()
                    .collect::<files::Result<()>>()?;
            }

            if !touches.is_empty() {
                native::run_change(move |cancelled| {
                    native::touch_group(touches.into_iter(), cancelled)
                })
                .await?;
            }

            if !completed_parents.is_empty() {
                let open = open_dirs.clone();
                native::run_change(move |cancelled| {
                    for parent in completed_parents {
                        parent.complete_file_op(cancelled, &open)?;
                    }
                    Ok(())
                })
                .await?;
            }
        }
        // Flush each destination APFS/macOS volume once per batch after all waves
        // finish and before acknowledging the commit.
        #[cfg(target_os = "macos")]
        if !sync_handles.is_empty() {
            native::run_change(move |cancelled| native::sync_volumes(sync_handles, cancelled))
                .await?;
        }
        drop(lease);
        Ok(())
    }
}

struct Commit {
    directory_limit: usize,
    open_dirs: Arc<AtomicUsize>,
    early_finish_dirs: Vec<Arc<DeferredDir>>,
    pending: Pending,
    skipped: SkippedFiles,
    skipped_links: Vec<SkippedLink>,
    tail_links: Vec<TailLink>,
    tail_dirs: Vec<Arc<DeferredDir>>,
    unchanged_dirs: Vec<(PathBuf, Stat)>,
}

impl Commit {
    async fn publish(self, caches: Option<&super::Caches>, stats: &mut Stats) -> files::Result<()> {
        let skipped_count = self.skipped.len() as u64;
        stats.skipped += skipped_count;
        stats.files += skipped_count;
        if self.early_finish_dirs.is_empty() && self.pending.is_empty() {
            let caches = caches.cloned();
            let open_dirs = self.open_dirs;
            native::run_change(move |cancelled| {
                // Verify skipped files before tail links/dirs open any write handles.
                self.skipped.verify(cancelled)?;
                for link in self.skipped_links {
                    native::check_active(cancelled)?;
                    link.verify()?;
                }
                for link in self.tail_links {
                    native::check_active(cancelled)?;
                    link.publish(cancelled, &open_dirs)?;
                }
                for dir in self.tail_dirs {
                    native::check_active(cancelled)?;
                    dir.finish_self(cancelled, &open_dirs)?;
                }
                for (path, initial) in self.unchanged_dirs {
                    native::check_active(cancelled)?;
                    verify_unchanged_dir(&path, &initial)?;
                }
                if let Some(caches) = caches {
                    caches.invalidate();
                }
                Ok(())
            })
            .await?;
            stats.batches += 1;
            return Ok(());
        }
        if !self.skipped.is_empty() {
            let skipped = self.skipped;
            native::run_change(move |cancelled| skipped.verify(cancelled)).await?;
        }
        if !self.early_finish_dirs.is_empty() {
            let open = self.open_dirs.clone();
            let dirs = self.early_finish_dirs;
            native::run_change(move |cancelled| {
                for dir in dirs {
                    native::check_active(cancelled)?;
                    dir.finish_self(cancelled, &open)?;
                }
                Ok(())
            })
            .await?;
        }
        self.pending
            .publish(self.directory_limit, &self.open_dirs)
            .await?;
        let caches = caches.cloned();
        let open_dirs = self.open_dirs;
        native::run_change(move |cancelled| {
            for link in self.skipped_links {
                native::check_active(cancelled)?;
                link.verify()?;
            }
            for link in self.tail_links {
                native::check_active(cancelled)?;
                link.publish(cancelled, &open_dirs)?;
            }
            for dir in self.tail_dirs {
                native::check_active(cancelled)?;
                dir.finish_self(cancelled, &open_dirs)?;
            }
            for (path, initial) in self.unchanged_dirs {
                native::check_active(cancelled)?;
                verify_unchanged_dir(&path, &initial)?;
            }
            if let Some(caches) = caches {
                caches.invalidate();
            }
            Ok(())
        })
        .await?;
        stats.batches += 1;
        Ok(())
    }
}

async fn receive(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    root: Target,
    caches: Option<&super::Caches>,
    directory_limit: usize,
    allow_reuse: bool,
) -> Result<Stats, TransferError> {
    let mut tree = Tree {
        root: Some(root),
        _root_parent_fd: None,
        stack: Vec::new(),
        names_size: 0,
    };
    let open_dirs = Arc::new(AtomicUsize::new(0));
    let ctx = ReceiveContext {
        caches,
        directory_limit,
        open_dirs: &open_dirs,
        allow_reuse,
    };
    let mut stats = Stats::default();
    let mut scratch = ReceiveScratch::default();
    let mut manifest_decoder = ManifestDecoder::new()?;
    loop {
        let mut total = 0;
        for entry in &mut tree.stack {
            entry.skip_dir_idx = None;
        }
        let mut prepared = Prepared {
            prev_stack: tree.stack.iter().map(|entry| entry.dir.clone()).collect(),
            ..Default::default()
        };
        let mut frames = Vec::with_capacity(MAX_WINDOW / MAX_ENTRIES);
        let mut depth = tree.stack.len();
        let mut root_open = tree.root.is_some();
        loop {
            let frame = manifest_decoder.read(io).await?;
            let len = frame.len();
            if len == 0 || len > MAX_ENTRIES || total + len > MAX_WINDOW {
                return Err(Error::BadRequest("Invalid tree batch size").into());
            }
            let mut invalid_structure = false;
            for entry in &frame {
                match entry {
                    Entry::Directory(..) => {
                        if root_open {
                            root_open = false;
                        } else if depth == 0 || depth >= MAX_DEPTH {
                            invalid_structure = true;
                            break;
                        }
                        depth += 1;
                    }
                    Entry::Leave => {
                        let Some(next) = depth.checked_sub(1) else {
                            invalid_structure = true;
                            break;
                        };
                        depth = next;
                    }
                    Entry::File(..) | Entry::Link(..) => {
                        if root_open {
                            root_open = false;
                        } else if depth == 0 {
                            invalid_structure = true;
                            break;
                        }
                    }
                }
            }
            stats.manifest_frames += 1;
            total += len;
            frames.push(frame);
            if invalid_structure || !more_frames(len, total, depth > 0) {
                break;
            }
        }
        let open = open_dirs.clone();
        let prepare_lease = FD_POOL
            .acquire_prepare(open_dirs.load(Ordering::Acquire), directory_limit)
            .await;
        let prepare_limit = prepare_lease.dir_limit;
        (tree, prepared) = native::run_change(move |cancelled| {
            for frame in frames {
                tree.prepare(
                    frame,
                    &mut prepared,
                    &open,
                    prepare_limit,
                    allow_reuse,
                    cancelled,
                )?;
            }
            tree.verify_open_locations()?;
            tree.release_scan_handles();
            Ok((tree, prepared))
        })
        .await?;
        drop(prepare_lease);
        stats.manifest_windows += 1;
        let stack_dirs: Vec<Arc<DeferredDir>> =
            tree.stack.iter().map(|entry| entry.dir.clone()).collect();
        prepared
            .transfer(io, &ctx, &mut stats, &stack_dirs, &mut scratch)
            .await?;
        if tree.stack.is_empty() {
            stream::final_receipt(io).await;
            return Ok(stats);
        }
        frame::write_json(io, &stream::COMMITTED).await?;
    }
}

pub(super) async fn tree(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    root: Target,
    caches: Option<&super::Caches>,
    directory_limit: usize,
    reuse_enabled: bool,
) -> Result<Stats, TransferError> {
    let result = receive(&mut io, root, caches, directory_limit, reuse_enabled).await;
    if let Err(error) = &result {
        if let Some(caches) = caches.cloned() {
            tokio::task::spawn_blocking(move || caches.invalidate())
                .await
                .map_err(io::Error::other)?;
        }
        let failed = serde_json::json!({"code":"transfer_failed","message":error.to_string(),"partial":true});
        let _ = frame::write_json(&mut io, &stream::Receipt::Failure { failed }).await;
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::UNIX_EPOCH;

    fn attrs() -> FileAttributes {
        FileAttributes {
            modified: UNIX_EPOCH,
            mode: Mode::RWXU,
        }
    }

    #[test]
    fn dropped_window_plan_releases_nested_deferred_directories_and_handles() {
        let tmp = tempfile::tempdir().unwrap();
        let root_path = tmp.path().join("root");
        let existing_path = root_path.join("existing");
        fs::create_dir_all(&existing_path).unwrap();

        let root_parent = WriteDirectory::pin(&root_path).unwrap();
        let root_wd = Arc::new(
            root_parent
                .open_child(root_path.file_name().unwrap(), None)
                .unwrap(),
        );
        let existing_wd = Arc::new(
            root_wd
                .open_child(existing_path.file_name().unwrap(), None)
                .unwrap(),
        );
        let open_dirs = AtomicUsize::new(0);
        let root_offer = Offer {
            stamp: Stamp {
                size: 0,
                mtime: 1_700_000_000,
                mtime_ns: 0,
            },
            mode: 0o755,
        };

        // Case 1: empty/link-only nested chain attached to an open parent from prev_stack
        // with no copied files, dropped before Commit::publish.
        let weak_root_parent = Arc::downgrade(&root_parent);
        let weak_root_wd = Arc::downgrade(&root_wd);
        let weak_existing_wd = Arc::downgrade(&existing_wd);

        let root_attrs = root_offer.attributes().unwrap();
        let root = DeferredDir::existing(
            DirParent::RootParent(root_parent),
            root_path.clone(),
            fstat(&root_wd.handle).unwrap(),
            root_offer.stamp,
            root_attrs.modified,
            Some((root_wd, FD_POOL.hold_fd())),
            &open_dirs,
        );
        let existing = DeferredDir::existing(
            DirParent::Dir(root.clone()),
            existing_path.clone(),
            fstat(&existing_wd.handle).unwrap(),
            root_offer.stamp,
            root_attrs.modified,
            Some((existing_wd, FD_POOL.hold_fd())),
            &open_dirs,
        );
        let child = DeferredDir::new_dir(
            DirParent::Dir(existing.clone()),
            existing_path.join("empty"),
            attrs(),
        );
        let grandchild = DeferredDir::new_dir(
            DirParent::Dir(child.clone()),
            existing_path.join("empty/leaf"),
            attrs(),
        );
        grandchild.push_link(existing_path.join("empty/leaf/sym"), "target".into());

        let weak_dirs = [
            Arc::downgrade(&root),
            Arc::downgrade(&existing),
            Arc::downgrade(&child),
            Arc::downgrade(&grandchild),
        ];

        let prepared = Prepared {
            prev_stack: vec![root.clone(), existing.clone()],
            file_count: 0,
            active_files: Vec::new(),
            skipped: SkippedFiles::default(),
            skipped_links: Vec::new(),
            root_links: Vec::new(),
            left_dirs: vec![
                (grandchild, None),
                (child, None),
                (existing, None),
                (root, None),
            ],
        };
        let plan = prepared.build_plan(&[]).unwrap();
        assert_eq!(plan.tail_dirs.len(), 1);
        drop(plan);

        assert!(weak_root_parent.upgrade().is_none());
        assert!(weak_root_wd.upgrade().is_none());
        assert!(weak_existing_wd.upgrade().is_none());
        for weak in weak_dirs {
            assert!(weak.upgrade().is_none());
        }

        // Case 2: deferred child chain attached to a file-bearing parent dropped
        // before Pending::publish finishes its file.
        let root_parent = WriteDirectory::pin(&root_path).unwrap();
        let weak_root_parent = Arc::downgrade(&root_parent);
        let parent = DeferredDir::new_dir(
            DirParent::RootParent(root_parent),
            tmp.path().join("new_root"),
            attrs(),
        );
        let empty = DeferredDir::new_dir(
            DirParent::Dir(parent.clone()),
            tmp.path().join("new_root/empty"),
            attrs(),
        );
        let deep = DeferredDir::new_dir(
            DirParent::Dir(empty.clone()),
            tmp.path().join("new_root/empty/deep"),
            attrs(),
        );
        let weak_parent = Arc::downgrade(&parent);
        let weak_empty = Arc::downgrade(&empty);
        let weak_deep = Arc::downgrade(&deep);

        let prepared = Prepared {
            prev_stack: Vec::new(),
            file_count: 1,
            active_files: vec![ActiveFile {
                index: 0,
                path: tmp.path().join("new_root/file"),
                parent: FileParent::Dir(parent.clone()),
                existing: None,
                attrs: attrs(),
                size: 4,
                decision: Plan::Copy,
            }],
            skipped: SkippedFiles::default(),
            skipped_links: Vec::new(),
            root_links: Vec::new(),
            left_dirs: vec![(deep, None), (empty, None), (parent, None)],
        };
        let plan = prepared.build_plan(&[]).unwrap();
        assert_eq!(plan.copies.len(), 1);
        drop(plan);

        assert!(weak_root_parent.upgrade().is_none());
        assert!(weak_parent.upgrade().is_none());
        assert!(weak_empty.upgrade().is_none());
        assert!(weak_deep.upgrade().is_none());
    }

    #[test]
    fn signature_cache_grows_only_for_whole_bases_that_fit() {
        let tmp = tempfile::tempdir().unwrap();
        let mut specs = Vec::new();
        for (name, size) in [("first", 4096), ("too-large", 16384), ("last", 4096)] {
            let path = tmp.path().join(name);
            fs::write(&path, vec![name.as_bytes()[0]; size]).unwrap();
            let st = statat(CWD, &path, AtFlags::SYMLINK_NOFOLLOW).unwrap();
            specs.push((path, st, 4096));
        }
        let shard =
            prepare_sig_shard(&specs, 0, 12 * 1024, Vec::new(), &CancellationToken::new()).unwrap();
        assert_eq!(shard.basis_cache.len(), 8192);
        assert!(shard.basis_ranges[1].is_none());
        assert_eq!(&shard.basis_cache[..4096], &[b'f'; 4096]);
        assert_eq!(&shard.basis_cache[4096..], &[b'l'; 4096]);
    }

    #[test]
    fn prepare_sig_shard_grows_pooled_cache_without_overshooting_limit() {
        let tmp = tempfile::tempdir().unwrap();
        let file_size = 512 * 1024usize;
        let mut specs = Vec::new();
        for i in 0..15usize {
            let path = tmp.path().join(format!("f{i:02}.bin"));
            fs::write(&path, vec![i as u8; file_size]).unwrap();
            let st = statat(CWD, &path, AtFlags::SYMLINK_NOFOLLOW).unwrap();
            specs.push((path, st, file_size as u64));
        }

        // Start with a 4.5 MiB pooled buffer (e.g. recycled from a 2-worker shard):
        // growing to 7.5 MiB must not double capacity past 8 MiB
        // so recycle_basis_caches keeps pooling it across batches.
        let seeded = Vec::with_capacity(4_500_000);
        let cache_cap = block::MAX_BYTES as usize;
        let shard =
            prepare_sig_shard(&specs, 0, cache_cap, seeded, &CancellationToken::new()).unwrap();
        assert_eq!(shard.basis_cache.len(), 15 * file_size);
        assert!(
            shard.basis_cache.capacity() <= cache_cap,
            "capacity {} exceeded MAX_BYTES {cache_cap}",
            shard.basis_cache.capacity()
        );
        let mut pool = Vec::new();
        recycle_basis_caches(vec![shard.basis_cache], &mut pool);
        assert_eq!(pool.len(), 1);

        // A shorter batch in a different order must use just the freshly read ranges.
        let buf = pool.pop().unwrap();
        assert_eq!(buf.len(), 15 * file_size);
        let shard =
            prepare_sig_shard(&specs[4..6], 0, cache_cap, buf, &CancellationToken::new()).unwrap();
        for (i, range) in shard.basis_ranges.into_iter().enumerate() {
            let range = range.unwrap();
            let bytes = &shard.basis_cache[range.start..range.end];
            assert_eq!(bytes, vec![(i + 4) as u8; file_size]);
            assert!(shard.sigs[i].matches_whole(file_size as u64, &delta::sha256_bytes(bytes)));
        }
    }
}
