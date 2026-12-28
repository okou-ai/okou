use super::{
    Decision, Entry, Error, MAX_BYTES, MAX_DEPTH, MAX_ENTRIES, MAX_HEADER_BYTES, Offer,
    ResponseFrame, Stats, TransferError, check_name, files, frame, native, stream,
};
use crate::node::files::transfer::{LocalFile, verify_version};
use rustix::fs::{Dir, Mode, OFlags, openat, readlinkat};
use std::{
    fs, io,
    os::fd::{AsFd, BorrowedFd},
    path::PathBuf,
};
use tokio::io::{AsyncRead, AsyncSeekExt, AsyncWrite, AsyncWriteExt};

struct Directory {
    entries: Dir,
    path: PathBuf,
    meta: fs::Metadata,
}

struct Item {
    entry: Entry,
    path: PathBuf,
    meta: fs::Metadata,
    source: Option<LocalFile>,
}

struct Walk {
    root: Option<PathBuf>,
    stack: Vec<Directory>,
    pending: Option<Item>,
}

impl Walk {
    fn next(&mut self) -> files::Result<Option<Item>> {
        if let Some(item) = self.pending.take() {
            return Ok(Some(item));
        }
        if let Some(path) = self.root.take() {
            let parent = native::pin_destination(&path)?;
            return Self::open(&mut self.stack, parent.as_fd(), path, String::new()).map(Some);
        }
        let Some(dir) = self.stack.last_mut() else {
            return Ok(None);
        };
        for child in dir.entries.by_ref() {
            let child = child?;
            let name = child
                .file_name()
                .to_str()
                .map_err(|_| Error::BadRequest("Non-UTF-8 entry name"))?;
            if matches!(name, "." | "..") {
                continue;
            }
            check_name(name)?;
            let path = dir.path.join(name);
            let fd = rustix::io::dup(dir.entries.fd()?)?;
            return Self::open(&mut self.stack, fd.as_fd(), path, name.to_owned()).map(Some);
        }
        let dir = self.stack.pop().ok_or(Error::NotDirectory)?;
        Ok(Some(Item {
            entry: Entry::Leave,
            path: dir.path,
            meta: dir.meta,
            source: None,
        }))
    }

    fn open(
        stack: &mut Vec<Directory>,
        parent: BorrowedFd<'_>,
        path: PathBuf,
        name: String,
    ) -> files::Result<Item> {
        let meta = fs::symlink_metadata(&path)?;
        let leaf = path.file_name().ok_or(Error::PermissionDenied)?;
        let mut source = None;
        let entry = if meta.is_symlink() {
            let target = readlinkat(parent, leaf, Vec::new())?
                .into_string()
                .map_err(|_| Error::BadRequest("Non-UTF-8 link target"))?;
            Entry::Link { name, target }
        } else if meta.is_dir() || meta.is_file() {
            // A child can be swapped after enumeration. Never follow a replacement link.
            let opened: fs::File = openat(
                parent,
                leaf,
                OFlags::RDONLY | OFlags::NONBLOCK | OFlags::NOFOLLOW | OFlags::CLOEXEC,
                Mode::empty(),
            )?
            .into();
            super::check_location(&path, &opened)?;
            verify_version(&meta, &opened.metadata()?)?;
            let offer = Offer::from(&meta);
            if meta.is_dir() {
                if stack.len() >= MAX_DEPTH {
                    return Err(Error::BadRequest("Directory tree exceeds depth limit"));
                }
                stack.push(Directory {
                    entries: Dir::new(opened)?,
                    path: path.clone(),
                    meta: meta.clone(),
                });
                Entry::Directory {
                    name,
                    directory: offer,
                }
            } else {
                if meta.len() == 0 && std::io::Read::read(&mut &opened, &mut [0])? != 0 {
                    return Err(Error::Unsupported);
                }
                source = Some(LocalFile {
                    file: tokio::fs::File::from_std(opened),
                    meta: meta.clone(),
                });
                Entry::File { name, file: offer }
            }
        } else {
            return Err(Error::BadRequest("Unsupported entry in transfer tree"));
        };
        Ok(Item {
            entry,
            path,
            meta,
            source,
        })
    }

    // Keep at most one lookahead item. A single larger file is still streamed.
    fn batch(&mut self) -> files::Result<Vec<Item>> {
        let mut items = Vec::new();
        let mut bytes = 0u64;
        let mut control = 2;
        while items.len() < MAX_ENTRIES && bytes < MAX_BYTES {
            let Some(item) = self.next()? else { break };
            let len = serde_json::to_vec(&item.entry)
                .map_err(io::Error::other)?
                .len();
            control += len + usize::from(!items.is_empty());
            if control > MAX_HEADER_BYTES
                || (!items.is_empty() && item.entry.bytes() > MAX_BYTES - bytes)
            {
                if items.is_empty() {
                    return Err(Error::BadRequest("Tree entry too large"));
                }
                self.pending = Some(item);
                break;
            }
            bytes += item.entry.bytes();
            items.push(item);
        }
        Ok(items)
    }

