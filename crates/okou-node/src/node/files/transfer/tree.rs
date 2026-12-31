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
const MAX_WINDOW: usize = 32 * MAX_ENTRIES;
const MAX_DEPTH: usize = 64;

const MAX_POOL_FDS: usize = 512;
#[cfg(target_os = "linux")]
const PER_TRANSFER_DIRECTORIES: usize = 18;
#[cfg(not(target_os = "linux"))]
const PER_TRANSFER_DIRECTORIES: usize = 32;
#[cfg(target_os = "linux")]
const PER_TRANSFER_PUBLICATIONS: usize = 56;
#[cfg(not(target_os = "linux"))]
const PER_TRANSFER_PUBLICATIONS: usize = 32;
#[cfg(target_os = "linux")]
const WRITEBACK_GROUP: usize = 28;
#[cfg(not(target_os = "linux"))]
const WRITEBACK_GROUP: usize = 16;
const MIN_SCAN_HANDLES: usize = 2;
const MIN_WAVE_DIRS: usize = 4;
const MIN_PUBLICATIONS: usize = 2;
const VERIFY_DIRFD_THRESHOLD: usize = 2;

#[cfg(test)]
const MIN_DIRECTORIES: usize = MAX_DEPTH + 4;
#[cfg(test)]
const MAX_DIRECTORIES: usize = MAX_WINDOW / 2;

fn transfer_fd_cap() -> usize {
    transfer_fd_cap_for_limit(crate::config::open_file_limit().map(|limit| limit.rlim_cur as usize))
}

fn transfer_fd_cap_for_limit(rlim_cur: Option<usize>) -> usize {
    match rlim_cur {
        Some(limit) => {
            let headroom = (limit.saturating_mul(3) / 8).max(32);
            limit.saturating_sub(headroom).clamp(16, MAX_POOL_FDS)
        }
        None => 128,
    }
}

struct PoolState {
    held_fds: usize,
    leased_fds: usize,
    active_leases: usize,
}

// Process-wide descriptor budget shared across all concurrent `svc:fs` tree
// transfers (both senders and receivers) for every `RLIMIT_NOFILE` tier.
// Cross-RTT descriptors (root parents, open receiver directories, sender walk
// cursors) are tracked with RAII `HeldFd` guards. Local bursts (`Tree::prepare`
// and `Pending::publish`) acquire bounded leases that are never held across
// network I/O and never nest; when `active_leases == 0`, a minimal floor is
// always granted immediately so a lone deep-tree or low-limit transfer cannot
// deadlock on its own carried-over descriptors.
struct FdPool {
    state: std::sync::Mutex<PoolState>,
    notify: tokio::sync::Notify,
}

static FD_POOL: FdPool = FdPool::new();

struct HeldFd {
    pool: &'static FdPool,
}

impl Drop for HeldFd {
    fn drop(&mut self) {
        {
            let mut state = self.pool.state.lock().unwrap_or_else(|e| e.into_inner());
            state.held_fds = state.held_fds.saturating_sub(1);
        }
        self.pool.notify.notify_waiters();
    }
}

struct PoolLease {
    pool: &'static FdPool,
    reserved: usize,
    dir_limit: usize,
    publications: usize,
}

impl Drop for PoolLease {
    fn drop(&mut self) {
        if self.reserved > 0 {
            {
                let mut state = self.pool.state.lock().unwrap_or_else(|e| e.into_inner());
                state.leased_fds = state.leased_fds.saturating_sub(self.reserved);
                state.active_leases = state.active_leases.saturating_sub(1);
            }
            self.pool.notify.notify_waiters();
        }
    }
}

impl FdPool {
    const fn new() -> Self {
        Self {
            state: std::sync::Mutex::new(PoolState {
                held_fds: 0,
                leased_fds: 0,
                active_leases: 0,
            }),
            notify: tokio::sync::Notify::const_new(),
        }
    }

    fn hold_fd(&'static self) -> HeldFd {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        state.held_fds += 1;
        HeldFd { pool: self }
    }

    async fn acquire_prepare(
        &'static self,
        current_open: usize,
        max_directories: usize,
    ) -> PoolLease {
        let desired_scan = max_directories.saturating_sub(current_open).min(MAX_DEPTH);
        if desired_scan == 0 {
            return PoolLease {
                pool: self,
                reserved: 0,
                dir_limit: current_open,
                publications: 0,
            };
        }
        let min_scan = MIN_SCAN_HANDLES.min(desired_scan);
        loop {
            let notified = self.notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            let cap = transfer_fd_cap();
            {
                let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
                let avail = cap.saturating_sub(state.held_fds + state.leased_fds);
                let granted = if avail >= min_scan {
                    Some(avail.min(desired_scan))
                } else if state.active_leases == 0 {
                    Some(min_scan)
                } else {
                    None
                };
                if let Some(reserved) = granted {
                    state.leased_fds += reserved;
                    state.active_leases += 1;
                    return PoolLease {
                        pool: self,
                        reserved,
                        dir_limit: current_open + reserved,
                        publications: 0,
                    };
                }
            }
            notified.await;
        }
    }

