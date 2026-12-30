use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use nix::fcntl::Flock;
use tokio::fs;
use tokio::sync::watch;
use tokio::time::{Instant, timeout_at};
use tokio_util::sync::CancellationToken;
use tracing::{info, warn};

use crate::duration::duration_ms;
use crate::error::{LifecycleError, LifecycleResult};
use crate::storage_fingerprints::StorageFingerprints;
use guest_contracts::session_source::SessionSource;
use runner_types::ids::RunId;
use runner_types::types::{
    HOME_AFFINITY_VERSION, HeldHomeState, HomeCacheCapability, MAX_HELD_HOME_STATES,
    MAX_HOME_CACHES_PER_HEARTBEAT, MAX_HOME_CACHES_PER_REUSE_KEY,
};

use super::entry::is_cache_key_name;
use super::fs::{
    allocated_bytes, has_copy_headroom, remove_home_cache_path_if_exists,
    remove_non_directory_home_cache_entry,
};
use super::metadata::{
    HomeCacheBusiness, HomeCacheMetadata, HomeCacheScopeClassification, MetadataReader,
};
use super::path_safety::{
    filter_storage_fingerprints_for_home, is_safe_guest_working_dir,
    normalize_safe_guest_working_dir,
};
use super::timing::{HomeEntryLockTiming, HomePhase, HomePhaseTimer};
use super::types::{
    HomeCacheCheckoutResult, HomeCacheLockDecision, HomeCacheLockOwner, HomeCacheTerminalStatus,
    HomeImageLeaseIdentity, HomeImageLeaseRequest, HomeImagePreparePolicy, HomeImagePrepareRequest,
    HomeImagePromotionIdentity, HomeImagePromotionIdentityMismatch,
    HomeImagePromotionIdentityRequest, HomeImagePromotionRequest, HomeImageSourceIdentity,
};
use super::{
    CACHE_FORMAT_VERSION, HomeCacheInventory, HomeCacheLockRegistration, HomeImageCache,
    HomeImageCacheInner, ReclamationWaitState,
};
use runner_host::home_observation::{HomeObservation, HomeObservationKind, HomeObservationOutcome};
use runner_host::lock::TryLock;

mod handoff;
mod publication;
#[cfg(test)]
mod tests;

const HOME_IMAGE_PREPARE_LOCK_TIMEOUT: Duration = Duration::from_millis(50);
// Production post-admission idle reclamation P99 was 498 ms (issue #55706).
const HOME_IMAGE_RECLAMATION_LOCK_TIMEOUT: Duration = Duration::from_millis(500);
const MAX_RECLAMATION_WAIT_ATTEMPTS: usize = 4;
// Bound queued publication IO admission while retaining entry and resource
// custody. This is an initial retention policy, not a deadline for started
// transfer or durable I/O.
const HOME_IMAGE_PUBLICATION_ADMISSION_TIMEOUT: Duration = Duration::from_secs(30);

pub struct HomeImageLease {
    cache: HomeImageCache,
    pub(super) cache_key: Option<String>,
    profile_name: String,
    rootfs_hash: String,
    reuse_key: Option<String>,
    working_dir: String,
    active_image: PathBuf,
    pub(super) source_image: Option<PathBuf>,
    pub(super) consumed_cache_hit: bool,
    image_size_bytes: u64,
    home_drive_enabled: bool,
    result: HomeCacheCheckoutResult,
    source_mismatch: bool,
    previous_storage: Option<StorageFingerprints>,
    pub(super) source_pin: Option<super::fs::PinnedImage>,
    selected_commit_pin: Option<super::fs::PinnedImage>,
    entry_lock: Option<HomeEntryLock>,
    lock_decision: Option<HomeCacheLockDecision>,
}

pub struct HomeImagePromotionContext {
    cache: HomeImageCache,
    cache_key: String,
    entry_lock: Option<HomeEntryLock>,
    run_id: RunId,
    sandbox_id: sandbox::SandboxId,
    profile_name: String,
    rootfs_hash: String,
    reuse_key: String,
    working_dir: String,
    active_image: PathBuf,
    image_size_bytes: u64,
    consumed_cache_hit: bool,
    terminal_status: HomeCacheTerminalStatus,
    completed_at: String,
    pub(super) business: HomeCacheBusiness,
    publication: Arc<tokio::sync::Mutex<publication::PublicationProgress>>,
}

pub struct HomeImagePromotionIdentityFailure {
    pub promotion: HomeImagePromotionContext,
    pub mismatch: HomeImagePromotionIdentityMismatch,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HomeImagePromotionOutcome {
    Promoted,
    PreservedExisting,
    SkippedUnpublished,
}

struct HomeImagePromotionInput<'a> {
    run_id: RunId,
    cache_key: &'a str,
    profile_name: &'a str,
    reuse_key: &'a str,
    active_image: &'a Path,
    image_size_bytes: u64,
    completed_at: &'a str,
    business: &'a HomeCacheBusiness,
}

struct HomeImagePromotionTarget {
    cache_key: String,
    reuse_key: String,
}

struct HomeImageLeaseCommon<'a> {
    run_id: RunId,
    profile_name: &'a str,
    rootfs_hash: &'a str,
    reuse_key: Option<&'a str>,
    raw_working_dir: &'a str,
    normalized_working_dir: Option<String>,
    active_image: PathBuf,
    image_size_bytes: u64,
}

struct HomeImageLeaseBase {
    cache: HomeImageCache,
    profile_name: String,
    rootfs_hash: String,
    reuse_key: Option<String>,
    working_dir: String,
    active_image: PathBuf,
    image_size_bytes: u64,
}

struct HomeImageLeaseState {
    cache_key: Option<String>,
    source_image: Option<PathBuf>,
    consumed_cache_hit: bool,
    previous_storage: Option<StorageFingerprints>,
    entry_lock: Option<HomeEntryLock>,
    home_drive_enabled: bool,
    result: HomeCacheCheckoutResult,
    lock_decision: Option<HomeCacheLockDecision>,
}

/// Couples a locally provable lifecycle phase to the flock that establishes ownership.
///
/// Separate cache instances and processes do not share the registry, so their busy locks remain
/// explicitly `unknown` rather than being inferred from other runner state.
/// Clones share one kernel lock; the last custody owner retires its registry row.
#[derive(Clone)]
struct HomeEntryLock(Arc<HomeEntryLockCustody>);

struct HomeEntryLockCustody {
    inner: Arc<HomeImageCacheInner>,
    // The allocation identifies this acquisition even if the same key is reacquired.
    cache_key: Arc<str>,
    lock: Option<Flock<std::fs::File>>,
    unused_selection: std::sync::atomic::AtomicBool,
    timing: HomeEntryLockTiming,
}

