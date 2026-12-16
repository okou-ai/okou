use std::panic::AssertUnwindSafe;
use std::sync::Arc;
use std::time::{Duration, Instant};

use futures_util::FutureExt;
use sandbox::{
    DeviceRateLimits, Sandbox, SandboxBackingProcess, SandboxFactory,
    SandboxFinalExecParkHandoffPoint, SandboxId, SandboxUnparkObserver,
};
use tokio::sync::oneshot;

use crate::guest_timezone::GuestTimezoneIntent;
use crate::home_image_cache::{
    HomeImageCache, HomeImagePromotionContext, HomeImagePromotionIdentityMismatch,
    HomeImagePromotionIdentityRequest,
};
use crate::home_promotion::{
    PreparedHomeImagePromotion, abandon_unpublished_home_promotion,
    prepare_home_image_from_parked_sandbox,
};
use crate::resource_budget::BudgetLease;
use crate::storage_fingerprints::StorageFingerprints;
use runner_types::ids::RunId;
use uuid::Uuid;

use super::park_transition::IdleParkCandidate;
use crate::captured_backing::CapturedBacking;
use crate::host_memory_operations::MemoryOperationError;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum IdleSandboxKind {
    Exact,
    Blank,
}

/// Exact inventory belongs to a reuse identity; a ready blank belongs only to its sandbox.
#[derive(Clone, Debug, Eq, PartialEq, Ord, PartialOrd)]
pub enum IdleSandboxIdentity {
    Exact(String),
    Blank(SandboxId),
}

impl IdleSandboxIdentity {
    pub fn kind(&self) -> IdleSandboxKind {
        match self {
            Self::Exact(_) => IdleSandboxKind::Exact,
            Self::Blank(_) => IdleSandboxKind::Blank,
        }
    }

    pub fn reuse_key(&self) -> Option<&str> {
        match self {
            Self::Exact(reuse_key) => Some(reuse_key),
            Self::Blank(_) => None,
        }
    }

    fn into_reuse_key(self) -> Option<String> {
        match self {
            Self::Exact(reuse_key) => Some(reuse_key),
            Self::Blank(_) => None,
        }
    }
}

#[derive(Clone)]
pub(super) struct IdleSandboxMetadata {
    pub(super) identity: IdleSandboxIdentity,
    /// Actual producer; tenant-free blank preparation has no producing Run.
    pub(super) source_run_id: Option<RunId>,
    /// Identity of the parked sandbox. Survives reuse (next job's `run_id`
    /// differs, but `sandbox_id` stays the same) and is the join key for
    /// doctor / kill / home-dir naming.
    pub(super) sandbox_id: SandboxId,
    pub(super) profile_name: String,
    pub(super) rootfs_hash: String,
    pub(super) device_rate_limits: Option<DeviceRateLimits>,
    pub(super) source_ip: String,
    /// Version fingerprints of storages downloaded in the previous turn.
    /// Used to skip re-downloading unchanged entries on reuse.
    pub(super) storage_fingerprints: StorageFingerprints,
    pub(super) guest_timezone_intent: GuestTimezoneIntent,
    /// Local completion time of the producing Run.
    ///
    /// This stays `None` for blanks. For a new exact candidate, it is `None`
    /// until finalization records the time. Heartbeat reuse entries require
    /// both a source Run and a completion time.
    pub(super) last_completed_at: Option<String>,
}

impl IdleSandboxMetadata {
    pub(super) fn reuse_key(&self) -> Option<&str> {
        self.identity.reuse_key()
    }

    fn with_last_completed_at(mut self, last_completed_at: String) -> Self {
        debug_assert_eq!(self.identity.kind(), IdleSandboxKind::Exact);
        self.last_completed_at = Some(last_completed_at);
        self
    }

    fn is_blank(&self) -> bool {
        self.identity.kind() == IdleSandboxKind::Blank
    }
}

pub(super) struct IdleSandboxResources {
    pub(super) sandbox: Box<dyn Sandbox>,
    /// Required for idle-owned/rejected destroy. Reuse discards this because
    /// the active job already has the runner's current sandbox factory.
    pub(super) factory: Arc<Box<dyn SandboxFactory>>,
    pub(super) home_promotion: Option<HomeImagePromotionContext>,
}

impl IdleSandboxResources {
    /// Refresh the proof before admission while the caller exclusively owns the resource.
    pub(super) fn refresh_retirement_backing(
        &self,
        retirement_backing: &mut Option<CapturedBacking>,
    ) -> Result<(), MemoryOperationError> {
        *retirement_backing = None;
        let captured = std::panic::catch_unwind(AssertUnwindSafe(|| {
            let process = self
                .sandbox
                .backing_process()
                .ok_or(MemoryOperationError::MissingBacking)?;
            Ok(CapturedBacking::capture(process))
        }))
        .unwrap_or(Err(MemoryOperationError::ProducerLost))?;
        *retirement_backing = Some(captured);
        Ok(())
    }

    pub(super) fn into_destroy_payload(self, policy: HomePromotionPolicy) -> IdleDestroyPayload {
        IdleDestroyPayload {
            resources: self,
            home_promotion_policy: policy,
        }
    }

    fn into_reuse_parts(self) -> (Box<dyn Sandbox>, Option<HomeImagePromotionContext>) {
        let Self {
            sandbox,
            factory: _,
            home_promotion,
        } = self;
        (sandbox, home_promotion)
    }
}

