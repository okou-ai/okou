//! Offline versionless Session archive export and atomic cold-Home import for [`HomeImageCache`].
//!
//! - **Export:** acquires the entry lock briefly, verifies canonical `metadata.json`
//!   (`formatVersion == 4`) and the pinned generation image, reads only the selected
//!   Session file (plus optional Antigravity sidecars) directly from the pinned ext4
//!   descriptor into `scratch_dir`, and releases the entry lock before validation and
//!   `.tar.zst` compression run.
//! - **Import:** unpacks the single-Session `.tar.zst` archive and formats a fresh
//!   cold-equivalent sparse `home.ext4` outside the entry lock inside `target.scratch_dir`,
//!   then acquires the entry lock briefly to publish atomically using [`HomeImageCache`]'s
//!   existing pinned-image move / `EXDEV` sparse-copy primitives.

use std::io::{self, Read, Write};
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};

use guest_contracts::session_source::SessionSource;
use runner_host::lock::TryLock;
use runner_storage::session_archive::{
    ArchiveEncoding, HomeOwnerPolicy, SessionArchiveError, SessionArchiveExport,
    SessionArchiveImport, SessionExportRequest, SessionImportRequest, extract_ext4_session_files,
    import_session_archive_to_ext4_image, pack_extracted_session_archive,
};
use runner_types::ids::RunId;
use thiserror::Error;

use super::fs::{PinnedImage, move_noreplace, sparse_copy_pinned, sync_directory};
use super::metadata::HomeCacheMetadata;
use super::{CACHE_FORMAT_VERSION, HomeImageCache};
use crate::error::LifecycleError;
use crate::storage_fingerprints::StorageFingerprints;

/// Typed failure outcomes for [`HomeImageCache`] offline Session archive operations.
#[derive(Debug, Error)]
pub enum HomeArchiveError {
    /// Entry lock is held by an active Run, promotion, GC, or another archive operation.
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
    /// Archive format, Session validation, or offline ext4 error.
    #[error(transparent)]
    Archive(#[from] SessionArchiveError),
    /// Underlying lifecycle/cache storage error.
    #[error(transparent)]
    Lifecycle(#[from] LifecycleError),
    /// Host filesystem I/O error.
    #[error("home archive I/O error: {0}")]
    Io(String),
}

/// Parameters identifying an inactive [`HomeImageCache`] entry for offline Session archive export.
#[derive(Clone)]
pub struct HomeCacheExportTarget {
    /// Runner profile name for cache key scoping.
    pub profile_name: String,
    /// Thread/session reuse key for cache key scoping.
    pub reuse_key: String,
    /// Required logical ext4 image size in bytes.
    pub image_size_bytes: u64,
    /// Optional expected `sourceRunId` (cache generation); fails with `GenerationMismatch` on drift.
    pub expected_source_run_id: Option<RunId>,
    /// Selected native CLI Session identity to extract and validate.
    pub selected_session: SessionSource,
    /// Zstd compression parameters.
    pub encoding: ArchiveEncoding,
    /// Private local scratch directory for read-only extraction and validation staging.
    pub scratch_dir: PathBuf,
}

impl std::fmt::Debug for HomeCacheExportTarget {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HomeCacheExportTarget")
            .field("profile_name", &self.profile_name)
            .field("image_size_bytes", &self.image_size_bytes)
            .field("expected_source_run_id", &self.expected_source_run_id)
            .field("framework", &self.selected_session.framework_name())
            .field("encoding", &self.encoding)
            .finish_non_exhaustive()
    }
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
    /// Maximum single Session file byte size accepted on restore (default `DEFAULT_MAX_SESSION_BYTES`).
    pub max_session_bytes: u64,
    /// Private local scratch directory (outside `cache_dir`) where the archive is
    /// unpacked and formatted before acquiring the entry lock.
    pub scratch_dir: PathBuf,
}

impl HomeImageCache {
    /// Extract the selected native Session from an inactive cached Home under a brief entry lock,
    /// release the lock immediately, and stream a versionless single-Session `.tar.zst` to `writer`.
    pub async fn export_session_archive<W>(
        &self,
        target: &HomeCacheExportTarget,
        writer: W,
    ) -> Result<(SessionArchiveExport, W), HomeArchiveError>
    where
        W: Write + Send + 'static,
    {
        let extract_dir = self.extract_cached_session_under_lock(target).await?;
        let export_request = SessionExportRequest {
            selected_session: target.selected_session.clone(),
            encoding: target.encoding,
            scratch_dir: target.scratch_dir.clone(),
        };
        tokio::task::spawn_blocking(move || {
            let mut writer = writer;
            let exported =
                pack_extracted_session_archive(extract_dir.path(), &export_request, &mut writer)?;
            drop(extract_dir);
            Ok::<_, HomeArchiveError>((exported, writer))
        })
        .await
        .map_err(|error| {
            HomeArchiveError::Lifecycle(LifecycleError::Internal(format!(
                "session archive export task failed: {error}"
            )))
        })?
    }

