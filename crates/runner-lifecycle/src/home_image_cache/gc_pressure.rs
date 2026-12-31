//! Bounded eviction turns. Only observed free space establishes recovery.

use std::cmp::Reverse;
use std::collections::VecDeque;
use std::time::{Duration, Instant};

use chrono::{DateTime, Utc};
use nix::fcntl::Flock;
use runner_host::home_observation::HomeObservationOutcome;
use runner_host::lock::{
    ExistingTryLock, TryLock, try_acquire_existing_or_missing,
    try_acquire_existing_or_missing_blocking, try_acquire_or_busy,
};
use runner_types::types::MAX_HELD_HOME_STATES;

use super::backup::{BackupJob, StageError, StagedSession};
use super::gc::{GcCandidate, GcInventory};
use super::{GIB, HomeImageCache};
use crate::error::LifecycleResult;

const MAX_VICTIM_ATTEMPTS: usize = 16;
pub(super) const MAX_BACKUP_ATTEMPTS: usize = 4;
const MUTATION_TURN: Duration = Duration::from_secs(1);

#[derive(Clone, Copy)]
pub(super) enum GcTarget {
    Inactive,
    CountOnly,
    FreeBytes(u64),
    /// A foreground allocation must preserve the reserve plus its own peak.
    Urgent(u64),
}

enum ReclaimEntryLock {
    Live(Flock<std::fs::File>),
    DryRun(Option<Flock<std::fs::File>>),
}

/// Why an observed reclaim turn stopped. Deleted allocation is not free space.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum HomeCacheReclaimStatus {
    TargetSatisfied,
    NoEligibleProgress,
    AuthorityChanged,
    Contended,
    Infeasible,
    BudgetExhausted,
    DifferentFilesystem,
    ObserverTimedOut,
    BackgroundStopped,
}

/// A caller-visible physical-space observation, independent of cache quotas.
#[derive(Clone, Debug)]
pub struct HomeCacheReclaimOutcome {
    pub status: HomeCacheReclaimStatus,
    pub available_before: Option<u64>,
    pub available_after: Option<u64>,
    pub removed_allocated_bytes: u64,
    pub victim_attempts: usize,
}

impl HomeCacheReclaimOutcome {
    pub(super) fn with_progress(
        mut self,
        before: Option<u64>,
        removed: u64,
        attempts: usize,
    ) -> Self {
        self.available_before = before.or(self.available_before);
        self.removed_allocated_bytes = removed;
        self.victim_attempts = attempts;
        self
    }

    pub(super) fn observed(status: HomeCacheReclaimStatus, available: u64) -> Self {
        Self {
            status,
            available_before: Some(available),
            available_after: Some(available),
            removed_allocated_bytes: 0,
            victim_attempts: 0,
        }
    }
}

/// Selection is advisory. Keep the result paired with the exact observation
/// that was exported, independent of the position in the remaining inventory.
pub(super) struct SelectedBackup {
    pub(super) candidate: GcCandidate,
    job: BackupJob,
}

pub(super) struct GcContinuation {
    candidates: VecDeque<GcCandidate>,
    completed: Option<(SelectedBackup, Result<StagedSession, StageError>)>,
    entry_count: usize,
    revocations_at_start: usize,
    prospective_released_bytes: u64,
}

impl GcContinuation {
    pub(super) fn new(inventory: GcInventory, prospective_released_bytes: u64) -> Self {
        let mut candidates = inventory.candidates;
        candidates.sort_unstable_by(|left, right| {
            left.last_completed_at
                .cmp(&right.last_completed_at)
                .then_with(|| left.cache_key.cmp(&right.cache_key))
        });
        // Under the entry cap only byte pressure can cause eviction. Give a
        // large image twice its idle age, keeping LRU order for equal scores.
        if candidates.len() <= MAX_HELD_HOME_STATES
            && candidates.iter().any(|c| c.image_bytes >= GIB)
        {
            let now = Utc::now();
            candidates.sort_by_cached_key(|candidate| {
                let completed = DateTime::parse_from_rfc3339(&candidate.last_completed_at).ok()?;
                let idle_ms = now
                    .signed_duration_since(completed)
                    .num_milliseconds()
                    .max(0);
                let weight = if candidate.image_bytes >= GIB { 2 } else { 1 };
                Some(Reverse(idle_ms * weight))
            });
        }
        Self {
            entry_count: candidates.len(),
            revocations_at_start: inventory.revocations_at_start,
            candidates: candidates.into(),
            completed: None,
            prospective_released_bytes,
        }
    }

    pub(super) fn count_only(cache: &HomeImageCache, inventory: GcInventory) -> Self {
        let mut batch = Self::new(inventory, 0);
        // Routine GC can run less often than the retry backoff. Resume a
        // stalled sweep only if its first deferred generation is still present.
        if let Some(generation) = cache
            .inner
            .count_gc_resume_generation
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take()
            && let Some(index) = batch
                .candidates
                .iter()
                .position(|c| c.image_generation == generation)
        {
            batch.candidates.drain(..index);
        }
        batch
    }

