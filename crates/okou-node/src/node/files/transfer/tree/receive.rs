use super::{
    Conflict, Entry, Error, MAX_DEPTH, MAX_ENTRIES, MAX_WINDOW, Requests, Stats, TransferError,
    check_location, check_name, data_batches, files, frame, more_frames, native, stream,
};
use crate::node::files::native::WriteDirectory;
use crate::node::files::transfer::{
    Destination, FileAttributes, Offer, Plan, Stamp, Upload, verify_version,
};
use bytes::Bytes;
use futures_util::future::join_all;
use rustix::fs::{Mode, readlinkat, symlinkat};
use serde::Deserialize;
use std::{
    collections::{HashSet, VecDeque},
    fs, io,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite};
use tokio_util::sync::CancellationToken;

#[derive(Deserialize)]
#[serde(untagged)]
enum Batch {
    Entries(Vec<Entry>),
    Failure {
        #[serde(rename = "scanError")]
        scan_error: String,
    },
}

enum DirParent {
    RootParent(Arc<WriteDirectory>),
    Dir(Arc<DeferredDir>),
}

enum DirKind {
    New {
        mode: Mode,
    },
    Existing {
        initial: Box<fs::Metadata>,
        mtime_matches: bool,
    },
}

enum DirState {
    Unopened,
    Open(Arc<WriteDirectory>),
    Finished,
}

struct DeferredLink {
    path: PathBuf,
    target: String,
}

fn verify_existing_dir(initial: &fs::Metadata, current: &fs::Metadata) -> files::Result<()> {
    if !current.is_dir() || (current.dev(), current.ino()) != (initial.dev(), initial.ino()) {
        return Err(Error::Conflict(Conflict::DirectoryChanged));
    }
    verify_version(initial, current)
}

fn verify_unchanged_dir(path: &Path, initial: &fs::Metadata) -> files::Result<()> {
    let current = fs::symlink_metadata(path)?;
    verify_existing_dir(initial, &current)
}

