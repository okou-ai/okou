//! Runner-side content-addressed cache for small storage archives.
//!
//! Sits between storage planning and `download_storages` in `run_in_sandbox`.
//! For each eligible planned archive, checks a host-local
//! cache keyed by `(vasStorageName, vasVersionId)`. On hit, reads the cached
//! tarball from disk and pushes it into the guest via vsock. On miss, leaves
//! the original URL for the current guest download and returns a deferred
//! cache fill for future runs. The executor starts that fill only after the
//! agent process has spawned. Once guest staging succeeds, the plan's
//! archive source is resolved to
//! `file:///tmp/vm0-storage-cache/<hash(name)>-<hash(version)>.tar.gz`
//! so `guest-storage-apply` reads the guest-local staged archive instead of
//! re-fetching. Blank startup can carry the same source paths and archive
//! bytes in its ordinary apply request instead of writing temporary files.
//!
//! Mixed attempts can hand the complete immutable Guest input to application
//! after ordinary ready inputs are staged, while the same population owner
//! finishes admitted fresh sources. Operation-bound readiness publishes only
//! complete staged archives. Both owners settle before Agent launch; ordinary
//! all-cache attempts retain the all-prepared application path.
//!
//! Production source preparation first selects admissible extracted-file hits
//! and pins their owned bytes in the plan. Those identities bypass archive
//! prefetch and staging entirely.
//! Each selected mount must fit a bounded Guest request; larger combined
//! manifests are batched by the executor without increasing payload budgets.
//!
//! After successful direct use and Agent spawn,
//! the same bounded background owner can retire the redundant compressed entry
//! while holding both formats' locks and validating the extracted replacement.
//! Ordinary archive consumers retain the delivery and fill paths below.
//!
//! Eligible fresh and reused sandbox attempts can assign bounded cold
//! identities to a runner owner before independent pre-spawn preparation.
//! That owner performs a bounded sequence of read-only GET attempts, keeps the
//! cache writer through atomic publication and the runner-wide permit through
//! guest application, and stages only complete content. A terminal failure fails
//! storage preparation after draining; it does not retry the request in the guest.
//! Keying on both name and version gives same-version entries with different
//! storage names separate collision-resistant staged filenames in normal
//! operation, so they do not clobber each other on the guest tmpfs.
//!
//! Entries above `CACHE_MAX_SIZE`, entries without a content key, and
//! reuse/repair actions pass through untouched.
//! A post-spawn background fill downloads only entries with a known,
//! cache-eligible archive size. A response that exceeds `CACHE_MAX_SIZE`
//! fails the fill before it can publish. The guest still owns the original
//! download URL and its storage application result.
//!
//! Runtime contract: `file://` URLs produced here identify runner-owned
//! archives staged under `GUEST_STAGE_DIR` or attached to the apply request.

use std::collections::{HashMap, HashSet, hash_map::Entry};
use std::fmt;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use bytes::Bytes;
use chrono::{DateTime, Utc};
use futures_util::StreamExt;
use reqwest::Client;
use sandbox::{Sandbox, WriteFileEntry};
use tokio::fs;
#[cfg(test)]
use tokio::sync::Notify;
use tokio::sync::{OwnedSemaphorePermit, Semaphore, TryAcquireError, oneshot};
#[cfg(test)]
use tokio::task::JoinHandle;
use tokio::task::JoinSet;
use tokio_util::sync::CancellationToken;
use tokio_util::task::{TaskTracker, task_tracker::TaskTrackerToken};
use tracing::{info, warn};

use crate::archive_connection_attempt::{
    ArchiveConnectionAttempt, ConnectionAttemptLayer, ConnectionAttemptObserver,
};
use crate::error::{StorageError as RunnerError, StorageResult as RunnerResult};
#[cfg(test)]
use crate::object_download_policy::{OBJECT_DOWNLOAD_BUDGET, OBJECT_DOWNLOAD_RETRY_DELAY};
use crate::object_download_policy::{
    OBJECT_DOWNLOAD_MAX_ATTEMPTS, OBJECT_DOWNLOAD_TIMEOUT, ObjectDownloadRetryBudget,
    before_deadline, object_download_http_retry_after, object_download_transient_transport_kind,
};
use crate::storage_plan::{ArchiveHandle, CacheArchiveCandidate, StoragePlan};
#[cfg(test)]
use crate::telemetry::StorageTelemetry;
use crate::telemetry::{ArchiveSizeMismatch, JobTelemetry, SandboxOpRecord};
use runner_host::lock;
use runner_host::paths::{HomePaths, short_digest, touch_mtime};

// One range and suffix per bucket, with static labels for every action family.
macro_rules! storage_count_label {
    ($count:expr, $prefix:literal) => {
        match $count {
            0 => concat!($prefix, "0"),
            1 => concat!($prefix, "1"),
            2 => concat!($prefix, "2"),
            3..=4 => concat!($prefix, "3_4"),
            5..=8 => concat!($prefix, "5_8"),
            9..=16 => concat!($prefix, "9_16"),
            _ => concat!($prefix, "17_plus"),
        }
    };
}

mod background_fill;
pub mod decoded;
mod guest_application;
mod population;

use background_fill::BackgroundFillAction;
#[cfg(test)]
use background_fill::*;
pub use background_fill::{DeferredBackgroundFill, StorageCacheBackgroundFillCoordinator};

pub use guest_application::{
    GuestApplication, GuestStorageBatch, GuestStorageInput, populate_cache_for_guest,
};

/// Archive sizes strictly larger than this are passthrough.
const CACHE_MAX_SIZE: u64 = 8 * 1024 * 1024;
const BODY_BUFFER_FALLBACK_CAPACITY: usize = 64 * 1024;

/// Parallel (probe GET / full GET / flock / vsock) operations per `populate_cache` call.
const CONCURRENCY: usize = 4;
/// Idle transport retention, independent of the per-object request deadline.
const FRESH_DELIVERY_HTTP_IDLE_TIMEOUT: Duration = Duration::from_secs(4 * 60);
/// Bound new connection establishment on the first fresh archive GET.
const FRESH_DELIVERY_FIRST_CONNECT_TIMEOUT: Duration = Duration::from_millis(1500);
/// Bound a stalled first response without shortening body or later-attempt allowance.
const FRESH_DELIVERY_FIRST_HEADERS_TIMEOUT: Duration = Duration::from_secs(5);
const FRESH_DELIVERY_SLOW_HEADERS: Duration = Duration::from_millis(100);
/// Extra background fills target workloads where avoiding remote request waves
/// can materially shorten a follow-up start.
const BACKGROUND_FILL_SLOW_HEADERS_MIN_SAMPLES: usize = 2;
const FRESH_DELIVERY_SCAN_LIMIT: usize = 64;
const FRESH_DELIVERY_PER_RUN_LIMIT: usize = 4;
const FRESH_DELIVERY_RUNNER_LIMIT: usize = 8;
const FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES: u64 = 64 * 1024;
const FRESH_DELIVERY_SMALL_PER_RUN_LIMIT: usize = 24;
const FRESH_DELIVERY_SMALL_RUNNER_LIMIT: usize = 64;
const FRESH_DELIVERY_HTTP_PER_RUN_LIMIT: usize = 12;
const FRESH_DELIVERY_HTTP_RUNNER_LIMIT: usize = 16;

fn is_small_archive_hint(archive_size: Option<u64>) -> bool {
    archive_size.is_some_and(|size| size > 0 && size <= FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES)
}

/// Maximum number of archives staged in one guest batch write.
const GUEST_STAGE_BATCH_MAX_FILES: usize = guest_contracts::storage_files::MAX_STAGED_ARCHIVES;

/// Maximum total archive bytes staged in one guest batch write.
const GUEST_STAGE_BATCH_MAX_BYTES: usize = 15 * 1024 * 1024;

/// Maximum number of warm archives retained across multi-batch inline requests.
const MAX_PENDING_INLINE_ARCHIVE_FILES: usize = 2 * GUEST_STAGE_BATCH_MAX_FILES;

/// Maximum compressed warm archive bytes retained across multi-batch inline requests.
const MAX_PENDING_INLINE_ARCHIVE_BYTES: usize = 2 * GUEST_STAGE_BATCH_MAX_BYTES;

/// Guest stage directory for `file://` archives.
const GUEST_STAGE_DIR: &str = guest_contracts::storage_files::STAGED_ARCHIVE_DIR;

const STORAGE_CACHE_STAGE_TOTAL: &str = "storage_cache_stage_total";
const STORAGE_CACHE_STAGE_BATCH_WRITE: &str = "storage_cache_stage_batch_write";
const STORAGE_CACHE_STAGE_FAILED: &str = "storage-cache-stage-failed";
const STORAGE_CACHE_PROCESS_GROUP: &str = "storage_cache_process_group";
const STORAGE_CACHE_PROCESS_GROUP_FAILED: &str = "storage-cache-process-group-failed";
const STORAGE_CACHE_LOCK_WAIT: &str = "storage_cache_lock_wait";
const STORAGE_CACHE_LOCK_WAIT_FAILED: &str = "storage-cache-lock-wait-failed";
const STORAGE_CACHE_HIT_READ: &str = "storage_cache_hit_read";
const STORAGE_CACHE_MISS_PASSTHROUGH: &str = "storage_cache_miss_passthrough";
const STORAGE_CACHE_LOCK_BUSY_PASSTHROUGH: &str = "storage_cache_lock_busy_passthrough";
const STORAGE_CACHE_ARTIFACT_DECODED: &str = "storage_cache_artifact_decoded";
const STORAGE_CACHE_ARTIFACT_DECODED_INELIGIBLE: &str = "storage_cache_artifact_decoded_ineligible";
const STORAGE_CACHE_ARTIFACT_ARCHIVE_HIT: &str = "storage_cache_artifact_archive_hit";
const STORAGE_CACHE_ARTIFACT_MISS_PASSTHROUGH: &str = "storage_cache_artifact_miss_passthrough";
const STORAGE_CACHE_ARTIFACT_LOCK_BUSY_PASSTHROUGH: &str =
    "storage_cache_artifact_lock_busy_passthrough";
const STORAGE_CACHE_FRESH_DELIVERY_ADMITTED: &str = "storage_cache_fresh_delivery_admitted";
const STORAGE_CACHE_FRESH_DELIVERY_WARM: &str = "storage_cache_fresh_delivery_warm";
const STORAGE_CACHE_FRESH_DELIVERY_OVERSIZED: &str = "storage_cache_fresh_delivery_oversized";
const STORAGE_CACHE_FRESH_DELIVERY_LOCK_BUSY: &str = "storage_cache_fresh_delivery_lock_busy";
const STORAGE_CACHE_FRESH_DELIVERY_CAPACITY: &str = "storage_cache_fresh_delivery_capacity";
const STORAGE_CACHE_FRESH_DELIVERY_COMPLETE: &str = "storage_cache_fresh_delivery_complete";
const STORAGE_CACHE_FRESH_DELIVERY_FAILED: &str = "storage_cache_fresh_delivery_failed";
const STORAGE_CACHE_FRESH_DELIVERY_CANCELLED: &str = "storage_cache_fresh_delivery_cancelled";
const STORAGE_CACHE_FRESH_DELIVERY_PUBLISHED: &str = "storage_cache_fresh_delivery_published";
const STORAGE_CACHE_FRESH_DELIVERY_PUBLICATION_FAILED: &str =
    "storage_cache_fresh_delivery_publication_failed";
const STORAGE_CACHE_FRESH_DELIVERY_STAGED: &str = "storage_cache_fresh_delivery_staged";
const STORAGE_CACHE_FRESH_DELIVERY_SIZE_MANIFEST: &str =
    "storage_cache_fresh_delivery_size_manifest";
const STORAGE_CACHE_FRESH_DELIVERY_SIZE_RESPONSE: &str =
    "storage_cache_fresh_delivery_size_response";
const STORAGE_CACHE_FRESH_DELIVERY_DRAINED: &str = "storage_cache_fresh_delivery_drained";
const STORAGE_CACHE_FRESH_DELIVERY_HEADERS: &str = "storage_cache_fresh_delivery_headers";
const STORAGE_CACHE_FRESH_DELIVERY_BODY: &str = "storage_cache_fresh_delivery_body";
const STORAGE_CACHE_FRESH_DELIVERY_APPLY_WAIT: &str = "storage_cache_fresh_delivery_apply_wait";
const STORAGE_CACHE_FRESH_DELIVERY_PUBLICATION: &str = "storage_cache_fresh_delivery_publication";
const STORAGE_CACHE_FRESH_DELIVERY_SCAN_GROUPS: &str = "storage_cache_fresh_delivery_scan_groups";
const STORAGE_CACHE_FRESH_DELIVERY_SCAN_SUFFIX: &str = "storage_cache_fresh_delivery_scan_suffix";
const STORAGE_CACHE_FRESH_DELIVERY_SCAN_SUFFIX_UNKNOWN: &str =
    "storage_cache_fresh_delivery_scan_suffix_unknown";
const STORAGE_CACHE_FRESH_DELIVERY_SCAN_STOP: &str = "storage_cache_fresh_delivery_scan_stop";

/// Guest-side filename for a cached archive.
///
/// Includes both hashed components so two manifest entries that differ only in
/// `vas_storage_name` but share `vas_version_id` derive their staged filenames
/// from both values under the same truncated-hash collision model as the host
/// cache. Uses the same `short_digest` helper that `HomePaths` uses for the host
/// cache dir, so host writes and guest reads use one shared keying scheme.
fn guest_archive_path(name: &str, version: &str) -> String {
    let name_hash = short_digest(name);
    let version_hash = short_digest(version);
    format!("{GUEST_STAGE_DIR}/{name_hash}-{version_hash}.tar.gz")
}

/// One manifest entry that passed the eligibility filter.
#[derive(Clone)]
struct CacheTarget {
    handle: ArchiveHandle,
    name: String,
    version: String,
    archive_url: String,
    archive_size: Option<u64>,
}

#[derive(Clone)]
struct CacheTargetGroup {
    representative: CacheTarget,
    additional_targets: Vec<CacheTarget>,
    archive_size: Option<u64>,
    // This plan already validated positive decoded contents. Only a hint for
    // optional warming of archive hits; never suppress missing archive fills.
    decoded_ready_observed: bool,
}

impl CacheTargetGroup {
    fn targets(&self) -> impl Iterator<Item = &CacheTarget> {
        std::iter::once(&self.representative).chain(&self.additional_targets)
    }

    fn key(&self) -> (String, String) {
        (
            self.representative.name.clone(),
            self.representative.version.clone(),
        )
    }
}

struct FreshDeliveryScanSummary {
    group_count: usize,
    cap_excess_count: usize,
    static_eligible_count: usize,
    unknown_size_count: usize,
    per_run: bool,
    runner_wide: bool,
}

impl FreshDeliveryScanSummary {
    fn from_groups<'a>(
        groups: impl Iterator<Item = &'a CacheTargetGroup> + Clone,
        scan_limit: usize,
    ) -> Self {
        let group_count = groups.clone().count();
        let suffix = groups.skip(scan_limit);
        let static_eligible_count = suffix
            .clone()
            .filter(|group| {
                group
                    .archive_size
                    .is_some_and(|size| size <= CACHE_MAX_SIZE)
            })
            .count();
        let unknown_size_count = suffix.filter(|group| group.archive_size.is_none()).count();
        Self {
            group_count,
            cap_excess_count: group_count.saturating_sub(scan_limit),
            static_eligible_count,
            unknown_size_count,
            per_run: false,
            runner_wide: false,
        }
    }

    fn record(&self, telemetry: &mut JobTelemetry, success: bool) {
        telemetry.record_bounded_outcome(
            STORAGE_CACHE_FRESH_DELIVERY_SCAN_GROUPS,
            success,
            count_bucket_outcome(self.group_count),
            Some(if success {
                "prepared"
            } else {
                "prepare_failed"
            }),
        );
        if self.cap_excess_count > 0 {
            telemetry.record_bounded_outcome(
                STORAGE_CACHE_FRESH_DELIVERY_SCAN_SUFFIX,
                success,
                count_bucket_outcome(self.cap_excess_count),
                Some(count_bucket_outcome(self.static_eligible_count)),
            );
        }
        if self.unknown_size_count > 0 {
            telemetry.record_bounded_outcome(
                STORAGE_CACHE_FRESH_DELIVERY_SCAN_SUFFIX_UNKNOWN,
                success,
                count_bucket_outcome(self.unknown_size_count),
                None,
            );
        }

        let mut recorded_stop = false;
        for (observed, outcome) in [(self.per_run, "per_run"), (self.runner_wide, "runner_wide")] {
            if observed {
                telemetry.record_bounded_outcome(
                    STORAGE_CACHE_FRESH_DELIVERY_SCAN_STOP,
                    success,
                    outcome,
                    None,
                );
                recorded_stop = true;
            }
        }
        if !recorded_stop {
            telemetry.record_bounded_outcome(
                STORAGE_CACHE_FRESH_DELIVERY_SCAN_STOP,
                success,
                "none",
                None,
            );
        }
    }

    fn record_per_run(&mut self, metrics: &mut CacheProcessMetrics) {
        self.per_run = true;
        metrics.record(
            STORAGE_CACHE_FRESH_DELIVERY_CAPACITY,
            Duration::ZERO,
            true,
            Some("per-run"),
        );
    }

    fn record_runner_wide(&mut self, metrics: &mut CacheProcessMetrics) {
        self.runner_wide = true;
        metrics.record(
            STORAGE_CACHE_FRESH_DELIVERY_CAPACITY,
            Duration::ZERO,
            true,
            Some("runner-wide"),
        );
    }
}