pub(super) enum HomePromotionPolicy {
    Promote(Option<DrainAdmission>),
    AbandonUnpublished(&'static str),
}

pub(super) struct DrainAdmission {
    previous: Option<oneshot::Receiver<()>>,
    admitted: oneshot::Sender<()>,
}

/// A parked sandbox owned by the caller before idle pool admission.
///
/// An exact candidate carries a reuse key and the ID of the producing Run.
/// A [blank](Self::blank) is identified by sandbox ID alone and has neither
/// a reuse key nor a producing Run. The pool lists blanks in local status
/// and omits them from the heartbeat's list of reusable sandboxes. Use
/// [`reserve_blank`](super::IdlePool::reserve_blank) with a matching profile
/// and device rate limits to reserve one.
///
/// Parking alone does not guarantee clean cross-run reuse or snapshot readiness.
#[must_use = "parked idle candidates must be accepted by the idle pool or explicitly destroyed"]
pub struct ParkedIdleCandidate {
    pub(super) resources: IdleSandboxResources,
    pub(super) metadata: IdleSandboxMetadata,
    pub(super) budget_lease: BudgetLease,
    pub(super) retirement_backing: Option<CapturedBacking>,
}

/// Quiesced, fenced, still-running sandbox that may only be handed to its
/// waiting source-bound successor or destroyed. It is never generic idle inventory.
#[must_use = "immediate handoff candidates must be bound to a claimant or explicitly destroyed"]
pub struct ImmediateHandoffCandidate {
    pub(super) resources: IdleSandboxResources,
    pub(super) metadata: IdleSandboxMetadata,
    pub(super) budget_lease: BudgetLease,
    pub(super) handoff_point: SandboxFinalExecParkHandoffPoint,
    pub(super) retirement_backing: Option<CapturedBacking>,
}

/// Sandbox bound to one claimed source-bound successor without entering the
/// generic idle pool.
#[must_use = "finalizing handoff candidates must be activated or explicitly destroyed"]
pub struct FinalizingHandoffCandidate {
    candidate: IdleParkCandidate,
    successor_run_id: RunId,
    predecessor_run_id: RunId,
}

impl ParkedIdleCandidate {
    /// Capture this resource's exact backing while exclusively caller-owned,
    /// outside inventory/accounting locks. Failure preserves the candidate and
    /// clears any earlier proof; guarded pool retirement never falls back.
    pub fn capture_retirement_backing(&mut self) -> Result<(), MemoryOperationError> {
        self.resources
            .refresh_retirement_backing(&mut self.retirement_backing)
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn reuse_key(&self) -> Option<&str> {
        self.metadata.reuse_key()
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn sandbox_id(&self) -> SandboxId {
        self.metadata.sandbox_id
    }

    pub fn with_last_completed_at(mut self, last_completed_at: String) -> Self {
        self.metadata = self.metadata.with_last_completed_at(last_completed_at);
        self
    }

    /// Wrap a tenant-free sandbox that the caller has already prepared and
    /// parked. The caller must check that `Sandbox::park_for_blank_pool`
    /// returned `SandboxParkOutcome::Reusable`.
    pub fn blank(
        sandbox: Box<dyn Sandbox>,
        factory: Arc<Box<dyn SandboxFactory>>,
        budget_lease: BudgetLease,
        sandbox_id: SandboxId,
        profile_name: String,
        rootfs_hash: String,
        device_rate_limits: Option<DeviceRateLimits>,
    ) -> Self {
        let source_ip = sandbox.source_ip().to_owned();
        Self {
            resources: IdleSandboxResources {
                sandbox,
                factory,
                home_promotion: None,
            },
            metadata: IdleSandboxMetadata {
                identity: IdleSandboxIdentity::Blank(sandbox_id),
                source_run_id: None,
                sandbox_id,
                profile_name,
                rootfs_hash,
                device_rate_limits,
                source_ip,
                storage_fingerprints: StorageFingerprints::default(),
                guest_timezone_intent: GuestTimezoneIntent::Unknown,
                last_completed_at: None,
            },
            budget_lease,
            retirement_backing: None,
        }
    }

    pub(super) fn into_idle_entry(self, parked_at: Instant) -> IdleEntry {
        let Self {
            resources,
            metadata,
            budget_lease,
            retirement_backing,
        } = self;

        IdleEntry {
            resources,
            metadata,
            budget_lease,
            parked_at,
            retirement_backing,
            insertion_epoch: Uuid::new_v4(),
        }
    }

    pub fn into_finalizing_handoff(
        self,
        successor_run_id: RunId,
        predecessor_run_id: RunId,
    ) -> FinalizingHandoffCandidate {
        IdleParkCandidate::Ordinary(self)
            .into_finalizing_handoff(successor_run_id, predecessor_run_id)
    }

    pub fn into_active_destroy_parts(self) -> (IdleDestroyPayload, BudgetLease) {
        let Self {
            resources,
            budget_lease,
            ..
        } = self;
        (
            resources.into_destroy_payload(HomePromotionPolicy::Promote(None)),
            budget_lease,
        )
    }

    pub(super) fn into_rejected(self) -> RejectedParkedIdleCandidate {
        let Self {
            resources,
            budget_lease,
            ..
        } = self;

        RejectedParkedIdleCandidate {
            payload: resources.into_destroy_payload(HomePromotionPolicy::Promote(None)),
            budget_lease,
        }
    }
}

impl ImmediateHandoffCandidate {
    pub fn handoff_point(&self) -> SandboxFinalExecParkHandoffPoint {
        self.handoff_point
    }

    pub fn with_last_completed_at(mut self, last_completed_at: String) -> Self {
        self.metadata = self.metadata.with_last_completed_at(last_completed_at);
        self
    }

    pub fn into_finalizing_handoff(
        self,
        successor_run_id: RunId,
        predecessor_run_id: RunId,
    ) -> FinalizingHandoffCandidate {
        IdleParkCandidate::Immediate(self)
            .into_finalizing_handoff(successor_run_id, predecessor_run_id)
    }

    pub fn into_active_destroy_parts(self) -> (IdleDestroyPayload, BudgetLease) {
        (
            self.resources
                .into_destroy_payload(HomePromotionPolicy::AbandonUnpublished(
                    "running_handoff_not_activated",
                )),
            self.budget_lease,
        )
    }

    fn into_destroy_job(self) -> IdleDestroyJob {
        let reuse_key = self.metadata.reuse_key().map(str::to_owned);
        let profile_name = self.metadata.profile_name.clone();
        let (payload, budget_lease) = self.into_active_destroy_parts();
        IdleDestroyJob {
            payload,
            budget_lease,
            reuse_key,
            profile_name,
        }
    }

    async fn try_activate_for_run_with_observer(
        mut self,
        run_id: RunId,
        observer: Option<&mut dyn SandboxUnparkObserver>,
    ) -> IdleUnparkResult {
        let activation = async {
            self.resources
                .sandbox
                .bind_run_control(&run_id.to_string())?;
            // The backend recognizes running handoff ownership: it finishes
            // deflation and resumes Guest operations without resuming vCPUs.
            match observer {
                Some(observer) => self.resources.sandbox.unpark_with_observer(observer).await,
                None => self.resources.sandbox.unpark().await,
            }
        };
        let result = match AssertUnwindSafe(activation).catch_unwind().await {
            Ok(result) => result.map_err(|error| error.to_string()),
            Err(_) => Err("running handoff activation panicked".into()),
        };
        match result {
            Ok(()) => {
                let (sandbox, home_promotion) = self.resources.into_reuse_parts();
                IdleUnparkResult::Reused {
                    sandbox: Box::new(ReusableIdleSandbox {
                        sandbox,
                        metadata: self.metadata,
                        home_promotion,
                        guest_state_prepared: false,
                    }),
                    budget_lease: self.budget_lease,
                }
            }
            Err(error) => IdleUnparkResult::Failed {
                destroy_job: Box::new(self.into_destroy_job()),
                error,
            },
        }
    }
}

impl IdleParkCandidate {
    pub fn into_finalizing_handoff(
        self,
        successor_run_id: RunId,
        predecessor_run_id: RunId,
    ) -> FinalizingHandoffCandidate {
        debug_assert_eq!(self.source_run_id(), Some(predecessor_run_id));
        FinalizingHandoffCandidate {
            candidate: self,
            successor_run_id,
            predecessor_run_id,
        }
    }

    fn source_run_id(&self) -> Option<RunId> {
        match self {
            Self::Ordinary(candidate) => candidate.metadata.source_run_id,
            Self::Immediate(candidate) => candidate.metadata.source_run_id,
        }
    }
}

impl FinalizingHandoffCandidate {
    pub(super) fn into_guarded_parts(self: Box<Self>) -> (IdleParkCandidate, RunId, RunId) {
        (
            self.candidate,
            self.successor_run_id,
            self.predecessor_run_id,
        )
    }

    pub fn into_reservation(
        self: Box<Self>,
        successor_run_id: RunId,
        predecessor_run_id: RunId,
    ) -> Result<ReservedIdleSandbox, Box<Self>> {
        if self.candidate.source_run_id() == Some(predecessor_run_id)
            && self.successor_run_id == successor_run_id
            && self.predecessor_run_id == predecessor_run_id
        {
            Ok(match self.candidate {
                IdleParkCandidate::Ordinary(candidate) => {
                    ReservedIdleSandbox::parked(candidate.into_idle_entry(Instant::now()))
                }
                IdleParkCandidate::Immediate(candidate) => ReservedIdleSandbox {
                    state: ReservedIdleSandboxState::Running(candidate),
                },
            })
        } else {
            Err(self)
        }
    }

    pub fn into_destroy_job(self: Box<Self>) -> IdleDestroyJob {
        match self.candidate {
            IdleParkCandidate::Ordinary(candidate) => {
                candidate.into_idle_entry(Instant::now()).into_destroy_job()
            }
            IdleParkCandidate::Immediate(candidate) => candidate.into_destroy_job(),
        }
    }

    pub fn into_candidate(self: Box<Self>) -> IdleParkCandidate {
        self.candidate
    }
}

/// Sandbox resources and their budget lease kept together after parking.
///
/// [`IdlePoolIncoming::park`](super::IdlePoolIncoming::park) creates the entry
/// before admission. The caller owns it until
/// [`IdlePoolInsertion::start`](super::IdlePoolInsertion::start) succeeds and
/// transfers it to the [`IdlePool`](super::IdlePool). On refusal, the caller
/// retains the sandbox and lease and remains responsible for cleanup.
///
/// Reserving an entry moves it from the pool into a parked [`ReservedIdleSandbox`].
/// A parked [`FinalizingHandoffCandidate`] can create an entry directly for a
/// reservation or a destroy job without pool insertion. Running handoffs
/// carry no `IdleEntry` and cannot enter parked inventory.
pub struct IdleEntry {
    pub(super) resources: IdleSandboxResources,
    pub(super) metadata: IdleSandboxMetadata,
    pub(super) budget_lease: BudgetLease,
    pub(super) parked_at: Instant,
    pub(super) retirement_backing: Option<CapturedBacking>,
    pub(super) insertion_epoch: Uuid,
}

/// A sandbox reserved for reuse, preserving whether it is physically parked
/// or a fenced running handoff. Only the parked state can return to the pool.
#[must_use = "reserved sandboxes must be activated, restored, or destroyed"]
pub struct ReservedIdleSandbox {
    state: ReservedIdleSandboxState,
}

enum ReservedIdleSandboxState {
    Parked(IdleEntry),
    Running(ImmediateHandoffCandidate),
}

pub enum RestoreReservedIdleResult {
    Restored,
    /// The exact reservation was restored; the displaced blank still needs cleanup.
    Replaced(Box<IdleDestroyJob>),
    Rejected(Box<IdleDestroyJob>),
}

/// Result of an explicit sandbox destroy attempt.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DestroyOutcome {
    /// `SandboxFactory::destroy` returned normally and cleanup caught no panic.
    /// Ordinary idle cleanup can complete even after logging a `kill()` error.
    /// [Exit-confirming cleanup](IdleDestroyJob::run_retaining_lease_with_confirmed_exit)
    /// additionally requires proof that the backing process exited.
    Completed,
    /// Cleanup caught a panic (for example, in `kill()` or factory destruction)
    /// or could not confirm a required backing process exit.
    Uncertain,
}

/// Require bounded positive provider-owned child-wait proof after retirement.
/// Missing capability, failed/lost wait, timeout and panic remain unconfirmed.
pub async fn confirm_backing_exit(backing: Option<Arc<dyn SandboxBackingProcess>>) -> bool {
    let Some(backing) = backing else {
        return false;
    };
    matches!(
        tokio::time::timeout(
            Duration::from_secs(5),
            AssertUnwindSafe(backing.exit_confirmed()).catch_unwind(),
        )
        .await,
        Ok(Ok(true))
    )
}

/// Reusable sandbox state handed to the executor after a successful unpark.
///
/// The budget lease is intentionally not part of this payload. The outer job
/// task owns the active lease so executor panics cannot release capacity before
/// provider completion and post-job cleanup finish.
pub struct ReusableIdleSandbox {
    pub(super) sandbox: Box<dyn Sandbox>,
    pub(super) metadata: IdleSandboxMetadata,
    pub(super) home_promotion: Option<HomeImagePromotionContext>,
    pub(super) guest_state_prepared: bool,
}

pub struct ReusableIdleSandboxParts {
    pub sandbox: Box<dyn Sandbox>,
    pub identity: IdleSandboxIdentity,
    pub source_ip: String,
    pub storage_fingerprints: StorageFingerprints,
    pub rootfs_hash: String,
    pub home_promotion: Option<HomeImagePromotionContext>,
    pub guest_state_prepared: bool,
}

/// An exact-generation idle sandbox that has been unparked for claim-time
/// preparation but has not yet been committed to a claimed job.
#[must_use = "speculatively active sandboxes must be committed, re-parked, or destroyed"]
pub struct SpeculativeIdleSandbox {
    pub(super) entry: IdleEntry,
}

pub enum SpeculativeIdleUnparkResult {
    Ready(Box<SpeculativeIdleSandbox>),
    Failed {
        destroy_job: Box<IdleDestroyJob>,
        error: String,
    },
}

impl ReusableIdleSandbox {
    pub fn sandbox_id(&self) -> SandboxId {
        self.metadata.sandbox_id
    }