    pub(super) async fn extract_cached_session_under_lock(
        &self,
        target: &HomeCacheExportTarget,
    ) -> Result<PrivateTempDir, HomeArchiveError> {
        let cache_key = self.scoped_cache_key(
            &target.profile_name,
            &target.reuse_key,
            target.image_size_bytes,
        );
        let entry_lock =
            match runner_host::lock::try_acquire_or_busy(self.entry_lock_path(&cache_key))
                .await
                .map_err(LifecycleError::from)?
            {
                TryLock::Acquired(guard) => guard,
                TryLock::Busy => return Err(HomeArchiveError::EntryBusy),
            };

        let paths = self.entry_paths(&cache_key);
        let metadata_path = paths.metadata();
        let metadata = match self.read_metadata_file(&metadata_path).await {
            Ok(meta) => meta,
            Err(LifecycleError::Io(err)) if err.kind() == io::ErrorKind::NotFound => {
                return Err(HomeArchiveError::NotFound);
            }
            Err(err) => {
                if let Some(actual) = detect_incompatible_metadata_format(&metadata_path).await {
                    return Err(HomeArchiveError::IncompatibleFormat {
                        expected: CACHE_FORMAT_VERSION,
                        actual,
                    });
                }
                return Err(HomeArchiveError::Lifecycle(err));
            }
        };

        // `read_metadata_file` already enforces `format_version == CACHE_FORMAT_VERSION`, and
        // `detect_incompatible_metadata_format` above translates any mismatch into `IncompatibleFormat`.
        if metadata.cache_scope != self.inner.cache_scope
            || metadata.profile_name != target.profile_name
            || metadata.reuse_key != target.reuse_key
            || metadata.current_image.len != target.image_size_bytes
        {
            return Err(HomeArchiveError::NotFound);
        }

        let source_run_id: RunId = metadata.image_generation.parse().map_err(|_| {
            HomeArchiveError::Lifecycle(LifecycleError::Internal(
                "invalid cached imageGeneration UUID".into(),
            ))
        })?;
        if let Some(expected) = target.expected_source_run_id
            && source_run_id != expected
        {
            return Err(HomeArchiveError::GenerationMismatch {
                expected,
                actual: metadata.image_generation,
            });
        }

        let image_path = paths
            .image(&metadata.image_generation)
            .ok_or(HomeArchiveError::NotFound)?;
        let expected_identity = metadata.current_image;
        let expected_size = target.image_size_bytes;
        let selected_session = target.selected_session.clone();
        let scratch_dir = target.scratch_dir.clone();

        tokio::task::spawn_blocking(move || {
            let _entry_lock = entry_lock;
            let pinned = match PinnedImage::open(&image_path, expected_size) {
                Ok(pin) => pin,
                Err(LifecycleError::Io(err)) if err.kind() == io::ErrorKind::NotFound => {
                    return Err(HomeArchiveError::NotFound);
                }
                Err(err) => return Err(HomeArchiveError::Lifecycle(err)),
            };
            if pinned.identity() != expected_identity {
                return Err(HomeArchiveError::Lifecycle(LifecycleError::Internal(
                    "cached home image identity drifted before export".into(),
                )));
            }
            let extract_dir = PrivateTempDir::new_in(&scratch_dir, ".session-export-")?;
            let src_file = pinned.clone_file_for_observation().map_err(|error| {
                HomeArchiveError::Io(format!("clone pinned home image fd: {error}"))
            })?;
            extract_ext4_session_files(src_file, &selected_session, extract_dir.path())?;
            // Revalidate while still holding the entry lock to prove the backing image did not change.
            pinned.validate_path(&image_path)?;
            Ok(extract_dir)
        })
        .await
        .map_err(|error| {
            HomeArchiveError::Lifecycle(LifecycleError::Internal(format!(
                "session extract task failed: {error}"
            )))
        })?
    }

