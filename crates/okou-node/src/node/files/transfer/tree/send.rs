use super::{
    Entry, Error, MAX_DEPTH, MAX_ENTRIES, MAX_HEADER_BYTES, Offer, Requests, ResponseFrame, Stats,
    TransferError, block, check_name, data_batches, files, frame, more_frames, native, stream,
};
use crate::node::files::transfer::{LocalFile, Plan, Stamp, verify_version};
use bytes::{Buf, Bytes};
use rustix::fs::{AtFlags, CWD, Dir, FileType, Mode, OFlags, Stat, openat, readlinkat, statat};
use std::{
    collections::VecDeque,
    fs, io,
    os::fd::{AsFd, BorrowedFd},
    path::{Path, PathBuf},
};
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt};

struct Directory {
    entries: Dir,
    path: PathBuf,
    meta: Stat,
}

struct Item {
    entry: Entry,
    path: PathBuf,
    meta: Stat,
}

fn open_verified(
    parent: BorrowedFd<'_>,
    path: &Path,
    meta: &Stat,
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
    verify_version(meta, &current)?;
    Ok((file, current))
}

impl Item {
    fn is_file(&self) -> bool {
        matches!(self.entry, Entry::File(..) | Entry::SameAttrs(..))
    }

    async fn source(&self) -> files::Result<LocalFile> {
        let path = self.path.clone();
        let meta = self.meta;
        tokio::task::spawn_blocking(move || {
            let (file, meta) = open_verified(CWD, &path, &meta)?;
            Ok(LocalFile {
                file: tokio::fs::File::from_std(file),
                meta,
            })
        })
        .await
        .map_err(io::Error::other)?
    }
}

