//! Exactly the offered byte count, followed by permission to publish. A clean
//! EOF alone cannot distinguish cancellation from a complete, stable source.
use std::{
    io,
    path::{Path, PathBuf},
};

use rustix::fs::Stat;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWrite, AsyncWriteExt, BufReader};

use super::{
    Destination, FileAttributes, FileVersion, LocalFile, Outcome, TransferError, Upload, block,
    delta, frame, verify, verify_version,
};
use crate::node::files::{Error, native::HostUpload};

#[cfg(test)]
mod tests;

pub(super) const BUFFER: usize = 256 * 1024;
const CHUNK: usize = 1024 * 1024;

// Serde also accepts {"commit": null} for a unit enum variant. Only the
// literal JSON string authorizes publication in okou-transfer/1.
pub(super) const COMMIT: &str = "commit";
const UNCHANGED: &str = "unchanged";
const SOURCE_CHANGED: &str = "sourceChanged";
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

pub(super) async fn receive_checked(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    dest: Destination,
    host: Option<HostUpload>,
    size: u64,
    attributes: FileAttributes,
) -> Result<Outcome, TransferError> {
    let old = dest
        .existing
        .as_ref()
        .ok_or(Error::BadRequest("Missing comparison file"))?;
    let mut remote = [0; 32];
    let local = {
        // Keep the same read_exact future if the scan wins partway through
        // the remote digest. Restarting it would lose the bytes already read.
        let read = io.read_exact(&mut remote);
        let scan = destination_digest(&dest.path, dest.existing.as_ref());
        tokio::pin!(read, scan);
        tokio::select! {
            biased;
            received = &mut read => {
                received?;
                scan_while_connected(&mut io, scan).await?
            }
            result = &mut scan => {
                let hash = result?;
                read.await?;
                hash
            }
        }
    };
    if local == Some(remote) {
        verify_version(old, &tokio::fs::symlink_metadata(&dest.path).await?)?;
        frame::write_json(&mut io, &true).await?;
        // The digest may have been in flight while the source was replaced.
        // A match alone cannot tell the downloader whether the sender agreed.
        match frame::read_json::<String>(&mut io).await?.as_str() {
            UNCHANGED => {}
            SOURCE_CHANGED => {
                return Err(Error::BadRequest("Source changed during comparison").into());
            }
            _ => return Err(Error::BadRequest("Invalid comparison completion").into()),
        }
        if host.is_none() {
            // The local download destination must still be current after the reply.
            verify_version(old, &tokio::fs::symlink_metadata(&dest.path).await?)?;
        }
        return Ok(Outcome::Skipped);
    }
    frame::write_json(&mut io, &false).await?;
    let stage = match dest.stage(host).await {
        Ok(stage) => stage,
        Err(err) => {
            let failure = Receipt::Failure {
                failed: err.details().1.into(),
            };
            frame::write_json(&mut io, &failure).await?;
            return Err(err.into());
        }
    };
    receive(io, stage, size, attributes).await?;
    Ok(Outcome::Transferred(size))
}

async fn confirm_source(
    writer: &mut (impl AsyncWrite + Unpin),
    path: &Path,
    meta: &std::fs::Metadata,
) -> Result<(), TransferError> {
    if let Err(error) = verify(path, meta).await {
        frame::write_json(writer, &SOURCE_CHANGED).await?;
        return Err(error.into());
    }
    Ok(())
}

pub(super) async fn send(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    mut source: LocalFile,
    path: &Path,
    compare: bool,
) -> Result<Outcome, TransferError> {
    let size = source.meta.len();
    if compare {
        let hash = scan_while_connected(&mut io, digest(&mut source.file, size)).await?;
        verify(path, &source.meta).await?;
        io.write_all(&hash).await?;
        io.flush().await?;
        if frame::read_json::<bool>(&mut io).await? {
            confirm_source(&mut io, path, &source.meta).await?;
            frame::write_json(&mut io, &UNCHANGED).await?;
            return Ok(Outcome::Skipped);
        }
        source.file.rewind().await?;
    }
    let (reader, mut writer) = tokio::io::split(io);
    commit(reader, async {
        copy(source.file, size, &mut writer).await?;
        confirm_source(&mut writer, path, &source.meta).await?;
        Ok(writer)
    })
    .await?;
    Ok(Outcome::Transferred(size))
}

