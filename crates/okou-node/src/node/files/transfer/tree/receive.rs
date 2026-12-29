use super::{
    Conflict, Decision, Entry, Error, MAX_BYTES, MAX_DEPTH, MAX_ENTRIES, ResponseFrame, Stats,
    TransferError, check_location, check_name, files, frame, native, stream,
};
use crate::node::files::native::WriteDirectory;
use crate::node::files::transfer::{
    Destination, FileAttributes, Offer, Plan, Stamp, Upload, verify_version,
};
use futures_util::{StreamExt, stream::FuturesUnordered};
use rustix::fs::{Mode, OFlags, mkdirat, openat, readlinkat, symlinkat};
use serde::Deserialize;
use std::{collections::HashSet, fs, io, os::unix::fs::MetadataExt, path::PathBuf, sync::Arc};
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
    directory: Option<fs::File>,
}

fn open_directory(entry: &Destination) -> files::Result<fs::File> {
    let leaf = entry.path.file_name().ok_or(Error::PermissionDenied)?;
    Ok(openat(
        &entry.directory.handle,
        leaf,
        OFlags::RDONLY | OFlags::CLOEXEC | OFlags::DIRECTORY | OFlags::NOFOLLOW,
        Mode::empty(),
    )?
    .into())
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
            Some(open_directory(&entry)?)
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
        let created = entry.existing.is_none();
        let handle = match self.directory {
            Some(handle) => handle,
            None if created => {
                let leaf = entry.path.file_name().ok_or(Error::PermissionDenied)?;
                native::check_active(cancelled)?;
                mkdirat(&entry.directory.handle, leaf, attrs.mode | Mode::RWXU)?;
                open_directory(&entry)?
            }
            None => return Err(Error::NotDirectory),
        };
        check_location(&entry.path, &handle)?;
        Ok(Directory {
            path: entry.path,
            destination: Arc::new(WriteDirectory {
                handle,
                pending_mode: created.then_some(attrs.mode),
            }),
            modified: attrs.modified,
            names: HashSet::new(),
        })
    }

    fn file(self, offer: Offer) -> files::Result<PreparedFile> {
        let dest = self.entry.regular_file()?;
        let decision = match offer.stamp.plan(dest.existing.as_ref().map(Stamp::from)) {
            Plan::Copy => Decision::Copy,
            Plan::Skip => Decision::Skip,
            Plan::Compare => Decision::Compare,
        };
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
    decision: Decision,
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
        cancelled: &CancellationToken,
    ) -> files::Result<Prepared> {
        if entries.is_empty()
            || entries.len() > MAX_ENTRIES
            || (entries.len() > 1
                && entries
                    .iter()
                    .fold(0u64, |sum, e| sum.saturating_add(e.bytes()))
                    > MAX_BYTES)
        {
            return Err(Error::BadRequest("Invalid tree batch size"));
        }
        let mut batch = Prepared::default();
        for entry in entries {
            match entry {
                Entry::Directory { name, directory } => {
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
                Entry::Link { name, target } => batch.links.push(self.target(name)?.link(target)?),
                Entry::File { name, file } => batch.files.push(self.target(name)?.file(file)?),
            }
        }
        Ok(batch)
    }
}

impl Prepared {
    fn decisions(&self) -> files::Result<ResponseFrame> {
        let mut decisions = Vec::with_capacity(self.files.len());
        let mut linked = HashSet::new();
        for file in &self.files {
            // A comparison may still turn into a skip. Check only confirmed copies.
            if file.decision == Decision::Copy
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
            decisions.push(file.decision);
        }
        Ok(ResponseFrame::Decisions { decisions })
    }

    async fn transfer(
        mut self,
        io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    ) -> Result<Commit, TransferError> {
        frame::write_json(io, &self.decisions()?).await?;
        // Read every digest before treating further input as a premature payload.
        let mut comparisons = Vec::new();
        for file in &mut self.files {
            if file.decision == Decision::Compare {
                let mut hash = [0; 32];
                io.read_exact(&mut hash).await?;
                comparisons.push((file, hash));
            }
        }
        if !comparisons.is_empty() {
            for (file, hash) in comparisons {
                let local =
                    stream::scan_while_connected(io, stream::destination_digest(&file.dest))
                        .await?;
                // A missing or unreadable basis requires a staged copy.
                file.decision = if local == Some(hash) {
                    Decision::Skip
                } else {
                    Decision::Copy
                };
            }
            frame::write_json(io, &self.decisions()?).await?;
        }

        let mut staged = Vec::new();
        let mut skipped = Vec::new();
        for file in self.files {
            if file.decision == Decision::Skip {
                skipped.push(file.dest);
            } else {
                let mut stage = file.dest.stage(None).await?;
                stream::read_data(io, &mut stage, file.size).await?;
                staged.push((stage, file.attrs, file.size));
            }
        }
        if frame::read_json::<String>(io).await? != stream::COMMIT {
            return Err(Error::BadRequest("Expected tree commit after source verification").into());
        }
        Ok(Commit {
            staged,
            skipped,
            links: self.links,
            finished: self.finished,
        })
    }
}

struct Commit {
    staged: Vec<(Upload, FileAttributes, u64)>,
    skipped: Vec<Destination>,
    links: Vec<Link>,
    finished: Vec<Directory>,
}

const PUBLICATIONS: usize = 4;

impl Commit {
    async fn publish(self, caches: Option<&super::Caches>, stats: &mut Stats) -> files::Result<()> {
        stats.skipped += self.skipped.len() as u64;
        stats.files += (self.skipped.len() + self.staged.len()) as u64;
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
        let mut files = self
            .staged
            .into_iter()
            .map(|(stage, attrs, size)| async move {
                stage.finish(Some(attrs)).await?;
                Ok::<_, Error>(size)
            });
        let mut commits: FuturesUnordered<_> = files.by_ref().take(PUBLICATIONS).collect();
        while let Some(result) = commits.next().await {
            match result {
                Ok(bytes) => stats.bytes += bytes,
                Err(error) => {
                    // A blocking rename can outlive its future. Stop scheduling new
                    // files and settle in-flight writes before reporting partial success.
                    while commits.next().await.is_some() {}
                    return Err(error);
                }
            }
            if let Some(next) = files.next() {
                commits.push(next);
            }
        }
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
) -> Result<Stats, TransferError> {
    let mut tree = Tree {
        root: Some(root),
        stack: Vec::new(),
        names_size: 0,
    };
    let mut stats = Stats::default();
    loop {
        let entries = match frame::read_json(io).await? {
            Batch::Failure { scan_error } => return Err(TransferError::Rejected(scan_error)),
            Batch::Entries(entries) => entries,
        };
        let (next, batch) = native::run_change(move |cancelled| {
            let batch = tree.prepare(entries, cancelled)?;
            Ok((tree, batch))
        })
        .await?;
        tree = next;
        let commit = batch.transfer(io).await?;
        commit.publish(caches, &mut stats).await?;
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
) -> Result<Stats, TransferError> {
    let result = receive(&mut io, root, caches).await;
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