/// Runner-wide admission control for bounded archive delivery.
///
/// Regular/unknown-size archives share `permits` (`FRESH_DELIVERY_RUNNER_LIMIT`
/// bodies up to `CACHE_MAX_SIZE`), while known small archives (`<= 64 KiB`)
/// share `small_permits` (`FRESH_DELIVERY_SMALL_RUNNER_LIMIT`). Active HTTP
/// fetches across both tiers share `http_permits` (`FRESH_DELIVERY_HTTP_RUNNER_LIMIT`)
/// with a per-run cap of `FRESH_DELIVERY_HTTP_PER_RUN_LIMIT` so small-archive
/// bursts complete in at most two waves while leaving capacity for concurrent
/// runs. For an admitted archive, the body permit follows the downloaded bytes
/// through atomic cache publication until staging or inline encoding completes;
/// the HTTP permit is released once the body download ends. Clones share one
/// lazy same-origin HTTP pool with at most `FRESH_DELIVERY_HTTP_RUNNER_LIMIT`
/// idle sockets and a four-minute idle timeout. Origin replacement releases the
/// cached client; admitted fetches can retain its old pool until their owned
/// tasks end.
/// Runner teardown must call [`Self::shutdown`] after stopping job producers to
/// join accepted bodies, including publications detached by a lost job owner.
#[derive(Clone)]
pub struct FreshArchiveDeliveryAdmission {
    permits: Arc<Semaphore>,
    small_permits: Arc<Semaphore>,
    http_permits: Arc<Semaphore>,
    http: Arc<Mutex<Option<FreshArchiveHttpClient>>>,
    accepted: TaskTracker,
}

struct FreshArchiveHttpClient {
    origin: url::Origin,
    client: Client,
}

struct FreshArchivePermit {
    capacity: OwnedSemaphorePermit,
    completion: TaskTrackerToken,
    is_small: bool,
}

impl FreshArchivePermit {
    fn split(&mut self, count: usize) -> Option<Self> {
        Some(Self {
            capacity: self.capacity.split(count)?,
            completion: self.completion.clone(),
            is_small: self.is_small,
        })
    }
}

impl FreshArchiveDeliveryAdmission {
    pub fn new() -> Self {
        Self {
            permits: Arc::new(Semaphore::new(FRESH_DELIVERY_RUNNER_LIMIT)),
            small_permits: Arc::new(Semaphore::new(FRESH_DELIVERY_SMALL_RUNNER_LIMIT)),
            http_permits: Arc::new(Semaphore::new(FRESH_DELIVERY_HTTP_RUNNER_LIMIT)),
            http: Arc::new(Mutex::new(None)),
            accepted: TaskTracker::new(),
        }
    }

    fn try_reserve(&self, count: u32) -> Result<FreshArchivePermit, TryAcquireError> {
        // Register before admission: shutdown closes the semaphore before it
        // waits. A registration racing that close either retains accepted work
        // or fails admission and cannot start archive IO after the join.
        let completion = self.accepted.token();
        let capacity = Arc::clone(&self.permits).try_acquire_many_owned(count)?;
        Ok(FreshArchivePermit {
            capacity,
            completion,
            is_small: false,
        })
    }

    fn try_reserve_small(&self, count: u32) -> Result<FreshArchivePermit, TryAcquireError> {
        let completion = self.accepted.token();
        let capacity = Arc::clone(&self.small_permits).try_acquire_many_owned(count)?;
        Ok(FreshArchivePermit {
            capacity,
            completion,
            is_small: true,
        })
    }

    /// Close further admission and join all previously accepted archive bodies.
    ///
    /// Call after jobs/producers have stopped. This does not cancel atomic
    /// publication: a lost per-job owner still retains its original completion
    /// witness until the publication and retained body actually retire.
    pub async fn shutdown(&self) {
        self.permits.close();
        self.small_permits.close();
        self.accepted.close();
        self.accepted.wait().await;
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn is_closed_for_test(&self) -> bool {
        self.permits.is_closed() && self.small_permits.is_closed()
    }

    /// Wait until all in-flight HTTP fetches have exited and released their
    /// Runner-wide HTTP concurrency permits (before `apply_wait`).
    #[cfg(any(test, feature = "test-support"))]
    pub async fn wait_http_idle_for_test(&self) {
        let permits = self
            .http_permits
            .acquire_many(FRESH_DELIVERY_HTTP_RUNNER_LIMIT as u32)
            .await;
        drop(permits);
    }

    fn client_for_archive(&self, archive_url: &str) -> RunnerResult<Client> {
        // Only this origin may use the cached client: redirects are disabled,
        // and changing origins replaces the idle pool instead of accumulating
        // one for every host. Active fetches retain their own client clones.
        // Invalid/unsupported URLs still fail in the owned fetch, as before.
        let origin = reqwest::Url::parse(archive_url)
            .ok()
            .filter(|url| matches!(url.scheme(), "http" | "https"))
            .map(|url| url.origin());
        let mut cached = self.http.lock().map_err(|_| {
            RunnerError::Internal("runner-owned archive client lock poisoned".into())
        })?;
        if let Some(cached) = cached.as_ref()
            && origin.as_ref() == Some(&cached.origin)
        {
            return Ok(cached.client.clone());
        }
        // Construction remains lazy after admission and failures are not
        // cached. There is no await while holding this initialization lock.
        let client = archive_client_builder()
            .redirect(reqwest::redirect::Policy::none())
            .pool_max_idle_per_host(FRESH_DELIVERY_HTTP_RUNNER_LIMIT)
            .pool_idle_timeout(FRESH_DELIVERY_HTTP_IDLE_TIMEOUT)
            .connector_layer(ConnectionAttemptLayer)
            .build()
            .map_err(|error| {
                RunnerError::Internal(format!("build runner-owned archive client: {error}"))
            })?;
        if let Some(origin) = origin {
            *cached = Some(FreshArchiveHttpClient {
                origin,
                client: client.clone(),
            });
        }
        Ok(client)
    }
}

impl Default for FreshArchiveDeliveryAdmission {
    fn default() -> Self {
        Self::new()
    }
}

// Archives are already compressed and their hashes identify the original bytes.
// Preserve that contract even when another crate enables a reqwest codec.
fn archive_client_builder() -> reqwest::ClientBuilder {
    Client::builder()
        .no_gzip()
        .no_brotli()
        .no_deflate()
        .no_zstd()
}

struct FreshArchivePhaseRecord {
    operation: SandboxOpRecord,
    completed_at: DateTime<Utc>,
    archive_size_mismatch: Option<ArchiveSizeMismatch>,
    archive_connection_attempt: Option<ArchiveConnectionAttempt>,
}

impl FreshArchivePhaseRecord {
    fn is_slow_header_response(&self) -> bool {
        self.operation.action_type == STORAGE_CACHE_FRESH_DELIVERY_HEADERS
            && self.operation.success
            && self.operation.duration >= FRESH_DELIVERY_SLOW_HEADERS
    }
}

/// At most eight phases per archive: headers/body for three attempts, then
/// apply-wait/publication once. Regular and small-archive per-run budgets bound
/// total phase records per run. Records live outside fetch tasks so aborting
/// and joining retains their last observed phase. Draining never holds the lock
/// while recording telemetry.
#[derive(Clone, Default)]
struct FreshArchivePhaseRecords {
    records: Arc<Mutex<Vec<FreshArchivePhaseRecord>>>,
}

impl FreshArchivePhaseRecords {
    fn has_slow_header_response(&self) -> bool {
        self.records
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .iter()
            .any(FreshArchivePhaseRecord::is_slow_header_response)
    }

    fn record_to(&self, telemetry: &mut JobTelemetry) -> usize {
        let records = std::mem::take(
            &mut *self
                .records
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner()),
        );
        let mut slow_headers = 0;
        for record in records {
            if record.is_slow_header_response() {
                slow_headers += 1;
            }
            telemetry.record_archive_phase_at(
                record.operation,
                record.completed_at,
                record.archive_size_mismatch,
                record.archive_connection_attempt,
            );
        }
        slow_headers
    }
}

struct FreshArchivePhaseGuard {
    records: FreshArchivePhaseRecords,
    action_type: Option<&'static str>,
    started_at: Instant,
    archive_size_mismatch: Option<ArchiveSizeMismatch>,
    connection_attempt_observer: Option<ConnectionAttemptObserver>,
}

impl FreshArchivePhaseGuard {
    fn new(records: &FreshArchivePhaseRecords, action_type: &'static str) -> Self {
        Self {
            records: records.clone(),
            action_type: Some(action_type),
            started_at: Instant::now(),
            archive_size_mismatch: None,
            connection_attempt_observer: None,
        }
    }

    fn new_headers(records: &FreshArchivePhaseRecords) -> (Self, ConnectionAttemptObserver) {
        let observer = ConnectionAttemptObserver::default();
        (
            Self {
                records: records.clone(),
                action_type: Some(STORAGE_CACHE_FRESH_DELIVERY_HEADERS),
                started_at: Instant::now(),
                archive_size_mismatch: None,
                connection_attempt_observer: Some(observer.clone()),
            },
            observer,
        )
    }

    fn finish(mut self, result: Result<(), &'static str>) {
        self.record(result);
    }

    fn finish_with_archive_size_mismatch(
        mut self,
        result: Result<(), &'static str>,
        mismatch: Option<ArchiveSizeMismatch>,
    ) {
        self.archive_size_mismatch = mismatch;
        self.record(result);
    }

    fn record(&mut self, result: Result<(), &'static str>) {
        let Some(action_type) = self.action_type.take() else {
            return;
        };
        // Close the request observer before capturing the phase boundary so a
        // background connector cannot enter the recorded summary after this
        // operation's duration or completion timestamp.
        let archive_connection_attempt = self
            .connection_attempt_observer
            .as_ref()
            .map(ConnectionAttemptObserver::freeze);
        let record = FreshArchivePhaseRecord {
            operation: SandboxOpRecord::new(
                action_type,
                self.started_at.elapsed(),
                result.is_ok(),
                result.err(),
            ),
            completed_at: Utc::now(),
            archive_size_mismatch: self.archive_size_mismatch,
            archive_connection_attempt,
        };
        self.records
            .records
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .push(record);
    }
}

impl Drop for FreshArchivePhaseGuard {
    fn drop(&mut self) {
        // Cancellation, task abort and unwinding all mean the phase did not
        // reach an observed terminal result. Do not fabricate successful time.
        self.record(Err("interrupted"));
    }
}

struct FreshArchiveDownloaded {
    group: CacheTargetGroup,
    bytes: Bytes,
    size_source: FreshArchiveSizeSource,
    writer: nix::fcntl::Flock<std::fs::File>,
    permit: FreshArchivePermit,
}

#[derive(Clone, Copy)]
enum FreshArchiveSizeSource {
    Manifest,
    Response,
}

enum FreshArchiveFetchTaskResult {
    Downloaded(FreshArchiveDownloaded),
    Terminal { error: FreshArchiveFetchError },
}

struct FreshArchiveFetchError {
    reason: &'static str,
    http_status: Option<u16>,
    retry_after: Option<Duration>,
}

impl FreshArchiveFetchError {
    fn permanent(reason: &'static str) -> Self {
        Self {
            reason,
            http_status: None,
            retry_after: None,
        }
    }

    fn from_reqwest(reason: &'static str, error: reqwest::Error) -> Self {
        Self {
            reason: if error.is_timeout() {
                "timeout"
            } else {
                reason
            },
            http_status: None,
            retry_after: object_download_transient_transport_kind(&error).map(|_| Duration::ZERO),
        }
    }

    fn http_status(response: &reqwest::Response) -> Self {
        Self {
            reason: "http-status",
            http_status: Some(response.status().as_u16()),
            retry_after: object_download_http_retry_after(response),
        }
    }
}

impl fmt::Display for FreshArchiveFetchError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}", self.reason)?;
        if let Some(status) = self.http_status {
            write!(f, " (status={status})")?;
        }
        Ok(())
    }
}

struct FreshArchivePublicationTaskResult {
    group: CacheTargetGroup,
    result: RunnerResult<FreshArchivePublished>,
}

struct FreshArchivePublished {
    bytes: Bytes,
    permit: FreshArchivePermit,
}

struct FreshArchiveResolved {
    group: CacheTargetGroup,
    archive: FreshArchivePublished,
}

/// In-flight runner ownership for archives selected from one storage plan.
///
/// Fetch tasks start during fresh or reused pre-spawn preparation, but a
/// completed fetch waits on its apply gate until guest storage application
/// resolves this delivery. The delivery then owns any atomic cache publication
/// tasks until they finish.
///
/// Callers must either pass this value with its original plan to
/// `populate_cache_with_fresh_delivery` or call
/// [`Self::cancel_and_drain`] before abandoning or replacing that plan.
/// Implicit `Drop` is not equivalent cleanup: it aborts fetches but detaches
/// already-started publication so an atomic fsync/rename transaction is not
/// cancelled midway. The shared admission retains those accepted bodies for
/// [`FreshArchiveDeliveryAdmission::shutdown`] to join at Runner teardown.
pub struct FreshArchiveDelivery {
    cancel: CancellationToken,
    phase_records: FreshArchivePhaseRecords,
    slow_headers: usize,
    classification: JoinSet<FreshArchiveClassification>,
    groups: Option<Vec<CacheTargetGroup>>,
    owned_keys: HashSet<(String, String)>,
    per_run_regular: Arc<AtomicUsize>,
    apply: Vec<oneshot::Sender<()>>,
    fetches: JoinSet<FreshArchiveFetchTaskResult>,
    publications: JoinSet<FreshArchivePublicationTaskResult>,
}

struct FreshArchiveClassification {
    groups: Vec<CacheTargetGroup>,
    owned_keys: HashSet<(String, String)>,
    per_run_regular: Arc<AtomicUsize>,
    apply: Vec<oneshot::Sender<()>>,
    fetches: JoinSet<FreshArchiveFetchTaskResult>,
    metrics: CacheProcessMetrics,
    summary: FreshDeliveryScanSummary,
    result: RunnerResult<()>,
}

/// A storage plan paired with the delivery prepared for its plan inputs.
///
/// The plan and delivery must remain together. A retry that changes the
/// home-image selection must drain the previous delivery and rebuild both
/// values; a retry such as DNS-only sandbox replacement may retain the pair
/// when the plan inputs are unchanged.
pub struct PreparedStorage {
    pub plan: StoragePlan,
    pub delivery: FreshArchiveDelivery,
}

impl Drop for FreshArchiveDelivery {
    fn drop(&mut self) {
        self.cancel.cancel();
        self.classification.abort_all();
        self.fetches.abort_all();
        // Cache publication is an atomic fsync/rename transaction. Explicit
        // lifecycle paths drain it below; an unexpected owner drop must let an
        // already-started transaction finish instead of cancelling it midway.
        // An unexpected owner drop also loses buffered phase telemetry; normal
        // lifecycle paths await cleanup and drain these records explicitly.
        self.publications.detach_all();
    }
}

impl FreshArchiveDelivery {
    /// Resolve the existing classification before deciding whether Guest overlap is useful.
    /// All-cache callers retain the ordinary population/application path.
    pub async fn has_owned_sources(&mut self, telemetry: &mut JobTelemetry) -> RunnerResult<bool> {
        if let Err(error) = self.finish_classification(telemetry).await {
            self.cancel_and_drain(telemetry).await;
            return Err(error);
        }
        Ok(!self.owned_keys.is_empty())
    }

    /// Cancellation of this delivery only; its parent Run is not cancelled.
    /// The owner must still await population and accepted publication/staging.
    pub fn cancellation_token(&self) -> CancellationToken {
        self.cancel.clone()
    }

    async fn finish_classification(&mut self, telemetry: &mut JobTelemetry) -> RunnerResult<()> {
        let Some(task) = self.classification.join_next().await else {
            return Ok(());
        };
        let classified = task.map_err(|error| {
            RunnerError::Internal(format!("runner-owned archive classification task: {error}"))
        })?;
        classified.metrics.record_to(telemetry);
        classified
            .summary
            .record(telemetry, classified.result.is_ok());
        self.groups = Some(classified.groups);
        self.owned_keys = classified.owned_keys;
        self.per_run_regular = classified.per_run_regular;
        self.apply = classified.apply;
        self.fetches = classified.fetches;
        classified.result
    }

    fn regular_owned_count(&self) -> usize {
        self.per_run_regular
            .load(Ordering::Acquire)
            .min(FRESH_DELIVERY_PER_RUN_LIMIT)
    }

    /// Cancels and awaits delivery work when its prepared plan will not be applied.
    ///
    /// Callers use this for sandbox preparation failure, replacement after a
    /// home-image retry, a plan with no guest work, pre-spawn failure, or
    /// cancellation. It closes pending apply gates, aborts and joins fetch
    /// tasks, and then waits for publication tasks that have already started.
    /// Fetches can be cancelled before publication, but an atomic fsync/rename
    /// transaction must be allowed to finish.
    ///
    /// Unlike implicit `Drop`, this keeps publication in normal awaited
    /// teardown and records cancellation and drain telemetry when owned work
    /// exists.
    pub async fn cancel_and_drain(&mut self, telemetry: &mut JobTelemetry) {
        let started_at = Instant::now();
        let had_owned_work = !self.classification.is_empty()
            || !self.apply.is_empty()
            || !self.fetches.is_empty()
            || !self.publications.is_empty();
        self.cancel.cancel();
        // The classifier owns its fetch tasks until this join. Transfer that
        // ownership before draining; no classifier or download is detached.
        if let Err(error) = self.finish_classification(telemetry).await
            && !matches!(error, RunnerError::Cancelled)
        {
            warn!(%error, "runner-owned archive classification failed while draining");
        }
        if had_owned_work {
            telemetry.record(
                STORAGE_CACHE_FRESH_DELIVERY_CANCELLED,
                Duration::ZERO,
                true,
                None,
            );
        }
        self.apply.clear();
        self.fetches.abort_all();
        while let Some(result) = self.fetches.join_next().await {
            if let Err(error) = result
                && !error.is_cancelled()
            {
                warn!(%error, "runner-owned archive fetch task failed while draining");
            }
        }
        // Once a complete response enters publication, wait for the atomic
        // cache transaction even when the run itself has been cancelled.
        while let Some(result) = self.publications.join_next().await {
            if let Err(error) = result {
                warn!(%error, "runner-owned archive publication task failed while draining");
            }
        }
        self.phase_records.record_to(telemetry);
        if had_owned_work {
            telemetry.record(
                STORAGE_CACHE_FRESH_DELIVERY_DRAINED,
                started_at.elapsed(),
                true,
                None,
            );
        }
    }

