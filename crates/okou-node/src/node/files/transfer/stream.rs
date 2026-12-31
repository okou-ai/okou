//! Streaming payload framing, digest comparison, and commit receipt handling.
use std::io;

use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};

use super::{TransferError, Upload, block, frame};

#[cfg(test)]
mod tests;

pub(super) const BUFFER: usize = 256 * 1024;
const CHUNK: usize = 1024 * 1024;

// Serde also accepts {"commit": null} for a unit enum variant. Only the
// literal JSON string authorizes publication in okou-tree/1.
pub(super) const COMMIT: &str = "commit";
pub(super) const COMMITTED: &str = "committed";

#[derive(Serialize, Deserialize)]
#[serde(untagged, deny_unknown_fields)]
pub(super) enum Receipt {
    Status(String),
    Failure { failed: Value },
}

// Once the expected input has arrived, the peer must wait for our digest
// or verdict. Stop scanning if it cancels the comparison in the meantime.
pub(super) async fn scan_while_connected<T>(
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

pub(super) async fn digest(
    file: &mut tokio::fs::File,
    mut left: u64,
) -> Result<[u8; 32], TransferError> {
    let mut hash = Sha256::new();
    let mut buf = vec![0; left.min(BUFFER as u64) as usize];
    while left != 0 {
        let (chunk, _) = buf.split_at_mut(left.min(BUFFER as u64) as usize);
        file.read_exact(chunk).await?;
        hash.update(&*chunk);
        left -= chunk.len() as u64;
    }
    Ok(hash.finalize().into())
}

// Only the sender reveals a digest. Both endpoints can scan while the other
// is reading, and the receiver needs no stage until it finds a difference.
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
        let mut data = BufReader::with_capacity(capacity, file.take(size));
        if tokio::io::copy_buf(&mut data, writer).await? != size {
            return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "Source truncated").into());
        }
    }
    Ok(size)
}

// Read and compress just one chunk on a blocking worker. The next read waits
// for the write, and commit_then can still interrupt either await on failure.
async fn send_chunks(
    mut file: std::fs::File,
    mut left: u64,
    writer: &mut (impl AsyncWrite + Unpin),
) -> Result<u64, TransferError> {
    let mut raw = vec![0; CHUNK];
    let mut compressed = Vec::new();
    let mut encoder = zstd::bulk::Compressor::new(1)?;
    let mut payload = 0;
    while left > 0 {
        let len = left.min(CHUNK as u64);
        let compressed_len;
        (file, raw, compressed, encoder, compressed_len) = tokio::task::spawn_blocking(move || {
            let (data, _) = raw.split_at_mut(len as usize);
            std::io::Read::read_exact(&mut file, data)?;
            let compressed_len = compress_chunk(&mut encoder, data, &mut compressed)?;
            Ok::<_, io::Error>((file, raw, compressed, encoder, compressed_len))
        })
        .await
        .map_err(io::Error::other)??;
        let data = match compressed_len {
            Some(written) => compressed
                .get(..written)
                .ok_or_else(|| io::Error::other("Compressed transfer chunk unavailable"))?,
            None => raw
                .get(..len as usize)
                .ok_or_else(|| io::Error::other("Raw transfer chunk unavailable"))?,
        };
        if block::packed(len) {
            writer.write_u32(data.len() as u32).await?;
        }
        writer.write_all(data).await?;
        payload += data.len() as u64;
        left -= len;
    }
    Ok(payload)
}

fn compress_chunk(
    encoder: &mut zstd::bulk::Compressor<'_>,
    data: &[u8],
    scratch: &mut Vec<u8>,
) -> io::Result<Option<usize>> {
    if !block::packed(data.len() as u64) {
        return Ok(None);
    }
    // A noisy prefix only skips its own chunk on mixed files.
    if let Some(sample) = data.get(..16 * 1024)
        && block::compress_to_scratch(encoder, sample, scratch)?.is_none()
    {
        return Ok(None);
    }
    block::compress_to_scratch(encoder, data, scratch)
}

#[derive(Clone, Copy)]
pub(super) enum Phase {
    SendingData,
    WritingCommit,
    AwaitingReceipt,
}

// The payload future returns the writer only once the source has been rechecked.
// Keep reading failures even when the last payload or commit byte is blocked.
pub(super) async fn commit<W: AsyncWrite + Unpin>(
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

pub(super) async fn read_data(
    io: &mut (impl AsyncRead + Unpin),
    stage: &mut Upload,
    size: u64,
) -> crate::node::files::Result<u64> {
    let mut left = size;
    if size > block::MAX_BYTES {
        let mut decoder = block::Decoder::default();
        let mut payload = 0;
        while left > 0 {
            let len = left.min(CHUNK as u64);
            let (data, encoded) = decoder.read(io, len as usize).await?;
            stage.write(&data).await?;
            payload += encoded;
            left -= len;
        }
        return Ok(payload);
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
pub(super) async fn final_receipt(io: &mut (impl AsyncWrite + Unpin)) {
    if let Err(error) = frame::write_json(io, &COMMITTED).await {
        tracing::warn!(%error, "Transfer published but could not deliver its receipt");
    }
}
