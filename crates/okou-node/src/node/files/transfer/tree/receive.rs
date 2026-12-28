use super::{
    Conflict, Decision, Entry, Error, MAX_BYTES, MAX_DEPTH, MAX_ENTRIES, ResponseFrame, Stats,
    TransferError, check_location, check_name, files, frame, native, stream,
};
use crate::node::files::transfer::{Destination, FileAttributes, Offer, Plan, verify_version};
use futures_util::{StreamExt, stream::FuturesUnordered};
use rustix::fs::{Mode, OFlags, mkdirat, openat, readlinkat, symlinkat};
use serde::Deserialize;
use std::{collections::HashSet, fs, io, os::unix::fs::MetadataExt, path::PathBuf};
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
    handle: fs::File,
    attrs: FileAttributes,
    created: bool,
    names: HashSet<String>,
}

impl Directory {
    fn finish(self) -> files::Result<()> {
        check_location(&self.path, &self.handle)?;
        self.handle.set_modified(self.attrs.modified)?;
        if self.created {
            // Narrow the temporary owner access after the last child, retaining umask.
            let allowed = Mode::from_raw_mode(self.handle.metadata()?.mode() as _);
            rustix::fs::fchmod(&self.handle, self.attrs.mode & allowed)?;
        }
        Ok(())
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
        &entry.directory,
        leaf,
        OFlags::RDONLY | OFlags::CLOEXEC | OFlags::DIRECTORY | OFlags::NOFOLLOW,
        Mode::empty(),
    )?
    .into())
}

impl Target {
    pub(super) async fn pin(path: PathBuf) -> files::Result<Self> {
        tokio::task::spawn_blocking(move || {
            let parent = native::pin_destination(&path)?;
            Self::inspect(path, parent)
        })
        .await
        .map_err(io::Error::from)?
    }

    fn inspect(path: PathBuf, parent: fs::File) -> files::Result<Self> {
        let entry = Destination::inspect_in(path, parent)?;
        let directory = if entry.existing.as_ref().is_some_and(fs::Metadata::is_dir) {
            Some(open_directory(&entry)?)
        } else {
            None
        };
        Ok(Self { entry, directory })
    }
}

struct Tree {
    root: Option<Target>,
    stack: Vec<Directory>,
    names_size: usize,
}

struct Link {
    dest: Destination,
    target: String,
}

impl Link {
    fn publish(self) -> files::Result<()> {
        let dest = self.dest;
        let name = dest.path.file_name().ok_or(Error::PermissionDenied)?;
        native::check_parent(&dest.path, &dest.directory)?;
        if let Some(old) = dest.existing {
            // An existing link can only be skipped. Never recreate it after a deletion.
            if !old.is_symlink()
                || readlinkat(&dest.directory, name, Vec::new())?.as_bytes()
                    != self.target.as_bytes()
            {
                return Err(Error::Conflict(Conflict::AlreadyExists));
            }
            return verify_version(&old, &fs::symlink_metadata(dest.path)?);
        }
        symlinkat(self.target.as_str(), &dest.directory, name)?;
        Ok(())
    }
}

#[derive(Default)]
struct Pending {
    files: Vec<(Destination, Offer)>,
    links: Vec<Link>,
    finished: Vec<Directory>,
}

impl Tree {
    fn target(&mut self, name: String) -> files::Result<Target> {
        if let Some(root) = self.root.take() {
            if !name.is_empty() {
                return Err(Error::BadRequest("Expected the transfer root"));
            }
            native::check_parent(&root.entry.path, &root.entry.directory)?;
            return Ok(root);
        }
        let dir = self
            .stack
            .last_mut()
            .ok_or(Error::BadRequest("Unexpected second root"))?;
        check_name(&name)?;
        check_location(&dir.path, &dir.handle)?;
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
        Target::inspect(path, dir.handle.try_clone()?)
    }

    fn prepare(
        &mut self,
        entries: Vec<Entry>,
        cancelled: &CancellationToken,
    ) -> files::Result<Pending> {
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
        let mut pending = Pending::default();
        for entry in entries {
            match entry {
                Entry::Directory { name, directory } => {
                    let attrs = directory.attributes()?;
                    if self.stack.len() >= MAX_DEPTH {
                        return Err(Error::BadRequest("Directory tree exceeds depth limit"));
                    }
                    let Target { entry, directory } = self.target(name)?;
                    let created = entry.existing.is_none();
                    let handle = if let Some(handle) = directory {
                        handle
                    } else {
                        if !created {
                            return Err(Error::NotDirectory);
                        }
                        let leaf = entry.path.file_name().ok_or(Error::PermissionDenied)?;
                        native::check_active(cancelled)?;
                        mkdirat(&entry.directory, leaf, attrs.mode | Mode::RWXU)?;
                        open_directory(&entry)?
                    };
                    check_location(&entry.path, &handle)?;
                    self.stack.push(Directory {
                        path: entry.path,
                        handle,
                        attrs,
                        created,
                        names: HashSet::new(),
                    });
                }
                Entry::Leave => {
                    let mut dir = self
                        .stack
                        .pop()
                        .ok_or(Error::BadRequest("Unexpected directory end"))?;
                    for name in dir.names.drain() {
                        self.names_size -= name.len() + 48;
                    }
                    pending.finished.push(dir);
                }
                Entry::Link { name, target } => {
                    pending.links.push(Link {
                        dest: self.target(name)?.entry,
                        target,
                    });
                }
                Entry::File { name, file } => {
                    file.attributes()?;
                    pending
                        .files
                        .push((self.target(name)?.entry.regular_file()?, file));
                }
            }
        }
        Ok(pending)
    }
}