    pub fn kind(&self) -> IdleSandboxKind {
        self.metadata.identity.kind()
    }

    pub fn into_parts(self) -> ReusableIdleSandboxParts {
        let Self {
            sandbox,
            metadata,
            home_promotion,
            guest_state_prepared,
        } = self;
        let IdleSandboxMetadata {
            identity,
            source_run_id: _,
            sandbox_id: _,
            profile_name: _,
            rootfs_hash,
            device_rate_limits: _,
            source_ip,
            storage_fingerprints,
            guest_timezone_intent: _,
            last_completed_at: _,
        } = metadata;

        ReusableIdleSandboxParts {
            sandbox,
            identity,
            rootfs_hash,
            source_ip,
            storage_fingerprints,
            home_promotion,
            guest_state_prepared,
        }
    }

    pub fn into_destroy_job(
        self,
        factory: Arc<Box<dyn SandboxFactory>>,
        budget_lease: BudgetLease,
        reason: &'static str,
    ) -> IdleDestroyJob {
        let Self {
            sandbox,
            metadata,
            home_promotion,
            guest_state_prepared: _,
        } = self;
        let IdleSandboxMetadata {
            identity,
            profile_name,
            ..
        } = metadata;
        IdleDestroyJob {
            payload: IdleSandboxResources {
                sandbox,
                factory,
                home_promotion,
            }
            .into_destroy_payload(HomePromotionPolicy::AbandonUnpublished(reason)),
            budget_lease,
            reuse_key: identity.into_reuse_key(),
            profile_name,
        }
    }
}

/// Physical resources needed to destroy an idle sandbox, without its budget lease.
pub struct IdleDestroyPayload {
    pub(super) resources: IdleSandboxResources,
    pub(super) home_promotion_policy: HomePromotionPolicy,
}

pub struct IdleDestroyResult {
    pub outcome: DestroyOutcome,
    pub home_cache_promoted: bool,
}

pub struct RetainedIdleDestroyResult {
    pub outcome: DestroyOutcome,
    pub home_cache_promoted: bool,
    pub budget_lease: BudgetLease,
}

impl IdleDestroyPayload {
    /// Finalize the idle sandbox and destroy it via its factory.
    #[cfg(any(test, feature = "test-support"))]
    pub async fn stop_and_destroy(self) -> DestroyOutcome {
        self.finalize_home_and_destroy("idle_destroy").await.outcome
    }

