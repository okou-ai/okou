//! Protect only GC-selected Thread Homes. Selection and deletion are separate
//! locked turns. Neither the offline reader nor HTTP owns a GC or entry lock.

use std::collections::VecDeque;
use std::fs::File;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use runner_host::lock::{TryLock, try_acquire_or_busy};
use runner_provider::{SessionBackupWriter, SessionPutResult, SessionUpload};
use runner_storage::session_archive::{
    MAX_EXTRACTED_SESSION_BYTES, ScratchDir, SessionArchiveExport, create_scratch_dir,
    pack_extracted_session_archive,
};
use runner_types::ids::RunId;
use tokio::time::Instant;
use uuid::Uuid;

use super::archive::extract_pinned_session;
use super::fs::{PinnedImage, remove_home_cache_path_if_exists};
use super::gc::GcCandidate;
use super::metadata::HomeCacheMetadata;
use super::metadata::{MetadataReader, parse_home_cache_metadata};
use super::{GIB, HomeImageCache};

const BACKOFF: Duration = Duration::from_secs(60);
const BACKUP_BUDGET: Duration = Duration::from_secs(45);

pub(super) struct BackupPolicy {
    writer: SessionBackupWriter,
    failed: Mutex<VecDeque<(RunId, Instant, BackupResult)>>,
    pub(super) resume_at: Mutex<Option<String>>,
}

impl HomeImageCache {
    /// Attach the API Runner's collector to its shared Home cache.
    #[must_use]
    pub fn with_session_backup(mut self, writer: SessionBackupWriter) -> Self {
        self.session_backup = Some(Arc::new(BackupPolicy {
            writer,
            failed: Mutex::default(),
            resume_at: Mutex::default(),
        }));
        self
    }
}

impl BackupPolicy {
    pub(super) fn recent_failure(&self, producer: RunId) -> Option<BackupResult> {
        self.failed
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .iter()
            .rev()
            .find_map(|(id, at, result)| {
                (*id == producer && at.elapsed() < BACKOFF).then_some(*result)
            })
    }

    fn failed(&self, producer: RunId, result: BackupResult) {
        let mut failed = self
            .failed
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if failed.len() == 128 {
            failed.pop_front();
        }
        failed.push_back((producer, Instant::now(), result));
    }
}

