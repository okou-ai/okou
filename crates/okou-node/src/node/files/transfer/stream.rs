//! Exactly the offered byte count, followed by permission to publish. A clean
//! EOF alone cannot distinguish cancellation from a complete, stable source.
use std::{io, path::Path};

use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWrite, AsyncWriteExt, BufReader};

use super::{
    Destination, FileAttributes, LocalFile, Outcome, TransferError, Upload, frame, verify,
    verify_version,
};
use crate::node::files::{Error, native::HostUpload};

#[cfg(test)]
mod tests;

pub(super) const BUFFER: usize = 256 * 1024;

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
    path: &Path,
    old: &std::fs::Metadata,
) -> Result<Option<[u8; 32]>, TransferError> {
    match tokio::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .await
    {
        Ok(mut file) => {
            verify_version(old, &file.metadata().await?)?;
            Ok(Some(digest(&mut file, old.len()).await?))
        }
        // A write-only file can still be replaced under normal publication rules.
        Err(err) if err.kind() == io::ErrorKind::PermissionDenied => Ok(None),
        Err(err) => Err(err.into()),
    }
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
        let scan = destination_digest(&dest.path, old);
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
    source: &LocalFile,
) -> Result<(), TransferError> {
    if let Err(error) = verify(path, &source.meta).await {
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
            confirm_source(&mut io, path, &source).await?;
            frame::write_json(&mut io, &UNCHANGED).await?;
            return Ok(Outcome::Skipped);
        }
        source.file.rewind().await?;
    }
    let (reader, mut writer) = tokio::io::split(io);
    commit(
        reader,
        async {
            copy(&mut source, &mut writer).await?;
            confirm_source(&mut writer, path, &source).await?;
            Ok(writer)
        },
        None::<()>,
    )
    .await?;
    Ok(Outcome::Transferred(size))
}

pub(super) async fn copy(
    source: &mut LocalFile,
    writer: &mut (impl AsyncWrite + Unpin),
) -> Result<(), TransferError> {
    let size = source.meta.len();
    if size != 0 {
        let capacity = size.min(BUFFER as u64) as usize;
        let mut data = BufReader::with_capacity(capacity, (&mut source.file).take(size));
        if tokio::io::copy_buf(&mut data, writer).await? != size {
            return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "Source truncated").into());
        }
    }
    Ok(())
}

enum Phase {
    SendingData,
    WritingCommit,
    AwaitingReceipt,
}

// The payload future returns the writer only once the source has been rechecked.
// Keep reading failures even when the last payload or commit byte is blocked.
pub(super) async fn commit<W: AsyncWrite + Unpin>(
    mut reader: impl AsyncRead + Unpin,
    payload: impl Future<Output = Result<W, TransferError>>,
    next_offer: Option<impl Serialize>,
) -> Result<(), TransferError> {
    let receipt = frame::read_json::<Receipt>(&mut reader);
    tokio::pin!(receipt);
    let mut phase = Phase::SendingData;
    let transmit = async {
        let mut writer = payload.await?;
        phase = Phase::WritingCommit;
        // Even a failed flush may have delivered the commit.
        frame::write_json(&mut writer, &COMMIT)
            .await
            .map_err(|_| TransferError::UnknownOutcome)?;
        phase = Phase::AwaitingReceipt;
        Ok::<_, TransferError>(writer)
    };
    let mut writer = tokio::select! {
        biased;
        early = &mut receipt => return check_receipt(phase, early),
        sent = transmit => sent?,
    };
    // Only metadata may run ahead of the receipt. A failure cancels even
    // a flow-controlled write of the next offer.
    tokio::try_join!(async { check_receipt(phase, receipt.await) }, async {
        if let Some(offer) = next_offer {
            frame::write_json(&mut writer, &offer)
                .await
                .map_err(|_| TransferError::UnknownOutcome)?;
        }
        Ok(())
    })?;
    Ok(())
}

fn check_receipt(phase: Phase, reply: io::Result<Receipt>) -> Result<(), TransferError> {
    match reply {
        Ok(Receipt::Status(status))
            if matches!(phase, Phase::AwaitingReceipt) && status == COMMITTED =>
        {
            Ok(())
        }
        Ok(Receipt::Failure { failed })
            if failed.get("code").is_some_and(Value::is_string)
                && failed.get("message").is_some_and(Value::is_string) =>
        {
            Err(TransferError::Rejected(failed.to_string()))
        }
        _ if !matches!(phase, Phase::SendingData) => Err(TransferError::UnknownOutcome),
        Ok(_) => Err(TransferError::Rejected(
            "Invalid or premature receipt".into(),
        )),
        Err(error) => Err(error.into()),
    }
}

pub(super) async fn read_data(
    io: &mut (impl AsyncRead + Unpin),
    stage: &mut Upload,
    mut left: u64,
) -> crate::node::files::Result<()> {
    let mut buf = vec![0; left.min(BUFFER as u64) as usize];
    while left != 0 {
        let (chunk, _) = buf.split_at_mut(left.min(BUFFER as u64) as usize);
        io.read_exact(chunk).await?;
        stage.write(chunk).await?;
        left -= chunk.len() as u64;
    }
    Ok(())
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
    let receipt = match &result {
        Ok(()) => Receipt::Status(COMMITTED.into()),
        Err(err) => Receipt::Failure {
            failed: err.details().1.into(),
        },
    };
    // The receiver knows the local outcome even if the sender has gone away.
    if let Err(error) = frame::write_json(&mut io, &receipt).await
        && result.is_ok()
    {
        tracing::warn!(%error, "File published but could not deliver its receipt");
    }
    Ok(result?)
}
