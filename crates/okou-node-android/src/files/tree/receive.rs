use super::super::{apply_change, check_status};
use super::{Operation, Saf, changed, open, unavailable};
use hyper::body::Bytes;
use okou_node::node::{
    files::{
        self, Error,
        local::FileVersion,
        transfer::{
            self, Plan, Stamp, TransferError,
            delta::{self, Packed, Signature},
            wire::{self, Entry, Requests},
        },
    },
    frame,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::HashSet,
    fs::File,
    io::{self, Read, Seek},
    path::Path,
};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite};
use tokio_util::sync::CancellationToken;

#[derive(Deserialize)]
struct Existing {
    #[serde(flatten)]
    version: FileVersion,
    readable: bool,
    writable: bool,
    #[serde(rename = "singleLink")]
    single_link: bool,
}

struct Target {
    index: usize,
    size: u64,
    existing: Option<Existing>,
    plan: Plan,
}

impl Target {
    fn can_touch(&self) -> bool {
        self.existing.as_ref().is_some_and(|old| old.single_link)
    }

    fn copy_plan(&self, reuse: bool) -> Plan {
        if reuse
            && self.existing.as_ref().is_some_and(|old| {
                old.readable && delta::eligible(self.size, Stamp::from(&old.version).size)
            })
        {
            Plan::Reuse
        } else {
            Plan::Copy
        }
    }

    // The in-process provider returns a child of a pinned directory for this
    // manifest index. Verify the open file against the same publication version.
    fn basis(&self, owner: &impl Operation) -> files::Result<Option<File>> {
        let old = self.existing.as_ref().ok_or_else(unavailable)?;
        let reply = open(owner, json!({"op":"treeBasis","index":self.index}))?
            .body
            .ok_or_else(unavailable)?;
        let path = reply
            .get("path")
            .and_then(Value::as_str)
            .ok_or_else(unavailable)?;
        let Some(mut file) = transfer::open_basis_sync(Path::new(path), old.version)? else {
            return Ok(None);
        };
        match file.stream_position() {
            Ok(_) => Ok(Some(file)),
            Err(e) if e.kind() == io::ErrorKind::NotSeekable => Ok(None),
            Err(e) => Err(e.into()),
        }
    }
}

struct Basis {
    sig: Signature,
    cached: Option<Vec<u8>>,
    stream: Option<File>,
}

fn prepare_signatures(
    owner: &impl Operation,
    batch: Vec<Target>,
    cancelled: &CancellationToken,
) -> files::Result<(Vec<Target>, Vec<Basis>, Vec<u8>)> {
    let mut bases = Vec::new();
    let mut raw = Vec::new();
    let mut budget = wire::MAX_BYTES;
    for target in &batch {
        if target.plan != Plan::Reuse {
            continue;
        }
        if cancelled.is_cancelled() {
            return Err(Error::PermissionDenied);
        }
        let mut basis = Basis {
            sig: Signature::missing(),
            cached: None,
            stream: None,
        };
        if let Some(mut file) = target.basis(owner)? {
            let size = Stamp::from(&target.existing.as_ref().ok_or_else(unavailable)?.version).size;
            if target.size <= wire::MAX_BYTES && size <= budget {
                let mut buf = vec![0; size as usize];
                file.read_exact(&mut buf)?;
                budget -= size;
                basis.sig = Signature::from_slice(&buf, size == target.size, cancelled)?;
                basis.cached = Some(buf);
            } else {
                basis.sig =
                    Signature::from_reader(&mut file, size, size == target.size, cancelled)?;
                if target.size > wire::MAX_BYTES {
                    basis.stream = Some(file);
                }
            }
        }
        basis.sig.encode_into(&mut raw);
        bases.push(basis);
    }
    Ok((batch, bases, raw))
}

fn reconstruct(
    owner: &impl Operation,
    batch: &mut [Target],
    bases: Vec<Basis>,
    size: u64,
    mut cursor: &[u8],
) -> files::Result<Bytes> {
    let mut data = Vec::with_capacity(size as usize);
    let mut bases = bases.into_iter();
    for item in batch {
        if item.plan != Plan::Reuse {
            data.extend_from_slice(delta::take_bytes(&mut cursor, item.size as usize)?);
            continue;
        }
        let basis = bases.next().ok_or_else(unavailable)?;
        let open = || item.basis(owner)?.ok_or_else(changed);
        match delta::parse_packed(&mut cursor, &basis.sig, item.size)? {
            Packed::Literal(bytes) => data.extend_from_slice(bytes),
            Packed::Unchanged if item.can_touch() => item.plan = Plan::Skip,
            Packed::Unchanged => {
                if let Some(bytes) = basis.cached {
                    data.extend_from_slice(&bytes);
                } else {
                    let start = data.len();
                    data.resize(start + item.size as usize, 0);
                    open()?.read_exact(data.get_mut(start..).ok_or_else(unavailable)?)?;
                }
            }
            Packed::Delta { ops, digest } => {
                if let Some(bytes) = basis.cached {
                    delta::apply_buffered_from_slice_into(
                        ops, &basis.sig, &bytes, item.size, &digest, &mut data,
                    )?;
                } else {
                    delta::apply_buffered_into(
                        ops, &basis.sig, open, item.size, &digest, &mut data,
                    )?;
                }
            }
        }
    }
    if !cursor.is_empty() {
        return Err(Error::BadRequest("Trailing packed delta bytes"));
    }
    Ok(data.into())
}