impl std::ops::Deref for HomeEntryLock {
    type Target = HomeEntryLockCustody;

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl HomeEntryLock {
    fn new(
        cache: &HomeImageCache,
        cache_key: &str,
        lock: Flock<std::fs::File>,
        owner: HomeCacheLockOwner,
        acquiring_run_id: RunId,
    ) -> Self {
        let timing = HomeEntryLockTiming::new(cache, acquiring_run_id);
        let identity: Arc<str> = Arc::from(cache_key);
        let mut owners = cache
            .inner
            .entry_lock_owners
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let registration = owners.entry(cache_key.to_owned());
        assert!(
            matches!(&registration, std::collections::hash_map::Entry::Vacant(_)),
            "home entry lock acquired while a local owner remains registered"
        );
        if let std::collections::hash_map::Entry::Vacant(registration) = registration {
            registration.insert(HomeCacheLockRegistration {
                identity: Arc::clone(&identity),
                owner,
                reclaiming_count: 0,
                reclamation_wait: None,
            });
        }
        drop(owners);
        Self(Arc::new(HomeEntryLockCustody {
            inner: Arc::clone(&cache.inner),
            cache_key: identity,
            lock: Some(lock),
            unused_selection: std::sync::atomic::AtomicBool::new(false),
            timing,
        }))
    }

    fn set_owner(&mut self, owner: HomeCacheLockOwner) {
        let mut owners = self
            .inner
            .entry_lock_owners
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let registered = owners.get_mut(self.cache_key.as_ref());
        assert!(
            registered
                .as_ref()
                .is_some_and(|registered| Arc::ptr_eq(&registered.identity, &self.cache_key)),
            "home entry lock ownership transition requires the original registration"
        );
        if let Some(registered) = registered {
            debug_assert!(owner != HomeCacheLockOwner::Active || registered.reclaiming_count == 0);
            registered.owner = owner;
        }
    }

    fn begin_reclamation(&self) -> Option<HomeReclamationGuard> {
        let mut owners = self
            .inner
            .entry_lock_owners
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let registered = owners.get_mut(self.cache_key.as_ref())?;
        debug_assert!(Arc::ptr_eq(&registered.identity, &self.cache_key));
        debug_assert_eq!(registered.owner, HomeCacheLockOwner::Finalizing);
        registered.reclaiming_count += 1;
        Some(HomeReclamationGuard {
            inner: Arc::clone(&self.inner),
            identity: Arc::clone(&self.cache_key),
        })
    }

    /// Retire the on-disk lock file after whole-entry removal, retaining both
    /// the kernel flock and local owner registration until unlink completes.
    async fn retire_unused_lock(self, lock_path: PathBuf) {
        let dispatcher = tracing::dispatcher::get_default(Clone::clone);
        let span = tracing::Span::current();
        let result = tokio::task::spawn_blocking(move || {
            tracing::dispatcher::with_default(&dispatcher, || {
                span.in_scope(|| {
                    if let Some(lock) = self.lock.as_ref() {
                        match runner_host::lock::lock_matches_path(lock, &lock_path) {
                            Ok(true) => match std::fs::remove_file(&lock_path) {
                                Ok(()) => {}
                                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                                Err(e) => {
                                    warn!(
                                        path = %lock_path.display(),
                                        error = %e,
                                        "failed to remove unused home image cache lock"
                                    );
                                }
                            },
                            Ok(false) => {}
                            Err(e) => {
                                warn!(
                                    path = %lock_path.display(),
                                    error = %e,
                                    "failed to validate home image cache lock before removal"
                                );
                            }
                        }
                    }
                    drop(self);
                })
            })
        })
        .await;
        if let Err(error) = result {
            std::panic::resume_unwind(error.into_panic());
        }
    }
}

impl Drop for HomeEntryLockCustody {
    fn drop(&mut self) {
        let mut owners = self
            .inner
            .entry_lock_owners
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let owns_registration = owners
            .get(self.cache_key.as_ref())
            .is_some_and(|registered| Arc::ptr_eq(&registered.identity, &self.cache_key));
        debug_assert!(owns_registration);
        let waiter = if owns_registration {
            owners
                .remove(self.cache_key.as_ref())
                .and_then(|registered| registered.reclamation_wait)
        } else {
            None
        };
        // An observer of the registry must not see this owner gone before
        // the kernel lock is released and a successor can try to acquire it.
        drop(self.lock.take());
        drop(owners);
        if let Some(waiter) = waiter {
            waiter.send_replace(ReclamationWaitState::Released);
        }
        if self
            .unused_selection
            .load(std::sync::atomic::Ordering::Relaxed)
        {
            self.inner.record_selection_release(&self.cache_key);
        }
        self.timing.released(&self.cache_key);
    }
}

/// Marks active terminal work without extending the lifetime of its entry lock.
pub(crate) struct HomeReclamationGuard {
    inner: Arc<HomeImageCacheInner>,
    identity: Arc<str>,
}

impl Drop for HomeReclamationGuard {
    fn drop(&mut self) {
        let mut owners = self
            .inner
            .entry_lock_owners
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let Some(registered) = owners.get_mut(self.identity.as_ref()) else {
            return;
        };
        if !Arc::ptr_eq(&registered.identity, &self.identity) {
            return;
        }
        registered.reclaiming_count -= 1;
        if registered.reclaiming_count == 0 {
            let waiter = registered.reclamation_wait.take();
            drop(owners);
            if let Some(waiter) = waiter {
                waiter.send_replace(ReclamationWaitState::Stopped);
            }
        }
    }
}

#[derive(Clone)]
struct HomeCacheLockObservation {
    identity: Arc<str>,
    owner: HomeCacheLockOwner,
}

enum LocalReclamation {
    Waiting {
        owner: HomeCacheLockOwner,
        completion: watch::Receiver<ReclamationWaitState>,
    },
    OwnerChanged,
    Busy(HomeCacheLockOwner),
}

enum PrepareLockOutcome {
    Acquired(Flock<std::fs::File>),
    Busy {
        owner: HomeCacheLockOwner,
        waited: Option<Duration>,
    },
}

impl PrepareLockOutcome {
    fn busy(owner: HomeCacheLockOwner, wait_started: Option<Instant>) -> Self {
        Self::Busy {
            owner,
            waited: wait_started.map(|start| start.elapsed()),
        }
    }
}

fn home_image_size_mb(image_size_bytes: u64) -> u32 {
    let mib = 1024 * 1024;
    image_size_bytes.div_ceil(mib).min(u64::from(u32::MAX)) as u32
}

impl<'a> HomeImageLeaseCommon<'a> {
    fn new(cache: &HomeImageCache, identity: HomeImageLeaseIdentity<'a>) -> Self {
        Self {
            run_id: identity.run_id,
            profile_name: identity.profile_name,
            rootfs_hash: identity.rootfs_hash,
            reuse_key: identity.reuse_key,
            raw_working_dir: identity.working_dir,
            normalized_working_dir: normalize_safe_guest_working_dir(identity.working_dir),
            active_image: cache.paths().active_home_image(&identity.sandbox_id),
            image_size_bytes: identity.image_size_bytes,
        }
    }

    fn safe_working_dir(&self) -> Option<&str> {
        self.normalized_working_dir.as_deref()
    }

    fn lease_working_dir(&self) -> &str {
        self.safe_working_dir().unwrap_or(self.raw_working_dir)
    }

    fn cache_key(&self, cache: &HomeImageCache, reuse_key: &str) -> String {
        cache.scoped_cache_key(self.profile_name, reuse_key, self.image_size_bytes)
    }

    fn lease_base(&self, cache: &HomeImageCache) -> HomeImageLeaseBase {
        HomeImageLeaseBase {
            cache: cache.clone(),
            profile_name: self.profile_name.to_owned(),
            rootfs_hash: self.rootfs_hash.to_owned(),
            reuse_key: self.reuse_key.map(str::to_owned),
            working_dir: self.lease_working_dir().to_owned(),
            active_image: self.active_image.clone(),
            image_size_bytes: self.image_size_bytes,
        }
    }
}

impl HomeImageLease {
    fn from_parts(base: HomeImageLeaseBase, state: HomeImageLeaseState) -> Self {
        Self {
            cache: base.cache,
            cache_key: state.cache_key,
            profile_name: base.profile_name,
            rootfs_hash: base.rootfs_hash,
            reuse_key: base.reuse_key,
            working_dir: base.working_dir,
            active_image: base.active_image,
            source_image: state.source_image,
            consumed_cache_hit: state.consumed_cache_hit,
            image_size_bytes: base.image_size_bytes,
            home_drive_enabled: state.home_drive_enabled,
            result: state.result,
            source_mismatch: false,
            previous_storage: state.previous_storage,
            source_pin: None,
            selected_commit_pin: None,
            entry_lock: state.entry_lock,
            lock_decision: state.lock_decision,
        }
    }
}

impl HomeImageCache {
    pub(crate) fn observe_home(&self, observation: HomeObservation) {
        self.observe_home_with_local_details(observation, Default::default());
    }

    pub(crate) fn observe_home_with_local_details(
        &self,
        mut observation: HomeObservation,
        details: runner_host::home_observation::HomeObservationLocalDetails<'_>,
    ) {
        if observation.run_id.is_some() {
            observation.is_first_run = self.is_first_run;
        }
        observation.log_local(details);
        if let Some(telemetry) = &self.telemetry {
            let mut record =
                runner_storage::SandboxOpRecord::new("home", Duration::ZERO, true, None);
            record.home = Some(observation);
            telemetry.record(record);
        }
    }

    fn observe_invalidated_entry(
        &self,
        run_id: RunId,
        cache_key: &str,
        outcome: HomeObservationOutcome,
        reason: &str,
    ) {
        let mut observation = HomeObservation::new(HomeObservationKind::Removal, outcome);
        observation.run_id = Some(run_id);
        observation.cache_key = Some(cache_key.to_owned());
        observation.reason = Some(reason.to_owned());
        self.observe_home(observation);
    }

    fn observe_checkout(
        &self,
        common: &HomeImageLeaseCommon<'_>,
        cache_key: &str,
        reason: &str,
        generation: Option<&str>,
    ) {
        let mut observation = HomeObservation::new(
            HomeObservationKind::Consumption,
            HomeObservationOutcome::Fallback,
        );
        observation.run_id = Some(common.run_id);
        observation.reuse_key = common.reuse_key.map(str::to_owned);
        observation.cache_key = Some(cache_key.to_owned());
        observation.profile_name = Some(common.profile_name.to_owned());
        observation.image_generation = generation.map(str::to_owned);
        observation.reason = Some(reason.to_owned());
        self.observe_home(observation);
    }

    fn observe_publication(
        &self,
        input: &HomeImagePromotionInput<'_>,
        outcome: HomeObservationOutcome,
        reason: &str,
        generation: Option<&str>,
        allocated: Option<u64>,
    ) {
        let mut observation = HomeObservation::new(HomeObservationKind::Publication, outcome);
        observation.run_id = Some(input.run_id);
        observation.reuse_key = Some(input.reuse_key.to_owned());
        observation.cache_key = Some(input.cache_key.to_owned());
        observation.profile_name = Some(input.profile_name.to_owned());
        observation.image_generation = generation.map(str::to_owned);
        observation.allocated_bytes = allocated;
        observation.reason = Some(reason.to_owned());
        self.observe_home(observation);
    }

    fn local_entry_lock_observation(&self, cache_key: &str) -> Option<HomeCacheLockObservation> {
        self.inner
            .entry_lock_owners
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .get(cache_key)
            .map(|registered| HomeCacheLockObservation {
                identity: Arc::clone(&registered.identity),
                owner: registered.owner,
            })
    }

    fn stable_local_entry_lock_owner(
        &self,
        cache_key: &str,
        before: Option<&HomeCacheLockObservation>,
    ) -> HomeCacheLockOwner {
        let after = self.local_entry_lock_observation(cache_key);
        match (before, after) {
            (Some(before), Some(after)) if Arc::ptr_eq(&before.identity, &after.identity) => {
                after.owner
            }
            _ => HomeCacheLockOwner::Unknown,
        }
    }

