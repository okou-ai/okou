//! GC only extracts the selected Session. A successful eviction passes its
//! private copy to the pressure IO owner, independent of any future Home.

use std::collections::VecDeque;
use std::fs::File;
use std::io::ErrorKind;
use std::sync::{Arc, Mutex, Weak};
use std::time::Duration;

use guest_contracts::session_source::SessionSource;
use nix::fcntl::Flock;
use runner_host::lock::{TryLock, try_acquire_or_busy};
use runner_provider::{SessionBackupWriter, SessionGrantError, SessionPutError, SessionUpload};
use runner_storage::session_archive::{
    MAX_EXTRACTED_SESSION_BYTES, ScratchDir, SessionArchiveError, SessionExtractionError,
    SessionOpenFailure, SessionOpenReason, create_scratch_dir, extract_ext4_session_files,
    pack_extracted_session_archive,
};
use runner_types::ids::RunId;
use tokio::sync::{OwnedSemaphorePermit, Semaphore};
use tokio::time::Instant;
use uuid::Uuid;

use super::fs::{PinnedImage, remove_home_cache_path_if_exists};
use super::gc::GcCandidate;
use super::metadata::{HomeCacheMetadata, HomeImageFileIdentity, MetadataReader};
use super::{GIB, HomeImageCache};
use crate::error::LifecycleError;

const BACKOFF: Duration = Duration::from_secs(60);
const BACKUP_BUDGET: Duration = Duration::from_secs(45);
// One charge per 128 MiB or part thereof. Even a tiny Session owns one
// slot. The budget fits the largest allowed database plus its WAL.
const SLOT_BYTES: u64 = 128 * 1024 * 1024;
const STAGING_SLOTS: usize = 64;

enum RetryAfter {
    Backoff(Instant),
    SourceChange {
        image: HomeImageFileIdentity,
        source: SessionSource,
    },
}

pub(super) struct BackupPolicy {
    writer: SessionBackupWriter,
    failed: Mutex<VecDeque<(RunId, RetryAfter)>>,
    // Only extraction takes this guard. Publishers keep the host flock
    // alive until the last private directory has been dropped.
    staging: tokio::sync::Mutex<Weak<Flock<File>>>,
    slots: Arc<Semaphore>,
    publisher: tokio::sync::Mutex<()>,
}

impl HomeImageCache {
    /// Attach the API Runner's collector to its shared Home cache.
    #[must_use]
    pub fn with_session_backup(mut self, writer: SessionBackupWriter) -> Self {
        self.session_backup = Some(Arc::new(BackupPolicy {
            writer,
            failed: Mutex::default(),
            staging: tokio::sync::Mutex::default(),
            slots: Arc::new(Semaphore::new(STAGING_SLOTS)),
            publisher: tokio::sync::Mutex::default(),
        }));
        self
    }
}

impl BackupPolicy {
    pub(super) fn available_staging_bytes(&self) -> u64 {
        self.slots.available_permits() as u64 * SLOT_BYTES
    }

    pub(super) fn retry_blocked(&self, job: &BackupJob) -> bool {
        self.failed
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .iter()
            .rev()
            .any(|(producer, retry)| {
                *producer == job.producer
                    && match retry {
                        RetryAfter::Backoff(at) => at.elapsed() < BACKOFF,
                        RetryAfter::SourceChange { image, source } => {
                            *image == job.metadata.current_image
                                && job.metadata.business.session_source.as_ref() == Some(source)
                        }
                    }
            })
    }

    fn failed(&self, job: &BackupJob, open: Option<SessionOpenFailure>) {
        // A lookup or open error can be transient even when reported as InvalidData.
        let retry = if let Some(source) = &job.metadata.business.session_source
            && matches!(
                open.map(|f| f.reason),
                Some(
                    SessionOpenReason::Missing
                        | SessionOpenReason::Empty
                        | SessionOpenReason::NotRegular
                )
            ) {
            RetryAfter::SourceChange {
                image: job.metadata.current_image,
                source: source.clone(),
            }
        } else {
            RetryAfter::Backoff(Instant::now())
        };
        let mut failed = self
            .failed
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if failed.len() == 128 {
            failed.pop_front();
        }
        failed.push_back((job.producer, retry));
    }
}