impl<T: Operation> delta::Stage for &Saf<T> {
    async fn write(&mut self, chunk: &[u8]) -> files::Result<()> {
        self.append_tree(Bytes::copy_from_slice(chunk)).await
    }
}

impl<T: Operation> Saf<T> {
    async fn append_tree(&self, bytes: Bytes) -> files::Result<()> {
        self.call(move |file| check_status(file.write(&bytes).map_err(|_| unavailable())?, 200))
            .await
    }

    async fn receive_batch(
        &self,
        io: &mut (impl AsyncRead + AsyncWrite + Unpin),
        decoder: &mut wire::Decoder,
        batch: Vec<Target>,
    ) -> Result<(Vec<Target>, Option<Bytes>), TransferError> {
        let size: u64 = batch.iter().map(|f| f.size).sum();
        if batch.iter().any(|f| f.plan == Plan::Reuse) {
            let (mut batch, mut bases, raw) = wire::scan_while_connected(io, async {
                let token = CancellationToken::new();
                let _guard = token.clone().drop_guard();
                Ok(self
                    .call(move |file| prepare_signatures(file, batch, &token))
                    .await?)
            })
            .await?;
            delta::write_signature_frame(io, &raw, &mut None).await?;
            if size > wire::MAX_BYTES {
                let basis = bases.pop().ok_or_else(unavailable)?;
                let item = batch.first_mut().ok_or_else(unavailable)?;
                let index = item.index;
                let (_, _, outcome) = delta::apply_stream(
                    io,
                    || async {
                        self.command(json!({"op":"treeStage","index":index}))
                            .await?;
                        Ok(self)
                    },
                    &basis.sig,
                    basis.stream,
                    size,
                    item.can_touch(),
                )
                .await?;
                if matches!(outcome, delta::StreamOutcome::Unchanged) {
                    item.plan = Plan::Skip;
                }
                return Ok((batch, None));
            }
            let (raw_len, wire_len) = delta::read_packed_reuse_wire(io, decoder).await?;
            let mut scratch = std::mem::take(decoder);
            let (batch, data, returned) = self
                .call(move |file| {
                    let decoded;
                    let bytes = if wire_len == raw_len {
                        scratch.wire_slice(wire_len).ok_or_else(unavailable)?
                    } else {
                        decoded = scratch.decompress_wire(wire_len, raw_len)?;
                        if decoded.len() != raw_len {
                            return Err(Error::BadRequest("Incorrect packed reuse batch length"));
                        }
                        &decoded
                    };
                    let data = reconstruct(file, &mut batch, bases, size, bytes)?;
                    Ok((batch, data, scratch))
                })
                .await?;
            *decoder = returned;
            Ok((batch, Some(data)))
        } else if size > wire::MAX_BYTES {
            self.command(
                json!({"op":"treeStage","index":batch.first().ok_or_else(unavailable)?.index}),
            )
            .await?;
            let mut left = size;
            while left > 0 {
                let len = left.min(wire::CHUNK as u64);
                let (bytes, _) = decoder.read(io, len as usize).await?;
                self.append_tree(bytes).await?;
                left -= len;
            }
            Ok((batch, None))
        } else {
            Ok((batch, Some(decoder.read(io, size as usize).await?.0)))
        }
    }

    async fn prepare(
        &self,
        frames: Vec<Vec<Entry>>,
        reuse: bool,
    ) -> Result<Vec<Target>, TransferError> {
        let mut files = Vec::new();
        for entries in frames {
            for entry in &entries {
                match entry {
                    Entry::Directory(_, offer) | Entry::File(_, offer) => offer.validate()?,
                    Entry::Link(..) => return Err(Error::Unsupported.into()),
                    Entry::Leave => {}
                }
            }
            let mut prepared = self
                .command(json!({"op":"treePrepare","entries":entries}))
                .await?;
            let versions: Vec<Option<Existing>> = serde_json::from_value(
                prepared.get_mut("versions").ok_or_else(unavailable)?.take(),
            )
            .map_err(io::Error::from)?;
            let mut versions = versions.into_iter();
            for entry in entries {
                if let Entry::File(_, offer) = entry {
                    let existing = versions.next().ok_or_else(unavailable)?;
                    let plan = offer
                        .stamp
                        .plan(existing.as_ref().map(|old| Stamp::from(&old.version)));
                    let mut target = Target {
                        index: files.len(),
                        size: offer.stamp.size,
                        existing,
                        plan,
                    };
                    if plan == Plan::Copy {
                        target.plan = target.copy_plan(reuse);
                    } else if plan == Plan::Compare
                        && target.existing.as_ref().is_some_and(|old| !old.readable)
                    {
                        // A write-only target cannot use a digest. Avoid a full source scan.
                        target.plan = Plan::Copy;
                    }
                    files.push(target);
                }
            }
            if versions.next().is_some() {
                return Err(unavailable().into());
            }
        }
        Ok(files)
    }

