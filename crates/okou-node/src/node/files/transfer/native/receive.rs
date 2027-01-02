use super::{
    Conflict, Entry, Error, FD_POOL, HeldFd, LeafArena, LeafRef, MAX_DEPTH, ManifestDecoder,
    Requests, ReuseBudget, Stats, TransferError, VERIFY_DIRFD_THRESHOLD, block, check_location,
    check_name, data_batches, delta, file_weight, files, frame, native, open_verify_dir,
    partition_by_weight, payload_weight, run_shards, stream,
};
use crate::node::files::local::{self, FileVersion};
use crate::node::files::native::WriteDirectory;
use crate::node::files::transfer::{
    Destination, ExistingFile, FileAttributes, Offer, Plan, Stamp, Upload, open_basis_sync,
    verify_version,
};
use futures_util::future::join_all;
use rustix::fs::{AtFlags, CWD, FileType, Mode, Stat, fstat, readlinkat, statat, symlinkat};
use std::{
    collections::{HashSet, VecDeque},
    fs, io,
    ops::Range,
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
    let (wd, pinned) = match parent_wd.open_child_stat(leaf, None) {
        Ok((wd, stat)) => (Arc::new(wd), stat),
        Err(err) => {
            verify_unchanged_dir(path, initial)?;
            return Err(err);
        }
    };
    let current = statat(CWD, path, AtFlags::SYMLINK_NOFOLLOW)?;
    let (dev, ino) = native::stat_id(&pinned);
    native::check_stat_location(&current, dev, ino)?;
    verify_existing_dir(initial, &pinned)?;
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
        batch: &mut Prepared,
    ) -> files::Result<()> {
        let dest = dest.regular_file()?;
        let decision = Plan::for_file(offer.stamp, dest.existing.as_ref().map(ExistingFile::from));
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

struct Receiver {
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
    basis_no_acl: bool,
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
                basis_no_acl: file.basis_no_acl,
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
                    basis_no_acl: file.basis_no_acl,
                },
                Some(parent.clone()),
                deferred_target,
            )
        }
    };
    let stage = dest.stage().await?;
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

