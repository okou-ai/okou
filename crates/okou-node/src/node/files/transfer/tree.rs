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
    ffi::CStr,
    fs, io,
    os::fd::BorrowedFd,
    path::{Path, PathBuf},
};
use tokio_util::io::{InspectReader, InspectWriter};

use super::block::{self, MAX_BYTES};
use super::{
    Error, FileVersion, Native, Offer, REUSE, SHA256, TransferError, delta, native, stream,
    verify_version,
};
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
const MAX_ENTRIES: usize = 256;
const MAX_WINDOW: usize = 8 * MAX_ENTRIES;
const MAX_DEPTH: usize = 64;

const MIN_DIRECTORIES: usize = MAX_DEPTH + 4;
const LOW_DIRECTORIES: usize = 164;
const MAX_DIRECTORIES: usize = MAX_WINDOW / 2;

// With 256 descriptors, share the headroom above two traversal stacks.
// One receiver can hold 164 pinned directories + 2 staged files, another 68 + 2.
// Never wait on an unrelated peer to start a transfer.
struct ReceiverBudget {
    directories: usize,
    _extra: Option<tokio::sync::SemaphorePermit<'static>>,
}

impl ReceiverBudget {
    fn reserve() -> Self {
        static EXTRA: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(1);
        let (directories, extra) =
            match crate::config::open_file_limit().map(|limit| limit.rlim_cur) {
                Some(4096..) => (MAX_DIRECTORIES, None),
                Some(1024..) => (384, None),
                Some(256..) => match EXTRA.try_acquire() {
                    Ok(permit) => (LOW_DIRECTORIES, Some(permit)),
                    Err(_) => (MIN_DIRECTORIES, None),
                },
                _ => (MIN_DIRECTORIES, None),
            };
        Self {
            directories,
            _extra: extra,
        }
    }
}

// A short array (including a split at 64 KiB), the end of the tree, or
// MAX_WINDOW ends a window. No extra round trip or delimiter.
fn more_frames(frame_len: usize, total: usize, open: bool) -> bool {
    frame_len == MAX_ENTRIES && total < MAX_WINDOW && open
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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
enum EntryRef<'a> {
    File(&'a str, #[serde(with = "attributes")] Offer),
    Directory(&'a str, #[serde(with = "attributes")] Offer),
    Link(&'a str, &'a str),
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

// The header limit applies to the decoded JSON. Allow Zstd's worst-case
// expansion on the wire, including tiny offers and scan errors.
struct ManifestEncoder {
    compressor: zstd::bulk::Compressor<'static>,
    wire: Vec<u8>,
}

impl ManifestEncoder {
    fn new() -> io::Result<Self> {
        Ok(Self {
            compressor: zstd::bulk::Compressor::new(-1)?,
            wire: Vec::with_capacity(zstd::compress_bound(MAX_HEADER_BYTES)),
        })
    }

    fn append_framed(&mut self, json: &[u8], out: &mut Vec<u8>) -> io::Result<()> {
        self.wire.clear();
        let bound = zstd::compress_bound(json.len());
        if self.wire.capacity() < bound {
            self.wire.reserve(bound);
        }
        self.compressor.compress_to_buffer(json, &mut self.wire)?;
        if self.wire.len() > zstd::compress_bound(MAX_HEADER_BYTES) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Tunnel header too large",
            ));
        }
        out.extend_from_slice(&(self.wire.len() as u32).to_be_bytes());
        out.extend_from_slice(&self.wire);
        Ok(())
    }
}

struct ManifestDecoder {
    decompressor: zstd::bulk::Decompressor<'static>,
    wire: Vec<u8>,
    decoded: Box<[u8]>,
}

impl ManifestDecoder {
    fn new() -> io::Result<Self> {
        Ok(Self {
            decompressor: zstd::bulk::Decompressor::new()?,
            wire: Vec::with_capacity(8 * 1024),
            decoded: vec![0u8; MAX_HEADER_BYTES].into_boxed_slice(),
        })
    }

