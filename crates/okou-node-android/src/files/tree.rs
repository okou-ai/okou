//! SAF tree endpoint. One request owns the walk, active stream and unpublished stage.
//! Only the in-process storage owner resolves a basis. No local path goes on the wire.
mod receive;
mod send;
use super::{Operation, Saf, open, unavailable};
use okou_node::node::{
    files::{
        self, Error,
        transfer::{
            self, BLAKE3, REUSE, TransferError,
            wire::{self, Direction},
        },
    },
    frame,
    http::{self, Request, Response, UpgradeSlot},
};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::io;

fn changed() -> Error {
    Error::PreconditionFailed(files::Conflict::VersionMismatch)
}

// Also read to EOF on known-length documents. A pipe can fail at EOF or return
// more bytes than its provider advertised.
fn read_file(
    file: &impl Operation,
    index: usize,
    mut left: u64,
    mut consume: impl FnMut(&[u8]) -> files::Result<()>,
) -> files::Result<()> {
    open(file, json!({"op":"treeRead","index":index}))?;
    while let Some(bytes) = file.read().map_err(|_| unavailable())? {
        left = left.checked_sub(bytes.len() as u64).ok_or_else(changed)?;
        consume(&bytes)?;
    }
    if left != 0 {
        return Err(changed());
    }
    Ok(())
}

impl<T: Operation> Saf<T> {
    async fn command(&self, request: Value) -> files::Result<Value> {
        self.call(move |file| Ok(open(file, request)?.body.unwrap_or_default()))
            .await
    }

    pub(super) async fn tree(self, req: Request, slot: UpgradeSlot) -> Response {
        let reuse = req.headers().get(REUSE) == Some(&BLAKE3);
        let (request, on_upgrade) = match transfer::open(req).await {
            Ok(value) => value,
            Err(response) => return *response,
        };
        let upload = matches!(request.direction, Direction::Upload);
        let op = if upload { "treeUpload" } else { "treeDownload" };
        if let Err(err) = self.command(json!({"op":op,"path":request.path})).await {
            return err.response();
        }
        slot.arm(on_upgrade, move |mut io| async move {
            let result = if upload {
                let result = self.receive(&mut io, reuse).await;
                if let Err(error) = &result {
                    let failed = json!({"code":"transfer_failed","message":error.to_string(),"partial":true});
                    let _ = frame::write_json(&mut io, &wire::Receipt::Failure { failed }).await;
                }
                result
            } else {
                self.send(&mut io, reuse).await
            };
            result.map_err(io::Error::other)
        });
        let headers: &[_] = if reuse { &[(REUSE, BLAKE3)] } else { &[] };
        http::upgrade_response(wire::PROTOCOL, headers)
    }

    async fn digest(&self, index: usize, size: u64) -> Result<[u8; 32], TransferError> {
        Ok(self
            .call(move |file| {
                let mut hash = Sha256::new();
                read_file(file, index, size, |bytes| {
                    hash.update(bytes);
                    Ok(())
                })?;
                Ok(hash.finalize().into())
            })
            .await?)
    }
}