    async fn resolve(
        &mut self,
        home: &HomePaths,
        telemetry: &mut JobTelemetry,
    ) -> RunnerResult<Vec<FreshArchiveResolved>> {
        let mut metrics = CacheProcessMetrics::default();
        let result = match self.finish_classification(telemetry).await {
            Ok(()) => self.resolve_inner(home, &mut metrics).await,
            Err(error) => Err(error),
        };
        metrics.record_to(telemetry);
        if result.is_err() {
            self.cancel_and_drain(telemetry).await;
        }
        self.record_phases(telemetry);
        result
    }

    fn record_phases(&mut self, telemetry: &mut JobTelemetry) {
        self.slow_headers += self.phase_records.record_to(telemetry);
    }

    async fn resolve_inner(
        &mut self,
        home: &HomePaths,
        telemetry: &mut CacheProcessMetrics,
    ) -> RunnerResult<Vec<FreshArchiveResolved>> {
        // Complete-plan callers retain the original collection order. Only
        // mixed preparation consumes publication progress between fetches.
        for apply in self.apply.drain(..) {
            let _ = apply.send(());
        }
        while let Some(task) = self.fetches.join_next().await {
            let task = task.map_err(|error| {
                RunnerError::Internal(format!("runner-owned archive fetch task: {error}"))
            })?;
            self.accept_fetched(task, home, telemetry)?;
        }
        let mut resolved = Vec::new();
        while let Some(task) = self.publications.join_next().await {
            let task = task.map_err(|error| {
                RunnerError::Internal(format!("runner-owned archive publication task: {error}"))
            })?;
            resolved.push(Self::accept_published(task, telemetry)?);
        }
        Ok(resolved)
    }

    fn accept_fetched(
        &mut self,
        task: FreshArchiveFetchTaskResult,
        home: &HomePaths,
        telemetry: &mut CacheProcessMetrics,
    ) -> RunnerResult<()> {
        match task {
            FreshArchiveFetchTaskResult::Downloaded(downloaded) => {
                telemetry.record(
                    STORAGE_CACHE_FRESH_DELIVERY_COMPLETE,
                    Duration::ZERO,
                    true,
                    None,
                );
                let FreshArchiveDownloaded {
                    group,
                    bytes,
                    size_source,
                    writer,
                    permit,
                } = downloaded;
                telemetry.record(
                    match size_source {
                        FreshArchiveSizeSource::Manifest => {
                            STORAGE_CACHE_FRESH_DELIVERY_SIZE_MANIFEST
                        }
                        FreshArchiveSizeSource::Response => {
                            STORAGE_CACHE_FRESH_DELIVERY_SIZE_RESPONSE
                        }
                    },
                    Duration::ZERO,
                    true,
                    None,
                );
                let target = &group.representative;
                let cache_dir = home.storage_cache_dir(&target.name, &target.version);
                let phase_records = self.phase_records.clone();
                self.publications.spawn(async move {
                    let _writer = writer;
                    let phase = FreshArchivePhaseGuard::new(
                        &phase_records,
                        STORAGE_CACHE_FRESH_DELIVERY_PUBLICATION,
                    );
                    let result = write_to_cache(&cache_dir, &bytes)
                        .await
                        .map(|()| FreshArchivePublished { bytes, permit });
                    phase.finish(result.as_ref().map(|_| ()).map_err(|_| "publication"));
                    FreshArchivePublicationTaskResult { group, result }
                });
            }
            FreshArchiveFetchTaskResult::Terminal { error } => {
                let reason = error.reason;
                let action = if reason == "cancelled" {
                    STORAGE_CACHE_FRESH_DELIVERY_CANCELLED
                } else {
                    STORAGE_CACHE_FRESH_DELIVERY_FAILED
                };
                telemetry.record(action, Duration::ZERO, reason == "cancelled", Some(reason));
                return Err(if reason == "cancelled" {
                    RunnerError::Cancelled
                } else {
                    RunnerError::Internal(format!("runner-owned archive download failed: {error}"))
                });
            }
        }
        Ok(())
    }

    /// Joining a task is cancellation-safe. Accepted publication remains in
    /// this delivery even if its caller stops polling between completions.
    async fn next_resolved(
        &mut self,
        home: &HomePaths,
        telemetry: &mut CacheProcessMetrics,
    ) -> RunnerResult<Option<FreshArchiveResolved>> {
        for apply in self.apply.drain(..) {
            let _ = apply.send(());
        }

        loop {
            let published = tokio::select! {
                // Drain already-ready downloads before deciding that useful
                // network overlap remains. Complete downloads retain batching.
                biased;
                Some(task) = self.fetches.join_next(), if !self.fetches.is_empty() => {
                    let task = task.map_err(|error| {
                        RunnerError::Internal(format!("runner-owned archive fetch task: {error}"))
                    })?;
                    self.accept_fetched(task, home, telemetry)?;
                    None
                },
                Some(task) = self.publications.join_next(), if !self.publications.is_empty() => {
                    Some(task.map_err(|error| {
                        RunnerError::Internal(format!("runner-owned archive publication task: {error}"))
                    })?)
                },
                else => return Ok(None),
            };
            let Some(task) = published else {
                continue;
            };
            return Self::accept_published(task, telemetry).map(Some);
        }
    }

    fn accept_published(
        task: FreshArchivePublicationTaskResult,
        telemetry: &mut CacheProcessMetrics,
    ) -> RunnerResult<FreshArchiveResolved> {
        match task.result {
            Ok(archive) => {
                telemetry.record(
                    STORAGE_CACHE_FRESH_DELIVERY_PUBLISHED,
                    Duration::ZERO,
                    true,
                    None,
                );
                Ok(FreshArchiveResolved {
                    group: task.group,
                    archive,
                })
            }
            Err(error) => {
                telemetry.record(
                    STORAGE_CACHE_FRESH_DELIVERY_PUBLICATION_FAILED,
                    Duration::ZERO,
                    false,
                    Some("publication"),
                );
                Err(error)
            }
        }
    }
}

struct ProcessedGroup {
    outcome: TargetOutcome,
    stage_write: Option<GuestStageWrite>,
}

struct ProcessedTarget {
    outcome: TargetOutcome,
    stage_write: Option<GuestStageWrite>,
}

struct GuestStageWrite {
    guest_path: String,
    bytes: Bytes,
}

impl GuestStageWrite {
    fn as_file_entry(&self) -> WriteFileEntry<'_> {
        WriteFileEntry {
            path: self.guest_path.as_str(),
            content: self.bytes.as_ref(),
        }
    }
}

struct GuestStageBatch<Ownership = ()> {
    entries: Vec<(GuestStageWrite, Ownership)>,
    content_bytes: usize,
}

impl<Ownership> Default for GuestStageBatch<Ownership> {
    fn default() -> Self {
        Self {
            entries: Vec::new(),
            content_bytes: 0,
        }
    }
}

/// An archive batch held for startup apply or for delivery through the
/// existing file writer if attachment is ineligible.
#[derive(Default)]
pub struct PendingGuestArchives {
    batch: GuestStageBatch,
    fresh_permits: Vec<FreshArchivePermit>,
    stage_metrics: StorageCacheStageMetrics,
}

impl PendingGuestArchives {
    /// Inline delivery must not change the visibility of the staging directory
    /// to any mount or cleanup in the application.
    pub fn mounts_allow_inline(manifest: &guest_contracts::storage_manifest::Manifest) -> bool {
        use std::path::Component;

        if !manifest.cleanup_paths.is_empty() {
            let has_archive_download = manifest.storages.iter().any(|entry| !entry.cached)
                || manifest
                    .artifacts
                    .iter()
                    .any(|entry| !entry.cached && !entry.empty);
            return manifest.archive_readiness.is_none()
                && crate::storage_plan::is_isolated_reused_home_layout(
                    manifest
                        .storages
                        .iter()
                        .map(|entry| (entry.mount_path.as_str(), entry.cached)),
                    manifest
                        .artifacts
                        .iter()
                        .map(|entry| (entry.mount_path.as_str(), entry.cached)),
                    &manifest.cleanup_paths,
                    has_archive_download,
                );
        }
        manifest
            .storages
            .iter()
            .map(|entry| &entry.mount_path)
            .chain(manifest.artifacts.iter().map(|entry| &entry.mount_path))
            .all(|mount| {
                let path = Path::new(mount);
                path.starts_with("/home/user")
                    && !mount.as_bytes().contains(&0)
                    && !path
                        .components()
                        .any(|component| component == Component::ParentDir)
            })
    }

    /// Whether the caller has any archive delivery work to settle.
    pub fn is_empty(&self) -> bool {
        self.batch.is_empty()
    }

    /// Number of retained archive sources.
    pub fn source_count(&self) -> usize {
        self.batch.writes().len()
    }

    /// Look up retained compressed archive bytes by guest source path.
    pub fn inline_source_bytes(&self, guest_path: &str) -> Option<&[u8]> {
        self.batch
            .writes()
            .find(|write| write.guest_path == guest_path)
            .map(|write| write.bytes.as_ref())
    }

    /// Number of published fresh archive bodies owned by this batch.
    pub fn fresh_source_count(&self) -> usize {
        self.fresh_permits.len()
    }

    /// Whether this batch owns admission for one or more published fresh bodies.
    pub fn is_fresh(&self) -> bool {
        self.fresh_source_count() > 0
    }

    /// Try attaching the held sources within the existing binary input limit without copying payloads.
    pub fn inline_input(
        &self,
        manifest: &[u8],
    ) -> Option<guest_contracts::storage_files::VectoredStorageInput<'_>> {
        let sources = self.inline_sources().collect::<Vec<_>>();
        guest_contracts::storage_files::inline_archives::encode_vectored_input(manifest, &sources)
    }

    /// Try attaching a selected subset of held sources within the existing binary input limit without copying payloads.
    pub fn inline_input_for_sources(
        &self,
        manifest: &[u8],
        paths: &[&str],
    ) -> Option<guest_contracts::storage_files::VectoredStorageInput<'_>> {
        let sources = self.select_inline_sources(paths)?;
        guest_contracts::storage_files::inline_archives::encode_vectored_input(manifest, &sources)
    }

    /// Return the encoded ordered payload size when ready archives and a prepared
    /// decoded batch fit within the existing single-request byte budget.
    pub fn ordered_payload_len(
        &self,
        manifest_len: usize,
        files: &guest_contracts::storage_files::PreparedInput<'_>,
    ) -> Option<usize> {
        guest_contracts::storage_files::inline_archives::encoded_ordered_payload_len(
            manifest_len,
            self.inline_sources(),
            files,
        )
    }

    /// Attach ready archives and a prepared decoded batch within one request without copying payloads.
    pub fn inline_ordered_input<'a>(
        &'a self,
        manifest: &[u8],
        files: &guest_contracts::storage_files::PreparedInput<'a>,
    ) -> Option<guest_contracts::storage_files::VectoredStorageInput<'a>> {
        let sources = self.inline_sources().collect::<Vec<_>>();
        guest_contracts::storage_files::inline_archives::encode_vectored_ordered_input(
            manifest, &sources, files,
        )
    }

    /// Whether a selected subset of ready archives and a prepared decoded batch fit one ordered request.
    pub fn fits_ordered_input_for_sources(
        &self,
        manifest_len: usize,
        paths: &[&str],
        files: &guest_contracts::storage_files::PreparedInput<'_>,
    ) -> bool {
        let Some(sources) = self.select_inline_sources(paths) else {
            return false;
        };
        guest_contracts::storage_files::inline_archives::encoded_ordered_payload_len(
            manifest_len,
            sources.into_iter(),
            files,
        )
        .is_some()
    }

    /// Attach a selected subset of ready archives and a prepared decoded batch within one request without copying payloads.
    pub fn inline_ordered_input_for_sources<'a>(
        &'a self,
        manifest: &[u8],
        paths: &[&str],
        files: &guest_contracts::storage_files::PreparedInput<'a>,
    ) -> Option<guest_contracts::storage_files::VectoredStorageInput<'a>> {
        let sources = self.select_inline_sources(paths)?;
        guest_contracts::storage_files::inline_archives::encode_vectored_ordered_input(
            manifest, &sources, files,
        )
    }

    fn select_inline_sources<'a>(&'a self, paths: &[&str]) -> Option<Vec<(&'a str, &'a [u8])>> {
        let by_path: HashMap<&str, &[u8]> = self.inline_sources().collect();
        paths
            .iter()
            .map(|&path| {
                by_path
                    .get_key_value(path)
                    .map(|(&key, &bytes)| (key, bytes))
            })
            .collect()
    }

    /// Include the held archive table and decoded files within one manifest's byte budget without copying payloads.
    pub fn inline_mixed_input<'a>(
        &'a self,
        files: &guest_contracts::storage_files::PreparedInput<'a>,
    ) -> Option<guest_contracts::storage_files::VectoredStorageInput<'a>> {
        let sources = self.inline_sources().collect::<Vec<_>>();
        guest_contracts::storage_files::inline_archives::encode_vectored_mixed_input(
            &sources, files,
        )
    }

    fn inline_sources(&self) -> impl ExactSizeIterator<Item = (&str, &[u8])> {
        self.batch
            .writes()
            .map(|write| (write.guest_path.as_str(), write.bytes.as_ref()))
    }

    fn fits_inline_input(&self, manifest_bytes: usize) -> bool {
        use guest_contracts::storage_files::{MAX_MANIFEST_BYTES, inline_archives};

        manifest_bytes <= MAX_MANIFEST_BYTES
            && inline_archives::encoded_payload_len(self.inline_sources()).is_some()
    }

    /// Release the pending archive and report any staging writes already completed.
    pub fn finish_without_staging(self, telemetry: &mut JobTelemetry) {
        let metrics = self.stage_metrics;
        drop(self.batch);
        drop(self.fresh_permits);
        metrics.record_total(telemetry);
    }

    /// Write the original staging inputs before applying an ineligible request.
    pub async fn stage(
        mut self,
        sandbox: &dyn Sandbox,
        telemetry: &mut JobTelemetry,
    ) -> RunnerResult<()> {
        let result = flush_guest_stage_batch_chunked(
            &mut self.batch,
            &mut GuestStageRecorder {
                sandbox,
                guest_writes: &GuestWriteLocks::default(),
                telemetry,
                metrics: &mut self.stage_metrics,
            },
        )
        .await;
        self.stage_metrics.record_total(telemetry);
        if result.is_ok() {
            for _ in 0..self.fresh_permits.len() {
                telemetry.record(
                    STORAGE_CACHE_FRESH_DELIVERY_STAGED,
                    Duration::ZERO,
                    true,
                    None,
                );
            }
        }
        result
    }
}

struct FreshGuestStageOwnership {
    group: CacheTargetGroup,
    permit: FreshArchivePermit,
}

/// Aggregates actual guest write time, excluding cache probe/download work.
#[derive(Default)]
struct StorageCacheStageMetrics {
    total_duration: Duration,
    attempted: bool,
    failed: bool,
}

struct CacheProcessMetric {
    action_type: &'static str,
    duration: Duration,
    success: bool,
    error: Option<&'static str>,
}

#[derive(Default)]
struct CacheProcessMetrics {
    records: Vec<CacheProcessMetric>,
}

impl CacheProcessMetrics {
    fn record(
        &mut self,
        action_type: &'static str,
        duration: Duration,
        success: bool,
        error: Option<&'static str>,
    ) {
        self.records.push(CacheProcessMetric {
            action_type,
            duration,
            success,
            error,
        });
    }

    fn record_to(self, telemetry: &mut JobTelemetry) {
        for record in self.records {
            telemetry.record(
                record.action_type,
                record.duration,
                record.success,
                record.error,
            );
        }
    }
}

struct GuestStageRecorder<'a> {
    sandbox: &'a dyn Sandbox,
    guest_writes: &'a GuestWriteLocks,
    telemetry: &'a mut JobTelemetry,
    metrics: &'a mut StorageCacheStageMetrics,
}

impl GuestStageRecorder<'_> {
    async fn write_batch<'write>(
        &mut self,
        writes: impl ExactSizeIterator<Item = &'write GuestStageWrite>,
        content_bytes: usize,
    ) -> RunnerResult<()> {
        let started_at = Instant::now();
        let mut timing = sandbox::FileWriteTiming::default();
        let file_count = writes.len();
        let (lock_wait, result) = {
            let files = writes
                .map(GuestStageWrite::as_file_entry)
                .collect::<Vec<_>>();
            self.guest_writes
                .write_files(self.sandbox, &files, &mut timing)
                .await
        };
        self.metrics.record_write_result(
            self.telemetry,
            started_at,
            &result,
            crate::StorageStageWrite::new(file_count, content_bytes, lock_wait, &timing),
        );
        result
    }
}

struct ProcessedGroupTask {
    group: CacheTargetGroup,
    metrics: CacheProcessMetrics,
    processed: RunnerResult<ProcessedGroup>,
}

