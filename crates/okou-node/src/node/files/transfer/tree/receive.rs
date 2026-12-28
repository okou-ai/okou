use super::{
    Conflict, Decision, Entry, Error, MAX_BYTES, MAX_DEPTH, MAX_ENTRIES, ResponseFrame, Stats,
    TransferError, check_location, check_name, files, frame, native, stream,
};
use crate::node::files::transfer::{Destination, FileAttributes, Offer, Plan, verify_version};
use futures_util::{StreamExt, TryStreamExt};
use rustix::fs::{Mode, OFlags, mkdirat, openat, readlinkat, symlinkat};
use serde::Deserialize;
use std::{collections::HashSet, fs, io, os::unix::fs::MetadataExt, path::PathBuf};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite};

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

struct Tree {
    root: Option<PathBuf>,
    stack: Vec<Directory>,
    names_size: usize,
}

struct Link {
    parent: fs::File,
    path: PathBuf,
    target: String,
}

impl Link {
    fn publish(self) -> files::Result<()> {
        let name = self.path.file_name().ok_or(Error::PermissionDenied)?;
        check_location(
            self.path.parent().ok_or(Error::PermissionDenied)?,
            &self.parent,
        )?;
        match symlinkat(self.target.as_str(), &self.parent, name) {
            Ok(()) => Ok(()),
            Err(rustix::io::Errno::EXIST)
                if readlinkat(&self.parent, name, Vec::new())
                    .is_ok_and(|s| s.as_bytes() == self.target.as_bytes()) =>
            {
                Ok(())
            }
            Err(err) => Err(err.into()),
        }
    }
}

#[derive(Default)]
struct Pending {
    files: Vec<(Destination, Offer)>,
    links: Vec<Link>,
    finished: Vec<Directory>,
}

impl Tree {
    fn target(&mut self, name: String) -> files::Result<(PathBuf, fs::File)> {
        if let Some(path) = self.root.take() {
            if !name.is_empty() {
                return Err(Error::BadRequest("Expected the transfer root"));
            }
            let parent = native::pin_destination(&path)?;
            return Ok((path, parent));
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
        #[cfg(target_os = "macos")]
        let name = name.to_lowercase();
        // Account for both the allocation and hash entry in open directories.
        self.names_size += name.len() + 48;
        if self.names_size > 32 * 1024 * 1024 {
            return Err(Error::BadRequest("Too many names in open directories"));
        }
        if !dir.names.insert(name) {
            return Err(Error::Conflict(Conflict::AmbiguousName));
        }
        Ok((path, dir.handle.try_clone()?))
    }

    fn prepare(&mut self, entries: Vec<Entry>) -> files::Result<Pending> {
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
                    let (path, parent) = self.target(name)?;
                    let leaf = path.file_name().ok_or(Error::PermissionDenied)?;
                    let created = match mkdirat(&parent, leaf, attrs.mode | Mode::RWXU) {
                        Ok(()) => true,
                        Err(rustix::io::Errno::EXIST) => false,
                        Err(e) => return Err(e.into()),
                    };
                    let handle = openat(
                        &parent,
                        leaf,
                        OFlags::RDONLY | OFlags::CLOEXEC | OFlags::DIRECTORY | OFlags::NOFOLLOW,
                        Mode::empty(),
                    )?
                    .into();
                    check_location(&path, &handle)?;
                    self.stack.push(Directory {
                        path,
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
                    let (path, parent) = self.target(name)?;
                    pending.links.push(Link {
                        path,
                        parent,
                        target,
                    });
                }
                Entry::File { name, file } => {
                    file.attributes()?;
                    let (path, directory) = self.target(name)?;
                    let existing = match fs::symlink_metadata(&path) {
                        Ok(meta) if meta.is_file() => Some(meta),
                        Ok(_) => {
                            return Err(Error::BadRequest("Destination is not a regular file"));
                        }
                        Err(err) if err.kind() == io::ErrorKind::NotFound => None,
                        Err(err) => return Err(err.into()),
                    };
                    pending.files.push((
                        Destination {
                            path,
                            directory,
                            existing,
                        },
                        file,
                    ));
                }
            }
        }
        Ok(pending)
    }
}

// A sequential provider can return no basis. A missing or unreadable basis
// always means a regular staged copy, never a metadata-only guess.
async fn compare(dest: &Destination, hash: [u8; 32]) -> Result<Decision, TransferError> {
    let old = dest
        .existing
        .as_ref()
        .ok_or(Error::BadRequest("Missing comparison file"))?;
    Ok(
        if stream::destination_digest(&dest.path, old).await? == Some(hash) {
            Decision::Skip
        } else {
            Decision::Copy
        },
    )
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
    for dest in skipped {
        let old = dest
            .existing
            .ok_or(Error::BadRequest("Cannot skip a missing file"))?;
        verify_version(&old, &tokio::fs::symlink_metadata(dest.path).await?)?;
    }
    // Each file keeps its own precondition and sync. A later failure cannot
    // roll back an already published sibling.
    let mut commits = futures_util::stream::iter(staged)
        .map(|(stage, file)| async move {
            stage.finish(Some(file.attributes()?)).await?;
            Ok::<_, Error>(file.stamp.size)
        })
        .buffer_unordered(PUBLICATIONS);
    while let Some(bytes) = commits.try_next().await? {
        stats.bytes += bytes;
    }
    let caches = caches.cloned();
    tokio::task::spawn_blocking(move || {
        for link in pending.links {
            link.publish()?;
        }
        for dir in pending.finished {
            dir.finish()?;
        }
        if let Some(caches) = caches {
            caches.invalidate();
        }
        Ok::<_, Error>(())
    })
    .await
    .map_err(io::Error::other)??;
    stats.batches += 1;
    Ok(())
}

async fn receive(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    path: PathBuf,
    caches: Option<&super::Caches>,
) -> Result<Stats, TransferError> {
    let mut tree = Tree {
        root: Some(path),
        stack: Vec::new(),
        names_size: 0,
    };
    let mut stats = Stats::default();
    loop {
        let entries = match frame::read_json(io).await? {
            Batch::Failure { scan_error } => return Err(TransferError::Rejected(scan_error)),
            Batch::Entries(entries) => entries,
        };
        let (next, pending) =
            tokio::task::spawn_blocking(move || tree.prepare(entries).map(|p| (tree, p)))
                .await
                .map_err(io::Error::other)??;
        tree = next;
        receive_batch(io, pending, caches, &mut stats).await?;
        frame::write_json(io, &stream::COMMITTED).await?;
        if tree.stack.is_empty() {
            return Ok(stats);
        }
    }
}

pub(super) async fn tree(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    path: PathBuf,
    caches: Option<&super::Caches>,
) -> Result<Stats, TransferError> {
    let result = receive(&mut io, path, caches).await;
    if let Err(error) = &result {
        let failed = serde_json::json!({"code":"transfer_failed","message":error.to_string(),"partial":true});
        let _ = frame::write_json(&mut io, &stream::Receipt::Failure { failed }).await;
    }
    result
}