    async fn advance(mut self) -> Result<(Self, Vec<Item>), TransferError> {
        Ok(
            tokio::task::spawn_blocking(move || self.batch().map(|items| (self, items)))
                .await
                .map_err(io::Error::other)??,
        )
    }
}

async fn data(
    writer: &mut (impl AsyncWrite + Unpin),
    items: &mut [Item],
    decisions: Vec<Decision>,
    stats: &mut Stats,
) -> Result<(), TransferError> {
    let mut decisions = decisions.into_iter();
    for item in items {
        let Some(source) = &mut item.source else {
            continue;
        };
        stats.files += 1;
        let skip = match decisions.next() {
            Some(Decision::Skip) => true,
            Some(Decision::Copy) => false,
            _ => return Err(Error::BadRequest("Invalid tree decision").into()),
        };
        if skip {
            stats.skipped += 1;
        } else {
            stream::copy(source, writer).await?;
            stats.bytes += item.meta.len();
        }
    }
    if decisions.next().is_some() {
        return Err(Error::BadRequest("Unexpected tree decision").into());
    }
    writer.flush().await?;
    Ok(())
}

async fn read_decisions(io: &mut (impl AsyncRead + Unpin)) -> Result<Vec<Decision>, TransferError> {
    match frame::read_json(io).await? {
        ResponseFrame::Decisions { decisions } => Ok(decisions),
        ResponseFrame::Failure { failed } => Err(TransferError::Rejected(failed.to_string())),
    }
}

fn entries(items: &[Item]) -> Vec<&Entry> {
    items.iter().map(|item| &item.entry).collect()
}

async fn send_batch(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    mut items: Vec<Item>,
    mut decisions: Vec<Decision>,
    next: &[Item],
    stats: &mut Stats,
) -> Result<(), TransferError> {
    let files = items.iter_mut().filter_map(|i| i.source.as_mut());
    if decisions.len() != files.count() {
        return Err(Error::BadRequest("Wrong tree decision count").into());
    }
    let mut hashes = Vec::new();
    for (source, decision) in items
        .iter_mut()
        .filter_map(|i| i.source.as_mut())
        .zip(&decisions)
    {
        let plan = Offer::from(&source.meta).stamp.on_match();
        match decision {
            Decision::Copy => {}
            Decision::Skip if matches!(plan, super::super::Plan::Skip) => {}
            Decision::Compare if matches!(plan, super::super::Plan::Compare) => {
                let hash = stream::scan_while_connected(
                    io,
                    stream::digest(&mut source.file, source.meta.len()),
                )
                .await?;
                source.file.rewind().await?;
                hashes.extend_from_slice(&hash);
            }
            _ => return Err(Error::BadRequest("Invalid tree comparison").into()),
        }
    }
    if !hashes.is_empty() {
        io.write_all(&hashes).await?;
        io.flush().await?;
        let checked = read_decisions(io).await?;
        if checked.len() != decisions.len()
            || checked.iter().zip(&decisions).any(|(new, old)| {
                *new == Decision::Compare || (*old != Decision::Compare && new != old)
            })
        {
            return Err(Error::BadRequest("Invalid tree comparison response").into());
        }
        decisions = checked;
    }
    let (reader, mut writer) = tokio::io::split(io);
    stream::commit(
        reader,
        async {
            data(&mut writer, &mut items, decisions, stats).await?;
            // Recheck even metadata and digest skips before authorizing publication.
            tokio::task::spawn_blocking(move || {
                for item in items {
                    verify_version(&item.meta, &fs::symlink_metadata(item.path)?)?;
                }
                Ok::<_, Error>(())
            })
            .await
            .map_err(io::Error::other)??;
            Ok(writer)
        },
        (!next.is_empty()).then(|| entries(next)),
    )
    .await?;
    stats.batches += 1;
    Ok(())
}

pub(super) async fn tree(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    path: PathBuf,
) -> Result<Stats, TransferError> {
    let walk = Walk {
        root: Some(path),
        stack: Vec::new(),
        pending: None,
    };
    let mut stats = Stats::default();
    let mut next = walk.advance().await;
    loop {
        let (walk, batch) = match next {
            Ok(next) => next,
            Err(error) => {
                // This is a control boundary, so the receiver can distinguish an
                // incomplete scan from normal completion of the root.
                let _ =
                    frame::write_json(&mut io, &serde_json::json!({"scanError":error.to_string()}))
                        .await;
                return Err(error);
            }
        };
        if batch.is_empty() {
            return Ok(stats);
        }
        if stats.batches == 0 {
            frame::write_json(&mut io, &entries(&batch)).await?;
        }
        // Enumerate one batch ahead during the decision round trip. Send
        // that offer while this batch is syncing at the receiver.
        let (decisions, following) = tokio::join!(read_decisions(&mut io), walk.advance());
        let ahead = following
            .as_ref()
            .map_or(&[][..], |(_, items)| items.as_slice());
        send_batch(&mut io, batch, decisions?, ahead, &mut stats).await?;
        next = following;
    }
}