/// Pin admitted extracted files before deciding whether an archive is needed.
/// A plan makes this decision once: later population must not refetch selected
/// entries after disk eviction or redo a miss after prefetch has already begun.
async fn prepare_decoded_storage(
    plan: &mut StoragePlan,
    groups: &mut [CacheTargetGroup],
    cache: &decoded::DecodedCache,
    telemetry: &mut JobTelemetry,
) -> RunnerResult<()> {
    if plan.decoded_prepared() {
        return Ok(());
    }
    for batch in groups.chunks_mut(decoded::LOOKUP_BATCH_SIZE) {
        let keys = batch
            .iter()
            .map(|group| {
                let target = &group.representative;
                has_decoded_download_target(group, plan)
                    .then_some((target.name.as_str(), target.version.as_str()))
            })
            .collect::<Vec<_>>();
        let started = Instant::now();
        let result = cache.get_ready_batch(&keys).await;
        telemetry.record(
            "storage_cache_decode_lookup",
            started.elapsed(),
            result.is_ok(),
            None,
        );
        let ready = result.map_err(|error| {
            RunnerError::Internal(format!("lookup extracted storage cache: {error}"))
        })?;
        for (group, files) in batch.iter_mut().zip(ready) {
            group.decoded_ready_observed = files.is_some();
            let decoded_reused = reuse_decoded(plan, group, files)?;
            if group.targets().any(|target| {
                target.handle.is_artifact()
                    && !plan.has_decoded(target.handle)
                    && (!plan.is_decoded_download(target.handle)
                        || (group.decoded_ready_observed && !decoded_reused))
            }) {
                telemetry.record(
                    STORAGE_CACHE_ARTIFACT_DECODED_INELIGIBLE,
                    Duration::ZERO,
                    true,
                    None,
                );
            }
        }
    }
    plan.finish_decoded_preparation();
    Ok(())
}

fn reuse_decoded(
    plan: &mut StoragePlan,
    group: &CacheTargetGroup,
    files: Option<Arc<decoded::CachedFiles>>,
) -> RunnerResult<bool> {
    let Some(files) = files else {
        return Ok(false);
    };
    // An archive may still be required by another target sharing this key,
    // such as an instruction storage. Admit its ordinary targets without
    // changing archive delivery for that other consumer.
    let eligible = group
        .targets()
        .filter(|target| plan.is_decoded_download(target.handle))
        .collect::<Vec<_>>();
    if eligible.is_empty() {
        return Ok(false);
    }
    // Check mounts only on a ready hit. Misses keep ordinary delivery.
    let Some(mounts) = eligible
        .iter()
        .map(|target| plan.decoded_mount(target.handle).map(str::to_owned))
        .collect::<Option<Vec<_>>>()
    else {
        return Ok(false);
    };
    for target in &eligible {
        if !plan.decoded_entry_fits(target.handle)? {
            return Ok(false);
        }
    }
    let added = mounts
        .iter()
        .map(|mount| {
            8 + mount.len()
                + files
                    .files
                    .iter()
                    .map(|file| 20 + file.path.len() + file.content.len())
                    .sum::<usize>()
        })
        .sum::<usize>();
    if plan.decoded_bytes() + added + 4 > guest_contracts::storage_files::MAX_PAYLOAD_BYTES
        || plan.decoded_mount_count() + mounts.len() > guest_contracts::storage_files::MAX_MOUNTS
        || plan.decoded_file_count() + files.files.len() * mounts.len()
            > guest_contracts::storage_files::MAX_TOTAL_FILES
    {
        return Ok(false);
    }
    for mount in mounts {
        plan.add_decoded(mount, Arc::clone(&files));
    }
    Ok(true)
}

type ProcessedGroupTaskResult = ProcessedGroupTask;

enum TargetOutcome {
    Hit,
    Decoded,
    MissPassthrough { reason: &'static str },
    LockBusyPassthrough,
}

enum DownloadBody {
    Complete(Bytes),
    Empty,
    OverSize { observed_size: u64 },
}

enum CachedArchive {
    Hit(Bytes),
    Missing,
    Empty,
    OverSize { observed_size: u64 },
}

enum CacheFetchOutcome {
    Downloaded(Bytes),
    Unavailable,
    Skipped,
}

enum BackgroundFillOutcome {
    ArchiveRetirement { retired: bool },
    Filled { size: u64 },
    AlreadyCached { size: u64 },
    Busy,
    Skipped,
    Unavailable,
}

#[derive(Default)]
struct GuestWriteLocks {
    inner: Mutex<HashMap<String, Arc<tokio::sync::Mutex<()>>>>,
}

impl GuestWriteLocks {
    async fn write_files(
        &self,
        sandbox: &dyn Sandbox,
        writes: &[WriteFileEntry<'_>],
        timing: &mut sandbox::FileWriteTiming,
    ) -> (Duration, RunnerResult<()>) {
        if writes.is_empty() {
            return (Duration::ZERO, Ok(()));
        }
        let lock_started = Instant::now();
        let mut paths = writes.iter().map(|write| write.path).collect::<Vec<_>>();
        paths.sort_unstable();
        paths.dedup();
        let locks = {
            let mut lock_map = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            paths
                .into_iter()
                .map(|path| {
                    Arc::clone(
                        lock_map
                            .entry(path.to_string())
                            .or_insert_with(|| Arc::new(tokio::sync::Mutex::new(()))),
                    )
                })
                .collect::<Vec<_>>()
        };
        let mut guards = Vec::with_capacity(locks.len());
        for lock in &locks {
            guards.push(lock.lock().await);
        }
        let lock_wait = lock_started.elapsed();
        let result = sandbox
            .write_files_with_timing(writes, timing)
            .await
            .map_err(Into::into);
        (lock_wait, result)
    }
}

impl<Ownership> GuestStageBatch<Ownership> {
    fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    fn writes(&self) -> impl ExactSizeIterator<Item = &GuestStageWrite> {
        self.entries.iter().map(|(write, _)| write)
    }

    fn should_flush_before(&self, write: &GuestStageWrite) -> bool {
        !self.is_empty()
            && (self.entries.len() >= GUEST_STAGE_BATCH_MAX_FILES
                || self.content_bytes.saturating_add(write.bytes.len())
                    > GUEST_STAGE_BATCH_MAX_BYTES)
    }

    fn push(&mut self, write: GuestStageWrite, ownership: Ownership) {
        self.content_bytes += write.bytes.len();
        self.entries.push((write, ownership));
    }

    fn should_flush_after_push(&self) -> bool {
        self.entries.len() >= GUEST_STAGE_BATCH_MAX_FILES
            || self.content_bytes >= GUEST_STAGE_BATCH_MAX_BYTES
    }

    /// Yield the written entries for caller-specific settlement after success.
    async fn flush(
        &mut self,
        stage: &mut GuestStageRecorder<'_>,
    ) -> RunnerResult<std::vec::Drain<'_, (GuestStageWrite, Ownership)>> {
        if !self.is_empty() {
            stage.write_batch(self.writes(), self.content_bytes).await?;
        }
        self.content_bytes = 0;
        Ok(self.entries.drain(..))
    }
}

impl StorageCacheStageMetrics {
    fn record_write_result(
        &mut self,
        telemetry: &mut JobTelemetry,
        started_at: Instant,
        result: &RunnerResult<()>,
        observation: crate::StorageStageWrite,
    ) {
        self.attempted = true;
        let duration = started_at.elapsed();
        self.total_duration = self.total_duration.saturating_add(duration);
        let success = result.is_ok();
        if !success {
            self.failed = true;
        }
        telemetry.record_stage_write(
            SandboxOpRecord::new(
                STORAGE_CACHE_STAGE_BATCH_WRITE,
                duration,
                success,
                (!success).then_some(STORAGE_CACHE_STAGE_FAILED),
            ),
            observation,
        );
    }

    fn record_total(&self, telemetry: &mut JobTelemetry) {
        if self.attempted {
            let success = !self.failed;
            telemetry.record(
                STORAGE_CACHE_STAGE_TOTAL,
                self.total_duration,
                success,
                (!success).then_some(STORAGE_CACHE_STAGE_FAILED),
            );
        }
    }
}

#[derive(Clone, Copy)]
enum PendingRetentionLimit {
    SingleBatch,
    MultiBatch,
}

impl PendingRetentionLimit {
    const fn max_files(self) -> usize {
        match self {
            Self::SingleBatch => GUEST_STAGE_BATCH_MAX_FILES,
            Self::MultiBatch => MAX_PENDING_INLINE_ARCHIVE_FILES,
        }
    }

    const fn max_bytes(self) -> usize {
        match self {
            Self::SingleBatch => GUEST_STAGE_BATCH_MAX_BYTES,
            Self::MultiBatch => MAX_PENDING_INLINE_ARCHIVE_BYTES,
        }
    }
}

async fn flush_guest_stage_batch(
    batch: &mut GuestStageBatch,
    stage: &mut GuestStageRecorder<'_>,
) -> RunnerResult<()> {
    drop(batch.flush(stage).await?);
    Ok(())
}

async fn flush_guest_stage_batch_chunked(
    batch: &mut GuestStageBatch,
    stage: &mut GuestStageRecorder<'_>,
) -> RunnerResult<()> {
    if batch.is_empty() {
        return Ok(());
    }
    if batch.entries.len() <= GUEST_STAGE_BATCH_MAX_FILES
        && batch.content_bytes <= GUEST_STAGE_BATCH_MAX_BYTES
    {
        return flush_guest_stage_batch(batch, stage).await;
    }
    let entries = std::mem::take(&mut batch.entries);
    batch.content_bytes = 0;
    let mut chunk = GuestStageBatch::default();
    for (write, ()) in entries {
        push_guest_stage_write(&mut chunk, write, stage).await?;
    }
    flush_guest_stage_batch(&mut chunk, stage).await
}

async fn push_guest_stage_write(
    batch: &mut GuestStageBatch,
    write: GuestStageWrite,
    stage: &mut GuestStageRecorder<'_>,
) -> RunnerResult<()> {
    if batch.should_flush_before(&write) {
        flush_guest_stage_batch(batch, stage).await?;
    }
    batch.push(write, ());
    if batch.should_flush_after_push() {
        flush_guest_stage_batch(batch, stage).await?;
    }
    Ok(())
}

async fn retain_or_push_guest_stage_write(
    batch: &mut GuestStageBatch,
    write: GuestStageWrite,
    stage: &mut GuestStageRecorder<'_>,
    retention: &mut Option<PendingRetentionLimit>,
) -> RunnerResult<()> {
    if let Some(limit) = *retention {
        let fits_limit = batch.entries.len() < limit.max_files()
            && batch.content_bytes.saturating_add(write.bytes.len()) <= limit.max_bytes()
            && guest_contracts::storage_files::inline_archives::encoded_payload_len(
                [(write.guest_path.as_str(), write.bytes.as_ref())].into_iter(),
            )
            .is_some();
        if fits_limit {
            batch.push(write, ());
            return Ok(());
        }
        *retention = None;
        flush_guest_stage_batch_chunked(batch, stage).await?;
    }
    push_guest_stage_write(batch, write, stage).await
}

async fn flush_fresh_guest_stage_batch(
    batch: &mut GuestStageBatch<FreshGuestStageOwnership>,
    stage: &mut GuestStageRecorder<'_>,
    outcomes: &mut Vec<(CacheTargetGroup, TargetOutcome)>,
) -> RunnerResult<()> {
    let written = batch.flush(stage).await?;
    // Moving groups into outcomes must not release capacity while other
    // entries in this successful batch still need their bookkeeping.
    let mut retained_permits = Vec::with_capacity(written.len());
    for (write, FreshGuestStageOwnership { group, permit }) in written {
        stage.telemetry.record(
            STORAGE_CACHE_FRESH_DELIVERY_STAGED,
            Duration::ZERO,
            true,
            None,
        );
        outcomes.push((group, TargetOutcome::Hit));
        drop(write);
        retained_permits.push(permit);
    }
    drop(retained_permits);
    Ok(())
}

async fn stage_fresh_archives(
    resolved: Vec<FreshArchiveResolved>,
    stage: &mut GuestStageRecorder<'_>,
) -> RunnerResult<Vec<(CacheTargetGroup, TargetOutcome)>> {
    let mut outcomes = Vec::with_capacity(resolved.len());
    let mut batch = GuestStageBatch::default();
    for FreshArchiveResolved { group, archive } in resolved {
        let FreshArchivePublished { bytes, permit } = archive;
        let target = &group.representative;
        let write = GuestStageWrite {
            guest_path: guest_archive_path(&target.name, &target.version),
            bytes,
        };
        if batch.should_flush_before(&write) {
            flush_fresh_guest_stage_batch(&mut batch, stage, &mut outcomes).await?;
        }
        batch.push(write, FreshGuestStageOwnership { group, permit });
        if batch.should_flush_after_push() {
            flush_fresh_guest_stage_batch(&mut batch, stage, &mut outcomes).await?;
        }
    }
    flush_fresh_guest_stage_batch(&mut batch, stage, &mut outcomes).await?;
    Ok(outcomes)
}

async fn abort_pending_processed_groups(groups: &mut JoinSet<ProcessedGroupTaskResult>) {
    groups.abort_all();
    while groups.join_next().await.is_some() {}
}

async fn join_next_processed_group(
    groups: &mut JoinSet<ProcessedGroupTaskResult>,
) -> RunnerResult<Option<ProcessedGroupTaskResult>> {
    match groups.join_next().await {
        Some(Ok(result)) => Ok(Some(result)),
        Some(Err(error)) => {
            abort_pending_processed_groups(groups).await;
            Err(RunnerError::Internal(format!(
                "storage cache group task failed: {error}"
            )))
        }
        None => Ok(None),
    }
}

async fn stage_processed_group(
    group: CacheTargetGroup,
    processed: ProcessedGroup,
    outcomes: &mut Vec<(CacheTargetGroup, TargetOutcome)>,
    stage_batch: &mut GuestStageBatch,
    stage: &mut GuestStageRecorder<'_>,
    retention: &mut Option<PendingRetentionLimit>,
) -> RunnerResult<()> {
    let ProcessedGroup {
        outcome,
        stage_write,
    } = processed;
    if let Some(stage_write) = stage_write {
        retain_or_push_guest_stage_write(stage_batch, stage_write, stage, retention).await?;
    }
    outcomes.push((group, outcome));
    Ok(())
}

async fn stage_joined_processed_group(
    groups: &mut JoinSet<ProcessedGroupTaskResult>,
    task: ProcessedGroupTask,
    outcomes: &mut Vec<(CacheTargetGroup, TargetOutcome)>,
    stage_batch: &mut GuestStageBatch,
    stage: &mut GuestStageRecorder<'_>,
    retention: &mut Option<PendingRetentionLimit>,
) -> RunnerResult<()> {
    let ProcessedGroupTask {
        group,
        metrics,
        processed,
    } = task;
    metrics.record_to(stage.telemetry);
    let result = match processed {
        Ok(processed) => {
            stage_processed_group(group, processed, outcomes, stage_batch, stage, retention).await
        }
        Err(error) => Err(error),
    };
    if result.is_err() {
        abort_pending_processed_groups(groups).await;
    }
    result
}

/// Test-only wrapper for [`populate_cache_with_fresh_delivery`] without fresh
/// delivery or a decoded cache.
#[cfg(test)]
pub async fn populate_cache(
    plan: &mut StoragePlan,
    sandbox: &dyn Sandbox,
    home: &HomePaths,
    telemetry: &mut JobTelemetry,
) -> RunnerResult<Option<DeferredBackgroundFill>> {
    populate_cache_with_fresh_delivery(plan, sandbox, home, telemetry, None, None).await
}

/// Resolves eligible archive sources against the runner-side cache.
///
/// Warm hits are staged into the guest over vsock, and their sources in
/// `plan` are rewritten to guest-local `file://` URLs before this function
/// returns. Sources without a usable warm hit keep their original remote URLs
/// for the current guest download. After classifying and staging outcomes, this
/// function may select deferred archive fill, extracted-file cache warming, or
/// redundant archive retirement; it does not start that work.
///
/// # Returns
///
/// Returns `Ok(Some(...))` when a [`DeferredBackgroundFill`] was selected. The
/// caller must retain it through pre-spawn setup and call
/// [`DeferredBackgroundFill::start`] only after the agent process has spawned;
/// an earlier failure deliberately drops it without starting work. Returns
/// `Ok(None)` when no deferred work was selected.
///
/// Reuse, repair, empty, instruction, cleanup, and guest-work semantics remain
/// owned by [`StoragePlan`].
pub fn populate_cache_with_fresh_delivery<'a>(
    plan: &'a mut StoragePlan,
    sandbox: &'a dyn Sandbox,
    home: &'a HomePaths,
    telemetry: &'a mut JobTelemetry,
    fresh_delivery: Option<&'a mut FreshArchiveDelivery>,
    decoded: Option<&'a decoded::DecodedCache>,
) -> impl std::future::Future<Output = RunnerResult<Option<DeferredBackgroundFill>>> + 'a {
    populate_cache_inner(
        plan,
        sandbox,
        home,
        telemetry,
        PopulationSources {
            fresh_delivery,
            decoded,
            application: None,
            pending_archives: None,
        },
    )
}

