//! One signed upgrade, one exact root. Sender and receiver swap roles on download.
mod client;
pub use client::via_daemon;
mod receive;
mod send;
#[cfg(test)]
mod tests;

use bytes::Bytes;
use http_body_util::{BodyExt, Full, Limited};
use hyper::StatusCode;
use hyper_util::rt::TokioIo;
use serde::{Deserialize, Serialize};
use std::{
    fs, io,
    path::{Path, PathBuf},
};

use super::{Error, Native, Offer, TransferError, native, stream};
use crate::activity_log::{PipeActivityRecord, append_activity_record, now_iso8601};
use crate::node::{
    files::{self, Conflict},
    frame::{self, MAX_HEADER_BYTES},
    http::{self, Response, UpgradeSlot},
    iroh::client::IrohSession,
    ticket::SCOPE_FS,
};

pub(in crate::node) const ROUTE: &str = "/v1/fs/tree";
pub(super) const PROTOCOL: &str = "okou-tree/1";
const MAX_ENTRIES: usize = 64;
const MAX_BYTES: u64 = 8 * 1024 * 1024;
const MAX_DEPTH: usize = 64;

#[derive(Clone, Copy, Debug, Serialize, Deserialize, clap::ValueEnum)]
#[serde(rename_all = "lowercase")]
pub enum Direction {
    Upload,
    Download,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Open {
    direction: Direction,
    path: String,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase", deny_unknown_fields)]
enum Entry {
    File { name: String, file: Offer },
    Directory { name: String, directory: Offer },
    Link { name: String, target: String },
    Leave,
}

impl Entry {
    fn bytes(&self) -> u64 {
        match self {
            Entry::File { file, .. } => file.stamp.size,
            _ => 0,
        }
    }
}

#[derive(Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
enum Decision {
    Copy,
    Skip,
    Compare,
}

#[derive(Serialize, Deserialize)]
#[serde(untagged, deny_unknown_fields)]
enum ResponseFrame {
    Decisions { decisions: Vec<Decision> },
    Failure { failed: serde_json::Value },
}

#[derive(Default, Debug, Serialize)]
pub struct Stats {
    pub files: u64,
    pub skipped: u64,
    pub bytes: u64,
    pub batches: u64,
}

fn check_name(name: &str) -> files::Result<()> {
    if matches!(name, "" | "." | "..") || name.contains(['/', '\0']) || native::staging(name) {
        return Err(Error::BadRequest("Invalid or reserved transfer entry name"));
    }
    Ok(())
}

fn check_location(path: &Path, handle: &fs::File) -> files::Result<()> {
    native::check_location(&fs::symlink_metadata(path)?, handle)
}

fn root(path: &Path) -> files::Result<PathBuf> {
    let raw = path.as_os_str().as_encoded_bytes();
    if raw.ends_with(b"/.") || raw.ends_with(b"/") {
        return Err(Error::BadRequest(
            "Use an exact transfer path without a trailing slash",
        ));
    }
    check_name(
        path.file_name()
            .and_then(|s| s.to_str())
            .ok_or(Error::PermissionDenied)?,
    )?;
    Ok(std::path::absolute(path)?)
}

use receive::Target;

enum Endpoint {
    Send(PathBuf),
    Receive(Target),
}

impl Endpoint {
    // The first offer can arrive long after negotiation. Bind the receiver
    // to its original parent and destination before waiting for the peer.
    async fn local(direction: Direction, path: &Path) -> files::Result<Self> {
        let path = root(path)?;
        match direction {
            Direction::Upload => Ok(Self::Send(path)),
            Direction::Download => Ok(Self::Receive(Target::pin(path).await?)),
        }
    }

    async fn transfer(
        self,
        io: http::UpgradedIo,
        caches: Option<&Caches>,
    ) -> Result<Stats, TransferError> {
        match self {
            Self::Send(path) => send::tree(io, path).await,
            Self::Receive(root) => receive::tree(io, root, caches).await,
        }
    }
}

#[derive(Clone)]
struct Caches {
    index: std::sync::Arc<crate::node::fs_search::WorkspaceFileIndex>,
    pages: std::sync::Arc<files::DirectoryPages>,
}

impl Caches {
    fn invalidate(&self) {
        self.index.invalidate();
        self.pages.invalidate();
    }
}

struct Activity {
    record: PipeActivityRecord,
    caches: Option<Caches>,
}

impl Drop for Activity {
    fn drop(&mut self) {
        let mut record = std::mem::take(&mut self.record);
        let caches = self.caches.take();
        tokio::task::spawn_blocking(move || {
            // A cancelled receiver can leave some published entries.
            if let Some(caches) = caches {
                caches.invalidate();
            }
            record.finished_at = Some(now_iso8601());
            append_activity_record(&record);
        });
    }
}

pub(super) async fn accept(
    host: Native<'_>,
    bytes: &[u8],
    upgrade: UpgradeSlot,
    on_upgrade: hyper::upgrade::OnUpgrade,
) -> files::Result<Response> {
    let Open { direction, path } =
        serde_json::from_slice(bytes).map_err(|_| Error::BadRequest("Invalid tree request"))?;
    let path = native::resolve(&host.ctx.directories, &files::target_address(path)?)?;
    let path = root(&path)?;
    let upload = matches!(direction, Direction::Upload);
    let mut activity = Activity {
        record: PipeActivityRecord {
            id: uuid::Uuid::new_v4().to_string(),
            kind: if upload { "upload" } else { "download" },
            status: "failed",
            reason: host.labels.reason,
            thread_id: host.labels.thread_id,
            thread_title: host.labels.thread_title,
            source: (!upload).then(|| path.display().to_string()),
            destination: upload.then(|| path.display().to_string()),
            started_at: now_iso8601(),
            ..Default::default()
        },
        caches: upload.then(|| Caches {
            index: host.ctx.fs_index.clone(),
            pages: host.ctx.directory_pages.clone(),
        }),
    };
    let endpoint = match direction {
        Direction::Upload => Endpoint::Receive(Target::pin(path).await?),
        Direction::Download => Endpoint::Send(path),
    };
    upgrade.arm(on_upgrade, move |io| async move {
        let result = endpoint.transfer(io, activity.caches.as_ref()).await;
        // The receiver already invalidated caches before returning its result.
        activity.caches = None;
        if let Ok(stats) = &result {
            activity.record.bytes_transferred = Some(stats.bytes);
            activity.record.status = "succeeded";
        }
        drop(activity);
        result.map(|_| ()).map_err(io::Error::other)
    });
    Ok(http::upgrade_response(PROTOCOL, &[]))
}

fn request(
    direction: Direction,
    remote: &str,
) -> Result<hyper::Request<Full<Bytes>>, TransferError> {
    let path = files::target_address(remote.to_owned())?;
    let body = serde_json::to_vec(&Open { direction, path }).map_err(io::Error::other)?;
    Ok(hyper::Request::post(ROUTE)
        .header("Host", "node")
        .header("Connection", "Upgrade")
        .header("Upgrade", PROTOCOL)
        .header("Content-Type", "application/json")
        .body(Full::new(Bytes::from(body)))
        .map_err(io::Error::other)?)
}

async fn run(
    response: hyper::Response<hyper::body::Incoming>,
    local: Endpoint,
) -> Result<Stats, TransferError> {
    let status = response.status();
    if status != StatusCode::SWITCHING_PROTOCOLS || !http::has_upgrade(response.headers(), PROTOCOL)
    {
        let body = Limited::new(response.into_body(), MAX_HEADER_BYTES)
            .collect()
            .await
            .map_err(io::Error::other)?
            .to_bytes();
        return Err(TransferError::Rejected(format!(
            "Tree transfer unavailable (HTTP {status}): {}",
            String::from_utf8_lossy(&body)
        )));
    }
    let io = TokioIo::new(
        hyper::upgrade::on(response)
            .await
            .map_err(io::Error::other)?,
    );
    local.transfer(io, None).await
}

impl IrohSession {
    /// Copy a file or tree into the exact destination path. Never remove unrelated children.
    pub async fn transfer_tree(
        &self,
        direction: Direction,
        local: &Path,
        remote: &str,
    ) -> Result<Stats, TransferError> {
        let local = Endpoint::local(direction, local).await?;
        let response = self
            .request(SCOPE_FS, request(direction, remote)?)
            .await
            .map_err(TransferError::Rejected)?;
        run(response, local).await
    }
}