    fn local_reclamation_after_busy(
        &self,
        cache_key: &str,
        before: Option<&HomeCacheLockObservation>,
        allow_wait: bool,
    ) -> LocalReclamation {
        let mut owners = self
            .inner
            .entry_lock_owners
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        match owners.get_mut(cache_key) {
            Some(registered) if allow_wait && registered.reclaiming_count > 0 => {
                LocalReclamation::Waiting {
                    owner: registered.owner,
                    completion: registered
                        .reclamation_wait
                        .get_or_insert_with(|| watch::channel(ReclamationWaitState::Reclaiming).0)
                        .subscribe(),
                }
            }
            Some(registered)
                if before
                    .is_some_and(|before| Arc::ptr_eq(&before.identity, &registered.identity)) =>
            {
                LocalReclamation::Busy(registered.owner)
            }
            Some(_) => LocalReclamation::OwnerChanged,
            None if before.is_some() => LocalReclamation::OwnerChanged,
            _ => LocalReclamation::Busy(HomeCacheLockOwner::Unknown),
        }
    }

    async fn acquire_prepare_lock(
        &self,
        cache_key: &str,
        lock_policy: HomeImagePreparePolicy,
        cancel: &CancellationToken,
    ) -> LifecycleResult<PrepareLockOutcome> {
        let before = self.local_entry_lock_observation(cache_key);
        if let TryLock::Acquired(lock) =
            runner_host::lock::try_acquire_or_busy(self.entry_lock_path(cache_key)).await?
        {
            return Ok(PrepareLockOutcome::Acquired(lock));
        }
        if matches!(
            lock_policy,
            HomeImagePreparePolicy::TryCacheWithoutLockWait | HomeImagePreparePolicy::SkipCache
        ) {
            return Ok(PrepareLockOutcome::busy(
                self.stable_local_entry_lock_owner(cache_key, before.as_ref()),
                None,
            ));
        }

        #[cfg(any(test, feature = "test-support"))]
        if lock_policy == HomeImagePreparePolicy::TryCacheWithLockWait
            && let Some(gate) = &self.prepare_lock_test_gate
        {
            gate.enter_and_wait().await;
            return self.poll_prepare_lock(cache_key, before.as_ref()).await;
        }
        let HomeImagePreparePolicy::TryCacheUntil(deadline) = lock_policy else {
            return self
                .acquire_prepare_lock_after_busy(cache_key, lock_policy, before)
                .await;
        };
        let started = Instant::now();
        let busy = |since| {
            PrepareLockOutcome::busy(
                self.stable_local_entry_lock_owner(cache_key, before.as_ref()),
                since,
            )
        };
        if started >= deadline {
            return Ok(busy(None));
        }
        // Local reclamation and a remote publisher share one deadline. Active
        // local owners still decline immediately instead of polling the lock.
        let checkout = async {
            if before.is_some() || self.local_entry_lock_observation(cache_key).is_some() {
                return self
                    .acquire_prepare_lock_after_busy(cache_key, lock_policy, before.clone())
                    .await;
            }
            #[cfg(any(test, feature = "test-support"))]
            if let Some(gate) = &self.prepare_lock_test_gate {
                gate.enter_and_wait().await;
            }
            let lock = runner_host::lock::acquire(self.entry_lock_path(cache_key)).await?;
            Ok(PrepareLockOutcome::Acquired(lock))
        };
        tokio::select! {
            biased;
            _ = cancel.cancelled() => Ok(busy(Some(started))),
            result = timeout_at(deadline, checkout) => result.unwrap_or_else(|_| Ok(busy(Some(started)))),
        }
    }

    async fn acquire_prepare_lock_after_busy(
        &self,
        cache_key: &str,
        lock_policy: HomeImagePreparePolicy,
        mut before: Option<HomeCacheLockObservation>,
    ) -> LifecycleResult<PrepareLockOutcome> {
        let mut wait_started = None;
        let mut retry_after_owner_change = true;
        for _ in 0..MAX_RECLAMATION_WAIT_ATTEMPTS {
            let allow_wait = wait_started.is_none_or(|started| {
                Instant::now() < started + HOME_IMAGE_RECLAMATION_LOCK_TIMEOUT
            });
            match self.local_reclamation_after_busy(cache_key, before.as_ref(), allow_wait) {
                LocalReclamation::Waiting {
                    owner,
                    mut completion,
                } => {
                    retry_after_owner_change = true;
                    let started = *wait_started.get_or_insert_with(Instant::now);
                    let state = timeout_at(
                        started + HOME_IMAGE_RECLAMATION_LOCK_TIMEOUT,
                        completion.wait_for(|state| *state != ReclamationWaitState::Reclaiming),
                    )
                    .await;
                    match state {
                        Ok(Ok(state)) if *state == ReclamationWaitState::Stopped => {
                            return Ok(PrepareLockOutcome::busy(owner, wait_started));
                        }
                        Err(_) => return Ok(PrepareLockOutcome::busy(owner, wait_started)),
                        // A release or sender closure merits another real flock attempt.
                        Ok(_) => {}
                    }
                }
                // Recheck a changed registration without attributing the original
                // busy flock to an owner that may have acquired after that probe.
                LocalReclamation::OwnerChanged if std::mem::take(&mut retry_after_owner_change) => {
                }
                observation => {
                    if wait_started.is_none()
                        && lock_policy == HomeImagePreparePolicy::TryCacheWithLockWait
                    {
                        return self.poll_prepare_lock(cache_key, before.as_ref()).await;
                    }
                    let owner = match observation {
                        LocalReclamation::Busy(owner) => owner,
                        _ => HomeCacheLockOwner::Unknown,
                    };
                    return Ok(PrepareLockOutcome::busy(owner, wait_started));
                }
            }

            before = self.local_entry_lock_observation(cache_key);
            // Complete the single non-blocking flock probe instead of dropping
            // its blocking task handle on a boundary timeout.
            if let TryLock::Acquired(lock) =
                runner_host::lock::try_acquire_or_busy(self.entry_lock_path(cache_key)).await?
            {
                return Ok(PrepareLockOutcome::Acquired(lock));
            }
        }
        Ok(PrepareLockOutcome::busy(
            self.stable_local_entry_lock_owner(cache_key, before.as_ref()),
            wait_started,
        ))
    }

    async fn poll_prepare_lock(
        &self,
        cache_key: &str,
        before: Option<&HomeCacheLockObservation>,
    ) -> LifecycleResult<PrepareLockOutcome> {
        let started = Instant::now();
        let result = runner_host::lock::acquire_with_contention_timeout(
            self.entry_lock_path(cache_key),
            HOME_IMAGE_PREPARE_LOCK_TIMEOUT,
        )
        .await?;
        Ok(match result {
            TryLock::Acquired(lock) => PrepareLockOutcome::Acquired(lock),
            TryLock::Busy => PrepareLockOutcome::busy(
                self.stable_local_entry_lock_owner(cache_key, before),
                Some(started),
            ),
        })
    }

    pub fn expected_promotion_identity(
        &self,
        request: HomeImagePromotionIdentityRequest<'_>,
    ) -> Result<HomeImagePromotionIdentity, HomeImagePromotionIdentityMismatch> {
        if request.rootfs_hash.is_empty()
            || request.image_size_bytes == 0
            || !request.image_size_bytes.is_multiple_of(1024 * 1024)
        {
            return Err(HomeImagePromotionIdentityMismatch::RootfsHash);
        }
        let Some(working_dir) = normalize_safe_guest_working_dir(request.working_dir) else {
            return Err(HomeImagePromotionIdentityMismatch::UnsafeWorkingDir);
        };
        let cache_key = self.scoped_cache_key(
            request.profile_name,
            request.reuse_key,
            request.image_size_bytes,
        );

        Ok(HomeImagePromotionIdentity {
            sandbox_id: request.sandbox_id,
            profile_name: request.profile_name.to_owned(),
            rootfs_hash: request.rootfs_hash.to_owned(),
            reuse_key: request.reuse_key.to_owned(),
            working_dir,
            image_size_bytes: request.image_size_bytes,
            active_image: self.paths().active_home_image(&request.sandbox_id),
            cache_key,
        })
    }

    pub async fn lease_active(&self, request: HomeImageLeaseRequest<'_>) -> HomeImageLease {
        let common = HomeImageLeaseCommon::new(self, request.identity);
        let active_lease = |result, entry_lock, cache_key, lock_decision| {
            HomeImageLease::from_parts(
                common.lease_base(self),
                HomeImageLeaseState {
                    cache_key,
                    source_image: None,
                    consumed_cache_hit: false,
                    previous_storage: None,
                    entry_lock,
                    home_drive_enabled: request.home_drive_available,
                    result,
                    lock_decision,
                },
            )
        };

        if common.rootfs_hash.is_empty() || common.image_size_bytes == 0 {
            return active_lease(HomeCacheCheckoutResult::InvalidMetadata, None, None, None);
        }
        let Some(_) = common.safe_working_dir() else {
            warn!(
                run_id = %common.run_id,
                working_dir = %common.raw_working_dir,
                "home image cache active lease disabled for unsafe working directory"
            );
            return active_lease(HomeCacheCheckoutResult::InvalidWorkingDir, None, None, None);
        };
        let Some(reuse_key) = common.reuse_key else {
            return active_lease(HomeCacheCheckoutResult::NoReuseKey, None, None, None);
        };

        let cache_key = common.cache_key(self, reuse_key);
        let owner_before = self.local_entry_lock_observation(&cache_key);
        match runner_host::lock::try_acquire_or_busy(self.entry_lock_path(&cache_key)).await {
            Ok(runner_host::lock::TryLock::Acquired(lock)) => active_lease(
                HomeCacheCheckoutResult::Miss,
                Some(HomeEntryLock::new(
                    self,
                    &cache_key,
                    lock,
                    HomeCacheLockOwner::Active,
                    common.run_id,
                )),
                Some(cache_key),
                None,
            ),
            Ok(runner_host::lock::TryLock::Busy) => {
                let owner = self.stable_local_entry_lock_owner(&cache_key, owner_before.as_ref());
                info!(
                    run_id = %common.run_id,
                    cache_key,
                    owner = owner.as_str(),
                    "home image cache active lease lock busy; promotion disabled"
                );
                active_lease(
                    HomeCacheCheckoutResult::LockBusy,
                    None,
                    None,
                    Some(HomeCacheLockDecision::Busy(owner)),
                )
            }
            Err(e) => {
                info!(
                    run_id = %common.run_id,
                    cache_key,
                    error = %e,
                    "home image cache active lease lock unavailable; promotion disabled"
                );
                active_lease(
                    HomeCacheCheckoutResult::LockBusy,
                    None,
                    None,
                    Some(HomeCacheLockDecision::Unavailable),
                )
            }
        }
    }