    pub async fn finalize_home_and_destroy(self, context: &'static str) -> IdleDestroyResult {
        // Keep the extracted phase state off retained callers' future frames.
        // Finalizing handoff already has a large independently owned future;
        // embedding both phase futures here can overflow its ordinary stack.
        let mut prepared = Box::pin(self.prepare_terminal(context)).await;
        let permit = prepared.take_reclamation_permit();
        let termination = prepared.terminate().await;
        Box::pin(prepared.publish_and_destroy(termination, permit)).await
    }

    pub(super) async fn prepare_terminal(self, context: &'static str) -> PreparedIdleDestroy {
        let IdleSandboxResources {
            mut sandbox,
            factory,
            home_promotion,
        } = self.resources;
        // Waiting reclamation jobs must remain parked. The export-only gate is
        // too late to bound resumed guests and their memory recovery work.
        let mut reclamation_permit = None;
        let prepared_promotion = match (self.home_promotion_policy, home_promotion) {
            (HomePromotionPolicy::Promote(turn), Some(promotion)) => {
                // Independent tasks can start in any order. Pass the turn on
                // after admission, before any guest work, even on failure.
                let permit = if let Some(turn) = turn {
                    let result = promotion
                        .acquire_idle_home_reclamation_permit_after(turn.previous)
                        .await;
                    let _ = turn.admitted.send(());
                    result
                } else {
                    promotion.acquire_idle_home_reclamation_permit().await
                };
                match permit {
                    Ok(permit) => {
                        reclamation_permit = Some(permit);
                        prepare_home_image_from_parked_sandbox(
                            sandbox.as_mut(),
                            Some(promotion),
                            context,
                        )
                        .await
                    }
                    Err(error) => {
                        tracing::warn!(%error, "idle workspace reclamation admission failed");
                        abandon_unpublished_home_promotion(Some(promotion), context).await;
                        None
                    }
                }
            }
            (HomePromotionPolicy::Promote(_), None) => None,
            (HomePromotionPolicy::AbandonUnpublished(reason), promotion) => {
                abandon_unpublished_home_promotion(promotion, reason).await;
                None
            }
        };
        PreparedIdleDestroy {
            sandbox,
            factory,
            prepared_promotion,
            reclamation_permit,
        }
    }
}

/// Common physical phases used by ordinary cleanup and mandatory guarded work.
pub(super) struct PreparedIdleDestroy {
    sandbox: Box<dyn Sandbox>,
    factory: Arc<Box<dyn SandboxFactory>>,
    prepared_promotion: Option<PreparedHomeImagePromotion>,
    reclamation_permit: Option<tokio::sync::OwnedSemaphorePermit>,
}

pub(super) struct IdleTerminationOutcome {
    terminated: bool,
    uncertain: bool,
}

impl PreparedIdleDestroy {
    pub(super) fn take_reclamation_permit(&mut self) -> Option<tokio::sync::OwnedSemaphorePermit> {
        self.reclamation_permit.take()
    }

