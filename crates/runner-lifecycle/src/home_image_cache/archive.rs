//! Isolated point-in-time ext4 snapshot capture and offline versionless Session archive
//! export/import for [`HomeImageCache`].
//!
//! A pinned file descriptor alone cannot protect offline archive export against
//! [`super::HomeImageLease::home_drive_config`]'s `Move` handoff and subsequent
//! guest writes. This module therefore acquires the entry lock briefly, validates
//! canonical `metadata.json` and the pinned generation image, and isolates an
//! immutable point-in-time image via Linux CoW reflink cloning (`FICLONE`) or a
//! bounded sparse copy before releasing the entry lock.

use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{FileExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use runner_host::lock::TryLock;
use runner_storage::session_archive::{
    HomeOwnerPolicy, SessionArchiveError, SessionArchiveExport, SessionArchiveImport,
    SessionArchiveLimits, SessionExportRequest, SessionImportRequest, export_ext4_session_archive,
    import_session_archive_to_ext4_image,
};
use runner_types::ids::RunId;
use thiserror::Error;

use super::fs::{PinnedImage, allocated_bytes, move_noreplace, sync_directory};
use super::metadata::HomeCacheMetadata;
use super::{CACHE_FORMAT_VERSION, HomeImageCache};
use crate::error::LifecycleError;
use crate::storage_fingerprints::StorageFingerprints;

const DEFAULT_FALLBACK_COPY_MAX_BYTES: u64 = 512 * 1024 * 1024;
const DEFAULT_FALLBACK_COPY_TIMEOUT: Duration = Duration::from_secs(30);
const SPARSE_COPY_CHUNK_BYTES: usize = 256 * 1024;

/// Policy governing how an inactive cached Home image is isolated before offline export.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HomeSnapshotPolicy {
    /// Require kernel CoW reflink cloning (`FICLONE`); fail closed if unsupported.
    CloneOnly,
    /// Prefer kernel CoW reflink cloning (`FICLONE`); if the filesystem does not support
    /// reflinks, fall back to a bounded sparse copy while holding the entry lock to exclude
    /// concurrent writers and `Move` handoffs.
    CloneOrBoundedCopy {
        /// Maximum allocated disk bytes (`st_blocks * 512`) allowed for a fallback copy.
        max_allocated_bytes: u64,
        /// Hard wall-clock deadline for completing the fallback copy under the entry lock.
        timeout: Duration,
    },
}

impl Default for HomeSnapshotPolicy {
    fn default() -> Self {
        Self::CloneOrBoundedCopy {
            max_allocated_bytes: DEFAULT_FALLBACK_COPY_MAX_BYTES,
            timeout: DEFAULT_FALLBACK_COPY_TIMEOUT,
        }
    }
}

/// Mechanism used to isolate a point-in-time [`IsolatedHomeSnapshot`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SnapshotIsolationMode {
    /// Isolated via Linux `ioctl(FICLONE)` CoW reflink clone.
    ReflinkClone,
    /// Isolated via bounded `SEEK_DATA`/`SEEK_HOLE` sparse copy under entry-lock custody.
    BoundedSparseCopy,
}