    /// Restore a versionless single-Session `.tar.zst` archive from private R2 into a fresh
    /// cold-equivalent ext4 Home image at `target.image_size_bytes`, and publish it atomically
    /// into [`HomeImageCache`] for direct reuse.
    ///
    /// Decompression, `mkfs.ext4 -d`, and `fsync` run completely outside the entry lock inside
    /// `target.scratch_dir`. Any failure removes all staging artifacts and leaves no partial
    /// Home visible for reuse.
    pub async fn import_session_archive<R>(
        &self,
        target: HomeCacheImportTarget,
        reader: R,
    ) -> Result<SessionArchiveImport, HomeArchiveError>
    where
        R: Read + Send + 'static,
    {
        if target.image_size_bytes == 0 || !target.image_size_bytes.is_multiple_of(1024 * 1024) {
            return Err(HomeArchiveError::Archive(
                SessionArchiveError::InvalidInput(format!(
                    "target image_size_bytes ({}) must be a non-zero multiple of 1 MiB",
                    target.image_size_bytes
                )),
            ));
        }
        let target_completed_at = chrono::DateTime::parse_from_rfc3339(&target.completed_at)
            .map_err(|error| {
                HomeArchiveError::Archive(SessionArchiveError::InvalidInput(format!(
                    "invalid RFC 3339 completed_at timestamp: {error}"
                )))
            })?
            .with_timezone(&chrono::Utc);
        let canonical_completed_at =
            target_completed_at.to_rfc3339_opts(chrono::SecondsFormat::Millis, true);

        let import_request = SessionImportRequest {
            target_image_size_bytes: target.image_size_bytes,
            owner_policy: target.owner_policy,
            max_session_bytes: target.max_session_bytes,
            scratch_dir: target.scratch_dir.clone(),
        };
        let scratch_dir = target.scratch_dir.clone();

        // Unpack, validate, and format the fresh ext4 image offline inside a private 0o700
        // staging directory under `target.scratch_dir` (outside `cache_dir` so GC cannot race).
        let (imported, _staging_dir, staging_image_path) = tokio::task::spawn_blocking(move || {
            let staging_dir = PrivateTempDir::new_in(&scratch_dir, ".session-import-")?;
            let staging_image = staging_dir.path().join("home.ext4");
            let summary =
                import_session_archive_to_ext4_image(reader, &staging_image, &import_request)?;
            Ok::<_, SessionArchiveError>((summary, staging_dir, staging_image))
        })
        .await
        .map_err(|error| {
            HomeArchiveError::Lifecycle(LifecycleError::Internal(format!(
                "session archive import task failed: {error}"
            )))
        })?
        .map_err(HomeArchiveError::Archive)?;

        let cache_key = self.scoped_cache_key(
            &target.profile_name,
            &target.reuse_key,
            target.image_size_bytes,
        );
        let paths = self.entry_paths(&cache_key);

        let entry_lock =
            match runner_host::lock::try_acquire_or_busy(self.entry_lock_path(&cache_key))
                .await
                .map_err(LifecycleError::from)?
            {
                TryLock::Acquired(guard) => guard,
                TryLock::Busy => return Err(HomeArchiveError::EntryBusy),
            };

        let source_run_id = target.source_run_id;
        let generation = source_run_id.to_string();
        let candidate_path = paths.image(&generation).ok_or_else(|| {
            HomeArchiveError::Lifecycle(LifecycleError::Internal(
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
                return Err(HomeArchiveError::Lifecycle(LifecycleError::Io(io_err)));
            }
            Err(_) => {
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
                            return Err(HomeArchiveError::IncompatibleFormat {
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
                        return Err(HomeArchiveError::Lifecycle(LifecycleError::from(read_err)));
                    }
                }
            }
        };

        if let Some(prev) = &previous {
            if prev.image_generation == generation {
                return Ok(imported);
            }
            let prev_completed_at = chrono::DateTime::parse_from_rfc3339(&prev.last_completed_at)
                .map_err(|_| {
                    HomeArchiveError::Lifecycle(LifecycleError::Internal(
                        "invalid cached lastCompletedAt RFC 3339 timestamp".into(),
                    ))
                })?
                .with_timezone(&chrono::Utc);
            if prev_completed_at >= target_completed_at {
                return Err(HomeArchiveError::NewerGenerationPresent {
                    existing_generation: prev.image_generation.clone(),
                    existing_completed_at: prev.last_completed_at.clone(),
                });
            }
        }

        self.ensure_home_cache_entry_dir(&cache_key).await?;
        sync_directory(self.home_image_cache_dir()).await?;

        // Clear any uncommitted regular orphan image or metadata staging file left by an
        // interrupted prior import of this same generation so retries do not wedge on `EEXIST`.
        remove_regular_orphan(&candidate_path, "uncommitted orphan home image").await?;
        let tmp_metadata_path = paths.tmp_metadata(source_run_id);
        remove_regular_orphan(
            &tmp_metadata_path,
            "uncommitted orphan metadata staging file",
        )
        .await?;

        // Atomically move the verified ext4 image into the immutable generation path.
        // On cross-device `EXDEV`, reuse `HomeImageCache`'s pinned sparse-copy primitive.
        let pinned = match move_noreplace(&staging_image_path, &candidate_path) {
            Ok(()) => PinnedImage::open(&candidate_path, target.image_size_bytes)?,
            Err(error) if error.raw_os_error() == Some(libc::EXDEV) => {
                let staged_pin = PinnedImage::open(&staging_image_path, target.image_size_bytes)?;
                let entry_tmp = paths.tmp_image(RunId::new_v4());
                let mut tmp_cleanup = RemoveFileOnDrop::new(entry_tmp.clone());
                let mut copy_target = None;
                let copied_pin = sparse_copy_pinned(
                    &staged_pin,
                    &entry_tmp,
                    target.image_size_bytes,
                    &mut copy_target,
                    || Ok(()),
                )
                .await?;
                copied_pin.sync_owned(&entry_tmp, || ()).await?;
                move_noreplace(&entry_tmp, &candidate_path).map_err(|err| {
                    HomeArchiveError::Io(format!(
                        "publish imported home image {}: {err}",
                        candidate_path.display()
                    ))
                })?;
                tmp_cleanup.disarm();
                copied_pin
            }
            Err(error) => {
                return Err(HomeArchiveError::Io(format!(
                    "publish imported home image {}: {error}",
                    candidate_path.display()
                )));
            }
        };
        let mut candidate_cleanup = RemoveFileOnDrop::new(candidate_path.clone());

        sync_directory(paths.entry_dir()).await?;
        pinned.validate_path(&candidate_path)?;

        let metadata = HomeCacheMetadata {
            format_version: CACHE_FORMAT_VERSION,
            cache_scope: self.inner.cache_scope.clone(),
            profile_name: target.profile_name,
            reuse_key: target.reuse_key,
            image_generation: generation,
            last_completed_at: canonical_completed_at,
            current_image: pinned.identity(),
            storage_fingerprints: StorageFingerprints::default(),
        };
        let metadata_bytes = Self::serialize_metadata(&metadata)?;

        // Disarm unconditional drop cleanup before entering `write_metadata_bytes_with_progress`
        // so mid-commit cancellation cannot unlink an already-committed generation; on error,
        // remove `candidate_path` only when affirmatively proven uncommitted.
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
            drop(metadata_pin);
            let proved_uncommitted = match self.read_metadata_file(&paths.metadata()).await {
                Ok(committed) => committed.image_generation != metadata.image_generation,
                Err(LifecycleError::Io(io_err)) if io_err.kind() == io::ErrorKind::NotFound => true,
                Err(_) => false,
            };
            if proved_uncommitted {
                let _ = tokio::fs::remove_file(&candidate_path).await;
                let _ = tokio::fs::remove_file(&tmp_metadata_path).await;
            }
            return Err(HomeArchiveError::Lifecycle(error));
        }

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

async fn remove_regular_orphan(path: &Path, label: &str) -> Result<(), HomeArchiveError> {
    if let Ok(existing_meta) = tokio::fs::symlink_metadata(path).await
        && existing_meta.file_type().is_file()
    {
        match tokio::fs::remove_file(path).await {
            Ok(()) => {}
            Err(err) if err.kind() == io::ErrorKind::NotFound => {}
            Err(err) => {
                return Err(HomeArchiveError::Io(format!(
                    "remove {label} {}: {err}",
                    path.display()
                )));
            }
        }
    }
    Ok(())
}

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

pub(super) struct PrivateTempDir(PathBuf);

impl PrivateTempDir {
    fn new_in(parent: &Path, prefix: &str) -> Result<Self, SessionArchiveError> {
        if !parent.is_absolute()
            || !parent.components().all(|c| {
                matches!(
                    c,
                    std::path::Component::RootDir | std::path::Component::Normal(_)
                )
            })
        {
            return Err(SessionArchiveError::InvalidInput(
                "scratch_dir must be an absolute normalized directory path".into(),
            ));
        }
        let path = parent.join(format!("{prefix}{}", uuid::Uuid::new_v4()));
        std::fs::DirBuilder::new()
            .mode(0o700)
            .create(&path)
            .map_err(|error| SessionArchiveError::Io(format!("create scratch dir: {error}")))?;
        Ok(Self(path))
    }

    pub(super) fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for PrivateTempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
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
