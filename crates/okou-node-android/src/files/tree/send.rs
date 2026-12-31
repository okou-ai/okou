use super::{Operation, Saf, read_file, unavailable};
use okou_node::node::files::{
    Error,
    transfer::{
        Plan, TransferError, delta,
        wire::{self, Entry},
    },
};
use serde::Deserialize;
use serde_json::json;
use std::{
    io::{self, Read},
    sync::Arc,
};
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt};

#[derive(Deserialize)]
struct Offer {
    entries: Vec<Entry>,
    done: bool,
}

// A provider may return short blocks. Only fetch another JNI buffer when this
// one is exhausted, and verify EOF before allowing the peer to commit.
struct Source<T> {
    file: Arc<T>,
    bytes: io::Cursor<Vec<u8>>,
    left: u64,
}

impl<T: Operation> Read for Source<T> {
    fn read(&mut self, dst: &mut [u8]) -> io::Result<usize> {
        if self.left == 0 || dst.is_empty() {
            return Ok(0);
        }
        if self.bytes.position() == self.bytes.get_ref().len() as u64 {
            let bytes = self.file.read()?.ok_or(io::ErrorKind::UnexpectedEof)?;
            if bytes.len() as u64 > self.left {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "Source grew"));
            }
            self.bytes = io::Cursor::new(bytes);
        }
        let n = self.bytes.read(dst)?;
        self.left -= n as u64;
        if self.left == 0 && self.file.read()?.is_some() {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "Source grew"));
        }
        Ok(n)
    }
}

struct Copy {
    index: usize,
    size: u64,
    signature: Option<delta::Signature>,
}

impl<T: Operation> Saf<T> {
    pub(super) async fn send(
        &self,
        io: &mut (impl AsyncRead + AsyncWrite + Unpin),
        reuse: bool,
    ) -> Result<(), TransferError> {
        loop {
            // Each provider page is one short manifest frame. Waiting for the requests
            // concurrently also interrupts a blocked provider scan on disconnect.
            let (mut reader, mut writer) = tokio::io::split(&mut *io);
            let offer = async {
                let page = self.command(json!({"op":"treeNext"})).await;
                let page: Offer = match page {
                    Ok(body) => serde_json::from_value(body).map_err(io::Error::from)?,
                    Err(err) => {
                        let error = TransferError::from(err);
                        let failure = json!({"scanError":error.to_string()});
                        let _ =
                            wire::write_manifest(&mut writer, failure.to_string().as_bytes()).await;
                        return Err(error);
                    }
                };
                if page.entries.is_empty() || page.entries.len() >= wire::MAX_ENTRIES {
                    return Err(unavailable().into());
                }
                let encoded = serde_json::to_vec(&page.entries).map_err(io::Error::from)?;
                wire::write_manifest(&mut writer, &encoded).await?;
                Ok(page)
            };
            let (page, requests) = tokio::try_join!(offer, wire::read_requests(&mut reader))?;
            let stamps: Vec<_> = page
                .entries
                .iter()
                .filter_map(|entry| match entry {
                    Entry::File(_, offer) => Some(offer.stamp),
                    _ => None,
                })
                .collect();
            let mut decisions = requests.decisions(stamps.len(), reuse)?;
            let mut hashes = Vec::new();
            for (index, (stamp, plan)) in stamps.iter().zip(&decisions).enumerate() {
                match plan {
                    Plan::Copy | Plan::Reuse => {}
                    Plan::Compare if stamp.on_match() == Plan::Compare => {
                        let digest =
                            wire::scan_while_connected(io, self.digest(index, stamp.size)).await?;
                        hashes.extend_from_slice(&digest);
                    }
                    Plan::Skip if stamp.on_match() == Plan::Skip => {}
                    _ => return Err(Error::BadRequest("Invalid tree comparison").into()),
                }
            }
            if !hashes.is_empty() {
                io.write_all(&hashes).await?;
                io.flush().await?;
                let checked = wire::read_requests(io)
                    .await?
                    .decisions(stamps.len(), reuse)?;
                if checked.iter().zip(&decisions).any(|(new, old)| {
                    *new == Plan::Compare || (*old != Plan::Compare && old != new)
                }) {
                    return Err(Error::BadRequest("Invalid tree comparison response").into());
                }
                decisions = checked;
            }

            // A provider window holds one bounded batch or one large stream.
            let has_reuse = decisions.contains(&Plan::Reuse);
            let signature_bytes = if has_reuse {
                delta::read_signature_frame(io, &mut None).await?
            } else {
                Vec::new()
            };
            let mut signatures = signature_bytes.as_slice();
            let mut copies = Vec::new();
            for (index, (stamp, plan)) in stamps.into_iter().zip(decisions).enumerate() {
                let signature = match plan {
                    Plan::Copy => None,
                    Plan::Reuse => {
                        let signature = delta::Signature::decode_from(&mut signatures)?;
                        if !signature.is_eligible_for(stamp.size) {
                            return Err(Error::BadRequest("Ineligible delta signature").into());
                        }
                        Some(signature)
                    }
                    _ => continue,
                };
                copies.push(Copy {
                    index,
                    size: stamp.size,
                    signature,
                });
            }
            if !signatures.is_empty() {
                return Err(Error::BadRequest("Trailing bytes in batch signatures").into());
            }
            let (reader, mut writer) = tokio::io::split(&mut *io);
            wire::commit(reader, async {
                self.send_batch(&mut writer, copies, has_reuse).await?;
                Ok(writer)
            })
            .await?;
            if page.done {
                return Ok(());
            }
        }
    }

    async fn send_batch(
        &self,
        writer: &mut (impl AsyncWrite + Unpin),
        mut batch: Vec<Copy>,
        reuse: bool,
    ) -> Result<(), TransferError> {
        let size = batch
            .iter()
            .try_fold(0u64, |n, c| n.checked_add(c.size))
            .ok_or_else(unavailable)?;
        if size > wire::MAX_BYTES {
            if batch.len() != 1 {
                return Err(unavailable().into());
            }
            let item = batch.pop().ok_or_else(unavailable)?;
            self.command(json!({"op":"treeRead","index":item.index}))
                .await?;
            let source = Source {
                file: self.0.clone(),
                bytes: io::Cursor::default(),
                left: size,
            };
            if let Some(sig) = item.signature {
                delta::send_stream(source, size, sig, writer).await?;
            } else {
                wire::send_chunks(source, size, writer).await?;
            }
            return Ok(());
        }
        let data = self
            .call(move |file| {
                let mut data = Vec::with_capacity(size as usize);
                let mut source = Vec::new();
                let mut scratch = delta::DeltaScratch::default();
                for item in batch {
                    source.clear();
                    let out = if item.signature.is_some() {
                        &mut source
                    } else {
                        &mut data
                    };
                    read_file(file, item.index, item.size, |chunk| {
                        out.extend_from_slice(chunk);
                        Ok(())
                    })?;
                    if let Some(sig) = item.signature {
                        delta::encode_packed(&source, sig, None, &mut scratch, &mut data)
                            .map_err(|err| Error::Internal(err.to_string()))?;
                    }
                }
                Ok(data)
            })
            .await?;
        wire::write_block(writer, data, reuse).await?;
        Ok(())
    }
}
