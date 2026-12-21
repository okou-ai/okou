//! Bounded eviction turns. Only observed free space establishes recovery.

use std::cmp::Reverse;
use std::collections::VecDeque;
use std::time::{Duration, Instant};

use chrono::{DateTime, Utc};
use runner_host::home_observation::HomeObservationOutcome;
use runner_types::types::MAX_HELD_HOME_STATES;

use super::backup::{BackupJob, BackupResult};
use super::gc::GcCandidate;
use super::{GIB, HomeImageCache};
use crate::error::LifecycleResult;

const MAX_VICTIM_ATTEMPTS: usize = 16;
const MAX_BACKUP_ATTEMPTS: usize = 4;
const MUTATION_TURN: Duration = Duration::from_secs(1);

#[derive(Clone, Copy)]
pub(super) enum GcTarget {
    Inactive,
    CountOnly,
    FreeBytes(u64),
    /// A foreground allocation must preserve the reserve plus its own peak.
    Urgent(u64),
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

pub(super) struct GcContinuation {
    candidates: VecDeque<GcCandidate>,
    pending: Option<BackupJob>,
    completed: Option<(BackupJob, BackupResult)>,
    backup_attempts: usize,
    backup_failures: usize,
    entry_count: usize,
    prospective_released_bytes: u64,
}

impl GcContinuation {
    pub(super) fn new(mut candidates: Vec<GcCandidate>, prospective_released_bytes: u64) -> Self {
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
            candidates: candidates.into(),
            pending: None,
            completed: None,
            backup_attempts: 0,
            backup_failures: 0,
            prospective_released_bytes,
        }
    }

