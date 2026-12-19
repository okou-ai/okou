//! Offline versionless Session archive export and atomic cold-Home import for [`HomeImageCache`].

use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

use guest_contracts::session_source::SessionSource;
use runner_host::lock::TryLock;
use runner_storage::session_archive::{
    HomeOwnerPolicy, ScratchDir, SessionArchiveError, SessionArchiveExport, SessionArchiveImport,
    SessionImportRequest, extract_ext4_session_files, import_session_archive_to_ext4_image,
    pack_extracted_session_archive,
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
    Io(#[from] io::Error),
}

/// Parameters identifying an inactive [`HomeImageCache`] entry for offline Session archive export.
#[derive(Clone)]
pub struct HomeCacheExportTarget {
    /// Runner profile name.
    pub profile_name: String,
    /// Thread/session reuse key.
    pub reuse_key: String,
    /// Required logical ext4 image size in bytes.
    pub image_size_bytes: u64,
    /// Optional expected `sourceRunId`; fails with `GenerationMismatch` on drift.
    pub expected_source_run_id: Option<RunId>,
    /// Selected native CLI Session identity to extract and validate.
    pub selected_session: SessionSource,
    /// Private local scratch directory for extraction and validation staging.
    pub scratch_dir: PathBuf,
}

impl std::fmt::Debug for HomeCacheExportTarget {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("HomeCacheExportTarget")
            .field("profile_name", &self.profile_name)
            .field("image_size_bytes", &self.image_size_bytes)
            .field("expected_source_run_id", &self.expected_source_run_id)
            .field("framework", &self.selected_session.framework_name())
            .finish_non_exhaustive()
    }
}

/// Parameters identifying the target [`HomeImageCache`] entry for a Session archive import.
#[derive(Clone, Debug)]
pub struct HomeCacheImportTarget {
    /// Runner profile name.
    pub profile_name: String,
    /// Thread/session reuse key.
    pub reuse_key: String,
    /// Verified predecessor Run UUID committed as `imageGeneration`.
    pub source_run_id: RunId,
    /// Required logical ext4 image size in bytes (non-zero multiple of 1 MiB).
    pub image_size_bytes: u64,
    /// RFC 3339 completion timestamp stored in committed cache metadata.
    pub completed_at: String,
    /// POSIX UID/GID applied inside the freshly formatted ext4 Home (`1000:1000` in production).
    pub owner_policy: HomeOwnerPolicy,
    /// Maximum single Session file byte size accepted on restore.
    pub max_session_bytes: u64,
    /// Private local scratch directory (outside `cache_dir`) for offline unpack and formatting.
    pub scratch_dir: PathBuf,
}

impl HomeImageCache {
    /// Extract the selected native Session under a brief entry lock, release the lock immediately,
    /// and stream a versionless single-Session `.tar.zst` to `writer`.
    pub async fn export_session_archive<W>(
        &self,
        target: &HomeCacheExportTarget,
        writer: W,
    ) -> Result<(SessionArchiveExport, W), HomeArchiveError>
    where
        W: Write + Send + 'static,
    {
        let extract_dir = self.extract_cached_session_under_lock(target).await?;
        let selected_session = target.selected_session.clone();
        let scratch_dir = target.scratch_dir.clone();
        tokio::task::spawn_blocking(move || {
            let mut writer = writer;
            let exported = pack_extracted_session_archive(
                extract_dir.path(),
                &selected_session,
                &scratch_dir,
                &mut writer,
            )?;
            drop(extract_dir);
            Ok::<_, HomeArchiveError>((exported, writer))
        })
        .await
        .map_err(|e| LifecycleError::Internal(format!("session archive export task failed: {e}")))?
    }