    #[cfg(any(test, feature = "test-support"))]
    pub async fn prepare(&self, request: HomeImagePrepareRequest<'_>) -> HomeImageLease {
        self.prepare_with_policy(request, HomeImagePreparePolicy::TryCacheWithLockWait, None)
            .await
    }

    #[cfg(any(test, feature = "test-support"))]
    pub async fn prepare_with_policy(
        &self,
        request: HomeImagePrepareRequest<'_>,
        prepare_policy: HomeImagePreparePolicy,
        source_run_id: Option<RunId>,
    ) -> HomeImageLease {
        self.prepare_for_run(
            request,
            prepare_policy,
            source_run_id,
            &CancellationToken::new(),
        )
        .await
    }

    /// Match a required producer under the entry lock before retaining image pins.
    pub async fn prepare_for_run(
        &self,
        request: HomeImagePrepareRequest<'_>,
        prepare_policy: HomeImagePreparePolicy,
        source_run_id: Option<RunId>,
        cancel: &CancellationToken,
    ) -> HomeImageLease {
        if prepare_policy == HomeImagePreparePolicy::SkipCache {
            return self
                .lease_active(HomeImageLeaseRequest {
                    identity: request.identity,
                    home_drive_available: request.home_drive_required,
                })
                .await;
        }
        let common = HomeImageLeaseCommon::new(self, request.identity);
        let home_drive = |result,
                          source_image: Option<PathBuf>,
                          previous_storage: Option<StorageFingerprints>,
                          entry_lock,
                          cache_key,
                          home_drive_enabled,
                          lock_decision| {
            HomeImageLease::from_parts(
                common.lease_base(self),
                HomeImageLeaseState {
                    cache_key,
                    source_image,
                    consumed_cache_hit: false,
                    previous_storage,
                    entry_lock,
                    home_drive_enabled,
                    result,
                    lock_decision,
                },
            )
        };

        if common.rootfs_hash.is_empty() || common.image_size_bytes == 0 {
            return home_drive(
                HomeCacheCheckoutResult::InvalidMetadata,
                None,
                None,
                None,
                None,
                true,
                None,
            );
        }
        let Some(_) = common.safe_working_dir() else {
            warn!(
                run_id = %common.run_id,
                working_dir = %common.raw_working_dir,
                "home image cache disabled for unsafe working directory"
            );
            return home_drive(
                HomeCacheCheckoutResult::InvalidWorkingDir,
                None,
                None,
                None,
                None,
                request.home_drive_required,
                None,
            );
        };
        let Some(reuse_key) = common.reuse_key else {
            return home_drive(
                HomeCacheCheckoutResult::NoReuseKey,
                None,
                None,
                None,
                None,
                true,
                None,
            );
        };
        // Protect and inspect the requested image before considering pressure.
        // Same-filesystem consumption moves existing blocks; allocation safety
        // belongs at the provider's fresh/copy boundary. Maintenance owns GC.
        let cache_key = common.cache_key(self, reuse_key);
        let lock = match self
            .acquire_prepare_lock(&cache_key, prepare_policy, cancel)
            .await
        {
            Ok(PrepareLockOutcome::Acquired(lock)) => lock,
            Ok(PrepareLockOutcome::Busy { owner, waited }) => {
                if let Some(waited) = waited {
                    info!(
                        run_id = %common.run_id,
                        cache_key,
                        owner = owner.as_str(),
                        wait_ms = duration_ms(waited),
                        "home image cache lock remained busy; using fresh home image"
                    );
                } else {
                    info!(
                        run_id = %common.run_id,
                        cache_key,
                        owner = owner.as_str(),
                        wait_ms = 0,
                        "home image cache lock busy without retry; using fresh home image"
                    );
                }
                return home_drive(
                    HomeCacheCheckoutResult::LockBusy,
                    None,
                    None,
                    None,
                    None,
                    true,
                    Some(HomeCacheLockDecision::Busy(owner)),
                );
            }
            Err(e) => {
                info!(
                    run_id = %common.run_id,
                    cache_key,
                    error = %e,
                    "home image cache lock unavailable; using fresh home image"
                );
                return home_drive(
                    HomeCacheCheckoutResult::LockBusy,
                    None,
                    None,
                    None,
                    None,
                    true,
                    Some(HomeCacheLockDecision::Unavailable),
                );
            }
        };
        let lock = HomeEntryLock::new(
            self,
            &cache_key,
            lock,
            HomeCacheLockOwner::Active,
            common.run_id,
        );

        let entry_dir = self.home_image_cache_entry_dir(&cache_key);
        match remove_non_directory_home_cache_entry(&entry_dir).await {
            Ok(true) => {
                info!(
                    run_id = %common.run_id,
                    cache_key,
                    path = %entry_dir.display(),
                    "removed non-directory home image cache entry before checkout"
                );
                return home_drive(
                    HomeCacheCheckoutResult::Miss,
                    None,
                    None,
                    Some(lock),
                    Some(cache_key),
                    true,
                    None,
                );
            }
            Ok(false) => {}
            Err(e) => {
                warn!(
                    run_id = %common.run_id,
                    cache_key,
                    path = %entry_dir.display(),
                    error = %e,
                    "failed to remove non-directory home image cache entry before checkout"
                );
                return home_drive(
                    HomeCacheCheckoutResult::InvalidMetadata,
                    None,
                    None,
                    Some(lock),
                    Some(cache_key),
                    true,
                    None,
                );
            }
        }

        let metadata_path = self.home_image_cache_metadata(&cache_key);
        // Pin before reading: a replacement between decode and pinning must
        // never become authority to revoke a different selecting commit.
        let commit_pin = std::fs::symlink_metadata(&metadata_path)
            .ok()
            .and_then(|metadata| super::fs::PinnedImage::open(&metadata_path, metadata.len()).ok());
        let mut source_mismatch = false;
        let hit = match self
            .read_valid_metadata(
                &metadata_path,
                common.profile_name,
                reuse_key,
                common.image_size_bytes,
            )
            .await
        {
            Ok(Some(metadata))
                if source_run_id
                    .is_none_or(|source| metadata.image_generation == source.to_string()) =>
            {
                let previous = metadata.business.storage_fingerprints;
                let source = self
                    .entry_paths(&cache_key)
                    .image(&metadata.image_generation)
                    .ok_or_else(|| LifecycleError::Internal("invalid home generation".into()));
                match source {
                    Ok(source) => Some((source, previous, metadata.current_image)),
                    Err(_) => None,
                }
            }
            Ok(Some(_)) => {
                source_mismatch = true;
                None
            }
            Ok(None) => None,
            Err(e) => {
                warn!(
                    run_id = %common.run_id,
                    cache_key,
                    error = %e,
                    "home image cache metadata invalid; using fresh home image"
                );
                self.observe_checkout(&common, &cache_key, "invalid_metadata", None);
                let entry_dir = self.home_image_cache_entry_dir(&cache_key);
                match fs::remove_dir_all(&entry_dir).await {
                    Ok(()) => {
                        self.observe_invalidated_entry(
                            common.run_id,
                            &cache_key,
                            HomeObservationOutcome::Deleted,
                            "invalid_metadata",
                        );
                        return home_drive(
                            HomeCacheCheckoutResult::Miss,
                            None,
                            None,
                            Some(lock),
                            Some(cache_key),
                            true,
                            None,
                        );
                    }
                    Err(remove_error) if remove_error.kind() == std::io::ErrorKind::NotFound => {
                        return home_drive(
                            HomeCacheCheckoutResult::Miss,
                            None,
                            None,
                            Some(lock),
                            Some(cache_key),
                            true,
                            None,
                        );
                    }
                    Err(remove_error) => {
                        self.observe_invalidated_entry(
                            common.run_id,
                            &cache_key,
                            HomeObservationOutcome::Failed,
                            "invalid_metadata",
                        );
                        warn!(
                            run_id = %common.run_id,
                            cache_key,
                            error = %remove_error,
                            "failed to remove invalid home image cache entry"
                        );
                    }
                }
                return home_drive(
                    HomeCacheCheckoutResult::InvalidMetadata,
                    None,
                    None,
                    Some(lock),
                    Some(cache_key),
                    true,
                    None,
                );
            }
        };

        match hit {
            Some((source, previous, expected_image)) => {
                let pin = super::fs::PinnedImage::open(&source, common.image_size_bytes);
                if !pin
                    .as_ref()
                    .is_ok_and(|pin| pin.identity() == expected_image)
                {
                    self.observe_checkout(
                        &common,
                        &cache_key,
                        "source_identity_changed",
                        source
                            .file_name()
                            .and_then(|name| name.to_str())
                            .and_then(super::entry::image_generation),
                    );
                    return home_drive(
                        HomeCacheCheckoutResult::Miss,
                        None,
                        None,
                        Some(lock),
                        Some(cache_key),
                        true,
                        None,
                    );
                }
                let mut lease = home_drive(
                    HomeCacheCheckoutResult::Hit,
                    Some(source),
                    Some(previous),
                    Some(lock),
                    Some(cache_key),
                    true,
                    None,
                );
                lease.source_pin = pin.ok();
                // Pin the selecting commit too: handoff may revoke only this
                // exact file, after all fallible executor preparation succeeds.
                match commit_pin.filter(|pin| pin.validate_path(&metadata_path).is_ok()) {
                    Some(pin) => lease.selected_commit_pin = Some(pin),
                    None => {
                        lease.discard_cached_image();
                        return lease;
                    }
                }
                if let Some(lock) = lease.entry_lock.as_mut() {
                    lock.unused_selection
                        .store(true, std::sync::atomic::Ordering::Relaxed);
                }
                lease
            }
            None => {
                let result = match self.fs_stats().await {
                    Ok(stats)
                        if stats.available_bytes
                            >= self.pressure_thresholds(stats).reserve_bytes =>
                    {
                        HomeCacheCheckoutResult::Miss
                    }
                    _ => HomeCacheCheckoutResult::DiskPressure,
                };
                let mut lease =
                    home_drive(result, None, None, Some(lock), Some(cache_key), true, None);
                lease.source_mismatch = source_mismatch;
                lease
            }
        }
    }