    async fn read(
        &mut self,
        reader: &mut (impl tokio::io::AsyncRead + Unpin),
    ) -> Result<Vec<Entry>, TransferError> {
        use tokio::io::AsyncReadExt;

        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Failure {
            scan_error: String,
        }

        let len = reader.read_u32().await? as usize;
        if len > zstd::compress_bound(MAX_HEADER_BYTES) {
            return Err(
                io::Error::new(io::ErrorKind::InvalidData, "Tunnel header too large").into(),
            );
        }
        self.wire.resize(len, 0);
        reader.read_exact(&mut self.wire).await?;
        let decoded_len = self
            .decompressor
            .decompress_to_buffer(&self.wire, &mut *self.decoded)?;
        let json = self
            .decoded
            .get(..decoded_len)
            .ok_or_else(|| io::Error::other("Decoded manifest exceeded buffer"))?;
        if json.trim_ascii_start().starts_with(b"{") {
            let failure: Failure = serde_json::from_slice(json).map_err(io::Error::from)?;
            return Err(TransferError::Rejected(failure.scan_error));
        }
        Ok(serde_json::from_slice(json).map_err(io::Error::from)?)
    }
}

async fn write_manifest(
    writer: &mut (impl tokio::io::AsyncWrite + Unpin),
    json: &[u8],
) -> io::Result<()> {
    let wire = zstd::bulk::compress(json, -1)?;
    frame::write_bytes(writer, &wire, zstd::compress_bound(MAX_HEADER_BYTES)).await
}

#[cfg(test)]
async fn read_manifest(
    reader: &mut (impl tokio::io::AsyncRead + Unpin),
) -> Result<Vec<Entry>, TransferError> {
    ManifestDecoder::new()?.read(reader).await
}

#[derive(Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Requests {
    copy: Vec<usize>,
    compare: Vec<usize>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    reuse: Vec<usize>,
}

#[derive(Deserialize)]
#[serde(untagged, deny_unknown_fields)]
enum ResponseFrame {
    Requests(Requests),
    Failure { failed: serde_json::Value },
}

// Both endpoints split the same ordered set of requested files. A single
// large file can stream on its own. Even an all-skip window needs a commit.
fn data_batches<T>(copies: Vec<T>, size: impl Fn(&T) -> u64) -> Vec<Vec<T>> {
    let mut batches = Vec::new();
    let mut current = Vec::new();
    let mut bytes = 0u64;
    for copy in copies {
        let len = size(&copy);
        if !current.is_empty() && bytes.saturating_add(len) > MAX_BYTES {
            batches.push(std::mem::take(&mut current));
            bytes = 0;
        }
        bytes += len;
        current.push(copy);
    }
    batches.push(current);
    batches
}

#[derive(Default, Debug, Serialize)]
pub struct Stats {
    pub files: u64,
    pub skipped: u64,
    pub bytes: u64,
    pub payload_bytes: u64,
    pub batches: u64,
    pub manifest_frames: u64,
    pub manifest_windows: u64,
    pub comparison_batches: u64,
    pub control_bytes: u64,
}

fn check_name(name: &str) -> files::Result<()> {
    if matches!(name, "" | "." | "..") || name.contains(['/', '\0']) || native::staging(name) {
        return Err(Error::BadRequest("Invalid or reserved transfer entry name"));
    }
    Ok(())
}

#[derive(Clone, Copy)]
struct LeafRef {
    start: u32,
    end: u32,
}

#[derive(Default)]
struct LeafArena {
    bytes: Vec<u8>,
}

impl LeafArena {
    fn push_bytes(&mut self, name: &[u8]) -> files::Result<LeafRef> {
        let start = u32::try_from(self.bytes.len())
            .map_err(|_| Error::Internal("Leaf arena overflow".into()))?;
        self.bytes.extend_from_slice(name);
        self.bytes.push(0);
        let end = u32::try_from(self.bytes.len())
            .map_err(|_| Error::Internal("Leaf arena overflow".into()))?;
        Ok(LeafRef { start, end })
    }

    fn cstr(&self, leaf: LeafRef) -> files::Result<&CStr> {
        let slice = self
            .bytes
            .get(leaf.start as usize..leaf.end as usize)
            .ok_or_else(|| Error::Internal("Invalid leaf reference".into()))?;
        CStr::from_bytes_with_nul(slice)
            .map_err(|_| Error::Internal("Invalid leaf C string".into()))
    }

    fn as_str(&self, leaf: LeafRef) -> files::Result<&str> {
        self.cstr(leaf)?
            .to_str()
            .map_err(|_| Error::Internal("Invalid UTF-8 leaf".into()))
    }
}

fn verify_entry(path: &Path, before: FileVersion) -> files::Result<()> {
    use rustix::fs::{AtFlags, CWD, statat};
    let current = statat(CWD, path, AtFlags::SYMLINK_NOFOLLOW)?;
    verify_version(before, &current)
}