/// Typed failure outcomes for isolated Home snapshot capture and cache archive operations.
#[derive(Debug, Error)]
pub enum HomeSnapshotError {
    /// Entry lock is held by an active Run, promotion, GC, or another snapshot capture.
    #[error("home cache entry is currently busy")]
    EntryBusy,
    /// Cache entry metadata or backing generation image does not exist.
    #[error("cached home image not found")]
    NotFound,
    /// Cached generation does not match the caller's expected `sourceRunId`.
    #[error("home image generation mismatch: expected {expected}, got {actual}")]
    GenerationMismatch {
        /// Expected source Run ID.
        expected: RunId,
        /// Actual cached generation string.
        actual: String,
    },
    /// A newer (or equal-timestamp different) cached Home generation is already committed.
    #[error(
        "newer home image generation {existing_generation} (completed at {existing_completed_at}) already committed"
    )]
    NewerGenerationPresent {
        /// Currently committed generation UUID string.
        existing_generation: String,
        /// `lastCompletedAt` timestamp of the committed generation.
        existing_completed_at: String,
    },
    /// Cached entry metadata uses an incompatible Home cache format version.
    #[error("incompatible home cache formatVersion {actual} (expected {expected})")]
    IncompatibleFormat {
        /// Expected cache format version (`4`).
        expected: u32,
        /// Observed cache format version.
        actual: u32,
    },
    /// `CloneOnly` policy rejected a filesystem where `FICLONE` is unavailable.
    #[error("reflink clone (FICLONE) unavailable: {0}")]
    CloneUnsupported(String),
    /// Fallback sparse copy exceeded the configured allocated-byte budget.
    #[error(
        "fallback sparse copy budget exceeded: {allocated_bytes} bytes > max {max_allocated_bytes} bytes"
    )]
    CopyBudgetExceeded {
        /// Allocated or copied bytes observed.
        allocated_bytes: u64,
        /// Configured maximum allocated bytes.
        max_allocated_bytes: u64,
    },
    /// Fallback sparse copy exceeded its wall-clock timeout under the entry lock.
    #[error("fallback sparse copy timed out after {}ms", timeout.as_millis())]
    CopyTimedOut {
        /// Configured timeout duration.
        timeout: Duration,
    },
    /// Archive format, Session validation, or offline ext4 error.
    #[error(transparent)]
    Archive(#[from] SessionArchiveError),
    /// Underlying lifecycle/cache storage error.
    #[error(transparent)]
    Lifecycle(#[from] LifecycleError),
    /// Host filesystem I/O error.
    #[error("home snapshot I/O error: {0}")]
    Io(String),
}

/// Private, immutable point-in-time ext4 snapshot isolated from [`HomeImageCache`].
///
/// The entry lock is released before this value is returned, so subsequent
/// `HomeImageLease::home_drive_config()` `Move` handoffs and guest writes cannot
/// affect this snapshot. Dropping this value deletes the staging snapshot file.
pub struct IsolatedHomeSnapshot {
    snapshot_path: PathBuf,
    source_run_id: RunId,
    format_version: u32,
    logical_image_size_bytes: u64,
    allocated_bytes: u64,
    isolation_mode: SnapshotIsolationMode,
}

impl IsolatedHomeSnapshot {
    /// Path to the private isolated ext4 snapshot file.
    #[must_use]
    pub fn path(&self) -> &Path {
        &self.snapshot_path
    }

    /// Validated `sourceRunId` (cache generation) of the captured snapshot.
    #[must_use]
    pub const fn source_run_id(&self) -> RunId {
        self.source_run_id
    }

    /// Validated Home cache `formatVersion` (`4`).
    #[must_use]
    pub const fn format_version(&self) -> u32 {
        self.format_version
    }

    /// Logical ext4 image byte size.
    #[must_use]
    pub const fn logical_image_size_bytes(&self) -> u64 {
        self.logical_image_size_bytes
    }

    /// Allocated host disk bytes of the snapshot image.
    #[must_use]
    pub const fn allocated_bytes(&self) -> u64 {
        self.allocated_bytes
    }

    /// Isolation mechanism used to create this snapshot.
    #[must_use]
    pub const fn isolation_mode(&self) -> SnapshotIsolationMode {
        self.isolation_mode
    }
}

impl Drop for IsolatedHomeSnapshot {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.snapshot_path);
    }
}

/// Parameters identifying an inactive [`HomeImageCache`] entry for isolated snapshot capture.
#[derive(Clone, Debug)]
pub struct HomeCacheSnapshotTarget {
    /// Runner profile name for cache key scoping.
    pub profile_name: String,
    /// Thread/session reuse key for cache key scoping.
    pub reuse_key: String,
    /// Required logical ext4 image size in bytes.
    pub image_size_bytes: u64,
    /// Optional expected `sourceRunId` (cache generation); fails with `GenerationMismatch` on drift.
    pub expected_source_run_id: Option<RunId>,
    /// Private local staging directory receiving the isolated snapshot file.
    pub staging_dir: PathBuf,
    /// Isolation policy (`CloneOnly` or `CloneOrBoundedCopy`).
    pub policy: HomeSnapshotPolicy,
}