/// Prepare Storage and retain an eligible warm archive batch for startup apply.
pub async fn populate_cache_retaining_warm_archives(
    plan: &mut StoragePlan,
    sandbox: &dyn Sandbox,
    home: &HomePaths,
    telemetry: &mut JobTelemetry,
    fresh_delivery: Option<&mut FreshArchiveDelivery>,
    decoded: &decoded::DecodedCache,
) -> RunnerResult<(Option<DeferredBackgroundFill>, PendingGuestArchives)> {
    let mut pending = PendingGuestArchives::default();
    let deferred = populate_cache_inner(
        plan,
        sandbox,
        home,
        telemetry,
        PopulationSources {
            fresh_delivery,
            decoded: Some(decoded),
            application: None,
            pending_archives: Some(&mut pending),
        },
    )
    .await?;
    Ok((deferred, pending))
}

struct PopulationSources<'a> {
    fresh_delivery: Option<&'a mut FreshArchiveDelivery>,
    decoded: Option<&'a decoded::DecodedCache>,
    application: Option<&'a mut GuestApplication>,
    pending_archives: Option<&'a mut PendingGuestArchives>,
}

async fn populate_cache_inner(
    plan: &mut StoragePlan,
    sandbox: &dyn Sandbox,
    home: &HomePaths,
    telemetry: &mut JobTelemetry,
    sources: PopulationSources<'_>,
) -> RunnerResult<Option<DeferredBackgroundFill>> {
    let PopulationSources {
        mut fresh_delivery,
        decoded,
        mut application,
        pending_archives,
    } = sources;
    let mut target_groups = if let Some(delivery) = fresh_delivery.as_mut() {
        if let Err(error) = delivery.finish_classification(telemetry).await {
            delivery.cancel_and_drain(telemetry).await;
            return Err(error);
        }
        delivery.groups.take().ok_or_else(|| {
            RunnerError::Internal("prepared archive groups already consumed".into())
        })?
    } else {
        group_targets(collect_targets(plan.cache_candidates()))
    };
    if let Some(cache) = decoded {
        prepare_decoded_storage(plan, &mut target_groups, cache, telemetry).await?;
    }
    if target_groups.is_empty() && fresh_delivery.is_none() {
        return Ok(None);
    }

    let guest_writes = GuestWriteLocks::default();
    let mut stage_metrics = StorageCacheStageMetrics::default();
    let owned_keys = fresh_delivery
        .as_ref()
        .map(|delivery| delivery.owned_keys.clone())
        .unwrap_or_default();
    let mut decoded_outcomes = Vec::new();
    let owned_groups = target_groups
        .iter()
        .filter(|group| owned_keys.contains(&group.key()))
        .cloned()
        .collect::<Vec<_>>();
    let target_groups = target_groups
        .into_iter()
        .filter(|group| !owned_keys.contains(&group.key()))
        .filter_map(|group| {
            if group_has_decoded(&group, plan) {
                decoded_outcomes.push((group, TargetOutcome::Decoded));
                None
            } else {
                Some(group)
            }
        })
        .collect::<Vec<_>>();

    let stage_result: RunnerResult<Vec<(CacheTargetGroup, TargetOutcome)>> = async {
        let mut stage = GuestStageRecorder {
            sandbox,
            guest_writes: &guest_writes,
            telemetry,
            metrics: &mut stage_metrics,
        };

        let mut outcomes = if let Some(delivery) = fresh_delivery.as_deref_mut() {
            // Count only regular-tier cold bodies against the four-body
            // large-archive envelope so small <= 64 KiB fetches do not starve
            // local warm-archive reads or early Guest overlap.
            let ordinary_concurrency = CONCURRENCY.saturating_sub(delivery.regular_owned_count());
            // Decoded inputs make an early handoff useful at saturation, and
            // Blank can still retain single-batch warm archives after staging.
            let has_ready_inputs = application.is_some() && !decoded_outcomes.is_empty();
            let can_retain_warm = application
                .as_ref()
                .is_some_and(|application| application.can_retain_warm_archives());
            if !owned_keys.is_empty()
                && !target_groups.is_empty()
                && (ordinary_concurrency > 0 || has_ready_inputs || can_retain_warm)
            {
                let prepared = population::prepare_mixed(
                    delivery,
                    home,
                    target_groups,
                    ordinary_concurrency,
                    &mut stage,
                    application
                        .as_deref_mut()
                        .map(|application| population::EarlyApplication {
                            application,
                            plan,
                            owned_groups: &owned_groups,
                            decoded_outcomes: &decoded_outcomes,
                        }),
                )
                .await?;
                // Deferred background admission is bounded. Preserve its
                // fresh, decoded, ordinary order despite earlier staging.
                let mut outcomes = prepared.fresh;
                outcomes.extend(decoded_outcomes);
                outcomes.extend(prepared.ordinary);
                return Ok(outcomes);
            }
            let mut resolved = delivery.resolve(home, stage.telemetry).await?;
            if target_groups.is_empty()
                && let Some(application) = application.as_deref_mut()
                && let Some(retained) = application.retain_fresh_archives(&mut resolved)
            {
                retained
            } else {
                stage_fresh_archives(resolved, &mut stage).await?
            }
        } else {
            Vec::new()
        };
        outcomes.extend(decoded_outcomes);
        let pending_archives = pending_archives
            .filter(|_| owned_keys.is_empty())
            .map(|pending| (pending, PendingRetentionLimit::MultiBatch));
        outcomes.extend(
            population::prepare_ordinary(
                target_groups,
                home,
                CONCURRENCY,
                None,
                &mut stage,
                pending_archives,
            )
            .await?,
        );
        Ok(outcomes)
    }
    .await;
    if stage_result.is_ok()
        && let Some(application) = application.as_deref_mut()
    {
        application.retain_stage_metrics(&mut stage_metrics);
    }
    stage_metrics.record_total(telemetry);
    let outcomes = match stage_result {
        Ok(outcomes) => outcomes,
        Err(error) => {
            if let Some(application) = application {
                application.mark_failed();
            }
            if let Some(delivery) = fresh_delivery {
                delivery.cancel_and_drain(telemetry).await;
            }
            return Err(error);
        }
    };

    record_passthrough_summary(&outcomes, plan, telemetry);
    let expand_queue = fresh_delivery
        .is_some_and(|delivery| delivery.slow_headers >= BACKGROUND_FILL_SLOW_HEADERS_MIN_SAMPLES);
    let deferred = defer_background_fill_groups(
        &outcomes,
        home.clone(),
        decoded.cloned(),
        plan,
        telemetry,
        expand_queue,
    );
    for (group, outcome) in outcomes {
        apply_group_outcome(plan, &group, &outcome, telemetry);
    }
    Ok(deferred)
}

fn has_decoded_download_target(group: &CacheTargetGroup, plan: &StoragePlan) -> bool {
    group
        .targets()
        .any(|target| plan.is_decoded_download(target.handle))
}

fn group_has_decoded(group: &CacheTargetGroup, plan: &StoragePlan) -> bool {
    group
        .targets()
        .all(|target| plan.has_decoded(target.handle))
}

fn defer_background_fill_groups(
    outcomes: &[(CacheTargetGroup, TargetOutcome)],
    home: HomePaths,
    decoded: Option<decoded::DecodedCache>,
    plan: &StoragePlan,
    telemetry: &mut JobTelemetry,
    expand_queue: bool,
) -> Option<DeferredBackgroundFill> {
    let groups = outcomes
        .iter()
        .filter_map(|(group, outcome)| {
            let decoded = decoded
                .as_ref()
                .filter(|_| has_decoded_download_target(group, plan));
            let action = if matches!(outcome, TargetOutcome::Decoded) {
                if !group
                    .targets()
                    .any(|target| plan.decoded_archive_retirement_candidate(target.handle))
                {
                    return None;
                }
                BackgroundFillAction::RetireArchive(decoded?.clone())
            } else if should_background_fill(outcome) {
                BackgroundFillAction::Fill(decoded.cloned())
            } else if matches!(outcome, TargetOutcome::Hit) && !group.decoded_ready_observed {
                BackgroundFillAction::WarmDecoded(decoded?.clone())
            } else {
                return None;
            };
            Some((group.clone(), action))
        })
        .collect::<Vec<_>>();
    if groups.is_empty() {
        return None;
    }

    let selected_at = Instant::now();
    telemetry.record(
        background_fill_deferred_count_action(groups.len()),
        Duration::ZERO,
        true,
        None,
    );
    Some(DeferredBackgroundFill {
        groups,
        home,
        selected_at,
        expand_queue,
    })
}

fn should_background_fill(outcome: &TargetOutcome) -> bool {
    matches!(outcome, TargetOutcome::MissPassthrough { .. })
}

fn group_targets(targets: Vec<CacheTarget>) -> Vec<CacheTargetGroup> {
    let mut group_order = Vec::new();
    let mut groups_by_key: HashMap<(String, String), CacheTargetGroup> = HashMap::new();

    for target in targets {
        let key = (target.name.clone(), target.version.clone());
        match groups_by_key.entry(key.clone()) {
            Entry::Occupied(mut entry) => {
                entry.get_mut().additional_targets.push(target);
            }
            Entry::Vacant(entry) => {
                group_order.push(key);
                entry.insert(CacheTargetGroup {
                    representative: target,
                    additional_targets: Vec::new(),
                    archive_size: None,
                    decoded_ready_observed: false,
                });
            }
        }
    }

    let mut groups = Vec::with_capacity(group_order.len());
    for key in group_order {
        if let Some(mut group) = groups_by_key.remove(&key) {
            group.archive_size = reconcile_archive_size(group.targets());
            groups.push(group);
        }
    }
    groups
}

fn reconcile_archive_size<'a>(targets: impl Iterator<Item = &'a CacheTarget>) -> Option<u64> {
    let mut known_size = None;
    for size in targets
        .filter_map(|target| target.archive_size)
        .filter(|size| *size > 0)
    {
        match known_size {
            None => known_size = Some(size),
            Some(known) if known == size => {}
            Some(_) => return None,
        }
    }
    known_size
}

fn collect_targets(candidates: Vec<CacheArchiveCandidate>) -> Vec<CacheTarget> {
    candidates
        .into_iter()
        .filter_map(|candidate| {
            cache_target_from_entry(
                candidate.handle,
                &candidate.archive_url,
                &candidate.name,
                &candidate.version,
                candidate.archive_size,
            )
        })
        .collect()
}

/// Starts bounded runner-owned archive delivery for one storage plan.
///
/// The executor calls this after previous-storage selection fixes the plan and
/// before fresh or reused sandbox preparation, allowing eligible full-archive
/// fetches to overlap pre-spawn work. An owned classifier inspects the required
/// groups with bounded concurrency alongside sandbox creation, admits at most
/// `FRESH_DELIVERY_PER_RUN_LIMIT`, and draws each admission from the shared
/// `FRESH_DELIVERY_RUNNER_LIMIT`.
///
/// Each admitted group acquires its cache-writer flock before fetching. After
/// validating a complete response, the fetch waits on a one-shot apply gate;
/// resolving the delivery opens that gate only when guest storage application
/// begins. The writer stays owned through atomic cache publication. Successful
/// publication transfers the runner-wide permit and complete body into guest
/// staging, where both stay owned through the attempt.
///
/// The returned delivery may own no work when no group is admitted. In every
/// case, the caller must keep it paired with this plan and either resolve it
/// through `populate_cache_with_fresh_delivery` or call
/// [`FreshArchiveDelivery::cancel_and_drain`] before abandoning the plan.
/// Admitted cache misses reuse the Runner's bounded same-origin HTTP client.
/// Plans without an admitted miss do not initialize a client or load CA roots.
/// Select extracted files using the same source groups before archive admission;
/// selected hits never start an archive request. A prepared plan keeps its pins
/// and does not repeat the lookup during population.
pub async fn prepare_fresh_archive_delivery(
    plan: &mut StoragePlan,
    home: &HomePaths,
    admission: &FreshArchiveDeliveryAdmission,
    cancel: &CancellationToken,
    telemetry: &mut JobTelemetry,
    decoded: Option<&decoded::DecodedCache>,
) -> RunnerResult<FreshArchiveDelivery> {
    let archives = plan.cache_candidates();
    let ordinary_required = archives
        .iter()
        .any(|archive| archive.name.is_empty() || archive.version.is_empty());
    let mut groups = group_targets(collect_targets(archives));
    if let Some(cache) = decoded {
        prepare_decoded_storage(plan, &mut groups, cache, telemetry).await?;
    }
    let candidates = groups
        .iter()
        .map(|group| !group_has_decoded(group, plan))
        .collect::<Vec<_>>();
    let owner_cancel = cancel.child_token();
    let phase_records = FreshArchivePhaseRecords::default();
    let mut classification = JoinSet::new();
    classification.spawn(classify_fresh_archives(
        groups,
        candidates,
        home.clone(),
        admission.clone(),
        owner_cancel.clone(),
        ordinary_required,
        phase_records.clone(),
    ));
    Ok(FreshArchiveDelivery {
        cancel: owner_cancel,
        phase_records,
        slow_headers: 0,
        classification,
        groups: None,
        owned_keys: HashSet::new(),
        per_run_regular: Arc::new(AtomicUsize::new(0)),
        apply: Vec::new(),
        fetches: JoinSet::new(),
        publications: JoinSet::new(),
    })
}

