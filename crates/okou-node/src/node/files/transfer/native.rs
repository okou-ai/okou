//! One signed upgrade, one exact root. Sender and receiver swap roles on download.
mod client;
pub use client::via_daemon;
mod receive;
mod send;
#[cfg(test)]
mod tests;

pub use super::wire::Direction;
use super::wire::*;
use bytes::Bytes;
use http_body_util::{BodyExt, Full, Limited};
use hyper::StatusCode;
use hyper_util::rt::TokioIo;
use serde::Serialize;
use std::{
    ffi::CStr,
    fs, io,
    os::fd::BorrowedFd,
    path::{Path, PathBuf},
};
use tokio_util::io::{InspectReader, InspectWriter};
use tokio_util::sync::CancellationToken;

use super::block;
#[cfg(test)]
use super::block::MAX_BYTES;
use super::{Error, FileVersion, Native, Offer, TransferError, delta, stream, verify_version};
use crate::activity_log::{PipeActivityRecord, append_activity_record, now_iso8601};
use crate::node::{
    files::{self, Conflict, native},
    frame::{self, MAX_HEADER_BYTES},
    http::{self, Response, UpgradeSlot},
    iroh::client::IrohSession,
    ticket::SCOPE_FS,
};

const MAX_REUSE_WORKERS: usize = 4;

const MAX_POOL_FDS: usize = 512;
const PER_TRANSFER_DIRECTORIES: usize = 32;
#[cfg(not(target_os = "macos"))]
const PER_TRANSFER_PUBLICATIONS: usize = 8;
// On macOS APFS, >2 concurrent publish workers inflate aggregate CPU >2x via
// volume/vnode lock contention for minimal wall gain.
#[cfg(target_os = "macos")]
const MAX_PUBLISH_WORKERS: usize = 2;
#[cfg(not(target_os = "macos"))]
const MAX_PUBLISH_WORKERS: usize = PER_TRANSFER_PUBLICATIONS;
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