// A sequential provider can return no basis. A missing or unreadable basis
// always means a regular staged copy, never a metadata-only guess.
async fn compare(dest: &Destination, hash: [u8; 32]) -> Result<Decision, TransferError> {
    Ok(if stream::destination_digest(dest).await? == Some(hash) {
        Decision::Skip
    } else {
        Decision::Copy
    })
}

async fn decide(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    pending: &Pending,
) -> Result<Vec<Decision>, TransferError> {
    let mut decisions: Vec<_> = pending
        .files
        .iter()
        .map(|(dest, file)| {
            match file
                .stamp
                .plan(dest.existing.as_ref().map(super::super::Stamp::from))
            {
                Plan::Copy => Decision::Copy,
                Plan::Skip => Decision::Skip,
                Plan::Compare => Decision::Compare,
            }
        })
        .collect();
    frame::write_json(
        io,
        &ResponseFrame::Decisions {
            decisions: decisions.clone(),
        },
    )
    .await?;
    if decisions.contains(&Decision::Compare) {
        let mut hashes = Vec::new();
        for decision in &decisions {
            if *decision == Decision::Compare {
                let mut hash = [0; 32];
                io.read_exact(&mut hash).await?;
                hashes.push(hash);
            }
        }
        let mut hashes = hashes.into_iter();
        for ((dest, _), decision) in pending.files.iter().zip(&mut decisions) {
            if *decision == Decision::Compare {
                let hash = hashes
                    .next()
                    .ok_or(Error::BadRequest("Missing file digest"))?;
                *decision = stream::scan_while_connected(io, compare(dest, hash)).await?;
            }
        }
        frame::write_json(
            io,
            &ResponseFrame::Decisions {
                decisions: decisions.clone(),
            },
        )
        .await?;
    }
    Ok(decisions)
}

const PUBLICATIONS: usize = 4;

async fn receive_batch(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    pending: Pending,
    caches: Option<&super::Caches>,
    stats: &mut Stats,
) -> Result<(), TransferError> {
    let decisions = decide(io, &pending).await?;
    let mut staged = Vec::new();
    let mut skipped = Vec::new();
    for ((dest, file), decision) in pending.files.into_iter().zip(decisions) {
        if decision == Decision::Skip {
            skipped.push(dest);
            continue;
        }
        let mut stage = dest.stage(None).await?;
        stream::read_data(io, &mut stage, file.stamp.size).await?;
        staged.push((stage, file));
    }
    if frame::read_json::<String>(io).await? != stream::COMMIT {
        return Err(Error::BadRequest("Expected tree commit after source verification").into());
    }
    stats.skipped += skipped.len() as u64;
    stats.files += (skipped.len() + staged.len()) as u64;
    if !skipped.is_empty() {
        tokio::task::spawn_blocking(move || {
            for dest in skipped {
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
    let mut files = staged.into_iter().map(|(stage, file)| async move {
        stage.finish(Some(file.attributes()?)).await?;
        Ok::<_, Error>(file.stamp.size)
    });
    let mut commits: FuturesUnordered<_> = files.by_ref().take(PUBLICATIONS).collect();
    while let Some(result) = commits.next().await {
        match result {
            Ok(bytes) => stats.bytes += bytes,
            Err(error) => {
                // A blocking rename can outlive its future. Stop scheduling new
                // files and settle in-flight writes before reporting partial success.
                while commits.next().await.is_some() {}
                return Err(error.into());
            }
        }
        if let Some(next) = files.next() {
            commits.push(next);
        }
    }
    let caches = caches.cloned();
    native::run_change(move |cancelled| {
        for link in pending.links {
            native::check_active(cancelled)?;
            link.publish()?;
        }
        for dir in pending.finished {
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
        let (next, pending) = native::run_change(move |cancelled| {
            let pending = tree.prepare(entries, cancelled)?;
            Ok((tree, pending))
        })
        .await?;
        tree = next;
        receive_batch(io, pending, caches, &mut stats).await?;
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
