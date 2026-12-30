use super::{
    Entry, Error, FileVersion, MAX_DEPTH, MAX_ENTRIES, MAX_HEADER_BYTES, Offer, Requests,
    ResponseFrame, Stats, TransferError, block, check_name, data_batches, delta, files, frame,
    more_frames, native, stream,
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
    version: FileVersion,
}

struct Item {
    entry: Entry,
    path: PathBuf,
    version: FileVersion,
}

fn open_verified(
    parent: BorrowedFd<'_>,
    path: &Path,
    version: FileVersion,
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
    verify_version(version, &current)?;
    Ok((file, current))
}

impl Item {
    async fn source(&self) -> files::Result<LocalFile> {
        let path = self.path.clone();
        let version = self.version;
        tokio::task::spawn_blocking(move || {
            let (file, meta) = open_verified(CWD, &path, version)?;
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
            version: dir.version,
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
        let version = FileVersion::from(&meta);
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
                let (opened, current) = open_verified(parent, Path::new(leaf), version)?;
                native::check_location(&fs::symlink_metadata(&path)?, &current)?;
                self.stack.push(Directory {
                    entries: Dir::new(opened)?,
                    path: path.clone(),
                    version,
                });
                Entry::Directory(name, Offer::from(&meta))
            }
            FileType::RegularFile => {
                if meta.st_size == 0 {
                    let (mut opened, current) = open_verified(parent, Path::new(leaf), version)?;
                    native::check_location(&fs::symlink_metadata(&path)?, &current)?;
                    if std::io::Read::read(&mut opened, &mut [0])? != 0 {
                        return Err(Error::Unsupported);
                    }
                }
                Entry::File(name, Offer::from(&meta))
            }
            _ => return Err(Error::BadRequest("Unsupported entry in transfer tree")),
        };
        Ok(Item {
            entry,
            path,
            version,
        })
    }