fn verify_entry_at(dir: BorrowedFd<'_>, leaf: &CStr, before: FileVersion) -> files::Result<()> {
    use rustix::fs::{AtFlags, statat};
    let current = statat(dir, leaf, AtFlags::SYMLINK_NOFOLLOW)?;
    verify_version(before, &current)
}

fn check_location(path: &Path, handle: &fs::File) -> files::Result<fs::Metadata> {
    let current = fs::symlink_metadata(path)?;
    let pinned = handle.metadata()?;
    native::check_location(&current, &pinned)?;
    Ok(pinned)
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
    Receive(Box<Target>, ReceiverBudget),
}

impl Endpoint {
    async fn receiver(path: PathBuf) -> files::Result<Self> {
        Ok(Self::Receive(
            Box::new(Target::pin(path).await?),
            ReceiverBudget::reserve(),
        ))
    }

    // The first offer can arrive long after negotiation. Bind the receiver
    // to its original parent and destination before waiting for the peer.
    async fn local(direction: Direction, path: &Path) -> files::Result<Self> {
        let path = root(path)?;
        match direction {
            Direction::Upload => Ok(Self::Send(path)),
            Direction::Download => Self::receiver(path).await,
        }
    }

    async fn transfer(
        self,
        io: impl tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
        caches: Option<&Caches>,
        reuse_enabled: bool,
    ) -> Result<Stats, TransferError> {
        // Count the actual upgraded stream, including digests and receipts in both directions.
        let (mut read, mut written) = (0_u64, 0_u64);
        let io = InspectReader::new(io, |data| read += data.len() as u64);
        let io = InspectWriter::new(io, |data| written += data.len() as u64);
        let mut stats = match self {
            Self::Send(path) => send::tree(io, path, reuse_enabled).await,
            Self::Receive(root, budget) => {
                receive::tree(io, *root, caches, budget.directories, reuse_enabled).await
            }
        }?;
        stats.control_bytes = read + written - stats.payload_bytes;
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
    bytes: &[u8],
    peer_reuse: bool,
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
        Direction::Upload => Endpoint::receiver(path).await?,
        Direction::Download => Endpoint::Send(path),
    };
    let reuse = peer_reuse;
    upgrade.arm(on_upgrade, move |io| async move {
        let result = endpoint.transfer(io, activity.caches.as_ref(), reuse).await;
        // The receiver already invalidated caches before returning its result.
        activity.caches = None;
        if let Ok(stats) = &result {
            activity.record.bytes_transferred = Some(stats.bytes);
            activity.record.status = "succeeded";
        }
        drop(activity);
        result.map(|_| ()).map_err(io::Error::other)
    });
    let headers: &[(hyper::header::HeaderName, hyper::header::HeaderValue)] =
        if reuse { &[(REUSE, SHA256)] } else { &[] };
    Ok(http::upgrade_response(PROTOCOL, headers))
}

fn request(
    direction: Direction,
    remote: &str,
    offer_reuse: bool,
) -> Result<hyper::Request<Full<Bytes>>, TransferError> {
    let path = files::target_address(remote.to_owned())?;
    let body = serde_json::to_vec(&Open { direction, path }).map_err(io::Error::other)?;
    let mut builder = hyper::Request::post(ROUTE)
        .header("Host", "node")
        .header("Connection", "Upgrade")
        .header("Upgrade", PROTOCOL)
        .header("Content-Type", "application/json");
    if offer_reuse {
        builder = builder.header(REUSE, SHA256);
    }
    Ok(builder
        .body(Full::new(Bytes::from(body)))
        .map_err(io::Error::other)?)
}

async fn run(
    response: hyper::Response<hyper::body::Incoming>,
    local: Endpoint,
    offer_reuse: bool,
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
    let reuse = match response.headers().get(REUSE) {
        None => false,
        Some(value) if value == SHA256 && offer_reuse => true,
        _ => {
            return Err(TransferError::Rejected(
                "Invalid tree reuse negotiation".into(),
            ));
        }
    };
    let io = TokioIo::new(
        hyper::upgrade::on(response)
            .await
            .map_err(io::Error::other)?,
    );
    local.transfer(io, None, reuse).await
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
            .request(SCOPE_FS, request(direction, remote, true)?)
            .await
            .map_err(TransferError::Rejected)?;
        run(response, local, true).await
    }
}