    pub(super) async fn receive(
        &self,
        io: &mut (impl AsyncRead + AsyncWrite + Unpin),
        reuse: bool,
    ) -> Result<(), TransferError> {
        let mut manifest = wire::ManifestDecoder::new()?;
        let mut decoder = wire::Decoder::default();
        let mut depth = 0;
        loop {
            let frames = manifest.window(io, &mut depth).await?;
            // The sender waits for decisions. Cancel a blocked SAF lookup if it leaves.
            let mut files = wire::scan_while_connected(io, self.prepare(frames, reuse)).await?;
            let requests = decisions(&files)?;
            frame::write_json(io, &requests).await?;
            if !requests.compare.is_empty() {
                let mut hashes = vec![0; 32 * requests.compare.len()];
                io.read_exact(&mut hashes).await?;
                for (index, expected) in requests
                    .compare
                    .into_iter()
                    .zip(hashes.as_chunks::<32>().0.iter().copied())
                {
                    let item = files.get_mut(index).ok_or_else(unavailable)?;
                    let digest =
                        wire::scan_while_connected(io, self.digest(index, item.size)).await?;
                    item.plan = if digest == expected {
                        Plan::Skip
                    } else {
                        item.copy_plan(reuse && item.size >= delta::MIN_DELTA_BYTES)
                    };
                }
                frame::write_json(io, &decisions(&files)?).await?;
            }
            let mut skips: Vec<_> = files
                .iter()
                .filter(|f| f.plan == Plan::Skip)
                .map(|f| f.index)
                .collect();
            let copies = files.into_iter().filter(|f| f.plan != Plan::Skip).collect();
            let batches = wire::data_batches(copies, |file| file.size);
            let count = batches.len();
            for (pos, batch) in batches.into_iter().enumerate() {
                let last = pos + 1 == count;
                let (batch, data) = self.receive_batch(io, &mut decoder, batch).await?;
                if frame::read_json::<String>(io).await? != wire::COMMIT {
                    return Err(Error::BadRequest("Expected commit").into());
                }
                let skipped = std::mem::take(&mut skips);
                self.call(move |file| {
                    // A copy resolved to an identity match during delta decoding.
                    // Publish only its timestamp, with the original version check.
                    let mut touches = Vec::new();
                    let mut copies = Vec::new();
                    for target in batch {
                        if target.plan == Plan::Skip {
                            touches.push(target.index);
                        } else {
                            let token = target.existing.map(|old| old.version.token());
                            copies.push((target.index, target.size, token));
                        }
                    }
                    if let Some(data) = data
                        && !copies.is_empty()
                    {
                        check_status(file.write(&data).map_err(|_| unavailable())?, 200)?;
                    }
                    apply_change(
                        file,
                        json!({
                            "op": "treeCommit",
                            "copies": copies,
                            "skips": skipped,
                            "touches": touches,
                            "last": last,
                        }),
                    )
                    .map(|_| ())
                })
                .await?;
                if last && depth == 0 {
                    wire::final_receipt(io).await;
                    return Ok(());
                }
                frame::write_json(io, &wire::COMMITTED).await?;
            }
        }
    }
}

fn decisions(files: &[Target]) -> files::Result<Requests> {
    let mut requests = Requests::default();
    let mut linked = HashSet::new();
    for target in files {
        // A digest comparison can still turn into a skip. Only replacements
        // require write access and change the version of another hard link.
        if matches!(target.plan, Plan::Copy | Plan::Reuse)
            && let Some(old) = &target.existing
        {
            if !old.writable {
                return Err(Error::PermissionDenied);
            }
            if !old.single_link && !linked.insert(old.version.identity()) {
                return Err(Error::Conflict(files::Conflict::InvalidReplacement));
            }
        }
        match target.plan {
            Plan::Copy => requests.copy.push(target.index),
            Plan::Reuse => requests.reuse.push(target.index),
            Plan::Compare => requests.compare.push(target.index),
            Plan::Skip => {}
        }
    }
    Ok(requests)
}
