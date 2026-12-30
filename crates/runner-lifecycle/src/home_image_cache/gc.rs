use std::fs::File;
use std::io::Write;
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::time::{Duration, Instant, SystemTime};

use nix::fcntl::Flock;
use tokio::fs;
use tracing::{info, warn};

use crate::error::{LifecycleError, LifecycleResult};
use runner_host::home_observation::{
    HomeObservation, HomeObservationKind, HomeObservationLocalDetails, HomeObservationOutcome,
};
use runner_types::types::MAX_HELD_HOME_STATES;

use super::HomeImageCache;
use super::entry::{CacheEntryPaths, is_cache_key_name};
use super::fs::{
    cache_entry_dir_is_dir, entry_file_type_is_dir, is_home_tmp_path_name,
    remove_home_cache_path_if_exists,
};
use super::gc_metadata::read_gc_metadata_file;
use super::gc_pressure::{GcContinuation, GcTarget, HomeCacheReclaimStatus, MAX_BACKUP_ATTEMPTS};
use super::io_context::with_path;

/// The image allocation is a ranking hint. Only selected entries are measured in full.
pub(super) struct GcCandidate {
    pub(super) cache_key: String,
    pub(super) image_generation: String,
    pub(super) image_bytes: u64,
    pub(super) prospective_cleanup_bytes: u64,
    file_dev: u64,
    file_ino: u64,
    pub(super) last_completed_at: String,
}

#[derive(Clone)]
struct GcCacheEntry {
    cache_key: String,
    paths: CacheEntryPaths,
}

fn cleanup_reason(name: &str, committed_generation: Option<&str>) -> Option<&'static str> {
    if is_home_tmp_path_name(name) {
        return Some("temporary_path");
    }
    // Without a known generation, retain all image files.
    (super::entry::image_generation(name)? != committed_generation?).then_some("orphan_generation")
}

impl GcCacheEntry {
    /// Keep the directory check, bounded read and image stat on one worker,
    /// including when a deletion guard is already held.
    async fn observe(self) -> Option<(GcCandidate, Vec<u8>)> {
        tokio::task::spawn_blocking(move || {
            if !std::fs::symlink_metadata(self.paths.entry_dir())
                .ok()?
                .is_dir()
            {
                return None;
            }
            let (metadata, bytes) = read_gc_metadata_file(&self.paths.metadata()).ok()?;
            let image = self.paths.image(&metadata.image_generation)?;
            let file_metadata = std::fs::symlink_metadata(image).ok()?;
            metadata.validate_current_image(&file_metadata).ok()?;
            let candidate = GcCandidate::from_observation(
                self.cache_key,
                file_metadata,
                metadata.last_completed_at,
                metadata.image_generation,
            );
            Some((candidate, bytes))
        })
        .await
        .ok()?
    }

    async fn is_clean(&self, generation: &str) -> std::io::Result<bool> {
        let mut files = fs::read_dir(self.paths.entry_dir()).await?;
        while let Some(file) = files.next_entry().await? {
            if let Some(name) = file.file_name().to_str()
                && cleanup_reason(name, Some(generation)).is_some()
            {
                return Ok(false);
            }
        }
        Ok(true)
    }
}

pub(super) struct GcInventory {
    pre_cleanup_freed_bytes: u64,
    pub(super) candidates: Vec<GcCandidate>,
    pub(super) revocations_at_start: usize,
}

impl GcInventory {
    fn begin(cache: &HomeImageCache) -> Self {
        Self {
            pre_cleanup_freed_bytes: 0,
            candidates: Vec::new(),
            revocations_at_start: cache.checkout_revocations(),
        }
    }
}

#[derive(Default)]
struct GcEntryInventory {
    pre_cleanup_freed_bytes: u64,
    candidate: Option<GcCandidate>,
}

enum GcWholeEntryReason {
    Stale,
    Unusable(String),
}