impl Receiver {
    fn validate_child_name(&self, name: &str) -> files::Result<CheckedName> {
        let dir = self
            .stack
            .last()
            .ok_or(Error::BadRequest("Unexpected second root"))?;
        check_name(name)?;
        let parent_len = dir.dir.path.as_os_str().len();
        if parent_len + 1 + name.len() >= libc::PATH_MAX as usize {
            return Err(Error::BadRequest("Transfer path is too long"));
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
                        Target::root_file_in(root.entry, parent, offer, batch)?;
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
                        let (existing, decision) = match stat_res {
                            Ok(meta) => match FileType::from_raw_mode(meta.st_mode) {
                                FileType::RegularFile => {
                                    let decision = Plan::for_file(
                                        offer.stamp,
                                        Some(ExistingFile::from(&meta)),
                                    );
                                    if decision == Plan::Skip {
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
                                    (Some(meta), decision)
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
                            Err(rustix::io::Errno::NOENT) => (None, Plan::Copy),
                            Err(err) => {
                                if let Some(pinned) = top.dir.initial() {
                                    check_dir_location(&top.dir.path, pinned)?;
                                }
                                return Err(err.into());
                            }
                        };
                        let parent_dir = top.dir.clone();
                        let path = parent_dir.path.join(&name);
                        self.record_child_name(name, entry_bytes)?;
                        let attrs = offer.attributes()?;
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
}

struct ReceiveScratch {
    budget: ReuseBudget,
    decoder: block::Decoder,
    sig_encoder: delta::SignatureEncoder,
    slabs: Vec<Vec<u8>>,
    whole_digest_for_blocks: AtomicBool,
}

impl Default for ReceiveScratch {
    fn default() -> Self {
        Self {
            budget: ReuseBudget::default(),
            decoder: block::Decoder::default(),
            sig_encoder: delta::SignatureEncoder::default(),
            slabs: Vec::new(),
            whole_digest_for_blocks: AtomicBool::new(true),
        }
    }
}

fn take_slab(slabs: &mut Vec<Vec<u8>>) -> Vec<u8> {
    slabs.pop().unwrap_or_default()
}

fn recycle_slab(slabs: &mut Vec<Vec<u8>>, slab: Option<Vec<u8>>) {
    // Keep initialized length intact so ensure_scratch_len avoids zero-filling
    // 8 MiB per batch; every consumer writes exact ranges before reading.
    // Retain up to 3 slabs across windows (commit + receive + prefetched scan).
    if let Some(buf) = slab
        && buf.capacity() > 0
        && buf.capacity() <= block::MAX_BYTES as usize
        && slabs.len() < 3
    {
        slabs.push(buf);
    }
}

struct PreparedReuseSigs {
    sigs: Vec<delta::Signature>,
    raw_sigs: Vec<u8>,
    basis_cache: Vec<u8>,
    basis_ranges: Vec<Option<Range<usize>>>,
    basis_no_acl: Vec<bool>,
}

impl PreparedReuseSigs {
    async fn send(
        mut self,
        writer: &mut (impl AsyncWrite + Unpin),
        sig_encoder: &mut delta::SignatureEncoder,
    ) -> files::Result<Self> {
        let raw = std::mem::take(&mut self.raw_sigs);
        delta::write_signature_frame(writer, raw, sig_encoder).await?;
        Ok(self)
    }
}

// Send whichever reply is ready first. Only a signature sent while publication
// is still in progress leaves a receipt to send alongside the next payload.
async fn start_packed_reuse<P, T>(
    writer: &mut (impl AsyncWrite + Unpin),
    mut publish: P,
    scan: impl Future<Output = Result<PreparedReuseSigs, TransferError>>,
    sig_encoder: &mut delta::SignatureEncoder,
) -> Result<(PreparedReuseSigs, Option<P>, Option<T>), TransferError>
where
    P: Future<Output = files::Result<T>> + Unpin,
{
    tokio::pin!(scan);
    let prepared = tokio::select! {
        biased;
        result = &mut publish => {
            let published = result?;
            // Keep watching for disconnects during the write. A failed scan
            // must not interrupt the receipt for an authorized publication.
            let ((), prepared) = tokio::try_join!(
                frame::write_json(writer, &stream::COMMITTED),
                async { Ok(scan.await) }
            )?;
            return Ok((prepared?.send(writer, sig_encoder).await?, None, Some(published)));
        }
        result = &mut scan => result,
    };

    // Keep publishing if the peer stops reading. Finish a started signature
    // frame before reporting a publication failure on the same stream.
    let (prepared, published) = match prepared {
        Ok(sigs) => {
            let send = sigs.send(writer, sig_encoder);
            tokio::pin!(send);
            tokio::select! {
                result = &mut publish => {
                    let sent = send.await;
                    let published = result?;
                    (Ok(sent?), Some(published))
                }
                sent = &mut send => match sent {
                    Ok(sigs) => return Ok((sigs, Some(publish), None)),
                    Err(err) => {
                        let _ = publish.await?;
                        return Err(err.into());
                    }
                }
            }
        }
        Err(err) => {
            let _ = publish.await?;
            (Err(err), None)
        }
    };
    frame::write_json(writer, &stream::COMMITTED).await?;
    Ok((prepared?, None, published))
}

#[derive(Clone)]
struct BasisSpec {
    path: PathBuf,
    dir: Option<Arc<WriteDirectory>>,
    old: Stat,
    source_size: u64,
}

fn collect_basis_specs(batch: &[CopyFile]) -> files::Result<Vec<BasisSpec>> {
    let mut specs = Vec::new();
    for file in batch {
        if file.reuse {
            let old = file
                .existing
                .ok_or(Error::BadRequest("Missing reuse basis"))?;
            let dir = match &file.parent {
                FileParent::RootParent(wd) => Some(wd.clone()),
                FileParent::Dir(parent) => parent.open_handle(),
            };
            specs.push(BasisSpec {
                path: file.path.clone(),
                dir,
                old,
                source_size: file.size,
            });
        }
    }
    Ok(specs)
}

fn is_packed_reuse(batch: &[CopyFile]) -> bool {
    let size: u64 = batch.iter().map(|file| file.size).sum();
    size <= super::MAX_BYTES && batch.iter().any(|file| file.reuse)
}

struct PrefetchReuseSigs {
    handle: tokio::task::JoinHandle<files::Result<PreparedReuseSigs>>,
    _stop: tokio_util::sync::DropGuard,
}

impl PrefetchReuseSigs {
    fn spawn(
        batch: &[CopyFile],
        budget: ReuseBudget,
        basis_cache: Vec<u8>,
        whole_digest_for_blocks: bool,
    ) -> files::Result<Self> {
        let specs = collect_basis_specs(batch)?;
        let cancelled = CancellationToken::new();
        let stop = cancelled.clone().drop_guard();
        let handle = tokio::task::spawn_blocking(move || {
            native::check_active(&cancelled)?;
            prepare_packed_reuse_sigs_sync(
                specs,
                budget,
                basis_cache,
                whole_digest_for_blocks,
                &cancelled,
            )
        });
        Ok(Self {
            handle,
            _stop: stop,
        })
    }

    async fn wait(self) -> Result<PreparedReuseSigs, TransferError> {
        let Self { handle, _stop } = self;
        let prepared = handle.await.map_err(io::Error::from)??;
        Ok(prepared)
    }
}

async fn scan_packed_reuse_sigs(
    io: &mut (impl AsyncRead + Unpin),
    batch: &[CopyFile],
    budget: ReuseBudget,
    basis_cache: Vec<u8>,
    whole_digest_for_blocks: bool,
) -> Result<PreparedReuseSigs, TransferError> {
    let specs = collect_basis_specs(batch)?;
    stream::scan_while_connected(io, async {
        prepare_packed_reuse_sigs(specs, budget, basis_cache, whole_digest_for_blocks)
            .await
            .map_err(TransferError::from)
    })
    .await
}

fn prepare_sig_shard(
    specs: &[BasisSpec],
    ranges: &mut [Option<Range<usize>>],
    mut cache: &mut [u8],
    whole_digest_for_blocks: bool,
    use_dir_fd: bool,
    cancelled: &CancellationToken,
) -> files::Result<(Vec<delta::Signature>, Vec<u8>, Vec<bool>)> {
    let mut sigs = Vec::with_capacity(specs.len());
    let mut raw_sigs = Vec::new();
    let mut basis_no_acl = Vec::with_capacity(specs.len());
    let mut cached_dir: Option<(PathBuf, rustix::fd::OwnedFd)> = None;
    for (idx, (spec, range)) in specs.iter().zip(ranges).enumerate() {
        native::check_active(cancelled)?;
        let basis_size = spec.old.st_size as u64;
        let include_whole_digest = spec.source_size == basis_size
            && (basis_size < delta::MIN_DELTA_BYTES || whole_digest_for_blocks);
        let (dst, rest) = cache.split_at_mut(range.as_ref().map_or(0, Range::len));
        cache = rest;
        let dir_fd = if let Some(wd) = &spec.dir {
            cached_dir = None;
            Some(wd.handle.as_fd())
        } else if use_dir_fd && let Some(parent) = spec.path.parent() {
            if cached_dir
                .as_ref()
                .is_some_and(|(cached_parent, _)| cached_parent != parent)
            {
                cached_dir = None;
            }
            if cached_dir.is_none()
                && specs
                    .get(idx + 1)
                    .is_some_and(|next| next.dir.is_none() && next.path.parent() == Some(parent))
                && let Ok(fd) =
                    rustix::fs::openat(CWD, parent, super::VERIFY_DIR_FLAGS, Mode::empty())
            {
                cached_dir = Some((parent.to_owned(), fd));
            }
            cached_dir.as_ref().map(|(_, fd)| fd.as_fd())
        } else {
            cached_dir = None;
            None
        };
        let (sig, no_acl) = match open_basis_sync(dir_fd, &spec.path, &spec.old)? {
            Some(mut basis) if dst.is_empty() => {
                let sig = delta::Signature::from_reader(
                    &mut basis,
                    basis_size,
                    include_whole_digest,
                    cancelled,
                )?;
                let no_acl = local::basis_has_no_acl(basis.as_fd());
                verify_version(&spec.old, &basis.metadata()?)?;
                (sig, no_acl)
            }
            Some(mut basis) => {
                std::io::Read::read_exact(&mut basis, dst)?;
                let no_acl = local::basis_has_no_acl(basis.as_fd());
                verify_version(&spec.old, &basis.metadata()?)?;
                drop(basis);
                (
                    delta::Signature::from_slice(dst, include_whole_digest, cancelled)?,
                    no_acl,
                )
            }
            None => {
                *range = None;
                (delta::Signature::missing(), false)
            }
        };
        sig.encode_into(&mut raw_sigs);
        sigs.push(sig);
        basis_no_acl.push(no_acl);
    }
    Ok((sigs, raw_sigs, basis_no_acl))
}

// This is only a cache hint. The worker still opens and verifies each basis.
fn likely_readable(path: &Path, old: &Stat, uid: nix::unistd::Uid) -> bool {
    use rustix::fs::{Access, accessat};
    use rustix::io::Errno;

    // Don't repeat the path lookup for the usual owner-readable files.
    if old.st_uid == uid.as_raw() && old.st_mode & 0o400 != 0 {
        return true;
    }
    let flags = AtFlags::EACCESS | AtFlags::SYMLINK_NOFOLLOW;
    !matches!(
        accessat(CWD, path, Access::READ_OK, flags),
        Err(Errno::ACCESS | Errno::PERM)
    )
}

fn prepare_packed_reuse_sigs_sync(
    basis_specs: Vec<BasisSpec>,
    budget: ReuseBudget,
    mut basis_cache: Vec<u8>,
    whole_digest_for_blocks: bool,
    cancelled: &CancellationToken,
) -> files::Result<PreparedReuseSigs> {
    // Plan whole files in traversal order before partitioning. A large
    // basis can use spare space from a smaller neighbor on another worker.
    let total_basis: u64 = basis_specs.iter().map(|spec| spec.old.st_size as u64).sum();
    // Only check readability if reserving space could displace a later file.
    let check_uid = (total_basis > block::MAX_BYTES).then(nix::unistd::Uid::effective);
    let mut used = 0;
    let mut basis_ranges = Vec::with_capacity(basis_specs.len());
    for spec in &basis_specs {
        native::check_active(cancelled)?;
        let size = spec.old.st_size as u64;
        let range = if size > 0
            && (size >= delta::MIN_DELTA_BYTES || spec.old.st_nlink > 1)
            && size <= block::MAX_BYTES - used
            && check_uid.is_none_or(|uid| likely_readable(&spec.path, &spec.old, uid))
        {
            let start = used;
            used += size;
            Some(start as usize..used as usize)
        } else {
            None
        };
        basis_ranges.push(range);
    }
    block::ensure_scratch_len(&mut basis_cache, used as usize);
    let (workers, use_dir_fd, _lease) =
        FD_POOL.reuse_workers_with_dir(budget.io_workers(basis_specs.len(), total_basis));
    let (sigs, raw_sigs, basis_no_acl) = if workers == 1 {
        prepare_sig_shard(
            &basis_specs,
            &mut basis_ranges,
            &mut basis_cache,
            whole_digest_for_blocks,
            use_dir_fd,
            cancelled,
        )?
    } else {
        let ranges = partition_by_weight(&basis_specs, workers, |spec| {
            file_weight(spec.old.st_size as u64)
        });
        let mut specs = basis_specs.as_slice();
        let mut slots = basis_ranges.as_mut_slice();
        let mut cache = basis_cache.as_mut_slice();
        let mut jobs = Vec::with_capacity(workers);
        for range in ranges {
            let (files, tail) = specs.split_at(range.len());
            specs = tail;
            let (offsets, tail) = slots.split_at_mut(range.len());
            slots = tail;
            let bytes = offsets.iter().flatten().map(Range::len).sum();
            let (buf, tail) = cache.split_at_mut(bytes);
            cache = tail;
            jobs.push((files, offsets, buf));
        }
        run_shards(
            jobs,
            Some(cancelled),
            |(files, offsets, buf)| {
                prepare_sig_shard(
                    files,
                    offsets,
                    buf,
                    whole_digest_for_blocks,
                    use_dir_fd,
                    cancelled,
                )
            },
            |(sigs, raw, no_acl), (more_sigs, more_raw, more_no_acl)| {
                sigs.extend(more_sigs);
                raw.extend(more_raw);
                no_acl.extend(more_no_acl);
            },
        )?
    };
    Ok(PreparedReuseSigs {
        sigs,
        raw_sigs,
        basis_cache,
        basis_ranges,
        basis_no_acl,
    })
}

async fn prepare_packed_reuse_sigs(
    basis_specs: Vec<BasisSpec>,
    budget: ReuseBudget,
    basis_cache: Vec<u8>,
    whole_digest_for_blocks: bool,
) -> files::Result<PreparedReuseSigs> {
    native::run_change(move |cancelled| {
        prepare_packed_reuse_sigs_sync(
            basis_specs,
            budget,
            basis_cache,
            whole_digest_for_blocks,
            cancelled,
        )
    })
    .await
}

enum NextBatch {
    Pending(Vec<CopyFile>),
    Buffered {
        batch: BufferedBatch,
        count: usize,
        size: u64,
        wire_len: u64,
    },
}

fn copy_batch(batch: Vec<CopyFile>, slab: Vec<u8>) -> BufferedBatch {
    let mut offset = 0usize;
    let ops = batch
        .into_iter()
        .map(|file| {
            let end = offset + file.size as usize;
            let range = offset..end;
            offset = end;
            BufferedOp::Write(file, range)
        })
        .collect();
    BufferedBatch {
        slab: Arc::new(slab),
        ops,
    }
}

async fn apply_packed_reuse(
    batch: Vec<CopyFile>,
    prepared: PreparedReuseSigs,
    (raw_len, wire_len): (usize, usize),
    decoder: &mut block::Decoder,
    mut out_slab: Vec<u8>,
    budget: ReuseBudget,
    whole_digest_for_blocks: &AtomicBool,
) -> Result<(BufferedBatch, Vec<u8>), TransferError> {
    let PreparedReuseSigs {
        sigs,
        raw_sigs: _,
        mut basis_cache,
        basis_ranges,
        basis_no_acl,
    } = prepared;

    let mut scratch = std::mem::take(decoder);
    let (buffered, scratch, returned_slab, next_whole_digest) =
        native::run_change(move |cancelled| {
            enum ParsedEntry<'a> {
                Touch,
                IdentityTouch {
                    digest: [u8; delta::DIGEST_LEN],
                },
                HardlinkUnchanged,
                Delta {
                    sig: delta::Signature,
                    ops: &'a [u8],
                    digest: [u8; delta::DIGEST_LEN],
                    in_place: bool,
                },
                Literal(&'a [u8]),
            }

            struct ParsedItem<'a> {
                file: CopyFile,
                basis_range: Option<Range<usize>>,
                entry: ParsedEntry<'a>,
            }

            impl ParsedItem<'_> {
                fn write_bytes(&self) -> usize {
                    match self.entry {
                        ParsedEntry::Touch | ParsedEntry::IdentityTouch { .. } => 0,
                        _ => self.file.size as usize,
                    }
                }

                fn work_bytes(&self) -> usize {
                    match self.entry {
                        ParsedEntry::Touch => 0,
                        _ => self.file.size as usize,
                    }
                }

                fn is_in_place(&self) -> bool {
                    match &self.entry {
                        ParsedEntry::HardlinkUnchanged => self
                            .basis_range
                            .as_ref()
                            .is_some_and(|r| r.len() as u64 == self.file.size),
                        ParsedEntry::Delta { in_place, .. } => *in_place,
                        ParsedEntry::Touch
                        | ParsedEntry::IdentityTouch { .. }
                        | ParsedEntry::Literal(_) => false,
                    }
                }

                fn tail_bytes(&self) -> usize {
                    if self.is_in_place() {
                        0
                    } else {
                        self.write_bytes()
                    }
                }
            }

            fn apply_to_out(
                file: CopyFile,
                entry: ParsedEntry<'_>,
                cached: Option<&[u8]>,
                out: &mut &mut [u8],
                pos: &mut usize,
            ) -> files::Result<BufferedOp> {
                match entry {
                    ParsedEntry::Touch => Ok(BufferedOp::Touch(file)),
                    ParsedEntry::IdentityTouch {
                        digest: expected_digest,
                    } => {
                        if let Some(cached) = cached {
                            if delta::digest_bytes(cached) != expected_digest {
                                return Err(Error::BadRequest(
                                    "Reconstructed file digest mismatch",
                                ));
                            }
                        } else {
                            let old = file
                                .existing
                                .as_ref()
                                .ok_or(Error::BadRequest("Missing reuse basis"))?;
                            let mut basis = open_basis_sync(None, &file.path, old)?
                                .ok_or(Error::PreconditionFailed(Conflict::VersionMismatch))?;
                            let mut hasher = blake3::Hasher::new();
                            let mut buf = [0u8; 64 * 1024];
                            let mut remaining = file.size;
                            while remaining > 0 {
                                let step = remaining.min(buf.len() as u64) as usize;
                                let slice = buf.get_mut(..step).ok_or_else(|| {
                                    Error::Internal("Identity touch buffer unavailable".into())
                                })?;
                                std::io::Read::read_exact(&mut basis, slice)?;
                                hasher.update(slice);
                                remaining -= step as u64;
                            }
                            verify_version(old, &basis.metadata()?)?;
                            if *hasher.finalize().as_bytes() != expected_digest {
                                return Err(Error::BadRequest(
                                    "Reconstructed file digest mismatch",
                                ));
                            }
                        }
                        Ok(BufferedOp::Touch(file))
                    }
                    ParsedEntry::HardlinkUnchanged => {
                        let old = file
                            .existing
                            .ok_or(Error::BadRequest("Missing reuse basis"))?;
                        let len = usize::try_from(file.size)
                            .map_err(|_| Error::BadRequest("Invalid target file size"))?;
                        let (dst, rest) = std::mem::take(out).split_at_mut(len);
                        *out = rest;
                        if let Some(cached) = cached {
                            if cached.len() != len {
                                return Err(Error::Internal(
                                    "Cached reuse basis length mismatch".into(),
                                ));
                            }
                            dst.copy_from_slice(cached);
                        } else {
                            let mut basis = open_basis_sync(None, &file.path, &old)?
                                .ok_or(Error::PreconditionFailed(Conflict::VersionMismatch))?;
                            std::io::Read::read_exact(&mut basis, dst)?;
                            verify_version(&old, &basis.metadata()?)?;
                        }
                        let range = *pos..*pos + len;
                        *pos += len;
                        Ok(BufferedOp::Write(file, range))
                    }
                    ParsedEntry::Delta {
                        sig,
                        ops: delta_ops,
                        digest: expected_digest,
                        ..
                    } => {
                        let len = usize::try_from(file.size)
                            .map_err(|_| Error::BadRequest("Invalid target file size"))?;
                        let (dst, rest) = std::mem::take(out).split_at_mut(len);
                        *out = rest;
                        if let Some(cached) = cached {
                            delta::apply_buffered_from_slice_into_slice(
                                delta_ops,
                                &sig,
                                cached,
                                dst,
                                &expected_digest,
                            )?;
                        } else {
                            let basis = delta::apply_buffered_into_slice(
                                delta_ops,
                                &sig,
                                || {
                                    let old = file
                                        .existing
                                        .as_ref()
                                        .ok_or(Error::BadRequest("Missing reuse basis"))?;
                                    open_basis_sync(None, &file.path, old)?
                                        .ok_or(Error::PreconditionFailed(Conflict::VersionMismatch))
                                },
                                dst,
                                &expected_digest,
                            )?;
                            if let (Some(basis), Some(old)) = (basis, file.existing.as_ref()) {
                                verify_version(old, &basis.metadata()?)?;
                            }
                        }
                        let range = *pos..*pos + len;
                        *pos += len;
                        Ok(BufferedOp::Write(file, range))
                    }
                    ParsedEntry::Literal(raw) => {
                        let len = raw.len();
                        let (dst, rest) = std::mem::take(out).split_at_mut(len);
                        *out = rest;
                        dst.copy_from_slice(raw);
                        let range = *pos..*pos + len;
                        *pos += len;
                        Ok(BufferedOp::Write(file, range))
                    }
                }
            }

            fn apply_out_shard(
                items: Vec<ParsedItem<'_>>,
                basis_cache: &[u8],
                mut out: &mut [u8],
                mut base_offset: usize,
                cancelled: &CancellationToken,
            ) -> files::Result<Vec<BufferedOp>> {
                let mut ops = Vec::with_capacity(items.len());
                for item in items {
                    native::check_active(cancelled)?;
                    let cached = item
                        .basis_range
                        .map(|range| {
                            basis_cache.get(range).ok_or_else(|| {
                                Error::Internal("Cached reuse basis slice unavailable".into())
                            })
                        })
                        .transpose()?;
                    ops.push(apply_to_out(
                        item.file,
                        item.entry,
                        cached,
                        &mut out,
                        &mut base_offset,
                    )?);
                }
                Ok(ops)
            }

            fn apply_inplace_shard(
                items: Vec<ParsedItem<'_>>,
                mut inplace_buf: &mut [u8],
                mut inplace_pos: usize,
                mut tail_buf: &mut [u8],
                mut tail_pos: usize,
                cancelled: &CancellationToken,
            ) -> files::Result<Vec<BufferedOp>> {
                let mut ops = Vec::with_capacity(items.len());
                for item in items {
                    native::check_active(cancelled)?;
                    let basis_slice = if let Some(range) = &item.basis_range {
                        let gap = range.start.checked_sub(inplace_pos).ok_or_else(|| {
                            Error::Internal("Cached reuse basis range out of order".into())
                        })?;
                        let (_, after_gap) =
                            inplace_buf.split_at_mut_checked(gap).ok_or_else(|| {
                                Error::Internal("Cached reuse basis slice unavailable".into())
                            })?;
                        let (slice, rest) =
                            after_gap.split_at_mut_checked(range.len()).ok_or_else(|| {
                                Error::Internal("Cached reuse basis slice unavailable".into())
                            })?;
                        inplace_buf = rest;
                        inplace_pos = range.end;
                        Some((range.clone(), slice))
                    } else {
                        None
                    };
                    let op = match (item.entry, basis_slice) {
                        (ParsedEntry::HardlinkUnchanged, Some((range, _))) => {
                            let len = usize::try_from(item.file.size)
                                .map_err(|_| Error::BadRequest("Invalid target file size"))?;
                            if range.len() != len {
                                return Err(Error::Internal(
                                    "Cached reuse basis length mismatch".into(),
                                ));
                            }
                            BufferedOp::Write(item.file, range)
                        }
                        (
                            ParsedEntry::Delta {
                                sig,
                                ops: delta_ops,
                                digest: expected_digest,
                                in_place: true,
                            },
                            Some((range, dst)),
                        ) => {
                            delta::apply_in_place_slice(delta_ops, &sig, dst, &expected_digest)?;
                            BufferedOp::Write(item.file, range)
                        }
                        (entry, basis_slice) => apply_to_out(
                            item.file,
                            entry,
                            basis_slice.map(|(_, s)| &*s),
                            &mut tail_buf,
                            &mut tail_pos,
                        )?,
                    };
                    ops.push(op);
                }
                Ok(ops)
            }

            let mut cursor = if wire_len == raw_len {
                scratch
                    .wire_slice(wire_len)
                    .ok_or_else(|| io::Error::other("Wire transfer block buffer unavailable"))?
            } else {
                scratch.decompress_wire_slice(wire_len, raw_len)?
            };
            let mut sigs_iter = sigs.into_iter().zip(basis_ranges).zip(basis_no_acl);
            let mut parsed = Vec::with_capacity(batch.len());
            let mut saw_blocks = false;
            let mut saw_blocks_unchanged = false;
            for mut file in batch {
                native::check_active(cancelled)?;
                let (basis_range, entry) = if file.reuse {
                    let ((sig, basis_range), no_acl) = sigs_iter
                        .next()
                        .ok_or_else(|| Error::Internal("Missing batch signature".into()))?;
                    file.basis_no_acl = no_acl;
                    let is_blocks = sig.is_blocks();
                    saw_blocks |= is_blocks;
                    let entry = match delta::parse_packed(&mut cursor, &sig, file.size)? {
                        delta::Packed::Unchanged => {
                            saw_blocks_unchanged |= is_blocks;
                            let old = file
                                .existing
                                .ok_or(Error::BadRequest("Missing reuse basis"))?;
                            if old.st_nlink == 1 {
                                ParsedEntry::Touch
                            } else {
                                ParsedEntry::HardlinkUnchanged
                            }
                        }
                        delta::Packed::Delta { ops, digest } => {
                            let is_identity = sig.whole_digest().is_none()
                                && usize::try_from(file.size)
                                    .is_ok_and(|len| delta::is_identity_delta(ops, &sig, len));
                            if is_identity {
                                saw_blocks_unchanged = true;
                            }
                            if is_identity
                                && file.existing.as_ref().is_some_and(|old| old.st_nlink == 1)
                            {
                                ParsedEntry::IdentityTouch { digest }
                            } else {
                                let in_place = basis_range
                                    .as_ref()
                                    .is_some_and(|r| r.len() as u64 == file.size)
                                    && usize::try_from(file.size)
                                        .is_ok_and(|len| delta::is_in_place_delta(ops, &sig, len));
                                ParsedEntry::Delta {
                                    sig,
                                    ops,
                                    digest,
                                    in_place,
                                }
                            }
                        }
                        delta::Packed::Literal(raw) => ParsedEntry::Literal(raw),
                    };
                    (basis_range, entry)
                } else {
                    let len = usize::try_from(file.size)
                        .map_err(|_| Error::BadRequest("Invalid target file size"))?;
                    let raw = delta::take_bytes(&mut cursor, len)?;
                    (None, ParsedEntry::Literal(raw))
                };
                parsed.push(ParsedItem {
                    file,
                    basis_range,
                    entry,
                });
            }
            if !cursor.is_empty() {
                return Err(Error::BadRequest("Trailing bytes in packed reuse batch"));
            }

            let next_whole_digest = if saw_blocks_unchanged {
                Some(true)
            } else if saw_blocks {
                Some(false)
            } else {
                None
            };

            let total_write_bytes: usize = parsed.iter().map(ParsedItem::write_bytes).sum();
            if total_write_bytes as u64 > block::MAX_BYTES {
                return Err(Error::BadRequest("Packed reuse output exceeds batch limit"));
            }

            let basis_used = parsed
                .iter()
                .rev()
                .find_map(|item| item.basis_range.as_ref().map(|r| r.end))
                .unwrap_or(0);
            let tail_bytes: usize = parsed.iter().map(ParsedItem::tail_bytes).sum();
            let has_inplace = parsed.iter().any(ParsedItem::is_in_place);
            let requested = budget.payload_workers(parsed.iter().map(ParsedItem::work_bytes));
            let (workers, _lease) = FD_POOL.reuse_workers(requested);

            if has_inplace
                && basis_used > 0
                && basis_used <= basis_cache.len()
                && basis_used.saturating_add(tail_bytes) <= block::MAX_BYTES as usize
            {
                let total_slab = basis_used + tail_bytes;
                if basis_cache.len() < total_slab {
                    let extra = total_slab - basis_cache.len();
                    block::reserve_bounded(&mut basis_cache, extra, block::MAX_BYTES as usize);
                    basis_cache.resize(total_slab, 0);
                }
                let slab_slice = basis_cache.get_mut(..total_slab).ok_or_else(|| {
                    Error::Internal("In-place packed reuse output buffer unavailable".into())
                })?;
                let (inplace_slice, tail_slice) = slab_slice.split_at_mut(basis_used);
                let ops = if workers == 1 {
                    apply_inplace_shard(
                        parsed,
                        inplace_slice,
                        0,
                        tail_slice,
                        basis_used,
                        cancelled,
                    )?
                } else {
                    let ranges = partition_by_weight(&parsed, workers, |item| {
                        payload_weight(item.work_bytes())
                    });
                    let mut iter = parsed.into_iter();
                    let mut rem_inplace = inplace_slice;
                    let mut inplace_cursor = 0usize;
                    let mut rem_tail = tail_slice;
                    let mut tail_cursor = basis_used;
                    let mut jobs = Vec::with_capacity(ranges.len());
                    for range in ranges {
                        let chunk: Vec<_> = iter.by_ref().take(range.len()).collect();
                        let chunk_inplace_end = chunk
                            .iter()
                            .rev()
                            .find_map(|item| item.basis_range.as_ref().map(|r| r.end))
                            .unwrap_or(inplace_cursor);
                        let inplace_len = chunk_inplace_end
                            .checked_sub(inplace_cursor)
                            .ok_or_else(|| {
                                Error::Internal(
                                    "Cached reuse basis shard range out of order".into(),
                                )
                            })?;
                        let (chunk_inplace, next_inplace) = rem_inplace
                            .split_at_mut_checked(inplace_len)
                            .ok_or_else(|| {
                                Error::Internal("Cached reuse basis shard slice unavailable".into())
                            })?;
                        rem_inplace = next_inplace;
                        let chunk_tail_len: usize = chunk.iter().map(ParsedItem::tail_bytes).sum();
                        let (chunk_tail, next_tail) = rem_tail.split_at_mut(chunk_tail_len);
                        rem_tail = next_tail;
                        jobs.push((
                            chunk,
                            chunk_inplace,
                            inplace_cursor,
                            chunk_tail,
                            tail_cursor,
                        ));
                        inplace_cursor = chunk_inplace_end;
                        tail_cursor += chunk_tail_len;
                    }
                    run_shards(
                        jobs,
                        Some(cancelled),
                        |(chunk, inplace_buf, inplace_pos, tail_buf, tail_pos)| {
                            apply_inplace_shard(
                                chunk,
                                inplace_buf,
                                inplace_pos,
                                tail_buf,
                                tail_pos,
                                cancelled,
                            )
                        },
                        Vec::extend,
                    )?
                };
                return Ok((
                    BufferedBatch {
                        slab: Arc::new(basis_cache),
                        ops,
                    },
                    scratch,
                    out_slab,
                    next_whole_digest,
                ));
            }

            block::ensure_scratch_len(&mut out_slab, total_write_bytes);
            let out_slice = out_slab
                .get_mut(..total_write_bytes)
                .ok_or_else(|| Error::Internal("Packed reuse output buffer unavailable".into()))?;
            let ops = if workers == 1 {
                apply_out_shard(parsed, &basis_cache, out_slice, 0, cancelled)?
            } else {
                let ranges =
                    partition_by_weight(&parsed, workers, |item| payload_weight(item.work_bytes()));
                let mut iter = parsed.into_iter();
                let mut remaining_out = out_slice;
                let mut offset = 0usize;
                let mut jobs = Vec::with_capacity(ranges.len());
                for range in ranges {
                    let chunk: Vec<_> = iter.by_ref().take(range.len()).collect();
                    let bytes: usize = chunk.iter().map(ParsedItem::write_bytes).sum();
                    let (dst, tail) = remaining_out.split_at_mut(bytes);
                    remaining_out = tail;
                    jobs.push((chunk, dst, offset));
                    offset += bytes;
                }
                let basis_ref = basis_cache.as_slice();
                run_shards(
                    jobs,
                    Some(cancelled),
                    |(chunk, dst, base_offset)| {
                        apply_out_shard(chunk, basis_ref, dst, base_offset, cancelled)
                    },
                    Vec::extend,
                )?
            };
            Ok((
                BufferedBatch {
                    slab: Arc::new(out_slab),
                    ops,
                },
                scratch,
                basis_cache,
                next_whole_digest,
            ))
        })
        .await?;
    if let Some(enabled) = next_whole_digest {
        whole_digest_for_blocks.store(enabled, Ordering::Relaxed);
    }
    *decoder = scratch;
    Ok((buffered, returned_slab))
}

impl Prepared {
    fn requests(&self) -> files::Result<Requests> {
        Requests::from_plans(self.active_files.iter().map(|file| {
            (
                file.index,
                file.decision,
                file.existing.as_ref().map(ExistingFile::from),
            )
        }))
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
                    basis_no_acl: false,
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
            budget,
            decoder,
            sig_encoder,
            slabs,
            whole_digest_for_blocks,
        } = scratch;
        let budget = *budget;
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
                *decision = Plan::after_comparison(size, local, hash);
            }
            frame::write_json(io, &self.requests()?).await?;
        }

        let mut plan = self.build_plan(stack_dirs)?;
        let mut batches = data_batches(plan.copies, |file| file.size)
            .into_iter()
            .peekable();
        let mut current = batches.next().map(NextBatch::Pending);
        let mut prefetched: Option<Result<PrefetchReuseSigs, TransferError>> = None;
        while let Some(step) = current.take() {
            let (pending, count, size) = match step {
                NextBatch::Buffered {
                    batch,
                    count,
                    size,
                    wire_len,
                } => {
                    stats.payload_bytes += wire_len;
                    (Pending::Buffered(batch), count, size)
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
                            .ok_or(Error::BadRequest("Missing transfer file"))?;
                        let old = file
                            .existing
                            .ok_or(Error::BadRequest("Missing reuse basis"))?;
                        let sig_path = file.path.clone();
                        let include_whole_digest = file.size == old.st_size as u64;
                        let (basis, sig, raw_sig) = stream::scan_while_connected(io, async {
                            native::run_change(move |cancelled| {
                                match open_basis_sync(None, &sig_path, &old)? {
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
                        delta::write_signature_frame(io, raw_sig, sig_encoder).await?;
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
                        let basis_slab = take_slab(slabs);
                        let prepared = scan_packed_reuse_sigs(
                            io,
                            &batch,
                            budget,
                            basis_slab,
                            whole_digest_for_blocks.load(Ordering::Relaxed),
                        )
                        .await?
                        .send(io, sig_encoder)
                        .await?;
                        let (raw_len, wire_len) =
                            delta::read_packed_reuse_wire(io, decoder).await?;
                        stats.payload_bytes += wire_len as u64;
                        let out_slab = take_slab(slabs);
                        let (buffered, used_cache) = apply_packed_reuse(
                            batch,
                            prepared,
                            (raw_len, wire_len),
                            decoder,
                            out_slab,
                            budget,
                            whole_digest_for_blocks,
                        )
                        .await?;
                        recycle_slab(slabs, Some(used_cache));
                        Pending::Buffered(buffered)
                    } else if count == 1
                        && !block::packed(size)
                        && (fits_single || size > super::MAX_BYTES)
                    {
                        let file = batch
                            .into_iter()
                            .next()
                            .ok_or(Error::BadRequest("Missing transfer file"))?;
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
                        let mut out_slab = take_slab(slabs);
                        let encoded_len =
                            decoder.read_into(io, size as usize, &mut out_slab).await?;
                        stats.payload_bytes += encoded_len;
                        Pending::Buffered(copy_batch(batch, out_slab))
                    };
                    (pending, count, size)
                }
            };
            if frame::read_json::<String>(io).await? != stream::COMMIT {
                return Err(Error::BadRequest(
                    "Expected transfer commit after source verification",
                )
                .into());
            }
            let following = batches.next();
            let last = following.is_none();
            let commit = Commit {
                budget,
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
                    let publish = commit.publish(caches, stats);
                    tokio::pin!(publish);
                    let pre = prefetched.take();
                    let scan_slab = pre.is_none().then(|| take_slab(slabs));
                    let next_slab = take_slab(slabs);
                    let (mut reader, mut writer) = tokio::io::split(&mut *io);
                    let scan = async {
                        match pre {
                            Some(Ok(pre)) => {
                                stream::scan_while_connected(&mut reader, pre.wait()).await
                            }
                            Some(Err(err)) => Err(err),
                            None => {
                                scan_packed_reuse_sigs(
                                    &mut reader,
                                    &next_batch,
                                    budget,
                                    scan_slab.unwrap_or_default(),
                                    whole_digest_for_blocks.load(Ordering::Relaxed),
                                )
                                .await
                            }
                        }
                    };
                    let (prepared, pending, early_reclaimed) =
                        start_packed_reuse(&mut writer, publish, scan, sig_encoder).await?;

                    // Overlap scanning batch k+2 into whichever 8 MiB slab frees first
                    // (publish(k) or receive(k+1)) without exceeding 3 slabs in flight.
                    let prefetch_state = Mutex::new((
                        batches
                            .peek()
                            .filter(|b| is_packed_reuse(b))
                            .map(Vec::as_slice),
                        None::<Result<PrefetchReuseSigs, TransferError>>,
                    ));
                    let try_prefetch = |slab: Vec<u8>| -> Option<Vec<u8>> {
                        let target = prefetch_state
                            .lock()
                            .unwrap_or_else(|e| e.into_inner())
                            .0
                            .take();
                        if let Some(target) = target {
                            let spawned = PrefetchReuseSigs::spawn(
                                target,
                                budget,
                                slab,
                                whole_digest_for_blocks.load(Ordering::Relaxed),
                            )
                            .map_err(TransferError::from);
                            prefetch_state.lock().unwrap_or_else(|e| e.into_inner()).1 =
                                Some(spawned);
                            None
                        } else {
                            Some(slab)
                        }
                    };
                    let early_unused = early_reclaimed.flatten().and_then(try_prefetch);

                    // A failed payload must not supersede the earlier receipt.
                    let receive = async {
                        let (raw_len, wire_len) =
                            delta::read_packed_reuse_wire(&mut reader, decoder).await?;
                        let (buffered, used_cache) = apply_packed_reuse(
                            next_batch,
                            prepared,
                            (raw_len, wire_len),
                            decoder,
                            next_slab,
                            budget,
                            whole_digest_for_blocks,
                        )
                        .await?;
                        let unused_cache = try_prefetch(used_cache);
                        Ok::<_, TransferError>((buffered, wire_len as u64, unused_cache))
                    };
                    let (late_reclaimed, received) = tokio::try_join!(
                        async {
                            if let Some(publish) = pending {
                                let reclaimed = publish.await?;
                                frame::write_json(&mut writer, &stream::COMMITTED).await?;
                                Ok::<_, TransferError>(reclaimed.and_then(try_prefetch))
                            } else {
                                Ok(None)
                            }
                        },
                        async { Ok::<_, TransferError>(receive.await) }
                    )?;
                    prefetched = prefetch_state
                        .into_inner()
                        .unwrap_or_else(|e| e.into_inner())
                        .1;
                    recycle_slab(slabs, early_unused.or(late_reclaimed));
                    let (batch, wire_len, unused_cache) = received?;
                    recycle_slab(slabs, unused_cache);
                    current = Some(NextBatch::Buffered {
                        batch,
                        count: next_count,
                        size: next_size,
                        wire_len,
                    });
                } else {
                    let mut next_slab =
                        (!next_has_reuse && block::packed(next_size)).then(|| take_slab(slabs));
                    let (mut reader, mut writer) = tokio::io::split(&mut *io);
                    // Receiving a block never authorizes its publication. Finish
                    // and acknowledge this commit even if reading ahead fails.
                    let (reclaimed, received) = tokio::try_join!(
                        async {
                            let reclaimed = commit.publish(caches, stats).await?;
                            frame::write_json(&mut writer, &stream::COMMITTED).await?;
                            Ok::<_, TransferError>(reclaimed)
                        },
                        async {
                            Ok::<_, TransferError>(if let Some(mut slab) = next_slab.take() {
                                Some(
                                    decoder
                                        .read_into(&mut reader, next_size as usize, &mut slab)
                                        .await
                                        .map(|wire_len| (slab, wire_len)),
                                )
                            } else {
                                None
                            })
                        }
                    )?;
                    recycle_slab(slabs, reclaimed);
                    current = Some(match received.transpose()? {
                        Some((slab, wire_len)) => NextBatch::Buffered {
                            batch: copy_batch(next_batch, slab),
                            count: next_count,
                            size: next_size,
                            wire_len,
                        },
                        None => NextBatch::Pending(next_batch),
                    });
                }
            } else {
                let reclaimed = commit.publish(caches, stats).await?;
                recycle_slab(slabs, reclaimed);
            }
        }
        Ok(())
    }
}

enum BufferedOp {
    Write(CopyFile, Range<usize>),
    Touch(CopyFile),
}

impl BufferedOp {
    fn file(&self) -> &CopyFile {
        match self {
            Self::Write(file, _) | Self::Touch(file) => file,
        }
    }
}

struct BufferedBatch {
    slab: Arc<Vec<u8>>,
    ops: Vec<BufferedOp>,
}

enum Pending {
    Single(Box<Upload>, FileAttributes, Option<Arc<DeferredDir>>, bool),
    TouchSingle(Box<CopyFile>, bool),
    Buffered(BufferedBatch),
}

impl Pending {
    fn is_empty(&self) -> bool {
        matches!(self, Self::Buffered(batch) if batch.ops.is_empty())
    }

    fn take_slab(self) -> Option<Vec<u8>> {
        match self {
            Self::Buffered(batch) => Arc::into_inner(batch.slab),
            Self::Single(..) | Self::TouchSingle(..) => None,
        }
    }

    async fn publish(
        self,
        budget: ReuseBudget,
        directory_limit: usize,
        open_dirs: &Arc<AtomicUsize>,
    ) -> files::Result<Option<Vec<u8>>> {
        let (slab, mut remaining) = match self {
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
                return Ok(None);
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
                        basis_no_acl: false,
                    };
                    dest.update_mtime(file.attrs.modified, cancelled)?;
                    if let Some(parent) = deferred_parent {
                        parent.complete_file_op(cancelled, &open)?;
                    }
                    Ok(())
                })
                .await?;
                return Ok(None);
            }
            Self::Buffered(BufferedBatch { slab, ops }) => (slab, VecDeque::from(ops)),
        };
        if remaining.is_empty() {
            return Ok(Arc::into_inner(slab));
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
                writes: Vec<(Destination, FileAttributes, Range<usize>)>,
                touches: Vec<native::TouchFile>,
                completed_parents: Vec<Arc<DeferredDir>>,
                creation_mask: Option<Mode>,
            }