pub(super) async fn send_delta(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    source: LocalFile,
    path: &Path,
) -> Result<Outcome, TransferError> {
    let size = source.meta.len();
    let raw_sig = delta::read_signature_frame(&mut io).await?;
    let mut sig_slice = raw_sig.as_slice();
    let sig = delta::Signature::decode_from(&mut sig_slice)?;
    if !sig_slice.is_empty() {
        return Err(Error::BadRequest("Trailing bytes in block signature").into());
    }
    let (reader, mut writer) = tokio::io::split(io);
    commit(reader, async {
        delta::send_stream(source.file.into_std().await, size, sig, &mut writer).await?;
        confirm_source(&mut writer, path, &source.meta).await?;
        Ok(writer)
    })
    .await?;
    Ok(Outcome::Transferred(size))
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
    let mut encoder = zstd::bulk::Compressor::new(1)?;
    let mut payload = 0;
    while left > 0 {
        let len = left.min(CHUNK as u64);
        let encoded;
        (file, raw, encoder, encoded) = tokio::task::spawn_blocking(move || {
            let (data, _) = raw.split_at_mut(len as usize);
            std::io::Read::read_exact(&mut file, data)?;
            let encoded = compress_chunk(&mut encoder, data)?;
            Ok::<_, io::Error>((file, raw, encoder, encoded))
        })
        .await
        .map_err(io::Error::other)??;
        let data = encoded.as_deref().unwrap_or(raw.split_at(len as usize).0);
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
) -> io::Result<Option<Vec<u8>>> {
    if !block::packed(data.len() as u64) {
        return Ok(None);
    }
    // A noisy prefix only skips its own chunk on mixed files.
    if let Some(sample) = data.get(..16 * 1024)
        && block::compress(encoder, sample)?.is_none()
    {
        return Ok(None);
    }
    block::compress(encoder, data)
}

enum Phase {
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

fn check_receipt(reply: io::Result<Receipt>) -> Result<(), TransferError> {
    match reply {
        Ok(Receipt::Status(status)) if status == COMMITTED => Ok(()),
        other => Err(receipt_error(Phase::AwaitingReceipt, other)),
    }
}

fn receipt_error(phase: Phase, reply: io::Result<Receipt>) -> TransferError {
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

pub(super) async fn receive(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    mut stage: Upload,
    size: u64,
    attributes: FileAttributes,
) -> Result<(), TransferError> {
    let result = async {
        read_data(&mut io, &mut stage, size).await?;
        match frame::read_json::<String>(&mut io).await?.as_str() {
            COMMIT => stage.finish(Some(attributes)).await.map(|_| ()),
            SOURCE_CHANGED => Err(Error::BadRequest("Source changed during transfer")),
            _ => Err(Error::BadRequest("Invalid transfer completion")),
        }
    }
    .await;
    if let Err(err) = &result {
        let failure = Receipt::Failure {
            failed: err.details().1.into(),
        };
        let _ = frame::write_json(&mut io, &failure).await;
    } else {
        final_receipt(&mut io).await;
    }
    Ok(result?)
}

pub(super) async fn receive_delta(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    path: PathBuf,
    old: Stat,
    mut stage: Upload,
    size: u64,
    attributes: FileAttributes,
) -> Result<Outcome, TransferError> {
    let prepared = scan_while_connected(&mut io, async {
        let result = async {
            match super::open_basis(&path, &old).await? {
                Some(file) => {
                    let (basis, sig, raw) = delta::compute_signature_blocking(
                        file.into_std().await,
                        old.st_size as u64,
                        Some(FileVersion::from(&old)),
                    )
                    .await?;
                    Ok::<_, Error>((Some(basis), sig, raw))
                }
                None => {
                    let sig = delta::Signature::empty();
                    let mut raw = Vec::new();
                    sig.encode_into(&mut raw);
                    Ok((None, sig, raw))
                }
            }
        }
        .await;
        Ok(result)
    })
    .await?;
    let (basis, sig, raw_sig) = match prepared {
        Ok(prepared) => prepared,
        Err(err) => {
            let _ = delta::write_signature_failure(&mut io, err.details().1.into()).await;
            return Err(err.into());
        }
    };
    delta::write_signature_frame(&mut io, &raw_sig).await?;

    let result = async {
        let (_, basis) = delta::apply_stream(&mut io, &mut stage, &sig, basis, size).await?;
        if let Some(basis_file) = basis {
            let meta = tokio::fs::File::from_std(basis_file).metadata().await?;
            verify_version(&old, &meta)?;
        }
        match frame::read_json::<String>(&mut io).await?.as_str() {
            COMMIT => stage.finish(Some(attributes)).await.map(|_| ()),
            SOURCE_CHANGED => Err(Error::BadRequest("Source changed during transfer")),
            _ => Err(Error::BadRequest("Invalid transfer completion")),
        }
    }
    .await;
    if let Err(err) = &result {
        let failure = Receipt::Failure {
            failed: err.details().1.into(),
        };
        let _ = frame::write_json(&mut io, &failure).await;
    } else {
        final_receipt(&mut io).await;
    }
    result?;
    Ok(Outcome::Transferred(size))
}
