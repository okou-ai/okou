//! Offline versionless Session archive export for [`HomeImageCache`].

use std::io::{self, Write};
use std::path::{Path, PathBuf};

use guest_contracts::session_source::SessionSource;
use runner_host::lock::TryLock;
use runner_storage::session_archive::{
    ScratchDir, SessionArchiveError, SessionArchiveExport, create_scratch_dir,
    extract_ext4_session_files, pack_extracted_session_archive,
};
use runner_types::ids::RunId;
use thiserror::Error;

use super::HomeImageCache;
use super::fs::PinnedImage;
use crate::error::LifecycleError;

/// Typed failure outcomes for [`HomeImageCache`] offline Session archive export.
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
#[derive(Clone, Debug)]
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
        let metadata = self
            .read_valid_metadata(
                &paths.metadata(),
                &target.profile_name,
                &target.reuse_key,
                target.image_size_bytes,
            )
            .await?
            .ok_or(HomeArchiveError::NotFound)?;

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
            extract_pinned_session(
                pinned,
                &image_path,
                &selected_session,
                &scratch_dir,
                u64::MAX,
            )
            .map(|(dir, _)| dir)
        })
        .await
        .map_err(|e| LifecycleError::Internal(format!("session extract task failed: {e}")))?
    }
}

/// Discard the extraction if checkout moved the image or a writer changed it.
/// Only the private copy survives into validation and compression.
pub(super) fn extract_pinned_session(
    pinned: PinnedImage,
    image_path: &Path,
    source: &SessionSource,
    scratch_dir: &Path,
    staging_bytes: u64,
) -> Result<(ScratchDir, u64), HomeArchiveError> {
    let extract_dir = create_scratch_dir(scratch_dir, ".session-export-")?;
    let copied = extract_ext4_session_files(
        pinned.clone_file_for_observation()?,
        source,
        extract_dir.path(),
        staging_bytes,
    )?;
    pinned.validate_path(image_path)?;
    Ok((extract_dir, copied))
}