    pub(super) fn refresh_count(&mut self, inventory: GcInventory) {
        self.entry_count = inventory.candidates.len();
        self.revocations_at_start = inventory.revocations_at_start;
    }

    pub(super) async fn stage(&mut self, cache: &HomeImageCache, selected: SelectedBackup) {
        let result = selected.job.stage(cache).await;
        self.completed = Some((selected, result));
    }

    fn stop_status(
        &self,
        cache: &HomeImageCache,
        target: GcTarget,
        available: u64,
        capacity: u64,
    ) -> Option<HomeCacheReclaimStatus> {
        match target {
            GcTarget::Inactive => return Some(HomeCacheReclaimStatus::BackgroundStopped),
            GcTarget::Urgent(required) | GcTarget::FreeBytes(required) => {
                if required > capacity {
                    return Some(HomeCacheReclaimStatus::Infeasible);
                }
                return (available >= required).then_some(HomeCacheReclaimStatus::TargetSatisfied);
            }
            GcTarget::CountOnly => {}
        }
        // Checkout can revoke a different commit without taking the collector.
        // Discount local handoffs conservatively. A revocation already missed by
        // the scan can defer count-only cleanup until the next inventory.
        if self.entry_count > MAX_HELD_HOME_STATES {
            let revoked = cache
                .checkout_revocations()
                .wrapping_sub(self.revocations_at_start);
            if revoked < self.entry_count - MAX_HELD_HOME_STATES {
                return None;
            }
        }
        Some(HomeCacheReclaimStatus::TargetSatisfied)
    }
}

impl HomeImageCache {
    // Skip busy Homes without charging a backup attempt. Drop the probe on
    // the blocking worker so checkout never waits for the async task to resume.
    async fn backup_entry_available(&self, candidate: &GcCandidate) -> bool {
        let path = self.entry_lock_path(&candidate.cache_key);
        tokio::task::spawn_blocking(move || {
            matches!(
                try_acquire_existing_or_missing_blocking(&path),
                Ok(ExistingTryLock::Acquired(_) | ExistingTryLock::Missing)
            )
        })
        .await
        .unwrap_or(false)
    }

