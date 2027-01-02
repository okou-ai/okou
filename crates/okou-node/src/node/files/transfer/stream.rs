//! Streaming payload framing, digest comparison, and commit receipt handling.
use std::io;

use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

#[cfg(not(target_os = "android"))]
use super::Upload;
use super::{TransferError, block, frame};

#[cfg(test)]
mod tests;

#[cfg(not(target_os = "android"))]
pub(super) const BUFFER: usize = 256 * 1024;
pub const CHUNK: usize = 1024 * 1024;
// Keep each AsyncWrite call below glibc/libmalloc's 128 KiB mmap threshold so
// QUIC stream copy buffers stay in small-object caches instead of page-faulting.
pub(super) const STREAM_WRITE_SLICE: usize = 64 * 1024;

pub(super) async fn write_chunked(
    writer: &mut (impl AsyncWrite + Unpin),
    data: &[u8],
) -> io::Result<()> {
    for chunk in data.chunks(STREAM_WRITE_SLICE) {
        writer.write_all(chunk).await?;
    }
    Ok(())
}

pub(super) async fn write_prefixed_chunked(
    writer: &mut (impl AsyncWrite + Unpin),
    prefix: &[u8],
    payload: &[u8],
    first_buf: &mut Vec<u8>,
) -> io::Result<()> {
    if prefix.is_empty() {
        return write_chunked(writer, payload).await;
    }
    let head_len = payload
        .len()
        .min(STREAM_WRITE_SLICE.saturating_sub(prefix.len()));
    first_buf.clear();
    if first_buf.capacity() < prefix.len() + head_len {
        first_buf.reserve_exact(STREAM_WRITE_SLICE.max(prefix.len() + head_len));
    }
    first_buf.extend_from_slice(prefix);
    if let Some((head, tail)) = payload.split_at_checked(head_len) {
        first_buf.extend_from_slice(head);
        writer.write_all(first_buf).await?;
        write_chunked(writer, tail).await
    } else {
        first_buf.extend_from_slice(payload);
        writer.write_all(first_buf).await
    }
}

// Serde also accepts {"commit": null} for a unit enum variant. Only the
// literal JSON string authorizes publication in okou-transfer/1.
pub const COMMIT: &str = "commit";
pub const COMMITTED: &str = "committed";

#[derive(Serialize, Deserialize)]
#[serde(untagged, deny_unknown_fields)]
pub enum Receipt {
    Status(String),
    Failure { failed: Value },
}

// Once the expected input has arrived, the peer must wait for our digest
// or verdict. Stop scanning if it cancels the comparison in the meantime.
pub async fn scan_while_connected<T>(
    io: &mut (impl AsyncRead + Unpin),
    scan: impl Future<Output = Result<T, TransferError>>,
) -> Result<T, TransferError> {
    tokio::select! {
        biased;
        early = io.read_u8() => {
            early?;
            Err(TransferError::Rejected("Premature comparison data".into()))
        }
        result = scan => result,
    }
}

#[cfg(not(target_os = "android"))]
pub(super) async fn digest(
    file: &mut tokio::fs::File,
    mut left: u64,
) -> Result<[u8; 32], TransferError> {
    let mut hash = blake3::Hasher::new();
    let mut buf = vec![0; left.min(BUFFER as u64) as usize];
    while left != 0 {
        let (chunk, _) = buf.split_at_mut(left.min(BUFFER as u64) as usize);
        file.read_exact(chunk).await?;
        hash.update(chunk);
        left -= chunk.len() as u64;
    }
    Ok(*hash.finalize().as_bytes())
}

// Only the sender reveals a digest. Both endpoints can scan while the other
// is reading, and the receiver needs no stage until it finds a difference.
#[cfg(not(target_os = "android"))]
pub(super) async fn destination_digest(
    path: &std::path::Path,
    existing: Option<&rustix::fs::Stat>,
) -> Result<Option<[u8; 32]>, TransferError> {
    let Some(old) = existing else {
        return Ok(None);
    };
    let Some(mut file) = super::open_basis(path, old).await? else {
        return Ok(None);
    };
    Ok(Some(digest(&mut file, old.st_size as u64).await?))
}

