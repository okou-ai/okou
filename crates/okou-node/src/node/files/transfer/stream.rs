//! Exactly the offered byte count, followed by permission to publish. A clean
//! EOF alone cannot distinguish cancellation from a complete, stable source.
use std::{io, path::Path};

use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, BufReader};

use super::{FileAttributes, LocalFile, TransferError, Upload, frame, verify};
use crate::node::files::Error;

#[cfg(test)]
mod tests;

const BUFFER: usize = 256 * 1024;

// Serde also accepts {"commit": null} for a unit enum variant. Only the
// literal JSON string authorizes publication in okou-transfer/1.
const COMMIT: &str = "commit";
const SOURCE_CHANGED: &str = "sourceChanged";
const COMMITTED: &str = "committed";

#[derive(Serialize, Deserialize)]
#[serde(untagged, deny_unknown_fields)]
enum Receipt {
    Status(String),
    Failure { failed: Value },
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
            frame::write_json(&mut writer, &SOURCE_CHANGED).await?;
            return Err(error.into());
        }
        // Even a failed flush may have delivered the commit.
        commit_started = true;
        frame::write_json(&mut writer, &COMMIT)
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
        Ok(Receipt::Status(status)) if commit_started && status == COMMITTED => Ok(()),
        Ok(Receipt::Failure { failed })
            if failed.get("code").is_some_and(Value::is_string)
                && failed.get("message").is_some_and(Value::is_string) =>
        {
            Err(TransferError::Rejected(failed.to_string()))
        }
        _ if commit_started => Err(TransferError::UnknownOutcome),
        Ok(_) => Err(TransferError::Rejected(
            "Invalid or premature receipt".into(),
        )),
        Err(error) => Err(error.into()),
    }
}

pub(super) async fn receive(
    mut io: impl AsyncRead + AsyncWrite + Unpin,
    mut stage: Upload,
    size: u64,
    attributes: FileAttributes,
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
