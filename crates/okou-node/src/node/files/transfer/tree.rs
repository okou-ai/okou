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
use hyper::header::{HeaderMap, HeaderName, HeaderValue};
use hyper_util::rt::TokioIo;
use serde::{Deserialize, Serialize};
use std::{
    fs, io,
    path::{Path, PathBuf},
};
use tokio_util::io::{InspectReader, InspectWriter};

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
pub(super) const PROTOCOL: &str = "okou-tree/2";
const BATCH_HEADER: HeaderName = HeaderName::from_static("okou-tree-batch");
const DEFAULT_ENTRIES: usize = 64;
const MAX_ENTRIES: usize = 256;
const MAX_BYTES: u64 = 8 * 1024 * 1024;
const MAX_DEPTH: usize = 64;

fn supports_large_batches() -> bool {
    // The sender pins two batches at once. Keep at least half the descriptor
    // limit for directories, the pending entry and other work in the process.
    crate::config::open_file_limit()
        .is_some_and(|limit| limit.rlim_cur >= (4 * MAX_ENTRIES) as libc::rlim_t)
}

// Only an explicit offer and echo change the bound. Never use a peer-supplied
// number as an allocation limit.
fn batch_limit(headers: &HeaderMap) -> usize {
    if headers.get(BATCH_HEADER) == Some(&HeaderValue::from(MAX_ENTRIES))
        && supports_large_batches()
    {
        MAX_ENTRIES
    } else {
        DEFAULT_ENTRIES
    }
}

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
#[serde(rename_all = "camelCase", deny_unknown_fields)]
enum Entry {
    File(String, #[serde(with = "attributes")] Offer),
    Directory(String, #[serde(with = "attributes")] Offer),
    Link(String, String),
    Leave,
}

// Keep one copy of the validation rules in Offer. Tree frames repeat these
// fields thousands of times, so only the tree wire format omits their names.
mod attributes {
    use super::super::{Offer, Stamp};
    use serde::{Deserialize, Deserializer, Serialize, Serializer};

    pub(super) fn serialize<S: Serializer>(
        offer: &Offer,
        serializer: S,
    ) -> Result<S::Ok, S::Error> {
        let Stamp {
            size,
            mtime,
            mtime_ns,
        } = offer.stamp;
        (size, mtime, mtime_ns, offer.mode).serialize(serializer)
    }

    pub(super) fn deserialize<'de, D: Deserializer<'de>>(
        deserializer: D,
    ) -> Result<Offer, D::Error> {
        let (size, mtime, mtime_ns, mode) = Deserialize::deserialize(deserializer)?;
        Ok(Offer {
            stamp: Stamp {
                size,
                mtime,
                mtime_ns,
            },
            mode,
        })
    }
}

impl Entry {
    fn bytes(&self) -> u64 {
        match self {
            Entry::File(_, file) => file.stamp.size,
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
    pub comparison_batches: u64,
    pub control_bytes: u64,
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
        max_entries: usize,
    ) -> Result<Stats, TransferError> {
        // Count the actual upgraded stream, including digests and receipts in both directions.
        let (mut read, mut written) = (0_u64, 0_u64);
        let io = InspectReader::new(io, |data| read += data.len() as u64);
        let io = InspectWriter::new(io, |data| written += data.len() as u64);
        let mut stats = match self {
            Self::Send(path) => send::tree(io, path, max_entries).await,
            Self::Receive(root) => receive::tree(io, root, caches, max_entries).await,
        }?;
        stats.control_bytes = read + written - stats.bytes;
        Ok(stats)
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
    headers: &HeaderMap,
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
    let limit = batch_limit(headers);
    upgrade.arm(on_upgrade, move |io| async move {
        let result = endpoint.transfer(io, activity.caches.as_ref(), limit).await;
        // The receiver already invalidated caches before returning its result.
        activity.caches = None;
        if let Ok(stats) = &result {
            activity.record.bytes_transferred = Some(stats.bytes);
            activity.record.status = "succeeded";
        }
        drop(activity);
        result.map(|_| ()).map_err(io::Error::other)
    });
    if limit == MAX_ENTRIES {
        Ok(http::upgrade_response(
            PROTOCOL,
            &[(BATCH_HEADER, HeaderValue::from(MAX_ENTRIES))],
        ))
    } else {
        Ok(http::upgrade_response(PROTOCOL, &[]))
    }
}

fn request(
    direction: Direction,
    remote: &str,
) -> Result<hyper::Request<Full<Bytes>>, TransferError> {
    let path = files::target_address(remote.to_owned())?;
    let body = serde_json::to_vec(&Open { direction, path }).map_err(io::Error::other)?;
    let mut request = hyper::Request::post(ROUTE)
        .header("Host", "node")
        .header("Connection", "Upgrade")
        .header("Upgrade", PROTOCOL)
        .header("Content-Type", "application/json");
    if supports_large_batches() {
        request = request.header(BATCH_HEADER, MAX_ENTRIES);
    }
    Ok(request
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
    let limit = batch_limit(response.headers());
    let io = TokioIo::new(
        hyper::upgrade::on(response)
            .await
            .map_err(io::Error::other)?,
    );
    local.transfer(io, None, limit).await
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