    pub async fn held_home_states_for_profiles(
        &self,
        profile_image_sizes_bytes: &BTreeMap<&str, u64>,
    ) -> Vec<HeldHomeState> {
        self.held_home_states_matching_profiles(
            Some(profile_image_sizes_bytes),
            None,
            false,
            MetadataReader::scan(),
        )
        .await
        .states()
    }

    /// Performs the startup scan and returns the loaded and locked cache keys
    /// needed to connect subscribe-before-scan watcher state.
    pub async fn initial_held_home_states_for_profiles(
        &self,
        profile_image_sizes_bytes: &BTreeMap<&str, u64>,
    ) -> (Vec<HeldHomeState>, BTreeSet<String>, BTreeSet<String>) {
        let scan = self
            .home_cache_inventory_for_profiles(profile_image_sizes_bytes)
            .await;
        // The heartbeat projection omits cache keys, but startup needs the
        // deterministic keys for the watcher handoff before publishing it.
        let loaded_cache_keys = scan.projected_cache_keys();
        (scan.states(), scan.locked_keys, loaded_cache_keys)
    }

    /// Inspect cache state without a running profile configuration in tests.
    #[cfg(any(test, feature = "test-support"))]
    pub async fn held_home_states(&self) -> Vec<HeldHomeState> {
        self.held_home_states_matching_profiles(None, None, false, MetadataReader::scan())
            .await
            .states()
    }

    pub(super) async fn held_home_states_matching_profiles(
        &self,
        profile_image_sizes_bytes: Option<&BTreeMap<&str, u64>>,
        committed_cache_keys: Option<&BTreeSet<String>>,
        collect_locked_commits: bool,
        mut reader: MetadataReader,
    ) -> HomeCacheInventory {
        let owned_profiles: Option<BTreeMap<String, u64>> =
            profile_image_sizes_bytes.map(|profiles| {
                profiles
                    .iter()
                    .map(|(profile, size)| ((*profile).to_owned(), *size))
                    .collect()
            });
        let mut inventory = super::inventory::HomeCacheInventoryBuilder::default();
        let mut inspected_cache_keys = BTreeSet::new();
        if let Some(committed_cache_keys) = committed_cache_keys {
            let candidate_keys: Vec<String> = committed_cache_keys
                .iter()
                .take(MAX_HELD_HOME_STATES)
                .filter(|key| is_cache_key_name(key))
                .cloned()
                .collect();
            for cache_key in &candidate_keys {
                // Retain hints whose publisher temporarily has no metadata
                // for lock-free scope classification. Inspect each hint once.
                inspected_cache_keys.insert(cache_key.clone());
            }
            if !candidate_keys.is_empty() {
                let cache = self.clone();
                let profiles = owned_profiles.clone();
                let dispatcher = tracing::dispatcher::get_default(Clone::clone);
                let span = tracing::Span::current();
                let result = tokio::task::spawn_blocking(move || {
                    tracing::dispatcher::with_default(&dispatcher, || {
                        span.in_scope(|| {
                            let mut lock_batch =
                                runner_host::lock::ExistingSharedLockBatch::default();
                            for cache_key in candidate_keys {
                                match cache
                                    .try_inventory_entry_lock_blocking(&mut lock_batch, &cache_key)
                                {
                                    Ok(runner_host::lock::ExistingTryLock::Acquired(lock)) => {
                                        if let Some(state) = cache
                                            .publishable_held_home_state_blocking(
                                                &cache_key,
                                                profiles.as_ref(),
                                                &mut reader,
                                            )
                                        {
                                            inventory.insert(cache_key, state);
                                        }
                                        drop(lock);
                                    }
                                    Ok(runner_host::lock::ExistingTryLock::Missing) => {
                                        if let Some(state) = cache
                                            .publishable_held_home_state_blocking(
                                                &cache_key,
                                                profiles.as_ref(),
                                                &mut reader,
                                            )
                                        {
                                            inventory.insert(cache_key, state);
                                        }
                                    }
                                    Ok(runner_host::lock::ExistingTryLock::Busy) => {
                                        inventory.locked_keys.insert(cache_key);
                                    }
                                    Err(_) => {}
                                }
                            }
                            (inventory, reader)
                        })
                    })
                })
                .await;
                match result {
                    Ok((updated_inventory, updated_reader)) => {
                        inventory = updated_inventory;
                        reader = updated_reader;
                    }
                    Err(error) => std::panic::resume_unwind(error.into_panic()),
                }
            }
        }

        let (updated_inventory, updated_reader) = self
            .scan_home_cache_inventory(
                owned_profiles.clone(),
                collect_locked_commits,
                inspected_cache_keys,
                None,
                inventory,
                reader,
            )
            .await;
        inventory = updated_inventory;
        updated_reader.report_missing_fingerprints();
        if inventory.omitted_groups && !inventory.incomplete {
            // A group evicted early can become recent again later in arbitrary
            // directory order. Revisit the selected groups to recover their
            // earlier profiles without retaining an unbounded root inventory.
            let groups = inventory.selected_groups();
            let refill = inventory.refill();
            let (refill, _) = self
                .scan_home_cache_inventory(
                    owned_profiles,
                    collect_locked_commits,
                    BTreeSet::new(),
                    Some(groups),
                    refill,
                    MetadataReader::Recheck,
                )
                .await;
            inventory = refill;
        }
        inventory.finish()
    }

    async fn scan_home_cache_inventory(
        &self,
        profile_image_sizes_bytes: Option<BTreeMap<String, u64>>,
        collect_locked_commits: bool,
        inspected_cache_keys: BTreeSet<String>,
        groups: Option<BTreeSet<String>>,
        mut inventory: super::inventory::HomeCacheInventoryBuilder,
        mut reader: MetadataReader,
    ) -> (super::inventory::HomeCacheInventoryBuilder, MetadataReader) {
        #[cfg(any(test, feature = "test-support"))]
        self.inner
            .held_state_root_scan_count
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        #[cfg(any(test, feature = "test-support"))]
        self.inner.held_state_root_scan_notify.notify_waiters();
        #[cfg(any(test, feature = "test-support"))]
        if let Some(gate) = &self.inventory_test_gate {
            gate.enter_and_wait().await;
        }
        let cache = self.clone();
        let dispatcher = tracing::dispatcher::get_default(Clone::clone);
        let span = tracing::Span::current();
        let result = tokio::task::spawn_blocking(move || {
            tracing::dispatcher::with_default(&dispatcher, || {
                span.in_scope(|| {
                    let root = cache.home_image_cache_dir().to_path_buf();
                    let entries = match std::fs::read_dir(&root) {
                        Ok(entries) => entries,
                        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                            return (inventory, reader);
                        }
                        Err(e) => {
                            warn!(error = %e, "failed to scan home image cache");
                            inventory.incomplete = true;
                            return (inventory, reader);
                        }
                    };
                    let mut lock_batch = runner_host::lock::ExistingSharedLockBatch::default();
                    for entry in entries {
                        let entry = match entry {
                            Ok(entry) => entry,
                            Err(_) => {
                                inventory.incomplete = true;
                                break;
                            }
                        };
                        let path = entry.path();
                        let Ok(file_type) = entry.file_type() else {
                            continue;
                        };
                        if !file_type.is_dir() {
                            continue;
                        }
                        let Some(cache_key) = path.file_name().and_then(|name| name.to_str())
                        else {
                            continue;
                        };
                        if !is_cache_key_name(cache_key) || inspected_cache_keys.contains(cache_key)
                        {
                            continue;
                        }

                        // `cache_scope` is hashed into `cache_key` and `metadata.json` is
                        // atomically renamed, so confirmed foreign-scope entries cannot belong
                        // to this runner and need no lock syscalls.
                        let metadata_path = cache.home_image_cache_metadata(cache_key);
                        let preread = reader.read_blocking(&metadata_path).ok();
                        let preread_scope = preread.as_ref().map(|metadata| {
                            cache.classify_loaded_metadata_scope(cache_key, metadata)
                        });
                        if preread_scope == Some(HomeCacheScopeClassification::Foreign) {
                            continue;
                        }

                        match cache.try_inventory_entry_lock_blocking(&mut lock_batch, cache_key) {
                            Ok(runner_host::lock::ExistingTryLock::Acquired(lock)) => {
                                // Re-read under the shared lock so a promotion between pre-read
                                // and lock acquisition cannot advertise a stale generation.
                                let mut recheck = MetadataReader::Recheck;
                                let active_reader = if preread.is_none() {
                                    &mut reader
                                } else {
                                    &mut recheck
                                };
                                if let Some(state) = cache.publishable_held_home_state_blocking(
                                    cache_key,
                                    profile_image_sizes_bytes.as_ref(),
                                    active_reader,
                                ) && groups
                                    .as_ref()
                                    .is_none_or(|groups| groups.contains(&state.reuse_key))
                                {
                                    inventory.insert(cache_key.to_owned(), state);
                                }
                                drop(lock);
                            }
                            Ok(runner_host::lock::ExistingTryLock::Missing) => {
                                if let Some(metadata) = preread
                                    && std::fs::symlink_metadata(&path)
                                        .is_ok_and(|meta| meta.is_dir())
                                    && let Some(state) = cache
                                        .held_home_state_from_metadata_blocking(
                                            cache_key,
                                            metadata,
                                            profile_image_sizes_bytes.as_ref(),
                                        )
                                    && groups
                                        .as_ref()
                                        .is_none_or(|groups| groups.contains(&state.reuse_key))
                                {
                                    inventory.insert(cache_key.to_owned(), state);
                                }
                            }
                            Ok(runner_host::lock::ExistingTryLock::Busy) => {
                                if collect_locked_commits
                                    && inventory.locked_keys.len() < MAX_HELD_HOME_STATES
                                {
                                    let is_relevant = match preread_scope {
                                        Some(HomeCacheScopeClassification::Relevant) => true,
                                        Some(HomeCacheScopeClassification::Foreign) => false,
                                        Some(HomeCacheScopeClassification::Unclassified) | None => {
                                            cache.classify_metadata_scope_blocking(
                                                cache_key,
                                                &metadata_path,
                                                &mut MetadataReader::Recheck,
                                            ) == HomeCacheScopeClassification::Relevant
                                        }
                                    };
                                    if is_relevant {
                                        inventory.locked_keys.insert(cache_key.to_owned());
                                    }
                                }
                            }
                            Err(_) => {}
                        }
                    }
                    (inventory, reader)
                })
            })
        })
        .await;