fn open_existing_child(
    parent_wd: &WriteDirectory,
    path: &Path,
    initial: &fs::Metadata,
) -> files::Result<Arc<WriteDirectory>> {
    let leaf = path.file_name().ok_or(Error::PermissionDenied)?;
    let wd = match parent_wd.open_child(leaf, None) {
        Ok(wd) => Arc::new(wd),
        Err(err) => {
            verify_unchanged_dir(path, initial)?;
            return Err(err);
        }
    };
    check_location(path, &wd.handle)?;
    verify_existing_dir(initial, &wd.handle.metadata()?)?;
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
            DirState::Open(wd) => Some(wd),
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
                Some(opened)
            }
            DirState::Unopened => None,
        };
        if let Some(wd) = wd {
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
            check_location(&self.path, &wd.handle)?;
            if self.needs_finish {
                wd.finish(self.modified)?;
            } else if let DirKind::Existing { initial, .. } = &self.kind {
                verify_existing_dir(initial, &wd.handle.metadata()?)?;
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
        initial: fs::Metadata,
        offer: Offer,
        pinned: Option<Arc<WriteDirectory>>,
        open_dirs: &AtomicUsize,
    ) -> files::Result<Arc<Self>> {
        let attrs = offer.attributes()?;
        let mtime_matches = (initial.mtime(), initial.mtime_nsec() as u32)
            == (offer.stamp.mtime, offer.stamp.mtime_ns);
        let state = match pinned {
            Some(wd) => {
                open_dirs.fetch_add(1, Ordering::Relaxed);
                DirState::Open(wd)
            }
            None => DirState::Unopened,
        };
        Ok(Arc::new(Self {
            parent,
            path,
            modified: attrs.modified,
            kind: DirKind::Existing {
                initial: Box::new(initial),
                mtime_matches,
            },
            mutated: AtomicBool::new(false),
            counted_in_parent: AtomicBool::new(false),
            pending_files: AtomicUsize::new(1),
            empty_depth: AtomicUsize::new(0),
            deferred_links: Mutex::new(Vec::new()),
            deferred_children: Mutex::new(Vec::new()),
            state: Mutex::new(state),
        }))
    }

    fn is_existing(&self) -> bool {
        matches!(self.kind, DirKind::Existing { .. })
    }

    fn initial(&self) -> Option<&fs::Metadata> {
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
            DirState::Open(_)
        )
    }

    fn open_handle(&self) -> Option<Arc<WriteDirectory>> {
        match &*self.state.lock().unwrap_or_else(|e| e.into_inner()) {
            DirState::Open(wd) => Some(wd.clone()),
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
                DirState::Open(dir) => return Ok(dir.clone()),
                DirState::Finished => {
                    return Err(Error::Internal("Directory already finished".into()));
                }
                DirState::Unopened => {}
            }
        }
        let parent_wd = match &self.parent {
            DirParent::RootParent(wd) => {
                native::check_parent(&self.path, &wd.handle)?;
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
        *state = DirState::Open(opened.clone());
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
                DirState::Open(dir) => return Ok(dir.clone()),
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
                    native::check_parent(&current.path, &wd.handle)?;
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
        *state = DirState::Open(parent_wd.clone());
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
                    native::check_parent(&current.path, &wd.handle)?;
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
            let dir = {
                let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
                match std::mem::replace(&mut *state, DirState::Finished) {
                    DirState::Open(dir) => dir,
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
                DirState::Open(dir) => {
                    open_dirs.fetch_sub(1, Ordering::Relaxed);
                    check_location(&self.path, &dir.handle)?;
                    if let Some(initial) = self.initial() {
                        verify_existing_dir(initial, &dir.handle.metadata()?)?;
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
    names: HashSet<String>,
    scan_handle: Option<Arc<WriteDirectory>>,
}

// Keep an existing directory open. Its inode can be reused as soon as
// the last reference is dropped, even during the wait for the first offer.
pub(super) struct Target {
    entry: Destination,
    directory: Option<WriteDirectory>,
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
        let entry = Destination::inspect_in(path, parent)?;
        let directory = if entry.existing.as_ref().is_some_and(fs::Metadata::is_dir) {
            let leaf = entry.path.file_name().ok_or(Error::PermissionDenied)?;
            Some(entry.directory.open_child(leaf, None)?)
        } else {
            None
        };
        Ok(Self { entry, directory })
    }

    fn file_in(dest: Destination, parent: FileParent, offer: Offer) -> files::Result<PreparedFile> {
        let dest = dest.regular_file()?;
        let decision = offer.stamp.plan(dest.existing.as_ref().map(Stamp::from));
        let attrs = offer.attributes()?;
        if decision == Plan::Skip {
            let existing = dest
                .existing
                .ok_or(Error::BadRequest("Cannot skip a missing file"))?;
            return Ok(PreparedFile::Skip {
                path: dest.path,
                existing,
            });
        }
        Ok(PreparedFile::Active {
            path: dest.path,
            parent,
            existing: dest.existing,
            attrs,
            size: offer.stamp.size,
            decision,
        })
    }

    fn check_existing_link(dest: &Destination, target: &str) -> files::Result<Option<SkippedLink>> {
        let Some(old) = dest.existing.as_ref() else {
            return Ok(None);
        };
        let name = dest.path.file_name().ok_or(Error::PermissionDenied)?;
        if !old.is_symlink()
            || readlinkat(&dest.directory.handle, name, Vec::new())?.as_bytes() != target.as_bytes()
        {
            return Err(Error::Conflict(Conflict::AlreadyExists));
        }
        let pmeta = dest.directory.handle.metadata()?;
        Ok(Some(SkippedLink {
            path: dest.path.clone(),
            existing: old.clone(),
            parent_id: (pmeta.dev(), pmeta.ino()),
        }))
    }
}

struct Tree {
    root: Option<Target>,
    stack: Vec<StackEntry>,
    names_size: usize,
}

enum FileParent {
    RootParent(Arc<WriteDirectory>),
    Dir(Arc<DeferredDir>),
}

enum PreparedFile {
    Skip {
        path: PathBuf,
        existing: fs::Metadata,
    },
    Active {
        path: PathBuf,
        parent: FileParent,
        existing: Option<fs::Metadata>,
        attrs: FileAttributes,
        size: u64,
        decision: Plan,
    },
}

struct CopyFile {
    path: PathBuf,
    parent: FileParent,
    existing: Option<fs::Metadata>,
    attrs: FileAttributes,
    size: u64,
}

struct SkippedLink {
    path: PathBuf,
    existing: fs::Metadata,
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
        verify_version(&self.existing, &fs::symlink_metadata(self.path)?)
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
                native::check_parent(&self.path, &wd.handle)?;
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
    files: Vec<PreparedFile>,
    skipped_links: Vec<SkippedLink>,
    root_links: Vec<TailLink>,
    left_dirs: Vec<Arc<DeferredDir>>,
}

impl Tree {
    fn child_path(&mut self, name: String) -> files::Result<PathBuf> {
        let dir = self
            .stack
            .last_mut()
            .ok_or(Error::BadRequest("Unexpected second root"))?;
        check_name(&name)?;
        let path = dir.dir.path.join(&name);
        if path.as_os_str().len() >= libc::PATH_MAX as usize {
            return Err(Error::BadRequest("Tree path is too long"));
        }
        // macOS volumes can resolve canonically equivalent spellings to
        // the same entry. Keep the original path and normalize only the key.
        #[cfg(target_os = "macos")]
        let name = {
            use unicode_normalization::UnicodeNormalization;
            name.to_lowercase().nfc().collect::<String>()
        };
        // Account for both the allocation and hash entry in open directories.
        self.names_size += name.len() + 48;
        if self.names_size > 32 * 1024 * 1024 {
            return Err(Error::BadRequest("Too many names in open directories"));
        }
        if !dir.names.insert(name) {
            return Err(Error::Conflict(Conflict::AmbiguousName));
        }
        Ok(path)
    }

    fn take_root(&mut self, name: &str) -> files::Result<Option<Target>> {
        let Some(root) = self.root.take() else {
            return Ok(None);
        };
        if !name.is_empty() {
            return Err(Error::BadRequest("Expected the transfer root"));
        }
        native::check_parent(&root.entry.path, &root.entry.directory.handle)?;
        Ok(Some(root))
    }

    fn scan_handle_count(&self) -> usize {
        self.stack
            .iter()
            .filter(|entry| entry.scan_handle.is_some())
            .count()
    }

    fn evict_scan_handle(&mut self, keep_idx: usize) {
        for (idx, entry) in self.stack.iter_mut().enumerate() {
            if idx != keep_idx && entry.scan_handle.take().is_some() {
                break;
            }
        }
    }

    fn release_scan_handles(&mut self) {
        for entry in &mut self.stack {
            entry.scan_handle = None;
        }
    }

    // Reopen an existing directory on the active traversal stack when its
    // transient scan handle was released between windows or evicted under cap.
    fn top_scan_handle(
        &mut self,
        open_dirs: &AtomicUsize,
        directory_limit: usize,
    ) -> files::Result<Arc<WriteDirectory>> {
        let top = self
            .stack
            .last()
            .ok_or(Error::BadRequest("Unexpected second root"))?;
        if let Some(wd) = top.dir.open_handle() {
            return Ok(wd);
        }
        if let Some(wd) = &top.scan_handle {
            return Ok(wd.clone());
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
                self.evict_scan_handle(idx - 1);
            }
            let wd = open_existing_child(&parent_wd, &dir.path, initial)?;
            if let Some(entry) = self.stack.get_mut(idx) {
                entry.scan_handle = Some(wd.clone());
            }
            parent_wd = wd;
        }
        Ok(parent_wd)
    }

    fn prepare(
        &mut self,
        frame: Vec<Entry>,
        batch: &mut Prepared,
        open_dirs: &AtomicUsize,
        directory_limit: usize,
        cancelled: &CancellationToken,
    ) -> files::Result<()> {
        let mut previous = None;
        for entry in frame {
            native::check_active(cancelled)?;
            let entry = match entry {
                Entry::File(name, offer) => {
                    previous = Some(offer);
                    Entry::File(name, offer)
                }
                Entry::SameAttrs(name, size) => {
                    let mut offer =
                        previous.ok_or(Error::BadRequest("Missing tree file attributes"))?;
                    offer.stamp.size = size;
                    Entry::File(name, offer)
                }
                other => other,
            };
            match entry {
                Entry::Directory(name, offer) => {
                    let attrs = offer.attributes()?;
                    if self.stack.len() >= MAX_DEPTH {
                        return Err(Error::BadRequest("Directory tree exceeds depth limit"));
                    }
                    if let Some(root) = self.take_root(&name)? {
                        let dir = match root.directory {
                            Some(wd) => {
                                check_location(&root.entry.path, &wd.handle)?;
                                let initial = wd.handle.metadata()?;
                                DeferredDir::existing(
                                    DirParent::RootParent(root.entry.directory),
                                    root.entry.path,
                                    initial,
                                    offer,
                                    Some(Arc::new(wd)),
                                    open_dirs,
                                )?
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
                            names: HashSet::new(),
                            scan_handle: None,
                        });
                        continue;
                    }
                    let path = self.child_path(name)?;
                    let parent_dir = self
                        .stack
                        .last()
                        .ok_or(Error::BadRequest("Unexpected second root"))?
                        .dir
                        .clone();
                    let (dir, scan_handle) = if parent_dir.is_existing() {
                        let parent_wd = self.top_scan_handle(open_dirs, directory_limit)?;
                        check_location(&parent_dir.path, &parent_wd.handle)?;
                        if open_dirs.load(Ordering::Relaxed) + self.scan_handle_count()
                            >= directory_limit
                        {
                            self.evict_scan_handle(self.stack.len() - 1);
                        }
                        let target = Target::inspect(path, parent_wd)?;
                        match target.directory {
                            Some(wd) => {
                                check_location(&target.entry.path, &wd.handle)?;
                                let initial = wd.handle.metadata()?;
                                let dir = DeferredDir::existing(
                                    DirParent::Dir(parent_dir),
                                    target.entry.path,
                                    initial,
                                    offer,
                                    None,
                                    open_dirs,
                                )?;
                                (dir, Some(Arc::new(wd)))
                            }
                            None if target.entry.existing.is_none() => {
                                parent_dir.mark_mutated();
                                let dir = DeferredDir::new_dir(
                                    DirParent::Dir(parent_dir),
                                    target.entry.path,
                                    attrs,
                                );
                                (dir, None)
                            }
                            None => return Err(Error::NotDirectory),
                        }
                    } else {
                        let dir = DeferredDir::new_dir(DirParent::Dir(parent_dir), path, attrs);
                        (dir, None)
                    };
                    self.stack.push(StackEntry {
                        dir,
                        names: HashSet::new(),
                        scan_handle,
                    });
                }
                Entry::Leave => {
                    let mut entry = self
                        .stack
                        .pop()
                        .ok_or(Error::BadRequest("Unexpected directory end"))?;
                    for name in entry.names.drain() {
                        self.names_size -= name.len() + 48;
                    }
                    drop(entry.scan_handle);
                    entry.dir.mark_left();
                    batch.left_dirs.push(entry.dir);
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
                    if parent_dir.is_existing() {
                        let parent_wd = self.top_scan_handle(open_dirs, directory_limit)?;
                        check_location(&parent_dir.path, &parent_wd.handle)?;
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
                        batch
                            .files
                            .push(Target::file_in(root.entry, parent, offer)?);
                        continue;
                    }
                    let path = self.child_path(name)?;
                    let parent_dir = self
                        .stack
                        .last()
                        .ok_or(Error::BadRequest("Unexpected second root"))?
                        .dir
                        .clone();
                    let file = if parent_dir.is_existing() {
                        let parent_wd = self.top_scan_handle(open_dirs, directory_limit)?;
                        check_location(&parent_dir.path, &parent_wd.handle)?;
                        let dest = Destination::inspect_in(path, parent_wd)?;
                        let file =
                            Target::file_in(dest, FileParent::Dir(parent_dir.clone()), offer)?;
                        if matches!(
                            file,
                            PreparedFile::Active {
                                decision: Plan::Copy,
                                ..
                            }
                        ) {
                            parent_dir.mark_mutated();
                        }
                        file
                    } else {
                        let attrs = offer.attributes()?;
                        PreparedFile::Active {
                            path,
                            parent: FileParent::Dir(parent_dir),
                            existing: None,
                            attrs,
                            size: offer.stamp.size,
                            decision: Plan::Copy,
                        }
                    };
                    batch.files.push(file);
                }
                Entry::SameAttrs(..) => {
                    return Err(Error::Internal("Unexpanded tree file attributes".into()));
                }
            }
        }
        Ok(())
    }
}

struct WindowPlan {
    skipped: Vec<(PathBuf, fs::Metadata)>,
    copies: Vec<CopyFile>,
    early_finish_dirs: Vec<Arc<DeferredDir>>,
    skipped_links: Vec<SkippedLink>,
    tail_links: Vec<TailLink>,
    tail_dirs: Vec<Arc<DeferredDir>>,
    unchanged_dirs: Vec<(PathBuf, fs::Metadata)>,
}

struct ReceiveContext<'a> {
    caches: Option<&'a super::Caches>,
    directory_limit: usize,
    open_dirs: &'a Arc<AtomicUsize>,
}

impl Prepared {
    fn requests(&self) -> files::Result<Requests> {
        let mut requests = Requests::default();
        let mut linked = HashSet::new();
        for (index, file) in self.files.iter().enumerate() {
            let PreparedFile::Active {
                existing, decision, ..
            } = file
            else {
                continue;
            };
            // A comparison may still turn into a skip. Check only confirmed copies.
            if *decision == Plan::Copy
                && let Some(old) = existing
            {
                if old.permissions().readonly() {
                    return Err(Error::PermissionDenied);
                }
                // Replacing either name changes the inode's ctime, invalidating
                // the version captured for the other name in this batch.
                if old.nlink() > 1 && !linked.insert((old.dev(), old.ino())) {
                    return Err(Error::Conflict(Conflict::InvalidReplacement));
                }
            }
            match decision {
                Plan::Copy => requests.copy.push(index),
                Plan::Compare => requests.compare.push(index),
                Plan::Skip => {}
            }
        }
        Ok(requests)
    }

    fn build_plan(self, stack_dirs: &[Arc<DeferredDir>]) -> files::Result<WindowPlan> {
        let mut skipped = Vec::new();
        let mut copies = Vec::new();
        for file in self.files {
            match file {
                PreparedFile::Skip { path, existing } => skipped.push((path, existing)),
                PreparedFile::Active {
                    path,
                    parent,
                    existing,
                    attrs,
                    size,
                    decision,
                } => {
                    if decision == Plan::Skip {
                        let existing =
                            existing.ok_or(Error::BadRequest("Cannot skip a missing file"))?;
                        skipped.push((path, existing));
                    } else {
                        if let FileParent::Dir(dir) = &parent {
                            dir.mark_mutated();
                        }
                        copies.push(CopyFile {
                            path,
                            parent,
                            existing,
                            attrs,
                            size,
                        });
                    }
                }
            }
        }

        let prev_stack: HashSet<*const DeferredDir> =
            self.prev_stack.iter().map(Arc::as_ptr).collect();
        let left_dirs: Vec<(Arc<DeferredDir>, bool)> = self
            .left_dirs
            .into_iter()
            .map(|dir| {
                let was_prev = prev_stack.contains(&Arc::as_ptr(&dir));
                (dir, was_prev)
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
        let mut unchanged_dirs = Vec::new();

        // left_dirs is in post-order (children before parents).
        for (dir, was_prev) in left_dirs {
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
                if let Some(initial) = dir.initial() {
                    unchanged_dirs.push((dir.path.clone(), initial.clone()));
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

        Ok(WindowPlan {
            skipped,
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
        mut scratch: BlockScratch,
    ) -> Result<BlockScratch, TransferError> {
        let caches = ctx.caches;
        let directory_limit = ctx.directory_limit;
        let open_dirs = ctx.open_dirs;
        frame::write_json(io, &self.requests()?).await?;
        // Read every digest before treating further input as a premature payload.
        let mut comparisons = Vec::new();
        for file in &mut self.files {
            if let PreparedFile::Active {
                path,
                existing,
                decision,
                ..
            } = file
                && *decision == Plan::Compare
            {
                let mut hash = [0; 32];
                io.read_exact(&mut hash).await?;
                comparisons.push((path.as_path(), existing.as_ref(), decision, hash));
            }
        }
        if !comparisons.is_empty() {
            stats.comparison_batches += 1;
            for (path, existing, decision, hash) in comparisons {
                let local =
                    stream::scan_while_connected(io, stream::destination_digest(path, existing))
                        .await?;
                // A missing or unreadable basis requires a staged copy.
                *decision = if local == Some(hash) {
                    Plan::Skip
                } else {
                    Plan::Copy
                };
            }
            frame::write_json(io, &self.requests()?).await?;
        }

        let mut plan = self.build_plan(stack_dirs)?;
        let mut batches = data_batches(plan.copies, |file| file.size)
            .into_iter()
            .peekable();
        let mut prefetched = None;
        while let Some(batch) = batches.next() {
            let size: u64 = batch.iter().map(|file| file.size).sum();
            let count = batch.len();
            let fits_single = match batch.first() {
                Some(file) if count == 1 && !super::packed(size) => {
                    let unopened = match &file.parent {
                        FileParent::RootParent(_) => 0,
                        FileParent::Dir(parent) => parent.unopened_chain(&HashSet::new()).len(),
                    };
                    open_dirs.load(Ordering::Acquire) + unopened <= directory_limit
                }
                _ => false,
            };
            let pending =
                if count == 1 && !super::packed(size) && (fits_single || size > super::MAX_BYTES) {
                    let file = batch
                        .into_iter()
                        .next()
                        .ok_or(Error::BadRequest("Missing tree file"))?;
                    let (dest, deferred_parent, deferred_target) = match file.parent {
                        FileParent::RootParent(directory) => (
                            Destination {
                                path: file.path,
                                existing: file.existing,
                                directory,
                            },
                            None,
                            false,
                        ),
                        FileParent::Dir(parent) => {
                            let open = open_dirs.clone();
                            let dir = parent.clone();
                            let (directory, deferred_target) = if fits_single {
                                let directory = native::run_change(move |cancelled| {
                                    dir.materialize(cancelled, &open)
                                })
                                .await?;
                                (directory, false)
                            } else if parent.is_existing() {
                                let directory = native::run_change(move |cancelled| {
                                    dir.open_leaf_existing(cancelled, &open)
                                })
                                .await?;
                                (directory, false)
                            } else {
                                let directory = native::run_change(move |cancelled| {
                                    dir.staging_anchor(cancelled, &open)
                                })
                                .await?;
                                (directory, true)
                            };
                            (
                                Destination {
                                    path: file.path,
                                    existing: file.existing,
                                    directory,
                                },
                                Some(parent),
                                deferred_target,
                            )
                        }
                    };
                    let mut stage = dest.stage(None).await?;
                    stream::read_data(io, &mut stage, file.size).await?;
                    stats.payload_bytes += size;
                    Pending::Single(
                        Box::new(stage),
                        file.attrs,
                        deferred_parent,
                        deferred_target,
                    )
                } else {
                    let (mut data, encoded_len) = match prefetched.take() {
                        Some(block) => block,
                        None => {
                            let (data, encoded_len, returned) =
                                read_block(io, size as usize, scratch).await?;
                            scratch = returned;
                            (data, encoded_len)
                        }
                    };
                    stats.payload_bytes += encoded_len;
                    let files = batch
                        .into_iter()
                        .map(|file| {
                            let bytes = data.split_to(file.size as usize);
                            (file, bytes)
                        })
                        .collect();
                    Pending::Buffered(files)
                };
            if frame::read_json::<String>(io).await? != stream::COMMIT {
                return Err(
                    Error::BadRequest("Expected tree commit after source verification").into(),
                );
            }
            let last = batches.peek().is_none();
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
            if let Some(following) = batches.peek() {
                let next_size = following.iter().map(|file| file.size).sum();
                let (mut reader, mut writer) = tokio::io::split(&mut *io);
                // Receiving a block never authorizes its publication. Finish
                // and acknowledge this commit even if reading ahead fails.
                let ((), (returned, received)) = tokio::try_join!(
                    async {
                        commit.publish(caches, stats).await?;
                        frame::write_json(&mut writer, &stream::COMMITTED).await?;
                        Ok::<_, TransferError>(())
                    },
                    async {
                        Ok::<_, TransferError>(if super::packed(next_size) {
                            match read_block(&mut reader, next_size as usize, scratch).await {
                                Ok((data, encoded_len, returned)) => {
                                    (returned, Some(Ok((data, encoded_len))))
                                }
                                Err(err) => (BlockScratch::new(), Some(Err(err))),
                            }
                        } else {
                            (scratch, None)
                        })
                    }
                )?;
                scratch = returned;
                prefetched = received.transpose()?;
            } else {
                commit.publish(caches, stats).await?;
            }
        }
        Ok(scratch)
    }
}

struct BlockScratch {
    wire: Vec<u8>,
    decompressor: Option<zstd::bulk::Decompressor<'static>>,
}

impl BlockScratch {
    fn new() -> Self {
        Self {
            wire: Vec::new(),
            decompressor: None,
        }
    }
}

async fn read_block(
    io: &mut (impl AsyncRead + Unpin),
    expected: usize,
    mut scratch: BlockScratch,
) -> Result<(Bytes, u64, BlockScratch), TransferError> {
    let size = if super::packed(expected as u64) {
        io.read_u32().await? as usize
    } else {
        expected
    };
    if (size == 0 && expected != 0) || size > expected {
        return Err(Error::BadRequest("Invalid tree block size").into());
    }
    if size == expected {
        let mut wire = vec![0; size];
        io.read_exact(&mut wire).await?;
        return Ok((wire.into(), size as u64, scratch));
    }
    super::ensure_scratch_len(&mut scratch.wire, size);
    let Some(buf) = scratch.wire.get_mut(..size) else {
        return Err(io::Error::other("Wire transfer block buffer unavailable").into());
    };
    io.read_exact(buf).await?;
    let (bytes, scratch) = tokio::task::spawn_blocking(move || {
        let decompressor = match &mut scratch.decompressor {
            Some(decompressor) => decompressor,
            None => scratch
                .decompressor
                .insert(zstd::bulk::Decompressor::new()?),
        };
        let Some(wire) = scratch.wire.get(..size) else {
            return Err(io::Error::other("Wire transfer block buffer unavailable"));
        };
        let bytes = decompressor.decompress(wire, expected)?;
        Ok::<_, io::Error>((bytes, scratch))
    })
    .await
    .map_err(io::Error::other)??;
    if bytes.len() != expected {
        return Err(Error::BadRequest("Incorrect tree block length").into());
    }
    Ok((bytes.into(), size as u64, scratch))
}

enum Pending {
    Single(Box<Upload>, FileAttributes, Option<Arc<DeferredDir>>, bool),
    Buffered(Vec<(CopyFile, Bytes)>),
}

// A lone low-limit receiver can borrow the second receiver's headroom
// for local writeback. Never hold the exclusive guard across network I/O.
static SECOND_RECEIVER: tokio::sync::RwLock<()> = tokio::sync::RwLock::const_new(());
const SHARED_PUBLICATIONS: usize = 2;

impl Pending {
    async fn publish(
        self,
        directory_limit: usize,
        open_dirs: &Arc<AtomicUsize>,
    ) -> files::Result<()> {
        let mut remaining = match self {
            Self::Single(stage, attrs, deferred_parent, deferred_target) => {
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
                return Ok(());
            }
            Self::Buffered(files) => VecDeque::from(files),
        };
        if remaining.is_empty() {
            return Ok(());
        }
        let borrowed =
            if directory_limit == super::LOW_DIRECTORIES && remaining.len() > SHARED_PUBLICATIONS {
                SECOND_RECEIVER.try_write().ok()
            } else {
                None
            };
        let publications = if directory_limit <= super::LOW_DIRECTORIES && borrowed.is_none() {
            SHARED_PUBLICATIONS
        } else {
            48
        };

        while !remaining.is_empty() {
            let wave = {
                let current_open = open_dirs.load(Ordering::Acquire);
                let mut wave = Vec::new();
                let mut wave_dirs = HashSet::new();
                let mut max_empty_depth = 0usize;
                while let Some((file, _)) = remaining.front() {
                    let (added, empty_depth) = match &file.parent {
                        FileParent::RootParent(_) => (Vec::new(), 0),
                        FileParent::Dir(parent) => (
                            parent.unopened_chain(&wave_dirs),
                            parent.max_ancestor_empty_depth(),
                        ),
                    };
                    let next_empty_depth = max_empty_depth.max(empty_depth);
                    if !wave.is_empty()
                        && current_open + wave_dirs.len() + added.len() + next_empty_depth
                            > directory_limit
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
                files: Vec<native::BufferedFile>,
                completed_parents: Vec<Arc<DeferredDir>>,
                creation_mask: Option<Mode>,
                #[cfg(target_os = "macos")]
                sync_dirs: Vec<Arc<WriteDirectory>>,
            }

            let open = open_dirs.clone();
            let PreparedWave {
                files,
                completed_parents,
                creation_mask,
                #[cfg(target_os = "macos")]
                sync_dirs,
            } = native::run_change(move |cancelled| {
                let mut files = Vec::with_capacity(wave.len());
                let mut completed_parents = Vec::new();
                #[cfg(target_os = "macos")]
                let mut new_mode_union = Mode::empty();
                #[cfg(target_os = "macos")]
                let mut probe_dir: Option<Arc<WriteDirectory>> = None;
                #[cfg(target_os = "macos")]
                let mut seen_dirs = HashSet::new();
                #[cfg(target_os = "macos")]
                let mut seen_devs = HashSet::new();
                #[cfg(target_os = "macos")]
                let mut sync_dirs = Vec::new();
                for (file, bytes) in wave {
                    let directory = match file.parent {
                        FileParent::RootParent(directory) => directory,
                        FileParent::Dir(parent) => {
                            let directory = parent.materialize(cancelled, &open)?;
                            completed_parents.push(parent);
                            directory
                        }
                    };
                    #[cfg(target_os = "macos")]
                    {
                        if file.existing.is_none() {
                            new_mode_union |= file.attrs.mode;
                            if probe_dir.is_none() {
                                probe_dir = Some(directory.clone());
                            }
                        }
                        if seen_dirs.insert(Arc::as_ptr(&directory)) {
                            let dev = directory.handle.metadata()?.dev();
                            if seen_devs.insert(dev) {
                                sync_dirs.push(directory.clone());
                            }
                        }
                    }
                    let dest = Destination {
                        path: file.path,
                        existing: file.existing,
                        directory,
                    };
                    files.push((dest, file.attrs, bytes));
                }
                #[cfg(target_os = "macos")]
                let creation_mask = match probe_dir {
                    Some(dir) => Some(native::probe_creation_mask(&dir, new_mode_union)?),
                    None => None,
                };
                #[cfg(not(target_os = "macos"))]
                let creation_mask = None;
                Ok(PreparedWave {
                    files,
                    completed_parents,
                    creation_mask,
                    #[cfg(target_os = "macos")]
                    sync_dirs,
                })
            })
            .await?;

            // Group new Linux files for writeback. Charge the whole group against
            // the open-file budget, even while some of its syncs are still pending.
            let group_size = if cfg!(target_os = "linux")
                && files.iter().all(|(dest, ..)| dest.existing.is_none())
            {
                WRITEBACK_GROUP.min(publications)
            } else {
                1
            };
            let workers = files
                .len()
                .div_ceil(group_size)
                .min(publications / group_size);
            // Stop assigning work on the first failure and settle active groups.
            let queue = Arc::new(Mutex::new(VecDeque::from(files)));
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

            // Flush each destination APFS/macOS volume once per wave before releasing
            // pinned directory handles or acknowledging the commit.
            #[cfg(target_os = "macos")]
            if !sync_dirs.is_empty() {
                native::run_change(move |cancelled| native::sync_volumes(sync_dirs, cancelled))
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
        Ok(())
    }
}

struct Commit {
    directory_limit: usize,
    open_dirs: Arc<AtomicUsize>,
    early_finish_dirs: Vec<Arc<DeferredDir>>,
    pending: Pending,
    skipped: Vec<(PathBuf, fs::Metadata)>,
    skipped_links: Vec<SkippedLink>,
    tail_links: Vec<TailLink>,
    tail_dirs: Vec<Arc<DeferredDir>>,
    unchanged_dirs: Vec<(PathBuf, fs::Metadata)>,
}

const WRITEBACK_GROUP: usize = 16;

impl Commit {
    async fn publish(self, caches: Option<&super::Caches>, stats: &mut Stats) -> files::Result<()> {
        stats.skipped += self.skipped.len() as u64;
        stats.files += self.skipped.len() as u64;
        if !self.skipped.is_empty() {
            tokio::task::spawn_blocking(move || {
                for (path, old) in self.skipped {
                    verify_version(&old, &fs::symlink_metadata(path)?)?;
                }
                Ok::<_, Error>(())
            })
            .await
            .map_err(io::Error::other)??;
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
) -> Result<Stats, TransferError> {
    let _shared = if directory_limit == super::MIN_DIRECTORIES {
        Some(SECOND_RECEIVER.read().await)
    } else {
        None
    };
    let mut tree = Tree {
        root: Some(root),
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
    let mut scratch = BlockScratch::new();
    loop {
        let mut total = 0;
        let mut prepared = Prepared {
            prev_stack: tree.stack.iter().map(|entry| entry.dir.clone()).collect(),
            ..Default::default()
        };
        loop {
            let frame = match frame::read_json(io).await? {
                Batch::Failure { scan_error } => return Err(TransferError::Rejected(scan_error)),
                Batch::Entries(entries) => entries,
            };
            let len = frame.len();
            if len == 0 || len > MAX_ENTRIES || total + len > MAX_WINDOW {
                return Err(Error::BadRequest("Invalid tree batch size").into());
            }
            let open = open_dirs.clone();
            let next_total = total + len;
            let more;
            (tree, prepared, more) = native::run_change(move |cancelled| {
                tree.prepare(frame, &mut prepared, &open, directory_limit, cancelled)?;
                let more = more_frames(len, next_total, !tree.stack.is_empty());
                if !more {
                    tree.release_scan_handles();
                }
                Ok((tree, prepared, more))
            })
            .await?;
            stats.manifest_frames += 1;
            total = next_total;
            if !more {
                break;
            }
        }
        stats.manifest_windows += 1;
        let stack_dirs: Vec<Arc<DeferredDir>> =
            tree.stack.iter().map(|entry| entry.dir.clone()).collect();
        scratch = prepared
            .transfer(io, &ctx, &mut stats, &stack_dirs, scratch)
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

        let root = DeferredDir::existing(
            DirParent::RootParent(root_parent),
            root_path.clone(),
            root_wd.handle.metadata().unwrap(),
            root_offer,
            Some(root_wd),
            &open_dirs,
        )
        .unwrap();
        let existing = DeferredDir::existing(
            DirParent::Dir(root.clone()),
            existing_path.clone(),
            existing_wd.handle.metadata().unwrap(),
            root_offer,
            Some(existing_wd),
            &open_dirs,
        )
        .unwrap();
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
            files: Vec::new(),
            skipped_links: Vec::new(),
            root_links: Vec::new(),
            left_dirs: vec![grandchild, child, existing, root],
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
            files: vec![PreparedFile::Active {
                path: tmp.path().join("new_root/file"),
                parent: FileParent::Dir(parent.clone()),
                existing: None,
                attrs: attrs(),
                size: 4,
                decision: Plan::Copy,
            }],
            skipped_links: Vec::new(),
            root_links: Vec::new(),
            left_dirs: vec![deep, empty, parent],
        };
        let plan = prepared.build_plan(&[]).unwrap();
        assert_eq!(plan.copies.len(), 1);
        drop(plan);

        assert!(weak_root_parent.upgrade().is_none());
        assert!(weak_parent.upgrade().is_none());
        assert!(weak_empty.upgrade().is_none());
        assert!(weak_deep.upgrade().is_none());
    }
}