    /// Caller holds the collector singleton.
    /// No entry acquisition waits, and no
    /// accepted physical operation is cancelled to enforce the soft turn.
    pub(super) async fn reclaim_gc_turn(
        &self,
        continuation: &mut GcContinuation,
        target: impl Fn() -> GcTarget,
        dry_run: bool,
        reason: &'static str,
    ) -> LifecycleResult<(HomeCacheReclaimOutcome, Option<SelectedBackup>)> {
        let started = Instant::now();
        let stats = self.fs_stats().await?;
        let mut outcome = HomeCacheReclaimOutcome::observed(
            HomeCacheReclaimStatus::BudgetExhausted,
            stats.available_bytes,
        );
        let mut authority_changed = false;
        let mut available_after = stats.available_bytes;
        loop {
            let available = available_after
                .saturating_add(continuation.prospective_released_bytes)
                .min(stats.total_bytes);
            let turn_target = target();
            if let Some(status) =
                continuation.stop_status(self, turn_target, available, stats.total_bytes)
            {
                outcome.status = status;
                return Ok((outcome, None));
            }
            if (continuation.completed.is_some() || !continuation.candidates.is_empty())
                && (outcome.victim_attempts == MAX_VICTIM_ATTEMPTS
                    || started.elapsed() >= MUTATION_TURN)
            {
                return Ok((outcome, None));
            }
            let (candidate, completed) =
                if let Some((selected, result)) = continuation.completed.take() {
                    (selected.candidate, Some((selected.job, result)))
                } else if let Some(candidate) = continuation.candidates.pop_front() {
                    (candidate, None)
                } else {
                    outcome.status = if authority_changed {
                        HomeCacheReclaimStatus::AuthorityChanged
                    } else {
                        HomeCacheReclaimStatus::NoEligibleProgress
                    };
                    return Ok((outcome, None));
                };
            outcome.victim_attempts += 1;
            let reserve = self.pressure_thresholds(stats).reserve_bytes;
            let mut unprotected = false;
            match &completed {
                None | Some((_, Ok(_))) => {}
                Some((_, Err(StageError::Failed { .. }))) if available < reserve => {
                    unprotected = true
                }
                Some((_, Err(_))) => continue,
            }
            let policy = self.session_backup.as_deref().filter(|_| !dry_run);
            let urgent = matches!(turn_target, GcTarget::Urgent(_));
            let preview = if let Some(policy) = policy
                && completed.is_none()
                && !urgent
            {
                let Some(metadata) = self.gc_candidate_metadata(&candidate).await else {
                    authority_changed = true;
                    continue;
                };
                if let Some(job) = BackupJob::select(self, &candidate, &metadata) {
                    if policy.retry_blocked(&job) {
                        if available >= reserve {
                            continue;
                        }
                        unprotected = true;
                    } else {
                        // Avoid contending with checkout when no snapshot can fit.
                        // Extraction rechecks capacity under the staging guard.
                        if policy.available_staging_bytes() == 0
                            || !self.backup_entry_available(&candidate).await
                        {
                            continue;
                        }
                        return Ok((outcome, Some(SelectedBackup { candidate, job })));
                    }
                }
                Some(metadata)
            } else {
                None
            };

            let entry_lock_path = self.entry_lock_path(&candidate.cache_key);
            let entry = if dry_run {
                match try_acquire_existing_or_missing(entry_lock_path.clone()).await {
                    Ok(ExistingTryLock::Acquired(lock)) => ReclaimEntryLock::DryRun(Some(lock)),
                    Ok(ExistingTryLock::Missing) => ReclaimEntryLock::DryRun(None),
                    Ok(ExistingTryLock::Busy) | Err(_) => continue,
                }
            } else {
                let Ok(TryLock::Acquired(lock)) =
                    try_acquire_or_busy(entry_lock_path.clone()).await
                else {
                    continue;
                };
                ReclaimEntryLock::Live(lock)
            };
            let Some(metadata) = self.gc_candidate_metadata(&candidate).await else {
                authority_changed = true;
                continue;
            };
            // An advisory read can never authorize deletion. Even a previously
            // ineligible Home may have gained a Session hint before this lock.
            if preview.is_some_and(|bytes| bytes != metadata)
                || completed.as_ref().is_some_and(|(job, _)| {
                    !job.matches_commit(self, &candidate.cache_key, &metadata)
                })
            {
                authority_changed = true;
                continue;
            }
            if urgent
                && policy.is_some()
                && BackupJob::select(self, &candidate, &metadata).is_some()
            {
                unprotected = true;
            }
            // Measure the full entry only after revalidation under its guard.
            let Ok(allocated_bytes) = super::fs::measured_entry_bytes(
                &self.home_image_cache_entry_dir(&candidate.cache_key),
            )
            .await
            else {
                authority_changed = true;
                continue;
            };
            // Entry acquisition, identity observation and measurement can yield
            // across drain or a changed target. Recheck before accepting removal.
            let mut final_available = available;
            if !dry_run && self.session_backup.is_some() {
                final_available = self.fs_stats().await?.available_bytes;
                available_after = final_available;
                outcome.available_after = Some(final_available);
            }
            let live_target = target();
            if let Some(status) =
                continuation.stop_status(self, live_target, final_available, stats.total_bytes)
            {
                outcome.status = status;
                return Ok((outcome, None));
            }
            if unprotected
                && !matches!(live_target, GcTarget::Urgent(_))
                && final_available >= reserve
            {
                continue;
            }
            // Previewed cleanup is still physically present. Count it once,
            // including when this whole entry becomes a subsequent victim.
            let victim_bytes = allocated_bytes.saturating_sub(if dry_run {
                candidate.prospective_cleanup_bytes
            } else {
                0
            });
            match entry {
                ReclaimEntryLock::DryRun(_lock) => {
                    continuation.prospective_released_bytes = continuation
                        .prospective_released_bytes
                        .saturating_add(victim_bytes);
                }
                ReclaimEntryLock::Live(entry) => {
                    let removal = tokio::fs::remove_dir_all(
                        self.home_image_cache_entry_dir(&candidate.cache_key),
                    )
                    .await;
                    if let Err(error) = removal {
                        drop(entry);
                        tracing::warn!(cache_key = candidate.cache_key, %error, "home cache victim removal failed");
                        self.observe_removal(
                            &candidate.cache_key,
                            Some(&candidate.image_generation),
                            allocated_bytes,
                            HomeObservationOutcome::Failed,
                            reason,
                        );
                        continue;
                    }
                    let lock_name = entry_lock_path.to_string_lossy();
                    runner_host::gc::remove_unused_lock_after_probe(
                        &entry_lock_path,
                        entry,
                        &lock_name,
                        false,
                    )
                    .await;
                    if let Some((job, Ok(staged))) = completed {
                        job.publish(self, staged);
                    } else if unprotected {
                        tracing::error!(
                            cache_key = candidate.cache_key,
                            reason,
                            available_bytes = final_available,
                            reserve_bytes = reserve,
                            "home cache pressure eviction without a confirmed session backup"
                        );
                    }
                    self.observe_removal(
                        &candidate.cache_key,
                        Some(&candidate.image_generation),
                        allocated_bytes,
                        HomeObservationOutcome::Deleted,
                        reason,
                    );
                    // Unlink can leave an open image allocated. Never credit its
                    // old st_blocks toward a live free-space target.
                    available_after = self.fs_stats().await?.available_bytes;
                    outcome.available_after = Some(available_after);
                }
            }
            if matches!(live_target, GcTarget::CountOnly) {
                continuation.entry_count = continuation.entry_count.saturating_sub(1);
            }
            outcome.removed_allocated_bytes =
                outcome.removed_allocated_bytes.saturating_add(victim_bytes);
        }
    }
}