async fn classify_fresh_archives(
    groups: Vec<CacheTargetGroup>,
    candidates: Vec<bool>,
    home: HomePaths,
    admission: FreshArchiveDeliveryAdmission,
    owner_cancel: CancellationToken,
    mut ordinary_required: bool,
    phase_records: FreshArchivePhaseRecords,
) -> FreshArchiveClassification {
    let started = Instant::now();
    let mut scan_summary = FreshDeliveryScanSummary::from_groups(
        groups
            .iter()
            .zip(&candidates)
            .filter_map(|(group, &selected)| selected.then_some(group)),
        FRESH_DELIVERY_SCAN_LIMIT,
    );
    let mut metrics = CacheProcessMetrics::default();
    let mut requests = FreshArchiveRequests {
        owned_keys: HashSet::new(),
        apply: Vec::new(),
        fetches: JoinSet::new(),
        phase_records,
        per_run_http: Arc::new(Semaphore::new(FRESH_DELIVERY_HTTP_PER_RUN_LIMIT)),
        per_run_regular: Arc::new(AtomicUsize::new(0)),
        small_admitted: 0,
    };
    let prepare = async {
        // Metadata hints do not pin bodies or locks. Preserve manifest order and
        // the original non-decoded prefix, including response-size admission.
        let inspections = futures_util::stream::iter(
            candidates
                .into_iter()
                .enumerate()
                .filter_map(|(index, selected)| selected.then_some(index))
                .enumerate(),
        )
        .map(|(position, index)| {
            let groups = &groups;
            let home = &home;
            async move {
                let group = groups.get(index).ok_or_else(|| {
                    RunnerError::Internal("invalid archive classification group".into())
                })?;
                if group
                    .archive_size
                    .is_some_and(|size| size == 0 || size > CACHE_MAX_SIZE)
                {
                    return Ok((position, index, false));
                }
                let target = &group.representative;
                let path = home
                    .storage_cache_dir(&target.name, &target.version)
                    .join("archive.tar.gz");
                let warm = match fs::metadata(&path).await {
                    Ok(metadata) => metadata.len() > 0 && metadata.len() <= CACHE_MAX_SIZE,
                    Err(error) if error.kind() == io::ErrorKind::NotFound => false,
                    Err(error) => {
                        return Err(RunnerError::Internal(format!(
                            "stat cached {}: {error}",
                            path.display()
                        )));
                    }
                };
                Ok((position, index, warm))
            }
        })
        .buffered(CONCURRENCY);
        tokio::pin!(inspections);
        let mut expanded_small = Vec::new();
        let mut expanded_regular = Vec::new();
        let mut small_per_run_reported = false;
        let mut regular_per_run_reported = false;
        while let Some(inspection) = inspections.next().await {
            if requests.per_run_regular.load(Ordering::Acquire) >= FRESH_DELIVERY_PER_RUN_LIMIT
                && requests.small_admitted >= FRESH_DELIVERY_SMALL_PER_RUN_LIMIT
            {
                if !regular_per_run_reported && !small_per_run_reported {
                    scan_summary.record_per_run(&mut metrics);
                }
                break;
            }
            let (position, index, warm) = inspection?;
            let suffix = position >= FRESH_DELIVERY_SCAN_LIMIT;
            if suffix && ordinary_required {
                return Ok(());
            }
            let group = groups.get(index).ok_or_else(|| {
                RunnerError::Internal("invalid archive classification group".into())
            })?;
            if group
                .archive_size
                .is_some_and(|size| size == 0 || size > CACHE_MAX_SIZE)
            {
                metrics.record(
                    STORAGE_CACHE_FRESH_DELIVERY_OVERSIZED,
                    Duration::ZERO,
                    true,
                    Some("known-size"),
                );
                ordinary_required = true;
                continue;
            }
            if warm {
                metrics.record(
                    STORAGE_CACHE_FRESH_DELIVERY_WARM,
                    Duration::ZERO,
                    true,
                    None,
                );
                continue;
            }
            let is_small = is_small_archive_hint(group.archive_size);
            if suffix {
                // Expanding only part of a run can serialize Host delivery and
                // Guest download. Collect a complete bounded suffix before any
                // new request. Unknown sizes retain ordinary Guest ownership.
                if group.archive_size.is_none() {
                    return Ok(());
                }
                if is_small {
                    if expanded_small.len() + requests.small_admitted
                        >= FRESH_DELIVERY_SMALL_PER_RUN_LIMIT
                    {
                        scan_summary.record_per_run(&mut metrics);
                        return Ok(());
                    }
                    expanded_small.push(index);
                } else {
                    if expanded_regular.len() + requests.per_run_regular.load(Ordering::Acquire)
                        >= FRESH_DELIVERY_PER_RUN_LIMIT
                    {
                        scan_summary.record_per_run(&mut metrics);
                        return Ok(());
                    }
                    expanded_regular.push(index);
                }
                continue;
            }
            if is_small {
                if requests.small_admitted >= FRESH_DELIVERY_SMALL_PER_RUN_LIMIT {
                    if !small_per_run_reported {
                        small_per_run_reported = true;
                        scan_summary.record_per_run(&mut metrics);
                    }
                    ordinary_required = true;
                    continue;
                }
            } else if requests.per_run_regular.load(Ordering::Acquire)
                >= FRESH_DELIVERY_PER_RUN_LIMIT
            {
                if !regular_per_run_reported {
                    regular_per_run_reported = true;
                    scan_summary.record_per_run(&mut metrics);
                }
                ordinary_required = true;
                continue;
            }
            let permit = if is_small {
                admission.try_reserve_small(1)
            } else {
                admission.try_reserve(1)
            };
            let permit = match permit {
                Ok(permit) => permit,
                Err(_) => {
                    scan_summary.record_runner_wide(&mut metrics);
                    ordinary_required = true;
                    continue;
                }
            };
            match claim_fresh_archive(group, &home, &mut metrics).await? {
                FreshArchiveClaim::Cold(writer) => {
                    if !permit.is_small && !try_claim_per_run_regular(&requests.per_run_regular, 1)
                    {
                        if !regular_per_run_reported {
                            regular_per_run_reported = true;
                            scan_summary.record_per_run(&mut metrics);
                        }
                        ordinary_required = true;
                        continue;
                    }
                    requests.start(
                        group,
                        writer,
                        permit,
                        &admission,
                        &owner_cancel,
                        &mut metrics,
                    )?;
                }
                FreshArchiveClaim::Warm => {}
                FreshArchiveClaim::Busy => ordinary_required = true,
            }
        }
        if ordinary_required || (expanded_small.is_empty() && expanded_regular.is_empty()) {
            return Ok(());
        }

        // This nonblocking reservation is all-or-none across simultaneous runs.
        // Keep it bounded by the remaining cumulative per-run allowances.
        let mut small_permits = if expanded_small.is_empty() {
            None
        } else {
            match admission.try_reserve_small(expanded_small.len() as u32) {
                Ok(permits) => Some(permits),
                Err(_) => {
                    scan_summary.record_runner_wide(&mut metrics);
                    return Ok(());
                }
            }
        };
        let mut regular_permits = if expanded_regular.is_empty() {
            None
        } else {
            match admission.try_reserve(expanded_regular.len() as u32) {
                Ok(permits) => Some(permits),
                Err(_) => {
                    scan_summary.record_runner_wide(&mut metrics);
                    return Ok(());
                }
            }
        };
        let mut claims = Vec::new();
        for index in expanded_small {
            let group = groups.get(index).ok_or_else(|| {
                RunnerError::Internal("invalid archive classification group".into())
            })?;
            let permit = small_permits
                .as_mut()
                .and_then(|permits| permits.split(1))
                .ok_or_else(|| {
                    RunnerError::Internal("incomplete expanded archive reservation".into())
                })?;
            match claim_fresh_archive(group, &home, &mut metrics).await? {
                FreshArchiveClaim::Cold(writer) => claims.push((group, writer, permit)),
                FreshArchiveClaim::Warm => {} // Drop the unused reservation immediately.
                FreshArchiveClaim::Busy => return Ok(()),
            }
        }
        for index in expanded_regular {
            let group = groups.get(index).ok_or_else(|| {
                RunnerError::Internal("invalid archive classification group".into())
            })?;
            let permit = regular_permits
                .as_mut()
                .and_then(|permits| permits.split(1))
                .ok_or_else(|| {
                    RunnerError::Internal("incomplete expanded archive reservation".into())
                })?;
            match claim_fresh_archive(group, &home, &mut metrics).await? {
                FreshArchiveClaim::Cold(writer) => claims.push((group, writer, permit)),
                FreshArchiveClaim::Warm => {} // Drop the unused reservation immediately.
                FreshArchiveClaim::Busy => return Ok(()),
            }
        }
        let regular_claims = claims
            .iter()
            .filter(|(_, _, permit)| !permit.is_small)
            .count();
        if regular_claims > 0
            && !try_claim_per_run_regular(&requests.per_run_regular, regular_claims)
        {
            scan_summary.record_per_run(&mut metrics);
            return Ok(());
        }
        // No GET has started for these claims. A busy writer or per-run cap
        // above releases all locks and permits, leaving the complete expanded
        // set on ordinary delivery.
        for (group, writer, permit) in claims {
            requests.start(
                group,
                writer,
                permit,
                &admission,
                &owner_cancel,
                &mut metrics,
            )?;
        }
        Ok(())
    };
    let result = tokio::select! {
        biased;
        () = owner_cancel.cancelled() => Err(RunnerError::Cancelled),
        result = prepare => result,
    };
    metrics.record(
        "storage_cache_fresh_delivery_classify",
        started.elapsed(),
        result.is_ok(),
        None,
    );
    FreshArchiveClassification {
        groups,
        owned_keys: requests.owned_keys,
        per_run_regular: requests.per_run_regular,
        apply: requests.apply,
        fetches: requests.fetches,
        metrics,
        summary: scan_summary,
        result,
    }
}

enum FreshArchiveClaim {
    Cold(nix::fcntl::Flock<std::fs::File>),
    Warm,
    Busy,
}

async fn claim_fresh_archive(
    group: &CacheTargetGroup,
    home: &HomePaths,
    metrics: &mut CacheProcessMetrics,
) -> RunnerResult<FreshArchiveClaim> {
    let target = &group.representative;
    let writer =
        match lock::try_acquire_or_busy(home.storage_lock(&target.name, &target.version)).await? {
            lock::TryLock::Acquired(writer) => writer,
            lock::TryLock::Busy => {
                metrics.record(
                    STORAGE_CACHE_FRESH_DELIVERY_LOCK_BUSY,
                    Duration::ZERO,
                    true,
                    None,
                );
                return Ok(FreshArchiveClaim::Busy);
            }
        };
    let cache_dir = home.storage_cache_dir(&target.name, &target.version);
    let archive_path = cache_dir.join("archive.tar.gz");
    // Unlocked observations are only hints. Revalidate under the writer before
    // assigning request ownership, preserving corrupt-entry cleanup and errors.
    match fs::metadata(&archive_path).await {
        Ok(metadata) if metadata.len() == 0 => evict_empty_cache(target, &cache_dir).await?,
        Ok(metadata) if metadata.len() <= CACHE_MAX_SIZE => {
            metrics.record(
                STORAGE_CACHE_FRESH_DELIVERY_WARM,
                Duration::ZERO,
                true,
                None,
            );
            return Ok(FreshArchiveClaim::Warm);
        }
        Ok(metadata) => evict_oversized_cache(target, &cache_dir, metadata.len()).await?,
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => {
            return Err(RunnerError::Internal(format!(
                "stat cached {}: {error}",
                archive_path.display()
            )));
        }
    }
    Ok(FreshArchiveClaim::Cold(writer))
}

fn try_claim_per_run_regular(counter: &AtomicUsize, count: usize) -> bool {
    counter
        .try_update(Ordering::AcqRel, Ordering::Acquire, |current| {
            current
                .checked_add(count)
                .filter(|next| *next <= FRESH_DELIVERY_PER_RUN_LIMIT)
        })
        .is_ok()
}

struct FreshArchiveRequests {
    owned_keys: HashSet<(String, String)>,
    apply: Vec<oneshot::Sender<()>>,
    fetches: JoinSet<FreshArchiveFetchTaskResult>,
    phase_records: FreshArchivePhaseRecords,
    per_run_http: Arc<Semaphore>,
    per_run_regular: Arc<AtomicUsize>,
    small_admitted: usize,
}

impl FreshArchiveRequests {
    fn start(
        &mut self,
        group: &CacheTargetGroup,
        writer: nix::fcntl::Flock<std::fs::File>,
        permit: FreshArchivePermit,
        admission: &FreshArchiveDeliveryAdmission,
        cancel: &CancellationToken,
        metrics: &mut CacheProcessMetrics,
    ) -> RunnerResult<()> {
        let target = &group.representative;
        let http = admission.client_for_archive(&target.archive_url)?;
        let archive_url = target.archive_url.clone();
        let representative = target.handle;
        let group = group.clone();
        let cancel = cancel.clone();
        let phase_records = self.phase_records.clone();
        let per_run_http = Arc::clone(&self.per_run_http);
        let per_run_regular = Arc::clone(&self.per_run_regular);
        let admission = admission.clone();
        let (apply_tx, apply_rx) = oneshot::channel();
        self.owned_keys.insert(group.key());
        self.apply.push(apply_tx);
        if permit.is_small {
            self.small_admitted += 1;
        }
        self.fetches.spawn(async move {
            let mut permit = permit;
            // Bound active HTTP requests per Run and Runner-wide, and release
            // those permits before apply_wait so subsequent waves can overlap
            // with sandbox boot.
            let fetch = async {
                let _per_run_http = tokio::select! {
                    biased;
                    () = cancel.cancelled() => {
                        return Err(FreshArchiveFetchError::permanent("cancelled"));
                    }
                    acquired = per_run_http.acquire_owned() => {
                        acquired.map_err(|_| FreshArchiveFetchError::permanent("cancelled"))?
                    }
                };
                let _runner_http = tokio::select! {
                    biased;
                    () = cancel.cancelled() => {
                        return Err(FreshArchiveFetchError::permanent("cancelled"));
                    }
                    acquired = Arc::clone(&admission.http_permits).acquire_owned() => {
                        acquired.map_err(|_| FreshArchiveFetchError::permanent("cancelled"))?
                    }
                };
                let spec = FreshArchiveFetchSpec {
                    http: &http,
                    archive_url: &archive_url,
                    expected_size: group.archive_size,
                    representative,
                    phase_records: &phase_records,
                    admission: &admission,
                    per_run_regular: &per_run_regular,
                };
                tokio::select! {
                    biased;
                    () = cancel.cancelled() => Err(FreshArchiveFetchError::permanent("cancelled")),
                    result = fetch_fresh_archive(&spec, &mut permit) => result,
                }
            }
            .await;
            let (bytes, size_source) = match fetch {
                Ok(download) => download,
                Err(error) => return FreshArchiveFetchTaskResult::Terminal { error },
            };
            let phase = FreshArchivePhaseGuard::new(
                &phase_records,
                STORAGE_CACHE_FRESH_DELIVERY_APPLY_WAIT,
            );
            let result = tokio::select! {
                biased;
                () = cancel.cancelled() => Err("cancelled"),
                ready = apply_rx => ready.map_err(|_| "cancelled"),
            };
            phase.finish(result);
            match result {
                Ok(()) => FreshArchiveFetchTaskResult::Downloaded(FreshArchiveDownloaded {
                    group,
                    bytes,
                    size_source,
                    writer,
                    permit,
                }),
                Err(reason) => FreshArchiveFetchTaskResult::Terminal {
                    error: FreshArchiveFetchError::permanent(reason),
                },
            }
        });
        metrics.record(
            STORAGE_CACHE_FRESH_DELIVERY_ADMITTED,
            Duration::ZERO,
            true,
            None,
        );
        Ok(())
    }
}

struct FreshArchiveFetchSpec<'a> {
    http: &'a Client,
    archive_url: &'a str,
    expected_size: Option<u64>,
    representative: ArchiveHandle,
    phase_records: &'a FreshArchivePhaseRecords,
    admission: &'a FreshArchiveDeliveryAdmission,
    per_run_regular: &'a AtomicUsize,
}

/// Retries remain within this owner, with the same URL, writer and permit.
/// Exhaustion is terminal; no second Guest download owner follows a failure.
async fn fetch_fresh_archive(
    spec: &FreshArchiveFetchSpec<'_>,
    permit: &mut FreshArchivePermit,
) -> Result<(Bytes, FreshArchiveSizeSource), FreshArchiveFetchError> {
    let mut budget = ObjectDownloadRetryBudget::default();
    let mut first_attempt = true;
    loop {
        let result = budget
            .run_attempt(fetch_fresh_archive_once(spec, permit, first_attempt))
            .await
            .map_err(|_| FreshArchiveFetchError::permanent("timeout"))?;
        match result {
            Ok(download) => return Ok(download),
            Err(error) => {
                let Some(retry) = budget.next_retry(error.retry_after) else {
                    return Err(error);
                };
                info!(
                    action = "storage_cache_fresh_delivery_retry",
                    r2_key = crate::r2_download::key_from_url(spec.archive_url).as_deref(),
                    attempt = retry.attempt(),
                    max_attempts = OBJECT_DOWNLOAD_MAX_ATTEMPTS,
                    reason = error.reason,
                    http_status = error.http_status,
                    retry_delay_ms = retry.delay().as_millis() as u64,
                    "retrying runner-owned archive download"
                );
                // The enclosing task's cancellation owns this wait and the
                // next request. Partial bodies never leave an attempt.
                retry
                    .wait()
                    .await
                    .map_err(|_| FreshArchiveFetchError::permanent("timeout"))?;
                first_attempt = false;
            }
        }
    }
}

async fn fetch_fresh_archive_once(
    spec: &FreshArchiveFetchSpec<'_>,
    permit: &mut FreshArchivePermit,
    first_attempt: bool,
) -> Result<(Bytes, FreshArchiveSizeSource), FreshArchiveFetchError> {
    let (phase, connection_attempt_observer) =
        FreshArchivePhaseGuard::new_headers(spec.phase_records);
    let connect_timeout = first_attempt.then_some(FRESH_DELIVERY_FIRST_CONNECT_TIMEOUT);
    let mut mismatch = None;
    let headers = connection_attempt_observer
        .scope(connect_timeout, async {
            let request = spec
                .http
                .get(spec.archive_url)
                .timeout(OBJECT_DOWNLOAD_TIMEOUT)
                .send();
            // Keep reqwest's whole-request timer through body consumption. Only
            // the first send gets a shorter absolute header deadline; retries
            // retain room for a valid slow response under the original budget.
            let response = if first_attempt {
                before_deadline(
                    tokio::time::Instant::now() + FRESH_DELIVERY_FIRST_HEADERS_TIMEOUT,
                    request,
                )
                .await
                .map_err(|_| FreshArchiveFetchError {
                    reason: "headers-timeout",
                    http_status: None,
                    retry_after: Some(Duration::ZERO),
                })?
            } else {
                request.await
            }
            .map_err(|error| FreshArchiveFetchError::from_reqwest("http", error))?;
            if response.status() != reqwest::StatusCode::OK {
                return Err(FreshArchiveFetchError::http_status(&response));
            }

            let response_size = response.content_length();
            let (exact_size, size_source) = match spec.expected_size {
                Some(expected) => {
                    if let Some(size) = response_size.filter(|size| *size != expected) {
                        mismatch = Some(ArchiveSizeMismatch::new(
                            expected,
                            size,
                            spec.representative,
                            response.headers(),
                        ));
                    }
                    // A logical version does not fix the compressed archive size.
                    // Use the response length when available and retain the stored
                    // size only for responses without a declared length.
                    (
                        response_size.unwrap_or(expected),
                        if mismatch.is_some() {
                            FreshArchiveSizeSource::Response
                        } else {
                            FreshArchiveSizeSource::Manifest
                        },
                    )
                }
                None => match response_size {
                    Some(0) => return Err(FreshArchiveFetchError::permanent("response-size-zero")),
                    Some(size) if size <= CACHE_MAX_SIZE => {
                        (size, FreshArchiveSizeSource::Response)
                    }
                    Some(_) => {
                        return Err(FreshArchiveFetchError::permanent("response-size-oversized"));
                    }
                    None => return Err(FreshArchiveFetchError::permanent("response-size-missing")),
                },
            };
            if exact_size == 0 {
                return Err(FreshArchiveFetchError::permanent(
                    if response_size.is_some() {
                        "response-size-zero"
                    } else {
                        "expected-size-zero"
                    },
                ));
            }
            if exact_size > CACHE_MAX_SIZE {
                return Err(FreshArchiveFetchError::permanent(
                    if response_size.is_some() {
                        "response-size-oversized"
                    } else {
                        "expected-size-oversized"
                    },
                ));
            }
            if permit.is_small && exact_size > FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES {
                if !try_claim_per_run_regular(spec.per_run_regular, 1) {
                    return Err(FreshArchiveFetchError::permanent("small-archive-oversized"));
                }
                match spec.admission.try_reserve(1) {
                    Ok(regular_permit) => *permit = regular_permit,
                    Err(_) => {
                        spec.per_run_regular.fetch_sub(1, Ordering::AcqRel);
                        return Err(FreshArchiveFetchError::permanent("small-archive-oversized"));
                    }
                }
            }
            Ok((response, response_size, exact_size, size_source))
        })
        .await;
    phase.finish_with_archive_size_mismatch(
        headers.as_ref().map(|_| ()).map_err(|error| error.reason),
        mismatch,
    );
    let (mut response, response_size, exact_size, size_source) = headers?;
    let permitted_max_bytes = if permit.is_small {
        FRESH_DELIVERY_SMALL_ARCHIVE_MAX_BYTES
    } else {
        CACHE_MAX_SIZE
    };

    let phase = FreshArchivePhaseGuard::new(spec.phase_records, STORAGE_CACHE_FRESH_DELIVERY_BODY);
    let body = async {
        let mut body = BoundedArchiveBody::new(
            initial_body_capacity(response_size, Some(exact_size), exact_size),
            exact_size,
        );
        while let Some(chunk) = response
            .chunk()
            .await
            .map_err(|error| FreshArchiveFetchError::from_reqwest("body", error))?
        {
            if let Some(observed_size) = body
                .append(&chunk)
                .map_err(|_| FreshArchiveFetchError::permanent("body-length-overflow"))?
            {
                return Err(FreshArchiveFetchError::permanent(
                    if observed_size > permitted_max_bytes {
                        "body-oversized"
                    } else {
                        "body-size-mismatch"
                    },
                ));
            }
        }
        if body
            .len()
            .map_err(|_| FreshArchiveFetchError::permanent("body-length-overflow"))?
            != exact_size
        {
            return Err(FreshArchiveFetchError::permanent("body-size-mismatch"));
        }
        Ok((body.into_bytes(), size_source))
    }
    .await;
    phase.finish(body.as_ref().map(|_| ()).map_err(|error| error.reason));
    body
}