/// Parameters identifying the target [`HomeImageCache`] entry for a Session archive import.
#[derive(Clone, Debug)]
pub struct HomeCacheImportTarget {
    /// Runner profile name for cache key scoping.
    pub profile_name: String,
    /// Thread/session reuse key for cache key scoping.
    pub reuse_key: String,
    /// Verified predecessor Run UUID committed as `imageGeneration` (bound externally by R2 metadata).
    pub source_run_id: RunId,
    /// Required logical ext4 image size in bytes (must be a non-zero multiple of 1 MiB;
    /// independent of the source Home's original disk size).
    pub image_size_bytes: u64,
    /// RFC 3339 completion timestamp stored in committed cache metadata.
    pub completed_at: String,
    /// POSIX UID/GID applied inside the freshly formatted ext4 Home (`1000:1000` in production).
    pub owner_policy: HomeOwnerPolicy,
    /// Resource limits enforced while decoding an untrusted `.tar.zst` stream.
    pub limits: SessionArchiveLimits,
    /// Private local scratch directory (outside `cache_dir`) where the archive is
    /// unpacked, validated, and formatted before acquiring the entry lock.
    pub scratch_dir: PathBuf,
}

impl HomeImageCache {
    /// Capture an isolated, immutable point-in-time snapshot of an inactive cached Home image.
    ///
    /// Acquires the entry lock non-blockingly (`EntryBusy` if an active Run, handoff,
    /// promotion, or GC owns it), validates canonical `metadata.json` (`formatVersion == 4`)
    /// and the pinned generation image, isolates the image via `FICLONE` or a bounded sparse
    /// copy under the lock, and releases the entry lock before returning.
    pub async fn capture_isolated_snapshot(
        &self,
        target: &HomeCacheSnapshotTarget,
    ) -> Result<IsolatedHomeSnapshot, HomeSnapshotError> {
        self.capture_isolated_snapshot_with_options(target, false)
            .await
    }

    #[cfg(test)]
    pub(super) async fn capture_isolated_snapshot_forcing_fallback_for_test(
        &self,
        target: &HomeCacheSnapshotTarget,
    ) -> Result<IsolatedHomeSnapshot, HomeSnapshotError> {
        self.capture_isolated_snapshot_with_options(target, true)
            .await
    }

    async fn capture_isolated_snapshot_with_options(
        &self,
        target: &HomeCacheSnapshotTarget,
        force_clone_unsupported: bool,
    ) -> Result<IsolatedHomeSnapshot, HomeSnapshotError> {
        let cache_key = self.scoped_cache_key(
            &target.profile_name,
            &target.reuse_key,
            target.image_size_bytes,
        );
        let lock_path = self.entry_lock_path(&cache_key);
        let entry_lock = match runner_host::lock::try_acquire_or_busy(lock_path)
            .await
            .map_err(LifecycleError::from)?
        {
            TryLock::Acquired(guard) => guard,
            TryLock::Busy => return Err(HomeSnapshotError::EntryBusy),
        };

        let paths = self.entry_paths(&cache_key);
        let metadata_path = paths.metadata();
        let metadata = match self.read_metadata_file(&metadata_path).await {
            Ok(meta) => meta,
            Err(LifecycleError::Io(err)) if err.kind() == io::ErrorKind::NotFound => {
                return Err(HomeSnapshotError::NotFound);
            }
            Err(err) => {
                if let Some(actual) = detect_incompatible_metadata_format(&metadata_path).await {
                    return Err(HomeSnapshotError::IncompatibleFormat {
                        expected: CACHE_FORMAT_VERSION,
                        actual,
                    });
                }
                return Err(HomeSnapshotError::Lifecycle(err));
            }
        };

        if metadata.format_version != CACHE_FORMAT_VERSION {
            return Err(HomeSnapshotError::IncompatibleFormat {
                expected: CACHE_FORMAT_VERSION,
                actual: metadata.format_version,
            });
        }
        if metadata.cache_scope != self.inner.cache_scope
            || metadata.profile_name != target.profile_name
            || metadata.reuse_key != target.reuse_key
            || metadata.current_image.len != target.image_size_bytes
        {
            return Err(HomeSnapshotError::NotFound);
        }

        let source_run_id: RunId = metadata.image_generation.parse().map_err(|_| {
            HomeSnapshotError::Lifecycle(LifecycleError::Internal(
                "invalid cached imageGeneration UUID".into(),
            ))
        })?;
        if let Some(expected) = target.expected_source_run_id
            && source_run_id != expected
        {
            return Err(HomeSnapshotError::GenerationMismatch {
                expected,
                actual: metadata.image_generation,
            });
        }

        let image_path = paths
            .image(&metadata.image_generation)
            .ok_or(HomeSnapshotError::NotFound)?;
        let expected_identity = metadata.current_image;
        let expected_size = target.image_size_bytes;
        let staging_dir = target.staging_dir.clone();
        let policy = target.policy;

        tokio::task::spawn_blocking(move || {
            let _entry_lock = entry_lock;
            isolate_pinned_image_blocking(
                &image_path,
                expected_size,
                expected_identity,
                source_run_id,
                &staging_dir,
                policy,
                force_clone_unsupported,
            )
        })
        .await
        .map_err(|error| {
            HomeSnapshotError::Lifecycle(LifecycleError::Internal(format!(
                "home snapshot task failed: {error}"
            )))
        })?
    }

