//! Exactly the offered byte count, followed by permission to publish. A clean
//! EOF alone cannot distinguish cancellation from a complete, stable source.
use std::{io, path::Path, time::SystemTime};

use serde::{Deserialize, Serialize};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, BufReader};

use super::{LocalFile, TransferError, Upload, frame, verify};
use crate::node::files::Error;

#[cfg(test)]
mod tests;

const BUFFER: usize = 256 * 1024;

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
enum Finish {
    Commit,
    SourceChanged,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
enum Receipt {
    Committed,
    Failed(serde_json::Value),
}

pub(super) async fn send(
    io: impl AsyncRead + AsyncWrite + Unpin,
    mut source: LocalFile,
    path: &Path,
) -> Result<(), TransferError> {
    let (mut reader, mut writer) = tokio::io::split(io);
    let receipt = frame::read_json::<Receipt>(&mut reader);
    tokio::pin!(receipt);
    let size = source.meta.len();
    let mut commit_started = false;
    let transmit = async {
        if size != 0 {
            let capacity = size.min(BUFFER as u64) as usize;
            let mut data = BufReader::with_capacity(capacity, (&mut source.file).take(size));
            if tokio::io::copy_buf(&mut data, &mut writer).await? != size {
                return Err(
                    io::Error::new(io::ErrorKind::UnexpectedEof, "Source truncated").into(),
                );
            }
        }
        if let Err(error) = verify(path, &source.meta).await {
            frame::write_json(&mut writer, &Finish::SourceChanged).await?;
            return Err(error.into());
        }
        // Even a failed flush may have delivered the commit.
        commit_started = true;
        frame::write_json(&mut writer, &Finish::Commit)
            .await
            .map_err(|_| TransferError::UnknownOutcome)
    };
    // A full disk can stop the receiver at any write, including the last one.
    // Keep reading its reply even if the commit itself is flow controlled.
    let reply = tokio::select! {
        biased;
        early = &mut receipt => early,
        sent = transmit => {
            sent?;
            receipt.await
        }
    };
    match reply {
        Ok(Receipt::Committed) if commit_started => Ok(()),
        Ok(Receipt::Committed) => Err(TransferError::Rejected("Premature commit receipt".into())),
        Ok(Receipt::Failed(error)) => Err(TransferError::Rejected(error.to_string())),
        Err(_) if commit_started => Err(TransferError::UnknownOutcome),
        Err(error) => Err(error.into()),
    }
}

pub(super) async fn receive(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    mut stage: Upload,
    size: u64,
    modified: SystemTime,
) -> Result<(), TransferError> {
    let result = async {
        let mut left = size;
        let mut buf = vec![0; left.min(BUFFER as u64) as usize];
        while left != 0 {
            let (chunk, _) = buf.split_at_mut(left.min(BUFFER as u64) as usize);
            io.read_exact(chunk).await?;
            stage.write(chunk).await?;
            left -= chunk.len() as u64;
        }
        match frame::read_json::<Finish>(&mut io).await? {
            Finish::Commit => stage.finish(Some(modified)).await.map(|_| ()),
            Finish::SourceChanged => Err(Error::BadRequest("Source changed during transfer")),
        }
    }
    .await;
    let receipt = match &result {
        Ok(()) => Receipt::Committed,
        Err(err) => Receipt::Failed(err.details().1.into()),
    };
    // The receiver knows the local outcome even if the sender has gone away.
    if let Err(error) = frame::write_json(&mut io, &receipt).await
        && result.is_ok()
    {
        tracing::warn!(%error, "File published but could not deliver its receipt");
    }
    Ok(result?)
}