#[cfg(not(target_os = "android"))]
pub(super) async fn copy(
    file: tokio::fs::File,
    size: u64,
    writer: &mut (impl AsyncWrite + Unpin),
) -> Result<u64, TransferError> {
    if size > block::MAX_BYTES {
        return send_chunks(file.into_std().await, size, writer).await;
    }
    if size != 0 {
        let capacity = size.min(BUFFER as u64) as usize;
        let mut data = tokio::io::BufReader::with_capacity(capacity, file.take(size));
        if tokio::io::copy_buf(&mut data, writer).await? != size {
            return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "Source truncated").into());
        }
    }
    Ok(size)
}

const PROBE_SAMPLE: usize = 16 * 1024;
const INCOMPRESSIBLE_STREAK_TRIGGER: u8 = 3;
const INCOMPRESSIBLE_SKIP_CHUNKS: u8 = 15;

#[derive(Default, Clone, Copy)]
struct ProbeBackoff {
    raw_streak: u8,
    skip_remaining: u8,
}

impl ProbeBackoff {
    fn should_probe(&mut self) -> bool {
        if self.skip_remaining > 0 {
            self.skip_remaining -= 1;
            return false;
        }
        true
    }

    fn record(&mut self, compressed: bool) {
        if compressed {
            self.raw_streak = 0;
            self.skip_remaining = 0;
        } else {
            self.raw_streak = self.raw_streak.saturating_add(1);
            if self.raw_streak >= INCOMPRESSIBLE_STREAK_TRIGGER {
                self.skip_remaining = INCOMPRESSIBLE_SKIP_CHUNKS;
            }
        }
    }
}

enum PreparedChunk {
    Raw,
    Compressed(usize),
}

// Keep only the outgoing frame and one incoming chunk. A dropped transfer can
// leave one bounded read/encode on the blocking pool, never a producer loop.
pub async fn send_chunks(
    mut file: impl std::io::Read + Send + 'static,
    mut left: u64,
    writer: &mut (impl AsyncWrite + Unpin),
) -> Result<u64, TransferError> {
    let mut raw = vec![0; CHUNK];
    let mut outgoing = vec![0; CHUNK];
    let mut compressed = Vec::new();
    let mut probe = Vec::with_capacity(PROBE_SAMPLE);
    let mut first_buf = Vec::new();
    let mut encoder = zstd::bulk::Compressor::new(1)?;
    let mut backoff = ProbeBackoff::default();
    let mut payload = 0u64;
    let mut outgoing_len = 0usize;
    let mut outgoing_logical = 0u64;

    loop {
        payload += outgoing_len as u64;
        let write = write_chunk(
            writer,
            outgoing,
            outgoing_len,
            outgoing_logical,
            &mut first_buf,
        );
        if left == 0 {
            write.await?;
            return Ok(payload);
        }

        let logical = left.min(CHUNK as u64);
        left -= logical;
        let len = logical as usize;
        let prepare = tokio::task::spawn_blocking(move || {
            let prepared = prepare_chunk(
                &mut file,
                &mut encoder,
                &mut raw,
                &mut probe,
                &mut compressed,
                len,
                &mut backoff,
            )?;
            Ok::<_, io::Error>((file, encoder, raw, probe, compressed, backoff, prepared))
        });
        let prepared;
        (
            outgoing,
            (file, encoder, raw, probe, compressed, backoff, prepared),
        ) = tokio::try_join!(write, async { prepare.await.map_err(io::Error::other)? })?;
        match prepared {
            PreparedChunk::Raw => {
                std::mem::swap(&mut outgoing, &mut raw);
                outgoing_len = len;
            }
            PreparedChunk::Compressed(written) => {
                std::mem::swap(&mut outgoing, &mut compressed);
                outgoing_len = written;
            }
        }
        outgoing_logical = logical;
    }
}

async fn write_chunk(
    writer: &mut (impl AsyncWrite + Unpin),
    wire: Vec<u8>,
    len: usize,
    logical: u64,
    first_buf: &mut Vec<u8>,
) -> io::Result<Vec<u8>> {
    if len == 0 {
        return Ok(wire);
    }
    let slice = wire
        .get(..len)
        .ok_or_else(|| io::Error::other("Transfer chunk slice out of bounds"))?;
    if block::packed(logical) {
        let prefix = (len as u32).to_be_bytes();
        write_prefixed_chunked(writer, &prefix, slice, first_buf).await?;
    } else {
        write_chunked(writer, slice).await?;
    }
    Ok(wire)
}