    /// Capture an isolated snapshot of an inactive cached Home and stream a versionless
    /// single-Session `.tar.zst` archive to `writer`.
    ///
    /// The entry lock is held only during snapshot isolation (`FICLONE` or bounded sparse
    /// copy) and released before Session extraction and compression start.
    pub async fn export_session_archive<W>(
        &self,
        target: &HomeCacheSnapshotTarget,
        export_request: SessionExportRequest,
        writer: W,
    ) -> Result<(SessionArchiveExport, W), HomeSnapshotError>
    where
        W: Write + Send + 'static,
    {
        let snapshot = self.capture_isolated_snapshot(target).await?;

        tokio::task::spawn_blocking(move || {
            let mut writer = writer;
            let exported =
                export_ext4_session_archive(snapshot.path(), &export_request, &mut writer)?;
            drop(snapshot);
            Ok((exported, writer))
        })
        .await
        .map_err(|error| {
            HomeSnapshotError::Lifecycle(LifecycleError::Internal(format!(
                "session archive export task failed: {error}"
            )))
        })?
    }

    /// Validate an untrusted versionless single-Session `.tar.zst` archive, format a fresh
    /// cold-equivalent ext4 Home image at `target.image_size_bytes`, and publish it atomically
    /// into [`HomeImageCache`] for direct reuse.
    ///
    /// Decompression, Session validation, `mkfs.ext4 -d`, and `fsync` run completely
    /// outside the entry lock inside `target.scratch_dir`. Any failure removes all staging
    /// artifacts and leaves no partial Home visible for reuse.
    pub async fn import_session_archive<R>(
        &self,
        target: HomeCacheImportTarget,
        reader: R,
    ) -> Result<SessionArchiveImport, HomeSnapshotError>
    where
        R: Read + Send + 'static,
    {
        if target.image_size_bytes == 0 || !target.image_size_bytes.is_multiple_of(1024 * 1024) {
            return Err(HomeSnapshotError::Archive(
                SessionArchiveError::InvalidInput(format!(
                    "target image_size_bytes ({}) must be a non-zero multiple of 1 MiB",
                    target.image_size_bytes
                )),
            ));
        }

        let import_request = SessionImportRequest {
            target_image_size_bytes: target.image_size_bytes,
            owner_policy: target.owner_policy,
            limits: target.limits,
            scratch_dir: target.scratch_dir.clone(),
        };

        let cache_key = self.scoped_cache_key(
            &target.profile_name,
            &target.reuse_key,
            target.image_size_bytes,
        );
        let paths = self.entry_paths(&cache_key);

        // Unpack, validate, and format the fresh ext4 image offline inside `target.scratch_dir`
        // (outside `cache_dir` so background GC cannot race unlocked staging work).
        let staging_image_path = target
            .scratch_dir
            .join(format!(".session-import-{}.ext4", uuid::Uuid::new_v4()));
        let staging_image_for_task = staging_image_path.clone();

        let (imported, mut staging_cleanup) = tokio::task::spawn_blocking(move || {
            let staging_cleanup = RemoveFileOnDrop::new(staging_image_for_task.clone());
            let summary = import_session_archive_to_ext4_image(
                reader,
                &staging_image_for_task,
                &import_request,
            )?;
            Ok::<_, SessionArchiveError>((summary, staging_cleanup))
        })
        .await
        .map_err(|error| {
            HomeSnapshotError::Lifecycle(LifecycleError::Internal(format!(
                "session archive import task failed: {error}"
            )))
        })?
        .map_err(HomeSnapshotError::Archive)?;

        // Acquire the entry lock briefly for atomic cache publication.
        let mut entry_lock =
            match runner_host::lock::try_acquire_or_busy(self.entry_lock_path(&cache_key))
                .await
                .map_err(LifecycleError::from)?
            {
                TryLock::Acquired(guard) => guard,
                TryLock::Busy => return Err(HomeSnapshotError::EntryBusy),
            };

        let source_run_id = target.source_run_id;
        let generation = source_run_id.to_string();
        let candidate_path = paths.image(&generation).ok_or_else(|| {
            HomeSnapshotError::Lifecycle(LifecycleError::Internal(
                "invalid imported image generation".into(),
            ))
        })?;

        let previous = match self
            .read_valid_metadata(
                &paths.metadata(),
                &target.profile_name,
                &target.reuse_key,
                target.image_size_bytes,
            )
            .await
        {
            Ok(prev) => prev,
            Err(LifecycleError::Io(io_err)) => {
                // Fail closed on non-NotFound I/O errors (for example stat/metadata failures)
                // so an unreadable local cache entry is never silently overwritten.
                return Err(HomeSnapshotError::Lifecycle(LifecycleError::Io(io_err)));
            }
            Err(_) => {
                // Re-read metadata through the bounded no-follow state-file reader to distinguish
                // unreadable/host-error metadata and higher `formatVersion` entries from disposable
                // corrupt or obsolete metadata.
                match runner_host::state_file::read_to_bytes_required(
                    &paths.metadata(),
                    runner_host::state_file::HOME_METADATA_MAX_BYTES,
                    runner_host::state_file::OwnerCheck::None,
                )
                .await
                {
                    Ok(raw_bytes) => {
                        if let Ok(raw_val) = serde_json::from_slice::<serde_json::Value>(&raw_bytes)
                            && let Some(ver) = raw_val.get("formatVersion").and_then(|v| v.as_u64())
                            && ver > u64::from(CACHE_FORMAT_VERSION)
                        {
                            return Err(HomeSnapshotError::IncompatibleFormat {
                                expected: CACHE_FORMAT_VERSION,
                                actual: u32::try_from(ver).unwrap_or(u32::MAX),
                            });
                        }
                        None
                    }
                    Err(runner_host::HostError::Io(err))
                        if err.kind() == io::ErrorKind::NotFound =>
                    {
                        None
                    }
                    Err(read_err) => {
                        return Err(HomeSnapshotError::Lifecycle(LifecycleError::from(read_err)));
                    }
                }
            }
        };

        if let Some(prev) = &previous {
            // Exact same generation already validly committed on disk: treat import as idempotent.
            if prev.image_generation == generation {
                return Ok(imported);
            }
            // Mirror `promote_locked`: never overwrite a newer (or equal-timestamp) local Home.
            if prev.last_completed_at.as_str() >= target.completed_at.as_str() {
                return Err(HomeSnapshotError::NewerGenerationPresent {
                    existing_generation: prev.image_generation.clone(),
                    existing_completed_at: prev.last_completed_at.clone(),
                });
            }
        }

        self.ensure_home_cache_entry_dir(&cache_key).await?;
        sync_directory(self.home_image_cache_dir()).await?;

        // Under the exclusive entry lock, we have verified `metadata.json` does not commit
        // `generation` (nor a newer generation/formatVersion). Clear any uncommitted regular
        // orphan image left by an interrupted or ambiguous prior import of this same generation
        // so retries do not wedge on `EEXIST`.
        if let Ok(existing_meta) = tokio::fs::symlink_metadata(&candidate_path).await
            && existing_meta.file_type().is_file()
        {
            match tokio::fs::remove_file(&candidate_path).await {
                Ok(()) => {}
                Err(err) if err.kind() == io::ErrorKind::NotFound => {}
                Err(err) => {
                    return Err(HomeSnapshotError::Io(format!(
                        "remove uncommitted orphan home image {}: {err}",
                        candidate_path.display()
                    )));
                }
            }
        }

        // Atomically move verified ext4 image into the immutable generation path without overwriting.
        // If scratch_dir is on a different filesystem (EXDEV), sparse-copy into a lock-protected
        // unique entry temp file first, fsync it, and move_noreplace onto candidate_path.
        match move_noreplace(&staging_image_path, &candidate_path) {
            Ok(()) => {
                staging_cleanup.disarm();
            }
            Err(error) if error.raw_os_error() == Some(libc::EXDEV) => {
                let entry_tmp = paths.tmp_image(RunId::new_v4());
                let src_for_copy = staging_image_path.clone();
                let dst_for_copy = entry_tmp.clone();
                let copy_size = target.image_size_bytes;
                let (mut entry_tmp_cleanup, returned_lock) =
                    tokio::task::spawn_blocking(move || {
                        // Declare `entry_lock` before `entry_tmp_cleanup` so errors drop cleanup first,
                        // and return `(entry_tmp_cleanup, entry_lock)` so a cancelled `JoinHandle`
                        // drops tuple fields left-to-right (cleanup first, then lock).
                        let entry_lock = entry_lock;
                        let entry_tmp_cleanup = RemoveFileOnDrop::new(dst_for_copy.clone());
                        let src_file = OpenOptions::new()
                            .read(true)
                            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
                            .open(&src_for_copy)
                            .map_err(|err| {
                                HomeSnapshotError::Io(format!("open staged ext4 for copy: {err}"))
                            })?;
                        let mut dst_file = OpenOptions::new()
                            .write(true)
                            .create_new(true)
                            .mode(0o600)
                            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
                            .open(&dst_for_copy)
                            .map_err(|err| {
                                HomeSnapshotError::Io(format!("create entry tmp ext4: {err}"))
                            })?;
                        bounded_sparse_copy(
                            &src_file,
                            &mut dst_file,
                            copy_size,
                            copy_size,
                            Duration::from_secs(120),
                        )?;
                        dst_file.sync_all().map_err(|err| {
                            HomeSnapshotError::Io(format!("fsync entry tmp ext4: {err}"))
                        })?;
                        Ok::<_, HomeSnapshotError>((entry_tmp_cleanup, entry_lock))
                    })
                    .await
                    .map_err(|err| {
                        HomeSnapshotError::Lifecycle(LifecycleError::Internal(format!(
                            "cross-device import copy task failed: {err}"
                        )))
                    })??;
                entry_lock = returned_lock;
                move_noreplace(&entry_tmp, &candidate_path).map_err(|err| {
                    HomeSnapshotError::Io(format!(
                        "publish imported home image {}: {err}",
                        candidate_path.display()
                    ))
                })?;
                entry_tmp_cleanup.disarm();
            }
            Err(error) => {
                return Err(HomeSnapshotError::Io(format!(
                    "publish imported home image {}: {error}",
                    candidate_path.display()
                )));
            }
        }
        let mut candidate_cleanup = RemoveFileOnDrop::new(candidate_path.clone());

        sync_directory(paths.entry_dir()).await?;

        let pinned = PinnedImage::open(&candidate_path, target.image_size_bytes)?;
        let metadata = HomeCacheMetadata {
            format_version: CACHE_FORMAT_VERSION,
            cache_scope: self.inner.cache_scope.clone(),
            profile_name: target.profile_name,
            reuse_key: target.reuse_key,
            image_generation: generation,
            last_completed_at: target.completed_at,
            current_image: pinned.identity(),
            // Imported Homes come from another machine/archive; never carry host-local storage fingerprints.
            storage_fingerprints: StorageFingerprints::default(),
        };
        let metadata_bytes = Self::serialize_metadata(&metadata)?;
        // Once `write_metadata_bytes_with_progress` starts, an async cancellation or late error
        // after `fs::rename` (for example on trailing `sync_directory`) means `metadata.json` may
        // already commit `candidate_path`. Disarm unconditional drop cleanup before entering the
        // metadata commit; on error, remove `candidate_path` only when affirmatively proven
        // uncommitted, and on mid-commit cancellation leave any uncommitted orphan for retry
        // recovery above.
        candidate_cleanup.disarm();
        let mut metadata_pin = None;
        if let Err(error) = self
            .write_metadata_bytes_with_progress(
                &cache_key,
                source_run_id,
                &metadata,
                &metadata_bytes,
                &mut metadata_pin,
            )
            .await
        {
            let proved_uncommitted = match self.read_metadata_file(&paths.metadata()).await {
                Ok(committed) => committed.image_generation != metadata.image_generation,
                Err(LifecycleError::Io(io_err)) if io_err.kind() == io::ErrorKind::NotFound => true,
                Err(_) => false,
            };
            if proved_uncommitted {
                let _ = tokio::fs::remove_file(&candidate_path).await;
            }
            return Err(HomeSnapshotError::Lifecycle(error));
        }

        // Metadata commit succeeded: retire any superseded generation.
        if let Some(prev) = previous
            && let Some(old_path) = paths.image(&prev.image_generation)
            && old_path != candidate_path
            && let Ok(old_pin) = PinnedImage::open(&old_path, prev.current_image.len)
            && old_pin.identity() == prev.current_image
            && old_pin.validate_path(&old_path).is_ok()
        {
            let _ = tokio::fs::remove_file(&old_path).await;
            let _ = sync_directory(paths.entry_dir()).await;
        }

        drop(entry_lock);
        Ok(imported)
    }
}

