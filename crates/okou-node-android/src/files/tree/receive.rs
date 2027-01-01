use super::super::{apply_change, check_status};
use super::{Operation, Saf, changed, open, unavailable};
use hyper::body::Bytes;
use okou_node::node::{
    files::{
        self, Error,
        transfer::{
            self, ExistingFile, Plan, Stamp, TransferError,
            delta::{self, Packed, Signature},
            wire::{self, Entry, Requests},
        },
    },
    frame,
};
use serde_json::{Value, json};
use std::{
    fs::File,
    io::{self, Read, Seek},
    path::Path,
};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite};
use tokio_util::sync::CancellationToken;

struct Target {
    index: usize,
    size: u64,
    existing: Option<ExistingFile>,
    plan: Plan,
}

impl Target {
    fn can_touch(&self) -> bool {
        self.existing.as_ref().is_some_and(|old| old.single_link)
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

// Only a verified identity match during decoding can turn a requested write
// into a timestamp update. Skips never enter the payload batches.
#[derive(Default)]
struct Publication {
    copies: Vec<Target>,
    touches: Vec<usize>,
    data: Option<Bytes>,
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
    batch: Vec<Target>,
    bases: Vec<Basis>,
    size: u64,
    mut cursor: &[u8],
) -> files::Result<Publication> {
    let mut data = Vec::with_capacity(size as usize);
    let mut bases = bases.into_iter();
    let mut publication = Publication::default();
    for item in batch {
        if item.plan != Plan::Reuse {
            data.extend_from_slice(delta::take_bytes(&mut cursor, item.size as usize)?);
            publication.copies.push(item);
            continue;
        }
        let basis = bases.next().ok_or_else(unavailable)?;
        let open = || item.basis(owner)?.ok_or_else(changed);
        match delta::parse_packed(&mut cursor, &basis.sig, item.size)? {
            Packed::Literal(bytes) => data.extend_from_slice(bytes),
            Packed::Unchanged if item.can_touch() => {
                publication.touches.push(item.index);
                continue;
            }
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
        publication.copies.push(item);
    }
    if !cursor.is_empty() {
        return Err(Error::BadRequest("Trailing packed delta bytes"));
    }
    publication.data = Some(data.into());
    Ok(publication)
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
    ) -> Result<Publication, TransferError> {
        let size: u64 = batch.iter().map(|f| f.size).sum();
        if batch.iter().any(|f| f.plan == Plan::Reuse) {
            let (batch, mut bases, raw) = wire::scan_while_connected(io, async {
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
                let item = batch.first().ok_or_else(unavailable)?;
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
                return Ok(match outcome {
                    delta::StreamOutcome::Unchanged => Publication {
                        touches: vec![index],
                        ..Publication::default()
                    },
                    delta::StreamOutcome::Written(_) => Publication {
                        copies: batch,
                        ..Publication::default()
                    },
                });
            }
            let (raw_len, wire_len) = delta::read_packed_reuse_wire(io, decoder).await?;
            let mut scratch = std::mem::take(decoder);
            let (publication, returned) = self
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
                    let publication = reconstruct(file, batch, bases, size, bytes)?;
                    Ok((publication, scratch))
                })
                .await?;
            *decoder = returned;
            Ok(publication)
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
            Ok(Publication {
                copies: batch,
                ..Publication::default()
            })
        } else {
            Ok(Publication {
                copies: batch,
                data: Some(decoder.read(io, size as usize).await?.0),
                ..Publication::default()
            })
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
            let versions: Vec<Option<ExistingFile>> = serde_json::from_value(
                prepared.get_mut("versions").ok_or_else(unavailable)?.take(),
            )
            .map_err(io::Error::from)?;
            let mut versions = versions.into_iter();
            for entry in entries {
                if let Entry::File(_, offer) = entry {
                    let existing = versions.next().ok_or_else(unavailable)?;
                    files.push(Target {
                        index: files.len(),
                        size: offer.stamp.size,
                        existing,
                        plan: Plan::for_file(offer.stamp, existing, reuse),
                    });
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
                    item.plan = Plan::after_comparison(item.size, Some(digest), expected, reuse);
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
                let publication = self.receive_batch(io, &mut decoder, batch).await?;
                if frame::read_json::<String>(io).await? != wire::COMMIT {
                    return Err(Error::BadRequest("Expected commit").into());
                }
                let skipped = std::mem::take(&mut skips);
                self.call(move |file| {
                    if let Some(data) = publication.data
                        && !publication.copies.is_empty()
                    {
                        check_status(file.write(&data).map_err(|_| unavailable())?, 200)?;
                    }
                    let copies: Vec<_> = publication
                        .copies
                        .into_iter()
                        .map(|target| {
                            let token = target.existing.map(|old| old.version.token());
                            (target.index, target.size, token)
                        })
                        .collect();
                    apply_change(
                        file,
                        json!({
                            "op": "treeCommit",
                            "copies": copies,
                            "skips": skipped,
                            "touches": publication.touches,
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
    Requests::from_plans(
        files
            .iter()
            .map(|file| (file.index, file.plan, file.existing)),
    )
}