            fn prepare_wave(
                wave: Vec<BufferedOp>,
                open: &AtomicUsize,
                cancelled: &CancellationToken,
            ) -> files::Result<PreparedWave> {
                let mut writes = Vec::new();
                let mut touches = Vec::new();
                let mut completed_parents = Vec::new();
                #[cfg(target_os = "macos")]
                let mut new_mode_union = Mode::empty();
                #[cfg(target_os = "macos")]
                let mut probe_dir: Option<Arc<WriteDirectory>> = None;
                for op in wave {
                    let (file, range) = match op {
                        BufferedOp::Write(file, range) => (file, Some(range)),
                        BufferedOp::Touch(file) => (file, None),
                    };
                    let directory = match file.parent {
                        FileParent::RootParent(directory) => directory,
                        FileParent::Dir(parent) => {
                            let directory = parent.materialize(cancelled, open)?;
                            completed_parents.push(parent);
                            directory
                        }
                    };
                    let dest = Destination {
                        path: file.path,
                        existing: file.existing,
                        directory,
                        basis_no_acl: file.basis_no_acl,
                    };
                    if let Some(range) = range {
                        #[cfg(target_os = "macos")]
                        if dest.existing.is_none() {
                            new_mode_union |= file.attrs.mode;
                            if probe_dir.is_none() {
                                probe_dir = Some(dest.directory.clone());
                            }
                        }
                        writes.push((dest, file.attrs, range));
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
                })
            }