struct Walk {
    root: Option<PathBuf>,
    stack: Vec<Directory>,
    pending: Option<Item>,
    encoded: Vec<u8>,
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
        let leaf = path.file_name().ok_or(Error::PermissionDenied)?;
        // A path lookup alone could offer a replacement ancestor's children.
        let meta = statat(parent, leaf, AtFlags::SYMLINK_NOFOLLOW)?;
        let entry = match FileType::from_raw_mode(meta.st_mode) {
            FileType::Symlink => {
                let target = readlinkat(parent, leaf, Vec::new())?
                    .into_string()
                    .map_err(|_| Error::BadRequest("Non-UTF-8 link target"))?;
                Entry::Link(name, target)
            }
            FileType::Directory => {
                if self.stack.len() >= MAX_DEPTH {
                    return Err(Error::BadRequest("Directory tree exceeds depth limit"));
                }
                let (opened, current) = open_verified(parent, Path::new(leaf), &meta)?;
                native::check_location(&fs::symlink_metadata(&path)?, &current)?;
                self.stack.push(Directory {
                    entries: Dir::new(opened)?,
                    path: path.clone(),
                    meta,
                });
                Entry::Directory(name, Offer::from(&meta))
            }
            FileType::RegularFile => {
                if meta.st_size == 0 {
                    let (mut opened, current) = open_verified(parent, Path::new(leaf), &meta)?;
                    native::check_location(&fs::symlink_metadata(&path)?, &current)?;
                    if std::io::Read::read(&mut opened, &mut [0])? != 0 {
                        return Err(Error::Unsupported);
                    }
                }
                Entry::File(name, Offer::from(&meta))
            }
            _ => return Err(Error::BadRequest("Unsupported entry in transfer tree")),
        };
        Ok(Item { entry, path, meta })
    }

    fn frame(&mut self, items: &mut Vec<Item>) -> files::Result<()> {
        let first = items.len();
        let mut previous = None;
        self.encoded.clear();
        self.encoded.push(b'[');
        while items.len() - first < MAX_ENTRIES {
            let Some(mut item) = self.next()? else { break };
            if let Entry::File(name, offer) = &mut item.entry {
                let stamp = offer.stamp;
                let attrs = (stamp.mtime, stamp.mtime_ns, offer.mode);
                if previous.replace(attrs) == Some(attrs) {
                    item.entry = Entry::SameAttrs(std::mem::take(name), stamp.size);
                }
            }
            let start = self.encoded.len();
            if items.len() > first {
                self.encoded.push(b',');
            }
            serde_json::to_writer(&mut self.encoded, &item.entry).map_err(io::Error::other)?;
            // Reserve the closing bracket. The next array starts without prior attributes.
            if self.encoded.len() >= MAX_HEADER_BYTES {
                if items.len() == first {
                    return Err(Error::BadRequest("Tree entry too large"));
                }
                self.encoded.truncate(start);
                if let Entry::SameAttrs(name, _) = item.entry {
                    item.entry = Entry::File(name, Offer::from(&item.meta));
                }
                self.pending = Some(item);
                break;
            }
            items.push(item);
        }
        self.encoded.push(b']');
        Ok(())
    }

    async fn advance(mut self, mut items: Vec<Item>) -> Result<(Self, Vec<Item>), TransferError> {
        Ok(
            tokio::task::spawn_blocking(move || self.frame(&mut items).map(|()| (self, items)))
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

async fn compare(
    io: &mut (impl AsyncRead + AsyncWrite + Unpin),
    items: &[Item],
    requests: Requests,
    stats: &mut Stats,
) -> Result<Vec<Plan>, TransferError> {
    let count = items.iter().filter(|i| i.is_file()).count();
    let decisions = requests.decisions(count)?;
    let mut hashes = Vec::new();
    for (item, decision) in items.iter().filter(|i| i.is_file()).zip(&decisions) {
        let plan = Stamp::from(&item.meta).on_match();
        match decision {
            Plan::Copy => {}
            Plan::Skip if plan == Plan::Skip => {}
            Plan::Compare if plan == Plan::Compare => {
                let mut source = item.source().await?;
                let hash = stream::scan_while_connected(
                    io,
                    stream::digest(&mut source.file, source.meta.len()),
                )
                .await?;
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

#[derive(Default)]
struct BlockScratch {
    raw: Vec<u8>,
    compressor: Option<zstd::bulk::Compressor<'static>>,
}

struct Block {
    items: Vec<Item>,
    size: u64,
    packed: Option<bytes::buf::Chain<Bytes, Bytes>>,
    encoded_len: u64,
}

impl Block {
    async fn prepare(
        batch: Vec<Item>,
        mut scratch: BlockScratch,
    ) -> Result<(Self, BlockScratch), TransferError> {
        let size: u64 = batch.iter().map(|item| item.meta.st_size as u64).sum();
        if !block::packed(size) {
            return Ok((
                Self {
                    items: batch,
                    size,
                    packed: None,
                    encoded_len: 0,
                },
                scratch,
            ));
        }
        let (items, data, scratch) = tokio::task::spawn_blocking(move || {
            let size_usize = size as usize;
            block::ensure_scratch_len(&mut scratch.raw, size_usize);
            let Some(mut remaining) = scratch.raw.get_mut(..size_usize) else {
                return Err(TransferError::Io(io::Error::other(
                    "Raw transfer block buffer unavailable",
                )));
            };
            for item in &batch {
                let (mut file, _) = open_verified(CWD, &item.path, &item.meta)?;
                let (chunk, rest) = remaining.split_at_mut(item.meta.st_size as usize);
                std::io::Read::read_exact(&mut file, chunk)?;
                remaining = rest;
            }
            let Some(data) = scratch.raw.get(..size_usize) else {
                return Err(TransferError::Io(io::Error::other(
                    "Raw transfer block buffer unavailable",
                )));
            };
            let compressor = match &mut scratch.compressor {
                Some(compressor) => compressor,
                None => scratch.compressor.insert(zstd::bulk::Compressor::new(-1)?),
            };
            let payload = if let Some(encoded) = block::compress(compressor, data)? {
                encoded
            } else {
                let mut raw = std::mem::take(&mut scratch.raw);
                raw.truncate(size_usize);
                raw
            };
            Ok::<_, TransferError>((batch, payload, scratch))
        })
        .await
        .map_err(io::Error::other)??;

        Ok((
            Self {
                items,
                size,
                encoded_len: data.len() as u64,
                packed: Some(
                    Bytes::copy_from_slice(&(data.len() as u32).to_be_bytes())
                        .chain(Bytes::from(data)),
                ),
            },
            scratch,
        ))
    }

    async fn send(
        self,
        writer: &mut (impl AsyncWrite + Unpin),
        stats: &mut Stats,
    ) -> Result<Vec<Item>, TransferError> {
        stats.bytes += self.size;
        if let Some(mut data) = self.packed {
            stats.payload_bytes += self.encoded_len;
            writer.write_all_buf(&mut data).await?;
        } else {
            for item in &self.items {
                let source = item.source().await?;
                stats.payload_bytes += stream::copy(source.file, source.meta.len(), writer).await?;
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
) -> Result<Window, TransferError> {
    let mut items = Vec::new();
    let mut frames = 0;
    loop {
        let first = items.len();
        (walk, items) = match walk.advance(items).await {
            Ok(next) => next,
            Err(error) => {
                let failure = serde_json::json!({"scanError":error.to_string()});
                let _ = frame::write_json(&mut writer, &failure).await;
                return Err(error);
            }
        };
        frame::write_encoded_json(&mut writer, &walk.encoded).await?;
        frames += 1;
        let open = !walk.stack.is_empty() || walk.pending.is_some();
        if !more_frames(items.len() - first, items.len(), open) {
            return Ok(Window {
                items,
                frames,
                next: open.then_some(walk),
            });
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
    let decisions = compare(io, &manifest.items, requests, stats).await?;
    let mut copies = Vec::new();
    let mut skipped = Vec::new();
    let mut meta_stack = vec![OpenMeta {
        items: Vec::new(),
        has_copy: false,
    }];
    let mut closed_meta = VecDeque::new();
    let mut plans = decisions.into_iter();
    for (pos, item) in manifest.items.into_iter().enumerate() {
        if item.is_file() {
            stats.files += 1;
            match plans.next() {
                Some(Plan::Copy) => {
                    copies.push((pos, item));
                    for open in &mut meta_stack {
                        open.has_copy = true;
                    }
                }
                Some(Plan::Skip) => skipped.push(item),
                _ => return Err(Error::BadRequest("Invalid tree decision").into()),
            }
            continue;
        }
        match &item.entry {
            Entry::Directory(..) => {
                meta_stack.push(OpenMeta {
                    items: vec![item],
                    has_copy: false,
                });
            }
            Entry::Link(..) => {
                if let Some(open) = meta_stack.last_mut() {
                    open.items.push(item);
                }
            }
            Entry::Leave => {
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
            Entry::File(..) | Entry::SameAttrs(..) => {}
        }
    }
    let mut tail_meta = Vec::new();
    for open in meta_stack {
        tail_meta.extend(open.items);
    }
    stats.skipped += skipped.len() as u64;
    let mut batches = data_batches(copies, |(_, item)| item.meta.st_size as u64).into_iter();
    let take_items = |batch: Vec<(usize, Item)>| -> Vec<Item> {
        batch.into_iter().map(|(_, item)| item).collect()
    };
    let (mut block, mut scratch) =
        Block::prepare(take_items(batches.next().unwrap_or_default()), scratch).await?;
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
        let payload = async {
            let batch = block.send(&mut writer, stats).await?;
            writer.flush().await?;
            // Skips are checked before the first publication. Each directory
            // and its deferred links/subtrees are verified right before the
            // commit that can publish or close them.
            let skips = std::mem::take(&mut skipped);
            tokio::task::spawn_blocking(move || {
                for item in batch.into_iter().chain(skips).chain(verified_meta) {
                    super::verify_entry(&item.path, &item.meta)?;
                }
                Ok::<_, Error>(())
            })
            .await
            .map_err(io::Error::other)??;
            Ok(writer)
        };
        if let Some(following) = following {
            // Write ahead until the receipt arrives. write_all_buf advances
            // the cursor even if interrupted, so the next commit resumes at
            // the exact byte while monitoring its own receipt.
            let acknowledged = tokio::sync::Notify::new();
            let stop = acknowledged.notified();
            let next_items = take_items(following);
            ((block, scratch), ()) = stream::commit_then(
                reader,
                payload,
                |mut writer| async move {
                    let (mut ready, scratch) = Block::prepare(next_items, scratch).await?;
                    if let Some(data) = &mut ready.packed {
                        tokio::select! {
                            biased;
                            _ = stop => {}
                            result = writer.write_all_buf(data) => result?,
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
            continue;
        }
        if let Some(next) = manifest.next {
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

pub(super) async fn tree(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    path: PathBuf,
) -> Result<Stats, TransferError> {
    let walk = Walk {
        root: Some(path),
        stack: Vec::new(),
        pending: None,
        encoded: Vec::new(),
    };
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