        match result {
            Ok(done) => done,
            Err(error) => std::panic::resume_unwind(error.into_panic()),
        }
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn reset_held_state_root_scan_count(&self) {
        self.inner
            .held_state_root_scan_count
            .store(0, std::sync::atomic::Ordering::Relaxed);
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn held_state_root_scan_count(&self) -> usize {
        self.inner
            .held_state_root_scan_count
            .load(std::sync::atomic::Ordering::Relaxed)
    }

    #[cfg(any(test, feature = "test-support"))]
    pub async fn wait_for_held_state_root_scan_after(
        &self,
        previous_count: usize,
        timeout: Duration,
    ) -> usize {
        let deadline = tokio::time::Instant::now() + timeout;
        loop {
            let notified = self.inner.held_state_root_scan_notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();

            let count = self.held_state_root_scan_count();
            if count > previous_count {
                return count;
            }

            let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
            assert!(
                !remaining.is_zero(),
                "home cache did not start a held-state root scan within {timeout:?}"
            );
            tokio::time::timeout(remaining, notified)
                .await
                .unwrap_or_else(|_| {
                    panic!("home cache did not start a held-state root scan within {timeout:?}")
                });
        }
    }

    pub(super) fn publishable_held_home_state_blocking(
        &self,
        cache_key: &str,
        profile_image_sizes_bytes: Option<&BTreeMap<String, u64>>,
        reader: &mut MetadataReader,
    ) -> Option<HeldHomeState> {
        if !std::fs::symlink_metadata(self.home_image_cache_entry_dir(cache_key))
            .is_ok_and(|metadata| metadata.is_dir())
        {
            return None;
        }
        let metadata = reader
            .read_blocking(&self.home_image_cache_metadata(cache_key))
            .ok()?;
        self.held_home_state_from_metadata_blocking(cache_key, metadata, profile_image_sizes_bytes)
    }

    pub(super) fn held_home_state_from_metadata_blocking(
        &self,
        cache_key: &str,
        metadata: HomeCacheMetadata,
        profile_image_sizes_bytes: Option<&BTreeMap<String, u64>>,
    ) -> Option<HeldHomeState> {
        let source_run_id = metadata.image_generation.parse().ok()?;
        let publishable = metadata.format_version == CACHE_FORMAT_VERSION
            && metadata.cache_scope == self.inner.cache_scope
            && profile_image_sizes_bytes.is_none_or(|profile_image_sizes_bytes| {
                profile_image_sizes_bytes
                    .get(metadata.profile_name.as_str())
                    .is_some_and(|size| *size == metadata.current_image.len)
            })
            && self.metadata_matches_cache_key(cache_key, &metadata)
            && self.metadata_matches_current_image_blocking(cache_key, &metadata);
        publishable.then(|| HeldHomeState {
            reuse_key: metadata.reuse_key,
            last_completed_at: metadata.last_completed_at,
            home_caches: vec![HomeCacheCapability {
                profile: metadata.profile_name,
                home_affinity_version: HOME_AFFINITY_VERSION,
                source_run_id,
            }],
        })
    }

    async fn invalidate_cache_entry(
        &self,
        run_id: RunId,
        cache_key: &str,
        reason: &str,
    ) -> LifecycleResult<bool> {
        let entry_dir = self.home_image_cache_entry_dir(cache_key);
        match remove_home_cache_path_if_exists(&entry_dir).await {
            Ok(removed) => {
                if removed {
                    self.observe_invalidated_entry(
                        run_id,
                        cache_key,
                        HomeObservationOutcome::Deleted,
                        reason,
                    );
                }
                Ok(removed)
            }
            Err(e) => {
                self.observe_invalidated_entry(
                    run_id,
                    cache_key,
                    HomeObservationOutcome::Failed,
                    reason,
                );
                Err(e.into())
            }
        }
    }
}

impl HomeImageLease {
    pub fn with_first_run(mut self, is_first_run: Option<bool>) -> Self {
        self.cache.is_first_run = is_first_run;
        self
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn working_dir(&self) -> &str {
        &self.working_dir
    }

    /// Physical key already established by the owning lease, for confirmed
    /// publication updates to the advisory in-memory inventory.
    pub fn cache_key(&self) -> Option<&str> {
        self.cache_key.as_deref()
    }

    pub fn result(&self) -> HomeCacheCheckoutResult {
        self.result
    }

    pub fn source_identity(&self) -> Option<HomeImageSourceIdentity<'_>> {
        Some(HomeImageSourceIdentity {
            cache_key: self.cache_key.as_deref()?,
            profile_name: &self.profile_name,
            image_generation: self
                .source_image
                .as_deref()?
                .file_name()?
                .to_str()
                .and_then(super::entry::image_generation)?,
        })
    }

    /// Non-reuse diagnostics. A hit is reported only at actual Agent startup.
    pub fn checkout_observation(&self) -> Option<HomeObservation> {
        let (outcome, reason) = match self.result {
            HomeCacheCheckoutResult::Hit => return None,
            HomeCacheCheckoutResult::Miss if self.source_mismatch => {
                (HomeObservationOutcome::Fallback, Some("source_mismatch"))
            }
            HomeCacheCheckoutResult::Miss => (HomeObservationOutcome::Fallback, Some("cache_miss")),
            HomeCacheCheckoutResult::NoReuseKey => {
                (HomeObservationOutcome::Skipped, Some("no_reuse_key"))
            }
            HomeCacheCheckoutResult::InvalidWorkingDir => (
                HomeObservationOutcome::Fallback,
                Some("invalid_working_dir"),
            ),
            HomeCacheCheckoutResult::InvalidMetadata => {
                (HomeObservationOutcome::Fallback, Some("invalid_metadata"))
            }
            HomeCacheCheckoutResult::DiskPressure => {
                (HomeObservationOutcome::Fallback, Some("disk_pressure"))
            }
            HomeCacheCheckoutResult::LockBusy => match self.lock_decision? {
                HomeCacheLockDecision::Busy(owner) => {
                    (HomeObservationOutcome::Busy, Some(owner.as_str()))
                }
                HomeCacheLockDecision::Unavailable => (HomeObservationOutcome::Unavailable, None),
            },
        };
        Some(self.consumption_observation(None, outcome, reason))
    }

    pub fn observe_consumption(
        &self,
        run_id: Option<RunId>,
        outcome: HomeObservationOutcome,
        reason: &str,
    ) {
        self.cache
            .observe_home(self.consumption_observation(run_id, outcome, Some(reason)));
    }

    pub fn consumption_observation(
        &self,
        run_id: Option<RunId>,
        outcome: HomeObservationOutcome,
        reason: Option<&str>,
    ) -> HomeObservation {
        let mut observation = HomeObservation::new(HomeObservationKind::Consumption, outcome);
        observation.run_id = run_id;
        observation.reuse_key = self.reuse_key.clone();
        observation.cache_key = self.cache_key.clone();
        observation.profile_name = Some(self.profile_name.clone());
        observation.image_generation = self
            .source_image
            .as_deref()
            .and_then(|path| path.file_name())
            .and_then(|name| name.to_str())
            .and_then(super::entry::image_generation)
            .map(str::to_owned);
        observation.reason = reason.map(str::to_owned);
        observation.is_first_run = self.cache.is_first_run;
        observation
    }