            let write_count = wave
                .iter()
                .filter(|op| matches!(op, BufferedOp::Write(..)))
                .count();
            let workers = if write_count == 0 {
                1
            } else {
                budget.publish_workers(write_count, publications)
            };

            if workers == 1 {
                let open = open_dirs.clone();
                let wave_slab = slab.clone();
                native::run_change(move |cancelled| {
                    let PreparedWave {
                        writes,
                        touches,
                        completed_parents,
                        creation_mask,
                    } = prepare_wave(wave, &open, cancelled)?;
                    for (dest, attrs, range) in writes {
                        let data = wave_slab.get(range).ok_or_else(|| {
                            Error::Internal("Buffered transfer slice out of bounds".into())
                        })?;
                        native::publish_buffered(dest, attrs, data, creation_mask, cancelled)?;
                    }
                    if !touches.is_empty() {
                        native::touch_group(touches.into_iter(), cancelled)?;
                    }
                    for parent in completed_parents {
                        parent.complete_file_op(cancelled, &open)?;
                    }
                    Ok(())
                })
                .await?;
            } else {
                let open = open_dirs.clone();
                let PreparedWave {
                    writes,
                    touches,
                    completed_parents,
                    creation_mask,
                } = native::run_change(move |cancelled| prepare_wave(wave, &open, cancelled))
                    .await?;

                // Partition contiguous same-directory writes into bounded groups so
                // workers operate on disjoint directories (reducing APFS vnode
                // contention and maximizing per-directory publish cache hits) while
                // still splitting large flat directories across all workers.
                let group_cap = writes.len().div_ceil(workers).clamp(1, 32);
                let mut groups: VecDeque<Vec<(Destination, FileAttributes, Range<usize>)>> =
                    VecDeque::new();
                for item in writes {
                    let dir_ptr = Arc::as_ptr(&item.0.directory);
                    if let Some(last) = groups.back_mut()
                        && last.len() < group_cap
                        && last
                            .first()
                            .is_some_and(|first| Arc::as_ptr(&first.0.directory) == dir_ptr)
                    {
                        last.push(item);
                    } else {
                        let mut group = Vec::with_capacity(group_cap.min(8));
                        group.push(item);
                        groups.push_back(group);
                    }
                }
                // Stop assigning work on the first failure and settle active workers.
                let failed = Arc::new(AtomicBool::new(false));
                let queue = Arc::new(Mutex::new(groups));
                let jobs = (0..workers).map(|_| {
                    let queue = queue.clone();
                    let failed = failed.clone();
                    let slab = slab.clone();
                    native::run_change(move |cancelled| {
                        loop {
                            if failed.load(Ordering::Acquire) {
                                return Ok(());
                            }
                            let next = queue
                                .lock()
                                .unwrap_or_else(|err| err.into_inner())
                                .pop_front();
                            let Some(group) = next else {
                                return Ok(());
                            };
                            for (dest, attrs, range) in group {
                                if failed.load(Ordering::Acquire) {
                                    return Ok(());
                                }
                                let data = slab.get(range).ok_or_else(|| {
                                    Error::Internal("Buffered transfer slice out of bounds".into())
                                })?;
                                if let Err(error) = native::publish_buffered(
                                    dest,
                                    attrs,
                                    data,
                                    creation_mask,
                                    cancelled,
                                ) {
                                    failed.store(true, Ordering::Release);
                                    queue.lock().unwrap_or_else(|err| err.into_inner()).clear();
                                    return Err(error);
                                }
                            }
                        }
                    })
                });
                join_all(jobs)
                    .await
                    .into_iter()
                    .collect::<files::Result<()>>()?;

                if !touches.is_empty() || !completed_parents.is_empty() {
                    let open = open_dirs.clone();
                    native::run_change(move |cancelled| {
                        if !touches.is_empty() {
                            native::touch_group(touches.into_iter(), cancelled)?;
                        }
                        for parent in completed_parents {
                            parent.complete_file_op(cancelled, &open)?;
                        }
                        Ok(())
                    })
                    .await?;
                }
            }
        }
        drop(lease);
        Ok(Arc::into_inner(slab))
    }
}