    pub(super) async fn terminate(&mut self) -> IdleTerminationOutcome {
        let mut uncertain = false;
        let timing = self
            .prepared_promotion
            .as_ref()
            .map(PreparedHomeImagePromotion::start_termination_timing);
        let terminated = match AssertUnwindSafe(self.sandbox.kill()).catch_unwind().await {
            Ok(Ok(())) => true,
            Ok(Err(e)) => {
                tracing::warn!(error = %e, "failed to kill idle sandbox");
                false
            }
            Err(_) => {
                tracing::warn!("idle sandbox kill panicked");
                uncertain = true;
                false
            }
        };
        if let Some(timing) = timing {
            timing.finish(terminated);
        }
        IdleTerminationOutcome {
            terminated,
            uncertain,
        }
    }

    pub(super) async fn publish_and_destroy(
        self,
        termination: IdleTerminationOutcome,
        mut reclamation_permit: Option<tokio::sync::OwnedSemaphorePermit>,
    ) -> IdleDestroyResult {
        let IdleTerminationOutcome {
            terminated,
            mut uncertain,
        } = termination;
        if terminated {
            // The guest is no longer running; host publication and destruction
            // need not hold up the next parked sandbox's reclamation.
            drop(reclamation_permit.take());
        }
        let home_cache_promoted = match (self.prepared_promotion, terminated) {
            (Some(promotion), true) => promotion.publish().await,
            (Some(promotion), false) => {
                promotion.abandon("idle_sandbox_kill_failed").await;
                false
            }
            (None, _) => false,
        };
        if AssertUnwindSafe(self.factory.destroy(self.sandbox))
            .catch_unwind()
            .await
            .is_err()
        {
            tracing::warn!("idle sandbox destroy panicked");
            uncertain = true;
        }
        // A failed kill may leave the guest running until factory destruction.
        drop(reclamation_permit);
        if uncertain {
            IdleDestroyResult {
                outcome: DestroyOutcome::Uncertain,
                home_cache_promoted,
            }
        } else {
            IdleDestroyResult {
                outcome: DestroyOutcome::Completed,
                home_cache_promoted,
            }
        }
    }
}

/// Idle cleanup and its budget lease. [`Self::run_with_context`] releases the
/// lease after cleanup. Both retaining methods return it to the caller.
#[must_use = "dropping IdleDestroyJob releases budget without destroying the sandbox"]
pub struct IdleDestroyJob {
    pub(super) payload: IdleDestroyPayload,
    pub(super) budget_lease: BudgetLease,
    pub(super) reuse_key: Option<String>,
    pub(super) profile_name: String,
}

impl IdleDestroyJob {
    #[cfg(any(test, feature = "test-support"))]
    pub async fn run(self) {
        let _ = self.run_with_context("idle_destroy").await;
    }

    pub async fn run_with_context(self, context: &'static str) -> bool {
        let result = self.run_retaining_lease(context).await;
        drop(result.budget_lease);
        result.home_cache_promoted
    }