fn prepare_chunk(
    file: &mut impl std::io::Read,
    encoder: &mut zstd::bulk::Compressor<'_>,
    raw: &mut Vec<u8>,
    probe: &mut Vec<u8>,
    compressed: &mut Vec<u8>,
    len: usize,
    backoff: &mut ProbeBackoff,
) -> io::Result<PreparedChunk> {
    if raw.len() < len {
        raw.resize(CHUNK, 0);
    }
    let data = raw
        .get_mut(..len)
        .ok_or_else(|| io::Error::other("Transfer read buffer unavailable"))?;
    file.read_exact(data)?;
    if !block::packed(len as u64) {
        return Ok(PreparedChunk::Raw);
    }
    if !backoff.should_probe() {
        return Ok(PreparedChunk::Raw);
    }
    if len < PROBE_SAMPLE {
        probe.clear();
        if compress_chunk(encoder, data, probe)? {
            compressed.clear();
            compressed.extend_from_slice(probe);
            backoff.record(true);
            return Ok(PreparedChunk::Compressed(compressed.len()));
        }
        backoff.record(false);
        return Ok(PreparedChunk::Raw);
    }
    if let Some(sample) = data.get(..PROBE_SAMPLE) {
        probe.clear();
        if !compress_chunk(encoder, sample, probe)? {
            backoff.record(false);
            return Ok(PreparedChunk::Raw);
        }
    }
    compressed.clear();
    if compressed.capacity() < CHUNK {
        compressed.reserve_exact(CHUNK);
    }
    if compress_chunk(encoder, data, compressed)? {
        backoff.record(true);
        Ok(PreparedChunk::Compressed(compressed.len()))
    } else {
        backoff.record(false);
        Ok(PreparedChunk::Raw)
    }
}

fn compress_chunk(
    encoder: &mut zstd::bulk::Compressor<'_>,
    data: &[u8],
    wire: &mut Vec<u8>,
) -> io::Result<bool> {
    use zstd::zstd_safe::zstd_sys::ZSTD_ErrorCode::ZSTD_error_dstSize_tooSmall;
    // A frame larger than the fixed slot would be sent raw anyway.
    match encoder.compress_to_buffer(data, wire) {
        Ok(written) => Ok(written < data.len()),
        Err(e)
            if e.get_ref()
                .and_then(|err| err.downcast_ref::<zstd::Error>())
                .is_some_and(|err| err.is(ZSTD_error_dstSize_tooSmall)) =>
        {
            Ok(false)
        }
        Err(e) => Err(e),
    }
}

#[derive(Clone, Copy)]
pub(super) enum Phase {
    SendingData,
    WritingCommit,
    AwaitingReceipt,
}

// The payload future returns the writer only once the source has been rechecked.
// Keep reading failures even when the last payload or commit byte is blocked.
pub async fn commit<W: AsyncWrite + Unpin>(
    reader: impl AsyncRead + Unpin,
    payload: impl Future<Output = Result<W, TransferError>>,
) -> Result<(), TransferError> {
    commit_then(reader, payload, |_| async { Ok(()) }, |_| async { Ok(()) }).await?;
    Ok(())
}

// The next exchange can start writing as soon as the commit is flushed.
// Its reply must follow the receipt. Keep reading even if a write is blocked.
pub(super) async fn commit_then<R: AsyncRead + Unpin, W: AsyncWrite + Unpin, A, B, S, T>(
    mut reader: R,
    payload: impl Future<Output = Result<W, TransferError>>,
    send: impl FnOnce(W) -> S,
    receive: impl FnOnce(R) -> T,
) -> Result<(A, B), TransferError>
where
    S: Future<Output = Result<A, TransferError>>,
    T: Future<Output = Result<B, TransferError>>,
{
    let receipt = async move {
        let result = frame::read_json::<Receipt>(&mut reader).await;
        (reader, result)
    };
    tokio::pin!(receipt);
    let mut phase = Phase::SendingData;
    let transmit = async {
        let mut writer = payload.await?;
        phase = Phase::WritingCommit;
        // Even a failed flush may have delivered the commit.
        frame::write_json(&mut writer, &COMMIT)
            .await
            .map_err(|_| TransferError::UnknownOutcome)?;
        Ok::<_, TransferError>(writer)
    };
    let writer = tokio::select! {
        biased;
        (_, early) = &mut receipt => return Err(receipt_error(phase, early)),
        sent = transmit => sent?,
    };
    let write = send(writer);
    tokio::pin!(write);
    tokio::select! {
        biased;
        (reader, reply) = &mut receipt => {
            check_receipt(reply)?;
            tokio::try_join!(write, receive(reader))
        }
        sent = &mut write => {
            // A broken offer must not hide the previous commit's outcome.
            let (reader, reply) = receipt.await;
            check_receipt(reply)?;
            Ok((sent?, receive(reader).await?))
        }
    }
}