enum GcEntryLock {
    Live(Flock<File>),
    DryRun(Option<Flock<File>>),
}

#[cfg(test)]
#[derive(Clone)]
pub(super) struct GcInventoryTestGate {
    after_entries: usize,
    armed: std::sync::Arc<std::sync::atomic::AtomicBool>,
    entered: std::sync::Arc<tokio::sync::Notify>,
    release: std::sync::Arc<tokio::sync::Semaphore>,
}

// Release the host lock before handing the local turn to a waiting allocator.
struct RoutineTurn<'a> {
    lock: Flock<File>,
    _local: tokio::sync::MutexGuard<'a, ()>,
}

fn routine_gc_is_due(
    completion_marker: &File,
    minimum_interval: Duration,
) -> std::io::Result<bool> {
    // Only successful routine maintenance writes the held collector file.
    let marker = completion_marker.metadata()?;
    Ok(marker.len() == 0
        || SystemTime::now()
            .duration_since(marker.modified()?)
            .unwrap_or_default()
            >= minimum_interval)
}

impl GcCandidate {
    fn from_observation(
        cache_key: String,
        file_metadata: std::fs::Metadata,
        last_completed_at: String,
        image_generation: String,
    ) -> Self {
        Self {
            cache_key,
            image_generation,
            image_bytes: super::fs::allocated_bytes(&file_metadata),
            prospective_cleanup_bytes: 0,
            file_dev: file_metadata.dev(),
            file_ino: file_metadata.ino(),
            last_completed_at,
        }
    }

    fn same_current_image(&self, other: &Self) -> bool {
        self.file_dev == other.file_dev
            && self.file_ino == other.file_ino
            && self.image_generation == other.image_generation
            && self.last_completed_at == other.last_completed_at
    }
}

fn removal_observation(
    key: &str,
    generation: Option<&str>,
    allocated: u64,
    outcome: HomeObservationOutcome,
    reason: &str,
) -> HomeObservation {
    let mut observation = HomeObservation::new(HomeObservationKind::Removal, outcome);
    observation.cache_key = Some(key.to_owned());
    observation.image_generation = generation.map(str::to_owned);
    observation.allocated_bytes = Some(allocated);
    observation.reason = Some(reason.to_owned());
    observation
}

impl HomeImageCache {
    pub(super) fn checkout_revocations(&self) -> usize {
        self.inner
            .checkout_revocations
            .load(std::sync::atomic::Ordering::Relaxed)
    }

    pub(super) fn observe_removal(
        &self,
        key: &str,
        generation: Option<&str>,
        allocated: u64,
        outcome: HomeObservationOutcome,
        reason: &str,
    ) {
        self.observe_home(removal_observation(
            key, generation, allocated, outcome, reason,
        ));
    }

    #[cfg(any(test, feature = "test-support"))]
    pub(super) async fn total_cache_allocated_bytes(&self) -> LifecycleResult<u64> {
        super::fs::measured_entry_bytes(self.home_image_cache_dir()).await
    }

    pub async fn gc(&self, dry_run: bool) -> LifecycleResult<u64> {
        let cache = self.clone();
        self.inner
            .checkout_io
            .spawn(async move {
                let result = cache.collect_home_cache(dry_run).await;
                if let Err(error) = &result {
                    tracing::warn!(%error, dry_run, "accepted home cache collection failed");
                }
                result
            })
            .await
            .map_err(|error| {
                LifecycleError::Internal(format!("home collection task failed: {error}"))
            })?
    }