    async fn acquire_publish(
        &'static self,
        current_open: usize,
        file_count: usize,
        max_directories: usize,
    ) -> PoolLease {
        let desired_pubs = file_count.clamp(1, PER_TRANSFER_PUBLICATIONS);
        let desired_extra_dirs = max_directories.saturating_sub(current_open);
        let min_pubs = MIN_PUBLICATIONS.min(desired_pubs);
        let min_extra_dirs = MIN_WAVE_DIRS.min(desired_extra_dirs);
        let min_total = min_pubs + min_extra_dirs;
        loop {
            let notified = self.notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            let cap = transfer_fd_cap();
            {
                let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
                let avail = cap.saturating_sub(state.held_fds + state.leased_fds);
                let granted = if avail >= desired_extra_dirs + desired_pubs {
                    Some((desired_extra_dirs, desired_pubs))
                } else if avail >= min_total {
                    let mut pubs = (avail / 2).clamp(min_pubs, desired_pubs);
                    if cfg!(target_os = "linux") && pubs > WRITEBACK_GROUP {
                        pubs = (pubs / WRITEBACK_GROUP) * WRITEBACK_GROUP;
                    }
                    let extra_dirs = avail.saturating_sub(pubs).min(desired_extra_dirs);
                    Some((extra_dirs, pubs))
                } else if state.active_leases == 0 {
                    Some((min_extra_dirs, min_pubs))
                } else {
                    None
                };
                if let Some((extra_dirs, publications)) = granted {
                    let reserved = extra_dirs + publications;
                    state.leased_fds += reserved;
                    state.active_leases += 1;
                    return PoolLease {
                        pool: self,
                        reserved,
                        dir_limit: current_open + extra_dirs,
                        publications,
                    };
                }
            }
            notified.await;
        }
    }

    #[cfg(test)]
    fn snapshot(&self) -> (usize, usize, usize) {
        let state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        (state.held_fds, state.leased_fds, state.active_leases)
    }
}

fn online_cpus() -> usize {
    // SAFETY: `sysconf(_SC_NPROCESSORS_ONLN)` is a thread-safe read-only query.
    #[cfg(unix)]
    let count = unsafe { libc::sysconf(libc::_SC_NPROCESSORS_ONLN) };
    #[cfg(not(unix))]
    let count = 1i64;
    usize::try_from(count).unwrap_or(1).max(1)
}

fn cpu_workers(item_count: usize, total_bytes: u64) -> usize {
    if item_count < 8 || total_bytes < 128 * 1024 {
        return 1;
    }
    let avail = std::thread::available_parallelism()
        .map(std::num::NonZeroUsize::get)
        .unwrap_or(1);
    // `available_parallelism()` floors fractional cgroup quotas (e.g. 1.9 vCPU -> 1);
    // allow up to 2 workers whenever the host exposes at least 2 online CPUs.
    avail.max(online_cpus().min(2)).clamp(1, 4).min(item_count)
}

/// Split `items` into up to `workers` non-empty contiguous ranges balanced by
/// byte weight plus a per-item fixed overhead so mixed small/large batches
/// utilize cores evenly while preserving exact traversal order.
fn partition_by_weight<T>(
    items: &[T],
    workers: usize,
    weight: impl Fn(&T) -> u64,
) -> Vec<std::ops::Range<usize>> {
    const FIXED_ITEM_WEIGHT: u64 = 4096;
    if workers <= 1 || items.len() <= 1 {
        return std::iter::once(0..items.len()).collect();
    }
    let total: u64 = items
        .iter()
        .map(|item| weight(item).saturating_add(FIXED_ITEM_WEIGHT))
        .sum();
    let target = (total / workers as u64).max(1);
    let mut ranges = Vec::with_capacity(workers);
    let mut start = 0usize;
    let mut acc = 0u64;
    for (idx, item) in items.iter().enumerate() {
        acc = acc.saturating_add(weight(item).saturating_add(FIXED_ITEM_WEIGHT));
        let remaining_workers = workers.saturating_sub(ranges.len() + 1);
        let remaining_items = items.len().saturating_sub(idx + 1);
        if remaining_workers > 0 && remaining_items >= remaining_workers && acc >= target {
            ranges.push(start..idx + 1);
            start = idx + 1;
            acc = 0;
        }
    }
    if start < items.len() {
        ranges.push(start..items.len());
    }
    ranges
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

#[cfg(target_os = "linux")]
const VERIFY_DIR_FLAGS: rustix::fs::OFlags = rustix::fs::OFlags::PATH
    .union(rustix::fs::OFlags::DIRECTORY)
    .union(rustix::fs::OFlags::NOFOLLOW)
    .union(rustix::fs::OFlags::CLOEXEC);

#[cfg(not(target_os = "linux"))]
const VERIFY_DIR_FLAGS: rustix::fs::OFlags = rustix::fs::OFlags::RDONLY
    .union(rustix::fs::OFlags::DIRECTORY)
    .union(rustix::fs::OFlags::NOFOLLOW)
    .union(rustix::fs::OFlags::CLOEXEC);

/// Open an existing directory transiently for relative `statat` checks without
/// following a trailing symlink. Falls back to `statat(CWD, path, SYMLINK_NOFOLLOW)`
/// on open failure so callers return the exact existing conflict/version error.
fn open_verify_dir(path: &Path) -> io::Result<(Option<rustix::fd::OwnedFd>, rustix::fs::Stat)> {
    use rustix::fs::{AtFlags, CWD, Mode, fstat, openat, statat};
    match openat(CWD, path, VERIFY_DIR_FLAGS, Mode::empty()) {
        Ok(fd) => {
            let stat = fstat(&fd)?;
            Ok((Some(fd), stat))
        }
        Err(_) => {
            let stat = statat(CWD, path, AtFlags::SYMLINK_NOFOLLOW)?;
            Ok((None, stat))
        }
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
    Receive(Box<Target>),
}

impl Endpoint {
    async fn receiver(path: PathBuf) -> files::Result<Self> {
        Ok(Self::Receive(Box::new(Target::pin(path).await?)))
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
            Self::Receive(root) => {
                receive::tree(io, *root, caches, PER_TRANSFER_DIRECTORIES, reuse_enabled).await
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
