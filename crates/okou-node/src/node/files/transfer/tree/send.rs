use super::{
    Entry, Error, MAX_DEPTH, MAX_ENTRIES, MAX_HEADER_BYTES, Offer, Requests, ResponseFrame, Stats,
    TransferError, check_name, data_batches, files, frame, more_frames, native, stream,
};
use crate::node::files::transfer::{LocalFile, Plan, verify_version};
use bytes::{Buf, Bytes};
use rustix::fs::{Dir, Mode, OFlags, openat, readlinkat};
use std::{fs, io, os::fd::AsFd, path::PathBuf};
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
    source: Option<fs::File>,
}

impl Item {
    // Tokio keeps the read buffer even after rewind. Pin the descriptor for
    // the window, but keep the Tokio adapter only while reading this file.
    fn take_source(&mut self) -> files::Result<LocalFile> {
        let file = self
            .source
            .take()
            .ok_or(Error::BadRequest("Missing tree file source"))?;
        Ok(LocalFile {
            file: tokio::fs::File::from_std(file),
            meta: self.meta.clone(),
        })
    }
}

struct Walk {
    frame_limit: usize,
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
            return self.open(path, String::new()).map(Some);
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
            return self.open(path, name.to_owned()).map(Some);
        }
        let dir = self.stack.pop().ok_or(Error::NotDirectory)?;
        Ok(Some(Item {
            entry: Entry::Leave,
            path: dir.path,
            meta: dir.meta,
            source: None,
        }))
    }

    fn open(&mut self, path: PathBuf, name: String) -> files::Result<Item> {
        let root_parent;
        let parent = if let Some(dir) = self.stack.last() {
            dir.entries.fd()?
        } else {
            root_parent = native::pin_destination(&path)?;
            root_parent.as_fd()
        };
        let meta = fs::symlink_metadata(&path)?;
        let leaf = path.file_name().ok_or(Error::PermissionDenied)?;
        let mut source = None;
        let entry = if meta.is_symlink() {
            let target = readlinkat(parent, leaf, Vec::new())?
                .into_string()
                .map_err(|_| Error::BadRequest("Non-UTF-8 link target"))?;
            Entry::Link(name, target)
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
                if self.stack.len() >= MAX_DEPTH {
                    return Err(Error::BadRequest("Directory tree exceeds depth limit"));
                }
                self.stack.push(Directory {
                    entries: Dir::new(opened)?,
                    path: path.clone(),
                    meta: meta.clone(),
                });
                Entry::Directory(name, offer)
            } else {
                if meta.len() == 0 && std::io::Read::read(&mut &opened, &mut [0])? != 0 {
                    return Err(Error::Unsupported);
                }
                source = Some(opened);
                Entry::File(name, offer)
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

    fn frame(&mut self) -> files::Result<Vec<Item>> {
        let mut items = Vec::new();
        let mut previous = None;
        let mut control = 2;
        while items.len() < self.frame_limit {
            let Some(mut item) = self.next()? else { break };
            // Size the full record first. A pending file starts a new frame
            // and must carry its own attributes.
            let len = serde_json::to_vec(&item.entry)
                .map_err(io::Error::other)?
                .len();
            control += len + usize::from(!items.is_empty());
            if control > MAX_HEADER_BYTES {
                if items.is_empty() {
                    return Err(Error::BadRequest("Tree entry too large"));
                }
                self.pending = Some(item);
                break;
            }
            if let Entry::File(name, offer) = &mut item.entry {
                let stamp = offer.stamp;
                let attrs = (stamp.mtime, stamp.mtime_ns, offer.mode);
                if previous.replace(attrs) == Some(attrs) {
                    item.entry = Entry::SameAttrs(std::mem::take(name), stamp.size);
                }
            }
            items.push(item);
        }
        Ok(items)
    }

    async fn advance(mut self) -> Result<(Self, Vec<Item>), TransferError> {
        Ok(
            tokio::task::spawn_blocking(move || self.frame().map(|items| (self, items)))
                .await
                .map_err(io::Error::other)??,
        )
    }
}

impl Requests {
    pub(super) fn decisions(self, count: usize) -> files::Result<Vec<Plan>> {
        let mut decisions = vec![Plan::Skip; count];
        for (indices, plan) in [(self.copy, Plan::Copy), (self.compare, Plan::Compare)] {
            let mut previous = None;
            for index in indices {
                let Some(slot) = decisions.get_mut(index) else {
                    return Err(Error::BadRequest("Invalid tree file index"));
                };
                if *slot != Plan::Skip || previous.is_some_and(|last| last >= index) {
                    return Err(Error::BadRequest("Overlapping or unordered tree requests"));
                }
                *slot = plan;
                previous = Some(index);
            }
        }
        Ok(decisions)
    }
}

async fn read_requests(io: &mut (impl AsyncRead + Unpin)) -> Result<Requests, TransferError> {
    match frame::read_json(io).await? {
        ResponseFrame::Requests(requests) => Ok(requests),
        ResponseFrame::Failure { failed } => Err(TransferError::Rejected(failed.to_string())),
    }
}

fn entries(items: &[Item]) -> Vec<&Entry> {
    items.iter().map(|item| &item.entry).collect()
}

async fn compare(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    items: &mut [Item],
    requests: Requests,
    stats: &mut Stats,
) -> Result<Vec<Plan>, TransferError> {
    let count = items.iter().filter(|i| i.source.is_some()).count();
    let decisions = requests.decisions(count)?;
    let mut hashes = Vec::new();
    for (item, decision) in items
        .iter_mut()
        .filter(|i| i.source.is_some())
        .zip(&decisions)
    {
        let plan = Offer::from(&item.meta).stamp.on_match();
        match decision {
            Plan::Copy => {}
            Plan::Skip if plan == Plan::Skip => {}
            Plan::Compare if plan == Plan::Compare => {
                let mut source = item.take_source()?;
                let hash = stream::scan_while_connected(
                    io,
                    stream::digest(&mut source.file, source.meta.len()),
                )
                .await?;
                source.file.rewind().await?;
                item.source = Some(source.file.into_std().await);
                hashes.extend_from_slice(&hash);
            }
            _ => return Err(Error::BadRequest("Invalid tree comparison").into()),
        }
    }
    if hashes.is_empty() {
        return Ok(decisions);
    }
    stats.comparison_batches += 1;
    io.write_all(&hashes).await?;
    io.flush().await?;
    let checked = read_requests(io).await?.decisions(count)?;
    if checked
        .iter()
        .zip(decisions)
        .any(|(new, old)| *new == Plan::Compare || (old != Plan::Compare && *new != old))
    {
        return Err(Error::BadRequest("Invalid tree comparison response").into());
    }
    Ok(checked)
}

struct Block {
    items: Vec<Item>,
    size: u64,
    packed: Option<bytes::buf::Chain<Bytes, Bytes>>,
    encoded_len: u64,
}

impl Block {
    async fn prepare(mut batch: Vec<Item>) -> Result<Self, TransferError> {
        let size: u64 = batch.iter().map(|item| item.meta.len()).sum();
        if !super::packed(size) {
            return Ok(Self {
                items: batch,
                size,
                packed: None,
                encoded_len: size,
            });
        }
        let (items, data) = tokio::task::spawn_blocking(move || {
            let mut data = vec![0u8; size as usize];
            let mut remaining = data.as_mut_slice();
            for item in &mut batch {
                let file = item
                    .source
                    .as_mut()
                    .ok_or(Error::BadRequest("Missing tree file source"))?;
                let (chunk, rest) = remaining.split_at_mut(item.meta.len() as usize);
                std::io::Read::read_exact(file, chunk)?;
                remaining = rest;
            }
            let encoded = zstd::bulk::compress(&data, -1)?;
            Ok::<_, TransferError>((
                batch,
                if encoded.len() < data.len() {
                    encoded
                } else {
                    data
                },
            ))
        })
        .await
        .map_err(io::Error::other)??;

        Ok(Self {
            items,
            size,
            encoded_len: data.len() as u64,
            packed: Some(
                Bytes::copy_from_slice(&(data.len() as u32).to_be_bytes()).chain(Bytes::from(data)),
            ),
        })
    }

    async fn send(
        mut self,
        writer: &mut (impl AsyncWrite + Unpin),
        stats: &mut Stats,
    ) -> Result<Vec<Item>, TransferError> {
        stats.bytes += self.size;
        stats.payload_bytes += self.encoded_len;
        if let Some(mut data) = self.packed {
            writer.write_all_buf(&mut data).await?;
        } else {
            for item in &mut self.items {
                let mut source = item.take_source()?;
                stream::copy(&mut source, writer).await?;
                item.source = Some(source.file.into_std().await);
            }
        }
        Ok(self.items)
    }
}

struct Window {
    items: Vec<Item>,
    frames: u64,
    next: Option<Walk>,
}

async fn offer(
    mut writer: impl AsyncWrite + Unpin,
    mut walk: Walk,
    window: usize,
) -> Result<Window, TransferError> {
    let mut items = Vec::new();
    let mut frames = 0;
    loop {
        let frame;
        (walk, frame) = match walk.advance().await {
            Ok(next) => next,
            Err(error) => {
                let failure = serde_json::json!({"scanError":error.to_string()});
                let _ = frame::write_json(&mut writer, &failure).await;
                return Err(error);
            }
        };
        frame::write_json(&mut writer, &entries(&frame)).await?;
        frames += 1;
        let len = frame.len();
        items.extend(frame);
        let open = !walk.stack.is_empty() || walk.pending.is_some();
        if !more_frames(len, items.len(), window, open) {
            // Keep just the cursor. Opening the next frame here would double
            // the source handles for a single-frame window. The next offer
            // starts after verification releases them, alongside the receipt.
            return Ok(Window {
                items,
                frames,
                next: open.then_some(walk),
            });
        }
    }
}

async fn send_window(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    manifest: Window,
    decisions: Vec<Plan>,
    window: usize,
    stats: &mut Stats,
) -> Result<Option<(Window, Requests)>, TransferError> {
    let mut copies = Vec::new();
    let mut skipped = Vec::new();
    let mut metadata = Vec::new();
    let mut plans = decisions.into_iter();
    for item in manifest.items {
        if item.source.is_none() {
            metadata.push(item);
            continue;
        }
        stats.files += 1;
        match plans.next() {
            Some(Plan::Copy) => copies.push(item),
            Some(Plan::Skip) => skipped.push(item),
            _ => return Err(Error::BadRequest("Invalid tree decision").into()),
        }
    }
    stats.skipped += skipped.len() as u64;
    let mut batches = data_batches(copies, |item| item.meta.len()).into_iter();
    let mut block = Block::prepare(batches.next().unwrap_or_default()).await?;
    loop {
        let following = batches.next();
        let last = following.is_none();
        let (reader, mut writer) = tokio::io::split(&mut *io);
        stats.batches += 1;
        let payload = async {
            let mut batch = block.send(&mut writer, stats).await?;
            writer.flush().await?;
            // Skips are checked before the first publication. Links and
            // directory completion belong to the final commit only.
            batch.append(&mut skipped);
            if last {
                batch.append(&mut metadata);
            }
            tokio::task::spawn_blocking(move || {
                for item in batch {
                    verify_version(&item.meta, &fs::symlink_metadata(item.path)?)?;
                }
                Ok::<_, Error>(())
            })
            .await
            .map_err(io::Error::other)??;
            Ok(writer)
        };
        if last && let Some(next) = manifest.next {
            return stream::commit_then(
                reader,
                payload,
                |writer| offer(writer, next, window),
                |mut reader| async move { read_requests(&mut reader).await },
            )
            .await
            .map(Some);
        }
        let Some(following) = following else {
            stream::commit(reader, payload).await?;
            return Ok(None);
        };
        // Write ahead until the receipt arrives. write_all_buf advances
        // the cursor even if interrupted, so the next commit resumes at
        // the exact byte while monitoring its own receipt.
        let acknowledged = tokio::sync::Notify::new();
        let stop = acknowledged.notified();
        (block, ()) = stream::commit_then(
            reader,
            payload,
            |mut writer| async move {
                let mut ready = Block::prepare(following).await?;
                if let Some(data) = &mut ready.packed {
                    tokio::select! {
                        biased;
                        _ = stop => {}
                        result = writer.write_all_buf(data) => result?,
                    }
                }
                Ok(ready)
            },
            |_| async {
                acknowledged.notify_one();
                Ok(())
            },
        )
        .await?;
    }
}

pub(super) async fn tree(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    path: PathBuf,
    window: usize,
) -> Result<Stats, TransferError> {
    let walk = Walk {
        frame_limit: window.min(MAX_ENTRIES),
        root: Some(path),
        stack: Vec::new(),
        pending: None,
    };
    let mut stats = Stats::default();
    let (mut reader, writer) = tokio::io::split(&mut io);
    let mut exchange = Some(tokio::try_join!(
        offer(writer, walk, window),
        read_requests(&mut reader)
    )?);
    while let Some((mut manifest, requests)) = exchange {
        stats.manifest_frames += manifest.frames;
        stats.manifest_windows += 1;
        let decisions = compare(&mut io, &mut manifest.items, requests, &mut stats).await?;
        exchange = send_window(&mut io, manifest, decisions, window, &mut stats).await?;
    }
    Ok(stats)
}