/// Inspect `metadata.json` through the bounded, no-follow state-file reader to detect
/// an incompatible `formatVersion` without following symlinks or reading unbounded bytes.
async fn detect_incompatible_metadata_format(metadata_path: &Path) -> Option<u32> {
    let raw_bytes = runner_host::state_file::read_to_bytes_required(
        metadata_path,
        runner_host::state_file::HOME_METADATA_MAX_BYTES,
        runner_host::state_file::OwnerCheck::None,
    )
    .await
    .ok()?;
    let raw_val = serde_json::from_slice::<serde_json::Value>(&raw_bytes).ok()?;
    let ver = raw_val.get("formatVersion")?.as_u64()?;
    (ver != u64::from(CACHE_FORMAT_VERSION)).then(|| u32::try_from(ver).unwrap_or(u32::MAX))
}

fn isolate_pinned_image_blocking(
    image_path: &Path,
    expected_size: u64,
    expected_identity: super::metadata::HomeImageFileIdentity,
    source_run_id: RunId,
    staging_dir: &Path,
    policy: HomeSnapshotPolicy,
    force_clone_unsupported: bool,
) -> Result<IsolatedHomeSnapshot, HomeSnapshotError> {
    let pinned = match PinnedImage::open(image_path, expected_size) {
        Ok(pin) => pin,
        Err(LifecycleError::Io(err)) if err.kind() == io::ErrorKind::NotFound => {
            return Err(HomeSnapshotError::NotFound);
        }
        Err(err) => return Err(HomeSnapshotError::Lifecycle(err)),
    };
    if pinned.identity() != expected_identity {
        return Err(HomeSnapshotError::Lifecycle(LifecycleError::Internal(
            "cached home image identity drifted before snapshot".into(),
        )));
    }
    let src_file = pinned
        .clone_file_for_observation()
        .map_err(|error| HomeSnapshotError::Io(format!("clone pinned home image fd: {error}")))?;
    let src_meta = src_file
        .metadata()
        .map_err(|error| HomeSnapshotError::Io(format!("stat pinned home image: {error}")))?;

    let snapshot_path = staging_dir.join(format!(".home-snapshot-{}.ext4", uuid::Uuid::new_v4()));
    let mut dst_file = OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&snapshot_path)
        .map_err(|error| {
            HomeSnapshotError::Io(format!(
                "create isolated snapshot {}: {error}",
                snapshot_path.display()
            ))
        })?;
    let mut cleanup = RemoveFileOnDrop::new(snapshot_path.clone());

    let clone_result = if force_clone_unsupported {
        Err(rustix::io::Errno::OPNOTSUPP)
    } else {
        rustix::fs::ioctl_ficlone(&dst_file, &src_file)
    };

    let isolation_mode = match clone_result {
        Ok(()) => SnapshotIsolationMode::ReflinkClone,
        Err(err)
            if matches!(
                err,
                rustix::io::Errno::OPNOTSUPP
                    | rustix::io::Errno::XDEV
                    | rustix::io::Errno::INVAL
                    | rustix::io::Errno::NOSYS
                    | rustix::io::Errno::PERM
                    | rustix::io::Errno::BADF
            ) =>
        {
            match policy {
                HomeSnapshotPolicy::CloneOnly => {
                    return Err(HomeSnapshotError::CloneUnsupported(err.to_string()));
                }
                HomeSnapshotPolicy::CloneOrBoundedCopy {
                    max_allocated_bytes,
                    timeout,
                } => {
                    let src_alloc = allocated_bytes(&src_meta);
                    if src_alloc > max_allocated_bytes {
                        return Err(HomeSnapshotError::CopyBudgetExceeded {
                            allocated_bytes: src_alloc,
                            max_allocated_bytes,
                        });
                    }
                    bounded_sparse_copy(
                        &src_file,
                        &mut dst_file,
                        expected_size,
                        max_allocated_bytes,
                        timeout,
                    )?;
                    SnapshotIsolationMode::BoundedSparseCopy
                }
            }
        }
        Err(err) => {
            return Err(HomeSnapshotError::Io(format!(
                "FICLONE snapshot failed: {err}"
            )));
        }
    };

    // Revalidate the pinned source while still holding the entry lock to prove it remained immutable.
    pinned.validate_path(image_path)?;
    let dst_meta = dst_file
        .metadata()
        .map_err(|error| HomeSnapshotError::Io(format!("stat isolated snapshot: {error}")))?;
    if dst_meta.len() != expected_size {
        return Err(HomeSnapshotError::Io(format!(
            "isolated snapshot length mismatch: expected {expected_size}, got {}",
            dst_meta.len()
        )));
    }
    let snapshot_alloc = allocated_bytes(&dst_meta);
    drop(dst_file);
    cleanup.disarm();

    Ok(IsolatedHomeSnapshot {
        snapshot_path,
        source_run_id,
        format_version: CACHE_FORMAT_VERSION,
        logical_image_size_bytes: expected_size,
        allocated_bytes: snapshot_alloc,
        isolation_mode,
    })
}