    pub async fn try_routine_gc(&self, minimum_interval: Duration) -> LifecycleResult<Option<u64>> {
        let Some(mut turn) = self.routine_turn(minimum_interval).await? else {
            return Ok(None);
        };

        #[cfg(any(test, feature = "test-support"))]
        if let Some((entered, release)) = &self.routine_gc_test_gate {
            entered.notify_one();
            release
                .acquire()
                .await
                .expect("routine GC gate closed")
                .forget();
        }
        let inventory_started = Instant::now();
        let inventory = self
            .gc_inventory(false, || self.background_gc.is_active())
            .await?;
        if !self.background_gc.is_active() {
            return Ok(None);
        }
        let inventory_duration = inventory_started.elapsed();
        let entry_count = inventory.candidates.len();
        let mut freed_bytes = inventory.pre_cleanup_freed_bytes;

        let stats = self.fs_stats().await?;
        let pressure = self.pressure_thresholds(stats);
        // The low watermark only starts new work. A probe accepted during
        // discovery already has a target, even if cleanup freed some space.
        let space_target = (pressure.reserve_feasible
            && stats.available_bytes < pressure.low_free_bytes)
            .then_some(pressure.high_free_bytes)
            .or_else(|| self.inner.pressure_reclamation.queued_probe_target());
        let over_limit = entry_count > MAX_HELD_HOME_STATES;
        if let Some(required) = space_target {
            // Offer the completed scan before a queued probe can start discovery.
            // Release both collector guards before waiting for the shared sweep.
            let sweep = self.start_routine_pressure(required, inventory, minimum_interval);
            drop(turn);
            let outcome = sweep.await?;
            if matches!(
                outcome.status,
                HomeCacheReclaimStatus::BackgroundStopped | HomeCacheReclaimStatus::Contended
            ) {
                return Ok(None);
            }
            freed_bytes = freed_bytes.saturating_add(outcome.removed_allocated_bytes);
            let Some(resumed) = self.routine_turn(minimum_interval).await? else {
                return Ok(None);
            };
            turn = resumed;
        } else if over_limit && !self.inner.pressure_reclamation.recovering_space() {
            let Some((resumed, removed)) = self
                .reclaim_surplus(turn, inventory, minimum_interval)
                .await?
            else {
                return Ok(None);
            };
            turn = resumed;
            freed_bytes = freed_bytes.saturating_add(removed);
        }
        if !self.background_gc.is_active() {
            return Ok(None);
        }
        turn.lock.write_all(b"\0")?;
        info!(
            entry_count,
            inventory_us = inventory_duration.as_micros() as u64,
            budget_gc = space_target.is_some() || over_limit,
            freed_bytes,
            "home image cache routine GC completed"
        );
        Ok(Some(freed_bytes))
    }