pub(super) struct BackupJob {
    key: String,
    metadata: HomeCacheMetadata,
    thread_id: Uuid,
    producer: RunId,
}

pub(super) struct StagedSession {
    dir: ScratchDir,
    source: SessionSource,
    bytes: u64,
    _capacity: OwnedSemaphorePermit,
    _owner: Arc<Flock<File>>,
}

#[derive(Debug, PartialEq)]
pub(super) enum StageError {
    Failed {
        step: &'static str,
        kind: ErrorKind,
        open_failure: Option<SessionOpenFailure>,
    },
    Busy,
    Skipped,
}

impl StageError {
    fn failed(step: &'static str, kind: ErrorKind) -> Self {
        Self::Failed {
            step,
            kind,
            open_failure: None,
        }
    }

    fn io(step: &'static str) -> impl FnOnce(std::io::Error) -> Self {
        move |error| Self::failed(step, error.kind())
    }

    fn local(step: &'static str, error: LifecycleError) -> Self {
        let kind = match error {
            LifecycleError::Io(error) => error.kind(),
            _ => ErrorKind::Other,
        };
        Self::failed(step, kind)
    }
}

impl From<SessionExtractionError> for StageError {
    fn from(failure: SessionExtractionError) -> Self {
        let kind = match failure.source {
            SessionArchiveError::StagingFull => return Self::Busy,
            SessionArchiveError::Io(error) => error.kind(),
            SessionArchiveError::Invalid(_) => ErrorKind::InvalidData,
            SessionArchiveError::LimitExceeded(_) => ErrorKind::FileTooLarge,
        };
        Self::Failed {
            step: failure.step,
            kind,
            open_failure: failure.open_failure,
        }
    }
}

#[derive(Debug, PartialEq)]
enum BackupResult {
    Committed,
    Obsolete,
    PackFailed,
    GrantFailed(SessionGrantError),
    OpenFailed,
    PutFailed(SessionPutError),
    Expired,
}

#[derive(Default)]
struct Transfer {
    bytes: u64,
    grants: u8,
    puts: u8,
}

impl BackupJob {
    /// Decode the optional hint from the same observation as the physical GC check.
    pub(super) fn select(
        cache: &HomeImageCache,
        candidate: &GcCandidate,
        bytes: &[u8],
    ) -> Option<Self> {
        let key = &candidate.cache_key;
        let metadata = MetadataReader::Recheck
            .parse(bytes, &cache.home_image_cache_metadata(key))
            .ok()?;
        metadata.business.session_source.as_ref()?;
        if metadata.cache_scope != cache.inner.cache_scope
            || !cache.metadata_matches_cache_key(key, &metadata)
        {
            return None;
        }
        let thread_id = Uuid::parse_str(metadata.reuse_key.strip_prefix("thread:")?).ok()?;
        let producer = metadata.image_generation.parse().ok()?;
        Some(Self {
            key: key.clone(),
            metadata,
            thread_id,
            producer,
        })
    }

    /// GC has already checked the image against these bytes under the entry lock.
    pub(super) fn matches_commit(&self, cache: &HomeImageCache, key: &str, bytes: &[u8]) -> bool {
        self.key == key
            && MetadataReader::Recheck
                .parse(bytes, &cache.home_image_cache_metadata(key))
                .is_ok_and(|m| m == self.metadata)
    }