    pub fn is_cache_hit(&self) -> bool {
        self.result == HomeCacheCheckoutResult::Hit
    }

    /// Invalidate all image-dependent candidates when preparation chooses a pristine retry.
    pub fn discard_cached_image(&mut self) {
        self.source_image = None;
        self.source_pin = None;
        self.selected_commit_pin = None;
        self.previous_storage = None;
        self.result = HomeCacheCheckoutResult::Miss;
    }

    pub fn previous_storage(&self) -> Option<&StorageFingerprints> {
        self.previous_storage.as_ref()
    }

    pub async fn invalidate(&self, run_id: RunId, reason: &str) -> LifecycleResult<bool> {
        if !self.consumed_cache_hit {
            return Ok(false);
        }
        let Some(cache_key) = self.cache_key.as_deref() else {
            return Ok(false);
        };
        self.cache
            .invalidate_cache_entry(run_id, cache_key, reason)
            .await
    }

    #[cfg(any(test, feature = "test-support"))]
    pub async fn promote(
        self,
        run_id: RunId,
        terminal_status: HomeCacheTerminalStatus,
        completed_at: String,
        storage_fingerprints: &StorageFingerprints,
    ) -> LifecycleResult<bool> {
        let Some(context) = self.into_promotion_context(HomeImagePromotionRequest {
            run_id,
            sandbox_id: sandbox::SandboxId::new_v4(),
            terminal_status,
            completed_at,
            storage_fingerprints: storage_fingerprints.clone(),
        }) else {
            return Ok(false);
        };
        let _reclamation = context.begin_reclamation();
        let promotion = context;
        let outcome = promotion.promote().await?;
        Ok(matches!(outcome, HomeImagePromotionOutcome::Promoted))
    }

    fn promotion_target(&self) -> Option<HomeImagePromotionTarget> {
        if !self.home_drive_enabled
            || (self.is_cache_hit() && !self.consumed_cache_hit)
            || !is_safe_guest_working_dir(&self.working_dir)
            || self.rootfs_hash.is_empty()
            || self.image_size_bytes == 0
            || !self.image_size_bytes.is_multiple_of(1024 * 1024)
        {
            return None;
        }

        match self.result {
            HomeCacheCheckoutResult::Hit | HomeCacheCheckoutResult::Miss => {
                Some(HomeImagePromotionTarget {
                    cache_key: self.cache_key.clone()?,
                    reuse_key: self.reuse_key.clone()?,
                })
            }
            HomeCacheCheckoutResult::NoReuseKey => None,
            HomeCacheCheckoutResult::InvalidWorkingDir
            | HomeCacheCheckoutResult::LockBusy
            | HomeCacheCheckoutResult::InvalidMetadata
            | HomeCacheCheckoutResult::DiskPressure => None,
        }
    }

    pub fn into_promotion_context(
        mut self,
        request: HomeImagePromotionRequest,
    ) -> Option<HomeImagePromotionContext> {
        let HomeImagePromotionRequest {
            run_id,
            sandbox_id,
            terminal_status,
            completed_at,
            storage_fingerprints,
        } = request;
        let Some(target) = self.promotion_target() else {
            let mut observation = HomeObservation::new(
                HomeObservationKind::Publication,
                HomeObservationOutcome::Skipped,
            );
            observation.run_id = Some(run_id);
            observation.reuse_key = self.reuse_key.clone();
            observation.cache_key = self.cache_key.clone();
            observation.profile_name = Some(self.profile_name.clone());
            observation.reason = Some(
                match self.result {
                    HomeCacheCheckoutResult::NoReuseKey => "no_reuse_key",
                    HomeCacheCheckoutResult::InvalidWorkingDir => "invalid_working_dir",
                    HomeCacheCheckoutResult::LockBusy => "entry_lock_busy",
                    HomeCacheCheckoutResult::InvalidMetadata => "invalid_metadata",
                    HomeCacheCheckoutResult::DiskPressure => "disk_pressure",
                    HomeCacheCheckoutResult::Hit | HomeCacheCheckoutResult::Miss => {
                        "home_drive_unavailable"
                    }
                }
                .into(),
            );
            self.cache.observe_home(observation);
            return None;
        };
        let storage_fingerprints = match terminal_status {
            HomeCacheTerminalStatus::Success => storage_fingerprints,
            HomeCacheTerminalStatus::NonzeroExit | HomeCacheTerminalStatus::Cancelled => {
                storage_fingerprints.tainted_paths_including(self.previous_storage.as_ref())
            }
        };

        let mut entry_lock = self.entry_lock.take();
        if let Some(entry_lock) = entry_lock.as_mut() {
            entry_lock.set_owner(HomeCacheLockOwner::Finalizing);
        }

        Some(HomeImagePromotionContext {
            cache: self.cache.clone(),
            cache_key: target.cache_key,
            entry_lock,
            run_id,
            sandbox_id,
            profile_name: self.profile_name.clone(),
            rootfs_hash: self.rootfs_hash.clone(),
            reuse_key: target.reuse_key,
            working_dir: self.working_dir.clone(),
            active_image: self.active_image.clone(),
            image_size_bytes: self.image_size_bytes,
            consumed_cache_hit: self.consumed_cache_hit,
            terminal_status,
            completed_at,
            business: HomeCacheBusiness {
                storage_fingerprints,
                session_source: None,
            },
            publication: Arc::new(tokio::sync::Mutex::new(
                publication::PublicationProgress::default(),
            )),
        })
    }
}

impl HomeImagePromotionContext {
    pub(crate) fn begin_reclamation(&self) -> Option<HomeReclamationGuard> {
        self.entry_lock
            .as_ref()
            .and_then(HomeEntryLock::begin_reclamation)
    }

    /// Required cleanup preserves CPU custody on failure while allowing queued
    /// owners to report no progress if every slot needs explicit recovery.
    pub async fn acquire_required_idle_home_reclamation_permit(
        &self,
    ) -> LifecycleResult<super::IdleHomeReclamationPermit> {
        let timing = self.start_timing(HomePhase::IdleReclamationAdmission);
        let result = self.cache.idle_home_reclamation.acquire_required().await;
        timing.finish(if result.is_ok() {
            HomeObservationOutcome::Completed
        } else {
            HomeObservationOutcome::Failed
        });
        result
    }

    pub async fn acquire_idle_home_reclamation_permit(
        &self,
    ) -> LifecycleResult<tokio::sync::OwnedSemaphorePermit> {
        self.acquire_idle_home_reclamation_permit_after(None).await
    }

    pub(crate) async fn acquire_idle_home_reclamation_permit_after(
        &self,
        previous: Option<tokio::sync::oneshot::Receiver<()>>,
    ) -> LifecycleResult<tokio::sync::OwnedSemaphorePermit> {
        let timing = self.start_timing(HomePhase::IdleReclamationAdmission);
        if let Some(previous) = previous {
            // A lost predecessor must not strand the rest of a drain.
            let _ = previous.await;
        }
        let result = self.cache.acquire_idle_home_reclamation_permit().await;
        timing.finish(if result.is_ok() {
            HomeObservationOutcome::Completed
        } else {
            HomeObservationOutcome::Failed
        });
        result
    }

    pub(crate) fn start_timing(&self, phase: HomePhase) -> HomePhaseTimer {
        HomePhaseTimer::new(&self.cache, self.run_id, &self.cache_key, phase)
    }

    pub(crate) fn fresh_home_drive(&self) -> sandbox::HomeDriveConfig {
        sandbox::HomeDriveConfig {
            size_mb: home_image_size_mb(self.image_size_bytes),
            space_reserve: super::HOME_IMAGE_SPACE_RESERVE,
            seed_image: None,
        }
    }

    pub(crate) fn record_session_source(&mut self, source: Option<SessionSource>) {
        self.business.session_source =
            source.filter(|s| self.cache.session_backup.is_some() && s.is_valid());
    }

    pub(crate) fn clear_storage_after_replacement(&mut self) {
        // No previous storage or artifact mount was copied to the clean Home.
        self.business.storage_fingerprints = StorageFingerprints::default();
    }

    pub fn publication_generation(&self) -> String {
        self.run_id.to_string()
    }

    pub fn rootfs_hash(&self) -> &str {
        &self.rootfs_hash
    }

    pub fn run_id(&self) -> RunId {
        self.run_id
    }

    pub fn terminal_status(&self) -> HomeCacheTerminalStatus {
        self.terminal_status
    }

    pub fn sandbox_id(&self) -> sandbox::SandboxId {
        self.sandbox_id
    }

    pub fn profile_name(&self) -> &str {
        &self.profile_name
    }

    pub fn reuse_key(&self) -> &str {
        &self.reuse_key
    }

    pub fn validate_identity(
        &self,
        expected: &HomeImagePromotionIdentity,
    ) -> Result<(), HomeImagePromotionIdentityMismatch> {
        if self.sandbox_id != expected.sandbox_id {
            return Err(HomeImagePromotionIdentityMismatch::SandboxId);
        }
        if self.profile_name != expected.profile_name {
            return Err(HomeImagePromotionIdentityMismatch::ProfileName);
        }
        if self.rootfs_hash != expected.rootfs_hash {
            return Err(HomeImagePromotionIdentityMismatch::RootfsHash);
        }
        if self.reuse_key != expected.reuse_key {
            return Err(HomeImagePromotionIdentityMismatch::ReuseKey);
        }
        if self.working_dir != expected.working_dir {
            return Err(HomeImagePromotionIdentityMismatch::WorkingDir);
        }
        if self.image_size_bytes != expected.image_size_bytes {
            return Err(HomeImagePromotionIdentityMismatch::ImageSizeBytes);
        }
        if self.active_image != expected.active_image {
            return Err(HomeImagePromotionIdentityMismatch::ActiveImage);
        }
        if self.cache_key != expected.cache_key {
            return Err(HomeImagePromotionIdentityMismatch::CacheKey);
        }
        Ok(())
    }