    pub(super) async fn extract_cached_session_under_lock(
        &self,
        target: &HomeCacheExportTarget,
    ) -> Result<ScratchDir, HomeArchiveError> {
        let cache_key = self.scoped_cache_key(
            &target.profile_name,
            &target.reuse_key,
            target.image_size_bytes,
        );
        let TryLock::Acquired(entry_lock) =
            runner_host::lock::try_acquire_or_busy(self.entry_lock_path(&cache_key))
                .await
                .map_err(LifecycleError::from)?
        else {
            return Err(HomeArchiveError::EntryBusy);
        };

        let paths = self.entry_paths(&cache_key);
        let metadata = match self
            .read_valid_metadata(
                &paths.metadata(),
                &target.profile_name,
                &target.reuse_key,
                target.image_size_bytes,
            )
            .await
        {
            Ok(Some(meta)) => meta,
            Ok(None) => return Err(HomeArchiveError::NotFound),
            Err(err) => {
                if let Ok(Some(actual)) = self.read_metadata_format_version(&paths.metadata()).await
                    && actual != CACHE_FORMAT_VERSION
                {
                    return Err(HomeArchiveError::IncompatibleFormat {
                        expected: CACHE_FORMAT_VERSION,
                        actual,
                    });
                }
                return Err(HomeArchiveError::Lifecycle(err));
            }
        };

        let source_run_id: RunId = metadata
            .image_generation
            .parse()
            .map_err(|_| LifecycleError::Internal("invalid cached imageGeneration UUID".into()))?;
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
            let pinned = PinnedImage::open(&image_path, expected_size)?;
            if pinned.identity() != expected_identity {
                return Err(LifecycleError::Internal(
                    "cached home image identity drifted before export".into(),
                )
                .into());
            }
            let extract_dir = ScratchDir::new_in(&scratch_dir, ".session-export-")?;
            extract_ext4_session_files(
                pinned.clone_file_for_observation()?,
                &selected_session,
                extract_dir.path(),
            )?;
            pinned.validate_path(&image_path)?;
            Ok(extract_dir)
        })
        .await
        .map_err(|e| LifecycleError::Internal(format!("session extract task failed: {e}")))?
    }

    /// Restore a versionless single-Session `.tar.zst` archive from private R2 into a fresh
    /// cold-equivalent ext4 Home image and publish it atomically into [`HomeImageCache`].
    pub async fn import_session_archive<R>(
        &self,
        target: HomeCacheImportTarget,
        reader: R,
    ) -> Result<SessionArchiveImport, HomeArchiveError>
    where
        R: Read + Send + 'static,
    {
        if target.image_size_bytes == 0 || !target.image_size_bytes.is_multiple_of(1024 * 1024) {
            return Err(SessionArchiveError::InvalidInput(format!(
                "target image_size_bytes ({}) must be a non-zero multiple of 1 MiB",
                target.image_size_bytes
            ))
            .into());
        }
        let target_completed_at = chrono::DateTime::parse_from_rfc3339(&target.completed_at)
            .map_err(|e| {
                SessionArchiveError::InvalidInput(format!("invalid RFC 3339 completed_at: {e}"))
            })?
            .with_timezone(&chrono::Utc);
        let canonical_completed_at =
            target_completed_at.to_rfc3339_opts(chrono::SecondsFormat::Millis, true);

        let staging_dir = ScratchDir::new_in(&target.scratch_dir, ".session-import-")?;
        let staging_image_path = staging_dir.path().join("home.ext4");
        let import_request = SessionImportRequest {
            target_image_size_bytes: target.image_size_bytes,
            owner_policy: target.owner_policy,
            max_session_bytes: target.max_session_bytes,
            scratch_dir: target.scratch_dir.clone(),
        };
        let imported =
            import_session_archive_to_ext4_image(reader, &staging_image_path, &import_request)
                .await?;

        let cache_key = self.scoped_cache_key(
            &target.profile_name,
            &target.reuse_key,
            target.image_size_bytes,
        );
        let paths = self.entry_paths(&cache_key);
        let TryLock::Acquired(entry_lock) =
            runner_host::lock::try_acquire_or_busy(self.entry_lock_path(&cache_key))
                .await
                .map_err(LifecycleError::from)?
        else {
            return Err(HomeArchiveError::EntryBusy);
        };

        let source_run_id = target.source_run_id;
        let generation = source_run_id.to_string();
        let candidate_path = paths
            .image(&generation)
            .ok_or_else(|| LifecycleError::Internal("invalid imported image generation".into()))?;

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
            Err(LifecycleError::Io(err)) => return Err(LifecycleError::Io(err).into()),
            Err(_) => {
                if let Some(ver) = self.read_metadata_format_version(&paths.metadata()).await?
                    && ver > CACHE_FORMAT_VERSION
                {
                    return Err(HomeArchiveError::IncompatibleFormat {
                        expected: CACHE_FORMAT_VERSION,
                        actual: ver,
                    });
                }
                None
            }
        };

        if let Some(prev) = &previous {
            if prev.image_generation == generation {
                return Ok(imported);
            }
            let prev_completed_at = chrono::DateTime::parse_from_rfc3339(&prev.last_completed_at)
                .map_err(|_| {
                    LifecycleError::Internal("invalid cached lastCompletedAt timestamp".into())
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

        let tmp_metadata_path = paths.tmp_metadata(source_run_id);
        remove_regular_orphan(&candidate_path).await?;
        remove_regular_orphan(&tmp_metadata_path).await?;

        let pinned = self
            .publish_staged_image(
                &staging_image_path,
                &candidate_path,
                &paths,
                target.image_size_bytes,
            )
            .await?;
        if let Err(err) = sync_directory(paths.entry_dir())
            .await
            .and_then(|()| pinned.validate_path(&candidate_path).map(|_| ()))
        {
            let _ = tokio::fs::remove_file(&candidate_path).await;
            return Err(err.into());
        }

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
            return Err(error.into());
        }

        if let Some(prev) = &previous {
            let _ = self
                .retire_previous_generation_image(&cache_key, prev, &candidate_path)
                .await;
        }
        drop(entry_lock);
        drop(staging_dir);
        Ok(imported)
    }

    async fn publish_staged_image(
        &self,
        staging_image_path: &Path,
        candidate_path: &Path,
        paths: &super::entry::CacheEntryPaths,
        image_size_bytes: u64,
    ) -> Result<PinnedImage, HomeArchiveError> {
        match move_noreplace(staging_image_path, candidate_path) {
            Ok(()) => Ok(PinnedImage::open(candidate_path, image_size_bytes)?),
            Err(error) if error.raw_os_error() == Some(libc::EXDEV) => {
                let staged_pin = PinnedImage::open(staging_image_path, image_size_bytes)?;
                let entry_tmp = paths.tmp_image(RunId::new_v4());
                let mut copy_target = None;
                let res: Result<PinnedImage, HomeArchiveError> = async {
                    let copied = sparse_copy_pinned(
                        &staged_pin,
                        &entry_tmp,
                        image_size_bytes,
                        &mut copy_target,
                        || Ok(()),
                    )
                    .await?;
                    copied.sync_owned(&entry_tmp, || ()).await?;
                    move_noreplace(&entry_tmp, candidate_path)?;
                    Ok(copied)
                }
                .await;
                if res.is_err() {
                    drop(copy_target);
                    let _ = tokio::fs::remove_file(&entry_tmp).await;
                }
                res
            }
            Err(error) => Err(error.into()),
        }
    }
}

async fn remove_regular_orphan(path: &Path) -> Result<(), HomeArchiveError> {
    if tokio::fs::symlink_metadata(path)
        .await
        .is_ok_and(|meta| meta.file_type().is_file())
        && let Err(err) = tokio::fs::remove_file(path).await
        && err.kind() != io::ErrorKind::NotFound
    {
        return Err(err.into());
    }
    Ok(())
}