    pub(super) async fn stage(&self, cache: &HomeImageCache) -> Result<StagedSession, StageError> {
        let policy = cache.session_backup.as_ref().ok_or(StageError::Skipped)?;
        if !cache.background_gc.is_active() || policy.retry_blocked(self) {
            return Err(StageError::Skipped);
        }
        let result = self.extract(cache, policy).await;
        #[cfg(test)]
        if let Some(gate) = &cache.backup_staged_test_gate {
            gate.enter_and_wait().await;
        }
        if let Err(StageError::Failed {
            step,
            kind,
            open_failure,
        }) = &result
        {
            policy.failed(self, *open_failure);
            tracing::warn!(
                reason = "Failed",
                cache_key = self.key,
                step,
                error_kind = ?kind,
                framework = self.metadata.business.session_source.as_ref().map(SessionSource::framework_name),
                file_role = open_failure.map(|f| f.file_role),
                open_reason = open_failure.map(|f| tracing::field::debug(f.reason)),
                "home cache session staging skipped"
            );
        }
        result
    }

    async fn extract(
        &self,
        cache: &HomeImageCache,
        policy: &BackupPolicy,
    ) -> Result<StagedSession, StageError> {
        let source = self
            .metadata
            .business
            .session_source
            .clone()
            .ok_or(StageError::Skipped)?;
        let mut staging = policy.staging.try_lock().map_err(|_| StageError::Busy)?;
        let available = policy.available_staging_bytes();
        if available == 0 {
            return Err(StageError::Busy);
        }
        let root = cache.home_image_cache_dir().join(".session-backup");
        let owner = if let Some(owner) = staging.upgrade() {
            owner
        } else {
            let lock = try_acquire_or_busy(cache.inner.lock_dir.join("home-session-backup.lock"))
                .await
                .map_err(|error| StageError::local("lock_scratch", error.into()))?;
            let TryLock::Acquired(lock) = lock else {
                return Err(StageError::Busy);
            };
            // No live snapshot in any process can still use this namespace.
            remove_home_cache_path_if_exists(&root)
                .await
                .map_err(StageError::io("clean_scratch"))?;
            let owner = Arc::new(lock);
            *staging = Arc::downgrade(&owner);
            owner
        };
        let scratch = self
            .metadata
            .current_image
            .len
            .min(MAX_EXTRACTED_SESSION_BYTES)
            * 4
            + GIB;
        let stats = cache
            .fs_stats()
            .await
            .map_err(|error| StageError::local("measure_space", error))?;
        if stats.available_bytes < scratch {
            return Err(StageError::failed(
                "reserve_scratch",
                ErrorKind::StorageFull,
            ));
        }
        let image = cache
            .entry_paths(&self.key)
            .image(&self.metadata.image_generation)
            .ok_or(StageError::Skipped)?;
        let pin = PinnedImage::open_for_backup(&image, self.metadata.current_image.len).map_err(
            |error| match error {
                LifecycleError::Io(e) if e.kind() == ErrorKind::NotFound => StageError::Skipped,
                LifecycleError::Internal(_) => {
                    StageError::failed("open_image", ErrorKind::InvalidData)
                }
                error => StageError::local("open_image", error),
            },
        )?;
        if pin.identity() != self.metadata.current_image {
            return Err(StageError::Skipped);
        }
        #[cfg(test)]
        if let Some(gate) = &cache.backup_pinned_test_gate {
            gate.enter_and_wait().await;
        }
        let slots = policy.slots.clone();
        // The single staging guard prevents another extraction spending the
        // same free slots. Network work can only return capacity meanwhile.
        tokio::task::spawn_blocking(move || {
            runner_host::host_file::ensure_dir(
                &root,
                runner_host::host_file::DirMode::Private,
                "session backup scratch",
            )
            .map_err(StageError::io("prepare_scratch"))?;
            let dir = create_scratch_dir(&root, ".session-export-")
                .map_err(StageError::io("create_scratch"))?;
            let file = pin
                .clone_file_for_observation()
                .map_err(StageError::io("clone_image"))?;
            let extracted = extract_ext4_session_files(file, &source, dir.path(), available);
            // Checkout can move the image and start changing it while we read.
            // A revoked copy is neither a backup failure nor a reason to back off.
            pin.validate_path(&image).map_err(|error| match error {
                LifecycleError::Io(e) if e.kind() == ErrorKind::NotFound => StageError::Skipped,
                LifecycleError::Internal(_) => StageError::Skipped,
                error => StageError::local("recheck_image", error),
            })?;
            let bytes = extracted?;
            let capacity = slots
                .try_acquire_many_owned(bytes.div_ceil(SLOT_BYTES) as u32)
                .map_err(|_| StageError::Busy)?;
            Ok(StagedSession {
                dir,
                source,
                bytes,
                _capacity: capacity,
                _owner: owner,
            })
        })
        .await
        .map_err(|_| StageError::failed("extract_task", ErrorKind::Other))?
    }