    pub(super) fn background(cache: &HomeImageCache, candidates: Vec<GcCandidate>) -> Self {
        let mut batch = Self::new(candidates, 0);
        // Routine GC can run less often than the retry backoff. Resume a
        // stalled sweep only if its first deferred generation is still present.
        if let Some(policy) = &cache.session_backup
            && let Some(generation) = policy
                .resume_at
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

    pub(super) fn has_pending_backup(&self) -> bool {
        self.pending.is_some()
    }

    /// Called only after releasing both GC locks. The next turn rechecks
    /// pressure and entry ownership even for a successful upload.
    pub(super) async fn finish_backup(&mut self, cache: &HomeImageCache) {
        if let Some(job) = self.pending.take() {
            let result = job.run(cache).await;
            if matches!(result, BackupResult::Failed | BackupResult::Conflict) {
                self.backup_failures += 1;
            }
            self.completed = Some((job, result));
        }
    }

    fn stop_status(
        &self,
        target: GcTarget,
        available: u64,
        capacity: u64,
    ) -> Option<HomeCacheReclaimStatus> {
        let required = match target {
            GcTarget::Inactive => return Some(HomeCacheReclaimStatus::BackgroundStopped),
            GcTarget::CountOnly => None,
            GcTarget::Urgent(required) | GcTarget::FreeBytes(required) if required > capacity => {
                return Some(HomeCacheReclaimStatus::Infeasible);
            }
            GcTarget::Urgent(required) => {
                return (available >= required).then_some(HomeCacheReclaimStatus::TargetSatisfied);
            }
            GcTarget::FreeBytes(required) => Some(required),
        };
        (self.entry_count <= MAX_HELD_HOME_STATES
            && required.is_none_or(|required| available >= required))
        .then_some(HomeCacheReclaimStatus::TargetSatisfied)
    }
}

impl HomeImageCache {
    /// Caller holds the collector singleton.
    /// No entry acquisition waits, and no
    /// accepted physical operation is cancelled to enforce the soft turn.
    pub(super) async fn reclaim_gc_turn(
        &self,
        continuation: &mut GcContinuation,
        target: impl Fn() -> GcTarget,
        dry_run: bool,
        reason: &'static str,
    ) -> LifecycleResult<HomeCacheReclaimOutcome> {
        // Another collector may have satisfied count pressure while the
        // singleton was released. Do not clear a second victim on stale counts.
        if continuation.completed.is_some()
            && continuation.entry_count > MAX_HELD_HOME_STATES
            && let Some(live) = self
                .gc_candidates(|| !matches!(target(), GcTarget::Inactive))
                .await?
        {
            continuation.entry_count = live.len();
        }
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
            if let Some(status) = continuation.stop_status(target(), available, stats.total_bytes) {
                outcome.status = status;
                return Ok(outcome);
            }
            if !continuation.candidates.is_empty()
                && (outcome.victim_attempts == MAX_VICTIM_ATTEMPTS
                    || started.elapsed() >= MUTATION_TURN)
            {
                return Ok(outcome);
            }
            let Some(candidate) = continuation.candidates.pop_front() else {
                outcome.status = if authority_changed {
                    HomeCacheReclaimStatus::AuthorityChanged
                } else {
                    HomeCacheReclaimStatus::NoEligibleProgress
                };
                return Ok(outcome);
            };
            outcome.victim_attempts += 1;
            let completed = continuation.completed.take();
            let reserve = self.pressure_thresholds(stats).reserve_bytes;
            let mut unprotected = match completed.as_ref().map(|(_, result)| result) {
                None | Some(BackupResult::Committed) => false,
                Some(BackupResult::Failed) if available < reserve => true,
                // No deletion is possible. Leave the entry lock to checkout.
                Some(BackupResult::Failed | BackupResult::Conflict | BackupResult::Skipped) => {
                    continue;
                }
            };
            let Ok(runner_host::lock::TryLock::Acquired(_entry)) =
                runner_host::lock::try_acquire_or_busy(self.entry_lock_path(&candidate.cache_key))
                    .await
            else {
                continue;
            };
            let Some((current, metadata)) = self.gc_candidate(candidate.cache_key.clone()).await
            else {
                authority_changed = true;
                continue;
            };
            if !current.same_current_image(&candidate) {
                authority_changed = true;
                continue;
            }
            if !dry_run && let Some(policy) = &self.session_backup {
                if let Some((job, _)) = completed {
                    if !job.matches_commit(self, &current.cache_key, &metadata) {
                        authority_changed = true;
                        continue;
                    }
                } else if let Some(job) = BackupJob::select(self, &current, &metadata) {
                    if matches!(target(), GcTarget::Urgent(_)) {
                        unprotected = true;
                    } else if let Some(result) = policy.recent_failure(job.producer) {
                        if result == BackupResult::Conflict || available >= reserve {
                            continue;
                        }
                        unprotected = true;
                    } else {
                        // Bound slow work per maintenance pass independently of the
                        // short mutation budget. Retain the original victim order.
                        if continuation.backup_attempts >= MAX_BACKUP_ATTEMPTS {
                            if continuation.backup_failures == MAX_BACKUP_ATTEMPTS {
                                *policy
                                    .resume_at
                                    .lock()
                                    .unwrap_or_else(std::sync::PoisonError::into_inner) =
                                    Some(candidate.image_generation);
                            }
                            outcome.status = HomeCacheReclaimStatus::NoEligibleProgress;
                            return Ok(outcome);
                        }
                        continuation.backup_attempts += 1;
                        continuation.pending = Some(job);
                        continuation.candidates.push_front(candidate);
                        return Ok(outcome);
                    }
                }
            }
            // Measure the full entry only after revalidation under its guard.
            let Ok(allocated_bytes) = super::fs::measured_entry_bytes(
                &self.home_image_cache_entry_dir(&current.cache_key),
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
                continuation.stop_status(live_target, final_available, stats.total_bytes)
            {
                outcome.status = status;
                return Ok(outcome);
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
            if dry_run {
                continuation.prospective_released_bytes = continuation
                    .prospective_released_bytes
                    .saturating_add(victim_bytes);
            } else {
                if let Err(error) =
                    tokio::fs::remove_dir_all(self.home_image_cache_entry_dir(&current.cache_key))
                        .await
                {
                    tracing::warn!(cache_key = current.cache_key, %error, "home cache victim removal failed");
                    self.observe_removal(
                        &current.cache_key,
                        Some(&current.image_generation),
                        allocated_bytes,
                        HomeObservationOutcome::Failed,
                        reason,
                    );
                    continue;
                }
                if unprotected {
                    tracing::error!(
                        cache_key = current.cache_key,
                        reason,
                        available_bytes = final_available,
                        reserve_bytes = reserve,
                        "home cache pressure eviction without a confirmed session backup"
                    );
                }
                self.observe_removal(
                    &current.cache_key,
                    Some(&current.image_generation),
                    allocated_bytes,
                    HomeObservationOutcome::Deleted,
                    reason,
                );
                // Unlink can leave an open image allocated. Never credit its
                // old st_blocks toward a live free-space target.
                available_after = self.fs_stats().await?.available_bytes;
                outcome.available_after = Some(available_after);
            }
            continuation.entry_count = continuation.entry_count.saturating_sub(1);
            outcome.removed_allocated_bytes =
                outcome.removed_allocated_bytes.saturating_add(victim_bytes);
        }
    }
}