    fn frame(&mut self, items: &mut Vec<Item>) -> files::Result<()> {
        let first = items.len();
        self.encoded.clear();
        self.encoded.push(b'[');
        while items.len() - first < MAX_ENTRIES {
            let Some(item) = self.next()? else { break };
            let start = self.encoded.len();
            if items.len() > first {
                self.encoded.push(b',');
            }
            serde_json::to_writer(&mut self.encoded, &item.entry).map_err(io::Error::other)?;
            // Reserve the closing bracket.
            if self.encoded.len() >= MAX_HEADER_BYTES {
                if items.len() == first {
                    return Err(Error::BadRequest("Tree entry too large"));
                }
                self.encoded.truncate(start);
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
    pub(super) fn decisions(self, count: usize, reuse_enabled: bool) -> files::Result<Vec<Plan>> {
        if !reuse_enabled && !self.reuse.is_empty() {
            return Err(Error::BadRequest("Unexpected reuse request"));
        }
        let mut decisions = vec![Plan::Skip; count];
        for (indices, plan) in [
            (self.copy, Plan::Copy),
            (self.compare, Plan::Compare),
            (self.reuse, Plan::Reuse),
        ] {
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
    reuse_enabled: bool,
) -> Result<Vec<Plan>, TransferError> {
    let files = items.iter().filter_map(|item| match &item.entry {
        Entry::File(_, offer) => Some((item, offer.stamp)),
        _ => None,
    });
    let count = files.clone().count();
    let decisions = requests.decisions(count, reuse_enabled)?;
    let mut hashes = Vec::new();
    for ((item, stamp), decision) in files.clone().zip(&decisions) {
        let plan = stamp.on_match();
        match decision {
            Plan::Copy => {}
            Plan::Reuse if stamp.size >= delta::MIN_DELTA_BYTES => {}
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
    let checked = read_requests(io).await?.decisions(count, reuse_enabled)?;
    if checked
        .iter()
        .zip(&decisions)
        .zip(files)
        .any(|((new, old), (_, stamp))| {
            *new == Plan::Compare
                || (*old != Plan::Compare && *new != *old)
                || (*new == Plan::Reuse && stamp.size < delta::MIN_DELTA_BYTES)
        })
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

struct BatchFile {
    item: Item,
    reuse: bool,
}

enum BlockData {
    Packed(bytes::buf::Chain<Bytes, Bytes>),
    RawCopy,
    StreamDelta(delta::Signature),
}

struct Block {
    items: Vec<Item>,
    size: u64,
    data: BlockData,
    encoded_len: u64,
}

impl Block {
    async fn prepare(
        io: &mut (impl AsyncRead + Unpin),
        batch: Vec<BatchFile>,
        scratch: BlockScratch,
    ) -> Result<(Self, BlockScratch), TransferError> {
        let reuse_count = batch.iter().filter(|f| f.reuse).count();
        if reuse_count == 0 {
            return Self::prepare_copy(batch, scratch).await;
        }
        let size: u64 = batch.iter().map(|f| f.item.version.size).sum();
        let raw_sigs = delta::read_signature_frame(io).await?;
        let mut sig_slice = raw_sigs.as_slice();
        let mut sigs = Vec::with_capacity(reuse_count);
        for entry in batch.iter().filter(|f| f.reuse) {
            let sig = delta::Signature::decode_from(&mut sig_slice)?;
            if !sig.is_empty() && !delta::eligible(entry.item.version.size, sig.basis_size()) {
                return Err(Error::BadRequest("Ineligible delta signature").into());
            }
            sigs.push(sig);
        }
        if !sig_slice.is_empty() {
            return Err(Error::BadRequest("Trailing bytes in batch signatures").into());
        }
        if size > block::MAX_BYTES {
            let sig = sigs
                .into_iter()
                .next()
                .ok_or(Error::BadRequest("Missing large file signature"))?;
            let items = batch.into_iter().map(|f| f.item).collect();
            return Ok((
                Self {
                    items,
                    size,
                    data: BlockData::StreamDelta(sig),
                    encoded_len: 0,
                },
                scratch,
            ));
        }
        Self::prepare_reuse_packed(batch, sigs, size, scratch).await
    }

    async fn prepare_copy(
        batch: Vec<BatchFile>,
        mut scratch: BlockScratch,
    ) -> Result<(Self, BlockScratch), TransferError> {
        let batch: Vec<Item> = batch.into_iter().map(|f| f.item).collect();
        let size: u64 = batch.iter().map(|item| item.version.size).sum();
        if !block::packed(size) {
            return Ok((
                Self {
                    items: batch,
                    size,
                    data: BlockData::RawCopy,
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
                let (mut file, _) = open_verified(CWD, &item.path, item.version)?;
                let (chunk, rest) = remaining.split_at_mut(item.version.size as usize);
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
                data: BlockData::Packed(
                    Bytes::copy_from_slice(&(data.len() as u32).to_be_bytes())
                        .chain(Bytes::from(data)),
                ),
            },
            scratch,
        ))
    }

    async fn prepare_reuse_packed(
        batch: Vec<BatchFile>,
        sigs: Vec<delta::Signature>,
        size: u64,
        mut scratch: BlockScratch,
    ) -> Result<(Self, BlockScratch), TransferError> {
        let (items, raw_len, wire, scratch) = tokio::task::spawn_blocking(move || {
            let mut raw_batch = Vec::with_capacity(64 * 1024);
            let mut sigs_iter = sigs.into_iter();
            for entry in &batch {
                let (mut file, _) = open_verified(CWD, &entry.item.path, entry.item.version)?;
                let len = entry.item.version.size as usize;
                if entry.reuse {
                    let sig = sigs_iter.next().ok_or_else(|| {
                        TransferError::from(Error::BadRequest("Missing signature"))
                    })?;
                    block::ensure_scratch_len(&mut scratch.raw, len);
                    let src = scratch.raw.get_mut(..len).ok_or_else(|| {
                        TransferError::Io(io::Error::other("Raw delta buffer unavailable"))
                    })?;
                    std::io::Read::read_exact(&mut file, src)?;
                    let (ops, digest) = delta::encode_slice(src, sig);
                    raw_batch.extend_from_slice(&(ops.len() as u32).to_be_bytes());
                    raw_batch.extend_from_slice(&ops);
                    raw_batch.extend_from_slice(&digest);
                } else {
                    let start = raw_batch.len();
                    raw_batch.resize(start + len, 0);
                    let dst = raw_batch.get_mut(start..).ok_or_else(|| {
                        TransferError::Io(io::Error::other("Packed reuse batch buffer unavailable"))
                    })?;
                    std::io::Read::read_exact(&mut file, dst)?;
                }
            }
            let raw_len = raw_batch.len();
            let wire = if raw_len >= 128 {
                let compressor = match &mut scratch.compressor {
                    Some(compressor) => compressor,
                    None => scratch.compressor.insert(zstd::bulk::Compressor::new(-1)?),
                };
                if let Some(encoded) = block::compress(compressor, &raw_batch)? {
                    encoded
                } else {
                    raw_batch
                }
            } else {
                raw_batch
            };
            let items: Vec<Item> = batch.into_iter().map(|f| f.item).collect();
            Ok::<_, TransferError>((items, raw_len as u32, wire, scratch))
        })
        .await
        .map_err(io::Error::other)??;

        let mut header = [0u8; 8];
        if let Some(slot) = header.get_mut(0..4) {
            slot.copy_from_slice(&raw_len.to_be_bytes());
        }
        if let Some(slot) = header.get_mut(4..8) {
            slot.copy_from_slice(&(wire.len() as u32).to_be_bytes());
        }
        Ok((
            Self {
                items,
                size,
                encoded_len: wire.len() as u64,
                data: BlockData::Packed(Bytes::copy_from_slice(&header).chain(Bytes::from(wire))),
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
        match self.data {
            BlockData::Packed(mut data) => {
                stats.payload_bytes += self.encoded_len;
                writer.write_all_buf(&mut data).await?;
            }
            BlockData::RawCopy => {
                for item in &self.items {
                    let source = item.source().await?;
                    stats.payload_bytes +=
                        stream::copy(source.file, source.meta.len(), writer).await?;
                }
            }
            BlockData::StreamDelta(sig) => {
                let item = self
                    .items
                    .first()
                    .ok_or(Error::BadRequest("Missing delta source file"))?;
                let source = item.source().await?;
                stats.payload_bytes += delta::send_stream(
                    source.file.into_std().await,
                    source.meta.len(),
                    sig,
                    writer,
                )
                .await?;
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
                let _ = super::write_manifest(&mut writer, failure.to_string().as_bytes()).await;
                return Err(error);
            }
        };
        super::write_manifest(&mut writer, &walk.encoded).await?;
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
    reuse_enabled: bool,
) -> Result<(Option<(Window, Requests)>, BlockScratch), TransferError> {
    stats.manifest_windows += 1;
    let decisions = compare(io, &manifest.items, requests, stats, reuse_enabled).await?;
    let mut copies = Vec::new();
    let mut skipped = Vec::new();
    let mut meta_stack = vec![OpenMeta {
        items: Vec::new(),
        has_copy: false,
    }];
    let mut closed_meta = VecDeque::new();
    let mut plans = decisions.into_iter();
    for (pos, item) in manifest.items.into_iter().enumerate() {
        match &item.entry {
            Entry::File(..) => {
                stats.files += 1;
                match plans.next() {
                    Some(Plan::Copy) => {
                        copies.push((pos, BatchFile { item, reuse: false }));
                        for open in &mut meta_stack {
                            open.has_copy = true;
                        }
                    }
                    Some(Plan::Reuse) => {
                        copies.push((pos, BatchFile { item, reuse: true }));
                        for open in &mut meta_stack {
                            open.has_copy = true;
                        }
                    }
                    Some(Plan::Skip) => skipped.push(item),
                    _ => return Err(Error::BadRequest("Invalid tree decision").into()),
                }
            }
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
        }
    }
    let mut tail_meta = Vec::new();
    for open in meta_stack {
        tail_meta.extend(open.items);
    }
    stats.skipped += skipped.len() as u64;
    let mut batches = data_batches(copies, |(_, file)| file.item.version.size).into_iter();
    let take_files = |batch: Vec<(usize, BatchFile)>| -> Vec<BatchFile> {
        batch.into_iter().map(|(_, file)| file).collect()
    };
    let (mut block, mut scratch) =
        Block::prepare(io, take_files(batches.next().unwrap_or_default()), scratch).await?;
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
                    super::verify_entry(&item.path, item.version)?;
                }
                Ok::<_, Error>(())
            })
            .await
            .map_err(io::Error::other)??;
            Ok(writer)
        };
        if let Some(following) = following {
            let next_files = take_files(following);
            if next_files.iter().any(|f| f.reuse) {
                stream::commit(reader, payload).await?;
                (block, scratch) = Block::prepare(io, next_files, scratch).await?;
            } else {
                // Write ahead until the receipt arrives. write_all_buf advances
                // the cursor even if interrupted, so the next commit resumes at
                // the exact byte while monitoring its own receipt.
                let acknowledged = tokio::sync::Notify::new();
                let stop = acknowledged.notified();
                ((block, scratch), ()) = stream::commit_then(
                    reader,
                    payload,
                    |mut writer| async move {
                        let (mut ready, scratch) = Block::prepare_copy(next_files, scratch).await?;
                        if let BlockData::Packed(data) = &mut ready.data {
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
            }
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
    reuse_enabled: bool,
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
        (exchange, scratch) = send_window(
            &mut io,
            manifest,
            requests,
            &mut stats,
            scratch,
            reuse_enabled,
        )
        .await?;
    }
    Ok(stats)
}