fn cache_target_from_entry(
    handle: ArchiveHandle,
    archive_url: &str,
    name: &str,
    version: &str,
    archive_size: Option<u64>,
) -> Option<CacheTarget> {
    // Empty identity components collapse distinct entries into one cache slot.
    // Guest treats the literal "null" source as absent; neither it nor an
    // empty source may be replaced by cached content.
    if name.is_empty() || version.is_empty() || archive_url.is_empty() || archive_url == "null" {
        return None;
    }
    Some(CacheTarget {
        handle,
        name: name.to_string(),
        version: version.to_string(),
        archive_url: archive_url.to_string(),
        archive_size: archive_size.filter(|size| *size > 0),
    })
}

async fn process_group_background_fill(
    group: &CacheTargetGroup,
    http: &Client,
    home: &HomePaths,
) -> RunnerResult<BackgroundFillOutcome> {
    if group.archive_size.is_some_and(|size| size > CACHE_MAX_SIZE) {
        return Ok(BackgroundFillOutcome::Skipped);
    }
    let target = &group.representative;
    process_one_background_fill(target, group.archive_size, http, home).await
}

struct CommittedMemoryArchiveOutcome {
    outcome: BackgroundFillOutcome,
    archive_present: bool,
}

async fn warm_committed_memory_archive(
    group: &CacheTargetGroup,
    http: &Client,
    home: &HomePaths,
) -> RunnerResult<CommittedMemoryArchiveOutcome> {
    let target = &group.representative;
    let cache_dir = home.storage_cache_dir(&target.name, &target.version);
    let archive_path = cache_dir.join("archive.tar.gz");
    if fs::try_exists(&archive_path).await? {
        return Ok(CommittedMemoryArchiveOutcome {
            outcome: BackgroundFillOutcome::Skipped,
            archive_present: true,
        });
    }

    // An imminent successor keeps its normal foreground admission while the
    // optional HTTP download runs. Acquire a writer only for publication.
    let bytes = match fetch_cache_target(target, group.archive_size, http).await? {
        CacheFetchOutcome::Downloaded(bytes) => bytes,
        CacheFetchOutcome::Unavailable => {
            return Ok(CommittedMemoryArchiveOutcome {
                outcome: BackgroundFillOutcome::Unavailable,
                archive_present: false,
            });
        }
        CacheFetchOutcome::Skipped => {
            return Ok(CommittedMemoryArchiveOutcome {
                outcome: BackgroundFillOutcome::Skipped,
                archive_present: false,
            });
        }
    };
    let lock_path = home.storage_lock(&target.name, &target.version);
    let _writer = match lock::try_acquire_or_busy(lock_path).await? {
        lock::TryLock::Acquired(lock) => lock,
        lock::TryLock::Busy => {
            return Ok(CommittedMemoryArchiveOutcome {
                outcome: BackgroundFillOutcome::Busy,
                // A foreground writer may have published during the download.
                archive_present: fs::try_exists(&archive_path).await?,
            });
        }
    };
    if fs::try_exists(&archive_path).await? {
        return Ok(CommittedMemoryArchiveOutcome {
            outcome: BackgroundFillOutcome::Skipped,
            archive_present: true,
        });
    }
    write_to_cache(&cache_dir, &bytes).await?;
    Ok(CommittedMemoryArchiveOutcome {
        outcome: BackgroundFillOutcome::Filled {
            size: bytes.len() as u64,
        },
        archive_present: true,
    })
}

async fn process_group_hit_or_passthrough(
    group: &CacheTargetGroup,
    home: &HomePaths,
    metrics: &mut CacheProcessMetrics,
) -> RunnerResult<ProcessedGroup> {
    let target = &group.representative;
    let ProcessedTarget {
        outcome,
        stage_write,
    } = process_one_hit_or_passthrough(target, home, metrics).await?;

    Ok(ProcessedGroup {
        outcome,
        stage_write,
    })
}

enum BackgroundFillCacheProbe {
    AlreadyCached { size: u64 },
    Busy,
    NeedsExclusiveFill,
}

fn valid_cached_archive_size(
    metadata: io::Result<std::fs::Metadata>,
    archive_path: &Path,
) -> RunnerResult<Option<u64>> {
    match metadata {
        Ok(metadata) if (1..=CACHE_MAX_SIZE).contains(&metadata.len()) => Ok(Some(metadata.len())),
        Ok(_) => Ok(None),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(RunnerError::Internal(format!(
            "stat cached {}: {e}",
            archive_path.display()
        ))),
    }
}

async fn probe_background_fill_cached_archive(
    archive_path: &Path,
    lock_path: &Path,
    cache_dir: &Path,
) -> RunnerResult<BackgroundFillCacheProbe> {
    let archive_path = archive_path.to_path_buf();
    let lock_path = lock_path.to_path_buf();
    let cache_dir = cache_dir.to_path_buf();
    tokio::task::spawn_blocking(move || {
        // Avoid acquiring any lock before cold misses or invalid entries that
        // must escalate to the exclusive writer path.
        if valid_cached_archive_size(std::fs::metadata(&archive_path), &archive_path)?.is_none() {
            return Ok(BackgroundFillCacheProbe::NeedsExclusiveFill);
        }

        // Pin an already-cached archive under a shared lock so concurrent
        // foreground readers do not downgrade to LockBusyPassthrough. Recreate
        // an orphan-removed lock file under a shared lock so subsequent decoded
        // warming can pin the same archive.
        let reader = match lock::try_acquire_existing_shared_or_missing_blocking(&lock_path)? {
            lock::ExistingTryLock::Acquired(reader) => reader,
            lock::ExistingTryLock::Busy => return Ok(BackgroundFillCacheProbe::Busy),
            lock::ExistingTryLock::Missing => {
                match lock::try_acquire_shared_or_busy_blocking(&lock_path)? {
                    lock::TryLock::Acquired(reader) => reader,
                    lock::TryLock::Busy => return Ok(BackgroundFillCacheProbe::Busy),
                }
            }
        };

        let result =
            match valid_cached_archive_size(std::fs::metadata(&archive_path), &archive_path)? {
                Some(size) => {
                    touch_mtime(&cache_dir);
                    BackgroundFillCacheProbe::AlreadyCached { size }
                }
                None => BackgroundFillCacheProbe::NeedsExclusiveFill,
            };
        drop(reader);
        Ok(result)
    })
    .await
    .map_err(|error| RunnerError::Internal(format!("background fill cache probe task: {error}")))?
}

async fn process_one_background_fill(
    target: &CacheTarget,
    archive_size: Option<u64>,
    http: &Client,
    home: &HomePaths,
) -> RunnerResult<BackgroundFillOutcome> {
    let lock_path = home.storage_lock(&target.name, &target.version);
    let cache_dir = home.storage_cache_dir(&target.name, &target.version);
    let archive_path = cache_dir.join("archive.tar.gz");

    match probe_background_fill_cached_archive(&archive_path, &lock_path, &cache_dir).await? {
        BackgroundFillCacheProbe::AlreadyCached { size } => {
            return Ok(BackgroundFillOutcome::AlreadyCached { size });
        }
        BackgroundFillCacheProbe::Busy => return Ok(BackgroundFillOutcome::Busy),
        BackgroundFillCacheProbe::NeedsExclusiveFill => {}
    }

    let writer = match lock::try_acquire_or_busy(lock_path).await? {
        lock::TryLock::Acquired(lock) => lock,
        lock::TryLock::Busy => return Ok(BackgroundFillOutcome::Busy),
    };

    match fs::metadata(&archive_path).await {
        Ok(metadata) if metadata.len() == 0 => {
            evict_empty_cache(target, &cache_dir).await?;
        }
        Ok(metadata) if metadata.len() <= CACHE_MAX_SIZE => {
            let size = metadata.len();
            touch_mtime(&cache_dir);
            drop(writer);
            return Ok(BackgroundFillOutcome::AlreadyCached { size });
        }
        Ok(metadata) => {
            evict_oversized_cache(target, &cache_dir, metadata.len()).await?;
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => {
            return Err(RunnerError::Internal(format!(
                "stat cached {}: {e}",
                archive_path.display()
            )));
        }
    }

    let outcome = match fetch_cache_target(target, archive_size, http).await? {
        CacheFetchOutcome::Downloaded(bytes) => {
            let size = bytes.len() as u64;
            write_to_cache(&cache_dir, &bytes).await?;
            BackgroundFillOutcome::Filled { size }
        }
        CacheFetchOutcome::Unavailable => BackgroundFillOutcome::Unavailable,
        CacheFetchOutcome::Skipped => BackgroundFillOutcome::Skipped,
    };
    drop(writer);
    Ok(outcome)
}

async fn fetch_cache_target(
    target: &CacheTarget,
    archive_size: Option<u64>,
    http: &Client,
) -> RunnerResult<CacheFetchOutcome> {
    let Some(size) = archive_size else {
        return Ok(CacheFetchOutcome::Skipped);
    };

    let body = download_tarball(http, &target.archive_url, Some(size), CACHE_MAX_SIZE).await;
    let bytes = match body {
        Ok(body) => body,
        Err(e) => {
            let reason = e.to_string();
            match e {
                CacheDownloadError::Http(_) => {
                    warn!(
                        name = %target.name,
                        version = %target.version,
                        error = %reason,
                        "storage_cache: full download failed, passthrough"
                    );
                    return Ok(CacheFetchOutcome::Unavailable);
                }
                CacheDownloadError::Internal(e) => return Err(e),
            }
        }
    };
    let bytes = match bytes {
        DownloadBody::Complete(bytes) => bytes,
        DownloadBody::Empty => {
            warn!(
                name = %target.name,
                version = %target.version,
                "storage_cache: full download returned empty archive, passthrough"
            );
            return Ok(CacheFetchOutcome::Unavailable);
        }
        DownloadBody::OverSize { observed_size } => {
            warn!(
                name = %target.name,
                version = %target.version,
                expected_size = size,
                observed_size,
                limit = CACHE_MAX_SIZE,
                "storage_cache: full download exceeded expected size limit, failing closed"
            );
            return Err(RunnerError::Internal(format!(
                "storage cache download size mismatch for {}@{}: expected {size} bytes within {CACHE_MAX_SIZE} byte limit, but full GET reached {observed_size} bytes",
                target.name, target.version
            )));
        }
    };
    let observed_size = u64::try_from(bytes.len())
        .map_err(|_| RunnerError::Internal("downloaded archive length overflow".to_string()))?;
    if observed_size != size {
        warn!(
            name = %target.name,
            version = %target.version,
            expected_size = size,
            observed_size,
            "storage_cache: full download size differed from expectation, passthrough"
        );
        return Ok(CacheFetchOutcome::Unavailable);
    }

    Ok(CacheFetchOutcome::Downloaded(bytes))
}

async fn process_one_hit_or_passthrough(
    target: &CacheTarget,
    home: &HomePaths,
    metrics: &mut CacheProcessMetrics,
) -> RunnerResult<ProcessedTarget> {
    let lock_path = home.storage_lock(&target.name, &target.version);
    let cache_dir = home.storage_cache_dir(&target.name, &target.version);
    let archive_path = cache_dir.join("archive.tar.gz");
    let LockedArchiveRead {
        archive,
        reader,
        payload_elapsed,
    } = match probe_cached_archive(&archive_path, &lock_path, metrics).await? {
        CachedArchiveProbe::Read(read) => read,
        CachedArchiveProbe::Busy => {
            return Ok(ProcessedTarget {
                outcome: TargetOutcome::LockBusyPassthrough,
                stage_write: None,
            });
        }
        CachedArchiveProbe::MissingLock { archive_may_exist } => {
            if !archive_may_exist || !cached_archive_exists(&archive_path).await? {
                return Ok(ProcessedTarget {
                    outcome: TargetOutcome::MissPassthrough { reason: "missing" },
                    stage_write: None,
                });
            }

            let started_at = Instant::now();
            let reader_result = lock::try_acquire_shared_or_busy(lock_path.clone()).await;
            let success = reader_result.is_ok();
            metrics.record(
                STORAGE_CACHE_LOCK_WAIT,
                started_at.elapsed(),
                success,
                (!success).then_some(STORAGE_CACHE_LOCK_WAIT_FAILED),
            );
            match reader_result? {
                lock::TryLock::Acquired(reader) => read_cache_entry(&archive_path, reader).await?,
                lock::TryLock::Busy => {
                    return Ok(ProcessedTarget {
                        outcome: TargetOutcome::LockBusyPassthrough,
                        stage_write: None,
                    });
                }
            }
        }
    };
    match archive? {
        CachedArchive::Hit(bytes) => {
            metrics.record(STORAGE_CACHE_HIT_READ, payload_elapsed, true, None);
            // Refresh an observed hit before releasing its reader, just as
            // before. Dropping a cancelled observer does not refresh age.
            touch_mtime(&cache_dir);
            let guest_path = guest_archive_path(&target.name, &target.version);
            drop(reader);
            Ok(ProcessedTarget {
                outcome: TargetOutcome::Hit,
                stage_write: Some(GuestStageWrite { guest_path, bytes }),
            })
        }
        CachedArchive::Missing => {
            drop(reader);
            remove_storage_lock_after_missing_cache(&lock_path, &archive_path).await;
            Ok(ProcessedTarget {
                outcome: TargetOutcome::MissPassthrough { reason: "missing" },
                stage_write: None,
            })
        }
        CachedArchive::Empty => Ok(ProcessedTarget {
            outcome: TargetOutcome::MissPassthrough { reason: "empty" },
            stage_write: None,
        }),
        CachedArchive::OverSize { observed_size } => {
            let _ = observed_size;
            Ok(ProcessedTarget {
                outcome: TargetOutcome::MissPassthrough {
                    reason: "over-size",
                },
                stage_write: None,
            })
        }
    }
}

async fn remove_storage_lock_after_missing_cache(lock_path: &Path, archive_path: &Path) {
    let lock = match lock::try_acquire_existing_or_missing(lock_path.to_path_buf()).await {
        Ok(lock::ExistingTryLock::Acquired(lock)) => lock,
        Ok(lock::ExistingTryLock::Busy | lock::ExistingTryLock::Missing) => return,
        Err(_) => return,
    };

    let lock_path = lock_path.to_path_buf();
    let archive_path = archive_path.to_path_buf();
    // Accepted physical cleanup owns the flock even if population is aborted.
    // Recheck the archive and pathname inside that owner before unlinking.
    let result = tokio::task::spawn_blocking(move || {
        match std::fs::metadata(&archive_path) {
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Ok(_) | Err(_) => return,
        }
        if !matches!(lock::lock_matches_path(&lock, &lock_path), Ok(true)) {
            return;
        }
        let _ = std::fs::remove_file(&lock_path);
    })
    .await;

    if let Err(error) = result {
        std::panic::resume_unwind(error.into_panic());
    }
}

struct LockedArchiveRead {
    archive: RunnerResult<CachedArchive>,
    reader: nix::fcntl::Flock<std::fs::File>,
    payload_elapsed: Duration,
}

enum CachedArchiveProbe {
    Read(LockedArchiveRead),
    Busy,
    MissingLock { archive_may_exist: bool },
}

async fn probe_cached_archive(
    archive_path: &Path,
    lock_path: &Path,
    metrics: &mut CacheProcessMetrics,
) -> RunnerResult<CachedArchiveProbe> {
    let started_at = Instant::now();
    let archive_path = archive_path.to_path_buf();
    let lock_path = lock_path.to_path_buf();
    let (probe, lock_elapsed) = tokio::task::spawn_blocking(move || {
        let stat_started = Instant::now();
        let metadata = std::fs::metadata(&archive_path);
        let stat_elapsed = stat_started.elapsed();
        let archive_may_exist = cached_archive_presence(metadata, &archive_path)?;
        let reader_result = lock::try_acquire_existing_shared_or_missing_blocking(&lock_path);
        let lock_elapsed = started_at.elapsed().saturating_sub(stat_elapsed);
        let probe = reader_result.map(|result| match result {
            lock::ExistingTryLock::Acquired(reader) => {
                // Read in the same blocking task to avoid queuing while holding
                // the validated shared reader. The task owns it until the read ends.
                let read_started = Instant::now();
                let (archive, stat_elapsed) = read_cache_entry_with_stat(&archive_path);
                CachedArchiveProbe::Read(LockedArchiveRead {
                    archive,
                    reader,
                    payload_elapsed: read_started.elapsed().saturating_sub(stat_elapsed),
                })
            }
            lock::ExistingTryLock::Busy => CachedArchiveProbe::Busy,
            lock::ExistingTryLock::Missing => CachedArchiveProbe::MissingLock { archive_may_exist },
        });
        Ok::<_, RunnerError>((probe, lock_elapsed))
    })
    .await
    .map_err(|error| RunnerError::Internal(format!("cached archive probe task: {error}")))??;
    let success = probe.is_ok();
    metrics.record(
        STORAGE_CACHE_LOCK_WAIT,
        lock_elapsed,
        success,
        (!success).then_some(STORAGE_CACHE_LOCK_WAIT_FAILED),
    );
    Ok(probe?)
}

async fn cached_archive_exists(archive_path: &Path) -> RunnerResult<bool> {
    cached_archive_presence(fs::metadata(archive_path).await, archive_path)
}

fn cached_archive_presence(
    metadata: io::Result<std::fs::Metadata>,
    archive_path: &Path,
) -> RunnerResult<bool> {
    match metadata {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(RunnerError::Internal(format!(
            "stat cached {}: {e}",
            archive_path.display()
        ))),
    }
}

async fn read_cache_entry(
    archive_path: &Path,
    reader: nix::fcntl::Flock<std::fs::File>,
) -> RunnerResult<LockedArchiveRead> {
    let started_at = Instant::now();
    let path = archive_path.to_path_buf();
    // Keep the recreated reader for the metadata check and the read it admits.
    let (archive, reader, stat_elapsed) = tokio::task::spawn_blocking(move || {
        let (archive, stat_elapsed) = read_cache_entry_with_stat(&path);
        (archive, reader, stat_elapsed)
    })
    .await
    .map_err(|error| RunnerError::Internal(format!("cached archive read task: {error}")))?;
    Ok(LockedArchiveRead {
        archive,
        reader,
        payload_elapsed: started_at.elapsed().saturating_sub(stat_elapsed),
    })
}

fn read_cache_entry_with_stat(archive_path: &Path) -> (RunnerResult<CachedArchive>, Duration) {
    let started_at = Instant::now();
    let metadata = std::fs::metadata(archive_path);
    let stat_elapsed = started_at.elapsed();
    (read_cache_entry_body(archive_path, metadata), stat_elapsed)
}

fn read_cache_entry_body(
    archive_path: &Path,
    metadata: io::Result<std::fs::Metadata>,
) -> RunnerResult<CachedArchive> {
    let size = match metadata {
        Ok(metadata) => metadata.len(),
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(CachedArchive::Missing),
        Err(error) => {
            return Err(RunnerError::Internal(format!(
                "stat cached {}: {error}",
                archive_path.display()
            )));
        }
    };
    if size == 0 {
        return Ok(CachedArchive::Empty);
    }
    if size > CACHE_MAX_SIZE {
        return Ok(CachedArchive::OverSize {
            observed_size: size,
        });
    }
    Ok(
        match read_cached_archive(archive_path, Some(size), CACHE_MAX_SIZE)? {
            DownloadBody::Complete(bytes) => CachedArchive::Hit(bytes),
            DownloadBody::Empty => CachedArchive::Empty,
            DownloadBody::OverSize { observed_size } => CachedArchive::OverSize { observed_size },
        },
    )
}

#[derive(Debug)]
enum CacheHttpError {
    Status {
        phase: &'static str,
        status: reqwest::StatusCode,
    },
    Transport {
        phase: &'static str,
        detail: String,
    },
}

impl CacheHttpError {
    fn status(phase: &'static str, status: reqwest::StatusCode) -> Self {
        Self::Status { phase, status }
    }

    fn from_reqwest(phase: &'static str, error: reqwest::Error) -> Self {
        if let Some(status) = error.status() {
            return Self::status(phase, status);
        }
        Self::Transport {
            phase,
            detail: reqwest_error(error),
        }
    }
}

impl fmt::Display for CacheHttpError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Status { phase, status } => write!(f, "{phase}: HTTP status {status}"),
            Self::Transport { phase, detail, .. } => write!(f, "{phase}: {detail}"),
        }
    }
}