    pub fn validate_expected_identity(
        &self,
        cache: &HomeImageCache,
        request: HomeImagePromotionIdentityRequest<'_>,
    ) -> Result<(), HomeImagePromotionIdentityMismatch> {
        let expected = cache.expected_promotion_identity(request)?;
        self.validate_identity(&expected)
    }

    pub fn validate_stored_cache_identity(
        &self,
        request: HomeImagePromotionIdentityRequest<'_>,
    ) -> Result<(), HomeImagePromotionIdentityMismatch> {
        self.validate_expected_identity(&self.cache, request)
    }

    pub fn observe_publication(&self, outcome: HomeObservationOutcome, reason: &str) {
        let mut observation = HomeObservation::new(HomeObservationKind::Publication, outcome);
        observation.run_id = Some(self.run_id);
        observation.reuse_key = Some(self.reuse_key.clone());
        observation.cache_key = Some(self.cache_key.clone());
        observation.profile_name = Some(self.profile_name.clone());
        observation.reason = Some(reason.to_owned());
        self.cache.observe_home(observation);
    }

    pub async fn abandon_unpublished(self, reason: &str) -> LifecycleResult<bool> {
        let _reclamation = self.begin_reclamation();
        let promotion = self;
        let progress = promotion.publication.clone().lock_owned().await;
        if progress.started() {
            return Ok(false);
        }
        let Self {
            cache,
            cache_key,
            entry_lock,
            run_id,
            sandbox_id,
            profile_name,
            reuse_key,
            consumed_cache_hit,
            ..
        } = promotion;
        let Some(entry_lock) = entry_lock else {
            info!(
                run_id = %run_id,
                sandbox_id = %sandbox_id,
                profile_name,
                reuse_key_fingerprint = %runner_host::paths::short_digest(&reuse_key),
                reuse_key_kind = runner_types::types::reuse_key_kind(&reuse_key),
                cache_key,
                reason,
                "home image cache promotion context abandoned without entry lock"
            );
            return Ok(false);
        };
        if consumed_cache_hit {
            let removed = cache
                .invalidate_cache_entry(run_id, &cache_key, reason)
                .await?;
            if removed {
                entry_lock
                    .retire_unused_lock(cache.entry_lock_path(&cache_key))
                    .await;
            }
            return Ok(removed);
        }
        // A miss did not consume the older committed baseline. Preserve it.
        Ok(false)
    }

    pub async fn invalidate_current(self, reason: &str) -> LifecycleResult<bool> {
        let _reclamation = self.begin_reclamation();
        let promotion = self;
        let progress = promotion.publication.clone().lock_owned().await;
        if progress.started() {
            return Ok(false);
        }
        let Self {
            cache,
            cache_key,
            entry_lock,
            run_id,
            consumed_cache_hit,
            ..
        } = promotion;
        let entry_lock = match entry_lock {
            Some(lock) => lock,
            None => match runner_host::lock::try_acquire(cache.entry_lock_path(&cache_key)).await {
                Ok(lock) => HomeEntryLock::new(
                    &cache,
                    &cache_key,
                    lock,
                    HomeCacheLockOwner::Finalizing,
                    run_id,
                ),
                Err(e) => {
                    warn!(
                        run_id = %run_id,
                        cache_key,
                        reason,
                        error = %e,
                        "home image cache baseline invalidation failed: late entry lock unavailable"
                    );
                    return Err(LifecycleError::Internal(format!(
                        "home image cache baseline invalidation lock unavailable: {e}"
                    )));
                }
            },
        };
        if consumed_cache_hit {
            let removed = cache
                .invalidate_cache_entry(run_id, &cache_key, reason)
                .await?;
            if removed {
                entry_lock
                    .retire_unused_lock(cache.entry_lock_path(&cache_key))
                    .await;
            }
            return Ok(removed);
        }
        // A miss did not consume the older committed baseline. Preserve it.
        Ok(false)
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn try_into_active_lease(
        self,
        expected: &HomeImagePromotionIdentity,
        home_drive_available: bool,
    ) -> Result<HomeImageLease, HomeImagePromotionIdentityMismatch> {
        self.validate_identity(expected)?;
        if !self.can_reactivate() {
            return Err(HomeImagePromotionIdentityMismatch::PublicationStarted);
        }
        Ok(self.into_active_lease_unchecked(home_drive_available))
    }

    pub fn try_into_active_lease_preserving_context(
        self,
        expected: &HomeImagePromotionIdentity,
        home_drive_available: bool,
    ) -> Result<HomeImageLease, Box<HomeImagePromotionIdentityFailure>> {
        let identity = self.validate_identity(expected).and_then(|()| {
            if self.can_reactivate() {
                Ok(())
            } else {
                Err(HomeImagePromotionIdentityMismatch::PublicationStarted)
            }
        });
        if let Err(mismatch) = identity {
            return Err(Box::new(HomeImagePromotionIdentityFailure {
                promotion: self,
                mismatch,
            }));
        }
        Ok(self.into_active_lease_unchecked(home_drive_available))
    }

    fn can_reactivate(&self) -> bool {
        self.publication
            .try_lock()
            .is_ok_and(|progress| !progress.started())
    }

    fn into_active_lease_unchecked(self, home_drive_available: bool) -> HomeImageLease {
        let Self {
            cache,
            cache_key,
            mut entry_lock,
            run_id: _,
            sandbox_id: _,
            profile_name,
            rootfs_hash,
            reuse_key,
            working_dir,
            active_image,
            image_size_bytes,
            consumed_cache_hit,
            terminal_status: _,
            completed_at: _,
            business,
            publication: _,
        } = self;
        if let Some(entry_lock) = entry_lock.as_mut() {
            entry_lock.set_owner(HomeCacheLockOwner::Active);
        }
        let base = HomeImageLeaseBase {
            cache,
            profile_name,
            rootfs_hash,
            reuse_key: Some(reuse_key),
            working_dir,
            active_image,
            image_size_bytes,
        };
        HomeImageLease::from_parts(
            base,
            HomeImageLeaseState {
                cache_key: Some(cache_key),
                source_image: None,
                consumed_cache_hit,
                previous_storage: Some(business.storage_fingerprints),
                entry_lock,
                home_drive_enabled: home_drive_available,
                result: HomeCacheCheckoutResult::Miss,
                lock_decision: None,
            },
        )
    }
}

pub fn cap_held_home_states(states: Vec<HeldHomeState>) -> Vec<HeldHomeState> {
    struct ObservedHomeState {
        last_completed_at: String,
        home_caches: BTreeMap<String, (String, HomeCacheCapability)>,
    }

    let mut by_reuse_key = BTreeMap::<String, ObservedHomeState>::new();
    for state in states {
        let reuse_key = state.reuse_key.clone();
        let observed = by_reuse_key
            .entry(reuse_key)
            .or_insert_with(|| ObservedHomeState {
                last_completed_at: state.last_completed_at.clone(),
                home_caches: BTreeMap::new(),
            });
        if state.last_completed_at > observed.last_completed_at {
            observed.last_completed_at = state.last_completed_at.clone();
        }
        for home_cache in state.home_caches {
            match observed.home_caches.entry(home_cache.profile.clone()) {
                std::collections::btree_map::Entry::Vacant(entry) => {
                    entry.insert((state.last_completed_at.clone(), home_cache));
                }
                std::collections::btree_map::Entry::Occupied(mut entry) => {
                    let (existing_completed_at, existing) = entry.get_mut();
                    let capability_order = home_cache
                        .home_affinity_version
                        .cmp(&existing.home_affinity_version);
                    if capability_order.is_gt()
                        || (capability_order.is_eq()
                            && state.last_completed_at > *existing_completed_at)
                    {
                        *existing_completed_at = state.last_completed_at.clone();
                        *existing = home_cache;
                    }
                }
            }
        }
    }

    let mut states: Vec<HeldHomeState> = by_reuse_key
        .into_iter()
        .map(|(reuse_key, state)| HeldHomeState {
            reuse_key,
            last_completed_at: state.last_completed_at,
            home_caches: state
                .home_caches
                .into_values()
                .map(|(_, home_cache)| home_cache)
                .take(MAX_HOME_CACHES_PER_REUSE_KEY)
                .collect(),
        })
        .collect();
    states.sort_unstable_by(|a, b| {
        b.last_completed_at
            .cmp(&a.last_completed_at)
            .then_with(|| a.reuse_key.cmp(&b.reuse_key))
    });

    let mut retained = Vec::new();
    let mut retained_home_caches = 0;
    for mut state in states {
        if retained.len() == MAX_HELD_HOME_STATES
            || retained_home_caches == MAX_HOME_CACHES_PER_HEARTBEAT
        {
            break;
        }
        let remaining = MAX_HOME_CACHES_PER_HEARTBEAT - retained_home_caches;
        state.home_caches.truncate(remaining);
        if state.home_caches.is_empty() {
            continue;
        }
        retained_home_caches += state.home_caches.len();
        retained.push(state);
    }
    retained.sort_unstable_by(|a, b| a.reuse_key.cmp(&b.reuse_key));
    retained
}