// Process-wide descriptor budget shared across all concurrent `svc:fs`
// transfers (both senders and receivers) for every `RLIMIT_NOFILE` tier.
// Cross-RTT descriptors (root parents, open receiver directories, sender walk
// cursors) are tracked with RAII `HeldFd` guards. Local bursts (scan, publish
// and extra reuse workers) acquire bounded leases that are never held across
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

    // The calling thread can already read one file. Only start helpers if
    // there are spare descriptors, without waiting on an overlapping publish.
    fn reuse_workers(&'static self, requested: usize) -> (usize, Option<PoolLease>) {
        if requested == 1 {
            return (1, None);
        }
        let cap = transfer_fd_cap();
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let reserved = (requested - 1).min(cap.saturating_sub(state.held_fds + state.leased_fds));
        if reserved == 0 {
            return (1, None);
        }
        state.leased_fds += reserved;
        state.active_leases += 1;
        let lease = PoolLease {
            pool: self,
            reserved,
            dir_limit: 0,
            publications: 0,
        };
        (1 + reserved, Some(lease))
    }

    // Reserve extra worker descriptors plus a 1-FD transient `dir_fd` cursor
    // per worker. The calling thread already has one implicit file descriptor,
    // so `w` workers lease `2 * w - 1` descriptors.
    fn reuse_workers_with_dir(&'static self, requested: usize) -> (usize, bool, Option<PoolLease>) {
        let cap = transfer_fd_cap();
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let avail = cap.saturating_sub(state.held_fds + state.leased_fds);
        if avail == 0 {
            return (1, false, None);
        }
        let workers = avail.div_ceil(2).clamp(1, requested.max(1));
        let reserved = workers * 2 - 1;
        state.leased_fds += reserved;
        state.active_leases += 1;
        let lease = PoolLease {
            pool: self,
            reserved,
            dir_limit: 0,
            publications: 0,
        };
        (workers, true, Some(lease))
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
        let desired_pubs = file_count.clamp(1, MAX_PUBLISH_WORKERS);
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
                    let pubs = (avail / 2).clamp(min_pubs, desired_pubs);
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

#[derive(Clone, Copy)]
struct ReuseBudget(usize);

impl Default for ReuseBudget {
    fn default() -> Self {
        let cpus = std::thread::available_parallelism().map_or(1, usize::from);
        // A fractional Linux quota (e.g. 1.9 vCPU) rounds down to one.
        // Keep the two-worker allowance unless affinity pins us to one CPU.
        #[cfg(target_os = "linux")]
        if cpus == 1 && rustix::thread::sched_getaffinity(None).is_ok_and(|set| set.count() >= 2) {
            return Self(2);
        }
        Self(cpus)
    }
}

impl ReuseBudget {
    fn publish_workers(self, file_count: usize, publications: usize) -> usize {
        file_count
            .min(publications)
            .min(self.0.clamp(2, MAX_PUBLISH_WORKERS))
            .max(1)
    }

    fn cpu_workers(self, item_count: usize, total_bytes: u64) -> usize {
        // MiB-sized files fill an 8 MiB batch before reaching eight items.
        if item_count < 2
            || total_bytes < 128 * 1024
            || (item_count < 8 && total_bytes < 1024 * 1024)
        {
            return 1;
        }
        self.0.min(MAX_REUSE_WORKERS).min(item_count)
    }

    fn io_workers(self, item_count: usize, total_bytes: u64) -> usize {
        let workers = self.cpu_workers(item_count, total_bytes);
        // On macOS APFS, 4 concurrent tiny-file readers inflate CPU >2x on
        // kernel vnode locks for minimal wall gain; 2 stays at the knee.
        #[cfg(target_os = "macos")]
        if total_bytes < (item_count as u64).saturating_mul(16 * 1024) {
            return workers.min(2);
        }
        workers
    }

    // Encoding and apply need workers only for entries that carry file data.
    fn payload_workers(self, sizes: impl Iterator<Item = usize>) -> usize {
        if self.0 == 1 {
            return 1;
        }
        let mut files = 0;
        let mut bytes = 0;
        for size in sizes.filter(|&size| size > 0) {
            files += 1;
            bytes += size as u64;
        }
        self.cpu_workers(files, bytes)
    }
}

/// Run the first shard locally. Join every helper, preserving traversal order
/// for both output and errors, even if an earlier shard failed.
fn run_shards<S: Send, T: Send, E: From<io::Error> + Send>(
    shards: impl IntoIterator<Item = S>,
    stop_reads: Option<&CancellationToken>,
    run: impl Fn(S) -> Result<T, E> + Sync,
    merge: impl Fn(&mut T, T),
) -> Result<T, E> {
    let mut shards = shards.into_iter();
    let first = shards
        .next()
        .ok_or_else(|| io::Error::other("Missing packed shard"))?;
    let run = &run;
    std::thread::scope(|scope| {
        let handles: Vec<_> = shards
            .map(|shard| scope.spawn(move || run(shard)))
            .collect();
        let mut result = run(first);
        for handle in handles {
            // Only the ordered join knows which error wins. Stop later reads
            // before waiting for them, since an old basis can be many GiB.
            if result.is_err()
                && let Some(stop) = stop_reads
            {
                stop.cancel();
            }
            let next = handle
                .join()
                .unwrap_or_else(|_| Err(io::Error::other("Packed worker panicked").into()));
            result = result.and_then(|mut output| {
                merge(&mut output, next?);
                Ok(output)
            });
        }
        result
    })
}

/// Account for fixed per-file work in addition to bytes processed.
fn file_weight(bytes: u64) -> u64 {
    bytes + 4096
}

/// After reads and hashing, a touch or empty file only needs bookkeeping.
fn payload_weight(bytes: usize) -> u64 {
    if bytes == 0 {
        1
    } else {
        file_weight(bytes as u64)
    }
}

/// Minimize the heaviest contiguous shard while keeping files in traversal order.
fn partition_by_weight<T>(
    items: &[T],
    workers: usize,
    weight: impl Fn(&T) -> u64,
) -> Vec<std::ops::Range<usize>> {
    let workers = workers.min(items.len());
    if workers <= 1 {
        return std::iter::once(0..items.len()).collect();
    }

    let mut prefix = Vec::with_capacity(items.len());
    let mut total = 0;
    let mut largest = 0;
    for item in items {
        let w = weight(item);
        total += w;
        prefix.push(total);
        largest = largest.max(w);
    }

    // Try the ideal load first, then binary search for the smallest feasible
    // limit. Packing each shard greedily leaves the least work for the rest.
    let mut low = largest.max(total.div_ceil(workers as u64));
    let mut high = total;
    let mut limit = low;
    let mut ranges = Vec::with_capacity(workers);
    loop {
        ranges.clear();
        let mut start = 0;
        for remaining in (0..workers).rev() {
            // Prefix sums let us find each cut without rescanning the batch.
            let (done, rest) = prefix.split_at(start);
            let base = done.last().copied().unwrap_or(0);
            let count = rest.partition_point(|&end| end - base <= limit);
            // Leave at least one file for each remaining worker.
            let end = (start + count).min(items.len() - remaining);
            ranges.push(start..end);
            start = end;
        }
        if start < items.len() {
            low = limit + 1;
        } else if limit == low {
            return ranges;
        } else {
            high = limit;
        }
        limit = low + (high - low) / 2;
    }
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
        mut io: impl tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
        caches: Option<&Caches>,
    ) -> Result<Stats, TransferError> {
        // Count the actual upgraded stream, including digests and receipts in both directions.
        let (mut read, mut written) = (0_u64, 0_u64);
        let stats = {
            let io = InspectReader::new(&mut io, |data| read += data.len() as u64);
            let io = InspectWriter::new(io, |data| written += data.len() as u64);
            match self {
                Self::Send(path) => send::run(io, path).await,
                Self::Receive(root) => {
                    receive::run(io, *root, caches, PER_TRANSFER_DIRECTORIES).await
                }
            }
        }?;
        let _ = tokio::io::AsyncWriteExt::shutdown(&mut io).await;
        let mut stats = stats;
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

    async fn invalidate_async(&self) {
        self.index.invalidate_async().await;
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
    open: Open,
    upgrade: UpgradeSlot,
    on_upgrade: hyper::upgrade::OnUpgrade,
) -> files::Result<Response> {
    let Open { direction, path } = open;
    let path = native::resolve(&host.ctx.directories, &path)?;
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
    Ok(http::upgrade_response(PROTOCOL))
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
            "File transfer unavailable (HTTP {status}): {}",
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
    /// Copy a file, symlink, or directory into the exact destination path. Never remove unrelated children.
    pub async fn transfer(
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