    /// Return the lease with either cleanup outcome. A normal factory return
    /// alone does not confirm that the backing process exited.
    pub async fn run_retaining_lease(self, context: &'static str) -> RetainedIdleDestroyResult {
        let Self {
            payload,
            budget_lease,
            reuse_key: _,
            profile_name: _,
        } = self;
        let result = payload.finalize_home_and_destroy(context).await;
        RetainedIdleDestroyResult {
            outcome: result.outcome,
            home_cache_promoted: result.home_cache_promoted,
            budget_lease,
        }
    }

    /// Run [`Self::run_retaining_lease`] and return [`DestroyOutcome::Completed`]
    /// only if the provider also confirms exit of the original backing process
    /// through a successful child wait.
    ///
    /// A missing wait handle, failed wait, lost wait producer, timeout or panic
    /// leaves exit unconfirmed and yields [`DestroyOutcome::Uncertain`].
    /// The caller owns the returned lease in either case.
    pub async fn run_retaining_lease_with_confirmed_exit(
        self,
        context: &'static str,
    ) -> RetainedIdleDestroyResult {
        let backing = self.payload.resources.sandbox.backing_process();
        let mut result = self.run_retaining_lease(context).await;
        if result.outcome == DestroyOutcome::Completed && !confirm_backing_exit(backing).await {
            result.outcome = DestroyOutcome::Uncertain;
        }
        result
    }

    pub fn into_retiring_parts(self) -> (IdleDestroyPayload, BudgetLease) {
        let Self {
            payload,
            budget_lease,
            reuse_key: _,
            profile_name: _,
        } = self;
        (payload, budget_lease)
    }

    pub fn reuse_key(&self) -> Option<&str> {
        self.reuse_key.as_deref()
    }