struct Commit {
    budget: ReuseBudget,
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
    async fn publish(
        self,
        caches: Option<&super::Caches>,
        stats: &mut Stats,
    ) -> files::Result<Option<Vec<u8>>> {
        let skipped_count = self.skipped.len() as u64;
        stats.skipped += skipped_count;
        stats.files += skipped_count;
        if self.early_finish_dirs.is_empty() && self.pending.is_empty() {
            let reclaimed = self.pending.take_slab();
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
            return Ok(reclaimed);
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
        let reclaimed = self
            .pending
            .publish(self.budget, self.directory_limit, &self.open_dirs)
            .await?;
        if self.skipped_links.is_empty()
            && self.tail_links.is_empty()
            && self.tail_dirs.is_empty()
            && self.unchanged_dirs.is_empty()
        {
            if let Some(caches) = caches {
                caches.invalidate_async().await;
            }
        } else {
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
        }
        stats.batches += 1;
        Ok(reclaimed)
    }
}

async fn receive(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    root: Target,
    caches: Option<&super::Caches>,
    directory_limit: usize,
) -> Result<Stats, TransferError> {
    let mut receiver = Receiver {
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
    };
    let mut stats = Stats::default();
    let mut scratch = ReceiveScratch::default();
    let mut manifest_decoder = ManifestDecoder::new()?;
    loop {
        for entry in &mut receiver.stack {
            entry.skip_dir_idx = None;
        }
        let mut prepared = Prepared {
            prev_stack: receiver
                .stack
                .iter()
                .map(|entry| entry.dir.clone())
                .collect(),
            ..Default::default()
        };
        let mut depth = receiver.stack.len();
        let frames = manifest_decoder.window(io, &mut depth).await?;
        stats.manifest_frames += frames.len() as u64;
        let open = open_dirs.clone();
        let prepare_lease = FD_POOL
            .acquire_prepare(open_dirs.load(Ordering::Acquire), directory_limit)
            .await;
        let prepare_limit = prepare_lease.dir_limit;
        (receiver, prepared) = native::run_change(move |cancelled| {
            for frame in frames {
                receiver.prepare(frame, &mut prepared, &open, prepare_limit, cancelled)?;
            }
            receiver.verify_open_locations()?;
            receiver.release_scan_handles();
            Ok((receiver, prepared))
        })
        .await?;
        drop(prepare_lease);
        stats.manifest_windows += 1;
        let stack_dirs: Vec<Arc<DeferredDir>> = receiver
            .stack
            .iter()
            .map(|entry| entry.dir.clone())
            .collect();
        prepared
            .transfer(io, &ctx, &mut stats, &stack_dirs, &mut scratch)
            .await?;
        if receiver.stack.is_empty() {
            stream::final_receipt(io).await;
            return Ok(stats);
        }
        frame::write_json(io, &stream::COMMITTED).await?;
    }
}

pub(super) async fn run(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    root: Target,
    caches: Option<&super::Caches>,
    directory_limit: usize,
) -> Result<Stats, TransferError> {
    let result = receive(&mut io, root, caches, directory_limit).await;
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

    #[tokio::test]
    async fn packed_reuse_acknowledges_publication_before_a_slow_scan_finishes() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("next");
        let data = b"basis";
        fs::write(&path, data).unwrap();
        let old = statat(CWD, &path, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let (mut peer, mut writer) = tokio::io::duplex(64);
        let started = tokio::sync::Notify::new();
        let resume = tokio::sync::Notify::new();
        let publish = async {
            started.notified().await;
            Ok(())
        };
        tokio::pin!(publish);
        let scan = async {
            started.notify_one();
            resume.notified().await;
            let specs = vec![BasisSpec {
                path,
                dir: None,
                old,
                source_size: data.len() as u64,
            }];
            Ok(prepare_packed_reuse_sigs(specs, ReuseBudget(1), Vec::new(), true).await?)
        };
        let sender = async {
            assert_eq!(
                frame::read_json::<String>(&mut peer).await.unwrap(),
                stream::COMMITTED
            );
            resume.notify_one();
            let raw = delta::read_signature_frame(&mut peer, &mut None)
                .await
                .unwrap();
            let sig = delta::Signature::decode_from(&mut raw.as_slice()).unwrap();
            assert!(sig.matches_whole(data.len() as u64, &delta::digest_bytes(data)));
        };
        let (result, ()) = tokio::time::timeout(std::time::Duration::from_secs(3), async {
            let mut encoder = delta::SignatureEncoder::default();
            tokio::join!(
                start_packed_reuse(&mut writer, publish, scan, &mut encoder),
                sender
            )
        })
        .await
        .expect("the receipt must not depend on the next signature");
        assert!(result.unwrap().1.is_none());
    }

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

    #[tokio::test]
    async fn parallel_signatures_cache_uneven_files_after_a_serial_batch() {
        let tmp = tempfile::tempdir().unwrap();
        let cap = block::MAX_BYTES as usize;
        let mut specs = Vec::new();
        // Both bases fit together, but the larger one exceeds half the cache.
        for (i, len) in [3 * cap / 4, cap / 4].into_iter().enumerate() {
            let path = tmp.path().join(format!("f{i}"));
            fs::write(&path, vec![i as u8; len]).unwrap();
            let stat = statat(CWD, &path, AtFlags::SYMLINK_NOFOLLOW).unwrap();
            specs.push(BasisSpec {
                path,
                dir: None,
                old: stat,
                source_size: len as u64,
            });
        }
        let serial = prepare_packed_reuse_sigs(specs.clone(), ReuseBudget(1), Vec::new(), true)
            .await
            .unwrap();
        let mut cache = serial.basis_cache;
        cache.fill(0xff);
        let prepared = prepare_packed_reuse_sigs(specs, ReuseBudget(2), cache, true)
            .await
            .unwrap();
        assert_eq!(prepared.raw_sigs, serial.raw_sigs);
        let split = 3 * cap / 4;
        assert_eq!(prepared.basis_ranges, [Some(0..split), Some(split..cap)]);
        assert_eq!(prepared.basis_cache.capacity(), cap);
        let (first, second) = prepared.basis_cache.split_at(split);
        assert!(first.iter().all(|&b| b == 0));
        assert!(second.iter().all(|&b| b == 1));
    }

    #[tokio::test]
    async fn unreadable_basis_leaves_cache_space_for_a_later_file() {
        use std::os::unix::fs::PermissionsExt;

        let tmp = tempfile::tempdir().unwrap();
        let first = tmp.path().join("first");
        let second = tmp.path().join("second");
        let cap = block::MAX_BYTES as usize;
        fs::File::create(&first)
            .unwrap()
            .set_len(block::MAX_BYTES)
            .unwrap();
        // Group read permits a reuse request, but the owner only has write access.
        fs::set_permissions(&first, fs::Permissions::from_mode(0o240)).unwrap();
        let bytes = vec![9; 7 * cap / 8];
        fs::write(&second, &bytes).unwrap();
        let old = statat(CWD, &first, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let next = statat(CWD, &second, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let source = Stamp {
            size: block::MAX_BYTES / 8,
            ..Stamp::from(&old)
        };
        assert_eq!(
            Plan::for_file(source, Some(ExistingFile::from(&old))),
            Plan::Reuse
        );
        let readable = fs::File::open(&first).is_ok();
        let specs = vec![
            BasisSpec {
                path: first,
                dir: None,
                old,
                source_size: source.size,
            },
            BasisSpec {
                path: second,
                dir: None,
                old: next,
                source_size: bytes.len() as u64,
            },
        ];
        for workers in [1, 2] {
            let prepared =
                prepare_packed_reuse_sigs(specs.clone(), ReuseBudget(workers), Vec::new(), true)
                    .await
                    .unwrap();
            if readable {
                // A privileged process can still read and cache the first file.
                assert_eq!(prepared.basis_ranges, [Some(0..cap), None]);
            } else {
                assert_eq!(prepared.basis_ranges, [None, Some(0..bytes.len())]);
                assert_eq!(prepared.basis_cache.len(), bytes.len());
                assert!(prepared.basis_cache.iter().all(|&b| b == 9));
            }
        }
    }

    #[tokio::test]
    async fn signature_cache_skips_overflow_and_keeps_space_for_the_tail() {
        let tmp = tempfile::tempdir().unwrap();
        let file_size = 512 * 1024usize;
        let mut specs = Vec::new();
        let sizes = std::iter::repeat_n(file_size, 15).chain([file_size + 1, file_size / 2]);
        for (i, len) in sizes.enumerate() {
            let path = tmp.path().join(format!("f{i:02}.bin"));
            fs::write(&path, vec![i as u8; len]).unwrap();
            let st = statat(CWD, &path, AtFlags::SYMLINK_NOFOLLOW).unwrap();
            specs.push(BasisSpec {
                path,
                dir: None,
                old: st,
                source_size: len as u64,
            });
        }

        // Doubling this previous batch's buffer would exceed the 8 MiB cap.
        let seeded = Vec::with_capacity(4_500_000);
        let prepared = prepare_packed_reuse_sigs(specs.clone(), ReuseBudget(4), seeded, true)
            .await
            .unwrap();
        let start = 15 * file_size;
        let end = start + file_size / 2;
        assert_eq!(prepared.basis_ranges[15], None);
        assert_eq!(prepared.basis_ranges[16], Some(start..end));
        assert_eq!(prepared.basis_cache.len(), end);
        assert!(prepared.basis_cache.capacity() <= block::MAX_BYTES as usize);
        assert!(prepared.basis_cache[..file_size].iter().all(|&b| b == 0));
        assert!(prepared.basis_cache[start..].iter().all(|&b| b == 16));

        // A shorter serial batch must use only its own freshly read ranges.
        let reused = prepare_packed_reuse_sigs(
            specs[4..6].to_vec(),
            ReuseBudget(1),
            prepared.basis_cache,
            true,
        )
        .await
        .unwrap();
        assert_eq!(reused.basis_cache.len(), end);
        for (i, range) in reused.basis_ranges.into_iter().enumerate() {
            let bytes = &reused.basis_cache[range.unwrap()];
            assert_eq!(bytes, vec![(i + 4) as u8; file_size]);
            assert!(reused.sigs[i].matches_whole(file_size as u64, &delta::digest_bytes(bytes)));
        }
    }

    #[tokio::test]
    async fn reused_output_slab_publishes_exact_ranges_without_stale_tail_leakage() {
        let tmp = tempfile::tempdir().unwrap();
        let root_wd = WriteDirectory::pin(&tmp.path().join("placeholder")).unwrap();
        let mut slabs = Vec::new();
        // Seed a reused slab filled with 0xAA sentinel bytes (simulating a larger prior batch).
        recycle_slab(&mut slabs, Some(vec![0xAA; 64 * 1024]));
        assert_eq!(slabs.len(), 1);
        let orig_ptr = slabs[0].as_ptr();
        let orig_cap = slabs[0].capacity();

        // Publish a much smaller mixed batch (literal + 0-byte file) into the reused slab.
        let file_a = tmp.path().join("a.bin");
        let file_empty = tmp.path().join("empty.bin");
        let file_b = tmp.path().join("b.bin");
        let payload_a = b"alpha-content";
        let payload_b = b"beta-12345";
        let combined = [payload_a.as_slice(), payload_b.as_slice()].concat();

        let (mut sender, mut receiver) = tokio::io::duplex(4096);
        let write = async {
            use tokio::io::AsyncWriteExt;
            sender.write_all(&combined).await.unwrap();
        };
        let mut decoder = block::Decoder::default();
        let mut out_slab = take_slab(&mut slabs);
        let ((), _) = tokio::join!(write, async {
            decoder
                .read_into(&mut receiver, combined.len(), &mut out_slab)
                .await
                .unwrap()
        });
        assert_eq!(out_slab.as_ptr(), orig_ptr);
        assert_eq!(out_slab.capacity(), orig_cap);

        let batch = copy_batch(
            vec![
                CopyFile {
                    path: file_a.clone(),
                    parent: FileParent::RootParent(root_wd.clone()),
                    existing: None,
                    attrs: attrs(),
                    size: payload_a.len() as u64,
                    reuse: false,
                    basis_no_acl: false,
                },
                CopyFile {
                    path: file_empty.clone(),
                    parent: FileParent::RootParent(root_wd.clone()),
                    existing: None,
                    attrs: attrs(),
                    size: 0,
                    reuse: false,
                    basis_no_acl: false,
                },
                CopyFile {
                    path: file_b.clone(),
                    parent: FileParent::RootParent(root_wd),
                    existing: None,
                    attrs: attrs(),
                    size: payload_b.len() as u64,
                    reuse: false,
                    basis_no_acl: false,
                },
            ],
            out_slab,
        );
        let open_dirs = Arc::new(AtomicUsize::new(0));
        let reclaimed = Pending::Buffered(batch)
            .publish(ReuseBudget(2), 16, &open_dirs)
            .await
            .unwrap()
            .expect("slab must be reclaimed after all publish workers join");
        assert_eq!(reclaimed.as_ptr(), orig_ptr);
        assert_eq!(reclaimed.capacity(), orig_cap);
        assert_eq!(fs::read(&file_a).unwrap(), payload_a);
        assert_eq!(fs::read(&file_empty).unwrap(), b"");
        assert_eq!(fs::read(&file_b).unwrap(), payload_b);
    }

    #[tokio::test]
    async fn apply_packed_reuse_in_place_handles_mixed_entries_and_recycles_slab() {
        let tmp = tempfile::tempdir().unwrap();
        let root_wd = WriteDirectory::pin(&tmp.path().join("placeholder")).unwrap();

        let mk_data = |seed: u8, len: usize| -> Vec<u8> {
            (0..len)
                .map(|i| seed.wrapping_add((i.wrapping_mul(31) ^ (i >> 5)) as u8))
                .collect()
        };

        // 1. Touch (unchanged >= 4 KiB, single link)
        let f_touch = tmp.path().join("01-touch.bin");
        let d_touch = mk_data(1, 16 * 1024);
        fs::write(&f_touch, &d_touch).unwrap();

        // 2. In-place Delta (>= 4 KiB, 2 bytes flipped)
        let f_inplace = tmp.path().join("02-inplace.bin");
        let d_inplace_old = mk_data(2, 64 * 1024);
        let mut d_inplace_new = d_inplace_old.clone();
        d_inplace_new[0] ^= 1;
        d_inplace_new[32 * 1024] ^= 2;
        fs::write(&f_inplace, &d_inplace_old).unwrap();

        // 3. Small < 4 KiB Literal (not cached in basis_cache)
        let f_small = tmp.path().join("03-small.bin");
        let d_small_old = mk_data(3, 512);
        let mut d_small_new = d_small_old.clone();
        d_small_new[10] ^= 0xFF;
        fs::write(&f_small, &d_small_old).unwrap();

        // 4. Hardlink unchanged (st_nlink > 1 -> kept in-place in basis_cache)
        let f_hard = tmp.path().join("04-hard.bin");
        let f_hard_alias = tmp.path().join("04-hard-alias.bin");
        let d_hard = mk_data(4, 12 * 1024);
        fs::write(&f_hard, &d_hard).unwrap();
        fs::hard_link(&f_hard, &f_hard_alias).unwrap();

        // 5. Shifted Delta (prefix inserted -> reads basis_cache slice, writes to tail_buf)
        let f_shifted = tmp.path().join("05-shifted.bin");
        let d_shifted_old = mk_data(5, 32 * 1024);
        let mut d_shifted_new = Vec::with_capacity(d_shifted_old.len() + 19);
        d_shifted_new.extend_from_slice(b"inserted-header-19!");
        d_shifted_new.extend_from_slice(&d_shifted_old);
        fs::write(&f_shifted, &d_shifted_old).unwrap();

        for (workers, prealloc) in [(1usize, 0usize), (2, 0), (1, 256 * 1024), (2, 256 * 1024)] {
            // Restore old files on each iteration.
            fs::write(&f_touch, &d_touch).unwrap();
            fs::write(&f_inplace, &d_inplace_old).unwrap();
            fs::write(&f_small, &d_small_old).unwrap();
            let _ = fs::remove_file(&f_hard_alias);
            fs::write(&f_hard, &d_hard).unwrap();
            fs::hard_link(&f_hard, &f_hard_alias).unwrap();
            fs::write(&f_shifted, &d_shifted_old).unwrap();

            let files: Vec<(PathBuf, Vec<u8>)> = vec![
                (f_touch.clone(), d_touch.clone()),
                (f_inplace.clone(), d_inplace_new.clone()),
                (f_small.clone(), d_small_new.clone()),
                (f_hard.clone(), d_hard.clone()),
                (f_shifted.clone(), d_shifted_new.clone()),
            ];
            let mut batch = Vec::new();
            let mut specs = Vec::new();
            for (path, src) in &files {
                let st = statat(CWD, path, AtFlags::SYMLINK_NOFOLLOW).unwrap();
                specs.push(BasisSpec {
                    path: path.clone(),
                    dir: Some(root_wd.clone()),
                    old: st,
                    source_size: src.len() as u64,
                });
                batch.push(CopyFile {
                    path: path.clone(),
                    parent: FileParent::RootParent(root_wd.clone()),
                    existing: Some(st),
                    attrs: attrs(),
                    size: src.len() as u64,
                    reuse: true,
                    basis_no_acl: false,
                });
            }

            let prepared = prepare_packed_reuse_sigs(
                specs,
                ReuseBudget(workers),
                Vec::with_capacity(prealloc),
                true,
            )
            .await
            .unwrap();
            let basis_ptr = prepared.basis_cache.as_ptr();
            let mut raw = Vec::new();
            let mut delta_scratch = delta::DeltaScratch::default();
            for ((_, src), sig) in files.iter().zip(prepared.sigs.clone()) {
                delta::encode_packed(src, sig, None, &mut delta_scratch, &mut raw).unwrap();
            }

            let out_slab = Vec::with_capacity(256 * 1024);
            let out_ptr = out_slab.as_ptr();
            let mut wire = Vec::new();
            wire.extend_from_slice(&(raw.len() as u32).to_be_bytes());
            wire.extend_from_slice(&(raw.len() as u32).to_be_bytes());
            wire.extend_from_slice(&raw);

            let (mut tx, mut rx) = tokio::io::duplex(wire.len() + 64);
            let write = async {
                use tokio::io::AsyncWriteExt;
                tx.write_all(&wire).await.unwrap();
            };
            let mut decoder = block::Decoder::default();
            let ((), (raw_len, wire_len)) = tokio::join!(write, async {
                delta::read_packed_reuse_wire(&mut rx, &mut decoder)
                    .await
                    .unwrap()
            });
            let whole_digest_for_blocks = AtomicBool::new(true);
            let (buffered, returned_slab) = apply_packed_reuse(
                batch,
                prepared,
                (raw_len, wire_len),
                &mut decoder,
                out_slab,
                ReuseBudget(workers),
                &whole_digest_for_blocks,
            )
            .await
            .unwrap();

            // In-place path promotes basis_cache (preserving ptr when pre-sized) and returns out_slab.
            if prealloc > 0 {
                assert_eq!(buffered.slab.as_ptr(), basis_ptr);
            }
            assert!(buffered.slab.capacity() <= block::MAX_BYTES as usize);
            assert_eq!(returned_slab.as_ptr(), out_ptr);

            let open_dirs = Arc::new(AtomicUsize::new(0));
            Pending::Buffered(buffered)
                .publish(ReuseBudget(workers), 16, &open_dirs)
                .await
                .unwrap();

            assert_eq!(fs::read(&f_touch).unwrap(), d_touch);
            assert_eq!(fs::read(&f_inplace).unwrap(), d_inplace_new);
            assert_eq!(fs::read(&f_small).unwrap(), d_small_new);
            assert_eq!(fs::read(&f_hard).unwrap(), d_hard);
            assert_eq!(fs::read(&f_shifted).unwrap(), d_shifted_new);
        }
    }

    #[tokio::test]
    async fn apply_packed_reuse_falls_back_to_out_slab_when_tail_would_exceed_cap() {
        let tmp = tempfile::tempdir().unwrap();
        let root_wd = WriteDirectory::pin(&tmp.path().join("placeholder")).unwrap();

        // Two 3.5 MiB files: file 0 is in-place, file 1 is shifted.
        // basis_used (7 MiB) + tail_bytes (3.5 MiB) > 8 MiB -> must fall back to out_slab.
        let len = 3 * 1024 * 1024 + 512 * 1024;
        let f0 = tmp.path().join("f0.bin");
        let f1 = tmp.path().join("f1.bin");
        let old0: Vec<u8> = (0..len).map(|i| (i % 251) as u8).collect();
        let mut new0 = old0.clone();
        new0[0] ^= 1;
        let old1: Vec<u8> = (0..len).map(|i| ((i * 7) % 251) as u8).collect();
        let mut new1 = Vec::with_capacity(len);
        new1.extend_from_slice(b"shift!");
        new1.extend_from_slice(&old1[..len - 6]);
        fs::write(&f0, &old0).unwrap();
        fs::write(&f1, &old1).unwrap();

        let st0 = statat(CWD, &f0, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let st1 = statat(CWD, &f1, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let specs = vec![
            BasisSpec {
                path: f0.clone(),
                dir: Some(root_wd.clone()),
                old: st0,
                source_size: new0.len() as u64,
            },
            BasisSpec {
                path: f1.clone(),
                dir: Some(root_wd.clone()),
                old: st1,
                source_size: new1.len() as u64,
            },
        ];
        let batch = vec![
            CopyFile {
                path: f0.clone(),
                parent: FileParent::RootParent(root_wd.clone()),
                existing: Some(st0),
                attrs: attrs(),
                size: new0.len() as u64,
                reuse: true,
                basis_no_acl: false,
            },
            CopyFile {
                path: f1.clone(),
                parent: FileParent::RootParent(root_wd),
                existing: Some(st1),
                attrs: attrs(),
                size: new1.len() as u64,
                reuse: true,
                basis_no_acl: false,
            },
        ];

        let prepared = prepare_packed_reuse_sigs(specs, ReuseBudget(2), Vec::new(), true)
            .await
            .unwrap();
        let basis_ptr = prepared.basis_cache.as_ptr();
        let mut raw = Vec::new();
        let mut delta_scratch = delta::DeltaScratch::default();
        delta::encode_packed(
            &new0,
            prepared.sigs[0].clone(),
            None,
            &mut delta_scratch,
            &mut raw,
        )
        .unwrap();
        delta::encode_packed(
            &new1,
            prepared.sigs[1].clone(),
            None,
            &mut delta_scratch,
            &mut raw,
        )
        .unwrap();

        let out_slab = Vec::with_capacity(block::MAX_BYTES as usize);
        let out_ptr = out_slab.as_ptr();
        let mut wire = Vec::new();
        wire.extend_from_slice(&(raw.len() as u32).to_be_bytes());
        wire.extend_from_slice(&(raw.len() as u32).to_be_bytes());
        wire.extend_from_slice(&raw);
        let (mut tx, mut rx) = tokio::io::duplex(wire.len() + 64);
        let write = async {
            use tokio::io::AsyncWriteExt;
            tx.write_all(&wire).await.unwrap();
        };
        let mut decoder = block::Decoder::default();
        let ((), (raw_len, wire_len)) = tokio::join!(write, async {
            delta::read_packed_reuse_wire(&mut rx, &mut decoder)
                .await
                .unwrap()
        });
        let whole_digest_for_blocks = AtomicBool::new(true);
        let (buffered, returned_slab) = apply_packed_reuse(
            batch,
            prepared,
            (raw_len, wire_len),
            &mut decoder,
            out_slab,
            ReuseBudget(2),
            &whole_digest_for_blocks,
        )
        .await
        .unwrap();

        // Fallback path uses out_slab and returns basis_cache.
        assert_eq!(buffered.slab.as_ptr(), out_ptr);
        assert_eq!(returned_slab.as_ptr(), basis_ptr);

        let open_dirs = Arc::new(AtomicUsize::new(0));
        Pending::Buffered(buffered)
            .publish(ReuseBudget(2), 16, &open_dirs)
            .await
            .unwrap();
        assert_eq!(fs::read(&f0).unwrap(), new0);
        assert_eq!(fs::read(&f1).unwrap(), new1);
    }

    #[tokio::test]
    async fn prefetched_scan_failure_preserves_prior_commit_receipt() {
        let tmp = tempfile::tempdir().unwrap();
        let root_wd = WriteDirectory::pin(&tmp.path().join("placeholder")).unwrap();
        let missing = tmp.path().join("vanished.bin");
        fs::write(&missing, b"initial").unwrap();
        let old = statat(CWD, &missing, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        // Remove the basis before pre-scanning so PrefetchReuseSigs fails with NotFound.
        fs::remove_file(&missing).unwrap();

        let batch = vec![CopyFile {
            path: missing,
            parent: FileParent::RootParent(root_wd),
            existing: Some(old),
            attrs: attrs(),
            size: 7,
            reuse: true,
            basis_no_acl: false,
        }];
        let pre = PrefetchReuseSigs::spawn(&batch, ReuseBudget(2), Vec::new(), true).unwrap();

        let (mut peer, mut writer) = tokio::io::duplex(256);
        let scan_failed = tokio::sync::Notify::new();
        let published = AtomicBool::new(false);
        // Gate publication on the prefetched scan failing first so start_packed_reuse
        // exercises the scan-error-before-publish arm rather than biased publish-first.
        let publish = async {
            scan_failed.notified().await;
            published.store(true, Ordering::Release);
            Ok(())
        };
        tokio::pin!(publish);
        let scan = async {
            let res = pre.wait().await;
            scan_failed.notify_one();
            res
        };
        let mut encoder = delta::SignatureEncoder::default();

        let (res, receipt) = tokio::join!(
            start_packed_reuse(&mut writer, publish, scan, &mut encoder),
            frame::read_json::<String>(&mut peer),
        );
        assert!(published.load(Ordering::Acquire));
        assert_eq!(receipt.unwrap(), stream::COMMITTED);
        assert!(matches!(
            res,
            Err(TransferError::Rejected(ref msg)) if msg.contains("not_found")
        ));
    }

    #[tokio::test]
    async fn adaptive_whole_digest_toggles_off_on_modified_and_recovers_via_identity_touch() {
        let tmp = tempfile::tempdir().unwrap();
        let root_wd = WriteDirectory::pin(&tmp.path().join("placeholder")).unwrap();
        let whole_digest = AtomicBool::new(true);

        // Batch 0: modified Blocks file flips whole_digest_for_blocks -> false.
        let f0 = tmp.path().join("f0.bin");
        let old0: Vec<u8> = (0..16 * 1024).map(|i| (i % 251) as u8).collect();
        let mut new0 = old0.clone();
        new0[0] ^= 0x55;
        fs::write(&f0, &old0).unwrap();
        let st0 = statat(CWD, &f0, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let prep0 = prepare_packed_reuse_sigs(
            vec![BasisSpec {
                path: f0.clone(),
                dir: Some(root_wd.clone()),
                old: st0,
                source_size: new0.len() as u64,
            }],
            ReuseBudget(1),
            Vec::new(),
            whole_digest.load(Ordering::Relaxed),
        )
        .await
        .unwrap();
        assert!(prep0.sigs[0].whole_digest().is_some());
        let mut raw0 = Vec::new();
        let mut ds = delta::DeltaScratch::default();
        delta::encode_packed(&new0, prep0.sigs[0].clone(), None, &mut ds, &mut raw0).unwrap();
        let mut wire0 = Vec::new();
        wire0.extend_from_slice(&(raw0.len() as u32).to_be_bytes());
        wire0.extend_from_slice(&(raw0.len() as u32).to_be_bytes());
        wire0.extend_from_slice(&raw0);
        let (mut tx, mut rx) = tokio::io::duplex(wire0.len() + 64);
        let mut dec = block::Decoder::default();
        let (_, (rl, wl)) = tokio::join!(
            async {
                use tokio::io::AsyncWriteExt;
                tx.write_all(&wire0).await.unwrap();
            },
            async {
                delta::read_packed_reuse_wire(&mut rx, &mut dec)
                    .await
                    .unwrap()
            }
        );
        let _ = apply_packed_reuse(
            vec![CopyFile {
                path: f0,
                parent: FileParent::RootParent(root_wd.clone()),
                existing: Some(st0),
                attrs: attrs(),
                size: new0.len() as u64,
                reuse: true,
                basis_no_acl: false,
            }],
            prep0,
            (rl, wl),
            &mut dec,
            Vec::new(),
            ReuseBudget(1),
            &whole_digest,
        )
        .await
        .unwrap();
        assert!(!whole_digest.load(Ordering::Relaxed));

        // Batch 1 (whole_digest_for_blocks == false):
        // - f_same (nlink == 1, cached): identity delta -> Verified IdentityTouch -> BufferedOp::Touch
        // - f_hard (nlink == 2, cached): identity delta -> BufferedOp::Write (breaks hardlink)
        // And whole_digest_for_blocks flips back to true!
        let f_same = tmp.path().join("same.bin");
        let f_hard = tmp.path().join("hard.bin");
        let f_hard_peer = tmp.path().join("hard_peer.bin");
        let d_same: Vec<u8> = (0..16 * 1024).map(|i| ((i * 3) % 251) as u8).collect();
        let d_hard: Vec<u8> = (0..16 * 1024).map(|i| ((i * 5) % 251) as u8).collect();
        fs::write(&f_same, &d_same).unwrap();
        fs::write(&f_hard, &d_hard).unwrap();
        fs::hard_link(&f_hard, &f_hard_peer).unwrap();
        let st_same = statat(CWD, &f_same, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let st_hard = statat(CWD, &f_hard, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let prep1 = prepare_packed_reuse_sigs(
            vec![
                BasisSpec {
                    path: f_same.clone(),
                    dir: Some(root_wd.clone()),
                    old: st_same,
                    source_size: d_same.len() as u64,
                },
                BasisSpec {
                    path: f_hard.clone(),
                    dir: Some(root_wd.clone()),
                    old: st_hard,
                    source_size: d_hard.len() as u64,
                },
            ],
            ReuseBudget(2),
            Vec::new(),
            whole_digest.load(Ordering::Relaxed),
        )
        .await
        .unwrap();
        assert!(prep1.sigs[0].whole_digest().is_none());
        assert!(prep1.sigs[1].whole_digest().is_none());
        let mut raw1 = Vec::new();
        delta::encode_packed(&d_same, prep1.sigs[0].clone(), None, &mut ds, &mut raw1).unwrap();
        delta::encode_packed(&d_hard, prep1.sigs[1].clone(), None, &mut ds, &mut raw1).unwrap();
        let mut wire1 = Vec::new();
        wire1.extend_from_slice(&(raw1.len() as u32).to_be_bytes());
        wire1.extend_from_slice(&(raw1.len() as u32).to_be_bytes());
        wire1.extend_from_slice(&raw1);
        let (mut tx, mut rx) = tokio::io::duplex(wire1.len() + 64);
        let (_, (rl, wl)) = tokio::join!(
            async {
                use tokio::io::AsyncWriteExt;
                tx.write_all(&wire1).await.unwrap();
            },
            async {
                delta::read_packed_reuse_wire(&mut rx, &mut dec)
                    .await
                    .unwrap()
            }
        );
        let (buffered1, _) = apply_packed_reuse(
            vec![
                CopyFile {
                    path: f_same.clone(),
                    parent: FileParent::RootParent(root_wd.clone()),
                    existing: Some(st_same),
                    attrs: attrs(),
                    size: d_same.len() as u64,
                    reuse: true,
                    basis_no_acl: false,
                },
                CopyFile {
                    path: f_hard.clone(),
                    parent: FileParent::RootParent(root_wd.clone()),
                    existing: Some(st_hard),
                    attrs: attrs(),
                    size: d_hard.len() as u64,
                    reuse: true,
                    basis_no_acl: false,
                },
            ],
            prep1,
            (rl, wl),
            &mut dec,
            Vec::new(),
            ReuseBudget(2),
            &whole_digest,
        )
        .await
        .unwrap();
        assert!(whole_digest.load(Ordering::Relaxed));
        assert!(matches!(buffered1.ops[0], BufferedOp::Touch(_)));
        assert!(matches!(buffered1.ops[1], BufferedOp::Write(_, _)));

        let open_dirs = Arc::new(AtomicUsize::new(0));
        Pending::Buffered(buffered1)
            .publish(ReuseBudget(2), 16, &open_dirs)
            .await
            .unwrap();
        // Same-file touch kept inode; hardlink write broke link to a new inode.
        assert_eq!(fs::metadata(&f_same).unwrap().ino(), st_same.st_ino);
        assert_ne!(fs::metadata(&f_hard).unwrap().ino(), st_hard.st_ino);

        // Uncached identity delta (`basis_ranges: [None]`) still verifies full BLAKE3 from disk
        // and emits `BufferedOp::Touch` (preserving inode) while rejecting tampered digests.
        let st_uncached = statat(CWD, &f_same, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let mut prep_uncached = prepare_packed_reuse_sigs(
            vec![BasisSpec {
                path: f_same.clone(),
                dir: Some(root_wd.clone()),
                old: st_uncached,
                source_size: d_same.len() as u64,
            }],
            ReuseBudget(1),
            Vec::new(),
            false,
        )
        .await
        .unwrap();
        prep_uncached.basis_ranges[0] = None;
        let mut raw_uncached = Vec::new();
        delta::encode_packed(
            &d_same,
            prep_uncached.sigs[0].clone(),
            None,
            &mut ds,
            &mut raw_uncached,
        )
        .unwrap();
        let mut wire_uncached = Vec::new();
        wire_uncached.extend_from_slice(&(raw_uncached.len() as u32).to_be_bytes());
        wire_uncached.extend_from_slice(&(raw_uncached.len() as u32).to_be_bytes());
        wire_uncached.extend_from_slice(&raw_uncached);
        let (mut tx, mut rx) = tokio::io::duplex(wire_uncached.len() + 64);
        let (_, (rl, wl)) = tokio::join!(
            async {
                use tokio::io::AsyncWriteExt;
                tx.write_all(&wire_uncached).await.unwrap();
            },
            async {
                delta::read_packed_reuse_wire(&mut rx, &mut dec)
                    .await
                    .unwrap()
            }
        );
        let (buffered_uncached, _) = apply_packed_reuse(
            vec![CopyFile {
                path: f_same.clone(),
                parent: FileParent::RootParent(root_wd.clone()),
                existing: Some(st_uncached),
                attrs: attrs(),
                size: d_same.len() as u64,
                reuse: true,
                basis_no_acl: false,
            }],
            prep_uncached,
            (rl, wl),
            &mut dec,
            Vec::new(),
            ReuseBudget(1),
            &AtomicBool::new(false),
        )
        .await
        .unwrap();
        assert!(matches!(buffered_uncached.ops[0], BufferedOp::Touch(_)));

        // Tampered digest on an identity delta must fail with digest mismatch.
        let st_same2 = statat(CWD, &f_same, AtFlags::SYMLINK_NOFOLLOW).unwrap();
        let prep_bad = prepare_packed_reuse_sigs(
            vec![BasisSpec {
                path: f_same.clone(),
                dir: Some(root_wd.clone()),
                old: st_same2,
                source_size: d_same.len() as u64,
            }],
            ReuseBudget(1),
            Vec::new(),
            false,
        )
        .await
        .unwrap();
        for uncached in [false, true] {
            let prep_case = PreparedReuseSigs {
                sigs: prep_bad.sigs.clone(),
                raw_sigs: Vec::new(),
                basis_cache: if uncached {
                    Vec::new()
                } else {
                    prep_bad.basis_cache.clone()
                },
                basis_ranges: if uncached {
                    vec![None]
                } else {
                    prep_bad.basis_ranges.clone()
                },
                basis_no_acl: prep_bad.basis_no_acl.clone(),
            };
            let mut raw_bad = Vec::new();
            delta::encode_packed(
                &d_same,
                prep_case.sigs[0].clone(),
                None,
                &mut ds,
                &mut raw_bad,
            )
            .unwrap();
            let last = raw_bad.len() - 1;
            raw_bad[last] ^= 0xff;
            let mut wire_bad = Vec::new();
            wire_bad.extend_from_slice(&(raw_bad.len() as u32).to_be_bytes());
            wire_bad.extend_from_slice(&(raw_bad.len() as u32).to_be_bytes());
            wire_bad.extend_from_slice(&raw_bad);
            let (mut tx, mut rx) = tokio::io::duplex(wire_bad.len() + 64);
            let (_, (rl, wl)) = tokio::join!(
                async {
                    use tokio::io::AsyncWriteExt;
                    tx.write_all(&wire_bad).await.unwrap();
                },
                async {
                    delta::read_packed_reuse_wire(&mut rx, &mut dec)
                        .await
                        .unwrap()
                }
            );
            let err = apply_packed_reuse(
                vec![CopyFile {
                    path: f_same.clone(),
                    parent: FileParent::RootParent(root_wd.clone()),
                    existing: Some(st_same2),
                    attrs: attrs(),
                    size: d_same.len() as u64,
                    reuse: true,
                    basis_no_acl: false,
                }],
                prep_case,
                (rl, wl),
                &mut dec,
                Vec::new(),
                ReuseBudget(1),
                &AtomicBool::new(false),
            )
            .await
            .err()
            .expect("tampered identity delta must fail");
            assert!(
                err.to_string()
                    .contains("Reconstructed file digest mismatch"),
                "unexpected error (uncached={uncached}): {err}"
            );
        }
    }
}