#[derive(Debug)]
enum CacheDownloadError {
    Http(CacheHttpError),
    Internal(RunnerError),
}

impl From<CacheHttpError> for CacheDownloadError {
    fn from(error: CacheHttpError) -> Self {
        Self::Http(error)
    }
}

impl From<RunnerError> for CacheDownloadError {
    fn from(error: RunnerError) -> Self {
        Self::Internal(error)
    }
}

impl fmt::Display for CacheDownloadError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Http(error) => write!(f, "{error}"),
            Self::Internal(error) => write!(f, "{error}"),
        }
    }
}

fn reqwest_error(e: reqwest::Error) -> String {
    e.without_url().to_string()
}

async fn download_tarball(
    http: &Client,
    url: &str,
    expected_size: Option<u64>,
    max_size: u64,
) -> Result<DownloadBody, CacheDownloadError> {
    let mut resp = http
        .get(url)
        .timeout(OBJECT_DOWNLOAD_TIMEOUT)
        .send()
        .await
        .map_err(|e| CacheHttpError::from_reqwest("GET", e))?;
    let status = resp.status();
    if !status.is_success() {
        return Err(CacheHttpError::status("GET", status).into());
    }

    let content_length = resp.content_length();
    if let Some(content_length) = content_length
        && content_length > max_size
    {
        return Ok(DownloadBody::OverSize {
            observed_size: content_length,
        });
    }

    let mut body = BoundedArchiveBody::new(
        initial_body_capacity(content_length, expected_size, max_size),
        max_size,
    );

    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|e| CacheHttpError::from_reqwest("read body", e))?
    {
        if let Some(observed_size) = body.append(&chunk)? {
            return Ok(DownloadBody::OverSize { observed_size });
        }
    }

    let bytes = body.into_bytes();
    if bytes.is_empty() {
        return Ok(DownloadBody::Empty);
    }

    Ok(DownloadBody::Complete(bytes))
}

fn read_cached_archive(
    path: &Path,
    expected_size: Option<u64>,
    max_size: u64,
) -> RunnerResult<DownloadBody> {
    use std::io::Read as _;
    let mut file = std::fs::File::open(path)
        .map_err(|e| RunnerError::Internal(format!("open cached {}: {e}", path.display())))?;
    let capacity = initial_body_capacity(None, expected_size, max_size);
    let read_error = |e| RunnerError::Internal(format!("read cached {}: {e}", path.display()));
    let mut bytes = Vec::with_capacity(capacity);
    let read = (&mut file)
        .take(max_size)
        .read_to_end(&mut bytes)
        .map_err(read_error)?;
    let observed_size = u64::try_from(read)
        .map_err(|_| RunnerError::Internal("body length overflow".to_string()))?;
    // Check for growth beyond the limit without growing the retained buffer.
    if observed_size == max_size {
        match file.read_exact(&mut [0]) {
            Ok(()) => {
                return Ok(DownloadBody::OverSize {
                    observed_size: observed_size.saturating_add(1),
                });
            }
            Err(error) if error.kind() == io::ErrorKind::UnexpectedEof => {}
            Err(error) => return Err(read_error(error)),
        }
    }
    let bytes = Bytes::from(bytes);
    if bytes.is_empty() {
        return Ok(DownloadBody::Empty);
    }
    Ok(DownloadBody::Complete(bytes))
}

fn initial_body_capacity(
    primary_size: Option<u64>,
    fallback_size: Option<u64>,
    max_size: u64,
) -> usize {
    let capacity = primary_size
        .filter(|size| *size <= max_size)
        .or_else(|| fallback_size.filter(|size| *size <= max_size))
        .unwrap_or_else(|| max_size.min(BODY_BUFFER_FALLBACK_CAPACITY as u64));
    usize::try_from(capacity).unwrap_or(BODY_BUFFER_FALLBACK_CAPACITY)
}

/// Owns the retained bytes and their append limit without a separate byte count.
struct BoundedArchiveBody {
    bytes: Vec<u8>,
    max_size: u64,
}

impl BoundedArchiveBody {
    fn new(capacity: usize, max_size: u64) -> Self {
        Self {
            bytes: Vec::with_capacity(capacity),
            max_size,
        }
    }

    fn len(&self) -> RunnerResult<u64> {
        u64::try_from(self.bytes.len())
            .map_err(|_| RunnerError::Internal("body length overflow".to_string()))
    }

    fn append(&mut self, chunk: &[u8]) -> RunnerResult<Option<u64>> {
        let chunk_len = u64::try_from(chunk.len())
            .map_err(|_| RunnerError::Internal("body chunk length overflow".to_string()))?;
        let Some(observed_size) = self.len()?.checked_add(chunk_len) else {
            return Ok(Some(u64::MAX));
        };
        if observed_size > self.max_size {
            return Ok(Some(observed_size));
        }
        self.bytes.extend_from_slice(chunk);
        Ok(None)
    }

    fn into_bytes(self) -> Bytes {
        Bytes::from(self.bytes)
    }
}

async fn evict_oversized_cache(
    target: &CacheTarget,
    cache_dir: &Path,
    observed_size: u64,
) -> RunnerResult<()> {
    warn!(
        name = %target.name,
        version = %target.version,
        size = observed_size,
        limit = CACHE_MAX_SIZE,
        "storage_cache: cached archive exceeds size limit, evicting"
    );
    if let Err(e) = fs::remove_dir_all(cache_dir).await
        && e.kind() != io::ErrorKind::NotFound
    {
        return Err(RunnerError::Internal(format!(
            "remove oversized cache {}: {e}",
            cache_dir.display()
        )));
    }
    Ok(())
}

async fn evict_empty_cache(target: &CacheTarget, cache_dir: &Path) -> RunnerResult<()> {
    warn!(
        name = %target.name,
        version = %target.version,
        "storage_cache: cached archive is empty, evicting"
    );
    if let Err(e) = fs::remove_dir_all(cache_dir).await
        && e.kind() != io::ErrorKind::NotFound
    {
        return Err(RunnerError::Internal(format!(
            "remove empty cache {}: {e}",
            cache_dir.display()
        )));
    }
    Ok(())
}

enum CachePublication {
    Renamed,
    ExistingArchive,
}

async fn write_to_cache(cache_dir: &Path, bytes: &[u8]) -> RunnerResult<()> {
    let staging = staging_dir(cache_dir);

    // Best-effort cleanup of stale staging from a prior crashed run.
    let _ = fs::remove_dir_all(&staging).await;
    fs::create_dir_all(&staging)
        .await
        .map_err(|e| RunnerError::Internal(format!("create staging {}: {e}", staging.display())))?;

    let publication: RunnerResult<CachePublication> = async {
        let archive_staging = staging.join("archive.tar.gz");
        fs::write(&archive_staging, bytes).await.map_err(|e| {
            RunnerError::Internal(format!("write {}: {e}", archive_staging.display()))
        })?;

        // fsync before publishing so a crash cannot expose a torn archive.
        // Retire the handle before any failed-attempt cleanup.
        {
            let archive = fs::File::open(&archive_staging).await.map_err(|e| {
                RunnerError::Internal(format!("open for fsync {}: {e}", archive_staging.display()))
            })?;
            archive.sync_all().await.map_err(|e| {
                RunnerError::Internal(format!("fsync {}: {e}", archive_staging.display()))
            })?;
        }

        // Ensure the `<name>/` parent exists so the rename below has a target.
        if let Some(parent) = cache_dir.parent() {
            fs::create_dir_all(parent).await.map_err(|e| {
                RunnerError::Internal(format!("create cache parent {}: {e}", parent.display()))
            })?;
        }

        if let Err(e) = fs::rename(&staging, cache_dir).await {
            // A sibling runner may have populated the final dir while we were
            // staging. Only accept a collision when the final artifact exists;
            // other errors (EXDEV, ENOSPC, EACCES, ...) must still propagate.
            if is_rename_collision(&e)
                && fs::metadata(cache_dir.join("archive.tar.gz")).await.is_ok()
            {
                return Ok(CachePublication::ExistingArchive);
            }
            return Err(RunnerError::Internal(format!(
                "rename {} -> {}: {e}",
                staging.display(),
                cache_dir.display()
            )));
        }
        Ok(CachePublication::Renamed)
    }
    .await;

    let result = match publication {
        // Rename consumed staging; its old path may already belong to a new attempt.
        Ok(CachePublication::Renamed) => return Ok(()),
        Ok(CachePublication::ExistingArchive) => Ok(()),
        Err(error) => Err(error),
    };
    // Retire failed or superseded staging without replacing the original result.
    let _ = fs::remove_dir_all(&staging).await;
    result
}

/// Whether a `fs::rename` error plausibly means "target already exists or is
/// non-empty" — the race branch where a sibling runner beat us to it.
fn is_rename_collision(e: &io::Error) -> bool {
    matches!(
        e.kind(),
        io::ErrorKind::AlreadyExists | io::ErrorKind::DirectoryNotEmpty
    )
}

/// `<dir>` -> `<dir>.tmp` sibling with the same parent (so rename is atomic).
fn staging_dir(final_dir: &Path) -> PathBuf {
    let mut name = final_dir
        .file_name()
        .map(|n| n.to_os_string())
        .unwrap_or_default();
    name.push(".tmp");
    final_dir.with_file_name(name)
}

fn apply_group_outcome(
    plan: &mut StoragePlan,
    group: &CacheTargetGroup,
    outcome: &TargetOutcome,
    telemetry: &mut JobTelemetry,
) {
    for target in group.targets() {
        if plan.has_decoded(target.handle) {
            apply_outcome(plan, target, &TargetOutcome::Decoded, telemetry);
        } else {
            apply_outcome(plan, target, outcome, telemetry);
        }
    }
}

fn apply_outcome(
    plan: &mut StoragePlan,
    target: &CacheTarget,
    outcome: &TargetOutcome,
    telemetry: &mut JobTelemetry,
) {
    let artifact = target.handle.is_artifact();
    match outcome {
        TargetOutcome::Decoded => {
            telemetry.record("storage_cache_decoded", Duration::ZERO, true, None);
            if artifact {
                telemetry.record(STORAGE_CACHE_ARTIFACT_DECODED, Duration::ZERO, true, None);
            }
        }
        TargetOutcome::Hit => {
            rewrite_url(plan, target);
            telemetry.record("storage_cache_hit", Duration::ZERO, true, None);
            if artifact {
                telemetry.record(
                    STORAGE_CACHE_ARTIFACT_ARCHIVE_HIT,
                    Duration::ZERO,
                    true,
                    None,
                );
            }
        }
        TargetOutcome::MissPassthrough { reason } => {
            telemetry.record(
                STORAGE_CACHE_MISS_PASSTHROUGH,
                Duration::ZERO,
                true,
                Some(reason),
            );
            if artifact {
                telemetry.record(
                    STORAGE_CACHE_ARTIFACT_MISS_PASSTHROUGH,
                    Duration::ZERO,
                    true,
                    Some(reason),
                );
            }
        }
        TargetOutcome::LockBusyPassthrough => {
            telemetry.record(
                STORAGE_CACHE_LOCK_BUSY_PASSTHROUGH,
                Duration::ZERO,
                true,
                None,
            );
            if artifact {
                telemetry.record(
                    STORAGE_CACHE_ARTIFACT_LOCK_BUSY_PASSTHROUGH,
                    Duration::ZERO,
                    true,
                    None,
                );
            }
        }
    }
}

#[derive(Default)]
struct PassthroughSummary {
    hit_targets: usize,
    miss_targets: usize,
    lock_busy_targets: usize,
}

fn record_passthrough_summary(
    outcomes: &[(CacheTargetGroup, TargetOutcome)],
    plan: &StoragePlan,
    telemetry: &mut JobTelemetry,
) {
    let mut summary = PassthroughSummary::default();
    for (group, outcome) in outcomes {
        for target in group.targets() {
            if plan.has_decoded(target.handle) {
                add_passthrough_summary(&mut summary, &TargetOutcome::Decoded, 1);
            } else {
                add_passthrough_summary(&mut summary, outcome, 1);
            }
        }
    }

    telemetry.record(
        passthrough_hit_count_action(summary.hit_targets),
        Duration::ZERO,
        true,
        None,
    );
    telemetry.record(
        passthrough_miss_count_action(summary.miss_targets),
        Duration::ZERO,
        true,
        None,
    );
    telemetry.record(
        passthrough_lock_busy_count_action(summary.lock_busy_targets),
        Duration::ZERO,
        true,
        None,
    );
}

fn add_passthrough_summary(
    summary: &mut PassthroughSummary,
    outcome: &TargetOutcome,
    target_count: usize,
) {
    match outcome {
        TargetOutcome::Hit | TargetOutcome::Decoded => summary.hit_targets += target_count,
        TargetOutcome::MissPassthrough { .. } => summary.miss_targets += target_count,
        TargetOutcome::LockBusyPassthrough => summary.lock_busy_targets += target_count,
    }
}

fn passthrough_hit_count_action(count: usize) -> &'static str {
    storage_count_label!(count, "storage_cache_passthrough_hit_count_")
}

fn passthrough_miss_count_action(count: usize) -> &'static str {
    storage_count_label!(count, "storage_cache_passthrough_miss_count_")
}

fn passthrough_lock_busy_count_action(count: usize) -> &'static str {
    storage_count_label!(count, "storage_cache_passthrough_lock_busy_count_")
}

fn background_fill_deferred_count_action(count: usize) -> &'static str {
    storage_count_label!(count, "storage_cache_background_fill_deferred_count_")
}

fn count_bucket_outcome(count: usize) -> &'static str {
    storage_count_label!(count, "")
}

/// Resolve a planned archive to the guest `file://` stage path.
///
/// Verifies the planned entry still has the expected `(name, version, source)`
/// before mutating — content-addressed safety against
/// any future parallel mutation at this pipeline stage. A mismatch is not
/// a hard error (the caller made the right conservative choice) but is
/// logged so a regression that breaks the invariant is visible.
fn rewrite_url(plan: &mut StoragePlan, target: &CacheTarget) {
    let new_url = format!(
        "file://{}",
        guest_archive_path(&target.name, &target.version)
    );
    let applied = plan.stage_archive(
        target.handle,
        &target.name,
        &target.version,
        &target.archive_url,
        new_url,
    );
    if !applied {
        warn!(
            name = %target.name,
            version = %target.version,
            "storage_cache: plan identity mismatch at rewrite, skipping source swap"
        );
    }
}

#[cfg(test)]
mod tests;
