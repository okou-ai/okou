use super::{
    Conflict, Entry, Error, MAX_DEPTH, MAX_ENTRIES, Requests, Stats, TransferError, check_location,
    check_name, data_batches, files, frame, more_frames, native, stream,
};
use crate::node::files::native::WriteDirectory;
use crate::node::files::transfer::{
    Destination, FileAttributes, Offer, Plan, Stamp, Upload, verify_version,
};
use bytes::Bytes;
use futures_util::future::join_all;
use rustix::fs::{readlinkat, symlinkat};
use serde::Deserialize;
use std::{
    collections::{HashSet, VecDeque},
    fs, io,
    os::unix::fs::MetadataExt,
    path::PathBuf,
    sync::{Arc, Mutex},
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

struct Directory {
    path: PathBuf,
    destination: Arc<WriteDirectory>,
    modified: std::time::SystemTime,
    names: HashSet<String>,
}

impl Directory {
    fn finish(self) -> files::Result<()> {
        check_location(&self.path, &self.destination.handle)?;
        self.destination.finish(self.modified)
    }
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

    fn directory(
        self,
        attrs: FileAttributes,
        cancelled: &CancellationToken,
    ) -> files::Result<Directory> {
        let entry = self.entry;
        let destination = match self.directory {
            Some(dir) => dir,
            None if entry.existing.is_none() => {
                let leaf = entry.path.file_name().ok_or(Error::PermissionDenied)?;
                native::check_active(cancelled)?;
                entry.directory.create_child(leaf, attrs.mode)?
            }
            None => return Err(Error::NotDirectory),
        };
        check_location(&entry.path, &destination.handle)?;
        Ok(Directory {
            path: entry.path,
            destination: Arc::new(destination),
            modified: attrs.modified,
            names: HashSet::new(),
        })
    }

    fn file(self, offer: Offer) -> files::Result<PreparedFile> {
        let dest = self.entry.regular_file()?;
        let decision = offer.stamp.plan(dest.existing.as_ref().map(Stamp::from));
        Ok(PreparedFile {
            dest,
            attrs: offer.attributes()?,
            size: offer.stamp.size,
            decision,
        })
    }

    fn link(self, target: String) -> files::Result<Link> {
        let dest = self.entry;
        if let Some(old) = &dest.existing {
            let name = dest.path.file_name().ok_or(Error::PermissionDenied)?;
            if !old.is_symlink()
                || readlinkat(&dest.directory.handle, name, Vec::new())?.as_bytes()
                    != target.as_bytes()
            {
                return Err(Error::Conflict(Conflict::AlreadyExists));
            }
        }
        Ok(Link { dest, target })
    }
}

struct Tree {
    root: Option<Target>,
    stack: Vec<Directory>,
    names_size: usize,
}

struct PreparedFile {
    dest: Destination,
    attrs: FileAttributes,
    size: u64,
    decision: Plan,
}

struct Link {
    dest: Destination,
    target: String,
}

impl Link {
    fn publish(self) -> files::Result<()> {
        let dest = self.dest;
        native::check_parent(&dest.path, &dest.directory.handle)?;
        if let Some(old) = dest.existing {
            // The literal target matched during preparation. Only the original link can be skipped.
            return verify_version(&old, &fs::symlink_metadata(dest.path)?);
        }
        let name = dest.path.file_name().ok_or(Error::PermissionDenied)?;
        symlinkat(self.target.as_str(), &dest.directory.handle, name)?;
        Ok(())
    }
}

#[derive(Default)]
struct Prepared {
    files: Vec<PreparedFile>,
    links: Vec<Link>,
    finished: Vec<Directory>,
}

impl Tree {
    fn target(&mut self, name: String) -> files::Result<Target> {
        if let Some(root) = self.root.take() {
            if !name.is_empty() {
                return Err(Error::BadRequest("Expected the transfer root"));
            }
            native::check_parent(&root.entry.path, &root.entry.directory.handle)?;
            return Ok(root);
        }
        let dir = self
            .stack
            .last_mut()
            .ok_or(Error::BadRequest("Unexpected second root"))?;
        check_name(&name)?;
        check_location(&dir.path, &dir.destination.handle)?;
        let path = dir.path.join(&name);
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
        Target::inspect(path, dir.destination.clone())
    }

    fn prepare(
        &mut self,
        entries: Vec<Entry>,
        batch: &mut Prepared,
        cancelled: &CancellationToken,
    ) -> files::Result<()> {
        let mut previous = None;
        for entry in entries {
            match entry {
                Entry::Directory(name, directory) => {
                    let attrs = directory.attributes()?;
                    if self.stack.len() >= MAX_DEPTH {
                        return Err(Error::BadRequest("Directory tree exceeds depth limit"));
                    }
                    let dir = self.target(name)?.directory(attrs, cancelled)?;
                    self.stack.push(dir);
                }
                Entry::Leave => {
                    let mut dir = self
                        .stack
                        .pop()
                        .ok_or(Error::BadRequest("Unexpected directory end"))?;
                    for name in dir.names.drain() {
                        self.names_size -= name.len() + 48;
                    }
                    batch.finished.push(dir);
                }
                Entry::Link(name, target) => batch.links.push(self.target(name)?.link(target)?),
                Entry::File(name, file) => {
                    previous = Some(file);
                    batch.files.push(self.target(name)?.file(file)?);
                }
                Entry::SameAttrs(name, size) => {
                    let mut file =
                        previous.ok_or(Error::BadRequest("Missing tree file attributes"))?;
                    file.stamp.size = size;
                    batch.files.push(self.target(name)?.file(file)?);
                }
            }
        }
        Ok(())
    }
}

impl Prepared {
    fn requests(&self) -> files::Result<Requests> {
        let mut requests = Requests::default();
        let mut linked = HashSet::new();
        for (index, file) in self.files.iter().enumerate() {
            // A comparison may still turn into a skip. Check only confirmed copies.
            if file.decision == Plan::Copy
                && let Some(old) = &file.dest.existing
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
            match file.decision {
                Plan::Copy => requests.copy.push(index),
                Plan::Compare => requests.compare.push(index),
                Plan::Skip => {}
            }
        }
        Ok(requests)
    }

    async fn transfer(
        mut self,
        io: &mut (impl AsyncRead + AsyncWrite + Unpin),
        caches: Option<&super::Caches>,
        stats: &mut Stats,
        directory_limit: usize,
    ) -> Result<(), TransferError> {
        frame::write_json(io, &self.requests()?).await?;
        // Read every digest before treating further input as a premature payload.
        let mut comparisons = Vec::new();
        for file in &mut self.files {
            if file.decision == Plan::Compare {
                let mut hash = [0; 32];
                io.read_exact(&mut hash).await?;
                comparisons.push((file, hash));
            }
        }
        if !comparisons.is_empty() {
            stats.comparison_batches += 1;
            for (file, hash) in comparisons {
                let local =
                    stream::scan_while_connected(io, stream::destination_digest(&file.dest))
                        .await?;
                // A missing or unreadable basis requires a staged copy.
                file.decision = if local == Some(hash) {
                    Plan::Skip
                } else {
                    Plan::Copy
                };
            }
            frame::write_json(io, &self.requests()?).await?;
        }

        let mut skipped = Vec::new();
        let mut copies = Vec::new();
        for file in self.files {
            if file.decision == Plan::Skip {
                skipped.push(file.dest);
            } else {
                copies.push(file);
            }
        }

        let mut batches = data_batches(copies, |file| file.size)
            .into_iter()
            .peekable();
        let mut prefetched = None;
        while let Some(batch) = batches.next() {
            let size: u64 = batch.iter().map(|file| file.size).sum();
            let count = batch.len();
            let pending = if count == 1 && !super::packed(size) {
                let file = batch
                    .into_iter()
                    .next()
                    .ok_or(Error::BadRequest("Missing tree file"))?;
                let mut stage = file.dest.stage(None).await?;
                stream::read_data(io, &mut stage, file.size).await?;
                stats.payload_bytes += size;
                Pending::Single(Box::new(stage), file.attrs)
            } else {
                let (mut data, encoded_len) = match prefetched.take() {
                    Some(block) => block,
                    None => read_block(io, size as usize).await?,
                };
                stats.payload_bytes += encoded_len;
                let files = batch
                    .into_iter()
                    .map(|file| {
                        let bytes = data.split_to(file.size as usize);
                        (file.dest, file.attrs, bytes)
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
                pending,
                skipped: std::mem::take(&mut skipped),
                links: if last {
                    std::mem::take(&mut self.links)
                } else {
                    Vec::new()
                },
                finished: if last {
                    std::mem::take(&mut self.finished)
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
                let ((), received) = tokio::try_join!(
                    async {
                        commit.publish(caches, stats).await?;
                        frame::write_json(&mut writer, &stream::COMMITTED).await?;
                        Ok::<_, TransferError>(())
                    },
                    async {
                        Ok::<_, TransferError>(if super::packed(next_size) {
                            Some(read_block(&mut reader, next_size as usize).await)
                        } else {
                            None
                        })
                    }
                )?;
                prefetched = received.transpose()?;
            } else {
                commit.publish(caches, stats).await?;
            }
        }
        Ok(())
    }
}

async fn read_block(
    io: &mut (impl AsyncRead + Unpin),
    expected: usize,
) -> Result<(Bytes, u64), TransferError> {
    let size = if super::packed(expected as u64) {
        io.read_u32().await? as usize
    } else {
        expected
    };
    if (size == 0 && expected != 0) || size > expected {
        return Err(Error::BadRequest("Invalid tree block size").into());
    }
    let mut wire = vec![0; size];
    io.read_exact(&mut wire).await?;
    if size == expected {
        return Ok((wire.into(), size as u64));
    }
    let bytes = tokio::task::spawn_blocking(move || zstd::bulk::decompress(&wire, expected))
        .await
        .map_err(io::Error::other)??;
    if bytes.len() != expected {
        return Err(Error::BadRequest("Incorrect tree block length").into());
    }
    Ok((bytes.into(), size as u64))
}

enum Pending {
    Single(Box<Upload>, FileAttributes),
    Buffered(Vec<native::BufferedFile>),
}

// A lone low-limit receiver can borrow the second receiver's headroom
// for local writeback. Never hold the exclusive guard across network I/O.
static SECOND_RECEIVER: tokio::sync::RwLock<()> = tokio::sync::RwLock::const_new(());
const SHARED_PUBLICATIONS: usize = 2;

impl Pending {
    async fn publish(self, directory_limit: usize) -> files::Result<()> {
        let files = match self {
            Self::Single(stage, attrs) => return stage.finish(Some(attrs)).await.map(|_| ()),
            Self::Buffered(files) => files,
        };
        let borrowed =
            if directory_limit == super::LOW_DIRECTORIES && files.len() > SHARED_PUBLICATIONS {
                SECOND_RECEIVER.try_write().ok()
            } else {
                None
            };
        let publications = if directory_limit <= super::LOW_DIRECTORIES && borrowed.is_none() {
            SHARED_PUBLICATIONS
        } else {
            48
        };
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
                    if let Err(error) = native::publish_group(group.drain(..), cancelled) {
                        queue.lock().unwrap_or_else(|err| err.into_inner()).clear();
                        return Err(error);
                    }
                }
            })
        });
        join_all(jobs).await.into_iter().collect()
    }
}