    pub fn profile_name(&self) -> &str {
        &self.profile_name
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn budget_vcpu(&self) -> u32 {
        self.budget_lease.vcpu()
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn budget_memory_mb(&self) -> u32 {
        self.budget_lease.memory_mb()
    }
}

/// Park was rejected before the idle pool accepted ownership.
///
/// The lease belongs back to the active job so completion accounting can stay
/// reserved until physical destroy and provider completion finish.
#[must_use = "rejected parked idle candidates must be destroyed while their lease stays active"]
pub struct RejectedParkedIdleCandidate {
    payload: IdleDestroyPayload,
    budget_lease: BudgetLease,
}

impl RejectedParkedIdleCandidate {
    pub fn into_active_destroy_parts(self) -> (IdleDestroyPayload, BudgetLease) {
        let Self {
            payload,
            budget_lease,
        } = self;
        (payload, budget_lease)
    }
}

pub enum IdleUnparkResult {
    Reused {
        sandbox: Box<ReusableIdleSandbox>,
        budget_lease: BudgetLease,
    },
    Failed {
        destroy_job: Box<IdleDestroyJob>,
        error: String,
    },
}

enum IdleActivationFailure {
    Returned(String),
    Panicked,
}

impl IdleEntry {
    pub(super) fn reuse_key(&self) -> Option<&str> {
        self.metadata.reuse_key()
    }

    pub fn profile_name(&self) -> &str {
        &self.metadata.profile_name
    }

    pub fn rootfs_hash(&self) -> &str {
        &self.metadata.rootfs_hash
    }

    pub fn device_rate_limits(&self) -> &Option<DeviceRateLimits> {
        &self.metadata.device_rate_limits
    }

    pub(super) fn is_blank(&self) -> bool {
        self.metadata.is_blank()
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn budget_vcpu(&self) -> u32 {
        self.budget_lease.vcpu()
    }

    #[cfg(any(test, feature = "test-support"))]
    pub fn budget_memory_mb(&self) -> u32 {
        self.budget_lease.memory_mb()
    }

    /// Bind the next run identity while parked, then unpark and consume this
    /// idle entry. On failure the entry becomes an idle-owned destroy job so
    /// callers cannot keep using a partially unparked sandbox.
    pub async fn try_unpark_for_run(self, run_id: RunId) -> IdleUnparkResult {
        self.try_unpark_for_run_inner(run_id, None).await
    }

    /// Same as [`try_unpark_for_run`](Self::try_unpark_for_run) while reporting
    /// provider unpark stage timings to `observer`.
    pub async fn try_unpark_for_run_with_observer(
        self,
        run_id: RunId,
        observer: &mut dyn SandboxUnparkObserver,
    ) -> IdleUnparkResult {
        self.try_unpark_for_run_inner(run_id, Some(observer)).await
    }

    async fn try_unpark_for_run_inner(
        mut self,
        run_id: RunId,
        observer: Option<&mut dyn SandboxUnparkObserver>,
    ) -> IdleUnparkResult {
        match self.activate_for_run(run_id, observer).await {
            Ok(()) => {
                let (sandbox, budget_lease) = self.into_reuse_parts();
                IdleUnparkResult::Reused {
                    sandbox: Box::new(sandbox),
                    budget_lease,
                }
            }
            Err(IdleActivationFailure::Returned(error)) => IdleUnparkResult::Failed {
                destroy_job: Box::new(
                    self.into_destroy_job_abandoning_home_promotion("unpark_failed"),
                ),
                error,
            },
            Err(IdleActivationFailure::Panicked) => IdleUnparkResult::Failed {
                destroy_job: Box::new(
                    self.into_destroy_job_abandoning_home_promotion("unpark_panicked"),
                ),
                error: "sandbox unpark panicked".into(),
            },
        }
    }

    async fn activate_for_run(
        &mut self,
        run_id: RunId,
        observer: Option<&mut dyn SandboxUnparkObserver>,
    ) -> Result<(), IdleActivationFailure> {
        let activation = async {
            self.resources
                .sandbox
                .bind_run_control(&run_id.to_string())?;
            match observer {
                Some(observer) => self.resources.sandbox.unpark_with_observer(observer).await,
                None => self.resources.sandbox.unpark().await,
            }
        };
        match AssertUnwindSafe(activation).catch_unwind().await {
            Ok(Ok(())) => Ok(()),
            Ok(Err(error)) => Err(IdleActivationFailure::Returned(error.to_string())),
            Err(_) => Err(IdleActivationFailure::Panicked),
        }
    }

    fn into_reuse_parts(self) -> (ReusableIdleSandbox, BudgetLease) {
        let Self {
            resources,
            metadata,
            budget_lease,
            ..
        } = self;
        let (sandbox, home_promotion) = resources.into_reuse_parts();

        (
            ReusableIdleSandbox {
                sandbox,
                metadata,
                home_promotion,
                guest_state_prepared: false,
            },
            budget_lease,
        )
    }

    pub fn into_destroy_job(self) -> IdleDestroyJob {
        self.into_destroy_job_with_home_promotion(HomePromotionPolicy::Promote(None))
    }

    pub(super) fn into_drain_job(
        self,
        previous: &mut Option<oneshot::Receiver<()>>,
    ) -> IdleDestroyJob {
        let turn = self.resources.home_promotion.as_ref().map(|_| {
            let (admitted, receiver) = oneshot::channel();
            DrainAdmission {
                previous: previous.replace(receiver),
                admitted,
            }
        });
        self.into_destroy_job_with_home_promotion(HomePromotionPolicy::Promote(turn))
    }

    pub fn into_destroy_job_without_home_promotion_for_mismatch(self) -> IdleDestroyJob {
        self.into_destroy_job_abandoning_home_promotion("promotion_identity_mismatch")
    }

    pub fn validate_home_promotion_identity(
        &self,
        cache: &HomeImageCache,
        rootfs_hash: &str,
        working_dir: &str,
        image_size_bytes: u64,
    ) -> Result<(), HomeImagePromotionIdentityMismatch> {
        if self.metadata.rootfs_hash != rootfs_hash {
            return Err(HomeImagePromotionIdentityMismatch::RootfsHash);
        }
        let Some(promotion) = self.resources.home_promotion.as_ref() else {
            return Ok(());
        };
        let reuse_key = self
            .metadata
            .reuse_key()
            .ok_or(HomeImagePromotionIdentityMismatch::ReuseKey)?;
        promotion.validate_expected_identity(
            cache,
            HomeImagePromotionIdentityRequest {
                sandbox_id: self.metadata.sandbox_id,
                profile_name: &self.metadata.profile_name,
                rootfs_hash,
                reuse_key,
                working_dir,
                image_size_bytes,
            },
        )
    }

    fn into_destroy_job_abandoning_home_promotion(self, reason: &'static str) -> IdleDestroyJob {
        self.into_destroy_job_with_home_promotion(HomePromotionPolicy::AbandonUnpublished(reason))
    }

    fn into_destroy_job_with_home_promotion(
        self,
        home_promotion_policy: HomePromotionPolicy,
    ) -> IdleDestroyJob {
        let Self {
            resources,
            metadata,
            budget_lease,
            ..
        } = self;
        let IdleSandboxMetadata {
            identity,
            profile_name,
            ..
        } = metadata;

        IdleDestroyJob {
            payload: resources.into_destroy_payload(home_promotion_policy),
            budget_lease,
            reuse_key: identity.into_reuse_key(),
            profile_name,
        }
    }
}

impl ReservedIdleSandbox {
    pub(super) fn parked(entry: IdleEntry) -> Self {
        Self {
            state: ReservedIdleSandboxState::Parked(entry),
        }
    }

    pub(super) fn into_parked_entry_preserving_owner(self) -> Result<IdleEntry, Box<Self>> {
        match self.state {
            ReservedIdleSandboxState::Parked(entry) => Ok(entry),
            ReservedIdleSandboxState::Running(_) => Err(Box::new(self)),
        }
    }

    /// Only a physically parked reservation can return to generic inventory.
    /// Running handoffs retain their cleanup obligation on cancellation.
    pub(super) fn into_restore_entry(self) -> Result<IdleEntry, Box<IdleDestroyJob>> {
        match self.state {
            ReservedIdleSandboxState::Parked(entry) => Ok(entry),
            ReservedIdleSandboxState::Running(candidate) => {
                Err(Box::new(candidate.into_destroy_job()))
            }
        }
    }

    fn metadata(&self) -> &IdleSandboxMetadata {
        match &self.state {
            ReservedIdleSandboxState::Parked(entry) => &entry.metadata,
            ReservedIdleSandboxState::Running(candidate) => &candidate.metadata,
        }
    }

    pub fn sandbox_id(&self) -> SandboxId {
        self.metadata().sandbox_id
    }

    pub fn kind(&self) -> IdleSandboxKind {
        self.metadata().identity.kind()
    }

    pub fn reuse_key(&self) -> Option<&str> {
        self.metadata().reuse_key()
    }

    pub fn profile_name(&self) -> &str {
        &self.metadata().profile_name
    }

    pub fn rootfs_hash(&self) -> &str {
        &self.metadata().rootfs_hash
    }

    pub fn device_rate_limits(&self) -> &Option<DeviceRateLimits> {
        &self.metadata().device_rate_limits
    }

    pub fn guest_timezone_intent(&self) -> &GuestTimezoneIntent {
        &self.metadata().guest_timezone_intent
    }

    pub fn source_run_id(&self) -> Option<RunId> {
        self.metadata().source_run_id
    }

    pub fn validate_home_promotion_identity(
        &self,
        cache: &HomeImageCache,
        rootfs_hash: &str,
        working_dir: &str,
        image_size_bytes: u64,
    ) -> Result<(), HomeImagePromotionIdentityMismatch> {
        if self.metadata().rootfs_hash != rootfs_hash {
            return Err(HomeImagePromotionIdentityMismatch::RootfsHash);
        }
        match &self.state {
            ReservedIdleSandboxState::Parked(entry) => entry.validate_home_promotion_identity(
                cache,
                rootfs_hash,
                working_dir,
                image_size_bytes,
            ),
            ReservedIdleSandboxState::Running(candidate) => {
                let Some(promotion) = candidate.resources.home_promotion.as_ref() else {
                    return Ok(());
                };
                let reuse_key = candidate
                    .metadata
                    .reuse_key()
                    .ok_or(HomeImagePromotionIdentityMismatch::ReuseKey)?;
                promotion.validate_expected_identity(
                    cache,
                    HomeImagePromotionIdentityRequest {
                        sandbox_id: candidate.metadata.sandbox_id,
                        profile_name: &candidate.metadata.profile_name,
                        rootfs_hash,
                        reuse_key,
                        working_dir,
                        image_size_bytes,
                    },
                )
            }
        }
    }

    pub async fn try_unpark_for_run(self, run_id: RunId) -> IdleUnparkResult {
        self.try_unpark_for_run_inner(run_id, None).await
    }

    pub async fn try_unpark_for_run_with_observer(
        self,
        run_id: RunId,
        observer: &mut dyn SandboxUnparkObserver,
    ) -> IdleUnparkResult {
        self.try_unpark_for_run_inner(run_id, Some(observer)).await
    }

    async fn try_unpark_for_run_inner(
        self,
        run_id: RunId,
        observer: Option<&mut dyn SandboxUnparkObserver>,
    ) -> IdleUnparkResult {
        match self.state {
            ReservedIdleSandboxState::Parked(entry) => {
                entry.try_unpark_for_run_inner(run_id, observer).await
            }
            ReservedIdleSandboxState::Running(candidate) => {
                candidate
                    .try_activate_for_run_with_observer(run_id, observer)
                    .await
            }
        }
    }

    pub async fn try_unpark_for_speculation(self, run_id: RunId) -> SpeculativeIdleUnparkResult {
        let mut entry = match self.into_restore_entry() {
            Ok(entry) => entry,
            Err(destroy_job) => {
                return SpeculativeIdleUnparkResult::Failed {
                    destroy_job,
                    error: "running handoff cannot be activated speculatively".into(),
                };
            }
        };
        match entry.activate_for_run(run_id, None).await {
            Ok(()) => {
                SpeculativeIdleUnparkResult::Ready(Box::new(SpeculativeIdleSandbox { entry }))
            }
            Err(IdleActivationFailure::Returned(error)) => SpeculativeIdleUnparkResult::Failed {
                destroy_job: Box::new(
                    entry.into_destroy_job_abandoning_home_promotion("speculative_unpark_failed"),
                ),
                error,
            },
            Err(IdleActivationFailure::Panicked) => SpeculativeIdleUnparkResult::Failed {
                destroy_job: Box::new(
                    entry.into_destroy_job_abandoning_home_promotion("speculative_unpark_panicked"),
                ),
                error: "sandbox unpark panicked".into(),
            },
        }
    }

    pub fn into_destroy_job(self) -> IdleDestroyJob {
        match self.state {
            ReservedIdleSandboxState::Parked(entry) => entry.into_destroy_job(),
            ReservedIdleSandboxState::Running(candidate) => candidate.into_destroy_job(),
        }
    }

    pub fn into_destroy_job_without_home_promotion_for_mismatch(self) -> IdleDestroyJob {
        match self.state {
            ReservedIdleSandboxState::Parked(entry) => {
                entry.into_destroy_job_without_home_promotion_for_mismatch()
            }
            ReservedIdleSandboxState::Running(candidate) => candidate.into_destroy_job(),
        }
    }
}

impl SpeculativeIdleSandbox {
    pub fn sandbox(&self) -> &dyn Sandbox {
        self.entry.resources.sandbox.as_ref()
    }

    pub fn reuse_key(&self) -> Option<&str> {
        self.entry.reuse_key()
    }

    pub fn rootfs_hash(&self) -> &str {
        self.entry.rootfs_hash()
    }

    pub fn guest_timezone_intent(&self) -> &GuestTimezoneIntent {
        &self.entry.metadata.guest_timezone_intent
    }

    pub fn validate_home_promotion_identity(
        &self,
        cache: &HomeImageCache,
        rootfs_hash: &str,
        working_dir: &str,
        image_size_bytes: u64,
    ) -> Result<(), HomeImagePromotionIdentityMismatch> {
        self.entry.validate_home_promotion_identity(
            cache,
            rootfs_hash,
            working_dir,
            image_size_bytes,
        )
    }

    pub fn commit(self, guest_state_prepared: bool) -> (ReusableIdleSandbox, BudgetLease) {
        let Self { entry } = self;
        let IdleEntry {
            resources,
            metadata,
            budget_lease,
            ..
        } = entry;
        let (sandbox, home_promotion) = resources.into_reuse_parts();
        (
            ReusableIdleSandbox {
                sandbox,
                metadata,
                home_promotion,
                guest_state_prepared,
            },
            budget_lease,
        )
    }

    pub fn into_destroy_job(self, reason: &'static str) -> IdleDestroyJob {
        self.entry
            .into_destroy_job_abandoning_home_promotion(reason)
    }
}