pub(super) struct BackupJob {
    key: String,
    metadata: HomeCacheMetadata,
    thread_id: Uuid,
    pub(super) producer: RunId,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum BackupResult {
    Committed,
    Conflict,
    Failed,
    Skipped,
}

struct Archive {
    dir: ScratchDir,
    export: SessionArchiveExport,
}

#[derive(Default)]
struct Transfer {
    bytes: u64,
    grants: u8,
    puts: u8,
}

impl BackupJob {
    /// Called under the entry lock after the existing physical GC check.
    pub(super) fn select(
        cache: &HomeImageCache,
        candidate: &GcCandidate,
        bytes: &[u8],
    ) -> Option<Self> {
        let key = &candidate.cache_key;
        let metadata =
            parse_home_cache_metadata(bytes, &cache.home_image_cache_metadata(key), &mut MetadataReader::Recheck).ok()?;
        metadata.session_source.as_ref()?;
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

    /// The metadata commit must still name exactly the observed source. A
    /// checkout revokes it before moving an image into a writable Guest.
    pub(super) async fn still_current(&self, cache: &HomeImageCache) -> bool {
        MetadataReader::Recheck
            .read(&cache.home_image_cache_metadata(&self.key))
            .await
            .is_ok_and(|m| m == self.metadata)
            && cache
                .metadata_matches_current_image(&self.key, &self.metadata)
                .await
    }

    async fn revalidate(&self, cache: &HomeImageCache) -> bool {
        let Ok(TryLock::Acquired(_entry)) =
            try_acquire_or_busy(cache.entry_lock_path(&self.key)).await
        else {
            return false;
        };
        self.still_current(cache).await && cache.background_gc.is_active()
    }

    pub(super) async fn run(&self, cache: &HomeImageCache) -> BackupResult {
        let Some(policy) = &cache.session_backup else {
            return BackupResult::Skipped;
        };
        if !cache.background_gc.is_active() || policy.recent_failure(self.producer).is_some() {
            return BackupResult::Skipped;
        }
        // One scratch allocation and transfer per shared cache, including
        // overlapping Runner process generations. Never wait for another writer.
        let Ok(TryLock::Acquired(_slot)) =
            try_acquire_or_busy(cache.inner.lock_dir.join("home-session-backup.lock")).await
        else {
            return BackupResult::Skipped;
        };
        let started = Instant::now();
        let mut transfer = Transfer::default();
        let result = self.protect(cache, policy, started, &mut transfer).await;
        if matches!(result, BackupResult::Failed | BackupResult::Conflict) {
            policy.failed(self.producer, result);
        }
        tracing::info!(
            ?result,
            archive_bytes = transfer.bytes,
            grant_requests = transfer.grants,
            put_requests = transfer.puts,
            elapsed_ms = started.elapsed().as_millis() as u64,
            "home cache session backup completed"
        );
        result
    }

    async fn protect(
        &self,
        cache: &HomeImageCache,
        policy: &BackupPolicy,
        started: Instant,
        transfer: &mut Transfer,
    ) -> BackupResult {
        let Some(source) = self.metadata.session_source.clone() else {
            return BackupResult::Skipped;
        };
        // Extraction and verification each stage bounded files (including a
        // possible SQLite WAL). Do not start staging on an exhausted device.
        let root = cache.home_image_cache_dir().join(".session-backup");
        // The writer slot owns this private namespace across process restarts.
        // Reap staging left by an interrupted predecessor before sizing work.
        if remove_home_cache_path_if_exists(&root).await.is_err() {
            return BackupResult::Failed;
        }
        let scratch = self
            .metadata
            .current_image
            .len
            .min(MAX_EXTRACTED_SESSION_BYTES)
            * 4
            + GIB;
        if !cache
            .fs_stats()
            .await
            .is_ok_and(|s| s.available_bytes >= scratch)
        {
            return BackupResult::Failed;
        }
        let paths = cache.entry_paths(&self.key);
        let Some(image) = paths.image(&self.metadata.image_generation) else {
            return BackupResult::Skipped;
        };
        let pin = {
            let Ok(TryLock::Acquired(_entry)) =
                try_acquire_or_busy(cache.entry_lock_path(&self.key)).await
            else {
                return BackupResult::Skipped;
            };
            if !self.still_current(cache).await || !cache.background_gc.is_active() {
                return BackupResult::Skipped;
            }
            let Ok(pin) = PinnedImage::open(&image, self.metadata.current_image.len) else {
                return BackupResult::Failed;
            };
            if pin.identity() != self.metadata.current_image {
                return BackupResult::Skipped;
            }
            pin
        };
        #[cfg(test)]
        if let Some(gate) = &cache.backup_pinned_test_gate {
            gate.enter_and_wait().await;
        }
        // Join accepted blocking work even if the soft deadline expires. A
        // moved or written inode invalidates the private extraction.
        let packed = tokio::task::spawn_blocking(move || {
            runner_host::host_file::ensure_dir(
                &root,
                runner_host::host_file::DirMode::Private,
                "session backup scratch",
            )
            .ok()?;
            let dir = create_scratch_dir(&root, "work-").ok()?;
            let extracted = extract_pinned_session(pin, &image, &source, dir.path()).ok()?;
            let mut file = File::create_new(dir.path().join("archive")).ok()?;
            let export =
                pack_extracted_session_archive(extracted.path(), &source, dir.path(), &mut file)
                    .ok()?;
            Some(Archive { dir, export })
        })
        .await;
        let Ok(Some(archive)) = packed else {
            return BackupResult::Failed;
        };
        transfer.bytes = archive.export.compressed_bytes;
        let Some(remaining) = BACKUP_BUDGET.checked_sub(started.elapsed()) else {
            return BackupResult::Failed;
        };
        tokio::time::timeout(
            remaining,
            self.upload(cache, &policy.writer, &archive, transfer),
        )
        .await
        .unwrap_or(BackupResult::Failed)
    }

    async fn upload(
        &self,
        cache: &HomeImageCache,
        writer: &SessionBackupWriter,
        archive: &Archive,
        transfer: &mut Transfer,
    ) -> BackupResult {
        for _ in 0..2 {
            if !self.revalidate(cache).await {
                return BackupResult::Skipped;
            }
            transfer.grants += 1;
            let Some(grant) = writer
                .authorize(
                    self.thread_id,
                    &self.metadata.profile_name,
                    self.producer,
                    transfer.bytes,
                    &archive.export.compressed_sha256,
                )
                .await
            else {
                return BackupResult::Failed;
            };
            let SessionUpload::Conditional(put) = grant else {
                return BackupResult::Committed;
            };
            let Ok(file) = tokio::fs::File::open(archive.dir.path().join("archive")).await else {
                return BackupResult::Failed;
            };
            if !self.revalidate(cache).await {
                return BackupResult::Skipped;
            }
            transfer.puts += 1;
            match put.put(file).await {
                SessionPutResult::Committed => return BackupResult::Committed,
                SessionPutResult::Conflict => return BackupResult::Conflict,
                SessionPutResult::Uncertain => continue,
                SessionPutResult::Failed => return BackupResult::Failed,
            }
        }
        BackupResult::Failed
    }
}