pub(super) fn check_receipt(reply: io::Result<Receipt>) -> Result<(), TransferError> {
    match reply {
        Ok(Receipt::Status(status)) if status == COMMITTED => Ok(()),
        other => Err(receipt_error(Phase::AwaitingReceipt, other)),
    }
}

pub(super) fn receipt_error(phase: Phase, reply: io::Result<Receipt>) -> TransferError {
    match reply {
        Ok(Receipt::Failure { failed })
            if failed.get("code").is_some_and(Value::is_string)
                && failed.get("message").is_some_and(Value::is_string) =>
        {
            TransferError::Rejected(failed.to_string())
        }
        _ if !matches!(phase, Phase::SendingData) => TransferError::UnknownOutcome,
        Ok(_) => TransferError::Rejected("Invalid or premature receipt".into()),
        Err(error) => error.into(),
    }
}

#[cfg(not(target_os = "android"))]
pub(super) async fn read_data(
    io: &mut (impl AsyncRead + Unpin),
    stage: &mut Upload,
    size: u64,
) -> crate::node::files::Result<u64> {
    let mut left = size;
    if size > block::MAX_BYTES {
        // Overlap chunk i+1 network read/decompression with chunk i blocking
        // write using two transfer-scoped 1 MiB buffers. Upload keeps StagedFile
        // ownership so any error or cancellation unlinks the unpublished stage.
        let mut file = Some(stage.take_std_file().await?);
        let mut decoder = block::Decoder::default();
        let mut read_buf = Vec::new();
        let mut write_buf = Vec::new();
        let mut write_len = 0usize;
        let mut payload = 0u64;
        let mut total_written = 0u64;

        loop {
            let write = async {
                let mut f = file.take().ok_or_else(|| {
                    crate::node::files::Error::Internal("Upload file handle unavailable".into())
                })?;
                let buf = std::mem::take(&mut write_buf);
                if write_len == 0 {
                    return Ok::<_, crate::node::files::Error>((f, buf));
                }
                let n = write_len;
                let (f, buf) = tokio::task::spawn_blocking(move || {
                    let slice = buf
                        .get(..n)
                        .ok_or_else(|| io::Error::other("Transfer write buffer unavailable"))?;
                    std::io::Write::write_all(&mut f, slice)?;
                    Ok::<_, io::Error>((f, buf))
                })
                .await
                .map_err(io::Error::other)??;
                Ok((f, buf))
            };
            if left == 0 {
                let (returned_file, _) = write.await?;
                stage.restore_std_file(returned_file, total_written);
                return Ok(payload);
            }
            let len = left.min(CHUNK as u64) as usize;
            left -= len as u64;
            let ((returned_file, returned_buf), encoded) =
                tokio::try_join!(write, decoder.read_into(io, len, &mut read_buf))?;
            file = Some(returned_file);
            write_buf = returned_buf;
            std::mem::swap(&mut read_buf, &mut write_buf);
            write_len = len;
            total_written += len as u64;
            payload += encoded;
        }
    }
    let mut buf = vec![0; left.min(BUFFER as u64) as usize];
    while left != 0 {
        let (chunk, _) = buf.split_at_mut(left.min(BUFFER as u64) as usize);
        io.read_exact(chunk).await?;
        stage.write(chunk).await?;
        left -= chunk.len() as u64;
    }
    Ok(size)
}

// The receiver knows the local outcome even if the sender has gone away.
pub async fn final_receipt(io: &mut (impl AsyncWrite + Unpin)) {
    if let Err(error) = frame::write_json(io, &COMMITTED).await {
        tracing::warn!(%error, "Transfer published but could not deliver its receipt");
    }
}