fn bounded_sparse_copy(
    src: &File,
    dst: &mut File,
    logical_size: u64,
    max_allocated_bytes: u64,
    timeout: Duration,
) -> Result<(), HomeSnapshotError> {
    let deadline = Instant::now() + timeout;
    let mut offset = 0u64;
    let mut copied_bytes = 0u64;
    let mut buf = vec![0u8; SPARSE_COPY_CHUNK_BYTES];

    while offset < logical_size {
        if Instant::now() >= deadline {
            return Err(HomeSnapshotError::CopyTimedOut { timeout });
        }

        let (data_start, data_end) = match rustix::fs::seek(src, rustix::fs::SeekFrom::Data(offset))
        {
            Ok(start) if start >= logical_size => break,
            Ok(start) => {
                let hole =
                    rustix::fs::seek(src, rustix::fs::SeekFrom::Hole(start)).map_err(|error| {
                        HomeSnapshotError::Io(format!("SEEK_HOLE snapshot: {error}"))
                    })?;
                (start, hole.min(logical_size))
            }
            Err(rustix::io::Errno::NXIO) => break,
            Err(
                rustix::io::Errno::INVAL | rustix::io::Errno::OPNOTSUPP | rustix::io::Errno::NOSYS,
            ) => (offset, logical_size),
            Err(error) => {
                return Err(HomeSnapshotError::Io(format!(
                    "SEEK_DATA snapshot: {error}"
                )));
            }
        };

        let mut cursor = data_start;
        while cursor < data_end {
            if Instant::now() >= deadline {
                return Err(HomeSnapshotError::CopyTimedOut { timeout });
            }
            let remaining = data_end - cursor;
            let to_read = usize::try_from(remaining)
                .unwrap_or(buf.len())
                .min(buf.len());
            let slice = buf
                .get_mut(..to_read)
                .ok_or_else(|| HomeSnapshotError::Io("sparse copy slice".into()))?;
            let read = src
                .read_at(slice, cursor)
                .map_err(|error| HomeSnapshotError::Io(format!("read snapshot chunk: {error}")))?;
            if read == 0 {
                return Err(HomeSnapshotError::Io(
                    "unexpected EOF during bounded sparse snapshot copy".into(),
                ));
            }
            let chunk = slice
                .get(..read)
                .ok_or_else(|| HomeSnapshotError::Io("sparse copy read slice".into()))?;
            copied_bytes = copied_bytes.saturating_add(read as u64);
            if copied_bytes > max_allocated_bytes {
                return Err(HomeSnapshotError::CopyBudgetExceeded {
                    allocated_bytes: copied_bytes,
                    max_allocated_bytes,
                });
            }
            dst.write_all_at(chunk, cursor)
                .map_err(|error| HomeSnapshotError::Io(format!("write snapshot chunk: {error}")))?;
            cursor += read as u64;
        }
        offset = data_end;
    }

    dst.set_len(logical_size)
        .map_err(|error| HomeSnapshotError::Io(format!("set snapshot logical length: {error}")))?;
    Ok(())
}

struct RemoveFileOnDrop(Option<PathBuf>);

impl RemoveFileOnDrop {
    fn new(path: PathBuf) -> Self {
        Self(Some(path))
    }

    fn disarm(&mut self) {
        self.0 = None;
    }
}

impl Drop for RemoveFileOnDrop {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = std::fs::remove_file(path);
        }
    }
}