struct Commit {
    directory_limit: usize,
    pending: Pending,
    skipped: Vec<Destination>,
    links: Vec<Link>,
    finished: Vec<Directory>,
}

const WRITEBACK_GROUP: usize = 16;

impl Commit {
    async fn publish(self, caches: Option<&super::Caches>, stats: &mut Stats) -> files::Result<()> {
        stats.skipped += self.skipped.len() as u64;
        stats.files += self.skipped.len() as u64;
        if !self.skipped.is_empty() {
            tokio::task::spawn_blocking(move || {
                for dest in self.skipped {
                    let old = dest
                        .existing
                        .ok_or(Error::BadRequest("Cannot skip a missing file"))?;
                    verify_version(&old, &fs::symlink_metadata(dest.path)?)?;
                }
                Ok::<_, Error>(())
            })
            .await
            .map_err(io::Error::other)??;
        }
        self.pending.publish(self.directory_limit).await?;
        let caches = caches.cloned();
        native::run_change(move |cancelled| {
            for link in self.links {
                native::check_active(cancelled)?;
                link.publish()?;
            }
            for dir in self.finished {
                native::check_active(cancelled)?;
                dir.finish()?;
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
    let mut stats = Stats::default();
    loop {
        let mut prepared = Prepared::default();
        let mut total = 0;
        let mut directories = tree.stack.len();
        loop {
            let entries = match frame::read_json(io).await? {
                Batch::Failure { scan_error } => return Err(TransferError::Rejected(scan_error)),
                Batch::Entries(entries) => entries,
            };
            let len = entries.len();
            directories += entries
                .iter()
                .filter(|e| matches!(e, Entry::Directory(..)))
                .count();
            if len == 0 || len > MAX_ENTRIES || directories > directory_limit {
                return Err(Error::BadRequest("Invalid tree batch size").into());
            }
            (tree, prepared) = native::run_change(move |cancelled| {
                tree.prepare(entries, &mut prepared, cancelled)?;
                Ok((tree, prepared))
            })
            .await?;
            stats.manifest_frames += 1;
            total += len;
            if !more_frames(
                len,
                total,
                !tree.stack.is_empty(),
                directories < directory_limit,
            ) {
                break;
            }
        }
        stats.manifest_windows += 1;
        prepared
            .transfer(io, caches, &mut stats, directory_limit)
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