    async fn reclaim_surplus<'a>(
        &'a self,
        mut turn: RoutineTurn<'a>,
        inventory: GcInventory,
        minimum_interval: Duration,
    ) -> LifecycleResult<Option<(RoutineTurn<'a>, u64)>> {
        let mut continuation = GcContinuation::count_only(self, inventory);
        let mut attempts = 0;
        let mut removed = 0_u64;
        loop {
            #[cfg(any(test, feature = "test-support"))]
            if let Some(gate) = &self.pressure_turn_test_gate {
                gate.enter_and_wait().await;
            }
            let (outcome, backup) = self
                .reclaim_gc_turn(
                    &mut continuation,
                    || {
                        if self.background_gc.is_active() {
                            GcTarget::CountOnly
                        } else {
                            GcTarget::Inactive
                        }
                    },
                    false,
                    "entry_count",
                )
                .await?;
            if outcome.status == HomeCacheReclaimStatus::BackgroundStopped {
                return Ok(None);
            }
            removed = removed.saturating_add(outcome.removed_allocated_bytes);
            info!(reason = "entry_count", status = ?outcome.status,
                    available_before = outcome.available_before, available_after = outcome.available_after,
                    victim_attempts = outcome.victim_attempts, "home cache routine reclaim turn completed");
            if outcome.status != HomeCacheReclaimStatus::BudgetExhausted {
                break;
            }
            if attempts == MAX_BACKUP_ATTEMPTS
                && let Some(next) = backup.as_ref()
            {
                if removed == 0 {
                    *self
                        .inner
                        .count_gc_resume_generation
                        .lock()
                        .unwrap_or_else(std::sync::PoisonError::into_inner) =
                        Some(next.candidate.image_generation.clone());
                }
                break;
            }
            drop(turn);
            if let Some(selected) = backup {
                attempts += 1;
                continuation.stage(self, selected).await;
            }
            #[cfg(any(test, feature = "test-support"))]
            if let Some(gate) = &self.pressure_turn_test_gate {
                gate.enter_and_wait().await;
            }
            tokio::task::yield_now().await;
            let Some(resumed) = self.routine_turn(minimum_interval).await? else {
                return Ok(None);
            };
            turn = resumed;
            if self.inner.pressure_reclamation.recovering_space() {
                break;
            }
            // Another collector can satisfy the quota during any yield.
            let Some(live) = self
                .gc_candidates(|| self.background_gc.is_active())
                .await?
            else {
                return Ok(None);
            };
            continuation.refresh_count(live);
        }
        Ok(Some((turn, removed)))
    }

    async fn routine_turn(
        &self,
        minimum_interval: Duration,
    ) -> LifecycleResult<Option<RoutineTurn<'_>>> {
        if !self.background_gc.is_active() {
            return Ok(None);
        }
        let Ok(turn) = self.inner.pressure_reclamation.turn.try_lock() else {
            return Ok(None);
        };
        Ok(self
            .try_gc_lock(Some(minimum_interval))
            .await?
            .map(|lock| RoutineTurn { lock, _local: turn }))
    }

    pub(super) async fn try_gc_lock(
        &self,
        minimum_interval: Option<Duration>,
    ) -> LifecycleResult<Option<Flock<File>>> {
        let runner_host::lock::TryLock::Acquired(lock) =
            runner_host::lock::try_acquire_or_busy(self.routine_gc_lock_path()).await?
        else {
            return Ok(None);
        };
        if let Some(interval) = minimum_interval
            && !routine_gc_is_due(&lock, interval)?
        {
            return Ok(None);
        }
        Ok(Some(lock))
    }

    #[cfg(test)]
    pub(super) fn with_gc_inventory_test_gate(
        mut self,
        after_entries: usize,
        entered: std::sync::Arc<tokio::sync::Notify>,
        release: std::sync::Arc<tokio::sync::Semaphore>,
    ) -> Self {
        self.gc_inventory_test_gate = Some(GcInventoryTestGate {
            after_entries,
            armed: std::sync::Arc::new(std::sync::atomic::AtomicBool::new(true)),
            entered,
            release,
        });
        self
    }

    async fn collect_home_cache(&self, dry_run: bool) -> LifecycleResult<u64> {
        let Some(mut routine) = self.try_gc_lock(None).await? else {
            return Ok(0);
        };
        let inventory = self.gc_inventory(dry_run, || true).await?;
        let stats = self.fs_stats().await?;
        let pressure = self.pressure_thresholds(stats);
        let prospective = if dry_run {
            inventory.pre_cleanup_freed_bytes
        } else {
            0
        };
        // Preview the trigger after prospective cleanup too. Live decisions
        // still use only actual stats queried after physical cleanup.
        let decision_available = stats
            .available_bytes
            .saturating_add(prospective)
            .min(stats.total_bytes);
        let required = (pressure.reserve_feasible && decision_available < pressure.low_free_bytes)
            .then_some(pressure.high_free_bytes);
        let reason = if required.is_some() {
            "filesystem_pressure"
        } else {
            "entry_count"
        };
        let mut removed = inventory.pre_cleanup_freed_bytes;
        let mut continuation = GcContinuation::new(inventory, prospective);
        let mut attempts = 0;
        loop {
            let (outcome, backup) = self
                .reclaim_gc_turn(
                    &mut continuation,
                    || required.map_or(GcTarget::CountOnly, GcTarget::FreeBytes),
                    dry_run,
                    reason,
                )
                .await?;
            removed = removed.saturating_add(outcome.removed_allocated_bytes);
            if required.is_some() || outcome.victim_attempts > 0 {
                tracing::info!(reason, status = ?outcome.status, dry_run,
                    available_before = outcome.available_before, available_after = outcome.available_after,
                    victim_attempts = outcome.victim_attempts, "home cache reclaim turn completed");
            }
            if outcome.status != HomeCacheReclaimStatus::BudgetExhausted {
                return Ok(removed);
            }
            if let Some(selected) = backup {
                if attempts == MAX_BACKUP_ATTEMPTS {
                    return Ok(removed);
                }
                attempts += 1;
                drop(routine);
                continuation.stage(self, selected).await;
                let Some(guard) = self.try_gc_lock(None).await? else {
                    return Ok(removed);
                };
                routine = guard;
                if required.is_none()
                    && let Some(live) = self.gc_candidates(|| true).await?
                {
                    continuation.refresh_count(live);
                }
            }
            tokio::task::yield_now().await;
        }
    }

    #[cfg(test)]
    async fn pause_gc_inventory_for_test(&self, entries_seen: usize) {
        if let Some(gate) = &self.gc_inventory_test_gate
            && entries_seen == gate.after_entries
            && gate.armed.swap(false, std::sync::atomic::Ordering::Relaxed)
        {
            gate.entered.notify_one();
            gate.release
                .acquire()
                .await
                .expect("GC inventory gate closed")
                .forget();
        }
    }

    async fn gc_inventory(
        &self,
        dry_run: bool,
        active: impl Fn() -> bool,
    ) -> LifecycleResult<GcInventory> {
        let mut inventory = GcInventory::begin(self);
        if !active() {
            return Ok(inventory);
        }
        let Some(mut entries) = self.gc_cache_entry_reader().await? else {
            return Ok(inventory);
        };
        #[cfg(test)]
        let mut entries_seen = 0;
        while let Some(entry) =
            Self::next_gc_cache_entry(&mut entries, self.home_image_cache_dir()).await?
        {
            if !active() {
                break;
            }
            // Only a confirmed clean directory can skip the lock. On a
            // potential mutation or read error, rescan under the entry guard.
            let candidate = entry.clone().observe().await.map(|(current, _)| current);
            let clean = match &candidate {
                Some(current) => entry
                    .is_clean(&current.image_generation)
                    .await
                    .unwrap_or(false),
                None => false,
            };
            let entry_inventory = if !clean
                && active()
                && let Some(lock) = self.try_lock_gc_cache_entry(&entry, dry_run).await?
            {
                if !active() {
                    break;
                }
                self.gc_locked_cache_entry(&entry, dry_run, lock).await?
            } else {
                GcEntryInventory {
                    candidate,
                    ..GcEntryInventory::default()
                }
            };
            inventory.pre_cleanup_freed_bytes = inventory
                .pre_cleanup_freed_bytes
                .saturating_add(entry_inventory.pre_cleanup_freed_bytes);
            if let Some(mut candidate) = entry_inventory.candidate {
                if dry_run {
                    candidate.prospective_cleanup_bytes = entry_inventory.pre_cleanup_freed_bytes;
                }
                inventory.candidates.push(candidate);
            }
            #[cfg(test)]
            {
                entries_seen += 1;
                self.pause_gc_inventory_for_test(entries_seen).await;
            }
        }
        Ok(inventory)
    }

    async fn gc_locked_cache_entry(
        &self,
        entry: &GcCacheEntry,
        dry_run: bool,
        lock: GcEntryLock,
    ) -> LifecycleResult<GcEntryInventory> {
        let path = entry.paths.metadata();
        let read = tokio::task::spawn_blocking(move || read_gc_metadata_file(&path))
            .await
            .map_err(|error| LifecycleError::Internal(format!("read Home GC metadata: {error}")))?;
        let metadata = match read {
            Ok((metadata, _)) => metadata,
            Err(LifecycleError::Internal(error)) => {
                return self
                    .gc_whole_cache_entry(entry, GcWholeEntryReason::Unusable(error), None, lock)
                    .await;
            }
            Err(LifecycleError::Io(error)) if error.kind() == std::io::ErrorKind::NotFound => {
                return self
                    .gc_whole_cache_entry(entry, GcWholeEntryReason::Stale, None, lock)
                    .await;
            }
            Err(error) => return Err(error),
        };
        let Some(current) = entry.paths.image(&metadata.image_generation) else {
            return self
                .gc_whole_cache_entry(
                    entry,
                    GcWholeEntryReason::Stale,
                    Some(&metadata.image_generation),
                    lock,
                )
                .await;
        };
        let current_metadata = match fs::symlink_metadata(&current).await {
            Ok(metadata) => metadata,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                return self
                    .gc_whole_cache_entry(
                        entry,
                        GcWholeEntryReason::Stale,
                        Some(&metadata.image_generation),
                        lock,
                    )
                    .await;
            }
            Err(e) => return Err(with_path(e, "symlink_metadata", &current).into()),
        };
        if let Err(error) = metadata.validate_current_image(&current_metadata) {
            return self
                .gc_whole_cache_entry(
                    entry,
                    GcWholeEntryReason::Unusable(error.to_string()),
                    Some(&metadata.image_generation),
                    lock,
                )
                .await;
        }

        let pre_cleanup_freed_bytes = self
            .gc_temporary_paths(entry, dry_run, Some(&metadata.image_generation))
            .await?;
        drop(lock);
        let candidate = GcCandidate::from_observation(
            entry.cache_key.clone(),
            current_metadata,
            metadata.last_completed_at,
            metadata.image_generation,
        );
        Ok(GcEntryInventory {
            pre_cleanup_freed_bytes,
            candidate: Some(candidate),
        })
    }

    async fn gc_whole_cache_entry(
        &self,
        entry: &GcCacheEntry,
        reason: GcWholeEntryReason,
        image_generation: Option<&str>,
        lock: GcEntryLock,
    ) -> LifecycleResult<GcEntryInventory> {
        let allocated = super::fs::measured_entry_bytes(entry.paths.entry_dir()).await?;
        let lock = match lock {
            GcEntryLock::DryRun(_lock) => {
                match &reason {
                    GcWholeEntryReason::Stale => info!(
                        cache_key = entry.cache_key,
                        allocated_bytes = allocated,
                        "[dry-run] would delete stale home image cache entry"
                    ),
                    GcWholeEntryReason::Unusable(reason) => info!(
                        cache_key = entry.cache_key,
                        reason,
                        allocated_bytes = allocated,
                        "[dry-run] would delete unusable home image cache entry"
                    ),
                }
                return Ok(GcEntryInventory {
                    pre_cleanup_freed_bytes: allocated,
                    candidate: None,
                });
            }
            GcEntryLock::Live(lock) => lock,
        };

        match fs::remove_dir_all(entry.paths.entry_dir()).await {
            Ok(()) => {
                let lock_path = self.entry_lock_path(&entry.cache_key);
                let lock_name = lock_path.to_string_lossy();
                runner_host::gc::remove_unused_lock_after_probe(
                    &lock_path, lock, &lock_name, false,
                )
                .await;
                self.observe_home_with_local_details(
                    removal_observation(
                        &entry.cache_key,
                        image_generation,
                        allocated,
                        HomeObservationOutcome::Deleted,
                        match &reason {
                            GcWholeEntryReason::Stale => "stale_entry",
                            GcWholeEntryReason::Unusable(_) => "unusable_entry",
                        },
                    ),
                    HomeObservationLocalDetails {
                        detail: match &reason {
                            GcWholeEntryReason::Stale => None,
                            GcWholeEntryReason::Unusable(reason) => Some(reason),
                        },
                        path: None,
                    },
                );
                return Ok(GcEntryInventory {
                    pre_cleanup_freed_bytes: allocated,
                    candidate: None,
                });
            }
            Err(e) => {
                self.observe_removal(
                    &entry.cache_key,
                    image_generation,
                    allocated,
                    HomeObservationOutcome::Failed,
                    match &reason {
                        GcWholeEntryReason::Stale => "stale_entry",
                        GcWholeEntryReason::Unusable(_) => "unusable_entry",
                    },
                );
                match &reason {
                    GcWholeEntryReason::Stale => warn!(
                        cache_key = entry.cache_key,
                        path = %entry.paths.entry_dir().display(),
                        error = %e,
                        "failed to delete stale home image cache entry"
                    ),
                    GcWholeEntryReason::Unusable(reason) => warn!(
                        cache_key = entry.cache_key,
                        reason,
                        path = %entry.paths.entry_dir().display(),
                        error = %e,
                        "failed to delete unusable home image cache entry"
                    ),
                }
            }
        }

        let pre_cleanup_freed_bytes = self.gc_temporary_paths(entry, false, None).await?;
        let candidate = entry.clone().observe().await.map(|(current, _)| current);
        Ok(GcEntryInventory {
            pre_cleanup_freed_bytes,
            candidate,
        })
    }

    async fn gc_cache_entry_reader(&self) -> LifecycleResult<Option<fs::ReadDir>> {
        #[cfg(any(test, feature = "test-support"))]
        self.inner
            .gc_root_scan_count
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let root = self.home_image_cache_dir().to_path_buf();
        match fs::read_dir(&root).await {
            Ok(entries) => Ok(Some(entries)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(with_path(e, "read_dir", &root).into()),
        }
    }

    #[cfg(any(test, feature = "test-support"))]
    pub(super) fn reset_gc_root_scan_count(&self) {
        self.inner
            .gc_root_scan_count
            .store(0, std::sync::atomic::Ordering::Relaxed);
    }

    #[cfg(any(test, feature = "test-support"))]
    pub(super) fn gc_root_scan_count(&self) -> usize {
        self.inner
            .gc_root_scan_count
            .load(std::sync::atomic::Ordering::Relaxed)
    }

    async fn next_gc_cache_entry(
        entries: &mut fs::ReadDir,
        root: &Path,
    ) -> LifecycleResult<Option<GcCacheEntry>> {
        while let Some(entry) = entries
            .next_entry()
            .await
            .map_err(|error| with_path(error, "ReadDir::next_entry", root))?
        {
            if !entry_file_type_is_dir(&entry).await? {
                continue;
            }
            let Some(cache_key) = entry.file_name().to_str().map(str::to_owned) else {
                continue;
            };
            if !is_cache_key_name(&cache_key) {
                continue;
            }
            return Ok(Some(GcCacheEntry {
                cache_key,
                paths: CacheEntryPaths::from_entry_dir(entry.path()),
            }));
        }
        Ok(None)
    }

    async fn try_lock_gc_cache_entry(
        &self,
        entry: &GcCacheEntry,
        dry_run: bool,
    ) -> LifecycleResult<Option<GcEntryLock>> {
        let lock_path = self.entry_lock_path(&entry.cache_key);
        if dry_run {
            let lock = match runner_host::lock::try_acquire_existing_or_missing(lock_path).await {
                Ok(runner_host::lock::ExistingTryLock::Acquired(lock)) => Some(lock),
                Ok(runner_host::lock::ExistingTryLock::Missing) => None,
                Ok(runner_host::lock::ExistingTryLock::Busy) | Err(_) => return Ok(None),
            };
            if !cache_entry_dir_is_dir(entry.paths.entry_dir()).await? {
                return Ok(None);
            }
            return Ok(Some(GcEntryLock::DryRun(lock)));
        }
        let Ok(lock) = runner_host::lock::try_acquire(lock_path.clone()).await else {
            return Ok(None);
        };
        if !cache_entry_dir_is_dir(entry.paths.entry_dir()).await? {
            let lock_name = lock_path.to_string_lossy();
            runner_host::gc::remove_unused_lock_after_probe(&lock_path, lock, &lock_name, false)
                .await;
            return Ok(None);
        }
        Ok(Some(GcEntryLock::Live(lock)))
    }

    async fn gc_temporary_paths(
        &self,
        entry: &GcCacheEntry,
        dry_run: bool,
        committed_generation: Option<&str>,
    ) -> LifecycleResult<u64> {
        let mut freed: u64 = 0;
        let mut files = match fs::read_dir(entry.paths.entry_dir()).await {
            Ok(files) => files,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(0),
            Err(e) => return Err(with_path(e, "read_dir", entry.paths.entry_dir()).into()),
        };
        while let Some(file) = files
            .next_entry()
            .await
            .map_err(|error| with_path(error, "ReadDir::next_entry", entry.paths.entry_dir()))?
        {
            let file_name = file.file_name();
            let Some(file_name) = file_name.to_str() else {
                continue;
            };
            let Some(reason) = cleanup_reason(file_name, committed_generation) else {
                continue;
            };
            let path = file.path();
            let allocated = super::fs::measured_entry_bytes(&path).await?;
            if dry_run {
                info!(
                    cache_key = entry.cache_key,
                    path = %path.display(),
                    allocated_bytes = allocated,
                    "[dry-run] would delete temporary home image cache path"
                );
            } else {
                match remove_home_cache_path_if_exists(&path).await {
                    Ok(true) => {
                        self.observe_home_with_local_details(
                            removal_observation(
                                &entry.cache_key,
                                super::entry::image_generation(file_name),
                                allocated,
                                HomeObservationOutcome::Deleted,
                                reason,
                            ),
                            HomeObservationLocalDetails {
                                detail: None,
                                path: Some(&path),
                            },
                        );
                    }
                    Ok(false) => continue,
                    Err(e) => {
                        warn!(
                            cache_key = entry.cache_key,
                            path = %path.display(),
                            error = %e,
                            "failed to delete temporary home image cache path"
                        );
                        self.observe_removal(
                            &entry.cache_key,
                            super::entry::image_generation(file_name),
                            allocated,
                            HomeObservationOutcome::Failed,
                            reason,
                        );
                        continue;
                    }
                }
            }
            freed = freed.saturating_add(allocated);
        }
        Ok(freed)
    }

    pub(super) async fn gc_candidates(
        &self,
        active: impl Fn() -> bool,
    ) -> LifecycleResult<Option<GcInventory>> {
        if !active() {
            return Ok(None);
        }
        let mut inventory = GcInventory::begin(self);
        let Some(mut entries) = self.gc_cache_entry_reader().await? else {
            return Ok(Some(inventory));
        };
        #[cfg(test)]
        let mut entries_seen = 0;
        while let Some(entry) =
            Self::next_gc_cache_entry(&mut entries, self.home_image_cache_dir()).await?
        {
            if !active() {
                #[cfg(test)]
                if let Some(gate) = &self.pressure_inventory_stopped_test_gate {
                    gate.enter_and_wait().await;
                }
                return Ok(None);
            }
            if let Some((candidate, _)) = entry.observe().await {
                inventory.candidates.push(candidate);
            }
            #[cfg(test)]
            {
                entries_seen += 1;
                self.pause_gc_inventory_for_test(entries_seen).await;
            }
        }
        Ok(Some(inventory))
    }

    pub(super) async fn gc_candidate_metadata(&self, candidate: &GcCandidate) -> Option<Vec<u8>> {
        let entry = GcCacheEntry {
            paths: self.entry_paths(&candidate.cache_key),
            cache_key: candidate.cache_key.clone(),
        };
        let (current, bytes) = entry.observe().await?;
        current.same_current_image(candidate).then_some(bytes)
    }
}