    // No Home lookup after eviction. The API checks the exact producer on
    // every grant and the object store checks the signed write condition.
    pub(super) fn publish(self, cache: &HomeImageCache, staged: StagedSession) {
        let Some(policy) = cache.session_backup.clone() else {
            return;
        };
        let started = Instant::now();
        let staged_bytes = staged.bytes;
        let occupied_slots = STAGING_SLOTS - policy.slots.available_permits();
        cache.inner.pressure_reclamation.io.spawn(async move {
            let mut transfer = Transfer::default();
            let result = self
                .deliver(&policy, staged, &mut transfer, started + BACKUP_BUDGET)
                .await;
            if !matches!(result, BackupResult::Committed | BackupResult::Obsolete) {
                tracing::error!(
                    ?result,
                    grant_requests = transfer.grants,
                    put_requests = transfer.puts,
                    "evicted home session backup was not confirmed"
                );
            }
            tracing::info!(
                ?result,
                staged_bytes,
                occupied_slots,
                archive_bytes = transfer.bytes,
                grant_requests = transfer.grants,
                put_requests = transfer.puts,
                elapsed_ms = started.elapsed().as_millis() as u64,
                "home cache session backup completed"
            );
        });
    }

    async fn deliver(
        &self,
        policy: &BackupPolicy,
        staged: StagedSession,
        transfer: &mut Transfer,
        deadline: Instant,
    ) -> BackupResult {
        let Ok(_publisher) = tokio::time::timeout_at(deadline, policy.publisher.lock()).await
        else {
            return BackupResult::Expired;
        };
        // A ready mutex can win the first poll even on an expired deadline.
        if Instant::now() >= deadline {
            return BackupResult::Expired;
        }
        // Always join accepted blocking work, including on a soft deadline.
        let packed = tokio::task::spawn_blocking(move || {
            let path = staged.dir.path();
            let mut file = File::create_new(path.join("archive")).ok()?;
            let export =
                pack_extracted_session_archive(path, &staged.source, path, &mut file).ok()?;
            Some((staged, export))
        })
        .await;
        let Ok(Some((staged, export))) = packed else {
            return BackupResult::PackFailed;
        };
        transfer.bytes = export.compressed_bytes;
        if Instant::now() >= deadline {
            return BackupResult::Expired;
        }
        tokio::time::timeout_at(
            deadline,
            self.upload(&policy.writer, &staged, &export.compressed_sha256, transfer),
        )
        .await
        .unwrap_or(BackupResult::Expired)
    }

    async fn upload(
        &self,
        writer: &SessionBackupWriter,
        staged: &StagedSession,
        digest: &str,
        transfer: &mut Transfer,
    ) -> BackupResult {
        loop {
            transfer.grants += 1;
            let put = match writer
                .authorize(
                    self.thread_id,
                    &self.metadata.profile_name,
                    self.producer,
                    transfer.bytes,
                    digest,
                )
                .await
            {
                Ok(SessionUpload::Conditional(put)) => put,
                Ok(SessionUpload::Exists) => return BackupResult::Committed,
                Ok(SessionUpload::Obsolete) => return BackupResult::Obsolete,
                Err(error) => return BackupResult::GrantFailed(error),
            };
            let Ok(file) = tokio::fs::File::open(staged.dir.path().join("archive")).await else {
                return BackupResult::OpenFailed;
            };
            transfer.puts += 1;
            match put.put(file).await {
                Ok(()) => return BackupResult::Committed,
                Err(SessionPutError::Uncertain(_)) if transfer.puts == 1 => continue,
                Err(error) => return BackupResult::PutFailed(error),
            }
        }
    }
}
